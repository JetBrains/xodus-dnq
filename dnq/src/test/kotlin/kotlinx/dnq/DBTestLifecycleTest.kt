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
package kotlinx.dnq

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import kotlinx.dnq.store.container.StaticStoreContainer
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.channels.SeekableByteChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.util.UUID
import kotlin.test.*

class DBTestLifecycleTest {
    @Test
    fun closesOwnedPairAndRetainsRootWhenProviderIsReplaced() = isolated {
        Fixture().use { fixture ->
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            val sentinel = sentinel(root)
            val owned = fixture.providers.single()
            val replacement = CountingProvider(owned.delegate) { error("Not owned by fixture") }
            StaticStoreContainer.dbProvider = replacement

            val failure = assertFailsWith<IllegalStateException> { fixture.tearDown() }
            assertTrue(failure.message!!.contains(root.toString()))
            assertEquals(1, owned.closeCalls)
            assertFalse(fixture.store.isOpen)
            assertEquals(0, replacement.closeCalls)
            assertSame(replacement, StaticStoreContainer.dbProvider)
            assertEquals("retained", Files.readString(sentinel))

            deleteClosedRoot(root)
        }
    }

    @Test
    fun firstCloseFailureBlocksRetryReopenAndDeletion() = checkCloseFailure(teardownFirst = false)

    @Test
    fun teardownReportsRetainedRootOnFirstCloseFailure() = checkCloseFailure(teardownFirst = true)

    private fun checkCloseFailure(teardownFirst: Boolean) = isolated {
        val cause = IllegalStateException("first close failed")
        val root = Fixture(firstCloseFailure = cause).use { fixture ->
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            val sentinel = sentinel(root)
            val provider = fixture.providers.single()
            val first = if (teardownFirst) fixture::tearDown else fixture::closeStore
            assertFixtureFailure(root, cause, first)
            assertEquals(1, fixture.proofCloses)
            assertFixtureFailure(root, cause, fixture::closeStore)
            assertEquals(1, provider.closeCalls)
            assertRetainedFailure(fixture, root, cause)
            assertSame(cause, assertFailsWith<IllegalStateException> { fixture.openStore() }.cause)
            assertEquals(1, provider.closeCalls)
            assertEquals(1, fixture.providers.size)
            assertFalse(fixture.store.isOpen)
            assertEquals("retained", Files.readString(sentinel))
            root
        }
        deleteClosedRoot(root)
    }

    @Test
    fun partialOpenDoesNotAdoptPublishedProvider() = isolated {
        Fixture().use { previous ->
            previous.setup()
            val provider = previous.providers.single()
            val previousSentinel = sentinel(previous.databaseHome.toPath())
            val partial = CountingProvider(provider.delegate) { error("Not owned by fixture") }
            val cause = IllegalStateException("initialization failed before returning handles")
            val fixture = object : Fixture() {
                override fun initializeStore(home: File): Pair<TransientEntityStoreImpl, YTDBDatabaseProvider> {
                    StaticStoreContainer.dbProvider = partial
                    sentinel(home.toPath())
                    throw cause
                }
            }
            fixture.use {
                val root = assertFailedSetup(fixture, cause)
                assertEquals(0, provider.closeCalls)
                assertEquals(0, partial.closeCalls)
                assertSame(partial, StaticStoreContainer.dbProvider)
                assertSame(previous.store, StaticStoreContainer.store)
                assertTrue(previous.store.isOpen)
                assertEquals("retained", Files.readString(previousSentinel))
                assertEquals("retained", Files.readString(root.resolve("sentinel")))
                deleteClosedRoot(root)
            }
            StaticStoreContainer.dbProvider = provider
            previous.tearDown()
        }
    }

    @Test
    fun failedReopenRetainsRootWithPreviousClosedPairStillPublished() = isolated {
        val cause = IllegalStateException("second initialization failed")
        Fixture(reopenFailure = cause).use { fixture ->
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            val sentinel = sentinel(root)
            val provider = fixture.providers.single()
            fixture.closeStore()
            assertFalse(fixture.store.isOpen)

            assertFixtureFailure(root, cause, fixture::openStore)
            assertSame(provider, StaticStoreContainer.dbProvider)
            assertSame(fixture.store, StaticStoreContainer.store)
            assertRetainedFailure(fixture, root, cause)
            assertSame(cause, assertFailsWith<IllegalStateException> { fixture.openStore() }.cause)
            assertEquals(2, fixture.initializations)
            assertEquals(1, provider.closeCalls)
            assertEquals("retained", Files.readString(sentinel))
            deleteClosedRoot(root)
        }
    }

    @Test
    fun successfulManualReopenDoesNotDoubleCloseEitherPair() = isolated {
        Fixture().use { fixture ->
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            val firstStore = fixture.store
            fixture.closeStore()
            assertFalse(firstStore.isOpen)
            assertEquals(1, fixture.providers.single().closeCalls)
            fixture.openStore()
            assertEquals(root, fixture.databaseHome.toPath())
            assertEquals(listOf(root, root), fixture.openedHomes)
            assertEquals(0, fixture.proofCloses)
            val secondStore = fixture.store
            assertNotSame(firstStore, secondStore)
            assertTrue(secondStore.isOpen)
            fixture.closeStore()
            assertFalse(secondStore.isOpen)
            fixture.tearDown()
            assertEquals(listOf(1, 1), fixture.providers.map { it.closeCalls })
            assertTrue(Files.notExists(root))
            assertEquals(1, fixture.proofCloses)
        }
    }

    @Test
    fun fullTeardownAllowsFreshSetupOnSameInstance() = isolated {
        Fixture().use { fixture ->
            val roots = List(2) {
                fixture.setup()
                val root = fixture.databaseHome.toPath()
                assertTrue(Files.isDirectory(root))
                with(fixture) { DBTest.User.onUpdate { _, _ -> } }
                fixture.tearDown()
                assertFalse(fixture.store.isOpen)
                assertTrue(fixture.typeListeners.isEmpty())
                assertTrue(Files.notExists(root))
                root
            }
            assertNotEquals(roots[0], roots[1])
            assertEquals(listOf(1, 1), fixture.providers.map { it.closeCalls })
            assertEquals(2, fixture.proofCloses)
        }
    }

    @Test
    fun cleanupUsesAllocatedRootAndDoesNotFollowSiblingSymlink() = isolated {
        Fixture().use { fixture ->
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            val sibling = Files.createTempDirectory(root.parent, "fixture-sibling-")
            try {
                val sentinel = sentinel(sibling)
                Files.createSymbolicLink(root.resolve("external"), sibling)
                fixture.databaseHome = sibling.toFile()

                fixture.tearDown()
                assertEquals(1, fixture.providers.single().closeCalls)
                assertTrue(Files.notExists(root))
                assertEquals("retained", Files.readString(sentinel))
            } finally {
                Files.deleteIfExists(sibling.resolve("sentinel"))
                Files.delete(sibling)
            }
        }
    }

    @Test
    fun cleanupRefusesAReplacedRoot() = checkReplacement(copyMarker = false, reopen = false)

    @Test
    fun reopenRefusesReplacementWithExactMarker() = checkReplacement(copyMarker = true, reopen = true)

    @Test
    fun cleanupRefusesReplacementWithExactMarker() = checkReplacement(copyMarker = true, reopen = false)

    private fun checkReplacement(copyMarker: Boolean, reopen: Boolean) = isolated {
        Fixture().use { fixture ->
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            val provider = fixture.providers.single()
            fixture.closeStore()
            sentinel(root)
            val displaced = Files.move(root, root.resolveSibling("${root.fileName}-displaced"))
            Files.createDirectory(root)
            val replacementSentinel = sentinel(root)
            val originalMarker = displaced.resolve(DBTest.FIXTURE_MARKER)
            val marker = root.resolve(DBTest.FIXTURE_MARKER)
            if (copyMarker) Files.copy(originalMarker, marker)
            val token = Files.readAllBytes(originalMarker)

            val operation = if (reopen) fixture::openStore else fixture::tearDown
            val failure = assertFailsWith<IllegalStateException> { operation() }
            assertTrue(failure.message!!.contains(root.toString()))
            assertEquals("Cannot confirm original fixture directory identity", failure.cause?.message)
            assertEquals(1, fixture.initializations)
            assertEquals(1, provider.closeCalls)
            assertSame(provider, StaticStoreContainer.dbProvider)
            assertEquals(1, fixture.proofCloses)
            assertEquals("retained", Files.readString(displaced.resolve("sentinel")))
            assertEquals("retained", Files.readString(replacementSentinel))
            assertContentEquals(token, Files.readAllBytes(originalMarker))
            if (copyMarker) assertContentEquals(token, Files.readAllBytes(marker))

            deleteClosedRoot(root)
            deleteClosedRoot(displaced)
        }
    }

    @Test
    fun reopenRequiresLiveHeldDirectoryAttributes() = checkHeldDirectoryReadFailure(reopen = true)

    @Test
    fun cleanupRequiresLiveHeldDirectoryAttributes() = checkHeldDirectoryReadFailure(reopen = false)

    private fun checkHeldDirectoryReadFailure(reopen: Boolean) = isolated {
        val cause = IOException("held directory attribute read failed")
        val fixture = Fixture()
        var rootToClean: Path? = null
        try {
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            fixture.closeStore()
            rootToClean = root
            val sentinel = sentinel(root)
            val marker = root.resolve(DBTest.FIXTURE_MARKER)
            val token = Files.readAllBytes(marker)

            fixture.heldDirectoryReadFailure = cause
            val operation = if (reopen) fixture::openStore else fixture::tearDown
            assertFixtureFailure(root, cause, operation)
            assertEquals(1, fixture.initializations)
            assertTrue(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            assertEquals("retained", Files.readString(sentinel))
            assertContentEquals(token, Files.readAllBytes(marker))
        } finally {
            fixture.close()
            rootToClean?.let { if (Files.exists(it, LinkOption.NOFOLLOW_LINKS)) deleteClosedRoot(it) }
        }
    }

    @Test
    fun wrongMarkerBlocksReopenAndDeletionEvenWithTheSameDirectoryKey() = isolated {
        for (reopen in listOf(true, false)) {
            Fixture().use { fixture ->
                fixture.setup()
                val root = fixture.databaseHome.toPath()
                fixture.closeStore()
                val sentinel = sentinel(root)
                val marker = root.resolve(DBTest.FIXTURE_MARKER)
                val token = Files.readString(marker)
                val foreign = "${if (token[0] == '0') '1' else '0'}${token.drop(1)}"
                assertNotEquals(UUID.fromString(token), UUID.fromString(foreign))
                Files.writeString(marker, foreign)

                val operation = if (reopen) fixture::openStore else fixture::tearDown
                val failure = assertFailsWith<IllegalStateException> { operation() }
                assertTrue(failure.message!!.contains(root.toString()))
                assertEquals("Fixture marker does not match", failure.cause?.message)
                assertEquals(1, fixture.initializations)
                assertEquals(1, fixture.providers.single().closeCalls)
                assertEquals("retained", Files.readString(sentinel))
                deleteClosedRoot(root)
            }
        }
    }

    @Test
    fun unsupportedProofStopsBeforeInitialization() = isolated {
        Fixture(unsupportedProof = true).use { fixture ->
            val root = assertFailedSetup(fixture)
            assertEquals(0, fixture.initializations)
            assertEquals(1, fixture.parentCloses)
            assertEquals(0, fixture.proofCloses)
            assertTrue(Files.isDirectory(root))
            assertTrue(Files.notExists(root.resolve(DBTest.FIXTURE_MARKER)))
            Files.delete(root)
        }
    }

    @Test
    fun markerFailureKeepsFirstCauseAndReleasesProofOnce() = isolated {
        val cause = IOException("marker write failed")
        val release = IOException("proof release failed")
        Fixture(markerFailure = cause, proofReleaseFailure = release).use { fixture ->
            val root = assertFailedSetup(fixture, cause)
            assertEquals(listOf(release), cause.suppressed.toList())
            assertEquals(0, fixture.initializations)
            assertEquals(1, fixture.proofCloses)
            assertTrue(Files.isDirectory(root))
            Files.delete(root)
        }
    }

    @Test
    fun postInitializationFailureClosesOnlyKnownPair() = isolated {
        val cause = IllegalStateException("metadata initialization failed")
        lateinit var foreign: CountingProvider
        val fixture = object : Fixture() {
            override fun configureFixtureStore(opened: TransientEntityStoreImpl) {
                foreign = CountingProvider(providers.single().delegate) { error("Not owned by fixture") }
                StaticStoreContainer.dbProvider = foreign
                sentinel(databaseHome.toPath())
                throw cause
            }
        }
        fixture.use {
            val root = assertFailedSetup(fixture, cause)
            assertFixtureFailure(root, cause, fixture::closeStore)
            assertFalse(fixture.store.isOpen)
            assertEquals(1, fixture.providers.single().closeCalls)
            assertSame(foreign, StaticStoreContainer.dbProvider)
            assertSame(fixture.store, StaticStoreContainer.store)
            assertEquals(0, foreign.closeCalls)
            assertEquals(1, fixture.proofCloses)
            assertEquals("retained", Files.readString(root.resolve("sentinel")))
            deleteClosedRoot(root)
        }
    }

    @Test
    fun partialCleanupDoesNotRetryOrReset() = isolated {
        val cause = IllegalStateException("root deletion failed")
        var rootDeletes = 0
        val fixture = object : Fixture() {
            override fun deleteFixturePath(path: Path) {
                if (path == databaseHome.toPath()) {
                    ++rootDeletes
                    assertEquals(0, proofCloses)
                    throw cause
                }
                super.deleteFixturePath(path)
            }
        }
        fixture.use {
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            val sentinel = sentinel(root)
            assertFixtureFailure(root, cause, fixture::tearDown)
            assertTrue(Files.isDirectory(root))
            assertTrue(Files.notExists(sentinel))
            assertRetainedFailure(fixture, root, cause)
            assertFixtureFailure(root, cause, fixture::setup)
            assertEquals(1, rootDeletes)
            assertEquals(1, fixture.proofCloses)
            assertEquals(1, fixture.providers.single().closeCalls)
            Files.delete(root)
        }
    }

    @Test
    fun failedProofReleaseAfterDeletionDoesNotResetOrRetry() = isolated {
        val cause = IOException("proof release failed")
        Fixture(proofReleaseFailure = cause).use { fixture ->
            fixture.setup()
            val root = fixture.databaseHome.toPath()
            assertFixtureFailure(root, cause, fixture::tearDown)
            assertTrue(Files.notExists(root))
            assertRetainedFailure(fixture, root, cause)
            assertFixtureFailure(root, cause, fixture::setup)
            assertEquals(1, fixture.proofCloses)
            assertEquals(1, fixture.providers.single().closeCalls)
        }
    }

    @Test
    fun isolationRestoresInitiallyUnsetPublication() = isolated {
        val field = backingStoreField()
        field.set(StaticStoreContainer, null)
        StaticStoreContainer.dbProvider = null
        StaticStoreContainer.db = null
        isolated {
            Fixture().use { fixture ->
                fixture.setup()
                assertSame(fixture.store, field.get(StaticStoreContainer))
                fixture.tearDown()
            }
        }
        assertNull(field.get(StaticStoreContainer))
        assertNull(StaticStoreContainer.dbProvider)
        assertNull(StaticStoreContainer.db)
    }

    private fun assertFailedSetup(fixture: DBTest, cause: Throwable? = null): Path {
        val failure = assertFailsWith<IllegalStateException> { fixture.setup() }
        val root = fixture.databaseHome.toPath()
        assertTrue(failure.message!!.contains(root.toString()))
        if (cause != null) assertSame(cause, failure.cause)
        assertRetainedFailure(fixture, root, assertNotNull(failure.cause))
        return root
    }

    private fun assertRetainedFailure(fixture: DBTest, root: Path, cause: Throwable) =
        assertFixtureFailure(root, cause, fixture::tearDown)

    private fun assertFixtureFailure(root: Path, cause: Throwable, operation: () -> Unit) {
        val failure = assertFailsWith<IllegalStateException> { operation() }
        assertSame(cause, failure.cause)
        assertTrue(failure.message!!.contains(root.toString()))
    }

    private fun deleteClosedRoot(root: Path) {
        Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }

    private fun backingStoreField() =
        StaticStoreContainer::class.java.getDeclaredField("_store").apply { isAccessible = true }

    private fun isolated(test: () -> Unit) = withPreparationHierarchy {
        // The public setter cannot restore an initially unset store.
        val storeField = backingStoreField()
        val previousStore = storeField.get(StaticStoreContainer)
        val previousProvider = StaticStoreContainer.dbProvider
        val previousDb = StaticStoreContainer.db
        try {
            test()
        } finally {
            StaticStoreContainer.dbProvider = previousProvider
            StaticStoreContainer.db = previousDb
            storeField.set(StaticStoreContainer, previousStore)
        }
    }

    private fun sentinel(root: Path): Path = Files.writeString(root.resolve("sentinel"), "retained")

    private open class Fixture(
        private val firstCloseFailure: Throwable? = null,
        private val reopenFailure: Throwable? = null,
        private val unsupportedProof: Boolean = false,
        private val markerFailure: Throwable? = null,
        private val proofReleaseFailure: Throwable? = null
    ) : DBTest(), AutoCloseable {
        private val pairs = mutableListOf<Pair<TransientEntityStoreImpl, CountingProvider>>()
        val providers get() = pairs.map { it.second }
        val openedHomes = mutableListOf<Path>()
        val initializations get() = openedHomes.size
        var parentCloses = 0
            private set
        var proofCloses = 0
            private set
        var heldDirectoryReadFailure: IOException? = null
        private var releaseChild: (() -> Unit)? = null

        override fun openFixtureParent(parent: Path): DirectoryStream<Path> {
            val stream = super.openFixtureParent(parent)
            if (unsupportedProof || stream !is SecureDirectoryStream<Path>) {
                return object : DirectoryStream<Path> by stream {
                    override fun close() {
                        ++parentCloses
                        stream.close()
                    }
                }
            }
            return object : SecureDirectoryStream<Path> by stream {
                override fun newDirectoryStream(path: Path, vararg options: LinkOption): SecureDirectoryStream<Path> {
                    val child = stream.newDirectoryStream(path, *options)
                    releaseChild = child::close
                    return object : SecureDirectoryStream<Path> by child {
                        override fun close() {
                            ++proofCloses
                            releaseChild = null
                            child.close()
                            proofReleaseFailure?.let { throw it }
                        }

                        override fun <V : FileAttributeView> getFileAttributeView(type: Class<V>): V? {
                            val view = child.getFileAttributeView(type) ?: return null
                            if (type != BasicFileAttributeView::class.java) return view
                            val basic = BasicFileAttributeView::class.java.cast(view)
                            return type.cast(object : BasicFileAttributeView by basic {
                                override fun readAttributes(): BasicFileAttributes {
                                    heldDirectoryReadFailure?.let { throw it }
                                    return basic.readAttributes()
                                }
                            })
                        }

                        override fun newByteChannel(
                            path: Path, options: MutableSet<out OpenOption>, vararg attrs: FileAttribute<*>
                        ): SeekableByteChannel {
                            if (StandardOpenOption.CREATE_NEW in options) markerFailure?.let { throw it }
                            return child.newByteChannel(path, options, *attrs)
                        }
                    }
                }
            }
        }

        override fun initializeStore(home: File): Pair<TransientEntityStoreImpl, YTDBDatabaseProvider> {
            openedHomes.add(home.toPath())
            if (initializations == 2 && reopenFailure != null) throw reopenFailure
            val (store, delegate) = super.initializeStore(home)
            val provider = CountingProvider(delegate) { calls ->
                assertFalse(store.isOpen, "The store must close before its provider")
                if (calls == 1 && firstCloseFailure != null) throw firstCloseFailure
            }
            pairs.add(store to provider)
            StaticStoreContainer.dbProvider = provider
            return store to provider
        }

        override fun close() {
            // Release known handles even on assertion failure. Fixture deletion stays separate.
            var failure: Throwable? = null
            val releases = pairs.asReversed().flatMap { (store, provider) ->
                listOf<() -> Unit>({ if (store.isOpen) store.close() }, provider::releaseDelegate)
            } + listOfNotNull(releaseChild)
            releaseChild = null
            for (release in releases) {
                try {
                    release()
                } catch (t: Throwable) {
                    val first = failure
                    if (first == null) failure = t else if (first !== t) first.addSuppressed(t)
                }
            }
            failure?.let { throw it }
        }
    }

    private class CountingProvider(
        val delegate: YTDBDatabaseProvider,
        private val beforeClose: (Int) -> Unit
    ) : YTDBDatabaseProvider by delegate {
        var closeCalls = 0
            private set
        private var delegateCloseAttempted = false

        override fun close() {
            beforeClose(++closeCalls)
            releaseDelegate()
        }

        fun releaseDelegate() {
            if (delegateCloseAttempted) return
            delegateCloseAttempted = true
            delegate.close()
        }
    }
}
