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
package jetbrains.exodus.migrate

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.shaded.exodus.bindings.LongBinding
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import jetbrains.shaded.exodus.entitystore.PersistentStoreTransaction
import jetbrains.shaded.exodus.env.Cursor
import jetbrains.shaded.exodus.env.StoreConfig
import java.util.Locale

/** Copies the pinned engine's comparison rule. Dependency upgrades require compatibility checks. */
internal fun normalizedMigrationSequenceName(name: String): String = name.uppercase(Locale.ROOT)

/** Saved rows establish presence. Getter-only handles and unsaved cache values are not migration input. */
internal fun migrationSequenceState(source: PersistentEntityStore): Map<String, Long> = source.withReadonlyTx { tx ->
    migrationSequenceState(source, tx as PersistentStoreTransaction)
}

internal fun migrationSequenceState(
    source: PersistentEntityStore, tx: PersistentStoreTransaction, typed: Boolean = false
): Map<String, Long> {
    val environment = source.environment
    val rawTx = tx.environmentTransaction
    val saved = linkedMapOf<String, Long>()
    if (environment.storeExists("sequences", rawTx)) {
        val cursor = environment.openStore("sequences", StoreConfig.USE_EXISTING, rawTx).openCursor(rawTx)
        readSavedMigrationSequences(cursor, saved, typed)
    }
    val prefix = source.name
    val localPrefix = "$prefix.entities.sequences#"
    val irrelevant = setOf(
        "$prefix.property.types.sequence", "$prefix.link.types.sequence",
        "$prefix.property.custom.types.sequence", "blob.handles.sequence"
    )
    val planned = linkedMapOf<String, Long>()
    val normalized = HashMap<String, String>()
    fun add(name: String, value: Long) {
        val nativeName = normalizedMigrationSequenceName(name)
        val previous = normalized.putIfAbsent(nativeName, name)
        val message = { "Sequence destination collision: $previous and $name -> $nativeName" }
        if (typed) requireMigrationDestination(previous == null, message) else require(previous == null, message)
        planned[name] = value
    }
    add(CLASS_ID_SEQUENCE_NAME, saved["$prefix.entity.types.sequence"] ?: -1L)
    for (type in tx.entityTypes) {
        add(localEntityIdSequenceName(type), saved["$localPrefix${source.getEntityTypeId(type)}"] ?: -1L)
    }
    for ((name, value) in saved) {
        val suffix = name.removePrefix(localPrefix)
        val localAllocator = name.startsWith(localPrefix) &&
            suffix.toIntOrNull()?.let { it >= 0 && it.toString() == suffix } == true
        if (name == "$prefix.entity.types.sequence" || name in irrelevant || localAllocator) continue
        add(name, value)
    }
    return planned
}

internal fun readSavedMigrationSequences(cursor: Cursor, saved: MutableMap<String, Long>, typed: Boolean) {
    val read = {
        while (cursor.next) {
            val key = cursor.key
            val name = String(key.bytesUnsafe, 0, key.length, Charsets.UTF_8)
            saved[name] = LongBinding.compressedEntryToLong(cursor.value)
        }
    }
    if (typed) withTypedRelease(cursor::close, TypedReleaseKind.SEQUENCE_CURSOR_CLOSE, read)
    else cursor.use { read() }
}

internal fun DatabaseSessionEmbedded.createTypedMigrationSequences(starts: Map<String, Long>) {
    val sequences = metadata.sequenceLibrary
    val missing = starts.filterKeys { sequences.getSequence(it) == null }
    if (missing.isEmpty()) return

    val side = copy()
    checkTypedCopy(side !== this, "Typed migration requires a distinct sequence side session")
    withTypedSequenceSide(
        isIdle = { !side.isTxActive },
        rollback = { side.activeTransactionOrNull?.rollback() },
        close = side::close,
        recoverSide = { side.metadata.sequenceLibrary.load() },
        recoverParent = {
            checkTypedCopy(!isTxActive, "Typed sequence cache recovery requires an idle session")
            sequences.load()
        }
    ) {
        val sideSequences = side.metadata.sequenceLibrary
        side.begin()
        for ((name, start) in missing) {
            if (sideSequences.getSequence(name) != null) continue
            sideSequences.createSequence(name, DBSequence.SEQUENCE_TYPE.ORDERED,
                DBSequence.CreateParams().setStart(start))
        }
        side.activeTransactionOrNull?.commit()
    }
}

internal fun withTypedSequenceSide(
    isIdle: () -> Boolean, rollback: () -> Unit, close: () -> Unit,
    recoverSide: () -> Unit, recoverParent: () -> Unit, work: () -> Unit
) {
    var recoverFromParent = false
    try {
        withTypedRelease(close, TypedReleaseKind.SEQUENCE_CLOSE) {
            checkTypedCopy(isIdle(), "Typed migration requires an idle sequence side session")
            try {
                withTypedRelease(rollback, TypedReleaseKind.SEQUENCE_ROLLBACK, work)
            } catch (failure: Throwable) {
                // Creation can publish uncommitted handles. Reload only from a known idle view.
                finishTypedRelease(failure, TypedReleaseKind.SEQUENCE_RECOVERY) {
                    if (isIdle()) recoverSide() else recoverFromParent = true
                }
                throw failure
            }
        }
    } catch (failure: Throwable) {
        if (recoverFromParent) finishTypedRelease(failure, TypedReleaseKind.SEQUENCE_RECOVERY, recoverParent)
        throw failure
    }
}
