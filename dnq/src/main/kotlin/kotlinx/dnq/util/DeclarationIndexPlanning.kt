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

import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.query.metadata.*
import java.util.Collections

internal class DeclarationIndexPlan(
    val model: ModelIndexPlan,
    val indexLinkSlots: Map<IndexFieldAddress, LinkSlotId>
) {
    /** Supply candidate names only. A candidate does not verify an installed link binding. */
    fun lowerPhysicalIndexes(
        separatelyManagedNames: Collection<String> = emptyList(),
        candidateName: (IndexFieldAddress, LinkSlotId) -> String? = { _, _ -> null }
    ): List<PhysicalIndexDefinition> = lowerPhysicalIndexPlan(model, separatelyManagedNames) { coverage ->
        val indexPosition = coverage.declaredIndexPosition ?: return@lowerPhysicalIndexPlan null
        buildMap {
            for ((position, component) in coverage.request.fields.withIndex()) {
                if (component.field.isProperty) continue
                val address = IndexFieldAddress(coverage.request.owner, indexPosition, position)
                put(position, indexLinkSlots[address]?.let { candidateName(address, it) })
            }
        }
    }
}

internal data class DeclarationIndexType(
    val ancestors: List<String>,
    val scalars: List<ScalarDeclaration>,
    val linkNames: Map<String, String>,
    val indexes: List<IndexDeclaration>,
    val indexKeys: List<List<String>>
)

internal fun CompleteDeclarationCapture.planIndexes(autoIndex: Boolean): DeclarationIndexPlan =
    planDeclarationIndexes(declarations.types.filterValues { it.registrationCategory == RegistrationCategory.NATURAL }
        .mapValues { (name, type) ->
            DeclarationIndexType(type.ancestors, type.scalars,
                type.endpoints.associate { it.property.kotlinName to it.databaseName },
                type.indexes, indexKeys.getValue(name))
        }, inheritedScalarIndexes, indexLinkSlots, originalInheritedGetters, autoIndex)

internal fun planDeclarationIndexes(
    types: Map<String, DeclarationIndexType>,
    pins: Map<String, List<CapturedInheritedScalarIndex>>,
    indexLinkSlots: Map<IndexFieldAddress, LinkSlotId>,
    originalInheritedGetters: Map<String, Set<ScalarSlotId>>,
    autoIndex: Boolean
): DeclarationIndexPlan {
    val requiredKeysByOwner = types.mapValues { (owner, type) ->
        requiredScalarKeys(owner, type.scalars, type.indexes, type.indexKeys)
    }
    val slots = LinkedHashMap<IndexFieldAddress, LinkSlotId>()
    val modelTypes = types.map { (name, type) ->
        declarationIndexType(name, type, types, requiredKeysByOwner, pins.getValue(name),
            originalInheritedGetters[name].orEmpty()) { address, host, key ->
            val slot = indexLinkSlots[address]
            if (slot != null && slot.host == host && slot.key == key) slots[address] = slot
        }
    }
    return DeclarationIndexPlan(planModelIndexes(modelTypes, autoIndex), Collections.unmodifiableMap(slots))
}

internal fun TypeDeclaration.requiredScalarKeys(indexKeys: List<List<String>>): Set<String> =
    requiredScalarKeys(name, scalars, indexes, indexKeys)

// Only the declaring class contributes requiredness for its stored scalar.
private fun requiredScalarKeys(
    owner: String, scalars: List<ScalarDeclaration>, indexes: List<IndexDeclaration>, indexKeys: List<List<String>>,
): Set<String> = buildSet {
    val localScalars = scalars.associateBy { it.property.kotlinName }
    for ((key, scalar) in localScalars) {
        if (scalar.property.owner == owner &&
            (scalar.requirement == DeclarationRequirement.REQUIRED || scalar.requirement == DeclarationRequirement.UNIQUE)
        ) add(key)
    }
    require(indexes.size == indexKeys.size) { "Missing ordered index keys for $owner" }
    for ((position, index) in indexes.withIndex()) {
        val keys = indexKeys[position]
        require(index.owner == owner && index.fields.size == keys.size) { "Invalid explicit index on $owner" }
        if (!index.unique) continue
        for ((fieldPosition, component) in index.fields.withIndex()) {
            if (!component.isProperty) continue
            val key = keys[fieldPosition]
            val scalar = localScalars[key] ?: continue
            if (scalar.property.owner == owner && scalar.databaseName == component.databaseName) add(key)
        }
    }
}

private class VisibleIndexSlot(
    val host: String, val scalar: VisibleScalar? = null, val linkName: String? = null
)

private fun declarationIndexType(
    name: String,
    type: DeclarationIndexType,
    types: Map<String, DeclarationIndexType>,
    requiredKeysByOwner: Map<String, Set<String>>,
    inheritedPins: List<CapturedInheritedScalarIndex>,
    originalInheritedGetters: Set<ScalarSlotId>,
    acceptLink: (IndexFieldAddress, String, String) -> Unit
): ModelIndexType {
    val visible = ArrayList<VisibleScalar>()
    val byKey = HashMap<String, VisibleIndexSlot>()
    val scopes = type.ancestors + name
    var parent: String? = null
    for (host in scopes) {
        val scope = requireNotNull(types[host]) { "Class [$name] requires missing superclass [$host]" }
        require(scope.ancestors.lastOrNull() == parent) {
            "Inconsistent modeled superclass chain for $name at $host"
        }
        parent = host
        for ((key, databaseName) in scope.linkNames) byKey[key] = VisibleIndexSlot(host, linkName = databaseName)
        for (scalar in scope.scalars) {
            val key = scalar.property.kotlinName
            val property = VisibleScalar(ScalarSlotId(host, key), scalar)
            byKey[key] = VisibleIndexSlot(host, scalar = property)
            visible += property
        }
    }
    val aliases = visible.groupingBy { it.declaration.databaseName }.eachCount()
    fun isExactSlot(property: VisibleScalar): Boolean {
        val (slot, scalar) = property
        return scalar.property.owner == slot.host && byKey[slot.key]?.scalar?.slot == slot &&
            aliases.getValue(scalar.databaseName) == 1
    }

    val fields = HashMap<ScalarSlotId, ModelIndexField>()
    fun field(property: VisibleScalar): ModelIndexField = fields.getOrPut(property.slot) {
        val scalar = property.declaration
        val databaseName = scalar.databaseName
        val keyType = scalar.toYouTrackDbProperty().type
        val component = IndexFieldDeclaration(databaseName, true)
        if (!isExactSlot(property) || !scalar.isIndexableScalar() || !isPlainIndexField(databaseName)) {
            ModelIndexField(component, scalar.property, keyType, comparison = null, optional = null, options = null)
        } else {
            val comparison = if (keyType == EngineType.STRING) CaseInsensitiveCollate::class.java.name
                else DefaultCollate::class.java.name
            val optional = property.slot.key !in requiredKeysByOwner.getValue(property.slot.host)
            ModelIndexField(component, scalar.property, keyType, comparison, optional, emptyMap())
        }
    }

    val explicit = ArrayList<ExplicitModelIndex>()
    for (property in visible) {
        val (slot, scalar) = property
        if (scalar.requirement != DeclarationRequirement.UNIQUE) continue
        // Omit only a copy of the modeled ancestor's unique declaration on the same effective slot.
        if (slot.host != name && isExactSlot(property)) continue
        explicit += ExplicitModelIndex(listOf(field(property)), unique = true)
    }
    for ((position, index) in type.indexes.withIndex()) {
        val keys = type.indexKeys[position]
        explicit += ExplicitModelIndex(index.fields.mapIndexed { fieldPosition, component ->
            val key = keys[fieldPosition]
            val slot = byKey[key]
            if (!component.isProperty) {
                require(slot != null && slot.linkName != null) { "Invalid explicit link on $name::$key" }
                // Check the canonical occurrence against the visible slot. Never fill a missing occurrence.
                if (slot.linkName == component.databaseName) {
                    acceptLink(IndexFieldAddress(name, position, fieldPosition), slot.host, key)
                }
                // Keep the link name symbolic until relationship preparation proves its helper binding.
                ModelIndexField(component, null, EngineType.LINK, comparison = null, optional = null, options = null)
            } else {
                val property = requireNotNull(slot?.scalar?.takeIf { it.declaration.databaseName == component.databaseName }) {
                    "Invalid explicit index component on $name::$key"
                }
                field(property)
            }
        }, unique = index.unique, declaredIndexPosition = position)
    }
    if (inheritedPins.isNotEmpty()) {
        val bySlot = visible.associateBy { it.slot }
        for (pin in inheritedPins) {
            val property = bySlot.getValue(pin.slot)
            require(property.declaration.databaseName == pin.databaseName &&
                property.declaration.primitiveTypeName == pin.primitiveTypeName
            ) { "Invalid inherited non-unique index on $name for ${pin.slot.host}::${pin.slot.key}" }
            explicit += ExplicitModelIndex(listOf(field(property)), unique = false)
        }
    }
    // As in metadata assembly, the last registered scalar wins for a database name.
    val automatic = visible.associateBy { it.declaration.databaseName }.values.mapNotNull { property ->
        val scalar = property.declaration
        if (!scalar.isIndexableScalar()) return@mapNotNull null
        ModelIndexScalar(field(property), scalar.indexingIntent, allowAncestorReuse = property.slot in originalInheritedGetters)
    }
    // The planner checks modeled polymorphic scope, exact field semantics, and getter proof
    // for automatic ancestor reuse. None of these facts establish installed coverage.
    return ModelIndexType(name, type.ancestors.lastOrNull(), coveredBy = type.ancestors.toSet(),
        scalars = automatic, explicit = explicit)
}

internal fun ScalarDeclaration.isIndexableScalar(): Boolean =
    kind == PropertyType.PRIMITIVE && databaseName != LOCAL_ENTITY_ID_PROPERTY_NAME &&
        !primitiveTypeName.equals("set", ignoreCase = true)

private fun isPlainIndexField(name: String): Boolean =
    name.isNotEmpty() && name != "@rid" &&
        IndexDefinitionFactory.extractFieldName(name) == name && SchemaClassImpl.decodeClassName(name) == name
