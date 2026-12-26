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

import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.IndexDeclaration
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.NON_UNIQUE_INDEXES
import kotlinx.dnq.util.ExplicitIndexFacts
import kotlinx.dnq.util.IndexFieldAddress
import kotlinx.dnq.util.LinkSlotId
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.util.expectedScalarOwnership
import kotlinx.dnq.util.planIndexes
import kotlinx.dnq.util.planLiveDeclarationIndexes
import kotlinx.dnq.util.prepareRuntimeModel
import kotlinx.dnq.util.requiredScalarKeys
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LinkCompositeDeclarationTest {
    class Peer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Peer>(storeContainer = PreparationNoStore)
    }

    open class Parent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Parent>(storeContainer = PreparationNoStore)
        val project by xdLink0_1(Peer, dbPropertyName = "project_db")
        open var reviewer by xdLink0_1(Peer, dbPropertyName = "parent_reviewer")
        open var scope by xdStringProp(dbName = "parent_scope", indexed = false)
        val inheritedCode by xdStringProp(dbName = "code_db", indexed = false)
    }

    class Child(entity: Entity) : Parent(entity) {
        companion object : XdNaturalEntityType<Child>(storeContainer = PreparationNoStore) {
            var uniqueReads = 0
            var nonUniqueReads = 0

            override val compositeIndices: List<List<KProperty1<Child, *>>>
                get() {
                    uniqueReads++
                    return listOf(listOf(Child::reviewer, Child::uniqueCode))
                }

            override val nonUniqueCompositeIndices: List<List<KProperty1<Child, *>>>
                get() {
                    nonUniqueReads++
                    return listOf(listOf(Child::project, Child::scope), listOf(Child::reviewer, Child::inheritedCode))
                }
        }
        override var reviewer by xdLink0_1(Peer, dbPropertyName = "child_reviewer")
        override var scope by xdStringProp(dbName = "child_scope", indexed = false)
        val uniqueCode by xdStringProp(dbName = "unique_code", indexed = false)
    }

    @Test
    fun nonUniqueCompositesKeepEffectiveInheritedAndOverriddenOrigins() = withPreparationHierarchy {
        XdModel.registerNode(Peer)
        val child = XdModel.registerNode(Child)
        val initialReads = Child.uniqueReads to Child.nonUniqueReads
        val capture = XdModel.captureMigrationDeclarations()
        val type = capture.declarations.types.getValue("Child")
        val keys = capture.indexKeys.getValue("Child")
        assertEquals(listOf(listOf("reviewer", "uniqueCode"), listOf("project", "scope"),
            listOf("reviewer", "inheritedCode")), keys)
        val expected = listOf(
            IndexDeclaration("Child", listOf(IndexFieldDeclaration("child_reviewer", false),
                IndexFieldDeclaration("unique_code", true))),
            IndexDeclaration("Child", listOf(IndexFieldDeclaration("project_db", false),
                IndexFieldDeclaration("child_scope", true)), unique = false),
            IndexDeclaration("Child", listOf(IndexFieldDeclaration("child_reviewer", false),
                IndexFieldDeclaration("code_db", true)), unique = false),
        )
        assertEquals(expected, type.indexes)
        assertEquals(expected[1], expected[1].copy())
        assertNotEquals(expected[1], expected[1].copy(unique = true))
        val slots = mapOf(
            IndexFieldAddress("Child", 0, 0) to LinkSlotId("Child", "reviewer"),
            IndexFieldAddress("Child", 1, 0) to LinkSlotId("Parent", "project"),
            IndexFieldAddress("Child", 2, 0) to LinkSlotId("Child", "reviewer"),
        )
        assertEquals(slots, capture.indexLinkSlots)
        assertEquals(setOf("uniqueCode"), type.requiredScalarKeys(keys))
        val scalarLookups = capture.expectedScalarOwnership().getValue("Child").lookups
        assertFalse(scalarLookups.getValue("child_scope").requirements.mandatory)
        assertFalse(scalarLookups.getValue("code_db").requirements.mandatory)
        assertTrue(scalarLookups.getValue("unique_code").requirements.mandatory)
        val plan = capture.planIndexes(autoIndex = false)
        assertEquals(slots, plan.indexLinkSlots)
        val planned = plan.model.coverage.filter { it.request.owner == "Child" }.sortedBy { it.declaredIndexPosition }
        assertEquals(listOf(true, false, false), planned.map { it.request.unique })
        assertEquals(listOf<Boolean?>(false, true, true), planned.map { it.request.fields[1].optional })
        val runtime = capture.prepareRuntimeModel().prepare().getValue("Child")
        assertEquals(expected.map { it.unique to it.fields }, runtime.ownIndexes.map { index ->
            index.isUnique to index.fields.map { IndexFieldDeclaration(it.name, it.isProperty) }
        })
        val explicit = arrayOf(INDEXES.at(child, ExplicitIndexFacts(arrayOf("reviewer", "uniqueCode"))),
            NON_UNIQUE_INDEXES.at(child, ExplicitIndexFacts(arrayOf("project", "scope"), arrayOf("reviewer", "inheritedCode"))))
        val live = planLiveDeclarationIndexes(XdModel.hierarchy, false, *explicit)
        assertEquals(plan.model, live.model)
        assertEquals(slots, live.indexLinkSlots)
        assertEquals(expected, XdModel.captureModelDeclarations(null, *explicit).declarations.types.getValue("Child").indexes)
        assertEquals(initialReads.first + 1 to initialReads.second + 1, Child.uniqueReads to Child.nonUniqueReads)
    }

    class ScalarsOnly(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ScalarsOnly>(storeContainer = PreparationNoStore) {
            override val nonUniqueCompositeIndices = listOf(listOf(ScalarsOnly::first, ScalarsOnly::second))
        }
        val first by xdStringProp()
        val second by xdStringProp()
    }

    class Shadow(entity: Entity) : Parent(entity) {
        companion object : XdNaturalEntityType<Shadow>(storeContainer = PreparationNoStore) {
            override val nonUniqueCompositeIndices = listOf(listOf(Shadow::reviewer, Shadow::inheritedCode))
        }
        override var reviewer: Peer?
            get() = error("Entity member must not be evaluated")
            set(value) = error("Entity member must not be evaluated")
    }

    @Test
    fun rejectsScalarOnlyRequestsAndUnregisteredOverridesBeforeStorage() {
        withPreparationHierarchy {
            XdModel.registerNode(ScalarsOnly)
            val failure = assertFailsWith<IllegalArgumentException> { XdModel.captureMigrationDeclarations() }
            assertTrue(failure.message.orEmpty().contains("must contain a relationship"), failure.toString())
        }
        withPreparationHierarchy {
            XdModel.registerNode(Peer)
            XdModel.registerNode(Shadow)
            val failure = assertFailsWith<IllegalArgumentException> { XdModel.captureMigrationDeclarations() }
            assertTrue(failure.message.orEmpty().contains("effective registered declaration"), failure.toString())
        }
    }
}
