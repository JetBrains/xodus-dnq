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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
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
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction.TXSTATUS
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import kotlinx.dnq.util.ExistingRelationshipMove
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
            managedFields = emptyMap(), relationship = null, historicalLink = null, preparedLinkScope = false,
            operationLocalLink = null,
        ) { script -> script(this) }
    }

    fun run(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        scripts: List<MigrationScript>,
        managedFields: Map<String, Set<String>>,
        relationship: ExistingRelationshipMove.Installed?,
        historicalLink: MigrationHistoricalDirectedLink?,
        preparedLinkScope: Boolean,
        operationLocalLink: ExistingRelationshipMove.OperationLocalScope?,
        reportFailure: (position: Int) -> Unit,
    ) = run(
        session, writableFields, scripts, reportFailure, null, managedFields, relationship, historicalLink,
        preparedLinkScope, operationLocalLink,
    ) { script -> execute(script) }

    private inline fun <S> run(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        scripts: List<S>,
        reportFailure: (position: Int) -> Unit,
        owner: YTDBStoreTransactionImpl?,
        managedFields: Map<String, Set<String>>,
        relationship: ExistingRelationshipMove.Installed?,
        historicalLink: MigrationHistoricalDirectedLink?,
        preparedLinkScope: Boolean,
        operationLocalLink: ExistingRelationshipMove.OperationLocalScope?,
        invoke: Run.(S) -> Unit,
    ): ExistingRelationshipMove.Outcome? {
        if (scripts.isEmpty() && targets.isEmpty()) return null
        check(executingRun.get() == null) { "Historical script runs cannot overlap on one thread" }
        val run = Run(
            session, owner, writableFields.mapValues { it.value.toSet() }, undeclaredFields,
            creation, afterNativeWrite, managedFields, relationship, historicalLink, preparedLinkScope, operationLocalLink,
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
            return run.relationshipOutcome()
        } catch (failure: Throwable) {
            // A preflight or completion error is not a failure of an individual script.
            throw run.invalidate(failure)
        } finally {
            executingRun.remove()
        }
    }

    private class Run(
        private val session: DatabaseSessionEmbedded,
        private val owner: YTDBStoreTransactionImpl?,
        private val writableFields: Map<String, Set<String>>,
        private val undeclaredFields: Map<String, Map<String, ValueType>>,
        creation: HistoricalCreation?,
        private val afterNativeWrite: () -> Unit,
        private val managedFields: Map<String, Set<String>>,
        private val relationship: ExistingRelationshipMove.Installed?,
        private val historicalLink: MigrationHistoricalDirectedLink?,
        private val preparedLinkScope: Boolean,
        private val operationLocalLink: ExistingRelationshipMove.OperationLocalScope?,
    ) : Scope {
        private val allocation = creation?.Allocation(session, ::checkActive)
        private var relationshipOperations: ExistingRelationshipMove.Operations? = null
        private var operationLocalOperations: ExistingRelationshipMove.OperationLocalAccess? = null
        private val native = session.activeTransaction
        private val id = native.id
        private val operation = checkNotNull(native.atomicOperation) { "No writable native transaction" }
        private val thread = Thread.currentThread()
        private var failure: Throwable? = null
        private var activeScript: MigrationScript? = null
        private var preparedBatchSubmitted = false
        private val targets = mutableMapOf<String, MutableMap<String, ValueType>>()
        // Only ownership and shape are in memory. The actual values live on the native records.
        private val pending = mutableMapOf<RID, MutableMap<String, ValueType>>()

        fun invalidate(cause: Throwable): Throwable = failure ?: cause.also { failure = it }

        fun execute(script: MigrationScript) {
            activeScript = script
            try {
                script.body(this)
                check(!script.preparesOptionalDirectedLink || preparedBatchSubmitted) {
                    "Optional link preparation script ${script.id} did not submit its assignment batch"
                }
            } finally {
                activeScript = null
            }
        }

        override fun assignPreparedLink(
            link: MigrationHistoricalDirectedLink,
            assignments: List<Pair<MigrationRow, MigrationRow>>,
        ) = withRelationship {
            val script = activeScript
            require(script?.preparesOptionalDirectedLink == true && script.historicalLink == link) {
                "No preparation grant for ${link.owner}.${link.name} in this script"
            }
            check(!preparedBatchSubmitted) { "A prepared link accepts only one assignment batch" }
            preparedBatchSubmitted = true
            val endpoints = assignments.map { (source, target) ->
                val from = relationshipVertex(source)
                val destination = relationshipVertex(target)
                require(from.schemaClassName == link.owner && destination.schemaClassName == link.target) {
                    "Wrong assignment endpoint types for ${link.owner}.${link.name} -> ${link.target}"
                }
                from to destination
            }
            // A script-supplied list can run code while being traversed.
            checkActive()
            relationshipOperations().assignPreparedLink(link.name, endpoints)
        }

        fun relationshipOutcome(): ExistingRelationshipMove.Outcome? {
            val local = operationLocalOperations
            if (local != null) return withRelationship { local.finish() }
            // An empty loop can skip every first-use write. Never mark such a catalog complete.
            check(operationLocalLink?.hasAbsent != true) { "Scripts did not create missing relationship storage" }
            return relationshipOperations?.outcome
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

        private fun relationshipOperations(): ExistingRelationshipMove.Operations {
            check(operationLocalOperations == null) { "Cannot mix operation-local and legacy relationship access" }
            return relationshipOperations ?: checkNotNull(relationship) { "No bound existing relationship for this script attempt" }
                .open(session).also { relationshipOperations = it }
        }

        private fun operationLocalOperations(): ExistingRelationshipMove.OperationLocalAccess {
            check(relationshipOperations == null) { "Cannot mix operation-local and legacy relationship access" }
            return operationLocalOperations ?: checkNotNull(operationLocalLink) { "No operation-local relationship in this attempt" }
                .open(session).also { operationLocalOperations = it }
        }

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
                override fun count() = pass(type, includeDescendants).size
                override fun iterator(): Iterator<Row> {
                    val rows = pass(type, includeDescendants).iterator()
                    return object : Iterator<Row> {
                        override fun hasNext() = read { rows.hasNext() }
                        override fun next() = read { rows.next() }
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
                val id = row.field(LOCAL_ID)?.value
                check(row.schemaClassName == cls.name && id is Long && id in 0..high && seen.add(id)) {
                    "Invalid stored identity or unsafe counter: ${cls.name}.$LOCAL_ID"
                }
            }
        }

        private fun pass(type: String, includeDescendants: Boolean): List<Row> = buildList {
            checkActive()
            val cls = session.schema.getClass(type) ?: return@buildList
            visit(cls, includeDescendants) { add(NativeRow(it)) }
        }

        private inline fun visit(cls: SchemaClass, includeDescendants: Boolean, action: (EntityImpl) -> Unit) {
            val type = cls.name
            val classId = cls.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)?.toIntOrNull()
            check(cls is SchemaClassInternal && cls.isVertexType && classId != null && classId >= 0) {
                "Not a historical DNQ vertex class: $type"
            }
            check(cls.isAbstract || cls.collectionIds.any { it != SchemaShared.ABSTRACT_COLLECTION_ID }) {
                "No collections for $type"
            }
            val ids = if (includeDescendants) cls.polymorphicCollectionIds else cls.collectionIds
            for (id in ids) {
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

            override fun linkedRow(name: String): Row? = related {
                linkedRow(vertex(), name)?.let(::NativeRow)
            }

            override fun linkedRow(link: MigrationHistoricalDirectedLink): Row? {
                if (operationLocalLink == null) return related(link) { linkedRow(vertex(), link.name)?.let(::NativeRow) }
                return withRelationship {
                    val source = operationLocalSource(link.owner, link.name)
                    operationLocalOperations().linkedRow(link.owner, link.name, link.target, source)?.let(::NativeRow)
                }
            }

            override fun setLink(link: MigrationHistoricalDirectedLink, target: MigrationRow) = withRelationship {
                val source = operationLocalSource(link.owner, link.name)
                val destination = operationLocalTarget(link.owner, link.name, link.target, target)
                operationLocalOperations().setLink(link.owner, link.name, link.target, source, destination)
            }

            private fun operationLocalSource(owner: String, name: String): VertexEntityImpl {
                val source = vertex()
                require(source.schemaClassName == owner) { "Wrong source type for $owner.$name" }
                return source
            }

            private fun operationLocalTarget(owner: String, name: String, targetType: String, target: MigrationRow): VertexEntityImpl {
                val destination = relationshipVertex(target)
                require(destination.schemaClassName == targetType) { "Wrong target type for $owner.$name" }
                return destination
            }

            override fun linkedRows(name: String): List<Row> = related {
                linkedRows(vertex(), name).map(::NativeRow)
            }

            override fun linkedRows(link: MigrationLinkCollection): List<Row> = withRelationship {
                val source = operationLocalSource(link.owner, link.name)
                operationLocalOperations().linkedRows(link.owner, link.name, link.target, source).map(::NativeRow)
            }

            override fun addLink(link: MigrationLinkCollection, target: MigrationRow) = withRelationship {
                val source = operationLocalSource(link.owner, link.name)
                val destination = operationLocalTarget(link.owner, link.name, link.target, target)
                operationLocalOperations().addLink(link.owner, link.name, link.target, source, destination)
            }

            override fun removeLink(link: MigrationLinkCollection, target: MigrationRow) = withRelationship {
                val source = operationLocalSource(link.owner, link.name)
                val destination = operationLocalTarget(link.owner, link.name, link.target, target)
                operationLocalOperations().removeLink(link.owner, link.name, link.target, source, destination)
            }

            override fun moveExistingLink(name: String, target: MigrationRow) = related {
                moveExistingLink(vertex(), name, relationshipVertex(target))
            }

            override fun moveExistingLink(link: MigrationHistoricalDirectedLink, target: MigrationRow) = related(link) {
                require(!preparedLinkScope) { "Moving assignments is not allowed in a prepared link scope" }
                val destination = relationshipVertex(target)
                require(destination.schemaClassName == link.target) { "Wrong target type for ${link.owner}.${link.name}" }
                moveExistingLink(vertex(), link.name, destination)
            }

            override fun addExistingLink(name: String, target: MigrationRow) = related {
                addExistingLink(vertex(), name, relationshipVertex(target))
            }

            override fun removeExistingLink(name: String, target: MigrationRow) = related {
                removeExistingLink(vertex(), name, relationshipVertex(target))
            }

            fun vertexFor(attempt: Run): VertexEntityImpl {
                require(attempt === run) { "Relationship endpoint belongs to another script attempt" }
                return vertex()
            }

            private fun vertex() = checkNotNull(row as? VertexEntityImpl) { "Relationship endpoint is not a vertex" }

            private inline fun <T> related(
                claim: MigrationHistoricalDirectedLink? = null,
                operation: ExistingRelationshipMove.Operations.() -> T,
            ): T = withRelationship {
                if (claim == null) {
                    require(historicalLink == null) { "Use the declared descriptor for historical relationship access" }
                } else {
                    require(claim == activeScript?.historicalLink && row.schemaClassName == claim.owner) {
                        "Not a declared historical relationship for this script and row: ${claim.owner}.${claim.name}"
                    }
                }
                relationshipOperations().operation()
            }

            override val localId: Long get() = read {
                row.field(LOCAL_ID)?.value as? Long ?: error("No stored DNQ local identity")
            }

            private fun logical(name: String): EntityEntry? {
                if (reserved(name)) return null
                // A reference retained from a successful run can still read in this transaction.
                val owner = executingRun.get()?.takeIf {
                    it.session === session && it.native === native && it.id == id && it.operation === operation
                } ?: this@Run
                check(owner.failure == null) { "Historical script run failed" }
                val shape = owner.pending[row.identity]?.get(name)
                val slot = TEMP + name
                if (shape == null) {
                    check(!row.rawContainsProperty(slot) || row.field(slot) == null) { "Unowned temporary value: $name" }
                    return row.field(name)
                }
                val entry = row.field(slot)
                check(entry?.value != null) { "Missing temporary value: $name" }
                return entry
            }

            override fun has(name: String) = read {
                requireOrdinaryAccess(name)
                logical(name) != null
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
                checkedValue(name, type, logical(name)?.value)
            }

            override fun <T : Any> requireIntermediate(field: MigrationIntermediateScalar<T>): T =
                intermediate(field, activeScript?.consumes) {
                    val entry = checkNotNull(row.field(field.name)?.takeIf { it.value != null }) {
                        "Missing required intermediate scalar: ${field.owner}.${field.name}"
                    }
                    checkStored(field.name, ValueType(field.type), entry)
                    field.type.javaObjectType.cast(entry.value)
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
                    require(field == allowed && row.schemaClassName == field.owner) {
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
                val fields = managedFields[owner.lowercase()] ?: return
                if (name.lowercase() in fields) {
                    throw invalidate(IllegalArgumentException("Use declared intermediate scalar access: $owner.$name"))
                }
            }

            override fun <T : Any> values(name: String, type: KClass<T>): Set<T> = read {
                requireOrdinaryAccess(name)
                val nativeType = scalarType(type)
                val stored = logical(name)?.value
                val values = snapshot(name, type, stored)
                if (stored != null && values.isEmpty()) {
                    val storedType = checkNotNull(row.schemaClassName)
                    val cls = storedClass(storedType)
                    val declarations = declarations(cls, name)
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
                val slot = destination(name, shape)
                val next = writableValue(name, type, value) ?: return clear(name)
                change(name, slot, shape, next) { row.setProperty(slot, next, scalarType(type)) }
            }

            override fun writeValues(name: String, type: KClass<*>, values: Set<*>?) {
                requireWritable(name)
                val shape = ValueType(type, set = true)
                val next = values.orEmpty().mapTo(linkedSetOf()) { requireNotNull(writableValue(name, type, it)) }
                // Iterating a caller-supplied set can itself run script code.
                checkActive()
                val slot = destination(name, shape)
                if (next.isEmpty()) return clear(name)
                change(name, slot, shape, next) { row.newEmbeddedSet<Any>(slot, scalarType(type)).addAll(next) }
            }

            private fun clear(name: String) = mutate {
                if (row.field(name) != null) remove(name)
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
                check(row.field(slot) == null) { "Native removal failed: ${row.schemaClassName}.$slot" }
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
                val next = if (add) current + item else current - item
                change(name, slot, shape, next) {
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
                    row.field(blobHashProperty(name)) == null && row.field(blobSizeProperty(name)) == null
                ) { unapproved }
            }

            private fun destination(name: String, shape: ValueType): String {
                val type = checkNotNull(row.schemaClassName)
                val nativeType = scalarType(shape.scalar)
                val cls = storedClass(type)
                val declarations = declarations(cls, name)
                val target = targets[type]?.get(name)
                val ordinary = row.field(name)?.value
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

                logical(name)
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
                require(!cls.isStrictMode && declarations(cls, slot).isEmpty()) { "Unsafe temporary field: $type.$name" }
                return slot
            }

            private fun declarations(cls: SchemaClass, name: String): List<SchemaProperty> =
                (sequenceOf(cls) + cls.allSuperClasses.asSequence())
                    .flatMap { it.declaredProperties.asSequence() }
                    .filter { it.name.equals(name, ignoreCase = true) }
                    .toList()

            private inline fun change(name: String, slot: String, shape: ValueType, expected: Any, edit: () -> Unit) =
                mutate {
                    edit()
                    if (slot != name) pending.getOrPut(row.identity) { mutableMapOf() }[name] = shape
                    afterNativeWrite()
                    checkActive()
                    val entry = checkNotNull(row.field(slot))
                    checkStored(name, shape, entry)
                    check(entry.value == expected) {
                        "Native write did not store the requested value: ${row.schemaClassName}.$name"
                    }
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

        private fun reserved(name: String) =
            name.startsWith(TEMP, true) || name.startsWith("_$TEMP", true)

        private fun checkStored(name: String, shape: ValueType, entry: EntityEntry) {
            val value = entry.value
            val kind = if (shape.set) PropertyType.EMBEDDEDSET else scalarType(shape.scalar)
            check(entry.type?.publicPropertyType == kind) { "Wrong stored type: $name, expected $kind" }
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

        private fun EntityImpl.field(name: String): EntityEntry? {
            if (name !in getPropertyNamesInternal(true, false)) return null
            return rawEntries.firstOrNull { it.key == name && it.value.exists() }?.value
                ?: error("Raw entry missing for present field: $name")
        }
    }
}
