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
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.AssociationEndType.ChildEnd
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndType.ParentEnd
import java.util.Collections

internal const val PARENT_TO_CHILD_FIELD = "__PARENT_TO_CHILD_LINK_NAME__"
internal const val CHILD_TO_PARENT_FIELD = "__CHILD_TO_PARENT_LINK_NAME__"

internal data class PlannedRelationship(
    val source: VertexEntityImpl, val target: VertexEntityImpl, val binding: RelationshipOperationCheck.Prepared
)
internal data class ParentLinks(val parentToChild: String, val childToParent: String)
internal data class ParentChange(val child: VertexEntityImpl, val before: ParentLinks?, val after: ParentLinks?)

/** A complete, immutable receipt for one edit in the transaction in which it was inspected. */
internal class YouTrackDbRelationshipEditPlan private constructor(
    private val view: YouTrackDbBoundRelationshipView,
    private val version: Long,
    removed: Collection<BoundRelationshipEdge>, added: Collection<PlannedRelationship>,
    changedParents: Collection<ParentChange>
) {
    val removals: List<BoundRelationshipEdge> = Collections.unmodifiableList(ArrayList(removed))
    val additions: List<PlannedRelationship> = Collections.unmodifiableList(ArrayList(added))
    val parentChanges: List<ParentChange> = Collections.unmodifiableList(ArrayList(changedParents))
    private var claimed = false

    fun claim(session: DatabaseSessionEmbedded) {
        check(!claimed) { "Relationship edit plan already claimed" }
        view.requireCurrent(session, version)
        claimed = true
    }

    companion object {
        fun add(
            view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId,
            target: VertexEntityImpl, graph: OwnedRelationshipGraph? = null,
        ) = Planner(view, graph).plan(source, slot, target, Action.ADD)

        fun set(
            view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId,
            target: VertexEntityImpl?, graph: OwnedRelationshipGraph? = null,
        ) = Planner(view, graph).plan(source, slot, target, Action.SET)

        fun remove(
            view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId,
            target: VertexEntityImpl, graph: OwnedRelationshipGraph? = null,
        ) = Planner(view, graph).plan(source, slot, target, Action.REMOVE)

        fun clear(view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId) =
            Planner(view).plan(source, slot, null, Action.CLEAR)
    }

    private enum class Action { ADD, SET, REMOVE, CLEAR }
    private data class EndKey(val owner: RID, val slot: LinkSlotId)
    private data class PairKey(val source: RID, val target: RID, val slot: LinkSlotId)
    private class Occupancy(
        val source: VertexEntityImpl, val slot: LinkSlotId, val binding: RelationshipOperationCheck.Prepared,
        private val rows: List<BoundRelationshipEdge>? = null,
        val byTarget: Map<RID, BoundRelationshipEdge>? = null,
    ) {
        val size: Int get() = byTarget?.size ?: checkNotNull(rows).size
        val edges: Collection<BoundRelationshipEdge> get() = byTarget?.values ?: checkNotNull(rows)
        var delta = 0
    }

    private class Planner(
        private val view: YouTrackDbBoundRelationshipView,
        private val graph: OwnedRelationshipGraph? = null,
    ) {
        private val version = view.stamp()
        private val occupied = linkedMapOf<EndKey, Occupancy>()
        private val affected = linkedSetOf<EndKey>()
        private val removed = linkedMapOf<RID, BoundRelationshipEdge>()
        private val added = linkedMapOf<PairKey, PlannedRelationship>()
        private val children = linkedMapOf<RID, Pair<VertexEntityImpl, ParentLinks?>>()
        private val checkingChildren = hashSetOf<RID>()

        fun plan(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl?, action: Action): YouTrackDbRelationshipEditPlan {
            val current = load(source, slot)
            affected += EndKey(source.identity, slot)
            val end = current.binding.expected.use.end.declaration
            require(if (action == Action.ADD) end.cardinality.isMultiple else if (action == Action.SET) !end.cardinality.isMultiple else true) {
                "$action is incompatible with cardinality of $slot"
            }
            if (target != null) checkIncoming(target, view.binding(source, slot, target))
            when (action) {
                Action.ADD -> {
                    val destination = requireNotNull(target)
                    if (graph == null) {
                        current.edges.forEach { pair(it) }
                        require(current.edges.none { it.target.identity == destination.identity }) {
                            "Duplicate relationship at $slot to ${destination.identity}"
                        }
                    }
                    insert(source, slot, destination)
                }
                Action.SET -> {
                    val edge = if (target != null && current.size == 1) peer(current, target.identity) else null
                    if (edge != null) {
                        touchContainment(edge.source, edge.target, edge.binding)
                        pair(edge)
                    } else {
                        eraseEdges(current)
                        if (target != null) insert(source, slot, target)
                    }
                }
                Action.REMOVE -> {
                    val destination = checkNotNull(target).identity
                    if (graph != null) peer(current, destination)?.let(::erase)
                    else current.edges.filter { it.target.identity == destination }.forEach(::erase)
                }
                Action.CLEAR -> eraseEdges(current)
            }
            val parentChanges = children.values.mapNotNull { (child, before) ->
                val after = parentLinks(child)
                if (before == after) null else ParentChange(child, before, after)
            }
            for (key in affected) {
                val endState = occupied.getValue(key)
                val count = if (graph != null) endState.size + endState.delta else {
                    endState.edges.count { it.rid !in removed } + added.values.count {
                        it.source.identity == endState.source.identity && it.binding.expected.use.end.slot == endState.slot
                    }
                }
                val bounds = endState.binding.expected.use.end.declaration.cardinality
                require((count > 0 || !bounds.requiresLink) && (bounds.isMultiple || count <= 1)) {
                    "Final cardinality $bounds at ${endState.slot} on ${endState.source.identity}: $count"
                }
            }
            view.requireCurrent(view.session, version)
            return YouTrackDbRelationshipEditPlan(view, version, removed.values, added.values, parentChanges)
        }

        private fun load(source: VertexEntityImpl, slot: LinkSlotId): Occupancy {
            val key = EndKey(source.identity, slot)
            return occupied.getOrPut(key) {
                val binding = view.binding(source, slot)
                if (graph != null) {
                    opposite(binding)
                    Occupancy(source, slot, binding, byTarget = graph.outgoing(source, slot))
                } else {
                    val edges = view.outgoing(source, slot)
                    opposite(binding)?.let { view.checkReciprocal(source, it, edges) }
                    Occupancy(source, slot, binding, rows = edges)
                }
            }
        }

        private fun checkIncoming(target: VertexEntityImpl, binding: RelationshipOperationCheck.Prepared) {
            if (graph == null) view.checkIncoming(target, binding) else graph.checkIncoming(target, binding)
        }

        private fun visit(edge: BoundRelationshipEdge): BoundRelationshipEdge {
            graph?.work?.let { it.peerVisits++ }
            return edge
        }

        private fun peer(state: Occupancy, target: RID): BoundRelationshipEdge? {
            val keyed = state.byTarget
            return if (keyed != null) keyed[target]?.let(::visit)
            else state.edges.singleOrNull { it.target.identity == target }
        }

        private fun hasLivePeer(state: Occupancy, target: RID): Boolean =
            if (graph != null) peer(state, target)?.let { it.rid !in removed } == true
            else state.edges.any { it.target.identity == target && it.rid !in removed }

        private fun eraseEdges(state: Occupancy) {
            for (edge in state.edges) if (visit(edge).rid !in removed) erase(edge)
        }

        private fun opposite(binding: RelationshipOperationCheck.Prepared): LinkSlotId? {
            val end = binding.expected.use.end.declaration
            if (end.endType == DirectedAssociationEnd) return null
            val other = requireNotNull(view.contexts.localOpposite(end)) { "Missing reciprocal declaration for ${binding.expected.use.end.slot}" }
            require(other.declaration.oppositeProperty == end.property &&
                (end.endType == ParentEnd && other.declaration.endType == ChildEnd ||
                    end.endType == ChildEnd && other.declaration.endType == ParentEnd ||
                    end.endType == other.declaration.endType)) {
                "Inconsistent reciprocal declaration for ${binding.expected.use.end.slot}"
            }
            return other.slot
        }

        private fun pair(edge: BoundRelationshipEdge): BoundRelationshipEdge? {
            val slot = opposite(edge.binding) ?: return null
            val reverse = load(edge.target, slot)
            val match = peer(reverse, edge.source.identity)
            require(match != null && match.rid != edge.rid && opposite(reverse.binding) == edge.binding.expected.use.end.slot) {
                "Missing or ambiguous reciprocal edge for ${edge.rid} at $slot"
            }
            return match
        }

        private fun erase(edge: BoundRelationshipEdge) {
            if (edge.rid in removed) return
            touchContainment(edge.source, edge.target, edge.binding)
            val reverse = pair(edge)
            if (reverse != null) touchContainment(reverse.source, reverse.target, reverse.binding)
            recordRemoval(edge)
            if (reverse != null) recordRemoval(reverse)
        }

        private fun recordRemoval(edge: BoundRelationshipEdge) {
            val key = EndKey(edge.source.identity, edge.binding.expected.use.end.slot)
            if (removed.put(edge.rid, edge) == null && graph != null) occupied.getValue(key).delta--
            affected += key
        }

        private fun recordAddition(source: VertexEntityImpl, target: VertexEntityImpl, binding: RelationshipOperationCheck.Prepared) {
            val slot = binding.expected.use.end.slot
            val key = EndKey(source.identity, slot)
            val previous = added.put(PairKey(source.identity, target.identity, slot), PlannedRelationship(source, target, binding))
            if (previous == null && graph != null) occupied.getValue(key).delta++
            affected += key
        }

        private fun insert(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl) {
            val binding = view.binding(source, slot, target)
            checkIncoming(target, binding)
            val current = load(source, slot)
            require(!hasLivePeer(current, target.identity) &&
                PairKey(source.identity, target.identity, slot) !in added) { "Duplicate relationship at $slot to ${target.identity}" }
            touchContainment(source, target, binding)
            val child = when (binding.expected.use.end.declaration.endType) {
                ParentEnd -> target
                ChildEnd -> source
                else -> null
            }
            if (child != null) {
                for (childSlot in childSlots(child)) {
                    eraseEdges(load(child, childSlot))
                }
            }
            val reverseSlot = opposite(binding)
            if (reverseSlot != null) {
                require(reverseSlot != slot || source.identity != target.identity) {
                    "Self-reciprocal relationship has no unique physical pairing at $slot"
                }
                val reverseBinding = view.binding(target, reverseSlot, source)
                checkIncoming(source, reverseBinding)
                require(opposite(reverseBinding) == slot) { "Inconsistent reciprocal binding at $reverseSlot" }
                val reverse = load(target, reverseSlot)
                if (graph == null) reverse.edges.forEach { pair(it) }
                require(!hasLivePeer(reverse, source.identity) &&
                    PairKey(target.identity, source.identity, reverseSlot) !in added) {
                    "Duplicate reciprocal relationship at $reverseSlot"
                }
                if (!reverseBinding.expected.use.end.declaration.cardinality.isMultiple) {
                    eraseEdges(reverse)
                }
                touchContainment(target, source, reverseBinding)
                recordAddition(target, source, reverseBinding)
            }
            recordAddition(source, target, binding)
        }

        private fun touchContainment(source: VertexEntityImpl, target: VertexEntityImpl, binding: RelationshipOperationCheck.Prepared) {
            when (binding.expected.use.end.declaration.endType) {
                ParentEnd -> touchChild(target)
                ChildEnd -> touchChild(source)
                else -> Unit
            }
        }

        private fun childSlots(child: VertexEntityImpl): List<LinkSlotId> {
            val name = view.type(child)
            val ancestry = view.contexts.classes.getValue(name).type.ancestors + name
            return ancestry.flatMap { host -> view.contexts.classes.getValue(host).type.endpoints.mapNotNull { end ->
                if (end.endType == ChildEnd) LinkSlotId(host, end.property.kotlinName) else null
            } }
        }

        private fun touchChild(child: VertexEntityImpl) {
            if (child.identity in children || !checkingChildren.add(child.identity)) return
            try {
                val parentName = child.getProperty<String>(PARENT_TO_CHILD_FIELD)
                val childName = child.getProperty<String>(CHILD_TO_PARENT_FIELD)
                require((parentName == null) == (childName == null)) { "Incomplete containment hints on ${child.identity}" }
                var edge: BoundRelationshipEdge? = null
                for (slot in childSlots(child)) for (candidate in load(child, slot).edges) {
                    val current = visit(candidate)
                    require(edge == null) { "Multiple physical parents for ${child.identity}" }
                    edge = current
                }
                require((edge == null) == (parentName == null)) { "Containment hints disagree with physical parent on ${child.identity}" }
                if (edge != null) {
                    require(edge.binding.expected.use.end.declaration.databaseName == childName &&
                        view.contexts.localOpposite(edge.binding.expected.use.end.declaration)?.declaration?.databaseName == parentName) {
                        "Containment hints disagree with selected parent slot on ${child.identity}"
                    }
                    pair(edge)
                }
                children[child.identity] = child to if (parentName == null) null else ParentLinks(parentName, requireNotNull(childName))
            } finally {
                checkingChildren.remove(child.identity)
            }
        }

        private fun parentLinks(child: VertexEntityImpl): ParentLinks? {
            var final: RelationshipOperationCheck.Prepared? = null
            fun retain(binding: RelationshipOperationCheck.Prepared) {
                require(final == null) { "Multiple final parents for ${child.identity}" }
                final = binding
            }
            for (slot in childSlots(child)) {
                for (edge in load(child, slot).edges) if (visit(edge).rid !in removed) retain(edge.binding)
                for ((key, edge) in added) if (key.source == child.identity && key.slot == slot) retain(edge.binding)
            }
            val binding = final ?: return null
            val end = binding.expected.use.end.declaration
            val parent = requireNotNull(view.contexts.localOpposite(end)) { "Missing parent declaration for ${child.identity}" }
            return ParentLinks(parent.declaration.databaseName, end.databaseName)
        }
    }
}
