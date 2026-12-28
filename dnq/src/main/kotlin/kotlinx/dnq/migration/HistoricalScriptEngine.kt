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
package kotlinx.dnq.migration

import com.jetbrains.teamsys.dnq.database.ConstraintsUtil.isEmptyPrimitiveProperty
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedSet
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityEntry
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import com.jetbrains.youtrackdb.internal.core.storage.PhysicalPosition
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction.TXSTATUS
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import kotlinx.dnq.util.RelationshipOperations
import kotlinx.dnq.util.RelationshipScope
import kotlin.reflect.KClass

/**
 * Runs trusted scripts with exclusive use of the caller's writable DNQ application transaction.
 * The application user must have full access to the native schema and rows.
 * The caller supplies approved fields by concrete class and exact types for undeclared fields.
 * Bounded targets cover a class and its descendants. They require complete evidence and unchanged
 * relevant schema from preflight through caller commit; they do not represent a production schema.
 */
internal class HistoricalScriptEngine(
    undeclaredFields: Map<String, Map<String, ValueType>> = emptyMap(),
    targets: Map<String, Map<String, ValueType>> = emptyMap(),
    private val creation: HistoricalCreation? = null,
    // Tests can fail after a native edit without giving scripts access to native rows.
    private val afterNativeWrite: () -> Unit = {},
) {
    data class ValueType(val scalar: KClass<*>, val set: Boolean = false)

    private val undeclaredFields = undeclaredFields.mapValues { it.value.toMap() }
    private val targets = targets.mapValues { it.value.toMap() }

    interface Scope : MigrationRows {
        override fun rows(type: String, includeDescendants: Boolean): Scan
        fun create(type: String): Row
    }

    interface Scan : Iterable<Row> {
        fun count(): Int
    }

    interface Row : MigrationRow {
        fun <T : Any> values(name: String, type: KClass<T>): Set<T>
        fun writeValues(name: String, type: KClass<*>, values: Set<*>?)
        fun clearValues(name: String, type: KClass<*>) = writeValues(name, type, null)
        fun addMember(name: String, type: KClass<*>, value: Any): Boolean
        fun removeMember(name: String, type: KClass<*>, value: Any): Boolean
    }

    fun run(
        transaction: YTDBStoreTransactionImpl,
        writableFields: Map<String, Set<String>>,
        scripts: List<Scope.() -> Unit>,
        reportFailure: (position: Int) -> Unit,
    ) {
        if (scripts.isEmpty() && targets.isEmpty()) return
        transaction.requireActiveWritableTransaction()
        check(transaction.getStore().getCurrentTransaction() === transaction) { "Not the caller's current transaction" }
        run(
            transaction.activeYtdbSession(), writableFields, scripts, reportFailure, transaction,
            intermediates = emptyList(), operationLocalLink = null, requiredFields = emptyMap(),
        ) { script -> script(this) }
    }

    fun run(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        scripts: List<MigrationScript>,
        intermediates: List<MigrationIntermediateScalar<*>>,
        operationLocalLink: RelationshipScope?,
        requiredFields: Map<String, Set<String>>,
        reportFailure: (position: Int) -> Unit,
    ) = run(
        session, writableFields, scripts, reportFailure, null, intermediates, operationLocalLink, requiredFields,
    ) { script -> execute(script) }

    private inline fun <S> run(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        scripts: List<S>,
        reportFailure: (position: Int) -> Unit,
        owner: YTDBStoreTransactionImpl?,
        intermediates: List<MigrationIntermediateScalar<*>>,
        operationLocalLink: RelationshipScope?,
        requiredFields: Map<String, Set<String>>,
        invoke: Run.(S) -> Unit,
    ) {
        if (scripts.isEmpty() && targets.isEmpty() && operationLocalLink?.requiresFinish != true) return
        check(executingRun.get() == null) { "Historical script runs cannot overlap on one thread" }
        val run = Run(
            session, owner, writableFields.mapValues { it.value.toSet() }, undeclaredFields,
            creation, afterNativeWrite, managedIntermediates(session, intermediates), operationLocalLink, requiredFields,
        )
        executingRun.set(run)
        try {
            run.preflight(targets)
            scripts.forEachIndexed { index, script ->
                try {
                    run.checkActive()
                    invoke(run, script)
                    run.checkActive()
                } catch (failure: Throwable) {
                    val original = run.invalidate(failure)
                    try {
                        reportFailure(index + 1)
                    } finally {
                        throw original
                    }
                }
            }
            run.complete()
            run.finishRelationships()
        } catch (failure: Throwable) {
            // A preflight or completion error is not a failure of an individual script.
            throw run.invalidate(failure)
        } finally {
            executingRun.remove()
        }
    }

    private fun managedIntermediates(
        session: DatabaseSessionEmbedded,
        intermediates: List<MigrationIntermediateScalar<*>>,
    ): Map<String, Map<String, MigrationIntermediateScalar<*>?>> {
        if (intermediates.isEmpty()) return emptyMap()
        return buildMap<String, MutableMap<String, MigrationIntermediateScalar<*>?>> {
            for (field in intermediates) {
                val owner = session.schema.getClass(field.owner)?.takeIf { it.name == field.owner } ?: continue
                val name = field.name.lowercase()
                val nativeType = scalarType(field.type)
                for (cls in sequenceOf(owner) + owner.allSubclasses.asSequence()) {
                    if (cls.isAbstract) continue
                    val fields = getOrPut(cls.name) { mutableMapOf() }
                    val property = declarations(cls, field.name).singleOrNull()
                    // Null reserves the name without authorizing typed access to absent or ambiguous storage.
                    fields[name] = field.takeIf {
                        name !in fields && property != null && property.ownerClass.name == field.owner &&
                            property.name == field.name && property.type == nativeType &&
                            property.linkedType == null && property.linkedClass == null
                    }
                }
            }
        }
    }

    private class Run(
        private val session: DatabaseSessionEmbedded,
        private val owner: YTDBStoreTransactionImpl?,
        private val writableFields: Map<String, Set<String>>,
        private val undeclaredFields: Map<String, Map<String, ValueType>>,
        creation: HistoricalCreation?,
        private val afterNativeWrite: () -> Unit,
        private val managedFields: Map<String, Map<String, MigrationIntermediateScalar<*>?>>,
        private val operationLocalLink: RelationshipScope?,
        private val requiredFields: Map<String, Set<String>>,
    ) : Scope {
        private val allocation = creation?.Allocation(session, ::checkActive)
        private var operations: RelationshipOperations? = null
        private val native = session.activeTransaction
        private val id = native.id
        private val operation = checkNotNull(native.atomicOperation) { "No writable native transaction" }
        private val thread = Thread.currentThread()
        private var failure: Throwable? = null
        private var activeScript: MigrationScript? = null
        private val targets = mutableMapOf<String, MutableMap<String, ValueType>>()
        // Only ownership and shape are in memory. The actual values live on the native records.
        private val pending = mutableMapOf<RID, MutableMap<String, ValueType>>()
        // Track only unresolved violations, not every row touched by a backfill.
        private val undefinedRequired = mutableMapOf<RID, MutableSet<String>>()

        fun invalidate(cause: Throwable): Throwable = failure ?: cause.also { failure = it }

        fun execute(script: MigrationScript) {
            activeScript = script
            try {
                script.body(this)
            } finally {
                activeScript = null
            }
        }

        fun finishRelationships() {
            if (operations != null || operationLocalLink?.requiresFinish == true) {
                withRelationship { operationLocalOperations().finish() }
            }
        }

        private fun relationshipVertex(handle: MigrationRow): VertexEntityImpl {
            require(handle is NativeRow) { "Relationship endpoint belongs to another script attempt" }
            return handle.vertexFor(this)
        }

        private inline fun <T> withRelationship(operation: () -> T): T {
            check(executingRun.get() === this) { "Only the executing run can access historical relationships" }
            try {
                checkActive()
                return operation().also { checkActive() }
            } catch (failure: Throwable) {
                throw invalidate(failure)
            }
        }

        private fun operationLocalOperations(): RelationshipOperations =
            operations ?: checkNotNull(operationLocalLink) { "No operation-local relationship in this attempt" }
                .open(session).also { operations = it }

        fun checkActive() {
            check(failure == null) { "Historical script run failed" }
            val inactiveMessage = "Historical script transaction is no longer active"
            check(Thread.currentThread() === thread) { inactiveMessage }
            val reason = when {
                session.isClosed ||
                    session.activeTransactionOrNull !== native || native.id != id || native.status != TXSTATUS.BEGUN ||
                    native.atomicOperation !== operation || session.effectiveReadAtomicOperation !== operation -> inactiveMessage
                owner == null -> null
                owner.getStore().getCurrentTransaction() !== owner -> inactiveMessage
                // Session retrieval requires an active transaction.
                owner.isFinished -> "The transaction is finished"
                owner.activeYtdbSession() !== session -> inactiveMessage
                else -> null
            }
            if (reason != null) {
                val mismatch = IllegalStateException(reason)
                throw if (executingRun.get() === this) invalidate(mismatch) else mismatch
            }
            check(session.hooks.isEmpty()) { "Native record hooks can change historical rows" }
        }

        private inline fun <T> read(operation: () -> T): T {
            checkActive()
            return operation()
        }

        override fun rows(type: String, includeDescendants: Boolean): Scan = read {
            object : Scan {
                override fun count(): Int = read {
                    val cls = session.schema.getClass(type) ?: return@read 0
                    var count = 0
                    visit(cls, includeDescendants) { count++ }
                    count
                }

                override fun iterator(): Iterator<Row> {
                    checkActive()
                    val cls = session.schema.getClass(type)
                    val rows = if (cls == null) emptyList<EntityImpl>().iterator()
                        else pass(collections(cls, includeDescendants))
                    return object : Iterator<Row> {
                        override fun hasNext() = read { rows.hasNext() }
                        override fun next() = read { NativeRow(rows.next()) }
                    }
                }
            }
        }

        override fun create(type: String): Row {
            checkActive()
            check(executingRun.get() === this) { "Only the executing run can create historical rows" }
            try {
                val allocator = checkNotNull(allocation) { "No creation evidence: $type" }
                val row = allocator.create(type, ::inspectIdentities, afterNativeWrite)
                checkActive()
                return NativeRow(row)
            } catch (failure: Throwable) {
                throw invalidate(failure)
            }
        }

        private fun inspectIdentities(cls: SchemaClass, high: Long) {
            val seen = mutableSetOf<Long>()
            visit(cls, includeDescendants = false) { row ->
                val id = row.rawValue(LOCAL_ID)
                check(row.schemaClassName == cls.name && id is Long && id in 0..high && seen.add(id)) {
                    "Invalid stored identity or unsafe counter: ${cls.name}.$LOCAL_ID"
                }
            }
        }

        /**
         * Iterable has no close contract: first(), break and abandoned iterators must not keep an
         * engine cursor open. Page only physical positions and resolve each row in the caller's
         * transaction so interleaved writes remain visible. New RIDs are allocated downwards;
         * freeze the first pending RID per collection when this pass starts, not on first pull.
         */
        private fun pass(ids: IntArray): Iterator<EntityImpl> {
            val pending = if (native.recordOperationsCount == 0) null else Array(ids.size) { i ->
                val id = ids[i]
                if (id == SchemaShared.ABSTRACT_COLLECTION_ID) null
                else native.getNextRidInCollection(RecordId(id, Long.MIN_VALUE), 0)
            }
            return iterator {
                for ((i, id) in ids.withIndex()) {
                    if (id == SchemaShared.ABSTRACT_COLLECTION_ID) continue
                    // Native collection order is ascending RID: pending negative positions first.
                    var temporary = pending?.get(i)
                    while (temporary != null) {
                        yield(native.loadVertex(temporary) as EntityImpl)
                        temporary = native.getNextRidInCollection(temporary, 0)
                    }
                    if (SchemaShared.isProvisionalCollectionId(id)) continue
                    var page = session.storage.ceilingPhysicalPositions(session, id, PhysicalPosition(0L), SCAN_PAGE_SIZE)
                    while (page.isNotEmpty()) {
                        for (position in page) {
                            val rid = RecordId(id, position.collectionPosition)
                            val row = native.loadVertexOrNull(rid) ?: continue
                            yield(row as EntityImpl)
                        }
                        page = session.storage.higherPhysicalPositions(session, id, page.last(), SCAN_PAGE_SIZE)
                    }
                }
            }
        }

        private fun collections(cls: SchemaClass, includeDescendants: Boolean): IntArray {
            val type = cls.name
            val classId = cls.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)?.toIntOrNull()
            check(cls is SchemaClassInternal && cls.isVertexType && classId != null && classId >= 0) {
                "Not a historical DNQ vertex class: $type"
            }
            check(cls.isAbstract || cls.collectionIds.any { it != SchemaShared.ABSTRACT_COLLECTION_ID }) {
                "No collections for $type"
            }
            return if (includeDescendants) cls.polymorphicCollectionIds else cls.collectionIds
        }

        private inline fun visit(cls: SchemaClass, includeDescendants: Boolean, action: (EntityImpl) -> Unit) {
            for (id in collections(cls, includeDescendants)) {
                if (id == SchemaShared.ABSTRACT_COLLECTION_ID) continue
                RecordIteratorCollection<EntityImpl>(session, id, true).use { cursor ->
                    while (cursor.hasNext()) action(cursor.next())
                }
            }
        }

        fun preflight(requested: Map<String, Map<String, ValueType>>) {
            checkActive()
            for ((type, fields) in requested) {
                val root = storedClass(type)
                require(root.name == type) { "Ambiguous target class: $type" }
                for (cls in sequenceOf(root) + root.allSubclasses.asSequence()) {
                    val effective = targets.getOrPut(cls.name) { mutableMapOf() }
                    for ((name, shape) in fields) {
                        val previous = effective.put(name, shape)
                        require(previous == null || previous == shape) { "Conflicting targets: ${cls.name}.$name" }
                    }
                }
            }
            validateTargets(final = false)
        }

        fun complete() {
            checkActive()
            check(pending.isEmpty()) { "Unresolved temporary value: ${pending.values.first().keys.first()}" }
            check(undefinedRequired.isEmpty()) {
                val (id, fields) = undefinedRequired.entries.first()
                val row = native.loadVertex(id) as VertexEntityImpl
                "Required scalar ${row.schemaClassName}.${fields.first()} missing or empty at $id"
            }
            validateTargets(final = true)
            checkActive()
        }

        private fun validateTargets(final: Boolean) {
            for ((type, fields) in targets) {
                val cls = storedClass(type)
                val names = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
                val mandatory = mutableMapOf<String, Boolean>()
                val notNull = mutableSetOf<String>()
                val declared = mutableSetOf<String>()
                for ((name, shape) in fields) {
                    require(isApplicationName(name) && !name.equals(LOCAL_ID, true) && names.put(name, name) == null) {
                        "Invalid target: $type.$name"
                    }
                    scalarType(shape.scalar)
                    names[blobHashProperty(name)] = name
                    names[blobSizeProperty(name)] = name
                }
                for (owner in sequenceOf(cls) + cls.allSuperClasses.asSequence()) {
                    for (property in owner.declaredProperties) {
                        val key = property.name
                        require(!reserved(key)) { "Declared temporary storage: $type.$key" }
                        val name = names[key] ?: continue
                        val shape = fields.getValue(name)
                        val nativeType = scalarType(shape.scalar)
                        require(property.matches(name, nativeType, shape.set)) {
                            "Unsupported permanent type change: $type.$name from ${property.type} to " +
                                if (shape.set) "EMBEDDEDSET<$nativeType>" else "$nativeType"
                        }
                        require(!property.isReadonly && property.min == null && property.max == null &&
                            property.regexp == null && property.defaultValue == null) {
                            "Unsupported constraints: $type.$name"
                        }
                        declared += name
                        if (final && property.isMandatory) mandatory[name] = false
                        if (property.isNotNull) notNull += name
                    }
                    for (index in (owner as SchemaClassInternal).classIndexesInternal) {
                        require(index.definition.fieldsToIndex.all { applicationName.matches(it) && it !in names }) {
                            "Unsupported index in target scope: ${index.name}"
                        }
                    }
                }
                visit(cls, includeDescendants = false) { row ->
                    check(row.schemaClassName == type) { "Unexpected collection member: $type" }
                    for ((key, entry) in row.rawEntries) {
                        if (!entry.exists()) continue
                        check(!reserved(key)) { "Occupied temporary storage: $type.$key" }
                        val name = names[key] ?: continue
                        require(key == name) { "Protected or ambiguous storage: $type.$key" }
                        if (mandatory.isNotEmpty()) mandatory.replace(name, true)
                        val value = entry.value
                        if (value == null) {
                            check(!final || name !in notNull) { "Null target: $type.$name" }
                        } else {
                            val shape = fields.getValue(name)
                            if (final || name in declared) checkStored("$type.$name", shape, entry)
                            else requireOrdinary("$type.$name", value)
                            if (final && name !in declared && value is EmbeddedSet<*> && value.isEmpty()) {
                                check(undeclaredFields[type]?.get(name) == shape) {
                                    "Unproven empty set type: $type.$name"
                                }
                            }
                        }
                    }
                    // Reuse the flags for the next row instead of scanning its entries once per required name.
                    for (field in mandatory) {
                        check(field.value) { "Missing mandatory target: $type.${field.key}" }
                        field.setValue(false)
                    }
                }
            }
        }

        private fun storedClass(type: String): SchemaClass =
            checkNotNull(session.schema.getClass(type)) { "Unknown historical class: $type" }

        private fun SchemaProperty.matches(name: String, nativeType: PropertyType, set: Boolean): Boolean =
            this.name == name && if (set) {
                type == PropertyType.EMBEDDEDSET && linkedType == nativeType && linkedClass == null
            } else type == nativeType

        private inner class NativeRow(private val row: EntityImpl) : Row {
            private val run get() = this@Run

            override fun linkedRow(link: MigrationHistoricalDirectedLink): Row? =
                linkedRowLocal(link.owner, link.name, link.target, null)

            override fun linkedRow(link: MigrationLink<MigrationLink.Kind.One>): Row? =
                linkedRowLocal(link.owner, link.name, link.target, link.definition)

            private fun linkedRowLocal(owner: String, name: String, targetType: String, definition: ScriptRelationship?): Row? =
                withRelationship {
                    val source = vertex()
                    operationLocalOperations().linkedRow(owner, name, targetType, source, definition)?.let(::NativeRow)
                }

            override fun setLink(link: MigrationHistoricalDirectedLink, target: MigrationRow?) =
                setLinkLocal(link.owner, link.name, link.target, target, null)

            override fun setLink(link: MigrationLink<MigrationLink.Kind.One>, target: MigrationRow?) =
                setLinkLocal(link.owner, link.name, link.target, target, link.definition)

            private fun setLinkLocal(
                owner: String, name: String, targetType: String, target: MigrationRow?, definition: ScriptRelationship?,
            ) = withRelationship {
                val source = vertex()
                val destination = target?.let { relationshipVertex(it) }
                operationLocalOperations().setLink(owner, name, targetType, source, destination, definition)
            }

            override fun linkedRows(link: MigrationLinkCollection): List<Row> =
                linkedRowsLocal(link.owner, link.name, link.target, null)

            override fun linkedRows(link: MigrationLink<MigrationLink.Kind.Many>): List<Row> =
                linkedRowsLocal(link.owner, link.name, link.target, link.definition)

            private fun linkedRowsLocal(owner: String, name: String, targetType: String, definition: ScriptRelationship?): List<Row> =
                withRelationship {
                    val source = vertex()
                    operationLocalOperations().linkedRows(owner, name, targetType, source, definition).map(::NativeRow)
                }

            override fun addLink(link: MigrationLinkCollection, target: MigrationRow) =
                changeCollectionLocal(link.owner, link.name, link.target, target, null, add = true)

            override fun addLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow) =
                changeCollectionLocal(link.owner, link.name, link.target, target, link.definition, add = true)

            override fun removeLink(link: MigrationLinkCollection, target: MigrationRow) =
                changeCollectionLocal(link.owner, link.name, link.target, target, null, add = false)

            override fun removeLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow) =
                changeCollectionLocal(link.owner, link.name, link.target, target, link.definition, add = false)

            private fun changeCollectionLocal(
                owner: String, name: String, targetType: String, target: MigrationRow, definition: ScriptRelationship?, add: Boolean,
            ) = withRelationship {
                val source = vertex()
                val destination = relationshipVertex(target)
                val operations = operationLocalOperations()
                if (add) operations.addLink(owner, name, targetType, source, destination, definition)
                else operations.removeLink(owner, name, targetType, source, destination, definition)
            }

            fun vertexFor(attempt: Run): VertexEntityImpl {
                require(attempt === run) { "Relationship endpoint belongs to another script attempt" }
                return vertex()
            }

            private fun vertex() = checkNotNull(row as? VertexEntityImpl) { "Relationship endpoint is not a vertex" }

            override val localId: Long get() = read {
                row.rawValue(LOCAL_ID) as? Long ?: error("No stored DNQ local identity")
            }

            // Staged values are always non-null: clearing a field retires its temporary slot.
            private fun stagedValue(name: String): Any? {
                // A reference retained from a successful run can still read in this transaction.
                val owner = executingRun.get()?.takeIf {
                    it.session === session && it.native === native && it.id == id && it.operation === operation
                } ?: this@Run
                check(owner.failure == null) { "Historical script run failed" }
                val shape = owner.pending[row.identity]?.get(name)
                val slot = TEMP + name
                if (shape == null) {
                    check(!row.hasProperty(slot)) { "Unowned temporary value: $name" }
                    return null
                }
                return checkNotNull(row.rawValue(slot)) { "Missing temporary value: $name" }
            }

            private fun visible(name: String) = !reserved(name) && !EntityImpl.isSystemProperty(name)

            private fun logicalValue(name: String): Any? =
                if (visible(name)) stagedValue(name) ?: row.rawValue(name) else null

            override fun has(name: String) = read {
                requireOrdinaryAccess(name)
                visible(name) && (stagedValue(name) != null || row.hasProperty(name))
            }
            override fun text(name: String): String? = value(name, String::class)

            override fun requireText(name: String): String {
                check(executingRun.get() === this@Run) { "Only the executing run can require input through this row" }
                return text(name) ?: throw invalidate(IllegalStateException("Missing required text: ${row.schemaClassName}.$name"))
            }

            override fun writeText(name: String, value: String?) = writeValue(name, String::class, value)

            override fun <T : Any> value(name: String, type: KClass<T>): T? = read {
                requireOrdinaryAccess(name)
                scalarType(type)
                checkedValue(name, type, logicalValue(name))
            }

            override fun <T : Any> requireIntermediate(field: MigrationIntermediateScalar<T>): T =
                intermediate(field, activeScript?.consumes) {
                    val value = checkNotNull(row.rawValue(field.name)) {
                        "Missing required intermediate scalar: ${field.owner}.${field.name}"
                    }
                    checkStored(field.name, ValueType(field.type), value, row.getPropertyTypeInternal(field.name)?.publicPropertyType)
                    field.type.javaObjectType.cast(value)
                }

            override fun <T : Any> writeIntermediate(field: MigrationIntermediateScalar<T>, value: T) =
                intermediate(field, activeScript?.produces) {
                    writeScalar(field.name, field.type, value, intermediate = true)
                }

            private inline fun <T> intermediate(
                field: MigrationIntermediateScalar<*>,
                allowed: MigrationIntermediateScalar<*>?,
                operation: () -> T,
            ): T {
                check(executingRun.get() === this@Run) { "Only the executing run can access intermediate scalars" }
                try {
                    checkActive()
                    val fields = row.schemaClassName?.let { managedFields[it] }
                    require(field == allowed && fields?.get(field.name.lowercase()) == field) {
                        "Not a declared intermediate scalar for this script and row: ${field.owner}.${field.name}"
                    }
                    return operation()
                } catch (failure: Throwable) {
                    throw invalidate(failure)
                }
            }

            private fun requireOrdinaryAccess(name: String) {
                if (managedFields.isEmpty()) return
                val owner = row.schemaClassName ?: return
                val fields = managedFields[owner] ?: return
                if (name.lowercase() in fields) {
                    throw invalidate(IllegalArgumentException("Use declared intermediate scalar access: $owner.$name"))
                }
            }

            override fun <T : Any> values(name: String, type: KClass<T>): Set<T> = read {
                requireOrdinaryAccess(name)
                val nativeType = scalarType(type)
                val stored = logicalValue(name)
                val values = snapshot(name, type, stored)
                if (stored != null && values.isEmpty()) {
                    val storedType = checkNotNull(row.schemaClassName)
                    val cls = storedClass(storedType)
                    val declarations = declarations(cls, name).toList()
                    val compatible = if (declarations.isNotEmpty()) {
                        declarations.all { it.matches(name, nativeType, set = true) }
                    } else {
                        val supplied = undeclaredFields[storedType]?.get(name)?.takeIf { it.set }
                        supplied == null || supplied.scalar == type
                    }
                    require(compatible) {
                        "No compatible storage type: ${cls.name}.$name"
                    }
                }
                values
            }

            override fun writeValue(name: String, type: KClass<*>, value: Any?) =
                writeScalar(name, type, value, intermediate = false)

            private fun writeScalar(name: String, type: KClass<*>, value: Any?, intermediate: Boolean) {
                requireWritable(name, intermediate)
                val shape = ValueType(type)
                val slot = if (intermediate) {
                    // The exact destination declaration was resolved before scripts began.
                    checkedValue(name, type, row.rawValue(name))
                    name
                } else destination(name, shape)
                val next = writableValue(name, type, value)
                if (next == null) clear(name)
                else change(name, slot, shape) { row.setProperty(slot, next, scalarType(type)) }

                // The migration author owns backfill coverage of untouched rows.
                // A later script may repair a null or empty write before completion.
                if (requiredFields.isEmpty()) return
                if (isEmptyPrimitiveProperty(next)) {
                    val typeName = checkNotNull(row.schemaClassName)
                    if (requiredFields[typeName]?.contains(name) == true) {
                        undefinedRequired.getOrPut(row.identity) { mutableSetOf() }.add(name)
                    }
                } else if (undefinedRequired.isNotEmpty()) {
                    val fields = undefinedRequired[row.identity] ?: return
                    if (fields.remove(name) && fields.isEmpty()) undefinedRequired.remove(row.identity)
                }
            }

            override fun writeValues(name: String, type: KClass<*>, values: Set<*>?) {
                requireWritable(name)
                val shape = ValueType(type, set = true)
                val next = values.orEmpty().mapTo(linkedSetOf()) { requireNotNull(writableValue(name, type, it)) }
                // Iterating a caller-supplied set can itself run script code.
                checkActive()
                val slot = destination(name, shape)
                if (next.isEmpty()) return clear(name)
                change(name, slot, shape) { row.newEmbeddedSet<Any>(slot, scalarType(type)).addAll(next) }
            }

            private fun clear(name: String) = mutate {
                if (row.hasProperty(name)) remove(name)
                retire(name)
            }

            private fun retire(name: String) {
                val fields = pending[row.identity] ?: return
                if (fields.remove(name) == null) return
                remove(TEMP + name)
                if (fields.isEmpty()) pending.remove(row.identity)
            }

            private fun remove(slot: String) {
                row.removeProperty<Any?>(slot)
                afterNativeWrite()
                checkActive()
            }

            override fun addMember(name: String, type: KClass<*>, value: Any): Boolean =
                editMember(name, type, value, add = true)

            override fun removeMember(name: String, type: KClass<*>, value: Any): Boolean =
                editMember(name, type, value, add = false)

            private fun editMember(name: String, type: KClass<*>, value: Any, add: Boolean): Boolean {
                requireWritable(name)
                val shape = ValueType(type, set = true)
                val slot = destination(name, shape)
                val item = checkNotNull(writableValue(name, type, value))
                val current = values(name, type)
                if ((item in current) == add) return false
                if (!add && current.size == 1 && slot != name) {
                    clear(name)
                    return true
                }
                change(name, slot, shape) {
                    val stored = row.getEmbeddedSet<Any>(slot)
                    if (add) (stored ?: row.newEmbeddedSet(slot, scalarType(type))).add(item)
                    else checkNotNull(stored).remove(item)
                }
                return true
            }

            private fun <T : Any> snapshot(name: String, type: KClass<T>, stored: Any?): Set<T> {
                if (stored == null) return emptySet()
                require(stored is EmbeddedSet<*>) { "Not a stored scalar set: $name" }
                return stored.mapTo(linkedSetOf()) { member(name, type, it) }
            }

            private fun requireWritable(name: String, intermediate: Boolean = false) {
                checkActive()
                check(executingRun.get() === this@Run) { "Only the executing run can write through this row" }
                if (!intermediate) requireOrdinaryAccess(name)
                val type = checkNotNull(row.schemaClassName)
                val unapproved = "Not an approved application field: $type.$name"
                if (name.equals(LOCAL_ID, ignoreCase = true)) {
                    throw invalidate(IllegalArgumentException(unapproved))
                }
                require(writableFields[type]?.contains(name) == true && isApplicationName(name) &&
                    !row.hasProperty(blobHashProperty(name)) && !row.hasProperty(blobSizeProperty(name))
                ) { unapproved }
            }

            private fun destination(name: String, shape: ValueType): String {
                val type = checkNotNull(row.schemaClassName)
                val nativeType = scalarType(shape.scalar)
                val cls = storedClass(type)
                val declarations = declarations(cls, name).toList()
                val target = targets[type]?.get(name)
                val ordinary = row.rawValue(name)
                if (target == null) {
                    val compatible = if (declarations.isEmpty()) {
                        !cls.isStrictMode && undeclaredFields[type]?.get(name) == shape
                    } else declarations.all { it.matches(name, nativeType, shape.set) }
                    require(compatible) { "No compatible storage type: $type.$name" }
                    if (shape.set && ordinary != null) {
                        require(ordinary is EmbeddedSet<*>) { "Not a stored scalar set: $name" }
                        ordinary.forEach { member(name, shape.scalar, it) }
                    } else checkedValue(name, shape.scalar, ordinary)
                    return name
                }

                stagedValue(name)
                if (declarations.isEmpty()) {
                    require(!cls.isStrictMode) { "Strict class: $type" }
                    if (ordinary != null) requireOrdinary(name, ordinary)
                    return name
                }
                require(declarations.all { it.matches(name, scalarType(target.scalar), target.set) }) {
                    "Changed storage type: $type.$name"
                }
                if (target == shape) return name
                val slot = TEMP + name
                require(!cls.isStrictMode && declarations(cls, slot).none()) { "Unsafe temporary field: $type.$name" }
                return slot
            }

            private inline fun change(name: String, slot: String, shape: ValueType, edit: () -> Unit) =
                mutate {
                    edit()
                    if (slot != name) pending.getOrPut(row.identity) { mutableMapOf() }[name] = shape
                    afterNativeWrite()
                    checkActive()
                    if (slot == name) retire(name)
                }

            private inline fun mutate(edit: () -> Unit) {
                checkActive()
                try {
                    edit()
                } catch (failure: Throwable) {
                    throw invalidate(failure)
                }
            }
        }
    }

    companion object {
        private val executingRun = ThreadLocal<Run>()
        private const val TEMP = "_dnqTemp_"
        private const val SCAN_PAGE_SIZE = 64

        private fun reserved(name: String) =
            name.startsWith(TEMP, true) || name.startsWith("_$TEMP", true)

        private fun declarations(cls: SchemaClass, name: String): Sequence<SchemaProperty> =
            (sequenceOf(cls) + cls.allSuperClasses.asSequence())
                .flatMap { it.declaredProperties.asSequence() }
                .filter { it.name.equals(name, ignoreCase = true) }

        private fun checkStored(name: String, shape: ValueType, entry: EntityEntry) =
            checkStored(name, shape, entry.value, entry.type?.publicPropertyType)

        private fun checkStored(name: String, shape: ValueType, value: Any?, type: PropertyType?) {
            val kind = if (shape.set) PropertyType.EMBEDDEDSET else scalarType(shape.scalar)
            check(type == kind) { "Wrong stored type: $name, expected $kind" }
            if (shape.set) {
                check(value is EmbeddedSet<*> && value.all { it?.javaClass == shape.scalar.javaObjectType }) {
                    "Wrong stored set type: $name"
                }
            } else check(value?.javaClass == shape.scalar.javaObjectType) { "Wrong stored scalar type: $name" }
        }

        private fun requireOrdinary(name: String, value: Any) {
            if (value is EmbeddedSet<*>) {
                if (value.isEmpty()) return
                val first = requireNotNull(value.first()) { "Null scalar set member: $name" }
                scalarType(first::class)
                require(value.all { it?.javaClass == first.javaClass }) { "Mixed scalar set: $name" }
            } else scalarType(value::class)
        }

        private val applicationName = Regex("[A-Za-z][A-Za-z0-9_]*")
        private val scalarTypes = mapOf(
            Boolean::class to PropertyType.BOOLEAN, String::class to PropertyType.STRING,
            Byte::class to PropertyType.BYTE, Short::class to PropertyType.SHORT, Int::class to PropertyType.INTEGER,
            Long::class to PropertyType.LONG, Float::class to PropertyType.FLOAT, Double::class to PropertyType.DOUBLE,
        )

        private fun scalarType(type: KClass<*>): PropertyType =
            requireNotNull(scalarTypes[type]) { "Unsupported ordinary scalar type: $type" }

        fun validateIntermediateScalar(field: MigrationIntermediateScalar<*>) {
            require(field.owner.isNotBlank() && isApplicationName(field.name) && !field.name.equals(LOCAL_ID, true)) {
                "Invalid intermediate scalar: ${field.owner}.${field.name}"
            }
            scalarType(field.type)
        }

        private fun <T : Any> checkedValue(name: String, type: KClass<T>, value: Any?): T? {
            if (value == null) return null
            require(value.javaClass == type.javaObjectType) { "Wrong scalar type: $name" }
            return type.javaObjectType.cast(value)
        }

        private fun <T : Any> writableValue(name: String, type: KClass<T>, value: Any?): T? {
            val exact = checkedValue(name, type, value)
            require(when (exact) {
                is String -> Charsets.UTF_8.newEncoder().canEncode(exact)
                is Float -> exact.toRawBits() == exact.toBits()
                is Double -> exact.toRawBits() == exact.toBits()
                else -> true
            }) { "Value cannot be stored exactly: $name" }
            return exact
        }

        private fun <T : Any> member(name: String, type: KClass<T>, value: Any?): T =
            requireNotNull(checkedValue(name, type, value)) { "Null scalar set member: $name" }

        private fun isApplicationName(name: String): Boolean {
            val lower = name.lowercase()
            return applicationName.matches(name) &&
                !lower.startsWith("out_") && !lower.startsWith("in_") &&
                IGNORED_SUFFIXES.none { lower.endsWith(it.lowercase()) }
        }

        // Unlike getPropertyAndType, this exact lookup leaves linked values as stored RIDs.
        private fun EntityImpl.rawValue(name: String): Any? = getPropertyInternal<Any>(name, false)
    }
}

