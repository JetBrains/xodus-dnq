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
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdSetProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MigrationSetDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun scriptsEditInheritedModeledSetsAndKeepExistingMemberIndexesCorrectAfterColdOpen() = isolated {
        install(Root, Leaf)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Root.new { label = "root"; tags = setOf("root-only"); numbers = setOf(11) }
                Leaf.new { label = "replaced"; tags = setOf("old", "shared"); numbers = setOf(2, 7) }
                Leaf.new { label = "removed"; tags = setOf("old"); numbers = setOf(7) }
            }
        }
        val originalTagIndex = readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, TAG_INDEX))
            assertEquals(setOf("replaced", "removed"), session.indexLabels(TAG_INDEX, "old"))
            index.indexId
        }

        val script = MigrationScript("edit-inherited-modeled-sets") {
            val rows = query(ROOT).associateBy { it.getStringNotNull("label") }
            val replaced = rows.getValue("replaced")
            val initialTags = replaced.getStringSet("tags")
            val initialNumbers = replaced.getSet("numbers", Int::class)
            assertEquals(setOf("old", "shared"), initialTags)
            assertEquals(setOf(2, 7), initialNumbers)
            replaced.setStringSet("tags", setOf("new", "shared"))
            replaced.setSet("numbers", Int::class, setOf(3, 7))
            assertEquals(setOf("old", "shared"), initialTags, "A read must not alias the stored collection")
            assertEquals(setOf(2, 7), initialNumbers)
            assertFalse(replaced.addString("tags", "new"))
            assertFalse(replaced.removeString("tags", "old"))
            assertTrue(replaced.addString("tags", "added"))
            assertTrue(replaced.removeString("tags", "shared"))
            assertFalse(replaced.addToSet("numbers", Int::class, 3))
            assertFalse(replaced.removeFromSet("numbers", Int::class, 2))
            assertTrue(replaced.addInt("numbers", 5))
            assertTrue(replaced.removeInt("numbers", 7))
            assertEquals(setOf("new", "added"), replaced.getStringSet("tags"))
            assertEquals(setOf(3, 5), replaced.getIntSet("numbers"))

            val removed = rows.getValue("removed")
            assertTrue(removed.removeString("tags", "old"))
            assertFalse(removed.has("tags"), "Last removal clears the stored property")
            assertEquals(emptySet(), removed.getStringSet("tags"))
            assertFalse(removed.removeString("tags", "old"))
            assertTrue(removed.removeInt("numbers", 7))
            assertFalse(removed.has("numbers"))
            assertTrue(removed.addString("tags", "temporary"))
            removed.setStringSet("tags", null)
            assertFalse(removed.has("tags"), "Null replacement clears the stored property")
            assertTrue(removed.addInt("numbers", 9))
            removed.setIntSet("numbers", emptySet())
            assertFalse(removed.has("numbers"), "Empty replacement clears the stored property")

            val root = rows.getValue("root")
            root.setStringSet("tags", emptySet())
            root.setIntSet("numbers", null)
            assertFalse(root.has("tags"))
            assertFalse(root.has("numbers"))
            assertEquals(emptySet(), root.getStringSet("tags"))
            assertEquals(emptySet(), root.getIntSet("numbers"))
            assertTrue(root.addString("tags", "root-new"))
            assertTrue(root.addToSet("numbers", Int::class, 13))
        }
        start(MIGRATE_EXISTING, listOf(script)) { store -> assertRows(store) }
        start(OPEN_EXISTING, listOf(script)) { store -> assertRows(store) }
        readDisk { session ->
            val tagIndex = assertNotNull(session.sharedContext.indexManager.getIndex(session, TAG_INDEX))
            val numberIndex = assertNotNull(session.sharedContext.indexManager.getIndex(session, NUMBER_INDEX))
            assertEquals(originalTagIndex, tagIndex.indexId, "The existing index must track script mutations")
            assertEquals(listOf("tags"), tagIndex.definition.properties)
            assertEquals(listOf("numbers"), numberIndex.definition.properties)
            for ((member, expected) in mapOf(
                "old" to emptySet(), "shared" to emptySet(), "root-only" to emptySet(),
                "new" to setOf("replaced"), "added" to setOf("replaced"),
                "temporary" to emptySet(), "root-new" to setOf("root"),
            )) assertEquals(expected, session.indexLabels(TAG_INDEX, member), "tags[$member]")
            for ((member, expected) in mapOf(
                2 to emptySet(), 7 to emptySet(), 11 to emptySet(), 9 to emptySet(),
                3 to setOf("replaced"), 5 to setOf("replaced"), 13 to setOf("root"),
            )) assertEquals(expected, session.indexLabels(NUMBER_INDEX, member), "numbers[$member]")
        }
    }

    private fun assertRows(store: com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl) {
        store.transactional(readonly = true) {
            val roots = Root.all().toList().associateBy { it.label }
            assertEquals(setOf("root-new"), roots.getValue("root").tags)
            assertEquals(setOf(13), roots.getValue("root").numbers)
            assertEquals(setOf("new", "added"), roots.getValue("replaced").tags)
            assertEquals(setOf(3, 5), roots.getValue("replaced").numbers)
            assertEquals(emptySet(), roots.getValue("removed").tags)
            assertEquals(emptySet(), roots.getValue("removed").numbers)
        }
    }

    private fun DatabaseSessionEmbedded.indexLabels(indexName: String, member: Any): Set<String> {
        val index = assertNotNull(sharedContext.indexManager.getIndex(this, indexName))
        return index.getRids(this, member).use { rids ->
            rids.map { activeTransaction.loadVertex(it).getProperty<String>("label")!! }.toList().toSet()
        }
    }

    open class Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Root>(ROOT)
        var label by xdRequiredStringProp(indexed = false)
        var tags by xdSetProp<Root, String>()
        var numbers by xdSetProp<Root, Int>()
    }

    class Leaf(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<Leaf>()
    }

    private companion object {
        const val ROOT = "MigrationSetRoot"
        const val TAG_INDEX = "MigrationSetRoot_tags"
        const val NUMBER_INDEX = "MigrationSetRoot_numbers"
    }
}
