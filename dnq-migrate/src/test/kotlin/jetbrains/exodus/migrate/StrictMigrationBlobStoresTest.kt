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

import jetbrains.shaded.exodus.ArrayByteIterable
import jetbrains.shaded.exodus.CompoundByteIterable
import jetbrains.shaded.exodus.ExodusException
import jetbrains.shaded.exodus.bindings.LongBinding
import jetbrains.shaded.exodus.entitystore.*
import jetbrains.shaded.exodus.entitystore.tables.PropertyKey
import jetbrains.shaded.exodus.env.Environments
import jetbrains.shaded.exodus.env.Transaction
import jetbrains.shaded.exodus.log.CompressedUnsignedLongByteIterable
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class StrictMigrationBlobStoresTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `real external inline and zero payloads and missing vault never open at metadata stage`() {
        val directory = temporary.newFolder()
        val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(4).setBlobMaxReadWaitingInterval(0)
        val bytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        val name = "external\nblob\u2028name"
        var opens = 0
        fun open() = object : PersistentEntityStoreImpl(config, Environments.newInstance(directory), null, "data") {
            override fun getBlob(tx: PersistentStoreTransaction, entity: PersistentEntity, blobName: String): InputStream? {
                opens++
                return super.getBlob(tx, entity, blobName)
            }
        }.apply { setCloseEnvironment(true) }
        open().use { source ->
            source.executeInTransaction {
                val item = it.newEntity("Item")
                item.setBlob(name, bytes.inputStream())
                item.setBlob("small", byteArrayOf(1).inputStream())
                item.setBlob("empty", byteArrayOf().inputStream())
                assertEquals(BlobProblem.METADATA, assertFailsWith<StrictBlobFailure> {
                    recordedSourceBlobs(item as PersistentEntity)
                }.problem)
            }
        }
        lateinit var expired: StrictSourceBlob
        open().use { source ->
            source.withReadonlyTx { tx ->
                val item = tx.getAll("Item").single() as PersistentEntity
                val handle = source.getBlobs(tx as PersistentStoreTransaction, item).single { it.first == name }.second
                val file = source.blobVault.getBlobLocation(handle)
                val entries = recordedSourceBlobs(item).associateBy { it.name }
                assertEquals(mapOf(name to 6L, "small" to 1L, "empty" to 0L), entries.mapValues { it.value.recordedLength })
                assertEquals(0, opens)
                val blob = entries.getValue(name)
                expired = blob
                assertContentEquals(bytes, assertNotNull(blob.open(true, true)).use { it.readAllBytes() })
                assertEquals(-1, assertNotNull(entries.getValue("empty").open(false, true)).use { it.read() })
                assertEquals(2, opens)

                fun checkPolicy() {
                    val before = opens
                    val denied = assertFailsWith<StrictBlobFailure> { blob.open(true, false) }
                    assertEquals(BlobProblem.OPEN, denied.problem)
                    assertEquals(name, denied.site.identity.name)
                    assertTrue(denied.message.orEmpty().contains("external\\u000ablob\\u2028name"))
                    assertEquals(1, denied.message.orEmpty().lines().size)
                    assertFalse(denied.stackTraceToString().contains(file.path))
                    assertNull(blob.open(true, true))
                    assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { blob.open(false, false) }.problem)
                    assertNull(blob.open(false, true))
                    assertEquals(before + 4, opens)
                }
                assertTrue(file.isFile)
                file.writeBytes(byteArrayOf(1))
                checkPolicy()
                assertTrue(file.delete())
                assertEquals(6L, recordedSourceBlobs(item).single { it.name == name }.recordedLength)
                checkPolicy()

                val parent = file.toPath().parent
                val moved = Files.move(parent, parent.resolveSibling("saved-vault-fixture"))
                try {
                    Files.createSymbolicLink(parent, parent.resolveSibling("missing-vault-fixture"))
                    assertFalse(Files.exists(parent))
                    checkPolicy()
                } finally {
                    Files.deleteIfExists(parent)
                    Files.move(moved, parent)
                }

                val before = opens
                tx.queryCancellingPolicy = object : QueryCancellingPolicy {
                    override fun needToCancel() = true
                    override fun doCancel() { throw ExodusException("private cancellation") }
                }
                assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { blob.open(true, true) }.problem)
                assertEquals(before, opens)
            }
            val before = opens
            assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { expired.open(false, true) }.problem)
            assertEquals(before, opens)
        }
    }

    @Test
    fun `primary rows detect orphan names invalid inline lengths and unknown external length`() {
        val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(1)
        val store = object : PersistentEntityStoreImpl(config, Environments.newInstance(temporary.newFolder()), null, "data") {
            var externalLength: Long? = null
            override fun getBlobFileLength(handle: Long, txn: Transaction): Long? = externalLength
        }.apply { setCloseEnvironment(true) }
        store.use { source ->
            source.executeInTransaction {
                val item = it.newEntity("Item")
                item.setBlob("external", byteArrayOf(1, 2).inputStream())
                item.setBlob("inline", byteArrayOf(1).inputStream())
            }
            fun replaceRow(length: Long?) = source.executeInTransaction {
                val tx = it as PersistentStoreTransaction
                val id = tx.getAll("Item").single().id
                val table = source.getBlobsTable(tx, id.typeId).primaryIndex
                val orphan = PropertyKey.propertyKeyToEntry(PropertyKey(id.localId, 12345))
                if (length == null) table.put(tx.environmentTransaction, orphan, LongBinding.longToCompressedEntry(0))
                else {
                    table.delete(tx.environmentTransaction, orphan)
                    val key = PropertyKey(id.localId, source.getPropertyId(tx, "inline", false))
                    val handle = if (source.useVersion1Format()) Long.MAX_VALUE - 1 else 1L
                    val encodedLength = if (length < 0) ArrayByteIterable(ByteArray(10).apply { this[9] = 0x81.toByte() })
                    else CompressedUnsignedLongByteIterable.getIterable(length)
                    assertEquals(length, CompressedUnsignedLongByteIterable.getLong(encodedLength))
                    table.put(tx.environmentTransaction, PropertyKey.propertyKeyToEntry(key),
                        CompoundByteIterable(arrayOf(LongBinding.longToCompressedEntry(handle), encodedLength)))
                }
            }
            source.withReadonlyTx {
                val item = it.getAll("Item").single() as PersistentEntity
                assertNull(recordedSourceBlobs(item).single { b -> b.name == "external" }.recordedLength)
                source.externalLength = -1
                val failure = assertFailsWith<StrictBlobFailure> { recordedSourceBlobs(item) }
                assertEquals(BlobProblem.METADATA, failure.problem)
                assertEquals("external", failure.site.identity.name)
                source.externalLength = 2
            }
            for ((length, expectedName) in listOf(null to "<entries>", Long.MIN_VALUE to "inline",
                Int.MAX_VALUE.toLong() + 1 to "inline")) {
                replaceRow(length)
                source.withReadonlyTx {
                    val item = it.getAll("Item").single() as PersistentEntity
                    if (length == null) {
                        val tx = it as PersistentStoreTransaction
                        assertNotNull(source.getBlobsTable(tx, item.id.typeId)
                            .get(tx.environmentTransaction, PropertyKey(item.id.localId, 12345)))
                        assertEquals(2, source.getBlobs(tx, item).size)
                    }
                    val failure = assertFailsWith<StrictBlobFailure> { recordedSourceBlobs(item) }
                    assertEquals(BlobProblem.METADATA, failure.problem)
                    assertEquals(expectedName, failure.site.identity.name)
                }
            }
        }
    }

    @Test
    fun `real vault opens once and short reads fail instead of being omitted`() {
        val directory = temporary.newFolder()
        val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(0).setBlobMaxReadWaitingInterval(0)
        val nextHandle = AtomicLong()
        var loads = 0
        var closes = 0
        var denied = false
        var shortened = false
        var interrupted = false
        val vault = object : FileSystemBlobVault(config, directory.toPath(), "blobs", nextHandle::getAndIncrement) {
            override fun getContent(handle: Long, txn: Transaction, expectedSize: Long?): InputStream? {
                loads++
                if (denied) throw IOException("private payload")
                val stream = super.getContent(handle, txn, expectedSize) ?: return null
                return object : FilterInputStream(stream) {
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        if (interrupted) throw InterruptedIOException("private payload")
                        return if (shortened) -1 else super.read(bytes, offset, length)
                    }
                    override fun close() { closes++; super.close() }
                }
            }
        }
        PersistentEntityStores.newInstance(config, Environments.newInstance(directory), vault, "data").use { source ->
            source.setCloseEnvironment(true)
            val bytes = byteArrayOf(2, 3, 4)
            source.executeInTransaction { it.newEntity("Item").setBlob("original", bytes.inputStream()) }
            source.withReadonlyTx { tx ->
                val blob = recordedSourceBlobs(tx.getAll("Item").single() as PersistentEntity).single()
                assertEquals(3L, blob.recordedLength)
                assertEquals(0, loads)
                assertContentEquals(bytes, assertNotNull(blob.open(false, true)).use { it.readAllBytes() })
                assertEquals(1, loads)
                assertEquals(1, closes)
                denied = true
                assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { blob.open(false, false) }.problem)
                assertNull(blob.open(false, true))
                denied = false
                shortened = true
                assertEquals(BlobProblem.LENGTH, assertFailsWith<StrictBlobFailure> {
                    assertNotNull(blob.open(false, true)).use { it.readAllBytes() }
                }.problem)
                shortened = false
                interrupted = true
                try {
                    assertEquals(BlobProblem.READ, assertFailsWith<StrictBlobFailure> {
                        assertNotNull(blob.open(true, true)).use { it.readAllBytes() }
                    }.problem)
                    assertTrue(Thread.currentThread().isInterrupted)
                } finally {
                    Thread.interrupted()
                }
                assertEquals(5, loads)
                assertEquals(3, closes)
            }
        }
    }
}
