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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexImpl
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexInternal
import com.jetbrains.youtrackdb.internal.core.gremlin.traversal.step.filter.YTDBLabelMatcher
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.declaredLinks
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import org.apache.tinkerpop.gremlin.process.traversal.P

/** Direct first-pull execution of one exact live outgoing-link + singleton union. */
internal class SingletonLinkUnionRead private constructor(
    private val source: RID,
    private val sourceType: String,
    private val linkName: String,
    private val singleton: RID,
    private val singletonType: String,
) {
    companion object {
        const val PROPERTY = "dnq.query.directLinkSingletonUnion.enabled"
        val enabled: Boolean get() = !System.getProperty(PROPERTY).equals("false", ignoreCase = true)

        fun match(left: GremlinQuery, right: GremlinQuery, result: GremlinQuery): SingletonLinkUnionRead? {
            val order = result as? GremlinQuery.Order ?: return null
            val union = order.inner as? GremlinQuery.UnionAll ?: return null
            if (order.orderBlock != GremlinBlock.Dedup || union.subqueries != listOf(left, right)) return null
            val sorted = left as? GremlinQuery.SortBy ?: return null
            if (sorted.sortBlocks.singleOrNull() != GremlinBlock.LocalIdAsc) return null
            val link = sorted.inner as? GremlinQuery.FollowLink ?: return null
            if (link.direction != GremlinQuery.LinkDirection.OUT) return null
            val parent = link.inner as? GremlinQuery.ByIds ?: return null
            val member = right as? GremlinQuery.ByIds ?: return null
            return SingletonLinkUnionRead(
                parent.ids.singleOrNull() ?: return null,
                parent.entityType ?: return null,
                link.linkName,
                member.ids.singleOrNull() ?: return null,
                member.entityType ?: return null,
            )
        }
    }

    /** Null declines to the existing traversal. No result is exposed before the guards finish. */
    fun read(tx: YTDBStoreTransactionImpl): YTDBEntityIterator? {
        val session = tx.activeYtdbSession()
        val config = session.configuration ?: return null
        val schema = session.metadata.immutableSchemaSnapshot ?: return null
        val polymorphic = config.getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT)
        val parent = tx.loadVertexOrNull(source) ?: return null
        val extra = tx.loadVertexOrNull(singleton) ?: return null
        if (!YTDBLabelMatcher.matchesAny(parent, listOf(P.eq(sourceType)), polymorphic) ||
            !YTDBLabelMatcher.matchesAny(extra, listOf(P.eq(singletonType)), polymorphic)) return null

        val label = tx.getStore().declaredLinks.label(parent.label(), linkName)
        val edge = schema.getClassInternal(label) ?: return null
        if (!edge.isEdgeType || edge.name == "E" || edge.subclasses.isNotEmpty()) return null
        val field = VertexEntityImpl.getEdgeLinkFieldName(Direction.OUT, edge.name, true)
        val raw = (parent as YTDBVertexInternal).rawEntity as EntityImpl
        val bag = raw.getPropertyInternal<Any?>(field)
        if (bag != null && bag !is LinkBag) return null

        val graph = parent.graph() as YTDBGraphInternal
        val store = tx.getStore()
        // Use the underlying iterator so disposal can close it even on a partial read.
        val targets = raw.asVertex().getVertices(Direction.OUT, label).iterator()
        val seen = HashSet<RID>()
        // Set union does not promise the left operand's sort. Stream and deduplicate by RID,
        // leaving plain link iteration and the Gremlin tree used for composition unchanged.
        val linked = targets.asSequence().filter { seen.add(it.identity) }
            .map { YTDBVertexEntity(YTDBVertexImpl(graph, it), store) }
        val tail = sequenceOf(extra).filter { seen.add(singleton) }.map { YTDBVertexEntity(it, store) }
        return YTDBEntityIterator((linked + tail).iterator(), disposeResources = {
            seen.clear()
            (targets as? AutoCloseable)?.close()
        })
    }
}
