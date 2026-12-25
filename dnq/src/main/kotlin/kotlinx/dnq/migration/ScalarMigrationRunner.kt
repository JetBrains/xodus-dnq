/*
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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.applyIndices
import jetbrains.exodus.query.metadata.applySchema
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.prepareRuntimeModel

/** Owns all migration transactions. The target and launcher custody outlive this runner. */
internal class ScalarMigrationRunner(
    private val capture: CompleteDeclarationCapture,
    private val scripts: ScalarMigrationScripts,
) {
    private val entityNames = capture.declarations.types.keys

    fun prepareForRuntime(target: DiskMigrationTarget) {
        val plan = if (target.exclusivelyCreated) {
            initialize(target)
        } else {
            val (pending, existing) = target.inTransaction(writable = false) { session ->
                // No legacy adoption and no recovery from an unmarked physical create.
                val pending = pendingIds(target, session)
                verifyIdentity(session)
                pending to ScalarSchemaMigration.preflight(capture, session)
            }
            if (existing.needsPreparation) {
                target.inTransaction(writable = true, operation = existing::prepare)
            }
            if (pending.isNotEmpty() || existing.needsFinalization) {
                target.inTransaction(writable = true) { session ->
                    if (pending.isNotEmpty()) scripts.runPending(session, existing.writableFields)
                    existing.finalizeSchema(session)
                }
            }
            existing
        }

        // Even after a no-op preflight, readiness is from a newly opened, committed view.
        target.inTransaction(writable = false) { session ->
            check(pendingIds(target, session).isEmpty()) { "${target.description}: pending scripts after migration" }
            plan.verifyPersisted(session)
            verifyIdentity(session)
        }
    }

    private fun pendingIds(target: DiskMigrationTarget, session: DatabaseSessionEmbedded): List<String> =
        try {
            scripts.pendingIds(session)
        } catch (failure: RuntimeException) {
            throw IllegalStateException("${target.description}: ${failure.message}", failure)
        }

    private fun initialize(target: DiskMigrationTarget) = run {
        val model = capture.prepareRuntimeModel()
        val indices = target.inTransaction(writable = true) { session ->
            val result = session.applySchema(model, indexForEverySimpleProperty = false, useBatchedSequenceAcquisition = true)
            // These are DNQ's mandatory local identity access paths, not application index migrations.
            check(result.indices.values.all { requests ->
                requests.all { !it.unique && it.properties.size == 1 && LOCAL_ID in it.properties }
            }) {
                "XD-1293: unsupported application index requested during scalar bootstrap"
            }
            result.indices
        }
        target.inTransaction(writable = true) { session -> session.applyIndices(indices) }
        val initial = target.inTransaction(writable = false) { session ->
            verifyIdentity(session)
            ScalarSchemaMigration.preflight(capture, session).also { it.verifyPersisted(session) }
        }
        // Do not mark origin until committed V1 schema and identity infrastructure are verified.
        target.inTransaction(writable = true, operation = scripts::initializeNewDatabase)
        initial
    }

    private fun verifyIdentity(session: DatabaseSessionEmbedded) {
        val sequences = session.metadata.sequenceLibrary
        check(sequences.getSequence(CLASS_ID_SEQUENCE_NAME) != null) { "XD-1293: missing DNQ class ID sequence" }
        val classIds = HashSet<Int>(entityNames.size)
        for (name in entityNames) {
            val cls = checkNotNull(session.schema.getClass(name)) { "XD-1293: missing DNQ class $name" }
            check(cls.name == name && classIds.add(cls.requireClassId())) { "XD-1293: ambiguous DNQ class ID for $name" }
            check(sequences.getSequence(localEntityIdSequenceName(name)) != null) {
                "XD-1293: missing DNQ local ID sequence for $name"
            }
            val localId = cls.getProperty(LOCAL_ID)
            check(localId != null && localId.type == PropertyType.LONG && localId.isMandatory && localId.isNotNull) {
                "XD-1293: incompatible DNQ local ID field for $name"
            }
            val indexName = legacyIndexName(name, listOf(LOCAL_ID), unique = false)
            val index = session.sharedContext.indexManager.getIndex(session, indexName)
            val definition = index?.definition
            check(index?.type == SchemaClass.INDEX_TYPE.NOTUNIQUE.name && definition?.className == name &&
                definition.properties == listOf(LOCAL_ID) && definition.types.singleOrNull() == PropertyTypeInternal.LONG) {
                "XD-1293: missing or incompatible DNQ local ID index $indexName"
            }
        }
    }
}

private fun <T> DiskMigrationTarget.inTransaction(writable: Boolean, operation: (DatabaseSessionEmbedded) -> T): T =
    withSession { session ->
        val tx = if (writable) session.begin() else {
            session.beginReadOnly()
            session.activeTransaction
        }
        val result = try {
            val originalOperation = tx.atomicOperation
            fun requireOwner() {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("XD-1293: startup interrupted")
                check(session.isActiveOnCurrentThread && session.activeTransactionOrNull === tx && tx.isActive &&
                    tx.atomicOperation === originalOperation && session.effectiveReadAtomicOperation === originalOperation &&
                    !tx.isCallBackProcessingInProgress && session.hooks.isEmpty()) {
                    "XD-1293: startup lost custody of its transaction"
                }
            }

            requireOwner()
            val result = operation(session)
            requireOwner()
            if (writable) tx.commit()
            result
        } catch (failure: Throwable) {
            // Never finish a replacement transaction and never retry a script or uncertain commit.
            if (session.activeTransactionOrNull === tx && tx.isActive) {
                try {
                    tx.rollback()
                } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
        if (!writable) tx.rollback()
        check(session.activeTransactionOrNull == null) { "XD-1293: startup transaction did not finish" }
        result
    }
