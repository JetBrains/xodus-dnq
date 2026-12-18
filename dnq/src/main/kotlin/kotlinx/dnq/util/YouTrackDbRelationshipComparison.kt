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

internal enum class LinkFinding { UNRESOLVED, MISSING, EXTRA, BASE, PAYLOAD, OWNER, TYPE, REFERENT }
internal data class LinkDiagnostic(
    val finding: LinkFinding, val context: String, val field: String?, val role: LinkStorageRole?,
    val expected: String? = null, val observed: String? = null, val row: Physical? = null
)
internal data class LinkConflict(val owner: String, val field: String?, val claims: List<RelationshipClaim>)
internal enum class FieldOwnership { DECLARED, INHERITED, SHADOWED, UNDECLARED, UNKNOWN }
internal data class LinkFieldCheck(
    val requirement: ExpectedLinkStorage, val context: String, val property: Property?, val ownership: FieldOwnership
)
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
    val dependencies: Map<IndexFieldAddress, LinkDependency>, val evidence: Evidence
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
        comparison.diagnostics, comparison.fields, comparison.raw, dependencies, view.stored)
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
        val cls = stored.classes[context]
        val prop = cls?.effective?.get(req.name)
        val local = cls?.declared?.get(req.name)
        val ownership = when {
            cls == null || prop == null && local != null -> FieldOwnership.UNKNOWN
            prop == null -> FieldOwnership.UNDECLARED
            stored.classes[prop.owner]?.declared?.get(req.name) != prop ||
                prop.owner !in ancestry[context].orEmpty() || local != null && local != prop -> FieldOwnership.UNKNOWN
            prop.owner == context && ancestry.getValue(context).any {
                it != context && stored.classes[it]?.declared?.containsKey(req.name) == true
            } -> FieldOwnership.SHADOWED
            prop.owner == context -> FieldOwnership.DECLARED
            else -> FieldOwnership.INHERITED
        }
        fields += LinkFieldCheck(req, context, prop, ownership)
        fun report(kind: LinkFinding, expected: String? = null, actual: String? = null) =
            note(kind, context, req.name, req.role, expected, actual)
        when (ownership) {
            FieldOwnership.UNDECLARED -> report(if (covered) LinkFinding.MISSING else LinkFinding.UNRESOLVED, req.owner)
            FieldOwnership.UNKNOWN -> report(LinkFinding.UNRESOLVED, req.owner, prop?.owner)
            else -> if (prop?.owner != req.owner) report(LinkFinding.OWNER, req.owner, prop?.owner)
        }
        if (prop != null) {
            val type = if (req.role.kind == LinkStorageKind.LINK) PropertyType.LINK else PropertyType.LINKBAG
            if (prop.type != type) report(LinkFinding.TYPE, type.name, prop.type.name)
            if (prop.linkedType != null) report(LinkFinding.TYPE, "linked class", prop.linkedType.name)
            if (prop.linkedClass == null || req.referent == null) report(LinkFinding.UNRESOLVED, req.referent, prop.linkedClass)
            else if (prop.linkedClass != req.referent) report(LinkFinding.REFERENT, req.referent, prop.linkedClass)
        }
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
