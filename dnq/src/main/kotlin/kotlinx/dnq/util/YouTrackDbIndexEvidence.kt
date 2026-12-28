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
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.NativeLinkBindingEvidence.Rejected
import kotlinx.dnq.util.NativeLinkBindingEvidence.Rejected.Kind.CONFLICT
import kotlinx.dnq.util.NativeLinkBindingEvidence.Rejected.Kind.UNVERIFIABLE
import kotlinx.dnq.util.RelationshipOperationCheck.Prepared

/** Retain only declaration facts across views. Never use an expected adapter result as a writer selection. */
internal class YouTrackDbIndexEvidence(
    internal val capture: CompleteDeclarationCapture,
    internal val mapping: ExpectedRelationshipMapping,
) : NativeLinkBindingReader {
    private val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
    private val claims = mapping.indexFields.filterValues { !it.field.isProperty }
    private val sourcesByOwner = buildMap<String, MutableList<String>> {
        for (address in claims.keys) getOrPut(address.owner) { arrayListOf(address.owner) }
        for (type in capture.declarations.types.values) if (type.registrationCategory == NATURAL) {
            for (base in type.ancestors) get(base)?.add(type.name)
        }
    }
    internal val selections = buildMap {
        for (slot in capture.indexLinkSlots.values) {
            if (slot in this) continue
            val endpoint = capture.declarations.types[slot.host]?.endpoints?.singleOrNull { it.property.kotlinName == slot.key }
                ?: continue
            put(slot, RelationshipSchemaSelection(endpoint.property, slot))
        }
    }

    override fun readVerified(
        session: DatabaseSessionEmbedded, requests: Map<IndexFieldAddress, NativeLinkBindingRequest>
    ): NativeLinkBindingEvidence = readBindings(session, requests, claims.keys, binder)

    /** For startup inspection only: verify a selected set against exact target or installed singleton bounds. */
    fun inspectingBindings(installedBounds: Map<String, AssociationEndCardinality>): NativeLinkBindingReader {
        val inspecting = if (installedBounds.isEmpty()) binder
            else YouTrackDbRelationshipOperationBinding(capture, mapping.withOutgoingBounds(installedBounds))
        return NativeLinkBindingReader { session, requests ->
            readBindings(session, requests, requests.keys.intersect(claims.keys), inspecting)
        }
    }

    private fun readBindings(
        session: DatabaseSessionEmbedded,
        requests: Map<IndexFieldAddress, NativeLinkBindingRequest>,
        required: Set<IndexFieldAddress>,
        binder: YouTrackDbRelationshipOperationBinding,
    ): NativeLinkBindingEvidence {
        if (requests.keys != required) {
            val address = requests.keys.firstOrNull { it !in required } ?: required.first { it !in requests }
            return Rejected(address, null, UNVERIFIABLE, "Incomplete native-only writer scope")
        }
        val contexts = mutableMapOf<LinkSlotId, MutableMap<String, Prepared>>()
        val verified = linkedMapOf<IndexFieldAddress, VerifiedNativeLinkBinding>()
        for ((address, request) in requests) {
            val slot = request.slot
            if (capture.indexLinkSlots[address] != slot) return Rejected(address, null, UNVERIFIABLE, "Missing exact slot $slot")
            val selection = selections[slot] ?: return Rejected(address, null, UNVERIFIABLE, "No unique endpoint at $slot")
            val claim = claims.getValue(address)
            if (claim.link != slot) {
                return Rejected(address, null, UNVERIFIABLE, "Missing native-only index claim for $slot")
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
            verified[address] = VerifiedNativeLinkBinding(slot, request.sourceClasses, binding.outgoing.owner,
                binding.outgoing.name, binding.expected.label, binding.targetVertexClass)
        }
        return NativeLinkBindingEvidence.Complete(verified)
    }

}
