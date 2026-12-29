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
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScriptCatalogEvolutionDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun completedIdsSurviveCatalogOmissionAndOrdinalChangesWhileNewScriptsRun() = isolated {
        install(Journal)
        start(CREATE_ONLY, listOf(HistoricalObject)) { store ->
            store.transactional { Journal.new { text = "seed" } }
        }
        val first = listOf(
            HistoricalObject,
            MigrationScript("catalog-a", ordinal = 20) { append("a") },
            MigrationScript("catalog-b", ordinal = 10) { append("b") },
        )
        start(OPEN_EXISTING, first) { store ->
            store.transactional(readonly = true) { assertEquals("seed|b|a", Journal.all().toList().single().text) }
        }

        // A disappears from the intervening catalog, but its completion must remain durable.
        val intervening = listOf(
            MigrationScript("catalog-b", ordinal = -100) { error("Completed B replayed") },
            MigrationScript("catalog-gap", ordinal = 99) { append("gap") },
        )
        readDisk { assertEquals(listOf("catalog-gap"), ScalarMigrationScripts(intervening).pendingIds(it)) }
        start(OPEN_EXISTING, intervening) { store ->
            store.transactional(readonly = true) { assertEquals("seed|b|a|gap", Journal.all().toList().single().text) }
        }

        val returned = listOf(
            MigrationScript("catalog-a", ordinal = -50) { error("Omitted A replayed") },
            MigrationScript("catalog-late", ordinal = 30) { append("late") },
            HistoricalObject,
            MigrationScript("catalog-b", ordinal = 100) { error("Completed B replayed") },
            MigrationScript("catalog-future", ordinal = -20) { append("future") },
            MigrationScript("catalog-gap", ordinal = -10) { error("Completed gap replayed") },
        )
        readDisk { assertEquals(listOf("catalog-future", "catalog-late"), ScalarMigrationScripts(returned).pendingIds(it)) }
        start(OPEN_EXISTING, returned) { store ->
            store.transactional(readonly = true) {
                assertEquals("seed|b|a|gap|future|late", Journal.all().toList().single().text)
            }
        }
        start(OPEN_EXISTING, returned) { store ->
            store.transactional(readonly = true) {
                assertEquals("seed|b|a|gap|future|late", Journal.all().toList().single().text)
            }
        }
        readDisk { assertTrue(ScalarMigrationScripts(returned).pendingIds(it).isEmpty()) }
    }

    @Test
    fun createdRowsInInstalledObsoleteClassHavePersistentIdentityUntilExplicitRemoval() = isolated {
        install(Journal, Retired)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Journal.new { text = "retained" }
                Retired.new { text = "original" }
            }
        }
        install(Journal)
        val create = MigrationScript("create-in-obsolete-class") {
            val original = rows("CatalogRetired", includeDescendants = false).single()
            val created = create("CatalogRetired")
            assertTrue(created.localId > original.localId)
            created.writeText("text", "scripted")
            assertEquals(setOf("original", "scripted"),
                rows("CatalogRetired", includeDescendants = false).map { it.requireText("text") }.toSet())
        }
        val remove = MigrationScript("remove-obsolete-rows") {
            val obsolete = rows("CatalogRetired", includeDescendants = false).toList()
            assertEquals(setOf("original", "scripted"), obsolete.map { it.requireText("text") }.toSet())
            obsolete.forEach { it.delete() }
            assertTrue(rows("CatalogRetired", includeDescendants = false).none())
        }
        start(MIGRATE_EXISTING, listOf(create, remove)) { store ->
            store.transactional(readonly = true) { assertEquals("retained", Journal.all().toList().single().text) }
        }
        start(OPEN_EXISTING, listOf(create, remove)) { store ->
            store.transactional(readonly = true) { assertEquals("retained", Journal.all().toList().single().text) }
        }
        readDisk { session ->
            assertNull(session.schema.getClass("CatalogRetired"))
            assertTrue(ScalarMigrationScripts(listOf(create, remove)).pendingIds(session).isEmpty())
        }
    }

    private fun MigrationContext.append(step: String) {
        val row = rows("CatalogJournal").single()
        row.writeText("text", "${row.requireText("text")}|$step")
    }

    private object HistoricalObject : Migration {
        override fun MigrationContext.migrate() = error("An object installed at creation must never execute")
    }

    class Journal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Journal>("CatalogJournal")
        var text by xdRequiredStringProp(indexed = false)
    }

    class Retired(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Retired>("CatalogRetired")
        var text by xdRequiredStringProp(indexed = false)
    }
}
