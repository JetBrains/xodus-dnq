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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.linkTargetEntityIdPropertyName
import jetbrains.exodus.query.metadata.CommittedIndexView
import jetbrains.exodus.query.metadata.IndexBagField
import jetbrains.exodus.query.metadata.NativeIndexComponent.LinkBagByValue
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.VerifiedIndexBag
import jetbrains.exodus.query.metadata.VerifiedIndexMembership
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Endpoint.Reference
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ValueState
import kotlinx.dnq.util.NativeLinkBindingEvidence.Rejected
import kotlinx.dnq.util.NativeLinkBindingEvidence.Rejected.Kind.CONFLICT
import kotlinx.dnq.util.NativeLinkBindingEvidence.Rejected.Kind.UNVERIFIABLE
import kotlinx.dnq.util.RelationshipOperationCheck.Prepared

/** Inactive. The caller owns exclusivity, committed preparation and cumulative phase selection. */
internal fun CompleteDeclarationCapture.nativeIndexPhases(
    autoIndex: Boolean, separatelyManagedNames: Set<String>
): DeclarationIndexPhases {
    val target = expectedRelationshipTarget()
    return DeclarationIndexPhases(planIndexes(autoIndex), ExpectedNativeLinkIndexAdapter(target),
        YouTrackDbIndexEvidence(this, ExpectedRelationshipMapping(target)), separatelyManagedNames)
}

/** Retain only declaration facts across views. Never use an expected adapter result as a writer selection. */
internal class YouTrackDbIndexEvidence(
    private val capture: CompleteDeclarationCapture,
    private val mapping: ExpectedRelationshipMapping,
    private val stockIndexNames: Set<String>? = null,
) : NativeIndexPhaseEvidence {
    private val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
    // An empty requiredHelpers set isn't proof of B's native-only writer scope. Every occurrence
    // excludes its own helper on its owner and descendants, not on unrelated siblings.
    private val claims = mapping.indexFields.filterValues { !it.field.isProperty }
    private val sourcesByOwner = buildMap<String, MutableList<String>> {
        for (address in claims.keys) getOrPut(address.owner) { arrayListOf(address.owner) }
        for (type in capture.declarations.types.values) if (type.registrationCategory == NATURAL) {
            for (base in type.ancestors) get(base)?.add(type.name)
        }
    }
    private val selections = buildMap {
        for (slot in capture.indexLinkSlots.values) {
            if (slot in this) continue
            val endpoint = capture.declarations.types[slot.host]?.endpoints?.singleOrNull { it.property.kotlinName == slot.key }
                ?: continue
            put(slot, RelationshipSchemaSelection(endpoint.property, slot))
        }
    }

    override fun readVerified(
        session: DatabaseSessionEmbedded, requests: Map<IndexFieldAddress, NativeLinkBindingRequest>
    ): NativeLinkBindingEvidence {
        if (requests.keys != claims.keys) {
            val address = requests.keys.firstOrNull { it !in claims } ?: claims.keys.first { it !in requests }
            return Rejected(address, null, UNVERIFIABLE, "Incomplete native-only writer scope")
        }
        val contexts = mutableMapOf<LinkSlotId, MutableMap<String, Prepared>>()
        val verified = linkedMapOf<IndexFieldAddress, VerifiedNativeLinkBinding>()
        for ((address, request) in requests) {
            val slot = request.slot
            if (capture.indexLinkSlots[address] != slot) return Rejected(address, null, UNVERIFIABLE, "Missing exact slot $slot")
            val selection = selections[slot] ?: return Rejected(address, null, UNVERIFIABLE, "No unique endpoint at $slot")
            val claim = claims.getValue(address)
            if (claim.link != slot || claim.helper == null) {
                return Rejected(address, null, UNVERIFIABLE, "Missing native-only helper exclusion for $slot")
            }
            val bySource = contexts.getOrPut(slot) { mutableMapOf() }
            var first: Prepared? = null
            for (source in request.sourceClasses) {
                // The same binder supplies the label used by the writer's addEdge and checks its
                // native field name, effective owner, edge referent and installed in.linkedClass.
                val bound = bySource.getOrPut(source) {
                    when (val result = binder.bind(session, selection, source)) {
                        is Prepared -> result
                        is RelationshipOperationCheck.Rejected -> {
                            val kind = when (result.failure) {
                                RelationshipBindingFailure.CONFLICT -> CONFLICT
                                RelationshipBindingFailure.UNVERIFIABLE -> UNVERIFIABLE
                            }
                            return Rejected(address, source, kind, "${result.context}: ${result.reason}")
                        }
                    }
                }
                if (bound.expected.indexFields[address] != claim) {
                    return Rejected(address, source, UNVERIFIABLE, "Writer selection does not cover $slot at $address")
                }
                if (first == null) first = bound
                else if (first.outgoing != bound.outgoing || first.targetVertexClass != bound.targetVertexClass) {
                    return Rejected(address, source, CONFLICT, "Different installed bindings for $slot")
                }
            }
            val binding = first ?: return Rejected(address, null, UNVERIFIABLE, "No source scope for $slot")
            for (source in sourcesByOwner.getValue(address.owner)) {
                if (source !in request.sourceClasses) {
                    return Rejected(address, null, UNVERIFIABLE, "Missing native-only source [$source] for $slot")
                }
            }
            val names = helperNames(claim.helper.name, binding.expected.label)
            for (endpoint in helperClasses(address.owner, binding.targetVertexClass)) {
                val context = endpoint.takeIf { it in request.sourceClasses }
                val installed = session.schema.getClass(endpoint)
                    ?: return Rejected(address, context, UNVERIFIABLE, "Missing helper exclusion class [$endpoint]")
                val helper = names.firstOrNull(installed::existsProperty)
                if (helper != null) {
                    return Rejected(address, context, CONFLICT, "Cannot exclude existing helper [$endpoint.$helper]")
                }
            }
            verified[address] = VerifiedNativeLinkBinding(slot, request.sourceClasses, binding.outgoing.owner,
                binding.outgoing.name, binding.expected.label, binding.targetVertexClass)
        }
        return NativeLinkBindingEvidence.Complete(verified)
    }

    override fun readMembership(
        session: DatabaseSessionEmbedded,
        requests: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
        requireEmpty: Boolean,
    ): CheckedIndexMembership {
        val origin = CommittedIndexView(session)
        val bySlot = requests.values.associateBy { it.slot }
        val selected = bySlot.keys.map { selections.getValue(it) }
        if (!requireEmpty && stockIndexNames != null) {
            val edgeClasses = requests.values.mapTo(hashSetOf()) { it.edgeClass }
            for (index in session.sharedContext.indexManager.getIndexes(session)) {
                val owner = index.definition?.className
                check(index.name in stockIndexNames || owner !in capture.declarations.types && owner !in edgeClasses) {
                    "Unexpected application index '${index.name}' on [$owner]"
                }
            }
        }
        // One batch checks both stored IDs in both directions against independently enumerated
        // endpoints. A link can cover more classes than its index (for example a sibling).
        val inventory = YouTrackDbRelationshipMembership(capture, selected, mapping).verify(session).inventory
        if (requireEmpty) {
            check(inventory.vertices.isEmpty() && inventory.edges.isEmpty()) {
                "Fresh native application index build requires empty relationship extents"
            }
        }
        // Include all occurrences of each selected writer slot, even indexes due later.
        val excluded = mutableMapOf<String, MutableMap<String, IndexFieldAddress>>()
        for ((address, claim) in claims) {
            val binding = bySlot[claim.link] ?: continue
            val names = helperNames(checkNotNull(claim.helper).name, binding.edgeClass)
            for (endpoint in helperClasses(address.owner, binding.targetVertexClass)) {
                check(endpoint in inventory.completedVertexExtents) { "Missing helper exclusion extent for $endpoint at $address" }
                val fields = excluded.getOrPut(endpoint) { mutableMapOf() }
                for (name in names) fields[name] = address
            }
        }
        val bags = mutableMapOf<IndexBagField, MutableMap<RID, VerifiedIndexBag>>()
        val labels = hashSetOf<String>()
        for ((address, binding) in requests) {
            check(binding.edgeClass in inventory.completedEdgeExtents) { "Missing edge extent at $address" }
            labels.add(binding.edgeClass)
            val link = LinkBagByValue(binding.declaringClass, binding.propertyName, binding.edgeClass)
            for (source in binding.checkedSourceClasses) {
                check(source in inventory.completedVertexExtents) { "Missing source extent for $source at $address" }
                bags.getOrPut(IndexBagField(source, link)) { mutableMapOf() }
            }
        }
        // Derive keys from the graph, not the bag or index. Retain repeated edges until the
        // source reader has checked the roster and needs distinct targets for each component.
        val edges = mutableMapOf<Physical, MutableMap<String, MutableMap<RID, RID>>>()
        for (edge in inventory.edges) {
            if (edge.concrete !in labels) continue
            val source = (edge.source as Reference).id
            val fields = edges.getOrPut(source) { mutableMapOf() }
            fields.getOrPut(edge.concrete) { mutableMapOf() }[edge.id.rid()] = (edge.target as Reference).id.rid()
        }
        val byClass = bags.entries.groupBy { it.key.sourceClass }
        for (row in inventory.vertices) {
            excluded[row.concrete]?.forEach { (name, address) ->
                check(name !in row.fields) { "Occupied helper [${row.concrete}.$name] on ${row.id} at $address" }
            }
            val fields = byClass[row.concrete] ?: continue
            val id = row.id.rid()
            val targets = edges[row.id]
            for ((key, roster) in fields) {
                val link = key.field
                val state = when (row.fields[link.property]?.state) {
                    null -> VerifiedIndexBag.State.ABSENT
                    ValueState.NULL -> VerifiedIndexBag.State.NULL
                    ValueState.EMPTY -> VerifiedIndexBag.State.EMPTY
                    ValueState.POPULATED -> VerifiedIndexBag.State.POPULATED
                    else -> error("Unverified bag ${row.concrete}.${link.property} on $id")
                }
                roster[id] = VerifiedIndexBag(state, targets?.get(link.edgeClass).orEmpty())
            }
        }
        return CheckedIndexMembership(requests, VerifiedIndexMembership(origin, bags))
    }

    private fun helperNames(logical: String, edgeClass: String): List<String> =
        if (stockIndexNames == null) listOf(logical) else listOf(logical, linkTargetEntityIdPropertyName(edgeClass))

    private fun helperClasses(owner: String, target: String): List<String> {
        val sources = sourcesByOwner.getValue(owner)
        return if (stockIndexNames == null || target in sources) sources else sources + target
    }

    private fun Physical.rid(): RID = RecordId(collection, position)
}
