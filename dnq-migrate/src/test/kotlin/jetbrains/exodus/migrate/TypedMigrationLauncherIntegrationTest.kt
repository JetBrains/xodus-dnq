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
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.shaded.exodus.entitystore.*
import jetbrains.shaded.exodus.env.Environment
import jetbrains.shaded.exodus.env.Environments
import jetbrains.shaded.exodus.log.StartupMetadata
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class TypedMigrationLauncherIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val storeName = "data"
    private val bytes = byteArrayOf(2, 0, 7)
    private val externalBytes = ByteArray(32) { (it * 7).toByte() }
    private val mappings = TypedMigrationMappings(
        names = mapOf(
            MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "title") to "caption",
            MigrationFieldKey("Item", MigrationFieldKind.LINK, "old") to "next",
            MigrationFieldKey("Item", MigrationFieldKind.BLOB, "inline") to "payload",
            MigrationFieldKey("Item", MigrationFieldKind.BLOB, "external") to "archive"
        ),
        strings = mapOf(MigrationStringKey("Item", "title", "original") to "replacement")
    )

    @Test
    fun `confirmed absence never accesses the target`() = withoutTarget { target ->
        val empty = directory()
        assertSame(TypedMigrationLaunchResult.NoSource, launchTypedMigration(empty.resolve("a/b"), storeName, target))
        assertSame(TypedMigrationLaunchResult.NoSource, launchTypedMigration(empty, storeName, target))
    }

    @Test
    fun `ambiguous discovery and environment open failure never access the target`() = withoutTarget { target ->
        val root = directory()
        val file = Files.createFile(root.resolve("private-source"))
        val dangling = Files.createSymbolicLink(root.resolve("dangling"), root.resolve("missing"))
        val invalidLogs = Files.createDirectory(root.resolve("invalid"))
        Files.createSymbolicLink(invalidLogs.resolve("00000000000.xd"), root.resolve("missing"))
        for (path in listOf(file, file.resolve("child"), dangling, dangling.resolve("child"), invalidLogs)) {
            val failure = failsAt("source discovery") { launchTypedMigration(path, storeName, target) }
            assertFalse(failure.stackTraceToString().contains("private-source"))
        }
        val source = source()
        val startup = source.resolve(StartupMetadata.ZERO_FILE_NAME)
        Files.deleteIfExists(startup)
        Files.createDirectories(startup.resolve("blocker"))
        val failure = failsAt("source environment open") { launchTypedMigration(source, storeName, target) }
        assertFalse(failure.stackTraceToString().contains(startup.toString()))
    }

    @Test
    fun `lossy source directory refuses before opening its replacement sibling`() = withoutTarget { target ->
        val root = directory()
        assumeTrue(root.fileSystem.separator == "/" && System.getProperty("native.encoding") == "UTF-8")
        val rawPath = Path.of(URI.create("${root.toUri()}source-%FF"))
        val sibling = root.resolve("source-\uFFFD")
        assumeTrue("Requires a file system that renders raw FF as U+FFFD", rawPath.toFile().toPath() == sibling)

        Files.move(source(count = 3), sibling)
        fun siblingFiles() = Files.walk(sibling).use { paths ->
            paths.filter { Files.isRegularFile(it) }.toList().associate { it to Files.readAllBytes(it).toList() }
        }
        val before = siblingFiles()
        val original = source()
        Files.move(original, rawPath)
        try {
            assertFalse(Files.isSameFile(rawPath, sibling))
            failsAt("source discovery") { launchTypedMigration(rawPath, storeName, target) }
            assertEquals(before, siblingFiles())
        } finally {
            // Restore the test-owned path so TemporaryFolder can remove it by name.
            Files.move(rawPath, original)
        }
    }

    @Test
    fun `zero types and invalid metadata refuse before target access`() = withoutTarget { target ->
        val empty = failsAt("source store validation") { launchTypedMigration(source(count = 0), storeName, target) }
        assertEquals("Xodus database contains zero entity types", empty.cause?.message)
        val invalid = TypedMigrationMappings(mapOf(MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "title") to ""))
        val refusal = failsAt("copy") { launchTypedMigration(source(), storeName, target, invalid, checkNonBlob = false) }
        assertIs<MigrationDestinationRefusal>(refusal.cause)
    }

    @Test
    fun `default checks report detached counts and literal data survives independent reopen`() {
        val source = source(fullFixture = true)
        val target = target()
        withTarget(target) {
            assertEquals(
                TypedMigrationLaunchResult.Migrated(3, 4, 1, 4, 0, TypedCheckResult(true, TypedBlobCheckResult(4, 0))),
                launchTypedMigration(source, storeName, it, mappings, memoryUsagePercentage = 12)
            )
            assertTrue(it.isOpen)
        }
        readTarget(target) { session ->
            val classes = session.schema.classes
            assertEquals(
                mapOf("Item" to "0", "Note" to "1"),
                classes.filter { it.isVertexType && it.name != "V" }.associate { it.name to it.getCustom("classId") }
            )
            assertEquals(setOf("E", "next_link"), classes.filter { it.isEdgeType }.map { it.name }.toSet())
            val items = session.query("select @rid as rid from Item order by localEntityId").use { rows ->
                rows.toList().map { session.loadVertex(it.getProperty<RID>("rid")) }
            }
            assertEquals(listOf(0L, 1L), items.map { it.getProperty<Long>("localEntityId") })
            val (first, last) = items
            assertEquals("replacement", first.getProperty<String>("caption"))
            assertEquals("original ", last.getProperty<String>("caption"))
            assertEquals("marked", first.getProperty<String>("tag"))
            assertTrue(items.none { it.hasProperty("title") })
            assertMappedBlobs(first)
            val edge = first.getEdges(Direction.OUT, "next_link").single()
            assertEquals(first.identity, edge.from?.identity)
            assertEquals(last.identity, edge.to?.identity)
            assertEquals(1L, session.countClass("next_link"))
            session.query("select localEntityId, text from Note").use { rows ->
                val note = rows.toList().single()
                assertEquals(0L, note.getProperty<Long>("localEntityId"))
                assertEquals("separate type", note.getProperty<String>("text"))
            }
            session.query("select name, value from OSequence").use { rows ->
                assertEquals(
                    mapOf("counter" to 62L, "sequence_classId" to 1L,
                        "Item_sequence_localEntityId" to 1L, "Note_sequence_localEntityId" to 0L),
                    rows.toList().associate {
                        assertNotNull(it.getProperty<String>("name")) to assertNotNull(it.getProperty<Long>("value"))
                    }
                )
            }
        }
        assertFalse(Files.exists(source.resolve("xodus_backup")))
        withSource(source) { store -> store.withReadonlyTx { tx ->
            val first = tx.getAll("Item").first()
            assertEquals("original", first.getProperty("title"))
            assertContentEquals(bytes, assertNotNull(first.getBlob("inline")).use { it.readAllBytes() })
        } }
    }

    @Test
    fun `explicit choices keep copy counts and select checks independently`() {
        val source = source(fullFixture = true)
        for (nonBlob in listOf(false, true)) for (blobs in listOf(false, true)) {
            withTarget(target()) { target ->
                assertEquals(
                    TypedMigrationLaunchResult.Migrated(
                        3, 4, 1, 4, 0, TypedCheckResult(nonBlob, if (blobs) TypedBlobCheckResult(4, 0) else null)
                    ),
                    launchTypedMigration(source, storeName, target, mappings, checkNonBlob = nonBlob, checkBlobs = blobs),
                    "checkNonBlob=$nonBlob, checkBlobs=$blobs"
                )
            }
        }
    }

    @Test
    fun `inherited defaults distinguish disabled checks and enabled zero matches`() {
        val source = source(blob = false)
        for (check in listOf(false, true)) withTarget(target()) {
            val result = assertIs<TypedMigrationLaunchResult.Migrated>(
                if (check) launchTypedMigration(source, storeName, it)
                else launchTypedMigration(source, storeName, it, checkNonBlob = false)
            )
            assertEquals(TypedCheckResult(check, if (check) TypedBlobCheckResult(0, 0) else null), result.checks)
        }
    }

    @Test
    fun `equal external bytes at the old name do not satisfy the mapped blob check`() {
        val source = source(fullFixture = true)
        for (skip in listOf(false, true)) withSource(source) { store ->
            withTarget(target()) { target ->
                val copy = copyTypedMigration(store, target, mappings, allowSourceBlobOpenFailure = skip)
                assertEquals(TypedCheckResult(true, TypedBlobCheckResult(4, 0)), checkTypedMigration(copy))

                // Deliberate fault on a disposable target. The public contract requires unchanged stores.
                target.withSession { session ->
                    session.transaction {
                        firstItem(session).apply {
                            removeProperty<Any>("archive")
                            setProperty("external", session.newBlob(externalBytes))
                        }
                    }
                }
                readCommitted(target) { session ->
                    val first = firstItem(session)
                    assertFalse(first.hasProperty("archive"))
                    assertContentEquals(externalBytes, assertNotNull(first.getBlob("external")).toStream())
                }
                val failure = assertFailsWith<StrictBlobFailure> {
                    checkTypedMigration(copy, checkNonBlob = false, checkBlobs = true)
                }
                assertEquals(BlobSite(BlobPhase.VERIFY, BlobSide.TARGET, BlobIdentity("0-0", "archive")), failure.site)
                assertEquals(BlobProblem.ABSENT, failure.problem)
            }
        }
    }

    @Test
    fun `both checks reject a committed scalar change with matching blobs`() {
        withSource(source(fullFixture = true)) { store ->
            withTarget(target()) { target ->
                val copy = copyTypedMigration(store, target, mappings)
                val clean = TypedCheckResult(true, TypedBlobCheckResult(4, 0))
                assertEquals(clean, checkTypedMigration(copy))
                assertEquals(clean, checkTypedMigration(copy, checkNonBlob = true, checkBlobs = true))

                // Deliberate fault on a disposable target. Neither store nor the graph is replaced.
                target.withSession { session ->
                    session.transaction { firstItem(session).setProperty("caption", "different") }
                }
                readCommitted(target) { session ->
                    val first = firstItem(session)
                    assertEquals("different", first.getProperty<String>("caption"))
                    assertMappedBlobs(first)
                }
                assertEquals(TypedCheckResult(false, TypedBlobCheckResult(4, 0)),
                    checkTypedMigration(copy, checkNonBlob = false, checkBlobs = true))
                val failure = assertFailsWith<IllegalStateException> {
                    checkTypedMigration(copy, checkNonBlob = true, checkBlobs = true)
                }
                assertEquals("Scalar at entity 0:0 differs", failure.message)
            }
        }
    }

    @Test
    fun `strict late open fails with a durable earlier batch and opt in counts both skips`() = withoutBlobOpenWait {
        val source = source(count = 3, missingBlob = true)
        val strict = target()
        withTarget(strict) {
            val failure = failsAt("copy") {
                launchTypedMigration(source, storeName, it, entitiesPerTransaction = 2, checkNonBlob = false)
            }
            val blob = assertIs<StrictBlobFailure>(failure.cause)
            assertEquals(BlobSite(BlobPhase.COPY, BlobSide.SOURCE, BlobIdentity("0-2", "external")), blob.site)
            assertEquals(BlobProblem.OPEN, blob.problem)
            assertTrue(it.isOpen)
        }
        readTarget(strict) { session ->
            session.query("select localEntityId from Item order by localEntityId").use {
                assertEquals(listOf(0L, 1L), it.toList().map { row -> row.getProperty<Long>("localEntityId") })
            }
        }
        val optedIn = target()
        withTarget(optedIn) {
            assertEquals(
                TypedMigrationLaunchResult.Migrated(3, 4, 1, 3, 1, TypedCheckResult(true, TypedBlobCheckResult(3, 1))),
                launchTypedMigration(source, storeName, it, allowSourceBlobOpenFailure = true)
            )
        }
        readTarget(optedIn) { session ->
            session.query("select @rid as rid from Item where localEntityId = 2").use { rows ->
                val row = session.loadVertex(rows.toList().single().getProperty<RID>("rid"))
                assertFalse(row.hasProperty("external"))
                assertContentEquals(byteArrayOf(6, 4), assertNotNull(row.getBlob("sibling")).toStream())
            }
        }
    }

    @Test
    fun `cancellation is fatal with either skip setting`() = withoutTarget { target ->
        val source = source()
        for (skip in listOf(false, true)) {
            Thread.currentThread().interrupt()
            try {
                val failure = assertFailsWith<IllegalStateException> {
                    launchTypedMigration(source, storeName, target, allowSourceBlobOpenFailure = skip)
                }
                assertEquals("Typed migration interrupted", failure.cause?.message)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally { Thread.interrupted() }
        }
    }

    @Test
    fun `owned acquisition transfers before checking interruption`() {
        val closed = mutableListOf<String>()
        try {
            val failure = assertFailsWith<RuntimeException> {
                withTypedLaunchSource(
                    { resource<Environment> { closed += "environment" }.also { Thread.currentThread().interrupt() } },
                    { fail("Cancellation must prevent store open") }
                ) { fail("Cancellation must prevent source work") }
            }
            assertEquals("Typed migration interrupted", safeTypedMigrationFailure(failure).cause?.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        assertEquals(listOf("environment"), closed)
    }

    @Test
    fun `store open failure closes the environment once without source work`() {
        val events = mutableListOf<String>()
        val environment = resource<Environment> { events += "close" }
        val failure = assertFailsWith<RuntimeException> {
            withTypedLaunchSource(
                { environment },
                {
                    assertSame(environment, it)
                    events += "store open"
                    throw IOException("private-store")
                }
            ) { events += "source work" }
        }
        val safe = safeTypedMigrationFailure(failure)
        assertEquals("Typed migration source store open failed", safe.message)
        assertEquals("Typed migration failure: java.io.IOException", safe.cause?.message)
        assertFalse(safe.stackTraceToString().contains("private-store"))
        assertEquals(listOf("store open", "close"), events)
    }

    @Test
    fun `owned release failures preserve order and only safe diagnostics`() {
        val storeClose = "Typed migration source store close failed: java.lang.IllegalStateException"
        val envClose = "Typed migration source environment close failed: java.lang.IllegalStateException"
        val ioFailure = "Typed migration failure: java.io.IOException"
        for (workFails in listOf(false, true)) {
            val events = mutableListOf<String>()
            val raw = IllegalStateException("private-close", IOException("private-cause"))
            raw.addSuppressed(IOException("private-suppressed"))
            val failure = assertFailsWith<RuntimeException> {
                withTypedLaunchSource<Unit>(
                    { resource<Environment> { events += "environment"; error("private-env") } },
                    { resource<PersistentEntityStore> { events += "store"; throw raw } }
                ) { if (workFails) typedLaunchStep("source store validation") { throw IOException("private-work") } }
            }
            assertEquals(listOf("store", "environment"), events)
            val safe = safeTypedMigrationFailure(failure)
            assertEquals(if (workFails) "Typed migration source store validation failed" else storeClose, safe.message)
            assertEquals(if (workFails) listOf(storeClose, envClose) else listOf(ioFailure, envClose),
                safe.suppressed.map { it.message })
            val close = if (workFails) safe.suppressed.first() else safe
            assertEquals(ioFailure, close.cause?.message)
            assertTrue(close.suppressed.any { it.message == ioFailure })
            assertFalse(safe.stackTraceToString().contains("private-"))
        }
    }

    private fun failsAt(phase: String, run: () -> Unit) = assertFailsWith<IllegalStateException>(block = run).also {
        assertEquals("Typed migration $phase failed", it.message)
    }

    private fun withoutBlobOpenWait(run: () -> Unit) {
        // The real missing file still fails to open. Limit the native wait in this JUnit worker.
        val key = PersistentEntityStoreConfig.BLOB_MAX_READ_WAITING_INTERVAL
        val previous = System.setProperty(key, "0")
        try { run() } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
    }

    private fun directory() = temporary.newFolder().toPath()

    private fun source(
        count: Int = 2,
        blob: Boolean = true,
        missingBlob: Boolean = false,
        fullFixture: Boolean = false
    ): Path =
        directory().also { path -> withSource(path) { store ->
            store.executeInTransaction { tx ->
                val rows = List(count) { i ->
                    tx.newEntity("Item").apply { setProperty("title", if (i == 0) "original" else "original ") }
                }
                if (rows.isEmpty()) return@executeInTransaction
                rows.first().setProperty("tag", "marked")
                rows.first().addLink("old", rows.last())
                if (blob) {
                    rows.first().setBlob("inline", bytes.inputStream())
                    rows.first().setBlob("auxiliary", byteArrayOf(9).inputStream())
                }
                if (fullFixture) {
                    rows.first().setBlob("empty", byteArrayOf().inputStream())
                    rows.first().setBlob("external", externalBytes.inputStream())
                    tx.newEntity("Note").setProperty("text", "separate type")
                }
                if (missingBlob) {
                    rows.last().setBlob("external", externalBytes.inputStream())
                    rows.last().setBlob("sibling", byteArrayOf(6, 4).inputStream())
                }
                tx.getSequence("counter").set(62)
            }
            if (fullFixture || missingBlob) store.withReadonlyTx { tx ->
                val items = tx.getAll("Item")
                val row = (if (missingBlob) items.last() else items.first()) as PersistentEntity
                val handle = store.getBlobs(tx as PersistentStoreTransaction, row).single { it.first == "external" }.second
                val file = store.blobVault.getBlobLocation(handle)
                assertContentEquals(externalBytes, file.readBytes(), "The source blob must use a real vault file")
                if (missingBlob) assertTrue(file.delete())
            }
        } }

    private fun withSource(path: Path, run: (PersistentEntityStoreImpl) -> Unit) =
        Environments.newInstance(path.toFile()).use { env ->
            PersistentEntityStores.newInstance(PersistentEntityStoreConfig().setMaxInPlaceBlobSize(16), env, storeName).use(run)
        }

    private fun withoutTarget(run: (YTDBDatabaseProvider) -> Unit) {
        val calls = mutableListOf<String>()
        run(proxy { calls += it; error("Unexpected target access") })
        assertEquals(emptyList(), calls)
    }

    private fun target() = YTDBDatabaseParams.builder().withDatabasePath(directory().toString())
        .withDatabaseName("target").withDatabaseType(DatabaseType.DISK).withAppUser("admin", "password").build()

    private fun withTarget(params: YTDBDatabaseParams, run: (YTDBDatabaseProvider) -> Unit) =
        YouTrackDBFactory.createEmbedded(params).use { manager ->
            val provider = YTDBDatabaseProviderFactory.createProvider(params, manager)
            try { run(provider) } finally { provider.close() }
        }

    private fun firstItem(session: DatabaseSessionEmbedded) =
        session.query("select @rid as rid from Item where localEntityId = 0").use { rows ->
            session.loadVertex(rows.toList().single().getProperty<RID>("rid"))
        }

    private fun assertMappedBlobs(row: Vertex) {
        assertFalse(row.hasProperty("inline"))
        assertFalse(row.hasProperty("external"))
        assertContentEquals(byteArrayOf(2, 0, 7), assertNotNull(row.getBlob("payload")).toStream())
        assertContentEquals(byteArrayOf(9), assertNotNull(row.getBlob("auxiliary")).toStream())
        assertContentEquals(byteArrayOf(), assertNotNull(row.getBlob("empty")).toStream())
        assertContentEquals(ByteArray(32) { (it * 7).toByte() }, assertNotNull(row.getBlob("archive")).toStream())
    }

    private fun readTarget(params: YTDBDatabaseParams, read: (DatabaseSessionEmbedded) -> Unit) =
        withTarget(params) { provider -> readCommitted(provider, read) }

    private fun readCommitted(provider: YTDBDatabaseProvider, read: (DatabaseSessionEmbedded) -> Unit) =
        provider.withSession { session ->
            session.beginReadOnly()
            try { read(session) } finally { session.rollback() }
        }

    private inline fun <reified T> resource(crossinline release: () -> Unit): T = proxy {
        assertEquals("close", it)
        release()
    }

    private inline fun <reified T> proxy(crossinline invoke: (String) -> Unit): T =
        T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            invoke(method.name)
            null
        })
}
