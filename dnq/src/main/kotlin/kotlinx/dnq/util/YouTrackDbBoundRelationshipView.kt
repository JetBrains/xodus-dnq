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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.requireSchemaClass
import kotlinx.dnq.util.RelationshipOperationCheck.Prepared
import kotlinx.dnq.util.RelationshipOperationCheck.Rejected
import kotlinx.dnq.util.YouTrackDbRelationshipEndpoints.Stamp

internal data class BoundRelationshipEdge(
    val source: VertexEntityImpl, val target: VertexEntityImpl, val binding: Prepared, val rid: RID
)

/** Typed access for one logical group. Owned views share physical point changes within a transaction. */
internal class YouTrackDbBoundRelationshipView private constructor(
    val session: DatabaseSessionEmbedded, capture: CompleteDeclarationCapture,
    selections: List<RelationshipSchemaSelection>, nativeIndexes: Set<IndexFieldAddress>,
    private val mapping: ExpectedRelationshipMapping,
    newLayout: OwnedNewRelationshipLayout?,
    private val ownedSchema: OwnedRelationshipSchema?,
    private val work: RelationshipWork?,
) {
    companion object {
        fun prepare(
            session: DatabaseSessionEmbedded, capture: CompleteDeclarationCapture,
            selections: List<RelationshipSchemaSelection>, nativeIndexes: Set<IndexFieldAddress> = emptySet(),
            mapping: ExpectedRelationshipMapping = ExpectedRelationshipMapping(capture),
            ownedSchema: OwnedRelationshipSchema? = null,
            newLayout: OwnedNewRelationshipLayout? = null,
            work: RelationshipWork? = ownedSchema?.work,
        ) = YouTrackDbBoundRelationshipView(session, capture, selections, nativeIndexes, mapping, newLayout, ownedSchema, work)
    }

    val contexts = capture.schemaContexts
    private val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
    private val selected = selections.associateBy { it.slot }
    val batchEdits: Boolean get() = ownedSchema != null
    fun selects(slot: LinkSlotId): Boolean = slot in selected
    private data class Context(val slot: LinkSlotId, val source: String, val target: String?)
    private val bindings = mutableMapOf<Context, Prepared>()
    private val points by lazy(LazyThreadSafetyMode.NONE) { ownedSchema?.points ?: RelationshipPoints(session) }
    private val endpoints: YouTrackDbRelationshipEndpoints

    init {
        require(selected.size == selections.size) { "Duplicate relationship selection" }
        val labels = hashSetOf<String>()
        val unresolvedOwners = mapping.indexFields.entries.mapNotNullTo(hashSetOf()) { (position, field) ->
            position.owner.takeIf { !field.field.isProperty && field.link == null }
        }
        for ((declaration, slot) in selections) {
            val expected = mapping.select(declaration, slot)
            require(expected.indexFields.keys.all {
                it.owner in expected.use.effectiveSources && it in nativeIndexes
            }) { "Incomplete native index scope for $slot" }
            require(unresolvedOwners.none { it in expected.use.effectiveSources }) { "Unresolved index scope for $slot" }
            labels.add(expected.label)
        }
        require(nativeIndexes.all { mapping.indexFields[it]?.link in selected }) { "Unknown native relationship index scope" }
        endpoints = YouTrackDbRelationshipEndpoints(session, labels, newLayout, ownedSchema)
    }

    fun stamp() = endpoints.stamp()

    fun requireCurrent(session: DatabaseSessionEmbedded, stamp: Stamp) {
        check(session === this.session && stamp == stamp()) { "Stale relationship plan" }
    }

    fun type(vertex: VertexEntityImpl): String {
        endpoints.guard()
        check(vertex.boundedToSession === session && session.activeTransaction.loadRecord(vertex.identity) === vertex) {
            "Foreign or stale vertex ${vertex.identity}"
        }
        return vertex.requireSchemaClass().name
    }

    private fun vertex(rid: RID) = session.activeTransaction.loadVertex(rid) as VertexEntityImpl

    private fun bind(slot: LinkSlotId, source: String, target: String?): Prepared {
        val key = Context(slot, source, target)
        bindings[key]?.let { return it }
        val selection = checkNotNull(selected[slot]) { "No prepared selection for $slot" }
        return when (val result = binder.bind(session, selection, source, target)) {
            is Prepared -> result.also { bindings[key] = it }
            is Rejected -> error("${result.failure} $slot [${result.context}]: ${result.reason}")
        }
    }

    /** Address the incoming side even when the singleton has no peer to bind as a source. */
    fun incomingStorage(slot: LinkSlotId): ExpectedLinkStorage {
        val selection = checkNotNull(selected[slot]) { "No prepared selection for $slot" }
        return mapping.select(selection.declaration, slot).edge.storage.single { it.role == LinkStorageRole.INCOMING }
    }

    fun binding(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl? = null): Prepared =
        bind(slot, type(source), target?.let(::type))

    fun readOutgoing(source: VertexEntityImpl, slot: LinkSlotId): List<BoundRelationshipEdge> {
        val rows = outgoing(source, slot)
        check(rows.isNotEmpty() || !binding(source, slot).outgoing.bounds!!.requiresLink) { "Missing required link $slot" }
        return rows
    }

    /** The caller decides how much of this adjacency is necessary. No edge record or inverse bag is loaded. */
    fun countUpTo(source: VertexEntityImpl, slot: LinkSlotId, limit: Int): Int {
        require(limit >= 0) { "Negative relationship limit" }
        val field = binding(source, slot).outgoing
        if (limit == 0) return 0
        var count = 0
        visitBag(source, field) { _, _ -> ++count < limit }
        return count
    }

    fun outgoing(source: VertexEntityImpl, slot: LinkSlotId): List<BoundRelationshipEdge> {
        val version = stamp()
        val prepared = binding(source, slot)
        val rows = buildList {
            visitBag(source, prepared.outgoing) { edge, peer ->
                val target = vertex(peer)
                add(BoundRelationshipEdge(source, target, binding(source, slot, target), edge))
                true
            }
        }
        check(prepared.outgoing.bounds!!.isMultiple || rows.size <= 1) { "Too many edges for ${prepared.expected.label}" }
        requireCurrent(session, version)
        return rows
    }

    /** A directed collection without a unique endpoint index can have several edges to one peer. */
    inline fun forEachPeer(
        source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl, visit: (BoundRelationshipEdge) -> Unit,
    ) {
        val binding = binding(source, slot, target)
        val end = binding.expected.use.end.declaration
        val useIncoming = end.cardinality.isMultiple && hasSingletonInverse(binding)
        if (end.cardinality.isMultiple && !useIncoming) {
            if (points.forEach(binding.expected.label, source.identity, target.identity) { rid ->
                    visit(BoundRelationshipEdge(source, target, binding, rid))
                }) return
        }
        val row = if (useIncoming) target else source
        val field = if (useIncoming) binding.incoming else binding.outgoing
        val peer = if (useIncoming) source.identity else target.identity
        visitBag(row, field) { edge, candidate ->
            if (candidate == peer) visit(BoundRelationshipEdge(source, target, binding, edge))
            true
        }
    }

    fun peer(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl): BoundRelationshipEdge? {
        var found: BoundRelationshipEdge? = null
        forEachPeer(source, slot, target) {
            check(found == null) { "Duplicate relationship [$slot] on ${source.identity}" }
            found = it
        }
        return found
    }

    private fun hasSingletonInverse(binding: Prepared): Boolean =
        contexts.localOpposite(binding.expected.use.end.declaration)?.declaration?.cardinality?.isMultiple == false

    fun recordPointChange(source: RID, target: RID, binding: Prepared, edge: RID?) {
        val owner = ownedSchema ?: return
        if (!binding.expected.use.end.declaration.cardinality.isMultiple) return
        endpoints.guard()
        // This view might use a singleton inverse BAG while a directed alias needs the stock index.
        owner.points.record(binding.expected.label, source, target, edge)
    }

    internal inline fun visitBag(
        row: VertexEntityImpl, field: ExpectedLinkStorage, visit: (edge: RID, peer: RID) -> Boolean,
    ) {
        val pairs = row.bag(field.name)?.iterator() ?: return
        while (pairs.hasNext()) {
            val pair = pairs.next()
            work?.let { it.bagPairs++ }
            if (!visit(pair.primaryRid(), pair.secondaryRid())) return
        }
    }

    fun visitPeer() {
        work?.let { it.peerVisits++ }
    }
}

internal fun VertexEntityImpl.bag(name: String): LinkBag? {
    val value = getPropertyInternal<Any>(name, false) ?: return null
    val type = getPropertyTypeInternal(name)
    check(value is LinkBag && (type == null || type == PropertyTypeInternal.LINKBAG)) {
        "Unreadable relationship bag [$name] on $identity"
    }
    return value
}
