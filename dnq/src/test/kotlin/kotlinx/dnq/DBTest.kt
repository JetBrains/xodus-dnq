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

import com.google.common.truth.IterableSubject
import com.google.common.truth.Truth.assertThat
import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import jetbrains.exodus.core.execution.DelegatingJobProcessor
import jetbrains.exodus.core.execution.JobProcessor
import jetbrains.exodus.core.execution.ThreadJobProcessorPool
import jetbrains.exodus.database.TransientStoreSession
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.QueryCancellingPolicy
import jetbrains.exodus.entitystore.TransientChangesMultiplexer
import jetbrains.exodus.entitystore.Where
import jetbrains.exodus.entitystore.Where.SYNC_AFTER_FLUSH
import jetbrains.exodus.entitystore.Where.SYNC_BEFORE_FLUSH_BEFORE_CONSTRAINTS
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import kotlinx.dnq.link.OnDeletePolicy.CLEAR
import kotlinx.dnq.listener.XdEntityListener
import kotlinx.dnq.listener.addListener
import kotlinx.dnq.listener.asEntityListener
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.XdQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.simple.email
import kotlinx.dnq.simple.min
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.initMetaData
import mu.KLogging
import org.junit.After
import org.junit.Before
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

abstract class DBTest {
    companion object : KLogging() {
        internal const val FIXTURE_MARKER = ".dnq-fixture-owner"
    }
    lateinit var databaseHome: File
    lateinit var store: TransientEntityStoreImpl
    private var fixtureRoot: Path? = null
    private var fixtureDirectory: SecureDirectoryStream<Path>? = null
    private var fixtureToken: ByteArray? = null
    private var fixtureResources: Pair<TransientEntityStoreImpl, YTDBDatabaseProvider>? = null
    private var resourcesClosed = true
    private var lifecycleFailure: Throwable? = null
    val typeListeners = mutableListOf<Pair<XdEntityType<*>, XdEntityListener<*>>>()
    val instanceListeners = mutableListOf<Pair<XdEntity, XdEntityListener<*>>>()

    abstract class BaseUser(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BaseUser>()

        var login by xdRequiredStringProp(trimmed = true, unique = true)
        var supervisor by xdLink0_1(User, "boss")
    }

    class User(entity: Entity) : BaseUser(entity) {
        companion object : XdNaturalEntityType<User>()

        var name by xdStringProp(dbName = "visibleName")
        var age by xdIntProp { this.min(0) }
        var skill by xdRequiredIntProp()
        var salary by xdLongProp()
        var isGuest by xdBooleanProp()
        var registered by xdDateTimeProp()
        val contacts by xdLink0_N(Contact::user)
        var isMale by xdBooleanProp()

        val groups by xdLink0_N(Group::users, onDelete = CLEAR, onTargetDelete = CLEAR)
    }

    abstract class Group(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Group>()

        var name by xdRequiredStringProp(unique = true)
        var alias by xdStringProp()
        val nestedGroups by xdLink0_N(NestedGroup::parentGroup, dbPropertyName = "nested", dbOppositePropertyName = "parent")
        val users: XdMutableQuery<User> by xdLink0_N(User::groups, onDelete = CLEAR, onTargetDelete = CLEAR)

        abstract var autoJoin: Boolean
        abstract val owner: User?
    }

    class NestedGroup(entity: Entity) : Group(entity) {
        companion object : XdNaturalEntityType<NestedGroup>()

        var parentGroup: Group by xdLink1(Group::nestedGroups, dbPropertyName = "parent", dbOppositePropertyName = "nested")
        override var autoJoin by xdBooleanProp()
        override var owner: User by xdLink1(User)
    }

    open class RootGroup(entity: Entity) : Group(entity) {
        companion object : XdNaturalEntityType<RootGroup>()

        override var autoJoin: Boolean
            get() = false
            set(value) {}

        override val owner: User? = null
    }

    class Image(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Image>()

        var content by xdRequiredBlobStringProp()
    }

    class Contact(entity: Entity) : XdEntity(entity) {

        companion object : XdNaturalEntityType<Contact>()

        var user: User by xdLink1(User::contacts)

        var email by xdRequiredStringProp() { email() }
    }

    class Team(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Team>()

        var name by xdRequiredStringProp(unique = true)
        val fellows by xdChildren0_N(Fellow::team)
    }

    class Fellow(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Fellow>()

        var name by xdRequiredStringProp()
        var team: Team by xdParent(Team::fellows)
    }


    @Before
    fun setup() {
        checkLifecycle()
        check(fixtureRoot == null)
        // Installed extensions belong to the same hierarchy generation as their receivers.
        XdModel.hierarchy.clear()
        XdModel.plugins.clear()
        registerEntityTypes()

        val parent = System.getProperty("exodus.tests.buildDirectory")?.let { Paths.get(it) }
            ?: Paths.get(System.getProperty("java.io.tmpdir"))
        val root = Files.createTempDirectory(parent.toRealPath(), "xodus-test")
        fixtureRoot = root
        try {
            databaseHome = root.toFile()
            val directory = openFixtureParent(root.parent).use { parentStream ->
                check(parentStream is SecureDirectoryStream<Path>) { "Secure directory streams are unsupported" }
                parentStream.newDirectoryStream(root.fileName, LinkOption.NOFOLLOW_LINKS).also {
                    fixtureDirectory = it
                }
            }
            checkDirectoryIdentity(root, directory)
            val token = UUID.randomUUID().toString().toByteArray()
            val options = setOf<OpenOption>(
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
            )
            directory.newByteChannel(root.fileSystem.getPath(FIXTURE_MARKER), options).use {
                Channels.newOutputStream(it).write(token)
            }
            fixtureToken = token
        } catch (t: Throwable) {
            retainFixture("Cannot establish fixture directory ownership", t)
        }
        openStore()
    }

    internal open fun openFixtureParent(parent: Path): DirectoryStream<Path> = Files.newDirectoryStream(parent)

    open fun registerEntityTypes() {
        XdModel.registerNodes(User, RootGroup, NestedGroup, Image, Contact, Team, Fellow)
    }

    @After
    fun tearDown() {
        val root = fixtureRoot ?: return
        checkLifecycle()
        closeStore()
        try {
            checkPublication()
            checkOwnedRoot(root)
            cleanUpDbDir(root)
            releaseFixtureDirectory()
        } catch (t: Throwable) {
            retainFixture("Cannot clean up fixture", t)
        }
        fixtureResources = null
        fixtureToken = null
        fixtureRoot = null
        typeListeners.clear()
        instanceListeners.clear()
    }

    fun openStore() {
        val root = checkNotNull(fixtureRoot)
        checkLifecycle()
        check(resourcesClosed) { "Fixture is already open at $root" }
        try {
            checkPublication()
            checkOwnedRoot(root)
            val pair = initializeStore(root.toFile())
            fixtureResources = pair
            resourcesClosed = false
            store = pair.first
            configureFixtureStore(pair.first)
        } catch (t: Throwable) {
            // Only a returned pair is owned. A partially published pair is not.
            suppressFailure(t, ::closeOwnedPair)
            retainFixture("Cannot open fixture", t)
        }
    }

    internal open fun configureFixtureStore(opened: TransientEntityStoreImpl) {
        initMetaData(XdModel.hierarchy, opened)
        opened.changesMultiplexer = TransientChangesMultiplexer()
    }

    protected open fun initializeStore(home: File): Pair<TransientEntityStoreImpl, YTDBDatabaseProvider> {
        val opened = StaticStoreContainer.init(home, "testDB")
        return opened to checkNotNull(StaticStoreContainer.dbProvider)
    }

    fun closeStore() {
        checkLifecycle()
        try {
            closeOwnedPair()
        } catch (t: Throwable) {
            retainFixture("Cannot confirm fixture closure", t)
        }
    }

    private fun closeOwnedPair() {
        if (resourcesClosed) return
        val (ownedStore, provider) = checkNotNull(fixtureResources)
        val eventsMultiplexer = ownedStore.changesMultiplexer
        if (eventsMultiplexer != null) {
            typeListeners.forEach {
                eventsMultiplexer.removeListener(it.first.entityType, it.second.asEntityListener())
            }
            instanceListeners.forEach {
                eventsMultiplexer.removeListener(it.first.entity, it.second.asEntityListener())
            }
        }
        ownedStore.close()
        provider.close()
        resourcesClosed = true
    }

    private fun retainFixture(message: String, cause: Throwable): Nothing {
        lifecycleFailure = cause
        suppressFailure(cause, ::releaseFixtureDirectory)
        throw IllegalStateException("$message. Fixture path: $fixtureRoot", cause)
    }

    private fun suppressFailure(cause: Throwable, action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            if (t !== cause) cause.addSuppressed(t)
        }
    }

    private fun releaseFixtureDirectory() {
        val directory = fixtureDirectory ?: return
        fixtureDirectory = null
        directory.close()
    }

    private fun checkLifecycle() {
        lifecycleFailure?.let {
            throw IllegalStateException("Fixture lifecycle failed. Fixture path: $fixtureRoot", it)
        }
    }

    private fun checkPublication() {
        fixtureResources?.let { (ownedStore, provider) ->
            check(StaticStoreContainer.dbProvider === provider && StaticStoreContainer.store === ownedStore) {
                "Fixture store or provider was replaced"
            }
        }
    }

    // Compare a live handle with the path, not a cached key or the marker alone.
    // Namespace changes during a fixture operation are outside the ownership contract.
    private fun checkDirectoryIdentity(root: Path, directory: SecureDirectoryStream<Path>) {
        val view = checkNotNull(directory.getFileAttributeView(BasicFileAttributeView::class.java))
        val held = view.readAttributes()
        val current = Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val key = held.fileKey()
        check(held.isDirectory && current.isDirectory && key != null && key == current.fileKey()) {
            "Cannot confirm original fixture directory identity"
        }
    }

    private fun checkOwnedRoot(root: Path) {
        val directory = checkNotNull(fixtureDirectory)
        checkDirectoryIdentity(root, directory)
        val marker = root.fileSystem.getPath(FIXTURE_MARKER)
        val token = checkNotNull(fixtureToken)
        val view = checkNotNull(directory.getFileAttributeView(
            marker, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS
        ))
        check(view.readAttributes().isRegularFile) { "Fixture marker is not a regular file" }
        val options = setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        directory.newByteChannel(marker, options).use { channel ->
            val bytes = Channels.newInputStream(channel).readNBytes(token.size + 1)
            check(token.contentEquals(bytes)) { "Fixture marker does not match" }
        }
    }

    protected fun createAsyncProcessor(): JobProcessor {
        return DelegatingJobProcessor(ThreadJobProcessorPool.getOrCreateJobProcessor("events"))
    }

    fun <T> transactional(
            readonly: Boolean = false,
            queryCancellingPolicy: QueryCancellingPolicy? = null,
            block: (TransientStoreSession) -> T
    ): T = store.transactional(readonly, false, queryCancellingPolicy, block)

    fun <XD : XdEntity> XdEntityType<XD>.onUpdate(mode: Where = SYNC_AFTER_FLUSH, action: (XD, XD) -> Unit): XdEntityListener<XD> {
        val listener = makeListener(mode, action)
        store.changesMultiplexer?.addListener(this, listener)
        typeListeners.add(this to listener)
        return listener
    }

    fun <XD : XdEntity> XD.onUpdate(mode: Where = SYNC_AFTER_FLUSH, action: (XD, XD) -> Unit): XdEntityListener<XD> {
        val listener = makeListener(mode, action)
        store.changesMultiplexer?.addListener(this, listener)
        instanceListeners.add(this to listener)
        return listener
    }

    private fun <XD : XdEntity> makeListener(mode: Where, action: (XD, XD) -> Unit): XdEntityListener<XD> {
        return when (mode) {
            SYNC_BEFORE_FLUSH_BEFORE_CONSTRAINTS -> object : XdEntityListener<XD> {
                override fun updatedSyncBeforeConstraints(old: XD, current: XD) = action(old, current)
            }
            SYNC_AFTER_FLUSH -> object : XdEntityListener<XD> {
                override fun updatedSync(old: XD, current: XD) = action(old, current)
            }
        }
    }

    fun <XD : XdEntity> assertQuery(query: XdQuery<XD>): IterableSubject = assertThat(query.toList())

    private fun cleanUpDbDir(root: Path) {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
                deleteVisitedPath(file)

            override fun visitFileFailed(file: Path, e: IOException): FileVisitResult =
                throw IOException("Cannot visit fixture path $file", e)

            override fun postVisitDirectory(dir: Path, e: IOException?): FileVisitResult {
                if (e != null) throw IOException("Cannot finish visiting fixture directory $dir", e)
                return deleteVisitedPath(dir)
            }

            private fun deleteVisitedPath(path: Path): FileVisitResult {
                try {
                    deleteFixturePath(path)
                } catch (e: IOException) {
                    throw IOException("Cannot delete fixture path $path", e)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    internal open fun deleteFixturePath(path: Path) = Files.delete(path)
}
