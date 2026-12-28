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
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.PropertyLinkBagSecondaryIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterator
import org.apache.tinkerpop.gremlin.structure.T
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Stream

/** An admitted native automatic index. [fields] are in logical declaration order. */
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

/** Preserve relative order in each group; never reorder the logical declaration itself. */
inline fun <T> Iterable<T>.scalarFirstNativeIndexKeys(isScalar: (T) -> Boolean): List<T> {
    val scalars = ArrayList<T>()
    val links = ArrayList<T>()
    for (field in this) (if (isScalar(field)) scalars else links).add(field)
    scalars.addAll(links)
    return scalars
}

internal object DirectLinkIndexReads {
    val enabled: Boolean
        get() = System.getProperty("dnq.query.directLinkIndex.enabled").equals("true", ignoreCase = true) && DirectReads.enabled
}

data class NativeLinkIndexAttribution(val indexName: String, val sourceClass: String, val firstDeclaredField: String)

/** Ordinary startup can register the name without resolving any query-only metadata. */
class NativeLinkIndexRegistration(
    val attribution: NativeLinkIndexAttribution,
    internal val describe: () -> NativeLinkIndexLookup?,
)

/** A published snapshot: exact exception attribution, with query signatures prepared only on demand. */
internal class NativeLinkIndexLookups(registrations: List<NativeLinkIndexRegistration>) {
    private val names = buildMap {
        for (registration in registrations) {
            val name = registration.attribution.indexName
            require(put(name, registration) == null) { "Duplicate native link index name: $name" }
        }
    }

    private val shapes by lazy {
        val byShape = HashMap<Set<PredicateKey>, MutableList<Binding>>()
        for ((name, registration) in names) {
            val lookup = registration.describe() ?: continue
            check(lookup.attribution() == registration.attribution) { "Native index attribution changed for $name" }
            val binding = Binding(lookup)
            val shape = binding.keys.toSet()
            require(lookup.fields.any { it is NativeIndexKey.Link } && shape.size == lookup.fields.size) {
                "Invalid native link index fields: $name"
            }
            byShape.getOrPut(shape) { ArrayList() }.add(binding)
        }
        byShape
    }

    fun byName(indexName: String): NativeLinkIndexAttribution? = names[indexName]?.attribution

    fun match(query: GremlinQuery, targets: Map<RID, YTDBEntityId>, polymorphic: Boolean): Read? {
        if (targets.isEmpty() || names.isEmpty()) return null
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
        val fields = lookup.fields.scalarFirstNativeIndexKeys { it is NativeIndexKey.Scalar }
        val keys = fields.map { PredicateKey(it.name, it is NativeIndexKey.Link) }
        private val specifications = fields.map {
            when (it) {
                is NativeIndexKey.Link -> "${it.outgoingBag} by value"
                is NativeIndexKey.Scalar -> if (it.caseInsensitive) "${it.name} collate ${CaseInsensitiveCollate.NAME}" else it.name
            }
        }
        val caseInsensitivePositions = fields.indices.filter { (fields[it] as? NativeIndexKey.Scalar)?.caseInsensitive == true }

        @Volatile
        private var cached: Epoch? = null

        private class Epoch(
            val schema: ImmutableSchema,
            val index: Index,
            val indexId: Int,
            val definition: IndexDefinition,
            val layout: Layout?,
        ) {
            fun matches(schema: ImmutableSchema, index: Index, id: Int, definition: IndexDefinition) =
                this.schema === schema && this.index === index && indexId == id && this.definition === definition
        }

        fun layout(
            session: DatabaseSessionEmbedded, schema: ImmutableSchema, owner: SchemaClass, index: Index, id: Int,
            definition: IndexDefinition,
        ): Layout? {
            cached?.takeIf { it.matches(schema, index, id, definition) }?.let { return it.layout }
            return synchronized(this) {
                cached?.takeIf { it.matches(schema, index, id, definition) }?.let { return@synchronized it.layout }
                val layout = validate(session, schema, owner, index, definition)
                cached = Epoch(schema, index, id, definition, layout)
                layout
            }
        }

        private fun validate(
            session: DatabaseSessionEmbedded, schema: ImmutableSchema, owner: SchemaClass, index: Index,
            definition: IndexDefinition,
        ): Layout? {
            if (index.name != lookup.indexName || index.isUnique != lookup.unique || !index.canBeUsedInEqualityOperators() ||
                !definition.isAutomatic || definition.className != owner.name || definition.fieldsToIndex != specifications
            ) return null
            val components = (definition as? CompositeIndexDefinition)?.indexDefinitions
            val types = definition.types
            if ((components?.size ?: 1) != fields.size || types.size != fields.size) return null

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

            val properties = ArrayList<SchemaProperty>(fields.size)
            val endpoints = arrayOfNulls<Endpoints>(fields.size)
            for (i in fields.indices) {
                val field = fields[i]
                val component = components?.get(i) ?: definition
                val propertyName = if (field is NativeIndexKey.Link) field.outgoingBag else field.name
                val declared = owner.getProperty(propertyName)?.takeIf { it.name == propertyName } ?: return null
                properties.add(declared)
                when (field) {
                    is NativeIndexKey.Link -> {
                        if (declared.type != PropertyType.LINKBAG || component !is PropertyLinkBagSecondaryIndexDefinition ||
                            types[i] != PropertyTypeInternal.LINK || declared.linkedClass?.name?.let { it != field.edgeClass } == true ||
                            field.edgeClass != declaredEdgeClassName(declared.ownerClass.name, field.name) &&
                                field.edgeClass != YTDBVertexEntity.edgeClassName(field.name) ||
                            field.outgoingBag != VertexEntityImpl.getEdgeLinkFieldName(Direction.OUT, field.edgeClass, true)
                        ) return null
                        val edge = schema.getClassInternal(field.edgeClass) ?: return null
                        val expected = schema.getClassInternal(field.targetClass) ?: return null
                        if (edge.name != field.edgeClass || !edge.isEdgeType || edge.subclasses.isNotEmpty() ||
                            expected.name != field.targetClass || !expected.isVertexType
                        ) return null
                        endpoints[i] = Endpoints(expected.name, edge.getProperty("in")?.linkedClass?.name,
                            edge.getProperty("out")?.linkedClass?.name)
                    }
                    is NativeIndexKey.Scalar -> {
                        if (declared.type != field.type || types[i] != PropertyTypeInternal.convertFromPublicType(field.type) ||
                            component.javaClass != PropertyIndexDefinition::class.java ||
                            !field.matchesCollate(component) || declared.collate != component.collate
                        ) return null
                    }
                }
            }
            return Layout(properties, endpoints)
        }
    }

    internal class Layout(private val properties: List<SchemaProperty>, val endpoints: Array<Endpoints?>) {
        private enum class Scope { NONE, EXACT, POLYMORPHIC }
        private val scopes = ConcurrentHashMap<String, Scope>()

        fun covers(request: SchemaClass, polymorphic: Boolean): Boolean {
            val scope = scopes[request.name] ?: scopes.computeIfAbsent(request.name) {
                when {
                    !hasSameFields(request) -> Scope.NONE
                    request.allSubclasses.all(::hasSameFields) -> Scope.POLYMORPHIC
                    else -> Scope.EXACT
                }
            }
            return scope == Scope.POLYMORPHIC || scope == Scope.EXACT && !polymorphic
        }

        // A subclass can shadow a property or collation. Validate the full requested extent
        // once per epoch, without penalizing a query limited to an unaffected sibling.
        private fun hasSameFields(type: SchemaClass): Boolean = properties.indices.all { i ->
            val declared = properties[i]
            val effective = type.getProperty(declared.name) ?: return@all false
            effective.name == declared.name && effective.ownerClass.name == declared.ownerClass.name &&
                effective.type == declared.type && effective.collate == declared.collate &&
                effective.linkedClass?.name == declared.linkedClass?.name &&
                endpoints[i]?.out?.let(type::isSubClassOf) != false
        }
    }

    internal data class Endpoints(val target: String, val `in`: String?, val out: String?)

    internal class Read(
        private val label: String,
        private val polymorphic: Boolean,
        private val bindings: List<Binding>,
        private val matches: Map<PredicateKey, Any>,
    ) {
        /** Null declines to the original Gremlin traversal; an empty iterator is a proved miss. */
        fun read(tx: YTDBStoreTransactionImpl): YTDBEntityIterator? {
            if (!DirectLinkIndexReads.enabled) return null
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
            val indexId = index.indexId
            if (indexId < 0 || index.isRebuilding) return null
            val definition = index.definition ?: return null
            val layout = binding.layout(session, schema, owner, index, indexId, definition) ?: return null
            if (!layout.covers(request, includeSubtypes)) return null

            val values = arrayOfNulls<Any>(binding.fields.size)
            for (i in binding.fields.indices) {
                val value = matches.getValue(binding.keys[i])
                values[i] = when (val field = binding.fields[i]) {
                    is NativeIndexKey.Link -> {
                        val target = value as YTDBEntityId
                        val rid = target.asOId()
                        val vertex = tx.loadVertexOrNull(rid) ?: return null
                        val actual = vertex.requireSchemaClass()
                        val endpoints = checkNotNull(layout.endpoints[i])
                        if (!actual.isSubClassOf(endpoints.target) || actual.name != target.getTypeNameOrNull() ||
                            actual.requireClassId() != target.typeId ||
                            vertex.property<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME).orElse(null) != target.localId ||
                            endpoints.`in`?.let(actual::isSubClassOf) == false
                        ) return null
                        rid
                    }
                    is NativeIndexKey.Scalar -> if (field.accepts(value)) value else return null
                }
            }

            fun currentIndex() = session.metadata.immutableSchemaSnapshot === schema &&
                manager.getIndex(lookup.indexName) === index &&
                index.indexId == indexId && index.definition === definition && !index.isRebuilding

            if (!currentIndex()) return null
            val key = if (values.size == 1) values[0] else CompositeKey(*values)
            val result = if (!lookup.unique && binding.caseInsensitivePositions.isEmpty()) {
                // The cursor fixes membership on first pull. Updating an emitted entity must not
                // invalidate the rest of the pass or restart the query against a different view.
                val operation = active.atomicOperation
                streamRows(tx, index.getRids(session, key), owner.name, includeSubtypes, ::currentIndex) {
                    tx.activeYtdbSession() === session && session.activeTransaction === active &&
                        session.effectiveReadAtomicOperation === operation && session.txSchemaState == null &&
                        !active.isCallBackProcessingInProgress && session.hooks.isEmpty() &&
                        session.metadata.immutableSchemaSnapshot === schema && index.indexId == indexId && !index.isRebuilding
                } ?: return null
            } else {
                val entities = ArrayList<YTDBVertexEntity>(if (lookup.unique) 1 else 4)
                index.getRids(session, key).use { rids ->
                    val iterator = rids.iterator()
                    var inspected = 0
                    while (iterator.hasNext()) {
                        // CI keys can be a superset of Gremlin equality. Either prove the entire
                        // bucket before returning any output or fall back without exposing the prefix.
                        if (inspected++ == MAX_PREFLIGHT_ROWS) return null
                        val vertex = tx.loadVertexOrNull(iterator.next()) ?: return null
                        val actual = vertex.requireSchemaClass()
                        if (!actual.isSubClassOf(owner.name)) return null
                        if (!includes(actual, includeSubtypes)) continue
                        if (binding.caseInsensitivePositions.any { i ->
                                vertex.property<String>(binding.fields[i].name).orElse(null) != values[i]
                            }
                        ) return null
                        entities.add(YTDBVertexEntity(vertex, tx.getStore()))
                    }
                }
                if (!currentIndex()) return null
                if (entities.isEmpty()) YTDBEntityIterator.EMPTY else YTDBEntityIterator(entities.iterator())
            }
            if (GremlinQueryCollector.enabled) GremlinQueryCollector.record("NativeLinkIndex(${lookup.indexName})")
            return result
        }

        private fun includes(actual: SchemaClass, includeSubtypes: Boolean) =
            actual.name == label || includeSubtypes && actual.isSubClassOf(label)

        private fun streamRows(
            tx: YTDBStoreTransactionImpl,
            rows: Stream<RID>,
            owner: String,
            includeSubtypes: Boolean,
            currentIndex: () -> Boolean,
            currentRead: () -> Boolean,
        ): YTDBEntityIterator? {
            var retained = false
            return AutoCloseable { if (!retained) rows.close() }.use {
                val cursor = Cursor(tx, rows, owner, includeSubtypes, currentRead)
                // A narrow type scope can reject an unbounded prefix. In that case let Gremlin
                // choose the plan instead of draining the native bucket on the first pull.
                if (!cursor.advance(MAX_PREFLIGHT_ROWS) || !currentIndex()) return null
                if (!cursor.hasBufferedRow) return YTDBEntityIterator.EMPTY
                val result = YTDBEntityIterator(cursor, disposeResources = cursor::close)
                tx.retainNativeLinkIndexCursor(cursor)
                retained = true
                result
            }
        }

        private inner class Cursor(
            private val tx: YTDBStoreTransactionImpl,
            private val stream: Stream<RID>,
            private val owner: String,
            private val includeSubtypes: Boolean,
            private val currentRead: () -> Boolean,
        ) : Iterator<YTDBVertexEntity>, AutoCloseable {
            private val rids = stream.iterator()
            private var buffered: YTDBVertexEntity? = null
            private var closed = false

            val hasBufferedRow: Boolean get() = buffered != null

            /** True means a scoped row (or exhaustion) was proved; false is safe to decline only before emission. */
            fun advance(limit: Int? = null): Boolean {
                var inspected = 0
                while (limit == null || inspected++ < limit) {
                    if (!rids.hasNext()) return true
                    val vertex = tx.loadVertexOrNull(rids.next()) ?: return false
                    val actual = vertex.requireSchemaClass()
                    if (!actual.isSubClassOf(owner)) return false
                    if (!includes(actual, includeSubtypes)) continue
                    buffered = YTDBVertexEntity(vertex, tx.getStore())
                    return true
                }
                return false
            }

            override fun hasNext(): Boolean {
                if (closed) return false
                return try {
                    check(currentRead()) { "Native link index read changed while iterating" }
                    check(hasBufferedRow || advance()) { "Invalid row in admitted native link index" }
                    if (!hasBufferedRow) close()
                    hasBufferedRow
                } catch (failure: Throwable) {
                    AutoCloseable(::close).use { throw failure }
                }
            }

            override fun next(): YTDBVertexEntity {
                if (!hasNext()) throw NoSuchElementException()
                return checkNotNull(buffered).also { buffered = null }
            }

            override fun close() {
                if (closed) return
                closed = true
                buffered = null
                tx.releaseNativeLinkIndexCursor(this)
                stream.close()
            }
        }
    }

    companion object {
        private const val MAX_PREFLIGHT_ROWS = 16
        private val tokenKeys = T.values().mapTo(HashSet()) { it.accessor }

        fun fromLookups(lookups: List<NativeLinkIndexLookup>) = NativeLinkIndexLookups(lookups.map { supplied ->
            val lookup = supplied.copy(fields = java.util.List.copyOf(supplied.fields))
            NativeLinkIndexRegistration(lookup.attribution()) { lookup }
        })
    }
}

private fun NativeLinkIndexLookup.attribution() = NativeLinkIndexAttribution(indexName, sourceClass, fields.first().name)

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
