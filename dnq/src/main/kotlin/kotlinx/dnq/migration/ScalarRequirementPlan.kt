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
package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import jetbrains.exodus.query.metadata.MigrationSlot
import kotlinx.dnq.util.ExpectedScalarClass

/** Physical flags apply to a whole declaring class. A logical requirement may cover only a subtree. */
internal class ScalarRequirementPlan(
    storage: Map<String, ExpectedStoredScalarClass>,
    declarations: Map<String, ExpectedScalarClass>,
    validateScopedRequirements: Boolean,
) {
    companion object {
        val EMPTY = ScalarRequirementPlan(emptyMap(), emptyMap(), false)
    }

    /** Fields checked on script writes unless a full final check of their extent is already due. */
    val onWrite: Map<String, Set<String>>
    /** Additional checks on exact concrete extents, never on every row of the declaring class. */
    val byExtent: Map<String, Map<MigrationSlot, PropertyType>>

    init {
        val writes = mutableMapOf<String, MutableSet<String>>()
        val extents = mutableMapOf<String, MutableMap<MigrationSlot, PropertyType>>()
        for ((context, type) in storage) {
            val logical = declarations[context]?.lookups
            for ((name, field) in type.lookups) {
                val physical = field.mandatory == true
                if (!physical) {
                    val lookup = logical?.get(name) ?: continue
                    if (!lookup.requirements.mandatory) continue
                    val owner = checkNotNull(lookup.owner) { "Unproved required property $context.$name" }
                    val slot = checkNotNull(field.slot)
                    check(slot.owner == owner.declaringClass && slot.name == owner.databaseName && field.type == owner.type) {
                        "Different logical and stored owners for $context.$name"
                    }
                    if (validateScopedRequirements) {
                        extents.getOrPut(context) { mutableMapOf() }[slot] = owner.type
                        continue
                    }
                }
                writes.getOrPut(context) { mutableSetOf() }.add(name)
            }
        }
        onWrite = writes
        byExtent = extents
    }
}
