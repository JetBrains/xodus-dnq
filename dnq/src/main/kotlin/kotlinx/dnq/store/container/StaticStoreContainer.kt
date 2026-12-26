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
package kotlinx.dnq.store.container

import YouTrackDBFactory
import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.YouTrackDB
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfigBuilder
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import jetbrains.exodus.database.TransientEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProviderImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import kotlinx.dnq.XdModel
import kotlinx.dnq.migration.DiskStartupAssurances
import kotlinx.dnq.migration.DiskStartupMode
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.ScalarMigrationRunner
import kotlinx.dnq.migration.ScalarMigrationScripts
import kotlinx.dnq.migration.withDiskMigrationTarget
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.util.initMigratedMetaData
import java.io.Closeable
import java.io.File
import java.nio.file.Path

object StaticStoreContainer : StoreContainer {
    private var _store: TransientEntityStore? = null
    var dbProvider: YTDBDatabaseProvider? = null
    var db: YouTrackDB? = null
    private val initializingMigratedStore = ThreadLocal<TransientEntityStoreImpl>()

    override var store: TransientEntityStore
        get() {
            return _store ?: initializingMigratedStore.get()
                ?: throw IllegalStateException("Transient store is not initialized")
        }
        set(value) {
            this._store = value
        }

    fun init(
        dbFolder: File,
        entityStoreName: String,
        databaseType: DatabaseType = DatabaseType.MEMORY,
        configure: YouTrackDBConfigBuilder.() -> Unit = {}
    ): TransientEntityStoreImpl {
        val params = YTDBDatabaseParams.builder()
            .withAppUser("admin", "admin")
            .withDatabaseType(databaseType)
            .withDatabasePath(dbFolder.absolutePath)
            .withDatabaseName("memory")
            .withConfigBuilder(configure)
            .build()
        //TODO use dbFolder
        db = YouTrackDBFactory.createEmbedded(params)

        dbProvider = YTDBDatabaseProviderImpl(params, db!! as YouTrackDBImpl)
        val store = createTransientEntityStore(dbProvider!!, entityStoreName)
        this.store = store
        return store
    }

    /**
     * Starts DNQ against one exact embedded DISK database and runs [services] only after persisted
     * migration readiness and successful DNQ runtime initialization. The store is closed and
     * unpublished when [services] returns or throws; stop services before leaving the block.
     *
     * This opt-in startup has automatic application indexing disabled. A supported native
     * composite is built on a new store or during explicit [DiskStartupMode.PREPARE_NATIVE_LINK_INDEX].
     * Preparation requires an initialized existing store and verifies physical index contents before
     * services. [DiskStartupMode.PREPARE_NATIVE_LINK_INDEX_AFTER_SCRIPTS] additionally allows ordinary
     * scripts to edit the scope field and assign the optional link before building a missing native
     * index. A first assignment can create the link in that transaction. Completed scripts stay committed if
     * the build fails. [DiskStartupMode.OPEN_EXISTING] never provisions the index.
     * The indexed scalar must already exist. Complete model registration first and
     * keep it stable. Entity-type initializers must not publish the store or start services.
     * The launcher must keep [assurances] true
     * through startup and must not initialize this container concurrently or recursively.
     */
    fun <T> withMigratedDiskStore(
        baseDirectory: Path,
        databaseName: String,
        user: String,
        password: String,
        mode: DiskStartupMode,
        assurances: DiskStartupAssurances,
        scripts: List<MigrationScript> = emptyList(),
        services: (TransientEntityStoreImpl) -> T,
    ): T {
        check(_store == null && dbProvider == null && db == null && initializingMigratedStore.get() == null) {
            "XD-1293: static DNQ container is already in use"
        }
        val catalog = ScalarMigrationScripts(scripts)
        val capture = XdModel.captureMigrationDeclarations()
        val runner = ScalarMigrationRunner(capture, catalog, mode)
        return withDiskMigrationTarget(baseDirectory, databaseName, user, password, mode, assurances) { target ->
            runner.prepareForRuntime(target)
            val provider = target.openVerifiedRuntimeProvider()
            Closeable(provider::close).use {
                val runtime = createTransientEntityStore(provider, databaseName)
                Closeable(runtime::close).use {
                    runner.admitNativeLookup(runtime.persistentStore as YTDBPersistentEntityStore)
                    // Entity-type initialization can use the normal store on this thread only.
                    initializingMigratedStore.set(runtime)
                    try {
                        initMigratedMetaData(XdModel.hierarchy, runtime, runner.runtimeDeclarations)
                    } finally {
                        initializingMigratedStore.remove()
                    }

                    dbProvider = provider
                    _store = runtime
                    try {
                        services(runtime)
                    } finally {
                        _store = null
                        dbProvider = null
                    }
                }
            }
        }
    }

}
