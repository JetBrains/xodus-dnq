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
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.*
import kotlinx.dnq.util.LinkStorageRole.*

/** An independent expectation, not inferred from absence in a bag or the edge inventory. */
internal data class KnownEmptyRelationship(val source: Physical, val slot: LinkSlotId)

/** Checks storage in a fresh committed caller view. No writer or index evidence is inferred. */
internal class YouTrackDbRelationshipMembership(
    capture: CompleteDeclarationCapture,
    selections: List<RelationshipSchemaSelection>,
    mapping: ExpectedRelationshipMapping = ExpectedRelationshipMapping(capture),
) {
    private data class Scope(
        val label: String, val outgoing: ExpectedLinkStorage, val incoming: ExpectedLinkStorage,
        val sources: Set<String>, val targets: Set<String>
    )

    private data class FieldCheck(val scope: Scope, val storage: ExpectedLinkStorage)

    private val schema = YouTrackDbRelationshipSchemaPreparation(capture, selections, mapping)
    private val byLabel = mutableMapOf<String, Scope>()
    private val bySlot = mutableMapOf<LinkSlotId, Scope>()
    private val fields = buildMap<String, MutableMap<String, FieldCheck>> {
        val descendants = mutableMapOf<String, MutableSet<String>>()
        for (type in capture.declarations.types.values) if (type.registrationCategory == NATURAL) {
            for (base in type.ancestors) descendants.getOrPut(base) { mutableSetOf(base) }.add(type.name)
        }
        fun include(scope: Scope, storage: ExpectedLinkStorage, contexts: Set<String>) {
            val check = FieldCheck(scope, storage)
            for (context in contexts) getOrPut(context) { mutableMapOf() }.putIfAbsent(storage.name, check)
        }
        for ((declaration, slot, helpers) in selections) {
            val binding = mapping.select(declaration, slot)
            val scope = byLabel.getOrPut(binding.label) {
                val out = binding.edge.storage.single { it.role == OUTGOING }
                val incoming = binding.edge.storage.single { it.role == INCOMING }
                Scope(binding.label, out, incoming, binding.use.effectiveSources,
                    descendants[incoming.owner] ?: setOf(incoming.owner)).also {
                    include(it, out, it.sources)
                    include(it, incoming, it.targets)
                }
            }
            bySlot[slot] = scope
            for (address in helpers) {
                val helper = requireNotNull(binding.indexFields.getValue(address).helper)
                include(scope, helper, descendants[helper.owner] ?: setOf(helper.owner))
            }
        }
    }
    private val watched = fields.mapValues { (_, checks) -> checks.keys }

    fun verify(session: DatabaseSessionEmbedded, knownEmpty: Set<KnownEmptyRelationship> = emptySet()): MembershipEvidence {
        schema.verifyInstalled(session)
        val evidence = YouTrackDbRelationshipEvidenceReader().readMembers(session, watched)
        val inventory = evidence.inventory
        for (label in byLabel.keys) {
            check(label in inventory.completedEdgeExtents) { "Missing completed edge extent for [$label]" }
        }
        for (concrete in fields.keys) {
            check(concrete in inventory.completedVertexExtents) { "Missing completed vertex extent for [$concrete]" }
        }
        val vertices = inventory.vertices.associateBy { it.id }
        val expected = mutableMapOf<Physical, MutableMap<String, MutableMap<Physical, Physical>>>()
        fun record(row: Physical, field: String, edge: Physical, opposite: Physical) {
            expected.getOrPut(row) { mutableMapOf() }.getOrPut(field) { mutableMapOf() }[edge] = opposite
        }
        fun endpoint(edge: EdgeFact, end: Endpoint, role: String, covered: Set<String>): Physical {
            val id = (end as? Endpoint.Reference)?.id
                ?: error("Unresolved $role endpoint of [${edge.concrete}] edge ${edge.id}: $end")
            val vertex = vertices[id] ?: error("Dangling $role endpoint $id of [${edge.concrete}] edge ${edge.id}")
            check(vertex.concrete in covered) {
                "Wrong $role class [${vertex.concrete}] on $id for [${edge.concrete}] edge ${edge.id}"
            }
            return id
        }
        for (edge in inventory.edges) {
            val scope = byLabel[edge.concrete] ?: continue
            val source = endpoint(edge, edge.source, "source", scope.sources)
            val target = endpoint(edge, edge.target, "target", scope.targets)
            record(source, scope.outgoing.name, edge.id, target)
            record(target, scope.incoming.name, edge.id, source)
        }
        for ((source, slot) in knownEmpty) {
            val scope = requireNotNull(bySlot[slot]) { "No checked relationship for known-empty slot $slot" }
            val concrete = vertices[source]?.concrete
            require(concrete != null && concrete in scope.sources) { "Known-empty source $source is outside [${scope.label}]" }
            check(expected[source]?.get(scope.outgoing.name).isNullOrEmpty()) {
                "Known-empty source $source has edges for [${scope.label}.${scope.outgoing.name}]"
            }
        }
        for (row in inventory.vertices) {
            val checks = fields[row.concrete] ?: continue
            val pairs = evidence.members[row.id].orEmpty()
            val graph = expected[row.id].orEmpty()
            for ((name, check) in checks) verifyField(row, check, pairs[name], graph, vertices, inventory.edges)
        }
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Relationship membership check interrupted")
        return evidence
    }

    private fun verifyField(
        row: VertexFact, fieldCheck: FieldCheck, observed: List<BagMember>?, graph: Map<String, Map<Physical, Physical>>,
        vertices: Map<Physical, VertexFact>, edges: List<EdgeFact>
    ) {
        val field = fieldCheck.storage
        val helper = field.role == INDEX_HELPER
        fun where() = "[${fieldCheck.scope.label}] field [${row.concrete}.${field.name}] on ${row.id}"
        val actual = when (row.fields[field.name]?.state) {
            null, ValueState.NULL, ValueState.EMPTY -> emptyList()
            ValueState.POPULATED -> checkNotNull(observed) { "Missing raw members for ${where()}" }
            else -> error("Unreadable ${where()}")
        }
        val wanted = graph[if (helper) fieldCheck.scope.outgoing.name else field.name].orEmpty()
        field.bounds?.let { bounds ->
            check((!bounds.requiresLink || wanted.isNotEmpty()) && (bounds.isMultiple || wanted.size <= 1)) {
                "Outgoing cardinality $bounds violated by ${wanted.size} edges for ${where()}"
            }
        }
        if (actual.isNotEmpty()) {
            fun verifyPair(primary: Physical, secondary: Physical, opposite: Physical?) {
                check(opposite != null) {
                    val dangling = if (helper) primary !in vertices else edges.none { it.id == primary }
                    "${if (dangling) "Dangling" else "Unexpected"} stored ID $primary for ${where()}"
                }
                check(secondary == opposite) {
                    val concrete = vertices[secondary]?.concrete
                    val covered = if (field.role == INCOMING) fieldCheck.scope.sources else fieldCheck.scope.targets
                    val reason = when {
                        concrete == null -> "dangling vertex"
                        concrete !in covered -> "wrong class [$concrete]"
                        else -> "mismatch"
                    }
                    "Wrong stored opposite ID $secondary ($reason) for $primary in ${where()}; expected $opposite"
                }
            }
            if (helper) {
                // A helper carries one target occurrence per edge, even when targets repeat.
                val remaining = hashMapOf<Physical, Int>()
                for (target in wanted.values) remaining[target] = remaining.getOrDefault(target, 0) + 1
                for ((primary, secondary) in actual) {
                    val count = remaining.getOrDefault(primary, 0)
                    verifyPair(primary, secondary, primary.takeIf { count != 0 })
                    if (count == 1) remaining.remove(primary) else remaining[primary] = count - 1
                }
            } else {
                val seen = hashSetOf<Physical>()
                for ((primary, secondary) in actual) {
                    check(seen.add(primary)) { "Duplicate stored ID $primary for ${where()}" }
                    verifyPair(primary, secondary, wanted[primary])
                }
            }
        }
        check(actual.size == wanted.size) { "Missing stored members for ${where()}: ${actual.size} of ${wanted.size}" }
    }
}
