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
    private val backfill = scripts.optionalDirectedLinkPreparation
    private val indexedBackfill = if (nativeIndex != null && backfill != null) {
        require(preparesIndexAfterScripts || mode == DiskStartupMode.OPEN_EXISTING) {
            "Indexed link backfill requires explicit preparation or a completed existing store"
        }
        require(scripts.singlePreparedBackfillIds != null && backfill.owner == nativeIndex.sourceClass &&
            backfill.name == nativeIndex.logicalLink && backfill.target == nativeIndex.targetClass) {
            "Indexed link backfill requires the exact indexed link's backfill and observer catalog"
        }
        ExistingRelationshipMove.selectPreparedDirected(runtimeDeclarations, backfill.owner, backfill.name, backfill.target)
    } else null
    private val required = if (nativeIndex == null && backfill != null) {
        ExistingRelationshipMove.selectRequiredDirectedTightening(runtimeDeclarations, backfill.owner, backfill.name, backfill.target)
    } else null
    private val addition = if (nativeIndex == null && backfill != null && required == null) {
        ExistingRelationshipMove.selectPreparedDirected(runtimeDeclarations, backfill.owner, backfill.name, backfill.target)
    } else null
    private val independent = if (required == null && addition == null && indexedBackfill == null) {
        ExistingRelationshipMove.selectIndependentDirected(runtimeDeclarations, scripts.historicalLink)
    } else null
    private val relationship = addition ?: if (indexedBackfill != null) {
        ExistingRelationshipMove.select(runtimeDeclarations, layout = DNQ_RUNTIME)
    } else if (required == null && independent == null) {
        scripts.historicalLink?.let { link ->
            require(nativeIndex == null) { "Historical relationships are not supported with the native application index" }
            ExistingRelationshipMove.selectHistoricalDirected(runtimeDeclarations, link.owner, link.name, link.target)
        } ?: ExistingRelationshipMove.select(runtimeDeclarations, layout = DNQ_RUNTIME)
    } else null
    private val footprint = required?.footprint ?: independent?.footprint
        ?: relationship?.let { RelationshipFootprint(it.edgeLabels, it.vertexFields) }
    private val retainedIntermediates = scripts.retainedIntermediates()
    private val compoundLocal = if (mode == DiskStartupMode.OPEN_EXISTING &&
        scripts.historicalLink == null && retainedIntermediates.isEmpty()) independent else null
    private val operationLocal = if ((mode == DiskStartupMode.OPEN_EXISTING && nativeIndex == null ||
            preparesIndexAfterScripts) && scripts.historicalLink == null && retainedIntermediates.isEmpty()) {
        ExistingRelationshipMove.selectOperationLocal(runtimeDeclarations)
    } else null

    init {
        require(!preparesIndex || nativeIndex != null) {
            "Native link index preparation requires the supported [link, scope] declaration"
        }
        require(!preparesIndexAfterScripts || indexedBackfill != null ||
            scripts.historicalLink == null && retainedIntermediates.isEmpty()) {
            "Native-index cleanup accepts only ordinary scalar scripts"
        }
        require(independent == null || nativeIndex == null) { "Two-link startup does not support a native application index" }
        require(required == null || mode == DiskStartupMode.OPEN_EXISTING) {
            "Required relationship tightening requires an existing store with the completed backfill"
        }
        require((required == null && addition == null) || retainedIntermediates.isEmpty()) {
            "Prepared relationships do not support scalar intermediates"
        }
        ScalarSchemaMigration.validateTarget(runtimeDeclarations, footprint, retainedIntermediates)
    }

    private val bootstrap = if (mode == DiskStartupMode.CREATE_ONLY) {
        runtimeDeclarations.prepareRuntimeModel(includeAssociations = false)
    } else null

    private data class Relationships(
        val footprint: RelationshipFootprint,
        val operation: ExistingRelationshipMove.Installed?,
        val independent: ExistingRelationshipMove.IndependentInstalled? = null,
    )

    private data class Installed(
        val scalars: ScalarSchemaMigration,
        val relationships: Relationships?,
    )

    private data class Prepared(
        val installed: Installed,
        val outcome: ExistingRelationshipMove.Outcome? = null,
        val recheckRelationship: Boolean,
    )

    private data class UpgradePreflight(
        val state: ScalarMigrationScripts.HistoryState,
        val installed: Installed,
        val operationLocal: ExistingRelationshipMove.OperationLocalOriginal?,
    )

    fun prepareForRuntime(target: DiskMigrationTarget) {
        if (preparesIndex) {
            val index = checkNotNull(nativeIndex)
            val readiness = if (indexedBackfill == null) commitIndexCleanup(target) else commitIndexedBackfill(target)
            readiness?.let { finishRelationshipReadiness(target, it) }
            // The owned script commit and its receipt readiness precede nontransactional build.
            target.withSession(index::buildPopulated)
            return
        }
        if (required != null) {
            commitRequiredRelationship(target)?.let { finishRelationshipReadiness(target, it) }
            return
        }
        if (compoundLocal != null) {
            commitIndependentWrites(target)?.let { finishRelationshipReadiness(target, it) }
            return
        }
        val (installed, outcome, recheckRelationship) = if (target.exclusivelyCreated) {
            Prepared(initialize(target), recheckRelationship = addition == null && independent == null && relationship?.historicalOnly != true)
        } else upgrade(target)

        // Even after a no-op preflight, readiness is from a newly opened, committed view.
        val receipt = target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            check(state.pendingIds.isEmpty()) { "${target.description}: pending scripts after migration" }
            check(state.relationshipReceipt == outcome?.evidence) {
                "${target.description}: unexpected persisted relationship verification receipt"
            }
            val obligation = state.relationshipReceipt
            val relations = installed.relationships
            if (relations == null && obligation != null && operationLocal?.isReceipt(obligation) == true) {
                verifyReceipt(target, session, null, obligation)
                val proved = operationLocal.footprint
                ScalarSchemaMigration.preflight(
                    runtimeDeclarations, session, proved, state.intermediates, requireUnchanged = true,
                )
            } else {
                installed.scalars.verifyPersisted(session)
                if (obligation != null) verifyReceipt(target, session, relations?.operation, obligation)
            }
            if (recheckRelationship) {
                when {
                    relations?.independent != null -> relations.independent.verifyPersisted(session)
                    obligation == null && relations?.operation != null -> relations.operation.verifyPersisted(session)
                    relations == null && relationship?.historicalOnly == true ->
                        check(relationship.acquireOriginalOrAbsent(session) == null) {
                            "${target.description}: absent historical relationship appeared during startup"
                        }
                }
            }
            verifyRuntimeBackings(session, if (recheckRelationship) relations?.footprint else null)
            obligation
        }
        if (receipt != null) {
            clearReceipt(target, receipt)
            verifyReadinessHistory(target)
        }
    }

    private fun verifyReadinessHistory(target: DiskMigrationTarget) {
        target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            check(state.pendingIds.isEmpty() && state.relationshipReceipt == null) {
                "${target.description}: migration readiness did not persist"
            }
        }
    }

    private sealed interface IndexCleanupStartup {
        class FirstUse(val original: ExistingRelationshipMove.OperationLocalOriginal) : IndexCleanupStartup
        class Committed(val receipt: String) : IndexCleanupStartup
        data object ScalarScripts : IndexCleanupStartup
        data object Ready : IndexCleanupStartup
    }

    /** Runs only the transactional predecessor of a populated build. */
    internal fun commitIndexCleanup(target: DiskMigrationTarget): RelationshipReadiness? {
        check(preparesIndex && indexedBackfill == null)
        val index = checkNotNull(nativeIndex)
        val startup = target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            val receipt = state.relationshipReceipt
            val pending = state.pendingIds.isNotEmpty()
            val local = operationLocal
            check((preparesIndexAfterScripts || !pending) &&
                (receipt == null || !pending && local?.isReceipt(receipt) == true)) {
                "${target.description}: native-index preparation does not support pending scripts or a relationship receipt"
            }
            // The edge lookup only chooses which proof to ask for. It does not prove absence.
            val action = when {
                receipt != null -> {
                    index.requireMissingBeforeScripts(session)
                    verifyReceipt(target, session, null, receipt)
                    IndexCleanupStartup.Committed(receipt)
                }
                pending && local != null && session.schema.getClass(index.edgeClass) == null -> {
                    val original = local.acquireOriginal(session)
                    check(!original.installed) { "${target.description}: expected an absent current link" }
                    index.requireCatalogMissingBeforeLinkPreparation(session)
                    IndexCleanupStartup.FirstUse(original)
                }
                pending -> IndexCleanupStartup.ScalarScripts
                else -> IndexCleanupStartup.Ready
            }
            val stored = when (action) {
                is IndexCleanupStartup.FirstUse -> null
                is IndexCleanupStartup.Committed -> checkNotNull(local).footprint
                else -> checkNotNull(acquireOriginalRelationships(session)).footprint
            }
            // A committed operation-local receipt already proves the stock edge backing.
            verifyRuntimeBackings(session, if (action is IndexCleanupStartup.Committed) null else stored)
            ScalarSchemaMigration.preflight(
                runtimeDeclarations, session, stored ?: checkNotNull(local).footprint, state.intermediates,
                storedRelationship = stored, requireUnchanged = true,
            )
            if (action == IndexCleanupStartup.ScalarScripts) index.requireMissingBeforeScripts(session)
            action
        }
        return when (startup) {
            is IndexCleanupStartup.FirstUse -> {
                val receipt = target.inTransaction(writable = true) { session ->
                    checkNotNull(scripts.runPending(
                        session, emptyMap(), operationLocalLink = startup.original,
                        finalizeOutcome = { checkNotNull(it) { "${target.description}: pending scripts did not create the current link" } },
                    )).evidence
                }
                RelationshipReadiness(receipt) { session -> verifyReceipt(target, session, null, receipt) }
            }
            is IndexCleanupStartup.Committed -> RelationshipReadiness(startup.receipt)
            IndexCleanupStartup.ScalarScripts -> {
                target.inTransaction(writable = true) { session ->
                    scripts.runPending(session, mapOf(index.sourceClass to setOf(index.scopeProperty)))
                }
                null
            }
            IndexCleanupStartup.Ready -> null
        }
    }

    private sealed interface IndexedBackfillStartup {
        class Pending(val installed: ExistingRelationshipMove.Installed?) : IndexedBackfillStartup
        class Committed(val receipt: String) : IndexedBackfillStartup
        data object Ready : IndexedBackfillStartup
    }

    /** Runs the owned backfill kernel without consuming its receipt or building the index. */
    internal fun commitIndexedBackfill(target: DiskMigrationTarget): RelationshipReadiness? {
        check(preparesIndexAfterScripts)
        val index = checkNotNull(nativeIndex)
        val plan = checkNotNull(indexedBackfill)
        val desired = checkNotNull(footprint)
        val startup = target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            val receipt = state.relationshipReceipt
            val action = when {
                state.pendingIds.isNotEmpty() -> {
                    check(state.pendingIds == scripts.singlePreparedBackfillIds &&
                        state.optionalDirectedLinkPreparationPending && receipt == null) {
                        "${target.description}: indexed backfill needs the whole pending backfill catalog and no receipt"
                    }
                    val installed = plan.acquirePreparedOrAbsent(session)
                    if (installed == null) index.requireCatalogMissingBeforeLinkPreparation(session)
                    else index.requireMissingBeforeScripts(session)
                    IndexedBackfillStartup.Pending(installed)
                }
                receipt != null -> {
                    val installed = plan.acquireOriginal(session)
                    index.requireMissingBeforeScripts(session)
                    verifyReceipt(target, session, installed, receipt)
                    IndexedBackfillStartup.Committed(receipt)
                }
                else -> {
                    val installed = checkNotNull(acquireOriginalRelationships(session))
                    verifyRuntimeBackings(session, installed.footprint)
                    IndexedBackfillStartup.Ready
                }
            }
            val stored = if (action is IndexedBackfillStartup.Pending && action.installed == null) null else desired
            if (action != IndexedBackfillStartup.Ready) verifyRuntimeBackings(session, null)
            ScalarSchemaMigration.preflight(
                runtimeDeclarations, session, desired, state.intermediates,
                storedRelationship = stored, requireUnchanged = true,
            )
            action
        }
        return when (startup) {
            is IndexedBackfillStartup.Pending -> {
                val installed = startup.installed ?: run {
                    prepareRelationship(target, plan.edgeLabels, plan::prepareAbsentLink)
                    target.inTransaction(writable = false) { session ->
                        val prepared = checkNotNull(plan.acquirePreparedOrAbsent(session)) {
                            "${target.description}: indexed link preparation did not persist"
                        }
                        index.requireMissingBeforeScripts(session)
                        prepared
                    }
                }
                val receipt = target.inTransaction(writable = true) { session ->
                    scripts.runPending(session, emptyMap(), relationship = installed)?.evidence
                }
                receipt?.let { RelationshipReadiness(it) { session -> verifyReceipt(target, session, installed, it) } }
            }
            is IndexedBackfillStartup.Committed -> RelationshipReadiness(startup.receipt)
            IndexedBackfillStartup.Ready -> null
        }
    }

    internal class RelationshipReadiness(
        val receipt: String,
        val verify: ((DatabaseSessionEmbedded) -> Unit)? = null,
    )

    private fun finishRelationshipReadiness(target: DiskMigrationTarget, readiness: RelationshipReadiness) {
        readiness.verify?.let { verify ->
            target.inTransaction(writable = false) { session ->
                val state = readHistory(target, session)
                check(state.pendingIds.isEmpty() && state.relationshipReceipt == readiness.receipt) {
                    "${target.description}: relationship completion did not persist"
                }
                verify(session)
            }
        }
        clearReceipt(target, readiness.receipt)
        verifyReadinessHistory(target)
    }

    /** Completes the owned compound write, leaving its receipt for committed readiness. */
    internal fun commitIndependentWrites(target: DiskMigrationTarget): RelationshipReadiness? {
        val plan = checkNotNull(compoundLocal)
        val (state, installed, scalars) = target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            val receipt = state.relationshipReceipt
            check(receipt == null || state.pendingIds.isEmpty()) {
                "${target.description}: two-link readiness requires the completed catalog"
            }
            val installed = if (receipt == null) plan.acquireOriginal(session) else {
                check(plan.isOperationLocalReceipt(receipt)) {
                    "${target.description}: two-link readiness requires a compound receipt"
                }
                plan.verifyOperationLocalReceipt(session, receipt)
                null
            }
            // Both stock edge backings are part of the native proof.
            verifyRuntimeBackings(session, null)
            val scalars = ScalarSchemaMigration.preflight(
                runtimeDeclarations, session, plan.footprint, state.intermediates, requireUnchanged = true,
            )
            Triple(state, installed, scalars)
        }
        state.relationshipReceipt?.let { return RelationshipReadiness(it) }
        if (state.pendingIds.isEmpty()) return null
        val outcome = target.inTransaction(writable = true) { session ->
            scripts.runPending(session, scalars.writableFields, operationLocalLink = checkNotNull(installed))
        }
        return outcome?.let { RelationshipReadiness(it.evidence, it::verifyPersisted) }
    }

    private sealed interface RequiredStartup {
        class Direct(val installed: ExistingRelationshipMove.Installed?) : RequiredStartup
        class Staged(val coverage: ExistingRelationshipMove.OptionalCoverage?) : RequiredStartup
        class Committed(val receipt: String) : RequiredStartup
    }

    /** Runs the owned write kernel, leaving any direct-transition receipt for readiness. */
    internal fun commitRequiredRelationship(target: DiskMigrationTarget): RelationshipReadiness? {
        val plan = checkNotNull(required)
        val startup = target.inTransaction(writable = false) { session ->
            val state = readHistory(target, session)
            val receipt = state.relationshipReceipt
            val action = when {
                state.pendingIds.isNotEmpty() -> {
                    check(state.pendingIds == scripts.singlePreparedBackfillIds &&
                        state.optionalDirectedLinkPreparationPending && receipt == null) {
                        "${target.description}: direct required relationship needs the whole pending backfill catalog and no receipt"
                    }
                    RequiredStartup.Direct(plan.acquirePreparedOrAbsent(session))
                }
                receipt != null -> {
                    check(scripts.singlePreparedBackfillIds != null) {
                        "${target.description}: required relationship refuses an outstanding relationship receipt"
                    }
                    plan.verifyFinalizedReceipt(session, receipt)
                    RequiredStartup.Committed(receipt)
                }
                else -> RequiredStartup.Staged(plan.acquireOriginal(session))
            }
            // The native plan proves the footprint and built-in edge index if present.
            verifyRuntimeBackings(session, null)
            val stored = if (action is RequiredStartup.Direct && action.installed == null) null else plan.footprint
            ScalarSchemaMigration.preflight(
                runtimeDeclarations, session, plan.footprint, state.intermediates,
                storedRelationship = stored, requireUnchanged = true,
            )
            action
        }
        return when (startup) {
            is RequiredStartup.Direct -> {
                val installed = startup.installed ?: run {
                    prepareRelationship(target, plan.footprint.edgeLabels, plan::prepareAbsentLink)
                    target.inTransaction(writable = false) { session ->
                        checkNotNull(plan.acquirePreparedOrAbsent(session)) {
                            "${target.description}: required relationship preparation did not persist"
                        }
                    }
                }
                val receipt = target.inTransaction(writable = true) { session ->
                    checkNotNull(scripts.runPending(
                        session, emptyMap(), relationship = installed,
                        finalizeOutcome = { plan.finalizePrepared(session, it) },
                    )) { "${target.description}: required relationship backfill did not produce final evidence" }.evidence
                }
                RelationshipReadiness(receipt) { session -> plan.verifyFinalizedReceipt(session, receipt) }
            }
            is RequiredStartup.Staged -> {
                startup.coverage?.let { coverage ->
                    target.inTransaction(writable = true, operation = coverage::tighten)
                    target.inTransaction(writable = false) { session -> plan.verifyRequired(session) }
                }
                null
            }
            is RequiredStartup.Committed -> RelationshipReadiness(startup.receipt)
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
        val (state, original, local) = target.inTransaction(writable = false) { session ->
            // No legacy adoption and no recovery from an unmarked physical create.
            val state = readHistory(target, session)
            check(nativeIndex == null || state.pendingIds.isEmpty() && state.relationshipReceipt == null) {
                "${target.description}: native-index startup does not support pending migration work"
            }
            val receipt = state.relationshipReceipt
            val localReceipt = receipt != null && operationLocal?.isReceipt(receipt) == true
            val permission = if (state.pendingIds.isNotEmpty() && receipt == null) {
                operationLocal?.acquireOriginal(session)
            } else null
            val absent = permission?.installed == false
            val relations = when {
                state.optionalDirectedLinkPreparationPending -> acquirePreparedRelationship(session)
                permission != null -> permission.legacyInstalled?.let {
                    Relationships(checkNotNull(operationLocal).footprint, it)
                }
                localReceipt -> {
                    check(state.pendingIds.isEmpty()) {
                        "${target.description}: operation-local link readiness requires the completed catalog"
                    }
                    Relationships(checkNotNull(operationLocal).footprint, null)
                }
                else -> acquireOriginalRelationships(session)
            }
            check(!state.historicalLinkPending || state.optionalDirectedLinkPreparationPending || relations?.operation != null) {
                "${target.description}: pending scripts require installed historical link ${scripts.historicalLink?.name}"
            }
            receipt?.let { verifyReceipt(target, session, relations?.operation, it) }
            val installed = acquireInstalled(session, relations, state.intermediates, localAbsent = absent)
            check(independent == null || !installed.scalars.needsPreparation && !installed.scalars.needsFinalization) {
                "${target.description}: two-link startup does not reconcile scalar schema changes"
            }
            check(nativeIndex == null || !installed.scalars.needsPreparation && !installed.scalars.needsFinalization) {
                "${target.description}: native-index startup does not reconcile scalar schema changes"
            }
            UpgradePreflight(state, installed, permission)
        }
        state.relationshipReceipt?.let { clearReceipt(target, it) }

        val installed = if (state.optionalDirectedLinkPreparationPending && original.relationships == null) {
            val selection = checkNotNull(addition)
            prepareRelationship(target, selection.edgeLabels, selection::prepareAbsentLink)
            target.inTransaction(writable = false) { session ->
                val prepared = checkNotNull(acquirePreparedRelationship(session)) {
                    "${target.description}: new relationship preparation did not persist"
                }
                acquireInstalled(session, prepared, state.intermediates)
            }
        } else original
        val scalars = installed.scalars
        val needsAttempt = state.pendingIds.isNotEmpty() || scalars.needsFinalization
        if (scalars.needsPreparation) {
            target.inTransaction(writable = true, operation = scalars::prepare)
        }
        val outcome = if (needsAttempt) {
            target.inTransaction(writable = true) { session ->
                val moved = if (state.pendingIds.isEmpty()) null else {
                    val permission = local?.takeUnless { scalars.needsPreparation || scalars.needsFinalization }
                    scripts.runPending(
                        session, scalars.writableFields, relationship = installed.relationships?.operation,
                        operationLocalLink = permission,
                        finalizeOutcome = if (permission?.installed == false) { result ->
                            checkNotNull(result) { "${target.description}: pending scripts did not create the current link" }
                        } else null,
                    )
                }
                scalars.finalizeSchema(session)
                moved
            }
        } else null
        // Under the same launcher custody a verified footprint cannot change between read-only views.
        val verifiedLocalReceipt = state.relationshipReceipt?.let { operationLocal?.isReceipt(it) } == true
        val recheck = !verifiedLocalReceipt && (independent == null && scripts.historicalLink == null ||
            scalars.needsPreparation || needsAttempt || state.relationshipReceipt != null)
        return Prepared(installed, outcome, recheckRelationship = recheck)
    }

    private fun acquirePreparedRelationship(session: DatabaseSessionEmbedded): Relationships? =
        checkNotNull(addition).acquirePreparedOrAbsent(session)?.let { Relationships(checkNotNull(footprint), it) }

    private fun prepareRelationship(
        target: DiskMigrationTarget, labels: Set<String>, prepare: (DatabaseSessionEmbedded) -> Unit,
    ) {
        target.inTransaction(writable = true) { session ->
            prepare(session)
            session.applyIndices(edgeIndices(labels))
        }
    }

    private fun acquireOriginalRelationships(session: DatabaseSessionEmbedded): Relationships? {
        independent?.let {
            val installed = it.acquireOriginal(session)
            return Relationships(installed.footprint, installed.operation, installed)
        }
        val selection = relationship ?: return null
        val installed = if (selection.historicalOnly) selection.acquireOriginalOrAbsent(session)
            else selection.acquireOriginal(session)
        return installed?.let { Relationships(checkNotNull(footprint), it) }
    }

    private fun acquireInstalled(
        session: DatabaseSessionEmbedded,
        installed: Relationships?,
        historical: List<IntermediateScalarPlan>,
        localAbsent: Boolean = false,
    ): Installed {
        verifyRuntimeBackings(session, installed?.footprint)
        nativeIndex?.verifyInstalled(session)
        // A catalog claim is not permission to ignore an arbitrary edge or BAG declaration.
        val proved = installed?.footprint
        val scalars = ScalarSchemaMigration.preflight(
            runtimeDeclarations, session, if (addition != null || localAbsent) footprint else proved, historical,
            storedRelationship = proved, requireUnchanged = addition != null || localAbsent,
        )
        return Installed(scalars, installed)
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
        val local = operationLocal?.takeIf { it.isReceipt(receipt) }
        check(local != null || installed != null) { "${target.description}: relationship verification requires the installed binding" }
        try {
            if (local != null) local.verifyReceipt(session, receipt)
            else checkNotNull(installed).verifyPersistedOutcome(session, receipt)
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
            if (independent != null) independent.prepareNewStore(session)
            else modeledRelationship?.prepareNewStore(session)
            result.indices
        }
        target.inTransaction(writable = true) { session ->
            val edgeLabels = independent?.footprint?.edgeLabels ?: modeledRelationship?.edgeLabels.orEmpty()
            session.applyIndices(indices + edgeIndices(edgeLabels))
        }
        nativeIndex?.let { target.withSession(it::buildNew) }
        val initial = target.inTransaction(writable = false) { session ->
            // The initial catalog is recorded as skipped, never as pending producers.
            val relations = acquireOriginalRelationships(session)
            check(relationship?.historicalOnly != true || relations == null) {
                "${target.description}: historical-only relationship must be absent on a fresh store"
            }
            acquireInstalled(session, relations, retainedIntermediates).also { it.scalars.verifyPersisted(session) }
        }
        // Do not mark origin until committed V1 schema and runtime backings are verified.
        target.inTransaction(writable = true, operation = scripts::initializeNewDatabase)
        return initial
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
