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
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import kotlinx.dnq.XdModel
import kotlinx.dnq.migration.DiskMigrationTarget
import kotlinx.dnq.migration.DiskStartupAssurances
import kotlinx.dnq.migration.DiskStartupMode
import kotlinx.dnq.migration.Migration
import kotlinx.dnq.migration.MigrationCleanupPolicy
import kotlinx.dnq.migration.MigrationRecovery
import kotlinx.dnq.migration.ScalarMigrationRunner
import kotlinx.dnq.migration.ScalarMigrationScripts
import kotlinx.dnq.migration.recoveryAfter
import kotlinx.dnq.migration.withDiskMigrationTarget
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.util.initMetaData
import java.io.Closeable
import java.io.File
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock

object StaticStoreContainer : StoreContainer {
    private var _store: TransientEntityStore? = null
    var dbProvider: YTDBDatabaseProvider? = null
    var db: YouTrackDB? = null
    private val initializingMigratedStore = ThreadLocal<TransientEntityStoreImpl>()
    private val startup = ReentrantLock()

    internal fun <T> withStartupCustody(requireIdle: Boolean = true, operation: () -> T): T {
        check(!startup.isHeldByCurrentThread && startup.tryLock()) { "XD-1293: static DNQ startup is already in progress" }
        try {
            if (requireIdle) check(_store == null && dbProvider == null && db == null && initializingMigratedStore.get() == null) {
                "XD-1293: static DNQ container is already in use"
            }
            return operation()
        } finally {
            startup.unlock()
        }
    }

    override var store: TransientEntityStore
        get() {
            return _store ?: initializingMigratedStore.get()
                ?: throw IllegalStateException("Transient store is not initialized")
        }
        set(value) {
            this._store = value
        }

    /**
     * Register the complete model before opening the store. Call [kotlinx.dnq.util.initMetaData]
     * with that same hierarchy before use. This launcher creates missing schema, but never
     * authorizes removal of obsolete indexes or classes. Use [withMigratedDiskStore] for upgrades
     * that require scripts or retirement. The `dnq.skipSchemaApplication` switch is not accepted
     * for DISK startup: it cannot establish migration readiness. The caller owns the returned store
     * and its provider.
     */
    fun init(
        dbFolder: File,
        entityStoreName: String,
        databaseType: DatabaseType = DatabaseType.MEMORY,
        configure: YouTrackDBConfigBuilder.() -> Unit = {}
    ): TransientEntityStoreImpl = withStartupCustody(requireIdle = false) {
        check(databaseType != DatabaseType.DISK || !java.lang.Boolean.getBoolean("dnq.skipSchemaApplication")) {
            "XD-1293: dnq.skipSchemaApplication cannot bypass DISK startup readiness in StaticStoreContainer.init"
        }
        val params = YTDBDatabaseParams.builder()
            .withAppUser("admin", "admin")
            .withDatabaseType(databaseType)
            .withDatabasePath(dbFolder.absolutePath)
            .withDatabaseName("memory")
            .withConfigBuilder(configure)
            .withSkipSchemaApplication(true)
            .build()
        val capture = XdModel.captureMigrationDeclarations()
        val runner = ScalarMigrationRunner(
            capture, ScalarMigrationScripts(emptyList()), DiskStartupMode.CREATE_OR_MIGRATE,
            autoIndex = params.autoIndexSimpleProperties, allowRetirement = false,
        )
        val manager = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
        try {
            val name = params.databaseName
            val mode = if (manager.exists(name)) DiskStartupMode.MIGRATE_EXISTING else {
                manager.create(name, databaseType, params.youTrackDBConfig, params.appUser.name, params.appUser.password, "admin")
                DiskStartupMode.CREATE_ONLY
            }
            val target = DiskMigrationTarget(manager, params, mode)
            runner.prepareForRuntime(target)
            val provider = target.openVerifiedRuntimeProvider()
            val runtime = PreparedEntityStore(capture).attachStore(provider, entityStoreName, runner.linkLabels)
            (runtime.modelMetaData as YTDBModelMetaData).allowDynamicAssociations = true
            runner.admitNativeLookup(runtime.persistentStore as YTDBPersistentEntityStore)
            db = manager
            dbProvider = provider
            store = runtime
            runtime
        } catch (failure: Throwable) {
            try {
                manager.close()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
    }

    /**
     * Starts DNQ against one exact embedded DISK database and runs [services] only after persisted
     * migration readiness and successful DNQ runtime initialization. The store is closed and
     * unpublished when [services] returns or throws; stop services before leaving the block.
     *
     * [DiskStartupMode.CREATE_OR_MIGRATE] creates a baseline only if the database is absent;
     * existing targets require initialized history and follow [DiskStartupMode.MIGRATE_EXISTING].
     * [DiskStartupMode.OPEN_EXISTING] does not add entity classes or change application indexes. Use
     * [DiskStartupMode.MIGRATE_EXISTING] to add new classes, remove obsolete application indexes before scripts
     * and build missing ones after commit. Migration removes unused declarations and empty
     * classes, not stored values or edges, unless [MigrationCleanupPolicy.purgeObsoleteData]
     * is explicitly enabled. Protect client-owned fields through [cleanup] on every launch.
     * Both modes can install a new relationship without pending scripts.
     * Migration authors must backfill untouched rows when tightening requirements.
     * A failed index build does not roll back completed scripts or earlier index builds.
     *
     * Supply [scripts] as named [Migration] objects, lambda scripts, or both. Pending scripts
     * run by ascending [Migration.ordinal] (default 1000), in list order for ties. Only
     * [Migration.id] determines completion. Fresh stores mark the supplied IDs complete without running them.
     *
     * After admission of the DISK target, [onStartupFailure] receives recovery guidance and the
     * original failure before it is rethrown. Default: log the guidance. The callback must not
     * reopen the target. Admission errors and failures in [services] are not migration failures.
     *
     * Register the complete model first and keep it stable. Entity-type initializers must not
     * publish the store or start services.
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
        scripts: List<Migration> = emptyList(),
        cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
        autoIndexSimpleProperties: Boolean = YTDBDatabaseParams.defaultAutoIndexSimpleProperties,
        onStartupFailure: (MigrationRecovery, Throwable) -> Unit = { recovery, _ ->
            org.slf4j.LoggerFactory.getLogger(StaticStoreContainer::class.java)
                .warn("DNQ startup failed: {}. {}", recovery, recovery.guidance)
        },
        services: (TransientEntityStoreImpl) -> T,
    ): T = withStartupCustody {
        val catalog = ScalarMigrationScripts(scripts)
        val capture = XdModel.captureMigrationDeclarations()
        val runner = ScalarMigrationRunner(capture, catalog, mode, cleanup, autoIndex = autoIndexSimpleProperties)
        withDiskMigrationTarget(baseDirectory, databaseName, user, password, mode, assurances) { target ->
            var published = false
            try {
                runner.prepareForRuntime(target)
                target.recovery = MigrationRecovery.RUNTIME_INITIALIZATION_FAILED
                val provider = target.openVerifiedRuntimeProvider()
                Closeable(provider::close).use {
                    val runtime = PreparedEntityStore(capture).attachStore(provider, databaseName, runner.linkLabels)
                    Closeable(runtime::close).use {
                        runner.admitNativeLookup(runtime.persistentStore as YTDBPersistentEntityStore)
                        // Entity-type initialization can use the normal store on this thread only.
                        initializingMigratedStore.set(runtime)
                        try {
                            initMetaData(XdModel.hierarchy, runtime)
                        } finally {
                            initializingMigratedStore.remove()
                        }

                        dbProvider = provider
                        _store = runtime
                        published = true
                        try {
                            services(runtime)
                        } finally {
                            _store = null
                            dbProvider = null
                        }
                    }
                }
            } catch (failure: Throwable) {
                if (!published) try {
                    onStartupFailure(target.recoveryAfter(failure), failure)
                } catch (reportingFailure: Throwable) {
                    if (reportingFailure !== failure) failure.addSuppressed(reportingFailure)
                }
                throw failure
            }
        }
    }

}
