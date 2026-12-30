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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.SequenceOrderType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME as CLASS_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME as GLOBAL
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.withTx

/**
 * Fixed evidence for exclusive, serial creation. No other allocator or schema writer may intervene.
 * Only internal disk fixtures supply [setupMissing]; the engine never creates counters by default.
 */
internal class HistoricalCreation(
    types: Map<String, Type>,
    private val classIds: Counter? = null,
    private val setupMissing: ((DatabaseSessionEmbedded, Map<String, Long>) -> Unit)? = null,
) {
    /** A null class ID certifies a new standalone type absent from both schemas. Omission means unknown. */
    data class Type(val classId: Int?, val localIds: Counter)

    /** Independent allocation history, including deletions and reservations. Null RID certifies initial setup. */
    data class Counter(val high: Long, val rid: String?)

    private val types = types.toMap()
    private class Cursor(val handle: DBSequence, var high: Long)
    private class Destination(val classId: Int, val local: Cursor)

    inner class Allocation(private val session: DatabaseSessionEmbedded, private val checkActive: () -> Unit) {
        private val prepared = mutableMapOf<String, Destination>()
        private var global: Cursor? = null
        private val classes by lazy(LazyThreadSafetyMode.NONE) {
            buildMap {
                for (cls in session.schema.classes) {
                    if (!cls.isVertexType || cls.name == SchemaClass.VERTEX_CLASS_NAME) continue
                    val id = cls.getCustom(CLASS_ID)?.toIntOrNull()
                    check(id != null && id >= 0 && put(id, cls.name) == null) { "Invalid class identity: ${cls.name}" }
                }
            }
        }

        fun create(
            name: String,
            inspectRows: (SchemaClass, Long) -> Unit,
            afterVertex: () -> Unit,
        ): EntityImpl {
            val target = prepared.getOrPut(name) { prepare(name, inspectRows) }
            val cls = session.schema.getClass(name)
            check(cls != null && cls.name == name && cls.getCustom(CLASS_ID) == target.classId.toString()) {
                "Changed class identity: $name"
            }
            val localId = target.local.next(Long.MAX_VALUE)
            val row = session.newVertex(cls) as EntityImpl
            afterVertex()
            checkActive()
            row.setProperty(LOCAL, localId, PropertyType.LONG)
            check(row.schemaClassName == name && row.getProperty<Any>(LOCAL) == localId) { "Wrong created identity: $name" }
            return row
        }

        private fun prepare(name: String, inspectRows: (SchemaClass, Long) -> Unit): Destination {
            val type = checkNotNull(types[name]) { "Unknown creation history: $name" }
            require(className.matches(name)) { "Invalid historical class name: $name" }
            val cls = session.schema.getClass(name)
            val local = type.localIds
            check(local.high in -1 until Long.MAX_VALUE) { "Unsafe local counter: $name" }
            val localName = localEntityIdSequenceName(name)
            val required = mutableMapOf(localName to local)
            if (type.classId == null) {
                check(cls == null) { "Occupied standalone class: $name" }
                val high = global?.high ?: checkNotNull(classIds) { "Unknown class allocation history" }.high
                check(high in -1 until Int.MAX_VALUE.toLong()) { "Exhausted class counter" }
                if (global == null) {
                    check(classes.keys.all { it <= high }) { "Class counter behind stored identities" }
                    required[GLOBAL] = checkNotNull(classIds)
                }
            } else {
                check(cls is SchemaClassInternal && cls.name == name && classes[type.classId] == name &&
                    !cls.isAbstract && cls.isVertexType && cls.indexesInternal.isEmpty()) { "Unsafe creation class: $name" }
                val properties = (sequenceOf(cls) + cls.allSuperClasses.asSequence()).flatMap { it.declaredProperties.asSequence() }
                val identity = properties.onEach {
                    check(it.defaultValue == null) { "Native default on $name.${it.name}" }
                }.filter { it.name.equals(LOCAL, true) }.singleOrNull()
                check(identity?.name == LOCAL && identity.type == PropertyType.LONG && !identity.isReadonly) {
                    "Invalid identity declaration: $name"
                }
                inspectRows(cls, local.high)
            }
            val cursors = bind(required)
            val id = type.classId ?: run {
                val allocator = global ?: cursors.getValue(GLOBAL).also { global = it }
                val next = allocator.next(Int.MAX_VALUE.toLong()).toInt()
                val created = session.schema.createVertexClass(name)
                created.setCustom(CLASS_ID, next.toString())
                created.createProperty(LOCAL, PropertyType.LONG).setMandatory(true).setNotNull(true)
                next
            }
            return Destination(id, cursors.getValue(localName))
        }

        private fun Cursor.next(limit: Long): Long {
            checkActive()
            check(high < limit) { "Historical identity exhausted" }
            val value = handle.next(session)
            checkActive()
            check(value == high + 1) { "Unexpected historical identity: $value after $high" }
            high = value
            return value
        }

        private fun bind(required: Map<String, Counter>): Map<String, Cursor> {
            val bound = mutableMapOf<String, Cursor>()
            inspect(required, bound, afterSetup = false)
            val missing = required.filterValues { it.rid == null }
            if (missing.isNotEmpty()) {
                val setup = checkNotNull(setupMissing) { "Missing historical identity counters: ${missing.keys}" }
                checkActive()
                setup(session, missing.mapValues { it.value.high })
                checkActive()
                inspect(missing, bound, afterSetup = true)
            }
            return bound
        }

        // The caller's snapshot can predate setup. A cached handle alone is not evidence of a committed row.
        private fun inspect(required: Map<String, Counter>, bound: MutableMap<String, Cursor>, afterSetup: Boolean) {
            session.copy().use { fresh ->
                fresh.withTx {
                    check(fresh.schema.existsClass(DBSequence.CLASS_NAME)) { "Sequence storage is not prepared" }
                    val names = required.keys.associateBy { it.uppercase() }
                    fresh.activeTransaction.query("select from OSequence").use { rows ->
                        while (rows.hasNext()) {
                            val row = rows.next().asEntity() as EntityImpl
                            val stored = DBSequence.getSequenceName(row)
                            val name = names[stored.uppercase()] ?: continue
                            val expected = required.getValue(name)
                            check(name == stored && name !in bound && row.identity.isPersistent &&
                                (afterSetup || row.identity.toString() == expected.rid) &&
                                DBSequence.getSequenceType(row) == DBSequence.SEQUENCE_TYPE.ORDERED &&
                                row.getProperty<Any>("incr") == 1 && row.getProperty<Any>("recycle") == false &&
                                row.getProperty<Any>("otype") == SequenceOrderType.ORDER_POSITIVE.value &&
                                row.getProperty<Any?>("lvalue") == null && row.getProperty<Any>("value") == expected.high
                            ) { "Unsafe committed counter: $name" }
                            // getName loads by the handle's RID. Exactly one committed row may own this name.
                            val sequence = fresh.metadata.sequenceLibrary.getSequence(name)
                            check(sequence != null && sequence.sequenceType == DBSequence.SEQUENCE_TYPE.ORDERED &&
                                sequence.getName(fresh) == name) { "Unbound identity counter: $name" }
                            bound[name] = Cursor(sequence, expected.high)
                        }
                    }
                    for ((name, evidence) in required) {
                        if (afterSetup || evidence.rid != null) check(name in bound) { "Missing committed counter: $name" }
                        else check(fresh.metadata.sequenceLibrary.getSequence(name) == null) { "Stale counter handle: $name" }
                    }
                }
            }
        }
    }

    private companion object {
        val className = Regex("[A-Za-z][A-Za-z0-9_]*")
    }
}
