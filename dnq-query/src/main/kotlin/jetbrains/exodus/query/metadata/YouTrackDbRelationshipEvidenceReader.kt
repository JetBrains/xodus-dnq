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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl

/**
 * Reads the active caller transaction outside temporary fresh-committed read blocks.
 * Requires the DNQ admin view, undamaged data, and no concurrent database changes.
 * Stored values must not run application code on decode. The caller must not serialize
 * a record and then undo a change to it in this transaction.
 */
internal class YouTrackDbRelationshipEvidenceReader(
    private val extentOpens: ExtentOpens? = null,
    private val openExtent: (DatabaseSessionEmbedded, Int) -> Cursor = ::openNativeExtent
) {
    interface Cursor : Iterator<RecordAbstract>, AutoCloseable

    companion object {
        internal fun openNativeExtent(session: DatabaseSessionEmbedded, id: Int): Cursor {
            val cursor = RecordIteratorCollection<RecordAbstract>(session, id, true)
            return object : Cursor {
                override fun hasNext() = cursor.hasNext()
                override fun next(): RecordAbstract = cursor.next()
                override fun close() = cursor.close()
            }
        }
    }

    // Counts native acquisition attempts without replacing or wrapping the cursor.
    class ExtentOpens {
        private val attempts = mutableListOf<Int>()
        val ids: List<Int> get() = attempts.toList()
        fun opening(id: Int) { attempts.add(id) }
    }

    data class Property(
        val owner: String, val type: PropertyType, val linkedType: PropertyType?,
        val linkedClass: String?, val min: String?, val max: String?, val mandatory: Boolean, val notNull: Boolean
    )

    data class ClassFact(
        val bases: List<String>, val declared: Map<String, Property>, val effective: Map<String, Property>
    )

    data class SchemaFacts(val classes: Map<String, ClassFact>, val abstractClasses: Set<String>)

    data class Physical(val collection: Int, val position: Long)
    sealed interface Endpoint {
        data class Reference(val id: Physical) : Endpoint
        data class Unresolved(val reason: String) : Endpoint
    }

    data class EdgeFact(val concrete: String, val id: Physical, val source: Endpoint, val target: Endpoint)

    sealed interface Attribution {
        data class Declared(val property: Property) : Attribution
        data object Undeclared : Attribution
        data object Unknown : Attribution
    }

    enum class ValueState { NULL, EMPTY, POPULATED, VALUE, UNRESOLVED }

    // The raw entry may not expose a storage tag. That does not make a readable value unresolved.
    data class LiveField(val attribution: Attribution, val observedType: PropertyTypeInternal?, val state: ValueState)

    // A missing key is an absent field on this row, regardless of its declaration.
    data class VertexFact(val concrete: String, val id: Physical, val fields: Map<String, LiveField>)

    // Returned only after all extents and field rosters complete and all cursors close.
    // Endpoint and field-value claims do not follow from inventory completion.
    data class Evidence(
        val classes: Map<String, ClassFact>, val completedEdgeExtents: Map<String, Set<Int>>,
        val edges: List<EdgeFact>, val completedVertexExtents: Map<String, Set<Int>>, val vertices: List<VertexFact>
    )

    data class BagMember(val primary: Physical, val secondary: Physical)

    data class MembershipEvidence(
        val inventory: Evidence, val members: Map<Physical, Map<String, List<BagMember>>>
    )

    /** Installed class and property facts without opening record extents. */
    fun readSchema(session: DatabaseSessionEmbedded): SchemaFacts {
        check(session.activeTransaction.isActive) { "Relationship schema evidence requires an active transaction" }
        checkInterrupted()
        return schemaSnapshot(schemaClasses(session.schema))
    }

    /**
     * Full metadata for shared preflight. Use the same exact-name effective lookup as [readSchemaFields],
     * and retain declaration rosters for every class. [visit] must only observe metadata.
     */
    fun readCatalogSchema(
        session: DatabaseSessionEmbedded,
        visit: (SchemaClass, ClassFact) -> Unit,
    ): SchemaFacts {
        check(session.activeTransaction.isActive) { "Relationship schema evidence requires an active transaction" }
        checkInterrupted()
        val classes = linkedMapOf<String, ClassFact>()
        val abstractClasses = linkedSetOf<String>()
        for (cls in session.schema.classes) {
            checkInterrupted()
            val name = cls.name
            val fact = classFact(cls, wanted = null, allDeclarations = true, exactLookup = true)
            check(classes.putIfAbsent(name, fact) == null) { "Duplicate class in relationship schema inventory" }
            if (cls.isAbstract) abstractClasses.add(name)
            visit(cls, fact)
        }
        checkInterrupted()
        return SchemaFacts(classes, abstractClasses)
    }

    /** Read only requested fields on exact classes and their ancestors, plus the edge's declaration roster. */
    fun readSchemaFields(session: DatabaseSessionEmbedded, fields: Map<String, Set<String>>, edge: String): SchemaFacts {
        check(session.activeTransaction.isActive) { "Relationship schema evidence requires an active transaction" }
        val schema = session.schema
        val classes = linkedMapOf<String, SchemaClass>()
        val requested = mutableMapOf<String, MutableSet<String>>()
        fun include(name: String, names: Set<String>) {
            checkInterrupted()
            val cls = classes[name] ?: schema.getClass(name)?.takeIf { it.name == name }?.also { classes[name] = it }
                ?: return
            val visited = requested[name]
            if (visited == null) requested[name] = names.toMutableSet()
            else if (!visited.addAll(names)) return
            for (base in cls.superClassesNames) include(base, names)
        }
        for ((name, names) in fields) include(name, names)
        return schemaSnapshot(classes, requested, edge)
    }

    fun read(session: DatabaseSessionEmbedded): Evidence = read(session, emptyMap(), null)

    /** Read raw pairs for specified concrete classes and fields in the caller's fresh committed view. */
    fun readMembers(session: DatabaseSessionEmbedded, fields: Map<String, Set<String>>): MembershipEvidence {
        val tx = session.activeTransaction
        check(tx.isActive && session.txSchemaState == null && tx.recordOperationsCount == 0 &&
            tx.indexOperations.isEmpty() && !tx.isCallBackProcessingInProgress) {
            "Stored relationship evidence requires a committed caller view"
        }
        val version = tx.mutationVersion
        val members = mutableMapOf<Physical, MutableMap<String, List<BagMember>>>()
        val inventory = read(session, fields) { row, name, pairs ->
            members.getOrPut(row) { mutableMapOf() }[name] = pairs
        }
        check(session.activeTransaction === tx && tx.mutationVersion == version) {
            "Caller transaction changed during relationship member read"
        }
        return MembershipEvidence(inventory, members)
    }

    private fun read(
        session: DatabaseSessionEmbedded,
        memberFields: Map<String, Set<String>>,
        onMembers: ((Physical, String, List<BagMember>) -> Unit)?
    ): Evidence {
        check(session.activeTransaction.isActive) { "Relationship evidence requires an active transaction" }
        rejectHooks(session)
        checkInterrupted()

        val schema = session.schema
        val classes = schemaClasses(schema)
        val facts = schemaFacts(classes)
        val owners = mutableSetOf<Int>()
        fun extents(isKind: (SchemaClass) -> Boolean) = classes.filterValues(isKind).mapValues { (name, cls) ->
            val ids = cls.collectionIds.filter { it != ABSTRACT_COLLECTION_ID }
            check(cls.isAbstract || ids.isNotEmpty()) { "No own extent for $name" }
            for (id in ids) {
                check(schema.getClassByCollectionId(id)?.name == name && owners.add(id)) {
                    "Uncertain extent owner: $id for $name"
                }
            }
            ids.toSet()
        }
        val edgeExtents = extents { it.isEdgeType }
        val vertexExtents = extents { it.isVertexType }

        val edges = scan<EdgeEntityImpl, EdgeFact>(session, edgeExtents) { edge, owner, physical ->
            val entries = edge.rawEntries
            fun endpoint(field: String): Endpoint {
                val value = entries.singleOrNull { it.key == field && it.value.exists() }?.value?.value
                return if (value is RID && value.isUsable()) Endpoint.Reference(value.copyId())
                else Endpoint.Unresolved("No usable raw RID for $field")
            }
            EdgeFact(owner, physical, endpoint("out"), endpoint("in"))
        }
        val vertices = scan<VertexEntityImpl, VertexFact>(session, vertexExtents) { vertex, owner, physical ->
            val watched = memberFields[owner].orEmpty()
            val fields = buildMap {
                // Raw inventory may materialize values. Do not recover from an unsafe decode.
                for ((name, entry) in vertex.rawEntries) {
                    if (!entry.exists()) continue
                    checkInterrupted()
                    val property = facts.getValue(owner).effective[name]
                    val attribution = when {
                        property == null -> Attribution.Undeclared
                        facts[property.owner]?.declared?.get(name) == property -> Attribution.Declared(property)
                        else -> Attribution.Unknown
                    }
                    val value = entry.value
                    val state = when {
                        value == null -> ValueState.NULL
                        onMembers != null && name in watched -> {
                            check(value is LinkBag && (entry.type == null || entry.type == PropertyTypeInternal.LINKBAG)) {
                                "Unreadable relationship bag [$owner.$name] on $physical"
                            }
                            val pairs = bagMembers(value, owner, name, physical)
                            if (pairs.isNotEmpty()) onMembers(physical, name, pairs)
                            collectionState(pairs.isEmpty())
                        }
                        value is LinkBag -> collectionState(!value.iterator().hasNext())
                        value is Collection<*> -> collectionState(value.isEmpty())
                        value is Map<*, *> -> collectionState(value.isEmpty())
                        else -> ValueState.VALUE
                    }
                    check(put(name, LiveField(attribution, entry.type, state)) == null) {
                        "Duplicate live field $name on $physical"
                    }
                }
            }
            VertexFact(owner, physical, fields)
        }
        checkInterrupted()
        return Evidence(facts, edgeExtents, edges, vertexExtents, vertices)
    }

    private fun schemaClasses(schema: Schema): Map<String, SchemaClass> {
        val inventory = schema.classes
        val classes = inventory.associateBy { it.name }
        check(classes.size == inventory.size) { "Duplicate class in relationship schema inventory" }
        return classes
    }

    private fun schemaSnapshot(
        classes: Map<String, SchemaClass>, fields: Map<String, Set<String>>? = null, edge: String? = null
    ): SchemaFacts {
        val facts = schemaFacts(classes, fields, edge)
        val abstractClasses = buildSet { for ((name, cls) in classes) if (cls.isAbstract) add(name) }
        checkInterrupted()
        return SchemaFacts(facts, abstractClasses)
    }

    private fun schemaFacts(
        classes: Map<String, SchemaClass>, fields: Map<String, Set<String>>? = null, edge: String? = null
    ): Map<String, ClassFact> = classes.mapValues { (name, cls) ->
        checkInterrupted()
        val wanted = fields?.getValue(name)
        classFact(cls, wanted, allDeclarations = wanted == null || name == edge, exactLookup = wanted != null)
    }

    private fun classFact(
        cls: SchemaClass, wanted: Set<String>?, allDeclarations: Boolean, exactLookup: Boolean,
    ): ClassFact = ClassFact(
        cls.superClassesNames.toList(),
        buildMap {
            for (prop in cls.declaredProperties) {
                val name = prop.name
                if (allDeclarations || name in wanted.orEmpty()) put(name, prop.copyFact())
            }
        },
        buildMap {
            for (name in wanted ?: cls.propertiesMap.keys) {
                val prop = cls.getProperty(name)
                if (!exactLookup) put(name, checkNotNull(prop).copyFact())
                else if (prop?.name == name) put(name, prop.copyFact())
            }
        }
    )

    private inline fun <reified R : EntityImpl, F> scan(
        session: DatabaseSessionEmbedded, extents: Map<String, Set<Int>>, copy: (R, String, Physical) -> F
    ): List<F> = buildList {
        val seen = mutableSetOf<Physical>()
        for ((owner, ids) in extents) for (id in ids) {
            checkInterrupted()
            rejectHooks(session)
            extentOpens?.opening(id)
            openExtent(session, id).use { cursor ->
                while (true) {
                    checkInterrupted()
                    if (!cursor.hasNext()) break
                    val row = cursor.next() as? R ?: error("Wrong record kind in extent $id for $owner")
                    val rid = row.identity
                    val physical = rid.copyId()
                    check(rid.isUsable() && physical.collection == id &&
                        row.getImmutableSchemaClass(session)?.name == owner && seen.add(physical)) {
                        "Uncertain record identity or class: $physical in $owner"
                    }
                    add(copy(row, owner, physical))
                }
            }
        }
    }

    private fun bagMembers(bag: LinkBag, owner: String, name: String, row: Physical): List<BagMember> {
        val members = bag.iterator()
        if (!members.hasNext()) return emptyList()
        return buildList {
            do {
                checkInterrupted()
                val member = members.next()
                val primary = member.primaryRid()
                val secondary = member.secondaryRid()
                check(primary.isPersistent && secondary.isPersistent) {
                    "Invalid stored relationship IDs [$owner.$name] on $row: $primary, $secondary"
                }
                val id = primary.copyId()
                add(BagMember(id, if (primary == secondary) id else secondary.copyId()))
            } while (members.hasNext())
        }
    }

    private fun collectionState(empty: Boolean) = if (empty) ValueState.EMPTY else ValueState.POPULATED

    private fun rejectHooks(session: DatabaseSessionEmbedded) {
        check(session.hooks.isEmpty()) { "Session READ hooks can mutate relationship evidence" }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Relationship evidence read interrupted")
    }

    private fun SchemaProperty.copyFact() =
        Property(ownerClass.name, type, linkedType, linkedClass?.name, min, max, isMandatory, isNotNull)

    // Temporary records can belong to provisional collections.
    private fun RID.isUsable() = collectionPosition != -1L && ((collectionId >= 0 && isPersistent) ||
        (collectionId != -1 && (this as? RecordIdInternal)?.isTemporary == true))
    private fun RID.copyId() = Physical(collectionId, collectionPosition)
}
