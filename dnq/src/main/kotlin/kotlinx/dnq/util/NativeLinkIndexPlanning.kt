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

import jetbrains.exodus.query.metadata.ModelIndexCoverage
import jetbrains.exodus.query.metadata.ModelIndexDefinition
import jetbrains.exodus.query.metadata.ModelIndexField
import java.util.Collections
import java.util.IdentityHashMap

/** Resolve only the requested occurrences using B's expected relationship projection from the same capture. */
internal fun interface NativeLinkIndexAdapter {
    fun resolveExpected(links: Map<IndexFieldAddress, LinkSlotId>): NativeLinkIndexResult
}

internal sealed interface NativeLinkIndexResult {
    /** Contains exactly the requested addresses. No binding proves installation. */
    data class Complete(val fields: Map<IndexFieldAddress, ExpectedNativeLinkField>) : NativeLinkIndexResult

    /** Identifies an original requested address that could not be resolved. */
    data class Rejected(val address: IndexFieldAddress, val reason: String) : NativeLinkIndexResult
}

/**
 * Expected outgoing LINKBAG BY VALUE storage. The declaring class and bare property name identify
 * the storage field, not the index owner. The bag stores edge references, but the key is the
 * target vertex reference and the source vertex record owns the entry.
 */
internal data class ExpectedNativeLinkField(
    val declaringClass: String,
    val propertyName: String,
    val edgeClass: String,
    val targetVertexClass: String
)

internal sealed interface ExpectedNativeIndexField {
    data class Scalar(val field: ModelIndexField) : ExpectedNativeIndexField
    data class Link(val binding: ExpectedNativeLinkField) : ExpectedNativeIndexField
}

/** Ordered expected fields for a modeled backing. This is not an installed definition or a build input. */
internal data class ExpectedNativeIndexDefinition(
    val backing: ModelIndexDefinition,
    val fields: List<ExpectedNativeIndexField>
)

internal class NativeLinkIndexPlanningFailure(
    val address: IndexFieldAddress,
    val reason: String
) : IllegalArgumentException("Expected native link at $address: $reason")

internal fun DeclarationIndexPlan.planExpectedNativeIndexes(
    adapter: NativeLinkIndexAdapter
): List<ExpectedNativeIndexDefinition> {
    // Equal unresolved definitions can still be distinct survivors.
    val fieldsByBacking = IdentityHashMap<ModelIndexDefinition, List<ExpectedNativeIndexField>?>()
    for (backing in model.required) {
        require(backing !in fieldsByBacking) { "Repeated backing on ${backing.owner}" }
        fieldsByBacking[backing] = null
    }

    val links = LinkedHashMap<IndexFieldAddress, LinkSlotId>()
    for (coverage in model.coverage) {
        require(coverage.backing in fieldsByBacking) { "Missing surviving backing on ${coverage.backing.owner}" }
        for ((position, component) in coverage.request.fields.withIndex()) {
            if (component.field.isProperty) continue
            val address = coverage.linkAddress(position)
            val slot = indexLinkSlots[address]
                ?: throw NativeLinkIndexPlanningFailure(address, "Missing registered link slot")
            require(links.put(address, slot) == null) { "Repeated link occurrence at $address" }
        }
    }

    val expected = if (links.isEmpty()) emptyMap() else when (val result =
        adapter.resolveExpected(Collections.unmodifiableMap(links))) {
        is NativeLinkIndexResult.Rejected -> {
            require(result.address in links) { "Rejected unrequested address ${result.address}: ${result.reason}" }
            throw NativeLinkIndexPlanningFailure(result.address, result.reason)
        }
        is NativeLinkIndexResult.Complete -> {
            // Use full occurrence equality, regardless of how the adapter's map compares keys.
            val fields = LinkedHashMap<IndexFieldAddress, ExpectedNativeLinkField>()
            for ((address, binding) in result.fields.entries) {
                if (address in fields) throw NativeLinkIndexPlanningFailure(address, "Duplicate reply address")
                fields[address] = binding
            }
            val missing = links.keys.filterNot { it in fields }
            val surplus = fields.keys.filterNot { it in links }
            require(missing.isEmpty() && surplus.isEmpty()) {
                "Wrong expected link reply addresses. Missing: $missing. Surplus: $surplus"
            }
            for (address in links.keys) {
                val binding = fields.getValue(address)
                val blankIdentifier = when {
                    binding.declaringClass.isBlank() -> "declaringClass"
                    binding.propertyName.isBlank() -> "propertyName"
                    binding.edgeClass.isBlank() -> "edgeClass"
                    binding.targetVertexClass.isBlank() -> "targetVertexClass"
                    else -> continue
                }
                throw NativeLinkIndexPlanningFailure(address, "Blank storage identifier: $blankIdentifier")
            }
            fields
        }
    }

    for (coverage in model.coverage) {
        val fields = coverage.request.fields.mapIndexed { position, component ->
            if (component.field.isProperty) ExpectedNativeIndexField.Scalar(component)
            else ExpectedNativeIndexField.Link(expected.getValue(coverage.linkAddress(position)))
        }
        val representative = fieldsByBacking.getValue(coverage.backing)
        if (representative == null) {
            fieldsByBacking[coverage.backing] = fields
        } else {
            require(representative == fields) {
                "Conflicting ordered fields for backing on ${coverage.backing.owner} " +
                    "from request on ${coverage.request.owner} at index ${coverage.declaredIndexPosition}"
            }
        }
    }

    return model.required.map { backing ->
        ExpectedNativeIndexDefinition(backing, requireNotNull(fieldsByBacking.getValue(backing)) {
            "Missing requests for backing on ${backing.owner}"
        })
    }
}

internal fun ModelIndexCoverage.linkAddress(position: Int): IndexFieldAddress {
    val indexPosition = declaredIndexPosition
    require(indexPosition != null && indexPosition >= 0) {
        "Missing declaration ordinal for link field $position on ${request.owner}"
    }
    return IndexFieldAddress(request.owner, indexPosition, position)
}
