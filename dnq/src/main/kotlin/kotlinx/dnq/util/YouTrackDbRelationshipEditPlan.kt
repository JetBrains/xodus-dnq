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

/** The logical changes for one edit in the transaction in which it was inspected. */
internal class YouTrackDbRelationshipEditPlan private constructor(
    private val view: YouTrackDbBoundRelationshipView,
    private val version: YouTrackDbRelationshipEndpoints.Stamp,
    private val inspected: Map<VertexEntityImpl, Long>,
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
        check(inspected.all { (row, counter) -> row.dirtyCounter == counter }) { "Stale relationship operands" }
        claimed = true
    }

    fun recordRemoval(edge: BoundRelationshipEdge) {
        view.recordPointChange(edge.source.identity, edge.target.identity, edge.binding, edge = null)
    }

    fun recordAddition(edge: PlannedRelationship, rid: RID) {
        view.recordPointChange(edge.source.identity, edge.target.identity, edge.binding, rid)
    }

    companion object {
        fun add(
            view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId,
            target: VertexEntityImpl, allowExisting: Boolean = false,
        ) = Planner(view).plan(source, slot, target, Action.ADD, allowExisting)

        fun set(
            view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId,
            target: VertexEntityImpl?,
        ) = Planner(view).plan(source, slot, target, Action.SET)

        fun remove(
            view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId,
            target: VertexEntityImpl,
        ) = Planner(view).plan(source, slot, target, Action.REMOVE)

        fun clear(view: YouTrackDbBoundRelationshipView, source: VertexEntityImpl, slot: LinkSlotId) =
            Planner(view).plan(source, slot, null, Action.CLEAR)
    }

    private enum class Action { ADD, SET, REMOVE, CLEAR }
    private data class EndKey(val owner: RID, val slot: LinkSlotId)
    private data class PairKey(val source: RID, val target: RID, val slot: LinkSlotId)
    private class Occupancy(
        val source: VertexEntityImpl, val slot: LinkSlotId, val binding: RelationshipOperationCheck.Prepared,
        val inverse: LinkSlotId?,
    ) {
        var removals = 0
        var additions = 0
    }

    private class Planner(private val view: YouTrackDbBoundRelationshipView) {
        private val version = view.stamp()
        private val occupied = linkedMapOf<EndKey, Occupancy>()
        private val inspected = mutableMapOf<VertexEntityImpl, Long>()
        private val affected = linkedSetOf<EndKey>()
        private val removed = linkedMapOf<RID, BoundRelationshipEdge>()
        private val added = linkedMapOf<PairKey, PlannedRelationship>()
        private val children = linkedMapOf<RID, Pair<VertexEntityImpl, ParentLinks?>>()
        private val checkingChildren = hashSetOf<RID>()

        fun plan(
            source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl?, action: Action,
            allowExisting: Boolean = false,
        ): YouTrackDbRelationshipEditPlan {
            val current = load(source, slot)
            affected += EndKey(source.identity, slot)
            val end = current.binding.expected.use.end.declaration
            require(if (action == Action.ADD) end.cardinality.isMultiple else if (action == Action.SET) !end.cardinality.isMultiple else true) {
                "$action is incompatible with cardinality of $slot"
            }
            if (target != null) {
                inspect(target)
                view.binding(source, slot, target)
                // A paired collection lookup can filter the destination's incoming bag by peer.
                // Validate its singleton before that lookup can hide a different or surplus peer.
                current.inverse?.let { load(target, it) }
            }
            when (action) {
                Action.ADD -> {
                    val destination = requireNotNull(target)
                    val existing = peer(current, destination)
                    if (existing == null) insert(source, slot, destination)
                    else {
                        require(allowExisting) { "Duplicate relationship at $slot to ${destination.identity}" }
                        pair(existing)
                        touchContainment(existing.source, existing.target, existing.binding)
                    }
                }
                Action.SET -> {
                    val previous = view.outgoing(source, slot).singleOrNull()
                    if (previous != null && previous.target === target) {
                        val edge = visit(previous)
                        touchContainment(edge.source, edge.target, edge.binding)
                        pair(edge)
                    } else {
                        if (previous != null) erase(visit(previous))
                        if (target != null) insert(source, slot, target)
                    }
                }
                Action.REMOVE -> {
                    val destination = checkNotNull(target)
                    val inverse = current.inverse
                    if (inverse == null && end.cardinality.isMultiple) {
                        view.forEachPeer(source, slot, destination) { erase(visit(it)) }
                    } else {
                        val existing = peer(current, destination)
                        if (existing != null) erase(existing)
                        else if (inverse != null) require(peer(load(destination, inverse), source) == null) {
                            "Missing reciprocal relationship at $slot for ${source.identity}"
                        }
                    }
                }
                Action.CLEAR -> eraseEdges(current)
            }
            val parentChanges = children.values.mapNotNull { (child, before) ->
                val after = parentLinks(child)
                if (before == after) null else ParentChange(child, before, after)
            }
            for (key in affected) {
                val endState = occupied.getValue(key)
                val end = endState.binding.expected.use.end.declaration
                val bounds = end.cardinality
                // An ownership swap may span scripts. Never relax the maximum, even transiently.
                val required = bounds.requiresLink &&
                    !(view.batchEdits && (end.endType == ChildEnd || end.endType == ParentEnd))
                if (bounds.isMultiple) {
                    require(!required || endState.additions != 0 ||
                        view.countUpTo(endState.source, endState.slot, endState.removals + 1) > endState.removals) {
                        "Final cardinality $bounds at ${endState.slot} on ${endState.source.identity}: 0"
                    }
                } else {
                    val count = view.countUpTo(endState.source, endState.slot, endState.removals + 2) -
                        endState.removals + endState.additions
                    require(count in (if (required) 1 else 0)..1) {
                        "Final cardinality $bounds at ${endState.slot} on ${endState.source.identity}: $count"
                    }
                }
            }
            view.requireCurrent(view.session, version)
            return YouTrackDbRelationshipEditPlan(view, version, inspected, removed.values, added.values, parentChanges)
        }

        private fun load(source: VertexEntityImpl, slot: LinkSlotId): Occupancy {
            val key = EndKey(source.identity, slot)
            return occupied.getOrPut(key) {
                inspect(source)
                val binding = view.binding(source, slot)
                val inverse = opposite(binding)
                if (inverse != null && !binding.expected.use.end.declaration.cardinality.isMultiple) {
                    requirePairedSingleton(source, slot, binding.outgoing, inverse)
                }
                Occupancy(source, slot, binding, inverse)
            }
        }

        private fun requirePairedSingleton(
            row: VertexEntityImpl, slot: LinkSlotId, outgoing: ExpectedLinkStorage, inverse: LinkSlotId,
        ) {
            fun inconsistent() = "Inconsistent reciprocal membership on ${row.identity} at $slot"

            var peer: RID? = null
            view.visitBag(row, outgoing) { _, target ->
                require(peer == null) { inconsistent() }
                peer = target
                true
            }
            // Compare the actual peer and stop on the first mismatch or surplus. Both absent
            // is valid before an initial assignment; final cardinality is checked separately.
            var matched = false
            view.visitBag(row, view.incomingStorage(inverse)) { _, source ->
                require(!matched && source == peer) { inconsistent() }
                matched = true
                true
            }
            require(matched == (peer != null)) { inconsistent() }
        }

        private fun inspect(row: VertexEntityImpl) {
            inspected.putIfAbsent(row, row.dirtyCounter)
        }

        private fun visit(edge: BoundRelationshipEdge): BoundRelationshipEdge {
            view.visitPeer()
            inspect(edge.source)
            inspect(edge.target)
            return edge
        }

        private fun peer(state: Occupancy, target: VertexEntityImpl): BoundRelationshipEdge? =
            view.peer(state.source, state.slot, target)?.let(::visit)

        private fun hasLivePeer(state: Occupancy, target: VertexEntityImpl): Boolean =
            peer(state, target)?.let { it.rid !in removed } == true

        private fun eraseEdges(state: Occupancy) {
            for (edge in view.outgoing(state.source, state.slot)) if (visit(edge).rid !in removed) erase(edge)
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
            val match = peer(reverse, edge.source)
            require(match != null && match.rid != edge.rid && reverse.inverse == edge.binding.expected.use.end.slot) {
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
            if (removed.put(edge.rid, edge) == null) occupied.getValue(key).removals++
            affected += key
        }

        private fun recordAddition(source: VertexEntityImpl, target: VertexEntityImpl, binding: RelationshipOperationCheck.Prepared) {
            val slot = binding.expected.use.end.slot
            val key = EndKey(source.identity, slot)
            val previous = added.put(PairKey(source.identity, target.identity, slot), PlannedRelationship(source, target, binding))
            if (previous == null) occupied.getValue(key).additions++
            affected += key
        }

        private fun insert(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl) {
            val binding = view.binding(source, slot, target)
            // ADD proved this peer absent; SET has removed the previous singleton, if any.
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
                require(opposite(reverseBinding) == slot) { "Inconsistent reciprocal binding at $reverseSlot" }
                val reverse = load(target, reverseSlot)
                require(!hasLivePeer(reverse, source) &&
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
                if (end.endType == ChildEnd) LinkSlotId(host, end.property.kotlinName).takeIf(view::selects) else null
            } }
        }

        private fun touchChild(child: VertexEntityImpl) {
            if (child.identity in children || !checkingChildren.add(child.identity)) return
            try {
                val parentName = child.getProperty<String>(PARENT_TO_CHILD_FIELD)
                val childName = child.getProperty<String>(CHILD_TO_PARENT_FIELD)
                require((parentName == null) == (childName == null)) { "Incomplete containment hints on ${child.identity}" }
                var edge: BoundRelationshipEdge? = null
                for (slot in childSlots(child)) for (candidate in currentChildren(child, slot)) {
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
                val roles = if (parentName == null) null else ParentLinks(parentName, requireNotNull(childName))
                verifyParent(child, roles)
                children[child.identity] = child to roles
            } finally {
                checkingChildren.remove(child.identity)
            }
        }

        private fun currentChildren(child: VertexEntityImpl, slot: LinkSlotId): List<BoundRelationshipEdge> {
            load(child, slot)
            return view.outgoing(child, slot)
        }

        private fun parentLinks(child: VertexEntityImpl): ParentLinks? {
            var final: RelationshipOperationCheck.Prepared? = null
            fun retain(binding: RelationshipOperationCheck.Prepared) {
                require(final == null) { "Multiple final parents for ${child.identity}" }
                final = binding
            }
            for (slot in childSlots(child)) {
                for (edge in currentChildren(child, slot)) if (visit(edge).rid !in removed) retain(edge.binding)
                for ((key, edge) in added) if (key.source == child.identity && key.slot == slot) retain(edge.binding)
            }
            val binding = final ?: return null
            val end = binding.expected.use.end.declaration
            val parent = requireNotNull(view.contexts.localOpposite(end)) { "Missing parent declaration for ${child.identity}" }
            return ParentLinks(parent.declaration.databaseName, end.databaseName)
        }
    }
}
