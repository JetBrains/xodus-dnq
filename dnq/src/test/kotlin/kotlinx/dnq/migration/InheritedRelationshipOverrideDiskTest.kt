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
package kotlinx.dnq.migration

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.link.OnDeletePolicy
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InheritedRelationshipOverrideDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun directedOverrideSharesInheritedStorageAndRejectsDeletePolicyChangeBeforeWrites() = isolated {
        install(Target, Base, Child)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val first = Target.new { name = "first" }
                Target.new { name = "second" }
                Base.new { name = "base"; target = first }
                Child.new { name = "child"; target = first }
            }
            assertDirected(store, "first")
        }
        readDisk { session ->
            assertNotNull(session.schema.getClass("Base__target_link"))
            assertNull(session.schema.getClass("Child__target_link"))
            assertNull(session.schema.getClass("Child").declaredProperties.singleOrNull { it.name == "out_Child__target_link" })
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "Base_out_Base__target_link"))
            assertEquals(listOf("out_Base__target_link by value"), index.definition.fieldsToIndex)
            fun rid(type: String, name: String) = session.activeTransaction
                .query("select from $type where name = ?", name).use { rows ->
                    rows.vertexStream().iterator().asSequence().single().identity
                }
            index.getRids(session, rid("Target", "first")).use { hits ->
                assertEquals(setOf(rid("Base", "base"), rid("Child", "child")), hits.toList().toSet())
            }
            val composite = assertNotNull(session.sharedContext.indexManager.getIndex(session, "Child_name_out_Base__target_link"))
            composite.getRids(session, CompositeKey("child", rid("Target", "first"))).use { hits ->
                assertEquals(listOf(rid("Child", "child")), hits.toList())
            }
        }
        start(OPEN_EXISTING) { assertDirected(it, "first") }
        val childLink = directed(link0_1("Child", "target"), "Target")
        val script = MigrationScript("change-child-owner-alias") {
            val child = rows("Child").single()
            val second = rows("Target").single { it.requireText("name") == "second" }
            child.setLink(childLink, second)
            assertEquals("second", child.linkedRow(childLink)?.requireText("name"))
        }
        start(OPEN_EXISTING, listOf(script)) { assertDirected(it, "second") }
        install(Target, Base, IncompatibleChild)
        val error = rejectStart(OPEN_EXISTING)
        assertTrue(generateSequence(error) { it.cause }.any { "Incompatible relationship override" in it.message.orEmpty() })
        install(Target, Base, Child)
        start(OPEN_EXISTING, listOf(script)) { assertDirected(it, "second") }
    }

    @Test
    fun reciprocalOverrideKeepsOnePhysicalPairAndAcceptsInheritedScriptEdits() = isolated {
        install(Group, Member, SpecialMember)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val group = Group.new { name = "first" }
                SpecialMember.new { name = "special"; groupRef = group }
            }
            assertReciprocal(store, "first")
        }
        readDisk { session ->
            assertNotNull(session.schema.getClass("Member__groupRef_link"))
            assertNull(session.schema.getClass("SpecialMember__groupRef_link"))
        }
        val (memberEnd, _) = bidirectional(link0_1("SpecialMember", "groupRef"), link0_N("Group", "members"))
        val script = MigrationScript("reassign-inherited-relationship") {
            val second = rows("Group").single { it.requireText("name") == "second" }
            val special = rows("SpecialMember").single()
            special.setLink(memberEnd, second)
            assertEquals("second", special.linkedRow(memberEnd)?.requireText("name"))
        }
        start(OPEN_EXISTING) { store -> store.transactional { Group.new { name = "second" } } }
        start(OPEN_EXISTING, listOf(script)) { assertReciprocal(it, "second") }
        start(OPEN_EXISTING, listOf(script)) { assertReciprocal(it, "second") }
        install(Group, Member, IncompatibleSpecialMember)
        val error = rejectStart(OPEN_EXISTING, listOf(script))
        assertTrue(generateSequence(error) { it.cause }.any { "Incompatible relationship override" in it.message.orEmpty() })
        install(Group, Member, IncompatibleKindSpecialMember)
        val kindError = rejectStart(OPEN_EXISTING, listOf(script))
        assertTrue(generateSequence(kindError) { it.cause }.any { "Incompatible relationship override" in it.message.orEmpty() })
        install(Group, Member, SpecialMember)
        start(OPEN_EXISTING, listOf(script)) { assertReciprocal(it, "second") }
    }

    @Test
    fun separatelyNamedOverrideRetainsItsOwnPhysicalStorage() = isolated {
        install(Target, Base, SeparateChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val first = Target.new { name = "first" }
                val second = Target.new { name = "second" }
                Base.new { name = "base"; target = first }
                val child = SeparateChild.new { name = "child"; target = second }
                assertEquals("second", child.target?.name)
            }
        }
        readDisk { session ->
            assertNotNull(session.schema.getClass("Base__target_link"))
            assertNotNull(session.schema.getClass("SeparateChild__separate_link"))
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val child = SeparateChild.all().toList().single()
                assertEquals("first", Base.all().toList().single { it.name == "base" }.target?.name)
                assertEquals("second", child.target?.name)
            }
        }
    }

    private fun assertDirected(store: TransientEntityStoreImpl, childTarget: String) = store.transactional(readonly = true) {
        val target = Target.all().toList().single { it.name == childTarget }
        assertEquals(if (childTarget == "first") setOf("base", "child") else setOf("child"),
            Base.filter { it.target eq target }.toList().map { it.name }.toSet())
        assertEquals(listOf("child"), Child.filter { it.target eq target }.toList().map { it.name })
        assertEquals(childTarget, Child.all().toList().single().target?.name)
    }

    private fun assertReciprocal(store: TransientEntityStoreImpl, group: String) = store.transactional(readonly = true) {
        val special = SpecialMember.all().toList().single()
        assertEquals(group, special.groupRef?.name)
        assertEquals(listOf("special"), Group.all().toList().single { it.name == group }.members.toList().map { it.name })
    }

    class Target(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Target>()
        var name by xdRequiredStringProp(indexed = false)
    }

    open class Base(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Base>() {
            override val nonUniqueCompositeIndices = listOf(listOf(Base::target))
        }
        var name by xdRequiredStringProp(indexed = false)
        open var target: Target? by xdLink0_1(Target)
    }

    class Child(entity: Entity) : Base(entity) {
        companion object : XdNaturalEntityType<Child>() {
            override val nonUniqueCompositeIndices = listOf(listOf(Child::name, Child::target))
        }
        override var target: Target? by xdLink0_1(Target)
    }

    class IncompatibleChild(entity: Entity) : Base(entity) {
        companion object : XdNaturalEntityType<IncompatibleChild>("Child")
        override var target: Target? by xdLink0_1(Target, onDelete = OnDeletePolicy.CASCADE)
    }

    class SeparateChild(entity: Entity) : Base(entity) {
        companion object : XdNaturalEntityType<SeparateChild>()
        override var target: Target? by xdLink0_1(Target, dbPropertyName = "separate")
    }

    class Group(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Group>()
        var name by xdRequiredStringProp(indexed = false)
        val members: XdMutableQuery<Member> by xdLink0_N(Member::groupRef)
    }

    open class Member(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Member>()
        var name by xdRequiredStringProp(indexed = false)
        open var groupRef: Group? by xdLink0_1(Group::members)
    }

    class SpecialMember(entity: Entity) : Member(entity) {
        companion object : XdNaturalEntityType<SpecialMember>()
        override var groupRef: Group? by xdLink0_1(Group::members)
    }

    class IncompatibleSpecialMember(entity: Entity) : Member(entity) {
        companion object : XdNaturalEntityType<IncompatibleSpecialMember>("SpecialMember")
        override var groupRef: Group? by xdLink0_1(Group::members, onDelete = OnDeletePolicy.CASCADE)
    }

    class IncompatibleKindSpecialMember(entity: Entity) : Member(entity) {
        companion object : XdNaturalEntityType<IncompatibleKindSpecialMember>("SpecialMember")
        override var groupRef: Group? by xdLink0_1(Group)
    }
}
