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

import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.shaded.exodus.entitystore.PersistentEntityStores
import jetbrains.shaded.exodus.env.EnvironmentUtil.Companion.newEnvironmentConfig
import jetbrains.shaded.exodus.env.Environments
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Copies a Xodus directory to a fresh, dedicated [target] supplied by the caller.
 * You must keep the stores at separate locations and ensure exclusive access through copy and checks.
 * The launcher does not delete the source or close the target provider.
 * Xodus startup repair can truncate or remove source log files.
 *
 * Only confirmed absence returns [TypedMigrationLaunchResult.NoSource]. Discovery or open failure
 * throws. If Xodus logs exist, discovery rejects a path that conversion to a file would change.
 * A found store with no entity types is refused. Metadata preflight precedes target preparation.
 * [mappings] defaults to identity. By default an unavailable source blob fails the copy or check.
 * [allowSourceBlobOpenFailure] lets only eligible source stream open failures count as skips.
 * [checkNonBlob] defaults to true. If [checkBlobs] is omitted, it follows [checkNonBlob].
 *
 * A result is returned only after successful release of the resources the launcher owns.
 * Interruption is a failure. A late failure can leave committed batches. Do not retry on that target.
 *
 * @param storeName Xodus entity store to open.
 * @param entitiesPerTransaction Positive batch size for entity and link passes. Defaults to 10.
 * @param cipherKey Source encryption key. Defaults to null for an unencrypted source.
 * @param cipherIV Source encryption initialization vector when a key is supplied. Defaults to 0.
 * @param memoryUsagePercentage Percentage of the maximum Java heap used to size the Xodus log cache. Defaults to 10.
 */
@JvmOverloads
fun launchTypedMigration(
    sourceDirectory: Path,
    storeName: String,
    target: YTDBDatabaseProvider,
    mappings: TypedMigrationMappings = TypedMigrationMappings(),
    entitiesPerTransaction: Int = 10,
    allowSourceBlobOpenFailure: Boolean = false,
    checkNonBlob: Boolean = true,
    checkBlobs: Boolean = checkNonBlob,
    cipherKey: String? = null,
    cipherIV: Long = 0,
    memoryUsagePercentage: Int = 10
): TypedMigrationLaunchResult = try {
    val sourceFile = typedLaunchStep("source discovery") {
        val directory = sourceDirectory.toAbsolutePath()
        if (!hasXodusLogs(directory)) return@typedLaunchStep null
        directory.toFile().also {
            checkTypedCopy(it.toPath() == directory, "Xodus directory path cannot be represented without loss")
        }
    }
    if (sourceFile == null) {
        TypedMigrationLaunchResult.NoSource
    } else {
        withTypedLaunchSource(openEnvironment = {
            Environments.newInstance(sourceFile, newEnvironmentConfig {
                isLogProceedDataRestoredAtAnyCost = true
                isGcEnabled = false
                if (cipherKey != null) {
                    setCipherId("jetbrains.exodus.crypto.streamciphers.JBChaChaStreamCipherProvider")
                    setCipherKey(cipherKey)
                    cipherBasicIV = cipherIV
                } else {
                    checkTypedCopy(this.cipherKey == null, "Default Xodus configuration requires a cipher key")
                }
                this.memoryUsagePercentage = memoryUsagePercentage
            })
        }, openStore = { PersistentEntityStores.newInstance(it, storeName) }) { source ->
            typedLaunchStep("source store validation") {
                source.withTypedSourceRead {
                    checkTypedCopy(it.entityTypes.isNotEmpty(), "Xodus database contains zero entity types")
                }
            }
            val copy = typedLaunchStep("copy", projected = true) {
                copyTypedMigration(source, target, mappings, entitiesPerTransaction, allowSourceBlobOpenFailure)
            }
            val checks = typedLaunchStep("verification", projected = true) {
                checkTypedMigration(copy, checkNonBlob, checkBlobs)
            }
            TypedMigrationLaunchResult.Migrated(
                copy.copiedEntities, copy.copiedProperties, copy.copiedLinks, copy.copiedBlobs,
                copy.skippedSourceBlobs, checks
            )
        }
    }
} catch (failure: Throwable) {
    throw safeTypedMigrationFailure(failure)
}

private fun hasXodusLogs(directory: Path): Boolean {
    val listing = try {
        Files.newDirectoryStream(directory) { it.fileName.toString().endsWith(".xd", ignoreCase = true) }
    } catch (_: NoSuchFileException) {
        // NOFOLLOW_LINKS stops the ascent at a dangling link instead of treating it as absent.
        var parent: Path? = directory
        while (parent != null && Files.notExists(parent, NOFOLLOW_LINKS)) parent = parent.parent
        checkTypedCopy(parent != null && parent != directory &&
                Files.readAttributes(parent, BasicFileAttributes::class.java).isDirectory,
            "Cannot confirm absence of Xodus directory")
        return false
    }
    return listing.use {
        val log = it.firstOrNull() ?: return false
        checkTypedCopy(Files.readAttributes(log, BasicFileAttributes::class.java).isRegularFile,
            "Xodus log entry is not a regular file")
        true
    }
}

/** Detached outcome of a directory migration. Failures throw instead of returning an outcome. */
sealed interface TypedMigrationLaunchResult {
    /** The directory was absent or contained no Xodus logs. The target was not accessed. */
    data object NoSource : TypedMigrationLaunchResult

    /** Copy counts and check outcomes. A skip in either phase rules out complete verification. */
    data class Migrated(
        val copiedEntities: Long,
        val copiedProperties: Long,
        val copiedLinks: Long,
        val copiedBlobs: Long,
        val skippedSourceBlobs: Long,
        val checks: TypedCheckResult
    ) : TypedMigrationLaunchResult
}
