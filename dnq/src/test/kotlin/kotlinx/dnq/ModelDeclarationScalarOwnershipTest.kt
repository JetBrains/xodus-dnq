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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.DeclarationRequirement.*
import jetbrains.exodus.query.metadata.PropertyType.*
import jetbrains.exodus.query.metadata.RegistrationCategory.*
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.TYPE_NAME
import kotlinx.dnq.util.ScalarOwnershipGap.*
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.*

class ModelDeclarationScalarOwnershipTest {
    abstract class OwnerRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OwnerRoot>(storeContainer = PreparationNoStore)
        val original by xdStringProp(dbName = "stored")
        val requiredValue by xdRequiredStringProp()
    }

    open class OwnerMiddle(entity: Entity) : OwnerRoot(entity) {
        companion object : XdNaturalEntityType<OwnerMiddle>(storeContainer = PreparationNoStore) {
            override val compositeIndices: List<List<KProperty1<OwnerMiddle, *>>> get() = error("Index getter")
        }
        val replacement by xdStringProp(dbName = "stored")
        val local by xdStringProp()
        val nonNaturalLink by xdLink0_1(NonNatural)
    }

    class OwnerLeaf(entity: Entity) : OwnerMiddle(entity) {
        companion object : XdNaturalEntityType<OwnerLeaf>(storeContainer = PreparationNoStore)
    }

    class OwnerOther(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OwnerOther>(storeContainer = PreparationNoStore)
        val unrelated by xdStringProp(dbName = "stored")
    }

    class EmptyStoredName(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<EmptyStoredName>(storeContainer = PreparationNoStore)
        val bad by xdStringProp(dbName = "", indexed = false)
        val good by xdStringProp()
    }

    class NonNatural(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<NonNatural>(PreparationNoStore) {
            override val entityType = "NonNatural"
        }
    }

    @Test
    fun capturedOriginsAndInheritedExplicitIndexKeepIndependentLookupContexts() = withPreparationHierarchy {
        XdModel.registerNode(OwnerLeaf)
        XdModel.registerNode(OwnerOther)
        val nonNatural = XdModel.registerNode(NonNatural)
        val middle = XdModel.hierarchy.getValue("OwnerMiddle")
        val indexFact = INDEXES.at(middle, ExplicitIndexFacts(arrayOf("original")))
        val capture = XdModel.captureModelDeclarations(null, indexFact, TYPE_NAME.at(nonNatural, "NonNatural"))
        val classes = capture.expectedScalarOwnership()
        assertEquals(setOf("OwnerRoot", "OwnerMiddle", "OwnerLeaf", "OwnerOther"), classes.keys)
        assertTrue(classes.getValue("OwnerRoot").type.isAbstract)
        assertTrue(classes.getValue("OwnerLeaf").type.scalars.isEmpty())

        val root = classes.lookup("OwnerRoot", "stored")
        val middleLookup = classes.lookup("OwnerMiddle", "stored")
        val leaf = classes.lookup("OwnerLeaf", "stored")
        val other = classes.lookup("OwnerOther", "stored")
        assertOwner(root, "OwnerRoot", "stored", EngineType.STRING)
        assertOwner(middleLookup, "OwnerRoot", "stored", EngineType.STRING)
        assertOwner(leaf, "OwnerRoot", "stored", EngineType.STRING)
        assertOwner(other, "OwnerOther", "stored", EngineType.STRING)
        assertEquals(DeclarationPropertyId("OwnerRoot", "original"), root.selected?.declaration?.property)
        assertEquals(DeclarationPropertyId("OwnerMiddle", "replacement"), leaf.selected?.declaration?.property)
        assertEquals(ScalarSlotId("OwnerMiddle", "replacement"), leaf.selected?.slot)
        assertEquals(listOf(ScalarSlotId("OwnerRoot", "original"), ScalarSlotId("OwnerMiddle", "replacement")),
            leaf.candidates.map { it.slot })
        assertRequirements(root, false, false)
        val index = IndexDeclaration("OwnerMiddle", listOf(IndexFieldDeclaration("stored", true)))
        assertRequirements(middleLookup, true, true, indexes = listOf(index))
        assertRequirements(leaf, true, true, indexes = listOf(index))
        assertRequirements(other, false, false)
        assertRequirements(classes.lookup("OwnerLeaf", "requiredValue"), true, true)
        assertOwner(classes.lookup("OwnerLeaf", "local"), "OwnerMiddle", "local", EngineType.STRING)
        assertEquals(setOf("stored", "requiredValue", "local"), classes.getValue("OwnerMiddle").lookups.keys)
    }

    @Test
    fun emptyStoredNameIsUnresolvedWithoutAffectingOtherOwners() = withPreparationHierarchy {
        XdModel.registerNode(EmptyStoredName)
        val classes = XdModel.captureModelDeclarations().expectedScalarOwnership()
        assertOwner(classes.lookup("EmptyStoredName", "good"), "EmptyStoredName", "good", EngineType.STRING)
        val invalid = classes.lookup("EmptyStoredName", "")
        assertEquals(ScalarSlotId("EmptyStoredName", "bad"), invalid.selected?.slot)
        assertGap(invalid, INVALID_STORED_NAME)
    }

    @Test
    fun storageCompatibilityUsesNativeTypesAndSetElementTypes() {
        val root = type("Root", scalars = listOf(
            scalar("Root", "alias", "Int"), scalar("Root", "direct", "String"),
            scalar("Root", "indirect", kind = TEXT),
            scalar("Root", "set", "Set", element = "Int"), scalar("Root", "mismatch", "Set", element = "String")
        ))
        val child = type("Child", listOf("Root"), listOf(
            scalar("Child", "alias", "integer"), scalar("Child", "direct", kind = BLOB),
            scalar("Child", "indirect", kind = BLOB),
            scalar("Child", "set", "Set", element = "integer"), scalar("Child", "mismatch", "Set", element = "Int")
        ))
        val grandchild = type("Grandchild", listOf("Root", "Child"))
        val sibling = type("Sibling", listOf("Root"))
        val classes = capture(grandchild, child, sibling, root,
            indexKeys = mapOf("Grandchild" to emptyList(), "Child" to emptyList(), "Sibling" to emptyList(),
                "Root" to emptyList())).expectedScalarOwnership()
        assertOwner(classes.lookup("Child", "alias"), "Root", "alias", EngineType.INTEGER)
        assertOwner(classes.lookup("Child", "indirect"), "Root", "indirect", EngineType.LINK)
        assertOwner(classes.lookup("Grandchild", "set"), "Root", "set", EngineType.EMBEDDEDSET, EngineType.INTEGER)
        assertGap(classes.lookup("Child", "direct"), INCOMPATIBLE_STORAGE)
        assertGap(classes.lookup("Grandchild", "direct"), INCOMPATIBLE_STORAGE)
        assertGap(classes.lookup("Child", "mismatch"), INCOMPATIBLE_STORAGE)
        assertOwner(classes.lookup("Root", "direct"), "Root", "direct", EngineType.STRING)
        assertOwner(classes.lookup("Sibling", "mismatch"), "Root", "mismatch", EngineType.EMBEDDEDSET, EngineType.STRING)
    }

    @Test
    fun redeclarationKeepsIndependentConstraintsAndAllEffectiveIndexOwners() {
        val bounds = ConstraintDeclaration(ConstraintKind.NUMERIC_RANGE, "jetbrains.exodus.entitystore.constraints.inRange",
            ConstraintImplementation.BUILT_IN, minValue = 3, maxValue = 15)
        val opaque = ConstraintDeclaration(ConstraintKind.CUSTOM, "Opaque", ConstraintImplementation.CUSTOM)
        val top = scalar("Root", "top", "Long", "shared").copy(requirement = UNIQUE, constraints = listOf(bounds))
        val root = type("Root", scalars = listOf(top, scalar("Root", "conditionalOnly"), scalar("Root", "extra")),
            conditional = setOf("shared", "conditionalOnly"))
        val shared = IndexFieldDeclaration("shared", true)
        val middleUnique = IndexDeclaration("Middle", listOf(shared))
        val middleComposite = IndexDeclaration("Middle", listOf(shared, IndexFieldDeclaration("extra", true)))
        val middle = type("Middle", listOf("Root")).copy(indexes = listOf(middleUnique, middleComposite))
        val child = type("Child", listOf("Root", "Middle"), listOf(scalar("Outside", "extension", "DateTime", "shared").copy(
            constraints = listOf(bounds, opaque)
        )))
        val leaf = type("Leaf", listOf("Root", "Middle", "Child"))
        val capture = capture(leaf, child, middle, root, indexKeys = mapOf(
            "Leaf" to emptyList(), "Child" to emptyList(),
            "Middle" to listOf(listOf("top"), listOf("top", "extra")), "Root" to emptyList()
        ))
        val classes = capture.expectedScalarOwnership()
        val lookup = classes.lookup("Leaf", "shared")
        assertOwner(lookup, "Root", "shared", EngineType.LONG)
        assertEquals(listOf(DeclarationPropertyId("Root", "top"), DeclarationPropertyId("Outside", "extension")),
            lookup.candidates.map { it.declaration.property })
        assertEquals(ScalarSlotId("Child", "extension"), lookup.selected?.slot)
        val declarations = lookup.candidates.map { it.declaration }
        assertEquals(listOf(listOf(bounds), listOf(bounds, opaque)), declarations.map { it.constraints })
        assertEquals(listOf("Long", "DateTime"), declarations.map { it.primitiveTypeName })
        assertRequirements(classes.lookup("Leaf", "conditionalOnly"), false, false, conditional = true)

        val leafUnique = IndexDeclaration("Leaf", listOf(shared))
        assertEquals(listOf(leafUnique), DeclarationSchemaContexts(capture).classes.getValue("Leaf").ownIndexes)
        val expected = listOf(IndexDeclaration("Child", listOf(shared)), leafUnique, middleUnique, middleComposite,
            IndexDeclaration("Root", listOf(shared)))
        val requirements = lookup.requirements
        assertTrue(requirements.mandatory)
        assertTrue(requirements.nonNull)
        assertTrue(requirements.conditionalRequiredCandidate)
        assertEquals(expected.map { it.owner to it.fields },
            requirements.indexInputs.sortedWith(compareBy({ it.owner }, { it.fields.size })).map { it.owner to it.fields })
    }

    @Test
    fun sameHostContentionAndBadScalarEvidenceDoNotHideOtherProperties() {
        val root = type("Root", scalars = listOf(scalar("Root", "known"), scalar("Root", "shared")))
        val child = type("Child", listOf("Root"), listOf(
            scalar("Child", "one", stored = "shared"), scalar("Child", "two", stored = "shared"),
            scalar("Child", "unknown", "Token"), scalar("Child", "badSet", "Set"),
            scalar("Child", "unproved").copy(requirement = REQUIRED), scalar("Child", "identity", "Long", "localEntityId")
        ), conditional = setOf("notCaptured"))
        val capture = capture(root, child, indexKeys = mapOf("Root" to emptyList(), "Child" to emptyList()))
        val classes = capture.copy(scalarInstallers = capture.scalarInstallers - ScalarSlotId("Child", "unproved"))
            .expectedScalarOwnership()
        val conflict = classes.lookup("Child", "shared")
        assertGap(conflict, COMPETING_DECLARATIONS)
        assertEquals(listOf("shared", "one", "two"), conflict.candidates.map { it.slot.key })
        assertEquals(ScalarSlotId("Child", "two"), conflict.selected?.slot)
        assertGap(classes.lookup("Child", "unknown"), UNSUPPORTED_STORAGE)
        assertGap(classes.lookup("Child", "badSet"), UNSUPPORTED_STORAGE)
        val unproved = classes.lookup("Child", "unproved")
        assertGap(unproved, MISSING_SCALAR_EVIDENCE)
        assertRequirements(unproved, true, true)
        val notCaptured = classes.lookup("Child", "notCaptured")
        assertGap(notCaptured, MISSING_SCALAR_EVIDENCE)
        assertNull(notCaptured.selected)
        assertRequirements(notCaptured, false, false, conditional = true)
        assertGap(classes.lookup("Child", "localEntityId"), RESERVED_NAME)
        assertOwner(classes.lookup("Child", "known"), "Root", "known", EngineType.STRING)
        assertOwner(classes.lookup("Root", "shared"), "Root", "shared", EngineType.STRING)
    }

    @Test
    fun anUnmatchedRegistrationWithNoStoredNameBlocksOnlyItsBranch() {
        val root = type("Root", scalars = listOf(scalar("Root", "value")))
        val child = type("Child", listOf("Root"))
        val leaf = type("Leaf", listOf("Root", "Child"))
        val sibling = type("Sibling", listOf("Root"))
        val capture = capture(root, child, leaf, sibling, indexKeys = mapOf(
            "Root" to emptyList(), "Child" to emptyList(), "Leaf" to emptyList(), "Sibling" to emptyList()
        ))
        val missing = ScalarSlotId("Child", "lost")
        val classes = capture.copy(scalarInstallers = capture.scalarInstallers + (missing to null))
            .expectedScalarOwnership()
        assertEquals(setOf(missing), classes.getValue("Child").unmatchedSlots)
        assertEquals(setOf(missing), classes.getValue("Leaf").unmatchedSlots)
        assertGap(classes.lookup("Child", "value"), MISSING_SCALAR_EVIDENCE)
        assertGap(classes.lookup("Leaf", "value"), MISSING_SCALAR_EVIDENCE)
        assertOwner(classes.lookup("Root", "value"), "Root", "value", EngineType.STRING)
        assertOwner(classes.lookup("Sibling", "value"), "Root", "value", EngineType.STRING)
    }

    @Test
    fun malformedLineageRetainsLocalInputsAndDoesNotInventOwners() {
        val root = type("Root", scalars = listOf(scalar("Root", "value")))
        val parent = type("Parent", listOf("Root"))
        val detached = type("Detached").copy(registrationCategory = NON_NATURAL)
        val cases = listOf(
            listOf("Absent") to MISSING_ANCESTOR,
            listOf("Detached") to NON_NATURAL_ANCESTOR,
            listOf("Parent") to INVALID_LINEAGE,
            listOf("Root", "Root") to INVALID_LINEAGE,
            listOf("Broken") to INVALID_LINEAGE,
            listOf("Cycle") to INVALID_LINEAGE
        )
        for ((ancestors, gap) in cases) {
            val broken = type("Broken", ancestors, listOf(scalar("Broken", "value")))
            val cycle = type("Cycle", listOf("Broken"))
            val classes = capture(root, parent, detached, broken, cycle, indexKeys = mapOf(
                "Root" to emptyList(), "Parent" to emptyList(), "Detached" to emptyList(),
                "Broken" to emptyList(), "Cycle" to emptyList()
            )).expectedScalarOwnership()
            assertEquals(gap, classes.getValue("Broken").lineageGap, ancestors.toString())
            assertGap(classes.lookup("Broken", "value"), gap)
            assertEquals(ScalarSlotId("Broken", "value"), classes.lookup("Broken", "value").selected?.slot)
            assertTrue("Detached" !in classes)
            assertOwner(classes.lookup("Parent", "value"), "Root", "value", EngineType.STRING)
            if (ancestors == listOf("Cycle")) assertEquals(INVALID_LINEAGE, classes.getValue("Cycle").lineageGap)
        }
    }

    private fun type(
        name: String, ancestors: List<String> = emptyList(), scalars: List<ScalarDeclaration> = emptyList(),
        conditional: Set<String> = emptySet()
    ) = TypeDeclaration(name, false, ancestors, NATURAL, scalars, conditionalRequiredCandidates = conditional)

    private fun scalar(
        origin: String, key: String, type: String = "String", stored: String = key, kind: PropertyType = PRIMITIVE,
        element: String? = null
    ) = ScalarDeclaration(DeclarationPropertyId(origin, key), stored, kind, type, element?.let { listOf(it) },
        IndexingIntent.DEFAULT, OPTIONAL)

    private fun capture(
        vararg types: TypeDeclaration,
        indexKeys: Map<String, List<List<String>>>
    ) = CompleteDeclarationCapture(
        ModelDeclarations(types.associateBy { it.name }), emptyMap(), emptyList(), emptyList(),
        types.flatMap { host -> host.scalars.map { ScalarSlotId(host.name, it.property.kotlinName) } }.associateWith { null },
        inheritedScalarIndexes = types.filter { it.registrationCategory == NATURAL }.associate { it.name to emptyList() },
        indexKeys = indexKeys
    )

    private fun Map<String, ExpectedScalarClass>.lookup(host: String, name: String) = getValue(host).lookups.getValue(name)

    private fun assertOwner(
        lookup: ExpectedScalarLookup, host: String, name: String, type: EngineType, linked: EngineType? = null
    ) {
        assertEquals(ExpectedScalarOwner(host, name, type, linked), lookup.owner)
        assertTrue(lookup.gaps.isEmpty())
    }

    private fun assertGap(lookup: ExpectedScalarLookup, gap: ScalarOwnershipGap) {
        assertNull(lookup.owner)
        assertEquals(setOf(gap), lookup.gaps)
    }

    private fun assertRequirements(
        lookup: ExpectedScalarLookup, mandatory: Boolean, nonNull: Boolean, conditional: Boolean = false,
        indexes: List<IndexDeclaration> = emptyList()
    ) {
        assertEquals(ScalarLookupRequirements(mandatory, nonNull, conditional, indexes), lookup.requirements)
    }
}
