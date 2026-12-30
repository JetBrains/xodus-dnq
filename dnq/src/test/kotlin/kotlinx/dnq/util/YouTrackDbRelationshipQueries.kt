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

import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.RIDEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.entitystore.youtrackdb.requireSchemaClass
import kotlinx.dnq.util.RelationshipOperationCheck.Prepared
import kotlinx.dnq.util.RelationshipOperationCheck.Rejected

internal fun YouTrackDbBoundRelationshipView.targets(source: VertexEntityImpl, slot: LinkSlotId): List<RIDEntityId> =
    readOutgoing(source, slot).map { entityId(it.target) }.sorted()

/** The direct writer fixtures query only their exact prepared slot and concrete source class. */
internal fun YouTrackDbBoundRelationshipView.sources(
    target: VertexEntityImpl, slot: LinkSlotId, sourceClass: String, capture: CompleteDeclarationCapture,
): List<RIDEntityId> {
    val end = capture.declarations.types.getValue(slot.host).endpoints.single { it.property.kotlinName == slot.key }
    val selection = RelationshipSchemaSelection(end.property, slot)
    return YouTrackDbRelationshipQueries(this, capture, listOf(selection)).reverse(target, slot, sourceClass, polymorphic = false)
}

private fun entityId(vertex: VertexEntityImpl): RIDEntityId {
    val cls = vertex.requireSchemaClass()
    return RIDEntityId(cls.requireClassId(), checkNotNull(vertex.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
        vertex.identity, cls.name)
}

/** Test adapter for exercising captured relationship bindings independently of the migration writer. */
internal class YouTrackDbRelationshipQueries(
    private val view: YouTrackDbBoundRelationshipView,
    private val capture: CompleteDeclarationCapture,
    selections: List<RelationshipSchemaSelection>,
    mapping: ExpectedRelationshipMapping = ExpectedRelationshipMapping(capture),
) {
    private val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
    private val selected = selections.associateBy { it.slot }
    private val classes = view.contexts.classes
    private val families by lazy(LazyThreadSafetyMode.NONE) {
        buildMap<String, MutableSet<String>> {
            for ((source, context) in classes) {
                getOrPut(source) { linkedSetOf() }.add(source)
                for (base in context.type.ancestors) getOrPut(base) { linkedSetOf() }.add(source)
            }
        }
    }
    private val byName by lazy(LazyThreadSafetyMode.NONE) {
        view.contexts.visits.groupBy { it.declaration.databaseName }
    }

    fun forward(source: VertexEntityImpl, slot: LinkSlotId) = view.targets(source, slot)

    fun forward(source: VertexEntityImpl, name: String) = forward(source, namedSlot(view.type(source), name))

    fun forward(source: VertexEntityImpl, names: Collection<String>): List<RIDEntityId> {
        if (names.size == 1) return forward(source, names.first())
        return union { add ->
            for (name in names) forward(source, name).forEach(add)
        }
    }

    /** Presence predicates use complete membership, not the bounded adjacency counter. */
    fun hasLink(source: VertexEntityImpl, name: String, target: VertexEntityImpl? = null): Boolean {
        val slot = namedSlot(view.type(source), name)
        if (target != null) view.binding(source, slot, target)
        val edges = view.readOutgoing(source, slot)
        return if (target == null) edges.isNotEmpty() else edges.any { it.target.identity == target.identity }
    }

    fun reverse(
        target: VertexEntityImpl, slot: LinkSlotId, sourceClass: String = slot.host, polymorphic: Boolean = true
    ): List<RIDEntityId> = verifiedSources(target, slot, sources(sourceClass, polymorphic)).also { it.sort() }

    fun reverse(
        target: VertexEntityImpl, name: String, sourceClass: String? = null, polymorphic: Boolean = true
    ) = reverse(listOf(target), name, sourceClass, polymorphic)

    fun reverse(
        targets: Collection<VertexEntityImpl>, name: String, sourceClass: String? = null, polymorphic: Boolean = true
    ): List<RIDEntityId> {
        if (sourceClass == null) return union { add ->
            if (targets.isEmpty()) {
                // Without a target type no captured contributor can be discarded based on the rows.
                for ((slot, scope) in untypedScope(null, name)) requireSourceScope(slot, scope)
            }
            for (target in targets) {
                for ((slot, scope) in untypedScope(view.type(target), name)) {
                    verifiedSources(target, slot, scope).forEach(add)
                }
            }
        }
        val scope = sources(sourceClass, polymorphic)
        val slot = namedSlot(sourceClass, name)
        for (concrete in scope) {
            check(namedSlot(concrete, name) == slot) { "Ambiguous relationship [$sourceClass.$name] on [$concrete]" }
        }
        // One selected relationship and one target is a traversal, not a union of source identities.
        if (targets.size == 1) return verifiedSources(targets.first(), slot, scope).also { it.sort() }
        return union { add ->
            if (targets.isEmpty()) requireSourceScope(slot, scope)
            for (target in targets) verifiedSources(target, slot, scope).forEach(add)
        }
    }

    private fun namedSlot(source: String, name: String): LinkSlotId =
        when (val result = binder.bindByName(session = view.session, name = name, source = source, capture = capture)) {
            is Prepared -> result.expected.use.end.slot
            is Rejected -> error("${result.failure} [${result.context}]: ${result.reason}")
        }

    private fun bind(slot: LinkSlotId, source: String, target: String?): Prepared {
        val selection = checkNotNull(selected[slot]) { "No prepared selection for $slot" }
        return when (val result = binder.bind(view.session, selection, source, target)) {
            is Prepared -> result
            is Rejected -> error("${result.failure} $slot [${result.context}]: ${result.reason}")
        }
    }

    private fun requireSourceScope(slot: LinkSlotId, classes: Set<String>) {
        for (source in classes) bind(slot, source, null)
    }

    private fun verifiedSources(
        target: VertexEntityImpl, slot: LinkSlotId, classes: Set<String>,
    ): MutableList<RIDEntityId> {
        val version = view.stamp()
        val targetType = view.type(target)
        val sources = classes.iterator()
        val field = bind(slot, sources.next(), targetType).incoming
        for (source in sources) bind(slot, source, targetType)
        val result = mutableListOf<RIDEntityId>()
        view.visitBag(target, field) { _, peer ->
            val source = view.session.activeTransaction.loadVertex(peer) as VertexEntityImpl
            if (view.type(source) in classes) result.add(entityId(source))
            true
        }
        view.requireCurrent(view.session, version)
        return result
    }

    private fun sources(source: String, polymorphic: Boolean): Set<String> {
        check(source in classes) { "Unknown relationship source [$source]" }
        return if (polymorphic) families.getValue(source) else setOf(source)
    }

    /**
     * An untyped reverse traversal is a union, not one name resolution. A source may legitimately
     * contribute under both the inherited and overriding label. Retain each slot's own coverage.
     */
    private fun untypedScope(target: String?, name: String): Map<LinkSlotId, Set<String>> {
        val type = target?.let { checkNotNull(classes[it]) { "Unknown relationship target [$it]" }.type }
        val result = linkedMapOf<LinkSlotId, Set<String>>()
        for ((slot, declaration) in byName[name].orEmpty()) {
            val opposite = declaration.oppositeType
            check(opposite in capture.declarations.types) { "Unknown target [$opposite] for $slot" }
            if (type != null && opposite != target && opposite !in type.ancestors) continue
            check(opposite in classes) { "No vertex context for [$opposite] at $slot" }
            result[slot] = sources(slot.host, true)
        }
        check(result.isNotEmpty()) { "No captured reverse relationship [$name] to [$target]" }
        return result
    }

    /** Do not let a logical-ID collision silently discard a different physical record. */
    private inline fun union(read: ((RIDEntityId) -> Unit) -> Unit): List<RIDEntityId> {
        val version = view.stamp()
        val result = sortedMapOf<RIDEntityId, RIDEntityId>()
        read { id ->
            val previous = result.putIfAbsent(id, id)
            check(previous == null || previous.asOId() == id.asOId()) { "Multiple records for entity [$id]" }
        }
        view.requireCurrent(view.session, version)
        return result.values.toList()
    }
}
