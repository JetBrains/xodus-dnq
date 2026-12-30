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

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import jetbrains.exodus.database.TransientEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.query.metadata.*
import kotlinx.dnq.XdEnumEntityType
import kotlinx.dnq.XdInheritedScalarIndexes
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.link.OnDeletePolicy
import kotlinx.dnq.link.XdLink
import kotlinx.dnq.simple.RequireIfConstraint
import kotlinx.dnq.simple.XdConstrainedProperty
import kotlinx.dnq.simple.XdPropertyRequirement
import kotlinx.dnq.simple.XdWrappedProperty
import kotlinx.dnq.simple.custom.type.XdCustomTypeProperty
import kotlinx.dnq.singleton.XdSingletonEntityType
import kotlinx.dnq.store.EntityLifecycleImpl
import kotlinx.dnq.store.container.PreparedEntityStore
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.IdentityHashMap
import kotlin.jvm.internal.CallableReference
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaType

fun initMetaData(hierarchy: Map<String, XdHierarchyNode>, entityStore: TransientEntityStoreImpl) =
    initMetaData(hierarchy, entityStore, firstUseBeforeIndices = null,
        migrationCapture = (entityStore as? PreparedEntityStore)?.takeDeclarations())

private fun initMetaData(
    hierarchy: Map<String, XdHierarchyNode>,
    entityStore: TransientEntityStoreImpl,
    firstUseBeforeIndices: (() -> Unit)?,
    migrationCapture: CompleteDeclarationCapture? = null,
) {
    val naturalNodes = hierarchy.filter {
        it.value.entityType is XdNaturalEntityType<*>
    }
    val modelMetaData = entityStore.modelMetaData as ModelMetaDataImpl

    val linkValidator = LinkValidator()
    /*
     * The whole model - entity types AND links - is assembled inside one buildModel block so that
     * the schema-application callbacks fire exactly once, over the complete model (XD-1283
     * performance). Without it the first addLinkMetaData below triggers prepare() (a full
     * onPrepared pass over an association-less model) and every link after it its own
     * onAddAssociation - i.e. one schema transaction, one tx-local schema copy and one index pass
     * per link, which on a model with hundreds of types dominates startup.
     */
    fun assemble(
        collect: Boolean = false, collectInheritedNonUnique: Boolean = false
    ): StartupIndexDeclarations {
        val inherited = HashMap<String, InheritedScalarDeclaration>()
        val scalars = HashMap<String, Set<String>>()
        val inheritedNonUnique = if (collectInheritedNonUnique) HashMap<String, Map<String, InheritedScalarDeclaration>>() else null
        val inheritedUniqueOrigins = if (collectInheritedNonUnique) IdentityHashMap<Index, InheritedScalarDeclaration>() else null
        val bindings by lazy { InheritedScalarBindings(naturalNodes) }
        val evidenceOwners = if (collect) inheritedEvidenceOwners(naturalNodes) else emptySet()
        naturalNodes.forEach { (entityTypeName, node) ->
            entityStore.registerCustomTypes(node)
            val explicit = if (migrationCapture != null) {
                migrationCapture.runtimeInheritedIndexes(entityTypeName)
            } else {
                val references = (node.entityType as? XdInheritedScalarIndexes<*>)?.nonUniqueIndexedProperties.orEmpty()
                if (references.isEmpty()) emptyList() else bindings.resolve(node, references)
            }
            val parent = node.parentNode?.takeIf { inheritedNonUnique != null && naturalNodes[it.entityType.entityType] === it }
            val grandparent = parent?.parentNode?.takeIf { naturalNodes[it.entityType.entityType] === it }
            modelMetaData.addEntityMetaData(
                entityTypeName, node, inherited.takeIf { entityTypeName in evidenceOwners }, scalars.takeIf { collect },
                explicit, parent, inheritedNonUnique, inheritedUniqueOrigins, grandparent,
                if (grandparent == null) null else bindings,
                capturedIndexes = migrationCapture?.declarations?.types?.getValue(entityTypeName)?.indexes,
            )
        }

        naturalNodes.forEach { (entityTypeName, node) ->
            node.linkProperties.forEach link@{ (key, sourceEnd) ->
                if (migrationCapture != null) {
                    // The launcher already resolved and validated these physical slots.
                    val aliases = migrationCapture.inheritedLinkOrigins
                    if (aliases.isNotEmpty() && LinkSlotId(entityTypeName, key) in aliases) return@link
                } else {
                    val origin = node.inheritedLinkOrigin(key, sourceEnd)
                    if (origin != null) {
                        val base = origin.linkProperties.getValue(key).delegate
                        val derived = sourceEnd.delegate
                        require(derived.oppositeEntityType.entityType == base.oppositeEntityType.entityType &&
                            derived.cardinality == base.cardinality && derived.endType == base.endType &&
                            derived.onDelete == base.onDelete && derived.onTargetDelete == base.onTargetDelete &&
                            derived.oppositeField?.name == base.oppositeField?.name &&
                            derived.dbOppositePropertyName == base.dbOppositePropertyName
                        ) { "Incompatible relationship override $entityTypeName::$key" }
                        return@link
                    }
                }
                linkValidator.oneMore(entityTypeName, sourceEnd,
                    if (migrationCapture == null) null else getTargetEnd(hierarchy, sourceEnd.delegate)?.dbPropertyName)
                modelMetaData.addLinkMetaData(hierarchy, entityTypeName, sourceEnd, node)
            }
        }
        if (migrationCapture != null) {
            for (visit in migrationCapture.extensionVisits) for ((host, key) in visit.matches) {
                val node = hierarchy.getValue(host)
                val sourceEnd = node.linkProperties.getValue(key)
                linkValidator.oneMore(host, sourceEnd, getTargetEnd(hierarchy, sourceEnd.delegate)?.dbPropertyName)
                modelMetaData.addLinkMetaData(hierarchy, host, sourceEnd, node)
            }
        } else {
            val deprecatedNodes = hierarchy.filterValues { it.entityType !is XdNaturalEntityType<*> }
            XdModel.plugins.flatMap { it.typeExtensions }.forEach { extension ->
                deprecatedNodes.forEach { (entityTypeName, node) ->
                    node.linkProperties.values.forEach { sourceEnd ->
                        if (sourceEnd.property == extension) {
                            linkValidator.oneMore(entityTypeName, sourceEnd)
                            // will add all data to sub types automatically
                            modelMetaData.addLinkMetaData(hierarchy, node.entityType.entityType, sourceEnd, node)
                        }
                    }
                }
            }
        }
        return StartupIndexDeclarations(
            inherited, scalars, inheritedNonUnique.orEmpty(), inheritedUniqueOrigins.orEmpty()
        )
    }
    if (modelMetaData is YTDBModelMetaData) {
        modelMetaData.buildModelWithIndexDeclarations(firstUseBeforeIndices, ::assemble)
    } else {
        modelMetaData.buildModel { assemble() }
    }
    linkValidator.validate()
    entityStore.entityLifecycle = EntityLifecycleImpl()

    /**
     * This explicitly prepares all data structures within model metadata. If we don't invoke
     * preparation here, then it would be performed on demand and very likely simultaneously in two
     * threads: EventMultiplexer and the one executing App.init().
     *
     * buildModel above already performed the preparing pass; this call is the memoized no-op that
     * keeps the guarantee explicit.
     */
    modelMetaData.prepare()

    // JT-57205: we should be able to start in read-only mode
    // TODO here should be readonly check
    entityStore.transactional { txn ->
        naturalNodes.values.asSequence().map {
            it.entityType
        }.filterIsInstance<XdEnumEntityType<*>>().forEach {
            it.initEnumValues(txn)
        }

        naturalNodes.values.asSequence().map {
            it.entityType
        }.filterIsInstance<XdNaturalEntityType<*>>().forEach {
            it.initEntityType()
        }

        naturalNodes.values.asSequence().map {
            it.entityType
        }.filterIsInstance<XdSingletonEntityType<*>>().forEach {
            it.get()
        }
    }

}


private fun TransientEntityStore.registerCustomTypes(node: XdHierarchyNode) {
    node.getAllProperties()
        .map { it.delegate }
        .filterIsInstance<XdCustomTypeProperty<*>>()
        .mapNotNull { it.binding }
        .forEach { it.register(this) }
}

// Use the same modeled parent names as entity assembly, without walking ancestor chains.
// Plan from registered slots before assembly adds inherited copies to logical ownIndexes.
internal fun planLiveDeclarationIndexes(
    nodes: Map<String, XdHierarchyNode>, autoIndex: Boolean, vararg facts: DeclarationFact<*>
): DeclarationIndexPlan = projectLiveIndexDeclarations(nodes, autoIndex, facts)

private fun inheritedEvidenceOwners(nodes: Map<String, XdHierarchyNode>): Set<String> {
    val children = nodes.entries.groupBy { it.value.parentNode?.entityType?.entityType }
    return buildSet {
        for ((name, _) in children[null].orEmpty()) {
            val leaves = children[name].orEmpty()
            if (leaves.size != 2 || leaves.any { it.key in children }) continue
            add(name)
            leaves.forEach { add(it.key) }
        }
    }
}

/** Assembles live metadata using only indexing facts supplied for this call. */
internal fun ModelMetaDataImpl.addEntityMetaData(
    entityTypeName: String,
    node: XdHierarchyNode,
    declarations: MutableMap<String, InheritedScalarDeclaration>?,
    scalarDeclarations: MutableMap<String, Set<String>>?,
    explicit: List<InheritedScalarDeclaration>,
    modeledParent: XdHierarchyNode?,
    inheritedNonUnique: MutableMap<String, Map<String, InheritedScalarDeclaration>>?,
    inheritedUniqueOrigins: MutableMap<Index, InheritedScalarDeclaration>?,
    modeledGrandparent: XdHierarchyNode?,
    bindings: InheritedScalarBindings?,
    vararg indexingFacts: DeclarationFact<IndexingIntent>,
    capturedIndexes: List<IndexDeclaration>? = null,
) {
    addEntityMetaData(EntityMetaDataImpl().apply {
        type = entityTypeName
        superType = node.parentNode?.entityType?.entityType
        if (explicit.isNotEmpty()) inheritedScalarIndexes = explicit
        isAbstract = Modifier.isAbstract(node.entityType.javaClass.enclosingClass.modifiers)
        var inheritedKey: InheritedScalarDeclaration? = null
        var sawUnique = false
        // Count only candidate names from this node, in the existing declaration traversal.
        // A local alias or ancestor with the same database name makes provenance ambiguous.
        val scalarCounts = if (scalarDeclarations != null) {
            node.simpleProperties.values.asSequence()
                .filter { it.delegate.isAutoIndexed && it.delegate.propertyType == PropertyType.PRIMITIVE }
                .associate { it.dbPropertyName to 0 }.toMutableMap()
        } else null
        val aliasCounts = modeledParent?.let { parent ->
            sequenceOf(parent, modeledGrandparent).filterNotNull().flatMap { it.simpleProperties.values }
                .filter {
                    it.delegate.isAutoIndexed && it.delegate.propertyType == PropertyType.PRIMITIVE &&
                        it.dbPropertyName != LOCAL_ENTITY_ID_PROPERTY_NAME
                }
                .associateTo(HashMap()) { it.dbPropertyName to 0 }
                .takeIf { it.isNotEmpty() }
        }
        val inheritedCandidates = aliasCounts?.let { HashMap<String, InheritedScalarDeclaration>() }
        val uniqueDelegates = inheritedUniqueOrigins?.let { HashSet<XdHierarchyNode.SimpleProperty>() }
        val deepCounts = if (modeledGrandparent != null) HashMap<String, Int>() else null
        val deepCandidates = if (modeledGrandparent != null) HashMap<String, InheritedScalarDeclaration>() else null
        fun propertyMetaData(it: XdHierarchyNode.SimpleProperty, suppliedIntent: IndexingIntent?): SimplePropertyMetaDataImpl {
            scalarCounts?.computeIfPresent(it.dbPropertyName) { _, count -> count + 1 }
            aliasCounts?.computeIfPresent(it.dbPropertyName) { _, count -> count + 1 }
            deepCounts?.merge(it.dbPropertyName, 1, { count, increment -> count + increment })
            val (simpleTypeName, typeParameters) = it.property.returnType.javaType.let { propertyJavaType ->
                when (propertyJavaType) {
                    is Class<*> -> propertyJavaType.simpleName to null
                    is ParameterizedType ->
                        (propertyJavaType.rawType as Class<*>).simpleName to
                                (propertyJavaType.actualTypeArguments.map { argType ->
                                    argType.typeName.substringAfterLast(
                                        "."
                                    ).lowercase()
                                })

                    else -> throw IllegalArgumentException("Cannot identify simple property type name")
                }
            }

            // Match the actual modeled declaration before aliases are flattened into metadata.
            if (inheritedCandidates != null && modeledParent != null &&
                modeledParent.simpleProperties[it.property.name] === it && it.property.name !in node.simpleProperties &&
                aliasCounts?.containsKey(it.dbPropertyName) == true && it.delegate.isAutoIndexed &&
                typeParameters == null && it.delegate.propertyType == PropertyType.PRIMITIVE
            ) {
                inheritedCandidates[it.dbPropertyName] =
                    InheritedScalarDeclaration(it.dbPropertyName, modeledParent.entityType.entityType, simpleTypeName)
                if (it.delegate.requirement == XdPropertyRequirement.UNIQUE && !it.property.returnType.isMarkedNullable) {
                    uniqueDelegates?.add(it)
                }
            } else if (inheritedCandidates != null && modeledGrandparent != null && modeledParent != null &&
                modeledGrandparent.simpleProperties[it.property.name] === it &&
                it.property.name !in node.simpleProperties && it.property.name !in modeledParent.simpleProperties &&
                aliasCounts?.containsKey(it.dbPropertyName) == true && it.delegate.isAutoIndexed &&
                typeParameters == null && it.delegate.propertyType == PropertyType.PRIMITIVE &&
                bindings?.usesDeclaringGetter(node, modeledGrandparent, it.property) == true
            ) {
                inheritedCandidates[it.dbPropertyName] =
                    InheritedScalarDeclaration(it.dbPropertyName, modeledGrandparent.entityType.entityType, simpleTypeName)
            }
            if (deepCandidates != null && modeledGrandparent != null && modeledParent != null &&
                it.dbPropertyName != LOCAL_ENTITY_ID_PROPERTY_NAME && it.delegate.isAutoIndexed &&
                typeParameters == null && it.delegate.propertyType == PropertyType.PRIMITIVE
            ) {
                val owner = bindings?.declaringAncestor(node, modeledParent, it)
                if (owner != null) {
                    deepCandidates[it.dbPropertyName] =
                        InheritedScalarDeclaration(it.dbPropertyName, owner.entityType.entityType, simpleTypeName)
                    if (it.delegate.requirement == XdPropertyRequirement.UNIQUE && !it.property.returnType.isMarkedNullable) {
                        uniqueDelegates?.add(it)
                    }
                }
            }
            if (declarations != null && it.delegate.requirement == XdPropertyRequirement.UNIQUE) {
                inheritedKey = if (!sawUnique && typeParameters == null &&
                    it.delegate.propertyType == PropertyType.PRIMITIVE
                ) InheritedScalarDeclaration(it.dbPropertyName, superType ?: entityTypeName, simpleTypeName)
                else null
                sawUnique = true
            }

            val auditedIntent = it.delegate.safeIndexingIntent()
            require(auditedIntent == null || suppliedIntent == null) {
                "Cannot override declaration fact auto-indexing for ${it.property.name}"
            }
            return SimplePropertyMetaDataImpl(it.dbPropertyName, simpleTypeName, typeParameters).apply {
                type = it.delegate.propertyType
                if (auditedIntent != null) {
                    setIndexingIntent(auditedIntent)
                } else {
                    // The legacy getter decides startup eligibility, not the exact request.
                    setIndexingState(suppliedIntent, it.delegate.isAutoIndexed)
                }
            }
        }
        val simpleProperties = if (indexingFacts.isEmpty()) {
            node.getAllProperties().map { propertyMetaData(it, null) }.toList()
        } else {
            // Keep the declaring node while resolving evidence for inherited slots.
            val lineage = generateSequence(node) { it.parentNode }.toList().asReversed()
            val evidence = IdentityHashMap<XdHierarchyNode, IdentityHashMap<XdHierarchyNode.SimpleProperty, IndexingIntent>>()
            for (fact in indexingFacts) {
                val slot = fact.slot as? XdHierarchyNode.SimpleProperty
                require(fact.kind === DeclarationFactKind.INDEXING_INTENT && slot != null &&
                    lineage.any { it === fact.owner } && fact.owner.simpleProperties.values.any { it === slot }) {
                    "Unused declaration fact auto-indexing for ${fact.owner.entityType.javaClass.name}"
                }
                val properties = evidence.getOrPut(fact.owner) { IdentityHashMap() }
                require(properties.put(slot, fact.value) == null) {
                    "Duplicate declaration fact auto-indexing for ${fact.owner.entityType.javaClass.name}"
                }
            }
            lineage.flatMap { owner ->
                val properties = evidence[owner]
                owner.simpleProperties.values.map { propertyMetaData(it, properties?.get(it)) }
            }
        }
        scalarCounts?.filterValues { it == 1 }?.keys?.takeIf { it.isNotEmpty() }?.let {
            scalarDeclarations?.put(entityTypeName, it)
        }
        inheritedCandidates?.entries?.removeIf { aliasCounts?.get(it.key) != 1 }
        deepCandidates?.entries?.removeIf { deepCounts?.get(it.key) != 1 }
        if (!inheritedCandidates.isNullOrEmpty() || !deepCandidates.isNullOrEmpty()) {
            val candidates = if (deepCandidates.isNullOrEmpty()) inheritedCandidates.orEmpty()
                else inheritedCandidates.orEmpty() + deepCandidates
            inheritedNonUnique?.put(entityTypeName, candidates)
        }
        propertiesMetaData = simpleProperties

        requiredProperties = node.getAllProperties().filter {
            it.delegate.requirement == XdPropertyRequirement.REQUIRED
        }.map {
            it.dbPropertyName
        }.toSet()

        setRequiredIfProperties(node.getAllProperties().filter {
            getPropertyConstraints(it.delegate).any { it is RequireIfConstraint<*, *> }
        }.map {
            it.dbPropertyName
        }.toSet())

        val uniqueProperties = node.getAllProperties().filter {
            it.delegate.requirement == XdPropertyRequirement.UNIQUE
        }.map {
            IndexImpl().apply {
                ownerEntityType = entityTypeName
                fields = listOf(IndexFieldImpl().apply {
                    name = it.dbPropertyName
                    isProperty = true
                })
            }.also { index ->
                if (uniqueDelegates?.contains(it) == true) {
                    (deepCandidates?.get(it.dbPropertyName) ?: inheritedCandidates?.get(it.dbPropertyName))?.let { declaration ->
                        inheritedUniqueOrigins.put(index, declaration)
                    }
                }
            }
        }
        // Candidate leaves have one modeled parent and no local declaration of the key.
        var evidence = inheritedKey?.takeIf { (field) ->
            simpleProperties.singleOrNull { it.name == field } != null &&
                (node.parentNode == null || node.simpleProperties.values.none { it.dbPropertyName == field })
        }
        val compositeIndices = capturedIndexes?.asSequence()?.map(IndexDeclaration::toRuntimeIndex)
            ?: node.getCompositeIndices()
        // Check explicit declarations before equal requests can collapse together.
        val checkedIndices = if (evidence == null) compositeIndices else compositeIndices.onEach { index ->
            if (index.fields.isNotEmpty() && index.fields.all { it.isProperty && it.name == evidence?.key }) {
                evidence = null
            }
        }
        ownIndexes = (uniqueProperties + checkedIndices).toSet()
        evidence?.let { declarations?.put(entityTypeName, it) }
    })

}

internal class ResolvedInheritedScalarIndex(
    val owner: XdHierarchyNode,
    val key: String,
    val slot: XdHierarchyNode.SimpleProperty,
    val declaration: InheritedScalarDeclaration
)

internal class InheritedScalarIndexFacts(val requester: XdHierarchyNode, pins: List<ResolvedInheritedScalarIndex>) {
    val pins: List<ResolvedInheritedScalarIndex> = java.util.List.copyOf(pins)
}

/** Assembly-local evidence. Negative lookups are memoized as well as hits. */
internal class InheritedScalarBindings(
    private val modeled: Map<String, XdHierarchyNode>,
    private val work: Work? = null
) {
    internal class Work {
        var modeledVisits = 0
        var reflectedMembers = 0
        var coldReferences = 0
        var enclosingClassResolutions = 0
        var getterSearches = 0
    }

    private data class ReferenceKey(val owner: KClass<*>, val name: String, val signature: String)
    private data class ReflectedReference(val receiver: Class<*>?, val getter: Method?)
    private data class DeclaredProperty(val node: XdHierarchyNode, val property: XdHierarchyNode.SimpleProperty)

    private val references = HashMap<ReferenceKey, ReflectedReference>()
    private val otherReferences = IdentityHashMap<KProperty1<*, *>, ReflectedReference>()
    private val properties = HashMap<Pair<XdHierarchyNode, String>, DeclaredProperty?>()
    private val localAliases = HashMap<XdHierarchyNode, Map<String, Int>>()
    private val aliasCounts = HashMap<Pair<XdHierarchyNode, String>, Int>()
    private val getters = IdentityHashMap<KProperty1<*, *>, Method?>()
    private val localMethods = HashMap<Class<*>, Map<String, List<Method>>>()
    private val effectiveGetters = HashMap<Pair<Class<*>, Method>, Method?>()
    private val enclosingClasses = HashMap<XdHierarchyNode, Class<*>>()

    private fun enclosingClass(node: XdHierarchyNode): Class<*> = enclosingClasses.getOrPut(node) {
        work?.let { it.enclosingClassResolutions++ }
        node.entityType.enclosingEntityClass
    }

    private fun getter(property: KProperty1<*, *>) = getters.memo(property) { property.javaGetter }

    private fun reflect(reference: KProperty1<*, *>): ReflectedReference {
        work?.let { it.coldReferences++ }
        return ReflectedReference(
            (reference.parameters.singleOrNull()?.type?.classifier as? KClass<*>)?.java,
            getter(reference)
        )
    }

    private fun reference(reference: KProperty1<*, *>): ReflectedReference {
        val callable = reference as? CallableReference
        val owner = callable?.owner as? KClass<*>
        return if (owner != null && callable.boundReceiver === CallableReference.NO_RECEIVER) {
            // The generated reference owner distinguishes receiver forms of the same getter.
            references.getOrPut(ReferenceKey(owner, callable.name, callable.signature)) { reflect(reference) }
        } else otherReferences.getOrPut(reference) { reflect(reference) }
    }

    private fun property(node: XdHierarchyNode, name: String): DeclaredProperty? =
        properties.memo(node to name) {
            work?.let { it.modeledVisits++ }
            node.simpleProperties[name]?.let { DeclaredProperty(node, it) }
                ?: node.parentNode?.let { property(it, name) }
        }

    private fun aliasCount(node: XdHierarchyNode, field: String): Int =
        aliasCounts.getOrPut(node to field) {
            work?.let { it.modeledVisits++ }
            val local = localAliases.getOrPut(node) { node.simpleProperties.values.groupingBy { it.dbPropertyName }.eachCount() }
            (local[field] ?: 0) + (node.parentNode?.let { aliasCount(it, field) } ?: 0)
        }

    private fun effectiveGetter(receiver: Class<*>, getter: Method): Method? =
        effectiveGetters.memo(receiver to getter) {
            if (receiver == getter.declaringClass) getter
            else {
                val methods = localMethods.getOrPut(receiver) {
                    val declared = receiver.declaredMethods
                    work?.let { it.reflectedMembers += declared.size }
                    declared.filter {
                        it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && !Modifier.isPrivate(it.modifiers)
                    }.groupBy { it.name }
                }
                work?.let { it.getterSearches++ }
                // A covariant override also has a bridge with the ancestor's return type.
                methods[getter.name]?.firstOrNull { getter.returnType.isAssignableFrom(it.returnType) }
                    ?: receiver.superclass?.let { effectiveGetter(it, getter) }
            }
        }

    fun declaringAncestor(
        node: XdHierarchyNode, parent: XdHierarchyNode, source: XdHierarchyNode.SimpleProperty
    ): XdHierarchyNode? {
        val origin = property(node, source.property.name) ?: return null
        return origin.node.takeIf { it !== node && it !== parent && origin.property === source &&
            modeled[it.entityType.entityType] === it && usesDeclaringGetter(node, it, source.property)
        }
    }

    fun usesDeclaringGetter(node: XdHierarchyNode, owner: XdHierarchyNode, property: KProperty1<*, *>): Boolean {
        val getter = getter(property) ?: return false
        return getter.declaringClass == enclosingClass(owner) && !Modifier.isPrivate(getter.modifiers) &&
            !Modifier.isStatic(getter.modifiers) && effectiveGetter(enclosingClass(node), getter) == getter
    }

    fun resolve(node: XdHierarchyNode, references: List<KProperty1<*, *>>): List<InheritedScalarDeclaration> =
        resolvePins(node, references).map { it.declaration }

    /** Resolves evaluated references while the registered hierarchy is stable. */
    fun resolveIndexFacts(node: XdHierarchyNode, references: List<KProperty1<*, *>>): InheritedScalarIndexFacts =
        InheritedScalarIndexFacts(node, resolvePins(node, references))

    private fun resolvePins(
        node: XdHierarchyNode, references: List<KProperty1<*, *>>
    ): List<ResolvedInheritedScalarIndex> {
        if (references.isEmpty()) return emptyList()
        val entityClass = enclosingClass(node)
        return references.map { reference ->
            fun invalid(): Nothing = throw IllegalArgumentException(
                "Cannot declare non-unique index on ${node.entityType.entityType}::${reference.name}: expected an unambiguous inherited scalar"
            )
            val (receiver, referenceGetter) = reference(reference)
            val key = reference.name
            val declaration = property(node, key) ?: invalid()
            val owner = declaration.node.entityType
            val property = declaration.property
            val getter = getter(property.property) ?: invalid()
            val field = property.dbPropertyName
            val scalar = property.property.returnType.javaType as? Class<*> ?: invalid()
            if (receiver == null || !receiver.isAssignableFrom(entityClass) ||
                declaration.node === node || modeled[owner.entityType] !== declaration.node ||
                getter.declaringClass != enclosingClass(declaration.node) || Modifier.isPrivate(getter.modifiers) ||
                Modifier.isStatic(getter.modifiers) || referenceGetter != getter ||
                effectiveGetter(entityClass, getter) != getter || aliasCount(node, field) != 1 ||
                field == LOCAL_ENTITY_ID_PROPERTY_NAME || property.delegate.propertyType != PropertyType.PRIMITIVE
            ) invalid()
            ResolvedInheritedScalarIndex(declaration.node, key, property,
                InheritedScalarDeclaration(field, owner.entityType, scalar.simpleName))
        }.distinctBy { it.declaration }
    }

    private inline fun <K, V : Any> MutableMap<K, V?>.memo(key: K, compute: () -> V?): V? {
        if (!containsKey(key)) put(key, compute())
        return get(key)
    }
}

private fun XdHierarchyNode.getCompositeIndices(): Sequence<IndexImpl> {
    val type = entityType as? XdNaturalEntityType<*> ?: return emptySequence()
    return sequenceOf(true to type.compositeIndices, false to type.nonUniqueCompositeIndices)
        .flatMap { (unique, indexes) -> indexes.asSequence().map { index ->
            // Preserve the legacy scalar-only path. Link-bearing declarations require exact members.
            val legacy = if (unique) index.map { reference ->
                requireNotNull(resolveMetaProperty(reference)) {
                    "Cannot build composite index by property ${type.entityType}::${reference.name}"
                }
            } else emptyList()
            val members = if (unique && legacy.none { it is XdHierarchyNode.LinkProperty }) legacy
                else exactCompositeMembers(index, unique)
            val fields = members.map { IndexFieldDeclaration(it.dbPropertyName, it is XdHierarchyNode.SimpleProperty) }
            validateLinkComposite(type.entityType, fields, unique)
            IndexDeclaration(type.entityType, fields, unique).toRuntimeIndex()
        } }
}

/** Resolve references without invoking entity getters or interpreting a bare name as an origin. */
internal fun XdHierarchyNode.exactCompositeMembers(
    references: List<KProperty1<*, *>>, unique: Boolean,
    installedExtensions: Set<XdHierarchyNode.MetaProperty> = emptySet(),
): List<XdHierarchyNode.MetaProperty> {
    val source: Class<*> = entityType.enclosingEntityClass
    val members = references.map { reference ->
        val extensionGetter = if (installedExtensions.isNotEmpty() && reference is CallableReference) {
            reference.javaGetter?.takeIf { Modifier.isStatic(it.modifiers) }
        } else null
        val getter = extensionGetter ?: memberGetter(reference, source)
        val key = reference.name
        val host = requireNotNull(generateSequence(this) { it.parentNode }
            .firstOrNull { key in it.simpleProperties || key in it.linkProperties }) {
            "No registered composite index member ${source.name}::$key"
        }
        val scalar = host.simpleProperties[key]
        val link = host.linkProperties[key]
        require(scalar == null || link == null) { "Ambiguous composite index member ${source.name}::$key" }
        val member = checkNotNull(scalar ?: link)
        if (extensionGetter != null) {
            require(member in installedExtensions && member.property.javaGetter == getter &&
                getter.parameterTypes.singleOrNull()?.isAssignableFrom(source) == true) {
                "Composite index member is not the installed plugin declaration: $getter on ${source.name}"
            }
            return@map member
        }
        require(host.hasRegisteredPropertyOrigin(key, member) && member.property.javaGetter == getter &&
            getter.declaringClass === host.entityType.enclosingEntityClass
        ) { "Composite index member is not the effective registered declaration: $getter on ${source.name}" }
        for (cls in generateSequence(source) { it.superclass }.takeWhile { it !== getter.declaringClass }) {
            require(!Modifier.isPrivate(getter.modifiers) && cls.declaredMethods.none {
                it.name == getter.name && it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) &&
                    !Modifier.isPrivate(it.modifiers) && getter.returnType.isAssignableFrom(it.returnType)
            }) { "Composite index member is shadowed on ${source.name}: $getter" }
        }
        member
    }
    if (members.none { it is XdHierarchyNode.LinkProperty }) {
        require(unique) { "Non-unique composite index on ${source.name} must contain a relationship" }
    }
    return members
}

internal fun validateLinkComposite(owner: String, fields: List<IndexFieldDeclaration>, unique: Boolean) {
    val linked = fields.any { !it.isProperty }
    require(unique || linked) { "Non-unique composite index on $owner must contain a relationship" }
    require(!linked || fields.mapTo(hashSetOf()) { it.databaseName.lowercase() }.size == fields.size) {
        "Conflicting stored fields in composite index on $owner"
    }
}

fun XdHierarchyNode.getAllProperties(): Sequence<XdHierarchyNode.SimpleProperty> {
    return (parentNode?.getAllProperties() ?: emptySequence()) + simpleProperties.values
}

fun XdHierarchyNode.getAllLinks(): Sequence<XdHierarchyNode.LinkProperty> {
    return (parentNode?.getAllLinks() ?: emptySequence()) + linkProperties.values
}

private fun ModelMetaDataImpl.addLinkMetaData(
    hierarchy: Map<String, XdHierarchyNode>,
    entityTypeName: String,
    sourceEnd: XdHierarchyNode.LinkProperty,
    sourceNode: XdHierarchyNode
) {
    val oppositeEntityType = sourceEnd.delegate.oppositeEntityType

    when (sourceEnd.delegate.endType) {
        AssociationEndType.DirectedAssociationEnd -> {
            addLink(
                sourceEntityName = entityTypeName,
                targetEntityName = oppositeEntityType.entityType,
                type = AssociationType.Directed,

                sourceName = sourceEnd.dbPropertyName,
                sourceCardinality = sourceEnd.delegate.cardinality,
                sourceCascadeDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CASCADE,
                sourceClearOnDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CLEAR,
                sourceTargetCascadeDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CASCADE,
                sourceTargetClearOnDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CLEAR,

                targetName = null,
                targetCardinality = null,
                targetCascadeDelete = false,
                targetClearOnDelete = false,
                targetTargetCascadeDelete = false,
                targetTargetClearOnDelete = false
            )
        }

        AssociationEndType.UndirectedAssociationEnd -> {
            val targetEnd = getTargetEnd(hierarchy, sourceEnd.delegate)
            val targetEntityType = oppositeEntityType.entityType
            val sourceEntityType = sourceNode.entityType
            if (targetEnd != null && (entityTypeName < targetEntityType ||
                        (entityTypeName == targetEntityType && sourceEnd.dbPropertyName <= targetEnd.dbPropertyName) ||
                        (oppositeEntityType !is XdNaturalEntityType && sourceEntityType is XdNaturalEntityType))
            ) {
                addLink(
                    sourceEntityName = entityTypeName,
                    targetEntityName = oppositeEntityType.entityType,
                    type = AssociationType.Undirected,

                    sourceName = sourceEnd.dbPropertyName,
                    sourceCardinality = sourceEnd.delegate.cardinality,
                    sourceCascadeDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CASCADE,
                    sourceClearOnDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CLEAR,
                    sourceTargetCascadeDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CASCADE,
                    sourceTargetClearOnDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CLEAR,

                    targetName = targetEnd.dbPropertyName,
                    targetCardinality = targetEnd.delegate.cardinality,
                    targetCascadeDelete = targetEnd.delegate.onDelete == OnDeletePolicy.CASCADE,
                    targetClearOnDelete = targetEnd.delegate.onDelete == OnDeletePolicy.CLEAR,
                    targetTargetCascadeDelete = targetEnd.delegate.onTargetDelete == OnDeletePolicy.CASCADE,
                    targetTargetClearOnDelete = targetEnd.delegate.onTargetDelete == OnDeletePolicy.CLEAR
                )
            }
        }

        AssociationEndType.ParentEnd -> {
            val targetEnd = getTargetEnd(hierarchy, sourceEnd.delegate)
            if (targetEnd != null) {
                addLink(
                    sourceEntityName = entityTypeName,
                    targetEntityName = oppositeEntityType.entityType,
                    type = AssociationType.Aggregation,

                    sourceName = sourceEnd.dbPropertyName,
                    sourceCardinality = sourceEnd.delegate.cardinality,
                    sourceCascadeDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CASCADE,
                    sourceClearOnDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CLEAR,
                    sourceTargetCascadeDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CASCADE,
                    sourceTargetClearOnDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CLEAR,

                    targetName = targetEnd.dbPropertyName,
                    targetCardinality = targetEnd.delegate.cardinality,
                    targetCascadeDelete = targetEnd.delegate.onDelete == OnDeletePolicy.CASCADE,
                    targetClearOnDelete = targetEnd.delegate.onDelete == OnDeletePolicy.CLEAR,
                    targetTargetCascadeDelete = targetEnd.delegate.onTargetDelete == OnDeletePolicy.CASCADE,
                    targetTargetClearOnDelete = targetEnd.delegate.onTargetDelete == OnDeletePolicy.CLEAR
                )
            }

        }

        AssociationEndType.ChildEnd -> { // only add when natural child has a legacy parent
            val targetEnd = getTargetEnd(hierarchy, sourceEnd.delegate)
            if (targetEnd != null && sourceNode.entityType is XdNaturalEntityType) {
                val oppositeType = hierarchy[oppositeEntityType.entityType]?.entityType
                if (oppositeType != null && oppositeType !is XdNaturalEntityType) {
                    addLink(
                        sourceEntityName = oppositeEntityType.entityType,
                        targetEntityName = entityTypeName,
                        type = AssociationType.Aggregation,


                        sourceName = targetEnd.dbPropertyName,
                        sourceCardinality = targetEnd.delegate.cardinality,
                        sourceCascadeDelete = targetEnd.delegate.onDelete == OnDeletePolicy.CASCADE,
                        sourceClearOnDelete = targetEnd.delegate.onDelete == OnDeletePolicy.CLEAR,
                        sourceTargetCascadeDelete = targetEnd.delegate.onTargetDelete == OnDeletePolicy.CASCADE,
                        sourceTargetClearOnDelete = targetEnd.delegate.onTargetDelete == OnDeletePolicy.CLEAR,

                        targetName = sourceEnd.dbPropertyName,
                        targetCardinality = sourceEnd.delegate.cardinality,
                        targetCascadeDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CASCADE,
                        targetClearOnDelete = sourceEnd.delegate.onDelete == OnDeletePolicy.CLEAR,
                        targetTargetCascadeDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CASCADE,
                        targetTargetClearOnDelete = sourceEnd.delegate.onTargetDelete == OnDeletePolicy.CLEAR
                    )
                }
            }
        }
    }
}

fun getPropertyConstraints(property: XdConstrainedProperty<*, *>) =
    ((property as? XdWrappedProperty<*, *, *>)?.wrapped ?: property).constraints

fun ModelMetaDataImpl.addLink(
    sourceEntityName: String, targetEntityName: String, type: AssociationType,

    sourceName: String, sourceCardinality: AssociationEndCardinality,
    sourceCascadeDelete: Boolean, sourceClearOnDelete: Boolean,
    sourceTargetCascadeDelete: Boolean, sourceTargetClearOnDelete: Boolean,

    targetName: String?, targetCardinality: AssociationEndCardinality?,
    targetCascadeDelete: Boolean, targetClearOnDelete: Boolean,
    targetTargetCascadeDelete: Boolean, targetTargetClearOnDelete: Boolean
): AssociationMetaData =
    addAssociation(
        sourceEntityName, targetEntityName, type,

        sourceName, sourceCardinality,
        sourceCascadeDelete, sourceClearOnDelete,
        sourceTargetCascadeDelete, sourceTargetClearOnDelete,

        targetName, targetCardinality,
        targetCascadeDelete, targetClearOnDelete,
        targetTargetCascadeDelete, targetTargetClearOnDelete
    )

private fun getTargetEnd(
    hierarchy: Map<String, XdHierarchyNode>,
    sourceProperty: XdLink<*, *>
): XdHierarchyNode.LinkProperty? {
    return sourceProperty.registeredOpposite(hierarchy)
}
