/**
 * Copyright 2006 - 2026 JetBrains s.r.o.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package jetbrains.exodus.entitystore.youtrackdb

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.sql.executor.FetchFromIndexStep
import com.jetbrains.youtrackdb.internal.core.sql.executor.LimitExecutionStep
import com.jetbrains.youtrackdb.internal.core.sql.executor.SelectExecutionPlan
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLLimit
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import jetbrains.exodus.entitystore.EntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl.FirstLookup
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.lang.management.ManagementFactory

/** Opt in with DNQ_LOOKUP_BENCH_MODE=verify or measure. Run one cell per test JVM. */
class YTDBUniqueStringLookupBenchmark {
    @Test
    fun runCell() {
        val mode = env("MODE")
        assumeTrue("Set DNQ_LOOKUP_BENCH_MODE to opt in", mode != null)
        require(mode == "verify" || mode == "measure")
        val cell = Cell()
        val flags = mapOf(
            GlobalConfiguration.QUERY_TX_RESULT_CACHE_ENABLED to false,
            GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED to true,
            GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT to true,
        )
        // Initialize DNQ defaults before overriding the JVM-global replay flag.
        YTDBDatabaseParams.builder()
        val oldFlags = flags.keys.associateWith { it.getValueAsBoolean() }
        val direct = System.setProperty(DirectReads.PROPERTY, "true")
        val scan = FullScanDetection.testMode
        val collector = GremlinQueryCollector.setEnabledForTests(false)
        try {
            flags.forEach { (flag, value) -> flag.setValue(value) }
            FullScanDetection.disable()
            check(DirectReads.canReadDirectly())
            val db = InMemoryYouTrackDB(initializeIssueSchema = false)
            db.apply(object : Statement() {
                override fun evaluate() {
                    val keys = seed(db)
                    warmPlans(db, keys)
                    if (mode == "verify") verifyCell(db, cell, keys) else measureCell(db, cell, keys)
                }
            }, Description.EMPTY).evaluate()
        } finally {
            oldFlags.forEach { (flag, value) -> flag.setValue(value) }
            if (direct == null) System.clearProperty(DirectReads.PROPERTY) else System.setProperty(DirectReads.PROPERTY, direct)
            if (scan) FullScanDetection.enableForTests() else FullScanDetection.disable()
            GremlinQueryCollector.setEnabledForTests(collector)
        }
    }

    private class Cell {
        val arm = env("ARM").also { require(it in listOf("original", "track1", "track2")) }
        val limit = env("LIMIT")?.toInt() ?: 1
        val outcome = env("OUTCOME") ?: "hit"
        val activation = env("ACTIVATION") ?: "reused"
        val reused = activation == "reused"

        init {
            require(limit == 1 || limit == 2)
            require(outcome == "hit" || outcome == "miss")
            require(reused || activation == "fresh")
        }
    }

    private data class Key(val value: String, val id: EntityId?)

    private fun seed(db: InMemoryYouTrackDB): Pair<List<Key>, List<Key>> {
        db.withTxSession { session ->
            val owner = session.createVertexClassWithClassId(OWNER)
            owner.createProperty(PROPERTY, PropertyType.STRING)
            owner.createIndex(INDEX, SchemaClass.INDEX_TYPE.UNIQUE, PROPERTY)
            session.createVertexClassWithClassId(TYPE).addSuperClass(owner)
        }
        val ids = db.withStoreTx { tx ->
            List(ROWS) { n -> tx.newEntity(TYPE).apply { setProperty(PROPERTY, "hit-$n") } }
        }.map { it.id }
        val order = List(KEYS) { (it * 73) % ROWS }
        return order.map { Key("hit-$it", ids[it]) } to order.map { Key("miss-$it", null) }
    }

    private fun lookup(tx: YTDBStoreTransactionImpl, limit: Int, key: String): FirstLookup? =
        if (limit == 1) tx.tryFirstByUniqueString(TYPE, PROPERTY, key) else tx.probeUniqueString(TYPE, PROPERTY, key)

    private fun checkResult(key: Key, result: FirstLookup?) {
        checkNotNull(result) { "Helper declined ${key.value}" }
        val actual = result.entity?.id
        check(actual == key.id) { "${key.value}: expected ${key.id}, got $actual" }
    }

    private inline fun <T> readOnly(db: InMemoryYouTrackDB, block: (YTDBStoreTransactionImpl) -> T): T {
        val tx = db.store.beginReadonlyTransaction() as YTDBStoreTransactionImpl
        try {
            val session = tx.activeYtdbSession()
            val active = session.activeTransaction as FrontendTransactionImpl
            check(tx.isReadonly && active.queryResultCache == null)
            check(active.recordOperationsCount == 0 && active.indexOperations.isEmpty() && session.txSchemaState == null)
            return block(tx)
        } finally {
            tx.abort()
        }
    }

    private fun sql(limit: Int) = "SELECT FROM `$TYPE` WHERE `$PROPERTY` = :key LIMIT $limit"

    private fun warmPlans(db: InMemoryYouTrackDB, keys: Pair<List<Key>, List<Key>>) {
        readOnly(db) { tx ->
            for (limit in 1..2) for (key in listOf(keys.first.first(), keys.second.first())) {
                checkResult(key, lookup(tx, limit, key.value))
            }
        }
        readOnly(db) { tx ->
            val session = tx.activeYtdbSession()
            val cache = session.sharedContext.yqlExecutionPlanCache
            for (limit in 1..2) check(cache.contains(sql(limit))) { "Plan not warm: ${sql(limit)}" }
        }
    }

    private fun selected(cell: Cell, keys: Pair<List<Key>, List<Key>>) = if (cell.outcome == "hit") keys.first else keys.second

    private fun verifyCell(db: InMemoryYouTrackDB, cell: Cell, keys: Pair<List<Key>, List<Key>>) {
        val planTypes = linkedSetOf<String>()
        val effectiveLimits = linkedSetOf<Int>()
        var scans = 0
        var starts = 0
        val selected = selected(cell, keys)
        var expected = selected.first()
        val observed = mutableListOf<Any>()
        // Both plan types enforce this query's limit with a top-level step.
        val limitField = LimitExecutionStep::class.java.getDeclaredField("limit").apply { isAccessible = true }
        fun observeOnce(target: Any, stub: () -> Unit) {
            if (observed.none { it === target }) {
                mockkObject(target)
                observed += target
                stub()
            }
        }
        fun verifyActivation(tx: YTDBStoreTransactionImpl, workload: List<Key>) {
            val session = tx.activeYtdbSession()
            check(session.sharedContext.yqlExecutionPlanCache.contains(sql(cell.limit)))
            val before = session.activeQueries.keys.toSet()
            observeOnce(session) {
                every { session.queryStarted(any(), any()) } answers {
                    val plan = secondArg<LocalResultSet>().internalExecutionPlan
                    check(plan.statement == sql(cell.limit))
                    check(plan.context.inputParameters == mapOf("key" to expected.value)) {
                        "Expected bound key ${expected.value}, got ${plan.context.inputParameters}"
                    }
                    val type = plan.javaClass.simpleName
                    val expectedPlan = if (cell.arm == "original") "SelectExecutionPlan" else "SharedLookupPlan"
                    check(type == expectedPlan) { "Expected $expectedPlan, got $type" }
                    // SharedLookupPlan.getSteps() makes a diagnostic copy of the chain it executes.
                    val executedPlan = if (type == "SharedLookupPlan") {
                        plan.javaClass.getDeclaredField("template").apply { isAccessible = true }.get(plan) as SelectExecutionPlan
                    } else plan
                    val steps = executedPlan.steps
                    check(steps.filterIsInstance<FetchFromIndexStep>().single().indexName == INDEX)
                    val limitStep = steps.filterIsInstance<LimitExecutionStep>().single()
                    val effectiveLimit = (limitField.get(limitStep) as SQLLimit).getValue(plan.context)
                    check(effectiveLimit == cell.limit) { "Expected effective LIMIT ${cell.limit}, got $effectiveLimit" }
                    effectiveLimits += effectiveLimit
                    planTypes += type
                    starts++
                    callOriginal()
                }
            }
            if (cell.arm != "original") {
                val entityClass = session.metadata.immutableSchemaSnapshot!!.getClassInternal(TYPE)!!
                observeOnce(entityClass) {
                    every { entityClass.getInvolvedIndexesInternal(any(), PROPERTY) } answers {
                        scans++
                        callOriginal()
                    }
                }
            }
            val beforeScans = scans
            var expectedScanPattern = true
            for ((i, key) in workload.withIndex()) {
                expected = key
                val beforeStart = starts
                val beforeLookupScans = scans
                checkResult(key, lookup(tx, cell.limit, key.value))
                check(starts == beforeStart + 1 && session.activeQueries.keys == before)
                val expectedScans = when (cell.arm) {
                    "track1" -> 1
                    "track2" -> if (i == 0) 1 else 0
                    else -> 0
                }
                if (scans - beforeLookupScans != expectedScans) expectedScanPattern = false
            }
            val expectedScans = when (cell.arm) {
                "track1" -> workload.size
                "track2" -> 1
                else -> 0
            }
            check(expectedScanPattern) {
                val arm = if (cell.arm == "track1") "Track 1" else "Track 2"
                "$arm eligibility: expected $expectedScans authoritative scans, observed ${scans - beforeScans}"
            }
        }
        try {
            if (cell.reused) readOnly(db) { verifyActivation(it, selected) }
            else for (key in selected) readOnly(db) { verifyActivation(it, listOf(key)) }
        } finally {
            unmockkObject(*observed.toTypedArray())
        }
        emit(
            "verify", cell, "lookups=${selected.size}\tplanTypes=${planTypes.joinToString(",")}" +
                "\teffectiveLimit=${effectiveLimits.single()}\tscans=${if (cell.arm == "original") "unobserved" else scans}",
        )
    }

    private fun measureCell(db: InMemoryYouTrackDB, cell: Cell, keys: Pair<List<Key>, List<Key>>) {
        val warmup = positive("WARMUP_BATCHES", 20)
        val samples = positive("SAMPLES", 10)
        val calls = positive("CALLS", 512)
        require(calls % KEYS == 0) { "CALLS must be a multiple of $KEYS" }
        val selected = selected(cell, keys)
        val inputs = Array(calls) { selected[it % KEYS] }
        val results = arrayOfNulls<FirstLookup>(calls)
        val nanos = LongArray(samples)
        val emptyTimerNs = LongArray(1_000) {
            val start = System.nanoTime()
            System.nanoTime() - start
        }.apply { sort() }
        // Reused mode amortizes the clock over a batch. Its loop also stores each result.
        // Fresh mode brackets each call, so clock cost can matter. Report it without subtraction.
        fun reusedBatch(tx: YTDBStoreTransactionImpl): Long {
            val start = System.nanoTime()
            for (i in inputs.indices) results[i] = lookup(tx, cell.limit, inputs[i].value)
            val elapsed = System.nanoTime() - start
            for (i in inputs.indices) checkResult(inputs[i], results[i])
            return elapsed
        }
        fun freshBatch(): Long {
            var elapsed = 0L
            for (key in inputs) readOnly(db) { tx ->
                val start = System.nanoTime()
                val result = lookup(tx, cell.limit, key.value)
                elapsed += System.nanoTime() - start
                checkResult(key, result)
            }
            return elapsed
        }
        if (cell.reused) {
            fun prime(tx: YTDBStoreTransactionImpl) = checkResult(selected.first(), lookup(tx, cell.limit, selected.first().value))
            readOnly(db) { tx ->
                prime(tx)
                repeat(warmup) { reusedBatch(tx) }
            }
            readOnly(db) { tx ->
                prime(tx)
                for (i in nanos.indices) nanos[i] = reusedBatch(tx)
            }
        } else {
            repeat(warmup) { freshBatch() }
            for (i in nanos.indices) nanos[i] = freshBatch()
        }
        emit(
            "measure", cell, "warmupBatches=$warmup\tcallsPerBatch=$calls" +
                "\temptyTimerMinNs=${emptyTimerNs.first()}\temptyTimerMedianNs=${emptyTimerNs[emptyTimerNs.size / 2]}" +
                "\tbatchNs=${nanos.joinToString(",")}",
        )
    }

    private fun emit(mode: String, cell: Cell, details: String) {
        val core = DatabaseSessionEmbedded::class.java.protectionDomain.codeSource.location
        val vm = ManagementFactory.getRuntimeMXBean()
        println("DNQ_LOOKUP_BENCH\tmode=$mode\tarm=${cell.arm}\tlimit=${cell.limit}\toutcome=${cell.outcome}" +
            "\tactivation=${cell.activation}\trows=$ROWS\trotatingKeys=$KEYS\treplay=false\tcore=$core" +
            "\tjava=${System.getProperty("java.runtime.version")}\tvmArgs=${vm.inputArguments}\t$details")
    }

    companion object {
        private const val OWNER = "LookupBenchBase"
        private const val TYPE = "LookupBenchChild"
        private const val PROPERTY = "lookupKey"
        private const val INDEX = "LookupBenchBase_lookupKey"
        private const val ROWS = 1024
        private const val KEYS = 128

        private fun env(name: String) = System.getenv("DNQ_LOOKUP_BENCH_$name")
        private fun positive(name: String, default: Int) = (env(name)?.toInt() ?: default).also { require(it > 0) }
    }
}
