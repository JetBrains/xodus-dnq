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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType

/**
 * A mapped field in the context of the class requesting the index.
 * [comparison] identifies the full comparison semantics, including collation.
 * [options] contains any additional field options. An empty map means none.
 * Null evidence is unknown, not a match for another unknown.
 */
internal data class ModelIndexField(
    val field: IndexFieldDeclaration,
    val declaration: DeclarationPropertyId?,
    val keyType: EngineType,
    val comparison: String?,
    val optional: Boolean?,
    val options: Map<String, String>?
) {
    val resolved: Boolean
        get() = declaration != null && comparison != null && optional != null && options != null
}

/**
 * Only eligible mapped scalars belong here. A missing exact intent is not DEFAULT.
 * Model-only inputs can already establish eligibility to match ancestors. Declaration adapters
 * set [allowAncestorReuse] from getter proof for this requester and slot.
 */
internal data class ModelIndexScalar(
    val field: ModelIndexField, val intent: IndexingIntent?, val allowAncestorReuse: Boolean = true
)

/** [declaredIndexPosition] is the zero-based ordinal in the owner's current index declarations. */
internal data class ExplicitModelIndex(
    val fields: List<ModelIndexField>,
    val unique: Boolean,
    val declaredIndexPosition: Int? = null
)

/**
 * [scalars] includes inherited requests as resolved on this class.
 * [explicit] contains declarations in this scope, including independent nonunique pins.
 * [coveredBy] names owners whose modeled index scope provably includes this class.
 * Scope evidence alone does not establish ancestry, and ancestry alone does not establish scope.
 */
internal data class ModelIndexType(
    val name: String,
    val parent: String? = null,
    val coveredBy: Set<String> = emptySet(),
    val scalars: List<ModelIndexScalar> = emptyList(),
    val explicit: List<ExplicitModelIndex> = emptyList()
)

internal data class ModelIndexDefinition(
    val owner: String,
    val fields: List<ModelIndexField>,
    val unique: Boolean
) {
    val includesNulls: Boolean get() = true
}

internal enum class ModelIndexOrigin { EXPLICIT, AUTOMATIC }

/** Use [request]'s owner and ordered fields with [declaredIndexPosition] to locate a declared field. */
internal data class ModelIndexCoverage(
    val origin: ModelIndexOrigin,
    val request: ModelIndexDefinition,
    val backing: ModelIndexDefinition,
    val declaredIndexPosition: Int? = null
)

internal data class ModelIndexPlan(
    val required: List<ModelIndexDefinition>,
    val coverage: List<ModelIndexCoverage>
)

/**
 * Process parents before children and explicit declarations before automatic requests.
 * Only resolved survivors enter the lookup. A child must prove coverage by the
 * actual owner, even if an intermediate request already has a backing of its own.
 */
internal fun planModelIndexes(types: Collection<ModelIndexType>, autoIndex: Boolean): ModelIndexPlan {
    val byName = types.associateBy { it.name }
    require(byName.size == types.size) { "Duplicate index owner" }
    val required = mutableListOf<ModelIndexDefinition>()
    val reusable = mutableMapOf<ModelIndexDefinition, ModelIndexDefinition>()
    val coverage = mutableListOf<ModelIndexCoverage>()

    for (type in parentFirst(byName)) {
        fun record(
            request: ModelIndexDefinition, origin: ModelIndexOrigin, declaredIndexPosition: Int? = null,
            allowAncestorReuse: Boolean = false
        ) {
            // Equal unknowns do not justify sharing, even for an exact local match.
            val resolved = request.fields.all { it.resolved }
            val backing = when {
                !resolved -> null
                origin == ModelIndexOrigin.EXPLICIT -> reusable[request]
                else -> coveringIndex(request, type, byName, reusable, allowAncestorReuse)
            }
            if (backing == null) {
                required += request
                if (resolved) reusable[request] = request
            }
            coverage += ModelIndexCoverage(origin, request, backing ?: request, declaredIndexPosition)
        }

        for (index in type.explicit) {
            val request = ModelIndexDefinition(type.name, index.fields.toList(), index.unique)
            record(request, ModelIndexOrigin.EXPLICIT, index.declaredIndexPosition)
        }
        for (scalar in type.scalars) {
            if (!scalar.requestsIndex(type.name, autoIndex)) continue
            val request = ModelIndexDefinition(type.name, listOf(scalar.field), unique = false)
            record(request, ModelIndexOrigin.AUTOMATIC, allowAncestorReuse = scalar.allowAncestorReuse)
        }
    }
    return ModelIndexPlan(required, coverage)
}

private fun ModelIndexScalar.requestsIndex(owner: String, autoIndex: Boolean): Boolean = when (intent) {
    IndexingIntent.DEFAULT -> autoIndex && field.keyType != EngineType.BOOLEAN
    IndexingIntent.FORCE_ON -> true
    IndexingIntent.FORCE_OFF -> false
    else -> throw IllegalArgumentException("Unknown indexing intent for $owner.${field.field.databaseName}")
}

private fun coveringIndex(
    request: ModelIndexDefinition,
    type: ModelIndexType,
    byName: Map<String, ModelIndexType>,
    reusable: Map<ModelIndexDefinition, ModelIndexDefinition>,
    allowAncestorReuse: Boolean
): ModelIndexDefinition? {
    // Definition equality compares the complete ordered key, not just its database names.
    reusable[request]?.let { return it }
    reusable[request.copy(unique = true)]?.let { return it }

    // An ancestor cannot supply a local scalar or an inherited scalar without reuse proof.
    if (!allowAncestorReuse || request.fields.single().declaration?.owner == type.name) return null

    var ancestor = type.parent
    while (ancestor != null) {
        if (ancestor in type.coveredBy) {
            val inherited = request.copy(owner = ancestor)
            reusable[inherited]?.let { return it }
            reusable[inherited.copy(unique = true)]?.let { return it }
        }
        ancestor = byName[ancestor]?.parent
    }
    return null
}

/** Walk each new parent chain iteratively so inheritance depth does not consume the call stack. */
private fun parentFirst(byName: Map<String, ModelIndexType>): List<ModelIndexType> {
    val ordered = mutableListOf<ModelIndexType>()
    val done = mutableSetOf<String>()
    for (name in byName.keys.sorted()) {
        val chain = linkedSetOf<String>()
        var current = byName[name]
        while (current != null && current.name !in done) {
            val owner = current.name
            require(chain.add(owner)) { "Cyclic index hierarchy at $owner" }
            current = byName[current.parent]
        }
        for (owner in chain.reversed()) {
            ordered += byName.getValue(owner)
            done += owner
        }
    }
    return ordered
}
