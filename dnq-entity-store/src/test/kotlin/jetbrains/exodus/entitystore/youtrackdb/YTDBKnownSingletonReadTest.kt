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
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMetricsListener
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal
import com.jetbrains.youtrackdb.internal.core.sql.executor.cache.CachedEntry
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.verify
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterableImpl
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YTDBKnownSingletonReadTest {
    @Rule
    @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false)

    private val property = YTDBEntityIterableImpl.DIRECT_CLASS_FIRST_PROPERTY
    private val single = "KnownSingleton"
    private val empty = "EmptySingleton"
    private val multiple = "NonSingleton"
    private val parent = "PolymorphicSingleton"
    private val child = "SingletonSubtype"
    private var oldProperty: String? = null
    private var oldOrdinaryDirectReads: String? = null
    private var oldScan = false
    private var oldCollector = false

    @Before
    fun prepare() {
        oldProperty = System.getProperty(property)
        oldOrdinaryDirectReads = System.getProperty(DirectReads.PROPERTY)
        oldScan = FullScanDetection.testMode
        oldCollector = GremlinQueryCollector.setEnabledForTests(false)
        FullScanDetection.disable()
        System.setProperty(DirectReads.PROPERTY, "true")
        System.clearProperty(property)
        db.withTxSession { session ->
            listOf(single, empty, multiple).forEach { session.createVertexClassWithClassId(it) }
            val base = session.createVertexClassWithClassId(parent)
            session.createVertexClassWithClassId(child).addSuperClass(base)
        }
        db.withStoreTx { tx ->
            tx.newEntity(single)
            tx.newEntity(multiple, 1).setProperty("tag", "low")
            tx.newEntity(multiple, 2).setProperty("tag", "high")
            tx.newEntity(child)
        }
    }

    @After
    fun restore() {
        if (oldProperty == null) System.clearProperty(property) else System.setProperty(property, oldProperty)
        if (oldOrdinaryDirectReads == null) System.clearProperty(DirectReads.PROPERTY)
        else System.setProperty(DirectReads.PROPERTY, oldOrdinaryDirectReads)
        if (oldScan) FullScanDetection.enableForTests() else FullScanDetection.disable()
        GremlinQueryCollector.setEnabledForTests(oldCollector)
    }

    @Test
    fun `with no flag a single row matches Gremlin and opens no traversal or retained cursor`() {
        db.withStoreTx { tx ->
            val query = tx.getAll(single, true)
            val expected = query.traversal().limit(1).use { it.next().id() }
            val session = tx.activeYtdbSession()
            val initial = session.activeQueries.size
            mockkObject(tx) {
                every { tx.g() } throws AssertionError("Expected direct class read")
                val first = assertNotNull(query.first as? YTDBVertexEntity)
                assertEquals(expected, first.vertex.id())
                verify(exactly = 0) { tx.g() }
            }
            assertEquals(initial, session.activeQueries.size)
        }
    }

    @Test
    fun `metrics listener receives one completion for singleton first`() {
        db.withStoreTx { tx ->
            val graphTx = (tx.g().graph as YTDBGraphInternal).tx()
            var completions = 0
            val listener = object : QueryMetricsListener {
                override fun queryFinished(
                    details: QueryMetricsListener.QueryDetails,
                    startedAtMillis: Long,
                    executionTimeNanos: Long,
                ) {
                    completions++
                }
            }
            graphTx.withQueryMonitoringMode(QueryMonitoringMode.LIGHTWEIGHT).withQueryListener(listener)
            try {
                assertNotNull(tx.getAll(single, true).first)
            } finally {
                graphTx.withQueryListener(QueryMetricsListener.NO_OP)
            }
            assertEquals(1, completions, "Singleton traversal must report one query completion")
        }
    }

    @Test
    fun `direct singleton first closes cached execution before transaction end`() {
        val flag = GlobalConfiguration.QUERY_TX_RESULT_CACHE_ENABLED
        val previous = flag.getValueAsBoolean()
        flag.setValue(true)
        try {
            db.withStoreTx { tx ->
                val session = tx.activeYtdbSession()
                val cache = assertNotNull((session.activeTransaction as FrontendTransactionImpl).queryResultCache)
                assertNotNull(tx.getAll(single, true).first)
                assertTrue(session.isTxActive)
                val field = cache.javaClass.getDeclaredField("entries").apply { isAccessible = true }
                val entry = (field.get(cache) as Map<*, *>).values.single() as CachedEntry
                assertNull(entry.stream, "Cached stream must close before transaction end")
                assertNull(entry.plan, "Cached plan must close before transaction end")
                assertTrue(entry.isExhausted, "The cached LIMIT 1 result must be exhausted")
            }
        } finally {
            flag.setValue(previous)
        }
    }

    @Test
    fun `empty multirow and polymorphic class extents complete with one query and no traversal`() {
        db.withStoreTx { tx ->
            for ((type, size) in listOf(empty to 0, multiple to 2, parent to 1, child to 1)) {
                val query = tx.getAll(type, true)
                val eligible = query.traversal().use { it.toList().map { vertex -> vertex.id() }.toSet() }
                assertEquals(size, eligible.size, type)
                val session = tx.activeYtdbSession()
                val initial = session.activeQueries.size
                mockkObject(tx, session) {
                    every { tx.g() } throws AssertionError("Expected direct class read")
                    val sql = "SELECT FROM `$type` LIMIT 1"
                    every { session.query(eq(sql), any<Map<String, Any>>()) } answers { callOriginal() }
                    val first = (query.first as? YTDBVertexEntity)?.vertex?.id()
                    if (eligible.isEmpty()) assertNull(first) else assertTrue(first in eligible, type)
                    verify(exactly = 1) { session.query(eq(sql), any<Map<String, Any>>()) }
                    verify(exactly = 0) { tx.g() }
                }
                assertEquals(initial, session.activeQueries.size)
            }
        }
    }

    @Test
    fun `explicit false uses Gremlin instead of the direct class query`() {
        System.setProperty(property, "false")
        db.withStoreTx { tx ->
            val query = tx.getAll(multiple, true)
            val expected = query.traversal().limit(1).use { it.next().id() }
            val session = tx.activeYtdbSession()
            mockkObject(tx, session) {
                every { tx.g() } answers { callOriginal() }
                val sql = "SELECT FROM `$multiple` LIMIT 1"
                every { session.query(eq(sql), any<Map<String, Any>>()) } throws AssertionError("Opt-out must skip direct query")
                assertEquals(expected, (query.first as? YTDBVertexEntity)?.vertex?.id())
                verify(exactly = 1) { tx.g() }
            }
        }
    }

    @Test
    fun `sorted filtered and exact class queries do not use the unordered shortcut`() {
        db.withStoreTx { tx ->
            val root = GremlinQuery.all.then(GremlinBlock.HasLabel(multiple))
            val sorted = YTDBEntityIterable.query(
                tx.getStore(), root.then(GremlinBlock.LocalIdAsc).then(GremlinBlock.Reverse)
            )
            val filtered = YTDBEntityIterable.where(multiple, tx.getStore(), GremlinBlock.PropEqual("tag", "high"))
            mockkObject(tx) {
                every { tx.g() } answers { callOriginal() }
                assertEquals("high", sorted.first?.getProperty("tag"))
                assertEquals("high", filtered.first?.getProperty("tag"))
                assertNull(tx.getAll(parent, false).first)
                verify(exactly = 3) { tx.g() }
            }
        }
    }

    @Test
    fun `pending insert and delete keep the transaction visible Gremlin result`() {
        db.withStoreTx(failOnRollback = false) { tx ->
            val existing = assertNotNull(tx.getAll(single, true).first)
            existing.delete()
            val replacement = tx.newEntity(single)
            assertNull(tx.readFirstFromClass(single))
            mockkObject(tx) {
                every { tx.g() } answers { callOriginal() }
                assertEquals(replacement.id, tx.getAll(single, true).first?.id)
                verify(exactly = 1) { tx.g() }
            }
            tx.abort()
        }
    }
}
