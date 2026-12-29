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

import kotlinx.dnq.migration.ImportCheckStatus
import kotlinx.dnq.query.toList
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XodusMigrationLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `source comparison and reciprocal verification are independent for matching pairs`() =
        withImportModel(ImportedLeft, ImportedRight) {
            for (compare in listOf(false, true)) for (verify in listOf(false, true)) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { tx ->
                        val left = tx.newEntity("Left")
                        val right = tx.newEntity("Right")
                        left.setProperty("name", "left")
                        right.setProperty("name", "right")
                        left.addLink("right", right)
                        right.addLink("left", left)
                    }
                    val report = f.import(XodusImportOptions(validateDataAfterMigration = compare,
                        verifyReciprocalLinks = verify, autoIndexSimpleProperties = false))
                    assertEquals(if (compare) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED, report.comparison)
                    assertEquals(if (verify) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED,
                        report.reciprocalVerification)
                    f.withRuntime { store ->
                        store.transactional(readonly = true) {
                            val left = ImportedLeft.all().toList().single()
                            val right = ImportedRight.all().toList().single()
                            assertEquals(right, left.right)
                            assertEquals(left, right.left)
                        }
                    }
                }
            }
        }

    @Test fun `equal pair counts but crossed endpoints fail proof even when comparison is off`() =
        withImportModel(ImportedLeft, ImportedRight) {
            for (compare in listOf(false, true)) for (verify in listOf(false, true)) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { tx ->
                        val a1 = tx.newEntity("Left")
                        val a2 = tx.newEntity("Left")
                        val b1 = tx.newEntity("Right")
                        val b2 = tx.newEntity("Right")
                        a1.addLink("right", b1)
                        a2.addLink("right", b2)
                        b1.addLink("left", a2)
                        b2.addLink("left", a1)
                    }
                    val options = XodusImportOptions(validateDataAfterMigration = compare,
                        verifyReciprocalLinks = verify, autoIndexSimpleProperties = false)
                    if (verify) {
                        assertFails { f.import(options) }
                        assertTrue(Files.exists(f.targetPath))
                        var started = false
                        assertFails { f.withRuntime { started = true } }
                        assertFalse(started)
                    } else {
                        val report = f.import(options)
                        assertEquals(ImportCheckStatus.SKIPPED, report.reciprocalVerification)
                        assertEquals(if (compare) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED, report.comparison)
                    }
                    f.assertSourceRemains()
                }
            }
        }

    @Test fun `large fanout is split by edges with no empty tail and exact target set`() =
        withImportModel(ImportedHub, ImportedLeaf) {
            for (fanout in listOf(4, 5)) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { tx ->
                        val hub = tx.newEntity("Hub")
                        repeat(fanout) { n ->
                            val leaf = tx.newEntity("Leaf")
                            leaf.setProperty("name", "leaf$n")
                            hub.addLink("children", leaf)
                        }
                    }
                    val report = f.import(XodusImportOptions(entitiesPerTransaction = 2,
                        validateDataAfterMigration = false, autoIndexSimpleProperties = false))
                    assertEquals(fanout.toLong(), report.edges)
                    assertEquals((fanout + 1L) / 2L, report.edgeBatches)
                    f.withRuntime { store -> store.transactional(readonly = true) {
                        val names = ImportedHub.all().toList().single().children.toList().map { it.name }.toSet()
                        assertEquals((0 until fanout).map { "leaf$it" }.toSet(), names)
                    } }
                }
            }
        }

    @Test fun `all omitted link names produce no edge transaction`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    val first = tx.newEntity("Item")
                    first.addLink("obsolete", tx.newEntity("Item"))
                }
                val report = f.import(XodusImportOptions(skipObsoleteData = true,
                    validateDataAfterMigration = false, autoIndexSimpleProperties = false))
                assertEquals(0L, report.edges)
                assertEquals(0L, report.edgeBatches)
                assertTrue(report.omissions.any { it.storedName == "obsolete" })
                f.withRuntime { store -> store.transactional(readonly = true) {
                    assertEquals(2, ImportedItem.all().toList().size)
                } }
            }
        }

    @Test fun `duplicate unique keys fail after copied batches and cannot reopen or retry same target`() =
        withImportModel(ImportedUnique) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    repeat(2) { tx.newEntity("UniqueItem").setProperty("key", "duplicate") }
                }
                assertFails { f.import(XodusImportOptions(entitiesPerTransaction = 1,
                    validateDataAfterMigration = false, autoIndexSimpleProperties = false)) }
                assertTrue(Files.exists(f.targetPath))
                var released = false
                assertFails { f.withRuntime { released = true } }
                assertFalse(released)
                assertFails { f.import() }
                f.assertSourceRemains()
            }
        }

    @Test fun `invalid preflight and failed source comparison do not erase working source`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("Item").setProperty("notInModel", "unbound") }
                val report = f.preflight()
                assertTrue(report.blockers.isNotEmpty())
                assertFalse(Files.exists(f.targetPath))
                assertFails { f.import(XodusImportOptions(preflight = true)) }
                assertFalse(Files.exists(f.targetPath))
                f.assertSourceRemains()
            }
        }
}
