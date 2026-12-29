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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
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
import kotlinx.dnq.XdEnumEntity
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipOperations
import kotlinx.dnq.util.RelationshipScope
import kotlin.reflect.KClass

/**
 * Runs trusted scripts with exclusive use of the caller's writable DNQ application transaction.
 * The application user must have full access to the native schema and rows.
 * The caller supplies approved fields by concrete class.
 */
internal class HistoricalScriptEngine {
    fun run(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        scripts: List<MigrationScript>,
        intermediates: List<MigrationIntermediateScalar<*>>,
        operationLocalLink: RelationshipScope?,
        requiredFields: Map<String, Set<String>>,
        retirement: MigrationRetirement? = null,
        reportFailure: (position: Int) -> Unit,
    ) {
        if (scripts.isEmpty() && operationLocalLink?.requiresFinish != true) return
        withRun(session, writableFields, intermediates, operationLocalLink, requiredFields, retirement = retirement) {
            executeScripts(scripts, reportFailure, ::execute)
            complete()
            finishRelationships()
        }
    }

    /** Borrows and scopes the real guarded row access, including for internal DISK fixtures. */
    fun withRun(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        intermediates: List<MigrationIntermediateScalar<*>> = emptyList(),
        operationLocalLink: RelationshipScope? = null,
        requiredFields: Map<String, Set<String>> = emptyMap(),
        owner: YTDBStoreTransactionImpl? = null,
        afterNativeWrite: (() -> Unit)? = null,
        retirement: MigrationRetirement? = null,
        body: Run.() -> Unit,
    ) {
        check(executingRun.get() == null) { "Historical script runs cannot overlap on one thread" }
        val run = Run(
            session, owner, writableFields.mapValues { it.value.toSet() }, afterNativeWrite,
            managedIntermediates(session, intermediates), operationLocalLink, requiredFields, retirement,
        )
        executingRun.set(run)
        try {
            run.checkActive()
            run.body()
            run.checkActive()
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

    class Run(
        private val session: DatabaseSessionEmbedded,
        private val owner: YTDBStoreTransactionImpl?,
        private val writableFields: Map<String, Set<String>>,
        private val afterNativeWrite: (() -> Unit)?,
        private val managedFields: Map<String, Map<String, MigrationIntermediateScalar<*>?>>,
        private val operationLocalLink: RelationshipScope?,
        private val requiredFields: Map<String, Set<String>>,
        private val retirement: MigrationRetirement?,
    ) : MigrationRows {
        private var operations: RelationshipOperations? = null
        private var creation: MigrationCreation? = null
        private val native = session.activeTransaction
        private val id = native.id
        private val operation = checkNotNull(native.atomicOperation) { "No writable native transaction" }
        private val thread = Thread.currentThread()
        private var failure: Throwable? = null
        private var activeScript: MigrationScript? = null
        // Track only unresolved violations, not every row touched by a backfill.
        private val undefinedRequired = mutableMapOf<RID, MutableSet<String>>()
        private var hasDeletions = false

        fun invalidate(cause: Throwable): Throwable = failure ?: cause.also { failure = it }

        fun <S> executeScripts(scripts: List<S>, reportFailure: (Int) -> Unit, invoke: (S) -> Unit) {
            scripts.forEachIndexed { index, script ->
                try {
                    checkActive()
                    invoke(script)
                    checkActive()
                } catch (failure: Throwable) {
                    val original = invalidate(failure)
                    try {
                        reportFailure(index + 1)
                    } finally {
                        throw original
                    }
                }
            }
        }

        fun execute(script: MigrationScript) {
            activeScript = script
            try {
                with(script) { migrate() }
            } finally {
                activeScript = null
            }
        }

        fun finishRelationships() {
            if (operations != null || operationLocalLink?.requiresFinish == true) {
                withRelationship {
                    operationLocalOperations().finish()
                    creation?.finish()
                }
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

        inline fun <T> read(operation: () -> T): T {
            checkActive()
            return operation()
        }

        override fun create(type: String): NativeRow {
            requireExecuting("Only the executing run can create migration rows")
            try {
                val allocator = creation ?: MigrationCreation(
                    session, checkNotNull(operationLocalLink), operationLocalOperations(), retirement,
                ).also { creation = it }
                val row = allocator.create(type)
                nativeWrite()
                return NativeRow(row)
            } catch (failure: Throwable) {
                throw invalidate(failure)
            }
        }

        override fun rows(type: String, includeDescendants: Boolean): Iterable<NativeRow> = read {
            Iterable {
                checkActive()
                val cls = session.schema.getClass(type)
                val rows = if (cls == null) emptyList<EntityImpl>().iterator()
                    else session.migrationRecords(collections(cls, includeDescendants)) { native.loadVertexOrNull(it) as EntityImpl? }
                object : Iterator<NativeRow> {
                    override fun hasNext() = read { rows.hasNext() }
                    override fun next() = read { NativeRow(rows.next()) }
                }
            }
        }

        fun requireExecuting(message: String) {
            checkActive()
            check(executingRun.get() === this) { message }
        }

        fun nativeWrite() {
            afterNativeWrite?.invoke()
            checkActive()
        }

        private fun collections(cls: SchemaClass, includeDescendants: Boolean): IntArray {
            val type = cls.name
            val classId = cls.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)?.toIntOrNull()
            check(cls is SchemaClassInternal && cls.isVertexType &&
                (classId != null && classId >= 0 || creation?.isTemporary(type) == true)) {
                "Not a historical DNQ vertex class: $type"
            }
            check(cls.isAbstract || cls.collectionIds.any { it != SchemaShared.ABSTRACT_COLLECTION_ID }) {
                "No collections for $type"
            }
            return if (includeDescendants) cls.polymorphicCollectionIds else cls.collectionIds
        }

        fun complete() {
            checkActive()
            creation?.checkCreated(requiredFields)
            check(undefinedRequired.isEmpty()) {
                val (id, fields) = undefinedRequired.entries.first()
                val row = native.loadVertex(id) as VertexEntityImpl
                "Required scalar ${row.schemaClassName}.${fields.first()} missing or empty at $id"
            }
        }

        private fun storedClass(type: String): SchemaClass =
            checkNotNull(session.schema.getClass(type)) { "Unknown historical class: $type" }

        inner class NativeRow(val row: EntityImpl) : MigrationRow {
            private val run get() = this@Run

            override fun delete() {
                val allocator = creation
                if (allocator == null || !allocator.isTemporary(checkNotNull(row.schemaClassName))) {
                    retire {
                        val target = vertex()
                        it.delete(session, target) { operationLocalOperations().beforeDelete(target) }
                    }
                } else {
                    requireExecuting("Only the executing run can delete temporary rows")
                    mutate {
                        allocator.deleteTemporary(vertex())
                        nativeWrite()
                    }
                }
                hasDeletions = true
                undefinedRequired.remove(row.identity)
            }

            override fun removeObsoleteValue(name: String) = retire {
                requireOrdinaryAccess(name)
                it.removeValue(session, vertex(), name)
            }

            private inline fun retire(action: (MigrationRetirement) -> Unit) {
                requireExecuting("Only the executing run can remove historical data")
                mutate {
                    action(checkNotNull(retirement) { "Explicit data removal requires MIGRATE_EXISTING" })
                    nativeWrite()
                }
            }

            override fun linkedRow(link: MigrationLink<MigrationLink.Kind.One>): NativeRow? = withRelationship {
                operationLocalOperations().linkedRow(link, vertex())?.let(::NativeRow)
            }

            override fun setLink(link: MigrationLink<MigrationLink.Kind.One>, target: MigrationRow?) = withRelationship {
                operationLocalOperations().setLink(link, vertex(), target?.let { relationshipVertex(it) })
            }

            override fun linkedRows(link: MigrationLink<MigrationLink.Kind.Many>): List<NativeRow> = withRelationship {
                operationLocalOperations().linkedRows(link, vertex()).map(::NativeRow)
            }

            override fun addLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow) = withRelationship {
                operationLocalOperations().addLink(link, vertex(), relationshipVertex(target))
            }

            override fun removeLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow) = withRelationship {
                operationLocalOperations().removeLink(link, vertex(), relationshipVertex(target))
            }

            fun vertexFor(attempt: Run): VertexEntityImpl {
                require(attempt === run) { "Relationship endpoint belongs to another script attempt" }
                return vertex()
            }

            private fun currentRow() {
                if (hasDeletions && native.loadVertexOrNull(row.identity) !== row) {
                    throw invalidate(IllegalStateException("Stale or deleted migration row at ${row.identity}"))
                }
            }

            private inline fun <T> readRow(operation: () -> T): T = read {
                currentRow()
                operation()
            }

            private fun vertex(): VertexEntityImpl =
                checkNotNull(row as? VertexEntityImpl) { "Relationship endpoint is not a vertex" }

            override val localId: Long get() = readRow {
                row.rawValue(LOCAL_ID) as? Long ?: error("No stored DNQ local identity")
            }

            private fun checkReadableSlot(name: String) {
                // A reference retained from a successful run can still read in this transaction.
                val owner = executingRun.get()?.takeIf {
                    it.session === session && it.native === native && it.id == id && it.operation === operation
                } ?: this@Run
                check(owner.failure == null) { "Historical script run failed" }
                check(!row.hasProperty(TEMP + name)) { "Unowned temporary value: $name" }
            }

            override fun has(name: String) = readRow {
                requireOrdinaryAccess(name)
                if (!visible(name)) return@readRow false
                checkReadableSlot(name)
                row.hasProperty(name)
            }
            override fun text(name: String): String? = value(name, String::class)

            override fun requireText(name: String): String = requireText(name) { text(name) }

            fun requireText(name: String, value: () -> String?): String {
                check(executingRun.get() === this@Run) { "Only the executing run can require input through this row" }
                return value() ?: throw invalidate(IllegalStateException("Missing required text: ${row.schemaClassName}.$name"))
            }

            override fun writeText(name: String, value: String?) = writeValue(name, String::class, value)

            override fun <T : Any> value(name: String, type: KClass<T>): T? = readRow {
                requireOrdinaryAccess(name)
                scalarType(type)
                if (!visible(name)) return@readRow null
                checkReadableSlot(name)
                checkedValue(name, type, row.rawValue(name))
            }

            override fun <T : Any> requireIntermediate(field: MigrationIntermediateScalar<T>): T =
                intermediate(field, activeScript?.consumes) {
                    val value = checkNotNull(row.rawValue(field.name)) {
                        "Missing required intermediate scalar: ${field.owner}.${field.name}"
                    }
                    checkStoredScalar(field.name, field.type, value, row.getPropertyTypeInternal(field.name)?.publicPropertyType)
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
                    currentRow()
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

            override fun writeValue(name: String, type: KClass<*>, value: Any?) =
                writeScalar(name, type, value, intermediate = false)

            private fun writeScalar(name: String, type: KClass<*>, value: Any?, intermediate: Boolean) {
                requireWritable(name, intermediate)
                val nativeType = scalarType(type)
                // Intermediate destinations were resolved before scripts began.
                if (!intermediate) requireDestination(name, nativeType)
                checkedValue(name, type, row.rawValue(name))
                val next = writableValue(name, type, value)
                mutate {
                    if (next == null) {
                        if (row.hasProperty(name)) remove(name)
                    } else {
                        row.setProperty(name, next, nativeType)
                        nativeWrite()
                    }
                }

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

            fun remove(name: String) {
                row.removeProperty<Any?>(name)
                nativeWrite()
            }

            fun requireWritable(name: String, intermediate: Boolean = false) {
                requireExecuting("Only the executing run can write through this row")
                if (!intermediate) requireOrdinaryAccess(name)
                val type = checkNotNull(row.schemaClassName)
                val unapproved = "Not an approved application field: $type.$name"
                if (name.equals(LOCAL_ID, ignoreCase = true)) {
                    throw invalidate(IllegalArgumentException(unapproved))
                }
                require(isApplicationName(name) && !row.hasProperty(blobHashProperty(name)) &&
                    !row.hasProperty(blobSizeProperty(name)) &&
                    (writableFields[type]?.contains(name) == true || creation?.isTemporary(type) == true ||
                        operations?.isCreated(vertex()) == true && retirement?.canPopulateObsolete(session, type, name) == true)
                ) { unapproved }
            }

            private fun requireDestination(name: String, nativeType: PropertyType) {
                val type = checkNotNull(row.schemaClassName)
                if (creation?.temporaryDestination(type, name, nativeType) == true) return
                val fields = declarations(storedClass(type), name).toList()
                require(fields.isNotEmpty() && fields.all { it.name == name && it.type == nativeType }) {
                    "No compatible storage type: $type.$name"
                }
            }

            inline fun mutate(edit: () -> Unit) {
                checkActive()
                currentRow()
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
        const val TEMP = "_dnqTemp_"

        fun reserved(name: String) =
            name.startsWith(TEMP, true) || name.startsWith("_$TEMP", true)

        fun visible(name: String) = !reserved(name) && !EntityImpl.isSystemProperty(name)

        fun declarations(cls: SchemaClass, name: String): Sequence<SchemaProperty> =
            (sequenceOf(cls) + cls.allSuperClasses.asSequence())
                .flatMap { it.declaredProperties.asSequence() }
                .filter { it.name.equals(name, ignoreCase = true) }

        fun checkStoredScalar(name: String, scalar: KClass<*>, value: Any?, type: PropertyType?) {
            val kind = scalarType(scalar)
            check(type == kind) { "Wrong stored type: $name, expected $kind" }
            check(value?.javaClass == scalar.javaObjectType) { "Wrong stored scalar type: $name" }
        }

        private val applicationName = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val scalarTypes = mapOf(
            Boolean::class to PropertyType.BOOLEAN, String::class to PropertyType.STRING,
            Byte::class to PropertyType.BYTE, Short::class to PropertyType.SHORT, Int::class to PropertyType.INTEGER,
            Long::class to PropertyType.LONG, Float::class to PropertyType.FLOAT, Double::class to PropertyType.DOUBLE,
        )

        fun scalarType(type: KClass<*>): PropertyType =
            requireNotNull(scalarTypes[type]) { "Unsupported ordinary scalar type: $type" }

        fun validateIntermediateScalar(field: MigrationIntermediateScalar<*>) {
            require(field.owner.isNotBlank() && isApplicationName(field.name) && !field.name.equals(LOCAL_ID, true)) {
                "Invalid intermediate scalar: ${field.owner}.${field.name}"
            }
            scalarType(field.type)
        }

        fun <T : Any> checkedValue(name: String, type: KClass<T>, value: Any?): T? {
            if (value == null) return null
            require(value.javaClass == type.javaObjectType) { "Wrong scalar type: $name" }
            return type.javaObjectType.cast(value)
        }

        fun <T : Any> writableValue(name: String, type: KClass<T>, value: Any?): T? {
            val exact = checkedValue(name, type, value)
            require(when (exact) {
                is String -> Charsets.UTF_8.newEncoder().canEncode(exact)
                is Float -> exact.toRawBits() == exact.toBits()
                is Double -> exact.toRawBits() == exact.toBits()
                else -> true
            }) { "Value cannot be stored exactly: $name" }
            return exact
        }

        fun isApplicationName(name: String): Boolean {
            return applicationName.matches(name) && visible(name) &&
                !name.equals(XdEnumEntity.ENUM_CONST_NAME_FIELD, true) &&
                !name.equals(CHILD_TO_PARENT_FIELD, true) && !name.equals(PARENT_TO_CHILD_FIELD, true) &&
                !name.startsWith("out_", true) && !name.startsWith("in_", true) &&
                IGNORED_SUFFIXES.none { name.endsWith(it, true) }
        }

        // Unlike getPropertyAndType, this exact lookup leaves linked values as stored RIDs.
        fun EntityImpl.rawValue(name: String): Any? = getPropertyInternal<Any>(name, false)
    }
}

private const val SCAN_PAGE_SIZE = 64

/**
 * Page positions rather than retaining a complete extent or an open cursor across edits.
 * Freeze the first pending RID per collection when this pass starts. New RIDs are allocated
 * downwards; subsequent reads see updates and skip records already deleted by the writer.
 */
internal fun <T : Any> DatabaseSessionEmbedded.migrationRecords(
    ids: IntArray, load: (RID) -> T?,
): Iterator<T> {
    val session = this
    val tx = activeTransaction
    val pending = if (tx.recordOperationsCount == 0) null else Array(ids.size) { i ->
        val id = ids[i]
        if (id == SchemaShared.ABSTRACT_COLLECTION_ID) null
        else tx.getNextRidInCollection(RecordId(id, Long.MIN_VALUE), 0)
    }
    return iterator {
        for ((i, id) in ids.withIndex()) {
            if (id == SchemaShared.ABSTRACT_COLLECTION_ID) continue
            var temporary = pending?.get(i)
            while (temporary != null) {
                val current = temporary
                temporary = tx.getNextRidInCollection(current, 0)
                load(current)?.let { yield(it) }
            }
            if (SchemaShared.isProvisionalCollectionId(id)) continue
            var page = storage.ceilingPhysicalPositions(session, id, PhysicalPosition(0L), SCAN_PAGE_SIZE)
            while (page.isNotEmpty()) {
                for (position in page) load(RecordId(id, position.collectionPosition))?.let { yield(it) }
                page = storage.higherPhysicalPositions(session, id, page.last(), SCAN_PAGE_SIZE)
            }
        }
    }
}

