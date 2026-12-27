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
package kotlinx.dnq.util

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.RecordOperation
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader

/** Only layout changes made by the operation-local writer are admitted into its endpoint views. */
internal class OwnedRelationshipSchema(private val session: DatabaseSessionEmbedded) {
    var work: RelationshipWork? = null
    private val tx = session.activeTransaction
    private val atomic = checkNotNull(tx.atomicOperation)
    private var schemaState = session.txSchemaState

    fun ownsTransaction(candidate: DatabaseSessionEmbedded): Boolean =
        candidate === session && session.activeTransactionOrNull === tx && tx.isActive &&
            tx.atomicOperation === atomic && session.effectiveReadAtomicOperation === atomic

    fun isCurrent(candidate: DatabaseSessionEmbedded): Boolean =
        ownsTransaction(candidate) && session.txSchemaState === schemaState

    fun applyKnownChanges(change: () -> Unit) {
        check(isCurrent(session)) { "Relationship schema change requires the owned writer" }
        change()
        check(ownsTransaction(session)) { "Relationship schema change lost the owned writer" }
        schemaState = session.txSchemaState
    }

    fun claimNewLayout(labels: Set<String>): OwnedNewRelationshipLayout {
        check(ownsTransaction(session)) { "New relationship schema lost the owned writer" }
        schemaState = checkNotNull(session.txSchemaState) { "Expected transaction-local relationship schema" }
        return OwnedNewRelationshipLayout(this, labels)
    }
}

/** Capability for previously absent exact relationship extents created by the current writer. */
internal class OwnedNewRelationshipLayout(private val owner: OwnedRelationshipSchema, val labels: Set<String>) {
    fun isCurrent(candidate: DatabaseSessionEmbedded): Boolean = owner.isCurrent(candidate)

    /** A provisional coordinate is valid only when both actual local ownership views identify the new edge. */
    fun ownsCollection(candidate: DatabaseSessionEmbedded, label: String, id: Int): Boolean {
        if (label !in labels || !isCurrent(candidate)) return false
        val schema = candidate.schema
        return schema.getClassByCollectionId(id)?.name == label &&
            schema.classes.singleOrNull { id in it.collectionIds }?.name == label
    }
}

/**
 * Explicit cold preparation for a batch in one DNQ admin transaction. No concurrent schema changes,
 * read hooks or temporary committed-read overrides. Never populated from vertex fields or an index.
 * Only preparation opens extents; all later operations use endpoint buckets and the caller's overlay.
 */
internal class YouTrackDbRelationshipEndpoints(
    private val session: DatabaseSessionEmbedded, labels: Set<String>,
    extentOpens: YouTrackDbRelationshipEvidenceReader.ExtentOpens?,
    private val newLayout: OwnedNewRelationshipLayout? = null,
    private val ownedSchema: OwnedRelationshipSchema? = null,
) {
    data class Edge(val rid: RID, val source: RID, val target: RID)

    private class Buckets {
        val outgoing = hashMapOf<RID, MutableList<Edge>>()
        val incoming = hashMapOf<RID, MutableList<Edge>>()

        fun add(edge: Edge) {
            outgoing.getOrPut(edge.source) { arrayListOf() }.add(edge)
            incoming.getOrPut(edge.target) { arrayListOf() }.add(edge)
        }
    }

    private val tx = session.activeTransaction
    private val owners = hashMapOf<Int, String>()
    private val base = hashMapOf<String, Buckets>()
    private val pending = hashMapOf<String, Buckets>()
    private val dirty = arrayListOf<Pair<RecordAbstract, Long>>()
    private var version = -1L
    private var generation = 0L

    init {
        check(newLayout == null || labels == newLayout.labels) { "Invalid new relationship extent scope" }
        guard()
        val before = tx.mutationVersion
        val schema = session.schema
        for (label in labels) {
            val cls = checkNotNull(schema.getClass(label)) { "Missing edge [$label]" }
            check(cls.name == label && cls.isEdgeType && !cls.isAbstract && cls.collectionIds.isNotEmpty()) {
                "No concrete edge extent for [$label]"
            }
            val buckets = Buckets()
            val seen = hashSetOf<RID>()
            for (id in cls.collectionIds) {
                val owned = if (newLayout == null) id >= 0 && schema.getClassByCollectionId(id)?.name == label
                    else newLayout.ownsCollection(session, label, id)
                check(owned && owners.put(id, label) == null) {
                    "Uncertain extent owner: $id for [$label]"
                }
                if (newLayout != null) continue // Previously absent; only this writer can have rows in the new extent.
                extentOpens?.opening(id)
                YouTrackDbRelationshipEvidenceReader.openNativeExtent(session, id).use { rows ->
                    while (rows.hasNext()) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException("Endpoint preparation interrupted")
                        val row = rows.next()
                        val rid = row.identity
                        check(rid.collectionId == id && seen.add(rid)) { "Unexpected edge $rid in [$label]" }
                        // A pending edge can disappear entirely after create/delete and callback processing.
                        if (tx.getRecordEntry(rid) == null) {
                            check(rid.isPersistent) { "Unowned temporary edge $rid" }
                            buckets.add(read(row, label))
                        }
                    }
                }
            }
            base[label] = buckets
        }
        guard()
        check(tx.mutationVersion == before) { "Caller changed during endpoint preparation" }
    }

    fun guard() {
        check(session.isActiveOnCurrentThread && session.activeTransactionOrNull === tx && tx.isActive &&
            (ownedSchema?.isCurrent(session) ?: (session.txSchemaState == null)) &&
            session.effectiveReadAtomicOperation === tx.atomicOperation && !tx.isCallBackProcessingInProgress &&
            session.hooks.isEmpty()) { "Relationship operation requires the original active caller view" }
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Relationship operation interrupted")
    }

    // Several writes to an already dirty row can share one native mutation version.
    fun stamp(): Long {
        guard()
        if (version == tx.mutationVersion && dirty.size == tx.recordOperationsCount &&
            dirty.all { (row, counter) ->
                ownedSchema?.work?.let { it.dirtyChecks++ }
                row.dirtyCounter == counter
            }) return generation
        version = -1L
        pending.clear()
        dirty.clear()
        for (operation in tx.recordOperationsInternal) {
            ownedSchema?.work?.let { it.operations++ }
            val row = operation.record
            dirty.add(row to row.dirtyCounter)
            if (operation.type == RecordOperation.DELETED) continue
            val label = owners[row.identity.collectionId] ?: continue
            pending.getOrPut(label) { Buckets() }.add(read(row, label))
        }
        version = tx.mutationVersion
        return ++generation
    }

    fun edges(label: String, endpoint: RID, outgoing: Boolean): List<Edge> {
        fun Buckets.at() = (if (outgoing) this.outgoing else incoming)[endpoint].orEmpty()
        val stored = base.getValue(label).at()
        if (dirty.isEmpty()) return stored
        val added = pending[label]?.at().orEmpty()
        if (stored.isEmpty()) return added
        return buildList {
            for (edge in stored) if (tx.getRecordEntry(edge.rid) == null) add(edge)
            addAll(added)
        }
    }

    /** Complete selected extent in the same live view as the endpoint buckets. */
    fun visitScopeEdges(label: String, visit: (Edge) -> Unit) {
        val version = stamp()
        for (edges in base.getValue(label).outgoing.values) {
            for (edge in edges) if (tx.getRecordEntry(edge.rid) == null) visit(edge)
        }
        for (edges in pending[label]?.outgoing?.values.orEmpty()) edges.forEach(visit)
        check(stamp() == version) { "Caller changed while reading relationship extent [$label]" }
    }

    fun read(row: RecordAbstract, label: String): Edge {
        check(row is EdgeEntityImpl && row.getImmutableSchemaClass(session)?.name == label &&
            owners[row.identity.collectionId] == label) { "Wrong edge class for ${row.identity}: expected [$label]" }
        fun endpoint(name: String): RID {
            val value = row.rawEntries.singleOrNull { it.key == name && it.value.exists() }?.value?.value
            check(value is RID && (value.isPersistent || tx.getRecord(value) != null)) {
                "Invalid raw $name on [$label] edge ${row.identity}"
            }
            return value
        }
        return Edge(row.identity, endpoint("out"), endpoint("in"))
    }
}
