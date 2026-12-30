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
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkListImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import io.mockk.every
import io.mockk.mockk
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Attribution.Declared
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Attribution.Undeclared
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.BagMember
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Cursor
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.EdgeFact
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Endpoint.Reference
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Evidence
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ExtentOpens
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.LiveField
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Property
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ValueState
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.VertexFact
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.test.assertContains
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
            val vertexExtents = extents(listOf("V", NODE))
            val opened = ExtentOpens()
            val start = stats.loadedRecords
            var edgePhaseChecked = false
            val reader = YouTrackDbRelationshipEvidenceReader(opened) { session, id ->
                if (!edgePhaseChecked && id in vertexExtents.values.flatten()) {
                    assertEquals(1L, (stats.loadedRecords - start).toLong(), "direct edge phase")
                    assertCold(source, target)
                    edgePhaseChecked = true
                }
                YouTrackDbRelationshipEvidenceReader.openNativeExtent(session, id)
            }
            val evidence = reader.read(this)
            assertTrue(edgePhaseChecked)
            assertEquals(expected, evidence.completedEdgeExtents)
            assertEquals(vertexExtents, evidence.completedVertexExtents)
            assertEquals((expected.values + vertexExtents.values).flatten().sorted(), opened.ids.sorted())
            assertEquals(listOf(seed.edgeFact()), evidence.edges)
            assertEquals(setOf(source.evidenceId(), target.evidenceId()), evidence.vertices.map { it.id }.toSet())
        }
    }

    @Test
    fun exactVertexFieldsPreserveUndeclaredAndInheritedRawStates() {
        createClasses()
        transaction {
            val base = schema.getClass(NODE)
            val child = schema.createClass(CHILD, base)
            base.createProperty(BASE_HELPER, PropertyType.LINKBAG, base)
            child.createProperty(CHILD_HELPER, PropertyType.LINKBAG, child)
            schema.createClass("Ordinary").also { newEntity(it.name).setProperty("marker", "not a vertex") }
            val source = node("source", CHILD)
            val target = node("target")
            val edge = source.connect(target, "one-sided")
            assertTrue(assertIs<LinkBag>((target as EntityImpl).raw(IN)).remove(edge.identity))
            source.setProperty(BASE_HELPER, LinkBag(this).apply { add(target.identity) })
            target.setProperty(BASE_HELPER, LinkBag(this).apply { add(source.identity) })
            source.setProperty(CHILD_HELPER, LinkBag(this).apply { add(source.identity) })
            node("absent", CHILD)
            for ((label, makeValue) in listOf<Pair<String, (EntityImpl, RID) -> Any?>>(
                "null" to { _, _ -> null },
                "empty" to { _, _ -> LinkBag(this) },
                "list" to { vertex, _ -> EntityLinkListImpl(vertex, listOf(edge.identity)) },
                "bag" to { _, opposite -> LinkBag(this).apply { add(edge.identity, opposite) } }
            )) {
                val row = node(label, CHILD) as EntityImpl
                row.setPropertyInternal(OUT, makeValue(row, target.identity))
                row.setPropertyInternal(IN, makeValue(row, source.identity))
            }
        }
        val labels = setOf("source", "target", "absent", "null", "empty", "bag", "list")
        val expected = transaction(readOnly = true) {
            val rows = nativeVertices(labels)
            val edge = nativeGraph(mapOf("one-sided" to ("source" to "target"))).getValue("one-sided")
            val ordinary = LiveField(Undeclared, PropertyTypeInternal.STRING, ValueState.VALUE)
            val roster = labels.associateWith { mutableMapOf("marker" to ordinary) }
            val base = Property(NODE, PropertyType.LINKBAG, null, NODE, null, null, false, false)
            val child = Property(CHILD, PropertyType.LINKBAG, null, CHILD, null, null, false, false)
            fun bag(label: String, field: String, member: Pair<Id, Id>?, declaration: Property? = null) {
                val entry = rows.getValue(label).liveEntries().getValue(field)
                assertEquals(PropertyTypeInternal.LINKBAG, entry.type)
                assertEquals(listOfNotNull(member), assertIs<LinkBag>(entry.value).iterator().asSequence().map {
                    it.primaryRid().copyId() to it.secondaryRid().copyId()
                }.toList())
                roster.getValue(label)[field] = LiveField(
                    declaration?.let(::Declared) ?: Undeclared, PropertyTypeInternal.LINKBAG,
                    if (member == null) ValueState.EMPTY else ValueState.POPULATED
                )
            }
            bag("source", OUT, edge.edge to edge.target)
            bag("target", IN, null)
            bag("source", BASE_HELPER, edge.target to edge.target, base)
            bag("target", BASE_HELPER, edge.source to edge.source, base)
            bag("source", CHILD_HELPER, edge.source to edge.source, child)
            // The native roster exposes these exact extra keys. Their names do not establish a role.
            bag("source", "#baseHelper", edge.target to edge.target)
            bag("target", "#baseHelper", edge.source to edge.source)
            for ((field, opposite) in listOf(OUT to edge.target, IN to edge.source)) {
                bag("empty", field, null)
                bag("bag", field, edge.edge to opposite)
                val nullEntry = rows.getValue("null").liveEntries().getValue(field)
                assertNull(nullEntry.value)
                roster.getValue("null")[field] = LiveField(Undeclared, nullEntry.type, ValueState.NULL)
                val listEntry = rows.getValue("list").liveEntries().getValue(field)
                assertEquals(PropertyTypeInternal.LINKLIST, listEntry.type)
                assertEquals(listOf(edge.edge), assertIs<List<*>>(listEntry.value).map {
                    assertIs<Identifiable>(it).identity.copyId()
                })
                roster.getValue("list")[field] = LiveField(Undeclared, PropertyTypeInternal.LINKLIST, ValueState.POPULATED)
                assertNull(rows.getValue("absent").liveEntries()[field])
            }
            roster.map { (label, fields) ->
                val row = rows.getValue(label)
                assertEquals(fields.keys, row.getPropertyNamesInternal(true, false).toSet(), label)
                assertEquals(fields.keys, row.liveEntries().keys, label)
                val concrete = if (label == "target") NODE else CHILD
                assertEquals(concrete, row.getImmutableSchemaClass(this)?.name)
                VertexFact(concrete, row.physical().evidenceId(), fields)
            } to edge.edgeFact()
        }
        transaction(readOnly = true) {
            val opened = ExtentOpens()
            val reader = YouTrackDbRelationshipEvidenceReader(opened)
            val vertexExtents = extents(listOf("V", NODE, CHILD))
            val edgeExtents = extents(listOf("E", REL, "SubRel"))
            val evidence = reader.read(this)
            evidence.assertVertices(vertexExtents, expected.first)
            evidence.assertRoster(edgeExtents, setOf(expected.second))
            assertEquals((vertexExtents.values + edgeExtents.values).flatten().sorted(), opened.ids.sorted())
            assertEquals(setOf(BASE_HELPER, CHILD_HELPER), evidence.classes.getValue(CHILD).effective.keys)
        }
    }

    @Test
    fun rawPairsKeepTheStoredTargetSeparateFromTheEdgeEndpoint() {
        createClasses()
        transaction {
            val source = node("source")
            val target = node("target")
            val other = node("other")
            val edge = source.connect(target, "pair")
            (source as EntityImpl).setPropertyInternal(OUT, LinkBag(this).apply { add(edge.identity, other.identity) })
            source.setProperty(BASE_HELPER, LinkBag(this).apply { add(target.identity) })
            (node("null") as EntityImpl).setPropertyInternal(OUT, null)
            (node("empty") as EntityImpl).setPropertyInternal(OUT, LinkBag(this))
        }
        transaction(readOnly = true) {
            val roster = nativeVertices(setOf("source", "target", "other", "null", "empty"))
            val edge = nativeGraph(mapOf("pair" to ("source" to "target"))).getValue("pair")
            val source = edge.source.evidenceId()
            val target = edge.target.evidenceId()
            val stored = YouTrackDbRelationshipEvidenceReader().readMembers(this, mapOf(NODE to setOf(OUT, BASE_HELPER)))
            assertEquals(mapOf(source to mapOf(
                OUT to listOf(BagMember(edge.edge.evidenceId(), roster.getValue("other").physical().evidenceId())),
                BASE_HELPER to listOf(BagMember(target, target))
            )), stored.members)
            assertEquals(listOf(edge.edgeFact()), stored.inventory.edges)
            val facts = stored.inventory.vertices.associateBy { it.id }
            fun state(label: String) = facts.getValue(roster.getValue(label).physical().evidenceId()).fields[OUT]?.state
            assertEquals(listOf(null, ValueState.NULL, ValueState.EMPTY, ValueState.POPULATED),
                listOf(state("other"), state("null"), state("empty"), state("source")))
        }
    }

    @Test
    fun memberReadRejectsPendingChangesToAnExistingSource() {
        createClasses()
        loneSeed()
        transaction(commit = false) {
            nativeVertices(setOf("source", "target")).getValue("source").setPropertyInternal(OUT, LinkBag(this))
            val failure = assertFailsWith<IllegalStateException> {
                YouTrackDbRelationshipEvidenceReader().readMembers(this, mapOf(NODE to setOf(OUT)))
            }
            assertContains(failure.message.orEmpty(), "committed caller view")
        }
    }

    @Test
    fun memberReadDoesNotInterpretALinkListAsAnEmptyBag() {
        createClasses()
        loneSeed()
        transaction {
            val source = nativeVertices(setOf("source", "target")).getValue("source")
            val edge = source.members(OUT).single().native()
            source.setPropertyInternal(OUT, EntityLinkListImpl(source, listOf(edge)))
        }
        transaction(readOnly = true) {
            val failure = assertFailsWith<IllegalStateException> {
                YouTrackDbRelationshipEvidenceReader().readMembers(this, mapOf(NODE to setOf(OUT)))
            }
            assertContains(failure.message.orEmpty(), "Unreadable relationship bag [Node.out_Rel]")
        }
    }

    @Test
    fun interruptedMemberReadDoesNotReturnPartialEvidence() {
        createClasses()
        val seed = loneSeed()
        transaction(readOnly = true) {
            val reader = YouTrackDbRelationshipEvidenceReader { session, extent ->
                val cursor = YouTrackDbRelationshipEvidenceReader.openNativeExtent(session, extent)
                if (extent != seed.source.collection) cursor else object : Cursor by cursor {
                    override fun next(): RecordAbstract = cursor.next().also { Thread.currentThread().interrupt() }
                }
            }
            try {
                assertFailsWith<InterruptedException> { reader.readMembers(this, mapOf(NODE to setOf(OUT))) }
            } finally {
                Thread.interrupted()
            }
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
            node("gone")
        }
        val baseline = mapOf("keeper" to ("a" to "b"), "old" to ("a" to "b"),
            "deleted" to ("a" to "b"), "unrelated" to ("c" to "d"))
        val changed = baseline - "old" - "deleted" + mapOf(
            "added" to ("a" to "b"), "replacement" to ("b" to "a"), "newEdge" to ("newSource" to "newTarget")
        )
        val baselineLabels = setOf("a", "b", "c", "d", "gone")
        val pendingLabels = baselineLabels - "gone" + setOf("newSource", "newTarget")
        val (originals, originalVertices) = transaction(readOnly = true) {
            nativeGraph(baseline).let { it to graphVertices(baselineLabels, it) }
        }
        val reader = YouTrackDbRelationshipEvidenceReader()
        val vertexClasses = listOf("V", NODE)
        val (retained, pendingFacts, pendingVertices) = transaction(commit = commit) {
            val before = reader.read(this)
            val vertexExtents = extents(vertexClasses)
            before.assertGraph(originals)
            before.assertVertices(vertexExtents, originalVertices)
            nativeVertices(baselineLabels).getValue("gone").delete()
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
            assertEquals(source.physical(), assertIs<RID>((edge as EntityImpl).raw("out")).copyId())
            assertEquals(target.physical(), assertIs<RID>(edge.raw("in")).copyId())
            val vertices = graphVertices(pendingLabels, expected)
            val tx = activeTransaction
            val version = tx.mutationVersion
            val operation = assertNotNull(effectiveReadAtomicOperation)
            val result = reader.read(this)
            result.assertGraph(expected)
            result.assertVertices(vertexExtents, vertices)
            before.assertGraph(originals)
            before.assertVertices(vertexExtents, originalVertices)
            assertSame(tx, activeTransaction)
            assertTrue(tx.isActive)
            assertSame(operation, effectiveReadAtomicOperation)
            assertEquals(version, tx.mutationVersion)
            assertEquals(vertices, graphVertices(pendingLabels, expected))
            Triple(result, expected, vertices)
        }
        transaction(readOnly = true) {
            val fresh = nativeGraph(if (commit) changed else baseline)
            val stable = if (commit) originals.filterKeys { it == "keeper" || it == "unrelated" } else originals
            assertEquals(stable, fresh.filterKeys { it in stable })
            val vertices = graphVertices(if (commit) pendingLabels else baselineLabels, fresh)
            if (!commit) assertEquals(originalVertices.toSet(), vertices.toSet())
            val result = reader.read(this)
            result.assertGraph(fresh)
            result.assertVertices(extents(vertexClasses), vertices)
        }
        retained.assertGraph(pendingFacts)
        assertEquals(pendingVertices.groupingBy { it }.eachCount(), retained.vertices.groupingBy { it }.eachCount())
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
        val retained = transaction(commit = commit) {
            val vertexClass = schema.createVertexClass(PENDING_NODE)
            if (newEdgeClass) schema.createClass(edgeClass, schema.getClass(REL))
            val source = newVertex(PENDING_NODE).also { it.setProperty("marker", "provisional source") }
            val target = newVertex(PENDING_NODE).also { it.setProperty("marker", "provisional target") }
            val edge = source.addEdge(target, edgeClass).also { it.setProperty("marker", "provisional edge") }
            val pending = witness(edge, source, target)
            val extents = extents(pendingEdgeClasses)
            val vertexExtents = extents(listOf("V", NODE, PENDING_NODE))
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
            val vertices = graphVertices(
                setOf("source", "target", "provisional source", "provisional target"),
                mapOf("lone" to control, "provisional edge" to pending), edgeClass
            )
            result.assertRoster(extents, edges)
            result.assertVertices(vertexExtents, vertices)
            assertEquals((extents.values + vertexExtents.values).flatten().sorted(), opened.ids.sorted())
            assertSame(tx, activeTransaction)
            assertTrue(tx.isActive)
            assertEquals(version, tx.mutationVersion)
            val checkRetained: () -> Unit = {
                result.assertRoster(extents, edges)
                result.assertVertices(vertexExtents, vertices)
            }
            checkRetained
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
            val freshExtents = extents(if (commit) pendingEdgeClasses else baseEdgeClasses)
            assertEquals(commit, schema.getClass(PENDING_NODE) != null)
            if (newEdgeClass) assertEquals(commit, schema.getClass(edgeClass) != null)
            val result = YouTrackDbRelationshipEvidenceReader().read(this)
            result.assertRoster(freshExtents, freshEdges)
            val vertexClasses = listOf("V", NODE) + if (commit) listOf(PENDING_NODE) else emptyList()
            val labels = setOf("source", "target") + if (commit) setOf("provisional source", "provisional target") else emptySet()
            result.assertVertices(extents(vertexClasses), graphVertices(labels, fresh, edgeClass))
        }
        retained()
    }

    private fun DatabaseSessionEmbedded.extents(names: List<String>) = names.associateWith { name ->
        schema.getClass(name).collectionIds.filter { it != ABSTRACT_COLLECTION_ID }.toSet()
    }

    private fun Evidence.assertRoster(extents: Map<String, Set<Int>>, expected: Set<EdgeFact>) {
        assertEquals(extents, completedEdgeExtents)
        assertEquals(expected.size, edges.size)
        assertEquals(expected, edges.toSet())
    }

    private fun Evidence.assertVertices(extents: Map<String, Set<Int>>, expected: List<VertexFact>) {
        assertEquals(extents, completedVertexExtents)
        assertEquals(expected.groupingBy { it }.eachCount(), vertices.groupingBy { it }.eachCount())
        assertTrue(vertices.all { it.id.collection in extents.getValue(it.concrete) })
    }

    @Test fun vertexAcquisitionFailurePropagatesWithoutChangingCallerWork() = checkReadFault(ReadFault.ACQUIRE)
    @Test fun laterHasNextFailurePropagates() = checkReadFault(ReadFault.HAS_NEXT)
    @Test fun laterNextFailurePropagates() = checkReadFault(ReadFault.NEXT)
    @Test fun laterCancellationPropagates() = checkReadFault(ReadFault.CANCEL)
    @Test fun presetInterruptAbortsBeforeAcquisition() = checkReadFault(ReadFault.PRESET_INTERRUPT)
    @Test fun inFlightInterruptAbortsPartialScan() = checkReadFault(ReadFault.IN_FLIGHT_INTERRUPT)
    @Test fun closeFailureAbortsAfterExhaustion() = checkReadFault(ReadFault.CLOSE)
    @Test fun closeFailureFollowsExistingSuppressedFailure() = checkReadFault(ReadFault.ITERATE_AND_CLOSE)
    @Test fun vertexInventoryFailurePropagatesAtRawEntries() = checkReadFault(ReadFault.INVENTORY)
    @Test fun vertexValueFailurePropagatesAtCollectionIsEmpty() = checkReadFault(ReadFault.VALUE)

    private enum class ReadFault {
        ACQUIRE, HAS_NEXT, NEXT, CANCEL, PRESET_INTERRUPT, IN_FLIGHT_INTERRUPT, CLOSE, ITERATE_AND_CLOSE,
        INVENTORY, VALUE
    }

    private fun checkReadFault(fault: ReadFault) {
        createClasses()
        val baseline = transaction {
            // More rows than own collections guarantees two rows in one extent without assuming placement.
            val source = node("source")
            val target = node("target")
            (0..extents(listOf(REL)).getValue(REL).size).associate { n ->
                val label = "seed edge $n"
                source.connect(target, label)
                label to ("source" to "target")
            }
        }
        transaction(commit = false) {
            val seeds = nativeGraph(baseline)
            val (extent, committedRows) = seeds.values.map { it.edge }.groupBy { it.collection }
                .entries.first { it.value.distinct().size >= 2 }
            val source = node("pending source") as VertexEntityImpl
            val target = node("pending target")
            val unrelated = node("unrelated write")
            val edge = source.connect(target, "pending edge")
            source.setPropertyInternal(SAMPLES, EntityLinkListImpl(source, listOf(edge.identity)))
            val pending = witness(edge, source, target)
            // Native iteration can deliver caller overlay rows before the committed rows.
            val knownRows = committedRows + listOf(pending.edge).filter { it.collection == extent }
            val graph = seeds + ("pending edge" to pending)
            val labels = setOf("source", "target", "pending source", "pending target", "unrelated write")
            val sourceRow = nativeVertices(labels).getValue("pending source")
            assertEquals(pending.source, sourceRow.physical())
            val sampleEntry = sourceRow.liveEntries().getValue(SAMPLES)
            assertEquals(PropertyTypeInternal.LINKLIST, sampleEntry.type)
            assertEquals(listOf(pending.edge), assertIs<List<*>>(sampleEntry.value).map {
                assertIs<Identifiable>(it).identity.copyId()
            })
            val extraFields = mapOf("pending source" to
                mapOf(SAMPLES to LiveField(Undeclared, PropertyTypeInternal.LINKLIST, ValueState.POPULATED)))
            val vertices = graphVertices(labels, graph, extraFields = extraFields)
            val edgeExtents = extents(listOf("E", REL, "SubRel"))
            val vertexExtents = extents(listOf("V", NODE))
            assertTrue(extent in edgeExtents.getValue(REL))
            val vertexIds = vertexExtents.values.flatten().toSet()

            for (injection in listOf(null, fault)) {
                val probe = FailureProbe(this, extent, vertexIds, injection)
                val substitute = probe.instrument(sourceRow)
                val reader = YouTrackDbRelationshipEvidenceReader { session, id ->
                    probe.open(session, id, pending.source, substitute)
                }
                val tx = activeTransaction
                tx.query("SELECT 1 AS value").use { query ->
                    val queries = activeQueries.toMap()
                    assertTrue(queries.isNotEmpty())
                    val version = tx.mutationVersion
                    val operation = assertNotNull(effectiveReadAtomicOperation)
                    val result = probe.runRead { reader.read(this) }

                    assertSame(tx, activeTransaction)
                    assertTrue(tx.isActive)
                    assertSame(operation, effectiveReadAtomicOperation)
                    assertEquals(version, tx.mutationVersion)
                    assertFalse(isClosed)
                    assertFalse(query.isClosed)
                    assertEquals(queries.keys, activeQueries.keys)
                    queries.forEach { (id, value) -> assertSame(value, activeQueries[id]) }
                    assertEquals(1, query.next().getProperty<Int>("value"))
                    assertSame<Any?>(edge, tx.getRecord(edge.identity))
                    assertSame<Any?>(unrelated, tx.getRecord(unrelated.identity))
                    assertEquals("pending edge", edge.getProperty<String>("marker"))
                    assertEquals("unrelated write", unrelated.getProperty<String>("marker"))
                    assertEquals(listOf(pending.edge), source.members(OUT))
                    assertEquals(listOf(pending.edge), (target as EntityImpl).members(IN))

                    probe.assertLifecycle(edgeExtents.values.flatten(), knownRows)
                    if (injection == null) {
                        val evidence = result.getOrThrow()
                        evidence.assertRoster(edgeExtents, graph.values.map { it.edgeFact() }.toSet())
                        evidence.assertVertices(vertexExtents, vertices)
                        assertEquals((edgeExtents.values + vertexExtents.values).flatten().sorted(), probe.attempts.sorted())
                        assertEquals(listOf("inventory", "exists:marker", "exists:$SAMPLES",
                            "isEmpty:$SAMPLES", "exists:$OUT"), probe.fieldActions)
                    } else {
                        val failure = assertNotNull(result.exceptionOrNull(), "Incomplete read returned evidence")
                        probe.assertFailure(failure)
                    }
                }
            }
        }
    }

    private data class ScanEvent(val action: String, val extent: Int)

    private inner class FailureProbe(
        private val session: DatabaseSessionEmbedded,
        private val extent: Int,
        private val vertexIds: Set<Int>,
        private val fault: ReadFault?
    ) {
        private val events = mutableListOf<ScanEvent>()
        private val rows = mutableListOf<Id>()
        private val seed = IllegalArgumentException("existing suppressed failure")
        private val cleanup = IllegalStateException("delegated close failure")
        private val primary = if (fault == ReadFault.CANCEL) CancellationException("later iteration cancelled")
            else IllegalStateException("injected $fault")
        val attempts get() = extentsFor("attempt")
        val fieldActions get() = events.map { it.action }.filter {
            it == "inventory" || it.startsWith("exists:") || it == "isEmpty:$SAMPLES"
        }

        init {
            if (fault == ReadFault.ITERATE_AND_CLOSE) primary.addSuppressed(seed)
        }

        private fun event(action: String, id: Int) { events.add(ScanEvent(action, id)) }
        private fun extentsFor(action: String) = events.filter { it.action == action }.map { it.extent }

        private fun fail(id: Int): Nothing {
            event("fault", id)
            throw primary
        }

        fun open(actual: DatabaseSessionEmbedded, id: Int, selected: Id, substitute: VertexEntityImpl): Cursor {
            assertSame(session, actual)
            event("attempt", id)
            if (fault == ReadFault.ACQUIRE && id in vertexIds) fail(id)
            val native = YouTrackDbRelationshipEvidenceReader.openNativeExtent(actual, id)
            event("acquired", id)
            var delivered = 0
            var available = false
            return object : Cursor {
                override fun hasNext(): Boolean {
                    event("hasNext", id)
                    if (id == extent && delivered == 1 &&
                        fault in setOf(ReadFault.HAS_NEXT, ReadFault.CANCEL, ReadFault.ITERATE_AND_CLOSE)) fail(id)
                    available = native.hasNext()
                    event(if (available) "available" else "exhausted", id)
                    return available
                }

                override fun next(): RecordAbstract {
                    event("next", id)
                    if (id == extent && delivered == 1 && fault == ReadFault.NEXT) {
                        assertTrue(available, "native hasNext must permit a later retrieval")
                        fail(id)
                    }
                    val row = native.next()
                    delivered++
                    if (id == extent) {
                        rows.add(row.physical())
                        if (delivered == 1 && fault == ReadFault.IN_FLIGHT_INTERRUPT) {
                            event("interrupt", id)
                            Thread.currentThread().interrupt()
                        }
                    }
                    return if (row.physical() == selected) substitute else row
                }

                override fun close() {
                    event("close", id)
                    native.close()
                    event("closed", id)
                    if (id == extent && fault == ReadFault.CLOSE) fail(id)
                    if (id == extent && fault == ReadFault.ITERATE_AND_CLOSE) {
                        event("cleanup fault", id)
                        throw cleanup
                    }
                }
            }
        }

        fun instrument(row: EntityImpl): VertexEntityImpl {
            val rid = row.identity
            val id = rid.collectionId
            val owner = assertNotNull(row.getImmutableSchemaClass(session))
            assertEquals(NODE, owner.name)
            val entries = row.liveEntries()
            // The test chooses the order. The later entry is independently live on this native row.
            val order = listOf("marker", SAMPLES, OUT)
            assertEquals(order.toSet(), entries.keys)
            assertEquals("pending source", entries.getValue("marker").value)
            assertIs<LinkBag>(entries.getValue(OUT).value)
            val roster = order.associateWith { name ->
                val native = entries.getValue(name)
                mockLike(native).apply {
                    // The reader reads these fields directly on the test entry.
                    type = native.type
                    value = if (name == SAMPLES) {
                        val list = assertIs<List<*>>(native.value)
                        object : Collection<Any?> by list {
                            override fun isEmpty(): Boolean {
                                event("isEmpty:$SAMPLES", id)
                                if (fault == ReadFault.VALUE) fail(id)
                                return list.isEmpty()
                            }
                        }
                    } else native.value
                    every { exists() } answers { event("exists:$name", id); native.exists() }
                }
            }
            return mockk<VertexEntityImpl>().also { vertex ->
                every { vertex.identity } returns rid
                every { vertex.getImmutableSchemaClass(any()) } answers {
                    assertSame(session, firstArg())
                    owner
                }
                every { vertex.rawEntries } answers {
                    event("inventory", id)
                    if (fault == ReadFault.INVENTORY) fail(id)
                    roster.entries
                }
            }
        }

        fun runRead(read: () -> Evidence): Result<Evidence> {
            val original = Thread.interrupted()
            val result: Result<Evidence>
            try {
                if (fault == ReadFault.PRESET_INTERRUPT) Thread.currentThread().interrupt()
                result = runCatching(read)
                assertEquals(fault == ReadFault.PRESET_INTERRUPT || fault == ReadFault.IN_FLIGHT_INTERRUPT,
                    Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
                if (original) Thread.currentThread().interrupt()
            }
            assertEquals(original, Thread.currentThread().isInterrupted)
            return result
        }

        fun assertLifecycle(edgeIds: List<Int>, knownRows: List<Id>) {
            val acquired = extentsFor("acquired")
            assertEquals(acquired, extentsFor("close"))
            assertEquals(acquired, extentsFor("closed"))
            assertEquals(acquired.size, acquired.toSet().size)
            if (fault == ReadFault.PRESET_INTERRUPT) {
                assertTrue(events.isEmpty())
                return
            }
            if (fault == ReadFault.ACQUIRE) {
                assertEquals(edgeIds.sorted(), acquired.sorted())
                val failed = attempts.last()
                assertTrue(failed in vertexIds)
                assertEquals(acquired + failed, attempts)
                assertEquals(ScanEvent("attempt", failed), events[events.lastIndex - 1])
                assertEquals(ScanEvent("fault", failed), events.last())
                assertEquals(acquired, events.dropLast(2).filter { it.action == "closed" }.map { it.extent })
                assertTrue(fieldActions.isEmpty())
                return
            }
            assertEquals(acquired, attempts)
            if (fault in setOf(ReadFault.HAS_NEXT, ReadFault.NEXT, ReadFault.CANCEL,
                    ReadFault.IN_FLIGHT_INTERRUPT, ReadFault.ITERATE_AND_CLOSE)) {
                val first = rows.single()
                assertTrue(first in knownRows, "first delegated RID $first must have a native witness in $knownRows")
                assertTrue(fieldActions.isEmpty())
            } else {
                assertEquals(knownRows.groupingBy { it }.eachCount(), rows.groupingBy { it }.eachCount())
            }
        }

        fun assertFailure(failure: Throwable) {
            if (fault == ReadFault.PRESET_INTERRUPT || fault == ReadFault.IN_FLIGHT_INTERRUPT) {
                assertEquals("Relationship evidence read interrupted", assertIs<InterruptedException>(failure).message)
            } else {
                assertSame(primary, failure)
            }
            val suppressed = failure.suppressed.toList()
            if (fault == ReadFault.ITERATE_AND_CLOSE) {
                assertEquals(2, suppressed.size)
                assertSame(seed, suppressed[0])
                assertSame(cleanup, suppressed[1])
            } else {
                assertTrue(suppressed.isEmpty())
            }

            val marker = when (fault) {
                ReadFault.PRESET_INTERRUPT, ReadFault.ACQUIRE -> return
                ReadFault.IN_FLIGHT_INTERRUPT -> "interrupt"
                else -> "fault"
            }
            val stop = events.indexOf(events.single { it.action == marker })
            val id = events[stop].extent
            val tail = listOf(ScanEvent("close", id), ScanEvent("closed", id))
            val expectedTail = when (fault) {
                ReadFault.CLOSE -> emptyList()
                ReadFault.ITERATE_AND_CLOSE -> tail + ScanEvent("cleanup fault", id)
                else -> tail
            }
            assertEquals(expectedTail, events.drop(stop + 1))
            when (fault) {
                ReadFault.CLOSE -> assertEquals(listOf("exhausted", "close", "closed"),
                    events.subList(stop - 3, stop).map { it.action })
                ReadFault.NEXT -> assertEquals(listOf("available", "next"),
                    events.subList(stop - 2, stop).map { it.action })
                ReadFault.INVENTORY -> assertEquals(listOf("inventory"), fieldActions)
                ReadFault.VALUE -> assertEquals(listOf("inventory", "exists:marker", "exists:$SAMPLES",
                    "isEmpty:$SAMPLES"), fieldActions)
                else -> Unit
            }
        }
    }

    @Test
    fun rejectsMutatingReadHooksBeforeAnyRecordAccess() {
        createClasses()
        val seed = loneSeed()
        for (id in listOf(seed.edge, seed.source)) transaction(commit = false) {
            assertCold(seed.edge, seed.source, seed.target)
            val hook = MutatingHook()
            val start = stats.loadedRecords
            registerHook(hook)
            try {
                val row = load<EntityImpl>(id.native())
                assertEquals("hook write", row.getProperty<String>("marker"))
                assertEquals(1L, (stats.loadedRecords - start).toLong(), "cold native load for $id")
                assertEquals(listOf(id), hook.calls, "native cold READ mutation control")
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

    private fun DatabaseSessionEmbedded.nativeVertices(labels: Set<String>): Map<String, EntityImpl> =
        activeTransaction.query("select from V").use { rows ->
            val byMarker = rows.entityStream().iterator().asSequence().map { assertIs<EntityImpl>(it) }
                .groupBy { assertNotNull(it.getProperty<String>("marker")) }
            assertEquals(labels, byMarker.keys)
            byMarker.mapValues { (_, matches) -> matches.single() }
        }

    private fun DatabaseSessionEmbedded.graphVertices(
        labels: Set<String>, graph: Map<String, Witness>, provisionalEdgeClass: String = REL,
        extraFields: Map<String, Map<String, LiveField>> = emptyMap()
    ): List<VertexFact> = nativeVertices(labels).map { (label, row) ->
        val id = row.physical()
        val entries = row.liveEntries()
        val marker = entries.getValue("marker")
        assertEquals(label, marker.value)
        val fields = mutableMapOf("marker" to LiveField(Undeclared, marker.type, ValueState.VALUE))
        for ((fieldPrefix, end) in listOf("out_" to Witness::source, "in_" to Witness::target)) {
            for ((edgeClass, edges) in graph.entries.groupBy { (name, _) ->
                if (name == "provisional edge") provisionalEdgeClass else REL
            }) {
                val field = fieldPrefix + edgeClass
                val expected = edges.map { it.value }.filter { end(it) == id }.map { it.edge }
                if (expected.isEmpty()) {
                    assertNull(entries[field], "$label $field")
                } else {
                    assertEquals(expected.groupingBy { it }.eachCount(), row.members(field).groupingBy { it }.eachCount())
                    val entry = entries.getValue(field)
                    assertIs<LinkBag>(entry.value)
                    assertTrue(entry.type == null || entry.type == PropertyTypeInternal.LINKBAG)
                    fields[field] = LiveField(Undeclared, entry.type, ValueState.POPULATED)
                }
            }
        }
        fields.putAll(extraFields[label].orEmpty())
        assertEquals(fields.keys, entries.keys, label)
        val concrete = if (label.startsWith("provisional ")) PENDING_NODE else NODE
        assertEquals(concrete, row.getImmutableSchemaClass(this)?.name)
        VertexFact(concrete, id.evidenceId(), fields)
    }

    private fun EntityImpl.liveEntries() = rawEntries.filter { it.value.exists() }.associate { it.key to it.value }

    private fun DatabaseSessionEmbedded.node(label: String, concrete: String = NODE): Vertex =
        newVertex(concrete).also { it.setProperty("marker", label) }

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
        const val CHILD = "Child"
        const val BASE_HELPER = "baseHelper"
        const val CHILD_HELPER = "childHelper"
        const val REL = "Rel"
        const val PENDING_NODE = "PendingNode"
        const val PENDING_REL = "PendingRel"
        const val SAMPLES = "samples"
        const val OUT = "out_Rel"
        const val IN = "in_Rel"
        private inline fun <reified T : Any> mockLike(@Suppress("UNUSED_PARAMETER") exemplar: T): T = mockk<T>()
        fun RID.copyId() = Id(collectionId, collectionPosition)
        fun DBRecord.physical() = identity.copyId()
    }
}
