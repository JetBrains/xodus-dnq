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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.ExpectedRelationshipBinding
import kotlinx.dnq.util.ParentLinks
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.verifyParent

/** Which logical opposite, if any, is currently maintained for a physical edge class. */
internal const val OPPOSITE = "dnqOpposite"

private fun ExpectedRelationshipBinding.oppositeMetadata(opposite: ExpectedRelationshipBinding): String =
    "${use.end.declaration.endType}:${opposite.label}"

/** Fresh stores have no predecessor pair. Import validates source reciprocity only when requested. */
internal fun RelationshipPlan.freshPairingMetadata(): Map<String, String?> = buildMap {
    for (group in groups) {
        val first = group.primary
        val second = group.reciprocal ?: continue
        put(first.label, first.oppositeMetadata(second))
        put(second.label, second.oppositeMetadata(first))
    }
}

/**
 * Schema metadata, not a record of script execution. A directed release can update one side
 * independently. Only activating a new pairing of existing edges needs a reciprocity check.
 */
internal fun RelationshipPlan.pairingChanges(
    session: DatabaseSessionEmbedded, retained: Set<String> = emptySet(),
): Map<String, String?> = buildMap {
    val schema = session.schema
    fun retire(label: String) {
        if (schema.getClass(label)?.getCustom(OPPOSITE) != null) put(label, null)
    }
    for (label in retained) retire(label)
    for (group in groups) {
        val first = group.primary
        val second = group.reciprocal
        if (second == null) {
            retire(first.label)
            continue
        }
        val left = schema.getClass(first.label)
        val right = schema.getClass(second.label)
        val forward = first.oppositeMetadata(second)
        val reverse = second.oppositeMetadata(first)
        if (left?.getCustom(OPPOSITE) == forward && right?.getCustom(OPPOSITE) == reverse) continue
        if (left != null && right != null) {
            session.requireReciprocal(first, second, group.ownership)
            session.requireReciprocal(second, first, null)
        }
        put(first.label, forward)
        put(second.label, reverse)
    }
}

/** Called in the same writer as the layout changes and script IDs, after all edges exist. */
internal fun DatabaseSessionEmbedded.applyPairingChanges(changes: Map<String, String?>) {
    for ((label, opposite) in changes) {
        val edge = checkNotNull(schema.getClass(label))
        if (opposite == null) edge.removeCustom(OPPOSITE) else edge.setCustom(OPPOSITE, opposite)
    }
}

/** Only the returning directions participate. The verified stock index is unique in [in, out] order. */
private fun DatabaseSessionEmbedded.requireReciprocal(
    direction: ExpectedRelationshipBinding, opposite: ExpectedRelationshipBinding, ownership: ParentLinks?,
) {
    val indexName = legacyIndexName(opposite.label, listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true)
    val index = checkNotNull(sharedContext.indexManager.getIndex(this, indexName))
    for (id in schema.getClass(direction.label).collectionIds) {
        RecordIteratorCollection<EdgeEntityImpl>(this, id, true).use { edges ->
            while (edges.hasNext()) {
                val edge = edges.next()
                val source = checkNotNull(edge.fromLink).identity
                val target = checkNotNull(edge.toLink).identity
                check(index.getRids(this, CompositeKey(source, target)).use { it.findAny().isPresent }) {
                    "Cannot activate ${direction.label} and ${opposite.label}: missing reciprocal edge for $source -> $target"
                }
                if (ownership != null) verifyParent(activeTransaction.loadVertex(source) as VertexEntityImpl, ownership)
            }
        }
    }
}
