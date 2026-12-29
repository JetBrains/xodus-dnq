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
    val sourcePath = source.directory.toRealPath()
    val targetBase = target.directory.toRealPath()
    val targetPath = targetBase.resolve(target.databaseName).normalize()
    val blobVault = sourcePath.resolve("blobs")
    val inputs = if (Files.exists(blobVault, LinkOption.NOFOLLOW_LINKS)) listOf(sourcePath, blobVault.toRealPath())
        else listOf(sourcePath)
    require(inputs.none { it.startsWith(targetPath) || targetPath.startsWith(it) }) {
        "Xodus source, blob vault and target paths must not overlap"
    }
    return withXodusSource(source, mapPropertyName) { adapter ->
        importFreshDisk(adapter, target, scripts, options)
    }
}

/** Source-only advisory report; it never creates or grants access to a destination. */
fun preflightXodus(
    source: XodusSource,
    options: XodusImportOptions = XodusImportOptions(),
    mapPropertyName: (String) -> String = { it },
): ImportPreflightReport = withXodusSource(source, mapPropertyName) { adapter ->
    preflightFreshImport(adapter, options)
}

private fun <T> withXodusSource(
    source: XodusSource,
    mapPropertyName: (String) -> String,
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
    val resources = MigrationResources()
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
        })) { it.close() }
        val transaction = environment.beginReadonlyTransaction()
        try {
            require(environment.storeExists("${source.storeName}.entity.types", transaction)) {
                "Xodus named store is absent: ${source.storeName}"
            }
        } finally {
            transaction.abort()
        }
        val store = resources.own(PersistentEntityStores.newInstance(environment, source.storeName)) { it.close() }
        store.withReadonlyTx { tx ->
            require(tx.entityTypes.isNotEmpty()) { "Xodus named store has no entity types: ${source.storeName}" }
        }
        result = action(XodusToOrientDataMigrator(store, mapPropertyName))
    } catch (problem: Throwable) {
        failure = problem
    }
    resources.release(failure)?.let {
        val completed = result as? FreshImportReport
        if (failure == null && completed?.baselineCommitted == true) throw XodusImportReleaseException(completed, it)
        throw it
    }
    @Suppress("UNCHECKED_CAST")
    return result as T
}
