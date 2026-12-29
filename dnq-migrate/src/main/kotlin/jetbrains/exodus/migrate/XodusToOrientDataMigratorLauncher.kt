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

import jetbrains.shaded.exodus.entitystore.PersistentEntityStores
import jetbrains.shaded.exodus.env.EnvironmentUtil.Companion.newEnvironmentConfig
import jetbrains.shaded.exodus.env.Environments
import kotlinx.dnq.migration.FreshImportOptions
import kotlinx.dnq.migration.FreshImportReport
import kotlinx.dnq.migration.ImportPreflightReport
import kotlinx.dnq.migration.Migration
import kotlinx.dnq.migration.importFreshDisk
import kotlinx.dnq.migration.preflightFreshImport
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

typealias FreshDiskTarget = kotlinx.dnq.migration.FreshDiskTarget
typealias XodusImportOptions = FreshImportOptions

/** Open a quiescent working snapshot; opening Xodus can alter even a preflight snapshot. */
data class XodusSource(
    val directory: Path,
    val storeName: String,
    val proceedDataRestoreAtAnyCost: Boolean = true,
    val cipherKey: String? = null,
    val cipherIV: Long = 0,
    val memoryUsagePercentage: Int = 50,
) {
    override fun toString(): String = "XodusSource(directory=$directory, storeName=$storeName)"
}

/** Copy and baseline committed, but releasing the source failed. Reopen, do not reimport. */
class XodusImportReleaseException(val report: FreshImportReport, cause: Throwable) :
    IllegalStateException("Xodus import baseline committed but source release failed", cause)

/** The application must register its model before invoking either operation. */
fun importXodus(
    source: XodusSource,
    target: FreshDiskTarget,
    scripts: List<Migration> = emptyList(),
    options: XodusImportOptions = XodusImportOptions(),
    mapPropertyName: (String) -> String = { it },
): FreshImportReport {
    requireLosslessSourcePath(source.directory)
    requireSeparateImportPaths(source, target)
    return withXodusSource(source, mapPropertyName, allowSourceBlobOpenFailure = options.allowSourceBlobOpenFailure) { adapter ->
        importFreshDisk(adapter, target, scripts, options)
    }
}

/** Typed mappings are applied by the same schema-first importer; no target provider is borrowed. */
fun importXodus(
    source: XodusSource,
    target: FreshDiskTarget,
    mappings: TypedMigrationMappings,
    scripts: List<Migration> = emptyList(),
    options: XodusImportOptions = XodusImportOptions(),
): FreshImportReport = typedImportBoundary {
    importTypedXodus(source, target, mappings, scripts, options)
}

private fun importTypedXodus(
    source: XodusSource,
    target: FreshDiskTarget,
    mappings: TypedMigrationMappings,
    scripts: List<Migration>,
    options: XodusImportOptions,
): FreshImportReport {
    requireLosslessSourcePath(source.directory)
    requireSeparateImportPaths(source, target)
    return withXodusSource(source, { it }, mappings, options.allowSourceBlobOpenFailure) { adapter ->
        importFreshDisk(adapter, target, scripts, options)
    }
}

/** Unlike strict [importXodus], proven absence returns null without touching the target. */
fun importXodusIfPresent(
    source: XodusSource,
    target: FreshDiskTarget,
    mappings: TypedMigrationMappings,
    scripts: List<Migration> = emptyList(),
    options: XodusImportOptions = XodusImportOptions(),
): FreshImportReport? = typedImportBoundary {
    requireLosslessSourcePath(source.directory)
    if (!hasXodusSourceLogs(source.directory)) null
    else importTypedXodus(source, target, mappings, scripts, options)
}

private fun requireSeparateImportPaths(source: XodusSource, target: FreshDiskTarget) {
    val sourcePath = source.directory.toRealPath()
    requireLosslessSourcePath(sourcePath)
    val targetBase = target.directory.toRealPath()
    val targetPath = targetBase.resolve(target.databaseName).normalize()
    val blobVault = sourcePath.resolve("blobs")
    val inputs = if (Files.exists(blobVault, LinkOption.NOFOLLOW_LINKS)) listOf(sourcePath, blobVault.toRealPath())
        else listOf(sourcePath)
    require(inputs.none { it.startsWith(targetPath) || targetPath.startsWith(it) }) {
        "Xodus source, blob vault and target paths must not overlap"
    }
}

private fun requireLosslessSourcePath(directory: Path) {
    val absolute = directory.toAbsolutePath()
    require(absolute.toFile().toPath() == absolute) { "Xodus source path cannot be represented without loss" }
}

private fun hasXodusSourceLogs(directory: Path): Boolean {
    if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return false
    require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) { "Xodus source is not a directory" }
    return Files.newDirectoryStream(directory) { it.fileName.toString().endsWith(".xd", ignoreCase = true) }.use { logs ->
        logs.any {
            require(Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS)) { "Xodus log is not a regular file" }
            true
        }
    }
}

/** Source-only advisory report; it never creates or grants access to a destination. */
fun preflightXodus(
    source: XodusSource,
    options: XodusImportOptions = XodusImportOptions(),
    mapPropertyName: (String) -> String = { it },
): ImportPreflightReport = withXodusSource(source, mapPropertyName,
    allowSourceBlobOpenFailure = options.allowSourceBlobOpenFailure) { adapter ->
    preflightFreshImport(adapter, options)
}

/** Typed preflight is advisory, uses the same source projection, and opens no target. */
fun preflightXodus(
    source: XodusSource,
    mappings: TypedMigrationMappings,
    options: XodusImportOptions = XodusImportOptions(),
): ImportPreflightReport = typedImportBoundary {
    requireLosslessSourcePath(source.directory)
    withXodusSource(source, { it }, mappings, options.allowSourceBlobOpenFailure) { adapter ->
        preflightFreshImport(adapter, options)
    }
}

private fun <T> withXodusSource(
    source: XodusSource,
    mapPropertyName: (String) -> String,
    mappings: TypedMigrationMappings? = null,
    allowSourceBlobOpenFailure: Boolean = false,
    action: (XodusToOrientDataMigrator) -> T,
): T {
    require(source.storeName.isNotBlank()) { "Xodus store name must not be blank" }
    require(Files.isDirectory(source.directory, LinkOption.NOFOLLOW_LINKS)) {
        "Xodus source directory is absent or not a directory: ${source.directory}"
    }
    // Reject absent environments before Environments.newInstance can create one.
    Files.newDirectoryStream(source.directory).use { files ->
        require(files.any {
            it.fileName.toString().endsWith(".xd", ignoreCase = true) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS)
        }) {
            "Xodus source directory contains no environment log: ${source.directory}"
        }
    }
    requireLosslessSourcePath(source.directory.toRealPath())
    val resources = MigrationResources(mappings != null)
    var failure: Throwable? = null
    var result: T? = null
    try {
        val environment = resources.own(Environments.newInstance(source.directory.toString(), newEnvironmentConfig {
            isLogProceedDataRestoredAtAnyCost = source.proceedDataRestoreAtAnyCost
            isGcEnabled = false
            if (source.cipherKey != null) {
                setCipherId("jetbrains.exodus.crypto.streamciphers.JBChaChaStreamCipherProvider")
                setCipherKey(source.cipherKey)
                cipherBasicIV = source.cipherIV
            } else {
                require(cipherKey == null) { "Unexpected Xodus cipher key in environment defaults" }
            }
            memoryUsagePercentage = source.memoryUsagePercentage
        }), "source environment close") { it.close() }
        val transaction = environment.beginReadonlyTransaction()
        withMigrationRelease(transaction::abort) {
            require(environment.storeExists("${source.storeName}.entity.types", transaction)) {
                "Xodus named store is absent: ${source.storeName}"
            }
        }
        val store = resources.own(PersistentEntityStores.newInstance(environment, source.storeName),
            "source store close") { it.close() }
        store.withReadonlyTx { tx ->
            require(tx.entityTypes.isNotEmpty()) { "Xodus named store has no entity types: ${source.storeName}" }
        }
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Xodus import interrupted")
        result = action(XodusToOrientDataMigrator(store, mapPropertyName,
            mappings = mappings, allowSourceBlobOpenFailure = allowSourceBlobOpenFailure))
    } catch (problem: Throwable) {
        failure = problem
    }
    val releaseFailure = resources.release(failure)
    val completed = result as? FreshImportReport
    if (releaseFailure != null) {
        if (failure == null && completed?.baselineCommitted == true)
            throw XodusImportReleaseException(completed, releaseFailure)
        throw releaseFailure
    }
    if (Thread.currentThread().isInterrupted) {
        val interruption = InterruptedException("Xodus import interrupted after source release")
        if (completed?.baselineCommitted == true) throw XodusImportReleaseException(completed, interruption)
        throw interruption
    }
    @Suppress("UNCHECKED_CAST")
    return result as T
}
