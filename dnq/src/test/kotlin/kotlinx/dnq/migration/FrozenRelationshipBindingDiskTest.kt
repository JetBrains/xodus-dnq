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
import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdLink1_N
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrozenRelationshipBindingDiskTest : SchemaEvolutionTestBase() {
    private val one = link("ProbeItem", "one", "ProbeTarget")
    private val many = links("ProbeItem", "many", "ProbeTarget")
    private val wide = links("ProbeItem", "one", "ProbeTarget")

    @Test fun steppedMinimumRoundTripUsesFrozenV2Scripts() = minimumRoundTrip(stepped = true)
    @Test fun directMinimumRoundTripUsesFrozenV2Scripts() = minimumRoundTrip(stepped = false)

    private fun minimumRoundTrip(stepped: Boolean) = isolated {
        seed()
        val catalog = listOf(singletonRepair(), manyRepair())
        if (stepped) {
            install(LooseItem, Target)
            start(OPEN_EXISTING, catalog) {}
            install(StrictItem, Target)
        }
        assertBothRepaired(catalog)
        readDisk { assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(it)) }
    }

    @Test fun singletonStillEmptyAtBatchFinishRollsBack() = missingAtFinish(singleton = true)
    @Test fun collectionStillEmptyAtBatchFinishRollsBack() = missingAtFinish(singleton = false)

    private fun missingAtFinish(singleton: Boolean) = isolated {
        seed()
        var emptied = false
        val script = MigrationScript("leave-empty") {
            val item = row("ProbeItem", "a")
            if (singleton) {
                item.setLink(one, null)
                assertNull(item.getLink(one))
            } else {
                item.removeLink(many, row("ProbeTarget", "left"))
                assertEquals(emptyList(), item.getLinks(many))
            }
            emptied = true
        }
        val failure = rejectStart(OPEN_EXISTING, listOf(script))
        val name = if (singleton) "one" else "many"
        assertTrue(emptied && "Missing required link" in failure.description() && "key=$name" in failure.description(),
            failure.description())
        assertPending(listOf(script))
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val item = StrictItem.all().toList().single()
                assertEquals("left", item.one.code)
                assertEquals(listOf("left"), item.many.toList().map { it.code })
            }
        }
    }

    @Test fun steppedWidthRoundTripStopsBeforeFrozenScript() = isolated {
        seed()
        install(WideItem, Target)
        var entered = false
        val script = widthMigration { entered = true }
        val failure = rejectStart(OPEN_EXISTING, listOf(script))
        assertTrue(!entered)
        assertTrue("bounds" in failure.description(), failure.description())
        assertPending(listOf(script))
    }

    @Test fun directWidthRoundTripStopsAtFrozenBind() = isolated {
        seed()
        var entered = false
        val script = widthMigration { entered = true }
        val failure = rejectStart(OPEN_EXISTING, listOf(script))
        assertTrue(entered)
        assertTrue("conflicts with current ownership" in failure.description(), failure.description())
        assertPending(listOf(script))
    }

    @Test fun absentHistoricalPairsDisplaceOnlyWithSingletonInverse() = isolated {
        seedBare()
        val (exclusive, inverseOne) = link("ProbeItem", "exclusive") opposite link("ProbeTarget", "exclusiveFrom")
        val (shared, inverseMany) = link("ProbeItem", "shared") opposite links("ProbeTarget", "sharedFrom")
        val script = MigrationScript("FrozenTransientPairs") {
            val a = row("ProbeItem", "a")
            val b = row("ProbeItem", "b")
            val left = row("ProbeTarget", "left")
            assertNull(a.getLink(exclusive))
            assertNull(left.getLink(inverseOne))
            assertEquals(emptyList(), left.getLinks(inverseMany))
            a.setLink(exclusive, left)
            b.setLink(exclusive, left)
            assertNull(a.getLink(exclusive))
            assertEquals("b", left.getLink(inverseOne)?.getStringNotNull("code"))
            a.setLink(shared, left)
            b.setLink(shared, left)
            assertEquals("left", a.getLink(shared)?.getStringNotNull("code"))
            assertEquals(setOf("a", "b"), left.getLinks(inverseMany).map { it.getStringNotNull("code") }.toSet())
        }
        start(OPEN_EXISTING, listOf(script)) {}
    }

    @Test fun absentHistoricalSingleParentCanMoveWithOneRoleDescriptor() = isolated {
        seedBare()
        val (parent, children) = parent("ProbeItem", "parent") opposite children("ProbeTarget", "children")
        val script = MigrationScript("FrozenSingleRole") {
            val child = row("ProbeItem", "a")
            val left = row("ProbeTarget", "left")
            val right = row("ProbeTarget", "right")
            child.setLink(parent, left)
            child.setLink(parent, right)
            assertEquals("right", child.getLink(parent)?.getStringNotNull("code"))
            assertEquals(emptyList(), left.getLinks(children))
            assertEquals(listOf("a"), right.getLinks(children).map { it.getStringNotNull("code") })
        }
        start(OPEN_EXISTING, listOf(script)) {}
    }

    @Test fun retiredParentRoleRecoversWithoutPrebindingAndRejectsClientOwnership() = isolated {
        install(AggregationEvolutionDiskTest.MultiOwner, AggregationEvolutionDiskTest.MultiChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = AggregationEvolutionDiskTest.MultiOwner.new { code = "left" }
                AggregationEvolutionDiskTest.MultiOwner.new { code = "right" }
                AggregationEvolutionDiskTest.MultiChild.new { code = "child"; secondary = left }
            }
        }
        install(RetiredOwner, RetiredChild)
        val (primary, primaryChildren) = parent("MultiChild", "primary") opposite children("MultiOwner", "primaryChildren")
        val (secondary, secondaryChildren) = parent("MultiChild", "secondary") opposite children("MultiOwner", "secondaryChildren")
        val move = MigrationScript("FrozenMultipleRoles") {
            val child = row("MultiChild", "child")
            val left = row("MultiOwner", "left")
            val right = row("MultiOwner", "right")
            // No read of the previous role before the move.
            child.setLink(primary, right)
            assertEquals("right", child.getLink(primary)?.getStringNotNull("code"))
            assertNull(child.getLink(secondary))
            assertEquals(emptyList(), left.getLinks(secondaryChildren))
            assertEquals(listOf("child"), right.getLinks(primaryChildren).map { it.getStringNotNull("code") })
        }
        val oldLabel = declaredEdgeClassName("MultiOwner", "secondaryChildren")
        val protected = MigrationCleanupPolicy(isClientProperty = { owner, field ->
            owner == "MultiOwner" && field == "out_$oldLabel"
        })
        val refused = rejectStart(OPEN_EXISTING, listOf(move), cleanup = protected)
        assertTrue("client-owned historical parent role" in refused.description(), refused.description())
        assertPending(listOf(move))

        // Retire both roles and remove declared BAGs before a later launch recovers the still occupied one.
        start(MIGRATE_EXISTING) {}
        readDisk { session ->
            assertEquals("many", assertNotNull(session.schema.getClass(oldLabel)).getCustom(RETIRED_BAG))
            assertNull(session.schema.getClass("MultiOwner").getProperty("out_$oldLabel"))
        }
        val abort = MigrationScript("abort-after-parent-recovery") { error("abort after successful recovered move") }
        val rolledBack = rejectStart(OPEN_EXISTING, listOf(move, abort))
        assertTrue("abort after successful recovered move" in rolledBack.description(), rolledBack.description())
        assertPending(listOf(move, abort))
        start(OPEN_EXISTING, listOf(move)) {}
    }

    private fun singletonRepair() = MigrationScript("FrozenV2Singleton") {
        val item = row("ProbeItem", "a")
        item.setLink(one, null)
        assertNull(item.getLink(one))
        item.setLink(one, row("ProbeTarget", "right"))
    }

    private fun manyRepair() = MigrationScript("FrozenV2Many") {
        val item = row("ProbeItem", "a")
        item.removeLink(many, row("ProbeTarget", "left"))
        assertEquals(emptyList(), item.getLinks(many))
        item.addLink(many, row("ProbeTarget", "right"))
    }

    private fun widthMigration(onEnter: () -> Unit) = MigrationScript("FrozenV2Widen") {
        onEnter()
        val item = row("ProbeItem", "a")
        item.addLink(wide, row("ProbeTarget", "right"))
        assertEquals(setOf("left", "right"), item.getLinks(wide).map { it.getStringNotNull("code") }.toSet())
        item.removeLink(wide, row("ProbeTarget", "left"))
    }

    private fun seed() {
        install(StrictItem, Target)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Target.new { code = "left" }
                Target.new { code = "right" }
                StrictItem.new { code = "a"; one = left; many.add(left) }
            }
        }
    }

    private fun seedBare() {
        install(BareItem, Target)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Target.new { code = "left" }
                Target.new { code = "right" }
                BareItem.new { code = "a" }
                BareItem.new { code = "b" }
            }
        }
    }

    private fun assertBothRepaired(scripts: List<Migration>) = start(OPEN_EXISTING, scripts) { store ->
        store.transactional(readonly = true) {
            val item = StrictItem.all().toList().single()
            assertEquals("right", item.one.code)
            assertEquals(listOf("right"), item.many.toList().map { it.code })
        }
    }

    private fun assertPending(scripts: List<Migration>) = readDisk {
        assertEquals(scripts.map { it.id }, ScalarMigrationScripts(scripts).pendingIds(it))
    }

    private fun MigrationContext.row(type: String, code: String) = query(type).single { it.getStringNotNull("code") == code }
    private fun Throwable.description() = generateSequence(this) { it.cause }.joinToString(" | ") { it.message.orEmpty() }
    class Target(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Target>("ProbeTarget")
        var code by xdRequiredStringProp(indexed = false)
    }

    class StrictItem(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<StrictItem>("ProbeItem")
        var code by xdRequiredStringProp(indexed = false)
        var one: Target by xdLink1(Target)
        val many: XdMutableQuery<Target> by xdLink1_N(Target)
    }

    class LooseItem(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LooseItem>("ProbeItem")
        var code by xdRequiredStringProp(indexed = false)
        var one: Target? by xdLink0_1(Target)
        val many: XdMutableQuery<Target> by xdLink0_N(Target)
    }

    class WideItem(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<WideItem>("ProbeItem")
        var code by xdRequiredStringProp(indexed = false)
        val one: XdMutableQuery<Target> by xdLink0_N(Target)
        val many: XdMutableQuery<Target> by xdLink1_N(Target)
    }

    class BareItem(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareItem>("ProbeItem")
        var code by xdRequiredStringProp(indexed = false)
    }

    class RetiredOwner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RetiredOwner>("MultiOwner")
        var code by xdRequiredStringProp(indexed = false)
    }

    class RetiredChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RetiredChild>("MultiChild")
        var code by xdRequiredStringProp(indexed = false)
    }
}
