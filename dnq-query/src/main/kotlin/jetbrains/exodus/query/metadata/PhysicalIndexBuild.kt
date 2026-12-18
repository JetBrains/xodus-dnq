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
        if (definition.name in selected) createPhysicalIndex(definition, transactional = false)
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
    for (definition in transactional) createPhysicalIndex(definition, transactional = true)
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

private fun DatabaseSessionEmbedded.createPhysicalIndex(definition: PhysicalIndexDefinition, transactional: Boolean) {
    val name = checkNotNull(definition.name)
    val owner = checkNotNull(schema.getClass(definition.backing.owner))
    val kind = if (definition.backing.unique) "UNIQUE" else "NOTUNIQUE"
    val keys = definition.keys.map { checkNotNull(it) }.toTypedArray()
    val options: Map<String, Any> = mapOf("ignoreNullValues" to false)
    try {
        owner.createIndex(name, kind, null, options, *keys)
    } catch (failure: Throwable) {
        if (!transactional) {
            try {
                check(!isTxActive) { "Failed index cleanup requires no active transaction" }
                // Preflight proved this exact name absent. Exclusive access means any
                // registration left by this create belongs to this attempt.
                if (schema.indexExists(name)) sharedContext.indexManager.dropIndex(this, name)
                withTx {
                    val result = it.comparePhysicalIndexes(listOf(definition)).single()
                    if (result.status != CONFIRMED_MISSING) {
                        throw IllegalStateException("Could not confirm absence after failed build of '$name'", result.failure())
                    }
                }
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
        }
        throw failure
    }
}
