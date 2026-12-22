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

import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedSet
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityEntry
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction.TXSTATUS
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import kotlin.reflect.KClass

/**
 * Runs trusted scripts with exclusive use of the caller's writable DNQ application transaction.
 * The application user must have full access to the native schema and rows.
 * The caller supplies approved fields by concrete class and exact types for undeclared fields.
 */
internal class HistoricalScriptEngine(
    undeclaredFields: Map<String, Map<String, ValueType>> = emptyMap(),
    // Tests can fail after a native edit without giving scripts access to native rows.
    private val afterNativeWrite: () -> Unit = {},
) {
    data class ValueType(val scalar: KClass<*>, val set: Boolean = false)

    private val undeclaredFields = undeclaredFields.mapValues { it.value.toMap() }

    interface Scope {
        fun rows(type: String, includeDescendants: Boolean = true): Scan
    }

    interface Scan : Iterable<Row> {
        fun count(): Int
    }

    interface Row {
        val localId: Long
        fun has(name: String): Boolean
        fun text(name: String): String?
        fun writeText(name: String, value: String?)
        fun <T : Any> value(name: String, type: KClass<T>): T?
        fun writeValue(name: String, type: KClass<*>, value: Any?)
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
        if (scripts.isEmpty()) return
        check(executingRun.get() == null) { "Historical script runs cannot overlap on one thread" }
        transaction.requireActiveWritableTransaction()
        check(transaction.getStore().getCurrentTransaction() === transaction) { "Not the caller's current transaction" }
        val run = Run(transaction, writableFields.mapValues { it.value.toSet() }, undeclaredFields, afterNativeWrite)
        executingRun.set(run)
        try {
            scripts.forEachIndexed { index, script ->
                try {
                    run.checkActive()
                    script(run)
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
        } finally {
            executingRun.remove()
        }
    }

    private class Run(
        private val transaction: YTDBStoreTransactionImpl,
        private val writableFields: Map<String, Set<String>>,
        private val undeclaredFields: Map<String, Map<String, ValueType>>,
        private val afterNativeWrite: () -> Unit,
    ) : Scope {
        private val session = transaction.activeYtdbSession()
        private val native = session.activeTransaction
        private val id = native.id
        private val operation = checkNotNull(native.atomicOperation) { "No writable native transaction" }
        private val thread = Thread.currentThread()
        private var failure: Throwable? = null

        fun invalidate(cause: Throwable): Throwable = failure ?: cause.also { failure = it }

        fun checkActive() {
            check(failure == null) { "Historical script run failed" }
            val inactiveMessage = "Historical script transaction is no longer active"
            check(Thread.currentThread() === thread) { inactiveMessage }
            val reason = when {
                session.isClosed ||
                    session.activeTransactionOrNull !== native || native.id != id || native.status != TXSTATUS.BEGUN ||
                    native.atomicOperation !== operation || session.effectiveReadAtomicOperation !== operation ||
                    transaction.getStore().getCurrentTransaction() !== transaction -> inactiveMessage
                // Session retrieval requires an active transaction.
                transaction.isFinished -> "The transaction is finished"
                transaction.activeYtdbSession() !== session -> inactiveMessage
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

        private fun pass(type: String, includeDescendants: Boolean): List<Row> {
            checkActive()
            // A missing class in the native schema is not an empty result from a model query.
            val schema = session.schema
            val cls = schema.getClass(type) ?: return emptyList()
            val classId = cls.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)?.toIntOrNull()
            check(cls is SchemaClassInternal && cls.isVertexType && classId != null && classId >= 0) {
                "Not a historical DNQ vertex class: $type"
            }
            check(cls.isAbstract || cls.collectionIds.any { it != SchemaShared.ABSTRACT_COLLECTION_ID }) {
                "No collections for $type"
            }
            val ids = if (includeDescendants) cls.polymorphicCollectionIds else cls.collectionIds
            return ids.filter { it != SchemaShared.ABSTRACT_COLLECTION_ID }.flatMap { id ->
                RecordIteratorCollection<EntityImpl>(session, id, true).use { cursor ->
                    cursor.asSequence().map(::NativeRow).toList()
                }
            }
        }

        private inner class NativeRow(private val row: EntityImpl) : Row {
            override val localId: Long get() = read {
                row.field(LOCAL_ID)?.value as? Long ?: error("No stored DNQ local identity")
            }

            override fun has(name: String) = read { row.field(name) != null }
            override fun text(name: String): String? = value(name, String::class)

            override fun writeText(name: String, value: String?) = writeValue(name, String::class, value)

            override fun <T : Any> value(name: String, type: KClass<T>): T? = read {
                scalarType(type)
                checkedValue(name, type, row.field(name)?.value)
            }

            override fun <T : Any> values(name: String, type: KClass<T>): Set<T> = read {
                val nativeType = scalarType(type)
                val stored = row.field(name)?.value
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

            override fun writeValue(name: String, type: KClass<*>, value: Any?) {
                val nativeType = requireWritable(name, ValueType(type))
                checkedValue(name, type, row.field(name)?.value)
                val next = writableValue(name, type, value)
                if (next == null) return clear(name)
                mutate(name, next, { checkedValue(name, type, row.field(name)?.value) }) {
                    row.setProperty(name, next, nativeType)
                }
            }

            override fun writeValues(name: String, type: KClass<*>, values: Set<*>?) {
                val nativeType = requireWritable(name, ValueType(type, set = true))
                snapshot(name, type)
                val next = values.orEmpty().mapTo(linkedSetOf()) { requireNotNull(writableValue(name, type, it)) }
                if (next.isEmpty()) return clear(name)
                mutate(name, next, { snapshot(name, type) }) {
                    row.newEmbeddedSet<Any>(name, nativeType).addAll(next)
                }
            }

            private fun clear(name: String) {
                checkActive()
                if (row.field(name) == null) return
                mutate(name, null, { null }) { row.removeProperty<Any?>(name) }
            }

            override fun addMember(name: String, type: KClass<*>, value: Any): Boolean =
                editMember(name, type, value, add = true)

            override fun removeMember(name: String, type: KClass<*>, value: Any): Boolean =
                editMember(name, type, value, add = false)

            private fun editMember(name: String, type: KClass<*>, value: Any, add: Boolean): Boolean {
                val nativeType = requireWritable(name, ValueType(type, set = true))
                val item = checkNotNull(writableValue(name, type, value))
                val current = snapshot(name, type)
                if ((item in current) == add) return false
                val next = if (add) current + item else current - item
                mutate(name, next, { snapshot(name, type) }) {
                    val stored = row.getEmbeddedSet<Any>(name)
                    if (add) (stored ?: row.newEmbeddedSet(name, nativeType)).add(item)
                    else checkNotNull(stored).remove(item)
                }
                return true
            }

            private fun <T : Any> snapshot(name: String, type: KClass<T>, stored: Any? = row.field(name)?.value): Set<T> {
                if (stored == null) return emptySet()
                require(stored is EmbeddedSet<*>) { "Not a stored scalar set: $name" }
                return stored.mapTo(linkedSetOf()) { member(name, type, it) }
            }

            private fun requireWritable(name: String, shape: ValueType): PropertyType {
                checkActive()
                check(executingRun.get() === this@Run) { "Only the executing run can write through this row" }
                val type = checkNotNull(row.schemaClassName)
                val unapproved = "Not an approved application field: $type.$name"
                if (name.equals(LOCAL_ID, ignoreCase = true)) {
                    throw invalidate(IllegalArgumentException(unapproved))
                }
                require(writableFields[type]?.contains(name) == true && isApplicationName(name) &&
                    row.field(blobHashProperty(name)) == null && row.field(blobSizeProperty(name)) == null
                ) { unapproved }

                val nativeType = scalarType(shape.scalar)
                val cls = storedClass(type)
                val declarations = declarations(cls, name)
                val compatible = if (declarations.isEmpty()) {
                    !cls.isStrictMode && undeclaredFields[type]?.get(name) == shape
                } else {
                    declarations.all { it.matches(name, nativeType, shape.set) }
                }
                require(compatible) { "No compatible storage type: $type.$name" }
                return nativeType
            }

            private fun storedClass(type: String): SchemaClass =
                checkNotNull(session.schema.getClass(type)) { "Unknown historical class: $type" }

            private fun declarations(cls: SchemaClass, name: String): List<SchemaProperty> =
                (sequenceOf(cls) + cls.allSuperClasses.asSequence())
                    .flatMap { it.declaredProperties.asSequence() }
                    .filter { it.name.equals(name, ignoreCase = true) }
                    .toList()

            private fun SchemaProperty.matches(name: String, nativeType: PropertyType, set: Boolean): Boolean =
                this.name == name && if (set) {
                    type == PropertyType.EMBEDDEDSET && linkedType == nativeType && linkedClass == null
                } else type == nativeType

            private inline fun mutate(name: String, expected: Any?, stored: () -> Any?, edit: () -> Unit) {
                checkActive()
                try {
                    edit()
                    afterNativeWrite()
                    checkActive()
                    check(if (expected == null) row.field(name) == null else stored() == expected) {
                        "Native write did not store the requested value: ${row.schemaClassName}.$name"
                    }
                } catch (failure: Throwable) {
                    throw invalidate(failure)
                }
            }
        }
    }

    companion object {
        private val executingRun = ThreadLocal<Run>()
        private val applicationName = Regex("[A-Za-z][A-Za-z0-9_]*")
        private val scalarTypes = mapOf(
            Boolean::class to PropertyType.BOOLEAN, String::class to PropertyType.STRING,
            Byte::class to PropertyType.BYTE, Short::class to PropertyType.SHORT, Int::class to PropertyType.INTEGER,
            Long::class to PropertyType.LONG, Float::class to PropertyType.FLOAT, Double::class to PropertyType.DOUBLE,
        )

        private fun scalarType(type: KClass<*>): PropertyType =
            requireNotNull(scalarTypes[type]) { "Unsupported ordinary scalar type: $type" }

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
