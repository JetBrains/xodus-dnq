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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.EdgeFact
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Endpoint.Reference
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Evidence
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ExtentOpens
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Property
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class YouTrackDbRelationshipEvidenceReaderTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    @Before
    fun reportEngine() {
        println("Relationship evidence engine archive: " +
            checkNotNull(YouTrackDBImpl::class.java.protectionDomain.codeSource?.location).toURI())
    }

    @Test
    fun readsLiveDeclarationsAndInheritsActualOwners() {
        createClasses()
        transaction {
            val node = schema.getClass(NODE)
            val mixin = schema.createAbstractClass("Trait")
            schema.createClass("Child", node, mixin)
            node.createProperty("out_Rel", PropertyType.LINKBAG, schema.getClass(REL)).setMin("1").setMax("5")
                .setMandatory(true).setNotNull(true)
            mixin.createProperty("tags", PropertyType.EMBEDDEDLIST, PropertyType.STRING)
            schema.getClass(REL).createProperty("weight", PropertyType.INTEGER).setMin("0").setMax("9")

            val reader = YouTrackDbRelationshipEvidenceReader()
            val before = reader.read(this)
            val out = Property(NODE, PropertyType.LINKBAG, null, REL, "1", "5", true, true)
            val tags = Property("Trait", PropertyType.EMBEDDEDLIST, PropertyType.STRING, null, null, null, false, false)
            val weight = Property(REL, PropertyType.INTEGER, null, null, "0", "9", false, false)
            assertEquals(listOf(NODE, "Trait"), before.classes.getValue("Child").bases)
            assertTrue(before.classes.getValue("Child").declared.isEmpty())
            assertEquals(out, before.classes.getValue(NODE).declared.getValue("out_Rel"))
            assertEquals(tags, before.classes.getValue("Trait").declared.getValue("tags"))
            assertEquals(mapOf("out_Rel" to out, "tags" to tags), before.classes.getValue("Child").effective)
            assertEquals(weight, before.classes.getValue(REL).declared.getValue("weight"))

            node.createProperty("in_Rel", PropertyType.LINKBAG, schema.getClass(REL)).setMax("7")
            val late = Property(NODE, PropertyType.LINKBAG, null, REL, null, "7", false, false)
            val after = reader.read(this)
            assertEquals(late, after.classes.getValue(NODE).declared.getValue("in_Rel"))
            assertEquals(late, after.classes.getValue("Child").effective.getValue("in_Rel"))
            assertEquals(mapOf("out_Rel" to out, "tags" to tags), before.classes.getValue("Child").effective)
            assertEquals(mapOf("out_Rel" to out), before.classes.getValue(NODE).declared)
        }
    }

    @Test
    fun coldExactScanFindsUnlistedEdgeWithoutResolvingEitherEndpoint() {
        createClasses()
        val seed = loneSeed()
        val (edge, source, target) = seed
        assertEquals(3, setOf(edge, source, target).size)
        transaction {
            for ((owner, field) in listOf(source to OUT, target to IN)) {
                val row = load<EntityImpl>(owner.native())
                assertEquals(listOf(edge), row.members(field))
                assertTrue(assertIs<LinkBag>(row.raw(field)).remove(edge.native()))
            }
        }
        transaction(readOnly = true) {
            for (id in listOf(source, target)) {
                val vertex = load<EntityImpl>(id.native())
                for (field in listOf(OUT, IN)) assertEquals(emptyList(), vertex.members(field), "$id $field")
            }
        }

        for ((from, expected) in listOf(true to source, false to target)) transaction(readOnly = true) {
            assertCold(edge, source, target)
            val start = stats.loadedRecords
            val row = load<Edge>(edge.native())
            assertEquals(edge, row.physical())
            assertEquals(1L, (stats.loadedRecords - start).toLong(), "direct cold edge load")
            assertCold(source, target)
            val resolved = assertNotNull(if (from) row.from else row.to)
            assertEquals(expected, resolved.physical())
            assertEquals(2L, (stats.loadedRecords - start).toLong(), "one more miss for endpoint $expected")
            assertTrue(resolved === localCache.findRecord(expected.native()))
        }
        transaction(readOnly = true) {
            val expected = listOf("E", REL, "SubRel").associateWith { name ->
                schema.getClass(name).collectionIds.filter { it != ABSTRACT_COLLECTION_ID }.toSet()
            }
            assertTrue(edge.collection in expected.getValue(REL))
            assertTrue(expected.getValue("SubRel").isNotEmpty())
            assertTrue(hooks.isEmpty())
            assertCold(edge, source, target)
            val opened = ExtentOpens()
            val start = stats.loadedRecords
            val evidence = YouTrackDbRelationshipEvidenceReader(opened).read(this)
            assertEquals(1L, (stats.loadedRecords - start).toLong(), "reader entry through return")
            assertCold(source, target)
            assertEquals(expected, evidence.completedEdgeExtents)
            assertEquals(expected.values.flatten().sorted(), opened.ids.sorted(), "one native open per exact extent")
            assertEquals(listOf(seed.edgeFact()), evidence.edges)
        }
    }

    @Test fun pendingThenCallerCommit() = pending(commit = true)

    @Test fun pendingThenCallerRollback() = pending(commit = false)

    private fun pending(commit: Boolean) {
        createClasses()
        transaction {
            val a = node("a")
            val b = node("b")
            a.connect(b, "keeper")
            a.connect(b, "old")
            a.connect(b, "deleted")
            node("c").connect(node("d"), "unrelated")
        }
        val baseline = mapOf("keeper" to ("a" to "b"), "old" to ("a" to "b"),
            "deleted" to ("a" to "b"), "unrelated" to ("c" to "d"))
        val changed = baseline - "old" - "deleted" + mapOf(
            "added" to ("a" to "b"), "replacement" to ("b" to "a"), "newEdge" to ("newSource" to "newTarget")
        )
        val originals = transaction(readOnly = true) { nativeGraph(baseline) }
        val reader = YouTrackDbRelationshipEvidenceReader()
        val (retained, pendingFacts) = transaction(commit = commit) {
            val a = load<Vertex>(originals.getValue("keeper").source.native())
            val b = load<Vertex>(originals.getValue("keeper").target.native())
            val added = a.connect(b, "added")
            load<Edge>(originals.getValue("old").edge.native()).delete()
            val replacement = b.connect(a, "replacement")
            load<Edge>(originals.getValue("deleted").edge.native()).delete()
            val source = node("newSource")
            val target = node("newTarget")
            val edge = source.connect(target, "newEdge")
            assertTrue(listOf(source, target, added, replacement, edge).all {
                assertIs<RecordIdInternal>(it.identity).isTemporary
            })
            assertFalse(source.physical() == target.physical())
            val expected = originals - "old" - "deleted" + mapOf(
                "added" to witness(added, a, b), "replacement" to witness(replacement, b, a),
                "newEdge" to witness(edge, source, target)
            )
            val tx = activeTransaction
            val version = tx.mutationVersion
            val result = reader.read(this)
            result.assertGraph(expected)
            assertSame(tx, activeTransaction)
            assertTrue(tx.isActive)
            assertEquals(version, tx.mutationVersion)
            result to expected
        }
        transaction(readOnly = true) {
            val fresh = nativeGraph(if (commit) changed else baseline)
            val stable = if (commit) originals.filterKeys { it == "keeper" || it == "unrelated" } else originals
            assertEquals(stable, fresh.filterKeys { it in stable })
            reader.read(this).assertGraph(fresh)
        }
        retained.assertGraph(pendingFacts)
    }

    @Test fun provisionalEdgeAndEndpointsThenCallerCommit() = provisional(commit = true)

    @Test fun provisionalEdgeAndEndpointsThenCallerRollback() = provisional(commit = false)

    @Test fun provisionalEndpointsInCommittedEdgeClass() = provisional(commit = false, newEdgeClass = false)

    private fun provisional(commit: Boolean, newEdgeClass: Boolean = true) {
        createClasses()
        val control = loneSeed()
        val baseline = mapOf("lone" to ("source" to "target"))
        val edgeClass = if (newEdgeClass) PENDING_REL else REL
        val baseEdgeClasses = listOf("E", REL, "SubRel")
        val pendingEdgeClasses = if (newEdgeClass) baseEdgeClasses + edgeClass else baseEdgeClasses
        val opened = ExtentOpens()
        val reader = YouTrackDbRelationshipEvidenceReader(opened)
        val (retained, pendingExtents, pendingEdges) = transaction(commit = commit) {
            val vertexClass = schema.createVertexClass(PENDING_NODE)
            if (newEdgeClass) schema.createClass(edgeClass, schema.getClass(REL))
            val source = newVertex(PENDING_NODE).also { it.setProperty("marker", "provisional source") }
            val target = newVertex(PENDING_NODE).also { it.setProperty("marker", "provisional target") }
            val edge = source.addEdge(target, edgeClass).also { it.setProperty("marker", "provisional edge") }
            val pending = witness(edge, source, target)
            val extents = edgeExtents(pendingEdgeClasses)
            assertTrue(listOf(edge, source, target).all { assertIs<RecordIdInternal>(it.identity).isTemporary })
            assertTrue(setOf(pending.source, pending.target).size == 2)
            for (id in listOf(pending.source, pending.target)) {
                assertTrue(id.collection <= -2 && id.collection in vertexClass.collectionIds)
            }
            assertTrue(if (newEdgeClass) pending.edge.collection <= -2 else pending.edge.collection >= 0)
            assertTrue(pending.edge.collection in extents.getValue(edgeClass))
            assertTrue(control.edge.collection in extents.getValue(REL))
            val edges = setOf(control.edgeFact(), pending.edgeFact(edgeClass))
            println("Provisional fixture commit=$commit class=$edgeClass: pending=$pending, extents=$extents, control=$control")
            val tx = activeTransaction
            val version = tx.mutationVersion
            val result = reader.read(this)
            result.assertRoster(extents, edges)
            assertEquals(extents.values.flatten().sorted(), opened.ids.sorted())
            assertSame(tx, activeTransaction)
            assertTrue(tx.isActive)
            assertEquals(version, tx.mutationVersion)
            Triple(result, extents, edges)
        }
        transaction(readOnly = true) {
            val marks = "provisional edge" to ("provisional source" to "provisional target")
            val fresh = nativeGraph(if (commit) baseline + marks else baseline)
            assertEquals(control, fresh.getValue("lone"))
            val freshEdges = mutableSetOf(control.edgeFact())
            if (commit) {
                val added = fresh.getValue(marks.first)
                if (newEdgeClass) assertEquals(mapOf(marks.first to added), nativeGraph(mapOf(marks), edgeClass))
                freshEdges.add(added.edgeFact(edgeClass))
            }
            val freshExtents = edgeExtents(if (commit) pendingEdgeClasses else baseEdgeClasses)
            assertEquals(commit, schema.getClass(PENDING_NODE) != null)
            if (newEdgeClass) assertEquals(commit, schema.getClass(edgeClass) != null)
            YouTrackDbRelationshipEvidenceReader().read(this).assertRoster(freshExtents, freshEdges)
            println("Fresh fixture after caller ${if (commit) "commit" else "rollback"}: graph=$fresh, extents=$freshExtents")
        }
        retained.assertRoster(pendingExtents, pendingEdges)
    }

    private fun DatabaseSessionEmbedded.edgeExtents(names: List<String>) = names.associateWith { name ->
        schema.getClass(name).collectionIds.filter { it != ABSTRACT_COLLECTION_ID }.toSet()
    }

    private fun Evidence.assertRoster(extents: Map<String, Set<Int>>, expected: Set<EdgeFact>) {
        assertEquals(extents, completedEdgeExtents)
        assertEquals(expected.size, edges.size)
        assertEquals(expected, edges.toSet())
    }

    @Test
    fun rejectsMutatingReadHooksBeforeAnyRecordAccess() {
        createClasses()
        val seed = loneSeed()
        transaction(commit = false) {
            assertCold(seed.edge, seed.source, seed.target)
            val hook = MutatingHook()
            registerHook(hook)
            try {
                assertEquals("hook write", load<EntityImpl>(seed.edge.native()).getProperty<String>("marker"))
                assertEquals(listOf(seed.edge), hook.calls, "native cold READ mutation control")
            } finally {
                unregisterHook(hook)
            }
        }

        transaction {
            val source = node("pending source")
            val target = node("pending target")
            val edge = source.connect(target, "pending edge")
            val unrelated = node("unrelated write")
            val tx = activeTransaction
            tx.query("SELECT 1 AS value").use { query ->
                val queries = activeQueries.toMap()
                assertTrue(queries.isNotEmpty())
                val version = tx.mutationVersion
                val operation = assertNotNull(effectiveReadAtomicOperation)
                assertCold(seed.edge, seed.source, seed.target)
                val hook = MutatingHook()
                val opened = ExtentOpens()
                val reader = YouTrackDbRelationshipEvidenceReader(opened)
                val start = stats.loadedRecords
                registerHook(hook)
                try {
                    val rejection = assertFailsWith<IllegalStateException> { reader.read(this) }
                    assertTrue(rejection.message.orEmpty().contains("READ hooks"))
                    assertTrue(opened.ids.isEmpty())
                    assertTrue(hook.calls.isEmpty())
                    assertEquals(start, stats.loadedRecords)
                    assertCold(seed.edge, seed.source, seed.target)
                    assertSame(hook, hooks.single())
                    assertSame(tx, activeTransaction)
                    assertTrue(tx.isActive)
                    assertEquals(version, tx.mutationVersion)
                    assertSame(operation, effectiveReadAtomicOperation)
                    assertFalse(isClosed)
                    assertFalse(query.isClosed)
                    assertEquals(queries.keys, activeQueries.keys)
                    queries.forEach { (id, value) -> assertSame(value, activeQueries[id]) }
                    assertEquals("unrelated write", unrelated.getProperty<String>("marker"))
                    assertEquals("pending edge", edge.getProperty<String>("marker"))
                    assertEquals(listOf(edge.physical()), (source as EntityImpl).members(OUT))
                    assertEquals(listOf(edge.physical()), (target as EntityImpl).members(IN))
                    assertEquals(1, query.next().getProperty<Int>("value"))
                    assertTrue(hook.calls.isEmpty())
                } finally {
                    unregisterHook(hook)
                }
            }
        }
    }

    private fun createClasses() = transaction {
        schema.createVertexClass(NODE)
        schema.createClass("SubRel", schema.createEdgeClass(REL))
        Unit
    }

    private fun loneSeed(): Witness = db.database.open(db.dbName, db.username, db.password).use { s ->
        val tx = s.begin()
        val source = s.node("source")
        val target = s.node("target")
        val edge = source.connect(target, "lone")
        tx.commit()
        assertTrue(listOf(edge, source, target).all { it.identity.isPersistent })
        witness(edge, source, target)
    }

    // SQL inventory and native endpoint resolution are independent of exact iterators and raw entries.
    private fun DatabaseSessionEmbedded.nativeGraph(
        expected: Map<String, Pair<String, String>>, edgeClass: String = REL
    ): Map<String, Witness> =
        activeTransaction.query("select from $edgeClass").use { rows ->
            val graph = linkedMapOf<String, Witness>()
            for (entity in rows.entityStream().iterator().asSequence()) {
                val edge = assertIs<Edge>(entity)
                val marker = assertNotNull(edge.getProperty<String>("marker"))
                val source = assertNotNull(edge.from)
                val target = assertNotNull(edge.to)
                assertEquals(expected.getValue(marker), source.getProperty<String>("marker") to target.getProperty<String>("marker"))
                assertTrue(listOf(edge, source, target).all { it.identity.isPersistent })
                assertNull(graph.put(marker, witness(edge, source, target)), "duplicate $marker")
            }
            assertEquals(expected.keys, graph.keys)
            graph
        }

    private fun Evidence.assertGraph(expected: Map<String, Witness>) {
        val wanted = expected.values.map { it.edgeFact() }.groupingBy { it }.eachCount()
        assertEquals(wanted, edges.groupingBy { it }.eachCount())
        assertTrue(expected.values.all { it.edge.collection in completedEdgeExtents.getValue(REL) })
    }

    private fun DatabaseSessionEmbedded.assertCold(vararg ids: Id) {
        for (id in ids) {
            assertNull(activeTransaction.getRecord(id.native()), "overlay $id")
            assertNull(localCache.findRecord(id.native()), "cache $id")
        }
    }

    private fun <T> transaction(
        readOnly: Boolean = false, commit: Boolean = !readOnly, block: DatabaseSessionEmbedded.() -> T
    ): T = db.database.open(db.dbName, db.username, db.password).use { s ->
        val writer = if (readOnly) null else s.begin()
        if (readOnly) s.beginReadOnly()
        try {
            s.block().also { if (commit) checkNotNull(writer).commit() }
        } finally {
            s.activeTransactionOrNull?.rollback()
        }
    }

    private fun DatabaseSessionEmbedded.node(label: String): Vertex =
        newVertex(NODE).also { it.setProperty("marker", label) }

    private fun Vertex.connect(target: Vertex, label: String): Edge =
        addEdge(target, REL).also { it.setProperty("marker", label) }

    private fun EntityImpl.raw(field: String) = rawEntries.singleOrNull { it.key == field && it.value.exists() }?.value?.value

    private fun EntityImpl.members(field: String): List<Id> =
        raw(field)?.let { bag -> assertIs<LinkBag>(bag).iterator().asSequence().map { it.primaryRid().copyId() }.toList() }
            ?: emptyList()

    private class MutatingHook : RecordHook {
        val calls = mutableListOf<Id>()
        override fun onUnregister() = Unit
        override fun onTrigger(type: RecordHook.TYPE, record: DBRecord) {
            if (type == RecordHook.TYPE.READ) {
                calls.add(record.physical())
                (record as EntityImpl).setProperty("marker", "hook write")
            }
        }
    }

    private data class Id(val collection: Int, val position: Long) {
        fun native() = RecordId(collection, position)
        fun evidenceId() = Physical(collection, position)
    }

    private data class Witness(val edge: Id, val source: Id, val target: Id) {
        fun edgeFact(concrete: String = REL) =
            EdgeFact(concrete, edge.evidenceId(), Reference(source.evidenceId()), Reference(target.evidenceId()))
    }

    private fun witness(edge: Edge, source: Vertex, target: Vertex) =
        Witness(edge.physical(), source.physical(), target.physical())

    private companion object {
        const val NODE = "Node"
        const val REL = "Rel"
        const val PENDING_NODE = "PendingNode"
        const val PENDING_REL = "PendingRel"
        const val OUT = "out_Rel"
        const val IN = "in_Rel"
        fun RID.copyId() = Id(collectionId, collectionPosition)
        fun DBRecord.physical() = identity.copyId()
    }
}
