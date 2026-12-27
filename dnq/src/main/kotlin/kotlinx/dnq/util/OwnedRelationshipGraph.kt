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

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import kotlinx.dnq.util.RelationshipOperationCheck.Prepared

/**
 * One writer has exclusive use of these labels. Load each physical side from the original
 * endpoint snapshot once. Both sides of every edited edge must be loaded before the write;
 * thereafter their membership comes from actual writer receipts until independent readback.
 */
internal class OwnedRelationshipGraph(
    private val view: YouTrackDbBoundRelationshipView,
    private val schema: OwnedRelationshipSchema,
    private val primary: ExpectedRelationshipBinding,
    private val reciprocal: ExpectedRelationshipBinding?,
    private val ownership: ParentLinks?,
    private val newLayout: Boolean,
) {
    private data class Side(val row: VertexEntityImpl, val end: ExpectedRelationshipBinding, val outgoing: Boolean)
    private class Adjacency {
        val peers = linkedMapOf<RID, BoundRelationshipEdge>()
        var checked = false
    }

    private val sides = hashMapOf<Side, Adjacency>()
    private val tx = view.session.activeTransaction
    private val writer = YouTrackDbRelationshipWriter(view.session)
    val work get() = schema.work

    private fun load(side: Side): Adjacency = sides.getOrPut(side) {
        val (row, end, outgoing) = side
        val slot = end.use.end.slot
        val adjacency = Adjacency()
        for (edge in view.snapshotSide(row, slot, outgoing)) {
            val id = if (outgoing) edge.target else edge.source
            val peer = tx.loadVertex(id) as VertexEntityImpl
            val source = if (outgoing) row else peer
            val target = if (outgoing) peer else row
            val bound = BoundRelationshipEdge(source, target, view.binding(source, slot, target), edge.rid)
            check(adjacency.peers.put(id, bound) == null) { "Duplicate relationship member on ${row.identity}" }
        }
        adjacency
    }

    /** Check opposite bags by key. Recursing through a shared endpoint here would rescan all its neighbors. */
    private fun checked(side: Side): Map<RID, BoundRelationshipEdge> {
        val adjacency = load(side)
        val peers = adjacency.peers
        if (adjacency.checked) return peers
        val (row, end, outgoing) = side
        val inverse = if (end === primary) reciprocal else primary
        val reverse = inverse?.let { load(Side(row, it, !outgoing)).peers }
        if (reverse != null) require(reverse.size == peers.size) { "Missing reciprocal relationship on ${row.identity}" }
        val child = (end === primary) == outgoing
        if (ownership != null && child) verifyParent(row, ownership.takeUnless { newLayout && peers.isEmpty() })
        for ((id, edge) in peers) {
            work?.let { it.peerVisits++ }
            val other = if (outgoing) edge.target else edge.source
            check(load(Side(other, end, !outgoing)).peers[row.identity]?.rid == edge.rid) {
                "Missing opposite bag member for ${edge.rid}"
            }
            if (inverse != null) {
                val back = reverse?.get(id)
                require(back != null && back.rid != edge.rid &&
                    load(Side(other, inverse, outgoing)).peers[row.identity]?.rid == back.rid) {
                    "Missing reciprocal relationship for ${edge.rid}"
                }
            }
            if (ownership != null && !child) verifyParent(other, ownership)
        }
        adjacency.checked = true
        return peers
    }

    fun members(row: VertexEntityImpl, end: ExpectedRelationshipBinding, allowUnassigned: Boolean): Map<RID, BoundRelationshipEdge> {
        val peers = checked(Side(row, end, true))
        check(allowUnassigned || peers.isNotEmpty() || !end.use.end.declaration.cardinality.requiresLink) {
            "Missing required link ${end.use.end.slot}"
        }
        return peers
    }

    fun outgoing(source: VertexEntityImpl, slot: LinkSlotId): Map<RID, BoundRelationshipEdge> =
        members(source, view.binding(source, slot).expected, allowUnassigned = newLayout)

    fun checkIncoming(target: VertexEntityImpl, binding: Prepared) {
        checked(Side(target, binding.expected, false))
    }

    fun apply(edit: YouTrackDbRelationshipEditPlan) {
        for ((child, before) in edit.parentChanges) verifyParent(child, before)
        val written = writer.apply(edit)
        schema.changed()
        for (edge in written.removals) update(edge, add = false)
        for (edge in written.additions) update(edge, add = true)
        for ((child, _, after) in written.parentChanges) verifyParent(child, after)
    }

    private fun update(edge: BoundRelationshipEdge, add: Boolean) {
        val (source, target, binding) = edge
        fun updateSide(row: VertexEntityImpl, peer: VertexEntityImpl, outgoing: Boolean) {
            val peers = sides.getValue(Side(row, binding.expected, outgoing)).peers
            if (add) check(peers.put(peer.identity, edge) == null) { "Duplicate writer addition" }
            else check(peers.remove(peer.identity)?.rid == edge.rid) { "Unexpected writer removal" }
        }
        updateSide(source, target, true)
        updateSide(target, source, false)
    }

    fun verifyPending() {
        view.refreshOwned()
        for ((side, expected) in sides) {
            val (row, end, outgoing) = side
            val actual = view.snapshotSide(row, end.use.end.slot, outgoing)
            check(actual.size == expected.peers.size && actual.all { edge ->
                expected.peers[if (outgoing) edge.target else edge.source]?.rid == edge.rid
            }) { "Pending physical membership changed at ${row.identity}.${end.label}" }
            if (ownership != null && outgoing && end === primary) verifyParent(row, ownership)
        }
    }

    fun assignments(source: VertexEntityImpl, end: ExpectedRelationshipBinding): Map<RID, BoundRelationshipEdge> =
        sides[Side(source, end, true)]?.peers.orEmpty()

    fun verifyFirstAssignments(assignments: Map<Physical, Physical>) {
        var sources = 0
        for ((side, adjacency) in sides) if (side.outgoing && adjacency.peers.isNotEmpty()) {
            sources++
            val source = side.row.identity
            val target = adjacency.peers.keys.single()
            check(assignments[Physical(source.collectionId, source.collectionPosition)] == Physical(target.collectionId, target.collectionPosition)) {
                "Unexpected operation-local relationship membership in new extent"
            }
        }
        check(sources == assignments.size) { "Unexpected assignments in new extent" }
    }
}
