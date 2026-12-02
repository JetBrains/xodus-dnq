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

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkListImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexInternal
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.verify
import jetbrains.exodus.entitystore.EntityId
import jetbrains.exodus.entitystore.EntityIterable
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
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ChildrenLinkReadTest {
    @Rule
    @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false)

    private companion object {
        const val PARENT = "Parent"
        const val CHILD = "Child"
        const val OTHER = "Other"
        const val INVERSE = "parent"
        const val EDGE = "parent_link"
    }

    private fun schema(withSubtype: Boolean = false) {
        db.withTxSession { session ->
            session.createVertexClassWithClassId(PARENT)
            val child = session.createVertexClassWithClassId(CHILD)
            val other = session.createVertexClassWithClassId(OTHER)
            if (withSubtype) other.addSuperClass(child)
            session.createEdgeClass(EDGE)
        }
    }

    private fun YTDBVertexEntity.raw() = (vertex as YTDBVertexInternal).rawEntity as EntityImpl

    private fun YTDBStoreTransactionImpl.link(parent: RID, type: String = PARENT) =
        YTDBEntityIterable.liveChildren(getStore(), parent, type, INVERSE, CHILD)

    private fun <T> bothModes(run: (Boolean) -> T) {
        val previous = System.getProperty(DirectReads.PROPERTY)
        val scan = FullScanDetection.testMode
        val collector = GremlinQueryCollector.setEnabledForTests(false)
        FullScanDetection.disable()
        try {
            val results = listOf(false, true).map {
                System.setProperty(DirectReads.PROPERTY, it.toString())
                run(it)
            }
            assertEquals(results.first(), results.last())
        } finally {
            if (scan) FullScanDetection.enableForTests() else FullScanDetection.disable()
            GremlinQueryCollector.setEnabledForTests(collector)
            if (previous == null) System.clearProperty(DirectReads.PROPERTY)
            else System.setProperty(DirectReads.PROPERTY, previous)
        }
    }

    private fun direct(enabled: Boolean) =
        enabled && !FullScanDetection.enabled && !GremlinQueryCollector.enabled

    private fun <T> checkForm(tx: YTDBStoreTransactionImpl, traversals: Int, read: () -> T): T {
        var calls = 0
        val session = tx.activeYtdbSession()
        lateinit var result: () -> T
        mockkObject(tx, session) {
            every { tx.g() } answers {
                check(++calls <= traversals) { "Unexpected traversal" }
                callOriginal()
            }
            if (traversals == 0) every { session.queryStarted(any(), any()) } throws AssertionError("Unexpected query")
            val value = read()
            result = { value }
            verify(exactly = traversals) { tx.g() }
        }
        return result()
    }

    private fun <T> rows(result: EntityIterable, beforePull: () -> Unit = {}, map: (YTDBVertexEntity) -> T): List<T> {
        val iterator = result.iterator()
        try {
            beforePull()
            return iterator.asSequence().map { map(it as YTDBVertexEntity) }.toList()
        } finally {
            iterator.dispose()
        }
    }

    private fun ids(result: EntityIterable, beforePull: () -> Unit = {}): List<EntityId> =
        rows(result, beforePull) { it.id }

    private fun <T> YTDBStoreTransactionImpl.withTranslation(enabled: Boolean, run: () -> T): T {
        val configuration = requireNotNull(activeYtdbSession().configuration)
        val flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED
        val previous = configuration.setValue(flag, enabled)
        try {
            return run()
        } finally {
            configuration.setValue(flag, previous)
        }
    }

    @Test
    fun `bound counts incoming entries before any filter and preserves local id order`() {
        schema()
        for (size in listOf(0, 5, ChildrenLinkRead.MAX_ENTRIES, ChildrenLinkRead.MAX_ENTRIES + 1)) {
            bothModes { enabled ->
                db.withStoreTx(failOnRollback = false) { tx ->
                    val parent = tx.newEntity(PARENT, 0)
                    val children = List(size) { tx.newEntity(if (it == size / 2) OTHER else CHILD, it.toLong()) }
                    children.asReversed().forEach { it.vertex.addEdge(EDGE, parent.vertex) }
                    val expected = children.filter { it.type == CHILD }.map { it.id }
                    val read = checkForm(tx, if (direct(enabled) && size <= ChildrenLinkRead.MAX_ENTRIES) 0 else 1) {
                        ids(tx.link(parent.vertex.id()))
                    }
                    assertEquals(expected, read)
                    tx.abort()
                    read
                }
            }
        }
    }

    @Test
    fun `edge subclasses require traversal even within the entry bound`() {
        schema()
        val subEdge = "${EDGE}_sub"
        db.withTxSession { session ->
            session.createEdgeClass(subEdge).addSuperClass(session.schema.getClass(EDGE)!!)
        }
        bothModes {
            db.withStoreTx(failOnRollback = false) { tx ->
                val limit = ChildrenLinkRead.MAX_ENTRIES
                val parent = tx.newEntity(PARENT, 0)
                val children = List(limit + 1) { tx.newEntity(CHILD, it.toLong()) }
                children.take(limit).asReversed().forEachIndexed { index, child ->
                    child.vertex.addEdge(if (index % 2 == 0) EDGE else subEdge, parent.vertex)
                }
                val link = tx.link(parent.vertex.id())
                val within = checkForm(tx, 1) { ids(link) }
                children.last().vertex.addEdge(subEdge, parent.vertex)
                val above = checkForm(tx, 1) { ids(link) }
                assertEquals(children.take(limit).map { it.id }, within)
                assertEquals(children.map { it.id }, above)
                tx.abort()
                within to above
            }
        }
    }

    @Test
    fun `incoming side alone controls rows and parallel entries repeat their target`() {
        schema()
        bothModes { enabled ->
            db.withStoreTx(failOnRollback = false) { tx ->
                val parent = tx.newEntity(PARENT, 0)
                val repeated = tx.newEntity(CHILD, 0)
                val outgoingOnly = tx.newEntity(CHILD, 1)
                val incomingEdge = repeated.vertex.addEdge(EDGE, parent.vertex)
                repeated.vertex.addEdge(EDGE, parent.vertex)
                val outgoingEdge = outgoingOnly.vertex.addEdge(EDGE, parent.vertex)
                repeated.raw().getPropertyInternal<LinkBag>("out_$EDGE").remove(incomingEdge.id())
                parent.raw().getPropertyInternal<LinkBag>("in_$EDGE").remove(outgoingEdge.id())

                val read = checkForm(tx, if (direct(enabled)) 0 else 1) { ids(tx.link(parent.vertex.id())) }
                assertEquals(listOf(repeated.id, repeated.id), read)
                tx.abort()
                read
            }
        }
    }

    @Test
    fun `pending replacement after iterator creation is visible at first pull`() {
        schema()
        val (parent, first) = db.withStoreTx { tx ->
            val parent = tx.newEntity(PARENT)
            val first = tx.newEntity(CHILD)
            first.vertex.addEdge(EDGE, parent.vertex)
            parent to first
        }
        bothModes { enabled ->
            db.withStoreTx(failOnRollback = false) { tx ->
                val parentVertex = tx.getVertex(parent.vertex.id())
                val newChild = tx.newEntity(CHILD, 20)
                val link = tx.link(parentVertex.id())
                val read = checkForm(tx, if (direct(enabled)) 0 else 1) {
                    ids(link) {
                        tx.deleteEntity(first.id)
                        newChild.vertex.addEdge(EDGE, parentVertex)
                    }
                }
                assertEquals(listOf(newChild.id), read)
                tx.abort()
                read
            }
        }
    }

    @Test
    fun `missing and non-vertex starts take the traversal in both translator settings`() {
        schema()
        val parent = db.withStoreTx { it.newEntity(PARENT) }
        db.withStoreTx(failOnRollback = false) { tx ->
            val saved = tx.link(parent.vertex.id())
            val blob = tx.link(tx.newBlob(byteArrayOf(1)).identity)
            tx.deleteEntity(parent.id)
            for (translates in listOf(true, false)) {
                tx.withTranslation(translates) {
                    bothModes {
                        assertEquals(emptyList(), checkForm(tx, 1) { ids(saved) })
                        if (translates) {
                            assertEquals(emptyList(), checkForm(tx, 1) { ids(blob) })
                            null
                        } else {
                            checkForm(tx, 1) { assertFailsWith<DatabaseException> { ids(blob) }.message }
                        }
                    }
                }
            }
            tx.abort()
        }
    }

    @Test
    fun `existing start of another label does not yield its matching child`() {
        schema()
        bothModes { enabled ->
            db.withStoreTx(failOnRollback = false) { tx ->
                val wrongParent = tx.newEntity(OTHER, 0)
                val child = tx.newEntity(CHILD, 0)
                child.vertex.addEdge(EDGE, wrongParent.vertex)
                val read = checkForm(tx, if (direct(enabled)) 0 else 1) { ids(tx.link(wrongParent.vertex.id())) }
                assertEquals(emptyList(), read)
                tx.abort()
                read
            }
        }
    }

    @Test
    fun `distinct children with the same sort key keep traversal order`() {
        schema()
        db.withStoreTx(failOnRollback = false) { tx ->
            val parent = tx.newEntity(PARENT, 0)
            val first = tx.newEntity(CHILD, 4)
            val second = tx.newEntity(CHILD, 4)
            listOf(second, first, second).forEach { it.vertex.addEdge(EDGE, parent.vertex) }
            val link = tx.link(parent.vertex.id())
            for (translates in listOf(true, false)) {
                tx.withTranslation(translates) {
                    bothModes {
                        val read = checkForm(tx, 1) { rows(link) { it.vertex.id() } }
                        assertEquals(listOf(second.vertex.id(), second.vertex.id(), first.vertex.id()), read)
                        read
                    }
                }
            }
            tx.abort()
        }
    }

    @Test
    fun `a matching child without a sort key keeps the traversal failure`() {
        schema()
        db.withStoreTx(failOnRollback = false) { tx ->
            val parent = tx.newEntity(PARENT, 0)
            val first = tx.newEntity(CHILD, 0)
            val second = tx.newEntity(CHILD, 1)
            listOf(first, second).forEach { it.vertex.addEdge(EDGE, parent.vertex) }
            second.vertex.property<Any>(YTDBVertexEntity.LOCAL_ENTITY_ID_PROPERTY_NAME).remove()
            for (translates in listOf(true, false)) {
                tx.withTranslation(translates) {
                    bothModes {
                        val message = checkForm(tx, 1) {
                            assertFailsWith<IllegalStateException> { ids(tx.link(parent.vertex.id())) }.message
                        }
                        assertEquals("localEntityId not found for the vertex", message)
                        message
                    }
                }
            }
            tx.abort()
        }
    }

    @Test
    fun `a legacy non-bag incoming field falls back without dropping its row`() {
        schema()
        bothModes {
            db.withStoreTx(failOnRollback = false) { tx ->
                val parent = tx.newEntity(PARENT, 0)
                val child = tx.newEntity(CHILD, 0)
                val edge = child.vertex.addEdge(EDGE, parent.vertex)
                val raw = parent.raw()
                raw.setPropertyInternal("in_$EDGE", EntityLinkListImpl(raw, listOf(edge.id())))
                val read = checkForm(tx, 1) { ids(tx.link(parent.vertex.id())) }
                assertEquals(listOf(child.id), read)
                tx.abort()
                read
            }
        }
    }

    @Test
    fun `a parent load failure reaches the caller without traversal retry`() {
        schema()
        bothModes { enabled ->
            db.withStoreTx(failOnRollback = false) { tx ->
                val parent = tx.newEntity(PARENT, 0)
                val child = tx.newEntity(CHILD, 0)
                child.vertex.addEdge(EDGE, parent.vertex)
                val rid = parent.vertex.id()
                val link = tx.link(rid)
                val failure = UnsupportedOperationException("parent load failed")
                mockkObject(tx) {
                    every { tx.loadVertexOrNull(rid) } throws failure
                    if (direct(enabled)) {
                        assertSame(failure, assertFailsWith<UnsupportedOperationException> { ids(link) })
                        verify(exactly = 0) { tx.g() }
                    } else {
                        assertEquals(listOf(child.id), ids(link))
                        verify(exactly = 1) { tx.g() }
                    }
                }
                tx.abort()
            }
        }
    }

    @Test
    fun `engine subtypes require traversal even when the creation site marked the result`() {
        schema(withSubtype = true)
        bothModes {
            db.withStoreTx(failOnRollback = false) { tx ->
                val parent = tx.newEntity(PARENT, 0)
                val child = tx.newEntity(OTHER, 0)
                child.vertex.addEdge(EDGE, parent.vertex)
                val read = checkForm(tx, 1) { ids(tx.link(parent.vertex.id())) }
                assertEquals(listOf(child.id), read)
                tx.abort()
                read
            }
        }
    }

    @Test
    fun `only identity results retain direct iteration and other terminals use traversal`() {
        schema()
        bothModes { enabled ->
            db.withStoreTx(failOnRollback = false) { tx ->
                val parent = tx.newEntity(PARENT, 0)
                val first = tx.newEntity(CHILD, 0)
                val second = tx.newEntity(CHILD, 1)
                second.vertex.addEdge(EDGE, parent.vertex)
                first.vertex.addEdge(EDGE, parent.vertex)
                val link = tx.link(parent.vertex.id())
                val empty = YTDBEntityIterable.EMPTY
                val identities = listOf(link.skip(0), link.skip(-1), link.union(empty), link.minus(empty),
                    link.concat(empty), link.asSortResult(), link.unwrap(), empty.union(link), empty.concat(link))
                val rows = identities.map {
                    assertSame(link, it)
                    checkForm(tx, if (direct(enabled)) 0 else 1) { ids(it) }.also { read ->
                        assertEquals(listOf(first.id, second.id), read)
                    }
                }
                assertEquals(false, checkForm(tx, 1) { link.isEmpty })
                assertEquals(2L, checkForm(tx, 1) { link.size() })
                assertEquals(first.id, checkForm(tx, 1) { link.first?.id })
                assertEquals(true, checkForm(tx, 1) { link.contains(second) })
                assertEquals(1, checkForm(tx, 1) { link.indexOf(second) })
                val restricted = link.intersect(YTDBEntityIterable.single(tx.getStore(), second.id))
                assertEquals(listOf(second.id), checkForm(tx, 1) { ids(restricted) })
                val ids = checkForm(tx, if (direct(enabled)) 0 else 1) { link.idSet() }
                assertEquals(2, ids.count())
                assertEquals(setOf(first.id, second.id), ids.toSet())
                tx.abort()
                rows
            }
        }
    }

    @Test
    fun `the switch and both diagnostics are checked at first pull`() {
        schema()
        bothModes { enabled ->
            db.withStoreTx(failOnRollback = false) { tx ->
                val parent = tx.newEntity(PARENT, 0)
                val child = tx.newEntity(CHILD, 0)
                child.vertex.addEdge(EDGE, parent.vertex)
                val link = tx.link(parent.vertex.id())
                val flipped = try {
                    checkForm(tx, if (direct(!enabled)) 0 else 1) {
                        ids(link) { System.setProperty(DirectReads.PROPERTY, (!enabled).toString()) }
                    }
                } finally {
                    System.setProperty(DirectReads.PROPERTY, enabled.toString())
                }
                val scanned = try {
                    checkForm(tx, 1) { ids(link) { FullScanDetection.enableForTests() } }
                } finally {
                    FullScanDetection.disable()
                }
                val collected = try {
                    checkForm(tx, 1) { ids(link) { GremlinQueryCollector.enableForTests() } }
                } finally {
                    GremlinQueryCollector.setEnabledForTests(false)
                }
                assertEquals(listOf(listOf(child.id), listOf(child.id), listOf(child.id)), listOf(flipped, scanned, collected))
                tx.abort()
                listOf(flipped, scanned, collected)
            }
        }
    }
}
