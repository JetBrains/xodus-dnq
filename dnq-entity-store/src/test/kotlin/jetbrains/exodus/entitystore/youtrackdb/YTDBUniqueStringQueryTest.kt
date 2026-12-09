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
import com.jetbrains.youtrackdb.internal.core.command.CommandContext
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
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
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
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
