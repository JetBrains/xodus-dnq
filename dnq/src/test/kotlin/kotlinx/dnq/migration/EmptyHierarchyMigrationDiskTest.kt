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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmptyHierarchyMigrationDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun attachesDetachesAndMovesEmptyClassesWithoutReplacingTheirIdentityOrIndexes() = isolated {
        install(OldRoot, NewRoot, OldMoved, OldLeaf, OldLoose, OldAttached)
        val (oldId, newId) = start(CREATE_ONLY) { store ->
            store.transactional {
                OldRoot.new { oldNote = "old" }.xdId to NewRoot.new { tag = "new" }.xdId
            }
        }
        val names = listOf("OldRoot", "NewRoot", "Moved", "Leaf", "Loose", "Attached")
        val before = readDisk { session ->
            names.associateWith { name -> session.identity(name) }
        }
        install(OldRoot, NewRoot, Moved, Leaf, Loose, Attached)
        assertContains(rejectStart(OPEN_EXISTING).chain(), "MIGRATE_EXISTING")
        // Both existing parents are populated and carry indexed/optional scalar slots.
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(oldId, OldRoot.all().toList().single().xdId)
                assertEquals(newId, NewRoot.all().toList().single().xdId)
            }
        }
        readDisk { session ->
            assertEquals(before, names.associateWith { name -> session.identity(name) })
            session.assertParents("Moved", "NewRoot")
            session.assertParents("Leaf", "Moved")
            session.assertParents("Loose", null)
            session.assertParents("Attached", "NewRoot")
            assertEquals("NewRoot", session.schema.getClass("Moved").getProperty("tag").ownerClass.name)
            assertEquals("NewRoot", session.schema.getClass("Leaf").getProperty("tag").ownerClass.name)
            assertEquals("NewRoot", session.schema.getClass("Attached").getProperty("tag").ownerClass.name)
            assertNull(session.schema.getClass("Moved").getProperty("oldNote"))
            assertNull(session.schema.getClass("Loose").getProperty("oldNote"))
            val local = assertNotNull(session.schema.getClass("Loose").getProperty(LOCAL_ID))
            assertTrue(local.isMandatory && local.isNotNull)
        }
        val created = start(OPEN_EXISTING) { store ->
            store.transactional {
                listOf(
                    Moved.new { tag = "moved" }.xdId,
                    Leaf.new { tag = "leaf" }.xdId,
                    Loose.new {}.xdId,
                    Attached.new { tag = "attached" }.xdId,
                )
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(setOf(newId, created[0], created[1], created[3]), NewRoot.all().toList().map { it.xdId }.toSet())
                assertEquals(setOf(oldId), OldRoot.all().toList().map { it.xdId }.toSet())
                assertEquals(created[1], Leaf.all().toList().single().xdId)
                assertEquals(created[2], Loose.all().toList().single().xdId)
            }
        }
        readDisk { session ->
            assertEquals(before, names.associateWith { name -> session.identity(name) })
            val newIndex = assertNotNull(session.sharedContext.indexManager.getIndex(session, "NewRoot_tag"))
            assertEquals("NewRoot", newIndex.definition.className)
            assertEquals(listOf("tag"), newIndex.definition.properties)
            for (value in listOf("new", "moved", "leaf", "attached")) {
                newIndex.getRids(session, value).use { assertEquals(1L, it.count()) }
            }
            val oldIndex = assertNotNull(session.sharedContext.indexManager.getIndex(session, "OldRoot_oldNote"))
            oldIndex.getRids(session, "old").use { assertEquals(1L, it.count()) }
            assertEquals(1L, session.countClass("Moved", false))
            assertEquals(1L, session.countClass("Leaf", false))
        }
    }

    @Test
    fun populatedOldDescendantRejectsReparentBeforeUnrelatedClassAddition() = isolated {
        install(OldRoot, NewRoot, OldMoved, OldLeaf)
        start(CREATE_ONLY) { store -> store.transactional { OldLeaf.new { oldNote = "seed" } } }
        val before = readDisk { session -> session.identity("Leaf") }
        install(OldRoot, NewRoot, Moved, Leaf, Unrelated)
        val failure = rejectStart(MIGRATE_EXISTING)
        assertContains(failure.chain(), "Cannot reparent DNQ class Moved")
        assertContains(failure.chain(), "old subtree class Leaf is populated")
        readDisk { session ->
            assertNull(session.schema.getClass("Unrelated"))
            session.assertParents("Moved", "OldRoot")
            assertEquals(before, session.identity("Leaf"))
        }
        // The rejected attempt does not erase the existing row or repair the old hierarchy.
        readDisk { session -> assertEquals(1L, session.countClass("Leaf", false)) }
    }

    private data class Identity(val classId: String, val localIndexId: Int)

    private fun DatabaseSessionEmbedded.identity(name: String): Identity {
        val cls = schema.getClass(name)
        val index = assertNotNull(sharedContext.indexManager.getIndex(this, legacyIndexName(name, setOf(LOCAL_ID), false)))
        return Identity(assertNotNull(cls.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)), index.indexId)
    }

    private fun DatabaseSessionEmbedded.assertParents(name: String, parent: String?) {
        assertEquals(listOfNotNull(SchemaClass.VERTEX_CLASS_NAME, parent), schema.getClass(name).superClassesNames)
    }

    private fun Throwable.chain(): String = generateSequence(this) { it.cause }.joinToString("\n") { it.message.orEmpty() }

    open class OldRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OldRoot>()
        var oldNote by xdStringProp(indexed = true)
    }

    open class NewRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NewRoot>()
        var tag by xdStringProp(indexed = true)
    }

    open class OldMoved(entity: Entity) : OldRoot(entity) {
        companion object : XdNaturalEntityType<OldMoved>("Moved")
    }

    class OldLeaf(entity: Entity) : OldMoved(entity) {
        companion object : XdNaturalEntityType<OldLeaf>("Leaf")
    }

    class OldLoose(entity: Entity) : OldRoot(entity) {
        companion object : XdNaturalEntityType<OldLoose>("Loose")
    }

    class OldAttached(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OldAttached>("Attached")
    }

    open class Moved(entity: Entity) : NewRoot(entity) {
        companion object : XdNaturalEntityType<Moved>()
    }

    class Leaf(entity: Entity) : Moved(entity) {
        companion object : XdNaturalEntityType<Leaf>()
    }

    class Loose(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Loose>()
    }

    class Attached(entity: Entity) : NewRoot(entity) {
        companion object : XdNaturalEntityType<Attached>()
    }

    class Unrelated(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Unrelated>()
    }
}
