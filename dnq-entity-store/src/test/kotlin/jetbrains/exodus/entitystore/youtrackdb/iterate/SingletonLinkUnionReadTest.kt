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
package jetbrains.exodus.entitystore.youtrackdb.iterate

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexInternal
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.verify
import jetbrains.exodus.entitystore.youtrackdb.DirectReads
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.createVertexClassWithClassId
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingletonLinkUnionReadTest {
    @Rule
    @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false)

    @Test
    fun `union direct reads default on and either switch can disable them`() = withDirectReadsEnabled {
        withLinkedTargets { tx, source, targets, singleton ->
            val expected = (targets + singleton).map { it.id }.toSet()
            val cases = listOf(
                Triple("true", null, 0),
                Triple("true", "false", 1),
                Triple("true", "true", 0),
                Triple("false", null, 1),
                Triple("false", "true", 1),
            )
            for ((directReads, unionReads, traversals) in cases) {
                System.setProperty(DirectReads.PROPERTY, directReads)
                setProperty(SingletonLinkUnionRead.PROPERTY, unionReads)
                mockkObject(tx) {
                    every { tx.g() } answers { callOriginal() }
                    val iterator = tx.union(source, singleton).iterator()
                    val ids = try {
                        iterator.asSequence().map { it.id }.toList()
                    } finally {
                        iterator.dispose()
                    }
                    val flags = "direct reads = $directReads, union reads = $unionReads"
                    assertEquals(expected.size, ids.size, flags)
                    assertEquals(expected, ids.toSet(), flags)
                    verify(exactly = traversals) { tx.g() }
                }
            }
        }
    }

    @Test
    fun `first row leaves adjacency unread and disposal closes its cursor exactly once`() = withDirectReadsEnabled {
        setProperty(SingletonLinkUnionRead.PROPERTY, "true")
        withLinkedTargets { tx, source, targets, singleton ->
            val raw = (source.vertex as YTDBVertexInternal).rawEntity as VertexEntityImpl
            val cursor = CountingCursor(raw.getVertices(Direction.OUT, EDGE).iterator())
            val sourceRid = source.id.asOId()
            mockkObject(tx, raw) {
                // Pin the already-loaded record so the production lookup receives the observed adjacency.
                every { tx.loadVertexOrNull(sourceRid) } returns source.vertex
                every { raw.getVertices(Direction.OUT, EDGE) } returns Iterable { cursor }
                every { tx.g() } throws AssertionError("The direct read must not open Gremlin")
                val iterator = tx.union(source, singleton).iterator()
                try {
                    assertEquals(0, cursor.pulls)
                    assertTrue(iterator.hasNext())
                    assertTrue(iterator.nextId() in targets.map { it.id })
                    assertEquals(1, cursor.pulls)
                    assertEquals(0, cursor.closes)
                } finally {
                    iterator.dispose()
                }
                assertFalse(iterator.dispose())
                assertEquals(1, cursor.pulls, "disposal must not drain the remaining adjacency")
                assertEquals(1, cursor.closes)
            }
        }
    }

    private fun withLinkedTargets(block: (YTDBStoreTransactionImpl, YTDBVertexEntity, List<YTDBVertexEntity>, YTDBVertexEntity) -> Unit) {
        db.withTxSession { session ->
            session.createVertexClassWithClassId(SOURCE)
            session.createVertexClassWithClassId(TARGET)
            session.createEdgeClass(EDGE)
        }
        db.withStoreTx { tx ->
            val source = tx.newEntity(SOURCE, 0)
            val targets = List(4) { tx.newEntity(TARGET, it.toLong()) }
            targets.forEach { source.vertex.addEdge(EDGE, it.vertex) }
            block(tx, source, targets, tx.newEntity(TARGET, targets.size.toLong()))
        }
    }

    private fun YTDBStoreTransactionImpl.union(source: YTDBVertexEntity, singleton: YTDBVertexEntity) =
        YTDBVertexEntityIterable.outgoingQuery(this, source.id, LINK)
            .union(YTDBEntityIterable.single(getStore(), singleton.id))

    private fun withDirectReadsEnabled(block: () -> Unit) {
        val direct = System.getProperty(DirectReads.PROPERTY)
        val union = System.getProperty(SingletonLinkUnionRead.PROPERTY)
        val scan = FullScanDetection.testMode
        val collector = GremlinQueryCollector.setEnabledForTests(false)
        FullScanDetection.disable()
        try {
            System.setProperty(DirectReads.PROPERTY, "true")
            block()
        } finally {
            setProperty(DirectReads.PROPERTY, direct)
            setProperty(SingletonLinkUnionRead.PROPERTY, union)
            if (scan) FullScanDetection.enableForTests()
            GremlinQueryCollector.setEnabledForTests(collector)
        }
    }

    private fun setProperty(name: String, value: String?) {
        if (value == null) System.clearProperty(name) else System.setProperty(name, value)
    }

    private class CountingCursor(private val source: Iterator<Vertex>) : Iterator<Vertex>, AutoCloseable {
        var pulls = 0
            private set
        var closes = 0
            private set
        override fun hasNext() = source.hasNext()
        override fun next(): Vertex = source.next().also { pulls++ }
        override fun close() {
            closes++
            (source as? AutoCloseable)?.close()
        }
    }

    private companion object {
        const val SOURCE = "UnionSource"
        const val TARGET = "UnionTarget"
        const val LINK = "targets"
        const val EDGE = "targets_link"
    }
}
