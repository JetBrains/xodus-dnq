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
import jetbrains.exodus.entitystore.youtrackdb.RIDEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.entitystore.youtrackdb.requireSchemaClass
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ExtentOpens
import kotlinx.dnq.util.RelationshipOperationCheck.Prepared
import kotlinx.dnq.util.RelationshipOperationCheck.Rejected
import kotlinx.dnq.util.YouTrackDbRelationshipEndpoints.Edge

internal data class BoundRelationshipEdge(
    val source: VertexEntityImpl, val target: VertexEntityImpl, val binding: Prepared, val rid: RID
)

/** Inactive direct operations. Keep this prepared batch for the lifetime of the caller transaction. */
internal class YouTrackDbBoundRelationshipView private constructor(
    val session: DatabaseSessionEmbedded, capture: CompleteDeclarationCapture,
    selections: List<RelationshipSchemaSelection>, nativeIndexes: Set<IndexFieldAddress>, extentOpens: ExtentOpens?,
    mapping: ExpectedRelationshipMapping,
    newLayout: OwnedNewRelationshipLayout?,
) {
    companion object {
        fun prepare(
            session: DatabaseSessionEmbedded, capture: CompleteDeclarationCapture,
            selections: List<RelationshipSchemaSelection>, nativeIndexes: Set<IndexFieldAddress> = emptySet(),
            extentOpens: ExtentOpens? = null,
            mapping: ExpectedRelationshipMapping = ExpectedRelationshipMapping(capture),
        ) = YouTrackDbBoundRelationshipView(session, capture, selections, nativeIndexes, extentOpens, mapping, null)

        fun prepareOwnedNew(
            session: DatabaseSessionEmbedded, capture: CompleteDeclarationCapture, selection: RelationshipSchemaSelection,
            mapping: ExpectedRelationshipMapping, layout: OwnedNewRelationshipLayout,
        ) = YouTrackDbBoundRelationshipView(session, capture, listOf(selection), emptySet(), null, mapping, layout)
    }

    val contexts = DeclarationSchemaContexts(capture)
    val capturedTypes = capture.declarations.types.keys
    private val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
    private val selected = selections.associateBy({ it.slot }, { it.copy(requiredHelpers = it.requiredHelpers.toSet()) })
    private data class Context(val slot: LinkSlotId, val source: String, val target: String?)
    private val bindings = mutableMapOf<Context, Prepared>()
    private val names = mutableMapOf<Pair<String, String>, LinkSlotId>()
    private val excludedHelpers = mutableMapOf<Pair<LinkSlotId, String>, MutableSet<String>>()
    private val endpoints: YouTrackDbRelationshipEndpoints

    init {
        require(selected.size == selections.size) { "Duplicate relationship selection" }
        val labels = hashSetOf<String>()
        val unresolvedOwners = mapping.indexFields.entries.mapNotNullTo(hashSetOf()) { (position, field) ->
            position.owner.takeIf { !field.field.isProperty && field.link == null }
        }
        for ((declaration, slot, helpers) in selections) {
            val expected = mapping.select(declaration, slot)
            require(expected.indexFields.keys.containsAll(helpers) && expected.indexFields.keys.all {
                it.owner in expected.use.effectiveSources && ((it in helpers) xor (it in nativeIndexes))
            }) { "Incomplete or conflicting helper scope for $slot" }
            require(unresolvedOwners.none { it in expected.use.effectiveSources }) { "Unresolved index scope for $slot" }
            for ((address, field) in expected.indexFields) {
                if (address !in nativeIndexes) continue
                // An explicit native-only scope does not prove any index. Never let it mask an
                // installed or occupied helper and leave the latter stale after a write.
                val name = requireNotNull(field.helper).name
                for (context in expected.use.effectiveSources) {
                    if (context != address.owner && address.owner !in contexts.classes.getValue(context).type.ancestors) continue
                    check(session.schema.getClass(context)?.existsProperty(name) == false) {
                        "Cannot exclude existing helper [$context.$name] at $address"
                    }
                    excludedHelpers.getOrPut(slot to context) { hashSetOf() }.add(name)
                }
            }
            labels.add(expected.label)
        }
        require(nativeIndexes.all { mapping.indexFields[it]?.link in selected }) { "Unknown native relationship index scope" }
        endpoints = YouTrackDbRelationshipEndpoints(session, labels, extentOpens, newLayout)
    }

    fun stamp() = endpoints.stamp()

    fun visitScopeEdges(label: String, visit: (Edge) -> Unit) = endpoints.visitScopeEdges(label, visit)

    fun requireCurrent(session: DatabaseSessionEmbedded, stamp: Long) {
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
        val helpers = selection.requiredHelpers
        val applicable = if (helpers.isEmpty()) selection else {
            val lineage = checkNotNull(contexts.classes[source]) { "Unknown source [$source]" }.type.ancestors
            selection.copy(requiredHelpers = helpers.filterTo(linkedSetOf()) { it.owner == source || it.owner in lineage })
        }
        return when (val result = binder.bind(session, applicable, source, target)) {
            is Prepared -> result.also { bindings[key] = it }
            is Rejected -> error("${result.failure} $slot [${result.context}]: ${result.reason}")
        }
    }

    fun binding(source: VertexEntityImpl, slot: LinkSlotId, target: VertexEntityImpl? = null): Prepared {
        val context = type(source)
        if (excludedHelpers.isNotEmpty()) excludedHelpers[slot to context]?.let { names ->
            check(source.rawEntries.none { it.key in names && it.value.exists() }) {
                "Occupied helper in native-only scope for $slot on ${source.identity}"
            }
        }
        return bind(slot, context, target?.let(::type))
    }

    /** Selection alone grants no permission to read. Rebind the selected scope, including helpers. */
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
        val rows = incoming(target, verified.values.first())
        val result = mutableListOf<RIDEntityId>()
        for (edge in rows) {
            val source = vertex(edge.source)
            val concrete = verified[type(source)] ?: continue
            for (row in checkedOutgoing(source, concrete)) binding(source, slot, vertex(row.target))
            result.add(id(source))
        }
        requireCurrent(session, version)
        return result
    }

    private fun id(vertex: VertexEntityImpl): RIDEntityId {
        val cls = vertex.requireSchemaClass()
        return RIDEntityId(cls.requireClassId(), checkNotNull(vertex.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
            vertex.identity, cls.name)
    }

    /** A bounded observation, not a certificate of full membership. */
    fun countUpTo(source: VertexEntityImpl, slot: LinkSlotId, limit: Int): Int {
        require(limit >= 0) { "Negative relationship limit" }
        val binding = binding(source, slot)
        if (limit == 0) return 0
        val pairs = source.bag(binding.outgoing.name)?.iterator() ?: return 0
        var count = 0
        while (count < limit && pairs.hasNext()) {
            val pair = pairs.next()
            val row = endpoints.read(session.activeTransaction.loadRecord(pair.primaryRid()), binding.expected.label)
            check(row.source == source.identity && row.target == pair.secondaryRid()) { "Wrong pair for $slot" }
            binding(source, slot, vertex(row.target))
            count++
        }
        return count
    }

    /** A missing required link may be filled by the edit. The planner checks final lower bounds. */
    fun outgoing(source: VertexEntityImpl, slot: LinkSlotId): List<BoundRelationshipEdge> {
        val version = stamp()
        val binding = binding(source, slot)
        val result = checkedOutgoing(source, binding).map { edge ->
            val target = vertex(edge.target)
            val concrete = binding(source, slot, target)
            incoming(target, concrete)
            BoundRelationshipEdge(source, target, concrete, edge.rid)
        }
        requireCurrent(session, version)
        return result
    }

    fun checkIncoming(target: VertexEntityImpl, binding: Prepared) {
        val version = stamp()
        incoming(target, binding)
        requireCurrent(session, version)
    }

    /** Physical incoming edges from one concrete source class, including each member's outgoing bag. */
    fun readIncomingFromExactSource(target: VertexEntityImpl, slot: LinkSlotId, sourceClass: String): List<Edge> {
        val version = stamp()
        val binding = bind(slot, sourceClass, type(target))
        val rows = incoming(target, binding)
        for (edge in rows) {
            val source = vertex(edge.source)
            check(type(source) == sourceClass &&
                checkedOutgoing(source, binding).singleOrNull { it.target == target.identity } == edge) {
                "Unproved incoming member at $slot for ${target.identity}: ${edge.rid}"
            }
        }
        requireCurrent(session, version)
        return rows
    }

    /** The inverse direction can contain an orphan even when the edited end is empty. */
    fun checkReciprocal(owner: VertexEntityImpl, slot: LinkSlotId, edges: List<BoundRelationshipEdge>) {
        val reverse = incoming(owner, bind(slot, slot.host, type(owner)))
        val expected = edges.mapTo(hashSetOf()) { it.target.identity }
        require(expected.size == edges.size && reverse.all { expected.remove(it.source) } && expected.isEmpty()) {
            "Missing or ambiguous reciprocal relationship at $slot for ${owner.identity}"
        }
    }

    private fun incoming(target: VertexEntityImpl, binding: Prepared): List<Edge> {
        val rows = endpoints.edges(binding.expected.label, target.identity, false)
        verifyBag(target, binding.incoming, rows)
        for (edge in rows) binding(vertex(edge.source), binding.expected.use.end.slot, target)
        return rows
    }

    private fun checkedOutgoing(source: VertexEntityImpl, binding: Prepared): List<Edge> {
        val rows = endpoints.edges(binding.expected.label, source.identity, true)
        check(rows.size <= 1 || binding.outgoing.bounds!!.isMultiple) { "Too many edges for ${binding.expected.label}" }
        verifyBag(source, binding.outgoing, rows)
        for (field in binding.requiredHelpers.values.distinct()) {
            val counts = rows.groupingBy { it.target }.eachCount().toMutableMap()
            source.bag(field.name)?.iterator()?.forEach { pair ->
                val id = pair.primaryRid()
                val count = counts[id]
                check(count != null && id == pair.secondaryRid()) { "Wrong helper pair [$id] for ${field.name}" }
                if (count == 1) counts.remove(id) else counts[id] = count - 1
            }
            check(counts.isEmpty()) { "Missing helper members for ${field.name}" }
        }
        return rows
    }

    private fun verifyBag(owner: VertexEntityImpl, field: ExpectedLinkStorage, rows: List<Edge>) {
        val wanted = rows.associateByTo(hashMapOf()) { it.rid }
        owner.bag(field.name)?.iterator()?.forEach { pair ->
            val edge = wanted.remove(pair.primaryRid())
            check(edge != null && pair.secondaryRid() == if (field.role == LinkStorageRole.OUTGOING) edge.target else edge.source) {
                "Wrong stored pair in [${field.name}] on ${owner.identity}: $pair"
            }
        }
        check(wanted.isEmpty()) { "Missing stored members in [${field.name}] on ${owner.identity}" }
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
