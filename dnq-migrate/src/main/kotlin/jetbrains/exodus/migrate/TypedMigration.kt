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
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore

/**
 * Copies from an open [source] to a fresh, dedicated [target] at a separate location.
 * Keep both stores open and exclusive to this operation and any subsequent checks.
 * You own both stores. This operation does not close either one.
 *
 * [mappings] defaults to identity. Source metadata and rules are checked before target preparation or writes.
 * With [allowSourceBlobOpenFailure], an absent source blob stream or ordinary I/O failure during
 * source open can qualify for a skip. Interruption and unexpected exceptions are fatal.
 * Other failures stop copy. A late failure can leave committed batches. Do not retry on a partial target.
 *
 * @param entitiesPerTransaction Positive batch size for entity and link passes. Defaults to 10.
 */
@JvmOverloads
fun copyTypedMigration(
    source: PersistentEntityStore,
    target: YTDBDatabaseProvider,
    mappings: TypedMigrationMappings = TypedMigrationMappings(),
    entitiesPerTransaction: Int = 10,
    allowSourceBlobOpenFailure: Boolean = false
): TypedCopyResult =
    TypedCopyResult.copy(source, target, mappings, entitiesPerTransaction, allowSourceBlobOpenFailure)

/**
 * Checks the selected committed data in the original stores, using its own read transactions.
 * [checkNonBlob] defaults to true. If [checkBlobs] is omitted, it follows [checkNonBlob].
 * If both are false, neither store is read.
 *
 * Keep both original stores open, unchanged, and exclusive across copy and checks.
 * Closing either store invalidates the [result], even if the check does not detect the closure.
 * Closing the source while its environment stays open may go undetected. Do not reuse the result
 * with a reopened store. The check does not promise to detect changes or loss of exclusivity.
 * The result is not a persistent receipt.
 *
 * Blob checks use the source-open policy fixed at copy time. If the source stream opens,
 * the mapped target blob must be readable through the original target graph. No other reader
 * is used. A skip in either phase must not be reported as complete verification.
 */
@JvmOverloads
fun checkTypedMigration(
    result: TypedCopyResult,
    checkNonBlob: Boolean = true,
    checkBlobs: Boolean = checkNonBlob
): TypedCheckResult = result.check(checkNonBlob, checkBlobs)

/** Counts from a successful copy. Only this result can carry its bound stores and rules into a check. */
class TypedCopyResult private constructor(
    private val source: PersistentEntityStore,
    private val target: YTDBDatabaseProvider,
    private val copy: TypedMigrationCopyResult
) {
    val copiedEntities: Long get() = copy.stats.entities
    val copiedProperties: Long get() = copy.stats.properties
    val copiedLinks: Long get() = copy.stats.copiedLinks
    val copiedBlobs: Long get() = copy.stats.blobs

    /** Blobs skipped during copy because their source streams could not be opened. */
    val skippedSourceBlobs: Long get() = copy.skippedBlobs

    @JvmSynthetic
    internal fun check(nonBlob: Boolean, blobs: Boolean): TypedCheckResult {
        if (nonBlob || blobs) {
            try {
                requireTypedCopyUninterrupted()
                checkTypedCopy(withForeignTypedFailure { target.isOpen }, "Original migration target is closed")
            } catch (failure: Throwable) {
                throw safeTypedMigrationFailure(failure)
            }
        }
        val result = verifyTypedMigration(source, target, copy, TypedVerificationSelection(nonBlob, blobs))
        val blobsChecked = result.blobs?.let { TypedBlobCheckResult(it.matched, it.skippedSource) }
        return TypedCheckResult(result.nonBlobVerified, blobsChecked)
    }

    companion object {
        @JvmSynthetic
        internal fun copy(
            source: PersistentEntityStore,
            target: YTDBDatabaseProvider,
            mappings: TypedMigrationMappings,
            entitiesPerTransaction: Int,
            allowSourceBlobOpenFailure: Boolean
        ): TypedCopyResult {
            try {
                requireTypedCopyUninterrupted()
            } catch (failure: InterruptedException) {
                throw safeTypedMigrationFailure(failure)
            }
            val settings = TypedMigrationCopySettings(mappings, allowSourceBlobOpenFailure)
            val copy = copyTypedMigration(source, settings, entitiesPerTransaction) { target }
            return TypedCopyResult(source, target, copy)
        }
    }
}

/** A check outcome. [blobs] is null only when blob checking is disabled. */
data class TypedCheckResult(val nonBlobVerified: Boolean, val blobs: TypedBlobCheckResult?)

/** Blob check counts. An enabled check with no entries has zero counts. Skips are not matches. */
data class TypedBlobCheckResult(val matched: Long, val skippedSource: Long)
