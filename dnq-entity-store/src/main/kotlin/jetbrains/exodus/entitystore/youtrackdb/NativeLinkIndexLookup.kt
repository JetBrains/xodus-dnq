/**
 * Copyright 2006 - 2026 JetBrains s.r.o.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package jetbrains.exodus.entitystore.youtrackdb

import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.PropertyLinkBagSecondaryIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterator

/** Startup-verified binding for one `[directed singleton link, required Integer]` unique index. */
data class NativeLinkIndexLookup(
    val indexName: String,
    val sourceClass: String,
    val linkName: String,
    val outgoingBag: String,
    val edgeClass: String,
    val targetClass: String,
    val scopeProperty: String,
) {
    private val fieldsToIndex = listOf("$outgoingBag by value", scopeProperty)

    internal inner class Read(private val target: YTDBEntityId, private val scope: Int) {
        /** Null declines to the unchanged Gremlin traversal; an empty iterator is an index miss. */
        fun read(tx: YTDBStoreTransactionImpl): YTDBEntityIterator? {
            if (!DirectReads.enabled) return null
            val session = tx.activeYtdbSession()
            val active = session.activeTransaction
            if (session.txSchemaState != null || active.recordOperationsCount != 0 || active.indexOperations.isNotEmpty() ||
                active.isCallBackProcessingInProgress || session.hooks.isNotEmpty() ||
                session.effectiveReadAtomicOperation !== active.atomicOperation
            ) return null

            val schema = session.metadata.immutableSchemaSnapshot ?: return null
            val source = schema.getClassInternal(sourceClass) ?: return null
            val edge = schema.getClassInternal(edgeClass) ?: return null
            if (source.name != sourceClass || !source.isVertexType || source.isAbstract || source.subclasses.isNotEmpty() ||
                edge.name != edgeClass || !edge.isEdgeType || edge.subclasses.isNotEmpty() ||
                edgeClass != YTDBVertexEntity.edgeClassName(linkName) ||
                outgoingBag != VertexEntityImpl.getEdgeLinkFieldName(Direction.OUT, edgeClass, true)
            ) return null
            val bag = source.getProperty(outgoingBag) ?: return null
            val scalar = source.getProperty(scopeProperty) ?: return null
            if (bag.name != outgoingBag || bag.ownerClass.name != sourceClass || bag.type != PropertyType.LINKBAG ||
                bag.linkedClass?.name != edgeClass || scalar.name != scopeProperty || scalar.ownerClass.name != sourceClass ||
                scalar.type != PropertyType.INTEGER || scalar.collate !is DefaultCollate || !scalar.isMandatory || !scalar.isNotNull
            ) return null

            val manager = session.sharedContext.indexManager
            val index = manager.getIndex(session, indexName) ?: return null
            val definition = index.definition as? CompositeIndexDefinition ?: return null
            if (index.name != indexName || index.indexId < 0 || index.isRebuilding || !index.isUnique ||
                !index.canBeUsedInEqualityOperators() || !definition.isAutomatic || definition.className != sourceClass ||
                definition.isNullValuesIgnored || definition.fieldsToIndex != fieldsToIndex
            ) return null
            val components = definition.indexDefinitions
            val types = definition.types
            if (components.size != 2 || components[0] !is PropertyLinkBagSecondaryIndexDefinition ||
                components[1].javaClass != PropertyIndexDefinition::class.java || components[1].collate !is DefaultCollate ||
                types.size != 2 || types[0] != PropertyTypeInternal.LINK || types[1] != PropertyTypeInternal.INTEGER
            ) return null
            val collections = source.polymorphicCollectionIds
            if (collections.isEmpty() || index.collections.size != collections.size || collections.any { id ->
                    schema.getClassByCollectionId(id)?.name != sourceClass ||
                        session.getCollectionNameById(id)?.let(index.collections::contains) != true
                }
            ) return null

            val targetVertex = tx.loadVertexOrNull(target.asOId()) ?: return null
            val targetType = targetVertex.requireSchemaClass()
            if (targetType.name != targetClass || targetType.requireClassId() != target.typeId ||
                targetVertex.property<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME).orElse(null) != target.localId ||
                session.metadata.immutableSchemaSnapshot !== schema || manager.getIndex(indexName) !== index
            ) return null

            val rid = index.getRids(session, CompositeKey(target.asOId(), scope)).use { it.findFirst().orElse(null) }
            val entity = if (rid == null) null else {
                val vertex = tx.loadVertexOrNull(rid) ?: return null
                if (vertex.requireSchemaClass().name != sourceClass) return null
                YTDBVertexEntity(vertex, tx.getStore())
            }
            if (GremlinQueryCollector.enabled) GremlinQueryCollector.record("NativeLinkIndex($indexName)")
            return if (entity == null) YTDBEntityIterator.EMPTY else YTDBEntityIterator(listOf(entity).iterator())
        }
    }
}

/** An admission snapshot, with exact-name attribution and allocation-free shape selection. */
internal class NativeLinkIndexLookups(lookups: List<NativeLinkIndexLookup>) {
    private val names: Map<String, NativeLinkIndexLookup>
    private val shapes: Map<String, Map<String, Map<String, NativeLinkIndexLookup>>>

    init {
        val byName = HashMap<String, NativeLinkIndexLookup>()
        val bySource = HashMap<String, MutableMap<String, MutableMap<String, NativeLinkIndexLookup>>>()
        for (lookup in lookups) {
            require(byName.putIfAbsent(lookup.indexName, lookup) == null) {
                "Duplicate native link index name: ${lookup.indexName}"
            }
            val byLink = bySource.getOrPut(lookup.sourceClass) { HashMap() }
            val byScope = byLink.getOrPut(lookup.linkName) { HashMap() }
            require(byScope.putIfAbsent(lookup.scopeProperty, lookup) == null) {
                "Ambiguous native link index query: ${lookup.sourceClass}[${lookup.linkName}, ${lookup.scopeProperty}]"
            }
        }
        names = byName
        shapes = bySource
    }

    fun byName(indexName: String): NativeLinkIndexLookup? = names[indexName]

    fun match(query: GremlinQuery, targets: Map<RID, YTDBEntityId>): NativeLinkIndexLookup.Read? {
        val labeled = query as? GremlinQuery.Labeled ?: return null
        val byLink = shapes[labeled.label] ?: return null
        val and = (labeled.inner as? GremlinQuery.Where)?.block as? GremlinBlock.And ?: return null
        if (and.operands.size != 2) return null
        val (left, right) = and.operands
        val link = (left as? GremlinBlock.HasLinkTo) ?: (right as? GremlinBlock.HasLinkTo) ?: return null
        val scope = (if (link === left) right else left) as? GremlinBlock.PropEqual ?: return null
        val value = scope.value as? Int ?: return null
        val lookup = byLink[link.linkName]?.get(scope.property) ?: return null
        val target = targets[link.rid] ?: return null
        if (target.asOId() != link.rid || !link.rid.isPersistent || target.getTypeNameOrNull() != lookup.targetClass) return null
        return lookup.Read(target, value)
    }
}
