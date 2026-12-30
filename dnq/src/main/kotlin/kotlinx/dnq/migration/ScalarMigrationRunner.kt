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

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.MigrationSlot
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.inPhysicalIndexView
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.rejection
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.RelationshipScope
import kotlinx.dnq.util.RelationshipSchema
import java.util.concurrent.CancellationException

/** Committed boundaries at which a process may stop without modifying transaction internals. */
internal enum class MigrationBoundary { CLASSES_PREPARED, BEFORE_INDEX, INDEX_BATCH_CREATED }

/** Owns all migration transactions. The target and launcher custody outlive this runner. */
internal class ScalarMigrationRunner(
    capture: CompleteDeclarationCapture,
    private val scripts: ScalarMigrationScripts,
    mode: DiskStartupMode,
    private val cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
    autoIndex: Boolean = false,
    private val allowRetirement: Boolean = mode.canMigrate,
    private val observe: (MigrationBoundary, String?) -> Unit = { _, _ -> },
) {
    init {
        require(!cleanup.purgeObsoleteData || allowRetirement && mode.canMigrate) {
            "purgeObsoleteData requires MIGRATE_EXISTING or CREATE_OR_MIGRATE"
        }
    }

    private val schema = MigrationSchemaPlan(capture, autoIndex)
    private val indexes get() = schema.indexes
    private val relationships get() = schema.relationships
    val linkLabels get() = schema.linkLabels
    private val types = capture.declarations.types
    private val entityNames = types.keys
    private val mayBuild = mode.canMigrate

    private sealed interface Preparation

    private class Recover(val names: Set<String>) : Preparation

    private class Rebind(
        val history: ScalarMigrationScripts.HistoryState,
        val extra: ExtraIndexes,
        val pairing: Map<String, String?>,
    ) : Preparation

    private data class Preflight(
        val history: ScalarMigrationScripts.HistoryState,
        val scalars: ScalarSchemaMigration,
        val links: RelationshipScope,
        val indexes: IndexChanges,
        val pairing: Map<String, String?>,
        val retirement: MigrationRetirement?,
        val protectedSlots: Set<MigrationSlot>,
    ) : Preparation

    /** Only obsolete indexes are dropped. Client and surviving indexes remain live through scripts. */
    private data class IndexChanges(
        val installed: Set<String>,
        val obsolete: Set<String>,
        val client: Set<String>,
        val missing: Set<String>,
        val missingSets: List<DeferredIndex>,
    ) {
        val batch = if (missingSets.isEmpty()) missing else missing + missingSets.map { it.indexName }
    }

    fun prepareForRuntime(target: DiskMigrationTarget) {
        if (target.exclusivelyCreated) {
            initialize(target)
            return
        }
        val plan = migrateExisting(target)
        target.recovery = MigrationRecovery.CLEANUP_PENDING
        if (plan.scalars.needsCleanup) target.withSession(plan.scalars::cleanup)
        plan.retirement?.cleanSchema(target, plan.links)
        if (plan.indexes.batch.isNotEmpty()) {
            target.recovery = MigrationRecovery.INDEXES_UNCONFIRMED
            val duplicate = try {
                buildMissing(target, plan.indexes)
            } catch (failure: Exception) {
                if (plan.history.abandonedBuild) throw recoveryFailure("refill or confirmation", failure)
                throw failure
            }
            if (duplicate != null) throw duplicate
        }
    }

    /**
     * New, empty vertex classes must be committed before binding their fields, inherited
     * index scopes and relationship endpoints. On a normal open the first read is sufficient.
     */
    private fun migrateExisting(target: DiskMigrationTarget, dropped: Set<String>? = null): Preflight {
        // Ordinary startup still shares its preflight and writer. Interrupted batches
        // use a committed drop boundary before the writer may access application data.
        val phase = prepareExisting(target, dropped)
        return when (phase) {
            is Preflight -> phase
            is Recover -> migrateExisting(target, dropped = phase.names)
            is Rebind -> {
                observe(MigrationBoundary.CLASSES_PREPARED, null)
                target.inTransaction { session ->
                    preflight(session, phase.history, phase.extra, phase.pairing).also { applyMigration(target, session, it) }
                }
            }
        }
    }

    private fun prepareExisting(target: DiskMigrationTarget, dropped: Set<String>?): Preparation {
        var recovering = dropped != null
        try {
            return target.inTransaction { session ->
                val history = readHistory(target, session)
                val reserved = history.indexBuild
                if (dropped != null) {
                    check(reserved == dropped) { "Interrupted index marker changed after drop" }
                    val manager = session.sharedContext.indexManager
                    check(dropped.none {
                        session.schema.indexExists(it) || manager.getIndex(session, it) != null || manager.getIndex(it) != null
                    }) { "Interrupted index drop did not commit" }
                } else if (reserved.isNotEmpty()) {
                    recovering = true
                    if (!mayBuild || !allowRetirement || !target.mode.canMigrate) {
                        throw IndexRecoveryRefused("Unconfirmed index build $reserved: requires authorized MIGRATE_EXISTING")
                    }
                    if (dropUnconfirmedIndexes(session, reserved)) return@inTransaction Recover(reserved)
                }
                // A failed unique fill can have no surviving registration. In that case
                // a new same-release script may repair the data before we try filling again.
                recovering = false
                prepareWriter(target, session, history)
            }
        } catch (failure: Exception) {
            if (recovering) throw recoveryFailure("validation or drop", failure)
            throw failure
        }
    }

    private fun prepareWriter(
        target: DiskMigrationTarget, session: DatabaseSessionEmbedded, history: ScalarMigrationScripts.HistoryState,
    ): Preparation {
        val obsolete = if (mayBuild) session.obsoleteEntityTypes(entityNames, cleanup) else emptyMap()
        check(allowRetirement || obsolete.isEmpty()) { "Removing classes ${obsolete.keys} requires explicit migration" }
        if (!cleanup.purgeObsoleteData && history.pendingIds.isEmpty()) session.requireEmptyObsoleteTypes(obsolete.keys)
        val reparents = mutableListOf<EmptyClassReparent>()
        val additions = inspectEntityClasses(session, reparents, obsolete.keys)
        check(allowRetirement || reparents.isEmpty()) { "Changing class parents requires MIGRATE_EXISTING" }
        val extra = extraIndexes(session, obsolete)
        val restores = extra.bindings.relationships.retiredBagsToRestore(session)
        if (additions.isEmpty() && reparents.isEmpty() && restores.isEmpty()) {
            return preflight(session, history, extra).also { applyMigration(target, session, it) }
        }
        val pairing = if (reparents.isEmpty() && restores.isEmpty()) {
            checkClassChanges(session, extra, additions.mapTo(hashSetOf()) { it.name })
        } else null
        if (additions.isNotEmpty()) session.prepareNewEntityClasses(additions)
        if (reparents.isNotEmpty()) session.reparentEmptyClasses(reparents)
        if (restores.isNotEmpty()) session.restoreRetiredBags(restores)
        return Rebind(history, extra, pairing ?: checkClassChanges(session, extra, emptySet()))
    }

    private fun recoveryFailure(phase: String, failure: Exception): Exception =
        when (failure) {
            is IndexRecoveryRefused, is InterruptedException, is CancellationException -> failure
            else -> IndexRecoveryRefused("Unconfirmed index build: recovery $phase failed: ${failure.message}", failure)
        }

    /** Validate every reserved name before scheduling any drop. Never use these handles to read data. */
    private fun dropUnconfirmedIndexes(session: DatabaseSessionEmbedded, reserved: Set<String>): Boolean {
        val native = reserved intersect indexes?.names.orEmpty()
        val sets = reserved.mapNotNull(schema.setIndexes::get)
        check(native.size + sets.size == reserved.size) {
            "The recorded batch contains indexes outside the current application plan: ${reserved - native - sets.map { it.indexName }.toSet()}"
        }

        val inputs = buildMap<String, MutableSet<String>> {
            for ((owner, fields) in indexes?.recoveryInputs(native).orEmpty()) put(owner, fields.toMutableSet())
            for (request in sets) getOrPut(request.ownerVertexName) { linkedSetOf() }.add(request.properties.single())
        }
        val extra = extraIndexes(session, emptyMap())
        check(extra.obsolete.isEmpty()) { "Application index plan changed since the interrupted batch: ${extra.obsolete}" }
        for ((owner, fields) in inputs) requireRecoveryScope(session, owner, fields, extra.protectedSlots)
        for (request in sets) {
            val name = request.properties.single()
            val lookup = schema.scalars.getValue(request.ownerVertexName).lookups.getValue(name)
            val layout = checkNotNull(NativeNonPrimitiveScalarTarget.from(checkNotNull(lookup.selected).limits.declaration))
            val field = session.schema.getClass(request.ownerVertexName).getProperty(name)
            check(field.ownerClass.name == lookup.slot?.owner && NativeNonPrimitiveScalarTarget.matches(field, layout) &&
                field.isMandatory == lookup.mandatory && field.isNotNull == lookup.notNull
            ) { "Incompatible set field for interrupted index '${request.indexName}'" }
        }

        val registered = indexes?.inspect(session, allowMissing = true, allowPredecessor = false,
            ignoredIndexes = extra.clients, recoveryBatch = reserved).orEmpty()
        val registeredSets = if (schema.setIndexes.isEmpty()) emptySet() else session.inPhysicalIndexView<Set<String>>(
            { throw it.rejection("interrupted set indexes") },
        ) { view ->
            view.requireExactCatalogNames(reserved)
            buildSet {
                for (request in schema.setIndexes.values) {
                    val check = view.compareSet(request)
                    when {
                        check.status == COMPATIBLE -> if (request.indexName in reserved) add(request.indexName)
                        check.status == CONFIRMED_MISSING && request.indexName in reserved -> Unit
                        else -> throw check.rejection(request.indexName)
                    }
                }
            }
        }

        // Leave the marker unchanged through drop commit, refill, and every interruption.
        var dropped = false
        val manager = session.sharedContext.indexManager
        for (name in reserved) if (name in registered || name in registeredSets) {
            manager.dropIndex(session, name)
            dropped = true
        }
        return dropped
    }

    private fun requireRecoveryScope(
        session: DatabaseSessionEmbedded, owner: String, fields: Set<String>, protectedSlots: Set<MigrationSlot>,
    ) {
        val schema = session.schema
        val root = checkNotNull(schema.getClass(owner)?.takeIf { it.name == owner && it.isVertexType })
        val scope = types.values.filter { it.name == owner || owner in it.ancestors }
        val installed = root.allSubclasses.mapTo(hashSetOf(owner)) { it.name }
        check(scope.mapTo(hashSetOf()) { it.name } == installed) { "Interrupted index scope on '$owner' changed" }
        for (type in scope) {
            val cls = checkNotNull(schema.getClass(type.name)?.takeIf { it.name == type.name && it.isVertexType })
            val parent = type.ancestors.lastOrNull()
            val bases = cls.superClassesNames.toList()
            check(bases == listOfNotNull(SchemaClass.VERTEX_CLASS_NAME, parent) || parent != null && bases == listOf(parent)) {
                "Interrupted index scope on '$owner' has changed parents for ${type.name}"
            }
        }
        for (name in fields) {
            val field = checkNotNull(root.getProperty(name)?.takeIf { it.name == name })
            val peer = if (field.type == LINKBAG) {
                val edge = checkNotNull(field.linkedClass)
                val target = checkNotNull(edge.getProperty(Edge.DIRECTION_IN)?.linkedClass)
                checkNotNull(target.getProperty("in_${edge.name}"))
            } else null
            fun protected(owner: String, field: String) =
                cleanup.isClientProperty(owner, field) ||
                    protectedSlots.isNotEmpty() && MigrationSlot(owner, field) in protectedSlots
            check(name != LOCAL_ID && !protected(field.ownerClass.name, name) &&
                (peer == null || !protected(peer.ownerClass.name, peer.name))
            ) { "Interrupted index input '$owner.$name' is client-owned, protected or reserved" }
        }
    }

    private fun checkClassChanges(
        session: DatabaseSessionEmbedded, extra: ExtraIndexes, additions: Set<String>,
    ): Map<String, String?> {
        val retained = ScalarSchemaMigration.checkClassExtension(schema, session,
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
        val changes = planIndexes(session, extra)
        if (state.abandonedBuild && !changes.batch.containsAll(state.indexBuild)) {
            throw IndexRecoveryRefused("Interrupted index batch was not fully selected for refill: ${state.indexBuild}")
        }
        val links = extra.bindings.relationships.acquireOriginal(session, admittedIndexes = changes.installed)
        for (edge in links.installedFootprint?.edgeLabels.orEmpty()) verifyEdgeIndex(session, edge)
        val scalars = ScalarSchemaMigration.preflight(
            schema, session, storedRelationship = links.installedFootprint,
            cleanup = cleanup, allowCleanup = allowRetirement, ignoredIndexes = changes.obsolete,
            obsoleteTypes = extra.obsoleteTypes.keys,
        )
        val retiring = scalars.retiringEdges
        links.protectHistoricalEdges(scalars.protectedEdges)
        if (!allowRetirement) for (label in retiring) {
            val source = session.schema.getClass(label).getProperty("out").linkedClass
            check(source.getProperty("out_$label")?.isMandatory != true) {
                "Retiring required relationship $label requires MIGRATE_EXISTING"
            }
        }
        val retirement = if (allowRetirement) MigrationRetirement(schema, cleanup, extra.obsoleteTypes,
            extra.protectedSlots, retiring) else null
        return Preflight(state, scalars, links, changes,
            pairing ?: relationships.pairingChanges(session, scalars.retainedEdges), retirement, extra.protectedSlots)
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
                verifySetIndex(session, set)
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
        check(allowRetirement || obsolete.isEmpty()) { "Obsolete application indexes $obsolete require MIGRATE_EXISTING" }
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
        val missing = if (existing.size == planned.size) emptySet() else planned - existing
        return IndexChanges(installed, obsolete, clients, missing, missingSets)
    }

    /** Separates the transactional boundary from post-commit DDL for interruption tests. */
    internal fun commitMigration(target: DiskMigrationTarget) {
        migrateExisting(target)
    }

    private fun applyMigration(target: DiskMigrationTarget, session: DatabaseSessionEmbedded, plan: Preflight) {
        target.recovery = MigrationRecovery.COMMIT_UNCERTAIN
        val (history, scalars, links, changes, pairing, retirement) = plan
        val retired = retirement?.retired.orEmpty()
        if (links.needsRelaxation || scalars.needsRelaxation || scalars.needsPreparation ||
            changes.obsolete.isNotEmpty() || retired.isNotEmpty()
        ) {
            links.prepareWriter(session, retired) { writer ->
                scalars.relaxSchema(writer)
                scalars.prepare(writer)
                // Retire constraints before the first script but restore them on any writer abort.
                for (name in changes.obsolete) writer.sharedContext.indexManager.dropIndex(writer, name)
            }
        }
        if (history.pendingIds.isNotEmpty()) {
            scripts.runPending(session, scalars.writableFields, operationLocalLink = links,
                requiredFields = schema.requiredFields, retirement = retirement,
                historical = HistoricalScalarAccess(schema, cleanup, plan.protectedSlots))
        } else if (links.requiresFinish) {
            links.open(session).finish()
        }
        if (retirement?.needsWriter == true) retirement.finish(session, links)
        scalars.finalizeSchema(session)
        session.applyPairingChanges(pairing)
        if (changes.batch.isNotEmpty()) scripts.markIndexBuild(session, changes.batch)
    }

    /** The writer durably reserved all missing names. Never start a transaction per index. */
    private fun buildMissing(target: DiskMigrationTarget, changes: IndexChanges): UniqueIndexViolationException? {
        val duplicate = try {
            target.withSession { session ->
                if (changes.missing.isNotEmpty()) checkNotNull(indexes).createMissing(session, changes.missing) {
                    observe(MigrationBoundary.BEFORE_INDEX, it)
                }
                for (request in changes.missingSets) {
                    check(!session.isTxActive)
                    val owner = checkNotNull(session.schema.getClass(request.ownerVertexName))
                    observe(MigrationBoundary.BEFORE_INDEX, request.indexName)
                    owner.createIndex(request.indexName, SchemaClass.INDEX_TYPE.NOTUNIQUE, request.properties.single())
                }
                observe(MigrationBoundary.INDEX_BATCH_CREATED, null)
            }
            null
        } catch (failure: UniqueIndexViolationException) {
            // A known duplicate is recoverable if its failed registration is absent. Confirm the
            // successful prefix as one batch so a repair script can reuse it without replay.
            if ((failure.cause as? RecordDuplicatedException)?.indexName !in changes.missing) throw failure
            failure
        }
        target.inTransaction { session ->
            val installed = indexes?.inspect(session, allowMissing = duplicate != null, allowPredecessor = false,
                ignoredIndexes = changes.client + schema.setIndexes.keys).orEmpty()
            if (duplicate != null) {
                val name = (duplicate.cause as RecordDuplicatedException).indexName
                if (name in installed || session.schema.indexExists(name)) throw duplicate
            } else {
                for (request in changes.missingSets) verifySetIndex(session, request)
            }
            scripts.markIndexBuild(session, emptySet())
        }
        return duplicate
    }

    /** Called only after every requested backing is ready. */
    fun admitNativeLookup(store: YTDBPersistentEntityStore) {
        indexes?.let { store.admitNativeLinkIndexLookups(it.lookups) }
    }

    private fun readHistory(target: DiskMigrationTarget, session: DatabaseSessionEmbedded): ScalarMigrationScripts.HistoryState =
        try {
            scripts.readState(session, inspectIndexRecovery = true)
        } catch (failure: RuntimeException) {
            throw IllegalStateException("${target.description}: ${failure.message}", failure)
        }

    private fun initialize(target: DiskMigrationTarget) {
        target.inTransaction { session ->
            session.createFreshSchema(schema, types.values)
        }
        target.buildFreshIndexes(schema)
        // Do not publish a baseline until all of its application backings are confirmed.
        target.inTransaction { session ->
            session.confirmFreshApplicationIndexes(schema)
            scripts.initializeNewDatabase(session)
            target.recovery = MigrationRecovery.COMMIT_UNCERTAIN
        }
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

    private companion object {
        val APPLICATION_INDEX_TYPES = setOf(SchemaClass.INDEX_TYPE.UNIQUE.name, SchemaClass.INDEX_TYPE.NOTUNIQUE.name)
    }
}

internal fun <T> DiskMigrationTarget.inTransaction(operation: (DatabaseSessionEmbedded) -> T): T =
    inTransaction(operation) { it }

internal fun <T, R> DiskMigrationTarget.inTransaction(operation: (DatabaseSessionEmbedded) -> T, committed: (T) -> R): R =
    ownedTransaction(readOnly = false, operation, committed)

internal fun <T> DiskMigrationTarget.readTransaction(operation: (DatabaseSessionEmbedded) -> T): T =
    ownedTransaction(readOnly = true, operation) { it }

private fun <T, R> DiskMigrationTarget.ownedTransaction(
    readOnly: Boolean, operation: (DatabaseSessionEmbedded) -> T, committed: (T) -> R,
): R = withSession { session ->
        if (readOnly) session.beginReadOnly() else session.begin()
        val tx = session.activeTransaction
        writeOutcome = WriteOutcome.UNKNOWN
        var committing = false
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
            if (readOnly) tx.rollback() else {
                committing = true
                tx.commit()
                writeOutcome = WriteOutcome.COMMITTED
            }
            result
        } catch (failure: Throwable) {
            // Never finish a replacement transaction and never retry a script or uncertain commit.
            if (session.activeTransactionOrNull === tx && tx.isActive) {
                try {
                    tx.rollback()
                    if (!committing && !readOnly) writeOutcome = WriteOutcome.ROLLED_BACK
                } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
        check(session.activeTransactionOrNull == null) { "XD-1293: startup transaction did not finish" }
        committed(result)
    }
