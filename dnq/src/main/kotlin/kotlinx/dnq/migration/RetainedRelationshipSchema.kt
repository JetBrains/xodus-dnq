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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.EDGE_CLASS_SUFFIX
import jetbrains.exodus.entitystore.youtrackdb.isDeclaredEdgeClass
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.RelationshipFootprint

/** Catalog evidence for leaving storage alone. Neither a model declaration nor a relationship binding. */
internal class RetainedRelationshipSchema private constructor(
    val edges: Set<String>,
    val vertexFields: Map<String, Set<String>>,
    val protectedEdges: Set<String>,
) {
    companion object {
        private val endpoints = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
        private val empty = RetainedRelationshipSchema(emptySet(), emptyMap(), emptySet())

        private data class Bag(val owner: String, val name: String, val label: String, val outgoing: Boolean)

        /** Borrows scalar preflight's exclusive clean view. Only catalog metadata is read. */
        fun discover(
            session: DatabaseSessionEmbedded,
            stored: YouTrackDbStoredScalarSchema,
            modeled: Set<String>,
            target: RelationshipFootprint?,
            active: RelationshipFootprint?,
            obsoleteIndexes: Set<String> = emptySet(),
            cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
        ): RetainedRelationshipSchema {
            val schema = session.schema
            val reservedEdges = hashSetOf<String>()
            val reservedFields = hashSetOf<String>()
            for (footprint in listOfNotNull(target, active)) {
                footprint.edgeLabels.mapTo(reservedEdges) { it.lowercase() }
                for (fields in footprint.vertexFields.values) fields.mapTo(reservedFields) { it.lowercase() }
            }
            val candidates = schema.classes.filter {
                it.name !in modeled && it.isEdgeType && it.name.endsWith(EDGE_CLASS_SUFFIX, ignoreCase = true) &&
                    it.name.lowercase() !in reservedEdges
            }
            if (candidates.isEmpty()) return empty

            val labels = hashSetOf<String>()
            val bags = linkedMapOf<String, Bag>()
            val indexes = linkedMapOf<String, String>()
            val edgeNames = linkedSetOf<String>()
            val protectedEdges = linkedSetOf<String>()
            for (edge in candidates) {
                val label = edge.name
                check(labels.add(label.lowercase()) &&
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
                check(isDeclaredEdgeClass(source, label)) { "Unowned retained relationship edge [$label] on $source" }
                val retirement = edge.getCustom(RETIRED_BAG)
                check(retirement == null || retirement == "one" || retirement == "many") {
                    "Unsupported retained relationship marker [$label]"
                }
                for (bag in listOf(Bag(source, "out_$label", label, true), Bag(destination, "in_$label", label, false))) {
                    if (cleanup.isClientProperty(bag.owner, bag.name)) protectedEdges.add(label)
                    val key = bag.name.lowercase()
                    check(key !in reservedFields && bags.putIfAbsent(key, bag) == null) {
                        "Competing retained relationship BAG [${bag.owner}.${bag.name}]"
                    }
                }
                indexes[legacyIndexName(label, endpoints, unique = true).lowercase()] = label
                edgeNames.add(label)
            }

            val observed = hashSetOf<Bag>()
            for (cls in schema.classes) {
                val labelKey = cls.name.lowercase()
                check(labelKey !in labels || cls.name in edgeNames) { "Competing retained relationship edge [${cls.name}]" }
                for (field in cls.declaredProperties) {
                    val key = field.name.lowercase()
                    val bag = bags[key]
                    if (bag == null && field.linkedClass?.name?.lowercase() !in labels) continue
                    check(bag != null && cls.name == bag.owner && field.ownerClass.name == bag.owner &&
                        field.name == bag.name && field.type == PropertyType.LINKBAG && field.linkedClass?.name == bag.label &&
                        field.plainBag(bag.outgoing) && observed.add(bag)
                    ) { "Incompatible or competing retained relationship field [${cls.name}.${field.name}]" }
                }
            }
            val missing = bags.values.filter { it !in observed }
            check(missing.all { schema.getClass(it.label).getCustom(RETIRED_BAG) != null }) {
                "Missing retained relationship BAGs: $missing"
            }

            val seenIndexes = hashSetOf<String>()
            for (index in session.sharedContext.indexManager.getIndexes(session)) {
                if (index.name in obsoleteIndexes) continue
                val definition = index.definition
                val label = indexes[index.name.lowercase()]
                if (label == null) {
                    val owner = definition?.className ?: continue
                    if (owner in protectedEdges) continue
                    check(owner.lowercase() !in labels) { "Incompatible or interfering retained relationship index [${index.name}]" }
                    val fields = definition.properties
                    val dependencies = fields.mapNotNull { bags[it.lowercase()] }
                    if (dependencies.isEmpty()) continue
                    val cls = schema.getClass(owner)
                    check(dependencies.all { it.label in protectedEdges } || fields.any { name ->
                        cls?.getProperty(name)?.let { cleanup.isClientProperty(it.ownerClass.name, it.name) } == true
                    }) { "Incompatible or interfering retained relationship index [${index.name}]" }
                    // A client composite can depend on otherwise obsolete application directions.
                    for (bag in dependencies) protectedEdges.add(bag.label)
                    continue
                }
                check(index.name == legacyIndexName(label, endpoints, unique = true) &&
                    index.type == SchemaClass.INDEX_TYPE.UNIQUE.name && definition?.className == label &&
                    definition.properties == endpoints && definition.fieldsToIndex == endpoints &&
                    definition.types.size == endpoints.size &&
                    definition.types.all { it == PropertyTypeInternal.LINK } && seenIndexes.add(label)
                ) { "Incompatible or interfering retained relationship index [${index.name}]" }
            }
            check(seenIndexes == edgeNames) { "Missing retained relationship index for ${edgeNames - seenIndexes}" }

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
            return RetainedRelationshipSchema(edgeNames, effective, protectedEdges)
        }

        private fun SchemaProperty.plain() = linkedType == null && !isReadonly && !isMandatory && !isNotNull &&
            regexp == null && defaultValue == null && collate.javaClass == DefaultCollate::class.java

        private fun SchemaProperty.plainBag(outgoing: Boolean): Boolean {
            if (linkedType != null || isReadonly || regexp != null || defaultValue != null ||
                collate.javaClass != DefaultCollate::class.java) return false
            if (!outgoing) return !isMandatory && !isNotNull && min == null && max == null
            if (max != null && max != "1") return false
            return when (min) {
                "1" -> isMandatory && isNotNull
                null, "0" -> !isMandatory && !isNotNull
                else -> false
            }
        }
    }
}
