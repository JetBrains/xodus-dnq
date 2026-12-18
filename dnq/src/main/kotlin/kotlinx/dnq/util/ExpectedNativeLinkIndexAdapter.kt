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

import kotlinx.dnq.util.NativeLinkIndexResult.Complete
import kotlinx.dnq.util.NativeLinkIndexResult.Rejected

/** Resolves expected fields from the same declaration capture as the requested slots. */
internal class ExpectedNativeLinkIndexAdapter(
    private val projection: ExpectedRelationshipTarget
) : NativeLinkIndexAdapter {
    override fun resolveExpected(links: Map<IndexFieldAddress, LinkSlotId>): NativeLinkIndexResult {
        val bySlot = (projection.edges.values.asSequence().flatMap { edge ->
            edge.uses.asSequence().map { it to edge }
        } + projection.unlabeledUses.asSequence().map { it to null }).groupBy { it.first.end.slot }

        val fields = LinkedHashMap<IndexFieldAddress, ExpectedNativeLinkField>()
        for ((address, slot) in links) {
            val selected = bySlot[slot] ?: return Rejected(address, "No selected use for $slot")
            val applicable = selected.filter { (use, _) -> address.owner in use.effectiveSources }
            if (applicable.isEmpty()) return Rejected(address, "${address.owner} is not an effective source for $slot")

            val bindings = applicable.map { (use, edge) ->
                if (edge?.status == LinkProjectionStatus.CONFLICT) {
                    return Rejected(address, "Conflicting expected outgoing facts for $slot")
                }
                val outgoing = edge?.takeIf { it.status == LinkProjectionStatus.RESOLVED }?.storage.orEmpty()
                    .filter { it.role == LinkStorageRole.OUTGOING && it.owner == use.source }.distinct()
                if (outgoing.size > 1) return Rejected(address, "Conflicting expected outgoing facts for $slot")

                val field = outgoing.singleOrNull()
                val edgeClass = field?.referent
                if (field == null || edgeClass.isNullOrBlank() || edgeClass != use.label ||
                    field.owner.isBlank() || field.name.isBlank() || use.target.isBlank()) {
                    return Rejected(address, "Missing expected typed outgoing storage for $slot")
                }
                ExpectedNativeLinkField(field.owner, field.name, edgeClass, use.target)
            }.distinct()
            fields[address] = bindings.singleOrNull()
                ?: return Rejected(address, "Conflicting expected outgoing facts for $slot")
        }
        return Complete(fields)
    }
}
