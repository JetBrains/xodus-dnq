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
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdStringProp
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
                    tx.getSequence("unsavedCounter")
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

    open class Parent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Parent>("Parent")
        var label by xdStringProp(indexed = false)
    }

    class Child(entity: Entity) : Parent(entity) {
        companion object : XdNaturalEntityType<Child>("Child")
    }

    class Later(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Later>("Later")
    }

    @Test fun `same local ID in parent and child survives inherited lookup and later allocation`() =
        withImportModel(Parent, Child) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Parent").setProperty("label", "parent")
                    tx.newEntity("Child").setProperty("label", "child")
                }
                f.import()
                f.withRuntime { store -> store.transactional(readonly = true) {
                    val parent = Parent.all().toList().single { it.entity.type == "Parent" }
                    val child = Child.all().toList().single()
                    assertEquals(0L, parent.entity.id.localId)
                    assertEquals(0L, child.entity.id.localId)
                    assertEquals(0, parent.entity.id.typeId)
                    assertEquals(1, child.entity.id.typeId)
                    assertEquals("parent", parent.label)
                    assertEquals("child", child.label)
                } }
                XdModel.registerNode(Later)
                StaticStoreContainer.withMigratedDiskStore(f.targetDirectory, f.databaseName, "admin", "password",
                    DiskStartupMode.MIGRATE_EXISTING, ApplicationImportFixture.assurances,
                    autoIndexSimpleProperties = false) { store ->
                    store.transactional {
                        val later = Later.new()
                        assertEquals(2, later.entity.id.typeId)
                        assertEquals(0L, later.entity.id.localId)
                        assertEquals(1L, Child.new().entity.id.localId)
                    }
                }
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

    @Test fun `omitted high sparse type does not reuse its class ID`() =
        withImportModel(ImportedItem, ImportedExtra) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Item")
                    repeat(4) { tx.newEntity("Omitted").delete() }
                    tx.getSequence("${f.storeName}.entity.types.sequence").set(9)
                    tx.getSequence("${f.storeName}.entities.sequences#0").set(50)
                }
                f.import(XodusImportOptions(skipObsoleteData = true))
                f.withRuntime { store ->
                    assertEquals(10L, sequences().getValue(CLASS_ID_SEQUENCE_NAME))
                    assertEquals(50L, sequences().getValue(localEntityIdSequenceName("Item")))
                    store.transactional(readonly = true) {
                        assertEquals(0L, ImportedItem.all().toList().single().entity.id.localId)
                        assertTrue(ImportedExtra.all().toList().isEmpty())
                    }
                }
                f.withRuntime { store -> store.transactional {
                    assertEquals(51L, ImportedItem.new().entity.id.localId)
                    assertEquals(10, ImportedExtra.new().entity.id.typeId)
                } }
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
