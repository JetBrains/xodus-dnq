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
import kotlinx.dnq.util.ExistingRelationshipMove

/**
 * Validate the catalog before opening the database. All operations borrow the runner's
 * active native transaction and require exclusive access and unfiltered native visibility.
 * The runner owns physical origin checks, finalization and commit or rollback on failure.
 */
internal class ScalarMigrationScripts(scripts: List<MigrationScript>) {
    private val catalog = scripts.toList()

    private class Intermediate(val field: MigrationIntermediateScalar<*>, val producer: String) {
        val consumers = mutableListOf<String>()
    }

    private val intermediates: List<Intermediate>
    private val managedFields: Map<String, Set<String>>
    val historicalLink: MigrationHistoricalDirectedLink?
    val optionalDirectedLinkPreparation: MigrationHistoricalDirectedLink?

    init {
        val ids = HashSet<String>()
        var link: MigrationHistoricalDirectedLink? = null
        var preparation: MigrationHistoricalDirectedLink? = null
        val producers = linkedMapOf<Pair<String, String>, Intermediate>()
        fun MigrationIntermediateScalar<*>.key() = owner.lowercase() to name.lowercase()
        for (script in catalog) {
            require(script.id.isNotBlank()) { "Migration script IDs must not be blank" }
            require(ids.add(script.id)) { "Duplicate migration script ID: ${script.id}" }
            script.historicalLink?.let { claim ->
                require(claim.owner.isNotBlank() && claim.name.isNotBlank() && claim.target.isNotBlank()) {
                    "Blank historical relationship name in script ${script.id}"
                }
                require(link == null || link == claim) { "Conflicting historical relationships in migration catalog" }
                if (script.preparesOptionalDirectedLink) {
                    require(link == null) { "Optional link preparation must be the first and only preparation grant" }
                    preparation = claim
                }
                link = claim
            }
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
        historicalLink = link
        optionalDirectedLinkPreparation = preparation
        intermediates = producers.values.toList()
        managedFields = intermediates.groupBy({ it.field.owner.lowercase() }, { it.field.name.lowercase() })
            .mapValues { it.value.toSet() }
    }

    /** The combined routes reuse one optional backfill followed by its typed observer. */
    val singlePreparedBackfillIds: List<String>? get() =
        catalog.takeIf {
            it.size == 2 && it[0].preparesOptionalDirectedLink && it[1].historicalLink == optionalDirectedLinkPreparation &&
                intermediates.isEmpty()
        }?.map { it.id }

    fun retainedIntermediates(): List<IntermediateScalarPlan> =
        intermediates.map { IntermediateScalarPlan(it.field, IntermediateScalarNeed.RETAIN) }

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
        val relationshipReceipt: String?,
        val intermediates: List<IntermediateScalarPlan>,
        val historicalLinkPending: Boolean,
        val optionalDirectedLinkPreparationPending: Boolean,
    )

    fun readState(session: DatabaseSessionEmbedded): HistoryState {
        val record = session.readHistory()
        val completed = record.completedIds()
        val plan = intermediates.map {
            val need = when {
                it.producer !in completed -> IntermediateScalarNeed.PRODUCE
                it.consumers.any { id -> id !in completed } -> IntermediateScalarNeed.CONSUME
                else -> IntermediateScalarNeed.RETAIN
            }
            IntermediateScalarPlan(it.field, need)
        }
        var historicalLinkPending = false
        var optionalDirectedLinkPreparationPending = false
        val pendingIds = catalog.mapNotNull { script ->
            if (script.id in completed) null
            else {
                if (script.historicalLink != null) historicalLinkPending = true
                if (script.preparesOptionalDirectedLink) optionalDirectedLinkPreparationPending = true
                script.id
            }
        }
        return HistoryState(pendingIds, record.relationshipReceipt(), plan, historicalLinkPending, optionalDirectedLinkPreparationPending)
    }

    fun pendingIds(session: DatabaseSessionEmbedded): List<String> = readState(session).pendingIds

    /** Call only after B's affected-end verification succeeds in a fresh committed read. */
    fun clearRelationshipVerification(session: DatabaseSessionEmbedded, expectedReceipt: String) {
        val record = session.readHistory(writable = true)
        check(record.relationshipReceipt() == expectedReceipt) { "Pending relationship receipt changed before clearing" }
        record.removeProperty<String>(RELATIONSHIP_RECEIPT)
    }

    /** On any failure the runner must abort the entire attempt, including prior script edits. */
    fun runPending(
        session: DatabaseSessionEmbedded,
        writableFields: Map<String, Set<String>>,
        relationship: ExistingRelationshipMove.Installed? = null,
        reportFailure: (String) -> Unit = {},
        operationLocalLink: ExistingRelationshipMove.OperationLocalScope? = null,
        finalizeOutcome: ((ExistingRelationshipMove.Outcome?) -> ExistingRelationshipMove.Outcome)? = null,
    ): ExistingRelationshipMove.Outcome? {
        val record = session.readHistory(writable = true)
        check(record.relationshipReceipt() == null) { "An existing relationship receipt must be verified before running migrations" }
        val completed = record.completedIds()
        val pending = catalog.filterNot { it.id in completed }
        if (pending.isEmpty()) return null
        val claim = historicalLink
        if (operationLocalLink != null) {
            check(claim == null) { "Operation-local access cannot share a catalog with historical relationship grants" }
            check(relationship == null || relationship === operationLocalLink.legacyInstalled) {
                "Legacy relationship access must use the exact fallback from the operation-local scope"
            }
        }
        if (claim != null && pending.any { it.historicalLink != null }) {
            val matchesPrepared = optionalDirectedLinkPreparation != null &&
                relationship?.matchesPreparedLink(claim.owner, claim.name, claim.target) == true
            val matches = if (pending.any { it.preparesOptionalDirectedLink }) matchesPrepared
            else matchesPrepared || relationship?.matchesHistoricalLink(claim.owner, claim.name, claim.target) == true
            check(matches) { "No exact binding for ${claim.owner}.${claim.name} -> ${claim.target}" }
        }
        val scriptOutcome = HistoricalScriptEngine().run(
            session, writableFields, pending, managedFields, relationship, claim,
            preparedLinkScope = optionalDirectedLinkPreparation != null,
            operationLocalLink = operationLocalLink,
        ) {
            reportFailure(pending[it - 1].id)
        }
        val outcome = if (finalizeOutcome == null) scriptOutcome else finalizeOutcome(scriptOutcome)
        if (outcome != null) record.setProperty(RELATIONSHIP_RECEIPT, requireReceipt(outcome.evidence))
        for (script in pending) completed.add(script.id)
        return outcome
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

    private fun EntityImpl.relationshipReceipt(): String? {
        val entry = rawEntries.firstOrNull { it.key == RELATIONSHIP_RECEIPT && it.value.exists() } ?: return null
        return requireReceipt(entry.value.value)
    }

    private fun requireReceipt(receipt: Any?): String {
        check(receipt is String && receipt.length <= ExistingRelationshipMove.MAX_RECEIPT_LENGTH && receipt.isNotBlank()) {
            "Invalid pending relationship receipt"
        }
        return receipt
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
        private const val RELATIONSHIP_RECEIPT = "pendingRelationshipReceipt"
    }
}
