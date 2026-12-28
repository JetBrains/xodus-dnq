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

/** Only layout changes made by the operation-local writer are admitted into its endpoint views. */
internal class OwnedRelationshipSchema(private val session: DatabaseSessionEmbedded) {
    private val tx = session.activeTransaction
    private val atomic = checkNotNull(tx.atomicOperation)
    private var schemaState = session.txSchemaState
    var work: RelationshipWork? = null
    var editEpoch = 0L
        private set

    fun changed() {
        check(isCurrent(session)) { "Relationship change lost the owned writer" }
        editEpoch++
    }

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
        changed()
    }

    fun claimNewLayout(labels: Set<String>): OwnedNewRelationshipLayout {
        check(ownsTransaction(session)) { "New relationship schema lost the owned writer" }
        schemaState = checkNotNull(session.txSchemaState) { "Expected transaction-local relationship schema" }
        changed()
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

/** Transaction custody and edge-class metadata, without opening native record extents. */
internal class YouTrackDbRelationshipEndpoints(
    private val session: DatabaseSessionEmbedded, labels: Set<String>,
    newLayout: OwnedNewRelationshipLayout?, private val ownedSchema: OwnedRelationshipSchema?,
) {
    data class Stamp(val nativeVersion: Long, val writerEpoch: Long)
    private val tx = session.activeTransaction

    init {
        check(newLayout == null || labels == newLayout.labels) { "Invalid new relationship extent scope" }
        guard()
        val schema = session.schema
        for (label in labels) {
            val cls = checkNotNull(schema.getClass(label)) { "Missing edge [$label]" }
            check(cls.name == label && cls.isEdgeType && !cls.isAbstract && cls.collectionIds.isNotEmpty()) {
                "No concrete edge extent for [$label]"
            }
            for (id in cls.collectionIds) {
                val owned = if (newLayout == null) id >= 0 && schema.getClassByCollectionId(id)?.name == label
                    else newLayout.ownsCollection(session, label, id)
                check(owned) { "Uncertain extent owner: $id for [$label]" }
            }
        }
    }

    fun guard() {
        check(session.isActiveOnCurrentThread && session.activeTransactionOrNull === tx && tx.isActive &&
            (ownedSchema?.isCurrent(session) ?: (session.txSchemaState == null)) &&
            session.effectiveReadAtomicOperation === tx.atomicOperation && !tx.isCallBackProcessingInProgress &&
            session.hooks.isEmpty()) { "Relationship operation requires the original active caller view" }
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Relationship operation interrupted")
    }

    fun stamp(): Stamp {
        guard()
        return Stamp(tx.mutationVersion, ownedSchema?.editEpoch ?: 0L)
    }
}
