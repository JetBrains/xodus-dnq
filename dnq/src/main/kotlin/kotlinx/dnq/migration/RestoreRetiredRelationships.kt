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
package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import kotlinx.dnq.util.ExpectedLinkStorage
import kotlinx.dnq.util.LinkStorageKind
import kotlinx.dnq.util.LinkStorageRole
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.maximumLinks
import kotlinx.dnq.util.requiresLink

/** Catalog-only authorization to re-declare the BAGs of a previously retired direction. */
internal data class RetiredBagRestore(
    val label: String,
    val fields: List<ExpectedLinkStorage>,
    val aggregation: Boolean,
)

internal fun RelationshipPlan.retiredBagsToRestore(session: DatabaseSessionEmbedded): List<RetiredBagRestore> {
    val schema = session.schema
    return buildList {
        for (group in groups) for (direction in group.directions) {
            val label = direction.label
            val edge = schema.getClass(label) ?: continue
            val marker = edge.getCustom(RETIRED_BAG) ?: continue
            check(marker == "one" || marker == "many") { "Unknown retired relationship marker on [$label]" }
            check(group.edgeLabels.all { schema.getClass(it) != null }) {
                "Partially installed relationship ${group.edgeLabels} cannot restore retired BAGs"
            }
            val width = if (direction.use.end.declaration.cardinality.isMultiple) "many" else "one"
            check(marker == width && edge.name == label && edge.isEdgeType &&
                edge.getProperty("out")?.linkedClass?.name == direction.use.source &&
                edge.getProperty("in")?.linkedClass?.name == direction.use.target) {
                "Incompatible retired relationship edge [$label]"
            }
            val fields = direction.edge.storage.filter { it.role.kind == LinkStorageKind.LINKBAG }
            for (field in fields) {
                val owner = checkNotNull(schema.getClass(field.owner)) { "Missing retired BAG owner ${field.owner}" }
                val existing = owner.getProperty(field.name) ?: continue
                check(existing.ownerClass.name == field.owner && existing.name == field.name &&
                    existing.type == PropertyType.LINKBAG && existing.linkedClass?.name == label &&
                    existing.max == field.bounds?.maximumLinks) {
                    "Competing retired relationship field [${field.owner}.${field.name}]"
                }
            }
            add(RetiredBagRestore(label, fields, group.ownership != null))
        }
    }
}

/** Full relationship preflight runs in this same writer, before any changes are committed. */
internal fun DatabaseSessionEmbedded.restoreRetiredBags(restores: List<RetiredBagRestore>) {
    for (restore in restores) {
        val edge = checkNotNull(schema.getClass(restore.label))
        for (field in restore.fields) {
            val owner = schema.getClass(field.owner)
            // One-step creation with a linked class rejects populated reserved edge names.
            // Declare the BAG first, then set the referent in the same transaction.
            val bag = owner.getProperty(field.name) ?: owner.createProperty(field.name, PropertyType.LINKBAG)
                .setLinkedClass(edge)
            if (field.role != LinkStorageRole.OUTGOING) continue
            val bounds = checkNotNull(field.bounds)
            if (bag.min == null) bag.setMin("0")
            if (bag.max == null) bounds.maximumLinks?.let(bag::setMax)
            // Ordinary minima are finalized by the normal requiredness transition after scripts.
            if (restore.aggregation && bounds.requiresLink && bag.min == "0") {
                bag.setMin("1").setMandatory(true).setNotNull(true)
            }
        }
        edge.removeCustom(RETIRED_BAG)
    }
}
