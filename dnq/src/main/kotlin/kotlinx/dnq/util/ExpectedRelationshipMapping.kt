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
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.LinkProjectionStatus.CONFLICT
import kotlinx.dnq.util.LinkProjectionStatus.RESOLVED
import kotlinx.dnq.util.LinkProjectionStatus.UNRESOLVED

/** Expected storage only; this grants no installed ownership, compatibility or content evidence. */
internal class ExpectedRelationshipBinding(
    val label: String,
    val use: ExpectedLinkUse,
    val edge: ExpectedLinkEdge,
    val indexFields: Map<IndexFieldAddress, ExpectedLinkIndexField>
)

/** Inactive view over the existing projection. Callers must already know the declaration and slot. */
internal class ExpectedRelationshipMapping private constructor(
    private val projection: ExpectedRelationshipTarget,
    val historicalIntent: RelationshipSchemaSelection?,
) {
    constructor(projection: ExpectedRelationshipTarget) : this(projection, null)

    companion object {
        /** A script intent key, never inserted into current capture and never evidence of installation. */
        fun historicalDirected(owner: String, name: String, target: String): ExpectedRelationshipMapping {
            val property = DeclarationPropertyId(owner, name)
            val slot = LinkSlotId(owner, name)
            val declaration = EndpointDeclaration(property, name, null, target, null, null, _0_1,
                DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
            val label = edgeClassName(name)
            val use = ExpectedLinkUse(slot, SelectedEnd(slot, declaration), null, target, setOf(owner), label)
            val edge = ExpectedLinkEdge("E", listOf(use), RESOLVED, use.requirements(label))
            return ExpectedRelationshipMapping(
                ExpectedRelationshipTarget(mapOf(label to edge), emptyList(), emptyList(), emptyMap()),
                RelationshipSchemaSelection(property, slot),
            )
        }
    }
    constructor(
        capture: CompleteDeclarationCapture,
        layout: RelationshipLabelLayout = RelationshipLabelLayout.HISTORICAL_QUALIFIED,
    ) : this(capture.expectedRelationshipTarget(layout))

    val indexFields: Map<IndexFieldAddress, ExpectedLinkIndexField> get() = projection.indexFields

    fun hasNoClaimOn(label: String): Boolean = projection.edges.keys.none { it.equals(label, ignoreCase = true) }
    val conflictedSlots: Set<LinkSlotId> by lazy {
        buildSet {
            for (edge in projection.edges.values) {
                if (edge.status == CONFLICT) for (use in edge.uses) add(use.end.slot)
            }
        }
    }

    private val uses = buildMap<LinkSlotId, ExpectedLinkUse> {
        // The projection checks all visits sharing a label; retain them in the binding's edge.
        for (edge in projection.edges.values) {
            for (use in edge.uses) putIfAbsent(use.end.slot, use)
        }
        for (use in projection.unlabeledUses) putIfAbsent(use.end.slot, use)
    }

    private val invalidIndexSlots = buildMap<LinkSlotId, LinkProjectionStatus> {
        for (field in indexFields.values) {
            val slot = field.link ?: continue
            when (field.status) {
                CONFLICT -> put(slot, CONFLICT)
                UNRESOLVED -> putIfAbsent(slot, UNRESOLVED)
                else -> Unit
            }
        }
    }

    private val bindings = buildMap<LinkSlotId, ExpectedRelationshipBinding> {
        val fieldsBySlot = mutableMapOf<LinkSlotId, MutableMap<IndexFieldAddress, ExpectedLinkIndexField>>()
        for ((address, field) in indexFields) {
            val slot = field.link ?: continue
            fieldsBySlot.getOrPut(slot) { linkedMapOf() }[address] = field
        }
        for ((slot, use) in uses) {
            val label = use.label ?: continue
            val edge = projection.edges.getValue(label)
            if (edge.status == RESOLVED && slot !in invalidIndexSlots) {
                put(slot, ExpectedRelationshipBinding(label, use, edge, fieldsBySlot[slot].orEmpty()))
            }
        }
    }

    /** Alternate preflight view only; preserve names, owners, referents and index field identities. */
    fun withOutgoingBounds(bounds: Map<String, AssociationEndCardinality>): ExpectedRelationshipMapping =
        ExpectedRelationshipMapping(projection.copy(edges = projection.edges.mapValues { (label, edge) ->
            val installed = bounds[label] ?: return@mapValues edge
            edge.copy(storage = edge.storage.map { field ->
                if (field.role == LinkStorageRole.OUTGOING) field.copy(bounds = installed) else field
            })
        }))

    fun select(declaration: DeclarationPropertyId, slot: LinkSlotId): ExpectedRelationshipBinding {
        val use = requireNotNull(uses[slot]) {
            if (projection.missingOpposites.any { it.slot == slot }) {
                "UNRESOLVED expected relationship $declaration at $slot: missing opposite"
            } else {
                "Missing expected relationship $declaration at $slot"
            }
        }
        require(use.end.declaration.property == declaration) {
            "Relationship $declaration does not match ${use.end.declaration.property} at $slot"
        }
        return requireNotNull(bindings[slot]) {
            val status = invalidIndexSlots[slot]
                ?: use.label?.let { projection.edges.getValue(it).status } ?: UNRESOLVED
            "$status expected relationship $declaration at $slot"
        }
    }
}
