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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexLookup
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.applyIndices
import jetbrains.exodus.query.metadata.applySchema
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.FreshNativeLinkIndex
import kotlinx.dnq.util.IndexFieldAddress
import kotlinx.dnq.util.RelationshipFootprint
import kotlinx.dnq.util.RelationshipLabelLayout.DNQ_RUNTIME
import kotlinx.dnq.util.prepareRuntimeModel

/** Owns all migration transactions. The target and launcher custody outlive this runner. */
internal class ScalarMigrationRunner(
    capture: CompleteDeclarationCapture,
    private val scripts: ScalarMigrationScripts,
    mode: DiskStartupMode,
) {
    private val nativeIndex = FreshNativeLinkIndex.select(capture)
    val runtimeDeclarations = nativeIndex?.let { capture.withoutNativeIndex(it.linkAddress) } ?: capture
    private val entityNames = runtimeDeclarations.declarations.types.keys
    private val preparesIndexAfterScripts = mode == DiskStartupMode.PREPARE_NATIVE_LINK_INDEX_AFTER_SCRIPTS
    private val preparesIndex = preparesIndexAfterScripts || mode == DiskStartupMode.PREPARE_NATIVE_LINK_INDEX
    private val groups = ExistingRelationshipMove.selectOperationLocalGroups(runtimeDeclarations)
    private val retainedIntermediates = scripts.retainedIntermediates()

    init {
        require(!preparesIndex || nativeIndex != null) {
            "Native link index preparation requires the supported [link, scope] declaration"
        }
        ScalarSchemaMigration.validateTarget(runtimeDeclarations, groups.footprint, retainedIntermediates)
    }

    private val bootstrap = if (mode == DiskStartupMode.CREATE_ONLY) {
        runtimeDeclarations.prepareRuntimeModel(includeAssociations = false)
    } else null

    private data class Preflight(
        val state: ScalarMigrationScripts.HistoryState,
        val scalars: ScalarSchemaMigration,
        val links: ExistingRelationshipMove.OperationLocalScope?,
    )

    internal class Committed(
        val scalars: ScalarSchemaMigration,
        val outcome: ExistingRelationshipMove.Outcome?,
        val changedLayout: Boolean,
    )

    fun prepareForRuntime(target: DiskMigrationTarget) {
        if (target.exclusivelyCreated) {
            initialize(target)
            verifyReadinessHistory(target)
            return
        }
        val committed = commitMigration(target)
        val outcome = committed.outcome
        target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            check(state.pendingIds.isEmpty() && state.relationshipReceipt == outcome?.evidence) {
                "${target.description}: migration completion did not persist"
            }
            if (committed.changedLayout) verifyFinalRelationships(session)
            committed.scalars.verifyPersisted(session)
            outcome?.verifyPersisted(session)
        }
        if (outcome != null) {
            clearReceipt(target, outcome.evidence)
            verifyReadinessHistory(target)
        }
        // Never start a populated build inside the script transaction, including during recovery.
        if (preparesIndex) target.withSession(checkNotNull(nativeIndex)::buildPopulated)
    }

    private fun verifyReadinessHistory(target: DiskMigrationTarget) {
        target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            check(state.pendingIds.isEmpty() && state.relationshipReceipt == null) {
                "${target.description}: migration readiness did not persist"
            }
        }
    }

    /** The target model and the installed schema determine preparation, never a script declaration. */
    private fun preflight(target: DiskMigrationTarget, session: DatabaseSessionEmbedded): Preflight {
        val state = readHistory(target, session)
        val receipt = state.relationshipReceipt
        val pending = state.pendingIds.isNotEmpty()
        if (nativeIndex != null && (pending || receipt != null)) {
            check(preparesIndex) { "${target.description}: native-index startup does not support pending migration work" }
            check(preparesIndexAfterScripts && !(pending && receipt != null)) {
                "${target.description}: native-index preparation does not support pending scripts or a relationship receipt"
            }
            if (pending && session.schema.getClass(nativeIndex.edgeClass) == null)
                nativeIndex.requireCatalogMissingBeforeLinkPreparation(session)
            else nativeIndex.requireMissingBeforeScripts(session)
        }

        // An installed application index is verified separately, never admitted to a migration writer.
        val links = if (nativeIndex != null && !pending && receipt == null) {
            verifyIndexedRelationship(session)
            null
        } else groups.acquireOriginal(session)
        val stored = if (links == null) groups.footprint else links.installedFootprint
        check(links?.hasAbsent != true || pending && receipt == null) {
            "${target.description}: missing current relationship storage"
        }
        verifyRuntimeBackings(session, stored)
        if (!preparesIndex) nativeIndex?.verifyInstalled(session)
        val scalars = ScalarSchemaMigration.preflight(
            runtimeDeclarations, session, groups.footprint, state.intermediates,
            storedRelationship = stored, requireUnchanged = nativeIndex != null,
        )
        if (receipt != null) {
            check(links != null && !links.needsFinalization && (!groups.isOperationLocalReceipt(receipt) || !pending)) {
                "${target.description}: finish the committed relationship migration before changing its schema"
            }
            verifyReceipt(target, session, links.legacyInstalled, receipt)
        }
        return Preflight(state, scalars, links)
    }

    /** Commit script effects, final constraints and IDs together, before fresh readiness and any index build. */
    internal fun commitMigration(target: DiskMigrationTarget): Committed {
        val (state, scalars, links) = target.inTransaction(writable = false) { preflight(target, it) }
        state.relationshipReceipt?.let { clearReceipt(target, it) }
        if (scalars.needsPreparation) target.inTransaction(writable = true, operation = scalars::prepare)
        val runScripts = state.pendingIds.isNotEmpty() || links.requiresFinish()
        val outcome = if (runScripts || scalars.needsFinalization) {
            target.inTransaction(writable = true) { session ->
                val result = if (runScripts) {
                    val writable = nativeIndex?.let { mapOf(it.sourceClass to setOf(it.scopeProperty)) }
                        ?: scalars.writableFields
                    scripts.runPending(
                        session, writable, relationship = if (nativeIndex == null) links?.legacyInstalled else null,
                        operationLocalLink = checkNotNull(links),
                    )
                } else null
                scalars.finalizeSchema(session)
                result
            }
        } else null
        return Committed(scalars, outcome, links.requiresFinish())
    }

    private fun verifyIndexedRelationship(session: DatabaseSessionEmbedded) {
        checkNotNull(ExistingRelationshipMove.select(runtimeDeclarations, layout = DNQ_RUNTIME)).acquireOriginal(session)
    }

    private fun verifyFinalRelationships(session: DatabaseSessionEmbedded) {
        val installed = groups.acquireOriginal(session)
        check(!installed.hasAbsent && !installed.needsFinalization) { "Relationship schema did not reach its target" }
        verifyRuntimeBackings(session, installed.installedFootprint)
    }

    /** Call only after prepareForRuntime proved the exact installed native definition. */
    fun admitNativeLookup(store: YTDBPersistentEntityStore) {
        nativeIndex?.let { index ->
            store.admitNativeLinkIndexLookup(NativeLinkIndexLookup(
                index.indexName, index.sourceClass, index.logicalLink, index.outgoingBag,
                index.edgeClass, index.targetClass, index.scopeProperty,
            ))
        }
    }

    private fun readHistory(target: DiskMigrationTarget, session: DatabaseSessionEmbedded): ScalarMigrationScripts.HistoryState =
        try {
            scripts.readState(session)
        } catch (failure: RuntimeException) {
            throw IllegalStateException("${target.description}: ${failure.message}", failure)
        }

    private fun verifyReceipt(
        target: DiskMigrationTarget,
        session: DatabaseSessionEmbedded,
        installed: ExistingRelationshipMove.Installed?,
        receipt: String,
    ) {
        try {
            when {
                groups.isOperationLocalReceipt(receipt) -> groups.verifyOperationLocalReceipt(session, receipt)
                else -> checkNotNull(installed) {
                    "${target.description}: relationship verification requires the installed binding"
                }.verifyPersistedOutcome(session, receipt)
            }
        } catch (failure: RuntimeException) {
            throw IllegalStateException("${target.description}: persisted relationship verification failed: ${failure.message}", failure)
        }
    }

    private fun clearReceipt(target: DiskMigrationTarget, receipt: String) {
        target.inTransaction(writable = true) { session -> scripts.clearRelationshipVerification(session, receipt) }
    }

    private fun initialize(target: DiskMigrationTarget) {
        val model = checkNotNull(bootstrap) { "XD-1293: missing plan for exclusively created database" }
        val indices = target.inTransaction(writable = true) { session ->
            val result = session.applySchema(model, indexForEverySimpleProperty = false, useBatchedSequenceAcquisition = true)
            check(result.indices.values.all { requests ->
                requests.all { !it.unique && it.properties.size == 1 && LOCAL_ID in it.properties }
            }) {
                "XD-1293: unsupported application index requested during bootstrap"
            }
            // Normal DNQ's untyped link setup does not establish exact endpoint referents.
            groups.prepareNewStore(session)
            result.indices
        }
        target.inTransaction(writable = true) { session ->
            session.applyIndices(indices + edgeIndices(groups.footprint.edgeLabels))
        }
        nativeIndex?.let { target.withSession(it::buildNew) }
        target.inTransaction(writable = false) { session ->
            if (nativeIndex == null) verifyFinalRelationships(session)
            else {
                verifyIndexedRelationship(session)
                verifyRuntimeBackings(session, groups.footprint)
                nativeIndex.verifyInstalled(session)
            }
            ScalarSchemaMigration.preflight(
                runtimeDeclarations, session, groups.footprint, retainedIntermediates, requireUnchanged = true,
            )
        }
        // Do not mark origin until committed schema and runtime backings are verified.
        target.inTransaction(writable = true, operation = scripts::initializeNewDatabase)
    }

    private fun edgeIndices(labels: Set<String>) = labels.associateWith { label ->
        setOf(DeferredIndex(label, EDGE_KEYS, unique = true))
    }

    private fun verifyRuntimeBackings(session: DatabaseSessionEmbedded, installed: RelationshipFootprint?) {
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
        for (edge in installed?.edgeLabels.orEmpty()) {
            val indexName = legacyIndexName(edge, EDGE_KEYS, unique = true)
            val index = session.sharedContext.indexManager.getIndex(session, indexName)
            val definition = index?.definition
            check(index?.type == SchemaClass.INDEX_TYPE.UNIQUE.name && definition?.className == edge &&
                definition.properties == EDGE_FIELDS && definition.types.size == EDGE_FIELDS.size &&
                definition.types.all { it == PropertyTypeInternal.LINK }) {
                "XD-1293: missing or incompatible DNQ relationship index $indexName"
            }
        }
    }

    private companion object {
        val EDGE_FIELDS = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
        val EDGE_KEYS = EDGE_FIELDS.toSet()
    }
}

/** Pure admission has already consumed exactly one application index; don't prepare or validate it as legacy. */
private fun CompleteDeclarationCapture.withoutNativeIndex(address: IndexFieldAddress): CompleteDeclarationCapture {
    val type = declarations.types.getValue(address.owner)
    val remaining = type.copy(indexes = type.indexes.filterIndexed { position, _ -> position != address.indexPosition })
    return copy(
        declarations = declarations.copy(types = declarations.types + (address.owner to remaining)),
        indexKeys = indexKeys + (address.owner to indexKeys.getValue(address.owner)
            .filterIndexed { position, _ -> position != address.indexPosition }),
        indexLinkSlots = indexLinkSlots - address,
    )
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
