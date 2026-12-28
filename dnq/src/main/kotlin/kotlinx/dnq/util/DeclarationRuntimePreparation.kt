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

import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CASCADE
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR

/** Prepares a fresh detached graph from completed, current declaration capture. */
internal fun CompleteDeclarationCapture.prepareRuntimeModel(): ModelMetaDataImpl {
    val contexts = DeclarationSchemaContexts(this)
    contexts.requireClosedClasses()
    val validator = LinkValidator()
    // Pair all visits, including visits that selection omits or sees more than once.
    for ((slot, end) in contexts.visits) validator.oneMore(slot.host, end)
    validator.validate()

    // The plain graph has no schema callbacks, including on later prepare and removal.
    return ModelMetaDataImpl().apply {
        buildModel {
            for ((name, context) in contexts.classes) {
                addEntityMetaData(EntityMetaDataImpl().apply {
                    type = name
                    superType = context.type.ancestors.lastOrNull()
                    isAbstract = context.type.isAbstract
                    propertiesMetaData = context.effectiveScalars.values.map { it.declaration.toSimplePropertyMetaData() }
                    requiredProperties = LinkedHashSet(context.required)
                    setRequiredIfProperties(LinkedHashSet(context.conditionalRequiredCandidates))
                    inheritedScalarIndexes = this@prepareRuntimeModel.runtimeInheritedIndexes(name)
                    ownIndexes = context.ownIndexes.mapTo(LinkedHashSet(), IndexDeclaration::toRuntimeIndex)
                })
            }
            for ((_, first, second, selectingKind) in contexts.associations) {
                val source = first.declaration
                val target = second?.declaration
                addAssociation(
                    first.slot.host, second?.slot?.host ?: source.oppositeType,
                    when (selectingKind) {
                        DirectedAssociationEnd -> AssociationType.Directed
                        UndirectedAssociationEnd -> AssociationType.Undirected
                        ParentEnd, ChildEnd -> AssociationType.Aggregation
                    },
                    source.databaseName, source.cardinality, source.onDelete == CASCADE, source.onDelete == CLEAR,
                    source.onTargetDelete == CASCADE, source.onTargetDelete == CLEAR,
                    target?.databaseName, target?.cardinality, target?.onDelete == CASCADE, target?.onDelete == CLEAR,
                    target?.onTargetDelete == CASCADE, target?.onTargetDelete == CLEAR
                )
            }
        }
    }
}

/** Bootstrap only the validated physical scalar target. Indexes and relationships have their own phases. */
internal fun Map<String, ExpectedStoredScalarClass>.prepareMigrationBootstrap(): ModelMetaDataImpl =
    ModelMetaDataImpl().apply {
        buildModel {
            for ((name, cls) in this@prepareMigrationBootstrap) {
                addEntityMetaData(EntityMetaDataImpl().apply {
                    type = name
                    superType = cls.ancestors.lastOrNull()
                    isAbstract = cls.abstract
                    val required = linkedSetOf<String>()
                    propertiesMetaData = cls.lookups.map { (key, lookup) ->
                        if (lookup.mandatory == true) required.add(key)
                        checkNotNull(lookup.selected).limits.declaration.toSimplePropertyMetaData().apply {
                            indexingIntent = IndexingIntent.FORCE_OFF
                        }
                    }
                    requiredProperties = required
                })
            }
        }
    }

internal fun CompleteDeclarationCapture.runtimeInheritedIndexes(type: String): List<InheritedScalarDeclaration> {
    val pins = inheritedScalarIndexes.getValue(type)
    if (pins.isEmpty()) return emptyList()
    return pins.map { InheritedScalarDeclaration(it.databaseName, it.slot.host, it.primitiveTypeName) }
}

internal fun IndexDeclaration.toRuntimeIndex(): IndexImpl = IndexImpl().also { index ->
    index.ownerEntityType = owner
    index.isUnique = unique
    index.fields = fields.map { field ->
        IndexFieldImpl().apply {
            name = field.databaseName
            isProperty = field.isProperty
        }
    }
}

/**
 * Creates fresh mutable scalar metadata with the stored name, kind, primitive type and automatic indexing flag.
 * Each call copies non-null parameters to a fresh mutable list. Null and empty remain distinct.
 * It does not convert requirements, constraints or custom bindings, or register anything.
 * For an existing declaration `scalar`, output mutations do not affect it or another output:
 * ```
 * val first = scalar.toSimplePropertyMetaData()
 * val second = scalar.toSimplePropertyMetaData()
 * first.name = "changed"
 * first.typeParameterNames?.add("extra")
 * // scalar and second retain their original names and parameters, including null parameters.
 * ```
 */
internal fun ScalarDeclaration.toSimplePropertyMetaData(): SimplePropertyMetaDataImpl =
    SimplePropertyMetaDataImpl(databaseName, primitiveTypeName, parameters?.let { ArrayList(it) }).also {
        it.type = kind
        it.indexingIntent = indexingIntent
    }
