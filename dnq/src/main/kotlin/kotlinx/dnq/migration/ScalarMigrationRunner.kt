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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.DeclarationRequirement
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.IndexingIntent
import jetbrains.exodus.query.metadata.applyIndices
import jetbrains.exodus.query.metadata.applySchema
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.IndexFieldAddress
import kotlinx.dnq.util.LinkValidator
import kotlinx.dnq.util.NativeLinkIndexes
import kotlinx.dnq.util.RelationshipFootprint
import kotlinx.dnq.util.prepareRuntimeModel
import kotlinx.dnq.util.requiredScalarKeys

/** Owns all migration transactions. The target and launcher custody outlive this runner. */
internal class ScalarMigrationRunner(
    capture: CompleteDeclarationCapture,
    private val scripts: ScalarMigrationScripts,
    mode: DiskStartupMode,
) {
    private val indexes = NativeLinkIndexes.select(capture)
    val runtimeDeclarations = capture
    private val storage = indexes?.let { capture.withoutNativeIndexes(it.linkAddresses) } ?: capture
    private val entityNames = storage.declarations.types.keys
    private val mayBuild = mode == DiskStartupMode.MIGRATE_EXISTING
    private val groups = ExistingRelationshipMove.selectOperationLocalGroups(storage)
    private val retainedIntermediates = scripts.retainedIntermediates()

    init {
        // Creation validates the same names in prepareRuntimeModel. Existing stores skip that
        // bootstrap, so check the captured ends before opening the database or running scripts.
        if (mode != DiskStartupMode.CREATE_ONLY && storage.links.isNotEmpty()) {
            val validator = LinkValidator()
            for (type in storage.declarations.types.values) {
                for (end in type.endpoints) validator.oneMore(type.name, end)
            }
            validator.validate()
        }
        ScalarSchemaMigration.validateTarget(storage, groups.footprint, retainedIntermediates)
    }

    private val bootstrap = if (mode == DiskStartupMode.CREATE_ONLY) {
        storage.prepareRuntimeModel(includeAssociations = false)
    } else null

    private data class Preflight(
        val state: ScalarMigrationScripts.HistoryState,
        val scalars: ScalarSchemaMigration,
        val groups: ExistingRelationshipMove.OperationLocalGroups,
        val links: ExistingRelationshipMove.OperationLocalScope,
    )

    internal class Committed(
        val scalars: ScalarSchemaMigration,
        val outcome: ExistingRelationshipMove.Outcome?,
        val changedLayout: ExistingRelationshipMove.OperationLocalGroups?,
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
            committed.changedLayout?.let { verifyFinalRelationships(session, it) }
            committed.scalars.verifyPersisted(session)
            outcome?.verifyPersisted(session)
        }
        if (outcome != null) {
            clearReceipt(target, outcome.evidence)
            verifyReadinessHistory(target)
        }
        // Never start a populated build inside the script transaction, including during recovery.
        if (mayBuild && indexes != null) target.withSession(indexes::buildPopulated)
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
        val current = inspectIndexes(session, allowMissing = mayBuild, allowPredecessor = true)
        val links = current.acquireOriginal(session)
        check(!links.hasAbsent || pending && receipt == null) {
            "${target.description}: missing current relationship storage"
        }
        verifyRuntimeBackings(session, links.installedFootprint)
        val scalars = ScalarSchemaMigration.preflight(
            storage, session, current.footprint, state.intermediates,
            storedRelationship = links.installedFootprint,
            // Explicit migration checks constraints not represented by storage flags even if the
            // index already exists. Ordinary opens only need the rules for pending script writes.
            declarations = runtimeDeclarations.takeIf { pending || mayBuild && indexes != null },
            validateScopedRequirements = mayBuild,
        )
        if (receipt != null) {
            check(!links.needsRelaxation && !links.needsFinalization && (!current.isOperationLocalReceipt(receipt) || !pending)) {
                "${target.description}: finish the committed relationship migration before changing its schema"
            }
            verifyReceipt(target, session, current, links.receiptBinding, receipt)
        }
        return Preflight(state, scalars, current, links)
    }

    /** Commit script effects, final constraints and IDs together, before fresh readiness and any index build. */
    internal fun commitMigration(target: DiskMigrationTarget): Committed {
        val (state, scalars, current, links) = target.inTransaction(writable = false) { preflight(target, it) }
        state.relationshipReceipt?.let { clearReceipt(target, it) }
        if (scalars.needsPreparation) target.inTransaction(writable = true, operation = scalars::prepare)
        val runScripts = state.pendingIds.isNotEmpty() || links.requiresFinish()
        val relax = links.needsRelaxation || scalars.needsRelaxation
        val outcome = if (relax || runScripts || scalars.needsFinalization) {
            target.inTransaction(writable = true) { session ->
                if (relax) links.prepareWriter(session, if (scalars.needsRelaxation) scalars::relaxSchema else null)
                val result = if (runScripts) {
                    scripts.runPending(session, scalars.writableFields, operationLocalLink = links,
                        requiredFields = scalars.requirements.onWrite)
                } else null
                scalars.finalizeSchema(session)
                result
            }
        } else null
        return Committed(scalars, outcome, current.takeIf { links.needsRelaxation || links.requiresFinish() })
    }

    /** Only independently verified physical indexes may participate in relationship writes. */
    private fun inspectIndexes(
        session: DatabaseSessionEmbedded, allowMissing: Boolean, allowPredecessor: Boolean = false,
    ): ExistingRelationshipMove.OperationLocalGroups {
        val installed = indexes?.inspect(session, allowMissing, allowPredecessor).orEmpty()
        return if (installed.isEmpty()) groups else ExistingRelationshipMove.selectOperationLocalGroups(storage, installed)
    }

    private fun verifyFinalRelationships(
        session: DatabaseSessionEmbedded, current: ExistingRelationshipMove.OperationLocalGroups,
    ) {
        val installed = current.acquireOriginal(session)
        check(!installed.hasAbsent && !installed.needsFinalization && !installed.needsRelaxation) {
            "Relationship schema did not reach its target"
        }
        verifyRuntimeBackings(session, installed.installedFootprint)
    }

    /** Called only after every requested backing is ready. */
    fun admitNativeLookup(store: YTDBPersistentEntityStore) {
        indexes?.let { store.admitNativeLinkIndexLookups(it.lookups) }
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
        current: ExistingRelationshipMove.OperationLocalGroups,
        installed: ExistingRelationshipMove.Installed?,
        receipt: String,
    ) {
        try {
            when {
                current.isOperationLocalReceipt(receipt) -> current.verifyOperationLocalReceipt(session, receipt)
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
        indexes?.let { target.withSession(it::buildNew) }
        target.inTransaction(writable = false) { session ->
            verifyFinalRelationships(session, inspectIndexes(session, allowMissing = false))
            ScalarSchemaMigration.preflight(
                storage, session, groups.footprint, retainedIntermediates, requireUnchanged = true,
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

/** The physical plan owns all application indexes. Bootstrap only their fields, with the same nullability. */
private fun CompleteDeclarationCapture.withoutNativeIndexes(addresses: Set<IndexFieldAddress>): CompleteDeclarationCapture {
    require(indexLinkSlots.keys == addresses) { "Incomplete native index selection" }
    val types = declarations.types.mapValues { (name, type) ->
        val required = type.requiredScalarKeys(indexKeys.getValue(name))
        val scalars = type.scalars.map { scalar ->
            val requirement = if (scalar.property.kotlinName in required) DeclarationRequirement.REQUIRED else scalar.requirement
            if (requirement == scalar.requirement && scalar.indexingIntent != IndexingIntent.FORCE_ON) scalar
            else scalar.copy(requirement = requirement, autoIndexed = false)
        }
        type.copy(indexes = emptyList(), scalars = scalars)
    }
    return copy(
        declarations = declarations.copy(types = types),
        indexKeys = indexKeys.mapValues { emptyList() },
        inheritedScalarIndexes = inheritedScalarIndexes.mapValues { emptyList() },
        indexLinkSlots = emptyMap(),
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
