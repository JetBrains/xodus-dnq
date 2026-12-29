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

import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.shaded.exodus.entitystore.PersistentEntity
import jetbrains.shaded.exodus.entitystore.PersistentEntityStoreConfig
import jetbrains.shaded.exodus.entitystore.PersistentEntityStoreImpl
import jetbrains.shaded.exodus.entitystore.PersistentEntityStores
import jetbrains.shaded.exodus.entitystore.PersistentStoreTransaction
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.FreshImportFailed
import kotlinx.dnq.migration.ImportCheckStatus
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdRequiredBlobProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class TypedImportBlobTest {
    @get:Rule val temporary = TemporaryFolder()

    private val payload = ByteArray(32 * 1024) { (it * 31).toByte() }
    private val text = "before\u0000Ω after"
    private val mappings = TypedMigrationMappings(names = mapOf(
        MigrationFieldKey("Item", MigrationFieldKind.BLOB, "oldBinary") to "binary",
        MigrationFieldKey("Item", MigrationFieldKind.BLOB, "oldText") to "text",
    ))

    @Test fun `typed disk import preserves renamed binary TEXT and present empty payloads`() =
        withImportModel(ImportedItem) {
            for (compare in listOf(false, true)) for (blobs in listOf(false, true)) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { tx ->
                        tx.newEntity("Item").apply {
                            setProperty("title", "populated")
                            setBlob("oldBinary", payload.inputStream())
                            setBlobString("oldText", text)
                        }
                        tx.newEntity("Item").apply {
                            setProperty("title", "empty")
                            setBlob("oldBinary", byteArrayOf().inputStream())
                            setBlobString("oldText", "")
                        }
                    }
                    f.closeSource()
                    val report = importXodus(f.source, f.target, mappings, options = options(compare, blobs))
                    assertEquals(2L, report.rows)
                    assertEquals(2L, report.copiedProperties)
                    assertEquals(4L, report.copiedBlobs)
                    assertEquals(0L, report.skippedSourceBlobs)
                    assertEquals(if (compare) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED, report.comparison)
                    assertEquals(if (blobs) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED, report.blobComparison)
                    assertEquals(if (blobs) 4L else 0L, report.verifiedBlobs)
                    assertEquals(0L, report.skippedVerificationBlobs)
                    assertTrue(report.baselineCommitted)
                    f.withRuntime { store ->
                        store.transactional(readonly = true) {
                            val rows = ImportedItem.all().toList().associateBy { it.title }
                            assertEquals(setOf("populated", "empty"), rows.keys)
                            assertContentEquals(payload, assertNotNull(rows.getValue("populated").binary).use { it.readBytes() })
                            assertEquals(text, rows.getValue("populated").text)
                            assertContentEquals(byteArrayOf(), assertNotNull(rows.getValue("empty").binary).use { it.readBytes() })
                            assertEquals("", rows.getValue("empty").text)
                        }
                        StaticStoreContainer.dbProvider!!.withSession { session ->
                            session.beginReadOnly()
                            try {
                                session.query("select from Item").use { result ->
                                    val rows = result.vertexStream().toList().associateBy { it.getProperty<String>("title") }
                                    for ((title, raw, expectedText, binary) in listOf(
                                        BlobExpectation("populated", java.io.ByteArrayOutputStream().also {
                                            java.io.DataOutputStream(it).writeUTF(text)
                                        }.toByteArray(), text, payload),
                                        BlobExpectation("empty", byteArrayOf(), "", byteArrayOf()),
                                    )) {
                                        val row = rows.getValue(title)
                                        assertFalse(row.hasProperty("oldBinary"))
                                        assertFalse(row.hasProperty("oldText"))
                                        assertContentEquals(raw, row.getProperty<RecordBytes>("text")?.toStream())
                                        assertEquals(raw.size.toLong(), row.getProperty<Long>(YTDBVertexEntity.blobSizeProperty("text")))
                                        assertEquals(expectedText.hashCode(), row.getProperty<Int>(YTDBVertexEntity.blobHashProperty("text")))
                                        assertContentEquals(binary, row.getProperty<RecordBytes>("binary")?.toStream())
                                        assertEquals(binary.size.toLong(), row.getProperty<Long>(YTDBVertexEntity.blobSizeProperty("binary")))
                                    }
                                }
                            } finally { session.activeTransaction.rollback() }
                        }
                    }
                }
            }
        }

    @Test fun `missing external vault is strict even without comparison and metadata preflight never opens it`() =
        withImportModel(ImportedItem) {
            withoutBlobOpenWait {
                ApplicationImportFixture(temporary).use { f ->
                    seedExternalAndSibling(f)
                    Files.delete(vaultFile(f, "Item", "oldBinary"))
                    val preflight = preflightXodus(f.source, mappings)
                    assertTrue(preflight.blockers.isEmpty())
                    assertFalse(Files.exists(f.targetPath))
                    val failure = assertFailsWith<FreshImportFailed> {
                        importXodus(f.source, f.target, mappings, options = options(false, false, batchSize = 1))
                    }
                    assertEquals("vertices", failure.phase)
                    assertEquals(1L, failure.rowsCommitted)
                    assertEquals(ImportCheckStatus.SKIPPED, failure.comparison)
                    assertEquals(ImportCheckStatus.SKIPPED, failure.blobComparison)
                    assertFalse(failure.baselineCommitted)
                    assertTrue(Files.exists(f.targetPath))
                }
            }
        }

    @Test fun `explicit optional open skip is incomplete but copies and verifies sibling and commits baseline`() =
        withImportModel(ImportedItem) {
            withoutBlobOpenWait {
                for (compare in listOf(false, true)) for (blobs in listOf(false, true)) {
                    ApplicationImportFixture(temporary).use { f ->
                        seedExternalAndSibling(f)
                        Files.delete(vaultFile(f, "Item", "oldBinary"))
                        val report = importXodus(f.source, f.target, mappings, options =
                            options(compare, blobs, allowSkip = true))
                        assertEquals(2L, report.rows)
                        assertEquals(2L, report.copiedProperties)
                        assertEquals(1L, report.copiedBlobs)
                        assertEquals(1L, report.skippedSourceBlobs)
                        assertEquals(if (compare) ImportCheckStatus.PASSED else ImportCheckStatus.SKIPPED, report.comparison)
                        assertEquals(if (blobs) ImportCheckStatus.INCOMPLETE else ImportCheckStatus.SKIPPED, report.blobComparison)
                        assertEquals(if (blobs) 1L else 0L, report.verifiedBlobs)
                        assertEquals(if (blobs) 1L else 0L, report.skippedVerificationBlobs)
                        assertTrue(report.baselineCommitted)
                        f.withRuntime { store -> store.transactional(readonly = true) {
                            val rows = ImportedItem.all().toList().associateBy { it.title }
                            assertEquals(setOf("first", "second"), rows.keys)
                            assertNull(rows.getValue("second").binary)
                            assertEquals(text, rows.getValue("second").text)
                        } }
                    }
                }
            }
        }

    @Test fun `required missing source payload cannot be omitted with explicit permission`() =
        withImportModel(RequiredImportedBlob) {
            withoutBlobOpenWait {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { tx -> tx.newEntity("RequiredBlob").setBlob("payload", payload.inputStream()) }
                    Files.delete(vaultFile(f, "RequiredBlob", "payload"))
                    val failure = assertFailsWith<FreshImportFailed> {
                        importXodus(f.source, f.target, TypedMigrationMappings(),
                            options = options(false, false, allowSkip = true))
                    }
                    assertEquals("vertices", failure.phase)
                    assertEquals(0L, failure.skippedSourceBlobs)
                    assertFalse(failure.baselineCommitted)
                }
            }
        }

    @Test fun `malformed source TEXT cannot be omitted by optional open permission`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Item").apply {
                        setProperty("title", "invalid text")
                        setBlob("oldText", byteArrayOf(0xc3.toByte(), 0x28).inputStream())
                    }
                }
                f.closeSource()
                val failure = assertFailsWith<FreshImportFailed> {
                    importXodus(f.source, f.target, mappings, options = options(false, false, allowSkip = true))
                }
                assertEquals("vertices", failure.phase)
                assertEquals(0L, failure.skippedSourceBlobs)
                assertFalse(failure.baselineCommitted)
            }
        }

    @Test fun `truncated real vault fails strict copy with checks disabled`() =
        withImportModel(ImportedItem) {
            withoutBlobOpenWait {
                ApplicationImportFixture(temporary).use { f ->
                    seedExternalAndSibling(f)
                    Files.write(vaultFile(f, "Item", "oldBinary"), byteArrayOf(9))
                    val failure = assertFailsWith<FreshImportFailed> {
                        importXodus(f.source, f.target, mappings, options = options(false, false))
                    }
                    assertEquals("vertices", failure.phase)
                    assertEquals(0L, failure.skippedSourceBlobs)
                    assertFalse(failure.baselineCommitted)
                }
            }
        }

    private fun seedExternalAndSibling(f: ApplicationImportFixture) {
        f.write { tx ->
            tx.newEntity("Item").setProperty("title", "first")
            tx.newEntity("Item").apply {
                setProperty("title", "second")
                setBlob("oldBinary", payload.inputStream())
                setBlobString("oldText", text)
            }
        }
    }

    private fun vaultFile(f: ApplicationImportFixture, type: String, name: String): Path {
        f.closeSource()
        (PersistentEntityStores.newInstance(f.sourceDirectory.toFile()) as PersistentEntityStoreImpl).use { source ->
            return source.withReadonlyTx { tx ->
                val row = tx.getAll(type).last() as PersistentEntity
                val handle = source.getBlobs(tx as PersistentStoreTransaction, row).single { it.first == name }.second
                source.blobVault.getBlobLocation(handle).toPath().also {
                    assertContentEquals(payload, Files.readAllBytes(it), "Expected a real external vault file")
                }
            }
        }
    }

    private fun options(compare: Boolean, blobs: Boolean, allowSkip: Boolean = false, batchSize: Int = 100) =
        XodusImportOptions(validateDataAfterMigration = compare, validateBlobs = blobs,
            allowSourceBlobOpenFailure = allowSkip, entitiesPerTransaction = batchSize,
            autoIndexSimpleProperties = false)

    private fun withoutBlobOpenWait(run: () -> Unit) {
        val key = PersistentEntityStoreConfig.BLOB_MAX_READ_WAITING_INTERVAL
        val previous = System.setProperty(key, "0")
        try { run() } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
    }

    private data class BlobExpectation(val title: String, val raw: ByteArray, val text: String, val binary: ByteArray)

    class RequiredImportedBlob(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredImportedBlob>("RequiredBlob")
        var payload by xdRequiredBlobProp()
    }
}
