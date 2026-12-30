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
package kotlinx.dnq.migration

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfigBuilder
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProviderImpl
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

enum class DiskStartupMode {
    CREATE_ONLY,
    /** Allow transactional migrations, but never provision a missing application index. */
    OPEN_EXISTING,
    /** Authorize class and index changes, declaration cleanup and explicitly requested erasure. */
    MIGRATE_EXISTING,
    /** Create a fresh baseline only on proven absence; otherwise require initialized history. */
    CREATE_OR_MIGRATE;

    internal val canMigrate get() = this == MIGRATE_EXISTING || this == CREATE_OR_MIGRATE
}

/**
 * Normal migration preserves stored values and edges and refuses to discard populated types.
 * [purgeObsoleteData] explicitly authorizes deleting obsolete values, relationships and records
 * after pending scripts on an authorized migration of an existing database. This includes undeclared data
 * retained by earlier migrations. It does not securely erase storage pages.
 *
 * [isClientProperty] protects extensions by declaring class and stored field name. Supply the
 * same ownership policy on every open. It must not depend on database contents.
 */
class MigrationCleanupPolicy(
    val removeObsoleteScalarDeclarations: Boolean = true,
    val purgeObsoleteData: Boolean = false,
    val isClientProperty: (owner: String, name: String) -> Boolean = { _, _ -> false },
)

/**
 * Deployment prerequisites, not properties that can be inferred by opening or scanning the store.
 * The launcher holds exclusive custody of the canonical base, its private manager and the named
 * DISK target (no aliases, other bindings, competing access or open callbacks) until readiness.
 * Access and storage assurances apply to the supplied credentials and this exact target.
 */
data class DiskStartupAssurances(
    val exclusiveTarget: Boolean,
    val unfilteredAdminAccess: Boolean,
    val safelyDecodableStorage: Boolean,
)

internal class DiskMigrationTarget internal constructor(
    private val manager: YouTrackDBImpl,
    private val params: YTDBDatabaseParams,
    val mode: DiskStartupMode,
) {
    val exclusivelyCreated: Boolean get() = mode == DiskStartupMode.CREATE_ONLY
    val description: String get() = "XD-1293 $mode ${params.databasePath}/${params.databaseName}"

    // Ephemeral evidence for the launcher, never used to decide whether to run a script.
    var recovery = if (exclusivelyCreated) MigrationRecovery.FRESH_INCOMPLETE else MigrationRecovery.PREPARATION_FAILED
    var writeOutcome = WriteOutcome.UNKNOWN

    /** Only the runner's verified startup path may attach the runtime. The scope owns the manager. */
    fun openVerifiedRuntimeProvider() = YTDBDatabaseProviderImpl.attachVerifiedStore(params, manager)

    /** A private, named native session, not a provider, pooled session or inherited transaction. */
    fun <T> withSession(block: (DatabaseSessionEmbedded) -> T): T =
        manager.open(params.databaseName, params.appUser.name, params.appUser.password, params.youTrackDBConfig).use { session ->
            check(session.activeTransactionOrNull == null) {
                "$description: inherited transaction"
            }
            block(session)
        }
}

/**
 * Runs only inside the caller's launcher custody. No manager, provider or service is published by
 * this boundary; [block] must not retain the target or any native handle. A failed initialization
 * does not delete the database. OPEN_EXISTING is not proof of XD-1293 origin or readiness.
 */
internal fun <T> withDiskMigrationTarget(
    baseDirectory: Path,
    name: String,
    user: String,
    password: String,
    mode: DiskStartupMode,
    assurances: DiskStartupAssurances,
    configure: YouTrackDBConfigBuilder.() -> Unit = {},
    block: (DiskMigrationTarget) -> T,
): T {
    val request = "XD-1293 $mode $baseDirectory/$name"
    check(assurances.exclusiveTarget && assurances.unfilteredAdminAccess && assurances.safelyDecodableStorage) {
        "$request requires launcher exclusivity, unfiltered admin access and safely decodable storage"
    }
    require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) { "$request is not a plain database name" }
    // The launcher supplies an existing base. Anchor the engine and filesystem checks to the same
    // real base, and never let a symlink or an unrelated directory be treated as a fresh creation.
    val base = baseDirectory.toRealPath()
    require(Files.isDirectory(base)) { "$request requires an existing base directory" }
    require(Path.of(base.toString()) == base) { "Database base path cannot be represented without loss" }
    val path = base.resolve(name)
    val attributes = path.attributesOrNull()
    val create = attributes == null && (mode == DiskStartupMode.CREATE_ONLY || mode == DiskStartupMode.CREATE_OR_MIGRATE)
    if (!create) {
        check(mode != DiskStartupMode.CREATE_ONLY) { "$request: target already exists" }
        check(attributes?.isDirectory == true && path.toRealPath() == path) {
            "$request: exact DISK target is absent or not a real directory"
        }
    }

    val params = YTDBDatabaseParams.builder().withDatabasePath(base.toString()).withDatabaseName(name)
        .withDatabaseType(DatabaseType.DISK).withAppUser(user, password).withCallFsync(true)
        .withAutoIndexSimpleProperties(false).withSkipSchemaApplication(true).withCloseDatabaseInDbProvider(false)
        .withConfigBuilder(configure)
        .build()
    return (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        if (create) {
            check(!manager.exists(name)) { "$request: database name is already bound" }
            // A successful explicit create plus the newly materialized exact directory under
            // launcher exclusion is creation evidence. Never use createIfNotExists here.
            manager.create(name, DatabaseType.DISK, params.youTrackDBConfig, user, password, "admin")
            check(path.attributesOrNull()?.isDirectory == true && path.toRealPath() == path) {
                "$request: engine did not create the exact DISK directory"
            }
        } else {
            check(manager.exists(name)) { "$request: existing directory is not a database" }
        }
        val effectiveMode = when {
            create -> DiskStartupMode.CREATE_ONLY
            mode == DiskStartupMode.CREATE_OR_MIGRATE -> DiskStartupMode.MIGRATE_EXISTING
            else -> mode
        }
        block(DiskMigrationTarget(manager, params, effectiveMode))
    }
}

/** This scope alone grants fresh import authority: it neither accepts an opened target nor retries. */
internal fun <T> withFreshDiskImportTarget(
    request: FreshDiskTarget, configure: YouTrackDBConfigBuilder.() -> Unit, import: (DiskMigrationTarget) -> T,
): T = withDiskMigrationTarget(request.directory, request.databaseName, request.user, request.password,
    DiskStartupMode.CREATE_ONLY, request.assurances, configure, import)

private fun Path.attributesOrNull(): BasicFileAttributes? = try {
    Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}
