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
package jetbrains.exodus.migrate

import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SequenceStateMigrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `saved sparse identity and application currents survive cold reopen and next allocation`() =
        withImportModel(ImportedItem, ImportedExtra) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Item").setProperty("title", "original")
                    tx.newEntity("Item").delete()
                    tx.newEntity("Deleted").delete()
                    tx.getSequence("applicationCounter").set(71)
                    tx.getSequence("${f.storeName}.entities.sequences#0").set(20)
                }
                val report = f.import(XodusImportOptions(skipObsoleteData = true,
                    autoIndexSimpleProperties = false))
                assertEquals(1L, report.rows)
                val expected = mapOf(CLASS_ID_SEQUENCE_NAME to 2L,
                    localEntityIdSequenceName("Item") to 20L,
                    localEntityIdSequenceName("Extra") to -1L,
                    "applicationCounter" to 71L)
                repeat(2) {
                    f.withRuntime { store ->
                        assertEquals(expected, sequences())
                        store.transactional(readonly = true) {
                            val item = ImportedItem.all().toList().single()
                            assertEquals("original", item.title)
                            assertEquals(0L, item.entity.id.localId)
                            assertTrue(ImportedExtra.all().toList().isEmpty())
                        }
                    }
                }
                f.withRuntime { store ->
                    store.transactional {
                        assertEquals(21L, ImportedItem.new().entity.id.localId)
                        assertEquals(0L, ImportedExtra.new().entity.id.localId)
                    }
                }
            }
        }

    @Test fun `same local ID in two retained types remains scoped to its exact class`() =
        withImportModel(ImportedItem, ImportedExtra) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Item").setProperty("title", "first")
                    tx.newEntity("Extra").setProperty("note", "second")
                }
                f.import()
                f.withRuntime { store -> store.transactional(readonly = true) {
                    val first = ImportedItem.all().toList().single()
                    val second = ImportedExtra.all().toList().single()
                    assertEquals(0L, first.entity.id.localId)
                    assertEquals(0L, second.entity.id.localId)
                    assertEquals(0, first.entity.id.typeId)
                    assertEquals(1, second.entity.id.typeId)
                    assertEquals("first", first.title)
                    assertEquals("second", second.note)
                } }
            }
        }

    @Test fun `case and Unicode normalized application counter collisions refuse before disk creation`() =
        withImportModel(ImportedItem) {
            for (names in listOf(listOf("counter", "COUNTER"), listOf("ß", "SS"),
                listOf("ı", "I"), listOf("SEQUENCE_CLASSID"))) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { tx ->
                        tx.newEntity("Item")
                        names.forEach { tx.getSequence(it).set(17) }
                    }
                    assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
                    assertFalse(Files.exists(f.targetPath), "Counter collision must be rejected before target creation")
                    f.assertSourceRemains()
                }
            }
        }

    @Test fun `omitted highest source type still constrains saved class watermark`() =
        withImportModel(ImportedItem, ImportedExtra) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Item")
                    tx.newEntity("Deleted").delete()
                    tx.getSequence("${f.storeName}.entity.types.sequence").set(0)
                }
                assertFails { f.import(XodusImportOptions(skipObsoleteData = true,
                    validateDataAfterMigration = false)) }
                assertFalse(Files.exists(f.targetPath))
                f.assertSourceRemains()
            }
        }

    private fun sequences(): Map<String, Long> = StaticStoreContainer.dbProvider!!.withSession { session ->
        session.beginReadOnly()
        try {
            session.query("select name, value from OSequence").use { rows ->
                buildMap {
                    while (rows.hasNext()) {
                        val row = rows.next()
                        put(row.getProperty<String>("name")!!, row.getProperty<Number>("value")!!.toLong())
                    }
                }
            }
        } finally { session.activeTransaction.rollback() }
    }
}
