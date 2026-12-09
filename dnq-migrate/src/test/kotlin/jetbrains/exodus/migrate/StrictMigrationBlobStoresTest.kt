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

import YTDBDatabaseProviderFactory
import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.YouTrackDB
import jetbrains.exodus.entitystore.youtrackdb.*
import jetbrains.shaded.exodus.ArrayByteIterable
import jetbrains.shaded.exodus.CompoundByteIterable
import jetbrains.shaded.exodus.ExodusException
import jetbrains.shaded.exodus.bindings.LongBinding
import jetbrains.shaded.exodus.entitystore.*
import jetbrains.shaded.exodus.entitystore.tables.PropertyKey
import jetbrains.shaded.exodus.log.CompressedUnsignedLongByteIterable
import jetbrains.shaded.exodus.env.Environments
import jetbrains.shaded.exodus.env.Transaction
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
    fun `committed external blob uses one open for wrong sized deleted and unresolved backing files`() {
        val directory = temporary.newFolder()
        val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(4).setBlobMaxReadWaitingInterval(0)
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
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
                item.setBlob(name, payload.inputStream())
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
                val entries = recordedSourceBlobs(item).associateBy { it.identity.name }
                assertEquals(mapOf(name to 6L, "small" to 1L, "empty" to 0L), entries.mapValues { it.value.recordedLength })
                assertEquals(0, opens) // Observes inline and empty opens as well as external ones.
                val blob = entries.getValue(name)
                expired = blob
                val present = assertIs<BlobAcquisition.Present>(blob.acquire(BlobPhase.VERIFY, true))
                assertContentEquals(payload, present.stream.use { it.readAllBytes() })
                assertEquals(1, opens)
                val empty = assertIs<BlobAcquisition.Present>(entries.getValue("empty").acquire(BlobPhase.VERIFY, true))
                assertEquals(-1, empty.stream.use { it.read() })

                fun checkPolicy() {
                    val before = opens
                    val verify = assertFailsWith<StrictBlobFailure> { blob.acquire(BlobPhase.VERIFY) }
                    assertEquals(BlobProblem.OPEN, verify.problem)
                    assertEquals(name, verify.site.identity.name)
                    assertTrue(verify.message.orEmpty().contains("external\\u000ablob\\u2028name"))
                    assertEquals(1, verify.message.orEmpty().lines().size)
                    assertFalse(verify.stackTraceToString().contains(file.path))
                    assertEquals(BlobAcquisition.Skipped(verify.site), blob.acquire(BlobPhase.VERIFY, true))
                    val copy = assertFailsWith<StrictBlobFailure> {
                        copyStrictBlob(blob, blob.identity) { fail("unexpected write") }
                    }
                    assertEquals(BlobProblem.OPEN, copy.problem)
                    assertEquals(BlobCopy.Skipped(copy.site), copyStrictBlob(blob, blob.identity, true) { fail("unexpected write") })
                    assertEquals(before + 4, opens)
                }
                assertTrue(file.isFile)
                file.writeBytes(byteArrayOf(1))
                checkPolicy()
                assertTrue(file.delete())
                assertEquals(6L, recordedSourceBlobs(item).single { it.identity.name == name }.recordedLength)
                checkPolicy()

                val parent = file.toPath().parent
                val moved = Files.move(parent, parent.resolveSibling("saved-vault-fixture"))
                try {
                    Files.createSymbolicLink(parent, parent.resolveSibling("missing-vault-fixture"))
                    assertTrue(Files.isSymbolicLink(parent))
                    assertFalse(Files.exists(parent))
                    checkPolicy()
                } finally {
                    Files.deleteIfExists(parent)
                    Files.move(moved, parent)
                }

                val before = opens
                tx.queryCancellingPolicy = object : QueryCancellingPolicy {
                    override fun needToCancel() = true
                    override fun doCancel() { throw ExodusException("cancel before vault access") }
                }
                assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> {
                    blob.acquire(BlobPhase.VERIFY, true)
                }.problem)
                assertEquals(before, opens)
            }
            val before = opens
            assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { expired.acquire(BlobPhase.COPY, true) }.problem)
            assertEquals(before, opens)
        }
    }

    @Test
    fun `metadata accounts for primary rows and rejects invalid lengths`() {
        val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(1)
        val env = Environments.newInstance(temporary.newFolder())
        val store = object : PersistentEntityStoreImpl(config, env, null, "data") {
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
                    // The unsigned encoder cannot produce a sign bit. Supply that corrupt representation directly.
                    val encodedLength = if (length < 0) ArrayByteIterable(ByteArray(10).apply { this[9] = 0x81.toByte() })
                    else CompressedUnsignedLongByteIterable.getIterable(length)
                    assertEquals(length, CompressedUnsignedLongByteIterable.getLong(encodedLength))
                    val value = CompoundByteIterable(arrayOf(LongBinding.longToCompressedEntry(handle), encodedLength))
                    table.put(tx.environmentTransaction, PropertyKey.propertyKeyToEntry(key), value)
                }
            }
            source.withReadonlyTx {
                val item = it.getAll("Item").single() as PersistentEntity
                assertNull(recordedSourceBlobs(item).single { b -> b.identity.name == "external" }.recordedLength)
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
                    val tx = it as PersistentStoreTransaction
                    val item = tx.getAll("Item").single() as PersistentEntity
                    if (length == null) {
                        val orphan = PropertyKey(item.id.localId, 12345)
                        assertNotNull(source.getBlobsTable(tx, item.id.typeId).get(tx.environmentTransaction, orphan))
                        assertNull(source.getPropertyName(tx, orphan.propertyId))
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
    fun `real vault loads once for copy and recorded length detects a short acquired stream`() = withTarget { target, _, _ ->
        val directory = temporary.newFolder()
        val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(0).setBlobMaxReadWaitingInterval(0)
        val handle = AtomicLong()
        var loads = 0
        var closes = 0
        var shortened = false
        var denied = false
        var targetOpens = 0
        val vault = object : FileSystemBlobVault(config, directory.toPath(), "blobs", handle::getAndIncrement) {
            override fun getContent(handle: Long, txn: Transaction, expectedSize: Long?): InputStream? {
                loads++
                if (denied) throw IOException("controlled unreadable backing file")
                val stream = super.getContent(handle, txn, expectedSize) ?: return null
                return object : FilterInputStream(stream) {
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                        if (shortened) -1 else super.read(bytes, offset, length)
                    override fun close() {
                        closes++
                        super.close()
                    }
                }
            }
        }
        PersistentEntityStores.newInstance(config, Environments.newInstance(directory), vault, "data").use { source ->
            val bytes = byteArrayOf(2, 3, 4)
            source.setCloseEnvironment(true)
            source.executeInTransaction { it.newEntity("Item").setBlob("original", bytes.inputStream()) }
            source.withReadonlyTx { tx ->
                val item = tx.getAll("Item").single() as PersistentEntity
                val blob = recordedSourceBlobs(item).single()
                assertEquals(3L, blob.recordedLength)
                assertEquals(0, loads)
                target.withStoreTx {
                    val item = it.newEntity("Item", 1) as YTDBVertexEntity
                    val observed = object : YTDBVertexEntity(item.id as RIDEntityId, item.vertex, target) {
                        override fun getBlob(blobName: String): InputStream? {
                            targetOpens++
                            return super.getBlob(blobName)
                        }
                    }
                    assertEquals(BlobCopy.Copied(3), copyStrictBlob(blob, observed, "renamed", true))
                    assertEquals(1, loads)
                    denied = true
                    assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> {
                        copyStrictBlob(blob, observed, "renamed")
                    }.problem)
                    assertIs<BlobCopy.Skipped>(copyStrictBlob(blob, observed, "renamed", true))
                    assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { blob.acquire(BlobPhase.VERIFY) }.problem)
                    assertIs<BlobAcquisition.Skipped>(blob.acquire(BlobPhase.VERIFY, true))
                    denied = false
                }
                assertEquals(0, targetOpens)
                assertEquals(5, loads)
                assertEquals(1, closes)
                shortened = true
                val failure = assertFailsWith<StrictBlobFailure> {
                    target.withStoreTx {
                        copyStrictBlob(blob, it.newEntity("Item", 2) as YTDBVertexEntity, "renamed", true)
                    }
                }
                assertEquals(BlobProblem.LENGTH, failure.problem)
                assertEquals(6, loads)
                assertEquals(2, closes)
            }
            target.withReadonlyTx {
                assertContentEquals(bytes, assertNotNull(it.getAll("Item").single().getBlob("renamed")).use { b -> b.readAllBytes() })
            }
        }
    }

    @Test
    fun `interrupted source read and release abort the real writer transaction`() = withTarget { target, _, _ ->
        val committed = byteArrayOf(1, 2)
        target.withStoreTx { it.newEntity("Item", 1).setBlob("renamed", committed.inputStream()) }
        val identity = BlobIdentity("source-1", "original")
        for (allowSkip in listOf(false, true)) for (problem in listOf(BlobProblem.READ, BlobProblem.CLOSE)) {
            var opens = 0
            var reads = 0
            var eof = 0
            var closes = 0
            val stream = object : FilterInputStream(byteArrayOf(42).inputStream()) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    reads++
                    if (problem == BlobProblem.READ) throw InterruptedIOException("raw read detail")
                    return super.read(bytes, offset, length).also { if (it == -1) eof++ }
                }

                override fun close() {
                    closes++
                    super.close()
                    if (problem == BlobProblem.CLOSE) Thread.currentThread().interrupt()
                }
            }
            val blob = StrictSourceBlob(identity, 1, { opens++; stream })
            var interruptedAtHelperExit = false
            val failure = try {
                assertFailsWith<StrictBlobFailure> {
                    target.withStoreTx {
                        val item = it.getAll("Item").single() as YTDBVertexEntity
                        try {
                            copyStrictBlob(blob, item, "renamed", allowSkip)
                        } finally {
                            interruptedAtHelperExit = Thread.currentThread().isInterrupted
                        }
                    }
                }
            } finally {
                Thread.interrupted()
            }
            assertTrue(interruptedAtHelperExit)
            assertEquals(BlobSite(BlobPhase.COPY, BlobSide.SOURCE, identity), failure.site)
            assertEquals(problem, failure.problem)
            assertNull(failure.cause)
            assertEquals(1, opens)
            assertEquals(if (problem == BlobProblem.READ) 1 else 2, reads)
            assertEquals(if (problem == BlobProblem.READ) 0 else 1, eof)
            assertEquals(1, closes)
            target.withReadonlyTx {
                val stored = assertNotNull(it.getAll("Item").single().getBlob("renamed"))
                assertContentEquals(committed, stored.use { input -> input.readAllBytes() })
            }
        }
    }

    @Test
    fun `committed target distinguishes absent hidden wrong type and empty`() = withTarget { target, admin, db ->
        target.withStoreTx {
            val item = it.newEntity("Item", 1)
            item.setBlob("hiddenPayload", byteArrayOf(7).inputStream())
            item.setBlob("empty", byteArrayOf().inputStream())
            item.setProperty("scalar", "not a blob")
        }
        target.withReadonlyTx {
            assertEquals(7, assertNotNull(it.getAll("Item").single().getBlob("hiddenPayload")).use { b -> b.read() })
        }
        admin.withSession { session ->
            val tx = session.begin()
            val security = session.sharedContext.security
            val role = assertNotNull(security.getRole(session, "reader"))
            val policy = security.createSecurityPolicy(session, "hidePayload")
            policy.setReadRule("false")
            policy.setActive(true)
            security.saveSecurityPolicy(session, policy)
            security.setSecurityPolicy(session, role, "database.class.Item.hiddenPayload", policy)
            security.createUser(session, "blobReader", "test-password", arrayOf("reader"))
            tx.commit()
        }
        val params = YTDBDatabaseParams.builder().withDatabaseName("testDB")
            .withAppUser("blobReader", "test-password").withCloseDatabaseInDbProvider(false).build()
        val provider = YTDBDatabaseProviderFactory.createProvider(params, db)
        val reader = YTDBPersistentEntityStore(provider, "testDB", YTDBSchemaBuddyImpl(admin, autoInitialize = false))
        reader.withReadonlyTx {
            val item = it.getAll("Item").single() as YTDBVertexEntity
            assertNull(item.getBlob("hiddenPayload"))
            assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> {
                acquireTargetBlob(item, "hiddenPayload", BlobPhase.VERIFY, true)
            }.problem)
            assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> {
                acquireTargetBlob(item, "scalar", BlobPhase.VERIFY, true)
            }.problem)
            val absence = assertFailsWith<StrictBlobFailure> { acquireTargetBlob(item, "missing", BlobPhase.VERIFY) }
            assertEquals(BlobProblem.ABSENT, absence.problem)
            assertEquals(BlobAcquisition.Skipped(absence.site), acquireTargetBlob(item, "missing", BlobPhase.VERIFY, true))
            val empty = assertIs<BlobAcquisition.Present>(acquireTargetBlob(item, "empty", BlobPhase.VERIFY, true))
            assertEquals(-1, empty.stream.use { stream -> stream.read() })

            for (allow in listOf(false, true)) {
                for ((name, problem) in listOf("hiddenPayload" to BlobProblem.OPEN, "scalar" to BlobProblem.OPEN,
                    "missing" to BlobProblem.ABSENT, "empty" to null)) {
                    var opens = 0
                    var reads = 0
                    var closes = 0
                    val observed = object : YTDBVertexEntity(item.id as RIDEntityId, item.vertex, reader) {
                        override fun getBlob(blobName: String): InputStream? {
                            opens++
                            return super.getBlob(blobName)
                        }
                    }
                    val source = StrictSourceBlob(BlobIdentity("original-item", name), 0, {
                        object : InputStream() {
                            override fun read(): Int { reads++; return -1 }
                            override fun read(bytes: ByteArray, offset: Int, length: Int) = read()
                            override fun close() { closes++ }
                        }
                    })
                    when {
                        problem == null -> assertEquals(BlobVerification.Matched, verifyStrictBlob(source, observed, name, allow))
                        problem == BlobProblem.ABSENT && allow -> assertEquals(
                            BlobVerification.Skipped(BlobSite(BlobPhase.VERIFY, BlobSide.TARGET, BlobIdentity(item.id.toString(), name))),
                            verifyStrictBlob(source, observed, name, allow)
                        )
                        else -> {
                            val failure = assertFailsWith<StrictBlobFailure> { verifyStrictBlob(source, observed, name, allow) }
                            assertEquals(problem, failure.problem)
                            assertEquals(BlobSide.TARGET, failure.site.side)
                            assertNull(failure.cause)
                        }
                    }
                    assertEquals(1, opens)
                    assertEquals(if (problem == null) 1 else 0, reads)
                    assertEquals(1, closes)
                }
            }
        }
    }

    private fun withTarget(block: (YTDBPersistentEntityStore, YTDBDatabaseProvider, YouTrackDB) -> Unit) {
        val params = YTDBDatabaseParams.builder().withDatabaseType(DatabaseType.MEMORY)
            .withDatabasePath(temporary.newFolder().absolutePath)
            .withAppUser("admin", "password").withDatabaseName("testDB").build()
        YouTrackDBFactory.createEmbedded(params).use { db ->
            val provider = YTDBDatabaseProviderFactory.createProvider(params, db)
            provider.withSession {
                val tx = it.begin()
                it.schema.createVertexClass("Item").setCustom("classId", "1")
                tx.commit()
            }
            val schema = YTDBSchemaBuddyImpl(provider, autoInitialize = false)
            block(YTDBPersistentEntityStore(provider, "testDB", schema), provider, db)
        }
    }

    private fun <T> YTDBPersistentEntityStore.withStoreTx(block: (YTDBStoreTransactionImpl) -> T): T =
        computeInTransaction { block(it as YTDBStoreTransactionImpl) }
}
