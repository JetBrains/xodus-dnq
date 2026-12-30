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

internal data class PhysicalIndexComparison(
    val planned: PhysicalIndexDefinition,
    val status: PhysicalIndexStatus,
    val detail: String? = null,
    val cause: RuntimeException? = null
)

/**
 * Compare a preflighted plan in the caller's active transaction. A confirmed missing
 * index has resolved schema bindings and scope. This does not authorize or schedule a build.
 */
internal fun DatabaseSessionEmbedded.comparePhysicalIndexes(
    plan: List<PhysicalIndexDefinition>,
    reads: PhysicalIndexReads = LivePhysicalIndexReads
): List<PhysicalIndexComparison> =
    compareIndexCatalog(plan, reads, PhysicalIndexView::compareScalar) { planned, check ->
        PhysicalIndexComparison(planned, check.status, check.detail, check.cause)
    }

/**
 * Compare explicit native definitions in the caller's active transaction, in input order.
 * This verifies schema and catalog claims, not the relationship writer, entries or readiness.
 * It cannot supply results to the scalar build preflight.
 */
internal fun DatabaseSessionEmbedded.compareNativeIndexDefinitions(
    plan: List<NativeIndexDefinition>,
    reads: PhysicalIndexReads = LivePhysicalIndexReads
): List<IndexDefinitionCheck> =
    compareIndexCatalog(plan, reads, PhysicalIndexView::compareNative) { _, check -> check }

private fun <Definition, Result> DatabaseSessionEmbedded.compareIndexCatalog(
    plan: List<Definition>,
    reads: PhysicalIndexReads,
    compare: PhysicalIndexView.(Definition) -> IndexDefinitionCheck,
    result: (Definition, IndexDefinitionCheck) -> Result
): List<Result> {
    if (plan.isEmpty()) {
        check(isTxActive) { "Index comparison requires an active caller transaction" }
        return emptyList()
    }
    return inPhysicalIndexView({ check -> plan.map { result(it, check) } }, reads) { view ->
        plan.map { result(it, view.compare(it)) }
    }
}

/**
 * Require only an unused catalog name, before the fields of the planned index exist.
 * This is not a definition comparison or permission to build.
 */
internal fun DatabaseSessionEmbedded.requireAbsentPhysicalIndexCatalogName(
    name: String,
    reads: PhysicalIndexReads = LivePhysicalIndexReads,
) {
    val origin = CommittedIndexView(this)
    inPhysicalIndexView({ throw it.rejection(name) }, reads) { it.requireAbsentCatalogName(name) }
    origin.requireCurrent(this)
}
