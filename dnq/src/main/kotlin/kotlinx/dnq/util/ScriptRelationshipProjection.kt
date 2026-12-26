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
package kotlinx.dnq.util

import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd

/**
 * Give the existing writer a view of just the script's relationship, retaining real class ancestry.
 * The stored names are local slot keys, not recovered Kotlin declarations. This projection neither
 * changes the final model nor proves the existence of either physical direction.
 */
internal fun CompleteDeclarationCapture.forScriptRelationship(definition: ScriptRelationship): CompleteDeclarationCapture {
    val (forward, target, reverse) = definition
    require(forward.owner != target && declarations.types[forward.owner]?.registrationCategory == NATURAL &&
        declarations.types[target]?.registrationCategory == NATURAL) {
        "Expected two distinct modeled endpoint classes for ${forward.owner}.${forward.name} -> $target"
    }
    fun ScriptRelationshipEnd.id() = DeclarationPropertyId(owner, name)
    fun ScriptRelationshipEnd.endpoint(destination: String, opposite: ScriptRelationshipEnd?) = EndpointDeclaration(
        id(), name, null, destination, opposite?.id(), null, cardinality, definition.role(this), CLEAR, FAIL, NATURAL,
    )

    val types = declarations.types.mapValues { (owner, type) ->
        val ends = when (owner) {
            forward.owner -> listOf(forward.endpoint(target, reverse))
            target -> if (reverse != null) listOf(reverse.endpoint(forward.owner, forward)) else emptyList()
            else -> emptyList()
        }
        if (ends.isEmpty() && type.endpoints.isEmpty() && type.indexes.isEmpty()) type
        else type.copy(endpoints = ends, indexes = emptyList())
    }
    val slots = buildMap {
        fun include(end: ScriptRelationshipEnd) {
            put(LinkSlotId(end.owner, end.name), LinkProvenance(NATURAL, emptyList(), end.owner))
        }
        include(forward)
        if (reverse != null) include(reverse)
    }
    return copy(
        declarations = declarations.copy(types = types), links = slots, extensionVisits = emptyList(),
        indexKeys = emptyMap(), indexLinkSlots = emptyMap(), inheritedScalarIndexes = emptyMap(),
    )
}
