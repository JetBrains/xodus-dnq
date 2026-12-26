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
package jetbrains.exodus.entitystore.youtrackdb

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.PropertyLinkBagSecondaryIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterator
import org.apache.tinkerpop.gremlin.structure.T
import java.math.BigDecimal

/** An admitted native automatic index. [fields] are in declared physical key order. */
data class NativeLinkIndexLookup(
    val indexName: String,
    val sourceClass: String,
    val fields: List<NativeIndexKey>,
    val unique: Boolean,
)

sealed interface NativeIndexKey {
    val name: String

    data class Link(
        override val name: String,
        val outgoingBag: String,
        val edgeClass: String,
        val targetClass: String,
    ) : NativeIndexKey

    data class Scalar(
        override val name: String,
        val type: PropertyType,
        val caseInsensitive: Boolean,
    ) : NativeIndexKey
}

/** A published snapshot: exact exception attribution and full, unordered logical query signatures. */
internal class NativeLinkIndexLookups(lookups: List<NativeLinkIndexLookup>) {
    private val names: Map<String, NativeLinkIndexLookup>
    private val shapes: Map<Set<PredicateKey>, List<Binding>>

    init {
        val byName = HashMap<String, NativeLinkIndexLookup>(lookups.size)
        val byShape = HashMap<Set<PredicateKey>, MutableList<Binding>>()
        for (supplied in lookups) {
            val lookup = supplied.copy(fields = java.util.List.copyOf(supplied.fields))
            val shape = lookup.fields.mapTo(HashSet()) { PredicateKey(it.name, it is NativeIndexKey.Link) }
            require(lookup.fields.any { it is NativeIndexKey.Link } && shape.size == lookup.fields.size) {
                "Invalid native link index fields: ${lookup.indexName}"
            }
            require(byName.putIfAbsent(lookup.indexName, lookup) == null) {
                "Duplicate native link index name: ${lookup.indexName}"
            }
            byShape.getOrPut(shape) { ArrayList() }.add(Binding(lookup))
        }
        names = byName
        shapes = byShape
    }

    fun byName(indexName: String): NativeLinkIndexLookup? = names[indexName]

    fun match(query: GremlinQuery, targets: Map<RID, YTDBEntityId>, polymorphic: Boolean): Read? {
        if (targets.isEmpty() || shapes.isEmpty()) return null
        val labeled = query as? GremlinQuery.Labeled ?: return null
        val block = (labeled.inner as? GremlinQuery.Where)?.block ?: return null
        // Only a bare vertex filter is eligible. Ordering, pagination and other traversals stay in Gremlin.
        val matches = HashMap<PredicateKey, Any>()
        if (!collectEqualities(block, targets, matches)) return null
        val bindings = shapes[matches.keys] ?: return null
        return Read(labeled.label, polymorphic, bindings, matches)
    }

    private fun collectEqualities(
        block: GremlinBlock,
        targets: Map<RID, YTDBEntityId>,
        matches: MutableMap<PredicateKey, Any>,
    ): Boolean = when (block) {
        is GremlinBlock.And -> block.operands.all { collectEqualities(it, targets, matches) }
        is GremlinBlock.AndThen -> collectEqualities(block.left, targets, matches) && collectEqualities(block.right, targets, matches)
        is GremlinBlock.PropEqual -> block.property !in tokenKeys && block.value != null &&
            matches.putIfAbsent(PredicateKey(block.property, false), block.value) == null
        is GremlinBlock.MatchStringProp -> !block.isCollection && block.op == GremlinBlock.StringCompare.Equal &&
            block.property !in tokenKeys && block.matchValue != null &&
            matches.putIfAbsent(PredicateKey(block.property, false), block.matchValue) == null
        is GremlinBlock.HasLinkTo -> targets[block.rid]?.let { target ->
            target.asOId() == block.rid && block.rid.isPersistent &&
                matches.putIfAbsent(PredicateKey(block.linkName, true), target) == null
        } == true
        else -> false
    }

    internal data class PredicateKey(val name: String, val link: Boolean)

    internal class Binding(val lookup: NativeLinkIndexLookup) {
        val keys = lookup.fields.map { PredicateKey(it.name, it is NativeIndexKey.Link) }
        val specifications = lookup.fields.map {
            when (it) {
                is NativeIndexKey.Link -> "${it.outgoingBag} by value"
                is NativeIndexKey.Scalar -> if (it.caseInsensitive) "${it.name} collate ${CaseInsensitiveCollate.NAME}" else it.name
            }
        }
        val caseInsensitivePositions = lookup.fields.indices.filter { (lookup.fields[it] as? NativeIndexKey.Scalar)?.caseInsensitive == true }
    }

    internal class Read(
        private val label: String,
        private val polymorphic: Boolean,
        private val bindings: List<Binding>,
        private val matches: Map<PredicateKey, Any>,
    ) {
        /** Null declines to the original Gremlin traversal; an empty iterator is a proved miss. */
        fun read(tx: YTDBStoreTransactionImpl): YTDBEntityIterator? {
            if (!DirectReads.enabled) return null
            val session = tx.activeYtdbSession()
            val active = session.activeTransaction
            if (session.txSchemaState != null || active.recordOperationsCount != 0 || active.indexOperations.isNotEmpty() ||
                active.isCallBackProcessingInProgress || session.hooks.isNotEmpty() ||
                session.effectiveReadAtomicOperation !== active.atomicOperation
            ) return null

            val schema = session.metadata.immutableSchemaSnapshot ?: return null
            val request = schema.getClassInternal(label)?.takeIf { it.name == label && it.isVertexType } ?: return null
            val configuration = session.configuration ?: return null
            val includeSubtypes = polymorphic && configuration
                .getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT)
            var selection: Binding? = null
            var source: SchemaClass? = null
            var ambiguous = false
            for (candidate in bindings) {
                val ownerName = candidate.lookup.sourceClass
                if (!request.isSubClassOf(ownerName)) continue
                val owner = schema.getClassInternal(ownerName)?.takeIf { it.name == ownerName && it.isVertexType } ?: continue
                val previous = selection
                val previousOwner = source
                if (previous == null || previousOwner == null ||
                    (owner.name != previousOwner.name && owner.isSubClassOf(previousOwner.name)) ||
                    (owner.name == previousOwner.name && candidate.lookup.unique && !previous.lookup.unique)
                ) {
                    selection = candidate
                    source = owner
                    ambiguous = false
                } else if (owner.name == previousOwner.name && candidate.lookup.unique == previous.lookup.unique ||
                    !previousOwner.isSubClassOf(owner.name)
                ) {
                    ambiguous = true
                }
            }
            val binding = selection ?: return null
            val owner = source ?: return null
            if (ambiguous) return null
            val lookup = binding.lookup
            val manager = session.sharedContext.indexManager
            val index = manager.getIndex(session, lookup.indexName) ?: return null
            val definition = index.definition ?: return null
            if (index.name != lookup.indexName || index.indexId < 0 || index.isRebuilding || index.isUnique != lookup.unique ||
                !index.canBeUsedInEqualityOperators() || !definition.isAutomatic || definition.className != owner.name ||
                definition.fieldsToIndex != binding.specifications
            ) return null
            val composite = definition as? CompositeIndexDefinition
            val components = composite?.indexDefinitions
            val types = definition.types
            if ((components?.size ?: 1) != lookup.fields.size || types.size != lookup.fields.size) return null

            val indexCollections = index.collections
            var covered = 0
            for (id in owner.polymorphicCollectionIds) {
                if (id == ABSTRACT_COLLECTION_ID) continue
                val member = schema.getClassByCollectionId(id) ?: return null
                if (!member.isVertexType || !member.isSubClassOf(owner.name) ||
                    session.getCollectionNameById(id) !in indexCollections
                ) return null
                covered++
            }
            if (covered != indexCollections.size) return null

            val values = Array<Any?>(lookup.fields.size) { i -> matches.getValue(binding.keys[i]) }
            for (i in lookup.fields.indices) {
                val field = lookup.fields[i]
                val component = components?.get(i) ?: definition
                val propertyName = if (field is NativeIndexKey.Link) field.outgoingBag else field.name
                val declared = owner.getProperty(propertyName)?.takeIf { it.name == propertyName } ?: return null
                // A subclass can shadow a property (including its collation). Verify the queried extent,
                // not just the index owner's view of it, before making even an empty result authoritative.
                fun matchesField(type: SchemaClass): Boolean {
                    val effective = type.getProperty(propertyName) ?: return false
                    return effective.name == propertyName && effective.ownerClass.name == declared.ownerClass.name &&
                        effective.type == declared.type && effective.collate == declared.collate &&
                        effective.linkedClass?.name == declared.linkedClass?.name
                }
                if (!matchesField(request) || includeSubtypes && request.allSubclasses.any { !matchesField(it) }) return null
                val value = checkNotNull(values[i])
                values[i] = when (field) {
                    is NativeIndexKey.Link -> {
                        if (declared.type != PropertyType.LINKBAG || component !is PropertyLinkBagSecondaryIndexDefinition ||
                            types[i] != PropertyTypeInternal.LINK || declared.linkedClass?.name?.let { it != field.edgeClass } == true ||
                            field.edgeClass != YTDBVertexEntity.edgeClassName(field.name) ||
                            field.outgoingBag != VertexEntityImpl.getEdgeLinkFieldName(Direction.OUT, field.edgeClass, true)
                        ) return null
                        val edge = schema.getClassInternal(field.edgeClass) ?: return null
                        val target = value as YTDBEntityId
                        val expected = schema.getClassInternal(field.targetClass) ?: return null
                        if (edge.name != field.edgeClass || !edge.isEdgeType || edge.subclasses.isNotEmpty() ||
                            expected.name != field.targetClass || !expected.isVertexType
                        ) return null
                        val vertex = tx.loadVertexOrNull(target.asOId()) ?: return null
                        val actual = vertex.requireSchemaClass()
                        if (!actual.isSubClassOf(expected.name) || actual.name != target.getTypeNameOrNull() ||
                            actual.requireClassId() != target.typeId ||
                            vertex.property<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME).orElse(null) != target.localId ||
                            edge.getProperty("in")?.linkedClass?.let { !actual.isSubClassOf(it.name) } == true ||
                            edge.getProperty("out")?.linkedClass?.let { !request.isSubClassOf(it.name) } == true
                        ) return null
                        target.asOId()
                    }
                    is NativeIndexKey.Scalar -> {
                        if (declared.type != field.type || types[i] != PropertyTypeInternal.convertFromPublicType(field.type) ||
                            component.javaClass != PropertyIndexDefinition::class.java ||
                            !field.matchesCollate(component) || declared.collate != component.collate || !field.accepts(value)
                        ) return null
                        value
                    }
                }
            }

            if (session.metadata.immutableSchemaSnapshot !== schema || manager.getIndex(lookup.indexName) !== index) return null
            val key = if (values.size == 1) values[0] else CompositeKey(*values)
            val entities = ArrayList<YTDBVertexEntity>(if (lookup.unique) 1 else 8)
            index.getRids(session, key).use { rids ->
                val iterator = rids.iterator()
                while (iterator.hasNext()) {
                    val vertex = tx.loadVertexOrNull(iterator.next()) ?: return null
                    val actual = vertex.requireSchemaClass()
                    if (!actual.isSubClassOf(owner.name)) return null
                    if (actual.name != label && (!includeSubtypes || !actual.isSubClassOf(label))) continue
                    // Depending on provider lowering, residual Gremlin comparisons may be case-sensitive.
                    // The CI key is a superset in either case. Accept exact spellings; otherwise let the
                    // original traversal decide without having emitted a partial result.
                    if (binding.caseInsensitivePositions.any { i ->
                            vertex.property<String>(lookup.fields[i].name).orElse(null) != values[i]
                        }
                    ) return null
                    entities.add(YTDBVertexEntity(vertex, tx.getStore()))
                }
            }
            if (session.metadata.immutableSchemaSnapshot !== schema || manager.getIndex(lookup.indexName) !== index) return null
            if (GremlinQueryCollector.enabled) GremlinQueryCollector.record("NativeLinkIndex(${lookup.indexName})")
            return if (entities.isEmpty()) YTDBEntityIterator.EMPTY else YTDBEntityIterator(entities.iterator())
        }
    }

    companion object {
        private val tokenKeys = T.values().mapTo(HashSet()) { it.accessor }
    }
}

private fun NativeIndexKey.Scalar.matchesCollate(component: IndexDefinition): Boolean =
    if (caseInsensitive) type == PropertyType.STRING && component.collate is CaseInsensitiveCollate
    else component.collate is DefaultCollate

/** Do not coerce numeric predicates or assume index equivalence for IEEE signed zero and NaN. */
private fun NativeIndexKey.Scalar.accepts(value: Any): Boolean = when (type) {
    PropertyType.STRING -> value is String
    // A logical false can be a default rather than an explicitly stored Boolean key.
    PropertyType.BOOLEAN -> value == true
    PropertyType.BYTE -> value is Byte
    PropertyType.SHORT -> value is Short
    PropertyType.INTEGER -> value is Int
    PropertyType.LONG -> value is Long
    PropertyType.FLOAT -> value is Float && value.isFinite() && value != 0f
    PropertyType.DOUBLE -> value is Double && value.isFinite() && value != 0.0
    PropertyType.DECIMAL -> value is BigDecimal
    else -> false
}
