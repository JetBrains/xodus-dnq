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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.INCOMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.UNVERIFIABLE

/** Preserve logical requests alongside the result of the declaration consumer's binding checks. */
internal class BoundPhaseIndex(val modeled: PhysicalIndexDefinition, val native: NativeIndexDefinition?) {
    val name = checkNotNull(native?.name ?: modeled.name)
    fun compare(view: PhysicalIndexView) = if (native == null) view.compareScalarOnVertexScope(modeled) else view.compareNative(native)
}

/**
 * Compare the plan's catalog definitions, build missing selections, and check each new definition
 * in a fresh view. Trust native population and uniqueness enforcement; neither path reads contents.
 * The caller owns exclusive access and readiness after an uncertain operation. [beforeCreate]
 * may persist that obligation but must not change the prepared schema or leave a transaction open.
 */
internal fun DatabaseSessionEmbedded.buildVerifiedIndexPhase(
    selected: Set<String>,
    requiredInstalled: Set<String>,
    resolve: (PhysicalIndexView) -> List<BoundPhaseIndex>,
    beforeCreate: (String) -> Unit = {},
    duplicate: (ModelIndexDefinition, RecordDuplicatedException) -> Throwable
) {
    check(!isTxActive) { "A verified index phase requires a fresh committed view" }
    require(selected.none { it in requiredInstalled }) { "Cannot select an earlier required index" }
    val due = selected + requiredInstalled
    val missing = withTx {
        val origin = CommittedIndexView(this)
        inPhysicalIndexView({ throw it.rejection("catalog") }) { view ->
            val indexes = resolve(view)
            origin.requireCurrent(this)
            val names = HashSet<String>()
            val missing = mutableListOf<BoundPhaseIndex>()
            for (index in indexes) {
                val name = index.name
                require(names.add(name)) { "Conflicting index name '$name'" }
                val result = index.compare(view)
                when (result.status) {
                    COMPATIBLE -> Unit
                    CONFIRMED_MISSING -> {
                        check(name !in requiredInstalled) { "Required index '$name' is missing" }
                        if (name in selected) missing.add(index)
                    }
                    INCOMPATIBLE, UNVERIFIABLE -> throw result.rejection(name)
                }
            }
            require(names.containsAll(due)) { "Unknown index phase names: ${due - names}" }
            origin.requireCurrent(this)
            missing
        }
    }
    createKnownMissingIndexes(missing, beforeCreate, confirmFailedFill = true, duplicate = duplicate)
    if (missing.isNotEmpty()) withTx {
        inPhysicalIndexView({ throw it.rejection("built indexes") }) { view ->
            for (index in missing) {
                val result = index.compare(view)
                if (result.status != COMPATIBLE) throw result.rejection(index.name)
            }
        }
    }
}

/**
 * Apply already selected, known-absent definitions outside a transaction. The caller must
 * reconcile the committed catalog after this returns, including after an attributed duplicate.
 */
internal fun DatabaseSessionEmbedded.createKnownMissingIndexes(
    indexes: List<BoundPhaseIndex>,
    beforeCreate: (String) -> Unit = {},
    confirmFailedFill: Boolean = false,
    duplicate: (ModelIndexDefinition, RecordDuplicatedException) -> Throwable,
) {
    check(!isTxActive) { "Non-transactional index creation requires no active transaction" }
    for (index in indexes) {
        beforeCreate(index.name)
        check(!isTxActive) { "Non-transactional index creation requires no active transaction" }
        try {
            createVerifiedIndex(index, confirmFailedFill)
        } catch (failure: RecordDuplicatedException) {
            if (failure.indexName != index.name || !index.modeled.backing.unique) throw failure
            throw duplicate(index.modeled.backing, failure)
        }
    }
}

internal fun IndexDefinitionCheck.rejection(name: String) =
    IllegalStateException("Index '$name': $status. $detail", cause)

private fun DatabaseSessionEmbedded.createVerifiedIndex(index: BoundPhaseIndex, confirmFailedFill: Boolean) {
    val definition = index.modeled
    val native = index.native
    val name = index.name
    val owner = checkNotNull(schema.getClass(definition.backing.owner))
    val kind = if (definition.backing.unique) "UNIQUE" else "NOTUNIQUE"
    val keys = (native?.specifications() ?: definition.keys.map { checkNotNull(it) }).toTypedArray()
    val options: Map<String, Any> = mapOf("ignoreNullValues" to !definition.backing.includesNulls)
    try {
        owner.createIndex(name, kind, null, options, *keys)
    } catch (failure: RecordDuplicatedException) {
        // Only an attributed duplicate is a known failed fill. An uncertain engine outcome
        // may have left a live registration and must be reconciled by the caller.
        if (definition.backing.unique && failure.indexName == name) {
            try {
                check(!isTxActive) { "Failed index cleanup requires no active transaction" }
                // Preflight proved this exact name absent. Exclusive access means any
                // registration left by this create belongs to this attempt.
                if (schema.indexExists(name)) sharedContext.indexManager.dropIndex(this, name)
                if (confirmFailedFill) withTx {
                    val result = it.inPhysicalIndexView({ failure -> failure }) { view ->
                        if (native == null) view.compareScalar(definition) else view.compareNative(native)
                    }
                    if (result.status != CONFIRMED_MISSING) throw IllegalStateException(
                        "Could not confirm absence after failed build of '$name'", result.rejection(name)
                    )
                }
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
        }
        throw failure
    }
}
