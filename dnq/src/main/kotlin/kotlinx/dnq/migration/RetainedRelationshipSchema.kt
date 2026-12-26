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

import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.linkTargetEntityIdPropertyName
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.RelationshipFootprint

/** Catalog evidence for leaving storage alone. Neither a model declaration nor a relationship binding. */
internal data class RetainedRelationshipSchema(
    val edges: Map<String, EdgeLayout>,
    val vertexFields: Map<String, Set<String>>,
) {
    data class EdgeLayout(
        val source: String, val target: String, val collections: Set<Int>,
        val outgoingMin: String?, val outgoingMax: String?,
    )

    companion object {
        private val edgeSuffix = edgeClassName("")
        private val endpoints = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
        private val empty = RetainedRelationshipSchema(emptyMap(), emptyMap())

        private data class Bag(val owner: String, val name: String, val label: String, val outgoing: Boolean)

        /** Borrows scalar preflight's exclusive clean view. Only catalog metadata is read. */
        fun discover(
            session: DatabaseSessionEmbedded,
            stored: YouTrackDbStoredScalarSchema,
            modeled: Set<String>,
            target: RelationshipFootprint?,
            active: RelationshipFootprint?,
        ): RetainedRelationshipSchema {
            val schema = session.schema
            val reservedEdges = hashSetOf<String>()
            val reservedFields = hashSetOf<String>()
            for (footprint in listOfNotNull(target, active)) {
                footprint.edgeLabels.mapTo(reservedEdges) { it.lowercase() }
                for (fields in footprint.vertexFields.values) fields.mapTo(reservedFields) { it.lowercase() }
            }
            val candidates = schema.classes.filter {
                it.name !in modeled && it.isEdgeType && it.name.endsWith(edgeSuffix, ignoreCase = true) &&
                    it.name.lowercase() !in reservedEdges
            }
            if (candidates.isEmpty()) return empty

            val labels = hashSetOf<String>()
            val bags = linkedMapOf<String, Bag>()
            val competingFieldNames = hashSetOf<String>()
            val indexes = linkedMapOf<String, String>()
            val layouts = linkedMapOf<String, EdgeLayout>()
            for (edge in candidates) {
                val label = edge.name
                val stem = label.removeSuffix(edgeSuffix)
                check(stem.isNotBlank() && edgeClassName(stem) == label && labels.add(label.lowercase()) &&
                    edge.superClassesNames == listOf("E") && !edge.isAbstract &&
                    edge.allSubclasses.isEmpty() && edge.declaredProperties.size == endpoints.size &&
                    edge.propertiesMap.keys == endpoints.toSet() && edge.collectionIds.isNotEmpty() &&
                    edge.collectionIds.all { it >= 0 && schema.getClassByCollectionId(it)?.name == label }
                ) { "Unsupported retained relationship edge [$label]" }
                fun endpoint(name: String): String {
                    val field = checkNotNull(edge.getProperty(name)) { "Missing retained relationship endpoint [$label.$name]" }
                    val vertex = field.linkedClass
                    check(field.ownerClass.name == label && field.name == name && field.type == PropertyType.LINK &&
                        field.plain() && field.min == null && field.max == null && vertex != null &&
                        vertex.isVertexType && vertex.name in modeled
                    ) { "Incompatible retained relationship endpoint [$label.$name]" }
                    return vertex.name
                }
                val source = endpoint(Edge.DIRECTION_OUT)
                val destination = endpoint(Edge.DIRECTION_IN)
                for (bag in listOf(Bag(source, "out_$label", label, true), Bag(destination, "in_$label", label, false))) {
                    val key = bag.name.lowercase()
                    check(key !in reservedFields && bags.putIfAbsent(key, bag) == null) {
                        "Competing retained relationship BAG [${bag.owner}.${bag.name}]"
                    }
                    competingFieldNames += key
                }
                competingFieldNames += linkTargetEntityIdPropertyName(label).lowercase()
                competingFieldNames += linkTargetEntityIdPropertyName(stem).lowercase()
                indexes[legacyIndexName(label, endpoints, unique = true).lowercase()] = label
                layouts[label] = EdgeLayout(source, destination, edge.collectionIds.toSet(), null, null)
            }

            val observed = hashSetOf<Bag>()
            for (cls in schema.classes) {
                val labelKey = cls.name.lowercase()
                check(labelKey !in labels || cls.name in layouts) { "Competing retained relationship edge [${cls.name}]" }
                for (field in cls.declaredProperties) {
                    val key = field.name.lowercase()
                    if (key !in competingFieldNames && field.linkedClass?.name?.lowercase() !in labels) continue
                    val bag = bags[key]
                    check(bag != null && cls.name == bag.owner && field.ownerClass.name == bag.owner &&
                        field.name == bag.name && field.type == PropertyType.LINKBAG && field.linkedClass?.name == bag.label &&
                        field.plain() && (if (bag.outgoing) (field.min == null || field.min == "0") &&
                            (field.max == null || field.max == "1") else field.min == null && field.max == null) &&
                        observed.add(bag)
                    ) { "Incompatible or competing retained relationship field [${cls.name}.${field.name}]" }
                    if (bag.outgoing) layouts[bag.label] = layouts.getValue(bag.label)
                        .copy(outgoingMin = field.min, outgoingMax = field.max)
                }
            }
            check(observed.size == bags.size) { "Missing retained relationship BAGs: ${bags.values - observed}" }

            val seenIndexes = hashSetOf<String>()
            for (index in session.sharedContext.indexManager.getIndexes(session)) {
                val definition = index.definition
                val label = indexes[index.name.lowercase()]
                if (label == null && definition?.className?.lowercase() !in labels &&
                    definition?.fieldsToIndex.orEmpty().none {
                        IndexDefinitionFactory.extractFieldName(it).lowercase() in competingFieldNames
                    }
                ) continue
                check(label != null && index.name == legacyIndexName(label, endpoints, unique = true) &&
                    index.type == SchemaClass.INDEX_TYPE.UNIQUE.name && definition?.className == label &&
                    definition.properties == endpoints && definition.fieldsToIndex == endpoints &&
                    definition.types.size == endpoints.size &&
                    definition.types.all { it == PropertyTypeInternal.LINK } && seenIndexes.add(label)
                ) { "Incompatible or interfering retained relationship index [${index.name}]" }
            }
            check(seenIndexes == layouts.keys) { "Missing retained relationship index for ${layouts.keys - seenIndexes}" }

            val effective = buildMap {
                for (cls in stored.classes) {
                    if (cls.name !in modeled) continue
                    val fields = buildSet {
                        for (bag in observed) {
                            if (bag.owner != cls.name && bag.owner !in cls.ancestors) continue
                            val property = (cls.effective[bag.name] as? Lookup.Found)?.property
                            check(property?.owner == bag.owner && property.name == bag.name &&
                                property.type == PropertyType.LINKBAG
                            ) { "Unproved retained relationship field [${cls.name}.${bag.name}]" }
                            add(bag.name)
                        }
                    }
                    if (fields.isNotEmpty()) put(cls.name, fields)
                }
            }
            return RetainedRelationshipSchema(layouts, effective)
        }

        private fun SchemaProperty.plain() = linkedType == null && !isReadonly && !isMandatory && !isNotNull &&
            regexp == null && defaultValue == null && collate.javaClass == DefaultCollate::class.java
    }
}
