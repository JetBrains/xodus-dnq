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
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.SequenceOrderType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import java.util.Collections
import java.util.Locale

/** Persisted source identities before any omission; local currents are keyed by exact source type name. */
data class SourceIdentityMetadata(
    val typeIds: Map<String, Int>,
    val classCurrent: Long?,
    val localCurrents: Map<String, Long>,
    val applicationCurrents: Map<String, Long>,
)

internal class ImportedIdentityPlan(
    val classIds: Map<String, Int>,
    val classCurrent: Long,
    val localCurrents: Map<String, Long>,
    val sequenceStarts: Map<String, Long>,
    private val retainedTypes: Set<String>,
) {
    fun requireImportedId(typeName: String, typeId: Int, localId: Long) {
        require(typeName in retainedTypes && classIds[typeName] == typeId) {
            "Imported record has no matching retained type ID: [$typeName] ($typeId)"
        }
        val current = localCurrents.getValue(typeName)
        require(localId in 0..current) {
            "Imported local ID $localId for [$typeName] is outside its saved allocator range (current $current)"
        }
    }
}

/** Validate the entire source roster before filtering it against the target release. */
internal fun planImportedIdentity(source: SourceIdentityMetadata, targetTypes: Collection<String>): ImportedIdentityPlan {
    val savedClass = source.classCurrent ?: -1L
    require(savedClass in -1L until Int.MAX_VALUE.toLong()) { "Invalid or exhausted source class allocator: $savedClass" }
    val typeIds = HashSet<Int>(source.typeIds.size)
    for ((name, id) in source.typeIds) {
        require(name.isNotBlank() && id >= 0 && typeIds.add(id)) { "Invalid or duplicate source type ID for [$name]: $id" }
        require(id.toLong() <= savedClass) { "Source class allocator $savedClass is behind [$name] ($id)" }
    }
    for ((name, current) in source.localCurrents) {
        require(name in source.typeIds) { "Local allocator for unknown source type [$name]" }
        require(current in -1L until Long.MAX_VALUE) { "Invalid or exhausted local allocator for [$name]: $current" }
    }

    val names = targetTypes.toSortedSet()
    require(names.size == targetTypes.size && names.none(String::isBlank)) { "Invalid or duplicate target type names" }
    val additions = names.count { it !in source.typeIds }
    require(additions.toLong() < Int.MAX_VALUE.toLong() - savedClass) {
        "Source class allocator $savedClass cannot assign $additions new types without exhaustion"
    }
    var currentClass = savedClass
    val classIds = linkedMapOf<String, Int>()
    val localCurrents = linkedMapOf<String, Long>()
    val retained = HashSet<String>()
    for (name in names) {
        val existing = source.typeIds[name]
        if (existing == null) {
            currentClass++ // The capacity check above bounds every conversion to Int.
            classIds[name] = currentClass.toInt()
            localCurrents[name] = -1L
        } else {
            retained.add(name)
            classIds[name] = existing
            localCurrents[name] = source.localCurrents[name] ?: -1L
        }
    }

    val normalized = HashMap<String, String>()
    val sequenceStarts = linkedMapOf<String, Long>()
    fun addSequence(name: String, current: Long) {
        require(name.isNotBlank()) { "Empty imported sequence name" }
        val canonical = name.uppercase(Locale.ROOT)
        val previous = normalized.putIfAbsent(canonical, name)
        require(previous == null) { "Sequence destination collision: [$previous] and [$name] both normalize to [$canonical]" }
        sequenceStarts[name] = current
    }
    addSequence(CLASS_ID_SEQUENCE_NAME, currentClass)
    for ((name, current) in localCurrents) addSequence(localEntityIdSequenceName(name), current)
    for ((name, current) in source.applicationCurrents.toSortedMap()) addSequence(name, current)
    return ImportedIdentityPlan(Collections.unmodifiableMap(classIds), currentClass,
        Collections.unmodifiableMap(localCurrents), Collections.unmodifiableMap(sequenceStarts), retained)
}

/** The enclosing fresh writer must call this before acquiring the schema write lock. */
internal fun installImportedCounters(session: DatabaseSessionEmbedded, plan: ImportedIdentityPlan) {
    check(session.txSchemaState == null && session.metadata.sequenceLibrary.sequenceNames.isEmpty()) {
        "Import counters require a fresh sequence namespace before schema writes"
    }
    session.createSequencesIfAbsent(plan.sequenceStarts)
}

/** Verify the committed sequence rows together using the caller's clean binding transaction. */
internal fun verifyImportedCounters(session: DatabaseSessionEmbedded, plan: ImportedIdentityPlan) {
    val tx = session.activeTransaction
    check(session.txSchemaState == null && tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty() &&
        session.effectiveReadAtomicOperation === tx.atomicOperation && session.hooks.isEmpty()) {
        "Import counter binding requires a clean committed target view"
    }
    val seen = HashSet<String>(plan.sequenceStarts.size)
    tx.query("select from OSequence").use { rows ->
        while (rows.hasNext()) {
            val row = rows.next().asEntity() as EntityImpl
            val name = DBSequence.getSequenceName(row)
            val current = plan.sequenceStarts[name]
            check(current != null && seen.add(name) && row.identity.isPersistent &&
                DBSequence.getSequenceType(row) == DBSequence.SEQUENCE_TYPE.ORDERED &&
                row.getProperty<Any>("incr") == 1 && row.getProperty<Any>("recycle") == false &&
                row.getProperty<Any>("otype") == SequenceOrderType.ORDER_POSITIVE.value &&
                row.getProperty<Any?>("lvalue") == null && row.getProperty<Any>("value") == current
            ) { "Unexpected or incompatible committed import counter [$name]" }
        }
    }
    check(seen.size == plan.sequenceStarts.size) { "Missing committed import counters: ${plan.sequenceStarts.keys - seen}" }
}
