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

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.KOTLIN_NAME
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_DECLARING_RECEIVER
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_OWNER
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.reflect.KProperty1
import kotlin.test.*

private val RelationshipMemberSelectionTest.Base.extension: RelationshipMemberSelectionTest.Target?
    get() = error("Extension invoked")

class RelationshipMemberSelectionTest {
    @Rule @JvmField val folder = TemporaryFolder()

    class Target(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Target>("MemberTarget", PreparationNoStore)
    }

    open class Base(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Base>("MemberBase", PreparationNoStore)
        open var target by xdLink0_1(Target, dbPropertyName = "Same/Name")
        val scalar by xdStringProp()
        val computed: Target? get() = error("Property invoked")
    }

    class Inherited(entity: Entity) : Base(entity) {
        companion object : XdNaturalEntityType<Inherited>("MemberInherited", PreparationNoStore)
    }

    open class Child(entity: Entity) : Base(entity) {
        companion object : XdNaturalEntityType<Child>("MemberChild", PreparationNoStore)
        override var target by xdLink0_1(Target, dbPropertyName = "Same/Name")
    }

    class Leaf(entity: Entity) : Child(entity) {
        companion object : XdNaturalEntityType<Leaf>("MemberLeaf", PreparationNoStore)
    }

    class Other(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Other>("MemberOther", PreparationNoStore)
        val target by xdLink0_1(Target, dbPropertyName = "Same/Name")
    }

    private fun model(test: () -> Unit) = withPreparationHierarchy {
        XdModel.registerNodes(Target, Inherited, Leaf, Other)
        test()
    }

    @Test fun anInheritedReferenceRetainsItsDeclaringGetterAndItsReceiverLimit() = model {
        val batch = RelationshipMemberSelection.capture(Inherited, listOf(Base::target, Inherited::target))
        assertEquals(listOf("MemberBase", "MemberBase"), batch.bindings.map { it.use.end.slot.host })
        assertEquals("MemberOther__Same/Name_link",
            RelationshipMemberSelection.capture(Other, listOf(Other::target)).bindings.single().label)
        for (incompatible in listOf(Base, Child)) {
            // Same physical getter as Base::target, but neither source satisfies Inherited's receiver.
            assertFailsWith<IllegalArgumentException> {
                RelationshipMemberSelection.capture(incompatible, listOf(Inherited::target))
            }
        }
    }

    @Test fun explicitBaseAndOverridingReferenceReadDifferentPhysicalEdgesOnOneLeaf() = model {
        val batch = RelationshipMemberSelection.capture(Leaf, listOf(Base::target, Leaf::target, Child::target))
        val ends = batch.bindings.map { it.use.end }
        assertEquals(listOf("MemberBase", "MemberChild", "MemberChild"), ends.map { it.slot.host })
        for (end in ends) assertEquals(DeclarationPropertyId(end.slot.host, "target"), end.declaration.property)
        val selections = ends.distinct().map { RelationshipSchemaSelection(it.declaration.property, it.slot) }
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass("MemberBase", 1)
                candidateClass("MemberChild", 2, "MemberBase")
                candidateClass("MemberLeaf", 3, "MemberChild")
                candidateClass("MemberInherited", 4, "MemberBase")
                candidateClass("MemberTarget", 5)
                candidateClass("MemberOther", 6)
                YouTrackDbRelationshipSchemaPreparation(batch.capture, selections).prepareNewStore(this)
                val leaf = candidateVertex("MemberLeaf", 1, "leaf")
                leaf.addEdge(candidateVertex("MemberTarget", 3, "base"), "MemberBase__Same/Name_link")
                leaf.addEdge(candidateVertex("MemberTarget", 2, "child"), "MemberChild__Same/Name_link")
            }
        }
        store.open(create = false) {
            candidateRead {
                val leaf = candidateRow("MemberLeaf", "leaf")
                val base = candidateRow("MemberTarget", "base").identity
                val child = candidateRow("MemberTarget", "child").identity
                assertCandidateGraph(batch.capture, selections,
                    CandidateEdge("MemberBase__Same/Name_link", leaf.identity, base),
                    CandidateEdge("MemberChild__Same/Name_link", leaf.identity, child))
                val query = YouTrackDbRelationshipQueries(
                    YouTrackDbBoundRelationshipView.prepare(this, batch.capture, selections), batch.capture, selections)
                assertEquals(listOf(base, child, child), ends.map { query.forward(leaf, it.slot).single().asOId() })
                assertFailsWith<IllegalStateException> { query.forward(leaf, "Same/Name") }
            }
        }
    }

    @Test fun mixedInputsRejectForeignScalarExtensionComputedAndOpaqueMembersWithoutCallingThem() = model {
        val opaque = object : KProperty1<Base, Target?> by Base::target {
            override val name: String get() = error("Opaque name")
            override val parameters get() = error("Opaque receiver")
            override fun hashCode(): Int = error("Opaque hash")
            override fun equals(other: Any?): Boolean = error("Opaque equality")
        }
        for (notLink in listOf(Other::target, Base::scalar, Base::extension, Base::computed, opaque)) {
            assertFailsWith<IllegalArgumentException> {
                RelationshipMemberSelection.capture(Leaf, listOf(Child::target, notLink))
            }
        }
    }

    @Test fun aScalarAndLinkInTheSameRegisteredSlotAreNotAnUnambiguousMember() = model {
        val node = XdModel.getOrThrow("MemberBase")
        val scalar = node.simpleProperties.remove("scalar")!!
        node.simpleProperties["target"] = scalar
        val facts = arrayOf(KOTLIN_NAME.at(node, "target", scalar),
            DeclarationFactKind.SCALAR_OWNER.at(node, "MemberBase", scalar),
            DeclarationFactKind.LOGICAL_TYPE.at(node, LogicalScalarType("String"), scalar))
        val captured = XdModel.captureModelDeclarations(null, *facts).declarations.types.getValue("MemberBase")
        assertEquals(captured.scalars.single().property, captured.endpoints.single().property)
        assertFailsWith<IllegalArgumentException> {
            RelationshipMemberSelection.capture(Leaf, listOf(Base::target), null, *facts)
        }
    }

    @Test fun suppliedFactsForAReplacementSlotCannotProveOrdinaryRegistration() = model {
        val node = XdModel.getOrThrow("MemberBase")
        val replacement = node.linkProperties.getValue("target").copy(property = Base::target)
        node.linkProperties["target"] = replacement
        val facts = arrayOf(KOTLIN_NAME.at(node, "target", replacement), LINK_OWNER.at(node, "MemberBase", replacement),
            LINK_DECLARING_RECEIVER.at(node, "MemberBase", replacement))
        val detached = XdModel.captureModelDeclarations(null, *facts)
        assertEquals("MemberBase__Same/Name_link", ExpectedRelationshipMapping(detached)
            .select(DeclarationPropertyId("MemberBase", "target"), LinkSlotId("MemberBase", "target")).label)
        assertFailsWith<IllegalArgumentException> {
            RelationshipMemberSelection.capture(Leaf, listOf(Base::target), null, *facts)
        }
    }
}
