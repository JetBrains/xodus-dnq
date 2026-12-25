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
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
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
        fun add(view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl) =
            Planner(view).plan(source, slot, target, Action.ADD)

        fun set(view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl?) =
            Planner(view).plan(source, slot, target, Action.SET)

        /** Additive SET only; no row changes until every prepared assignment has been accepted. */
        fun assignVacantDirected(
            view: YouTrackDbBoundRelationshipView, slot: LinkSlotId,
            assignments: List<Pair<VertexEntityImpl, VertexEntityImpl>>,
        ): YouTrackDbRelationshipEditPlan {
            val version = view.stamp()
            val sources = hashSetOf<RID>()
            val targets = hashSetOf<RID>()
            val additions = assignments.map { (source, target) ->
                val binding = view.binding(source, slot, target)
                val end = binding.expected.use.end.declaration
                require(end.endType == DirectedAssociationEnd && end.cardinality == _0_1 &&
                    binding.requiredHelpers.isEmpty()) { "Expected a prepared optional directed end at $slot" }
                require(source.identity.isPersistent && target.identity.isPersistent && sources.add(source.identity)) {
                    "Duplicate or unpersisted prepared assignment source ${source.identity}"
                }
                check(view.outgoing(source, slot).isEmpty()) { "Prepared assignment source is occupied: ${source.identity}" }
                if (targets.add(target.identity)) view.checkIncoming(target, binding)
                PlannedRelationship(source, target, binding)
            }
            view.requireCurrent(view.session, version)
            return YouTrackDbRelationshipEditPlan(view, version, emptyList(), additions, emptyList())
        }

        fun remove(view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl) =
            Planner(view).plan(source, slot, target, Action.REMOVE)

        fun clear(view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId) =
            Planner(view).plan(source, slot, null, Action.CLEAR)
    }

    private enum class Action { ADD, SET, REMOVE, CLEAR }
    private data class EndKey(val owner: RID, val slot: LinkSlotId)
    private data class PairKey(val source: RID, val target: RID, val slot: LinkSlotId)
    private data class Occupancy(
        val source: VertexEntityImpl, val slot: LinkSlotId,
        val edges: List<BoundRelationshipEdge>, val binding: RelationshipOperationCheck.Prepared
    )

    private class Planner(private val view: YouTrackDbBoundRelationshipView) {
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
            if (target != null) view.binding(source, slot, target).also { view.checkIncoming(target, it) }
            when (action) {
                Action.ADD -> {
                    val destination = requireNotNull(target)
                    current.edges.forEach { pair(it) }
                    require(current.edges.none { it.target.identity == destination.identity }) { "Duplicate relationship at $slot to ${destination.identity}" }
                    insert(source, slot, destination)
                }
                Action.SET -> {
                    val unchanged = target != null && current.edges.size == 1 && current.edges.single().target.identity == target.identity
                    if (unchanged) {
                        val edge = current.edges.single()
                        touchContainment(edge.source, edge.target, edge.binding)
                        pair(edge)
                    } else {
                        current.edges.forEach(::erase)
                        if (target != null) insert(source, slot, target)
                    }
                }
                Action.REMOVE -> current.edges.filter { it.target.identity == target!!.identity }.forEach(::erase)
                Action.CLEAR -> current.edges.forEach(::erase)
            }
            val parentChanges = children.values.mapNotNull { (child, before) ->
                val after = parentLinks(child)
                if (before == after) null else ParentChange(child, before, after)
            }
            for (key in affected) {
                val endState = occupied.getValue(key)
                val count = endState.edges.count { it.rid !in removed } +
                    added.values.count { it.source.identity == endState.source.identity && it.binding.expected.use.end.slot == endState.slot }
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
                val edges = view.outgoing(source, slot)
                opposite(binding)?.let { view.checkReciprocal(source, it, edges) }
                Occupancy(source, slot, edges, binding)
            }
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
            val match = reverse.edges.singleOrNull { it.target.identity == edge.source.identity }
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
            removed[edge.rid] = edge
            affected += EndKey(edge.source.identity, edge.binding.expected.use.end.slot)
            if (reverse != null) {
                removed[reverse.rid] = reverse
                affected += EndKey(reverse.source.identity, reverse.binding.expected.use.end.slot)
            }
        }

        private fun insert(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl) {
            val binding = view.binding(source, slot, target)
            view.checkIncoming(target, binding)
            val current = load(source, slot)
            require(current.edges.none { it.target.identity == target.identity && it.rid !in removed } &&
                PairKey(source.identity, target.identity, slot) !in added) { "Duplicate relationship at $slot to ${target.identity}" }
            touchContainment(source, target, binding)
            val child = when (binding.expected.use.end.declaration.endType) {
                ParentEnd -> target
                ChildEnd -> source
                else -> null
            }
            if (child != null) {
                for (childSlot in childSlots(child)) {
                    load(child, childSlot).edges.filter { it.rid !in removed }.forEach(::erase)
                }
            }
            val reverseSlot = opposite(binding)
            if (reverseSlot != null) {
                require(reverseSlot != slot || source.identity != target.identity) {
                    "Self-reciprocal relationship has no unique physical pairing at $slot"
                }
                val reverseBinding = view.binding(target, reverseSlot, source)
                view.checkIncoming(source, reverseBinding)
                require(opposite(reverseBinding) == slot) { "Inconsistent reciprocal binding at $reverseSlot" }
                val reverse = load(target, reverseSlot)
                reverse.edges.forEach { pair(it) }
                require(reverse.edges.none { it.target.identity == source.identity && it.rid !in removed } &&
                    PairKey(target.identity, source.identity, reverseSlot) !in added) {
                    "Duplicate reciprocal relationship at $reverseSlot"
                }
                if (!reverseBinding.expected.use.end.declaration.cardinality.isMultiple) {
                    reverse.edges.filter { it.rid !in removed }.forEach(::erase)
                }
                touchContainment(target, source, reverseBinding)
                added[PairKey(target.identity, source.identity, reverseSlot)] = PlannedRelationship(target, source, reverseBinding)
            }
            added[PairKey(source.identity, target.identity, slot)] = PlannedRelationship(source, target, binding)
            affected += EndKey(source.identity, slot)
            if (reverseSlot != null) affected += EndKey(target.identity, reverseSlot)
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
                val slots = childSlots(child)
                val edges = slots.flatMap { load(child, it).edges }
                require(edges.size <= 1) { "Multiple physical parents for ${child.identity}" }
                val edge = edges.singleOrNull()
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
            val final = childSlots(child).flatMap { slot ->
                val state = load(child, slot)
                state.edges.filter { it.rid !in removed }.map { it.binding } +
                    added.values.filter { it.source.identity == child.identity && it.binding.expected.use.end.slot == slot }
                        .map { it.binding }
            }
            require(final.size <= 1) { "Multiple final parents for ${child.identity}" }
            val binding = final.singleOrNull() ?: return null
            val end = binding.expected.use.end.declaration
            val parent = requireNotNull(view.contexts.localOpposite(end)) { "Missing parent declaration for ${child.identity}" }
            return ParentLinks(parent.declaration.databaseName, end.databaseName)
        }
    }
}
