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
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

abstract class DBTest {
    companion object : KLogging()
    lateinit var databaseHome: File
    lateinit var store: TransientEntityStoreImpl
    private var fixtureProvider: YTDBDatabaseProvider? = null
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
        XdModel.hierarchy.clear()
        registerEntityTypes()

        val buildDir = System.getProperty("exodus.tests.buildDirectory")

        databaseHome = try {
            if (buildDir != null) {
                Files.createTempDirectory(Paths.get(buildDir), "xodus-test").toFile()
            } else {
                println("Build directory is not set !!!")
                Files.createTempDirectory("xodus-test").toFile()
            }
        } catch (e: IOException) {
            throw RuntimeException(e)
        }
        try {
            openStore()
        } catch (e: Throwable){
            logger.error("Failed to open the store", e)
        }
    }

    open fun registerEntityTypes() {
        XdModel.registerNodes(User, RootGroup, NestedGroup, Image, Contact, Team, Fellow)
    }

    @After
    fun tearDown() {
        val ownsProvider = fixtureProvider != null && fixtureProvider === StaticStoreContainer.dbProvider
        try {
            closeStore()
        } catch (t: Throwable) {
            if (::databaseHome.isInitialized) {
                throw IllegalStateException("Cannot confirm store and provider closure for $databaseHome", t)
            }
            throw t
        }
        check(ownsProvider) { "Cannot confirm store and provider closure for $databaseHome" }
        cleanUpDbDir()
    }

    fun openStore() {
        fixtureProvider = null
        store = StaticStoreContainer.init(databaseHome, "testDB")
        fixtureProvider = StaticStoreContainer.dbProvider
        initMetaData(XdModel.hierarchy, store)
        val changesMultiplexer = TransientChangesMultiplexer()
        store.changesMultiplexer = changesMultiplexer
    }

    fun closeStore() {
        val eventsMultiplexer = store.changesMultiplexer
        if (eventsMultiplexer != null) {
            typeListeners.forEach {
                eventsMultiplexer.removeListener(it.first.entityType, it.second.asEntityListener())
            }
            instanceListeners.forEach {
                eventsMultiplexer.removeListener(it.first.entity, it.second.asEntityListener())
            }
        }
        store.close()
        StaticStoreContainer.dbProvider?.close()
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

    private fun cleanUpDbDir() {
        Files.walkFileTree(databaseHome.toPath(), object : SimpleFileVisitor<Path>() {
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
                    Files.deleteIfExists(path)
                } catch (e: IOException) {
                    throw IOException("Cannot delete fixture path $path", e)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }
}
