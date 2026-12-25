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

import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndType
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.DeclarationRequirement.UNIQUE
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.IndexDeclaration
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.ScalarDeclaration
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.YouTrackDbDeclarationTarget
import kotlinx.dnq.XdModel

internal data class VisibleScalar(val slot: ScalarSlotId, val declaration: ScalarDeclaration)
internal data class SelectedEnd(val slot: LinkSlotId, val declaration: EndpointDeclaration)
internal data class SelectedAssociation(
    val visit: LinkSlotId, val first: SelectedEnd, val second: SelectedEnd?, val selectingKind: AssociationEndType
)

internal data class DeclarationClassContext(
    val type: TypeDeclaration,
    val scalarCandidates: Map<String, List<VisibleScalar>>,
    val required: Set<String>,
    val conditionalRequiredCandidates: Set<String>,
    val ownIndexes: List<IndexDeclaration>,
    val indexesByScalar: Map<String, List<IndexDeclaration>>
) {
    val effectiveScalars = scalarCandidates.mapValues { (_, candidates) -> candidates.last() }
    val indexedScalars: Set<String> get() = indexesByScalar.keys
}

internal fun scalarClassContext(name: String, type: TypeDeclaration, ancestry: List<TypeDeclaration>): DeclarationClassContext {
    val visible = ancestry.flatMap { host ->
        host.scalars.map { VisibleScalar(ScalarSlotId(host.name, it.property.kotlinName), it) }
    }
    // Gather requirements and index facts before choosing one scalar per database name.
    // A child declaration can replace the inherited scalar type without removing those constraints.
    val required = visible.filter { it.declaration.requirement == REQUIRED }.map { it.declaration.databaseName }.toSet()
    val unique = visible.filter { it.declaration.requirement == UNIQUE }.map {
        IndexDeclaration(name, listOf(IndexFieldDeclaration(it.declaration.databaseName, true)))
    }
    val indexesByScalar = (unique + ancestry.flatMap { it.indexes }).flatMap { index ->
        index.fields.filter { it.isProperty }.distinct().map { it.databaseName to index }
    }.groupBy({ it.first }, { it.second })
    return DeclarationClassContext(type, visible.groupBy { it.declaration.databaseName }, required,
        ancestry.flatMap { it.conditionalRequiredCandidates }.toSet(), unique + type.indexes, indexesByScalar)
}

internal class DeclarationSchemaContexts(capture: CompleteDeclarationCapture) {
    private val types = capture.declarations.types
    val classes = types.filterValues { it.registrationCategory == NATURAL }.mapValues { (name, type) ->
        val ancestry = (type.ancestors + name).map { ancestor ->
            requireNotNull(types[ancestor]) { "Class [$name] requires missing superclass [$ancestor]" }
        }
        scalarClassContext(name, type, ancestry)
    }

    private val local = types.mapValues { (host, type) ->
        type.endpoints.associate { end ->
            val key = end.property.kotlinName
            key to SelectedEnd(LinkSlotId(host, key), end)
        }
    }
    val visits = classes.keys.flatMap { local.getValue(it).values } +
        capture.extensionVisits.flatMap { visit -> visit.matches.map { local.getValue(it.host).getValue(it.key) } }

    fun localOpposite(end: EndpointDeclaration): SelectedEnd? =
        local[end.oppositeType]?.get(end.oppositeProperty?.kotlinName)

    val associations: List<SelectedAssociation> = visits.mapNotNull { source ->
        val (slot, end) = source
        if (end.endType == DirectedAssociationEnd) return@mapNotNull SelectedAssociation(slot, source, null, end.endType)
        val target = localOpposite(end) ?: return@mapNotNull null
        val natural = slot.host in classes
        when (end.endType) {
            UndirectedAssociationEnd -> if (slot.host < end.oppositeType ||
                (slot.host == end.oppositeType && end.databaseName <= target.declaration.databaseName) ||
                (natural && capture.links.getValue(slot).delegateTargetCategory != NATURAL)
            ) SelectedAssociation(slot, source, target, end.endType) else null
            ParentEnd -> SelectedAssociation(slot, source, target, end.endType)
            ChildEnd -> if (natural && end.oppositeType !in classes)
                SelectedAssociation(slot, target, source, end.endType) else null
            DirectedAssociationEnd -> error("Directed end already selected")
        }
    }

    fun requireClosedClasses() {
        for ((name, context) in classes) {
            val parent = context.type.ancestors.lastOrNull() ?: continue
            require(parent in classes) { "Class [$name] requires missing superclass [$parent]" }
        }
        // Selection can skip a visit or change the order of its endpoints.
        // Require classes for the endpoints of the selected associations, not for every visit.
        for ((visit, first, second) in associations) {
            val target = second?.slot?.host ?: first.declaration.oppositeType
            for (host in listOf(first.slot.host, target)) {
                require(host in classes) { "Association [${visit.host}::${visit.key}] requires missing class [$host]" }
            }
        }
    }
}

internal fun XdModel.declarationSchemaTarget(
    traversal: PluginTraversalFacts? = null, vararg facts: DeclarationFact<*>
): Map<String, YouTrackDbDeclarationTarget> =
    DeclarationSchemaContexts(captureModelDeclarations(traversal, *facts)).also { it.requireClosedClasses() }
        .classes.mapValues { (name, context) ->
            YouTrackDbDeclarationTarget(name, context.effectiveScalars.values.map { it.declaration },
                context.required + context.indexedScalars)
        }

internal enum class LinkStorageKind { LINK, LINKBAG }

internal enum class LinkStorageRole(val kind: LinkStorageKind) {
    EDGE_OUT(LinkStorageKind.LINK), EDGE_IN(LinkStorageKind.LINK),
    OUTGOING(LinkStorageKind.LINKBAG), INCOMING(LinkStorageKind.LINKBAG), INDEX_HELPER(LinkStorageKind.LINKBAG)
}

internal enum class LinkProjectionStatus { RESOLVED, UNRESOLVED, CONFLICT }

internal data class ExpectedLinkStorage(
    val owner: String, val name: String, val role: LinkStorageRole, val referent: String?,
    val bounds: AssociationEndCardinality? = null
)

internal data class ExpectedLinkUse(
    val visit: LinkSlotId, val end: SelectedEnd, val provenance: LinkProvenance?, val target: String,
    val effectiveSources: Set<String>, val label: String?
) {
    val source: String get() = end.slot.host

    fun requirements(label: String) = listOf(
        ExpectedLinkStorage(label, "out", LinkStorageRole.EDGE_OUT, source),
        ExpectedLinkStorage(label, "in", LinkStorageRole.EDGE_IN, target),
        ExpectedLinkStorage(source, "out_$label", LinkStorageRole.OUTGOING, label, end.declaration.cardinality),
        ExpectedLinkStorage(target, "in_$label", LinkStorageRole.INCOMING, label)
    )
}

internal data class ExpectedLinkEdge(
    val base: String, val uses: List<ExpectedLinkUse>, val status: LinkProjectionStatus,
    val storage: List<ExpectedLinkStorage>
)

internal data class ExpectedLinkIndexField(
    val field: IndexFieldDeclaration, val link: LinkSlotId?, val helper: ExpectedLinkStorage? = null,
    val status: LinkProjectionStatus? = null
)

internal data class ExpectedRelationshipTarget(
    val edges: Map<String, ExpectedLinkEdge>,
    val unlabeledUses: List<ExpectedLinkUse>,
    val missingOpposites: List<SelectedEnd>,
    val indexFields: Map<IndexFieldAddress, ExpectedLinkIndexField>
)

internal enum class RelationshipLabelLayout { HISTORICAL_QUALIFIED, DNQ_RUNTIME }

internal fun CompleteDeclarationCapture.expectedRelationshipTarget(
    layout: RelationshipLabelLayout = RelationshipLabelLayout.HISTORICAL_QUALIFIED,
): ExpectedRelationshipTarget {
    val contexts = DeclarationSchemaContexts(this)
    val missingOpposites = contexts.visits.filter {
        it.declaration.endType != DirectedAssociationEnd && contexts.localOpposite(it.declaration) == null
    }
    val missingSlots = missingOpposites.map { it.slot }.toSet()
    val effective = contexts.classes.values.flatMap { context ->
        (context.type.ancestors + context.type.name).map { it to context.type.name }
    }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    fun use(visit: LinkSlotId, end: SelectedEnd, target: String): ExpectedLinkUse {
        val provenance = links[end.slot]
        val raw = end.declaration.databaseName
        val label = provenance?.declaringType?.takeIf { it in declarations.types }?.let {
            when (layout) {
                RelationshipLabelLayout.HISTORICAL_QUALIFIED -> edgeLabel(it, raw)
                RelationshipLabelLayout.DNQ_RUNTIME -> raw.takeIf(String::isNotBlank)?.let(::edgeClassName)
            }
        }
        return ExpectedLinkUse(visit, end, provenance, target, effective[end.slot.host].orEmpty(), label)
    }

    val uses = contexts.associations.flatMap { (visit, first, second) ->
        if (second == null) listOf(use(visit, first, first.declaration.oppositeType))
        else listOf(use(visit, first, second.slot.host), use(visit, second, first.slot.host))
    }
    val edges = uses.mapNotNull { use -> use.label?.let { it to use } }.groupBy({ it.first }, { it.second })
        .mapValues { (label, candidates) ->
            // Compare every directed use, including multiple selections of the same installed slot.
            val requirements = candidates.map { it.requirements(label) }.toSet()
            val status = when {
                candidates.map { it.end.declaration.property }.toSet().size > 1 || requirements.size > 1 ->
                    LinkProjectionStatus.CONFLICT
                candidates.any { it.source !in contexts.classes || it.target !in contexts.classes ||
                    it.end.slot in missingSlots } -> LinkProjectionStatus.UNRESOLVED
                else -> LinkProjectionStatus.RESOLVED
            }
            ExpectedLinkEdge("E", candidates, status,
                if (status == LinkProjectionStatus.RESOLVED) requirements.single() else emptyList())
        }

    val bySlot = uses.groupBy { it.end.slot }
    val fields = buildMap {
        for ((owner, context) in contexts.classes) {
            for ((index, declaration) in context.type.indexes.withIndex()) {
                for ((position, field) in declaration.fields.withIndex()) {
                    val address = IndexFieldAddress(owner, index, position)
                    if (field.isProperty) {
                        put(address, ExpectedLinkIndexField(field, null))
                        continue
                    }
                    val slot = indexLinkSlots[address]
                    val selected = bySlot[slot].orEmpty()
                    val statuses = selected.map { edges[it.label]?.status }
                    val status = when {
                        LinkProjectionStatus.CONFLICT in statuses -> LinkProjectionStatus.CONFLICT
                        statuses.isNotEmpty() && statuses.all { it == LinkProjectionStatus.RESOLVED } ->
                            LinkProjectionStatus.RESOLVED
                        else -> LinkProjectionStatus.UNRESOLVED
                    }
                    val referent = if (status == LinkProjectionStatus.RESOLVED) selected.map { it.target }.distinct().single()
                        else null
                    put(address, ExpectedLinkIndexField(field, slot,
                        ExpectedLinkStorage(owner, "${field.databaseName}_targetEntityId", LinkStorageRole.INDEX_HELPER, referent),
                        status))
                }
            }
        }
    }
    // Each field keeps its slot binding, but all claims on one physical helper must agree.
    val helperStatuses = fields.values.mapNotNull { field ->
        field.helper?.let { (it.owner to it.name) to field }
    }.groupBy({ it.first }, { it.second }).mapValues { (_, claims) ->
        val referents = claims.mapNotNull { it.helper?.referent }.toSet()
        when {
            referents.size > 1 || claims.any { it.status == LinkProjectionStatus.CONFLICT } ->
                LinkProjectionStatus.CONFLICT
            claims.any { it.status != LinkProjectionStatus.RESOLVED } -> LinkProjectionStatus.UNRESOLVED
            else -> LinkProjectionStatus.RESOLVED
        }
    }
    val checkedFields = fields.mapValues { (_, field) ->
        val helper = field.helper ?: return@mapValues field
        val status = helperStatuses.getValue(helper.owner to helper.name)
        if (status == LinkProjectionStatus.RESOLVED) field
        else field.copy(helper = helper.copy(referent = null), status = status)
    }
    return ExpectedRelationshipTarget(edges, uses.filter { it.label == null }, missingOpposites, checkedFields)
}

private fun edgeLabel(declaringType: String, raw: String): String? {
    fun component(value: String) =
        value.isNotEmpty() && !value.startsWith('_') && !value.endsWith('_') && "__" !in value
    if (!component(declaringType) || !component(raw) || '/' in declaringType) return null
    val slash = raw.indexOf('/')
    if (slash >= 0 && (slash != raw.lastIndexOf('/') ||
            raw.getOrNull(slash - 1)?.isLetterOrDigit() != true ||
            raw.getOrNull(slash + 1)?.isLetterOrDigit() != true)) return null
    return "${declaringType}__${raw}_link"
}
