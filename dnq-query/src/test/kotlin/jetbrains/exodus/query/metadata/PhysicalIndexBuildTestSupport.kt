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

internal fun DatabaseSessionEmbedded.buildFixtureScalarIndexes(
    plan: List<PhysicalIndexDefinition>,
    selected: Set<String>,
    requiredInstalled: Set<String>,
) = buildVerifiedIndexPhase(selected, requiredInstalled, { plan.map { BoundPhaseIndex(it, null) } }) { _, failure -> failure }

internal fun DatabaseSessionEmbedded.verifyFixtureScalarIndexes(
    plan: List<PhysicalIndexDefinition>,
    requiredInstalled: Set<String>,
) = buildFixtureScalarIndexes(plan, emptySet(), requiredInstalled)

/** Feed the fixtures' selected scalar definitions into the ordinary schema startup planner. */
internal fun DatabaseSessionEmbedded.applyFixtureStartupIndexes(
    plan: List<PhysicalIndexDefinition>,
    selected: Set<String>,
    allowNonTransactionalIndexFallback: Boolean,
): Set<String> {
    val requests = plan.filter { it.name in selected }.groupBy { it.backing.owner }.mapValues { (owner, definitions) ->
        definitions.mapTo(linkedSetOf()) {
            DeferredIndex(owner, checkNotNull(it.name), it.keys.mapTo(linkedSetOf()) { key -> checkNotNull(key) }, it.backing.unique)
        }
    }
    val build = planIndexCreation(SchemaApplicationResult(requests), allowNonTransactionalIndexFallback)
    applyIndices(build.transactional)
    return buildSet {
        for (indexes in build.nonTransactional.values) for (index in indexes) add(index.indexName)
    }
}
