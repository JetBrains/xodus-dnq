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
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.RIDEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.entitystore.youtrackdb.requireSchemaClass
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.RelationshipOperationCheck.Prepared
import kotlinx.dnq.util.RelationshipOperationCheck.Rejected
import kotlinx.dnq.util.YouTrackDbRelationshipEndpoints.Stamp

internal data class BoundRelationshipEdge(
    val source: VertexEntityImpl, val target: VertexEntityImpl, val binding: Prepared, val rid: RID
)

/** Inactive direct operations. Keep this prepared batch for the lifetime of the caller transaction. */
internal class YouTrackDbBoundRelationshipView private constructor(
    val session: DatabaseSessionEmbedded, capture: CompleteDeclarationCapture,
    selections: List<RelationshipSchemaSelection>, nativeIndexes: Set<IndexFieldAddress>,
    mapping: ExpectedRelationshipMapping,
    newLayout: OwnedNewRelationshipLayout?,
    ownedSchema: OwnedRelationshipSchema?,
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

    val contexts = DeclarationSchemaContexts(capture)
    val capturedTypes = capture.declarations.types.keys
    private val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
    private val selected = selections.associateBy { it.slot }
    private data class Context(val slot: LinkSlotId, val source: String, val target: String?)
    private val bindings = mutableMapOf<Context, Prepared>()
    private val names = mutableMapOf<Pair<String, String>, LinkSlotId>()
    private val pointIndexes = mutableMapOf<String, Index?>()
    internal data class Point(val label: String, val source: RID, val target: RID)
    // Stock index reads can lag the owned writer. A null value masks a deleted key.
    private val pendingPoints = if (ownedSchema == null) null else mutableMapOf<Point, RID?>()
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

    fun binding(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl? = null): Prepared =
        bind(slot, type(source), target?.let(::type))

    /** Selection alone grants no permission to read. Rebind the selected scope. */
    fun namedSlot(source: String, name: String): LinkSlotId {
        endpoints.guard()
        return names.getOrPut(source to name) {
            when (val result = binder.bindByName(session, name, source)) {
                is Prepared -> result.expected.use.end.slot
                is Rejected -> error("${result.failure} [${result.context}]: ${result.reason}")
            }
        }
    }

    fun targets(source: VertexEntityImpl, slot: LinkSlotId): List<RIDEntityId> =
        readOutgoing(source, slot).map { id(it.target) }.sorted()

    fun readOutgoing(source: VertexEntityImpl, slot: LinkSlotId): List<BoundRelationshipEdge> {
        val rows = outgoing(source, slot)
        check(rows.isNotEmpty() || !binding(source, slot).outgoing.bounds!!.requiresLink) { "Missing required link $slot" }
        return rows
    }

    /** Exact concrete source, not a polymorphic query. Preserve one result per edge. */
    fun sources(target: VertexEntityImpl, slot: LinkSlotId, sourceClass: String): List<RIDEntityId> =
        verifiedSources(target, slot, setOf(sourceClass)).also { it.sort() }

    /** No target operand exists. Verify the selected declarations and installed scope, not membership. */
    fun requireSourceScope(slot: LinkSlotId, classes: Set<String>) {
        endpoints.guard()
        for (source in classes) bind(slot, source, null)
    }

    /** Verify each source context, including empty classes, but inspect the shared incoming bag once. */
    fun verifiedSources(
        target: VertexEntityImpl, slot: LinkSlotId, classes: Set<String>
    ): MutableList<RIDEntityId> {
        val version = stamp()
        val targetType = type(target)
        val verified = classes.associateWith { bind(slot, it, targetType) }
        val result = mutableListOf<RIDEntityId>()
        val field = verified.values.first().incoming
        visitBag(target, field) { _, peer ->
            val source = vertex(peer)
            if (type(source) in verified) result.add(id(source))
            true
        }
        requireCurrent(session, version)
        return result
    }

    private fun id(vertex: VertexEntityImpl): RIDEntityId {
        val cls = vertex.requireSchemaClass()
        return RIDEntityId(cls.requireClassId(), checkNotNull(vertex.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
            vertex.identity, cls.name)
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
            val label = binding.expected.label
            val index = pointIndex(label)
            if (index != null) {
                val pending = pendingPoints
                if (pending != null) {
                    val point = Point(label, source.identity, target.identity)
                    if (point in pending) {
                        pending[point]?.let { visit(BoundRelationshipEdge(source, target, binding, it)) }
                        return
                    }
                }
                index.getRids(session, CompositeKey(target.identity, source.identity)).use { rows ->
                    for (rid in rows.iterator()) visit(BoundRelationshipEdge(source, target, binding, rid))
                }
                return
            }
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

    private fun pointIndex(label: String): Index? =
        if (pointIndexes.containsKey(label)) pointIndexes[label] else stockIndex(label).also { pointIndexes[label] = it }

    fun recordPointChange(source: RID, target: RID, binding: Prepared, edge: RID?) {
        val pending = pendingPoints ?: return
        if (!binding.expected.use.end.declaration.cardinality.isMultiple || hasSingletonInverse(binding)) return
        val label = binding.expected.label
        if (pointIndex(label) != null) pending[Point(label, source, target)] = edge
    }

    private fun stockIndex(label: String): Index? {
        val fields = listOf("in", "out")
        val name = legacyIndexName(label, fields, unique = true)
        val index = session.sharedContext.indexManager.getIndex(session, name) ?: return null
        val definition = index.definition
        check(index.name == name && index.type == "UNIQUE" && definition?.className == label &&
            definition.properties == fields && definition.fieldsToIndex == fields &&
            definition.types.size == fields.size && definition.types.all { it == PropertyTypeInternal.LINK }) {
            "Unexpected relationship point index [$name]"
        }
        return index
    }

    private inline fun visitBag(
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
    val field = rawEntries.firstOrNull { it.key == name && it.value.exists() }?.value ?: return null
    val value = field.value ?: return null
    check(value is LinkBag && (field.type == null || field.type == PropertyTypeInternal.LINKBAG)) {
        "Unreadable relationship bag [$name] on $identity"
    }
    return value
}
