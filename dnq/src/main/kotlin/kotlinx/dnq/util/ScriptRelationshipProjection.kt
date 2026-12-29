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

import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.ModelDeclarations
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd
import java.util.TreeMap

/** Index model topology once for the operation-local writer, not once per historical descriptor. */
internal class ScriptRelationshipProjection(capture: CompleteDeclarationCapture) {
    private val types = capture.declarations.types.toMutableMap()
    private val hierarchyTypes = hashMapOf<String, TypeDeclaration>()
    private val descendants = buildMap<String, MutableList<String>> {
        for ((name, type) in types) for (ancestor in type.ancestors) {
            getOrPut(ancestor) { arrayListOf() }.add(name)
        }
    }
    private val nativeClassNames = TreeMap<String, Int>(String.CASE_INSENSITIVE_ORDER).apply {
        for (name in types.keys) {
            val native = nativeClassName(name)
            put(native, (get(native) ?: 0) + 1)
        }
    }
    private val scalarBagNames = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
    private val aggregationRoleOwners = hashSetOf<String>()

    init {
        // Keep only the scalar facts needed to reject names reserved by a relationship.
        for ((owner, type) in capture.declarations.types) for (scalar in type.scalars) {
            val name = scalar.databaseName
            if (name.startsWith("out_", ignoreCase = true) || name.startsWith("in_", ignoreCase = true)) {
                scalarBagNames.add(name)
            }
            if (name.equals(PARENT_TO_CHILD_FIELD, ignoreCase = true) ||
                name.equals(CHILD_TO_PARENT_FIELD, ignoreCase = true)
            ) aggregationRoleOwners.add(owner)
        }
    }

    fun registerTemporary(type: TypeDeclaration) {
        require(type.name !in types && type.registrationCategory == NATURAL && !type.isAbstract &&
            type.ancestors.isEmpty() && nativeClassNames[nativeClassName(type.name)] == null) {
            "Competing temporary script class [${type.name}]"
        }
        types[type.name] = type
        nativeClassNames[nativeClassName(type.name)] = 1
    }

    /** Synthetic stored-name declarations are not evidence that either direction is installed. */
    fun forScriptRelationship(definition: ScriptRelationship): CompleteDeclarationCapture {
        val (forward, target, reverse) = definition
        require(types[forward.owner]?.registrationCategory == NATURAL &&
            types[target]?.registrationCategory == NATURAL) {
            "Expected registered natural endpoint classes for ${forward.owner}.${forward.name} -> $target"
        }
        val forwardLabel = declaredEdgeClassName(forward.owner, forward.name)
        val reverseLabel = reverse?.let { declaredEdgeClassName(it.owner, it.name) }
        require(reverseLabel == null || !forwardLabel.equals(reverseLabel, ignoreCase = true)) {
            "Competing script relationship labels [$forwardLabel] and [$reverseLabel]"
        }
        checkLabel(forwardLabel)
        if (reverseLabel != null) checkLabel(reverseLabel)

        val related = linkedSetOf(forward.owner, target).apply {
            addAll(descendants[forward.owner].orEmpty())
            addAll(descendants[target].orEmpty())
        }
        val slice = linkedMapOf<String, TypeDeclaration>()
        for (name in related) {
            val type = getType(name)
            for (ancestor in type.ancestors) slice.getOrPut(ancestor) { getType(ancestor) }
            slice[name] = type
        }
        if (definition.aggregation) {
            require(slice.keys.none { it in aggregationRoleOwners }) {
                "Aggregation role fields are reserved on the script relationship hierarchy"
            }
        }

        fun ScriptRelationshipEnd.id() = DeclarationPropertyId(owner, name)
        fun ScriptRelationshipEnd.endpoint(destination: String, opposite: ScriptRelationshipEnd?) = EndpointDeclaration(
            id(), name, null, destination, opposite?.id(), null, cardinality, definition.role(this), CLEAR, FAIL, NATURAL,
        )
        val slots = buildMap {
            fun include(end: ScriptRelationshipEnd, destination: String, opposite: ScriptRelationshipEnd?) {
                val type = slice.getValue(end.owner)
                slice[end.owner] = type.copy(endpoints = type.endpoints + end.endpoint(destination, opposite))
                require(put(LinkSlotId(end.owner, end.name), LinkProvenance(NATURAL, emptyList(), end.owner)) == null) {
                    "Competing script relationship slot ${end.owner}.${end.name}"
                }
            }
            include(forward, target, reverse)
            if (reverse != null) include(reverse, forward.owner, forward)
        }
        return CompleteDeclarationCapture(
            ModelDeclarations(slice), slots, extensionVisits = emptyList(), pluginClasses = emptyList(),
            scalarInstallers = emptyMap(), inheritedScalarIndexes = emptyMap(), indexKeys = emptyMap(),
        )
    }

    private fun getType(name: String): TypeDeclaration = hierarchyTypes.getOrPut(name) {
        val type = requireNotNull(types[name]) { "Missing registered script relationship class [$name]" }
        require(type.name == name && nativeClassNames[nativeClassName(name)] == 1) {
            "Competing modeled script relationship class [$name]"
        }
        TypeDeclaration(type.name, type.isAbstract, type.ancestors, type.registrationCategory)
    }

    private fun checkLabel(label: String) {
        require(label !in nativeClassNames && "out_$label" !in scalarBagNames && "in_$label" !in scalarBagNames) {
            "Competing modeled class or scalar field for script relationship label [$label]"
        }
    }

    private fun nativeClassName(name: String) = name.replace('/', '_')
}
