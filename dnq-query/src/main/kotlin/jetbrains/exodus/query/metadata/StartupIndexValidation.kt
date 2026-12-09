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
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.index.IndexException
import com.jetbrains.youtrackdb.internal.core.index.Indexes
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty

internal fun InheritedScalarDeclaration.nonUniqueIndex(owner: String) = DeferredIndex(owner, setOf(key), unique = false)

/** Optional evidence shared with the fixture candidate in the startup index transaction. */
internal class StartupIndexOmissionCheck {
    internal val coverageByOwner = HashMap<String, Set<String?>>()
    internal val fieldsByOwner = HashMap<String, StartupIndexFields>()
    private val collectionIdsByOwner = HashMap<String, IntArray>()
    private var installedDeclarationNames: MutableSet<String>? = null

    fun recordInstalledDeclaration(name: String) {
        val names = installedDeclarationNames ?: HashSet<String>().also { installedDeclarationNames = it }
        names.add(name)
    }

    fun isInstalledDeclaration(name: String): Boolean = installedDeclarationNames?.contains(name) == true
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

internal class BoundExplicitIndex(val request: DeferredIndex, val definition: IndexDefinition) {
    fun verifyInstalled(
        session: DatabaseSessionEmbedded, installed: Index, coverage: StartupIndexOmissionCheck,
        omissionCheck: StartupIndexOmissionCheck? = null
    ) {
        val name = request.indexName
        fun conflict(detail: String): Nothing =
            error("Installed index '$name' conflicts with startup request: $detail")
        val actual = installed.definition ?: conflict("cannot verify the explicit definition")
        val owner = session.schema.getClass(request.ownerVertexName)
        if (installed.type != "NOTUNIQUE") conflict(difference("kind", "NOTUNIQUE", installed.type))
        definition.differenceFrom(actual, omissionCheck)?.let { conflict(it) }
        val metadata = installed.metadata
        if (installed.name != name || owner?.name != request.ownerVertexName ||
            actual.className != request.ownerVertexName || definition != actual ||
            definition.collate?.javaClass != actual.collate?.javaClass || actual.isNullValuesIgnored ||
            installed.algorithm != Indexes.chooseDefaultIndexAlgorithm("NOTUNIQUE") ||
            (!metadata.isNullOrEmpty() && metadata != mapOf("ignoreNullValues" to false)) ||
            !session.schema.indexExists(name) || installed.isRebuilding || installed.indexId == -1
        ) conflict("cannot verify the explicit definition")
        val expected = coverage.coverage(session, owner)
        if (expected.isEmpty() || null in expected || expected != installed.collections) {
            conflict(difference("covered collections", expected, installed.collections))
        }
    }
}

internal fun DatabaseSessionEmbedded.validateInstalledStartupIndexes(
    indices: Map<String, Set<DeferredIndex>>,
    additionalValidationRequests: List<DeferredIndex>,
    omissionCheck: StartupIndexOmissionCheck? = null,
    explicitIndexes: Map<String, List<InheritedScalarDeclaration>> = emptyMap(),
    declarationOnlyNames: Set<String> = emptySet(),
    explicitDefinition: ((DeferredIndex, IndexDefinition?) -> IndexDefinition?)? = null
): List<BoundExplicitIndex> {
    val coverageByOwner = omissionCheck?.coverageByOwner ?: HashMap<String, Set<String?>>()
    val fieldsByOwner = omissionCheck?.fieldsByOwner ?: HashMap<String, StartupIndexFields>()
    val explicitByName = if (explicitIndexes.isEmpty()) null else
        buildMap<String, Pair<DeferredIndex, InheritedScalarDeclaration>> {
            for ((owner, declarations) in explicitIndexes) for (declaration in declarations) {
                val request = declaration.nonUniqueIndex(owner)
                check(put(request.indexName, request to declaration) == null) {
                    "Conflicting planned index requests for '${request.indexName}'"
                }
            }
        }
    val bound = explicitByName?.let { HashMap<String, BoundExplicitIndex>() }
    val explicitCoverage = explicitByName?.let { omissionCheck ?: StartupIndexOmissionCheck() }
    for (request in indices.values.asSequence().flatten() + additionalValidationRequests) {
        val explicit = explicitByName?.get(request.indexName)
        if (explicit != null) {
            check(explicit.first == request) { "Conflicting planned index requests for '${request.indexName}'" }
            checkNotNull(bound).getOrPut(request.indexName) {
                val declaration = explicit.second
                val owner = schema.getClass(request.ownerVertexName)
                val fields = owner?.let { fieldsByOwner.getOrPut(it.name) { StartupIndexFields(it) } }
                val field = fields?.getProperty(declaration.key)
                val factoryDefinition = fields?.definition(request, "NOTUNIQUE")
                val definition = if (explicitDefinition == null) factoryDefinition else explicitDefinition(request, factoryDefinition)
                check(owner?.name == request.ownerVertexName &&
                    field?.name == declaration.key && field.ownerClass.name == declaration.owner &&
                    field.type == PersistedScalarType.of(declaration.primitiveTypeName) &&
                    definition?.className == request.ownerVertexName && definition.properties == listOf(declaration.key) &&
                    definition.types.singleOrNull() == PropertyTypeInternal.convertFromPublicType(field.type)
                ) { "Cannot bind explicit index '${request.indexName}' to ${declaration.owner}.${declaration.key}" }
                check(!storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT)) {
                    "Explicit index '${request.indexName}' requires the ordinary policy that indexes nulls"
                }
                definition.isNullValuesIgnored = false
                BoundExplicitIndex(request, definition).also { evidence ->
                    val installed = sharedContext.indexManager.getIndex(this, request.indexName)
                    if (installed != null) {
                        evidence.verifyInstalled(this, installed, checkNotNull(explicitCoverage), omissionCheck)
                        if (request.indexName in declarationOnlyNames) {
                            omissionCheck?.recordInstalledDeclaration(request.indexName)
                        } else {
                            omissionCheck?.requireEvidence { installed.metadata.isNullOrEmpty() }
                        }
                    } else {
                        check(!schema.indexExists(request.indexName)) {
                            "Cannot verify installed index '${request.indexName}' for explicit startup request"
                        }
                    }
                }
            }
            continue
        }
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
        // The factory does not apply the storage null policy. Match creation for equality checks.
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
    check(bound?.size == explicitByName?.size) { "Missing explicit startup index request" }
    return bound?.values?.toList().orEmpty()
}

internal fun DatabaseSessionEmbedded.verifyActiveExplicitIndexes(bound: List<BoundExplicitIndex>): Set<String> {
    if (bound.isEmpty()) return emptySet()
    val coverage = StartupIndexOmissionCheck()
    return buildSet {
        for (evidence in bound) {
            val name = evidence.request.indexName
            val installed = checkNotNull(sharedContext.indexManager.getIndex(this@verifyActiveExplicitIndexes, name)) {
                "Missing installed explicit index '$name' after schema application"
            }
            evidence.verifyInstalled(this@verifyActiveExplicitIndexes, installed, coverage)
            add(name)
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
