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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class ObsoleteEntityClassesDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun removesEmptyHierarchyChildrenFirstAndPreservesRetainedIdentityAcrossColdOpen() = isolated {
        install(Keeper, OldRoot, OldChild, OldGrandchild)
        start(CREATE_ONLY) { store -> store.transactional { Keeper.new { text = "keep" } } }
        val (kept, oldGlobal) = readDisk { session ->
            val expected = session.obsoleteEntityTypes(setOf("Keeper"), MigrationCleanupPolicy())
            assertEquals(listOf("OldRoot"), expected.getValue("OldChild").ancestors)
            assertEquals(listOf("OldRoot", "OldChild"), expected.getValue("OldGrandchild").ancestors)
            assertEquals(NATURAL, expected.getValue("OldRoot").registrationCategory)
            assertTrue(expected.values.all { it.scalars.isEmpty() && it.indexes.isEmpty() && it.endpoints.isEmpty() })
            session.identity("Keeper") to assertNotNull(session.metadata.sequenceLibrary.getSequence(CLASS_ID_SEQUENCE_NAME)).current(session)
        }
        install(Keeper)
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) { assertEquals("keep", Keeper.all().toList().single().text) }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertEquals("keep", Keeper.all().toList().single().text) }
        }
        readDisk { session ->
            assertNull(session.schema.getClass("OldRoot"))
            assertNull(session.schema.getClass("OldChild"))
            assertNull(session.schema.getClass("OldGrandchild"))
            assertNull(session.metadata.sequenceLibrary.getSequence(localEntityIdSequenceName("OldRoot")))
            assertNull(session.metadata.sequenceLibrary.getSequence(localEntityIdSequenceName("OldChild")))
            assertNull(session.metadata.sequenceLibrary.getSequence(localEntityIdSequenceName("OldGrandchild")))
            assertFalse(session.schema.indexExists(legacyIndexName("OldRoot", setOf(LOCAL_ID), false)))
            assertEquals(kept, session.identity("Keeper"))
            assertEquals(oldGlobal, assertNotNull(session.metadata.sequenceLibrary.getSequence(CLASS_ID_SEQUENCE_NAME)).current(session))
        }
    }

    @Test
    fun populatedClassRejectsWithoutPurgeAndCanBeEmptiedByScript() = isolated {
        install(Keeper, OldRoot)
        start(CREATE_ONLY) { store -> store.transactional { OldRoot.new { text = "old" } } }
        val old = readDisk { it.identity("OldRoot") }
        install(Keeper)
        val rejection = rejectStart(MIGRATE_EXISTING)
        assertTrue(rejection.messages().contains("OldRoot"), "$rejection")
        readDisk { session ->
            assertEquals(old, session.identity("OldRoot"))
            assertEquals(1L, session.countClass("OldRoot", false))
        }
        start(MIGRATE_EXISTING, listOf(MigrationScript("remove-old-row") {
            rows("OldRoot", includeDescendants = false).single().delete()
        })) {}
        readDisk { session -> assertNull(session.schema.getClass("OldRoot")) }
    }

    @Test
    fun explicitPurgeRetiresPopulatedHierarchyAndRecreatedNameGetsFreshIdentity() = isolated {
        install(Keeper, OldRoot, OldChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Keeper.new { text = "keep" }
                OldRoot.new { text = "parent" }
                OldChild.new { text = "child" }
            }
        }
        val old = readDisk { it.identity("OldRoot") }
        install(Keeper)
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy(purgeObsoleteData = true)) {}
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertEquals("keep", Keeper.all().toList().single().text) }
        }
        install(Keeper, RebornRoot)
        start(MIGRATE_EXISTING) { store -> store.transactional { RebornRoot.new { text = "new" } } }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertEquals("new", RebornRoot.all().toList().single().text) }
        }
        readDisk { session ->
            val new = session.identity("OldRoot")
            assertNotEquals(old.classId, new.classId)
            // Native index IDs may be recycled. Only the new class ID and exact lookup matter.
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session,
                legacyIndexName("OldRoot", setOf(LOCAL_ID), false)))
            val row = session.activeTransaction.query("select from OldRoot").use {
                it.vertexStream().iterator().asSequence().single()
            }
            index.getRids(session, row.getProperty<Long>(LOCAL_ID)).use { hits ->
                assertEquals(listOf(row.identity), hits.toList())
            }
            assertEquals(1L, session.countClass("OldRoot", false))
            assertNull(session.schema.getClass("OldChild"))
        }
    }

    @Test
    fun inventoryIgnoresForeignVerticesButRejectsForeignDescendantsAndProtectedFields() = isolated {
        install(Keeper, OldRoot)
        start(CREATE_ONLY) {}
        disk { session -> session.schema.createVertexClass("ForeignVertex") }
        readDisk { session ->
            val inventory = session.obsoleteEntityTypes(setOf("Keeper"), MigrationCleanupPolicy())
            assertEquals(setOf("OldRoot"), inventory.keys)
        }
        readDisk { session ->
            val failure = assertFailsWith<IllegalStateException> {
                session.obsoleteEntityTypes(setOf("Keeper"), MigrationCleanupPolicy(isClientProperty = { owner, field ->
                    owner == "OldRoot" && field == "text"
                }))
            }
            assertTrue(failure.message.orEmpty().contains("Client-owned"))
        }
        disk { session ->
            session.schema.getClass("ForeignVertex").addSuperClass(session.schema.getClass("OldRoot"))
        }
        readDisk { session ->
            val failure = assertFailsWith<IllegalStateException> {
                session.obsoleteEntityTypes(setOf("Keeper"), MigrationCleanupPolicy())
            }
            assertTrue(failure.message.orEmpty().contains("foreign descendant"), "$failure")
        }
    }

    @Test
    fun duplicateClassIdAndCaseOnlyModelNamesCannotClaimObsoleteIdentity() = isolated {
        install(Keeper, OldRoot)
        start(CREATE_ONLY) {}
        readDisk { session ->
            assertFailsWith<IllegalStateException> {
                session.obsoleteEntityTypes(setOf("oldroot", "Keeper"), MigrationCleanupPolicy())
            }
        }
        disk { session ->
            val foreign = session.schema.createVertexClass("Impostor")
            foreign.setCustom(CLASS_ID_CUSTOM_PROPERTY_NAME,
                session.schema.getClass("OldRoot").getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME))
        }
        readDisk { session ->
            val failure = assertFailsWith<IllegalStateException> {
                session.obsoleteEntityTypes(setOf("Keeper"), MigrationCleanupPolicy())
            }
            assertTrue(failure.message.orEmpty().contains("DNQ"), "$failure")
        }
    }

    private data class Identity(val classId: Int, val indexId: Int)

    private fun DatabaseSessionEmbedded.identity(name: String): Identity {
        val cls = assertNotNull(schema.getClass(name))
        val index = assertNotNull(sharedContext.indexManager.getIndex(this, legacyIndexName(name, setOf(LOCAL_ID), false)))
        return Identity(assertNotNull(cls.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)).toInt(), index.indexId)
    }

    private fun Throwable.messages(): String = generateSequence(this) { it.cause }.joinToString("\n") { it.message.orEmpty() }

    class Keeper(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Keeper>()
        var text by xdStringProp()
    }

    open class OldRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OldRoot>()
        var text by xdStringProp()
    }

    open class OldChild(entity: Entity) : OldRoot(entity) {
        companion object : XdNaturalEntityType<OldChild>()
    }

    class OldGrandchild(entity: Entity) : OldChild(entity) {
        companion object : XdNaturalEntityType<OldGrandchild>()
    }

    class RebornRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RebornRoot>("OldRoot")
        var text by xdStringProp()
    }
}
