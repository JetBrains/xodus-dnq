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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.MigrationSlot
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.applyIndices
import jetbrains.exodus.query.metadata.applyIndicesNonTx
import jetbrains.exodus.query.metadata.applySchema
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.withTx
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.NativeLinkIndexes
import kotlinx.dnq.util.RelationshipScope
import kotlinx.dnq.util.RelationshipSchema
import kotlinx.dnq.util.prepareMigrationBootstrap

/** Owns all migration transactions. The target and launcher custody outlive this runner. */
internal class ScalarMigrationRunner(
    capture: CompleteDeclarationCapture,
    private val scripts: ScalarMigrationScripts,
    mode: DiskStartupMode,
    private val cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
) {
    init {
        require(!cleanup.purgeObsoleteData || mode == DiskStartupMode.MIGRATE_EXISTING) {
            "purgeObsoleteData requires MIGRATE_EXISTING"
        }
    }

    private val schema = MigrationSchemaPlan(capture, scripts.retainedIntermediates())
    private val indexes get() = schema.indexes
    private val relationships get() = schema.relationships
    private val types = capture.declarations.types
    private val entityNames = types.keys
    private val mayBuild = mode == DiskStartupMode.MIGRATE_EXISTING
    private val bootstrap = if (mode == DiskStartupMode.CREATE_ONLY) {
        schema.scalars.prepareMigrationBootstrap()
    } else null

    private sealed interface Preparation

    private class ClassChanges(
        val classes: List<TypeDeclaration>,
        val reparents: List<EmptyClassReparent>,
        val restores: List<RetiredBagRestore>,
        val history: ScalarMigrationScripts.HistoryState,
        val extra: ExtraIndexes,
        val pairing: Map<String, String?>?,
    ) : Preparation

    private data class Preflight(
        val pending: Boolean,
        val scalars: ScalarSchemaMigration,
        val links: RelationshipScope,
        val indexes: IndexChanges,
        val pairing: Map<String, String?>,
        val retirement: MigrationRetirement?,
    ) : Preparation

    /** Only obsolete indexes are dropped. Client and surviving indexes remain live through scripts. */
    private data class IndexChanges(
        val installed: Set<String>,
        val obsolete: Set<String>,
        val client: Set<String>,
        val build: NativeLinkIndexes?,
        val missingSets: List<DeferredIndex>,
    ) {
        fun removeObsolete(target: DiskMigrationTarget) {
            if (obsolete.isNotEmpty()) target.withSession { session ->
                for (name in obsolete) session.sharedContext.indexManager.dropIndex(session, name)
            }
        }

        fun buildMissing(target: DiskMigrationTarget, scripts: ScalarMigrationScripts) {
            if (build == null && missingSets.isEmpty()) return
            target.withSession { session ->
                // Confirm each nontransactional fill before advancing the marker to the next
                // name. A later failure must not invalidate earlier successful backings.
                build?.buildPopulated(session, client) { name ->
                    session.withTx { scripts.markIndexBuild(it, name) }
                }
                for (request in missingSets) {
                    session.withTx { scripts.markIndexBuild(it, request.indexName) }
                    session.applyIndicesNonTx(mapOf(request.ownerVertexName to setOf(request)))
                }
                session.withTx { scripts.markIndexBuild(it, null) }
            }
        }
    }

    fun prepareForRuntime(target: DiskMigrationTarget) {
        if (target.exclusivelyCreated) {
            initialize(target)
            return
        }
        val plan = prepareExisting(target)
        commitMigration(target, plan)
        // Scripts, their IDs and final constraints committed together. Only external DDL remains.
        if (plan.scalars.needsCleanup) target.withSession(plan.scalars::cleanup)
        plan.retirement?.cleanSchema(target, plan.links)
        plan.indexes.buildMissing(target, scripts)
    }

    /**
     * New, empty vertex classes must be committed before binding their fields, inherited
     * index scopes and relationship endpoints. On a normal open the first read is sufficient.
     */
    private fun prepareExisting(target: DiskMigrationTarget): Preflight {
        val phase = target.inTransaction(writable = false) { session ->
            val history = readHistory(target, session)
            val obsolete = if (mayBuild) session.obsoleteEntityTypes(entityNames, cleanup) else emptyMap()
            if (!cleanup.purgeObsoleteData && history.pendingIds.isEmpty()) session.requireEmptyObsoleteTypes(obsolete.keys)
            val reparents = mutableListOf<EmptyClassReparent>()
            val additions = inspectEntityClasses(session, reparents, obsolete.keys)
            check(mayBuild || reparents.isEmpty()) { "Changing class parents requires MIGRATE_EXISTING" }
            val extra = extraIndexes(session, obsolete)
            val restores = extra.bindings.relationships.retiredBagsToRestore(session)
            if (additions.isEmpty() && reparents.isEmpty() && restores.isEmpty()) {
                return@inTransaction preflight(session, history, extra)
            }
            val pairing = if (reparents.isEmpty() && restores.isEmpty()) {
                checkClassChanges(session, history, extra, additions.mapTo(hashSetOf()) { it.name })
            } else null
            ClassChanges(additions, reparents, restores, history, extra, pairing)
        }
        return when (phase) {
            is Preflight -> phase
            is ClassChanges -> {
                val pairing = target.inTransaction(writable = true) { session ->
                    if (phase.classes.isNotEmpty()) session.prepareNewEntityClasses(phase.classes)
                    if (phase.pairing != null) return@inTransaction phase.pairing
                    if (phase.reparents.isNotEmpty()) session.reparentEmptyClasses(phase.reparents)
                    if (phase.restores.isNotEmpty()) session.restoreRetiredBags(phase.restores)
                    // Validate the changed hierarchy and restored links before allowing the writer to commit.
                    checkClassChanges(session, phase.history, phase.extra, emptySet())
                }
                target.inTransaction(writable = false) { preflight(it, phase.history, phase.extra, pairing) }
            }
        }
    }

    private fun checkClassChanges(
        session: DatabaseSessionEmbedded, history: ScalarMigrationScripts.HistoryState,
        extra: ExtraIndexes, additions: Set<String>,
    ): Map<String, String?> {
        val retained = ScalarSchemaMigration.checkClassExtension(schema, session, history.intermediates,
            cleanup, extra.obsolete, additions, extra.obsoleteTypes.keys)

        val relationships = extra.bindings.relationships
        // Existing endpoints can be bound now, even when some descendants have yet to be
        // installed. Index names only filter footprint conflicts; admission still follows commit.
        if (relationships.groups.isNotEmpty()) {
            val admitted = indexes?.names.orEmpty() + extra.obsolete + extra.clients
            val reader = RelationshipSchema(session, admitted, preparing = additions)
            for (group in relationships.groups) {
                val installed = reader.inspect(group).installed
                if (installed) for (edge in group.edgeLabels) verifyEdgeIndex(session, edge)
            }
        }
        // Class preparation never changes edges. Reuse this decision rather than scanning a returning pair twice.
        return relationships.pairingChanges(session, retained)
    }

    /** The target model and the installed schema determine preparation, never a script declaration. */
    private fun preflight(
        session: DatabaseSessionEmbedded, state: ScalarMigrationScripts.HistoryState, extra: ExtraIndexes,
        pairing: Map<String, String?>? = null,
    ): Preflight {
        val pending = state.pendingIds.isNotEmpty()
        val changes = planIndexes(session, extra)
        val links = extra.bindings.relationships.acquireOriginal(session, admittedIndexes = changes.installed)
        for (edge in links.installedFootprint?.edgeLabels.orEmpty()) verifyEdgeIndex(session, edge)
        val scalars = ScalarSchemaMigration.preflight(
            schema, session, state.intermediates, storedRelationship = links.installedFootprint,
            cleanup = cleanup, allowCleanup = mayBuild, ignoredIndexes = changes.obsolete,
            obsoleteTypes = extra.obsoleteTypes.keys,
        )
        val retiring = scalars.retiringEdges
        if (!mayBuild) for (label in retiring) {
            val source = session.schema.getClass(label).getProperty("out").linkedClass
            check(source.getProperty("out_$label")?.isMandatory != true) {
                "Retiring required relationship $label requires MIGRATE_EXISTING"
            }
        }
        val retirement = if (mayBuild) MigrationRetirement(schema, cleanup, extra.obsoleteTypes,
            extra.protectedSlots, retiring) else null
        return Preflight(pending, scalars, links, changes,
            pairing ?: relationships.pairingChanges(session, scalars.retainedEdges), retirement)
    }

    private data class ExtraIndexes(
        val obsolete: Set<String>, val clients: Set<String>,
        val protectedSlots: Set<MigrationSlot>, val obsoleteTypes: Map<String, TypeDeclaration>,
        val bindings: MigrationSchemaPlan.Bindings,
    )

    /**
     * Application indexes have canonical names over declared vertex properties. Never infer
     * ownership by splitting names on underscores, or drop an unknown or internal backing.
     */
    private fun extraIndexes(session: DatabaseSessionEmbedded, obsoleteTypes: Map<String, TypeDeclaration>): ExtraIndexes {
        val planned = indexes?.names.orEmpty()
        val obsolete = linkedSetOf<String>()
        val clients = linkedSetOf<String>()
        val protectedSlots = hashSetOf<MigrationSlot>()
        for (index in session.sharedContext.indexManager.getIndexes(session)) {
            val definition = index.definition ?: continue
            val owner = definition.className ?: continue
            val set = schema.setIndexes[index.name]
            if (set != null) {
                check(owner == set.ownerVertexName && index.type == SchemaClass.INDEX_TYPE.NOTUNIQUE.name &&
                    !index.isRebuilding && definition.isAutomatic && definition.properties.singleOrNull() == set.properties.single()) {
                    "Incompatible set index ${index.name}"
                }
                clients.add(index.name)
                continue
            }
            if (owner !in entityNames && owner !in obsoleteTypes || index.name in planned) continue
            val fields = definition.properties
            if (fields.singleOrNull() == LOCAL_ID && index.name == legacyIndexName(owner, fields, false)) continue
            val cls = checkNotNull(session.schema.getClass(owner))
            val client = fields.any { field ->
                val property = checkNotNull(cls.getProperty(field)?.takeIf { it.name == field }) {
                    "Unknown field $owner.$field in index '${index.name}'"
                }
                cleanup.isClientProperty(property.ownerClass.name, field) ||
                    (property.type == LINKBAG &&
                        property.linkedClass?.let { edge ->
                            val other = edge.getProperty(Edge.DIRECTION_IN)?.linkedClass
                            other != null && cleanup.isClientProperty(other.name, "in_${edge.name}")
                        } == true)
            }
            if (client) {
                check(owner !in obsoleteTypes) { "Cannot remove class $owner with client index ${index.name}" }
                clients.add(index.name)
                for (field in fields) {
                    val property = checkNotNull(cls.getProperty(field)) { "Unknown client index field $owner.$field" }
                    protectedSlots.add(MigrationSlot(property.ownerClass.name, property.name))
                }
                continue
            }
            check(fields.isNotEmpty() && definition.isAutomatic && LOCAL_ID !in fields &&
                index.type in APPLICATION_INDEX_TYPES && !index.isRebuilding &&
                index.name == legacyIndexName(owner, fields, index.isUnique) &&
                planned.none { index.name.equals(it, ignoreCase = true) }
            ) { "Unexpected application index '${index.name}' on [$owner]" }
            obsolete.add(index.name)
        }
        check(mayBuild || obsolete.isEmpty()) { "Obsolete application indexes $obsolete require MIGRATE_EXISTING" }
        return ExtraIndexes(obsolete, clients, protectedSlots, obsoleteTypes, schema.beforeRemoval(obsoleteTypes))
    }

    private fun planIndexes(session: DatabaseSessionEmbedded, extra: ExtraIndexes): IndexChanges {
        val planned = indexes?.names.orEmpty()
        val (obsolete, clients) = extra
        val ignored = if (obsolete.isEmpty()) clients else obsolete + clients
        val existing = extra.bindings.indexes?.inspect(session, allowMissing = mayBuild, allowPredecessor = true,
            ignoredIndexes = ignored).orEmpty()
        val installed = if (ignored.isEmpty()) existing else existing + ignored
        val missingSets = schema.setIndexes.values.filter { it.indexName !in clients }
        check(mayBuild || missingSets.isEmpty()) { "Missing set indexes require MIGRATE_EXISTING: $missingSets" }
        return IndexChanges(installed, obsolete, clients, indexes?.takeIf { existing.size < planned.size }, missingSets)
    }

    /** Separates the transactional boundary from post-commit DDL for interruption tests. */
    internal fun commitMigration(target: DiskMigrationTarget) =
        commitMigration(target, prepareExisting(target))

    private fun commitMigration(target: DiskMigrationTarget, plan: Preflight) {
        val (pending, scalars, links, changes, pairing, retirement) = plan
        changes.removeObsolete(target)
        if (scalars.needsPreparation) target.inTransaction(writable = true, operation = scalars::prepare)
        val finishLinks = links.requiresFinish
        val prepare = scalars.needsRelaxation || retirement?.needsWriter == true
        if (!prepare && !links.needsRelaxation && !pending && !finishLinks && !scalars.needsFinalization && pairing.isEmpty()) return
        target.inTransaction(writable = true) { session ->
            val retired = retirement?.retired.orEmpty()
            if (links.needsRelaxation || scalars.needsRelaxation || retired.isNotEmpty()) {
                links.prepareWriter(session, retired, if (scalars.needsRelaxation) scalars::relaxSchema else null)
            }
            if (pending) {
                scripts.runPending(session, scalars.writableFields, operationLocalLink = links,
                    requiredFields = schema.requiredFields, retirement = retirement)
            } else if (finishLinks) {
                // Model-only additions use the same writer without running or recording a script.
                links.open(session).finish()
            }
            retirement?.finish(session, links)
            scalars.finalizeSchema(session)
            session.applyPairingChanges(pairing)
        }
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

    private fun initialize(target: DiskMigrationTarget) {
        val model = checkNotNull(bootstrap) { "XD-1293: missing plan for exclusively created database" }
        val indices = target.inTransaction(writable = true) { session ->
            val result = session.applySchema(model, indexForEverySimpleProperty = false, useBatchedSequenceAcquisition = true)
            check(result.indices.values.all { requests ->
                requests.all { !it.unique && it.properties.size == 1 &&
                    (LOCAL_ID in it.properties || schema.setIndexes[it.indexName] == it) }
            }) {
                "XD-1293: unsupported application index requested during bootstrap"
            }
            // Normal DNQ's untyped link setup does not establish exact endpoint referents.
            val pairing = relationships.pairingChanges(session)
            relationships.prepareNewStore(session)
            session.applyPairingChanges(pairing)
            result.indices
        }
        target.inTransaction(writable = true) { session ->
            session.applyIndices(indices + edgeIndices(relationships.footprint.edgeLabels))
        }
        indexes?.let { indexes ->
            target.withSession { indexes.buildPopulated(it, schema.setIndexes.keys) }
        }
        // A failed initialization must not leave a database marked as ready.
        target.inTransaction(writable = true, operation = scripts::initializeNewDatabase)
    }

    private fun edgeIndices(labels: Set<String>) = labels.associateWith { label ->
        setOf(DeferredIndex(label, EDGE_KEYS, unique = true))
    }

    private fun inspectEntityClasses(
        session: DatabaseSessionEmbedded, reparents: MutableList<EmptyClassReparent>, obsolete: Set<String>,
    ): List<TypeDeclaration> {
        val installed = if (obsolete.isEmpty()) entityNames else entityNames + obsolete
        val sequences = session.metadata.sequenceLibrary
        check(sequences.getSequence(CLASS_ID_SEQUENCE_NAME) != null) { "XD-1293: missing DNQ class ID sequence" }
        val classIds = HashSet<Int>(entityNames.size)
        val missing = mutableListOf<TypeDeclaration>()
        for ((name, type) in types) {
            val cls = session.schema.getClass(name)
            if (cls == null) {
                check(mayBuild) { "XD-1293: missing DNQ class $name requires MIGRATE_EXISTING" }
                missing.add(type)
                continue
            }
            check(cls.name == name && cls.isVertexType) { "XD-1293: expected vertex $name, found ${cls.name}" }
            check(classIds.add(cls.requireClassId())) { "XD-1293: ambiguous DNQ class ID for $name" }
            session.planReparent(cls, type, installed)?.let(reparents::add)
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
        if (missing.isNotEmpty()) session.checkNewEntityClasses(missing, classIds)
        return missing
    }

    private fun verifyEdgeIndex(session: DatabaseSessionEmbedded, edge: String) {
        val indexName = legacyIndexName(edge, EDGE_KEYS, unique = true)
        val index = session.sharedContext.indexManager.getIndex(session, indexName)
        val definition = index?.definition
        check(index?.type == SchemaClass.INDEX_TYPE.UNIQUE.name && definition?.className == edge &&
            definition.properties == EDGE_FIELDS && definition.types.size == EDGE_FIELDS.size &&
            definition.types.all { it == PropertyTypeInternal.LINK }) {
            "XD-1293: missing or incompatible DNQ relationship index $indexName"
        }
    }

    private companion object {
        val APPLICATION_INDEX_TYPES = setOf(SchemaClass.INDEX_TYPE.UNIQUE.name, SchemaClass.INDEX_TYPE.NOTUNIQUE.name)
        val EDGE_FIELDS = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
        val EDGE_KEYS = EDGE_FIELDS.toSet()
    }
}

internal fun <T> DiskMigrationTarget.inTransaction(writable: Boolean, operation: (DatabaseSessionEmbedded) -> T): T =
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
