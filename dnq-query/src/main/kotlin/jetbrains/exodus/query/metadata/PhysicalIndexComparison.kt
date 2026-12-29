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

import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.index.IndexManagerAbstract
import com.jetbrains.youtrackdb.internal.core.index.Indexes
import com.jetbrains.youtrackdb.internal.core.index.PropertyLinkBagSecondaryIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CancellationException

/** Catalog and scope operations used by one comparison view. */
internal interface PhysicalIndexReads {
    fun roster(manager: IndexManagerAbstract, session: DatabaseSessionEmbedded): Collection<Index> =
        manager.getIndexes(session)

    fun owner(schema: Schema, name: String): SchemaClass? = schema.getClass(name)

    fun coversCollections(collections: Set<String?>, requested: Set<String?>): Boolean = collections.containsAll(requested)
}

internal object LivePhysicalIndexReads : PhysicalIndexReads

internal enum class PhysicalIndexStatus { COMPATIBLE, CONFIRMED_MISSING, INCOMPATIBLE, UNVERIFIABLE }

internal sealed interface NativeIndexComponent {
    val property: String

    data class Scalar(val binding: ModelIndexField) : NativeIndexComponent {
        override val property: String get() = binding.field.databaseName
    }

    data class LinkBagByValue(
        val declaringClass: String,
        override val property: String,
        val edgeClass: String
    ) : NativeIndexComponent
}

/** Explicit ordered schema expectations for comparison only, not a physical build plan. */
internal data class NativeIndexDefinition(
    val name: String,
    val owner: String,
    val components: List<NativeIndexComponent>,
    val unique: Boolean,
    val includesNulls: Boolean
)

internal fun NativeIndexDefinition.specifications() = components.map {
    when (it) {
        is NativeIndexComponent.Scalar -> it.property
        is NativeIndexComponent.LinkBagByValue -> "${it.property} by value"
    }
}

internal data class IndexDefinitionCheck(
    val status: PhysicalIndexStatus,
    val detail: String? = null,
    val cause: RuntimeException? = null
)

internal sealed interface NativeIndexScopeCheck {
    data class Resolved(val sourceClasses: Set<String>) : NativeIndexScopeCheck
    data class Rejected(val check: IndexDefinitionCheck) : NativeIndexScopeCheck
}

private val compatible = IndexDefinitionCheck(PhysicalIndexStatus.COMPATIBLE)
private val confirmedMissing = IndexDefinitionCheck(PhysicalIndexStatus.CONFIRMED_MISSING)
private fun unknown(detail: String, cause: RuntimeException? = null) =
    IndexDefinitionCheck(PhysicalIndexStatus.UNVERIFIABLE, detail, cause)
private fun conflict(detail: String) = IndexDefinitionCheck(PhysicalIndexStatus.INCOMPATIBLE, detail)

/** Borrow a single catalog view of the caller's transaction; do not retain the view. */
internal fun <Result> DatabaseSessionEmbedded.inPhysicalIndexView(
    unavailable: (IndexDefinitionCheck) -> Result,
    reads: PhysicalIndexReads = LivePhysicalIndexReads,
    allowScalarPredecessor: Boolean = false,
    compare: (PhysicalIndexView) -> Result
): Result {
    check(isTxActive) { "Index comparison requires an active caller transaction" }
    val view = try {
        PhysicalIndexView(this, reads, allowScalarPredecessor)
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        return unavailable(unknown("Cannot read index roster", e))
    }
    return compare(view)
}

internal class PhysicalIndexView(
    internal val session: DatabaseSessionEmbedded,
    private val reads: PhysicalIndexReads,
    private val allowScalarPredecessor: Boolean,
) {
    private val schema = session.schema
    private val manager = session.sharedContext.indexManager
    private val roster = reads.roster(manager, session).groupBy(Index::getName)
    private val classes = HashMap<String, SchemaClass?>()
    private val lookups = StartupIndexOmissionCheck()
    private val covered = HashMap<Pair<String, String>, Boolean>()
    private var nativeScopes: MutableMap<String, NativeScope>? = null

    private fun owner(name: String): SchemaClass? {
        if (name !in classes) classes[name] = reads.owner(schema, name)?.takeIf { it.name == name }
        return classes[name]
    }

    private fun collectionNames(owner: SchemaClass): Set<String?>? = lookups.coverage(session, owner)
        .takeIf { it.isNotEmpty() && null !in it && it.size == lookups.collectionIds(owner).size }

    internal fun <Result> compareCatalog(
        name: String,
        rejected: (IndexDefinitionCheck) -> Result,
        compare: (Index?) -> Result
    ): Result {
        val listed = roster[name].orEmpty()
        val actual = manager.getIndex(session, name)
        // The schema existence check reads the committed catalog on this pin. Do not
        // accept pending replacements just because that check still finds the old name.
        val exists = schema.indexExists(name)
        if (listed.size > 1 || listed.singleOrNull() !== actual || exists != (actual != null) ||
            manager.getIndex(name) !== actual || (actual != null && actual.name != name)
        ) return rejected(unknown("Index roster, schema and exact lookup disagree"))
        return compare(actual)
    }

    /** Check the catalog roster, without opening definitions of the planned keys or index entries. */
    fun requireOnlyOwnedIndexes(owners: Set<String>, allowedNames: Set<String>) {
        for ((name, indexes) in roster) {
            if (name in allowedNames) continue
            for (index in indexes) {
                val owner = index.definition?.className
                check(owner !in owners && allowedNames.none { it.equals(name, ignoreCase = true) }) {
                    "Unexpected application index '$name' on [$owner]"
                }
            }
        }
    }

    /** A case alias is never recovery authority, even when it would be ignored by normal catalog comparison. */
    fun requireExactCatalogNames(names: Set<String>) {
        if (names.isEmpty()) return
        val exact = names.associateBy { it.lowercase(Locale.ROOT) }
        check(exact.size == names.size) { "Conflicting index names in interrupted batch" }
        for (name in roster.keys) {
            val wanted = exact[name.lowercase(Locale.ROOT)] ?: continue
            check(wanted == name) { "Interrupted index '$wanted' has a catalog alias '$name'" }
        }
    }

    fun requireAbsentCatalogName(name: String) {
        val failure = readEvidence<IndexDefinitionCheck?>({ it }) {
            val alias = roster.keys.firstOrNull { it != name && it.equals(name, ignoreCase = true) }
            if (alias != null) return@readEvidence conflict("Planned index catalog name conflicts with alias '$alias'")
            compareCatalog(name, { it }) { index ->
                if (index == null) null else conflict("Planned index catalog name is occupied")
            }
        }
        if (failure != null) throw failure.rejection(name)
    }

    /** Recover only the stock per-element backing with the exact native definition and covered collections. */
    fun compareSet(request: DeferredIndex): IndexDefinitionCheck = readEvidence({ it }) {
        val name = request.indexName
        val owner = owner(request.ownerVertexName) ?: return@readEvidence unknown("Missing exact set index owner")
        val key = request.properties.singleOrNull() ?: return@readEvidence unknown("Unresolved set index key")
        if (!owner.isVertexType || request.unique || !key.isBareIndexKey()) return@readEvidence conflict("Invalid set index request")
        val collections = collectionNames(owner) ?: return@readEvidence unknown("Unresolved set index collection coverage")
        if (scopeFor(owner).sourceClasses == null) return@readEvidence unknown("Unresolved set index source scope")
        val fields = lookups.fields(owner)
        val property = fields.getProperty(key) ?: return@readEvidence unknown("Missing set index field")
        val linkedType = property.linkedType ?: return@readEvidence unknown("Missing set index element type")
        if (property.name != key || property.type != PropertyType.EMBEDDEDSET || property.id == null ||
            owner.allSubclasses.any { descendant ->
                val field = lookups.fields(descendant).getProperty(key)
                field == null || field.name != key || field.id != property.id || field.ownerClass.name != property.ownerClass.name ||
                    field.type != property.type || field.linkedType != linkedType || field.collate != property.collate
            }
        ) return@readEvidence conflict("Incompatible effective set index field")
        val kind = "NOTUNIQUE"
        val expected = fields.definition(request, kind) ?: return@readEvidence unknown("Cannot derive the set index definition")
        expected.isNullValuesIgnored =
            session.storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT)
        if (!expected.isAutomatic || expected.className != owner.name || expected.properties.singleOrNull() != key ||
            expected.types.singleOrNull() != PropertyTypeInternal.convertFromPublicType(linkedType)
        ) return@readEvidence unknown("Derived set index differs from the planned key")
        compareCatalog(name, { it }) { actual ->
            compareInstalled(actual, owner.name, collections, kind, expected, expected.fieldsToIndex)
        }
    }

    fun compareScalar(planned: PhysicalIndexDefinition): IndexDefinitionCheck = compareScalar(planned, exactVertexScope = false)

    fun compareScalarOnVertexScope(planned: PhysicalIndexDefinition): IndexDefinitionCheck =
        compareScalar(planned, exactVertexScope = true)

    private fun compareScalar(planned: PhysicalIndexDefinition, exactVertexScope: Boolean): IndexDefinitionCheck = readEvidence({ it }) {
        val name = planned.name ?: return@readEvidence unknown("Unresolved index name")
        compareCatalog(name, { it }) { actual -> compareScalar(planned, actual, exactVertexScope) }
    }

    private fun compareScalar(planned: PhysicalIndexDefinition, actual: Index?, exactVertexScope: Boolean): IndexDefinitionCheck {
        val target = planned.backing
        val keys = planned.keys.filterNotNull()
        if (keys.size != planned.keys.size || keys.isEmpty() || keys.size != target.fields.size ||
            !target.fields.zip(keys).all { (field, key) -> field.isPlainScalar(key) }
        ) return unknown("Unresolved or unsupported index keys")

        val owner = owner(target.owner) ?: return unknown("No exact schema class for ${target.owner}")
        val collections = collectionNames(owner) ?: return unknown("Unresolved collection coverage for ${owner.name}")
        fun verifyFields(scope: SchemaClass): IndexDefinitionCheck? {
            val fields = lookups.fields(scope)
            for ((desired, key) in target.fields.zip(keys)) {
                val field = fields.getProperty(key) ?: return unknown("Missing effective field ${scope.name}.$key")
                if (!field.matchesScalar(key, desired))
                    return conflict("Effective field ${scope.name}.$key differs from the planned binding")
            }
            return null
        }
        if (exactVertexScope) {
            if (!owner.isVertexType) return conflict("Index owner ${owner.name} is not a vertex class")
            val scope = scopeFor(owner)
            if (scope.sourceClasses == null) return unknown("Unresolved index source scope for ${owner.name}")
            for (field in target.fields) {
                val check = scope.checkBinding(NativeIndexComponent.Scalar(field))
                if (check.status != PhysicalIndexStatus.COMPATIBLE) return check
            }
        } else verifyFields(owner)?.let { return it }

        val checkedScopes = hashSetOf(owner.name)
        for ((_, request, backing) in planned.coverage) {
            if (backing !== target || request.fields != target.fields || (request.unique && !target.unique)) {
                return unknown("Unproved coverage for ${request.owner}")
            }
            if (!checkedScopes.add(request.owner)) continue
            val requester = owner(request.owner) ?: return unknown("No exact schema class for ${request.owner}")
            val requestedCollections = collectionNames(requester)
                ?: return unknown("Unresolved collection coverage for ${request.owner}")
            if (!covered.getOrPut(owner.name to requester.name) {
                    reads.coversCollections(collections, requestedCollections) &&
                        lookups.scope(owner).containsAll(lookups.scope(requester))
                }
            ) return conflict("Index owner ${owner.name} does not cover ${request.owner}")
            if (!exactVertexScope) verifyFields(requester)?.let { return it }
        }

        val kind = if (target.unique) "UNIQUE" else "NOTUNIQUE"
        val expected = lookups.fields(owner).definition(keys, kind)
            ?: return unknown("Cannot derive the engine definition")
        expected.isNullValuesIgnored = !target.includesNulls
        if (!expected.isAutomatic || expected.className != owner.name || expected.properties != keys ||
            expected.types.toList() != target.fields.map { PropertyTypeInternal.convertFromPublicType(it.keyType) }
        ) return unknown("Derived engine definition differs from the planned keys")
        return compareInstalled(actual, owner.name, collections, kind, expected)
    }

    fun compareNative(planned: NativeIndexDefinition): IndexDefinitionCheck =
        withCompatibleNativeIndex(planned, { it }) { compatible }

    /** Read from the exact handle validated in this view. Do not retain it outside the callback. */
    fun <Result> withCompatibleNativeIndex(
        planned: NativeIndexDefinition,
        rejected: (IndexDefinitionCheck) -> Result,
        read: (Index) -> Result
    ): Result = readEvidence(rejected) {
        compareCatalog(planned.name, rejected) { actual ->
            val check = compareNative(planned, actual)
            if (check.status == PhysicalIndexStatus.COMPATIBLE) read(checkNotNull(actual)) else rejected(check)
        }
    }

    /** Verify the exact class scopes behind the collection coverage before asking for link proof. */
    fun nativeSourceScope(ownerName: String, requestOwners: Set<String>): NativeIndexScopeCheck =
        readEvidence({ NativeIndexScopeCheck.Rejected(it) }) {
            val owner = owner(ownerName)
                ?: return@readEvidence NativeIndexScopeCheck.Rejected(unknown("No exact schema class for $ownerName"))
            if (!owner.isVertexType) return@readEvidence NativeIndexScopeCheck.Rejected(
                conflict("Native index owner $ownerName is not a vertex class")
            )
            val classes = if (collectionNames(owner) == null) null else scopeFor(owner).sourceClasses
            if (classes == null) return@readEvidence NativeIndexScopeCheck.Rejected(
                unknown("Unresolved native source scope for $ownerName")
            )
            for (requester in requestOwners) {
                if (requester in classes) continue
                val check = if (owner(requester) == null) unknown("No exact schema class for $requester")
                else conflict("Index owner $ownerName does not cover $requester")
                return@readEvidence NativeIndexScopeCheck.Rejected(check)
            }
            NativeIndexScopeCheck.Resolved(classes)
        }

    private fun compareNative(planned: NativeIndexDefinition, actual: Index?): IndexDefinitionCheck {
        val keys = planned.components.map(NativeIndexComponent::property)
        if (planned.components.none { it is NativeIndexComponent.LinkBagByValue } ||
            keys.any { !it.isBareIndexKey() } ||
            planned.components.any { it is NativeIndexComponent.Scalar && !it.binding.isPlainScalar(it.property) }
        ) return unknown("Unresolved or unsupported native index keys")

        val owner = owner(planned.owner) ?: return unknown("No exact schema class for ${planned.owner}")
        if (!owner.isVertexType) return conflict("Native index owner ${owner.name} is not a vertex class")
        val collections = collectionNames(owner) ?: return unknown("Unresolved collection coverage for ${owner.name}")
        val scope = scopeFor(owner)
        for (component in planned.components) {
            val check = scope.checkBinding(component)
            if (check.status != PhysicalIndexStatus.COMPATIBLE) return check
        }

        val kind = if (planned.unique) "UNIQUE" else "NOTUNIQUE"
        val specifications = planned.specifications()
        val expected = lookups.fields(owner).definition(specifications, kind)
            ?: return unknown("Cannot derive the native engine definition")
        expected.isNullValuesIgnored = !planned.includesNulls
        // Creation takes bare scalar names. The pin renders a non-default scalar collation
        // in fieldsToIndex, independently of the link's mandatory extraction mode.
        val readback = expected.fieldsToIndex
        if (!expected.isAutomatic || expected.className != owner.name || expected.properties != keys ||
            readback.size != specifications.size || !expected.hasNativeComponents(planned.components)
        ) return unknown("Derived engine definition differs from the planned native keys")
        for ((position, field) in readback.withIndex()) {
            val component = planned.components[position]
            val wanted = if (component is NativeIndexComponent.Scalar &&
                component.binding.comparison == CaseInsensitiveCollate::class.java.name
            ) "${component.property} collate ${CaseInsensitiveCollate.NAME}" else specifications[position]
            if (field != wanted) return unknown("Derived native field $position differs: expected $wanted, found $field")
        }
        return compareInstalled(actual, owner.name, collections, kind, expected, readback)
    }

    private fun scopeFor(owner: SchemaClass): NativeScope {
        val scopes = nativeScopes ?: HashMap<String, NativeScope>().also { nativeScopes = it }
        return scopes.getOrPut(owner.name) { NativeScope(owner) }
    }

    private inner class NativeScope(private val owner: SchemaClass) {
        private val subclasses = owner.allSubclasses
        private val checkedBindings = HashMap<NativeIndexComponent, IndexDefinitionCheck>()
        val sourceClasses: Set<String>? by lazy(LazyThreadSafetyMode.NONE) { resolveSourceClasses() }

        private fun resolveSourceClasses(): Set<String>? {
            val classes = linkedSetOf<String>()
            val collections = HashSet<Int>()
            fun include(source: SchemaClass): Boolean {
                if (!source.isVertexType || !classes.add(source.name)) return false
                var hasCollection = false
                for (id in source.collectionIds) {
                    if (id == ABSTRACT_COLLECTION_ID) continue
                    if (schema.getClassByCollectionId(id)?.name != source.name || !collections.add(id)) return false
                    hasCollection = true
                }
                return source.isAbstract || hasCollection
            }
            if (!include(owner) || subclasses.any { !include(it) } || collections != lookups.scope(owner)) return null
            return Collections.unmodifiableSet(classes)
        }

        fun checkBinding(component: NativeIndexComponent): IndexDefinitionCheck =
            checkedBindings.getOrPut(component) {
                verifyNativeField(owner, component)
                    ?: subclasses.firstNotNullOfOrNull { verifyNativeField(it, component) }
                    ?: compatible
            }
    }

    private fun verifyNativeField(scope: SchemaClass, component: NativeIndexComponent): IndexDefinitionCheck? {
        val key = component.property
        val field = lookups.fields(scope).getProperty(key) ?: return unknown("Missing effective field ${scope.name}.$key")
        val matches = when (component) {
            is NativeIndexComponent.Scalar -> field.matchesScalar(key, component.binding, allowScalarPredecessor)
            is NativeIndexComponent.LinkBagByValue ->
                field.name == key && field.ownerClass.name == component.declaringClass &&
                    field.type == PropertyType.LINKBAG &&
                    field.linkedClass?.takeIf { it.isEdgeType }?.name == component.edgeClass
        }
        return if (matches) null else conflict("Effective field ${scope.name}.$key differs from the planned binding")
    }

    private inline fun <Result> readEvidence(
        unavailable: (IndexDefinitionCheck) -> Result,
        read: () -> Result
    ): Result = try {
        read()
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        unavailable(unknown("Cannot read index evidence", e))
    }

    private fun compareInstalled(
        actual: Index?,
        owner: String,
        collections: Set<String?>,
        kind: String,
        expected: IndexDefinition,
        specifications: List<String>? = null
    ): IndexDefinitionCheck {
        if (actual == null) return confirmedMissing
        if (actual.indexId < 0 || actual.isRebuilding) return unknown("Installed index is not active")
        val installed = actual.definition ?: return unknown("Installed index has no definition")
        if (actual.type != kind || actual.algorithm != Indexes.chooseDefaultIndexAlgorithm(kind)) {
            return conflict("Installed kind or algorithm differs")
        }
        val metadata = actual.metadata
        if (!metadata.isNullOrEmpty() && metadata != mapOf("ignoreNullValues" to expected.isNullValuesIgnored)) {
            return conflict("Installed index options differ")
        }
        if (!installed.isAutomatic || installed.className != owner ||
            installed.isNullValuesIgnored != expected.isNullValuesIgnored || actual.collections != collections
        ) return conflict("Installed owner, NULL policy or collection coverage differs")
        expected.differenceFrom(installed, null)?.let { return conflict(it) }
        if (specifications != null && installed.fieldsToIndex != specifications)
            return conflict("Installed native field specifications differ")
        if (!expected.hasExactComponents(installed)) return conflict("Installed component definition differs")
        return compatible
    }
}

private fun IndexDefinition.hasExactComponents(actual: IndexDefinition): Boolean =
    this == actual && className == actual.className && isNullValuesIgnored == actual.isNullValuesIgnored &&
        collate?.javaClass == actual.collate?.javaClass && collate == actual.collate &&
        (this !is CompositeIndexDefinition || (actual is CompositeIndexDefinition &&
            indexDefinitions.size == actual.indexDefinitions.size &&
            indexDefinitions.indices.all { indexDefinitions[it].hasExactComponents(actual.indexDefinitions[it]) }))

private fun IndexDefinition.hasNativeComponents(components: List<NativeIndexComponent>): Boolean {
    val definitions = (this as? CompositeIndexDefinition)?.indexDefinitions
    val keyTypes = types
    return (definitions?.size ?: 1) == components.size && keyTypes.size == components.size &&
        components.indices.all { position ->
            val mode = (definitions?.get(position) ?: this) is PropertyLinkBagSecondaryIndexDefinition
            when (val component = components[position]) {
                is NativeIndexComponent.Scalar -> !mode &&
                    keyTypes[position] == PropertyTypeInternal.convertFromPublicType(component.binding.keyType)
                is NativeIndexComponent.LinkBagByValue -> mode && keyTypes[position] == PropertyTypeInternal.LINK
            }
        }
}

/** Only migration preflight may accept the other DNQ requiredness state. Index definitions stay exact. */
internal fun SchemaProperty.matchesScalar(
    key: String, desired: ModelIndexField, allowPredecessor: Boolean = false,
): Boolean {
    val required = desired.optional == false
    return name == key && ownerClass.name == desired.declaration?.owner && type == desired.keyType &&
        isMandatory == isNotNull && (isMandatory == required || allowPredecessor) &&
        collate?.javaClass?.name == desired.comparison
}

internal fun ModelIndexField.isPlainScalar(key: String): Boolean =
    resolved && field.isProperty && field.databaseName == key && options?.isEmpty() == true &&
        (comparison == DefaultCollate::class.java.name || comparison == CaseInsensitiveCollate::class.java.name) &&
        key.isBareIndexKey()

internal fun String.isBareIndexKey(): Boolean =
    isNotEmpty() && this != "@rid" && IndexDefinitionFactory.extractFieldName(this) == this &&
        SchemaClassImpl.decodeClassName(this) == this
