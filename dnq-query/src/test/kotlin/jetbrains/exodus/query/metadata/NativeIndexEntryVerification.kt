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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.Index
import java.util.concurrent.CancellationException

/** A canonical index key (including collation), paired with its committed source RID. */
internal data class NativeIndexEntry(val key: Any?, val source: RID) {
    // CompositeKey preserves arity and order; compare binary scalar components by value.
    override fun equals(other: Any?): Boolean = this === other ||
        (other is NativeIndexEntry && source == other.source && keysEqual(key, other.key))

    override fun hashCode(): Int = 31 * source.hashCode() + when (val value = key) {
        is CompositeKey -> value.keys.fold(1) { hash, part -> 31 * hash + part.componentHash() }
        else -> value.componentHash()
    }
}

private fun keysEqual(left: Any?, right: Any?): Boolean {
    if (left is CompositeKey && right is CompositeKey) {
        val first = left.keys
        val second = right.keys
        return first.size == second.size && first.indices.all { componentsEqual(first[it], second[it]) }
    }
    return componentsEqual(left, right)
}

private fun componentsEqual(left: Any?, right: Any?): Boolean =
    if (left is ByteArray && right is ByteArray) left.contentEquals(right) else left == right

private fun Any?.componentHash(): Int = if (this is ByteArray) contentHashCode() else hashCode()

internal data class ExpectedNativeIndexEntries(
    val definition: NativeIndexDefinition,
    val entries: Set<NativeIndexEntry>
)

internal sealed interface NativeIndexEntryCheck {
    data object Verified : NativeIndexEntryCheck
    data class DefinitionRejected(val check: IndexDefinitionCheck) : NativeIndexEntryCheck
    data class Unreadable(val cause: RuntimeException) : NativeIndexEntryCheck
    data class Different(
        val missingCount: Int,
        val unexpectedCount: Long,
        val missingExample: NativeIndexEntry?,
        val unexpectedExample: NativeIndexEntry?
    ) : NativeIndexEntryCheck
}

/**
 * Verify each required backing in plan order. The caller supplies one fresh committed transaction
 * with exclusive access and unfiltered index visibility. Its expectations must be complete and
 * derived from independent source/relationship evidence in that transaction, never from the
 * index or its extractor. Use CompositeKey in declared order for tuples (including null
 * components); a standalone null key is null. Do not retain proof across commits.
 */
internal fun DatabaseSessionEmbedded.verifyNativeIndexEntries(
    plan: List<ExpectedNativeIndexEntries>
): List<NativeIndexEntryCheck> {
    check(isTxActive) { "Index entry verification requires an active caller transaction" }
    val origin = CommittedIndexView(this)
    if (plan.isEmpty()) return emptyList()
    val names = HashSet<String>(plan.size)
    for ((definition) in plan) require(names.add(definition.name)) {
        "Multiple entry expectations for ${definition.name}"
    }
    return inPhysicalIndexView({ check ->
        val rejected = NativeIndexEntryCheck.DefinitionRejected(check)
        List(plan.size) { rejected }
    }) { view ->
        plan.map { (definition, entries) ->
            view.withCompatibleNativeIndex(definition, NativeIndexEntryCheck::DefinitionRejected) { index ->
                compareEntries(index, HashSet(entries))
            }
        }
    }.also { origin.requireCurrent(this) }
}

/** Only after compatible comparison in this view. Recheck that the same roster handle is still installed. */
internal fun PhysicalIndexView.compareEntries(name: String, remaining: MutableSet<NativeIndexEntry>): NativeIndexEntryCheck =
    compareCatalog(name, NativeIndexEntryCheck::DefinitionRejected) { index ->
        session.compareEntries(checkNotNull(index), remaining)
    }

/** Consume the diagnostic's private expectation set without copying its source inventory. */
internal fun DatabaseSessionEmbedded.compareEntries(
    index: Index, remaining: MutableSet<NativeIndexEntry>
): NativeIndexEntryCheck {
    var unexpectedCount = 0L
    var unexpectedExample: NativeIndexEntry? = null
    fun consume(key: Any?, source: RID) {
        val entry = NativeIndexEntry(key, source)
        // A second observation of the same pair is unexpected too.
        if (!remaining.remove(entry)) {
            unexpectedCount++
            if (unexpectedExample == null) unexpectedExample = entry
        }
    }

    try {
        index.stream(this).use { entries ->
            for (pair in entries) consume(pair.first, pair.second)
        }
        // The regular stream omits standalone nulls, but contains composite keys with null components.
        index.getNullKeyRids(this, true).use { rids ->
            for (rid in rids) consume(null, rid)
        }
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        return NativeIndexEntryCheck.Unreadable(e)
    }

    return if (remaining.isEmpty() && unexpectedCount == 0L) NativeIndexEntryCheck.Verified
    else NativeIndexEntryCheck.Different(remaining.size, unexpectedCount, remaining.firstOrNull(), unexpectedExample)
}
