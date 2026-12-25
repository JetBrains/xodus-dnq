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

/**
 * Validate the catalog before opening the database. All operations borrow the runner's
 * active native transaction and require exclusive access and unfiltered native visibility.
 * The runner owns physical origin checks, finalization and commit or rollback on failure.
 */
internal class ScalarMigrationScripts(scripts: List<MigrationScript>) {
    private val catalog = scripts.toList()

    init {
        val ids = HashSet<String>()
        for (script in catalog) {
            require(script.id.isNotBlank()) { "Migration script IDs must not be blank" }
            require(ids.add(script.id)) { "Duplicate migration script ID: ${script.id}" }
        }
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

    fun pendingIds(session: DatabaseSessionEmbedded): List<String> {
        val completed = session.readHistory()
        return catalog.mapNotNull { if (it.id in completed) null else it.id }
    }

    /** On any failure the runner must abort the entire attempt, including prior script edits. */
    fun runPending(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        reportFailure: (String) -> Unit = {},
    ) {
        val completed = session.readHistory(writable = true)
        val pending = catalog.filterNot { it.id in completed }
        if (pending.isEmpty()) return
        HistoricalScriptEngine().run(session, writableFields, pending.map { it.body }) { reportFailure(pending[it - 1].id) }
        for (script in pending) completed.add(script.id)
    }

    private fun DatabaseSessionEmbedded.readHistory(writable: Boolean = false): EmbeddedSet<Any?> {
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
        val ids = checkNotNull(record.getEmbeddedSet<Any?>(COMPLETED)) { "Missing completed migration IDs" }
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
    }
}
