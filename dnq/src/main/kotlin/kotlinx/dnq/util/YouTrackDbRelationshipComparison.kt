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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.YouTrackDbMigrationComparison
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.*
import kotlinx.dnq.util.LinkStorageRole.*

internal data class RelationshipOrigin(val declaringType: String, val property: DeclarationPropertyId)
internal data class RelationshipIdentity(val origin: RelationshipOrigin, val projectedLabel: String)

/**
 * All facts refer to one view. Label bindings and index associations are supplied proof, not name matches.
 * Refresh affected facts after model, schema, record or index changes.
 */
internal data class RelationshipView(
    val stored: Evidence,
    val verifiedLabels: Map<RelationshipIdentity, String> = emptyMap(),
    val installedIndexes: Map<IndexFieldAddress, String> = emptyMap()
)

internal data class RelationshipClaim(
    val use: ExpectedLinkUse, val origin: RelationshipOrigin?, val label: String?, val verified: Boolean,
    val requirements: List<ExpectedLinkStorage>, val resolved: Boolean
)

internal enum class LinkFinding {
    UNRESOLVED, MISSING, EXTRA, BASE, PAYLOAD, OWNER, TYPE, REFERENT, MINIMUM, MAXIMUM, MANDATORY, NOT_NULL
}
internal data class LinkDiagnostic(
    val finding: LinkFinding, val context: String, val field: String?, val role: LinkStorageRole?,
    val expected: String? = null, val observed: String? = null, val row: Physical? = null
)
internal data class LinkConflict(val owner: String, val field: String?, val claims: List<RelationshipClaim>)
internal enum class FieldOwnership { DECLARED, INHERITED, SHADOWED, UNDECLARED, UNKNOWN }
internal data class LinkFieldCheck(
    val requirement: ExpectedLinkStorage, val context: String, val property: Property?, val ownership: FieldOwnership
)

internal fun installedRelationshipField(
    classes: Map<String, ClassFact>, req: ExpectedLinkStorage, context: String, lineage: Set<String>
): LinkFieldCheck {
    val cls = classes[context]
    val prop = cls?.effective?.get(req.name)
    val local = cls?.declared?.get(req.name)
    val ownership = when {
        cls == null || prop == null && local != null -> FieldOwnership.UNKNOWN
        prop == null -> FieldOwnership.UNDECLARED
        classes[prop.owner]?.declared?.get(req.name) != prop ||
            prop.owner !in lineage || local != null && local != prop -> FieldOwnership.UNKNOWN
        prop.owner == context && lineage.any {
            it != context && classes[it]?.declared?.containsKey(req.name) == true
        } -> FieldOwnership.SHADOWED
        prop.owner == context -> FieldOwnership.DECLARED
        else -> FieldOwnership.INHERITED
    }
    return LinkFieldCheck(req, context, prop, ownership)
}

internal val LinkStorageRole.propertyType: PropertyType
    get() = if (kind == LinkStorageKind.LINK) PropertyType.LINK else PropertyType.LINKBAG

internal inline fun compareLinkPropertyShape(
    req: ExpectedLinkStorage, prop: Property, report: (LinkFinding, String?, String?) -> Unit
) {
    val type = req.role.propertyType
    if (prop.type != type) report(LinkFinding.TYPE, type.name, prop.type.name)
    if (prop.linkedType != null) report(LinkFinding.TYPE, "linked class", prop.linkedType.name)
    if (prop.linkedClass == null || req.referent == null) report(LinkFinding.UNRESOLVED, req.referent, prop.linkedClass)
    else if (prop.linkedClass != req.referent) report(LinkFinding.REFERENT, req.referent, prop.linkedClass)
}

internal val AssociationEndCardinality.requiresLink get() = this == _1 || this == _1_n
internal val AssociationEndCardinality.minimumLinks get() = if (requiresLink) "1" else "0"
internal val AssociationEndCardinality.maximumLinks get() = if (isMultiple) null else "1"

internal data class RawLinkField(
    val requirement: ExpectedLinkStorage, val vertex: Physical, val field: LiveField?
) // null means absent on this row only
internal data class LinkDependency(
    val declaration: ExpectedLinkIndexField, val claims: List<RelationshipClaim>, val installedIndex: String?
) // null means the installed association is unresolved
internal data class YouTrackDbRelationshipComparison(
    val scalar: YouTrackDbMigrationComparison, val claims: List<RelationshipClaim>,
    val missingOpposites: List<SelectedEnd>, val conflicts: List<LinkConflict>, val diagnostics: List<LinkDiagnostic>,
    val fields: List<LinkFieldCheck>, val raw: List<RawLinkField>,
    val dependencies: Map<IndexFieldAddress, LinkDependency>, val evidence: Evidence,
    val outgoingLimits: List<LinkDiagnostic> // No findings here does not establish overall agreement.
)

/** [closedSources] names model owners whose projected applicable source classes are complete. */
internal fun compareYouTrackDbRelationships(
    scalar: YouTrackDbMigrationComparison, target: ExpectedRelationshipTarget, modelClasses: Set<String>,
    closedSources: Set<String>, view: RelationshipView
): YouTrackDbRelationshipComparison {
    val comparison = RelationshipChecks(view.stored, closedSources)
    val missingSlots = target.missingOpposites.mapTo(hashSetOf()) { it.slot }
    val claims = (target.edges.values.flatMap { it.uses } + target.unlabeledUses).map { use ->
        val origin = use.provenance?.declaringType?.let { RelationshipOrigin(it, use.end.declaration.property) }
        val identity = if (origin != null && use.label != null) RelationshipIdentity(origin, use.label) else null
        val verified = view.verifiedLabels[identity]
        val label = verified ?: use.label
        RelationshipClaim(use, origin, label, verified != null, label?.let(use::requirements).orEmpty(),
            origin != null && label != null && use.source in use.effectiveSources &&
                use.source in modelClasses && use.target in modelClasses && use.end.slot !in missingSlots)
    }
    val byLabel = claims.filter { it.label != null }.groupBy { checkNotNull(it.label) }
    val existing = comparison.existingEdges()
    val unbound = existing - comparison.boundExtent(claims.filter { it.verified }.mapNotNull { it.label }.toSet())
    val unverified = claims.filterNot { it.verified }
    val unverifiedSources = unverified.flatMapTo(hashSetOf()) { it.use.effectiveSources }
    val openUnverifiedSource = unverified.any { it.use.source !in closedSources }
    // A verified label can also serve an unverified claim. Only proven source applicability can exclude it here.
    fun mayShare(source: String?) = unverified.isNotEmpty() &&
        (source == null || openUnverifiedSource || source in unverifiedSources)

    val knownClaims = missingSlots.isEmpty() && claims.all { it.resolved && it.verified && it.use.source in closedSources }
    for ((label, group) in byLabel) comparison.edge(label, group, existing.isEmpty(), knownClaims, ::mayShare)
    for (claim in claims.filter { it.label == null }) {
        comparison.note(LinkFinding.UNRESOLVED, claim.use.source, claim.use.end.slot.key)
    }
    // Unverified extents do not prove an existing binding, including exact-name occupants.
    for (label in unbound - byLabel.keys) comparison.note(LinkFinding.UNRESOLVED, label)
    val bySlot = claims.groupBy { it.use.end.slot }
    val dependentIndexes = target.indexFields.entries.filterNot { it.value.field.isProperty }
        .mapTo(hashSetOf()) { (address, _) -> address.owner to address.indexPosition }
    val dependencies = target.indexFields.filterKeys { it.owner to it.indexPosition in dependentIndexes }
        .mapValues { (address, field) ->
            LinkDependency(field, bySlot[field.link].orEmpty(), view.installedIndexes[address])
        }
    comparison.helpers(dependencies, modelClasses)
    return YouTrackDbRelationshipComparison(scalar, claims, target.missingOpposites, comparison.conflicts,
        comparison.diagnostics, comparison.fields, comparison.raw, dependencies, view.stored,
        comparison.outgoingLimits(claims, unverified, openUnverifiedSource))
}

private class RelationshipChecks(private val stored: Evidence, private val closedSources: Set<String>) {
    val diagnostics = mutableListOf<LinkDiagnostic>()
    val conflicts = mutableListOf<LinkConflict>()
    val fields = mutableListOf<LinkFieldCheck>()
    val raw = mutableListOf<RawLinkField>()
    private val vertices = stored.vertices.groupBy { it.concrete }
    private val vertexIds = stored.vertices.groupBy { it.id }
    private val edgeIds = stored.edges.groupBy { it.id }
    private val edges = stored.edges.groupBy { it.concrete }
    private val typedBags = stored.classes.flatMap { (owner, cls) ->
        cls.declared.mapNotNull { (name, prop) ->
            prop.linkedClass?.takeIf { prop.owner == owner && prop.type == PropertyType.LINKBAG &&
                prop.linkedType == null && cls.effective[name] == prop }?.let { it to (owner to name) }
        }
    }.groupBy({ it.first }, { it.second })

    private val ancestry = stored.classes.keys.associateWith { cls ->
        buildSet {
            val pending = ArrayDeque(listOf(cls))
            while (pending.isNotEmpty()) {
                val name = pending.removeFirst()
                if (add(name)) pending.addAll(stored.classes[name]?.bases.orEmpty())
            }
        }
    }
    private val ancestryComplete = ancestry.values.all { stored.classes.keys.containsAll(it) }
    private val descendants = ancestry.flatMap { (cls, bases) -> bases.map { it to cls } }
        .groupBy({ it.first }, { it.second })

    fun note(kind: LinkFinding, context: String, field: String? = null, role: LinkStorageRole? = null,
             expected: String? = null, observed: String? = null, row: Physical? = null) {
        diagnostics += LinkDiagnostic(kind, context, field, role, expected, observed, row)
    }

    private fun complete(owner: String, extents: Map<String, Set<Int>>) =
        ancestryComplete && owner in stored.classes && descendants.getValue(owner).all { it in extents }

    fun existingEdges() = (descendants["E"].orEmpty() + stored.completedEdgeExtents.keys).toSet() - "E"

    fun boundExtent(labels: Set<String>) = labels.flatMap { descendants[it].orEmpty() }.toSet()

    private fun RelationshipClaim.signature() = Triple(origin, use.label, requirements)

    fun edge(label: String, group: List<RelationshipClaim>, noExistingEdges: Boolean, knownClaims: Boolean,
             mayShare: (String?) -> Boolean) {
        val uses = group.distinctBy { it.signature() to it.use.effectiveSources }
        val verified = uses.all { it.verified }
        var conflict = false
        var uncertain = uses.any { !it.resolved } || (!verified && label in stored.classes)
        for ((i, a) in uses.withIndex()) for (b in uses.drop(i + 1)) {
            if (a.signature() == b.signature()) continue
            if (a.origin == b.origin || !a.verified || !b.verified ||
                a.use.effectiveSources.any { it in b.use.effectiveSources }) conflict = true
            else if (a.use.source !in closedSources || b.use.source !in closedSources) uncertain = true
        }
        if (conflict) conflicts += LinkConflict(label, null, group)
        if (uncertain) note(LinkFinding.UNRESOLVED, label)
        val cls = stored.classes[label]
        if (cls == null) {
            // Only verified claims require this exact label when another stored label exists.
            val missing = complete("E", stored.completedEdgeExtents) &&
                (uses.any { it.verified && it.resolved } || noExistingEdges && uses.all { it.resolved })
            if (missing) note(LinkFinding.MISSING, label)
            if (!missing || !verified && !noExistingEdges) note(LinkFinding.UNRESOLVED, label)
            return
        }
        val bound = uses.filter { it.verified }
        if (bound.isEmpty()) return
        if (cls.bases != listOf("E")) note(LinkFinding.BASE, label, expected = "E", observed = cls.bases.joinToString())
        val scope = descendants.getValue(label)
        val complete = complete(label, stored.completedEdgeExtents)
        if (!complete) note(LinkFinding.UNRESOLVED, label, expected = "complete edge extent")
        for (context in scope) {
            for ((name, property) in stored.classes.getValue(context).declared) {
                if (name == "out" || name == "in") continue
                val owned = property.owner == context
                val extra = owned && complete && knownClaims && !uncertain
                note(if (extra) LinkFinding.EXTRA else if (owned) LinkFinding.PAYLOAD else LinkFinding.UNRESOLVED,
                    context, name, observed = property.owner)
            }
        }
        for (claim in bound) {
            for (req in claim.requirements) when (req.role) {
                EDGE_OUT, EDGE_IN -> scope.forEach { field(req, it, complete, false) }
                OUTGOING, INCOMING -> {
                    val below = descendants[req.owner].orEmpty()
                    val sources = claim.use.effectiveSources
                    val covered = complete(req.owner, stored.completedVertexExtents) && (req.role == INCOMING ||
                        claim.use.source in closedSources && below.containsAll(sources))
                    if (!covered) note(LinkFinding.UNRESOLVED, req.owner, req.name, req.role,
                        expected = "complete vertex extent")
                    val contexts = if (req.role == INCOMING) below + req.owner else listOf(req.owner) + sources
                    for (context in contexts.distinct()) field(req, context, covered && claim.resolved, true)
                }
                INDEX_HELPER -> error("Edge requirements cannot contain helpers")
            }
        }
        extraAdjacency(label, bound, complete && knownClaims && !uncertain)
        val signatures = bound.groupBy { it.signature() }.values
        for (edge in scope.flatMap { edges[it].orEmpty() }) endpoints(label, edge, signatures, mayShare)
    }

    private data class LimitContract(val identity: RelationshipIdentity, val target: String,
                                     val bounds: AssociationEndCardinality)

    // Only roots and classes whose direct parents are all established can enter this set.
    private val completeLineages by lazy {
        val children = mutableMapOf<String, MutableList<String>>()
        val pending = stored.classes.mapValuesTo(hashMapOf()) { (context, cls) ->
            for (base in cls.bases) children.getOrPut(base) { mutableListOf() }.add(context)
            cls.bases.size
        }
        val ready = ArrayDeque(pending.keys.filter { pending.getValue(it) == 0 })
        buildSet {
            while (ready.isNotEmpty()) {
                val context = ready.removeFirst()
                add(context)
                for (child in children[context].orEmpty()) {
                    val remaining = pending.getValue(child) - 1
                    pending[child] = remaining
                    if (remaining == 0) ready.addLast(child)
                }
            }
        }
    }

    private fun Set<String>.isVertexLineage() = "V" in this && "E" !in this

    private data class OutgoingReadback(val compatible: Boolean = true, val differences: Set<LinkFinding> = emptySet()) {
        fun including(declared: Property, observed: Property?, canTestify: Boolean = true): OutgoingReadback {
            if (declared == observed) return this
            if (observed == null || observed.owner != declared.owner || observed.type != declared.type ||
                observed.linkedType != declared.linkedType || observed.linkedClass != declared.linkedClass) {
                return if (compatible) copy(compatible = false) else this
            }
            if (!canTestify) return this
            return copy(differences = buildSet {
                addAll(differences)
                if (observed.min != declared.min) add(LinkFinding.MINIMUM)
                if (observed.max != declared.max) add(LinkFinding.MAXIMUM)
                if (observed.mandatory != declared.mandatory) add(LinkFinding.MANDATORY)
                if (observed.notNull != declared.notNull) add(LinkFinding.NOT_NULL)
            })
        }
    }

    private data class OutgoingLineage(val owners: List<String>, val readback: OutgoingReadback)

    private fun singleParentFields(name: String): (String) -> OutgoingLineage? {
        val empty = OutgoingLineage(emptyList(), OutgoingReadback())
        val cache = mutableMapOf<String, OutgoingLineage?>()
        return fun(context: String): OutgoingLineage? {
            if (context in cache) return cache[context]
            val path = ArrayDeque<String>()
            var next: String? = context
            while (next != null && next !in cache) {
                path.addFirst(next)
                next = stored.classes.getValue(next).bases.singleOrNull()
            }
            var parent = if (next == null) empty else cache[next]
            for (node in path) {
                val cls = stored.classes.getValue(node)
                val local = name in cls.declared
                // Multiple bases and shadows need full declaration attribution.
                parent = if (parent == null || cls.bases.size > 1 || local && parent.owners.isNotEmpty()) null else {
                    val owners = if (local) listOf(node) else parent.owners
                    val declared = owners.singleOrNull()?.let { stored.classes.getValue(it).declared.getValue(name) }
                    OutgoingLineage(owners, if (declared == null) parent.readback else
                        parent.readback.including(declared, cls.effective[name], ancestry.getValue(node).isVertexLineage()))
                }
                cache[node] = parent
            }
            return parent
        }
    }

    private fun outgoingDeclaration(owner: String, name: String, label: String): Property? =
        stored.classes.getValue(owner).declared.getValue(name).takeIf {
            it.owner == owner && it.type == PropertyType.LINKBAG && it.linkedType == null &&
                (it.linkedClass == null || it.linkedClass == label)
        }

    private fun visitKnownReadbacks(roots: Set<String>, name: String, label: String,
                                    contest: (String, Set<LinkFinding>) -> Unit) {
        if (roots.isEmpty()) return
        val children = mutableMapOf<String, MutableList<String>>()
        val known = roots.toMutableSet()
        val pending = ArrayDeque(roots)
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            for (base in stored.classes.getValue(node).bases) {
                if (base !in stored.classes) continue
                children.getOrPut(base) { mutableListOf() }.add(node)
                if (known.add(base)) pending.addLast(base)
            }
        }

        // Propagate no declaration, one owner, or ambiguity. Shadows count even when their shape is wrong.
        // Each node changes at most twice, including inside cycles.
        val owners = mutableMapOf<String, String?>()
        fun include(node: String, owner: String?) {
            if (node !in owners) owners[node] = owner
            else if (owners[node] != null && owners[node] != owner) owners[node] = null
            else return
            pending.addLast(node)
        }
        for (node in known) {
            if (name in stored.classes.getValue(node).declared) include(node, node)
        }
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            for (child in children[node].orEmpty()) include(child, owners.getValue(node))
        }
        for ((node, owner) in owners) {
            if (owner == null || !ancestry.getValue(node).isVertexLineage()) continue
            val observed = stored.classes.getValue(node).effective[name] ?: continue
            val declared = outgoingDeclaration(owner, name, label) ?: continue
            contest(owner, OutgoingReadback().including(declared, observed).differences)
        }
    }

    private fun descendantScopesOverlap(owner: String, source: String): Boolean {
        val owned = descendants.getValue(owner)
        val rival = descendants.getValue(source)
        return if (owned.size <= rival.size) owned.any { source in ancestry.getValue(it) }
        else rival.any { owner in ancestry.getValue(it) }
    }

    fun outgoingLimits(claims: List<RelationshipClaim>, unverified: List<RelationshipClaim>,
                       openUnverifiedSource: Boolean): List<LinkDiagnostic> = buildList {
        val unverifiedContexts = unverified.flatMapTo(hashSetOf()) { it.use.effectiveSources + it.use.source }
        val possibleOwners = unverifiedContexts.flatMapTo(hashSetOf()) { ancestry[it].orEmpty() }
        val unknownUnverifiedOwner = unverifiedContexts.any { it !in stored.classes } ||
            possibleOwners.any { it !in stored.classes }
        fun unresolved(context: String, name: String?) {
            add(LinkDiagnostic(LinkFinding.UNRESOLVED, context, name, OUTGOING))
        }
        for (claim in unverified) unresolved(claim.use.source, claim.outgoing()?.name)
        val incompleteDescendants = mutableMapOf<String, Boolean>()
        for ((label, group) in claims.filter { it.verified }.groupBy { checkNotNull(it.label) }) {
            val name = "out_$label"
            val edgeLineage = ancestry[label].orEmpty()
            val actualEdge = label != "E" && label in completeLineages && "E" in edgeLineage && "V" !in edgeLineage
            val edgeCovered by lazy { complete(label, stored.completedEdgeExtents) }
            fun covered(owner: String) = owner in closedSources && edgeCovered && complete(owner, stored.completedVertexExtents)
            if (!actualEdge) {
                for (claim in group) {
                    val req = checkNotNull(claim.outgoing())
                    if (!covered(req.owner)) unresolved(req.owner, name)
                    for (context in claim.use.effectiveSources + req.owner) unresolved(context, name)
                }
                continue
            }
            val singleParent = singleParentFields(name)
            val contenders = mutableMapOf<String, MutableSet<LimitContract?>>()
            val unlocated = mutableSetOf<LimitContract?>()
            val open = mutableSetOf<Pair<String, LimitContract?>>()
            val disputed = mutableMapOf<String, MutableSet<LinkFinding>>()
            fun contest(owner: String, differences: Set<LinkFinding>) {
                if (differences.isNotEmpty()) disputed.getOrPut(owner) { hashSetOf() }.addAll(differences)
            }
            val fallbackRoots = hashSetOf<String>()
            val witnesses = mutableMapOf<String, Pair<Property, LimitContract>>()
            val cleanWitnesses = hashSetOf<String>()
            for (claim in group) {
                val req = checkNotNull(claim.outgoing())
                val contract = if (claim.resolved) {
                    LimitContract(RelationshipIdentity(checkNotNull(claim.origin), checkNotNull(claim.use.label)),
                        claim.use.target, checkNotNull(req.bounds))
                } else null
                val contexts = claim.use.effectiveSources + req.owner
                if (req.owner !in closedSources) open += req.owner to contract
                if (!covered(req.owner)) unresolved(req.owner, name)
                for (context in contexts) {
                    val lineage = ancestry[context].orEmpty()
                    val located = context in completeLineages
                    val summary = if (located) singleParent(context) else null
                    val declarations = summary?.owners ?: lineage.filter { stored.classes[it]?.declared?.containsKey(name) == true }
                    if (!located) unlocated += contract
                    // Even an unresolved end can contest a declaration it could be using.
                    for (owner in declarations) contenders.getOrPut(owner) { hashSetOf() }.add(contract)
                    val relevantPath = req.owner in lineage && "V" in lineage
                    val sourceLineage = relevantPath && lineage.isVertexLineage()
                    // A mixed-role context cannot prove a witness, but its known vertex bases can testify.
                    if (relevantPath && (summary == null || !sourceLineage)) fallbackRoots += context
                    val owner = declarations.singleOrNull()
                    if (!located || !sourceLineage || owner == null ||
                        owner != req.owner && owner != claim.origin?.declaringType) {
                        unresolved(context, name)
                        continue
                    }
                    val declared = outgoingDeclaration(owner, name, label)
                    if (declared == null) {
                        unresolved(context, name)
                        continue
                    }
                    val readback = summary?.readback ?: lineage.fold(OutgoingReadback()) { seen, node ->
                        val bases = ancestry.getValue(node)
                        if (owner in bases) seen.including(declared, stored.classes.getValue(node).effective[name],
                            bases.isVertexLineage())
                        else seen
                    }
                    if (summary != null) contest(owner, readback.differences)
                    if (!readback.compatible || contract == null || readback.differences.isNotEmpty()) {
                        unresolved(context, name)
                    }
                    if (!readback.compatible || contract == null) continue
                    if (readback.differences.isEmpty()) cleanWitnesses += owner
                    if (declared.linkedClass == null) unresolved(owner, name)
                    witnesses[owner] = declared to contract
                }
            }
            visitKnownReadbacks(fallbackRoots, name, label, ::contest)
            for ((owner, witness) in witnesses) {
                val (prop, contract) = witness
                // An open source can also compete through a shared descendant not listed in its claim.
                val openCompetitor = open.any { (source, other) ->
                    other != contract && (source !in completeLineages || incompleteDescendants.getOrPut(owner) {
                        descendants.getValue(owner).any { it !in completeLineages }
                    } || descendantScopesOverlap(owner, source))
                }
                if (openCompetitor || openUnverifiedSource || unknownUnverifiedOwner ||
                    owner in possibleOwners || contenders.getValue(owner).any { it != contract } ||
                    unlocated.any { it != contract }) {
                    unresolved(owner, name)
                    continue
                }
                val differences = disputed[owner].orEmpty()
                if (differences.isNotEmpty() && owner in cleanWitnesses) unresolved(owner, name)
                val required = contract.bounds.requiresLink
                fun compare(finding: LinkFinding, expected: String?, observed: String?) {
                    if (finding !in differences && expected != observed) {
                        add(LinkDiagnostic(finding, owner, name, OUTGOING, expected, observed))
                    }
                }
                compare(LinkFinding.MINIMUM, contract.bounds.minimumLinks, prop.min)
                compare(LinkFinding.MAXIMUM, contract.bounds.maximumLinks, prop.max)
                compare(LinkFinding.MANDATORY, required.toString(), prop.mandatory.toString())
                if (required) compare(LinkFinding.NOT_NULL, "true", prop.notNull.toString())
            }
        }
    }.distinct()

    private fun RelationshipClaim.outgoing() = requirements.singleOrNull { it.role == OUTGOING }

    private fun extraAdjacency(label: String, claims: List<RelationshipClaim>, covered: Boolean) {
        val outgoing = claims.flatMap { it.use.effectiveSources }.toSet()
        val incoming = claims.flatMap { descendants[it.use.target].orEmpty() }.toSet()
        for ((role, name, expected) in listOf(Triple(OUTGOING, "out_$label", outgoing),
                Triple(INCOMING, "in_$label", incoming))) {
            // The verified label and typed declaration establish a role, not a reverse model claim.
            for ((owner, field) in typedBags[label].orEmpty()) {
                if (field != name || descendants.getValue(owner).any { it in expected }) continue
                val extra = covered && complete(owner, stored.completedVertexExtents)
                note(if (extra) LinkFinding.EXTRA else LinkFinding.UNRESOLVED, owner, name, role, observed = owner)
            }
        }
    }

    private fun vertex(endpoint: Endpoint): VertexFact? =
        (endpoint as? Endpoint.Reference)?.id?.let { if (it in edgeIds) null else vertexIds[it]?.singleOrNull() }

    private fun nonVertex(endpoint: Endpoint): EdgeFact? =
        (endpoint as? Endpoint.Reference)?.id?.let { edgeIds[it]?.singleOrNull() }

    private fun endpoints(label: String, edge: EdgeFact, signatures: Collection<List<RelationshipClaim>>,
                          mayShare: (String?) -> Boolean) {
        val source = vertex(edge.source)?.concrete
        val refs = listOf(edge.source, edge.target)
        val unverifiedCandidate = mayShare(source)
        val candidates = if (!unverifiedCandidate && source != null && signatures.size > 1) {
            signatures.filter { claims ->
                claims.any { source in it.use.effectiveSources || it.use.source !in closedSources }
            }
        } else null
        val applicable = when {
            unverifiedCandidate -> null
            signatures.size == 1 -> signatures.single()
            else -> candidates?.singleOrNull()?.takeIf { claims -> claims.any { source in it.use.effectiveSources } }
        }
        val claim = applicable?.firstOrNull { it.resolved }
        if (claim == null) {
            note(LinkFinding.UNRESOLVED, label, observed = source, row = edge.id)
            if (candidates?.isEmpty() == true) {
                note(LinkFinding.REFERENT, edge.concrete, "out", EDGE_OUT, "applicable source class", source, edge.id)
            }
            for ((role, ref) in listOf(EDGE_OUT, EDGE_IN).zip(refs)) {
                val wrong = nonVertex(ref) ?: continue
                note(LinkFinding.REFERENT, edge.concrete, if (role == EDGE_OUT) "out" else "in", role,
                    "vertex", wrong.concrete, edge.id)
            }
            return
        }
        for ((req, ref) in claim.requirements.take(2).zip(refs)) {
            val actual = vertex(ref)?.concrete
            val nonVertex = nonVertex(ref)
            val matches = when {
                nonVertex != null -> false
                actual == null -> null
                req.role == EDGE_OUT -> when {
                    applicable.any { actual in it.use.effectiveSources } -> true
                    applicable.all { it.use.source in closedSources } -> false
                    else -> null
                }
                req.referent in ancestry[actual].orEmpty() -> true
                ancestry[actual]?.all { it in stored.classes } == true -> false
                else -> null
            }
            if (matches != true) note(if (matches == null) LinkFinding.UNRESOLVED else LinkFinding.REFERENT,
                edge.concrete, req.name, req.role, req.referent, actual ?: nonVertex?.concrete, edge.id)
        }
    }

    private fun field(req: ExpectedLinkStorage, context: String, covered: Boolean, checkRaw: Boolean) {
        val field = installedRelationshipField(stored.classes, req, context, ancestry[context].orEmpty())
        val prop = field.property
        val ownership = field.ownership
        fields += field
        fun report(kind: LinkFinding, expected: String? = null, actual: String? = null) =
            note(kind, context, req.name, req.role, expected, actual)
        when (ownership) {
            FieldOwnership.UNDECLARED -> report(if (covered) LinkFinding.MISSING else LinkFinding.UNRESOLVED, req.owner)
            FieldOwnership.UNKNOWN -> report(LinkFinding.UNRESOLVED, req.owner, prop?.owner)
            else -> if (prop?.owner != req.owner) report(LinkFinding.OWNER, req.owner, prop?.owner)
        }
        if (prop != null) compareLinkPropertyShape(req, prop, ::report)
        if (checkRaw) for (vertex in vertices[context].orEmpty()) {
            val found = vertex.fields[req.name]
            raw += RawLinkField(req, vertex.id, found)
            if (found == null) continue
            val attributed = (found.attribution as? Attribution.Declared)?.property
            val kind = found.observedType?.name
            if (found.attribution == Attribution.Unknown || attributed != prop ||
                found.state == ValueState.UNRESOLVED || kind == null && found.state != ValueState.NULL) {
                note(LinkFinding.UNRESOLVED, context, req.name, req.role, row = vertex.id)
            }
            if (attributed == prop && attributed != null && ownership != FieldOwnership.UNKNOWN &&
                attributed.owner != req.owner) {
                note(LinkFinding.OWNER, context, req.name, req.role, req.owner, attributed.owner, vertex.id)
            }
            if (kind != null && kind != "LINKBAG" || found.state == ValueState.VALUE) {
                val form = kind?.takeUnless { it == "LINKBAG" } ?: "VALUE"
                note(LinkFinding.TYPE, context, req.name, req.role, "LINKBAG", form, vertex.id)
            }
        }
    }

    fun helpers(dependencies: Map<IndexFieldAddress, LinkDependency>, modelClasses: Set<String>) {
        val groups = dependencies.values.groupBy { dep -> dep.declaration.helper?.let { it.owner to it.name } }
        for ((key, entries) in groups) {
            if (key == null) continue
            val helper = checkNotNull(entries.first().declaration.helper)
            val claims = entries.flatMap { it.claims }.distinct()
            val active = claims.filter { helper.owner in it.use.effectiveSources }
            if (active.map { it.signature() }.distinct().size > 1) {
                conflicts += LinkConflict(helper.owner, helper.name, claims)
            }
            val covered = complete(helper.owner, stored.completedVertexExtents)
            if (!covered || entries.any { it.claims.isEmpty() } ||
                claims.any { !it.resolved || helper.owner !in it.use.effectiveSources }) {
                note(LinkFinding.UNRESOLVED, helper.owner, helper.name, INDEX_HELPER)
            }
            val referents = active.map { it.use.target }.filter { it in modelClasses }.distinct()
            val contexts = descendants[helper.owner] ?: listOf(helper.owner)
            for (referent in referents.takeIf { it.isNotEmpty() } ?: listOf(null)) {
                for (context in contexts) field(helper.copy(referent = referent), context,
                    covered && active.isNotEmpty(), false)
            }
        }
    }
}
