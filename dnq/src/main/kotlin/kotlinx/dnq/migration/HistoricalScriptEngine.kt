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
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityEntry
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction.TXSTATUS
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty

/**
 * Runs trusted scripts with exclusive use of the caller's writable DNQ application transaction.
 * The application user must have full access to the native schema and rows.
 * The caller supplies the approved text fields by concrete class.
 */
internal class HistoricalScriptEngine(
    // Tests can fail after a native edit without giving scripts access to native rows.
    private val afterNativeWrite: () -> Unit = {},
) {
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
        val run = Run(transaction, writableFields.mapValues { it.value.toSet() }, afterNativeWrite)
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
            override fun text(name: String): String? = read {
                val value = row.field(name)?.value
                require(value == null || value is String) { "Not stored text: $name" }
                value as String?
            }

            override fun writeText(name: String, value: String?) {
                checkActive()
                check(executingRun.get() === this@Run) { "Only the executing run can write through this row" }
                val type = checkNotNull(row.schemaClassName)
                if (name.equals(LOCAL_ID, ignoreCase = true)) {
                    throw invalidate(IllegalArgumentException("Not an approved application text field: $type.$name"))
                }
                require(writableFields[type]?.contains(name) == true && isApplicationName(name) &&
                    row.field(blobHashProperty(name)) == null && row.field(blobSizeProperty(name)) == null
                ) { "Not an approved application text field: $type.$name" }
                val field = session.schema.getClass(type)?.getProperty(name)
                require(field != null && field.name == name && field.type == PropertyType.STRING) {
                    "Not declared as text: $type.$name"
                }
                val old = requireNotNull(row.field(name)) { "No stored field: $type.$name" }
                require(old.value == null || old.value is String) { "Not stored text: $type.$name" }
                require(value == null || Charsets.UTF_8.newEncoder().canEncode(value)) {
                    "Text cannot be stored as UTF-8: $type.$name"
                }
                try {
                    if (value == null) row.removeProperty<Any?>(name) else row.setProperty(name, value)
                    afterNativeWrite()
                    checkActive()
                    val stored = row.field(name)
                    check(if (value == null) stored == null else (stored?.value as? String) == value) {
                        "Native write did not store the requested text: $type.$name"
                    }
                } catch (failure: Throwable) {
                    throw invalidate(failure)
                }
            }
        }
    }

    companion object {
        private val executingRun = ThreadLocal<Run>()
        private val textName = Regex("[A-Za-z][A-Za-z0-9_]*")

        private fun isApplicationName(name: String): Boolean {
            val lower = name.lowercase()
            return textName.matches(name) &&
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
