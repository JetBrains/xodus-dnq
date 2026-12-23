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

/** Inactive query operands. Only the capture determines which bindings must be proved, never the rows. */
internal class YouTrackDbRelationshipQueries(private val view: YouTrackDbBoundRelationshipView) {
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

    fun forward(source: VertexEntityImpl, name: String) = forward(source, view.namedSlot(view.type(source), name))

    fun forward(source: VertexEntityImpl, names: Collection<String>): List<RIDEntityId> {
        if (names.size == 1) return forward(source, names.first())
        return union { add ->
            for (name in names) forward(source, name).forEach(add)
        }
    }

    /** Presence predicates use complete membership, not the bounded adjacency counter. */
    fun hasLink(source: VertexEntityImpl, name: String, target: VertexEntityImpl? = null): Boolean {
        val slot = view.namedSlot(view.type(source), name)
        if (target != null) view.binding(source, slot, target)
        val edges = view.readOutgoing(source, slot)
        return if (target == null) edges.isNotEmpty() else edges.any { it.target.identity == target.identity }
    }

    fun reverse(
        target: VertexEntityImpl, slot: LinkSlotId, sourceClass: String = slot.host, polymorphic: Boolean = true
    ): List<RIDEntityId> = view.verifiedSources(target, slot, sources(sourceClass, polymorphic)).also { it.sort() }

    fun reverse(
        target: VertexEntityImpl, name: String, sourceClass: String? = null, polymorphic: Boolean = true
    ) = reverse(listOf(target), name, sourceClass, polymorphic)

    fun reverse(
        targets: Collection<VertexEntityImpl>, name: String, sourceClass: String? = null, polymorphic: Boolean = true
    ): List<RIDEntityId> {
        if (sourceClass == null) return union { add ->
            if (targets.isEmpty()) {
                // Without a target type no captured contributor can be discarded based on the rows.
                for ((slot, scope) in untypedScope(null, name)) view.requireSourceScope(slot, scope)
            }
            for (target in targets) {
                for ((slot, scope) in untypedScope(view.type(target), name)) {
                    view.verifiedSources(target, slot, scope).forEach(add)
                }
            }
        }
        val scope = sources(sourceClass, polymorphic)
        val slot = view.namedSlot(sourceClass, name)
        for (concrete in scope) {
            check(view.namedSlot(concrete, name) == slot) { "Ambiguous relationship [$sourceClass.$name] on [$concrete]" }
        }
        // One selected relationship and one target is a traversal, not a union of source identities.
        if (targets.size == 1) return view.verifiedSources(targets.first(), slot, scope).also { it.sort() }
        return union { add ->
            if (targets.isEmpty()) view.requireSourceScope(slot, scope)
            for (target in targets) view.verifiedSources(target, slot, scope).forEach(add)
        }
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
            check(opposite in view.capturedTypes) { "Unknown target [$opposite] for $slot" }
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
