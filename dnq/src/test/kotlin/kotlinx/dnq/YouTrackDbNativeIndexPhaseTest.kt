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
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package kotlinx.dnq

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.*
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.PropertyType.PRIMITIVE
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbNativeIndexPhaseTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val property = DeclarationPropertyId("PluginFile", "back")
    private val slot = LinkSlotId("S", "back")
    private val selections = listOf(RelationshipSchemaSelection(property, slot))
    private val label = "Origin__local_link"
    private val out = "out_$label"
    private val helper = "local_targetEntityId"
    private val scalar = "Sub_rank_unique"
    private val solo = "Sub_${out}_unique"
    private val mixed = "Sub_${out}_zScope_unique"
    private val all = setOf(scalar, solo, mixed)

    // Four different identities: declaration, registered host, edge-label origin and index owner.
    private fun capture(vararg links: List<String>, target: String = "Target"): CompleteDeclarationCapture {
        fun scalar(key: String, type: String) = ScalarDeclaration(DeclarationPropertyId("S", key), key, PRIMITIVE, type,
            null, IndexingIntent.DEFAULT, DeclarationRequirement.OPTIONAL)
        val keys = listOf(listOf("rank"), *links)
        val slots = mutableMapOf<IndexFieldAddress, LinkSlotId>()
        val indexes = keys.mapIndexed { i, fields -> IndexDeclaration("Sub", fields.mapIndexed { j, key ->
            if (key == "back") {
                slots[IndexFieldAddress("Sub", i, j)] = slot
                IndexFieldDeclaration("local", false)
            } else IndexFieldDeclaration(key, true)
        }) }
        val types = listOf(
            TypeDeclaration("Origin", false, emptyList(), NATURAL),
            TypeDeclaration("S", false, emptyList(), NATURAL,
                scalars = listOf(scalar("rank", "Int"), scalar("zScope", "String")),
                endpoints = listOf(EndpointDeclaration(property, "local", "local", target, null, null,
                    _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration("Sub", false, listOf("S"), NATURAL, indexes = indexes),
            TypeDeclaration("Leaf", false, listOf("S", "Sub"), NATURAL),
            TypeDeclaration("Empty", false, listOf("S", "Sub"), NATURAL),
            TypeDeclaration("Sibling", false, listOf("S"), NATURAL),
            TypeDeclaration("Target", false, emptyList(), NATURAL),
            TypeDeclaration("TargetChild", false, listOf("Target"), NATURAL)
        ).associateBy { it.name }
        return CompleteDeclarationCapture(ModelDeclarations(types), mapOf(slot to LinkProvenance(NATURAL, emptyList(), "Origin")),
            emptyList(), emptyList(), mapOf(ScalarSlotId("S", "rank") to null, ScalarSlotId("S", "zScope") to null),
            types.mapValues { emptyList() }, types.mapValues { if (it.key == "Sub") keys else emptyList() }, slots)
    }

    private fun YouTrackDBImpl.phase(action: DatabaseSessionEmbedded.() -> Unit) =
        open("candidate", "admin", "password").use(action)

    private fun DatabaseSessionEmbedded.setup(model: CompleteDeclarationCapture) {
        candidateSetup(model, selections)
        schema.getClass("S").createProperty("rank", INTEGER)
        schema.getClass("S").createProperty("zScope", STRING).setCollate("ci")
    }

    private fun DatabaseSessionEmbedded.edit(model: CompleteDeclarationCapture, owner: String, target: String?): RelationshipEditReceipt {
        val view = YouTrackDbBoundRelationshipView.prepare(this, model, selections, nativeIndexes = model.indexLinkSlots.keys)
        val source = candidateRow("S", owner)
        val plan = if (target == null) YouTrackDbRelationshipEditPlan.clear(view, source, slot)
            else YouTrackDbRelationshipEditPlan.set(view, source, slot, candidateRow("Target", target))
        return YouTrackDbRelationshipWriter(this).apply(plan)
    }

    private fun YouTrackDBImpl.seed(model: CompleteDeclarationCapture, scope: String = "Two", explicitNull: Boolean = false) {
        candidateWrite { setup(model) }
        candidateWrite {
            fun row(type: String, rank: Int, code: String, marker: String) = candidateVertex(type, rank.toLong(), marker).also {
                it.setProperty("rank", rank)
                it.setProperty("zScope", code)
            }
            val missing = row("Sub", 1, "One", "missing")
            if (explicitNull) missing.setPropertyInternal(out, null)
            row("Leaf", 2, scope, "source")
            row("Sibling", 2, scope, "sibling")
            candidateVertex("TargetChild", 1, "old")
            candidateVertex("Target", 2, "new")
        }
        candidateWrite {
            edit(model, "source", "old")
            edit(model, "sibling", "new")
        }
    }

    private fun DatabaseSessionEmbedded.installed(name: String) = assertNotNull(sharedContext.indexManager.getIndex(this, name))

    private fun DatabaseSessionEmbedded.entries(name: String): Map<Any?, RID> = buildMap {
        val index = installed(name)
        index.stream(this@entries).use { rows -> for (row in rows) assertNull(put(row.first, row.second)) }
        index.getNullKeyRids(this@entries, true).use { rows -> for (id in rows) assertNull(put(null, id)) }
    }

    private enum class InitialBag { ABSENT, NULL, EMPTY }
    private enum class Order { SCOPE_FIRST, LINK_FIRST }

    private fun EntityImpl.assertBag(state: InitialBag) {
        val live = rawEntries.filter { it.key == out && it.value.exists() }
        when (state) {
            InitialBag.ABSENT -> assertTrue(live.isEmpty())
            InitialBag.NULL -> assertNull(live.single().value.value)
            InitialBag.EMPTY -> assertFalse(assertIs<LinkBag>(live.single().value.value).iterator().hasNext())
        }
    }

    private fun YouTrackDBImpl.checkRows(
        model: CompleteDeclarationCapture, target: String?, scope: String = "two", initial: InitialBag = InitialBag.ABSENT,
        order: Order? = Order.SCOPE_FIRST, soloDue: Boolean = true
    ): RID? = candidateRead {
        val source = candidateRow("Leaf", "source")
        val missing = candidateRow("Sub", "missing")
        val destination = target?.let { candidateRow("Target", it).identity }
        val sibling = CandidateEdge(label, candidateRow("Sibling", "sibling").identity, candidateRow("Target", "new").identity)
        if (destination == null) assertCandidateGraph(model, selections, sibling)
        else assertCandidateGraph(model, selections, sibling, CandidateEdge(label, source.identity, destination))
        missing.assertBag(initial)
        val bag = assertIs<LinkBag>(source.rawEntries.single { it.key == out && it.value.exists() }.value.value)
        val edge = if (destination == null) {
            assertFalse(bag.iterator().hasNext())
            null
        } else bag.iterator().asSequence().single().also { assertEquals(destination, it.secondaryRid()) }.primaryRid()
        assertEquals(mapOf<Any?, RID>(1 to missing.identity, 2 to source.identity), entries(scalar))
        val targets = listOf("old", "new").map { candidateRow("Target", it).identity }
        fun point(name: String, key: Any, owner: RID?) {
            assertEquals(listOfNotNull(owner), installed(name).getRids(this, key).use { it.toList() }, "$name [$key]")
        }
        if (soloDue) {
            val expected = mutableMapOf<Any?, RID>()
            if (initial != InitialBag.EMPTY) expected[null] = missing.identity
            if (destination != null) expected[destination] = source.identity
            assertEquals(expected, entries(solo))
            for (id in targets) point(solo, id, source.identity.takeIf { id == destination })
        }
        if (order != null) {
            fun key(code: String, id: RID?) = when (order) {
                Order.SCOPE_FIRST -> CompositeKey(code, id)
                Order.LINK_FIRST -> CompositeKey(id, code)
            }
            val fields = when (order) {
                Order.SCOPE_FIRST -> listOf("zScope collate ci", "$out by value")
                Order.LINK_FIRST -> listOf("$out by value", "zScope collate ci")
            }
            assertEquals(fields, installed(mixed).definition.fieldsToIndex)
            assertEquals(mapOf<Any?, RID>(key("one", null) to missing.identity, key(scope, destination) to source.identity), entries(mixed))
            point(mixed, key("one", null), missing.identity)
            point(mixed, key("two", null), source.identity.takeIf { destination == null })
            for (id in targets) point(mixed, key(scope, id), source.identity.takeIf { id == destination })
        }
        edge
    }

    @Test fun inheritedWriterReplacementLastClearAndReopenPreserveExactCumulativeKeys() {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        val model = capture(listOf("back"), listOf("zScope", "back"))
        val indexes = model.nativeIndexPhases(false, emptySet())
        val before = store.open {
            seed(model)
            val prep = setOf(scalar, solo)
            phase { indexes.build(this, prep, emptySet()) }
            candidateWrite { assertTrue(edit(model, "missing", null).removals.isEmpty()) }
            phase { indexes.build(this, setOf(mixed), prep) }
            checkRows(model, "old")
            val duplicate = assertFailsWith<RecordDuplicatedException> { candidateWrite { edit(model, "missing", "old") } }
            assertEquals(solo, duplicate.indexName)
            phase { indexes.verify(this, all) }
            checkRows(model, "old")
            candidateWrite { edit(model, "source", "new") }
            phase { indexes.verify(this, all) }
            val replaced = assertNotNull(checkRows(model, "new"))
            candidateWrite(commit = false) { assertEquals(replaced, edit(model, "source", null).removals.single().rid) }
            phase { indexes.verify(this, all) }
            assertEquals(replaced, checkRows(model, "new"))
            candidateWrite { assertEquals(replaced, edit(model, "source", null).removals.single().rid) }
            phase { indexes.verify(this, all) }
            checkRows(model, null)
            candidateWrite { assertTrue(edit(model, "source", null).removals.isEmpty()) }
            val secondAbsent = assertFailsWith<RecordDuplicatedException> {
                candidateWrite { candidateVertex("Sub", 3, "extra").apply { setProperty("rank", 3); setProperty("zScope", "Three") } }
            }
            assertEquals(solo, secondAbsent.indexName)
            candidateRead { all.associateWith { installed(it).indexId } }
        }
        store.open(create = false) {
            phase { indexes.verify(this, all) }
            checkRows(model, null)
            candidateRead { assertEquals(before, all.associateWith { installed(it).indexId }) }
        }
    }

    @Test fun scalarFirstLastClearConflictsOnCollatedScope() = checkTuple(Order.SCOPE_FIRST, InitialBag.NULL)
    @Test fun linkFirstLastClearConflictsOnCollatedScope() = checkTuple(Order.LINK_FIRST, InitialBag.NULL)
    @Test fun scalarFirstClearConflictsWithUntouchedSource() = checkTuple(Order.SCOPE_FIRST, InitialBag.ABSENT)
    @Test fun linkFirstClearConflictsWithUntouchedSource() = checkTuple(Order.LINK_FIRST, InitialBag.ABSENT)
    @Test fun scalarFirstClearConflictsWithPreviouslyClearedSource() = checkTuple(Order.SCOPE_FIRST, InitialBag.EMPTY)
    @Test fun linkFirstClearConflictsWithPreviouslyClearedSource() = checkTuple(Order.LINK_FIRST, InitialBag.EMPTY)

    private fun checkTuple(order: Order, initial: InitialBag) {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        val fields = if (order == Order.SCOPE_FIRST) listOf("zScope", "back") else listOf("back", "zScope")
        val soloDue = initial == InitialBag.EMPTY
        val model = if (soloDue) capture(listOf("back"), fields) else capture(fields)
        val indexes = model.nativeIndexPhases(false, emptySet())
        val due = if (soloDue) all else setOf(scalar, mixed)
        val before = store.open {
            seed(model, scope = "ONE", explicitNull = initial == InitialBag.NULL)
            if (initial == InitialBag.EMPTY) {
                candidateWrite { edit(model, "missing", "new") }
                candidateWrite { assertEquals(1, edit(model, "missing", null).removals.size) }
            }
            candidateRead { candidateRow("Sub", "missing").assertBag(initial) }
            phase { indexes.build(this, due, emptySet()) }
            val edge = assertNotNull(checkRows(model, "old", "one", initial, order, soloDue))
            phase {
                val tx = begin()
                try {
                    assertEquals(edge, edit(model, "source", null).removals.single().rid)
                    val failure = assertFailsWith<RecordDuplicatedException> { tx.commit() }
                    assertEquals(mixed, failure.indexName)
                } finally {
                    activeTransactionOrNull?.rollback()
                }
            }
            phase { indexes.verify(this, due) }
            assertEquals(edge, checkRows(model, "old", "one", initial, order, soloDue))
            edge
        }
        store.open(create = false) {
            phase { indexes.verify(this, due) }
            assertEquals(before, checkRows(model, "old", "one", initial, order, soloDue))
            candidateWrite { candidateRow("Leaf", "source").setProperty("zScope", "Two") }
            candidateWrite { assertEquals(before, edit(model, "source", null).removals.single().rid) }
            phase { indexes.verify(this, due) }
            checkRows(model, null, "two", initial, order, soloDue)
        }
        store.open(create = false) {
            phase { indexes.verify(this, due) }
            checkRows(model, null, "two", initial, order, soloDue)
        }
    }

    private fun YouTrackDBImpl.duplicateEdges(): Pair<RID, Map<RID, RID>> = candidateRead {
        val target = candidateRow("Target", "old")
        val incoming = target.bag("in_$label")!!.iterator().asSequence().map { it.primaryRid() to it.secondaryRid() }.toList()
        val byEdge = buildMap<RID, RID> {
            for ((type, marker) in listOf("Sub" to "missing", "Leaf" to "source")) {
                val source = candidateRow(type, marker)
                val pair = source.bag(out)!!.iterator().asSequence().single()
                assertEquals(target.identity, pair.secondaryRid())
                val edge = activeTransaction.loadEdge(pair.primaryRid()) as EntityImpl
                fun endpoint(name: String) = edge.rawEntries.single { it.key == name && it.value.exists() }.value.value
                assertEquals(source.identity, endpoint("out"))
                assertEquals(target.identity, endpoint("in"))
                assertNull(put(pair.primaryRid(), source.identity))
            }
        }
        assertEquals(2, incoming.size)
        assertEquals(byEdge, incoming.toMap())
        target.identity to byEdge
    }

    @Test fun duplicateFillUsesLogicalSlotAndFreshRetrySeesExplicitNull() {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        val model = capture(listOf("back"))
        val indexes = model.nativeIndexPhases(false, emptySet())
        val prep = setOf(scalar)
        val before = store.open {
            seed(model)
            phase { indexes.build(this, prep, emptySet()) }
            candidateWrite { edit(model, "missing", "old") }
            val edges = duplicateEdges()
            phase {
                val error = assertFailsWith<UniqueIndexViolationException> { indexes.build(this, setOf(solo), prep) }
                assertEquals("Sub", error.type)
                assertEquals("local", error.propertyName)
                assertEquals(solo, assertIs<RecordDuplicatedException>(error.cause).indexName)
                assertFalse(schema.indexExists(solo))
            }
            assertEquals(edges, duplicateEdges())
            edges
        }
        store.open(create = false) {
            assertEquals(before, duplicateEdges())
            candidateWrite { edit(model, "missing", null) }
            candidateWrite { candidateRow("Sub", "missing").setPropertyInternal(out, null) }
            phase { indexes.build(this, setOf(solo), prep) }
            checkRows(model, "old", initial = InitialBag.NULL, order = null)
        }
        store.open(create = false) {
            phase { indexes.verify(this, setOf(scalar, solo)) }
            checkRows(model, "old", initial = InitialBag.NULL, order = null)
        }
    }

    @Test fun twoWriterSlotsPreserveOrderedProductsAndRequireIntactPreparationContentsAfterReopen() {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        val left = LinkSlotId("S", "left")
        val right = LinkSlotId("S", "right")
        fun endpoint(slot: LinkSlotId, name: String) = EndpointDeclaration(DeclarationPropertyId("S", slot.key), name, name,
            "Target", null, null, _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
        val west = endpoint(left, "west")
        val east = endpoint(right, "east")
        val links = listOf(RelationshipSchemaSelection(west.property, left), RelationshipSchemaSelection(east.property, right))
        val first = IndexFieldDeclaration("west", false)
        val types = listOf(
            TypeDeclaration("S", false, emptyList(), NATURAL, endpoints = listOf(west, east),
                scalars = listOf(ScalarDeclaration(DeclarationPropertyId("S", "zScope"), "zScope", PRIMITIVE, "String",
                    null, IndexingIntent.DEFAULT, DeclarationRequirement.OPTIONAL))),
            TypeDeclaration("Sub", false, listOf("S"), NATURAL, indexes = listOf(
                IndexDeclaration("Sub", listOf(first)),
                IndexDeclaration("Sub", listOf(first, IndexFieldDeclaration("zScope", true), IndexFieldDeclaration("east", false))))),
            TypeDeclaration("Leaf", false, listOf("S", "Sub"), NATURAL),
            TypeDeclaration("Target", false, emptyList(), NATURAL)
        )
        val model = candidateCapture(types, mapOf(IndexFieldAddress("Sub", 0, 0) to left,
            IndexFieldAddress("Sub", 1, 0) to left, IndexFieldAddress("Sub", 1, 2) to right)).copy(
            scalarInstallers = mapOf(ScalarSlotId("S", "zScope") to null),
            inheritedScalarIndexes = types.associate { it.name to emptyList() },
            indexKeys = types.associate { it.name to if (it.name == "Sub")
                listOf(listOf("left"), listOf("left", "zScope", "right")) else emptyList() })
        val indexes = model.nativeIndexPhases(false, emptySet())
        val prep = "Sub_out_S__west_link_unique"
        val product = "Sub_out_S__east_link_out_S__west_link_zScope_unique"
        val due = setOf(prep, product)
        fun DatabaseSessionEmbedded.change(side: LinkSlotId, marker: String, remove: Boolean = false): RelationshipEditReceipt {
            val view = YouTrackDbBoundRelationshipView.prepare(this, model, links, model.indexLinkSlots.keys)
            val source = candidateRow("Leaf", "source")
            val target = candidateRow("Target", marker)
            val plan = if (remove) YouTrackDbRelationshipEditPlan.remove(view, source, side, target)
                else YouTrackDbRelationshipEditPlan.add(view, source, side, target)
            return YouTrackDbRelationshipWriter(this).apply(plan)
        }
        fun DatabaseSessionEmbedded.prove(repeated: Boolean, damaged: Boolean = false) {
            val source = candidateRow("Leaf", "source").identity
            val missing = candidateRow("Sub", "missing").identity
            val (a, b, c, d, e) = listOf("a", "b", "c", "d", "e").map { candidateRow("Target", it).identity }
            val graph = mutableListOf(CandidateEdge("S__west_link", source, b), CandidateEdge("S__west_link", source, e),
                CandidateEdge("S__east_link", source, c), CandidateEdge("S__east_link", source, d))
            if (repeated) repeat(2) { graph += CandidateEdge("S__west_link", source, a) }
            assertCandidateGraph(model, links, *graph.toTypedArray())
            assertEquals(listOf("out_S__west_link by value", "zScope collate ci", "out_S__east_link by value"),
                installed(product).definition.fieldsToIndex)
            val keys = mutableMapOf<Any?, RID>(null to missing, b to if (damaged) missing else source, e to source)
            val tuples = mutableMapOf<Any?, RID>(CompositeKey(null, "missing", null) to missing,
                CompositeKey(b, "mixed", c) to source, CompositeKey(b, "mixed", d) to source,
                CompositeKey(e, "mixed", c) to source, CompositeKey(e, "mixed", d) to source)
            if (repeated) {
                keys[a] = source
                tuples[CompositeKey(a, "mixed", c)] = source
                tuples[CompositeKey(a, "mixed", d)] = source
            }
            assertEquals(keys, entries(prep))
            assertEquals(tuples, entries(product))
        }
        store.open {
            candidateWrite {
                candidateSetup(model, links)
                schema.getClass("S").createProperty("zScope", STRING).setCollate("ci")
            }
            candidateWrite {
                val source = candidateVertex("Leaf", 1, "source").apply { setProperty("zScope", "Before") }
                candidateVertex("Sub", 2, "missing").setProperty("zScope", "Missing")
                val a = candidateVertex("Target", 1, "a")
                for ((i, name) in listOf("b", "c", "d", "e").withIndex()) candidateVertex("Target", 2L + i, name)
                // A pre-existing graph can contain two distinct edges to a target; add() forbids creating the second.
                repeat(2) { source.addEdge(a, "S__west_link") }
            }
            candidateWrite { change(left, "b"); change(right, "c"); change(right, "d") }
            phase { indexes.build(this, setOf(prep), emptySet()) }
            candidateWrite { change(left, "e"); candidateRow("Leaf", "source").setProperty("zScope", "MiXeD") }
            phase { indexes.build(this, setOf(product), setOf(prep)) }
            candidateRead { prove(repeated = true) }
            for (commit in listOf(false, true)) {
                candidateWrite(commit) { assertEquals(2, change(left, "a", remove = true).removals.map { it.rid }.toSet().size) }
                phase { indexes.verify(this, due) }
                candidateRead { prove(repeated = !commit) }
            }
        }
        store.open(create = false) {
            phase { indexes.verify(this, due) }
            candidateRead { prove(repeated = false) }
            candidateWrite {
                val index = installed(prep)
                val b = candidateRow("Target", "b").identity
                index.remove(activeTransaction, b, candidateRow("Leaf", "source").identity)
                index.put(activeTransaction, b, candidateRow("Sub", "missing").identity)
            }
        }
        store.open(create = false) {
            phase {
                val failure = assertFailsWith<IllegalStateException> { indexes.build(this, setOf(product), setOf(prep)) }
                assertContains(failure.message.orEmpty(), prep)
                assertContains(failure.message.orEmpty(), "missingCount=1, unexpectedCount=1")
            }
            candidateRead { prove(repeated = false, damaged = true) }
        }
    }

    @Test fun incompleteOrConflictingLaterStorageBlocksEarlierScalarCreation() {
        val model = capture(listOf("zScope", "back"))
        val address = IndexFieldAddress("Sub", 1, 1)
        for (error in listOf("REFERENT", "UnknownChild", "Empty", "Empty.$helper", "Missing registered link slot")) {
            RelationshipCandidateStore(folder.newFolder()).open {
                candidateWrite {
                    setup(if (error == "REFERENT") capture(listOf("zScope", "back"), target = "TargetChild") else model)
                    if (error == "UnknownChild") candidateClass(error, 10, "Sub")
                    if (error == "Empty") schema.getClass("Empty").createProperty(out, LINKBAG, schema.getClass(label))
                    if (error == "Empty.$helper") schema.getClass("Empty").createProperty(helper, LINKBAG, schema.getClass("Target"))
                }
                val current = if (error == "Missing registered link slot")
                    model.copy(indexLinkSlots = mapOf(address to LinkSlotId("Sub", "back"))) else model
                val indexes = current.nativeIndexPhases(false, emptySet())
                phase {
                    val failure = assertFailsWith<IllegalStateException> { indexes.build(this, setOf(scalar), emptySet()) }
                    assertContains(failure.message.orEmpty(), address.toString())
                    assertContains(failure.message.orEmpty(), error)
                    assertFalse(schema.indexExists(scalar))
                }
            }
        }
    }

    @Test fun rawHelperPresenceOnZeroEdgeSourceBlocksNativeOnlyBuildAndReuse() {
        val model = capture(listOf("back"))
        val indexes = model.nativeIndexPhases(false, emptySet())
        val due = setOf(scalar, solo)
        for (reuse in listOf(false, true)) RelationshipCandidateStore(folder.newFolder()).open {
            seed(model)
            candidateWrite { candidateRow("Sibling", "sibling").setPropertyInternal(helper, null) }
            if (reuse) phase { indexes.build(this, due, emptySet()) }
            candidateWrite { candidateRow("Sub", "missing").setPropertyInternal(helper, if (reuse) LinkBag(this) else null) }
            phase {
                val failure = assertFailsWith<IllegalStateException> { indexes.build(this, due, emptySet()) }
                assertContains(failure.message.orEmpty(), "Occupied helper [Sub.$helper]")
                assertContains(failure.message.orEmpty(), IndexFieldAddress("Sub", 1, 0).toString())
                assertEquals(reuse, schema.indexExists(scalar))
                assertEquals(reuse, schema.indexExists(solo))
            }
            candidateRead {
                val raw = candidateRow("Sub", "missing").rawEntries.single { it.key == helper && it.value.exists() }.value
                if (reuse) assertFalse(assertIs<LinkBag>(raw.value).iterator().hasNext()) else assertNull(raw.value)
            }
        }
    }

    @Test fun rejectsWrongEdgeOrTargetAndRechecksIncomingEvenWhenAnInstalledIndexStillMatches() {
        val model = capture(listOf("back"))
        val indexes = model.nativeIndexPhases(false, emptySet())
        val due = setOf(scalar, solo)
        for (fault in listOf("primary", "secondary", "incoming")) RelationshipCandidateStore(folder.newFolder()).open {
            seed(model)
            if (fault == "incoming") phase { indexes.build(this, due, emptySet()) }
            candidateWrite {
                val source = candidateRow("Leaf", "source")
                val target = candidateRow("Target", "old")
                fun edge(owner: String) = candidateRow("S", owner).bag(out)!!.iterator().next().primaryRid()
                if (fault == "incoming") target.setPropertyInternal("in_$label", LinkBag(this))
                else {
                    val primary = edge(if (fault == "primary") "sibling" else "source")
                    val secondary = if (fault == "secondary") candidateRow("Target", "new").identity else target.identity
                    source.setPropertyInternal(out, LinkBag(this).apply { add(primary, secondary) })
                }
            }
            phase {
                val failure = assertFailsWith<IllegalStateException> { indexes.build(this, due, emptySet()) }
                val reason = when (fault) {
                    "primary" -> "Unexpected stored ID"
                    "secondary" -> "Wrong stored opposite ID"
                    else -> "Missing stored members"
                }
                assertContains(failure.message.orEmpty(), reason)
                assertEquals(fault == "incoming", schema.indexExists(scalar))
                assertEquals(fault == "incoming", schema.indexExists(solo))
            }
            if (fault == "incoming") candidateRead {
                assertEquals(mapOf<Any?, RID>(null to candidateRow("Sub", "missing").identity,
                    candidateRow("Target", "old").identity to candidateRow("Leaf", "source").identity), entries(solo))
            }
        }
    }
}
