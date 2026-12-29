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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.index.PropertyLinkBagSecondaryIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.SchemaFacts
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.migration.GeneratedStorageSlot
import java.util.TreeMap

/** Metadata for one exclusive preflight view. Discard and recapture after relevant DDL. */
internal class RelationshipCatalog(session: DatabaseSessionEmbedded, work: RelationshipWork? = null) {
    private data class DeclaredField(val owner: String, val name: String)

    private class IndexFact(
        val name: String,
        val owner: String?,
        val fields: List<String>,
        val byValue: List<Boolean>,
        val stockDefinition: Boolean,
    )

    private val classNames = foldedMap<MutableList<String>>()
    private val subclasses = hashMapOf<String, MutableList<String>>()
    private val declarations = foldedMap<MutableList<DeclaredField>>()
    private val referents = foldedMap<MutableList<DeclaredField>>()
    private val invalidAggregationRoles = hashSetOf<String>()
    private val indexNames = foldedMap<MutableList<IndexFact>>()
    private val indexOwners = foldedMap<MutableList<IndexFact>>()
    private val indexFields = foldedMap<MutableList<IndexFact>>()

    val facts: SchemaFacts = YouTrackDbRelationshipEvidenceReader().readCatalogSchema(session) { cls, fact ->
        if (work != null) work.catalogClasses++
        val name = cls.name
        classNames.record(name, name)
        for (base in fact.bases) subclasses.record(base, name)
        for ((key, property) in fact.declared) {
            val field = DeclaredField(name, key)
            declarations.record(key, field)
            property.linkedClass?.let { referents.record(it, field) }
        }
        val parentRole = cls.getProperty(PARENT_TO_CHILD_FIELD)
        val childRole = cls.getProperty(CHILD_TO_PARENT_FIELD)
        if (parentRole != null || childRole != null) {
            val owner = parentRole?.ownerClass?.name
            if (owner == null || childRole == null ||
                !GeneratedStorageSlot(owner, PARENT_TO_CHILD_FIELD, PropertyType.STRING).matches(parentRole) ||
                !GeneratedStorageSlot(owner, CHILD_TO_PARENT_FIELD, PropertyType.STRING).matches(childRole)
            ) invalidAggregationRoles.add(name)
        }
    }

    init {
        for (index in session.sharedContext.indexManager.getIndexes(session)) {
            if (work != null) work.catalogIndexes++
            val definition = index.definition
            val properties = definition?.properties.orEmpty()
            val components = if (definition == null) emptyList()
                else (definition as? CompositeIndexDefinition)?.indexDefinitions ?: listOf(definition)
            val stockDefinition = index.type == SchemaClass.INDEX_TYPE.UNIQUE.name && properties == edgeKeys &&
                definition?.types?.let { types -> types.size == edgeKeys.size && types.all { it == PropertyTypeInternal.LINK } } == true
            val fact = IndexFact(index.name, definition?.className, properties.map(IndexDefinitionFactory::extractFieldName),
                components.map { it is PropertyLinkBagSecondaryIndexDefinition }, stockDefinition)
            indexNames.record(fact.name, fact)
            fact.owner?.let { indexOwners.record(it, fact) }
            for (field in fact.fields) indexFields.record(field, fact)
        }
    }

    /** Endpoint class shape and native binding are checked by the caller against the same view. */
    fun verifyFootprint(
        edgeLabels: Set<String>,
        vertexContexts: Map<String, Set<String>>,
        fields: Map<String, Set<String>>,
        bags: List<ExpectedLinkStorage>,
        admittedIndexes: Set<String>,
        exactStockDirected: Boolean,
        ownership: Boolean,
        present: Boolean,
    ) {
        val allowedBags = bags.mapTo(hashSetOf()) { DeclaredField(it.owner, it.name) }
        val bagNames = bags.mapTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) { it.name }
        val candidateFields = linkedSetOf<DeclaredField>()
        for (label in edgeLabels) {
            for (actual in classNames[label].orEmpty()) {
                check(present && actual == label) { "Competing directed edge class [$actual]" }
            }
            candidateFields.addAll(referents[label].orEmpty())
        }
        for (owner in fields.keys) {
            for (child in subclasses[owner].orEmpty()) {
                check(child in fields && child !in edgeLabels) { "Competing directed subclass [$child]" }
            }
            if (ownership && owner !in edgeLabels) {
                // Active owners are matched to the planned generated slots by the scalar catalog.
                // Historical-only operations may still find both declarations absent.
                check(owner !in invalidAggregationRoles) { "Unexpected declared aggregation roles on [$owner]" }
            }
        }
        for (name in bagNames) candidateFields.addAll(declarations[name].orEmpty())
        for (field in candidateFields) {
            check(present && field in allowedBags) { "Unexpected directed field [${field.owner}.${field.name}]" }
        }

        val stock = edgeLabels.associateBy { legacyIndexName(it, edgeKeys, unique = true) }
        val outgoing = bags.filter { it.role == LinkStorageRole.OUTGOING }.associateBy { it.name }
        val candidates = linkedSetOf<IndexFact>()
        for (name in stock.keys) candidates.addAll(indexNames[name].orEmpty())
        for (label in edgeLabels) candidates.addAll(indexOwners[label].orEmpty())
        for (name in bagNames) candidates.addAll(indexFields[name].orEmpty())
        val found = hashSetOf<String>()
        for (index in candidates) {
            val stockName = stock.keys.firstOrNull { it.equals(index.name, ignoreCase = true) }
            val edgeOwner = edgeLabels.any { it.equals(index.owner, ignoreCase = true) }
            // The caller verifies the full admitted definition. Sharing a name does not authorize an
            // incoming, wrong-owner or non-BY-VALUE component, or any component of an absent group.
            if (present && stockName == null && !edgeOwner && index.name in admittedIndexes &&
                index.fields.size == index.byValue.size && index.fields.indices.all { position ->
                    val name = index.fields[position]
                    name !in bagNames || outgoing[name]?.let { bag ->
                        index.owner != null && index.owner in vertexContexts.getValue(bag.owner) && index.byValue[position]
                    } == true
                }
            ) continue
            check(present && stockName != null && stockName == index.name && found.add(index.name) &&
                index.stockDefinition && index.owner == stock[stockName]) {
                "Unexpected directed relationship index [${index.name}]"
            }
        }
        if (exactStockDirected) {
            val expected = stock.keys.single()
            check((expected in found) == present) { "Missing stock directed relationship index [$expected]" }
        }
    }

    private companion object {
        private val edgeKeys = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)

        private fun <T> foldedMap(): MutableMap<String, T> = TreeMap(String.CASE_INSENSITIVE_ORDER)

        private fun <T> MutableMap<String, MutableList<T>>.record(key: String, value: T) {
            getOrPut(key) { arrayListOf() }.add(value)
        }
    }
}
