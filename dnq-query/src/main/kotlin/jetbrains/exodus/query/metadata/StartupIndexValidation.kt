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

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.index.IndexException
import com.jetbrains.youtrackdb.internal.core.index.Indexes
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty

/** Optional evidence shared with the fixture candidate in the startup index transaction. */
internal class StartupIndexOmissionCheck {
    internal val coverageByOwner = HashMap<String, Set<String?>>()
    internal val fieldsByOwner = HashMap<String, StartupIndexFields>()
    private val collectionIdsByOwner = HashMap<String, IntArray>()
    var uncertain = false
        private set

    fun requireEvidence(predicate: () -> Boolean) {
        if (uncertain) return
        uncertain = try {
            !predicate()
        } catch (_: RuntimeException) {
            true
        }
    }

    fun collectionIds(owner: SchemaClass): IntArray =
        collectionIdsByOwner.getOrPut(owner.name) { owner.polymorphicCollectionIds }

    fun coverage(session: DatabaseSessionEmbedded, owner: SchemaClass): Set<String?> =
        coverageByOwner.getOrPut(owner.name) { collectionIds(owner).mapTo(HashSet()) { session.getCollectionNameById(it) } }

    fun fields(owner: SchemaClass): StartupIndexFields = fieldsByOwner.getOrPut(owner.name) { StartupIndexFields(owner) }
}

internal fun DatabaseSessionEmbedded.validateInstalledStartupIndexes(
    indices: Map<String, Set<DeferredIndex>>,
    additionalValidationRequests: List<DeferredIndex>,
    omissionCheck: StartupIndexOmissionCheck? = null
) {
    val coverageByOwner = omissionCheck?.coverageByOwner ?: HashMap<String, Set<String?>>()
    val fieldsByOwner = omissionCheck?.fieldsByOwner ?: HashMap<String, StartupIndexFields>()
    for (request in indices.values.asSequence().flatten() + additionalValidationRequests) {
        val installed = sharedContext.indexManager.getIndex(this, request.indexName)
        if (installed == null) {
            omissionCheck?.requireEvidence { !schema.indexExists(request.indexName) }
            continue
        }
        val kind = if (request.unique) "UNIQUE" else "NOTUNIQUE"
        fun conflict(detail: String): Nothing =
            error("Installed index '${request.indexName}' conflicts with startup request: $detail")
        if (kind != installed.type) conflict(difference("kind", kind, installed.type))
        val actual = installed.definition
        val owner = if (actual != null) schema.getClass(request.ownerVertexName) as? SchemaClassInternal else null
        if (actual == null || owner == null) {
            omissionCheck?.requireEvidence { false }
            continue
        }
        val installedOwner = actual.className?.let { schema.getClass(it) }
        if (installedOwner != null && owner.name != installedOwner.name) conflict(difference("owner", owner.name, installedOwner.name))
        val ignoreNulls = storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT)
        if (ignoreNulls != actual.isNullValuesIgnored) conflict(difference("ignoreNullValues", ignoreNulls, actual.isNullValuesIgnored))
        val fields = fieldsByOwner.getOrPut(owner.name) { StartupIndexFields(owner) }
        val expected = fields.definition(request, kind)
        // The factory does not apply the storage null policy. Match creation for optional equality checks.
        if (omissionCheck != null && expected != null) expected.isNullValuesIgnored = ignoreNulls
        expected?.differenceFrom(actual, omissionCheck)?.let { conflict(it) }
        // Resolve post-DDL coverage once per owner. An unresolved collection name is not a mismatch.
        val coverage = omissionCheck?.coverage(this, owner) ?: coverageByOwner.getOrPut(owner.name) {
            owner.polymorphicCollectionIds.mapTo(HashSet()) { getCollectionNameById(it) }
        }
        val installedCoverage = installed.collections
        if (null !in coverage && (coverage.size != installedCoverage.size || !coverage.containsAll(installedCoverage))) {
            conflict(difference("covered collections", coverage, installedCoverage))
        }
        omissionCheck?.requireEvidence {
            expected != null && null !in coverage && installedOwner?.name == request.ownerVertexName &&
                owner.name == request.ownerVertexName && installed.name == request.indexName &&
                installed.algorithm == Indexes.chooseDefaultIndexAlgorithm(kind) && installed.metadata.isNullOrEmpty()
        }
    }
}

internal class StartupIndexFields(private val owner: SchemaClass) : SchemaClass by owner {
    private val resolved = HashMap<String, SchemaProperty?>()

    // Let the pin resolve each exact lookup name once, including misses. The factory uses
    // raw and extracted names as well as the canonical name after decoding.
    override fun getProperty(propertyName: String): SchemaProperty? {
        if (!resolved.containsKey(propertyName)) resolved[propertyName] = owner.getProperty(propertyName)
        return resolved[propertyName]
    }

    fun definition(request: DeferredIndex, kind: String): IndexDefinition? {
        // Use creation order and mirror the pin's extractFieldTypes through the same cache.
        val fields = request.properties.toList()
        return try {
            val types = fields.map { field ->
                if (field == "@rid") {
                    PropertyTypeInternal.LINK
                } else {
                    val decoded = SchemaClassImpl.decodeClassName(IndexDefinitionFactory.extractFieldName(field))
                    val property = getProperty(decoded ?: return null) ?: return null
                    PropertyTypeInternal.convertFromPublicType(property.type)
                }
            }
            IndexDefinitionFactory.createIndexDefinition(this, fields, types, null, kind)
        } catch (e: RuntimeException) {
            if (e is IllegalArgumentException || e is UnsupportedOperationException || e is IndexException) null else throw e
        }
    }
}

private fun difference(attribute: String, expected: Any?, installed: Any?) = "$attribute requested $expected, installed $installed"

private fun IndexDefinition.differenceFrom(actual: IndexDefinition, omissionCheck: StartupIndexOmissionCheck?): String? = when {
    properties != actual.properties -> difference("fields", properties, actual.properties)
    !types.contentEquals(actual.types) -> difference("key types", types.toList(), actual.types.toList())
    javaClass != actual.javaClass -> difference("definition type", javaClass.simpleName, actual.javaClass.simpleName)
    this is CompositeIndexDefinition && actual is CompositeIndexDefinition -> {
        omissionCheck?.requireEvidence {
            className == actual.className && collate == actual.collate && isNullValuesIgnored == actual.isNullValuesIgnored
        }
        val wanted = indexDefinitions
        val found = actual.indexDefinitions
        if (wanted.size != found.size) "component count requested ${wanted.size}, installed ${found.size}"
        else wanted.indices.firstNotNullOfOrNull { i -> wanted[i].differenceFrom(found[i], omissionCheck)?.let { "component ${i + 1}: $it" } }
    }
    collate?.name != actual.collate?.name -> difference("collation", collate?.name, actual.collate?.name)
    fieldsToIndex != actual.fieldsToIndex -> difference("field options", fieldsToIndex, actual.fieldsToIndex)
    else -> {
        omissionCheck?.requireEvidence {
            val wanted = collate
            val found = actual.collate
            this == actual && (wanted === found || (wanted != null && found != null &&
                wanted.javaClass == found.javaClass &&
                (wanted.javaClass == DefaultCollate::class.java || wanted.javaClass == CaseInsensitiveCollate::class.java) &&
                wanted == found))
        }
        null
    }
}
