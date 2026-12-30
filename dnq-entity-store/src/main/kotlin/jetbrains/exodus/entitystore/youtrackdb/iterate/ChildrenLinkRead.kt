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
package jetbrains.exodus.entitystore.youtrackdb.iterate

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertex
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction as CoreDirection
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexInternal
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.filter.YTDBLabelMatcher
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.declaredLinks
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import org.apache.tinkerpop.gremlin.process.traversal.Order
import org.apache.tinkerpop.gremlin.process.traversal.P
import org.apache.tinkerpop.gremlin.structure.Direction

internal object ChildrenLinkRead {
    // Limit materialization and sorting by the number of stored entries, not matching rows.
    const val MAX_ENTRIES = 32

    /** Null declines the read. An empty iterator is an answer. */
    fun read(tx: YTDBStoreTransactionImpl, query: GremlinQuery): YTDBEntityIterator? {
        // Only the live children factory marks a result. Reuse its traversal operands.
        val children = (query as GremlinQuery.SortBy).inner as GremlinQuery.Labeled
        val link = children.inner as GremlinQuery.FollowLink
        val parent = link.inner as GremlinQuery.ByIds
        val vertex = tx.loadVertexOrNull(parent.ids.single()) ?: return null
        val session = tx.activeYtdbSession()
        val config = session.configuration ?: return null
        val polymorphic = config.getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT)
        val schema = session.metadata.immutableSchemaSnapshot ?: return null
        return readRows(tx, vertex, checkNotNull(parent.entityType), link.linkName, children.label, polymorphic, schema)
    }

    private fun readRows(
        tx: YTDBStoreTransactionImpl,
        vertex: YTDBVertex,
        parentType: String,
        inverseLink: String,
        childType: String,
        polymorphic: Boolean,
        schema: ImmutableSchema,
    ): YTDBEntityIterator? {
        if (!YTDBLabelMatcher.matchesAny(vertex, listOf(P.eq(parentType)), polymorphic)) {
            return YTDBEntityIterator.EMPTY
        }
        val target = schema.getClass(childType) ?: return null
        if (target.subclasses.isNotEmpty()) return null

        val edgeLabel = tx.getStore().declaredLinks.label(childType, inverseLink)
        val raw = (vertex as YTDBVertexInternal).rawEntity as EntityImpl
        val entries = countEntries(schema, raw, edgeLabel) ?: return null
        val rows = ArrayList<Pair<Any, YTDBVertex>>(entries)
        val children = vertex.vertices(Direction.IN, edgeLabel)
        while (children.hasNext()) {
            val child = children.next() as YTDBVertex
            if (child.label() != childType) continue
            val key = child.property<Any>(YTDBVertexEntity.LOCAL_ENTITY_ID_PROPERTY_NAME)
            // Let the traversal handle a matching vertex without a DNQ ID.
            if (!key.isPresent) return null
            rows.add(key.value() to child)
        }
        // Use the traversal comparator, including its numeric comparison rules.
        rows.sortWith { left, right -> Order.asc.compare(left.first, right.first) }
        for (index in 1 until rows.size) {
            val (previousKey, previousChild) = rows[index - 1]
            val (key, child) = rows[index]
            // Traversal bulk can change the order of ties between distinct vertices.
            if (Order.asc.compare(previousKey, key) == 0 && previousChild.id() != child.id()) return null
        }
        val store = tx.getStore()
        return YTDBEntityIterator(rows.asSequence().map { YTDBVertexEntity(it.second, store) }.iterator())
    }

    private fun countEntries(schema: ImmutableSchema, raw: EntityImpl, edgeLabel: String): Int? {
        val edge = schema.getClassInternal(edgeLabel) ?: return null
        val label = edge.name
        if (!edge.isEdgeType || label == "E" || edge.subclasses.isNotEmpty()) return null
        val field = VertexEntityImpl.getEdgeLinkFieldName(CoreDirection.IN, label, true)
        val stored = raw.getPropertyInternal<Any?>(field) ?: return 0
        return (stored as? LinkBag)?.size()?.takeIf { it in 0..MAX_ENTRIES }
    }
}
