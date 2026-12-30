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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName

/** Only affected ends and new records owe a check. No scan of the application extent. */
internal class BatchRelationshipChecks(layouts: List<RelationshipLayout>) {
    private val required = mutableMapOf<String, ExpectedRelationshipBinding>()
    private val parents = mutableMapOf<String, MutableList<RelationshipGroup>>()
    private val changed = mutableMapOf<String, MutableSet<VertexEntityImpl>>()
    private val children = mutableSetOf<VertexEntityImpl>()

    init {
        for (layout in layouts) {
            val group = layout.finalGroup
            if (group.ownership != null) {
                for (type in group.primary.use.effectiveSources) {
                    parents.getOrPut(type) { arrayListOf() }.add(layout.group)
                }
            }
            for (end in group.directions) if (end.use.end.declaration.cardinality.requiresLink) {
                required[end.label] = end
            }
        }
    }

    fun parentGroup(child: VertexEntityImpl, roles: ParentLinks): RelationshipGroup? =
        parents[child.schemaClassName]?.singleOrNull { it.ownership == roles }

    fun affected(label: String, source: VertexEntityImpl) {
        if (label in required) changed.getOrPut(label) { hashSetOf() }.add(source)
    }

    fun ownershipChanged(child: VertexEntityImpl) {
        if (child.schemaClassName in parents) children.add(child)
    }

    /** The native vertex delete removes all incident edges. Only incoming edges can leave
     * another row's outgoing end short; an owned child also loses its stored role pair. */
    fun beforeDelete(session: DatabaseSessionEmbedded, row: VertexEntityImpl) {
        val tx = session.activeTransaction
        for (edge in row.getEdges(Direction.IN)) {
            val native = edge as EdgeEntityImpl
            val source = checkNotNull(native.fromLink).identity
            if (source == row.identity) continue
            val peer = tx.loadVertex(source) as VertexEntityImpl
            val label = checkNotNull(native.schemaClassName)
            affected(label, peer)
            val role = peer.getProperty<String>(CHILD_TO_PARENT_FIELD) ?: continue
            val owner = session.schema.getClass(label).getProperty("out").linkedClass.name
            if (declaredEdgeClassName(owner, role) != label) continue
            peer.removeProperty<String>(CHILD_TO_PARENT_FIELD)
            peer.removeProperty<String>(PARENT_TO_CHILD_FIELD)
            ownershipChanged(peer)
        }
    }

    fun finish(session: DatabaseSessionEmbedded, created: Set<VertexEntityImpl>) {
        val tx = session.activeTransaction
        fun survives(row: VertexEntityImpl) = tx.loadVertexOrNull(row.identity) === row
        for ((label, sources) in changed) {
            val end = required.getValue(label)
            for (source in sources) if (source !in created && survives(source)) checkRequired(source, end)
        }
        for (child in children) if (child !in created && survives(child)) checkOwner(child)
        if (created.isEmpty() || required.isEmpty() && parents.isEmpty()) return
        val bySource = mutableMapOf<String, MutableList<ExpectedRelationshipBinding>>()
        for (end in required.values) for (type in end.use.effectiveSources) {
            bySource.getOrPut(type) { arrayListOf() }.add(end)
        }
        for (row in created) if (survives(row)) {
            for (end in bySource[row.schemaClassName].orEmpty()) checkRequired(row, end)
            checkOwner(row)
        }
    }

    private fun checkRequired(row: VertexEntityImpl, end: ExpectedRelationshipBinding) {
        check(row.bag("out_${end.label}")?.iterator()?.hasNext() == true) {
            "Missing required link ${end.use.end.slot} on ${row.identity}"
        }
    }

    private fun checkOwner(child: VertexEntityImpl) {
        val roles = parents[child.schemaClassName] ?: return
        var owner: ParentLinks? = null
        for (group in roles) {
            val edges = child.bag("out_${group.primary.label}")?.iterator() ?: continue
            if (!edges.hasNext()) continue
            edges.next()
            check(owner == null && !edges.hasNext()) { "Multiple parents for ${child.identity}" }
            owner = group.ownership
        }
        checkNotNull(owner) { "Missing parent for ${child.schemaClassName} ${child.identity}" }
        verifyParent(child, owner)
    }
}
