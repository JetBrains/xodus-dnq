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

import java.util.IdentityHashMap

/**
 * One surviving modeled backing with its requests and ordered physical key names.
 * A null key marks an unresolved helper name and leaves [name] unresolved.
 * [coverage] keeps each request's declared position and original field order.
 * [backing] retains the desired field evidence, not an installed binding.
 */
internal data class PhysicalIndexDefinition(
    val backing: ModelIndexDefinition,
    val keys: List<String?>,
    val name: String?,
    val coverage: List<ModelIndexCoverage>
)

/**
 * Lower names without touching the database. For each addressed request, [linkHelperKeys]
 * supplies one entry per link at its zero-based position in the full declared field list.
 * A null map or value leaves the corresponding names unresolved. Every request on a backing
 * must agree on each name. These candidates do not verify installed bindings.
 */
internal fun lowerPhysicalIndexPlan(
    plan: ModelIndexPlan,
    separatelyManagedNames: Collection<String> = emptyList(),
    linkHelperKeys: (ModelIndexCoverage) -> Map<Int, String?>? = { null }
): List<PhysicalIndexDefinition> =
    lowerPhysicalIndexDefinitions(plan, linkHelperKeys).also { requireDistinctPhysicalIndexNames(it, separatelyManagedNames) }

/** Keep colliding names for read-only diagnostics and leave every link field unresolved. */
internal fun lowerIndexDefinitionsForComparison(plan: ModelIndexPlan): List<PhysicalIndexDefinition> =
    lowerPhysicalIndexDefinitions(plan) { null }

private fun lowerPhysicalIndexDefinitions(
    plan: ModelIndexPlan,
    linkHelperKeys: (ModelIndexCoverage) -> Map<Int, String?>?
): List<PhysicalIndexDefinition> {
    // The planner shares by backing identity. Equal unresolved definitions can still be distinct.
    val coverageByBacking = IdentityHashMap<ModelIndexDefinition, MutableList<ModelIndexCoverage>>()
    for (backing in plan.required) {
        require(coverageByBacking.put(backing, ArrayList()) == null) { "Repeated backing on ${backing.owner}" }
    }
    for (entry in plan.coverage) {
        val coverage = requireNotNull(coverageByBacking[entry.backing]) {
            "Missing surviving backing on ${entry.backing.owner} for request on ${entry.request.owner}"
        }
        coverage += entry
    }

    return plan.required.map { backing ->
        val coverage = coverageByBacking.getValue(backing)
        val keys = lowerIndexKeys(backing, coverage, linkHelperKeys)
        val knownKeys = keys.filterNotNull()
        val name = if (knownKeys.size == keys.size) legacyIndexName(backing.owner, knownKeys, backing.unique) else null
        PhysicalIndexDefinition(backing, keys, name, coverage)
    }
}

internal fun requireDistinctPhysicalIndexNames(
    plan: List<PhysicalIndexDefinition>,
    separatelyManagedNames: Collection<String> = emptyList()
): Set<String> {
    val reserved = separatelyManagedNames.toHashSet()
    val byName = HashMap<String, PhysicalIndexDefinition>()
    for (definition in plan) {
        val name = definition.name ?: continue
        require(name !in reserved) {
            "Planned index '$name' conflicts with a separately managed index name"
        }
        val previous = byName.putIfAbsent(name, definition)
        if (previous != null) {
            throw IllegalArgumentException(
                "Planned index '$name' on ${definition.backing.owner} ${definition.keys} conflicts with " +
                    "'${previous.name}' on ${previous.backing.owner} ${previous.keys}"
            )
        }
    }
    return byName.keys
}

private fun lowerIndexKeys(
    backing: ModelIndexDefinition,
    coverage: List<ModelIndexCoverage>,
    linkHelperKeys: (ModelIndexCoverage) -> Map<Int, String?>?
): List<String?> {
    val fields = backing.fields
    require(fields.isNotEmpty()) { "Empty index key list on ${backing.owner}" }
    val seenFields = HashSet<IndexFieldDeclaration>()
    val scalarKeys = HashSet<String>()
    val keys = fields.mapTo(ArrayList<String?>(fields.size)) { component ->
        val field = component.field
        require(field.databaseName.isNotEmpty() && seenFields.add(field)) {
            "Empty or repeated index field '${field.databaseName}' on ${backing.owner}"
        }
        if (field.isProperty) {
            require(scalarKeys.add(field.databaseName)) {
                "Repeated physical index key '${field.databaseName}' on ${backing.owner}"
            }
            field.databaseName
        } else null
    }
    if (scalarKeys.size != fields.size) {
        val positions = keys.indices.filter { keys[it] == null }
        for ((requestIndex, entry) in coverage.withIndex()) {
            val helpers = if ((entry.declaredIndexPosition ?: -1) >= 0 && entry.request.fields == fields) {
                linkHelperKeys(entry)
            } else null
            if (helpers == null) {
                for (position in positions) keys[position] = null
                continue
            }
            require(helpers.size == positions.size) {
                "Expected ${positions.size} ordered link helper keys on ${entry.request.owner}"
            }
            val seenHelpers = HashSet<String>()
            for (position in positions) {
                require(position in helpers) {
                    "Expected link helper key at field position $position on ${entry.request.owner}"
                }
                val key = helpers[position]
                require(key == null || (key.isNotEmpty() && key !in scalarKeys && seenHelpers.add(key))) {
                    "Empty or repeated physical index key '$key' on ${entry.request.owner}"
                }
                if (requestIndex == 0) keys[position] = key else if (keys[position] != key) keys[position] = null
            }
        }
    }
    return keys
}
