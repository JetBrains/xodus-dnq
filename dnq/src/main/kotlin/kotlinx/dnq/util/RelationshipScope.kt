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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.storage.Storage
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.LinkStorageRole.OUTGOING

/** The group used by the writer may have weaker bounds than the final model. */
internal class RelationshipLayout(
    val group: RelationshipGroup,
    val installed: Boolean,
    val tightenTo: RelationshipGroup? = null,
    val relax: Boolean = false,
)

/** A committed schema decision. Never retain native schema objects across the transaction boundary. */
internal class RelationshipScope private constructor(
    private val plan: RelationshipPlan,
    private val layouts: List<RelationshipLayout>,
    private val storage: Storage,
    private val admittedIndexes: Set<String>,
) {
    val needsFinalization = layouts.any { it.tightenTo != null }
    val needsRelaxation = layouts.any { it.relax }
    val hasAbsent = layouts.any { !it.installed }
    val requiresFinish = hasAbsent || needsFinalization
    val installedFootprint = if (!hasAbsent) plan.footprint else
        layouts.filter { it.installed }.map { it.group }.takeIf { it.isNotEmpty() }?.let { RelationshipPlan.footprint(it) }
    private var preparedSchema: OwnedRelationshipSchema? = null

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
    fun prepareWriter(session: DatabaseSessionEmbedded, relaxScalars: ((DatabaseSessionEmbedded) -> Unit)? = null) {
        check(session.storage === storage && preparedSchema == null) { "Wrong target or already prepared relationship writer" }
        require(needsRelaxation || relaxScalars != null) { "No schema relaxation requested" }
        requireCommitted(session)
        val owned = OwnedRelationshipSchema(session)
        if (relaxScalars != null) {
            owned.applyKnownChanges { relaxScalars(session) }
            requireCommitted(session, owned)
        }
        for (layout in layouts) if (layout.relax) {
            owned.changeBounds(session, layout.group, required = false)
        }
        preparedSchema = owned
    }

    fun open(session: DatabaseSessionEmbedded, work: RelationshipWork? = null): RelationshipOperations {
        check(session.storage === storage) { "Wrong operation-local relationship target" }
        val owned = preparedSchema
        check(!needsRelaxation || owned != null) { "Relationship writer has not prepared required relaxation" }
        requireCallerView(session, owned)
        val schema = owned ?: OwnedRelationshipSchema(session)
        schema.work = work
        return RelationshipOperations(plan, layouts, session, schema, admittedIndexes)
    }
}

/** Read-only catalog binding, shared by every group in the same schema view. */
internal class RelationshipSchema(
    private val session: DatabaseSessionEmbedded,
    private val admittedIndexes: Set<String>,
    work: RelationshipWork? = null,
) {
    private val catalog = RelationshipCatalog(session, work)

    fun inspect(group: RelationshipGroup): RelationshipLayout {
        val present = group.edgeLabels.any { session.schema.getClass(it) != null }
        val layout = if (group.directedSingleton) singleton(group, present) else RelationshipLayout(group, present)
        // A relaxation is still required in storage at this point, but is optional in the writer.
        validate(if (layout.relax) group.withBounds(_1) else layout.group, present)
        return layout
    }

    private fun singleton(group: RelationshipGroup, present: Boolean): RelationshipLayout {
        val outgoing = group.bags.single { it.role == OUTGOING }
        val stored = catalog.facts.classes[outgoing.owner]?.declared?.get(outgoing.name)
        val required = outgoing.bounds == _1
        return when {
            required && (!present || stored?.min == "0") -> RelationshipLayout(group.withBounds(_0_1), present, tightenTo = group)
            !required && present && stored?.min == "1" -> RelationshipLayout(group, installed = true, relax = true)
            else -> RelationshipLayout(group, present)
        }
    }

    /** Historical descriptors bind only already-installed directions and can never request DDL. */
    fun validate(group: RelationshipGroup, present: Boolean = true) {
        val facts = catalog.facts
        for (contexts in group.vertexContexts.values) for (name in contexts) {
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

        val binder = YouTrackDbRelationshipOperationBinding(group.capture, group.mapping)
        for ((position, direction) in group.directions.withIndex()) {
            fun bind(source: String, target: String? = null) {
                val bound = binder.bind(session, group.selections[position], source, target, facts)
                if (bound is RelationshipOperationCheck.Rejected) error("${bound.failure} ${bound.context}: ${bound.reason}")
            }
            for (source in group.vertexContexts.getValue(direction.use.source)) bind(source)
            for (target in group.vertexContexts.getValue(direction.use.target)) {
                if (target != direction.use.target) bind(direction.use.source, target)
            }
        }
        for (field in group.storage) {
            val installed = session.schema.getClass(field.owner).getProperty(field.name)
            check(!installed.isReadonly && installed.regexp == null && installed.defaultValue == null &&
                (field.bounds != null || installed.min == null && installed.max == null &&
                    !installed.isMandatory && !installed.isNotNull)) {
                "Unsupported relationship constraints: ${field.owner}.${field.name}"
            }
        }
        for (name in group.fields.keys) {
            val cls = checkNotNull(session.schema.getClass(name))
            if (name in group.edgeLabels) check(cls.isEdgeType && cls.collectionIds.isNotEmpty()) {
                "Missing concrete relationship extent for [$name]"
            }
            if (!cls.isAbstract) check(cls.collectionIds.all { it >= 0 && session.schema.getClassByCollectionId(it)?.name == name }) {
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

internal fun OwnedRelationshipSchema.changeBounds(
    session: DatabaseSessionEmbedded, group: RelationshipGroup, required: Boolean,
) = applyKnownChanges {
    val outgoing = group.bags.single { it.role == OUTGOING }
    val property = session.schema.getClass(outgoing.owner).getProperty(outgoing.name)
    check(property.min == (if (required) "0" else "1") && property.max == "1" &&
        property.isMandatory != required && property.isNotNull != required) {
        "Unexpected predecessor bounds for ${outgoing.owner}.${outgoing.name}"
    }
    property.setMin(if (required) "1" else "0")
    check(ownsTransaction(session)) { "Relationship minimum change lost the caller transaction" }
    property.setMandatory(required)
    check(ownsTransaction(session)) { "Relationship mandatory change lost the caller transaction" }
    property.setNotNull(required)
}
