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

/**
 * Build a selected phase of the full lowered plan after prerequisite commits.
 * The caller must hold exclusive access to the catalog and covered data through build and
 * verification. All bindings must be ready for comparison. Missing deferred backings may wait.
 * [requiredInstalled] names earlier backings that must already be compatible.
 */
internal fun DatabaseSessionEmbedded.buildPhysicalIndexPhase(
    plan: List<PhysicalIndexDefinition>,
    selected: Set<String>,
    requiredInstalled: Set<String>
) {
    check(!isTxActive) { "Non-transactional index creation must not run inside an active transaction" }
    val names = requireDistinctPhysicalIndexNames(plan)
    require(names.containsAll(selected) && names.containsAll(requiredInstalled)) { "Index phase names are not in the plan" }
    require(selected.none { it in requiredInstalled }) { "Selected indexes cannot also be required before the build" }
    val missing = withTx { it.preflightPhysicalIndexes(plan, requiredInstalled) }
    for (definition in missing) {
        if (definition.name in selected) createPhysicalIndex(definition, Creation.SCALAR)
    }
}

/**
 * Check the selected due backings in a fresh committed view, including every request they cover.
 * Also reject conflicts and unverifiable evidence elsewhere in the full lowered plan.
 * This verifies catalog definitions, not index contents or migration readiness.
 */
internal fun DatabaseSessionEmbedded.verifyPhysicalIndexPhase(
    plan: List<PhysicalIndexDefinition>,
    due: Set<String>
) {
    check(!isTxActive) { "Index phase verification requires a fresh transaction" }
    val names = requireDistinctPhysicalIndexNames(plan)
    require(names.containsAll(due)) { "Index verification names are not in the plan" }
    withTx { it.preflightPhysicalIndexes(plan, due) }
}

/**
 * Preflight the full plan and build the transactional subset of [selected] in the caller's
 * index transaction under exclusive access. The caller commits, then passes the returned names
 * and the same full plan to [buildPhysicalIndexPhase] for fresh preflight and tail creation.
 */
internal fun DatabaseSessionEmbedded.buildStartupPhysicalIndexesInTransaction(
    plan: List<PhysicalIndexDefinition>,
    selected: Set<String>,
    allowNonTransactionalIndexFallback: Boolean,
    createdClasses: Set<String>
): Set<String> {
    check(isTxActive) { "Transactional index creation requires an active caller transaction" }
    require(requireDistinctPhysicalIndexNames(plan).containsAll(selected)) { "Startup index names are not in the plan" }
    val missing = preflightPhysicalIndexes(plan, emptySet()).filter { it.name in selected }
    val emptyOwners = HashMap<String, Boolean>()
    val (transactional, tail) = missing.partition { definition ->
        !allowNonTransactionalIndexFallback || emptyOwners.getOrPut(definition.backing.owner) {
            canCreateIndexTransactionally(definition.backing.owner, createdClasses)
        }
    }
    for (definition in transactional) createPhysicalIndex(definition, Creation.TRANSACTIONAL)
    return tail.mapTo(LinkedHashSet()) { checkNotNull(it.name) }
}

private fun DatabaseSessionEmbedded.preflightPhysicalIndexes(
    plan: List<PhysicalIndexDefinition>,
    requiredInstalled: Set<String>
): List<PhysicalIndexDefinition> = comparePhysicalIndexes(plan).mapNotNull { result ->
    when (result.status) {
        COMPATIBLE -> null
        CONFIRMED_MISSING -> {
            check(result.planned.name !in requiredInstalled) { "Required index '${result.planned.name}' is missing" }
            result.planned
        }
        INCOMPATIBLE, UNVERIFIABLE -> throw result.failure()
    }
}

private fun PhysicalIndexComparison.failure() = IllegalStateException(
    "Index '${planned.name ?: planned.keys}' on ${planned.backing.owner}: $status. $detail", cause
)

/** Preserve logical requests alongside the result of the declaration consumer's binding checks. */
internal class BoundPhaseIndex(val modeled: PhysicalIndexDefinition, val native: NativeIndexDefinition?) {
    val name = checkNotNull(native?.name ?: modeled.name)
    fun compare(view: PhysicalIndexView) = if (native == null) view.compareScalar(modeled) else view.compareNative(native)
}

internal class BoundIndexPhase(
    val indexes: List<BoundPhaseIndex>,
    val readMembership: (Set<String>) -> VerifiedIndexMembership
)

/**
 * The caller supplies exclusivity from preparation through verification. Resolve every declaration
 * again in each committed view. No prior comparison, entry set or registration authorizes a build.
 * An empty selection verifies only, including after scripts or on reopen.
 */
internal fun DatabaseSessionEmbedded.buildVerifiedIndexPhase(
    selected: Set<String>,
    requiredInstalled: Set<String>,
    resolve: (PhysicalIndexView) -> BoundIndexPhase,
    duplicate: (ModelIndexDefinition, RecordDuplicatedException) -> Throwable
) {
    check(!isTxActive) { "A verified index phase requires a fresh committed view" }
    require(selected.none { it in requiredInstalled }) { "Cannot select an earlier required index" }
    val due = selected + requiredInstalled
    fun inspect(mayCreate: Set<String>): List<BoundPhaseIndex> = withTx {
        val tx = activeTransaction
        val version = tx.mutationVersion
        fun checkView() {
            check(activeTransactionOrNull === tx && tx.mutationVersion == version && hooks.isEmpty() &&
                tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty() && effectiveReadAtomicOperation === tx.atomicOperation
            ) { "Index evidence requires the same unmodified committed view without hooks" }
        }
        checkView()
        inPhysicalIndexView({ throw it.rejection("catalog") }) { view ->
            val phase = resolve(view)
            checkView()
            val names = HashSet<String>()
            val missing = mutableListOf<BoundPhaseIndex>()
            val sources = mutableListOf<IndexEntrySource>()
            for (index in phase.indexes) {
                val name = index.name
                require(names.add(name)) { "Conflicting index name '$name'" }
                val result = index.compare(view)
                when (result.status) {
                    COMPATIBLE -> Unit
                    CONFIRMED_MISSING -> if (name in due) {
                        check(name in mayCreate) { "Required index '$name' is missing" }
                        missing.add(index)
                    }
                    INCOMPATIBLE, UNVERIFIABLE -> throw result.rejection(name)
                }
                if (name !in due) continue
                val backing = index.modeled.backing
                val classes = when (val scope = view.nativeSourceScope(backing.owner, emptySet())) {
                    is NativeIndexScopeCheck.Resolved -> scope.sourceClasses
                    is NativeIndexScopeCheck.Rejected -> throw scope.check.rejection(name)
                }
                val fields = index.native?.components ?: backing.fields.map { NativeIndexComponent.Scalar(it) }
                sources.add(IndexEntrySource(name, classes, fields, backing.includesNulls, result.status == COMPATIBLE))
            }
            require(names.containsAll(due)) { "Unknown index phase names: ${due - names}" }
            val membership = phase.readMembership(due)
            checkView()
            for ((name, entries) in readIndexSources(sources, membership)) {
                when (val check = view.compareEntries(name, entries)) {
                    NativeIndexEntryCheck.Verified -> Unit
                    is NativeIndexEntryCheck.DefinitionRejected -> throw check.check.rejection(name)
                    is NativeIndexEntryCheck.Unreadable -> throw IllegalStateException("Cannot verify '$name'", check.cause)
                    is NativeIndexEntryCheck.Different -> error("Incomplete or unexpected index entries for '$name': $check")
                }
            }
            checkView()
            missing
        }
    }

    val missing = inspect(selected)
    for (index in missing) {
        try {
            createPhysicalIndex(index.modeled, Creation.VERIFIED, index.native)
        } catch (failure: RecordDuplicatedException) {
            if (failure.indexName != index.name || !index.modeled.backing.unique) throw failure
            throw duplicate(index.modeled.backing, failure)
        }
    }
    if (missing.isNotEmpty()) inspect(emptySet())
}

internal fun IndexDefinitionCheck.rejection(name: String) =
    IllegalStateException("Index '$name': $status. $detail", cause)

private enum class Creation { TRANSACTIONAL, SCALAR, VERIFIED }

private fun DatabaseSessionEmbedded.createPhysicalIndex(
    definition: PhysicalIndexDefinition, mode: Creation, native: NativeIndexDefinition? = null
) {
    val name = checkNotNull(native?.name ?: definition.name)
    val owner = checkNotNull(schema.getClass(definition.backing.owner))
    val kind = if (definition.backing.unique) "UNIQUE" else "NOTUNIQUE"
    val keys = (native?.specifications() ?: definition.keys.map { checkNotNull(it) }).toTypedArray()
    val options: Map<String, Any> = mapOf("ignoreNullValues" to !definition.backing.includesNulls)
    try {
        owner.createIndex(name, kind, null, options, *keys)
    } catch (failure: Throwable) {
        // Keep the existing scalar policy. For a verified phase only an attributed duplicate
        // is a known failed fill. Do not drop a registration after an uncertain engine outcome.
        if (mode == Creation.SCALAR || mode == Creation.VERIFIED && failure is RecordDuplicatedException &&
            definition.backing.unique && failure.indexName == name
        ) {
            try {
                check(!isTxActive) { "Failed index cleanup requires no active transaction" }
                // Preflight proved this exact name absent. Exclusive access means any
                // registration left by this create belongs to this attempt.
                if (schema.indexExists(name)) sharedContext.indexManager.dropIndex(this, name)
                withTx {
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
