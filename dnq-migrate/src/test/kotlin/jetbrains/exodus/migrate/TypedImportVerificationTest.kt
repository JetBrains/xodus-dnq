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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TypedImportVerificationTest {
    @get:Rule val temporary = TemporaryFolder()

    private val mappings = TypedMigrationMappings(mapOf(
        MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "oldTitle") to "title",
        MigrationFieldKey("Item", MigrationFieldKind.BLOB, "oldBinary") to "binary",
        MigrationFieldKey("Item", MigrationFieldKind.LINK, "oldNext") to "next"),
        mapOf(MigrationStringKey("Item", "oldTitle", "before") to "after"))

    @Test fun `explicit blob check overrides the inherited scalar verification choice`() =
        withImportModel(ImportedItem) {
            data class Choice(val scalar: Boolean, val blobs: Boolean?, val expectedBlobs: Boolean)
            val choices = listOf(
                Choice(false, null, false), Choice(true, null, true),
                Choice(false, false, false), Choice(false, true, true),
                Choice(true, false, false), Choice(true, true, true))
            for (choice in choices) ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    val a = tx.newEntity("Item").apply {
                        setProperty("oldTitle", "before")
                        setBlob("oldBinary", byteArrayOf(0, 7, -1).inputStream())
                    }
                    val b = tx.newEntity("Item").apply { setProperty("oldTitle", "before ") }
                    a.addLink("oldNext", b)
                }
                f.closeSource()
                val report = importXodus(f.source, f.target, mappings, options = XodusImportOptions(
                    validateDataAfterMigration = choice.scalar, validateBlobs = choice.blobs,
                    autoIndexSimpleProperties = false))
                assertEquals(2L, report.rows)
                assertEquals(1L, report.edges)
                assertEquals(2L, report.copiedProperties)
                assertEquals(1L, report.copiedBlobs)
                assertEquals(0L, report.skippedSourceBlobs)
                assertEquals(if (choice.scalar) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED,
                    report.comparison)
                assertEquals(if (choice.expectedBlobs) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED,
                    report.blobComparison)
                assertEquals(if (choice.expectedBlobs) 1L else 0L, report.verifiedBlobs)
                assertEquals(0L, report.skippedVerificationBlobs)
                assertEquals(ImportCheckStatus.SKIPPED, report.reciprocalVerification)
                assertNull(report.preflight)
                assertTrue(report.baselineCommitted)
                f.withRuntime { store -> store.transactional(readonly = true) {
                    val rows = ImportedItem.all().toList().associateBy { it.entity.id.localId }
                    assertEquals("after", rows.getValue(0L).title)
                    assertEquals("before ", rows.getValue(1L).title)
                    assertContentEquals(byteArrayOf(0, 7, -1), rows.getValue(0L).binary!!.readBytes())
                    assertEquals(rows.getValue(1L), rows.getValue(0L).next)
                } }
                f.assertSourceRemains()
            }
        }

    @Test fun `enabled comparison distinguishes zero payloads and successful optional preflight`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("oldTitle", "before") }
                f.closeSource()
                val report = importXodus(f.source, f.target, mappings, options = XodusImportOptions(
                    preflight = true, validateDataAfterMigration = true, autoIndexSimpleProperties = false))
                assertEquals(ImportCheckStatus.PASSED, report.comparison)
                assertEquals(ImportCheckStatus.PASSED, report.blobComparison)
                assertEquals(0L, report.copiedBlobs)
                assertEquals(0L, report.verifiedBlobs)
                assertEquals(1L, report.preflight?.rows)
                assertTrue(report.preflight!!.blockers.isEmpty())
                f.withRuntime { store -> store.transactional(readonly = true) {
                    assertEquals("after", ImportedItem.all().toList().single().title)
                } }
            }
        }

    @Test fun `reciprocal proof is independent of typed scalar and blob comparisons`() =
        withImportModel(ImportedLeft, ImportedRight) {
            val mappings = TypedMigrationMappings(mapOf(
                MigrationFieldKey("Left", MigrationFieldKind.PROPERTY, "oldName") to "name",
                MigrationFieldKey("Left", MigrationFieldKind.LINK, "right") to "right",
                MigrationFieldKey("Right", MigrationFieldKind.LINK, "left") to "left"))
            for (compare in listOf(false, true)) for (reciprocal in listOf(false, true)) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { tx ->
                        val left = tx.newEntity("Left").apply { setProperty("oldName", "left literal") }
                        val right = tx.newEntity("Right").apply { setProperty("name", "right literal") }
                        left.addLink("right", right)
                        right.addLink("left", left)
                    }
                    f.closeSource()
                    val report = importXodus(f.source, f.target, mappings, options = XodusImportOptions(
                        validateDataAfterMigration = compare, validateBlobs = false,
                        verifyReciprocalLinks = reciprocal, autoIndexSimpleProperties = false))
                    assertEquals(if (compare) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED,
                        report.comparison)
                    assertEquals(ImportCheckStatus.SKIPPED, report.blobComparison)
                    assertEquals(if (reciprocal) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED,
                        report.reciprocalVerification)
                    assertEquals(2L, report.edges)
                    f.withRuntime { store -> store.transactional(readonly = true) {
                        val left = ImportedLeft.all().toList().single()
                        val right = ImportedRight.all().toList().single()
                        assertEquals("left literal", left.name)
                        assertEquals("right literal", right.name)
                        assertEquals(right, left.right)
                        assertEquals(left, right.left)
                    } }
                }
            }
        }
}
