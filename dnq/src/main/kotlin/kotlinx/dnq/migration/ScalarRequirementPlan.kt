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

import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import kotlinx.dnq.util.ExpectedScalarClass

/** Physical flags apply to a whole declaring class. A logical requirement may cover only a subtree. */
internal class ScalarRequirementPlan(
    storage: Map<String, ExpectedStoredScalarClass>,
    declarations: Map<String, ExpectedScalarClass>,
) {
    /** Target requirements for changed script writes, including subtree-only and newly tightened slots. */
    val onWrite: Map<String, Set<String>>

    init {
        val writes = mutableMapOf<String, MutableSet<String>>()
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
                }
                writes.getOrPut(context) { mutableSetOf() }.add(name)
            }
        }
        onWrite = writes
    }
}
