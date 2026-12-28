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
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.applyIndices
import jetbrains.exodus.query.metadata.applySchema
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.withTx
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
    private val cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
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

    private sealed interface Preparation

    private class ClassAdditions(
        val classes: List<TypeDeclaration>,
        val history: ScalarMigrationScripts.HistoryState,
        val extra: ExtraIndexes,
    ) : Preparation

    private data class Preflight(
        val pending: Boolean,
        val scalars: ScalarSchemaMigration,
        val links: ExistingRelationshipMove.OperationLocalScope,
        val indexes: IndexChanges,
    ) : Preparation

    /** Only obsolete indexes are dropped. Client and surviving indexes remain live through scripts. */
    private data class IndexChanges(
        val installed: Set<String>,
        val obsolete: Set<String>,
        val client: Set<String>,
        val build: NativeLinkIndexes?,
    ) {
        fun removeObsolete(target: DiskMigrationTarget) {
            if (obsolete.isNotEmpty()) target.withSession { session ->
                for (name in obsolete) session.sharedContext.indexManager.dropIndex(session, name)
            }
        }

        fun buildMissing(target: DiskMigrationTarget, scripts: ScalarMigrationScripts) {
            if (build == null) return
            target.withSession { session ->
                // Confirm each nontransactional fill before advancing the marker to the next
                // name. A later failure must not invalidate earlier successful backings.
                build.buildPopulated(session, client) { name ->
                    session.withTx { scripts.markIndexBuild(it, name) }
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
        plan.indexes.buildMissing(target, scripts)
    }

    /**
     * New, empty vertex classes must be committed before binding their fields, inherited
     * index scopes and relationship endpoints. On a normal open the first read is sufficient.
     */
    private fun prepareExisting(target: DiskMigrationTarget): Preflight {
        val phase = target.inTransaction(writable = false) { session ->
            val history = readHistory(target, session)
            val additions = inspectEntityClasses(session)
            val extra = extraIndexes(session)
            if (additions.isEmpty()) return@inTransaction preflight(session, history, extra)
            ScalarSchemaMigration.checkClassExtension(storage, session, groups.footprint, history.intermediates,
                cleanup, extra.obsolete, additions.mapTo(hashSetOf()) { it.name })
            ClassAdditions(additions, history, extra)
        }
        return when (phase) {
            is Preflight -> phase
            is ClassAdditions -> {
                target.inTransaction(writable = true) { it.prepareNewEntityClasses(phase.classes) }
                target.inTransaction(writable = false) { preflight(it, phase.history, phase.extra) }
            }
        }
    }

    /** The target model and the installed schema determine preparation, never a script declaration. */
    private fun preflight(
        session: DatabaseSessionEmbedded, state: ScalarMigrationScripts.HistoryState, extra: ExtraIndexes,
    ): Preflight {
        val pending = state.pendingIds.isNotEmpty()
        val changes = planIndexes(session, extra)
        val current = if (changes.installed.isEmpty()) groups
            else ExistingRelationshipMove.selectOperationLocalGroups(storage, changes.installed)
        val links = current.acquireOriginal(session)
        verifyEdgeIndexes(session, links.installedFootprint)
        val scalars = ScalarSchemaMigration.preflight(
            storage, session, current.footprint, state.intermediates,
            storedRelationship = links.installedFootprint,
            declarations = runtimeDeclarations.takeIf { pending },
            cleanup = cleanup, allowCleanup = mayBuild, ignoredIndexes = changes.obsolete,
        )
        return Preflight(pending, scalars, links, changes)
    }

    private data class ExtraIndexes(val obsolete: Set<String>, val clients: Set<String>)

    /**
     * Application indexes have canonical names over declared vertex properties. Never infer
     * ownership by splitting names on underscores, or drop an unknown or internal backing.
     */
    private fun extraIndexes(session: DatabaseSessionEmbedded): ExtraIndexes {
        val planned = indexes?.names.orEmpty()
        val obsolete = linkedSetOf<String>()
        val clients = linkedSetOf<String>()
        for (index in session.sharedContext.indexManager.getIndexes(session)) {
            val definition = index.definition ?: continue
            val owner = definition.className ?: continue
            if (owner !in entityNames || index.name in planned) continue
            val fields = definition.properties
            if (fields.singleOrNull() == LOCAL_ID && index.name == legacyIndexName(owner, fields, false)) continue
            val cls = checkNotNull(session.schema.getClass(owner))
            val client = fields.any { field ->
                val property = checkNotNull(cls.getProperty(field)?.takeIf { it.name == field }) {
                    "Unknown field $owner.$field in index '${index.name}'"
                }
                cleanup.isClientProperty(property.ownerClass.name, field)
            }
            if (client) {
                clients.add(index.name)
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
        return ExtraIndexes(obsolete, clients)
    }

    private fun planIndexes(session: DatabaseSessionEmbedded, extra: ExtraIndexes): IndexChanges {
        val planned = indexes?.names.orEmpty()
        val (obsolete, clients) = extra
        val ignored = if (obsolete.isEmpty()) clients else obsolete + clients
        val existing = indexes?.inspect(session, allowMissing = mayBuild, allowPredecessor = true,
            ignoredIndexes = ignored).orEmpty()
        val installed = if (ignored.isEmpty()) existing else existing + ignored
        return IndexChanges(installed, obsolete, clients, indexes?.takeIf { existing.size < planned.size })
    }

    /** Separates the transactional boundary from post-commit DDL for interruption tests. */
    internal fun commitMigration(target: DiskMigrationTarget) =
        commitMigration(target, prepareExisting(target))

    private fun commitMigration(target: DiskMigrationTarget, plan: Preflight) {
        val (pending, scalars, links, changes) = plan
        changes.removeObsolete(target)
        if (scalars.needsPreparation) target.inTransaction(writable = true, operation = scalars::prepare)
        val finishLinks = links.requiresFinish()
        val relax = links.needsRelaxation || scalars.needsRelaxation
        if (!relax && !pending && !finishLinks && !scalars.needsFinalization) return
        target.inTransaction(writable = true) { session ->
            if (relax) links.prepareWriter(session, if (scalars.needsRelaxation) scalars::relaxSchema else null)
            if (pending) {
                scripts.runPending(session, scalars.writableFields, operationLocalLink = links,
                    requiredFields = scalars.requirements.onWrite)
            } else if (finishLinks) {
                // Model-only additions use the same writer without running or recording a script.
                links.open(session).finish()
            }
            scalars.finalizeSchema(session)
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
        // A failed initialization must not leave a database marked as ready.
        target.inTransaction(writable = true, operation = scripts::initializeNewDatabase)
    }

    private fun edgeIndices(labels: Set<String>) = labels.associateWith { label ->
        setOf(DeferredIndex(label, EDGE_KEYS, unique = true))
    }

    private fun inspectEntityClasses(session: DatabaseSessionEmbedded): List<TypeDeclaration> {
        val sequences = session.metadata.sequenceLibrary
        check(sequences.getSequence(CLASS_ID_SEQUENCE_NAME) != null) { "XD-1293: missing DNQ class ID sequence" }
        val classIds = HashSet<Int>(entityNames.size)
        val missing = mutableListOf<TypeDeclaration>()
        for ((name, type) in storage.declarations.types) {
            val cls = session.schema.getClass(name)
            if (cls == null) {
                check(mayBuild) { "XD-1293: missing DNQ class $name requires MIGRATE_EXISTING" }
                missing.add(type)
                continue
            }
            check(cls.name == name && cls.isVertexType) { "XD-1293: expected vertex $name, found ${cls.name}" }
            check(classIds.add(cls.requireClassId())) { "XD-1293: ambiguous DNQ class ID for $name" }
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

    private fun verifyEdgeIndexes(session: DatabaseSessionEmbedded, installed: RelationshipFootprint?) {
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
        val APPLICATION_INDEX_TYPES = setOf(SchemaClass.INDEX_TYPE.UNIQUE.name, SchemaClass.INDEX_TYPE.NOTUNIQUE.name)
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
