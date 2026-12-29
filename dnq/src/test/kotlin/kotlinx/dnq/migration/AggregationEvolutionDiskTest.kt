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

import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdChild0_1
import kotlinx.dnq.xdChild1
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdChildren1_N
import kotlinx.dnq.xdMultiParent
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AggregationEvolutionDiskTest : SchemaEvolutionTestBase() {
    private fun MigrationRows.named(type: String, code: String): MigrationRow =
        rows(type).single { it.requireText("code") == code }

    @Test
    fun optionalSingletonDisplacementCanSwapAcrossScriptsAndSurvivesColdReopen() = isolated {
        install(OptionalSlotOwner, RequiredSlotChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = OptionalSlotOwner.new { code = "left" }
                val right = OptionalSlotOwner.new { code = "right" }
                RequiredSlotChild.new { code = "a"; owner = left }
                RequiredSlotChild.new { code = "b"; owner = right }
            }
        }
        val (owner, slot) = aggregation(link1("SlotChild", "owner"), link0_1("SlotOwner", "slot"))
        var displaced = false
        val move = MigrationScript("displace-optional-slot") {
            val left = named("SlotOwner", "left")
            val a = named("SlotChild", "a")
            val b = named("SlotChild", "b")
            left.setLink(slot, b)
            assertNull(a.linkedRow(owner), "Displacement is temporarily allowed inside the catalog")
            assertEquals("left", b.linkedRow(owner)?.requireText("code"))
            assertEquals("b", left.linkedRow(slot)?.requireText("code"))
            displaced = true
        }
        val finish = MigrationScript("finish-optional-slot-swap") {
            val right = named("SlotOwner", "right")
            right.setLink(slot, named("SlotChild", "a"))
            assertEquals("right", named("SlotChild", "a").linkedRow(owner)?.requireText("code"))
        }
        val catalog = listOf(move, finish)
        val failure = rejectStart(OPEN_EXISTING, listOf(move))
        assertTrue(displaced, "The first script must finish before required ownership is checked")
        assertTrue(generateSequence(failure) { it.cause }.any { "owner" in it.message.orEmpty() }, "$failure")
        readDisk { assertEquals(listOf(move.id, finish.id), ScalarMigrationScripts(catalog).pendingIds(it)) }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(mapOf("a" to "left", "b" to "right"),
                    RequiredSlotChild.all().toList().associate { it.code to it.owner.code })
            }
        }
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                store.transactional(readonly = true) {
                    assertEquals(mapOf("a" to "right", "b" to "left"),
                        RequiredSlotChild.all().toList().associate { it.code to it.owner.code })
                    assertEquals(mapOf("left" to "b", "right" to "a"),
                        OptionalSlotOwner.all().toList().associate { it.code to it.slot?.code })
                }
            }
        }
        readDisk { assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(it)) }
    }

    @Test
    fun optionalSingletonAndOptionalChildCanSwapFromBothDirections() = isolated {
        install(OptionalBothOwner, OptionalBothChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = OptionalBothOwner.new { code = "left" }
                val right = OptionalBothOwner.new { code = "right" }
                OptionalBothChild.new { code = "a"; owner = left }
                OptionalBothChild.new { code = "b"; owner = right }
            }
        }
        val (owner, slot) = aggregation(link0_1("OptionalBothChild", "owner"), link0_1("OptionalBothOwner", "slot"))
        val (fallbackOwner, fallbackSlot) = aggregation(
            link0_1("OptionalBothChild", "fallbackOwner"), link0_1("OptionalBothOwner", "fallbackSlot"))
        var displaced = false
        val move = MigrationScript("move-optional-child") {
            val a = named("OptionalBothChild", "a")
            val b = named("OptionalBothChild", "b")
            val left = named("OptionalBothOwner", "left")
            b.setLink(owner, left)
            assertNull(a.linkedRow(owner))
            assertNull(a.linkedRow(fallbackOwner))
            assertEquals("b", left.linkedRow(slot)?.requireText("code"))
            displaced = true
        }
        val repair = MigrationScript("repair-optional-slot") {
            val right = named("OptionalBothOwner", "right")
            val a = named("OptionalBothChild", "a")
            right.setLink(fallbackSlot, a)
            assertNull(a.linkedRow(owner))
            assertEquals("right", a.linkedRow(fallbackOwner)?.requireText("code"))
            assertEquals("a", right.linkedRow(fallbackSlot)?.requireText("code"))
        }
        val catalog = listOf(move, repair)
        rejectStart(OPEN_EXISTING, listOf(move))
        assertTrue(displaced, "Displacement must complete before orphan validation")
        readDisk { assertEquals(catalog.map { script -> script.id }, ScalarMigrationScripts(catalog).pendingIds(it)) }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val children = OptionalBothChild.all().toList().associateBy { it.code }
                assertEquals("left", children.getValue("a").owner?.code)
                assertEquals("right", children.getValue("b").owner?.code)
            }
        }
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                store.transactional(readonly = true) {
                    val children = OptionalBothChild.all().toList().associateBy { it.code }
                    assertNull(children.getValue("a").owner)
                    assertEquals("right", children.getValue("a").fallbackOwner?.code)
                    assertEquals("left", children.getValue("b").owner?.code)
                    assertNull(children.getValue("b").fallbackOwner)
                    val owners = OptionalBothOwner.all().toList().associateBy { it.code }
                    assertEquals("b", owners.getValue("left").slot?.code)
                    assertNull(owners.getValue("right").slot)
                    assertEquals("a", owners.getValue("right").fallbackSlot?.code)
                }
            }
        }
    }

    @Test
    fun requiredSingletonDisplacementMayDeleteOrphanBeforeValidation() = isolated {
        install(RequiredSlotOwner, RequiredSingletonChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = RequiredSlotOwner.new { code = "left" }
                val right = RequiredSlotOwner.new { code = "right" }
                RequiredSingletonChild.new { code = "a"; owner = left }
                RequiredSingletonChild.new { code = "b"; owner = right }
            }
        }
        val (owner, slot) = aggregation(link1("RequiredSingletonChild", "owner"), link1("RequiredSlotOwner", "slot"))
        val replace = MigrationScript("replace-required-slot-and-delete-displaced") {
            val left = named("RequiredSlotOwner", "left")
            val right = named("RequiredSlotOwner", "right")
            val a = named("RequiredSingletonChild", "a")
            val b = named("RequiredSingletonChild", "b")
            left.setLink(slot, b)
            assertNull(a.linkedRow(owner))
            assertNull(right.linkedRow(slot))
            a.delete()
            val replacement = create("RequiredSingletonChild")
            replacement.writeText("code", "replacement")
            right.setLink(slot, replacement)
            assertEquals("right", replacement.linkedRow(owner)?.requireText("code"))
        }
        repeat(2) { opening ->
            start(if (opening == 0) MIGRATE_EXISTING else OPEN_EXISTING, listOf(replace)) { store ->
                store.transactional(readonly = true) {
                    assertEquals(mapOf("b" to "left", "replacement" to "right"),
                        RequiredSingletonChild.all().toList().associate { it.code to it.owner.code })
                    assertEquals(mapOf("left" to "b", "right" to "replacement"),
                        RequiredSlotOwner.all().toList().associate { it.code to it.slot.code })
                }
            }
        }
    }

    @Test
    fun optionalCollectionsReparentFromBothDirectionsAndPreserveUnrelatedRole() = isolated {
        install(MultiOwner, MultiChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = MultiOwner.new { code = "left" }
                MultiOwner.new { code = "right" }
                MultiChild.new { code = "child"; secondary = left }
            }
        }
        val (primary, primaryChildren) = aggregation(
            link0_1("MultiChild", "primary"), link0_N("MultiOwner", "primaryChildren"))
        val (secondary, secondaryChildren) = aggregation(
            link0_1("MultiChild", "secondary"), link0_N("MultiOwner", "secondaryChildren"))
        val forward = MigrationScript("move-primary-from-child") {
            val child = named("MultiChild", "child")
            val left = named("MultiOwner", "left")
            val right = named("MultiOwner", "right")
            child.setLink(primary, right)
            assertEquals(emptyList(), left.linkedRows(primaryChildren).toList())
            assertEquals(listOf("child"), right.linkedRows(primaryChildren).map { it.requireText("code") })
            assertNull(child.linkedRow(secondary))
            assertEquals(emptyList(), left.linkedRows(secondaryChildren).toList())
        }
        val abort = IllegalStateException("abort after reverse aggregation move")
        var failAfterReverse = true
        val reverse = MigrationScript("move-secondary-from-parent") {
            val child = named("MultiChild", "child")
            val left = named("MultiOwner", "left")
            val right = named("MultiOwner", "right")
            right.addLink(secondaryChildren, child)
            assertEquals("right", child.linkedRow(secondary)?.requireText("code"))
            assertEquals(emptyList(), left.linkedRows(secondaryChildren).toList())
            assertEquals(listOf("child"), right.linkedRows(secondaryChildren).map { it.requireText("code") })
            assertNull(child.linkedRow(primary))
            assertEquals(emptyList(), right.linkedRows(primaryChildren).toList())
            if (failAfterReverse) throw abort
        }
        val catalog = listOf(forward, reverse)
        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failed) { it.cause }.any { it === abort }, "$failed")
        readDisk { assertEquals(catalog.map { script -> script.id }, ScalarMigrationScripts(catalog).pendingIds(it)) }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val child = MultiChild.all().toList().single()
                assertNull(child.primary)
                assertEquals("left", child.secondary?.code)
            }
        }
        failAfterReverse = false
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                store.transactional(readonly = true) {
                    val child = MultiChild.all().toList().single()
                    val owners = MultiOwner.all().toList().associateBy { it.code }
                    assertNull(child.primary)
                    assertEquals("right", child.secondary?.code)
                    assertEquals(emptyList(), owners.getValue("left").primaryChildren.toList())
                    assertEquals(emptyList(), owners.getValue("left").secondaryChildren.toList())
                    assertEquals(emptyList(), owners.getValue("right").primaryChildren.toList())
                    assertEquals(listOf("child"), owners.getValue("right").secondaryChildren.toList().map { it.code })
                }
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional { MultiOwner.all().toList().single { it.code == "right" }.delete() }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(emptyList(), MultiChild.all().toList(), "Ordinary owner deletion must cascade the child")
                assertEquals(listOf("left"), MultiOwner.all().toList().map { it.code })
            }
        }
    }

    @Test
    fun requiredCollectionMayBeEmptyOnlyUntilALaterScriptRepairsIt() = isolated {
        install(RequiredManyOwner, RequiredManyChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = RequiredManyOwner.new { code = "left" }
                val right = RequiredManyOwner.new { code = "right" }
                RequiredManyChild.new { code = "a"; owner = left }
                RequiredManyChild.new { code = "b"; owner = right }
            }
        }
        val (owner, children) = aggregation(link1("RequiredManyChild", "owner"), link1_N("RequiredManyOwner", "children"))
        var emptied = false
        val move = MigrationScript("empty-required-collection") {
            val left = named("RequiredManyOwner", "left")
            val right = named("RequiredManyOwner", "right")
            val child = named("RequiredManyChild", "a")
            child.setLink(owner, right)
            assertEquals(emptyList(), left.linkedRows(children).toList())
            assertEquals(setOf("a", "b"), right.linkedRows(children).map { it.requireText("code") }.toSet())
            emptied = true
        }
        val fill = MigrationScript("refill-required-collection") {
            val left = named("RequiredManyOwner", "left")
            val b = named("RequiredManyChild", "b")
            left.addLink(children, b)
            assertEquals("left", b.linkedRow(owner)?.requireText("code"))
        }
        val catalog = listOf(move, fill)
        val failed = rejectStart(OPEN_EXISTING, listOf(move))
        assertTrue(emptied)
        assertTrue(generateSequence(failed) { it.cause }.any { "children" in it.message.orEmpty() }, "$failed")
        readDisk { assertEquals(listOf(move.id, fill.id), ScalarMigrationScripts(catalog).pendingIds(it)) }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(mapOf("a" to "left", "b" to "right"),
                    RequiredManyChild.all().toList().associate { it.code to it.owner.code })
            }
        }
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                store.transactional(readonly = true) {
                    assertEquals(mapOf("a" to "right", "b" to "left"),
                        RequiredManyChild.all().toList().associate { it.code to it.owner.code })
                    assertEquals(mapOf("left" to setOf("b"), "right" to setOf("a")),
                        RequiredManyOwner.all().toList().associate { it.code to it.children.toList().map { child -> child.code }.toSet() })
                }
            }
        }
    }

    @Test
    fun selfTypeAggregationMovesDescendantAndOrdinaryDeletionCascades() = isolated {
        install(Forest, TreeNode)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val forest = Forest.new()
                val root = TreeNode.new { code = "root"; this.forest = forest }
                val other = TreeNode.new { code = "other"; this.forest = forest }
                TreeNode.new { code = "leaf"; parent = root }
                assertNull(other.parent)
            }
        }
        val (parent, children) = aggregation(link0_1("TreeNode", "parent"), link0_N("TreeNode", "children"))
        val move = MigrationScript("move-tree-leaf") {
            val root = named("TreeNode", "root")
            val other = named("TreeNode", "other")
            val leaf = named("TreeNode", "leaf")
            other.addLink(children, leaf)
            assertEquals("other", leaf.linkedRow(parent)?.requireText("code"))
            assertEquals(emptyList(), root.linkedRows(children).toList())
            assertEquals(listOf("leaf"), other.linkedRows(children).map { it.requireText("code") })
        }
        repeat(2) {
            start(OPEN_EXISTING, listOf(move)) { store ->
                store.transactional(readonly = true) {
                    val nodes = TreeNode.all().toList().associateBy { it.code }
                    assertNull(nodes.getValue("root").parent)
                    assertNull(nodes.getValue("other").parent)
                    assertEquals(setOf("root", "other"), Forest.all().toList().single().roots.toList().map { it.code }.toSet())
                    assertEquals("other", nodes.getValue("leaf").parent?.code)
                    assertEquals(emptyList(), nodes.getValue("root").children.toList())
                    assertEquals(listOf("leaf"), nodes.getValue("other").children.toList().map { it.code })
                }
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional { TreeNode.all().toList().single { it.code == "other" }.delete() }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(listOf("root"), TreeNode.all().toList().map { it.code })
            }
        }
    }

    class Forest(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Forest>()
        val roots: XdMutableQuery<TreeNode> by xdChildren0_N(TreeNode::forest)
    }

    class TreeNode(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TreeNode>()
        var code by xdRequiredStringProp(indexed = false)
        var forest: Forest? by xdMultiParent(Forest::roots)
        var parent: TreeNode? by xdMultiParent(TreeNode::children)
        val children: XdMutableQuery<TreeNode> by xdChildren0_N(TreeNode::parent)
    }

    class OptionalBothOwner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalBothOwner>()
        var code by xdRequiredStringProp(indexed = false)
        var slot: OptionalBothChild? by xdChild0_1(OptionalBothChild::owner)
        var fallbackSlot: OptionalBothChild? by xdChild0_1(OptionalBothChild::fallbackOwner)
    }

    class OptionalBothChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalBothChild>()
        var code by xdRequiredStringProp(indexed = false)
        var owner: OptionalBothOwner? by xdMultiParent(OptionalBothOwner::slot)
        var fallbackOwner: OptionalBothOwner? by xdMultiParent(OptionalBothOwner::fallbackSlot)
    }

    class OptionalSlotOwner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalSlotOwner>("SlotOwner")
        var code by xdRequiredStringProp(indexed = false)
        var slot: RequiredSlotChild? by xdChild0_1(RequiredSlotChild::owner)
    }

    class RequiredSlotChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredSlotChild>("SlotChild")
        var code by xdRequiredStringProp(indexed = false)
        var owner: OptionalSlotOwner by xdParent(OptionalSlotOwner::slot)
    }

    class RequiredSlotOwner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredSlotOwner>()
        var code by xdRequiredStringProp(indexed = false)
        var slot: RequiredSingletonChild by xdChild1(RequiredSingletonChild::owner)
    }

    class RequiredSingletonChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredSingletonChild>()
        var code by xdRequiredStringProp(indexed = false)
        var owner: RequiredSlotOwner by xdParent(RequiredSlotOwner::slot)
    }

    class MultiOwner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MultiOwner>()
        var code by xdRequiredStringProp(indexed = false)
        val primaryChildren: XdMutableQuery<MultiChild> by xdChildren0_N(MultiChild::primary)
        val secondaryChildren: XdMutableQuery<MultiChild> by xdChildren0_N(MultiChild::secondary)
    }

    class MultiChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MultiChild>()
        var code by xdRequiredStringProp(indexed = false)
        var primary: MultiOwner? by xdMultiParent(MultiOwner::primaryChildren)
        var secondary: MultiOwner? by xdMultiParent(MultiOwner::secondaryChildren)
    }

    class RequiredManyOwner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredManyOwner>()
        var code by xdRequiredStringProp(indexed = false)
        val children: XdMutableQuery<RequiredManyChild> by xdChildren1_N(RequiredManyChild::owner)
    }

    class RequiredManyChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredManyChild>()
        var code by xdRequiredStringProp(indexed = false)
        var owner: RequiredManyOwner by xdParent(RequiredManyOwner::children)
    }
}
