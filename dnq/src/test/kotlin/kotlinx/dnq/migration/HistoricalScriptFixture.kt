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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedSet
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityEntry
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.TEMP
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.checkStoredScalar
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.checkedValue
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.declarations
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.isApplicationName
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.rawValue
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.reserved
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.scalarType
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.visible
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.writableValue
import kotlinx.dnq.migration.HistoricalScriptEngine.Run
import kotlin.reflect.KClass

/** DISK experiments for allocation, typed sets and temporary conversions, not startup capabilities. */
internal class HistoricalScriptFixture(
    undeclaredFields: Map<String, Map<String, ValueType>> = emptyMap(),
    targets: Map<String, Map<String, ValueType>> = emptyMap(),
    private val creation: HistoricalCreation? = null,
    private val afterNativeWrite: () -> Unit = {},
) {
    data class ValueType(val scalar: KClass<*>, val set: Boolean = false)

    private val undeclaredFields = undeclaredFields.mapValues { it.value.toMap() }
    private val requestedTargets = targets.mapValues { it.value.toMap() }

    interface Scope : MigrationContext {
        override fun query(type: String, polymorphic: Boolean): Scan
        override fun create(type: String): Row
    }

    interface Scan : Iterable<Row> {
        fun count(): Int
    }

    interface Row : MigrationRecord {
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
        if (scripts.isEmpty() && requestedTargets.isEmpty()) return
        transaction.requireActiveWritableTransaction()
        check(transaction.getStore().getCurrentTransaction() === transaction) { "Not the caller's current transaction" }
        val session = transaction.activeYtdbSession()
        HistoricalScriptEngine().withRun(session, writableFields, owner = transaction, afterNativeWrite = afterNativeWrite) {
            val fixture = Attempt(session, this)
            executing.set(fixture)
            try {
                fixture.preflight(requestedTargets)
                executeScripts(scripts, reportFailure) { script -> script(fixture) }
                fixture.complete()
            } finally {
                executing.remove()
            }
        }
    }

    private inner class Attempt(val session: DatabaseSessionEmbedded, private val run: Run) : Scope, MigrationContext by run {
        private val allocation = creation?.Allocation(session, run::checkActive)
        private val targets = mutableMapOf<String, MutableMap<String, ValueType>>()
        private val pending = mutableMapOf<RID, MutableSet<String>>()

        override fun query(type: String, polymorphic: Boolean): Scan {
            val scan = run.query(type, polymorphic)
            return object : Scan {
                override fun count() = scan.count()
                override fun iterator(): Iterator<Row> {
                    val rows = scan.iterator()
                    return object : Iterator<Row> {
                        override fun hasNext() = rows.hasNext()
                        override fun next() = FixtureRow(rows.next())
                    }
                }
            }
        }

        override fun create(type: String): Row {
            run.requireExecuting("Only the executing run can create historical rows")
            try {
                val allocator = checkNotNull(allocation) { "No creation evidence: $type" }
                val row = allocator.create(type, ::inspectIdentities, afterNativeWrite)
                run.checkActive()
                return FixtureRow(run.NativeRow(row))
            } catch (failure: Throwable) {
                throw run.invalidate(failure)
            }
        }

        private fun inspectIdentities(cls: SchemaClass, high: Long) {
            val seen = mutableSetOf<Long>()
            for (handle in run.query(cls.name, polymorphic = false)) {
                val row = handle.row
                val id = row.rawValue(LOCAL_ID)
                check(row.schemaClassName == cls.name && id is Long && id in 0..high && seen.add(id)) {
                    "Invalid stored identity or unsafe counter: ${cls.name}.$LOCAL_ID"
                }
            }
        }

        fun preflight(requested: Map<String, Map<String, ValueType>>) {
            run.checkActive()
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
            run.checkActive()
            check(pending.isEmpty()) { "Unresolved temporary value: ${pending.values.first().first()}" }
            validateTargets(final = true)
            run.checkActive()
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
                        require(index.definition.fieldsToIndex.all { isApplicationName(it) && it !in names }) {
                            "Unsupported index in target scope: ${index.name}"
                        }
                    }
                }
                for (handle in run.query(type, polymorphic = false)) {
                    val row = handle.row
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

        private inner class FixtureRow(private val native: Run.NativeRow) : Row, MigrationRecord by native {
            private val row get() = native.row

            private fun stagedValue(name: String): Any? {
                // A successful handle can read the staged value of a later fixture run in this transaction.
                val owner = executing.get()?.takeIf { it.session === session } ?: this@Attempt
                owner.run.checkActive()
                if (owner.pending[row.identity]?.contains(name) != true) return null
                return checkNotNull(row.rawValue(TEMP + name)) { "Missing temporary value: $name" }
            }

            override fun has(name: String): Boolean = run.read {
                (visible(name) && stagedValue(name) != null) || native.has(name)
            }

            override fun getString(name: String): String? = get(name, String::class)

            override fun getStringNotNull(name: String) = getNotNull(name, String::class)

            override fun <T : Any> getNotNull(name: String, type: KClass<T>): T =
                native.required(name, type) { get(name, type) }

            override fun setString(name: String, value: String?) = set(name, String::class, value)

            override fun <T : Any> get(name: String, type: KClass<T>): T? = run.read {
                val staged = if (visible(name)) stagedValue(name) else null
                if (staged == null) native.get(name, type) else {
                    scalarType(type)
                    checkedValue(name, type, staged)
                }
            }

            override fun set(name: String, type: KClass<*>, value: Any?) {
                run.checkActive()
                val owner = checkNotNull(row.schemaClassName)
                if (targets[owner]?.containsKey(name) != true && undeclaredFields[owner]?.containsKey(name) != true) {
                    native.set(name, type, value)
                    return
                }
                native.requireWritable(name)
                val shape = ValueType(type)
                val slot = destination(name, shape)
                val next = writableValue(name, type, value)
                if (next == null) clear(name)
                else change(name, slot) { row.setProperty(slot, next, scalarType(type)) }
            }

            override fun <T : Any> values(name: String, type: KClass<T>): Set<T> = run.read {
                val nativeType = scalarType(type)
                val stored = if (has(name)) stagedValue(name) ?: row.rawValue(name) else null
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

            override fun writeValues(name: String, type: KClass<*>, values: Set<*>?) {
                native.requireWritable(name)
                val shape = ValueType(type, set = true)
                val next = values.orEmpty().mapTo(linkedSetOf()) { requireNotNull(writableValue(name, type, it)) }
                // Iterating a caller-supplied set can itself run script code.
                run.checkActive()
                val slot = destination(name, shape)
                if (next.isEmpty()) return clear(name)
                change(name, slot) { row.newEmbeddedSet<Any>(slot, scalarType(type)).addAll(next) }
            }

            private fun clear(name: String) = native.mutate {
                if (row.hasProperty(name)) native.remove(name)
                retire(name)
            }

            private fun retire(name: String) {
                val fields = pending[row.identity] ?: return
                if (!fields.remove(name)) return
                native.remove(TEMP + name)
                if (fields.isEmpty()) pending.remove(row.identity)
            }

            override fun addMember(name: String, type: KClass<*>, value: Any): Boolean =
                editMember(name, type, value, add = true)

            override fun removeMember(name: String, type: KClass<*>, value: Any): Boolean =
                editMember(name, type, value, add = false)

            private fun editMember(name: String, type: KClass<*>, value: Any, add: Boolean): Boolean {
                native.requireWritable(name)
                val shape = ValueType(type, set = true)
                val slot = destination(name, shape)
                val item = checkNotNull(writableValue(name, type, value))
                val current = values(name, type)
                if ((item in current) == add) return false
                if (!add && current.size == 1 && slot != name) {
                    clear(name)
                    return true
                }
                change(name, slot) {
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

                has(name)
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

            private inline fun change(name: String, slot: String, edit: () -> Unit) =
                native.mutate {
                    edit()
                    if (slot != name) pending.getOrPut(row.identity) { mutableSetOf() }.add(name)
                    run.nativeWrite()
                    if (slot == name) retire(name)
                }
        }
    }

    companion object {
        private val executing = ThreadLocal<Attempt>()

        private fun checkStored(name: String, shape: ValueType, entry: EntityEntry) {
            val value = entry.value
            val type = entry.type?.publicPropertyType
            if (!shape.set) return checkStoredScalar(name, shape.scalar, value, type)
            check(type == PropertyType.EMBEDDEDSET) { "Wrong stored type: $name, expected ${PropertyType.EMBEDDEDSET}" }
            check(value is EmbeddedSet<*> && value.all { it?.javaClass == shape.scalar.javaObjectType }) {
                "Wrong stored set type: $name"
            }
        }

        private fun requireOrdinary(name: String, value: Any) {
            if (value is EmbeddedSet<*>) {
                if (value.isEmpty()) return
                val first = requireNotNull(value.first()) { "Null scalar set member: $name" }
                scalarType(first::class)
                require(value.all { it?.javaClass == first.javaClass }) { "Mixed scalar set: $name" }
            } else scalarType(value::class)
        }

        private fun <T : Any> member(name: String, type: KClass<T>, value: Any?): T =
            requireNotNull(checkedValue(name, type, value)) { "Null scalar set member: $name" }

    }
}
