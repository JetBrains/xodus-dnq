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
    private val relationship = scripts.historicalLink?.let { link ->
        require(nativeIndex == null) { "Historical relationships are not supported with the native application index" }
        ExistingRelationshipMove.selectHistoricalDirected(runtimeDeclarations, link.owner, link.name, link.target)
    } ?: ExistingRelationshipMove.select(runtimeDeclarations, layout = DNQ_RUNTIME)
    private val retainedIntermediates = scripts.retainedIntermediates()

    init {
        ScalarSchemaMigration.validateTarget(runtimeDeclarations, relationship, retainedIntermediates)
    }

    private val bootstrap = if (mode == DiskStartupMode.CREATE_ONLY) {
        runtimeDeclarations.prepareRuntimeModel(includeAssociations = false)
    } else null

    private data class Installed(
        val scalars: ScalarSchemaMigration,
        val relationship: ExistingRelationshipMove.Installed?,
    )

    private data class Prepared(
        val installed: Installed,
        val outcome: ExistingRelationshipMove.Outcome? = null,
        val recheckRelationship: Boolean,
    )

    fun prepareForRuntime(target: DiskMigrationTarget) {
        val (installed, outcome, recheckRelationship) = if (target.exclusivelyCreated) {
            Prepared(initialize(target), recheckRelationship = relationship?.historicalOnly != true)
        } else upgrade(target)

        // Even after a no-op preflight, readiness is from a newly opened, committed view.
        val receipt = target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            check(state.pendingIds.isEmpty()) { "${target.description}: pending scripts after migration" }
            check(state.relationshipReceipt == outcome?.evidence) {
                "${target.description}: unexpected persisted relationship verification receipt"
            }
            installed.scalars.verifyPersisted(session)
            val obligation = state.relationshipReceipt
            when {
                obligation != null -> verifyReceipt(target, session, installed.relationship, obligation)
                recheckRelationship && installed.relationship != null -> installed.relationship.verifyPersisted(session)
                recheckRelationship && relationship?.historicalOnly == true ->
                    check(relationship.acquireOriginalOrAbsent(session) == null) {
                        "${target.description}: absent historical relationship appeared during startup"
                    }
            }
            verifyRuntimeBackings(session, if (recheckRelationship) installed.relationship else null)
            obligation
        }
        if (receipt != null) {
            clearReceipt(target, receipt)
            target.inTransaction(writable = false) { session ->
                val state = readHistory(target, session)
                check(state.pendingIds.isEmpty() && state.relationshipReceipt == null) {
                    "${target.description}: migration readiness did not persist"
                }
            }
        }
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

    private fun upgrade(target: DiskMigrationTarget): Prepared {
        val (state, installed) = target.inTransaction(writable = false) { session ->
            // No legacy adoption and no recovery from an unmarked physical create.
            val state = readHistory(target, session)
            check(nativeIndex == null || state.pendingIds.isEmpty() && state.relationshipReceipt == null) {
                "${target.description}: native-index startup does not support pending migration work"
            }
            val relation = acquireOriginalRelationship(session)
            check(!state.historicalLinkPending || relation != null) {
                "${target.description}: pending scripts require installed historical link ${scripts.historicalLink?.name}"
            }
            state.relationshipReceipt?.let { verifyReceipt(target, session, relation, it) }
            val installed = acquireInstalled(session, relation, state.intermediates)
            check(nativeIndex == null || !installed.scalars.needsPreparation && !installed.scalars.needsFinalization) {
                "${target.description}: native-index startup does not reconcile scalar schema changes"
            }
            state to installed
        }
        state.relationshipReceipt?.let { clearReceipt(target, it) }

        val scalars = installed.scalars
        val needsAttempt = state.pendingIds.isNotEmpty() || scalars.needsFinalization
        if (scalars.needsPreparation) {
            target.inTransaction(writable = true, operation = scalars::prepare)
        }
        val outcome = if (needsAttempt) {
            target.inTransaction(writable = true) { session ->
                val moved = if (state.pendingIds.isEmpty()) null
                else scripts.runPending(session, scalars.writableFields, relationship = installed.relationship)
                scalars.finalizeSchema(session)
                moved
            }
        } else null
        // Under the same launcher custody no historical footprint can change between read-only views.
        val recheck = scripts.historicalLink == null || scalars.needsPreparation || needsAttempt ||
            state.relationshipReceipt != null
        return Prepared(installed, outcome, recheckRelationship = recheck)
    }

    private fun acquireOriginalRelationship(session: DatabaseSessionEmbedded): ExistingRelationshipMove.Installed? =
        relationship?.let { if (it.historicalOnly) it.acquireOriginalOrAbsent(session) else it.acquireOriginal(session) }

    private fun acquireInstalled(
        session: DatabaseSessionEmbedded,
        installed: ExistingRelationshipMove.Installed?,
        historical: List<IntermediateScalarPlan>,
    ): Installed {
        verifyRuntimeBackings(session, installed)
        nativeIndex?.verifyInstalled(session)
        // A catalog claim is not permission to ignore an arbitrary edge or BAG declaration.
        val provedRelationship = if (installed == null) null else relationship
        return Installed(ScalarSchemaMigration.preflight(runtimeDeclarations, session, provedRelationship, historical), installed)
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
        checkNotNull(installed) { "${target.description}: relationship verification requires the installed binding" }
        try {
            installed.verifyPersistedOutcome(session, receipt)
        } catch (failure: RuntimeException) {
            throw IllegalStateException("${target.description}: persisted relationship verification failed: ${failure.message}", failure)
        }
    }

    private fun clearReceipt(target: DiskMigrationTarget, receipt: String) {
        target.inTransaction(writable = true) { session -> scripts.clearRelationshipVerification(session, receipt) }
    }

    private fun initialize(target: DiskMigrationTarget): Installed {
        val model = checkNotNull(bootstrap) { "XD-1293: missing plan for exclusively created database" }
        val modeledRelationship = relationship?.takeUnless { it.historicalOnly }
        val indices = target.inTransaction(writable = true) { session ->
            val result = session.applySchema(model, indexForEverySimpleProperty = false, useBatchedSequenceAcquisition = true)
            check(result.indices.values.all { requests ->
                requests.all { !it.unique && it.properties.size == 1 && LOCAL_ID in it.properties }
            }) {
                "XD-1293: unsupported application index requested during bootstrap"
            }
            // Normal DNQ's untyped link setup does not establish exact endpoint referents.
            // Install only the selected typed pair, and only during proven-new bootstrap.
            modeledRelationship?.prepareNewStore(session)
            result.indices
        }
        target.inTransaction(writable = true) { session ->
            val edgeIndices = modeledRelationship?.edgeLabels.orEmpty().associateWith { label ->
                setOf(DeferredIndex(label, EDGE_KEYS, unique = true))
            }
            session.applyIndices(indices + edgeIndices)
        }
        nativeIndex?.let { target.withSession(it::buildNew) }
        val initial = target.inTransaction(writable = false) { session ->
            // The initial catalog is recorded as skipped, never as pending producers.
            val relation = acquireOriginalRelationship(session)
            check(relationship?.historicalOnly != true || relation == null) {
                "${target.description}: historical-only relationship must be absent on a fresh store"
            }
            acquireInstalled(session, relation, retainedIntermediates).also { it.scalars.verifyPersisted(session) }
        }
        // Do not mark origin until committed V1 schema and runtime backings are verified.
        target.inTransaction(writable = true, operation = scripts::initializeNewDatabase)
        return initial
    }

    private fun verifyRuntimeBackings(session: DatabaseSessionEmbedded, installed: ExistingRelationshipMove.Installed?) {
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
        if (installed == null) return
        for (edge in checkNotNull(relationship).edgeLabels) {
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
