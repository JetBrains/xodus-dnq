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
package kotlinx.dnq.util

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.storage.Storage
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.ChildEnd
import jetbrains.exodus.query.metadata.AssociationEndType.ParentEnd
import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName
import kotlinx.dnq.migration.OPPOSITE
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd
import kotlinx.dnq.migration.RETIRED_BAG
import kotlinx.dnq.migration.markRetiredRelationships
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.LinkStorageRole.OUTGOING

/** The group used by the writer may have weaker bounds than the final model. */
internal class RelationshipLayout(
    val group: RelationshipGroup,
    val installed: Boolean,
    val finalGroup: RelationshipGroup = group,
    val tightening: Set<String> = emptySet(),
    val relaxing: Set<String> = emptySet(),
)

/** A committed schema decision. Never retain native schema objects across the transaction boundary. */
internal class RelationshipScope private constructor(
    private val plan: RelationshipPlan,
    private val layouts: List<RelationshipLayout>,
    private val storage: Storage,
    private val admittedIndexes: Set<String>,
) {
    val declaredTypes: Map<String, TypeDeclaration> get() = plan.capture.declarations.types
    val needsFinalization = layouts.any { it.tightening.isNotEmpty() }
    val needsRelaxation = layouts.any { it.relaxing.isNotEmpty() }
    val hasAbsent = layouts.any { !it.installed }
    val requiresFinish = hasAbsent || needsFinalization
    val installedFootprint = if (!hasAbsent) plan.footprint else
        layouts.filter { it.installed }.map { it.group }.takeIf { it.isNotEmpty() }?.let { RelationshipPlan.footprint(it) }
    private var preparedSchema: OwnedRelationshipSchema? = null
    private val historicalEdges = linkedSetOf<String>()
    private var protectedHistoricalEdges: Set<String> = emptySet()

    fun protectHistoricalEdges(labels: Set<String>) {
        protectedHistoricalEdges = labels
    }

    val createdHistoricalEdges: Set<String> get() = historicalEdges

    companion object {
        fun prepare(
            plan: RelationshipPlan, session: DatabaseSessionEmbedded, admittedIndexes: Set<String>, work: RelationshipWork?,
        ): RelationshipScope {
            requireCommitted(session)
            if (plan.groups.isEmpty()) return RelationshipScope(plan, emptyList(), session.storage, admittedIndexes)
            val schema = RelationshipSchema(session, admittedIndexes, work)
            val layouts = plan.groups.map(schema::inspect)
            return RelationshipScope(plan, layouts, session.storage, admittedIndexes)
        }

        private fun requireCommitted(session: DatabaseSessionEmbedded, owned: OwnedRelationshipSchema? = null) {
            requireCallerView(session, owned)
            val tx = session.activeTransaction
            check(tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty()) {
                "Relationship evidence requires a clean committed view"
            }
        }

        private fun requireCallerView(session: DatabaseSessionEmbedded, owned: OwnedRelationshipSchema? = null) {
            val tx = session.activeTransaction
            check(session.isActiveOnCurrentThread && tx.isActive &&
                (owned?.isCurrent(session) ?: (session.txSchemaState == null)) &&
                session.effectiveReadAtomicOperation === tx.atomicOperation && !tx.isCallBackProcessingInProgress &&
                session.hooks.isEmpty()) { "Relationship operation requires the original unfiltered caller view" }
        }
    }

    /** The scalar and relationship changes must belong to this same writer. */
    fun prepareWriter(
        session: DatabaseSessionEmbedded, retiring: Set<String> = emptySet(),
        prepareSchema: ((DatabaseSessionEmbedded) -> Unit)? = null,
    ) {
        check(session.storage === storage && preparedSchema == null) { "Wrong target or already prepared relationship writer" }
        require(needsRelaxation || prepareSchema != null || retiring.isNotEmpty()) { "No schema preparation requested" }
        requireCommitted(session)
        val owned = OwnedRelationshipSchema(session)
        if (prepareSchema != null) {
            owned.applyKnownChanges { prepareSchema(session) }
            requireCommitted(session, owned)
        }
        for (layout in layouts) if (layout.relaxing.isNotEmpty()) {
            owned.changeBounds(session, layout.group, layout.relaxing, required = false)
        }
        // Custom edge metadata can stage native record operations. Establish the clean
        // writer before marking retirements, then keep the same owned schema for scripts.
        if (retiring.isNotEmpty()) owned.applyKnownChanges { session.markRetiredRelationships(retiring) }
        preparedSchema = owned
    }

    fun open(session: DatabaseSessionEmbedded, work: RelationshipWork? = null): RelationshipOperations {
        check(session.storage === storage) { "Wrong operation-local relationship target" }
        val owned = preparedSchema
        check(!needsRelaxation || owned != null) { "Relationship writer has not prepared required relaxation" }
        requireCallerView(session, owned)
        val schema = owned ?: OwnedRelationshipSchema(session)
        schema.work = work
        historicalEdges.clear()
        return RelationshipOperations(plan, layouts, session, schema, admittedIndexes, historicalEdges, protectedHistoricalEdges)
    }
}

/** Read-only catalog binding, shared by every group in the same schema view. */
internal class RelationshipSchema(
    private val session: DatabaseSessionEmbedded,
    private val admittedIndexes: Set<String>,
    work: RelationshipWork? = null,
    private val preparing: Set<String> = emptySet(),
    private val ownedSchema: OwnedRelationshipSchema? = null,
) {
    private val catalog = RelationshipCatalog(session, work)

    fun inspect(group: RelationshipGroup): RelationshipLayout {
        val present = group.edgeLabels.any { session.schema.getClass(it) != null }
        // New pairs are installed together; existing pairs may change their minima independently.
        if (!present && !group.directedSingleton) {
            validate(group, present)
            return RelationshipLayout(group, present)
        }

        val tightening = mutableMapOf<String, AssociationEndCardinality>()
        val relaxing = mutableMapOf<String, AssociationEndCardinality>()
        for (end in group.directions) {
            val outgoing = end.edge.storage.single { it.role == OUTGOING }
            val bounds = checkNotNull(outgoing.bounds)
            val stored = catalog.facts.classes[outgoing.owner]?.declared?.get(outgoing.name)
            if (bounds.requiresLink && (!present || stored?.min == "0")) {
                tightening[end.label] = bounds.withRequiredLink(false)
            } else if (!bounds.requiresLink && present && stored?.min == "1") {
                relaxing[end.label] = bounds.withRequiredLink(true)
            }
        }
        val writer = group.withBounds(tightening)
        // Relaxing directions still have their original required flags in the inspected view.
        validate(writer.withBounds(relaxing), present)
        return RelationshipLayout(writer, present, group, tightening.keys, relaxing.keys)
    }

    /** Historical descriptions supply width; an active BAG supplies its exact installed minimum. */
    fun bindHistorical(group: RelationshipGroup, present: Boolean): RelationshipGroup {
        val installed = if (!present) group else group.withBounds(buildMap {
            for (end in group.directions) {
                val outgoing = end.edge.storage.single { it.role == OUTGOING }
                val storage = catalog.facts.classes[outgoing.owner]?.declared?.get(outgoing.name)
                if (storage?.min == "1") {
                    put(end.label, checkNotNull(outgoing.bounds).withRequiredLink(true))
                }
            }
        })
        validate(installed, present)
        return installed
    }

    /** Resolve at most one exact label in the child's lineage. The caller must check the actual pair on the child. */
    fun recoverParent(owners: List<String>, roles: ParentLinks): ScriptRelationship {
        val schema = session.schema
        val owner = owners.singleOrNull {
            schema.getClass(declaredEdgeClassName(it, roles.childToParent)) != null
        }
        check(owner != null) { "Missing or ambiguous historical parent role [${roles.childToParent}]" }
        val label = declaredEdgeClassName(owner, roles.childToParent)
        val edge = checkNotNull(schema.getClass(label))
        val parent = checkNotNull(edge.getProperty(Edge.DIRECTION_IN)?.linkedClass?.name) {
            "Missing declaring class for historical parent role [$label]"
        }
        val inverseLabel = declaredEdgeClassName(parent, roles.parentToChild)
        val inverse = checkNotNull(schema.getClass(inverseLabel)) { "Missing historical parent inverse [$inverseLabel]" }
        check(edge.getCustom(OPPOSITE)?.let { it == "$ChildEnd:$inverseLabel" } != false &&
            inverse.getCustom(OPPOSITE)?.let { it == "$ParentEnd:$label" } != false) {
            "Incompatible historical parent pairing [$label, $inverseLabel]"
        }
        val width = when (inverse.getCustom(RETIRED_BAG)) {
            "one" -> _0_1
            "many" -> _0_n
            null -> {
                val out = checkNotNull(catalog.facts.classes[parent]?.declared?.get("out_$inverseLabel")) {
                    "Missing historical parent inverse BAG [$inverseLabel]"
                }
                when (out.max) {
                    "1" -> _0_1
                    null -> _0_n
                    else -> error("Incompatible historical parent inverse width [$inverseLabel]")
                }
            }
            else -> error("Unknown historical parent inverse width [$inverseLabel]")
        }
        return ScriptRelationship(ScriptRelationshipEnd(owner, roles.childToParent, _0_1), parent,
            ScriptRelationshipEnd(parent, roles.parentToChild, width), aggregation = true)
    }

    fun validate(group: RelationshipGroup, present: Boolean = true) {
        val facts = catalog.facts
        // New descendants do not have committed extents yet. An installed edge, however,
        // cannot rely on preparation to provide either of its declaring endpoint classes.
        check(!present || group.vertexContexts.keys.none { it in preparing }) {
            "Installed relationship ${group.edgeLabels} references an unprepared endpoint"
        }
        for (contexts in group.vertexContexts.values) for (name in contexts) {
            if (name in preparing) continue
            val type = group.capture.declarations.types.getValue(name)
            val cls = session.schema.getClass(name)
            val parent = type.ancestors.lastOrNull() ?: "V"
            val bases = facts.classes[name]?.bases
            check(cls != null && cls.name == name && cls.isVertexType && (!cls.isAbstract || type.isAbstract) &&
                (cls.isAbstract || cls.collectionIds.isNotEmpty()) &&
                (bases?.singleOrNull() == parent || parent != "V" && bases?.size == 2 && "V" in bases && parent in bases)) {
                "Invalid directed endpoint class [$name]"
            }
        }
        catalog.verifyFootprint(group.edgeLabels, group.vertexContexts, group.fields, group.bags, admittedIndexes,
            group.exactStockDirected, group.ownership != null, present)
        if (!present) return

        for (direction in group.directions) {
            val label = direction.label
            if (session.schema.getClass(label)?.getCustom(RETIRED_BAG) == null) continue
            val keys = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
            val indexName = legacyIndexName(label, keys, unique = true)
            val index = session.sharedContext.indexManager.getIndex(session, indexName)
            val definition = index?.definition
            check(index?.name == indexName && index.type == SchemaClass.INDEX_TYPE.UNIQUE.name &&
                definition?.className == label && definition.properties == keys &&
                definition.fieldsToIndex == keys && definition.types.size == keys.size &&
                definition.types.all { it == PropertyTypeInternal.LINK }) {
                "Missing stock retired relationship index [$indexName]"
            }
        }

        val binder = YouTrackDbRelationshipOperationBinding(group.capture, group.mapping)
        for ((position, direction) in group.directions.withIndex()) {
            fun bind(source: String, target: String? = null) {
                val bound = binder.bind(session, group.selections[position], source, target, facts)
                if (bound is RelationshipOperationCheck.Rejected) error("${bound.failure} ${bound.context}: ${bound.reason}")
            }
            for (source in group.vertexContexts.getValue(direction.use.source)) if (source !in preparing) bind(source)
            for (target in group.vertexContexts.getValue(direction.use.target)) {
                if (target != direction.use.target && target !in preparing) bind(direction.use.source, target)
            }
        }
        for (field in group.storage) {
            val installed = session.schema.getClass(field.owner).getProperty(field.name)
            if (installed == null && field.role in setOf(OUTGOING, LinkStorageRole.INCOMING)) {
                val direction = group.directions.single { it.label == field.referent }
                val marker = session.schema.getClass(direction.label)?.getCustom(RETIRED_BAG)
                if (marker == if (direction.use.end.declaration.cardinality.isMultiple) "many" else "one") continue
            }
            check(installed != null) { "Missing relationship declaration [${field.owner}.${field.name}]" }
            check(!installed.isReadonly && installed.regexp == null && installed.defaultValue == null &&
                (field.bounds != null || installed.min == null && installed.max == null &&
                    !installed.isMandatory && !installed.isNotNull)) {
                "Unsupported relationship constraints: ${field.owner}.${field.name}"
            }
        }
        for (name in group.fields.keys) {
            if (name in preparing) continue
            val cls = checkNotNull(session.schema.getClass(name))
            if (name in group.edgeLabels) check(cls.isEdgeType && cls.collectionIds.isNotEmpty()) {
                "Missing concrete relationship extent for [$name]"
            }
            if (!cls.isAbstract) check(cls.collectionIds.all {
                    (it >= 0 && session.schema.getClassByCollectionId(it)?.name == name) ||
                        (name !in group.edgeLabels && ownedSchema?.ownsCreatedVertex(session, name, it) == true)
                }) {
                "Unknown relationship extent owner for [$name]"
            }
        }
    }
}

internal fun OwnedRelationshipSchema.install(session: DatabaseSessionEmbedded, group: RelationshipGroup): OwnedNewRelationshipLayout {
    YouTrackDbRelationshipSchemaPreparation(group.capture, group.selections, group.mapping).prepareNewStore(session)
    val keys = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
    for (label in group.edgeLabels) {
        check(ownsTransaction(session)) { "Relationship layout lost the owned writer" }
        session.schema.getClass(label).createIndex(legacyIndexName(label, keys, unique = true),
            SchemaClass.INDEX_TYPE.UNIQUE, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
    }
    return claimNewLayout(group.edgeLabels)
}

/** Install only native typed edge endpoints; retired vertex bags are intentionally absent. */
internal fun OwnedRelationshipSchema.installHistorical(
    session: DatabaseSessionEmbedded, group: RelationshipGroup, temporary: Boolean,
): OwnedNewRelationshipLayout {
    applyKnownChanges {
        for (direction in group.directions) {
            val label = direction.label
            val edge = session.schema.createClass(label, session.schema.getClass(direction.edge.base))
            val source = direction.use.source
            val target = direction.use.target
            edge.createProperty(Edge.DIRECTION_OUT, LINK, session.schema.getClass(source))
            edge.createProperty(Edge.DIRECTION_IN, LINK, session.schema.getClass(target))
            // Temporary peers are resolved from the writer's pending pairs and BAGs. Creating
            // and dropping an index with pending edits leaves a stale engine at YTDB commit.
            if (!temporary) {
                edge.createIndex(legacyIndexName(label, listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true),
                    SchemaClass.INDEX_TYPE.UNIQUE, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
            }
            edge.setCustom(RETIRED_BAG, if (direction.use.end.declaration.cardinality.isMultiple) "many" else "one")
        }
    }
    return claimNewLayout(group.edgeLabels)
}

internal fun OwnedRelationshipSchema.changeBounds(
    session: DatabaseSessionEmbedded, group: RelationshipGroup, labels: Set<String>, required: Boolean,
) = applyKnownChanges {
    for (end in group.directions) {
        if (end.label !in labels) continue
        val outgoing = end.edge.storage.single { it.role == OUTGOING }
        val bounds = checkNotNull(outgoing.bounds)
        val previous = bounds.withRequiredLink(!required)
        val property = session.schema.getClass(outgoing.owner).getProperty(outgoing.name)
        check(property.name == outgoing.name && property.ownerClass.name == outgoing.owner &&
            property.min == previous.minimumLinks && property.max == previous.maximumLinks &&
            property.isMandatory == previous.requiresLink && property.isNotNull == previous.requiresLink) {
            "Unexpected predecessor bounds for ${outgoing.owner}.${outgoing.name}"
        }
        property.setMin(bounds.withRequiredLink(required).minimumLinks)
        check(ownsTransaction(session)) { "Relationship minimum change lost the caller transaction" }
        property.setMandatory(required)
        check(ownsTransaction(session)) { "Relationship mandatory change lost the caller transaction" }
        property.setNotNull(required)
        check(ownsTransaction(session)) { "Relationship nullability change lost the caller transaction" }
    }
}
