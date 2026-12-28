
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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.requiresLink

/** Physically remove only directions which no longer have a model or client owner. */
internal fun DatabaseSessionEmbedded.purgeRetiredEdges(labels: Set<String>, active: RelationshipPlan) {
    if (labels.isEmpty()) return
    val activeLabels = active.footprint.edgeLabels
    check(labels.none { label -> activeLabels.any { it.equals(label, ignoreCase = true) } }) {
        "Cannot purge an active relationship direction"
    }
    val tx = activeTransaction
    check(effectiveReadAtomicOperation === tx.atomicOperation && tx.atomicOperation != null && hooks.isEmpty()) {
        "Relationship purge requires the caller's native writer"
    }
    for (label in labels) {
        val cls = checkNotNull(schema.getClass(label)) { "Missing retired edge [$label]" }
        check(cls.name == label && cls.isEdgeType && !cls.isAbstract && cls.allSubclasses.isEmpty()) {
            "Unsupported retired edge [$label]"
        }
        check(cls.collectionIds.all { schema.getClassByCollectionId(it)?.name == label }) { "Uncertain retired extent [$label]" }
        for (edge in migrationRecords(cls.collectionIds) { tx.loadEdgeOrNull(it) as EdgeEntityImpl? }) {
            removeObsoleteEdge(edge, active)
        }
    }
}

/** Delete a row without DNQ application cascades, but preserve constraints on surviving peers. */
internal fun DatabaseSessionEmbedded.deleteObsoleteVertex(row: VertexEntityImpl, active: RelationshipPlan) {
    val tx = activeTransaction
    check(effectiveReadAtomicOperation === tx.atomicOperation && tx.atomicOperation != null && hooks.isEmpty() &&
        row.boundedToSession === this && tx.loadRecord(row.identity) === row) {
        "Obsolete row deletion requires the caller's native writer and row"
    }
    val incident = LinkedHashMap<RID, EdgeEntityImpl>()
    for (edge in row.getEdges(Direction.BOTH)) {
        val native = edge as EdgeEntityImpl
        incident[native.identity] = native
    }
    // Validate against the FINAL physical state, not the pre-delete cardinality. Both edges of
    // a reciprocal group (and both ends of a self edge) are removed in the same operation.
    val incidentIds = incident.keys
    for (group in active.groups) for (binding in group.directions) {
        if (!binding.use.end.declaration.cardinality.requiresLink) continue
        for (edge in incident.values) {
            if (edge.schemaClassName != binding.label) continue
            val source = tx.loadVertex(checkNotNull(edge.fromLink).identity) as VertexEntityImpl
            if (source.identity == row.identity || source.schemaClassName !in binding.use.effectiveSources) continue
            val stillLinked = source.getEdges(Direction.OUT, binding.label).any { it.identity !in incidentIds }
            check(stillLinked) {
                "Deleting ${row.identity} would orphan required link ${binding.use.end.declaration.databaseName} on ${source.identity}"
            }
        }
    }
    for (edge in incident.values) removeObsoleteEdge(edge, active)
    row.delete()
}

/** Iterate exact obsolete class extents, never descendant or unrelated application rows. */
internal fun DatabaseSessionEmbedded.deleteObsoleteRows(obsoleteTypes: Set<String>, active: RelationshipPlan) {
    if (obsoleteTypes.isEmpty()) return
    val tx = activeTransaction
    check(effectiveReadAtomicOperation === tx.atomicOperation && tx.atomicOperation != null && hooks.isEmpty()) {
        "Obsolete row deletion requires the caller's native writer"
    }
    for (type in obsoleteTypes) {
        val cls = checkNotNull(schema.getClass(type)) { "Missing obsolete vertex [$type]" }
        check(cls.name == type && cls.isVertexType) { "Unsupported obsolete vertex [$type]" }
        if (cls.isAbstract) continue
        check(cls.collectionIds.all { schema.getClassByCollectionId(it)?.name == type }) { "Uncertain obsolete extent [$type]" }
        for (row in migrationRecords(cls.collectionIds) { tx.loadVertexOrNull(it) as VertexEntityImpl? }) {
            deleteObsoleteVertex(row, active)
        }
    }
}

private fun DatabaseSessionEmbedded.removeObsoleteEdge(edge: EdgeEntityImpl, active: RelationshipPlan) {
    val source = activeTransaction.loadVertex(checkNotNull(edge.fromLink).identity) as VertexEntityImpl
    val target = activeTransaction.loadVertex(checkNotNull(edge.toLink).identity) as VertexEntityImpl
    val label = edge.schemaClassName
    edge.delete()
    // Roles are stored on the child, and are not themselves an edge declaration. A retired
    // reverse direction may leave its forward direction active as an ordinary directed link.
    // Clear only the old ownership pair, never a currently active aggregation's roles.
    for (vertex in if (source.identity == target.identity) listOf(source) else listOf(source, target)) {
        val forward = vertex.getProperty<String>(CHILD_TO_PARENT_FIELD) ?: continue
        val reverse = vertex.getProperty<String>(PARENT_TO_CHILD_FIELD) ?: continue
        val owner = schema.getClass(label).getProperty("out").linkedClass.name
        if (declaredEdgeClassName(owner, forward) != label && declaredEdgeClassName(owner, reverse) != label) continue
        if (active.groups.any { it.ownership?.childToParent == forward && it.ownership.parentToChild == reverse &&
                vertex.schemaClassName in it.primary.use.effectiveSources }) continue
        vertex.removeProperty<String>(CHILD_TO_PARENT_FIELD)
        vertex.removeProperty<String>(PARENT_TO_CHILD_FIELD)
    }
}
