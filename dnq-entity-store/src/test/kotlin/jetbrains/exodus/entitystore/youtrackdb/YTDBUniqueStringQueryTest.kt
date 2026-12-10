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
import com.jetbrains.youtrackdb.internal.common.concur.lock.ScalableRWLock
import com.jetbrains.youtrackdb.internal.common.listener.ProgressListener
import com.jetbrains.youtrackdb.internal.common.util.MultiKey
import com.jetbrains.youtrackdb.internal.core.command.CommandContext
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.exception.InvalidIndexEngineIdException
import com.jetbrains.youtrackdb.internal.core.exception.StorageException
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexAbstract
import com.jetbrains.youtrackdb.internal.core.index.IndexManagerAbstract
import com.jetbrains.youtrackdb.internal.core.index.IndexUnique
import com.jetbrains.youtrackdb.internal.core.index.engine.BaseIndexEngine
import com.jetbrains.youtrackdb.internal.core.index.engine.v1.BTreeSingleValueIndexEngine
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.query.Result
import com.jetbrains.youtrackdb.internal.core.sql.SQLEngine
import com.jetbrains.youtrackdb.internal.core.sql.executor.FetchFromIndexStep
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSelectStatement
import com.jetbrains.youtrackdb.internal.core.storage.Storage
import com.jetbrains.youtrackdb.internal.core.storage.impl.local.AbstractStorage
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionIndexChanges.OPERATION
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import jetbrains.exodus.entitystore.EntityId
import jetbrains.exodus.entitystore.EntityIterable
import jetbrains.exodus.entitystore.EntityIterator
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.apache.tinkerpop.gremlin.structure.Transaction
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.thread
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class YTDBUniqueStringQueryTest {
    companion object {
        private const val BASE = "UniqueStringBase"
        private const val CHILD = "UniqueStringChild"
        private const val SIBLING = "UniqueStringSibling"
        private const val PLAIN = "UniqueStringPlain"
        private const val CASE_SENSITIVE = "UniqueStringCaseSensitive"
        private const val INDEX = "UniqueStringBase_lookupKey"
        private const val KEY = "lookupKey"
        private const val NAME = "name"

        private fun field(owner: Class<*>, receiver: Any, name: String): Any =
            owner.getDeclaredField(name).apply { isAccessible = true }.get(receiver)

        private fun storageLock(storage: AbstractStorage) =
            field(AbstractStorage::class.java, storage, "stateLock") as ScalableRWLock

        private fun finishPreservingInterrupt(action: () -> Unit) {
            var interrupted = Thread.interrupted()
            try {
                while (true) {
                    try {
                        action()
                        return
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
        }
    }

    @Rule
    @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false)

    private var previousCollector = false
    private var previousScan = false

    @Before
    fun disableDiagnostics() {
        previousCollector = GremlinQueryCollector.setEnabledForTests(false)
        previousScan = FullScanDetection.testMode
        FullScanDetection.disable()
    }

    @After
    fun restoreDiagnostics() {
        GremlinQueryCollector.setEnabledForTests(previousCollector)
        if (previousScan) FullScanDetection.enableForTests() else FullScanDetection.disable()
    }

    private val diagnosticsOff: Boolean
        get() = !GremlinQueryCollector.enabled && !FullScanDetection.enabled

    private fun createSchema() {
        db.withTxSession { session ->
            val base = session.createVertexClassWithClassId(BASE)
            base.createProperty(KEY, PropertyType.STRING).setCollate("ci")
            base.createIndex(INDEX, SchemaClass.INDEX_TYPE.UNIQUE, KEY)
            session.createVertexClassWithClassId(CHILD).addSuperClass(base)
            session.createVertexClassWithClassId(SIBLING).addSuperClass(base)
            session.createVertexClassWithClassId(PLAIN).createProperty(KEY, PropertyType.STRING)
        }
    }

    private fun create(tx: YTDBStoreTransactionImpl, type: String, key: String, name: String) =
        tx.newEntity(type).apply {
            setProperty(KEY, key)
            setProperty(NAME, name)
        }

    private fun query(tx: YTDBStoreTransactionImpl, type: String, key: String, polymorphic: Boolean = true) =
        YTDBEntityIterable.where(type, tx.getStore(), GremlinBlock.PropEqual(KEY, key), polymorphic)

    private fun assertFirst(
        tx: YTDBStoreTransactionImpl,
        type: String,
        key: String,
        expectedName: String?,
        direct: Boolean = true,
        polymorphic: Boolean = true,
        checkIndex: Boolean = false,
        inspect: (InternalExecutionPlan) -> Unit = {},
    ) {
        val session = tx.activeYtdbSession()
        val activeBefore = session.activeQueries.size
        val query = query(tx, type, key, polymorphic)
        val sql = "SELECT FROM `$type` WHERE `$KEY` = :key LIMIT 1"
        val expectDirect = direct && diagnosticsOff
        mockkObject(tx, session) {
            var directCalls = 0
            every { session.queryStarted(any(), any()) } answers {
                val rows = secondArg<Any>() as? LocalResultSet
                val plan = rows?.internalExecutionPlan
                if (plan?.statement == sql) {
                    directCalls++
                    assertEquals(key, plan.context.inputParameters["key"])
                    inspect(plan)
                    if (checkIndex) {
                        val text = plan.prettyPrint(0, 2)
                        assertTrue(text.contains("FETCH FROM INDEX $INDEX"), text)
                    }
                }
                callOriginal()
            }
            val first = query.first
            assertEquals(if (expectDirect) 1 else 0, directCalls)
            verify(exactly = if (expectDirect) 0 else 1) { tx.g() }
            val result = first?.let { (it.id as YTDBEntityId).asOId() to it.getProperty(NAME) }
            assertEquals(activeBefore, session.activeQueries.size)
            assertEquals(expectedName, result?.second)

            // Run the reference last so it cannot process pending writes before the direct query.
            val reference = query.traversal().limit(1).use { it.tryNext().orElse(null) }
            assertEquals(reference?.let { it.id() to it.value<String>(NAME) }, result)
        }
    }

    private fun <T> inBothModes(run: (Boolean) -> T) {
        val previous = System.getProperty(DirectReads.PROPERTY)
        try {
            System.setProperty(DirectReads.PROPERTY, "false")
            val reference = run(false)
            System.setProperty(DirectReads.PROPERTY, "true")
            assertEquals(reference, run(true))
        } finally {
            if (previous == null) System.clearProperty(DirectReads.PROPERTY)
            else System.setProperty(DirectReads.PROPERTY, previous)
        }
    }

    private inline fun <T> EntityIterable.withIterator(read: (EntityIterator) -> T): T {
        val iterator = iterator()
        try {
            return read(iterator)
        } finally {
            iterator.dispose()
        }
    }

    private fun probeSql(type: String) = "SELECT FROM `$type` WHERE `$KEY` = :key LIMIT 2"

    private fun readIds(
        tx: YTDBStoreTransactionImpl,
        iterable: EntityIterable,
        type: String,
        key: String,
        probes: Int,
        traversals: Int = 1 - probes,
        stopAfterFirst: Boolean = false,
        afterIterator: (EntityIterator) -> Unit = {},
        beforeTraversal: () -> Unit = {},
        inspect: (LocalResultSet) -> Unit = {},
    ): List<EntityId> {
        val session = tx.activeYtdbSession()
        val before = session.activeQueries.keys.toSet()
        lateinit var ids: List<EntityId>
        mockkObject(tx, session) {
            var calls = 0
            every { session.queryStarted(any(), any()) } answers {
                callOriginal()
                val rows = secondArg<Any>() as? LocalResultSet
                val plan = rows?.internalExecutionPlan
                if (plan?.statement == probeSql(type)) {
                    calls++
                    assertEquals(key, plan.context.inputParameters["key"])
                    inspect(rows)
                }
            }
            every { tx.g() } answers {
                beforeTraversal()
                callOriginal()
            }
            val it = iterable.iterator()
            ids = try {
                afterIterator(it)
                buildList {
                    while (it.hasNext()) {
                        if (traversals == 0) assertEquals(before, session.activeQueries.keys.toSet())
                        add(checkNotNull(it.nextId()))
                        if (stopAfterFirst) break
                    }
                }
            } finally {
                it.dispose()
            }
            assertEquals(probes, calls)
            verify(exactly = traversals) { tx.g() }
            assertEquals(before, session.activeQueries.keys.toSet())
        }
        return ids
    }

    @Test
    fun `iteration matches collation null and class semantics and accepts either positive limit`() {
        createSchema()
        val (child, empty, absent) = db.withStoreTx { tx ->
            Triple(create(tx, CHILD, "O'Reilly É", "child").id,
                create(tx, BASE, "", "empty").id, tx.newEntity(BASE).id)
        }
        inBothModes { enabled ->
            db.withStoreTx { tx ->
                val direct = if (enabled && diagnosticsOff) 1 else 0
                val caseKey = "O'REILLY é"
                val equality = query(tx, BASE, caseKey)
                listOf(
                    readIds(tx, equality, BASE, caseKey, direct).also { assertEquals(listOf(child), it) },
                    readIds(tx, equality.take(1), BASE, caseKey, direct, stopAfterFirst = true).also { assertEquals(listOf(child), it) },
                    readIds(tx, equality.take(2), BASE, caseKey, direct).also { assertEquals(listOf(child), it) },
                    readIds(tx, query(tx, SIBLING, caseKey), SIBLING, caseKey, direct).also { assertTrue(it.isEmpty()) },
                    readIds(tx, query(tx, BASE, " $caseKey "), BASE, " $caseKey ", direct).also { assertTrue(it.isEmpty()) },
                    readIds(tx, query(tx, BASE, "absent"), BASE, "absent", direct).also { assertTrue(it.isEmpty()) },
                    readIds(tx, query(tx, BASE, ""), BASE, "", direct).also { assertEquals(listOf(empty), it) },
                    readIds(tx, YTDBEntityIterable.where(BASE, tx.getStore(), GremlinBlock.PropNull(KEY)),
                        BASE, "", 0).also { assertEquals(listOf(absent), it) },
                )
            }
        }
    }

    @Test
    fun `default collation matches the exact case and rejects case changes and spaces`() {
        db.withTxSession { session ->
            val type = session.createVertexClassWithClassId(CASE_SENSITIVE)
            type.createProperty(KEY, PropertyType.STRING)
            type.createIndex("${CASE_SENSITIVE}_key", SchemaClass.INDEX_TYPE.UNIQUE, KEY)
        }
        val hit = db.withStoreTx { tx -> create(tx, CASE_SENSITIVE, "MiXeD", "hit").id }
        inBothModes { enabled ->
            db.withStoreTx { tx ->
                listOf("MiXeD", "mixed", " MiXeD", "MiXeD ").map { key ->
                    val ids = readIds(
                        tx, query(tx, CASE_SENSITIVE, key), CASE_SENSITIVE, key, if (enabled && diagnosticsOff) 1 else 0
                    )
                    assertEquals(if (key == "MiXeD") listOf(hit) else emptyList(), ids)
                    ids
                }
            }
        }
    }

    @Test
    fun `first pull uses the replacement adapter transaction for the probe or traversal`() {
        createSchema()
        val hit = db.withStoreTx { create(it, CHILD, "member", "member").id }
        inBothModes { enabled ->
            lateinit var initial: YTDBStoreTransactionImpl
            val iterator = db.withStoreTx { tx ->
                initial = tx
                query(tx, BASE, "member").iterator()
            }
            try {
                db.withStoreTx { tx ->
                    assertTrue(tx !== initial)
                    val session = tx.activeYtdbSession()
                    val translates = session.configuration!!.getValueAsBoolean(
                        GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED
                    )
                    val expectedProbe = enabled && diagnosticsOff && translates
                    mockkObject(tx, session) {
                        assertEquals(listOf(hit), iterator.asSequence().map { it.id }.toList())
                        verify(exactly = if (expectedProbe) 0 else 1) { tx.g() }
                        if (expectedProbe) verify(exactly = 1) { session.queryStarted(any(), any()) }
                    }
                }
            } finally {
                iterator.dispose()
            }
            hit
        }
    }

    @Test
    fun `a matching insert after iterator creation forces traversal on the first pull`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, SIBLING, "key", "sibling") }
        inBothModes {
            db.withStoreTx(failOnRollback = false) { tx ->
                lateinit var pending: EntityId
                val ids = readIds(tx, query(tx, BASE, "key"), BASE, "key", 0, afterIterator = {
                    verify(exactly = 0) { tx.g() }
                    pending = tx.newEntity(CHILD, 0L).apply { setProperty(KEY, "key") }.id
                    // Exclude traversal source calls made by the insert itself.
                    clearMocks(tx, answers = false)
                })
                assertTrue(pending in ids)
                tx.abort()
                ids
            }
        }
    }

    @Test
    fun `a reused equality reads the switch at each first pull and disposal does not start a read`() {
        createSchema()
        val hit = db.withStoreTx { tx -> create(tx, CHILD, "key", "hit").id }
        val previous = System.getProperty(DirectReads.PROPERTY)
        try {
            db.withStoreTx { tx ->
                for (initial in listOf(false, true)) {
                    System.setProperty(DirectReads.PROPERTY, initial.toString())
                    val equality = query(tx, BASE, "key")
                    for (enabled in listOf(!initial, initial)) {
                        assertEquals(listOf(hit), readIds(
                            tx, equality, BASE, "key", if (enabled && diagnosticsOff) 1 else 0, afterIterator = {
                                System.setProperty(DirectReads.PROPERTY, enabled.toString())
                            }
                        ))
                    }
                }
                System.setProperty(DirectReads.PROPERTY, "true")
                assertTrue(readIds(tx, query(tx, BASE, "key"), BASE, "key", 0, traversals = 0,
                    afterIterator = {
                        assertTrue(it.shouldBeDisposed())
                        assertTrue(it.dispose())
                        assertEquals(false, it.shouldBeDisposed())
                        assertEquals(false, it.dispose())
                    }).isEmpty())
                mockkObject(tx) {
                    val iterator = query(tx, BASE, "key").iterator()
                    try {
                        assertEquals(hit, iterator.nextId())
                        assertEquals(false, iterator.hasNext())
                    } finally {
                        iterator.dispose()
                    }
                    verify(exactly = if (diagnosticsOff) 0 else 1) { tx.g() }
                }
            }
        } finally {
            if (previous == null) System.clearProperty(DirectReads.PROPERTY)
            else System.setProperty(DirectReads.PROPERTY, previous)
        }
    }

    @Test
    fun `isEmpty indexOf and contains use traversal even for an eligible equality`() {
        createSchema()
        val hit = db.withStoreTx { tx -> create(tx, CHILD, "key", "hit").id }
        inBothModes {
            db.withStoreTx { tx ->
                val equality = query(tx, BASE, "key")
                val entity = tx.getEntity(hit)
                val session = tx.activeYtdbSession()
                mockkObject(tx, session) {
                    fun <T> traversalOnly(read: () -> T): T {
                        clearMocks(tx, session, answers = false)
                        return read().also {
                            verify(exactly = 1) { tx.g() }
                            verify(exactly = 0) {
                                session.queryStarted(any(), match<LocalResultSet> {
                                    it.internalExecutionPlan.statement == probeSql(BASE)
                                })
                            }
                        }
                    }
                    assertEquals(false, traversalOnly { equality.isEmpty() })
                    assertEquals(0, traversalOnly { equality.indexOf(entity) })
                    assertTrue(traversalOnly { equality.contains(entity) })
                }
            }
        }
    }

    @Test
    fun `iteration never treats a restriction or a compound slice as the bare equality`() {
        createSchema()
        val other = db.withStoreTx { tx ->
            create(tx, CHILD, "key", "match")
            create(tx, CHILD, "other", "not a match").id
        }
        inBothModes {
            db.withStoreTx { tx ->
                val equality = query(tx, BASE, "key")
                val restricted = equality.intersect(YTDBEntityIterable.single(tx.getStore(), other))
                listOf(restricted, equality.skip(1).take(2), equality.take(2).take(1)).mapIndexed { index, form ->
                    readIds(tx, form, BASE, "key", 0).also { if (index < 2) assertTrue(it.isEmpty()) }
                }
            }
        }
    }

    @Test
    fun `iteration declines pending records index entries and schema in separate transactions`() {
        createSchema()
        val committed = db.withStoreTx { tx -> create(tx, SIBLING, "key", "sibling").id }
        inBothModes {
            (0..2).map { change ->
                db.withStoreTx(failOnRollback = false) { tx ->
                    val session = tx.activeYtdbSession()
                    val engine = session.activeTransaction
                    val pending = when (change) {
                        0 -> tx.newEntity(CHILD, 0L).apply {
                            setProperty(KEY, "key")
                            setProperty(NAME, "child")
                        }.id
                        1 -> {
                            val index = (session.schema.getClass(BASE) as SchemaClassInternal)
                                .getClassIndex(session, INDEX)!!
                            engine.addIndexEntry(index, INDEX, OPERATION.REMOVE, "unused", null)
                            assertTrue(engine.indexOperations.isNotEmpty())
                            null
                        }
                        else -> {
                            session.schema.getClass(BASE)!!.createProperty("extra", PropertyType.STRING)
                            assertTrue(session.txSchemaState != null)
                            null
                        }
                    }
                    assertEquals(change == 0, engine.recordOperationsCount != 0)
                    val ids = readIds(tx, query(tx, BASE, "key"), BASE, "key", 0)
                    if (pending == null) {
                        assertEquals(listOf(committed), ids)
                    } else {
                        // The existing traversal returns one row in this state.
                        assertTrue(pending in ids)
                    }
                    tx.abort()
                    ids
                }
            }
        }
    }

    @Test
    fun `iteration respects diagnostics and records the selected index when indexes compete`() {
        createSchema()
        val competing = "${INDEX}_nonunique"
        db.withTxSession { session ->
            session.schema.getClass(BASE)!!.createIndex(competing, SchemaClass.INDEX_TYPE.NOTUNIQUE, KEY)
            session.schema.getClass(PLAIN)!!.createIndex("Plain_nonunique", SchemaClass.INDEX_TYPE.NOTUNIQUE, KEY)
        }
        val hit = db.withStoreTx { tx -> create(tx, CHILD, "key", "child").id }
        inBothModes { enabled ->
            db.withStoreTx { tx ->
                val equality = query(tx, BASE, "key")
                val previous = GremlinQueryCollector.setEnabledForTests(false)
                try {
                    val indexed = readIds(tx, equality, BASE, "key", if (enabled && diagnosticsOff) 1 else 0) { rows ->
                        val names = rows.internalExecutionPlan.steps.filterIsInstance<FetchFromIndexStep>().map { it.indexName }
                        assertEquals(1, names.size)
                        assertTrue(names.single() in setOf(INDEX, competing))
                        println("Competing index plan selected ${names.single()}")
                    }
                    assertEquals(listOf(hit), indexed)
                    val nonunique = readIds(tx, query(tx, PLAIN, "key"), PLAIN, "key", 0)
                    val scan = try {
                        readIds(tx, equality, BASE, "key", 0, afterIterator = {
                            FullScanDetection.enableForTests()
                        })
                    } finally {
                        FullScanDetection.disable()
                    }
                    val collected = readIds(tx, equality, BASE, "key", 0, afterIterator = {
                        GremlinQueryCollector.enableForTests()
                    })
                    listOf(indexed, nonunique, scan, collected)
                } finally {
                    GremlinQueryCollector.setEnabledForTests(previous)
                }
            }
        }
    }

    @Test
    fun `iteration declines an unindexed plan before start and propagates startup failure`() {
        createSchema()
        val id = db.withStoreTx { tx -> create(tx, CHILD, "key", "child").id }
        val failure = IllegalStateException("plan startup failed")
        inBothModes { enabled ->
            db.withStoreTx { tx ->
                val expectProbe = enabled && diagnosticsOff
                val session = tx.activeYtdbSession()
                val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
                val plan = mockk<InternalExecutionPlan>(relaxUnitFun = true)
                mockkObject(statement) {
                    every { statement.createExecutionPlan(any(), false) } returns plan
                    every { plan.hasTopLevelIndexFetch() } returns false
                    assertEquals(listOf(id), readIds(tx, query(tx, BASE, "key"), BASE, "key", 0, beforeTraversal = {
                        verify(exactly = if (expectProbe) 1 else 0) { plan.close() }
                    }))
                    verify(exactly = 0) { plan.start() }
                    verify(exactly = if (expectProbe) 1 else 0) { plan.hasTopLevelIndexFetch() }

                    every { plan.hasTopLevelIndexFetch() } returns true
                    every { plan.start() } throws failure
                    if (expectProbe) {
                        mockkObject(tx) {
                            assertSame(failure, assertFailsWith<IllegalStateException> {
                                query(tx, BASE, "key").withIterator { it.hasNext() }
                            })
                            verify(exactly = 0) { tx.g() }
                        }
                        verify(exactly = 1) { plan.start() }
                        verify(exactly = 2) { plan.close() }
                    } else {
                        assertEquals(listOf(id), readIds(tx, query(tx, BASE, "key"), BASE, "key", 0))
                    }
                    verify(exactly = if (expectProbe) 2 else 0) { plan.hasTopLevelIndexFetch() }
                    verify(exactly = 0) { plan.steps }
                    assertTrue(session.activeQueries.isEmpty())
                }
                id
            }
        }
    }

    @Test
    fun `a clean two-row probe closes before fallback and a second row failure does not retry`() {
        createSchema()
        val id = db.withStoreTx { tx -> create(tx, CHILD, "key", "child").id }
        val failure = IllegalStateException("second row failed")
        inBothModes { enabled ->
            listOf(false, true).map { fail ->
                db.withStoreTx { tx ->
                    val expectProbe = enabled && diagnosticsOff
                    val session = tx.activeYtdbSession()
                    val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
                    val plan = mockk<InternalExecutionPlan>(relaxUnitFun = true)
                    val stream = mockk<ExecutionStream>(relaxUnitFun = true)
                    val row = mockk<Result>()
                    every { row.asVertex() } returns session.loadVertex((id as YTDBEntityId).asOId())
                    every { plan.hasTopLevelIndexFetch() } returns true
                    every { plan.start() } returns stream
                    every { stream.hasNext(any()) } returns true
                    if (fail) {
                        every { stream.next(any()) } returns row andThenThrows failure
                    } else {
                        every { stream.next(any()) } returns row
                    }

                    mockkObject(statement) {
                        every { statement.createExecutionPlan(any(), false) } answers {
                            val context = firstArg<CommandContext>()
                            every { plan.context } returns context
                            plan
                        }
                        if (expectProbe && fail) {
                            mockkObject(tx) {
                                assertSame(failure, assertFailsWith<IllegalStateException> {
                                    query(tx, BASE, "key").withIterator { it.next() }
                                })
                                verify(exactly = 0) { tx.g() }
                            }
                        } else {
                            every { plan.statement } returns probeSql(BASE)
                            val activeBefore = session.activeQueries.keys.toSet()
                            assertEquals(listOf(id), readIds(tx, query(tx, BASE, "key"), BASE, "key",
                                probes = if (expectProbe) 1 else 0, traversals = 1, beforeTraversal = {
                                    verify(exactly = if (expectProbe) 1 else 0) { stream.close(any()) }
                                    verify(exactly = if (expectProbe) 1 else 0) { plan.close() }
                                    assertEquals(activeBefore, session.activeQueries.keys.toSet())
                                }))
                        }
                        verify(exactly = if (expectProbe) 1 else 0) { plan.hasTopLevelIndexFetch() }
                        verify(exactly = 0) { plan.steps }
                        verify(exactly = if (expectProbe) 2 else 0) { stream.next(any()) }
                        verify(exactly = if (expectProbe) 1 else 0) { stream.close(any()) }
                        verify(exactly = if (expectProbe) 1 else 0) { plan.close() }
                        assertTrue(session.activeQueries.isEmpty())
                    }
                    id
                }
            }
        }
    }

    @Test
    fun `first uses a parameterized index query and keeps class and string semantics`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, CHILD, "O'Reilly É", "child") }
        for (translate in listOf(true, false)) {
            db.withStoreTx { tx ->
                val config = tx.activeYtdbSession().configuration!!
                val flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED
                val original = config.getValueAsBoolean(flag)
                try {
                    config.setValue(flag, translate)
                    assertFirst(tx, BASE, "O'REILLY é", "child", direct = translate, checkIndex = translate)
                    assertFirst(tx, CHILD, "O'Reilly É", "child", direct = translate)
                    assertFirst(tx, BASE, "not present", null, direct = translate)
                    assertFirst(tx, BASE, "O'Reilly É", null, direct = false, polymorphic = false)
                    assertFirst(tx, PLAIN, "not present", null, direct = false)
                } finally {
                    config.setValue(flag, original)
                }
            }
        }
    }

    @Test
    fun `warm shared lookups return exact hits and misses at both limits without traversal`() {
        assumeTrue("The direct lookup requires diagnostics to be off", diagnosticsOff)
        createSchema()
        val hit = db.withStoreTx { tx -> create(tx, CHILD, "key", "child").id }
        val previous = System.setProperty(DirectReads.PROPERTY, "true")
        try {
            db.withStoreTx { tx ->
                assertFirst(tx, BASE, "key", "child")
                assertEquals(listOf(hit), readIds(tx, query(tx, BASE, "key"), BASE, "key", probes = 1))

                for ((key, found) in listOf("key" to true, "missing" to false)) {
                    assertFirst(tx, BASE, key, if (found) "child" else null) { plan ->
                        assertEquals("SharedLookupPlan", plan.javaClass.simpleName)
                    }
                    val ids = readIds(tx, query(tx, BASE, key), BASE, key, probes = 1) { rows ->
                        assertEquals("SharedLookupPlan", rows.internalExecutionPlan.javaClass.simpleName)
                    }
                    assertEquals(if (found) listOf(hit) else emptyList(), ids)
                }
            }
        } finally {
            if (previous == null) System.clearProperty(DirectReads.PROPERTY)
            else System.setProperty(DirectReads.PROPERTY, previous)
        }
    }

    @Test
    fun `one scan serves hits and misses at both limits for own and inherited properties`() {
        createSchema()
        val hit = db.withStoreTx { tx -> create(tx, CHILD, "key", "child").id }
        for (type in listOf(BASE, CHILD)) for (coldProbe in listOf(false, true)) for (coldKey in listOf("key", "missing")) {
            db.withStoreTx { tx ->
                mockkObject(tx) {
                    assertLookup(tx, type, coldKey, coldProbe, if (coldKey == "key") hit else null)
                    for (probe in listOf(false, true)) {
                        assertLookup(tx, type, "key", probe, hit)
                        assertLookup(tx, type, "missing", probe, null)
                    }
                    assertScans(tx, 1)
                }
            }
        }
    }

    private fun assertLookup(tx: YTDBStoreTransactionImpl, type: String, key: String, probe: Boolean, id: EntityId?) {
        val lookup = if (probe) tx.probeUniqueString(type, KEY, key) else tx.tryFirstByUniqueString(type, KEY, key)
        assertEquals(id, assertNotNull(lookup).entity?.id)
    }

    private fun assertScans(tx: YTDBStoreTransactionImpl, count: Int) {
        verify(exactly = count) { tx.scanUniqueStringEligibility(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `nesting keeps the witness but local schema edits and reopened activations do not`() {
        createSchema()
        db.withStoreTx(failOnRollback = false) { tx ->
            val session = tx.activeYtdbSession()
            mockkObject(tx) {
                assertLookup(tx, BASE, "missing", false, null)
                val outer = session.activeTransaction
                val nested = session.begin()
                assertSame(outer, nested)
                assertLookup(tx, BASE, "missing", true, null)
                nested.commit()
                assertScans(tx, 1)

                session.schema.getClass(BASE)!!.createProperty("localOnly", PropertyType.STRING)
                assertNull(tx.tryFirstByUniqueString(BASE, KEY, "missing"))
                assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                assertScans(tx, 1)

                tx.revert()
                assertLookup(tx, BASE, "missing", true, null)
                tx.flush()
                assertLookup(tx, BASE, "missing", false, null)
                assertScans(tx, 3)

                val graphTx = db.provider.graph.tx()
                val commitFailure = IllegalStateException("commit failed")
                mockkObject(graphTx) {
                    every { graphTx.commit() } throws commitFailure
                    assertSame(commitFailure, assertFailsWith<IllegalStateException> { tx.flush() })
                    assertTrue(!tx.isFinished)
                }
                assertLookup(tx, BASE, "missing", true, null)
                assertScans(tx, 4)

                val failure = IllegalStateException("open failed")
                mockkObject(graphTx) {
                    every { graphTx.open() } throws failure
                    assertSame(failure, assertFailsWith<IllegalStateException> { tx.flush() })
                    assertTrue(tx.isFinished)
                }
                // The next activation starts without the failed transaction's witness.
                val replacement = db.store.beginTransaction() as YTDBStoreTransactionImpl
                try {
                    mockkObject(replacement) {
                        assertLookup(replacement, BASE, "missing", true, null)
                        assertScans(replacement, 1)
                    }
                } finally {
                    replacement.abort()
                }
            }
        }
    }

    @Test
    fun `failed flush discards a witness seeded by the graph read-write callback`() {
        createSchema()
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val frontend = session.activeTransaction
            val graphTx = db.provider.graph.tx()
            val failure = IllegalStateException("read-write callback failed")
            mockkObject(tx) {
                graphTx.onReadWrite {
                    assertSame(frontend, session.activeTransaction)
                    assertLookup(tx, BASE, "missing", false, null)
                    assertLookup(tx, BASE, "missing", true, null)
                    assertScans(tx, 1)
                    throw failure
                }
                try {
                    assertSame(failure, assertFailsWith<IllegalStateException> { tx.flush() })
                    assertSame(frontend, session.activeTransaction)
                    assertScans(tx, 1)
                } finally {
                    graphTx.onReadWrite(Transaction.READ_WRITE_BEHAVIOR.AUTO)
                }
                assertLookup(tx, BASE, "missing", true, null)
                assertLookup(tx, BASE, "missing", false, null)
                assertScans(tx, 2)
            }
        }
    }

    @Test
    fun `warm probe rejects record-only and index-only writes before scanning or planning`() {
        createSchema()
        val hit = db.withStoreTx { tx -> create(tx, BASE, "key", "base").id }
        for (recordOnly in listOf(true, false)) {
            db.withStoreTx(failOnRollback = false) { tx ->
                val session = tx.activeYtdbSession()
                val frontend = session.activeTransaction
                val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
                mockkObject(tx, statement) {
                    assertLookup(tx, BASE, "key", false, hit)
                    assertLookup(tx, BASE, "key", true, hit)
                    assertScans(tx, 1)
                    clearMocks(statement, answers = false)
                    if (recordOnly) {
                        tx.newVertex(PLAIN).property(KEY, "pending")
                    } else {
                        val index = session.sharedContext.indexManager.getIndex(session, INDEX)
                        frontend.addIndexEntry(index, INDEX, OPERATION.REMOVE, "unused", null)
                    }
                    assertEquals(recordOnly, frontend.recordOperationsCount > 0)
                    assertEquals(!recordOnly, frontend.indexOperations.isNotEmpty())
                    assertNull(tx.probeUniqueString(BASE, KEY, "key"))
                    verify(exactly = 0) { statement.createExecutionPlan(any(), false) }
                    assertLookup(tx, BASE, "key", false, hit)
                    assertScans(tx, 1)
                }
                tx.abort()
            }
        }
    }

    @Test
    fun `suspension does not transfer a witness and resume scans after the selected index is removed`() {
        createSchema()
        // Transactional index builds require an empty source collection.
        db.withStoreTx { outer ->
            val session = outer.activeYtdbSession()
            val manager = session.sharedContext.indexManager
            mockkObject(outer) {
                assertLookup(outer, CHILD, "key", false, null)
                db.store.withSuspendedTransaction {
                    db.withStoreTx { inner ->
                        mockkObject(inner) {
                            assertLookup(inner, CHILD, "key", true, null)
                            assertScans(inner, 1)
                        }
                    }
                    db.withTxSession { ddl -> manager.dropIndex(ddl, INDEX) }
                }
                assertNull(outer.probeUniqueString(CHILD, KEY, "key"))
                assertNull(outer.tryFirstByUniqueString(CHILD, KEY, "key"))
                assertScans(outer, 3)

                for (name in listOf(INDEX, "${INDEX}_alternate")) {
                    db.store.withSuspendedTransaction {
                        db.withTxSession { ddl ->
                            if (name != INDEX) manager.dropIndex(ddl, INDEX)
                            ddl.schema.getClass(BASE)!!.createIndex(name, SchemaClass.INDEX_TYPE.UNIQUE, KEY)
                        }
                    }
                    assertLookup(outer, CHILD, "key", true, null)
                    assertLookup(outer, CHILD, "missing", false, null)
                }
                assertScans(outer, 5)
            }
        }
    }

    @Test
    fun `loss of only the saved property membership rescans and reuses the eligible alternative`() {
        createSchema()
        val alternate = "${INDEX}_alternate"
        db.withTxSession { session ->
            session.schema.getClass(BASE)!!.createIndex(alternate, SchemaClass.INDEX_TYPE.UNIQUE, KEY)
        }
        val hit = db.withStoreTx { tx -> create(tx, CHILD, "key", "child").id }
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val manager = session.sharedContext.indexManager
            val schema = session.metadata.immutableSchemaSnapshot!!
            val child = schema.getClassInternal(CHILD)!!
            val indexes = child.getInvolvedIndexesInternal(session, KEY).toList()
            assertEquals(2, indexes.size)
            val saved = indexes.first() as IndexUnique
            val other = indexes.last()
            val engine = saved.engineSnapshot()
            mockkObject(tx) {
                assertLookup(tx, CHILD, "key", false, hit)
                assertLookup(tx, CHILD, "missing", true, null)
                assertScans(tx, 1)

                // Change only the committed bucket. The public removal path also refreshes schema.
                @Suppress("UNCHECKED_CAST")
                val registry = field(IndexManagerAbstract::class.java, manager, "classPropertyIndex")
                    as MutableMap<String, Map<MultiKey, Set<Index>>>
                val original = registry.getValue(BASE)
                val property = MultiKey(listOf(KEY))
                assertEquals(setOf(saved, other), original[property])
                try {
                    registry[BASE] = original + (property to setOf(other))
                    assertNull(session.txSchemaState)
                    assertSame(schema, session.metadata.immutableSchemaSnapshot)
                    assertSame(saved, manager.getIndex(session, saved.name))
                    assertEquals(engine, saved.engineSnapshot())
                    assertSame(engine.engineReference(), session.storage.getIndexEngineReference(engine.engineIdentifier()))
                    assertEquals(listOf(other), child.getInvolvedIndexesInternal(session, KEY).toList())

                    assertLookup(tx, CHILD, "key", true, hit)
                    assertScans(tx, 2)
                    assertLookup(tx, CHILD, "missing", false, null)
                    assertLookup(tx, CHILD, "key", false, hit)
                    assertScans(tx, 2)
                } finally {
                    registry[BASE] = original
                }
            }
        }
    }

    @Test
    fun `an eligible scan with no live engine can still reach the plan check but cannot seed`() {
        createSchema()
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val manager = session.sharedContext.indexManager
            val index = manager.getIndex(session, INDEX) as IndexUnique
            val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
            val plan = mockk<InternalExecutionPlan>(relaxed = true)
            val slot = EngineSlot(session.storage, index)
            mockkObject(tx, statement) {
                every { statement.createExecutionPlan(any(), false) } returns plan
                every { plan.hasTopLevelIndexFetch() } returns false
                try {
                    slot.set(null)
                    assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                    assertScans(tx, 1)
                    Thread.currentThread().interrupt()
                    try {
                        slot.restore()
                        assertTrue(Thread.currentThread().isInterrupted)
                    } finally {
                        Thread.interrupted()
                    }
                    assertSame(slot.original, session.storage.getIndexEngine(slot.saved.engineIdentifier()))
                    assertEquals(slot.saved, index.engineSnapshot())
                    assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                    assertScans(tx, 2)
                    assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                    assertScans(tx, 2)
                    verify(exactly = 3) { plan.close() }
                    verify(exactly = 0) { plan.start() }
                } finally {
                    slot.restore()
                }
            }
        }
    }

    @Test
    fun `storage migration prevents proof without vetoing scans or swallowing their errors`() {
        createSchema()
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val storage = session.storage
            val index = session.sharedContext.indexManager.getIndex(session, INDEX) as IndexUnique
            val engine = index.engineSnapshot()
            val status = AbstractStorage::class.java.getDeclaredField("status").apply { isAccessible = true }
            val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
            val entityClass = session.metadata.immutableSchemaSnapshot!!.getClassInternal(BASE)!!
            val plan = mockk<InternalExecutionPlan>(relaxed = true)
            val scanFailure = IllegalStateException("involved-index scan failed")
            mockkObject(tx, statement) {
                every { statement.createExecutionPlan(any(), false) } returns plan
                every { plan.hasTopLevelIndexFetch() } returns false
                assertEquals(Storage.STATUS.OPEN, storage.status)
                try {
                    status.set(storage, Storage.STATUS.MIGRATION)
                    // Exercise the old API's status check without its outer logging wrapper.
                    val readLock = storageLock(storage).readLock()
                    readLock.lock()
                    try {
                        assertFailsWith<StorageException> { storage.getIndexEngineWithStateLock(engine.engineIdentifier()) }
                    } finally {
                        readLock.unlock()
                    }
                    assertSame(engine.engineReference(), storage.getIndexEngineReference(engine.engineIdentifier()))
                    assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                    assertScans(tx, 1)

                    status.set(storage, Storage.STATUS.OPEN)
                    assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                    assertScans(tx, 2)
                    assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                    assertScans(tx, 2)

                    status.set(storage, Storage.STATUS.MIGRATION)
                    assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                    assertScans(tx, 3)
                    mockkObject(entityClass) {
                        every { entityClass.getInvolvedIndexesInternal(session, KEY) } throws scanFailure
                        assertSame(scanFailure, assertFailsWith<IllegalStateException> {
                            tx.probeUniqueString(BASE, KEY, "missing")
                        })
                    }
                    assertScans(tx, 4)
                    verify(exactly = 4) { plan.hasTopLevelIndexFetch() }
                    verify(exactly = 4) { plan.close() }
                    verify(exactly = 0) { plan.start() }
                } finally {
                    status.set(storage, Storage.STATUS.OPEN)
                }
            }
        }
    }

    @Test
    fun `engine reference getter failures propagate on warm and cold proof`() {
        createSchema()
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val index = session.sharedContext.indexManager.getIndex(session, INDEX) as IndexUnique
            val slot = EngineSlot(session.storage, index)
            val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
            val plan = mockk<InternalExecutionPlan>(relaxed = true)
            val failure = IllegalStateException(
                "reference read failed", InvalidIndexEngineIdException("delegate unavailable"),
            )
            mockkObject(tx, statement) {
                every { statement.createExecutionPlan(any(), false) } returns plan
                every { plan.hasTopLevelIndexFetch() } returns false
                assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                assertScans(tx, 1)
                mockkObject(slot.original) {
                    every { slot.original.engineReference } throws failure
                    assertSame(slot.original, session.storage.getIndexEngine(slot.saved.engineIdentifier()))

                    val warm = runCatching { tx.probeUniqueString(BASE, KEY, "missing") }
                    verify(atLeast = 1) { slot.original.engineReference }
                    assertSame(failure, warm.exceptionOrNull(), "Warm probe outcome: $warm")
                    assertScans(tx, 1)

                    val cold = runCatching { tx.probeUniqueString(BASE, KEY, "missing") }
                    assertSame(failure, cold.exceptionOrNull(), "Cold probe outcome: $cold")
                    assertScans(tx, 2)
                }
                verify(exactly = 1) { statement.createExecutionPlan(any(), false) }
                verify(exactly = 1) { plan.hasTopLevelIndexFetch() }
                verify(exactly = 1) { plan.close() }
                verify(exactly = 0) { plan.start() }
            }
        }
    }

    @Test
    fun `missing and replaced live engines defer to the scan despite unchanged index evidence`() {
        createSchema()
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val manager = session.sharedContext.indexManager
            val index = manager.getIndex(session, INDEX) as IndexUnique
            val entityClass = session.metadata.immutableSchemaSnapshot!!.getClassInternal(BASE)!!
            val slot = EngineSlot(session.storage, index)
            val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
            for (engine in listOf(null, slot.replacement())) {
                mockkObject(entityClass, statement) {
                    assertLookup(tx, BASE, "missing", true, null)
                    clearMocks(statement, answers = false)
                    every { entityClass.getInvolvedIndexesInternal(session, KEY) } returns emptySet()
                    try {
                        slot.set(engine)
                        assertEquals(slot.saved, index.engineSnapshot())
                        assertNull(tx.probeUniqueString(BASE, KEY, "missing"))
                        verify(exactly = 2) { entityClass.getInvolvedIndexesInternal(session, KEY) }
                        verify(exactly = 0) { statement.createExecutionPlan(any(), false) }
                    } finally {
                        slot.restore()
                    }
                }
            }
        }
    }

    @Test
    fun `warm reader waits on the saved index and rescans after an overlapping generation change`() {
        createSchema()
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val manager = session.sharedContext.indexManager
            val index = manager.getIndex(session, INDEX) as IndexUnique
            val entityClass = session.metadata.immutableSchemaSnapshot!!.getClassInternal(BASE)!!
            val slot = EngineSlot(session.storage, index)
            val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
            val lock = field(IndexAbstract::class.java, index, "rwLock") as ReentrantReadWriteLock
            val replacement = slot.replacement()
            val reader = Thread.currentThread()
            val locked = CountDownLatch(1)
            val writer = FutureTask {
                assertTrue(lock.writeLock().tryLock(10, TimeUnit.SECONDS))
                try {
                    locked.countDown()
                    awaitQueuedReader(lock, reader)
                    slot.set(replacement)
                } finally {
                    lock.writeLock().unlock()
                }
            }
            mockkObject(entityClass, statement) {
                assertLookup(tx, BASE, "missing", true, null)
                clearMocks(statement, answers = false)
                every { entityClass.getInvolvedIndexesInternal(session, KEY) } answers {
                    assertSame(replacement, session.storage.getIndexEngine(slot.saved.engineIdentifier()))
                    assertEquals(slot.saved, index.engineSnapshot())
                    emptySet()
                }
                val worker = thread(name = "index-generation-writer") { writer.run() }
                try {
                    assertTrue(locked.await(10, TimeUnit.SECONDS))
                    val lookup = tx.probeUniqueString(BASE, KEY, "missing")
                    writer.get(12, TimeUnit.SECONDS)
                    assertNull(lookup)
                    verify(exactly = 2) { entityClass.getInvolvedIndexesInternal(session, KEY) }
                    verify(exactly = 0) { statement.createExecutionPlan(any(), false) }
                } finally {
                    joinPreservingInterrupt(worker) { slot.set(slot.original) }
                }
            }
        }
    }

    @Test
    fun `a real rebuild overlaps the saved-index wait and eligibility reuse resumes`() {
        createSchema()
        val hit = db.withStoreTx { tx -> create(tx, BASE, "key", "base").id }
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val index = session.sharedContext.indexManager.getIndex(session, INDEX) as IndexUnique
            val saved = index.engineSnapshot()
            val lock = field(IndexAbstract::class.java, index, "rwLock") as ReentrantReadWriteLock
            val reader = Thread.currentThread()
            val locked = CountDownLatch(1)
            val writer = FutureTask {
                db.withSession { rebuildSession ->
                    assertTrue(lock.writeLock().tryLock(10, TimeUnit.SECONDS))
                    try {
                        locked.countDown()
                        awaitQueuedReader(lock, reader)
                        // Fail with a deadline if the waiting reader retained a storage read lock.
                        val stateWrite = storageLock(rebuildSession.storage).writeLock()
                        assertTrue(stateWrite.tryLock(10, TimeUnit.SECONDS), "Storage write lock is blocked")
                        stateWrite.unlock()
                        index.rebuild(rebuildSession, object : ProgressListener {
                            override fun onBegin(task: Any, total: Long, metadata: Any) {
                                // The replacement has been published. Do not extend the exclusive
                                // section over fill, where the core takes only a shared lock.
                                lock.writeLock().unlock()
                            }

                            override fun onProgress(task: Any, counter: Long, percent: Float) = true
                            override fun onCompletition(session: DatabaseSessionEmbedded, task: Any, succeed: Boolean) = Unit
                        })
                    } finally {
                        if (lock.isWriteLockedByCurrentThread) lock.writeLock().unlock()
                    }
                }
            }
            mockkObject(tx) {
                assertLookup(tx, BASE, "key", false, hit)
                assertScans(tx, 1)
                val statement = SQLEngine.parse(probeSql(BASE), session) as SQLSelectStatement
                val plan = mockk<InternalExecutionPlan>(relaxed = true)
                // Observe admission by the real scan, not row visibility during fill.
                mockkObject(statement) {
                    every { statement.createExecutionPlan(any(), false) } returns plan
                    every { plan.hasTopLevelIndexFetch() } returns false
                    val worker = thread(name = "index-rebuild-writer") { writer.run() }
                    try {
                        assertTrue(locked.await(10, TimeUnit.SECONDS))
                        assertNull(tx.probeUniqueString(BASE, KEY, "key"))
                        verify(exactly = 1) { plan.close() }
                        verify(exactly = 0) { plan.start() }
                        assertScans(tx, 2)
                        assertEquals(1L, writer.get(12, TimeUnit.SECONDS))
                        assertNotSame(saved.engineReference(), index.engineSnapshot().engineReference())
                    } finally {
                        joinPreservingInterrupt(worker)
                    }
                }
            }
        }
        db.withStoreTx { tx ->
            mockkObject(tx) {
                assertLookup(tx, BASE, "key", true, hit)
                assertLookup(tx, BASE, "key", false, hit)
                assertLookup(tx, BASE, "missing", true, null)
                assertScans(tx, 1)
            }
        }
    }

    private fun awaitQueuedReader(lock: ReentrantReadWriteLock, reader: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!lock.hasQueuedThread(reader) && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue(lock.hasQueuedThread(reader), "Warm reader did not wait on the selected index")
    }

    private fun joinPreservingInterrupt(worker: Thread, afterJoin: () -> Unit = {}) {
        finishPreservingInterrupt {
            worker.join()
            afterJoin()
        }
    }

    private class EngineSlot(private val storage: AbstractStorage, index: IndexUnique) {
        val saved = index.engineSnapshot()
        private val slot = saved.engineReference()!!.slot()
        // Use the real registry and restore its original entry before closing the fixture.
        @Suppress("UNCHECKED_CAST")
        private val engines = field(AbstractStorage::class.java, storage, "indexEngines") as MutableList<BaseIndexEngine?>
        private val lock = storageLock(storage)
        val original = engines[slot] as BTreeSingleValueIndexEngine

        fun replacement() = BTreeSingleValueIndexEngine(slot, original.fileBaseId, original.name, storage, 4)

        fun restore() = finishPreservingInterrupt { set(original) }

        fun set(engine: BaseIndexEngine?) {
            assertTrue(lock.writeLock().tryLock(10, TimeUnit.SECONDS), "Storage write lock is blocked")
            try {
                engines[slot] = engine
            } finally {
                lock.writeLock().unlock()
            }
        }
    }

    @Test
    fun `first keeps the full equality predicate for a shortened index key`() {
        createSchema()
        val prefix = db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val index = (session.schema.getClass(BASE) as SchemaClassInternal).getClassIndex(session, INDEX)!!
            "x".repeat(index.keyPrefixLength().also { check(it > 0) })
        }
        db.withStoreTx { tx -> create(tx, CHILD, "${prefix}a", "child") }
        db.withStoreTx { tx ->
            assertFirst(tx, BASE, "${prefix}A", "child")
            assertFirst(tx, BASE, "${prefix}b", null)
            assertFirst(tx, BASE, prefix, null)
        }
    }

    @Test
    fun `first processes pending inserts renames and deletes`() {
        createSchema()
        val committed = db.withStoreTx { tx -> create(tx, CHILD, "old", "child").id }
        db.withStoreTx { tx ->
            create(tx, CHILD, "inserted", "new")
            assertFirst(tx, CHILD, "inserted", "new")
            tx.getEntity(committed).setProperty(KEY, "renamed")
            assertFirst(tx, BASE, "old", null)
            assertFirst(tx, BASE, "renamed", "child")
            tx.deleteEntity(committed)
            assertFirst(tx, BASE, "renamed", null)
        }
    }

    @Test
    fun `first sees a pending insert under a key previously indexed for a sibling`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, SIBLING, "shared", "sibling") }
        db.withStoreTx(failOnRollback = false) { tx ->
            create(tx, CHILD, "shared", "child")
            assertFirst(tx, CHILD, "shared", "child")
            tx.abort()
        }
    }

    @Test
    fun `first keeps Gremlin for an exact session default and pending schema edits`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, CHILD, "child", "child") }
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val config = session.configuration!!
            val flag = GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT
            val original = config.getValueAsBoolean(flag)
            try {
                config.setValue(flag, false)
                assertFirst(tx, BASE, "child", null, direct = false)
            } finally {
                config.setValue(flag, original)
            }
            session.schema.getClass(BASE)!!.createProperty("extra", PropertyType.STRING)
            assertFirst(tx, BASE, "child", "child", direct = false)
        }
    }

    @Test
    fun `startup failure propagates without rolling back the transaction`() {
        assumeTrue("The direct lookup requires diagnostics to be off", diagnosticsOff)
        createSchema()
        db.withStoreTx(failOnRollback = false) { tx ->
            val session = tx.activeYtdbSession()
            val failure = IllegalStateException("pending callback failed")
            val hook = object : RecordHook {
                override fun onTrigger(type: RecordHook.TYPE, record: DBRecord) {
                    if (type == RecordHook.TYPE.BEFORE_CREATE) throw failure
                }
            }
            session.registerHook(hook)
            try {
                create(tx, CHILD, "pending", "child")
                mockkObject(tx) {
                    assertSame(failure, assertFailsWith<IllegalStateException> { query(tx, BASE, "pending").first })
                    verify(exactly = 0) { tx.g() }
                }
                assertTrue(session.isTxActive)
                assertTrue(session.activeQueries.isEmpty())
            } finally {
                session.unregisterHook(hook)
                tx.abort()
            }
        }
    }

    @Test
    fun `failure after startup closes the real stream and plan without retrying`() {
        assumeTrue("The direct lookup requires diagnostics to be off", diagnosticsOff)
        createSchema()
        db.withStoreTx { tx -> create(tx, CHILD, "key", "child") }
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val failure = IllegalStateException("result failed")
            var stream: ExecutionStream? = null
            var plan: InternalExecutionPlan? = null
            try {
                mockkObject(tx, session) {
                    every { session.queryStarted(any(), any()) } answers {
                        val rows = secondArg<LocalResultSet>()
                        plan = rows.internalExecutionPlan.also { mockkObject(it) }
                        stream = (LocalResultSet::class.java.getDeclaredField("stream").apply { isAccessible = true }
                            .get(rows) as ExecutionStream).also { mockkObject(it) }
                        every { stream!!.hasNext(any()) } throws failure
                        callOriginal()
                    }
                    assertSame(failure, assertFailsWith<IllegalStateException> { query(tx, BASE, "key").first })
                    verify(exactly = 1) { stream!!.close(any()) }
                    verify(exactly = 1) { plan!!.close() }
                    verify(exactly = 0) { tx.g() }
                    assertTrue(session.activeQueries.isEmpty())
                }
            } finally {
                stream?.let { unmockkObject(it) }
                plan?.let { unmockkObject(it) }
            }
        }
    }
}
