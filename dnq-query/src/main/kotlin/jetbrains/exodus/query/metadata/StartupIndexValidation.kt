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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import java.util.Locale

internal fun InheritedScalarDeclaration.nonUniqueIndex(owner: String) = DeferredIndex(owner, setOf(key), unique = false)

/** Optional evidence shared by validation and omission in the startup index transaction. */
internal class StartupIndexOmissionCheck(trackNonUnique: Boolean = false, trackPairs: Boolean = false) {
    internal val coverageByOwner = HashMap<String, Set<String?>>()
    internal val fieldsByOwner = HashMap<String, StartupIndexFields>()
    private val collectionIdsByOwner = HashMap<String, IntArray>()
    private val collectionNames = HashMap<Int, String?>()
    private val scopesByOwner = HashMap<String, Set<Int>>()
    private var installedDeclarationNames: MutableSet<String>? = null
    private val installedNonUnique = if (trackNonUnique) HashMap<String, Index>() else null

    fun recordInstalledNonUnique(request: DeferredIndex, installed: Index) {
        if (installedNonUnique != null && !request.unique && request.properties.size == 1) {
            installedNonUnique[request.indexName] = installed
        }
    }

    fun installedNonUnique(request: DeferredIndex): Index? = installedNonUnique?.get(request.indexName)

    fun recordInstalledDeclaration(name: String) {
        val names = installedDeclarationNames ?: HashSet<String>().also { installedDeclarationNames = it }
        names.add(name)
    }

    fun isInstalledDeclaration(name: String): Boolean = installedDeclarationNames?.contains(name) == true
    internal val installedUnique = if (trackPairs) HashMap<DeferredIndex, Index>() else null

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

    fun scope(owner: SchemaClass): Set<Int> =
        scopesByOwner.getOrPut(owner.name) { collectionIds(owner).toHashSet() }

    fun coverage(session: DatabaseSessionEmbedded, owner: SchemaClass): Set<String?> =
        coverageByOwner.getOrPut(owner.name) {
            collectionIds(owner).mapTo(HashSet()) {
                if (it !in collectionNames) collectionNames[it] = session.getCollectionNameById(it)
                collectionNames[it]
            }
        }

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
                        omissionCheck?.recordInstalledNonUnique(request, installed)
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
        omissionCheck?.recordInstalledNonUnique(request, installed)
        if (request.unique && request.properties.size == 1) omissionCheck?.installedUnique?.put(request, installed)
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

/** Null means the original plan must be kept. A proved mismatch blocks the declaring field family. */
internal fun DatabaseSessionEmbedded.omittedInheritedNonUniqueIndices(
    original: SchemaApplicationResult,
    plan: IndexCreationPlan,
    requests: InheritedNonUniqueRequests,
    batch: StartupIndexBatch,
    check: StartupIndexOmissionCheck,
    sameClassOmissions: Set<DeferredIndex>
): Set<DeferredIndex>? {
    return try {
        if (storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT)) {
            return emptySet()
        }
        val evidence = InheritedNonUniqueEvidence(this, batch, check)
        val backing = HashMap<DeferredIndex, Boolean>()
        val blocked = HashSet<DeferredIndex>()
        val qualified = HashMap<DeferredIndex, DeferredIndex>()
        val installedChildren = HashMap<DeferredIndex, InheritedScalarDeclaration>()
        for ((child, declaration) in requests.automatic) {
            if (requests.isProtected(child)) continue
            if (evidence.installed(child) != null) {
                installedChildren[child] = declaration
                continue
            }
            if (!plan.hasPending(child)) return null
            val parent = declaration.nonUniqueIndex(declaration.owner)
            if (parent !in original.indices[parent.ownerVertexName].orEmpty() ||
                parent in sameClassOmissions || parent in requests.automatic
            ) {
                // UNIQUE omission cannot select this NOTUNIQUE request. The other two selectors can.
                blocked.add(parent)
                continue
            }
            val parentValid = backing.getOrPut(parent) {
                evidence.hasBacking(parent, declaration, plan)
            }
            if (!parentValid || !evidence.covers(parent.ownerVertexName, child.ownerVertexName) ||
                evidence.definition(child, declaration) == null
            ) {
                blocked.add(parent)
                continue
            }
            qualified[child] = parent
        }
        if (installedChildren.isNotEmpty()) {
            val candidateFamilies = qualified.values.filterTo(HashSet()) { it !in blocked }
            if (candidateFamilies.isEmpty()) return emptySet()
            // Keep relevance fixed so uncertainty still triggers fallback after a sibling mismatch.
            for ((child, declaration) in installedChildren) {
                val parent = declaration.nonUniqueIndex(declaration.owner)
                if (parent in candidateFamilies && !evidence.matchesDeclaringOwner(child, declaration)) {
                    blocked.add(parent)
                }
            }
        }
        buildSet {
            for ((child, parent) in qualified) if (parent !in blocked) add(child)
        }
    } catch (_: RuntimeException) {
        null
    }
}

/** Two-hop backing is judged only after all earlier selectors have run. */
internal fun DatabaseSessionEmbedded.omittedTwoHopNonUniqueIndices(
    original: SchemaApplicationResult,
    plan: IndexCreationPlan,
    requests: Map<DeferredIndex, TwoHopScalar>,
    batch: StartupIndexBatch,
    check: StartupIndexOmissionCheck,
    priorOmissions: Set<DeferredIndex>,
    pairOmissions: Set<DeferredIndex>
): Set<DeferredIndex>? = try {
    if (storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT)) {
        emptySet()
    } else {
        val evidence = InheritedNonUniqueEvidence(this, batch, check)
        val topology = TwoHopTopology(this, batch, check)
        val declarationNames by lazy { original.declarationOnlyNames.mapTo(HashSet()) { it.lowercase(Locale.ROOT) } }
        val backing = HashMap<DeferredIndex, Boolean>()
        val blocked = HashSet<DeferredIndex>()
        val qualified = HashMap<DeferredIndex, DeferredIndex>()
        val installedChildren = HashMap<DeferredIndex, TwoHopScalar>()
        fun binds(child: DeferredIndex, origin: TwoHopScalar): Boolean {
            val (parent, declaration) = origin
            return topology.binds(child.ownerVertexName, origin) &&
                evidence.definition(declaration.nonUniqueIndex(parent), declaration) != null &&
                evidence.definition(child, declaration) != null
        }
        for ((child, origin) in requests) {
            if (check.installedNonUnique(child) != null) {
                installedChildren[child] = origin
                continue
            }
            val declaration = origin.declaration
            val grandparent = declaration.nonUniqueIndex(declaration.owner)
            if (grandparent in priorOmissions || grandparent in pairOmissions || grandparent in requests ||
                grandparent !in original.indices[grandparent.ownerVertexName].orEmpty()
            ) {
                blocked.add(grandparent)
                continue
            }
            val valid = backing.getOrPut(grandparent) {
                evidence.hasBacking(grandparent, declaration, plan, declarationNames, topology.declares(declaration))
            }
            if (!valid || !binds(child, origin)) {
                blocked.add(grandparent)
                continue
            }
            kotlin.check(evidence.installed(child, declarationNames) == null && plan.hasPending(child))
            qualified[child] = grandparent
        }
        // Keep relevance fixed so one installed mismatch cannot hide another installed name conflict.
        if (installedChildren.isNotEmpty()) {
            val families = qualified.values.filterTo(HashSet()) { it !in blocked }
            for ((child, origin) in installedChildren) {
                val declaration = origin.declaration
                val grandparent = declaration.nonUniqueIndex(declaration.owner)
                if (grandparent !in families) continue
                kotlin.checkNotNull(evidence.installed(child, declarationNames))
                if (!binds(child, origin)) blocked.add(grandparent)
            }
        }
        qualified.keys.filterTo(HashSet()) { qualified[it] !in blocked }
    }
} catch (_: RuntimeException) {
    null
}

private class TwoHopTopology(
    private val session: DatabaseSessionEmbedded,
    private val batch: StartupIndexBatch,
    private val check: StartupIndexOmissionCheck
) {
    private val parents = HashMap<String, List<String>>()
    private val declared = HashMap<String, Set<String>>()
    private val coveredEdges = HashMap<Pair<String, String>, Boolean>()

    fun declares(declaration: InheritedScalarDeclaration): Boolean {
        val owner = checkNotNull(batch.owner(declaration.owner))
        return owner.name == declaration.owner && declaration.key in declaredFields(owner)
    }

    fun binds(child: String, origin: TwoHopScalar): Boolean {
        val (parent, declaration) = origin
        val owner = declaration.owner
        if (!covers(owner, parent) || !covers(parent, child)) return false
        // The only other direct superclass DNQ adds is the schema vertex root.
        if ("V" in parents.getValue(parent) || "V" in parents.getValue(child)) {
            val vertex = checkNotNull(batch.owner("V"))
            if (vertex.name != "V" || supers(vertex).isNotEmpty() || declaration.key in declaredFields(vertex)) return false
        }
        return declaration.key !in declaredFields(checkNotNull(batch.owner(parent))) &&
            declaration.key !in declaredFields(checkNotNull(batch.owner(child)))
    }

    private fun supers(owner: SchemaClass) = parents.getOrPut(owner.name) { owner.superClassesNames }
    private fun declaredFields(owner: SchemaClass) =
        declared.getOrPut(owner.name) { owner.declaredProperties.mapTo(HashSet()) { it.name } }

    private fun covers(parent: String, child: String): Boolean = coveredEdges.getOrPut(parent to child) {
        val parentClass = checkNotNull(batch.owner(parent))
        val childClass = checkNotNull(batch.owner(child))
        val supers = supers(childClass)
        if (parentClass.name != parent || childClass.name != child ||
            (supers != listOf(parent) && supers != listOf("V", parent))
        ) return@getOrPut false
        val scope = check.scope(parentClass)
        val ids = check.collectionIds(childClass)
        val names = check.coverage(session, childClass)
        kotlin.check(null !in names && names.size == ids.size)
        ids.isNotEmpty() && ids.all { it in scope }
    }
}

/** An unresolved witness invalidates the entire filtered plan, not just this pair. */
internal fun DatabaseSessionEmbedded.omittedInheritedUniquePairs(
    original: SchemaApplicationResult,
    plan: IndexCreationPlan,
    pairs: List<InheritedUniquePair>,
    batch: StartupIndexBatch,
    check: StartupIndexOmissionCheck,
    priorOmissions: Set<DeferredIndex>
): Set<DeferredIndex>? = try {
    if (storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT)) {
        emptySet()
    } else {
        val evidence = InheritedUniquePairEvidence(this, batch, check, plan)
        buildSet {
            for ((nonUnique, unique, declaration) in pairs) {
                if (nonUnique in priorOmissions || unique in priorOmissions) continue
                val n = evidence.installed(nonUnique)
                val u = evidence.installed(unique)
                if (n != null || u != null) continue
                check(plan.hasPending(nonUnique) && plan.hasPending(unique))
                val backing = DeferredIndex(declaration.owner, unique.properties, unique = true)
                if (backing in priorOmissions || backing !in original.indices[declaration.owner].orEmpty()) continue

                if (!evidence.hasBacking(backing, declaration) ||
                    !evidence.bindsChild(nonUnique, unique, declaration)
                ) continue
                add(nonUnique)
                add(unique)
            }
        }
    }
} catch (_: RuntimeException) {
    null
}

private class InheritedUniquePairEvidence(
    private val session: DatabaseSessionEmbedded,
    private val batch: StartupIndexBatch,
    private val check: StartupIndexOmissionCheck,
    private val plan: IndexCreationPlan
) {
    private val backing = HashMap<DeferredIndex, Boolean>()
    private val declared = HashMap<String, Map<String, SchemaProperty>>()
    private val directParents = HashMap<String, List<String>>()
    private val coveredChildren = HashMap<Pair<String, String>, Boolean>()

    fun installed(request: DeferredIndex): Index? {
        val folded = request.indexName.lowercase(Locale.ROOT)
        check(!batch.hasInstalledDeclarationPeer(folded))
        val peers = batch.catalogByName[folded].orEmpty()
        val index = if (request.unique) check.installedUnique?.get(request) else check.installedNonUnique(request)
        check(if (index == null) peers.isEmpty() else
            peers.size == 1 && peers.single().name == request.indexName && peers.single().indexId == index.indexId)
        return index
    }

    fun hasBacking(request: DeferredIndex, declaration: InheritedScalarDeclaration): Boolean = backing.getOrPut(request) {
        val installed = installed(request)
        val owner = checkNotNull(batch.owner(request.ownerVertexName))
        if (owner.name != declaration.owner || declaredField(owner, declaration) == null) return@getOrPut false
        val expected = definition(owner, request, declaration) ?: return@getOrPut false
        val coverage = check.coverage(session, owner)
        check(null !in coverage && coverage.size == check.collectionIds(owner).size)
        if (coverage.isEmpty()) return@getOrPut false

        // Pending creation takes its full coverage from the same live owner.
        if (installed == null) return@getOrPut plan.hasPending(request)
        check(session.schema.indexExists(request.indexName))
        val actual = checkNotNull(installed.definition)
        installed.type == "UNIQUE" && installed.algorithm == Indexes.chooseDefaultIndexAlgorithm("UNIQUE") &&
            installed.metadata.isNullOrEmpty() && installed.indexId != -1 && !installed.isRebuilding &&
            actual.isAutomatic && !actual.isNullValuesIgnored && expected == actual &&
            actual.collate?.javaClass == expected.collate?.javaClass &&
            expected.differenceFrom(actual, null) == null && installed.collections == coverage
    }

    fun bindsChild(
        nonUnique: DeferredIndex, unique: DeferredIndex, declaration: InheritedScalarDeclaration
    ): Boolean {
        val child = checkNotNull(batch.owner(unique.ownerVertexName))
        val parent = checkNotNull(batch.owner(declaration.owner))
        val parents = directParents.getOrPut(child.name) { child.superClassesNames }
        if (child.name != unique.ownerVertexName ||
            (parents != listOf(parent.name) && parents != listOf("V", parent.name))
        ) return false
        if (parents.size == 2) {
            val vertex = checkNotNull(batch.owner("V"))
            if (vertex.name != "V" || directParents.getOrPut("V") { vertex.superClassesNames }.isNotEmpty() ||
                declaration.key in declaredFields(vertex)
            ) return false
        }
        // DNQ also attaches V directly. Neither that root nor the declaring parent needs a deeper lookup.
        val field = checkNotNull(check.fields(child).getProperty(declaration.key))
        if (!matches(field, declaration)) return false
        if (definition(child, nonUnique, declaration) == null || definition(child, unique, declaration) == null) return false
        return coveredChildren.getOrPut(parent.name to child.name) {
            val scope = check.scope(parent)
            val ids = check.collectionIds(child)
            val coverage = check.coverage(session, child)
            check(null !in coverage && coverage.size == ids.size)
            ids.isNotEmpty() && ids.all { it in scope }
        }
    }

    private fun declaredField(owner: SchemaClass, declaration: InheritedScalarDeclaration): SchemaProperty? =
        declaredFields(owner)[declaration.key]?.takeIf { matches(it, declaration) }

    private fun declaredFields(owner: SchemaClass): Map<String, SchemaProperty> =
        declared.getOrPut(owner.name) { owner.declaredProperties.associateBy { it.name } }

    private fun matches(field: SchemaProperty, declaration: InheritedScalarDeclaration): Boolean {
        val type = PersistedScalarType.of(declaration.primitiveTypeName)
        val collate = if (type == PropertyType.STRING) CaseInsensitiveCollate::class.java else DefaultCollate::class.java
        return field.name == declaration.key && field.ownerClass.name == declaration.owner &&
            field.type == type && field.collate.javaClass == collate && field.isMandatory && field.isNotNull
    }

    private fun definition(
        owner: SchemaClass, request: DeferredIndex, declaration: InheritedScalarDeclaration
    ): IndexDefinition? {
        val field = declaration.key
        if (field == "@rid" || IndexDefinitionFactory.extractFieldName(field) != field ||
            SchemaClassImpl.decodeClassName(field) != field
        ) return null
        val fields = check.fields(owner)
        val property = checkNotNull(fields.getProperty(field))
        val definition = checkNotNull(fields.definition(request, if (request.unique) "UNIQUE" else "NOTUNIQUE"))
        definition.isNullValuesIgnored = false
        return definition.takeIf {
            it.className == owner.name && it.isAutomatic && it.properties == listOf(field) &&
                it.types.singleOrNull() == PropertyTypeInternal.convertFromPublicType(property.type) &&
                it.collate?.javaClass == property.collate.javaClass && it.collate == property.collate
        }
    }
}

/**
 * The disposable first-use path relies only on absent backing built in the original transaction.
 * Installed metadata cannot prove that an earlier fill finished.
 */
internal fun DatabaseSessionEmbedded.omittedDeepScalarIndices(
    original: SchemaApplicationResult,
    plan: IndexCreationPlan,
    requests: DeepScalarRequests,
    batch: StartupIndexBatch,
    check: StartupIndexOmissionCheck,
    priorOmissions: Set<DeferredIndex>
): Set<DeferredIndex>? {
    if (!original.createdClasses.containsAll(requests.parents.keys)) return null
    return try {
        if (storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT)) {
            return emptySet()
        }
        val topology = FirstUseScalarTopology(batch, requests.parents)
        val backings = HashMap<DeferredIndex, Boolean>()
        val targets = buildSet {
            addAll(requests.standalone.keys)
            for (pair in requests.pairs) {
                add(pair.nonUnique)
                add(pair.unique)
            }
        }
        fun absent(request: DeferredIndex): Boolean {
            val folded = request.indexName.lowercase(Locale.ROOT)
            kotlin.check(!batch.hasInstalledDeclarationPeer(folded))
            val peers = batch.catalogByName[folded].orEmpty()
            val installed = if (request.unique) check.installedUnique?.get(request) else check.installedNonUnique(request)
            if (installed == null) {
                kotlin.check(peers.isEmpty())
            } else {
                kotlin.check(peers.size == 1 && peers.single().name == request.indexName &&
                    peers.single().indexId == installed.indexId)
            }
            return installed == null
        }

        fun pending(request: DeferredIndex) =
            request in plan.transactional[request.ownerVertexName].orEmpty() &&
                request !in plan.nonTransactional[request.ownerVertexName].orEmpty()

        fun backed(backing: DeferredIndex, declaration: InheritedScalarDeclaration) = backings.getOrPut(backing) {
            kotlin.check(absent(backing))
            if (backing !in original.indices[declaration.owner].orEmpty() ||
                backing in priorOmissions || backing in targets || !pending(backing)
            ) return@getOrPut false
            topology.validBacking(this, check, backing, declaration)
        }

        buildSet {
            for ((child, declaration) in requests.standalone) {
                if (!absent(child)) continue
                kotlin.check(pending(child))
                val backing = declaration.nonUniqueIndex(declaration.owner)
                val valid = backed(backing, declaration)
                if (valid && child !in priorOmissions && topology.inherits(child.ownerVertexName, declaration)) add(child)
            }
            for ((nonUnique, unique, declaration) in requests.pairs) {
                val missingOrdinary = absent(nonUnique)
                val missingUnique = absent(unique)
                if (!missingOrdinary || !missingUnique) continue
                kotlin.check(pending(nonUnique) && pending(unique))
                val backing = DeferredIndex(declaration.owner, unique.properties, unique = true)
                val valid = backed(backing, declaration)
                if (valid && nonUnique !in priorOmissions && unique !in priorOmissions &&
                    topology.inherits(unique.ownerVertexName, declaration)
                ) {
                    add(nonUnique)
                    add(unique)
                }
            }
        }
    } catch (_: RuntimeException) {
        null
    }
}

/** Live direct edges and local collections, independent of the index or its polymorphic descriptor. */
private class FirstUseScalarTopology(batch: StartupIndexBatch, private val parents: Map<String, String?>) {
    private val owners = parents.keys.associateWith { name -> checkNotNull(batch.owner(name)).also { check(it.name == name) } }
    private val vertex = checkNotNull(batch.owner("V"))
    private val local = HashMap<String, Map<String, SchemaProperty>>()
    private val bindings = HashMap<Pair<String, String>, SchemaProperty?>()
    private val positions = HashMap<Int, Int>()
    private val ranges = HashMap<String, IntRange>()
    private val coverage = HashMap<String, Boolean>()

    init {
        check(vertex.name == "V" && vertex.superClassesNames.isEmpty())
        val children = parents.keys.groupBy { parents.getValue(it) }
        for ((name, owner) in owners) {
            val parent = parents.getValue(name)
            val actual = owner.superClassesNames
            check(if (parent == null) actual == listOf("V") else actual == listOf(parent) || actual == listOf("V", parent))
            check(owner.subclasses.mapTo(HashSet()) { it.name } == children[name].orEmpty().toSet())
        }
        fun visit(name: String) {
            val start = positions.size
            val owner = owners.getValue(name)
            for (id in owner.collectionIds) {
                if (id == -1 && owner.isAbstract) continue
                check(id >= 0 && positions.putIfAbsent(id, positions.size) == null)
            }
            for (child in children[name].orEmpty()) visit(child)
            ranges[name] = start until positions.size
        }
        children[null].orEmpty().forEach(::visit)
        check(ranges.size == owners.size)
    }

    private fun localFields(owner: SchemaClass) =
        local.getOrPut(owner.name) { owner.declaredProperties.associateBy { it.name } }

    // Derive the same binding as the validated live edges without a recursive engine lookup per request.
    private fun field(name: String, key: String): SchemaProperty? {
        val input = name to key
        if (!bindings.containsKey(input)) {
            bindings[input] = localFields(owners.getValue(name))[key] ?: parents.getValue(name)?.let { field(it, key) }
        }
        return bindings[input]
    }

    fun inherits(child: String, declaration: InheritedScalarDeclaration): Boolean {
        val interval = ranges.getValue(child)
        val root = ranges.getValue(declaration.owner)
        return child != declaration.owner && interval.first >= root.first && interval.last <= root.last &&
            declaration.key !in localFields(vertex) &&
            field(child, declaration.key)?.ownerClass?.name == declaration.owner
    }

    fun validBacking(
        session: DatabaseSessionEmbedded, check: StartupIndexOmissionCheck,
        request: DeferredIndex, declaration: InheritedScalarDeclaration
    ): Boolean {
        val owner = owners.getValue(declaration.owner)
        val name = declaration.key
        if (name == "@rid" || IndexDefinitionFactory.extractFieldName(name) != name ||
            SchemaClassImpl.decodeClassName(name) != name || name in localFields(vertex)
        ) return false
        val field = localFields(owner)[name] ?: return false
        val type = PersistedScalarType.of(declaration.primitiveTypeName)
        val collate = if (type == PropertyType.STRING) CaseInsensitiveCollate::class.java else DefaultCollate::class.java
        if (field.ownerClass.name != owner.name || field.type != type || field.collate.javaClass != collate ||
            (request.unique && (!field.isMandatory || !field.isNotNull))
        ) return false
        val definition = checkNotNull(check.fields(owner).definition(request, if (request.unique) "UNIQUE" else "NOTUNIQUE"))
        if (definition.className != owner.name || !definition.isAutomatic || definition.properties != listOf(name) ||
            definition.types.singleOrNull() != PropertyTypeInternal.convertFromPublicType(type) ||
            definition.collate?.javaClass != collate || definition.collate != field.collate
        ) return false

        return coverage.getOrPut(owner.name) {
            val expected = ranges.getValue(owner.name)
            val live = check.collectionIds(owner)
            val names = check.coverage(session, owner)
            kotlin.check(null !in names && names.size == live.size)
            !expected.isEmpty() && live.size == expected.last - expected.first + 1 &&
                live.all { positions[it]?.let(expected::contains) == true }
        }
    }
}

private fun IndexCreationPlan.hasPending(request: DeferredIndex): Boolean =
    (request in transactional[request.ownerVertexName].orEmpty()) xor
        (request in nonTransactional[request.ownerVertexName].orEmpty())

private class InheritedNonUniqueEvidence(
    private val session: DatabaseSessionEmbedded,
    private val batch: StartupIndexBatch,
    private val check: StartupIndexOmissionCheck
) {
    private val childCoverage = HashMap<Pair<String, String>, Boolean>()

    fun installed(request: DeferredIndex, strictDeclarationNames: Set<String>? = null): Index? {
        val folded = request.indexName.lowercase(Locale.ROOT)
        if (strictDeclarationNames != null) {
            check(folded !in strictDeclarationNames && !batch.hasInstalledDeclarationPeer(folded))
        }
        val installed = check.installedNonUnique(request)
        // The caller grouped all planned names, including explicit-only work. A verified explicit-only
        // entry excluded from catalogByName cannot be a folded peer of either request here.
        val peers = batch.catalogByName[folded]
        if (check.isInstalledDeclaration(request.indexName)) {
            check(peers == null)
            return checkNotNull(installed)
        }
        if (peers == null) {
            check(installed == null)
        } else {
            check(peers.size == 1 && peers.single().name == request.indexName &&
                installed != null && installed.indexId == peers.single().indexId)
        }
        return installed
    }

    fun hasBacking(
        request: DeferredIndex, declaration: InheritedScalarDeclaration, plan: IndexCreationPlan,
        strictDeclarationNames: Set<String>? = null, hasLocalField: Boolean = true
    ): Boolean {
        val installed = installed(request, strictDeclarationNames)
        if (!hasLocalField) return false
        val expected = definition(request, declaration) ?: return false
        val owner = checkNotNull(batch.owner(request.ownerVertexName))
        val coverage = check.coverage(session, owner)
        check(null !in coverage && coverage.size == check.collectionIds(owner).size)
        if (coverage.isEmpty()) return false
        // A pending definition must be valid and present in exactly one original routed bucket.
        if (installed == null) return plan.hasPending(request)
        val actual = checkNotNull(installed.definition)
        check(session.schema.indexExists(request.indexName))
        return installed.name == request.indexName && installed.type == "NOTUNIQUE" &&
            installed.algorithm == Indexes.chooseDefaultIndexAlgorithm("NOTUNIQUE") &&
            !installed.isRebuilding && installed.indexId != -1 &&
            (strictDeclarationNames == null || installed.metadata.isNullOrEmpty()) &&
            actual.className == request.ownerVertexName && actual.isAutomatic &&
            !actual.isNullValuesIgnored && expected == actual &&
            expected.collate?.javaClass == actual.collate?.javaClass &&
            expected.differenceFrom(actual, null) == null && installed.collections == coverage
    }

    fun covers(parent: String, child: String): Boolean = childCoverage.getOrPut(parent to child) {
        val parentClass = checkNotNull(batch.owner(parent))
        val childClass = checkNotNull(batch.owner(child))
        if (parentClass.name != parent || childClass.name != child || parent !in childClass.superClassesNames) {
            false
        } else {
            val scope = check.scope(parentClass)
            val childIds = check.collectionIds(childClass)
            val coverage = check.coverage(session, childClass)
            check(null !in coverage && coverage.size == childIds.size)
            childIds.isNotEmpty() && childIds.all { it in scope }
        }
    }

    fun matchesDeclaringOwner(request: DeferredIndex, declaration: InheritedScalarDeclaration): Boolean {
        val owner = checkNotNull(batch.owner(request.ownerVertexName))
        check(owner.name == request.ownerVertexName)
        val property = checkNotNull(check.fields(owner).getProperty(declaration.key))
        check(property.name == declaration.key)
        return checkNotNull(property.ownerClass.name) == declaration.owner
    }

    fun definition(request: DeferredIndex, declaration: InheritedScalarDeclaration): IndexDefinition? {
        val owner = checkNotNull(batch.owner(request.ownerVertexName))
        val field = declaration.key
        if (owner.name != request.ownerVertexName || field == "@rid" ||
            IndexDefinitionFactory.extractFieldName(field) != field || SchemaClassImpl.decodeClassName(field) != field
        ) return null
        val fields = check.fields(owner)
        val property = checkNotNull(fields.getProperty(field))
        val type = PersistedScalarType.of(declaration.primitiveTypeName)
        val collate = if (type == PropertyType.STRING) CaseInsensitiveCollate::class.java else DefaultCollate::class.java
        if (property.name != field || property.ownerClass.name != declaration.owner ||
            property.type != type || property.collate.javaClass != collate
        ) return null
        val definition = checkNotNull(fields.definition(request, "NOTUNIQUE"))
        definition.isNullValuesIgnored = false
        // The logical field is exact even when the factory description includes collation.
        return definition.takeIf {
            it.className == owner.name && it.isAutomatic && it.properties == listOf(field) &&
                it.types.singleOrNull() == PropertyTypeInternal.convertFromPublicType(type) &&
                it.collate?.javaClass == collate && it.collate == property.collate
        }
    }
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
