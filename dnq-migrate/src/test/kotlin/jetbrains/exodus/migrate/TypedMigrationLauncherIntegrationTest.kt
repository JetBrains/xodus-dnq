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
        val source = source()
        val mappings = TypedMigrationMappings(
            mapOf(
                MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "title") to "caption",
                MigrationFieldKey("Item", MigrationFieldKind.LINK, "old") to "next",
                MigrationFieldKey("Item", MigrationFieldKind.BLOB, "inline") to "payload"
            ),
            mapOf(MigrationStringKey("Item", "title", "original") to "replacement")
        )
        val target = target()
        withTarget(target) {
            assertEquals(TypedMigrationLaunchResult.Migrated(2, 3, 1, 2, 0, TypedCheckResult(true, TypedBlobCheckResult(2, 0))),
                launchTypedMigration(source, storeName, it, mappings, memoryUsagePercentage = 12))
            assertTrue(it.isOpen)
        }
        readTarget(target) { session ->
            session.query("select @rid as rid from Item order by localEntityId").use { rows ->
                val (first, last) = rows.toList().map { session.loadVertex(it.getProperty<RID>("rid")) }
                assertEquals("replacement", first.getProperty<String>("caption"))
                assertEquals("original ", last.getProperty<String>("caption"))
                assertEquals("marked", first.getProperty<String>("tag"))
                assertContentEquals(bytes, assertNotNull(first.getBlob("payload")).toStream())
                assertContentEquals(byteArrayOf(9), assertNotNull(first.getBlob("auxiliary")).toStream())
                assertEquals(last.identity, first.getEdges(Direction.OUT, "next_link").single().to?.identity)
            }
            session.query("select value from OSequence where name = 'counter'").use {
                assertEquals(62L, it.toList().single().getProperty<Long>("value"))
            }
        }
        withSource(source) { store -> store.withReadonlyTx { tx ->
            val first = tx.getAll("Item").first()
            assertEquals("original", first.getProperty("title"))
            assertContentEquals(bytes, assertNotNull(first.getBlob("inline")).use { it.readAllBytes() })
        } }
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
        withTarget(target()) {
            assertEquals(TypedMigrationLaunchResult.Migrated(3, 4, 1, 2, 1, TypedCheckResult(true, TypedBlobCheckResult(2, 1))),
                launchTypedMigration(source, storeName, it, allowSourceBlobOpenFailure = true))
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

    private fun source(count: Int = 2, blob: Boolean = true, missingBlob: Boolean = false): Path =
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
                if (missingBlob) rows.last().setBlob("external", ByteArray(32).inputStream())
                tx.getSequence("counter").set(62)
            }
            if (missingBlob) store.withReadonlyTx { tx ->
                val handle = store.getBlobs(tx as PersistentStoreTransaction, tx.getAll("Item").last() as PersistentEntity)
                    .single { it.first == "external" }.second
                assertTrue(store.blobVault.getBlobLocation(handle).delete())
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

    private fun readTarget(params: YTDBDatabaseParams, read: (DatabaseSessionEmbedded) -> Unit) =
        withTarget(params) { provider -> provider.withSession { session ->
            session.beginReadOnly()
            try { read(session) } finally { session.rollback() }
        } }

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
