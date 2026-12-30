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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationSetLeapDiskTest : SchemaEvolutionTestBase() {
    class First(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<First>(ROW)
        var name by xdRequiredStringProp(indexed = false)
        var legacy by xdSetProp<First, String>()
    }

    class Middle(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Middle>(ROW)
        var name by xdRequiredStringProp(indexed = false)
        var interim by xdSetProp<Middle, String>()
        var numbers by xdSetProp<Middle, Int>()
    }

    class Last(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Last>(ROW)
        var name by xdRequiredStringProp(indexed = false)
        var result by xdRequiredStringProp(indexed = false)
    }

    @Test fun directLeapRunsIntermediateSetScripts() = leap(stepped = false)
    @Test fun steppedUpgradeRunsTheSameIntermediateSetScripts() = leap(stepped = true)

    private fun leap(stepped: Boolean) = isolated {
        seed()
        val called = mutableListOf<String>()
        val produce = MigrationScript("set-leap-produce", ordinal = 200) {
            called += "produce"
            val row = query(ROW).single()
            assertEquals(setOf("old", "keep"), row.getStringSet("legacy"))
            val missing = row.getStringSet("interim")
            assertTrue(missing.isEmpty())
            assertFalse(row.has("interim"))
            assertTrue(row.addString("interim", "new"))
            assertEquals(emptySet(), missing, "The missing-set result must be a detached snapshot")
            assertFalse(row.addString("interim", "new"))
            assertTrue(row.addString("interim", "other"))
            assertTrue(row.removeString("interim", "other"))
            assertFalse(row.removeString("interim", "absent"))
            row.setSet("numbers", Int::class, setOf(7, 11))
            assertEquals(setOf(7, 11), row.getSet("numbers", Int::class))
            assertTrue(row.removeFromSet("numbers", Int::class, 11))
            assertTrue(row.addToSet("numbers", Int::class, 13))
            assertEquals(setOf(7, 13), row.getIntSet("numbers"))
        }
        val consume = MigrationScript("set-leap-consume", ordinal = 300) {
            called += "consume"
            val row = query(ROW).single()
            val interim = row.getStringSet("interim").single()
            val numbers = row.getIntSet("numbers").sorted().joinToString("+")
            val legacy = row.getStringSet("legacy").sorted().joinToString("+")
            row.setString("result", "$legacy:$interim:$numbers")
            row.setStringSet("legacy", null)
            row.setStringSet("interim", emptySet())
            assertTrue(row.removeInt("numbers", 7))
            assertTrue(row.removeInt("numbers", 13))
            assertFalse(row.has("legacy"))
            assertFalse(row.has("interim"))
            assertFalse(row.has("numbers"))
        }
        val catalog = listOf(consume, produce)
        if (stepped) {
            install(Middle)
            start(MIGRATE_EXISTING, listOf(produce)) { store -> store.transactional(readonly = true) {
                val row = Middle.all().toList().single()
                assertEquals(setOf("new"), row.interim)
                assertEquals(setOf(7, 13), row.numbers)
            } }
            assertEquals(listOf("produce"), called)
            readDisk { db ->
                assertEquals(listOf(consume.id), ScalarMigrationScripts(catalog).pendingIds(db))
                assertEquals(PropertyType.EMBEDDEDSET, db.schema.getClass(ROW).getProperty("interim").type)
                assertNull(db.schema.getClass(ROW).getProperty("legacy"))
            }
        }
        install(Last)
        start(MIGRATE_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals("keep+old:new:7+13", Last.all().toList().single().result)
        } }
        start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals("keep+old:new:7+13", Last.all().toList().single().result)
        } }
        assertEquals(listOf("produce", "consume"), called)
        readDisk { db ->
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(db))
            db.withRow { row ->
                for (name in listOf("legacy", "interim", "numbers")) {
                    assertNull(db.schema.getClass(ROW).getProperty(name), name)
                    assertFalse(row.hasProperty(name), name)
                }
            }
        }
    }

    @Test fun wrongSetMemberTypeAndScalarSetConflictsRollbackBeforeCorrectRetry() = isolated {
        seed()
        install(Last)
        var attempt = 0
        val migration = MigrationScript("set-type-rollback") {
            val row = query(ROW).single()
            row.setString("name", "changed")
            row.setString("result", "partial")
            when (attempt++) {
                0 -> row.setIntSet("legacy", null)
                1 -> row.setIntSet("legacy", setOf(42))
                2 -> row.setStringSet("name", emptySet())
                3 -> row.getString("legacy")
                4 -> {
                    row.setStringSet("legacy", setOf("replaced"))
                    row.setString("result", row.getStringSet("legacy").single())
                }
            }
        }
        val catalog = listOf(migration)
        repeat(4) { failed ->
            rejectStart(MIGRATE_EXISTING, catalog)
            readDisk { db ->
                assertEquals(catalog.map { it.id }, ScalarMigrationScripts(catalog).pendingIds(db), "attempt $failed")
                db.withRow { row ->
                    assertEquals("original", row.getPropertyInternal<String>("name", false), "attempt $failed")
                    assertEquals(setOf("old", "keep"), row.getPropertyInternal<Set<String>>("legacy", false), "attempt $failed")
                    assertFalse(row.hasProperty("result"), "attempt $failed")
                }
            }
        }
        start(MIGRATE_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            val row = Last.all().toList().single()
            assertEquals("changed", row.name)
            assertEquals("replaced", row.result)
        } }
        assertEquals(5, attempt)
        readDisk { db ->
            assertTrue(ScalarMigrationScripts(catalog).pendingIds(db).isEmpty())
            db.withRow { row ->
                assertEquals(setOf("replaced"), row.getPropertyInternal<Set<String>>("legacy", false))
            }
        }
    }

    private fun seed() {
        install(First)
        start(CREATE_ONLY) { store -> store.transactional {
            First.new { name = "original"; legacy = setOf("old", "keep") }
        } }
    }

    private fun <T> com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.withRow(read: (EntityImpl) -> T): T =
        activeTransaction.query("select from $ROW").use { result ->
            read(result.entityStream().iterator().asSequence().single() as EntityImpl)
        }

    private companion object {
        const val ROW = "MigrationSetLeapRow"
    }
}
