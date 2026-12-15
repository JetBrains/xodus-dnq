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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal.LINK
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransaction
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.shaded.exodus.entitystore.PersistentEntity
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import jetbrains.shaded.exodus.entitystore.PersistentStoreTransaction
import mu.KotlinLogging
import java.io.ByteArrayInputStream

private val log = KotlinLogging.logger { }

internal data class TypedVerificationSelection(val nonBlob: Boolean, val blobs: Boolean)

internal data class TypedBlobVerificationResult(
    val matched: Long, val skippedSource: Long, val skippedTarget: Long
)

// A null blob outcome means disabled. An enabled check with no entries returns zero counts.
internal data class TypedMigrationResult(
    val copy: TypedMigrationCopyResult, val nonBlobVerified: Boolean, val blobs: TypedBlobVerificationResult?
)

/** Uses the same open, preflighted source and committed target under exclusive store access. */
internal fun verifyTypedMigration(
    source: PersistentEntityStore, target: YTDBDatabaseProvider, copy: TypedMigrationCopyResult,
    selection: TypedVerificationSelection
): TypedMigrationResult = verifyTypedMigration(source, copy, selection) { verify ->
    target.withTypedVerificationTarget(verify)
}

/** Reads the caller's current native view without finishing or releasing the transaction. */
internal fun verifyTypedMigration(
    source: PersistentEntityStore, target: YTDBStoreTransaction, copy: TypedMigrationCopyResult,
    selection: TypedVerificationSelection
): TypedMigrationResult = verifyTypedMigration(source, copy, selection) { verify ->
    verify((target as YTDBStoreTransactionImpl).activeYtdbSession())
}

private fun verifyTypedMigration(
    source: PersistentEntityStore, copy: TypedMigrationCopyResult, selection: TypedVerificationSelection,
    withTarget: ((DatabaseSessionEmbedded) -> TypedBlobVerificationResult?) -> TypedBlobVerificationResult?
): TypedMigrationResult {
    if (!selection.nonBlob && !selection.blobs) return TypedMigrationResult(copy, false, null)
    try {
        val blobs = source.withTypedSourceRead { tx ->
            val sourceTx = tx as PersistentStoreTransaction
            val sequences = if (selection.nonBlob) migrationSequenceState(source, sourceTx, typed = true) else null
            withTarget { session ->
                if (sequences != null) verifyTypedNonBlob(sourceTx, session, copy, sequences)
                if (selection.blobs) verifyTypedBlobs(sourceTx, session, copy) else null
            }
        }
        return TypedMigrationResult(copy, selection.nonBlob, blobs)
    } catch (failure: Throwable) {
        throw safeTypedMigrationFailure(failure)
    }
}

private fun verifyTypedBlobs(
    source: PersistentStoreTransaction, session: DatabaseSessionEmbedded, copy: TypedMigrationCopyResult
): TypedBlobVerificationResult {
    val settings = copy.settings
    var matched = 0L
    var skippedSource = 0L
    var skippedTarget = 0L
    for (type in source.entityTypes) {
        requireTypedCopyUninterrupted()
        for (entity in source.getAll(type)) {
            requireTypedCopyUninterrupted()
            // Do not resolve even the row until a source stream for it opens.
            val row by lazy(LazyThreadSafetyMode.NONE) { loadTypedMigrationRow(session, copy, entity, type) }
            for (blob in recordedSourceBlobs(entity as PersistentEntity, typedCopy = true)) {
                val name = settings.mappings.destination(type, MigrationFieldKind.BLOB, blob.identity.name)
                var confirmedAbsent = false
                val outcome = withTypedBlobDiagnostic {
                    verifyStrictBlob(blob, BlobIdentity(blob.identity.entity, name), settings.allowSourceBlobOpenFailure,
                        isAbsent = { confirmedAbsent }) {
                        val record = row
                        check(record.checkPropertyAccess(name))
                        if (!record.hasProperty(name)) {
                            confirmedAbsent = record.checkPropertyAccess(name) &&
                                provesTypedPropertyRead(session, record, name)
                            null
                        } else {
                            // Copied blobs are links to native blob records. Do not resolve other stored kinds.
                            check(record.getPropertyTypeInternal(name) == LINK)
                            ByteArrayInputStream(checkNotNull(record.getBlob(name)).toStream())
                        }
                    }
                }
                when (outcome) {
                    BlobVerification.Matched -> matched++
                    is BlobVerification.Skipped -> {
                        val problem = when (outcome.site.side) {
                            BlobSide.SOURCE -> {
                                skippedSource++
                                BlobProblem.OPEN
                            }
                            BlobSide.TARGET -> {
                                skippedTarget++
                                BlobProblem.ABSENT
                            }
                        }
                        log.warn { "Skipped blob verification: ${outcome.site.failure(problem).message}" }
                    }
                }
            }
        }
    }
    return TypedBlobVerificationResult(matched, skippedSource, skippedTarget)
}
