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
import com.jetbrains.youtrackdb.api.gremlin.YTDBGraphTraversalSource
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertex
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.step.YTDBMatchPlanStep
import com.jetbrains.youtrackdb.internal.core.gremlin.translator.strategy.GremlinPlanCache
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import io.mockk.mockkObject
import io.mockk.verify
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.apache.tinkerpop.gremlin.process.traversal.TraversalSource
import org.apache.tinkerpop.gremlin.process.traversal.step.map.GraphStep
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversal
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies
import org.apache.tinkerpop.gremlin.structure.Vertex
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.util.function.BiConsumer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(Parameterized::class)
class YTDBDirectVertexLoadTest(private val match: Boolean) {
    companion object {
        private const val LABEL = "DirectLoadVertex"
        private const val EDGE = "DirectLoadEdge"

        @JvmStatic
        @Parameterized.Parameters(name = "MATCH={0}")
        fun modes() = listOf(true, false)
    }

    @Rule
    @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false)

    private fun createSchema() {
        db.withTxSession { session ->
            session.createVertexClassWithClassId(LABEL)
            session.schema.createEdgeClass(EDGE)
        }
    }

    private fun <R> inTx(action: (YTDBStoreTransactionImpl) -> R): R = db.withStoreTx { tx ->
        val configuration = tx.activeYtdbSession().configuration!!
        val flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED
        val previous = configuration.getValueAsBoolean(flag)
        try {
            configuration.setValue(flag, match)
            action(tx)
        } finally {
            configuration.setValue(flag, previous)
        }
    }

    private fun createVertex(tx: YTDBStoreTransactionImpl) =
        tx.newEntity(LABEL).apply { setProperty("name", "vertex") }

    private fun shape(vertex: Vertex?) = vertex?.let { Triple(it.id(), it.label(), it.value<String>("name")) }

    private fun withLoadObservers(
        tx: YTDBStoreTransactionImpl,
        check: (GremlinPlanCache, () -> Int) -> Unit
    ) {
        val cache = GremlinPlanCache.instance(tx.activeYtdbSession())
        val hook = GremlinPlanCache::class.java.getDeclaredField("beforeUncachedPlanning")
            .apply { isAccessible = true }
        val previous = hook.get(cache)
        var plansBuilt = 0
        try {
            hook.set(cache, BiConsumer<Any, Any> { _, _ -> plansBuilt++ })
            mockkObject(db.provider.graph) {
                mockkObject(tx) {
                    check(cache) { plansBuilt }
                }
            }
        } finally {
            hook.set(cache, previous)
        }
    }

    private fun assertLoad(tx: YTDBStoreTransactionImpl, rid: RID, expectedName: String?, compareTraversal: Boolean = true) {
        val expected = expectedName?.let { Triple(rid, LABEL, it) }
        if (compareTraversal) {
            val reference = tx.g().V(rid).use { it.tryNext().orElse(null) as YTDBVertex? }
            assertEquals(expected, shape(reference), "Gremlin reference")
        }

        val graph = db.provider.graph
        withLoadObservers(tx) { cache, plansBuilt ->
            val hits = cache.translationHits
            val misses = cache.translationMisses
            assertEquals(expected, shape(tx.loadVertexOrNull(rid)), "Direct load")

            // Observe traversal factories, Graph.vertices and MATCH translation, not every possible Gremlin path.
            verify(exactly = 0) { tx.g() }
            verify(exactly = 0) { graph.traversal() }
            verify(exactly = 0) { graph.traversal<TraversalSource>(any()) }
            verify(exactly = 0) { graph.vertices(*anyVararg()) }
            assertEquals(hits, cache.translationHits, "MATCH translation hits")
            assertEquals(misses, cache.translationMisses, "MATCH translation misses")
            assertEquals(0, plansBuilt(), "Uncached MATCH plans")
        }
    }

    @Test
    fun `observers detect native RID lookups and MATCH planning`() {
        createSchema()
        val (startId, neighborId) = inTx { tx ->
            val start = createVertex(tx)
            val neighbor = createVertex(tx)
            neighbor.vertex.addEdge(EDGE, start.vertex)
            (start.id as YTDBEntityId) to (neighbor.id as YTDBEntityId)
        }
        val rid = startId.asOId()
        val expected = Triple(rid, LABEL, "vertex")
        val graph = db.provider.graph

        inTx { tx ->
            withLoadObservers(tx) { cache, plansBuilt ->
                cache.invalidate()
                val hits = cache.translationHits
                val misses = cache.translationMisses

                DefaultTraversal<Vertex, Vertex>(graph).use { traversal ->
                    traversal.strategies = DefaultTraversalStrategies()
                    traversal.addStep(GraphStep<Vertex, Vertex>(traversal, Vertex::class.java, true, rid))
                    assertEquals(expected, shape(traversal.tryNext().orElseThrow()), "Stock Gremlin control")
                }
                verify(exactly = 1) { graph.vertices(*anyVararg()) }
                verify(exactly = 0) { tx.g() }
                verify(exactly = 0) { graph.traversal() }
                verify(exactly = 0) { graph.traversal<TraversalSource>(any()) }
                assertEquals(hits, cache.translationHits)
                assertEquals(misses, cache.translationMisses)
                assertEquals(0, plansBuilt())

                graph.traversal(YTDBGraphTraversalSource::class.java).use { }
                verify(exactly = 1) { graph.traversal<TraversalSource>(any()) }

                if (match) {
                    fun assertMatchWalk() {
                        tx.g().V(rid).hasLabel(LABEL).`in`(EDGE).hasLabel(LABEL).use { traversal ->
                            assertEquals(listOf(neighborId.asOId()), traversal.toList().map { it.id() })
                            assertTrue(traversal.asAdmin().steps.any { it is YTDBMatchPlanStep<*, *> })
                        }
                    }
                    assertMatchWalk()
                    assertEquals(1, plansBuilt(), "Cold MATCH walk")
                    assertEquals(misses + 1, cache.translationMisses)
                    assertEquals(hits, cache.translationHits)

                    assertMatchWalk()
                    assertEquals(1, plansBuilt(), "Warm MATCH walk")
                    assertEquals(misses + 1, cache.translationMisses)
                    assertEquals(hits + 1, cache.translationHits)
                } else {
                    tx.g().V(rid).use {
                        assertEquals(expected, shape(it.tryNext().orElseThrow()), "Native YouTrackDB control")
                    }
                    verify(exactly = 2) { graph.vertices(*anyVararg()) }
                    assertEquals(hits, cache.translationHits)
                    assertEquals(misses, cache.translationMisses)
                    assertEquals(0, plansBuilt())
                }
                val sourceCalls = if (match) 2 else 1
                verify(exactly = sourceCalls) { tx.g() }
                verify(exactly = sourceCalls) { graph.traversal() }
            }
        }
    }

    @Test
    fun `loads a committed vertex`() {
        createSchema()
        val id = inTx { createVertex(it).id as YTDBEntityId }
        inTx { assertLoad(it, id.asOId(), "vertex") }
    }

    @Test
    fun `returns null for a missing record`() {
        createSchema()
        val id = inTx { createVertex(it).id as YTDBEntityId }
        inTx { it.deleteEntity(id) }
        inTx { assertLoad(it, id.asOId(), null) }
    }

    @Test
    fun `returns null for an invalid position`() {
        createSchema()
        val id = inTx { createVertex(it).id as YTDBEntityId }
        inTx { assertLoad(it, RecordId(id.asOId().collectionId, -1L), null) }
    }

    @Test
    fun `returns null for an edge RID`() {
        createSchema()
        val edge = inTx { tx ->
            createVertex(tx).vertex.addEdge(EDGE, createVertex(tx).vertex)
        }
        val rid = edge.id() as RID
        assertTrue(rid.isPersistent)
        inTx { assertLoad(it, rid, null, compareTraversal = match) }
    }

    @Test
    fun `loads a vertex created in this transaction`() {
        createSchema()
        inTx { tx ->
            val rid = (createVertex(tx).id as YTDBEntityId).asOId()
            assertFalse(rid.isPersistent)
            assertLoad(tx, rid, "vertex")
        }
    }

    @Test
    fun `returns null for a vertex deleted in this transaction`() {
        createSchema()
        val id = inTx { createVertex(it).id as YTDBEntityId }
        inTx { tx ->
            val rid = id.asOId()
            assertLoad(tx, rid, "vertex")
            tx.deleteEntity(id)
            assertLoad(tx, rid, null)
        }
    }

    @Test
    fun `returns null for a blob RID`() {
        val blob = inTx { it.newBlob(byteArrayOf(42)) }
        val rid = blob.identity
        assertTrue(rid.isPersistent)
        inTx { assertLoad(it, rid, null, compareTraversal = match) }
    }
}
