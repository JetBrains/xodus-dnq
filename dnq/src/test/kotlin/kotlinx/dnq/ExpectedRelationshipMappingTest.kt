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
package kotlinx.dnq

import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd
import kotlinx.dnq.util.*
import kotlinx.dnq.util.LinkStorageRole.*
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExpectedRelationshipMappingTest {
    @Test
    fun scriptProjectionKeepsOnlyClosedEndpointHierarchiesAndSyntheticEnds() {
        val model = capture(
            vertex("Root", endpoint("Root", "current")), vertex("Source", ancestors = listOf("Root")),
            vertex("Child", ancestors = listOf("Root", "Source")), vertex("Sibling", ancestors = listOf("Root")),
            vertex("Target"), vertex("TargetChild", ancestors = listOf("Target")), vertex("Independent"),
        )
        val projector = ScriptRelationshipProjection(model)
        val forward = ScriptRelationshipEnd("Source", "historic", _0_1)
        val reverse = ScriptRelationshipEnd("Target", "previousSources", _0_n)
        val projection = projector.forScriptRelationship(ScriptRelationship(forward, "Target", reverse))
        assertEquals(setOf("Root", "Source", "Child", "Target", "TargetChild"), projection.declarations.types.keys)
        assertEquals(emptyList(), projection.declarations.types.getValue("Root").endpoints)

        val mapping = ExpectedRelationshipMapping(projection, RelationshipLabelLayout.DNQ_RUNTIME)
        val selected = mapping.select(DeclarationPropertyId("Source", "historic"), LinkSlotId("Source", "historic"))
        val opposite = mapping.select(
            DeclarationPropertyId("Target", "previousSources"), LinkSlotId("Target", "previousSources"),
        )
        assertEquals(setOf("Source", "Child"), selected.use.effectiveSources)
        assertEquals(setOf("Target", "TargetChild"), opposite.use.effectiveSources)
        assertEquals(opposite.use.end.declaration.property, selected.use.end.declaration.oppositeProperty)

        val directed = projector.forScriptRelationship(ScriptRelationship(forward, "Target"))
        assertEquals(emptyList(), directed.declarations.types.getValue("Target").endpoints)
        assertEquals(setOf(LinkSlotId("Source", "historic")), directed.links.keys)
    }

    @Test
    fun scriptProjectionRejectsNativeNameCollisionsOutsideTheSlice() {
        val source = vertex("Source")
        val target = vertex("Target")
        val descriptor = ScriptRelationship(ScriptRelationshipEnd("Source", "old/name", _0_1), "Target")
        val label = declaredEdgeClassName("Source", "old/name")
        val competingScalar = vertex("Other").copy(scalars = listOf(
            ScalarDeclaration(DeclarationPropertyId("Other", "legacy"), "IN_$label", PropertyType.PRIMITIVE,
                "String", null, IndexingIntent.FORCE_OFF, DeclarationRequirement.OPTIONAL),
        ))
        for (unrelated in listOf(vertex(label.uppercase()), competingScalar, vertex("source"))) {
            assertFailsWith<IllegalArgumentException> {
                ScriptRelationshipProjection(capture(source, target, unrelated)).forScriptRelationship(descriptor)
            }
        }
        val rawNameScalar = competingScalar.copy(scalars = competingScalar.scalars.map {
            it.copy(databaseName = "IN_OLD_NAME_LINK")
        })
        for (unrelated in listOf(vertex("OLD/NAME_LINK"), rawNameScalar)) {
            val projection = ScriptRelationshipProjection(capture(source, target, unrelated)).forScriptRelationship(descriptor)
            assertEquals(setOf("Source", "Target"), projection.declarations.types.keys)
        }
    }

    @Test
    fun inheritanceAndSameNameOverrideRequireTheExactDeclarationAndSlot() {
        for (overridden in listOf(false, true)) {
            val child = vertex("Child", ancestors = listOf("Base")).let {
                if (overridden) it.copy(endpoints = listOf(endpoint("Child", "link", raw = "db_link"))) else it
            }
            val mapping = ExpectedRelationshipMapping(capture(
                vertex("Base", endpoint("Base", "link", raw = "db_link")), child, vertex("Target")),
                RelationshipLabelLayout.DNQ_RUNTIME)
            val base = mapping.select(DeclarationPropertyId("Base", "link"), LinkSlotId("Base", "link"))
            assertEquals("Base__db_link_link", base.label)
            assertEquals(DeclarationPropertyId("Base", "link"), base.use.end.declaration.property)
            assertEquals(LinkSlotId("Base", "link"), base.use.end.slot)
            assertEquals(setOf("Base", "Child"), base.use.effectiveSources)
            assertEquals(ExpectedLinkStorage("Base", "out_Base__db_link_link", OUTGOING,
                "Base__db_link_link", _0_1), base.edge.storage[2])
            assertFailsWith<IllegalArgumentException> {
                mapping.select(DeclarationPropertyId("Base", "link"), LinkSlotId("Child", "link"))
            }
            if (overridden) {
                val local = mapping.select(DeclarationPropertyId("Child", "link"), LinkSlotId("Child", "link"))
                assertEquals("Child__db_link_link", local.label)
                assertEquals(DeclarationPropertyId("Child", "link"), local.use.end.declaration.property)
                assertEquals(ExpectedLinkStorage("Child", "out_Child__db_link_link", OUTGOING,
                    "Child__db_link_link", _0_1), local.edge.storage[2])
            }
        }
    }

    @Test
    fun runtimeLabelsAllowTheSameStoredNameOnUnrelatedTypes() {
        val mapping = ExpectedRelationshipMapping(capture(
            vertex("Issue", endpoint("Issue", "project", raw = "shared")),
            vertex("Task", endpoint("Task", "project", raw = "shared")),
            vertex("Target")), RelationshipLabelLayout.DNQ_RUNTIME)
        val issue = mapping.select(DeclarationPropertyId("Issue", "project"), LinkSlotId("Issue", "project"))
        val task = mapping.select(DeclarationPropertyId("Task", "project"), LinkSlotId("Task", "project"))
        assertEquals("Issue__shared_link", issue.label)
        assertEquals("Task__shared_link", task.label)
        assertEquals("out_Issue__shared_link", issue.edge.storage[2].name)
        assertEquals("out_Task__shared_link", task.edge.storage[2].name)
    }

    @Test
    fun installedHostDoesNotReplaceTheDeclaringTypeAndCopiesCanConflict() {
        val extension = endpoint("File", "extension", raw = "db_link")
        val input = capture(vertex("Origin"), vertex("Installed", extension), vertex("Target"))
        val slot = LinkSlotId("Installed", "extension")
        val provenance = LinkProvenance(NATURAL, listOf(0), "Origin")
        val installed = input.copy(links = input.links + (slot to provenance))
        val mapping = ExpectedRelationshipMapping(installed)
        val binding = mapping.select(DeclarationPropertyId("File", "extension"), slot)
        assertEquals("Origin__db_link_link", binding.label)
        assertEquals("Origin", binding.use.provenance?.declaringType)
        assertEquals(LinkSlotId("Installed", "extension"), binding.use.end.slot)
        assertEquals(DeclarationPropertyId("File", "extension"), binding.use.end.declaration.property)
        assertEquals(ExpectedLinkStorage("Origin__db_link_link", "out", EDGE_OUT, "Installed"), binding.edge.storage[0])
        assertEquals(ExpectedLinkStorage("Installed", "out_Origin__db_link_link", OUTGOING,
            "Origin__db_link_link", _0_1), binding.edge.storage[2])
        assertFailsWith<IllegalArgumentException> {
            mapping.select(DeclarationPropertyId("File", "extension"), LinkSlotId("Origin", "extension"))
        }
        val copied = installed.copy(declarations = installed.declarations.copy(types = installed.declarations.types +
            ("Origin" to vertex("Origin", extension))), links = installed.links +
            (LinkSlotId("Origin", "extension") to provenance))
        val conflicting = ExpectedRelationshipMapping(copied)
        for (host in listOf("Origin", "Installed")) {
            assertFailsWith<IllegalArgumentException> {
                conflicting.select(DeclarationPropertyId("File", "extension"), LinkSlotId(host, "extension"))
            }
        }
    }

    @Test
    fun labelsKeepCaseAndDistinguishLiteralSlashFromUnderscore() {
        val names = listOf(Triple("upper", "Db_Link", "Base__Db_Link_link"),
            Triple("slash", "Country/Region", "Base__Country/Region_link"),
            Triple("underscore", "Country_Region", "Base__Country_Region_link"))
        val mapping = ExpectedRelationshipMapping(capture(
            vertex("Base", *names.map { endpoint("Base", it.first, raw = it.second) }.toTypedArray()),
            vertex("base", endpoint("base", "upper", raw = "Db_Link")), vertex("Target")))
        for ((key, _, label) in names) {
            assertEquals(label, mapping.select(DeclarationPropertyId("Base", key), LinkSlotId("Base", key)).label)
        }
        assertEquals("base__Db_Link_link",
            mapping.select(DeclarationPropertyId("base", "upper"), LinkSlotId("base", "upper")).label)
    }

    @Test
    fun runtimeLabelsEncodeSlashNamesWithoutCollidingWithUnderscores() {
        val mapping = ExpectedRelationshipMapping(capture(
            vertex("Source", endpoint("Source", "slash", raw = "old/name"),
                endpoint("Source", "underscore", raw = "old_name")), vertex("Target")),
            RelationshipLabelLayout.DNQ_RUNTIME)
        assertEquals("Source__0x6f6c642f6e616d65_link",
            mapping.select(DeclarationPropertyId("Source", "slash"), LinkSlotId("Source", "slash")).label)
        assertEquals("Source__old_name_link",
            mapping.select(DeclarationPropertyId("Source", "underscore"), LinkSlotId("Source", "underscore")).label)
    }

    @Test
    fun absentMismatchedAndUnresolvedSelectionsNeverFallBackByName() {
        val declaration = DeclarationPropertyId("Base", "link")
        val slot = LinkSlotId("Base", "link")
        val valid = capture(vertex("Base", endpoint("Base", "link", raw = "db_link")), vertex("Target"))
        val unresolved = listOf(valid.copy(links = emptyMap()), valid.copy(links = mapOf(slot to
            LinkProvenance(NATURAL, emptyList(), null))),
            capture(vertex("Base", endpoint("Base", "link", target = "Unknown")), vertex("Target")),
            capture(vertex("Base", endpoint("Base", "link", opposite = "absent", kind = UndirectedAssociationEnd)),
                vertex("Target")))
        for (input in unresolved) {
            assertFailsWith<IllegalArgumentException> { ExpectedRelationshipMapping(input).select(declaration, slot) }
        }
        for (raw in listOf("_bad", "bad/", "bad__name")) {
            val input = capture(vertex("Base", endpoint("Base", "link", raw = raw)), vertex("Target"))
            assertFailsWith<IllegalArgumentException> { ExpectedRelationshipMapping(input).select(declaration, slot) }
        }
        val mapping = ExpectedRelationshipMapping(valid)
        assertEquals("Base__db_link_link", mapping.select(declaration, slot).label)
        assertFailsWith<IllegalArgumentException> {
            mapping.select(DeclarationPropertyId("Other", "link"), slot)
        }
        assertFailsWith<IllegalArgumentException> { mapping.select(declaration, LinkSlotId("Base", "db_link")) }
        assertFailsWith<IllegalArgumentException> {
            mapping.select(DeclarationPropertyId("Base", "absent"), LinkSlotId("Base", "absent"))
        }
    }

    @Test
    fun equalStorageDoesNotMergeDistinctDeclarationsSharingOneLabel() {
        val mapping = ExpectedRelationshipMapping(capture(vertex("Base",
            endpoint("Base", "first", raw = "shared"), endpoint("Base", "second", raw = "shared")), vertex("Target")))
        for (key in listOf("first", "second")) {
            assertFailsWith<IllegalArgumentException> {
                mapping.select(DeclarationPropertyId("Base", key), LinkSlotId("Base", key))
            }
        }
    }

    @Test
    fun everySelectedVisitMustAgreeBeforeARepeatedSlotCanBeBound() {
        for (target in listOf("Z", "A")) {
            val mapping = ExpectedRelationshipMapping(capture(vertex("A"),
                vertex("Z", endpoint("Z", "parentRole", "S", "kids", "back", ParentEnd, _1_n)),
                vertex("S", endpoint("S", "back", target, "local"))))
            val property = DeclarationPropertyId("S", "back")
            val slot = LinkSlotId("S", "back")
            if (target == "A") {
                assertFailsWith<IllegalArgumentException> { mapping.select(property, slot) }
                continue
            }
            val binding = mapping.select(property, slot)
            assertEquals("S__local_link", binding.label)
            assertEquals(listOf(LinkSlotId("Z", "parentRole"), LinkSlotId("S", "back")),
                binding.edge.uses.map { it.visit })
            assertEquals(listOf("Z", "Z"), binding.edge.uses.map { it.target })
            assertEquals(listOf(
                ExpectedLinkStorage("S__local_link", "out", EDGE_OUT, "S"),
                ExpectedLinkStorage("S__local_link", "in", EDGE_IN, "Z"),
                ExpectedLinkStorage("S", "out_S__local_link", OUTGOING, "S__local_link", _0_1),
                ExpectedLinkStorage("Z", "in_S__local_link", INCOMING, "S__local_link")
            ), binding.edge.storage)
            val opposite = mapping.select(DeclarationPropertyId("Z", "parentRole"), LinkSlotId("Z", "parentRole"))
            assertEquals("Z__kids_link", opposite.label)
            assertEquals(listOf(
                ExpectedLinkStorage("Z__kids_link", "out", EDGE_OUT, "Z"),
                ExpectedLinkStorage("Z__kids_link", "in", EDGE_IN, "S"),
                ExpectedLinkStorage("Z", "out_Z__kids_link", OUTGOING, "Z__kids_link", _1_n),
                ExpectedLinkStorage("S", "in_Z__kids_link", INCOMING, "Z__kids_link")
            ), opposite.edge.storage)
        }
    }

    @Test
    fun allOutgoingRangesRetainEdgeReferenceRolesWithoutIncomingBounds() {
        val ranges = listOf(
            Triple("optional", "S__optional_link",
                ExpectedLinkStorage("S", "out_S__optional_link", OUTGOING, "S__optional_link", _0_1)),
            Triple("required", "S__required_link",
                ExpectedLinkStorage("S", "out_S__required_link", OUTGOING, "S__required_link", _1)),
            Triple("many", "S__many_link",
                ExpectedLinkStorage("S", "out_S__many_link", OUTGOING, "S__many_link", _0_n)),
            Triple("nonempty", "S__nonempty_link",
                ExpectedLinkStorage("S", "out_S__nonempty_link", OUTGOING, "S__nonempty_link", _1_n)))
        val mapping = ExpectedRelationshipMapping(capture(vertex("S",
            *ranges.map { endpoint("S", it.first, bounds = it.third.bounds!!) }.toTypedArray()), vertex("Target")))
        for ((key, label, outgoing) in ranges) {
            val binding = mapping.select(DeclarationPropertyId("S", key), LinkSlotId("S", key))
            assertEquals(label, binding.label)
            assertEquals(outgoing, binding.edge.storage[2])
            assertEquals(listOf(LinkStorageKind.LINK, LinkStorageKind.LINK, LinkStorageKind.LINKBAG,
                LinkStorageKind.LINKBAG), binding.edge.storage.map { it.role.kind })
            assertNull(binding.edge.storage[3].bounds)
        }
    }

    @Test
    fun indexClaimsKeepOriginalPositionsAndDistinctSameTargetDeclarations() {
        val first = IndexFieldAddress("Child", 0, 1)
        val local = IndexFieldAddress("Child", 1, 0)
        val repeat = IndexFieldAddress("Child", 2, 0)
        val baseSlot = LinkSlotId("Base", "link")
        val childSlot = LinkSlotId("Child", "local")
        val input = capture(vertex("Base", endpoint("Base", "link", raw = "db_link")),
            vertex("Child", endpoint("Child", "local", raw = "db_link"), ancestors = listOf("Base"), indexes = listOf(
                IndexDeclaration("Child", listOf(IndexFieldDeclaration("code", true), IndexFieldDeclaration("db_link", false))),
                IndexDeclaration("Child", listOf(IndexFieldDeclaration("db_link", false), IndexFieldDeclaration("code", true))),
                IndexDeclaration("Child", listOf(IndexFieldDeclaration("db_link", false))))), vertex("Target"))
            .copy(indexLinkSlots = linkedMapOf(first to baseSlot, local to childSlot, repeat to baseSlot))
        val mapping = ExpectedRelationshipMapping(input)
        val inherited = mapping.select(DeclarationPropertyId("Base", "link"), baseSlot)
        val overridden = mapping.select(DeclarationPropertyId("Child", "local"), childSlot)
        assertEquals(listOf(IndexFieldAddress("Child", 0, 0), first, local, IndexFieldAddress("Child", 1, 1), repeat),
            mapping.indexFields.keys.toList())
        assertEquals(ExpectedLinkIndexField(IndexFieldDeclaration("code", true), null, null),
            mapping.indexFields.getValue(IndexFieldAddress("Child", 0, 0)))
        assertEquals(listOf(first, repeat), inherited.indexFields.keys.toList())
        assertEquals(listOf(local), overridden.indexFields.keys.toList())
        val baseField = ExpectedLinkIndexField(IndexFieldDeclaration("db_link", false), baseSlot, LinkProjectionStatus.RESOLVED)
        assertEquals(listOf(baseField, baseField), inherited.indexFields.values.toList())
        assertEquals(baseField.copy(link = childSlot), overridden.indexFields.getValue(local))
        assertEquals(ExpectedLinkStorage("Base", "out_Base__db_link_link", OUTGOING,
            "Base__db_link_link", _0_1), inherited.edge.storage[2])
        assertEquals(ExpectedLinkStorage("Child", "out_Child__db_link_link", OUTGOING,
            "Child__db_link_link", _0_1), overridden.edge.storage[2])
        assertEquals(listOf(DeclarationPropertyId("Base", "link"), DeclarationPropertyId("Child", "local")),
            listOf(inherited.use.end.declaration.property, overridden.use.end.declaration.property))
    }

    @Test
    fun unresolvedEdgeDoesNotContaminateOtherIndexedSlots() {
        val first = IndexFieldAddress("Child", 0, 1)
        val local = IndexFieldAddress("Child", 1, 0)
        val safe = IndexFieldAddress("Child", 1, 1)
        val baseSlot = LinkSlotId("Base", "baseLink")
        val childSlot = LinkSlotId("Child", "localLink")
        val input = capture(vertex("Base", endpoint("Base", "baseLink", "A", "shared")),
            vertex("Child", endpoint("Child", "localLink", "B", "shared"), endpoint("Child", "safe", "A"),
                ancestors = listOf("Base"), indexes = listOf(
                    IndexDeclaration("Child", listOf(IndexFieldDeclaration("code", true), IndexFieldDeclaration("shared", false))),
                    IndexDeclaration("Child", listOf(IndexFieldDeclaration("shared", false), IndexFieldDeclaration("safe", false))))),
            vertex("A")).copy(indexLinkSlots = linkedMapOf(first to baseSlot, local to childSlot,
                safe to LinkSlotId("Child", "safe")))
        for (complete in listOf(true, false)) {
            val capture = if (complete) input.copy(declarations = input.declarations.copy(
                types = input.declarations.types + ("B" to vertex("B")))) else input
            val mapping = ExpectedRelationshipMapping(capture)
            val localStatus = if (complete) LinkProjectionStatus.RESOLVED else LinkProjectionStatus.UNRESOLVED
            assertEquals(listOf(IndexFieldAddress("Child", 0, 0), first, local, safe), mapping.indexFields.keys.toList())
            val base = mapping.select(DeclarationPropertyId("Base", "baseLink"), baseSlot)
            assertEquals(LinkProjectionStatus.RESOLVED, base.indexFields.getValue(first).status)
            assertEquals(ExpectedLinkStorage("Base", "out_Base__shared_link", OUTGOING,
                "Base__shared_link", _0_1), base.edge.storage[2])
            assertEquals(localStatus, mapping.indexFields.getValue(local).status)
            val declaration = DeclarationPropertyId("Child", "localLink")
            if (complete) {
                val child = mapping.select(declaration, childSlot)
                assertEquals(ExpectedLinkStorage("Child", "out_Child__shared_link", OUTGOING,
                    "Child__shared_link", _0_1), child.edge.storage[2])
                assertEquals("B", child.use.target)
            } else {
                val failure = assertFailsWith<IllegalArgumentException> { mapping.select(declaration, childSlot) }
                assertTrue(failure.message.orEmpty().startsWith("$localStatus "))
            }
            val independent = mapping.select(DeclarationPropertyId("Child", "safe"), LinkSlotId("Child", "safe"))
            assertEquals(LinkProjectionStatus.RESOLVED, independent.indexFields.getValue(safe).status)
            assertEquals(ExpectedLinkStorage("Child", "out_Child__safe_link", OUTGOING,
                "Child__safe_link", _0_1), independent.edge.storage[2])
        }
    }

    private fun vertex(name: String, vararg ends: EndpointDeclaration, ancestors: List<String> = emptyList(),
                       indexes: List<IndexDeclaration> = emptyList()) =
        TypeDeclaration(name, false, ancestors, NATURAL, indexes = indexes, endpoints = ends.toList())

    private fun endpoint(owner: String, key: String, target: String = "Target", raw: String = key,
                         opposite: String? = null, kind: AssociationEndType = DirectedAssociationEnd,
                         bounds: AssociationEndCardinality = _0_1) =
        EndpointDeclaration(DeclarationPropertyId(owner, key), raw, null, target,
            opposite?.let { DeclarationPropertyId(target, it) }, null, bounds, kind, CLEAR, FAIL, NATURAL)

    private fun capture(vararg types: TypeDeclaration) = CompleteDeclarationCapture(
        ModelDeclarations(types.associateBy { it.name }), types.flatMap { type -> type.endpoints.map {
            LinkSlotId(type.name, it.property.kotlinName) to LinkProvenance(NATURAL, emptyList(), type.name)
        } }.toMap(), emptyList(), emptyList(), emptyMap(), inheritedScalarIndexes = emptyMap(), indexKeys = emptyMap())
}
