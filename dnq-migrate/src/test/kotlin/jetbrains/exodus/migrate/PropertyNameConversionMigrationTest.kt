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

import kotlinx.dnq.query.toList
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PropertyNameConversionMigrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `ordinary source alias maps to declared stored slot and survives cold reopen`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("Item").apply {
                    setProperty("oldTitle", "renamed")
                    setProperty("count", 42)
                } }
                val report = f.import(XodusImportOptions(autoIndexSimpleProperties = false),
                    map = { if (it == "oldTitle") "title" else it })
                assertEquals(1L, report.rows)
                f.withRuntime { store ->
                    store.transactional(readonly = true) {
                        val item = ImportedItem.all().toList().single()
                        assertEquals("renamed", item.title)
                        assertEquals(42, item.count)
                    }
                }
            }
        }

    @Test fun `mapped collision with unchanged field refuses even when comparison is off`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("Item").apply {
                    setProperty("oldTitle", "first")
                    setProperty("title", "second")
                } }
                assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false),
                    map = { if (it == "oldTitle") "title" else it }) }
                assertTrue(Files.exists(f.targetPath))
                assertFails { f.withRuntime { } }
                f.assertSourceRemains()
            }
        }

    @Test fun `unbound mapped destination never becomes a dynamic property`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item").setProperty("oldTitle", "not declared") }
            val report = f.preflight(map = { if (it == "oldTitle") "undeclared" else it })
            assertTrue(report.blockers.any {
                it.storedName == "undeclared" && it.reason == "unknown scalar destination"
            }, report.blockers.toString())
            assertFalse(Files.exists(f.targetPath))
            assertFails { f.import(map = { if (it == "oldTitle") "undeclared" else it }) }
            f.assertSourceRemains()
        }
    }

    @Test fun `ordinary mapped suffix is not treated as a generated link identity`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("oldId", 17) }
                f.import(map = { if (it == "oldId") "next_targetEntityId" else it })
                f.withRuntime { store -> store.transactional(readonly = true) {
                    assertEquals(17, ImportedItem.all().toList().single().nextTargetEntityId)
                } }
            }
        }

    @Test fun `original scalar and text payload sharing a source name uses payload precedence`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("Item").apply {
                    setProperty("text", "older ordinary value")
                    setBlobString("text", "payload wins")
                } }
                f.import()
                f.withRuntime { store -> store.transactional(readonly = true) {
                    assertEquals("payload wins", ImportedItem.all().toList().single().text)
                } }
            }
        }

    @Test fun `preflight names unknown type scalar payload and link with and without omission`(): Unit =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    val item = tx.newEntity("Item")
                    item.setProperty("retiredScalar", "old")
                    item.setBlob("retiredPayload", byteArrayOf(1).inputStream())
                    item.addLink("retiredLink", tx.newEntity("Item"))
                    tx.newEntity("RetiredType")
                }
                val report = f.preflight()
                assertTrue(report.blockers.any { it.storedName == "RetiredType" && it.reason == "unmapped type" })
                assertTrue(report.blockers.any {
                    it.storedName == "retiredScalar" && it.reason == "unknown scalar destination"
                })
                assertTrue(report.blockers.any {
                    it.storedName == "retiredPayload" && it.reason == "unknown payload destination"
                })
                assertTrue(report.blockers.any { it.storedName == "retiredLink" && it.reason == "Unknown link" })
                assertFalse(Files.exists(f.targetPath))

                val skipping = f.preflight(XodusImportOptions(skipObsoleteData = true))
                assertTrue(skipping.blockers.isEmpty(), skipping.blockers.toString())
                for (name in listOf("RetiredType", "retiredScalar", "retiredPayload", "retiredLink")) {
                    assertTrue(skipping.warnings.any { it.storedName == name }, skipping.warnings.toString())
                }
                val imported = f.import(XodusImportOptions(skipObsoleteData = true, autoIndexSimpleProperties = false))
                for (name in listOf("RetiredType", "retiredScalar", "retiredPayload", "retiredLink")) {
                    assertTrue(imported.omissions.any { it.storedName == name }, imported.omissions.toString())
                }
                f.withRuntime { store -> store.transactional(readonly = true) {
                    assertEquals(2, ImportedItem.all().toList().size)
                } }
            }
        }

    @Test fun `unknown data is opt-in omitted but a known-slot collision is not`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("title", "kept")
                setProperty("retired", "omitted")
                setBlob("oldBlob", byteArrayOf(1, 2, 3).inputStream())
            } }
            val report = f.import(XodusImportOptions(skipObsoleteData = true, autoIndexSimpleProperties = false))
            assertTrue(report.omissions.any { it.storedName == "retired" })
            assertTrue(report.omissions.any { it.storedName == "oldBlob" })
            f.withRuntime { store -> store.transactional(readonly = true) {
                assertEquals("kept", ImportedItem.all().toList().single().title)
            } }
        }
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("title", "original")
                setProperty("oldTitle", "collision")
            } }
            val collision = f.preflight(XodusImportOptions(skipObsoleteData = true),
                map = { if (it == "oldTitle") "title" else it })
            assertTrue(collision.blockers.any { it.storedName == "title" && it.reason == "property mapping collision" },
                collision.blockers.toString())
            assertFails { f.import(XodusImportOptions(skipObsoleteData = true, validateDataAfterMigration = false),
                map = { if (it == "oldTitle") "title" else it }) }
            f.assertSourceRemains()
        }
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("count", 42)
                setBlob("count", byteArrayOf(1).inputStream())
            } }
            val collision = f.preflight(XodusImportOptions(skipObsoleteData = true))
            assertTrue(collision.blockers.any { it.storedName == "count" && it.reason == "scalar/payload collision" },
                collision.blockers.toString())
            assertFails { f.import(XodusImportOptions(skipObsoleteData = true,
                validateDataAfterMigration = false)) }
            f.assertSourceRemains()
        }
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("oldTitle", "renamed scalar")
                setBlobString("text", "declared TEXT payload")
            } }
            val mapper: (String) -> String = { if (it == "oldTitle") "text" else it }
            val collision = f.preflight(XodusImportOptions(skipObsoleteData = true), map = mapper)
            assertTrue(collision.blockers.any { it.storedName == "text" && it.reason == "property mapping collision" },
                collision.blockers.toString())
            assertFails { f.import(XodusImportOptions(skipObsoleteData = true,
                validateDataAfterMigration = false), map = mapper) }
            f.assertSourceRemains()
        }
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("title", "ordinary scalar")
                setBlobString("title", "not a declared TEXT payload")
            } }
            val collision = f.preflight(XodusImportOptions(skipObsoleteData = true))
            assertTrue(collision.blockers.any { it.storedName == "title" && it.reason == "scalar/payload collision" },
                collision.blockers.toString())
            assertFails { f.import(XodusImportOptions(skipObsoleteData = true,
                validateDataAfterMigration = false)) }
            f.assertSourceRemains()
        }
    }
}
