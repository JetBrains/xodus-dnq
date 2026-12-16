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
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.common.profiler.metrics.TimeRate
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.SessionListener
import com.jetbrains.youtrackdb.internal.core.db.SessionPool
import com.jetbrains.youtrackdb.internal.core.db.SessionPoolImpl
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBConfigImpl
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.Blob
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphEmbedded
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.tx.Transaction as NativeTransaction
import jetbrains.exodus.entitystore.youtrackdb.*
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import jetbrains.shaded.exodus.bindings.ComparableSet
import jetbrains.shaded.exodus.bindings.LongBinding
import jetbrains.shaded.exodus.entitystore.*
import jetbrains.shaded.exodus.entitystore.tables.PropertyKey
import jetbrains.shaded.exodus.env.Cursor
import jetbrains.shaded.exodus.env.Environments
import jetbrains.shaded.exodus.env.Transaction
import org.apache.tinkerpop.gremlin.structure.Transaction.Status.ROLLBACK
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class TypedMigrationCopyIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    private val external = byteArrayOf(1, 2, 3, 4, 5, 6)
    private val mappings = TypedMigrationMappings(
        mapOf(MigrationFieldKey("Item", MigrationFieldKind.LINK, "old") to "next",
            MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "title") to "caption",
            MigrationFieldKey("Item", MigrationFieldKind.BLOB, "external") to "payload"),
        mapOf(MigrationStringKey("Item", "title", "exact") to "changed",
            MigrationStringKey("Item", "kept", "exact") to "alsoChanged")
    )

    @Test
    fun `public copy snapshots exact rules and checks all choices on committed data`(): Unit = Fixture().use { f ->
        f.seed()
        val title = MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "title")
        val exact = MigrationStringKey("Item", "title", "exact")
        val names = mutableMapOf(title to "caption",
            MigrationFieldKey("Item", MigrationFieldKind.LINK, "old") to "next",
            MigrationFieldKey("Item", MigrationFieldKind.BLOB, "external") to "payload")
        val strings = mutableMapOf(exact to "changed", MigrationStringKey("Item", "caption", "changed") to "wrong")
        val plan = TypedMigrationMappings(names, strings)
        names[title] = "kept"
        strings[exact] = "wrong"
        var leases = 0
        var delegated = 0
        val observed = f.observeLease { leases++ }
        val provider = object : YTDBDatabaseProvider by observed {
            override fun <R> withSession(block: (DatabaseSessionEmbedded) -> R): R {
                delegated++
                return observed.withSession(block)
            }
        }
        val copy: TypedCopyResult = copyTypedMigration(f.source, provider, plan, entitiesPerTransaction = 1)
        assertEquals(listOf(2L, 3L, 1L, 3L, 0L), listOf(
            copy.copiedEntities, copy.copiedProperties, copy.copiedLinks, copy.copiedBlobs, copy.skippedSourceBlobs))
        val originalBlobs = listOf("empty", "external", "inline")
        assertEquals(originalBlobs, f.opens.sorted())
        assertEquals(mapOf("empty" to 0, "external" to 6, "inline" to 1), f.bytes)
        assertEquals(originalBlobs, f.closed.sorted())
        assertEquals(1, f.vaultOpens)
        assertEquals("exact", f.source.withReadonlyTx { it.getAll("Item").first().getProperty("title") })

        fun observeCommitted() = f.read { s ->
            val (first, last) = f.items(s)
            assertEquals("changed", first.getProperty<String>("caption"))
            assertEquals("exact ", last.getProperty<String>("caption"))
            assertEquals("exact", first.getProperty<String>("kept"))
            assertTrue(listOf("title", "external", "out_old_link").none(first::hasProperty))
            val edge = first.getEdges(Direction.OUT, "next_link").single()
            assertEquals(listOf(first.identity, last.identity), listOf(edge.from?.identity, edge.to?.identity))
            assertEquals(62L, s.query("select value from OSequence where name = 'counter'").use {
                it.toList().single().getProperty<Long>("value")
            })
            assertEquals(6L, first.getProperty<Long>("_payload_blob_size"))
            observePropertyContent(first, "payload", byteArrayOf(1, 2, 3, 4, 5, 6))
            observePropertyContent(first, "empty", byteArrayOf())
            observePropertyContent(first, "inline", byteArrayOf(7))
        }

        observeCommitted()
        fun select(nonBlob: Boolean, blobs: Boolean, run: () -> TypedCheckResult) {
            leases = 0
            delegated = 0
            f.resetBlobAccess()
            f.beginFault = if (nonBlob || blobs) null else AssertionError("Unexpected source transaction")
            f.propertyFault = if (nonBlob) null else AssertionError("Unexpected scalar read")
            val result = try { run() } finally {
                f.beginFault = null
                f.propertyFault = null
            }
            assertEquals(TypedCheckResult(nonBlob, if (blobs) TypedBlobCheckResult(3, 0) else null), result)
            assertEquals(if (nonBlob || blobs) 1 else 0, leases)
            assertEquals(0, delegated)
            assertEquals(if (blobs) originalBlobs else emptyList(), f.opens.sorted())
            assertEquals(f.opens.sorted(), f.closed.sorted())
            assertEquals(if (blobs) 1 else 0, f.vaultOpens)
        }

        select(true, true) { checkTypedMigration(copy) }
        select(true, true) { checkTypedMigration(copy, checkNonBlob = true) }
        select(false, false) { checkTypedMigration(copy, checkNonBlob = false) }
        for (nonBlob in listOf(false, true)) for (blobs in listOf(false, true)) {
            select(nonBlob, blobs) { checkTypedMigration(copy, nonBlob, blobs) }
        }
        f.blobOpenFault = { if (it == "external") throw IOException("private-strict-check") }
        assertBlobFailure(BlobSide.SOURCE, BlobProblem.OPEN) { checkTypedMigration(copy) }
        f.blobOpenFault = {}

        // A committed scalar-only fault is outside the caller contract. Keep the blob oracle independent.
        f.writeTarget { s -> f.items(s).first().setProperty("caption", "private-scalar") }
        f.read { s ->
            val row = f.items(s).first()
            assertEquals("private-scalar", row.getProperty<String>("caption"))
            observePropertyContent(row, "payload", byteArrayOf(1, 2, 3, 4, 5, 6))
            observePropertyContent(row, "empty", byteArrayOf())
            observePropertyContent(row, "inline", byteArrayOf(7))
        }
        select(false, true) { checkTypedMigration(copy, checkNonBlob = false, checkBlobs = true) }
        val failure = assertFailsWith<IllegalStateException> { checkTypedMigration(copy, true, true) }
        assertContains(failure.message.orEmpty(), "Scalar")
        assertFalse(failure.stackTraceToString().contains("private-scalar"))
        f.writeTarget { s -> f.items(s).first().setProperty("caption", "changed") }
        f.reopen()
        assertTrue(f.provider.isOpen)
        observeCommitted()
        val closed = assertFailsWith<IllegalStateException> { checkTypedMigration(copy) }
        assertEquals("Original migration target is closed", closed.message)
    }

    @Test
    fun `public identity copy keeps the original open pair and distinguishes enabled zero`(): Unit = Fixture().use { f ->
        f.source.executeInTransaction {
            it.newEntity("Item").setProperty("title", "exact")
        }
        val copy = copyTypedMigration(f.source, f.provider)
        f.read { s ->
            val row = f.items(s).single()
            assertEquals("exact", row.getProperty<String>("title"))
            assertFalse(row.hasProperty("caption"))
        }
        assertEquals(TypedCheckResult(true, TypedBlobCheckResult(0, 0)), checkTypedMigration(copy))
        assertEquals(TypedCheckResult(false, null), checkTypedMigration(copy, false))
        f.source.close()
        assertTrue(f.provider.isOpen)
        assertFailsWith<IllegalStateException> { checkTypedMigration(copy) }
    }

    @Test
    fun `public result and plan hide engine state from Java source`() {
        val result = TypedCopyResult::class.java
        assertTrue(result.constructors.all { it.isSynthetic })
        assertEquals(setOf("getCopiedEntities", "getCopiedProperties", "getCopiedLinks", "getCopiedBlobs",
            "getSkippedSourceBlobs"), result.methods.filter { it.declaringClass == result && !it.isSynthetic }.map { it.name }.toSet())
        assertTrue(result.fields.all { it.name == "Companion" })
        assertTrue(TypedCopyResult.Companion::class.java.methods
            .filter { it.declaringClass == TypedCopyResult.Companion::class.java }.all { it.isSynthetic })
        assertTrue(TypedMigrationMappings::class.java.fields.isEmpty())
        assertTrue(TypedMigrationMappings::class.java.declaredMethods.all { it.isSynthetic })
        val api = Class.forName("jetbrains.exodus.migrate.TypedMigrationKt").declaredMethods.filterNot { it.isSynthetic }
        assertEquals(setOf(listOf(TypedCopyResult::class.java), listOf(TypedCopyResult::class.java, Boolean::class.java),
            listOf(TypedCopyResult::class.java, Boolean::class.java, Boolean::class.java)),
            api.filter { it.name == "checkTypedMigration" }.map { it.parameterTypes.toList() }.toSet())
    }

    @Test
    fun `public invalid rule refuses before writes or blob opens`() = Fixture().use { f ->
        f.seed()
        val before = f.snapshot()
        val collision = TypedMigrationMappings(mapOf(MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "title") to "kept"))
        assertFailsWith<MigrationDestinationRefusal> { copyTypedMigration(f.source, f.provider, collision) }
        assertEquals(before, f.snapshot())
        assertTrue(f.opens.isEmpty())
        assertEquals(0, f.vaultOpens)
        assertEquals(2L, copyTypedMigration(f.source, f.provider).copiedEntities)
    }

    @Test
    fun `public copy detects interruption before reading the source transaction`() = Fixture().use { f ->
        f.seed()
        var accesses = 0
        val source = object : PersistentEntityStore by f.source {
            override fun getCurrentTransaction(): StoreTransaction? {
                accesses++
                Thread.interrupted()
                return f.source.currentTransaction
            }
        }
        assertPublicInterruption { copyTypedMigration(source, f.provider) }
        assertEquals(0, accesses)
    }

    @Test
    fun `public check detects interruption before asking if the target is open`() = Fixture().use { f ->
        f.seed()
        var accesses = 0
        val target = object : YTDBDatabaseProvider by f.provider {
            override val isOpen: Boolean
                get() {
                    accesses++
                    Thread.interrupted()
                    return f.provider.isOpen
                }
        }
        val copy = copyTypedMigration(f.source, target)
        accesses = 0
        assertPublicInterruption { checkTypedMigration(copy) }
        assertEquals(TypedCheckResult(false, null), checkTypedMigration(copy, false))
        assertEquals(0, accesses)
    }

    private fun assertPublicInterruption(run: () -> Unit) {
        Thread.currentThread().interrupt()
        try {
            val failure = assertFailsWith<IllegalStateException>(block = run)
            assertEquals("Typed migration interrupted", failure.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `public default leaves no rows when the tenth entity fails`() = assertDefaultBatchAfterOpenFailure(9, 0)

    @Test
    fun `public default stops on source open and leaves exactly one batch of ten`() =
        assertDefaultBatchAfterOpenFailure(10, 10)

    private fun assertDefaultBatchAfterOpenFailure(completed: Int, committed: Int) = Fixture().use { f ->
        f.source.executeInTransaction { tx ->
            repeat(completed + 1) { index ->
                val row = tx.newEntity("Item")
                row.setProperty("ordinal", index)
                if (index == completed) row.setBlob("broken", external.inputStream())
            }
        }
        f.blobOpenFault = { throw IOException("private-open") }
        val failure = assertFailsWith<StrictBlobFailure> { copyTypedMigration(f.source, f.provider) }
        assertEquals(BlobPhase.COPY, failure.site.phase)
        assertEquals(BlobSide.SOURCE, failure.site.side)
        assertEquals(BlobProblem.OPEN, failure.problem)
        assertFalse(failure.stackTraceToString().contains("private-open"))
        assertEquals(listOf("broken"), f.opens)
        f.reopen()
        f.read { s -> assertEquals((0 until committed).toList(), f.items(s).map { it.getProperty<Int>("ordinal") }) }
        assertEquals(completed + 1L, f.source.withReadonlyTx { it.getAll("Item").size() })
    }

    @Test
    fun `public opt in keeps skips separate and still requires the mapped target`() = Fixture().use { f ->
        f.seed()
        f.blobOpenFault = { if (it == "external") throw IOException("private-copy") }
        val copy = copyTypedMigration(f.source, f.provider, mappings, allowSourceBlobOpenFailure = true)
        assertEquals(3L, copy.copiedProperties)
        assertEquals(2L, copy.copiedBlobs)
        assertEquals(1L, copy.skippedSourceBlobs)
        f.read { s ->
            val row = f.items(s).first()
            assertFalse(row.hasProperty("payload"))
            observePropertyContent(row, "inline", byteArrayOf(7))
        }
        f.blobOpenFault = { if (it != "empty") throw IOException("private-check") }
        f.resetBlobAccess()
        assertEquals(TypedCheckResult(true, TypedBlobCheckResult(1, 2)), checkTypedMigration(copy))
        assertEquals(1L, copy.skippedSourceBlobs)
        assertEquals(listOf("empty"), f.closed)
        f.blobOpenFault = {}
        f.resetBlobAccess()
        val failure = assertBlobFailure(BlobSide.TARGET, BlobProblem.ABSENT) { checkTypedMigration(copy, false, true) }
        assertEquals("payload", failure.site.identity.name)
        f.assertExternalOpenedAndClosedUnread()
    }

    @Test
    fun `public check preserves primary and release diagnostics without payloads`(): Unit = Fixture().use { f ->
        f.seed()
        var checking = false
        lateinit var lease: DatabaseSessionEmbedded
        val provider = f.observeLease { s ->
            if (checking) {
                lease = s
                s.registerListener(object : SessionListener {
                    override fun onAfterTxRollback(transaction: NativeTransaction) {
                        throw AssertionError("private-rollback", IOException("private-cause"))
                    }

                    override fun onClose(session: DatabaseSessionEmbedded) {
                        session.unregisterListener(this)
                        throw AssertionError("private-close").apply { addSuppressed(IOException("private-nested")) }
                    }
                })
            }
        }
        val copy = copyTypedMigration(f.source, provider, mappings, allowSourceBlobOpenFailure = true)
        checking = true
        for (readFault in listOf(false, true)) {
            f.blobReadFault = { if (readFault && it == "external") throw IOException("private-read") }
            f.failSourceAbort = true
            val failure = try {
                assertFailsWith<IllegalStateException> { checkTypedMigration(copy) }
            } finally {
                f.failSourceAbort = false
                if (!lease.isClosed) {
                    lease.activateOnCurrentThread()
                    lease.close()
                }
            }
            if (readFault) assertEquals(BlobProblem.READ, assertIs<StrictBlobFailure>(failure).problem)
            else assertContains(failure.message.orEmpty(), "verification abort failed")
            val errors = generateFailureTree(failure).toList()
            assertFalse(failure.stackTraceToString().contains("private-"))
            assertTrue(errors.all { it is StrictBlobFailure || it.javaClass == IllegalStateException::class.java })
            for (detail in listOf("verification abort failed", "pooled session close failed", "source abort failed")) {
                assertTrue(errors.any { it.message.orEmpty().contains(detail) }, detail)
            }
            assertTrue(errors.any { it.message == "Typed migration failure: java.io.IOException" })
        }
        assertEquals(2, f.aborts)
    }

    @Test
    fun `legacy copy and check still select the property callback`() = Fixture().use { f ->
        f.source.executeInTransaction { it.newEntity("Item").setProperty("title", "exact") }
        val legacy = migrateDataFromXodusToOrientDb(f.source, f.provider) { "legacyTitle" }
        f.verificationStore().use { checkDataIsSame(f.source, it, legacy.xEntityIdToOEntityId) { "legacyTitle" } }
        f.read { s -> assertEquals("exact", f.items(s).single().getProperty<String>("legacyTitle")) }
    }

    @Test
    fun `late refusals preserve target and valid twin persists literal output`() = Fixture().use { f ->
        val ids = f.seed()
        f.provider.withSession { s -> s.withTx { s.newVertex("V").setProperty("kept", "baseline") } }
        val baseline = f.snapshot()
        fun refused() {
            assertEquals(0, f.preparations)
            assertTrue(f.opens.isEmpty())
            assertEquals(0, f.vaultOpens)
            f.reopen()
            assertEquals(baseline, f.snapshot())
        }
        f.source.withReadonlyTx { tx ->
            val item = tx.getEntity(ids.first()) as PersistentEntity
            val handle = f.externalHandle(tx as PersistentStoreTransaction, item)
            assertContentEquals(external, assertNotNull(f.vault.getContent(handle, tx.environmentTransaction, 6L))
                .use(InputStream::readAllBytes))
        }
        assertEquals(1, f.vaultOpens)
        f.vaultOpens = 0
        f.source.executeInTransaction { it.getEntity(ids.last()).setProperty("in_next_link", "occupied") }
        assertFailsWith<MigrationDestinationRefusal> { f.copy(skip = true) }
        refused()
        f.source.executeInTransaction {
            val endpoint = it.getEntity(ids.last())
            endpoint.deleteProperty("in_next_link")
            endpoint.setProperty("vacated", "occupied")
        }
        fun orphan(add: Boolean) = f.source.executeInTransaction {
            val tx = it as PersistentStoreTransaction
            val id = ids.last()
            val table = f.source.getBlobsTable(tx, id.typeId).primaryIndex
            val key = PropertyKey.propertyKeyToEntry(PropertyKey(id.localId, 12345))
            if (add) table.put(tx.environmentTransaction, key, LongBinding.longToCompressedEntry(0))
            else table.delete(tx.environmentTransaction, key)
        }
        orphan(true)
        assertEquals(BlobProblem.METADATA, assertFailsWith<StrictBlobFailure> { f.copy(skip = true) }.problem)
        refused()
        orphan(false)
        val result = f.copy(skip = true)
        assertEquals(3L, result.stats.blobs)
        assertEquals(0L, result.skippedBlobs)
        assertEquals(listOf("empty", "external", "inline"), f.opens.sorted())
        assertEquals(mapOf("external" to 6, "inline" to 1, "empty" to 0), f.bytes)
        assertEquals(f.opens.sorted(), f.eof.sorted())
        assertEquals(f.opens.sorted(), f.closed.sorted())
        assertEquals(1, f.vaultOpens)
        f.reopen()
        f.read { s ->
            val (first, last) = f.items(s)
            assertEquals(ids.first().typeId.toString(), s.schema.getClass("Item").getCustom("classId"))
            assertEquals("changed", first.getProperty<String>("caption"))
            assertEquals("exact ", last.getProperty<String>("caption"))
            assertEquals("alsoChanged", first.getProperty<String>("kept"))
            assertEquals("occupied", last.getProperty<String>("vacated"))
            assertTrue(listOf("title", "external", "_external_blob_size", "out_old_link").none(first::hasProperty))
            assertFalse(s.schema.existsClass("old_link"))
            assertTrue(first.hasProperty("out_next_link") && last.hasProperty("in_next_link"))
            assertFalse(last.hasProperty("in_old_link"))
            val edge = first.getEdges(Direction.OUT, "next_link").single()
            assertEquals(listOf(first.identity, last.identity), listOf(edge.from?.identity, edge.to?.identity))
            assertEquals(62L, s.query("select name, value from OSequence where name = 'counter'").use { rows ->
                rows.toList().single().getProperty<Long>("value")
            })
            for ((name, bytes) in mapOf("payload" to external, "inline" to byteArrayOf(7), "empty" to byteArrayOf())) {
                assertContentEquals(bytes, assertNotNull(first.getBlob(name)).toStream())
                assertEquals(bytes.size.toLong(), first.getProperty<Long>("_${name}_blob_size"))
            }
            for ((source, row) in ids.zip(listOf(first, last))) {
                val rid = assertIs<RecordId>(result.stats.xEntityIdToOEntityId.getValue(source).asOId())
                assertEquals(row.identity, rid)
                assertEquals(source.localId, s.loadVertex(rid).getProperty<Long>("localEntityId"))
            }
            observePropertyContent(first, "payload", external)
        }.let { rid -> f.read { s -> observeRidContent(s, rid, external) } }
    }

    @Test
    fun `unopenable source is fatal by default and has a separate opt-in outcome`() {
        for (skip in listOf(false, true)) Fixture().use { f ->
            f.seed()
            f.source.withReadonlyTx { tx ->
                val item = tx.getAll("Item").first() as PersistentEntity
                val handle = f.externalHandle(tx as PersistentStoreTransaction, item)
                assertTrue(f.source.blobVault.getBlobLocation(handle).delete())
            }
            if (skip) {
                val result = f.copy(skip)
                assertEquals(1L, result.skippedBlobs)
                assertEquals(2L, result.stats.blobs)
            } else assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { f.copy() }.problem)
            assertEquals(1, f.opens.count { it == "external" })
            assertFalse("external" in f.closed)
            f.reopen()
            f.read { s -> assertTrue(f.items(s).none { it.hasProperty("payload") || it.hasProperty("_payload_blob_size") }) }
        }
    }

    @Test
    fun `short open stream preserves primary failure and earlier batches`() {
        for (deep in listOf(false, true)) Fixture().use { f ->
            f.seed(4)
            f.short = true
            if (deep) f.shortAbortFault = deepFailure()
            val failure = assertFailsWith<StrictBlobFailure> { f.copy(skip = true, batch = 2) }
            assertEquals(BlobProblem.LENGTH, failure.problem)
            assertEquals(BlobSite(BlobPhase.COPY, BlobSide.SOURCE, failure.site.identity), failure.site)
            assertEquals(2, f.aborts)
            assertTrue(failure.suppressed.any { it is StrictBlobFailure && it.problem == BlobProblem.CLOSE })
            assertNotNull(failure.suppressed.singleOrNull { it.message.orEmpty().contains(TargetAbortFault::class.java.name) })
            val source = failure.suppressed.single { it.message.orEmpty().startsWith("Typed migration source abort failed:") }
            assertNotNull(source.cause)
            assertEquals(!deep, source.suppressed.isNotEmpty())
            assertEquals(deep, failure.suppressed.any { it.message == "Migration diagnostic limit reached" })
            assertFalse(failure.stackTraceToString().contains("private-"))
            f.reopen()
            assertEquals(listOf(0L, 1L), f.read { s -> f.items(s).map { it.getProperty<Long>("localEntityId") } })
        }
    }

    @Test
    fun `release-only failure and unresolved target endpoint do not return a result`() {
        for (fault in listOf("release", "interrupt", "target", "source")) Fixture().use { f ->
            val ids = f.seed()
            f.dead = ids.last().takeIf { fault == "source" }
            var removed = false
            val target = object : YTDBDatabaseProvider by f.provider {
                override fun <R> withSession(block: (DatabaseSessionEmbedded) -> R): R = f.provider.withSession { s ->
                    block(s).also {
                        if (fault != "source" && !removed && !f.failSourceAbort && !f.interruptSourceAbort) s.withTx {
                            if (s.schema.existsClass("next_link")) {
                                if (fault == "release") f.failSourceAbort = true
                                else if (fault == "interrupt") f.interruptSourceAbort = true
                                else {
                                    f.items(s).last().delete()
                                    removed = true
                                }
                            }
                        }
                    }
                }
            }
            if (fault == "source") assertEquals(0L, f.copy().stats.copiedLinks)
            else {
                try {
                    val failure = assertFailsWith<IllegalStateException> { f.copy(target = target) }
                    assertFalse(failure.stackTraceToString().contains("private-"))
                    assertEquals(fault == "target", removed)
                    assertEquals(fault == "interrupt", Thread.currentThread().isInterrupted)
                    if (fault == "release" || fault == "interrupt") assertEquals(1, f.aborts)
                } finally {
                    if (fault == "interrupt") Thread.interrupted()
                }
            }
            f.reopen()
            f.read { s ->
                val items = f.items(s)
                assertEquals(if (removed) 1 else 2, items.size)
                assertEquals(if (fault == "release" || fault == "interrupt") 1 else 0, items.first().getEdges(Direction.OUT, "next_link").count())
            }
        }
    }

    @Test
    fun `saved normalized sequence collision refuses before preparation and retains exact legacy class`() = Fixture().use { f ->
        f.seed()
        f.source.executeInTransaction { it.getSequence("COUNTER").set(17) }
        f.provider.withSession { s -> s.withTx { s.newVertex("V").setProperty("kept", "baseline") } }
        val baseline = f.snapshot()
        val typed = assertFailsWith<MigrationDestinationRefusal> { f.copy() }
        assertTrue(typed.message.orEmpty().startsWith("Sequence destination collision:"))
        assertEquals(0, f.preparations)
        assertEquals(0, f.vaultOpens)
        assertTrue(f.opens.isEmpty())
        f.reopen()
        assertEquals(baseline, f.snapshot())
        val legacy = assertFailsWith<IllegalArgumentException> { migrateDataFromXodusToOrientDb(f.source, f.provider) }
        assertEquals(IllegalArgumentException::class, legacy::class)
        assertEquals("Sequence destination collision: COUNTER and counter -> COUNTER", legacy.message)
        assertEquals(legacy.message, typed.message)
        f.reopen()
        assertEquals(baseline, f.snapshot())
    }

    @Test
    fun `pending caller graph work survives typed refusal`() = Fixture().use { f ->
        f.seed()
        val graph = f.provider.graph as YTDBGraphEmbedded
        val tx = graph.tx()
        tx.open()
        try {
            val s = graph.underlyingDatabaseSession
            s.newVertex("V").setProperty("kept", "pending caller")
            f.provider.withSession { assertNotSame(s, it) }
            val failure = assertFailsWith<IllegalStateException> { f.copy() }
            assertEquals("Typed migration requires an idle target graph transaction", failure.message)
            assertTrue(tx.isOpen)
            assertEquals("pending caller", s.query("select kept from V").use { it.toList().single().getProperty<String>("kept") })
            tx.commit()
        } finally {
            if (tx.isOpen) tx.rollback()
        }
        f.reopen()
        f.read { s ->
            assertFalse(s.schema.existsClass("Item"))
            assertTrue(s.query("select from OSequence").use { !it.hasNext() })
            assertEquals("pending caller", s.query("select kept from V").use { it.toList().single().getProperty<String>("kept") })
        }
    }

    @Test
    fun `owned release diagnostics survive disabled suppression and deep causes without foreign metadata`() {
        val deep = (1..40).fold<Int, Throwable>(IOException("private-leaf")) { cause, _ ->
            IOException("private-layer", cause)
        }
        for (primary in listOf(NoSuppressionFault(), deep)) Fixture().use { f ->
            f.beginFault = primary
            f.sourceAbortFault = BlobSite(BlobPhase.COPY, BlobSide.TARGET, BlobIdentity("private-id", "private-name"))
                .failure(BlobProblem.OPEN)
            val failure = assertFailsWith<IllegalStateException> { f.copy() }
            assertEquals("Typed migration failure: ${primary.javaClass.name}", failure.message)
            val release = failure.suppressed.single { it.message.orEmpty().contains(StrictBlobFailure::class.java.name) }
            assertFalse(release is StrictBlobFailure)
            assertEquals(primary === deep, failure.suppressed.any { it.message == "Migration diagnostic limit reached" })
            assertFalse(failure.stackTraceToString().contains("private-"))
            assertEquals(1, f.aborts)
            assertNull(f.source.currentTransaction)
            assertEquals(0, f.preparations)
        }

        Fixture().use { f ->
            f.seed()
            val failure = assertFailsWith<IllegalStateException> {
                copyTypedMigration(f.source, TypedMigrationCopySettings(mappings)) {
                    throw MigrationDestinationRefusal("private-preparation")
                }
            }
            assertFalse(failure.stackTraceToString().contains("private-"))
        }
    }

    @Test
    fun `both copy modes take wide positions and preserve local and aggregate totals`() {
        val limit = 2_147_483_647L
        for (typed in listOf(false, true)) for (aggregateOnly in listOf(false, true)) Fixture().use { f ->
            val types = listOf("Item", "Other")
            val ids = f.source.computeInTransaction { tx ->
                types.associateWith { type ->
                    val rows = List(3) { index ->
                        tx.newEntity(type).apply {
                            setProperty("title", "$type-$index")
                            setBlob("inline", byteArrayOf(index.toByte()).inputStream())
                        }
                    }
                    rows.last().addLink("old", rows.first())
                    rows.map { it.id }
                }
            }
            val perType = when {
                aggregateOnly -> mapOf("Item" to 1_073_741_824L, "Other" to 1_073_741_824L)
                else -> mapOf("Item" to limit, "Other" to 0L)
            }
            val visits = mutableMapOf<Pair<MigrationCopyPass, String>, MutableList<Pair<Long, EntityId>>>()
            val reported = mutableMapOf<Pair<MigrationCopyPass, String>, MigrationCopyCounts>()
            val probe = object : MigrationCopyProbe {
                override fun startPosition(pass: MigrationCopyPass, type: String) = limit - 1
                override fun startCounts(pass: MigrationCopyPass, type: String) =
                    perType.getValue(type).let { MigrationCopyCounts(it, it) }

                override fun visit(pass: MigrationCopyPass, type: String, position: Long, id: EntityId) {
                    visits.getOrPut(pass to type) { mutableListOf() }.add(position to id)
                }

                override fun counts(pass: MigrationCopyPass, type: String, counts: MigrationCopyCounts) {
                    assertNull(reported.put(pass to type, counts))
                }
            }

            val schema = YTDBModelMetaData(f.provider, YTDBSchemaBuddyImpl(f.provider, autoInitialize = false))
            val settings = if (typed) TypedMigrationCopySettings(mappings) else null
            val result = YTDBPersistentEntityStore(f.provider, "migration", schema).use { target ->
                XodusToOrientDataMigrator(f.source, target, f.provider, schema, entitiesPerTransaction = 2,
                    typed = settings, copyProbe = probe).migrate()
            }
            for (pass in MigrationCopyPass.entries) for (type in types) {
                assertEquals(listOf(2_147_483_646L, 2_147_483_647L, 2_147_483_648L).zip(ids.getValue(type)),
                    visits.getValue(pass to type))
                val expectedSeed = perType.getValue(type)
                val expected = expectedSeed + if (pass == MigrationCopyPass.ENTITIES) 3 else 1
                assertEquals(MigrationCopyCounts(expected, expected), reported.getValue(pass to type))
            }
            val sum = if (aggregateOnly) 2_147_483_648L else 2_147_483_647L
            assertEquals(6L, result.entities)
            assertEquals(listOf(sum + 6, sum + 6, sum + 2, sum + 2),
                listOf(result.properties, result.blobs, result.processedLinks, result.copiedLinks))
            assertEquals(6, result.xEntityIdToOEntityId.size)
            assertEquals(4L, result.copyEntitiesPropertiesAndBlobsTransactions)
            assertEquals(2L, result.copyLinksTransactions)
            f.reopen()
            f.read { s ->
                for (type in types) {
                    val rows = s.query("select @rid as rid from $type order by localEntityId").use { resultSet ->
                        resultSet.toList().map { s.loadVertex(it.getProperty<RID>("rid")) }
                    }
                    assertEquals(listOf(0L, 1L, 2L), rows.map { it.getProperty<Long>("localEntityId") })
                    val caption = if (typed && type == "Item") "caption" else "title"
                    assertEquals(listOf("$type-0", "$type-1", "$type-2"), rows.map { it.getProperty<String>(caption) })
                    for ((index, row) in rows.withIndex()) {
                        assertContentEquals(byteArrayOf(index.toByte()), assertNotNull(row.getBlob("inline")).toStream())
                    }
                    val label = if (typed && type == "Item") "next_link" else "old_link"
                    assertTrue(rows.take(2).all { it.getEdges(Direction.OUT).none() })
                    val edge = rows.last().getEdges(Direction.OUT, label).single()
                    assertEquals(listOf(rows.last().identity, rows.first().identity),
                        listOf(edge.from?.identity, edge.to?.identity))
                }
            }
        }
    }

    @Test
    fun `foreign property failure is not attributed to blob metadata`() = Fixture().use { f ->
        f.seed()
        f.propertyFault = BlobSite(BlobPhase.METADATA, BlobSide.SOURCE, BlobIdentity("private-id", "private-name"))
            .failure(BlobProblem.METADATA)
        val failure = assertFailsWith<IllegalStateException> { f.copy() }
        assertFalse(failure is StrictBlobFailure)
        assertEquals("Typed migration failure: ${StrictBlobFailure::class.java.name}", failure.message)
        assertFalse(failure.stackTraceToString().contains("private-"))
        assertEquals(0, f.preparations)
        assertEquals(0, f.vaultOpens)
        assertTrue(f.opens.isEmpty())
    }

    @Test
    fun `sequence cursor and side transaction retain ordered independent cleanup`() {
        val events = mutableListOf<String>()
        val primary = NoSuppressionFault()
        val cursor = Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, _ ->
            when (method.name) {
                "getNext" -> { events += "next"; throw primary }
                "close" -> { events += "cursor close"; throw IllegalStateException("private-cursor") }
                else -> error("Unexpected cursor operation ${method.name}")
            }
        } as Cursor
        val failure = safeTypedMigrationFailure(assertFails {
            readSavedMigrationSequences(cursor, linkedMapOf(), typed = true)
        })
        assertEquals(listOf("next", "cursor close"), events)
        assertEquals("Typed migration failure: ${primary.javaClass.name}", failure.message)
        assertEquals("Typed migration sequence cursor close failed: java.lang.IllegalStateException", failure.suppressed.single().message)
        assertFalse(failure.stackTraceToString().contains("private-"))

        for (partialBegin in listOf(false, true)) for (rollbackLeavesActive in listOf(false, true)) {
            events.clear()
            var active = false
            val sideFailure = safeTypedMigrationFailure(assertFails {
                withTypedSequenceSide(
                    isIdle = { !active },
                    rollback = {
                        assertTrue(active)
                        events += "rollback"
                        active = rollbackLeavesActive
                        throw IOException("private-rollback")
                    },
                    close = { events += "close"; throw IOException("private-close") },
                    recoverSide = {
                        assertFalse(active)
                        events += "recover side"
                        throw IOException("private-side")
                    },
                    recoverParent = { events += "recover parent"; throw IOException("private-parent") }
                ) {
                    events += "begin"
                    active = true
                    if (!partialBegin) events += "write"
                    throw primary
                }
            })
            val afterRollback = if (rollbackLeavesActive) listOf("close", "recover parent")
                else listOf("recover side", "close")
            assertEquals(listOf("begin") + (if (partialBegin) emptyList() else listOf("write")) +
                listOf("rollback") + afterRollback, events)
            assertEquals("Typed migration failure: ${primary.javaClass.name}", sideFailure.message)
            val releases = listOf("sequence rollback") + if (rollbackLeavesActive)
                listOf("sequence side session close", "sequence cache recovery") else
                listOf("sequence cache recovery", "sequence side session close")
            assertEquals(releases.map { "Typed migration $it failed: java.io.IOException" },
                sideFailure.suppressed.map { it.message })
            assertFalse(sideFailure.stackTraceToString().contains("private-"))
        }
    }

    @Test
    fun `freshness rollback stays distinct and release interruption remains sticky`() {
        var active = false
        val events = mutableListOf<String>()
        val failure = safeTypedMigrationFailure(assertFails {
            withTypedRelease({
                events += "close"
                throw deepFailure()
            }, TypedReleaseKind.POOLED_CLOSE) {
                XodusMigrationTargetFreshness.inspectOwnedFreshness({ active }, {
                    events += "rollback"
                    active = false
                    throw IOException("private-freshness")
                }) {
                    active = true
                    throw NoSuppressionFault()
                }
            }
        })
        assertIs<XodusMigrationFreshnessRefusal>(failure)
        assertEquals(listOf("rollback", "close"), events)
        assertEquals(listOf("Typed migration freshness rollback failed: java.io.IOException",
            "Typed migration pooled session close failed: java.io.IOException", "Migration diagnostic limit reached"),
            failure.suppressed.map { it.message })
        assertFalse(failure.stackTraceToString().contains("private-"))
        assertFalse(active)

        try {
            val interrupted = safeTypedMigrationFailure(assertFails {
                withTypedRelease({ assertTrue(Thread.interrupted()) }, TypedReleaseKind.TARGET_CLOSE) {
                    withTypedRelease({ throw InterruptedException("private-interrupt") },
                        TypedReleaseKind.SEQUENCE_CURSOR_CLOSE) { Unit }
                }
            })
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals("Typed migration sequence cursor close failed: java.lang.InterruptedException", interrupted.message)
            assertFalse(interrupted.stackTraceToString().contains("private-"))
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `deep length detail cannot consume independent cleanup summaries`() {
        val site = BlobSite(BlobPhase.COPY, BlobSide.SOURCE, BlobIdentity("row", "blob"))
        val failure = safeTypedMigrationFailure(assertFails {
            withTypedRelease({ throw deepFailure() }, TypedReleaseKind.SOURCE_ABORT) {
                withTypedRelease({ throw TargetAbortFault() }) {
                    withTypedBlobDiagnostic {
                        throw site.failure(BlobProblem.LENGTH).apply {
                            addSuppressed(site.failure(BlobProblem.CLOSE))
                            initCause(deepFailure())
                        }
                    }
                }
            }
        })
        assertEquals(BlobProblem.LENGTH, assertIs<StrictBlobFailure>(failure).problem)
        assertEquals(BlobProblem.CLOSE, assertIs<StrictBlobFailure>(failure.suppressed.first()).problem)
        assertTrue(failure.suppressed[1].message.orEmpty().startsWith("Typed migration batch abort failed:"))
        assertEquals("Typed migration source abort failed: java.io.IOException", failure.suppressed[2].message)
        assertEquals("Migration diagnostic limit reached", failure.suppressed[3].message)
        assertFalse(failure.stackTraceToString().contains("private-"))
    }

    private fun deepFailure() = (1..40).fold<Int, Throwable>(IOException("private-leaf")) { cause, _ ->
        IOException("private-layer", cause)
    }

    @Test
    fun `indexed false link write rolls back earlier link in the same batch`() {
        for (duplicate in listOf(true, false)) Fixture().use { f ->
            val ids = f.seed(3)
            f.source.executeInTransaction {
                it.getEntity(ids[0]).setLink("old", it.getEntity(ids[1]))
                it.getEntity(ids[1]).setLink("old", it.getEntity(ids[2]))
            }
            var indexed = false
            var earlierLinkSeen = false
            val graph = f.provider.graph as YTDBGraphEmbedded
            val target = object : YTDBDatabaseProvider by f.provider {
                override fun <R> withSession(block: (DatabaseSessionEmbedded) -> R): R = f.provider.withSession { s ->
                    block(s).also {
                        if (!indexed && s.schema.existsClass("next_link")) {
                            indexed = true
                            val address = mutableListOf<RIDEntityId>()
                            s.withTx {
                                val rows = f.items(s)
                                for ((source, row) in ids.zip(rows)) {
                                    address += RIDEntityId(source.typeId, source.localId, RecordId(row.identity), "Item")
                                }
                                if (duplicate) rows[1].addEdge(rows[2], "next_link")
                            }
                            s.schema.getClass("next_link").createIndex("nextEndpoints", SchemaClass.INDEX_TYPE.UNIQUE, "in", "out")
                            if (duplicate) {
                                YTDBPersistentEntityStore(f.provider, "control",
                                    YTDBSchemaBuddyImpl(f.provider, autoInitialize = false)).use { control ->
                                    val tx = control.beginTransaction()
                                    try {
                                        val (first, second, third) = address.map(tx::getEntity)
                                        assertTrue(first.addLink("next", second))
                                        assertFalse(second.addLink("next", third))
                                    } finally {
                                        tx.abort()
                                    }
                                }
                                f.observeSourceLookup = { id ->
                                    if (id == ids.last() && graph.tx().isOpen) {
                                        val writer = graph.underlyingDatabaseSession
                                        val first = writer.loadVertex(address[0].asOId())
                                        earlierLinkSeen = earlierLinkSeen || first.getEdges(Direction.OUT, "next_link").any()
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (duplicate) {
                val failure = assertFailsWith<IllegalStateException> { f.copy(batch = 3, target = target) }
                assertEquals("Target rejected typed link", failure.message)
                assertTrue(earlierLinkSeen)
            } else assertEquals(2L, f.copy(batch = 3, target = target).stats.copiedLinks)
            assertTrue(indexed)
            f.reopen()
            f.read { s ->
                val rows = f.items(s)
                assertEquals(listOf(0L, 1L, 2L), rows.map { it.getProperty<Long>("localEntityId") })
                val outgoing = rows.map { row -> row.getEdges(Direction.OUT, "next_link").map { it.to!!.identity } }
                assertEquals(listOf(if (duplicate) emptyList() else listOf(rows[1].identity),
                    listOf(rows[2].identity), emptyList()), outgoing)
            }
        }
    }

    @Test
    fun `target payload controls consume bytes in writer and independent reader`() = Fixture().use { f ->
        val graph = f.provider.graph as YTDBGraphEmbedded
        val tx = graph.tx()
        tx.open()
        val rid = try {
            val s = graph.underlyingDatabaseSession
            val row = s.newVertex("V")
            row.setProperty("payload", s.newBlob(external))
            val id = observePropertyContent(row, "payload", external)
            observeRidContent(s, id, external)
            tx.commit()
            RecordId(id)
        } finally {
            if (tx.isOpen) tx.rollback()
        }
        f.reopen()
        f.read { s ->
            val row = s.query("select @rid as rid from V").use { s.loadVertex(it.toList().single().getProperty<RID>("rid")) }
            assertEquals(rid, observePropertyContent(row, "payload", external))
        }
        f.read { s -> observeRidContent(s, rid, external) }
    }

    @Test
    fun `non-blob verifier matches reopened literal copy and rejects ordinary mismatches`() = Fixture().use { f ->
        val copy = f.copyVerificationFixture()
        f.reopen()
        val (first, middle, last) = f.read { s ->
            assertEquals(setOf("Item"), s.schema.classes.filter { it.isVertexType && it.name != "V" }
                .map { it.name }.toSet())
            assertEquals(3L, s.countClass("Item", false))
            assertEquals(mapOf<String?, Long?>("counter" to 62L, "sequence_classId" to 0L, "Item_sequence_localEntityId" to 3L),
                s.query("select name, value from OSequence").use { rows ->
                    rows.toList().associate { it.getProperty<String>("name") to it.getProperty<Long>("value") }
                })
            val rows = f.items(s)
            assertEquals(listOf(0L, 1L, 2L), rows.map { it.getProperty<Long>("localEntityId") })
            assertEquals("0", s.schema.getClass("Item").getCustom("classId"))
            assertEquals(listOf("changed", "middle", "exact "), rows.map { it.getProperty<String>("caption") })
            assertEquals("alsoChanged", rows[0].getProperty<String>("kept"))
            assertEquals(42L, rows[0].getProperty<Long>("number"))
            assertEquals(setOf("red", "blue"), rows[0].getProperty<Set<String>>("tags"))
            assertTrue(rows[0].hasProperty("_empty_blob_size") && rows[0].hasProperty("_marker_string_blob_hash"))
            assertTrue(listOf("title", "external", "_external_blob_size", "out_old_link").none(rows[0]::hasProperty))
            assertFalse(s.schema.existsClass("old_link"))
            assertTrue(s.schema.existsClass("gone_link"))
            assertFalse(rows[0].hasProperty("out_gone_link"))
            val rids = rows.map { RecordId(it.identity) }
            val link = rows[0].getEdges(Direction.OUT, "next_link").single()
            assertEquals(rids.first() to rids.last(), link.from!!.identity to link.to!!.identity)
            assertEquals(rids, (0L..2L).map { id ->
                copy.stats.xEntityIdToOEntityId.entries.single { it.key.localId == id }.value.asOId()
            })
            rids
        }
        f.traceSourceControl()
        f.reopen()
        f.traceDirectControl(first)
        f.reopen()
        f.traceGenericControl(first)
        f.reopen()
        f.traceWarmControl(first)
        f.writeTarget { it.loadVertex(first).setProperty("marker", "ignored-by-source-marker") }
        f.reopen()
        f.read { assertEquals("ignored-by-source-marker", it.loadVertex(first).getProperty<String>("marker")) }
        f.traceVerifySuccess(copy)
        assertEquals(1, f.opens.size)

        f.writeTarget { s -> s.loadVertex(first).setProperty("caption", s.newBlob(external)) }
        f.reopen()
        assertContains(f.traceVerifyMismatch(copy), "incompatible stored kind")
        f.writeTarget { it.loadVertex(first).setProperty("caption", "changed ") }
        assertContains(f.traceVerifyMismatch(copy), "Scalar")
        f.writeTarget { it.loadVertex(first).setProperty("caption", "changed") }

        // Near-match input keeps its original value.
        f.writeTarget { it.loadVertex(last).setProperty("caption", "exact") }
        assertContains(f.traceVerifyMismatch(copy), "Scalar")
        f.writeTarget { it.loadVertex(last).setProperty("caption", "exact ") }
        f.writeTarget { s ->
            val row = s.loadVertex(first)
            row.getEdges(Direction.OUT, "next_link").single().delete()
            row.addEdge(s.loadVertex(middle), "next_link")
        }
        f.reopen()
        f.read { s ->
            assertEquals(3L, s.countClass("Item", false))
            assertEquals(1L, s.countClass("next_link", false))
            assertEquals(middle, s.loadVertex(first).getEdges(Direction.OUT, "next_link").single().to!!.identity)
        }
        assertContains(f.traceVerifyLinkMismatch(copy), "Link endpoints differ")
        f.writeTarget { s ->
            val row = s.loadVertex(first)
            row.getEdges(Direction.OUT, "next_link").single().delete()
            row.addEdge(s.loadVertex(last), "next_link")
            val substituted = s.loadVertex(middle)
            substituted.setProperty("localEntityId", 91L)
        }
        f.reopen()
        assertContains(f.traceVerifyMismatch(copy), "Stored identity differs")
        f.writeTarget { s ->
            s.loadVertex(middle).setProperty("localEntityId", 1L)
            val row = s.loadVertex(first)
            row.setProperty("number", 43L)
            row.setProperty("_number_string_blob_hash", 123)
        }
        f.reopen()
        f.read { s ->
            assertEquals(43L, s.loadVertex(first).getProperty<Long>("number"))
            assertTrue(s.loadVertex(first).hasProperty("_number_string_blob_hash"))
        }
        assertContains(f.traceVerifyMarkerMismatch(copy), "Scalar")
        assertEquals(1, f.opens.size)
    }

    @Test
    fun `required outgoing links reject an extra cold identity without filtering it`() = Fixture().use { f ->
        val ids = f.seed(3)
        f.source.executeInTransaction { tx -> tx.getEntity(ids[0]).addLink("old", tx.getEntity(ids[1])) }
        val copy = f.copy()
        f.provider.withSession { it.schema.createEdgeClass("unrelated_link") }
        f.writeTarget { s ->
            val first = f.items(s).first()
            val extra = s.newVertex("V")
            extra.setProperty("traceEndpoint", "extra")
            first.addEdge(extra, "unrelated_link")
            extra.addEdge(first, "next_link")
        }
        f.reopen()
        val (first, middle, last) = f.read { s -> f.items(s).map { RecordId(it.identity) } }
        val extra = f.read { s ->
            val row = s.loadVertex(first)
            val unrelated = row.getEdges(Direction.OUT, "unrelated_link").single().to!!.identity
            assertEquals(unrelated, row.getEdges(Direction.IN, "next_link").single().from!!.identity)
            assertEquals(setOf(middle, last),
                row.getEdges(Direction.OUT, "next_link").map { it.to!!.identity }.toSet())
            RecordId(unrelated)
        }
        f.reopen()
        f.traceVerifySuccess(copy)

        f.writeTarget { s -> s.loadVertex(first).addEdge(s.loadVertex(extra), "next_link") }
        f.reopen()
        f.read { s ->
            val row = s.loadVertex(first)
            val outgoing = row.getEdges(Direction.OUT, "next_link").map { it.to!!.identity }
            assertEquals(3, outgoing.size)
            assertEquals(setOf(middle, last, extra), outgoing.toSet())
        }
        f.reopen()
        // Native traversal is a positive control for an external observer of this same extra RID.
        f.traceNativeOutgoingControl(first, setOf(middle, last, extra))
        f.reopen()
        assertContains(f.traceVerifyLinkMismatch(copy), "unexpected identity")

        f.writeTarget { s ->
            s.loadVertex(first).getEdges(Direction.OUT, "next_link")
                .filter { it.to!!.identity != middle }.forEach { it.delete() }
        }
        f.reopen()
        f.read { s ->
            assertEquals(middle, s.loadVertex(first).getEdges(Direction.OUT, "next_link").single().to!!.identity)
        }
        f.reopen()
        assertContains(f.traceVerifyLinkMismatch(copy), "missing identity")
        f.writeTarget { s ->
            s.loadVertex(first).addEdge(s.loadVertex(last), "next_link")
            s.loadVertex(last).setProperty("localEntityId", 92L)
        }
        f.reopen()
        assertContains(f.traceVerifyLinkMismatch(copy), "Link endpoint identity differs")
    }

    @Test
    fun `required outgoing links reject the wrong class and non-vertex at expected identities`() =
        Fixture().use { f ->
            val (ownerId, endpointId) = f.seed()
            val copy = f.copy()
            val owner = copy.stats.xEntityIdToOEntityId.getValue(ownerId).asOId()
            f.provider.withSession { it.createClass("NotVertex") }
            f.writeTarget { s ->
                s.newVertex("V").apply {
                    setProperty("localEntityId", endpointId.localId)
                    setProperty("verifierEndpoint", "wrong-class")
                }
                s.newEntity("NotVertex").apply {
                    setProperty("localEntityId", endpointId.localId)
                    setProperty("verifierEndpoint", "wrong-kind")
                }
            }
            f.reopen()
            fun candidateRid(s: DatabaseSessionEmbedded, type: String, marker: String) =
                s.query("select @rid as rid from $type where verifierEndpoint = :marker",
                    mapOf("marker" to marker)).use { rows ->
                    RecordId(rows.toList().single().getProperty<RID>("rid"))
                }

            for ((type, marker) in listOf("V" to "wrong-class", "NotVertex" to "wrong-kind")) {
                val rid = f.read { candidateRid(it, type, marker) }
                fun outgoingBag(s: DatabaseSessionEmbedded) = assertNotNull(
                    (s.loadVertex(owner) as EntityImpl).getPropertyInternal<LinkBag>("out_next_link", false)
                )
                f.writeTarget { s ->
                    // Change the secondary in the tracked test bag, without changing the edge record.
                    val bag = outgoingBag(s)
                    val primary = bag.single().primaryRid()
                    assertTrue(bag.remove(primary))
                    assertTrue(bag.add(primary, rid))
                }
                f.reopen()
                f.read { s ->
                    assertEquals(rid, outgoingBag(s).single().secondaryRid())
                    val row = assertIs<EntityImpl>(s.load<DBRecord>(rid))
                    assertEquals(type, row.schemaClass?.name)
                    assertEquals(endpointId.localId, row.getProperty<Long>("localEntityId"))
                    assertEquals(type == "V", row is Vertex)
                }
                // Give the checker an expected identity at that RID so it must check the loaded record.
                val expected = copy.stats.xEntityIdToOEntityId +
                    (endpointId to RIDEntityId(endpointId.typeId, endpointId.localId, rid, type))
                f.reopen()
                val candidate = copy.copy(stats = copy.stats.copy(xEntityIdToOEntityId = expected))
                assertContains(f.traceVerifyLinkMismatch(candidate), "Link endpoint vertex or class differs")
            }
        }

    @Test
    fun `non-blob verifier preserves literal types and UTF-8 fallback`() = Fixture().use { f ->
        val (restrictedId, id) = f.source.computeInTransaction { tx ->
            val restricted = tx.newEntity("ORestricted")
            val classId = restricted.id.typeId
            restricted.delete()
            classId to tx.newEntity("Invoice_link_archive").apply {
                setProperty("scalar", "a\uD800b")
                setProperty("tags", ComparableSet<String>().apply {
                    addItem("c\uD800d")
                    addItem("keep")
                })
            }.id
        }
        f.source.withReadonlyTx { tx ->
            val row = tx.getEntity(id)
            assertEquals("a\uD800b", row.getProperty("scalar"))
            assertEquals(setOf("c\uD800d", "keep"), (row.getProperty("tags") as ComparableSet<*>).toSet())
            assertTrue("ORestricted" in (tx as PersistentStoreTransaction).entityTypes)
            assertEquals(restrictedId, f.source.getEntityTypeId(tx, "ORestricted", false))
            assertEquals(0L, tx.getAll("ORestricted").size())
        }
        val copy = f.copy()
        f.reopen()
        val rid = f.read { s ->
            val retained = assertNotNull(s.schema.getClass("ORestricted"))
            assertEquals("ORestricted", retained.name)
            assertTrue(retained.isVertexType)
            assertEquals(restrictedId.toString(), retained.getCustom("classId"))
            assertEquals(0L, s.countClass("ORestricted", false))
            assertEquals(1L, s.countClass("Invoice_link_archive", false))
            val row = s.browseClass("Invoice_link_archive", false).asSequence().single() as EntityImpl
            assertEquals("a?b", row.getProperty<String>("scalar"))
            assertEquals(setOf("c?d", "keep"), row.getProperty<Set<String>>("tags"))
            RecordId(row.identity)
        }
        verifyTypedNonBlobMigration(f.source, f.provider, copy)
        f.writeTarget { it.loadVertex(rid).newEmbeddedSet("tags", setOf("c?x", "keep")) }
        f.reopen()
        f.read { assertEquals(setOf("c?x", "keep"), it.loadVertex(rid).getProperty<Set<String>>("tags")) }
        assertContains(f.traceVerifyMismatch(copy), "Scalar")
        f.writeTarget { it.loadVertex(rid).newEmbeddedSet("tags", setOf("c?d", "keep")) }
        f.reopen()
        verifyTypedNonBlobMigration(f.source, f.provider, copy)
        f.writeTarget { it.schema.getClass("ORestricted").setCustom("classId", (restrictedId + 100).toString()) }
        f.reopen()
        assertContains(f.traceVerifyMismatch(copy), "Stored class ID differs")
    }

    @Test
    fun `non-blob verifier preserves borrowed work and projects owned failures after committed copy`() = Fixture().use { f ->
        val copy = f.copyVerificationFixture()
        val store = f.verificationStore()
        store.use {
            val caller = store.beginTransaction() as YTDBStoreTransactionImpl
            val session = caller.activeYtdbSession()
            session.newVertex("V").setProperty("pending", "retained")
            val first = f.items(session).first()
            first.setProperty("caption", "private-pending-mismatch")
            assertContains(assertFailsWith<IllegalStateException> {
                verifyTypedNonBlobMigration(f.source, caller, copy)
            }.message.orEmpty(), "Scalar")
            first.setProperty("caption", "changed")
            verifyTypedNonBlobMigration(f.source, caller, copy)
            assertSame(caller, store.currentTransaction)
            assertTrue(caller.commit())
        }
        f.reopen()
        f.read { s -> assertEquals("retained", s.query("select pending from V where pending is not null").use {
            it.toList().single().getProperty<String>("pending")
        }) }

        var abortAttempts = 0
        var closeAttempts = 0
        fun checkSafeFailure(prefix: String) {
            f.failSourceAbort = true
            lateinit var leased: DatabaseSessionEmbedded
            val target = f.observeLease { session ->
                leased = session
                session.registerListener(object : SessionListener {
                    override fun onAfterTxRollback(transaction: NativeTransaction) {
                        abortAttempts++
                        throw AssertionError("private-abort", IllegalArgumentException("private-abort-cause"))
                    }

                    override fun onClose(session: DatabaseSessionEmbedded) {
                        session.unregisterListener(this)
                        closeAttempts++
                        throw AssertionError("private-close")
                    }
                })
            }
            val failure = try {
                assertFailsWith<IllegalStateException> { verifyTypedNonBlobMigration(f.source, target, copy) }
            } finally {
                // A failure from onClose occurs before CLOSED. Recover the test lease after the one-shot fault.
                if (!leased.isClosed) {
                    leased.activateOnCurrentThread()
                    leased.close()
                }
            }
            assertTrue(failure.message.orEmpty().startsWith(prefix), failure.message)
            val tree = generateFailureTree(failure).toList()
            assertTrue(tree.none { it.toString().contains("private-") })
            assertTrue(tree.all { it.javaClass == IllegalStateException::class.java })
            assertTrue(tree.any { it.message.orEmpty().contains("source abort failed") })
            assertTrue(tree.any { it.message.orEmpty().endsWith("IllegalArgumentException") })
            assertTrue(tree.any { it.message.orEmpty().endsWith("IllegalStateException") })
            assertTrue(tree.any { it.message.orEmpty().contains("verification abort failed") })
            assertTrue(tree.any { it.message.orEmpty().contains("pooled session close failed") })
        }
        checkSafeFailure("Typed migration verification abort failed")
        f.writeTarget { s -> f.items(s).first().setProperty("caption", "private-mismatch") }
        f.reopen()
        checkSafeFailure("Scalar")
        assertEquals(2, abortAttempts)
        assertEquals(2, closeAttempts)
        assertEquals(2, f.aborts)
        f.reopen()
        f.read { assertEquals(3L, it.countClass("Item", false)) }
    }

    @Test
    fun `owned verification isolates native caller work and release reentry`() = Fixture().use { f ->
        val copy = f.copyVerificationFixture()
        f.reopen()
        var graphRollbacks = 0
        var reentry: DatabaseSessionEmbedded? = null
        val graph = f.provider.graph as YTDBGraphEmbedded
        graph.tx().addTransactionListener { if (it == ROLLBACK) graphRollbacks++ }
        graph.underlyingDatabaseSession.use { caller ->
            val pending = caller.begin()
            caller.newVertex("V").setProperty("caller", "retained")
            assertFalse(graph.tx().isOpen)
            verifyTypedNonBlobMigration(f.source, f.provider, copy)
            assertSame(pending, caller.activeTransaction)
            val target = f.observeLease { session ->
                assertNotSame(caller, session)
                session.registerListener(object : SessionListener {
                    override fun onAfterTxRollback(transaction: NativeTransaction) {
                        session.unregisterListener(this)
                        reentry = graph.acquireSession().also {
                            it.begin()
                            it.newVertex("V").setProperty("reentry", "retained")
                        }
                    }
                })
            }
            target.graph.tx().addTransactionListener { if (it == ROLLBACK) graphRollbacks++ }
            try {
                verifyTypedNonBlobMigration(f.source, target, copy)
                assertEquals(0, graphRollbacks)
                assertTrue(caller.isActiveOnCurrentThread)
                assertSame(pending, caller.activeTransaction)
                assertSame(caller, graph.underlyingDatabaseSession)
                caller.commit()
                val separate = assertNotNull(reentry)
                assertTrue(separate.isActiveOnCurrentThread && separate.isTxActive)
                separate.commit()
            } finally {
                reentry?.close()
            }
        }
        f.reopen()
        f.read { s ->
            for (field in listOf("caller", "reentry")) {
                assertEquals("retained", s.query("select $field from V where $field is not null").use {
                    it.toList().single().getProperty<String>(field)
                })
            }
        }
    }

    @Test
    fun `partial native begin releases the only checkout to another thread`() = Fixture().use { f ->
        val copy = f.copyVerificationFixture()
        // A dedicated pool honors the explicit limit instead of using the cached pool's maximum.
        val config = YouTrackDBConfig.builder()
            .addGlobalConfigurationParameter(GlobalConfiguration.DB_POOL_MAX, 1)
            .addGlobalConfigurationParameter(GlobalConfiguration.DB_POOL_ACQUIRE_TIMEOUT, 1000)
            .build() as YouTrackDBConfigImpl
        SessionPoolImpl(f.manager as YouTrackDBImpl, "target", "admin", "password", config).use { pool ->
            assertPartialBeginRelease(f, copy, pool)
        }
    }

    private fun assertPartialBeginRelease(f: Fixture, copy: TypedMigrationCopyResult, pool: SessionPool) {
        var installed = false
        var aborted = false
        lateinit var leased: DatabaseSessionEmbedded
        val target = f.observeLease(pool) { session ->
            leased = session
            // This metric runs after native begin installs the transaction and marks it active.
            val field = DatabaseSessionEmbedded::class.java.getDeclaredField("transactionMeters")
                .apply { isAccessible = true }
            val original = session.transactionMeters()
            val rate = Proxy.newProxyInstance(TimeRate::class.java.classLoader, arrayOf(TimeRate::class.java)) { _, method, _ ->
                assertEquals("record", method.name)
                field.set(session, original)
                installed = session.activeTransactionOrNull != null
                throw AssertionError("private-begin")
            } as TimeRate
            field.set(session, DatabaseSessionEmbedded.TransactionMeters(
                rate, original.writeTransactions(), original.writeRollbackTransactions()))
            session.registerListener(object : SessionListener {
                override fun onBeforeTxRollback(transaction: NativeTransaction) {
                    session.unregisterListener(this)
                    aborted = true
                }
            })
        }
        val failure = assertFailsWith<IllegalStateException> { verifyTypedNonBlobMigration(f.source, target, copy) }
        assertEquals("Typed migration failure: java.lang.AssertionError", failure.message)
        assertTrue(installed && aborted)
        assertTrue(leased.isClosed)
        val retry = FutureTask {
            pool.acquire().use { session ->
                session.beginReadOnly()
                try {
                    session.countClass("Item", false)
                } finally {
                    session.rollback()
                }
            }
        }
        Thread(retry, "verification-pool-check").apply { isDaemon = true }.start()
        assertEquals(3L, retry.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun `non-blob verifier honors supported native property visibility`() = Fixture().use { f ->
        val copy = f.copyVerificationFixture()
        f.writeTarget { s ->
            s.command("CREATE USER verifier IDENTIFIED BY :password ROLE reader",
                mapOf("password" to "verifier-password"))
        }
        fun reader(): YTDBDatabaseProvider {
            val pool = (f.manager as YouTrackDBImpl).cachedPool(
                "target", "verifier", "verifier-password", f.params.youTrackDBConfig
            )
            return object : YTDBDatabaseProvider by f.provider {
                override val graph = pool.asGraph()
            }
        }
        verifyTypedNonBlobMigration(f.source, reader(), copy)
        f.writeTarget { s ->
            val security = s.sharedContext.security
            val role = security.getRole(s, "reader")
            val policy = security.createSecurityPolicy(s, "denyCaption")
            policy.setReadRule("false")
            policy.setActive(true)
            security.saveSecurityPolicy(s, policy)
            security.setSecurityPolicy(s, role, "database.class.Item.caption", policy)
        }
        f.reopen()
        val restricted = reader()
        (restricted.graph as YTDBGraphEmbedded).acquireSession().use { s ->
            s.beginReadOnly()
            try {
                val row = f.items(s).first()
                assertFalse((row as EntityImpl).checkPropertyAccess("caption"))
            } finally {
                s.rollback()
            }
        }
        val failure = assertFailsWith<IllegalStateException> {
            verifyTypedNonBlobMigration(f.source, restricted, copy)
        }
        assertContains(failure.message.orEmpty(), "is not readable")

        f.writeTarget { s ->
            val security = s.sharedContext.security
            val role = security.getRole(s, "reader")
            val policy = security.createSecurityPolicy(s, "denyEndpointIdentity")
            policy.setReadRule("localEntityId <> 2")
            policy.setActive(true)
            security.saveSecurityPolicy(s, policy)
            security.removeSecurityPolicy(s, role, "database.class.Item.caption")
            security.setSecurityPolicy(s, role, "database.class.Item.localEntityId", policy)
        }
        f.reopen()
        val identityFailure = assertFailsWith<IllegalStateException> {
            verifyTypedNonBlobMigration(f.source, reader(), copy)
        }
        assertContains(identityFailure.message.orEmpty(), "Link endpoint identity")
        assertContains(identityFailure.message.orEmpty(), "is not readable")
    }

    @Test
    fun `typed selections verify reopened literal blobs including empty payload`() = Fixture().use { f ->
        f.seed()
        val copy = f.copy()
        f.reopen()
        val blobRid = f.read { s ->
            val (first, second) = f.items(s)
            assertEquals(listOf(0L, 1L), listOf(first, second).map { it.getProperty<Long>("localEntityId") })
            assertFalse(first.hasProperty("external"))
            assertFalse(first.hasProperty("_external_blob_size"))
            assertFalse(second.hasProperty("payload"))
            observePropertyContent(first, "inline", byteArrayOf(7))
            observePropertyContent(first, "empty", byteArrayOf())
            observePropertyContent(first, "payload", external)
        }
        f.resetBlobAccess()
        f.source.withReadonlyTx { tx ->
            val row = assertNotNull(tx.getAll("Item").first)
            assertNotNull(row.getBlob("external")).use { stream ->
                assertEquals(external.first().toInt(), stream.read())
                assertEquals(1, f.bytes["external"])
                assertContentEquals(external.copyOfRange(1, external.size), stream.readNBytes(external.size - 1))
                assertEquals(external.size, f.bytes["external"])
                assertEquals(-1, stream.read())
                assertEquals(-1, stream.read(ByteArray(1)))
                assertEquals(external.size, f.bytes["external"])
            }
        }
        assertEquals(listOf("external"), f.opens)
        assertEquals(listOf("external"), f.closed)
        val rowRid = f.read { f.items(it).first().identity }
        f.traceDirectControl(rowRid)
        f.traceGenericControl(rowRid)
        f.traceWarmControl(rowRid)
        f.read { observeRidContent(it, blobRid, external) }

        f.resetBlobAccess()
        f.beginFault = AssertionError("Disabled checks began a source transaction")
        val noLease = f.observeLease { error("Disabled checks leased a target session") }
        val disabled = f.traceTypedSelection(copy, false, false, noLease)
        assertEquals(TypedMigrationResult(copy, false, null), disabled)
        assertSame(copy, disabled.copy)
        f.beginFault = null
        assertEquals(TypedMigrationResult(copy, true, null), f.traceTypedSelection(copy, true, false))
        assertTrue(f.opens.isEmpty())
        assertEquals(0, f.vaultOpens)

        f.propertyFault = AssertionError("Blob-only check read a scalar")
        assertEquals(TypedMigrationResult(copy, false, TypedBlobVerificationResult(3, 0)),
            f.traceTypedSelection(copy, false, true))
        assertEquals(listOf("empty", "external", "inline"), f.opens.sorted())
        assertEquals(f.opens.sorted(), f.closed.sorted())
        assertEquals(f.opens.sorted(), f.eof.sorted())
        assertEquals(mapOf("empty" to 0, "external" to 6, "inline" to 1), f.bytes)
        f.propertyFault = null
        assertEquals(TypedMigrationResult(copy, true, TypedBlobVerificationResult(3, 0)),
            f.traceTypedSelection(copy, true, true))
    }

    @Test
    fun `enabled blob check with no recorded entries has zero counts`() = Fixture().use { f ->
        f.source.executeInTransaction { it.newEntity("Item") }
        val copy = f.copy()
        f.reopen()
        assertEquals(TypedBlobVerificationResult(0, 0), f.traceTypedSelection(copy, false, true).blobs)
        assertTrue(f.opens.isEmpty())
    }

    @Test
    fun `source skip does not look up its unavailable row and copy skip stays visible`() = Fixture().use { f ->
        f.seed(4)
        f.blobOpenFault = { name -> if (name == "external") throw IOException("private-open") }
        val copy = f.copy(skip = true)
        assertEquals(1L, copy.skippedBlobs)
        f.reopen()
        f.writeTarget { s -> s.delete(f.items(s).last()) }
        f.resetBlobAccess()
        val result = f.traceTypedSelection(copy, false, true)
        assertEquals(TypedMigrationResult(copy, false, TypedBlobVerificationResult(2, 1)), result)
        assertSame(copy, result.copy)
        assertEquals(TypedMigrationResult(copy, false, null), f.traceTypedSelection(copy, false, false))
        assertEquals(1, f.opens.count { it == "external" })
        assertFalse("external" in f.closed)
        assertFalse("external" in f.bytes)

        // A successful source open makes the unavailable row a required lookup.
        f.blobOpenFault = {}
        f.resetBlobAccess()
        assertBlobFailure(BlobSide.TARGET, BlobProblem.OPEN) { f.traceTypedSelection(copy, false, true) }
        f.assertExternalOpenedAndClosedUnread()

        // Visit the source skip on the first row, then fail on a different blob on the last row.
        f.blobOpenFault = { name -> if (name == "inline") throw IOException("private-earlier-skip") }
        f.resetBlobAccess()
        assertBlobFailure(BlobSide.TARGET, BlobProblem.OPEN) { f.traceTypedSelection(copy, false, true) }
        assertTrue(f.opens.indexOf("inline") in 0 until f.opens.indexOf("external"))
        assertFalse("inline" in f.bytes)
        f.assertExternalOpenedAndClosedUnread()
    }

    @Test
    fun `confirmed target absence differs from wrong name kind and explicit byte changes`() {
        for (optIn in listOf(false, true)) Fixture().use { f ->
            f.seed()
            val copy = f.copy(skip = optIn)
            f.writeTarget { s ->
                val row = f.items(s).first()
                row.removeProperty<Any>("payload")
                row.setProperty("external", s.newBlob(external))
            }
            f.reopen()
            f.read { s ->
                val row = f.items(s).first()
                assertFalse(row.hasProperty("payload"))
                observePropertyContent(row, "external", external)
            }
            f.resetBlobAccess()
            val missing = assertBlobFailure(BlobSide.TARGET, BlobProblem.ABSENT) {
                f.traceTypedSelection(copy, false, true)
            }
            assertEquals("payload", missing.site.identity.name)
            f.assertExternalOpenedAndClosedUnread()

            if (!optIn) {
                f.blobOpenFault = { name -> if (name == "external") throw IOException("private-strict-open") }
                assertBlobFailure(BlobSide.SOURCE, BlobProblem.OPEN) { f.traceTypedSelection(copy, false, true) }
                f.blobOpenFault = {}
            }
            fun assertWrongTargetKind() {
                f.resetBlobAccess()
                val failure = assertBlobFailure(BlobSide.TARGET, BlobProblem.OPEN) { f.traceTypedSelection(copy, false, true) }
                assertEquals("payload", failure.site.identity.name)
                f.assertExternalOpenedAndClosedUnread()
            }
            f.writeTarget { s -> f.items(s).first().setProperty("payload", "private-kind") }
            assertWrongTargetKind()
            f.writeTarget { s ->
                val (first, second) = f.items(s)
                first.setProperty("payload", second)
            }
            assertWrongTargetKind()
            f.writeTarget { s -> f.items(s).first().setProperty("payload", s.newBlob(external.reversedArray())) }
            assertBlobFailure(BlobSide.TARGET, BlobProblem.MISMATCH) { f.traceTypedSelection(copy, false, true) }
        }
    }

    @Test
    fun `blob opt-in does not skip fatal acquisition metadata read or close faults`() = Fixture().use { f ->
        val id = f.seed().first()
        val copy = f.copy(skip = true)
        for (fault in listOf(AssertionError("private-fatal"), InterruptedException("private-cancel"))) {
            f.blobOpenFault = { name -> if (name == "external") throw fault }
            try {
                assertBlobFailure(BlobSide.SOURCE, BlobProblem.OPEN) { f.traceTypedSelection(copy, false, true) }
                assertEquals(fault is InterruptedException, Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
        f.blobOpenFault = {}
        f.blobReadFault = { name -> if (name == "external") throw IOException("private-read") }
        f.blobCloseFault = { name -> if (name == "external") throw IOException("private-close") }
        val read = assertBlobFailure(BlobSide.SOURCE, BlobProblem.READ) { f.traceTypedSelection(copy, false, true) }
        assertEquals(BlobProblem.CLOSE, assertIs<StrictBlobFailure>(read.suppressed.single()).problem)
        f.blobReadFault = {}
        f.writeTarget { s -> f.items(s).first().removeProperty<Any>("payload") }
        f.resetBlobAccess()
        val missing = assertBlobFailure(BlobSide.TARGET, BlobProblem.ABSENT) { f.traceTypedSelection(copy, false, true) }
        val close = assertIs<StrictBlobFailure>(missing.suppressed.single())
        assertEquals(BlobSite(BlobPhase.VERIFY, BlobSide.SOURCE, BlobIdentity(id.toString(), "external")), close.site)
        assertEquals(BlobProblem.CLOSE, close.problem)
        assertNull(close.cause)
        f.assertExternalOpenedAndClosedUnread()
        f.blobCloseFault = {}
        f.source.executeInTransaction {
            val tx = it as PersistentStoreTransaction
            val key = PropertyKey.propertyKeyToEntry(PropertyKey(id.localId, 12345))
            f.source.getBlobsTable(tx, id.typeId).primaryIndex
                .put(tx.environmentTransaction, key, LongBinding.longToCompressedEntry(0))
        }
        f.resetBlobAccess()
        assertBlobFailure(BlobSide.SOURCE, BlobProblem.METADATA) { f.traceTypedSelection(copy, false, true) }
        assertTrue(f.opens.isEmpty())
    }

    @Test
    fun `graph reader reports absent mapped blob under either source setting`() = Fixture().use { f ->
        val id = f.seed().first()
        val strict = f.copy()
        val optIn = strict.copy(settings = strict.settings.copy(allowSourceBlobOpenFailure = true))
        f.createBlobReader()
        var delegatedReads = 0
        fun verify(copy: TypedMigrationCopyResult): TypedBlobVerificationResult? =
            f.traceTypedSelection(copy, false, true, f.blobGraphReader { delegatedReads++ }).blobs

        assertEquals(TypedBlobVerificationResult(3, 0), verify(strict))
        f.writeTarget { s ->
            val row = f.items(s).first()
            assertEquals(row.identity, strict.stats.xEntityIdToOEntityId.getValue(id).asOId())
            row.removeProperty<Any>("payload")
            val security = s.sharedContext.security
            security.removeSecurityPolicy(s, security.getRole(s, "reader"), "database.class.*.*")
        }
        f.reopen()
        (f.blobGraphReader { delegatedReads++ }.graph as YTDBGraphEmbedded).acquireSession().use { s ->
            s.beginReadOnly()
            try {
                val row = f.items(s).first() as EntityImpl
                assertEquals(0L, row.getProperty<Long>("localEntityId"))
                assertTrue(row.checkPropertyAccess("payload"))
                assertFalse(row.hasProperty("payload"))
            } finally {
                s.rollback()
            }
        }
        for (copy in listOf(strict, optIn)) {
            f.resetBlobAccess()
            val failure = assertBlobFailure(BlobSide.TARGET, BlobProblem.ABSENT) { verify(copy) }
            assertEquals(BlobIdentity(id.toString(), "payload"), failure.site.identity)
            f.assertExternalOpenedAndClosedUnread()
        }
        assertEquals(0, delegatedReads)
    }

    @Test
    fun `native hidden property is not target absence under either source setting`() = Fixture().use { f ->
        val id = f.seed().first()
        val strict = f.copy()
        f.createBlobReader()
        f.setBlobReadPolicy("hidePresentPayload", "localEntityId <> 0")
        f.reopen()
        val rid = f.read { s ->
            val row = f.items(s).first()
            assertEquals(0L, row.getProperty<Long>("localEntityId"))
            observePropertyContent(row, "payload", external)
            row.identity
        }
        assertEquals(rid, strict.stats.xEntityIdToOEntityId.getValue(id).asOId())
        var delegatedReads = 0
        val restricted = f.blobGraphReader { delegatedReads++ }
        (restricted.graph as YTDBGraphEmbedded).acquireSession().use { s ->
            s.beginReadOnly()
            try {
                val vertex = s.loadVertex(rid)
                observePropertyContent(vertex, "inline", byteArrayOf(7))
                val row = vertex as EntityImpl
                assertFalse(row.checkPropertyAccess("payload"))
                assertFalse(row.hasProperty("payload"))
                assertNull(row.getBlob("payload"))
            } finally {
                s.rollback()
            }
        }
        for (allow in listOf(false, true)) {
            val copy = strict.copy(settings = strict.settings.copy(allowSourceBlobOpenFailure = allow))
            f.resetBlobAccess()
            val failure = assertBlobFailure(BlobSide.TARGET, BlobProblem.OPEN) {
                f.traceTypedSelection(copy, false, true, restricted)
            }
            assertEquals(BlobIdentity(id.toString(), "payload"), failure.site.identity)
            f.assertExternalOpenedAndClosedUnread()
        }
        assertEquals(0, delegatedReads)
    }

    @Test
    fun `source skip leaves a readable sibling on the same row comparable`() = Fixture().use { f ->
        val id = f.seed().first()
        val copy = f.copy(skip = true)
        assertEquals(0L, copy.skippedBlobs)
        f.reopen()
        f.read { s ->
            val row = f.items(s).first()
            assertEquals(row.identity, copy.stats.xEntityIdToOEntityId.getValue(id).asOId())
            assertFalse(row.hasProperty("external"))
            observePropertyContent(row, "payload", external)
            observePropertyContent(row, "inline", byteArrayOf(7))
        }

        f.blobOpenFault = { name -> if (name == "external") throw IOException("private-open") }
        f.resetBlobAccess()
        assertEquals(TypedBlobVerificationResult(2, 1), f.traceTypedSelection(copy, false, true).blobs)
        assertEquals(listOf("empty", "external", "inline"), f.opens.sorted())
        assertEquals(listOf("empty", "inline"), f.closed.sorted())
        assertEquals(f.closed.sorted(), f.eof.sorted())
        assertEquals(mapOf("empty" to 0, "inline" to 1), f.bytes)

        f.blobOpenFault = {}
        f.resetBlobAccess()
        assertEquals(TypedBlobVerificationResult(3, 0), f.traceTypedSelection(copy, false, true).blobs)
        assertEquals(listOf("empty", "external", "inline"), f.opens.sorted())
        assertEquals(f.opens.sorted(), f.closed.sorted())
        assertEquals(f.opens.sorted(), f.eof.sorted())
        assertEquals(mapOf("empty" to 0, "external" to external.size, "inline" to 1), f.bytes)
    }

    @Test
    fun `recovered source still requires the mapped blob on its intact copied row`() = Fixture().use { f ->
        val id = f.seed().first()
        f.blobOpenFault = { name -> if (name == "external") throw IOException("private-copy-open") }
        val copy = f.copy(skip = true)
        assertEquals(1L, copy.skippedBlobs)
        assertEquals(1, f.opens.count { it == "external" })
        assertFalse("external" in f.closed)
        f.reopen()
        f.read { s ->
            val row = f.items(s).first()
            assertEquals(0L, row.getProperty<Long>("localEntityId"))
            assertEquals(row.identity, copy.stats.xEntityIdToOEntityId.getValue(id).asOId())
            assertFalse(row.hasProperty("payload"))
            observePropertyContent(row, "inline", byteArrayOf(7))
        }

        f.blobOpenFault = {}
        f.resetBlobAccess()
        val failure = assertBlobFailure(BlobSide.TARGET, BlobProblem.ABSENT) {
            f.traceTypedSelection(copy, false, true)
        }
        assertEquals(BlobIdentity(id.toString(), "payload"), failure.site.identity)
        f.assertExternalOpenedAndClosedUnread()
    }

    @Test
    fun `combined verification sees borrowed pending edits and caller can commit after both exits`(): Unit = Fixture().use { f ->
        f.seed()
        val copy = f.copy()
        val both = TypedVerificationSelection(true, true)
        f.verificationStore().use { store ->
            val caller = store.beginTransaction() as YTDBStoreTransactionImpl
            val session = caller.activeYtdbSession()
            session.newVertex("V").setProperty("pending", "kept")
            val first = f.items(session).first()
            first.setProperty("payload", session.newBlob(external.reversedArray()))
            assertBlobFailure(BlobSide.TARGET, BlobProblem.MISMATCH) {
                verifyTypedMigration(f.source, caller, copy, both)
            }
            first.setProperty("payload", session.newBlob(external))
            assertEquals(TypedMigrationResult(copy, true, TypedBlobVerificationResult(3, 0)),
                verifyTypedMigration(f.source, caller, copy, both))
            assertSame(caller, store.currentTransaction)
            assertTrue(caller.commit())
        }
        f.reopen()
        f.read { s ->
            assertEquals("kept", s.query("select pending from V where pending is not null").use {
                it.toList().single().getProperty<String>("pending")
            })
            observePropertyContent(f.items(s).first(), "payload", external)
        }
    }

    @Test
    fun `combined verification preserves primary and withholds result on owned cleanup faults`(): Unit = Fixture().use { f ->
        f.seed()
        val copy = f.copy()
        f.reopen()
        for (mismatch in listOf(false, true)) {
            if (mismatch) f.writeTarget { s ->
                f.items(s).first().setProperty("payload", s.newBlob(external.reversedArray()))
            }
            lateinit var lease: DatabaseSessionEmbedded
            val provider = f.observeLease { s ->
                lease = s
                s.registerListener(object : SessionListener {
                    override fun onAfterTxRollback(transaction: NativeTransaction) {
                        throw AssertionError("private-rollback", IllegalArgumentException("private-rollback-cause"))
                    }

                    override fun onClose(session: DatabaseSessionEmbedded) {
                        session.unregisterListener(this)
                        throw AssertionError("private-close").apply { addSuppressed(IOException("private-nested")) }
                    }
                })
            }
            f.failSourceAbort = true
            val failure = try {
                assertFailsWith<IllegalStateException> { f.traceTypedSelection(copy, true, true, provider) }
            } finally {
                f.failSourceAbort = false
                if (!lease.isClosed) {
                    lease.activateOnCurrentThread()
                    lease.close()
                }
            }
            if (mismatch) assertEquals(BlobProblem.MISMATCH, assertIs<StrictBlobFailure>(failure).problem)
            else assertTrue(failure.message.orEmpty().startsWith("Typed migration verification abort failed"))
            val graph = generateFailureTree(failure).toList()
            assertTrue(graph.none { it.toString().contains("private-") })
            assertTrue(graph.all { it is StrictBlobFailure || it.javaClass == IllegalStateException::class.java })
            assertTrue(graph.any { it.message.orEmpty().contains("pooled session close failed") })
            assertTrue(graph.any { it.message.orEmpty().contains("source abort failed") })
            assertTrue(graph.any { it.message.orEmpty().endsWith("IllegalArgumentException") })
            assertTrue(graph.any { it.message == "Typed migration failure: java.io.IOException" })
            if (mismatch) assertTrue(graph.any { it.message.orEmpty().contains("verification abort failed") })
        }
        assertEquals(2, f.aborts)
        f.reopen()
        f.read { s -> observePropertyContent(f.items(s).first(), "payload", external.reversedArray()) }
    }

    private fun assertBlobFailure(side: BlobSide, problem: BlobProblem, run: () -> Unit): StrictBlobFailure {
        val failure = assertFailsWith<StrictBlobFailure>(block = run)
        assertEquals(side, failure.site.side)
        assertEquals(problem, failure.problem)
        assertEquals(if (problem == BlobProblem.METADATA) BlobPhase.METADATA else BlobPhase.VERIFY, failure.site.phase)
        assertFalse(failure.stackTraceToString().contains("private-"))
        return failure
    }

    private fun generateFailureTree(failure: Throwable): kotlin.sequences.Sequence<Throwable> = sequence {
        yield(failure)
        failure.cause?.let { yieldAll(generateFailureTree(it)) }
        for (suppressed in failure.suppressed) yieldAll(generateFailureTree(suppressed))
    }

    private fun observePropertyContent(row: Vertex, name: String, expected: ByteArray): RID {
        val blob = assertNotNull(row.getBlob(name))
        assertContentEquals(expected, blob.toStream())
        return blob.identity
    }

    private fun observeRidContent(session: DatabaseSessionEmbedded, rid: RID, expected: ByteArray) {
        val blob = session.load<Blob>(rid)
        val out = java.io.ByteArrayOutputStream()
        blob.toOutputStream(out)
        assertContentEquals(expected, out.toByteArray())
    }

    private class NoSuppressionFault : RuntimeException("private-primary", null, false, false)
    private class TargetAbortFault : IllegalStateException("private-target")
    private class SourceAbortFault : IOException("private-source", IllegalArgumentException("private-cause")) {
        init {
            addSuppressed(IllegalStateException("private-suppressed"))
        }
    }

    private inner class Fixture : AutoCloseable {
        val params = YTDBDatabaseParams.builder().withDatabasePath(temporary.newFolder().path)
            .withDatabaseName("target").withDatabaseType(DatabaseType.DISK).withAppUser("admin", "password").build()
        var manager = YouTrackDBFactory.createEmbedded(params)
        var provider = YTDBDatabaseProviderFactory.createProvider(params, manager)
        val opens = mutableListOf<String>()
        val eof = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val bytes = mutableMapOf<String, Int>()
        var vaultOpens = 0
        private val directory = temporary.newFolder()
        private val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(4).setBlobMaxReadWaitingInterval(0)
        private val handles = AtomicLong()
        val vault = object : FileSystemBlobVault(config, directory.toPath(), "blobs", handles::getAndIncrement) {
            override fun getContent(handle: Long, txn: Transaction, expectedSize: Long?): InputStream? {
                vaultOpens++
                return super.getContent(handle, txn, expectedSize)
            }
        }
        var blobOpenFault: (String) -> Unit = {}
        var blobReadFault: (String) -> Unit = {}
        var blobCloseFault: (String) -> Unit = {}
        var short = false
        var aborts = 0
        var failSourceAbort = false
        var interruptSourceAbort = false
        var beginFault: Throwable? = null
        var sourceAbortFault: Throwable? = null
        var propertyFault: Throwable? = null
        var shortAbortFault: Throwable? = null
        var observeSourceLookup: (EntityId) -> Unit = {}
        var preparations = 0
        var dead: EntityId? = null
        val source = object : PersistentEntityStoreImpl(
            config, Environments.newInstance(directory), vault, "data"
        ) {
            override fun beginReadonlyTransaction(): PersistentStoreTransaction =
                super.beginReadonlyTransaction().also { beginFault?.let { throw it } }

            override fun getProperty(txn: PersistentStoreTransaction, entity: PersistentEntity, name: String): Comparable<*>? {
                if (name == "title") propertyFault?.let { throw it }
                return super.getProperty(txn, entity, name)
            }

            override fun getLastVersion(txn: PersistentStoreTransaction, id: EntityId): Int {
                observeSourceLookup(id)
                return if (id == dead) -1 else super.getLastVersion(txn, id)
            }

            override fun unregisterTransaction(txn: PersistentStoreTransaction) {
                super.unregisterTransaction(txn)
                if (txn.isReadonly && interruptSourceAbort) {
                    aborts++
                    Thread.currentThread().interrupt()
                }
                if (txn.isReadonly && (failSourceAbort || sourceAbortFault != null)) {
                    aborts++
                    throw sourceAbortFault ?: SourceAbortFault()
                }
            }

            override fun getBlob(tx: PersistentStoreTransaction, entity: PersistentEntity, name: String): InputStream? {
                val graph = provider.graph as YTDBGraphEmbedded
                opens += name
                blobOpenFault(name)
                val stream = super.getBlob(tx, entity, name) ?: return null
                val cut = short && entity.id.localId == 3L
                if (cut) {
                    sourceAbortFault = shortAbortFault
                    failSourceAbort = true
                    graph.tx().addTransactionListener { if (it == ROLLBACK) { aborts++; throw TargetAbortFault() } }
                }
                return object : FilterInputStream(stream) {
                    override fun read(): Int {
                        blobReadFault(name)
                        return (if (cut) -1 else super.read()).also {
                            bytes.merge(name, if (it == -1) 0 else 1, Int::plus)
                            if (it == -1) eof += name
                        }
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        blobReadFault(name)
                        return (if (cut) -1 else super.read(b, off, len)).also {
                            bytes.merge(name, it.coerceAtLeast(0), Int::plus)
                            if (it == -1) eof += name
                        }
                    }

                    override fun close() {
                        super.close()
                        closed += name
                        blobCloseFault(name)
                        if (cut) throw IOException("private-close")
                    }
                }
            }
        }.apply { setCloseEnvironment(true) }

        fun seed(count: Int = 2): List<EntityId> = source.computeInTransaction { tx ->
            val rows = List(count) { tx.newEntity("Item") }
            rows.first().setProperty("title", "exact")
            rows.first().setProperty("kept", "exact")
            rows.last().setProperty("title", "exact ")
            rows.first().addLink("old", rows.last())
            rows.first().setBlob("inline", byteArrayOf(7).inputStream())
            rows.first().setBlob("empty", byteArrayOf().inputStream())
            (if (count == 4) rows.last() else rows.first()).setBlob("external", external.inputStream())
            tx.getSequence("counter").set(62)
            rows.map { it.id }
        }

        fun copy(skip: Boolean? = null, batch: Int = 1, target: YTDBDatabaseProvider = provider) =
            copyTypedMigration(source, if (skip == null) TypedMigrationCopySettings(mappings)
                else TypedMigrationCopySettings(mappings, skip), batch) {
                preparations++
                assertTrue(opens.isEmpty())
                assertEquals(0, vaultOpens)
                target
            }

        fun copyVerificationFixture(): TypedMigrationCopyResult {
            val ids = seed(3)
            val removed = source.computeInTransaction { tx ->
                val endpoint = tx.newEntity("Item")
                tx.getEntity(ids[0]).addLink("gone", endpoint)
                endpoint.id
            }
            source.executeInTransaction { tx ->
                tx.getEntity(removed).delete()
                tx.getEntity(ids[1]).setProperty("title", "middle")
                tx.getEntity(ids[2]).setBlob("endpoint", external.inputStream())
                val row = tx.getEntity(ids[0])
                row.setProperty("number", 42L)
                row.setProperty("tags", ComparableSet<String>().apply {
                    addItem("red")
                    addItem("blue")
                 })
                row.setProperty("marker", "legacy-marker")
                row.setProperty("_marker_string_blob_hash", 123)
            }
            return copy().also { opens.clear() }
        }

        fun resetBlobAccess() {
            opens.clear()
            closed.clear()
            eof.clear()
            bytes.clear()
            vaultOpens = 0
        }

        fun assertExternalOpenedAndClosedUnread() {
            assertEquals(1, opens.count { it == "external" }, "External source stream opens")
            assertEquals(1, closed.count { it == "external" }, "External source stream closes")
            assertFalse("external" in bytes, "External source stream was read")
        }

        fun traceTypedSelection(
            copy: TypedMigrationCopyResult, nonBlob: Boolean, blobs: Boolean, target: YTDBDatabaseProvider = provider
        ) = verifyTypedMigration(source, target, copy, TypedVerificationSelection(nonBlob, blobs))

        fun traceSourceControl() = source.withReadonlyTx { tx ->
            val row = assertNotNull(tx.getAll("Item").first)
            assertContentEquals(external, assertNotNull(row.getBlob("external")).use(InputStream::readAllBytes))
        }

        fun traceDirectControl(rid: RID) = read { s ->
            val blob = assertNotNull(s.loadVertex(rid).getBlob("payload"))
            assertContentEquals(external, blob.toStream())
        }

        fun traceGenericControl(rid: RID) = read { s ->
            assertIs<Blob>(s.loadVertex(rid).getProperty<Any>("payload"))
        }

        fun traceWarmControl(rid: RID) = read { s ->
            val row = s.loadVertex(rid)
            assertIs<Blob>(row.getProperty<Any>("payload"))
            repeat(2) {
                assertContentEquals(external, assertNotNull(row.getBlob("payload")).toStream())
                assertIs<Blob>(row.getProperty<Any>("payload"))
            }
        }

        fun traceNativeOutgoingControl(owner: RID, expected: Set<RID>) = read { s ->
            val row = s.loadVertex(owner)
            // Calibrate the observer on the initial traversal and on the same records when warm.
            repeat(2) {
                assertEquals(expected, row.getVertices(Direction.OUT, "next_link").map { it.identity }.toSet())
            }
        }

        fun traceVerifySuccess(copy: TypedMigrationCopyResult) = verifyTypedNonBlobMigration(source, provider, copy)

        fun traceVerifyMismatch(copy: TypedMigrationCopyResult) =
            assertFailsWith<IllegalStateException> { verifyTypedNonBlobMigration(source, provider, copy) }
                .message.orEmpty()

        fun traceVerifyLinkMismatch(copy: TypedMigrationCopyResult) =
            assertFailsWith<IllegalStateException> { verifyTypedNonBlobMigration(source, provider, copy) }
                .message.orEmpty()

        fun traceVerifyMarkerMismatch(copy: TypedMigrationCopyResult) =
            assertFailsWith<IllegalStateException> { verifyTypedNonBlobMigration(source, provider, copy) }
                .message.orEmpty()

        fun observeLease(
            pool: SessionPool = (manager as YouTrackDBImpl).cachedPool(
                "target", "admin", "password", params.youTrackDBConfig),
            observe: (DatabaseSessionEmbedded) -> Unit
        ): YTDBDatabaseProvider {
            val intercepted = object : SessionPool by pool {
                override fun acquire(): DatabaseSessionEmbedded = pool.acquire().also(observe)
            }
            return object : YTDBDatabaseProvider by provider {
                override val graph = YTDBGraphEmbedded(intercepted, provider.graph.configuration())
            }
        }

        fun createBlobReader() = writeTarget { s ->
            s.command("CREATE USER blobVerifier IDENTIFIED BY :password ROLE reader",
                mapOf("password" to "verifier-password"))
        }

        fun blobGraphReader(onDelegatedRead: () -> Unit): YTDBDatabaseProvider {
            val pool = (manager as YouTrackDBImpl).cachedPool(
                "target", "blobVerifier", "verifier-password", params.youTrackDBConfig
            )
            return object : YTDBDatabaseProvider by provider {
                override val graph = pool.asGraph()
                override fun <R> withSession(block: (DatabaseSessionEmbedded) -> R): R {
                    onDelegatedRead()
                    return provider.withSession(block)
                }
            }
        }

        fun setBlobReadPolicy(policyName: String, rule: String) = writeTarget { s ->
            val security = s.sharedContext.security
            val role = security.getRole(s, "reader")
            val policy = security.createSecurityPolicy(s, policyName)
            policy.setReadRule(rule)
            policy.setActive(true)
            security.saveSecurityPolicy(s, policy)
            security.setSecurityPolicy(s, role, "database.class.Item.payload", policy)
        }

        fun verificationStore() = YTDBPersistentEntityStore(provider, "verification fixture",
            YTDBSchemaBuddyImpl(provider, autoInitialize = false))

        fun writeTarget(write: (DatabaseSessionEmbedded) -> Unit) = provider.withSession { s ->
            s.withTx { write(s) }
        }

        fun externalHandle(tx: PersistentStoreTransaction, item: PersistentEntity) =
            source.getBlobs(tx, item).single { it.first == "external" }.second

        fun items(s: DatabaseSessionEmbedded): List<Vertex> =
            s.query("select @rid as rid from Item order by localEntityId").use { rows ->
                rows.toList().map { s.loadVertex(it.getProperty<RID>("rid")) }
            }
        fun <R> read(block: (DatabaseSessionEmbedded) -> R): R = provider.withSession { s ->
            s.beginReadOnly()
            try { block(s) } finally { s.rollback() }
        }

        fun snapshot() = read { s ->
            fun rows(sql: String, a: String, b: String) = s.query(sql).use { rs ->
                rs.toList().map { it.getProperty<Any>(a).toString() to it.getProperty<Any>(b).toString() }
            }
            listOf(s.schema.classes.map { it.name }.sorted(),
                rows("select name, value from OSequence order by name", "name", "value"),
                rows("select @rid as rid, kept from V", "rid", "kept"))
        }

        fun reopen() {
            closeTarget()
            manager = YouTrackDBFactory.createEmbedded(params)
            provider = YTDBDatabaseProviderFactory.createProvider(params, manager)
        }

        private fun closeTarget() {
            provider.close()
            manager.close()
        }

        override fun close() = try { source.close() } finally { closeTarget() }
    }
}
