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
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrozenOwnershipCycleDiskTest : SchemaEvolutionTestBase() {
    @Test fun directReturnToHistoricalOwner() = cycle(stepped = false)
    @Test fun steppedReturnToHistoricalOwner() = cycle(stepped = true)

    private fun cycle(stepped: Boolean) = isolated {
        install(OwnerV1, ChildV1)
        val childId = start(CREATE_ONLY) { store ->
            store.transactional {
                val left = OwnerV1.new { code = "left" }
                OwnerV1.new { code = "right" }
                ChildV1.new { code = "child"; legacyOwner = left }.xdId
            }
        }
        val (legacy, legacyChildren) = parent(CHILD, "legacyOwner") opposite children(OWNER, "legacyChildren")
        val (alternate, alternateChildren) = parent(CHILD, "alternateOwner") opposite children(OWNER, "alternateChildren")
        val toAlternate = MigrationScript("cycle-to-alternate-owner") {
            val child = named(CHILD, "child")
            val left = named(OWNER, "left")
            val right = named(OWNER, "right")
            // Deliberately do not bind or read the occupied legacy role before moving it.
            child.setLink(alternate, right)
            assertEquals("right", child.getLink(alternate)?.getStringNotNull("code"))
            assertNull(child.getLink(legacy))
            assertEquals(emptyList(), left.getLinks(legacyChildren))
            assertEquals(listOf("child"), right.getLinks(alternateChildren).map { it.getStringNotNull("code") })
        }
        val toLegacy = MigrationScript("cycle-back-to-legacy-owner") {
            val child = named(CHILD, "child")
            val left = named(OWNER, "left")
            val right = named(OWNER, "right")
            // On a stepped upgrade the occupied role is no longer in the target model.
            child.setLink(legacy, right)
            assertEquals("right", child.getLink(legacy)?.getStringNotNull("code"))
            assertNull(child.getLink(alternate))
            assertEquals(emptyList(), left.getLinks(legacyChildren))
            assertEquals(emptyList(), right.getLinks(alternateChildren))
            assertEquals(listOf("child"), right.getLinks(legacyChildren).map { it.getStringNotNull("code") })
        }
        val catalog = listOf(toAlternate, toLegacy)
        if (stepped) {
            install(OwnerV2, ChildV2)
            start(MIGRATE_EXISTING, listOf(toAlternate)) { store ->
                store.transactional(readonly = true) {
                    val child = ChildV2.all().toList().single()
                    assertEquals(childId, child.xdId)
                    assertEquals("right", child.alternateOwner.code)
                    val owners = OwnerV2.all().toList().associateBy { it.code }
                    assertEquals(emptyList(), owners.getValue("left").alternateChildren.toList())
                    assertEquals(listOf("child"), owners.getValue("right").alternateChildren.toList().map { it.code })
                }
            }
            assertStorageRoles("alternateOwner", "alternateChildren")
            readDisk { session ->
                // The old pair is empty. Normal cleanup drops its classes, not just its BAGs.
                assertNull(session.schema.getClass(legacyLabel))
                assertNull(session.schema.getClass(declaredEdgeClassName(CHILD, "legacyOwner")))
                assertNull(session.schema.getClass(OWNER).getProperty("out_$legacyLabel"))
            }
        }
        install(OwnerV1, ChildV1)
        // The stepped path already committed toAlternate. Explicitly touch the required
        // end on both paths: there is deliberately no blanket scan of untouched records.
        val clear = MigrationScript("leave-legacy-owner-empty") {
            named(CHILD, "child").setLink(legacy, null)
        }
        val incomplete = listOf(toAlternate, clear)
        val failure = rejectStart(MIGRATE_EXISTING, incomplete)
        assertTrue("legacyOwner" in failure.description(), failure.description())
        readDisk { session ->
            assertEquals(if (stepped) listOf(clear.id) else incomplete.map { it.id },
                ScalarMigrationScripts(incomplete).pendingIds(session))
        }
        assertStorageRoles(if (stepped) "alternateOwner" else "legacyOwner",
            if (stepped) "alternateChildren" else "legacyChildren")
        if (stepped) {
            install(OwnerV2, ChildV2)
            start(OPEN_EXISTING) { store ->
                store.transactional(readonly = true) {
                    assertEquals("right", ChildV2.all().toList().single().alternateOwner.code)
                    val owners = OwnerV2.all().toList().associateBy { it.code }
                    assertEquals(emptyList(), owners.getValue("left").alternateChildren.toList())
                    assertEquals(listOf("child"), owners.getValue("right").alternateChildren.toList().map { it.code })
                }
            }
            install(OwnerV1, ChildV1)
        } else {
            start(OPEN_EXISTING) { store ->
                store.transactional(readonly = true) {
                    assertEquals("left", ChildV1.all().toList().single().legacyOwner.code)
                    val owners = OwnerV1.all().toList().associateBy { it.code }
                    assertEquals(listOf("child"), owners.getValue("left").legacyChildren.toList().map { it.code })
                    assertEquals(emptyList(), owners.getValue("right").legacyChildren.toList())
                }
            }
        }
        start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                val child = ChildV1.all().toList().single()
                assertEquals(childId, child.xdId)
                assertEquals("right", child.legacyOwner.code)
                val owners = OwnerV1.all().toList().associateBy { it.code }
                assertEquals(emptyList(), owners.getValue("left").legacyChildren.toList())
                assertEquals(listOf("child"), owners.getValue("right").legacyChildren.toList().map { it.code })
            }
        }
        assertStorageRoles("legacyOwner", "legacyChildren")
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(session))
            assertNull(session.schema.getClass(alternateLabel))
            assertNull(session.schema.getClass(declaredEdgeClassName(CHILD, "alternateOwner")))
            assertNull(session.schema.getClass(OWNER).getProperty("out_$alternateLabel"))
            assertNull(assertNotNull(session.schema.getClass(legacyLabel)).getCustom(RETIRED_BAG))
        }
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                val child = ChildV1.all().toList().single()
                assertEquals(childId, child.xdId)
                assertEquals("right", child.legacyOwner.code)
                assertEquals(listOf("child"), OwnerV1.all().toList().single { it.code == "right" }
                    .legacyChildren.toList().map { it.code })
            }
        }
        assertStorageRoles("legacyOwner", "legacyChildren")
    }

    private fun assertStorageRoles(owner: String, inverse: String) = readDisk { session ->
        session.activeTransaction.query("select from $CHILD").use { results ->
            val child = results.vertexStream().findFirst().orElseThrow()
            assertEquals(owner, child.getProperty<String>(CHILD_TO_PARENT_FIELD))
            assertEquals(inverse, child.getProperty<String>(PARENT_TO_CHILD_FIELD))
        }
    }

    private fun MigrationContext.named(type: String, code: String) =
        query(type).single { it.getStringNotNull("code") == code }

    private fun Throwable.description() = generateSequence(this) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    class OwnerV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OwnerV1>(OWNER)
        var code by xdRequiredStringProp(indexed = false)
        val legacyChildren: XdMutableQuery<ChildV1> by xdChildren0_N(ChildV1::legacyOwner)
    }

    class ChildV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ChildV1>(CHILD)
        var code by xdRequiredStringProp(indexed = false)
        var legacyOwner: OwnerV1 by xdParent(OwnerV1::legacyChildren)
    }

    class OwnerV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OwnerV2>(OWNER)
        var code by xdRequiredStringProp(indexed = false)
        val alternateChildren: XdMutableQuery<ChildV2> by xdChildren0_N(ChildV2::alternateOwner)
    }

    class ChildV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ChildV2>(CHILD)
        var code by xdRequiredStringProp(indexed = false)
        var alternateOwner: OwnerV2 by xdParent(OwnerV2::alternateChildren)
    }

    private companion object {
        const val OWNER = "CycleOwner"
        const val CHILD = "CycleChild"
        val legacyLabel = declaredEdgeClassName(OWNER, "legacyChildren")
        val alternateLabel = declaredEdgeClassName(OWNER, "alternateChildren")
    }
}
