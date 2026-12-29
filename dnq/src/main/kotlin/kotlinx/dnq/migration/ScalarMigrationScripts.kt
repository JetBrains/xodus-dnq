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
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedSet
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransaction.TXSTATUS
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import kotlinx.dnq.util.RelationshipScope

internal class IndexRecoveryRefused(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Validate the catalog before opening the database. All operations borrow the runner's
 * active native transaction and require exclusive access and unfiltered native visibility.
 * The runner owns physical origin checks, finalization and commit or rollback on failure.
 */
internal class ScalarMigrationScripts(scripts: List<Migration>) {
    // Snapshot application getters once: execution and completion must use exactly the
    // identity and intermediate declarations validated before the database was opened.
    private val catalog = scripts.mapTo(ArrayList(scripts.size)) { script ->
        if (script is MigrationScript) script else with(script) {
            MigrationScript(id, ordinal, produces, consumes) { migrate() }
        }
    }.apply { sortBy { it.ordinal } }

    private class Intermediate(val field: MigrationIntermediateScalar<*>, val producer: String) {
        val consumers = mutableListOf<String>()
    }

    private val intermediates: List<Intermediate>

    init {
        val ids = HashSet<String>()
        val producers = linkedMapOf<Pair<String, String>, Intermediate>()
        fun MigrationIntermediateScalar<*>.key() = owner.lowercase() to name.lowercase()
        for (script in catalog) {
            require(script.id.isNotBlank()) { "Migration script IDs must not be blank" }
            require(ids.add(script.id)) { "Duplicate migration script ID: ${script.id}" }
            script.consumes?.let { field ->
                val claim = producers[field.key()]
                require(claim != null && claim.field == field) {
                    "Script ${script.id} needs an earlier producer of the exact scalar ${field.owner}.${field.name}"
                }
                claim.consumers += script.id
            }
            script.produces?.let { field ->
                HistoricalScriptEngine.validateIntermediateScalar(field)
                require(producers.putIfAbsent(field.key(), Intermediate(field, script.id)) == null) {
                    "Multiple producers or ambiguous declarations for ${field.owner}.${field.name}"
                }
            }
        }
        intermediates = producers.values.toList()
    }

    fun retainedIntermediates(): List<IntermediateScalarPlan> =
        intermediates.map { IntermediateScalarPlan(it.field, IntermediateScalarNeed.RETAIN) }

    /**
     * Nontransactional creation can leave registered but incomplete indexes. Persist the
     * entire planned batch with the scripts so a retry never forgets an earlier build.
     */
    fun markIndexBuild(session: DatabaseSessionEmbedded, names: Set<String>) {
        require(names.all(String::isNotBlank)) { "Invalid index build name" }
        val record = session.readHistory(writable = true)
        record.removeProperty<Any>(BUILDING_INDEX)
        if (names.isNotEmpty()) record.newEmbeddedSet<String>(BUILDING_INDEX, PropertyType.STRING).addAll(names)
    }

    /** Call only with proof that the runner exclusively created this exact database. */
    fun initializeNewDatabase(session: DatabaseSessionEmbedded) {
        session.requireHistoryTransaction(writable = true)
        check(session.schema.getClass(HISTORY_CLASS) == null) { "Reserved migration history class already exists" }
        val history = session.schema.createClass(HISTORY_CLASS)
        history.createProperty(COMPLETED, PropertyType.EMBEDDEDSET, PropertyType.STRING)
            .setMandatory(true).setNotNull(true)
        // The record distinguishes an initialized empty catalog from absent history.
        val row = session.newEntity(history) as EntityImpl
        val completed = row.newEmbeddedSet<String>(COMPLETED, PropertyType.STRING)
        for (script in catalog) completed.add(script.id)
    }

    data class HistoryState(
        val pendingIds: List<String>,
        val intermediates: List<IntermediateScalarPlan>,
        val indexBuild: Set<String>,
    ) {
        val abandonedBuild get() = indexBuild.isNotEmpty()
    }

    /** Only the migration runner may read a registered marker as authorization to inspect recovery. */
    fun readState(session: DatabaseSessionEmbedded, inspectIndexRecovery: Boolean = false): HistoryState {
        val record = session.readHistory()
        val build = record.rawEntries.firstOrNull { it.key == BUILDING_INDEX && it.value.exists() }
        val names = if (build == null) emptySet() else {
            val value = build.value.value
            if (build.value.type?.publicPropertyType != PropertyType.EMBEDDEDSET || value !is EmbeddedSet<*> ||
                value.isEmpty() || value.any { it !is String || it.isBlank() }) {
                throw IndexRecoveryRefused("Invalid index build marker")
            }
            buildSet(value.size) {
                for (member in value) {
                    val name = member as String
                    if (!inspectIndexRecovery && (session.schema.indexExists(name) ||
                            session.sharedContext.indexManager.getIndex(session, name) != null)
                    ) throw IndexRecoveryRefused("Unconfirmed index build '$name'")
                    add(name)
                }
            }
        }
        val completed = record.completedIds()
        val plan = intermediates.map {
            val need = when {
                it.producer !in completed -> IntermediateScalarNeed.PRODUCE
                it.consumers.any { id -> id !in completed } -> IntermediateScalarNeed.CONSUME
                else -> IntermediateScalarNeed.RETAIN
            }
            IntermediateScalarPlan(it.field, need)
        }
        val pendingIds = catalog.mapNotNull { script -> script.id.takeUnless { it in completed } }
        return HistoryState(pendingIds, plan, names)
    }

    fun pendingIds(session: DatabaseSessionEmbedded): List<String> = readState(session).pendingIds

    /** On any failure the runner must abort the entire attempt, including prior script edits. */
    fun runPending(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        reportFailure: (String) -> Unit = {},
        operationLocalLink: RelationshipScope? = null,
        requiredFields: Map<String, Set<String>> = emptyMap(),
        retirement: MigrationRetirement? = null,
    ) {
        val record = session.readHistory(writable = true)
        val completed = record.completedIds()
        val pending = catalog.filterNot { it.id in completed }
        if (pending.isEmpty() && operationLocalLink?.requiresFinish != true) return
        HistoricalScriptEngine().run(
            session, writableFields, pending, intermediates.map { it.field }, operationLocalLink, requiredFields, retirement,
        ) {
            reportFailure(pending[it - 1].id)
        }
        for (script in pending) completed.add(script.id)
    }

    private fun DatabaseSessionEmbedded.readHistory(writable: Boolean = false): EntityImpl {
        requireHistoryTransaction(writable)
        val history = checkNotNull(schema.getClass(HISTORY_CLASS)) { "Missing initialized migration history" }
        val completed = history.getProperty(COMPLETED)
        check(history.name == HISTORY_CLASS && !history.isAbstract && !history.isVertexType && !history.isEdgeType &&
            history.superClasses.isEmpty() && history.allSubclasses.isEmpty() &&
            history.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME) == null && history.declaredProperties.size == 1 &&
            completed != null && completed.name == COMPLETED && completed.type == PropertyType.EMBEDDEDSET &&
            completed.linkedType == PropertyType.STRING && completed.linkedClass == null &&
            completed.isMandatory && completed.isNotNull) { "Invalid reserved migration history class" }

        var row: EntityImpl? = null
        for (collection in history.collectionIds) {
            RecordIteratorCollection<EntityImpl>(this, collection, true).use { cursor ->
                if (cursor.hasNext()) {
                    check(row == null) { "Multiple migration history records" }
                    row = cursor.next()
                    check(!cursor.hasNext()) { "Multiple migration history records" }
                }
            }
        }
        val record = checkNotNull(row) { "Missing initialized migration history record" }
        check(record.schemaClassName == HISTORY_CLASS) { "Invalid migration history record class" }
        return record
    }

    private fun EntityImpl.completedIds(): EmbeddedSet<Any?> {
        val ids = checkNotNull(getEmbeddedSet<Any?>(COMPLETED)) { "Missing completed migration IDs" }
        check(ids.all { it is String && it.isNotBlank() }) { "Invalid completed migration ID" }
        return ids
    }

    private fun DatabaseSessionEmbedded.requireHistoryTransaction(writable: Boolean) {
        val tx = activeTransaction
        check(tx.status == TXSTATUS.BEGUN && effectiveReadAtomicOperation === tx.atomicOperation && hooks.isEmpty()) {
            "Migration history requires the caller's active native transaction and no record hooks"
        }
        check(!writable || tx.atomicOperation != null) { "Migration history requires a writable native transaction" }
    }

    companion object {
        const val HISTORY_CLASS = "DnqMigrationHistory"
        private const val COMPLETED = "completedIds"
        private const val BUILDING_INDEX = "buildingIndex"
    }
}
