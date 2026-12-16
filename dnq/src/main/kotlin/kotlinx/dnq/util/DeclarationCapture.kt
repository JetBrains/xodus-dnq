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

import com.jetbrains.teamsys.dnq.database.PropertyConstraint
import jetbrains.exodus.entitystore.constraints.inRange
import jetbrains.exodus.entitystore.constraints.length
import jetbrains.exodus.query.metadata.ConstraintDeclaration
import jetbrains.exodus.query.metadata.ConstraintImplementation
import jetbrains.exodus.query.metadata.ConstraintKind
import jetbrains.exodus.query.metadata.CustomTypeDeclaration
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.DeclarationRequirement
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.ExtensionDeclaration
import jetbrains.exodus.query.metadata.IdentityDeclaration
import jetbrains.exodus.query.metadata.IndexDeclaration
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.IndexingIntent
import jetbrains.exodus.query.metadata.ModelDeclarations
import jetbrains.exodus.query.metadata.PropertyType
import jetbrains.exodus.query.metadata.RegistrationCategory
import jetbrains.exodus.query.metadata.ScalarDeclaration
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.XdEntityType
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdModelPlugin
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.link.*
import kotlinx.dnq.simple.RequireIfConstraint
import kotlinx.dnq.simple.XdConstrainedProperty
import kotlinx.dnq.simple.XdNullableProperty
import kotlinx.dnq.simple.XdProperty
import kotlinx.dnq.simple.XdPropertyRequirement
import kotlinx.dnq.simple.XdWrappedProperty
import kotlinx.dnq.simple.custom.type.XdCustomTypeProperty
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.Arrays
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.reflect.KProperty1
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaType

internal class MissingDeclarationFact(declaration: String, label: String) :
    IllegalArgumentException("Missing declaration fact $label for $declaration") {
    constructor(declaration: String, fact: DeclarationFactKind<*>) : this(declaration, fact.label)
}

internal class DeclarationFactKind<T : Any> private constructor(val label: String) {
    /**
     * Pairs an already evaluated plain value with the exact registered owner node.
     * For a property fact, use the node whose registered property map holds the resolved slot,
     * even if that node's class does not declare the Kotlin property. Pass the exact current slot
     * object from that map. An equal copy does not match.
     * Leave the slot unset for type and index facts.
     */
    fun at(owner: XdHierarchyNode, value: T, slot: XdHierarchyNode.MetaProperty? = null) =
        DeclarationFact(this, owner, slot, value)

    companion object {
        val TYPE_NAME = DeclarationFactKind<String>("type name")
        val INDEXES = DeclarationFactKind<ExplicitIndexFacts>("explicit indexes")
        val KOTLIN_NAME = DeclarationFactKind<String>("Kotlin name")
        val LOGICAL_TYPE = DeclarationFactKind<LogicalScalarType>("logical scalar type")
        val DATABASE_NAME = DeclarationFactKind<String>("database name")
        val KIND = DeclarationFactKind<PropertyType>("scalar kind")
        val INDEXING_INTENT = DeclarationFactKind<IndexingIntent>("auto-indexing")
        val REQUIREMENT = DeclarationFactKind<DeclarationRequirement>("requiredness")
        val CONSTRAINTS = DeclarationFactKind<ConstraintDescriptors>("constraints")
        val CONDITIONAL_REQUIRED = DeclarationFactKind<Boolean>("conditional requiredness")
        val BINDING = DeclarationFactKind<DirectBindingFact>("direct binding")
        val LINK_OWNER = DeclarationFactKind<String>("link declaration owner")
        // Optional proof of the registered extension receiver, attached to the exact current slot.
        // Kotlin file ownership, installer ordinals and placement alone are not this proof.
        val LINK_DECLARING_RECEIVER = DeclarationFactKind<String>("registered link declaration receiver")
        val LINK_TARGET = DeclarationFactKind<String>("link target type name")
        val OPPOSITE_PROPERTY = DeclarationFactKind<OppositePropertyFact>("opposite property identity")
        val LINK_INSTALL_ORIGINS = DeclarationFactKind<InstalledLinkOrigins>("link installation origins")
        val SCALAR_OWNER = DeclarationFactKind<String>("scalar declaration owner")
        val SCALAR_INSTALLER = DeclarationFactKind<ScalarInstallerFact>("scalar installer occurrence")
    }
}

internal class DeclarationFact<T : Any>(
    val kind: DeclarationFactKind<T>,
    val owner: XdHierarchyNode,
    val slot: XdHierarchyNode.MetaProperty?,
    val value: T
)

// Arrays are traversed directly. No model-supplied collection or iterator enters the plain-data seam.
internal class ExplicitIndexFacts(vararg fields: Array<out String>) {
    val indexes: List<List<String>> = Collections.unmodifiableList(fields.map {
        Collections.unmodifiableList(it.toList())
    })
}

internal class LogicalScalarType(val name: String, parameters: Array<out String>? = null) {
    val parameters: List<String>? = parameters?.let { Collections.unmodifiableList(it.toList()) }
}

internal class ConstraintDescriptors(vararg descriptors: ConstraintDeclaration) {
    val values: List<ConstraintDeclaration> = Collections.unmodifiableList(descriptors.toList())
}

internal class DirectBindingFact(val descriptor: CustomTypeDeclaration?) {
    init {
        require(descriptor == null || descriptor.bindingImplementationId != null) {
            "A direct binding needs a binding implementation identity"
        }
    }
}

private class FactAddress(
    val kind: DeclarationFactKind<*>,
    val owner: XdHierarchyNode,
    val slot: XdHierarchyNode.MetaProperty?
) {
    override fun equals(other: Any?) =
        other is FactAddress && kind === other.kind && owner === other.owner && slot === other.slot

    override fun hashCode() =
        31 * (31 * System.identityHashCode(kind) + System.identityHashCode(owner)) + System.identityHashCode(slot)
}

/**
 * Captures a detached snapshot of this node's type and its local scalar and index declarations.
 * Call after registration is complete and keep the hierarchy stable throughout capture.
 *
 * On each call, supply an already evaluated plain value from trusted input for every gap that
 * capture cannot read safely. Each value must describe the current registered model. Do not call
 * unsafe model getters to obtain these values. Use [DeclarationFactKind.at] to attach each value
 * to its owner. Address matching checks identity, not whether the value is still current.
 *
 * Capture fails on missing, duplicate or unused facts and on attempts to override known facts,
 * even with an equal value. Capture does not retain facts between calls. On retry, supply the
 * full set of facts needed to fill the gaps again. Reuse a value only if it is still current,
 * and bind it to the correct current address.
 */
internal fun XdHierarchyNode.captureTypeDeclaration(vararg facts: DeclarationFact<*>): TypeDeclaration =
    TypeCapture(facts).run { capture(this@captureTypeDeclaration).also { checkUnused() } }

internal data class OppositePropertyFact(val property: DeclarationPropertyId?)

/** The surviving slot has zero or one installer ordinal, independent of current traversal. */
internal class InstalledLinkOrigins(vararg pluginOrdinals: Int) {
    val pluginOrdinals: List<Int> = Collections.unmodifiableList(pluginOrdinals.toList())
}

internal sealed interface ScalarInstallerFact {
    data object NoPlugin : ScalarInstallerFact

    /** A missing ordinal does not identify an installing occurrence. */
    class Occurrence(val plugin: XdModelPlugin, val ordinal: Int?) : ScalarInstallerFact
}

internal class PluginLinkCandidate(
    val host: XdHierarchyNode, val key: String, val slot: XdHierarchyNode.LinkProperty
)

/** Candidate positions are the matches in legacy traversal order, with no duplicate position. */
internal class ExtensionVisitFact(val property: DeclarationPropertyId, vararg matches: Int) {
    val matches: List<Int> = Collections.unmodifiableList(matches.toList())
}

internal class PluginOccurrenceFact(
    val ordinal: Int, val plugin: XdModelPlugin, vararg extensions: ExtensionVisitFact
) {
    val extensions: List<ExtensionVisitFact> = Collections.unmodifiableList(extensions.toList())
}

/** Exhaustively addresses current non-natural slots, including those that no occurrence matches. */
internal class PluginTraversalFacts(candidates: Array<out PluginLinkCandidate>, vararg plugins: PluginOccurrenceFact) {
    val candidates: List<PluginLinkCandidate> = Collections.unmodifiableList(candidates.toList())
    val plugins: List<PluginOccurrenceFact> = Collections.unmodifiableList(plugins.toList())
}

internal data class ScalarSlotId(val host: String, val key: String)
internal data class LinkSlotId(val host: String, val key: String)
internal data class IndexFieldAddress(val owner: String, val indexPosition: Int, val fieldPosition: Int)
internal data class LinkProvenance(
    val delegateTargetCategory: RegistrationCategory, val installedPluginOrdinals: List<Int>,
    val declaringType: String? = null
)
internal data class ExtensionVisit(
    val pluginOrdinal: Int, val extension: ExtensionDeclaration, val matches: List<LinkSlotId>
)

/**
 * [pluginClasses] lists every registered occurrence in registry order, even without visits.
 * [scalarInstallers] has an entry for every surviving scalar slot. Null means no plugin installed it.
 * [links] also carries installation provenance. [extensionVisits] records current selection.
 * A plugin can select a slot in the current traversal without having installed it.
 */
internal data class CompleteDeclarationCapture(
    val declarations: ModelDeclarations,
    val links: Map<LinkSlotId, LinkProvenance>,
    val extensionVisits: List<ExtensionVisit>,
    val pluginClasses: List<String>,
    val scalarInstallers: Map<ScalarSlotId, Int?>,
    val indexLinkSlots: Map<IndexFieldAddress, LinkSlotId> = emptyMap()
)

/**
 * Captures the whole model after registration has completed. Keep registration stable during the call.
 * Supply current evaluated facts under the same rules as [captureTypeDeclaration]. Plugin evidence describes
 * the current extension traversal and exact candidate slots, not values cached from installation.
 */
internal fun XdModel.captureModelDeclarations(
    traversal: PluginTraversalFacts? = null, vararg facts: DeclarationFact<*>
): CompleteDeclarationCapture = TypeCapture(facts).captureModel(this, traversal)

private class ModelIdentityChecks {
    val trustedLinks = IdentityHashMap<KProperty1<*, *>, DeclarationPropertyId>()
    val ordinaryMembers: MutableSet<KProperty1<*, *>> = Collections.newSetFromMap(IdentityHashMap())

    // Observed values can detect conflicts but cannot supply facts at another address.
    private val properties = IdentityHashMap<KProperty1<*, *>, DeclarationPropertyId>()
    private val linkReceivers = IdentityHashMap<KProperty1<*, *>, String>()
    private val targets = IdentityHashMap<XdEntityType<*>, String>()
    private val scalarTypes = IdentityHashMap<KProperty1<*, *>, Pair<String?, List<String>?>>()
    private val opaqueOpposites = IdentityHashMap<XdLink<*, *>, OppositePropertyFact>()

    fun opaqueOpposite(delegate: XdLink<*, *>, fact: OppositePropertyFact, address: String) {
        // The wrapper distinguishes an observed absence from a delegate not yet seen.
        val previous = opaqueOpposites.put(delegate, fact)
        require(previous == null || previous == fact) { "Conflicting raw opposite property identity for $address" }
    }

    fun property(reference: KProperty1<*, *>, id: DeclarationPropertyId, address: String) {
        val previous = properties.put(reference, id)
        require(previous == null || previous == id) { "Conflicting property origin for $address" }
    }

    fun linkReceiver(reference: KProperty1<*, *>, receiver: String, address: String) {
        val previous = linkReceivers.put(reference, receiver)
        require(previous == null || previous == receiver) { "Conflicting link declaration receiver for $address" }
    }

    fun scalarType(reference: KProperty1<*, *>, scalar: ScalarDeclaration, address: String) {
        val observed = scalar.primitiveTypeName to scalar.parameters
        val previous = scalarTypes.put(reference, observed)
        // Link-side member proof can validate a type but cannot fill a scalar fact address.
        val expected = previous ?: if (trustedLinks.containsKey(reference)) {
            reflectedLogicalType(reference)?.let { it.name to it.parameters }
        } else null
        require(expected == null || expected == observed) { "Conflicting logical scalar type for $address" }
    }

    fun target(reference: XdEntityType<*>, name: String, address: String) {
        val previous = targets.put(reference, name)
        require(previous == null || previous == name) { "Conflicting link target type name for $address" }
    }
}

private class TypeCapture(evidence: Array<out DeclarationFact<*>>) {
    private val supplied = LinkedHashMap<FactAddress, DeclarationFact<*>>()
    private val used = HashSet<FactAddress>()
    private val reflected = IdentityHashMap<XdHierarchyNode, Map<String, KProperty1<*, *>>>()

    init {
        for (entry in evidence) {
            val address = FactAddress(entry.kind, entry.owner, entry.slot)
            require(supplied.put(address, entry) == null) {
                "Duplicate declaration fact ${entry.kind.label} for ${entry.owner.entityType.javaClass.name}"
            }
        }
    }

    private fun <T : Any> fact(
        kind: DeclarationFactKind<T>,
        owner: XdHierarchyNode,
        slot: XdHierarchyNode.MetaProperty? = null,
        key: String? = null,
        known: T?
    ): T {
        val id = owner.entityType.javaClass.name + (key?.let { "::$it" } ?: "")
        val address = FactAddress(kind, owner, slot)
        val entry = supplied[address] ?: return known ?: throw MissingDeclarationFact(id, kind)
        require(known == null) { "Cannot override declaration fact ${kind.label} for $id" }
        used.add(address)
        // A kind is the typed key used to construct the matching entry.
        @Suppress("UNCHECKED_CAST")
        return entry.value as T
    }

    fun checkUnused() {
        for ((address, entry) in supplied) {
            require(address in used) {
                "Unused declaration fact ${entry.kind.label} for ${entry.owner.entityType.javaClass.name}"
            }
        }
    }

    fun captureModel(model: XdModel, traversal: PluginTraversalFacts?): CompleteDeclarationCapture {
        val names = IdentityHashMap<XdEntityType<*>, String>()
        val nodes = model.hierarchy.values.toSet()
        for ((name, node) in model.hierarchy) {
            require(name == typeName(node) && names.put(node.entityType, name) == null) {
                "Inconsistent registered type $name"
            }
            val visited = HashSet<XdHierarchyNode>()
            for (ancestor in generateSequence(node) { it.parentNode }) {
                require(ancestor in nodes && visited.add(ancestor)) { "Invalid registered ancestry for $name" }
            }
        }
        val identities = ModelIdentityChecks()
        // Exact local proof establishes non-extension status before any host resolves installers.
        for ((name, node) in model.hierarchy) {
            for ((key, slot) in node.simpleProperties) {
                trustedProperty(node, key, slot)?.let { identities.ordinaryMembers.add(it) }
            }
            for ((key, slot) in node.linkProperties) {
                trustedProperty(node, key, slot)?.let {
                    identities.ordinaryMembers.add(it)
                    val id = DeclarationPropertyId(name, it.name)
                    identities.property(it, id, "$name::$key")
                    identities.trustedLinks[it] = id
                }
            }
        }
        val links = LinkedHashMap<LinkSlotId, LinkProvenance>()
        val scalarInstallers = LinkedHashMap<ScalarSlotId, Int?>()
        val indexLinkSlots = LinkedHashMap<IndexFieldAddress, LinkSlotId>()
        val candidates = ArrayList<PluginLinkCandidate>()
        val types = model.hierarchy.mapValues { (name, node) ->
            val endpoints = node.linkProperties.map { (key, slot) ->
                if (node.entityType !is XdNaturalEntityType<*>) candidates.add(PluginLinkCandidate(node, key, slot))
                val target = slot.delegate.oppositeEntityType
                val member = trustedProperty(node, key, slot)
                val knownOrigins = if (model.plugins.isEmpty() || slot.property in identities.ordinaryMembers) {
                    InstalledLinkOrigins()
                } else null
                val origins = fact(DeclarationFactKind.LINK_INSTALL_ORIGINS, node, slot, key, knownOrigins)
                require(origins.pluginOrdinals.size <= 1 && origins.pluginOrdinals.all { it in model.plugins.indices }) {
                    "Invalid link installation origin for $name::$key"
                }
                val receiver = DeclarationFactKind.LINK_DECLARING_RECEIVER
                val declaringType = identities.trustedLinks[slot.property]?.owner ?: if (
                    FactAddress(receiver, node, slot) in supplied
                ) fact(receiver, node, slot, key, known = null).also {
                    require(it in model.hierarchy) { "Unregistered link declaration receiver [$it] for $name::$key" }
                    identities.linkReceiver(slot.property, it, "$name::$key")
                } else null
                links[LinkSlotId(name, key)] = LinkProvenance(target.category(), origins.pluginOrdinals, declaringType)
                captureEndpoint(node, name, key, slot, member, names[target], identities)
            }
            val declaration = capture(node, indexLink = { index, position, host, key ->
                indexLinkSlots[IndexFieldAddress(name, index, position)] = LinkSlotId(names.getValue(host.entityType), key)
            }) { key, slot, member ->
                val owner = fact(DeclarationFactKind.SCALAR_OWNER, node, slot, key, if (member) name else null)
                identities.property(slot.property, DeclarationPropertyId(owner, key), "$name::$key")
                scalarInstallers[ScalarSlotId(name, key)] =
                    scalarInstaller(node, key, slot, slot.property in identities.ordinaryMembers, model.plugins)
                owner
            }
            for (scalar in declaration.scalars) {
                val key = scalar.property.kotlinName
                identities.scalarType(node.simpleProperties.getValue(key).property, scalar, "$name::$key")
            }
            declaration.copy(endpoints = endpoints)
        }
        val visits = captureVisits(model.plugins, traversal, candidates, names)
        checkUnused()
        return CompleteDeclarationCapture(
            ModelDeclarations(types), Collections.unmodifiableMap(links), visits,
            Collections.unmodifiableList(model.plugins.map { it.javaClass.name }),
            Collections.unmodifiableMap(scalarInstallers), Collections.unmodifiableMap(indexLinkSlots)
        )
    }

    private fun scalarInstaller(
        node: XdHierarchyNode, key: String, slot: XdHierarchyNode.SimpleProperty,
        nonExtension: Boolean, plugins: ArrayList<XdModelPlugin>
    ): Int? {
        val known = if (plugins.isEmpty() || nonExtension) ScalarInstallerFact.NoPlugin else null
        val kind = DeclarationFactKind.SCALAR_INSTALLER
        return when (val installer = fact(kind, node, slot, key, known)) {
            ScalarInstallerFact.NoPlugin -> null
            is ScalarInstallerFact.Occurrence -> {
                val id = "${node.entityType.javaClass.name}::$key"
                val ordinal = installer.ordinal ?: throw MissingDeclarationFact(id, kind)
                require(ordinal in plugins.indices && plugins[ordinal] === installer.plugin) {
                    "Invalid scalar installer occurrence #$ordinal for $id"
                }
                ordinal
            }
        }
    }

    private fun captureVisits(
        plugins: ArrayList<XdModelPlugin>, traversal: PluginTraversalFacts?, candidates: List<PluginLinkCandidate>,
        names: IdentityHashMap<XdEntityType<*>, String>
    ): List<ExtensionVisit> {
        if (plugins.isEmpty()) {
            require(traversal == null) { "Cannot override known empty plugin traversal" }
            return emptyList()
        }
        val byOrdinal = HashMap<Int, PluginOccurrenceFact>()
        traversal?.let {
            for (entry in it.plugins) {
                require(entry.ordinal in plugins.indices && plugins[entry.ordinal] === entry.plugin &&
                    byOrdinal.put(entry.ordinal, entry) == null) { "Invalid plugin occurrence #${entry.ordinal}" }
            }
            require(it.candidates.size == candidates.size && candidates.indices.all { index ->
                val expected = candidates[index]
                val supplied = it.candidates[index]
                supplied.host === expected.host && supplied.key == expected.key && supplied.slot === expected.slot
            }) { "Plugin traversal does not address current candidate slots in order" }
        }
        val visits = ArrayList<ExtensionVisit>()
        for ((ordinal, plugin) in plugins.withIndex()) {
            val id = plugin.javaClass.name
            val entry = byOrdinal[ordinal] ?: throw MissingDeclarationFact("plugin #$ordinal ($id)", "extension traversal")
            for ((index, extension) in entry.extensions.withIndex()) {
                var previous = -1
                val matches = extension.matches.map { position ->
                    require(position in candidates.indices && position > previous) {
                        "Invalid link match for plugin #$ordinal extension #$index"
                    }
                    previous = position
                    val candidate = candidates[position]
                    LinkSlotId(names.getValue(candidate.host.entityType), candidate.key)
                }
                visits.add(ExtensionVisit(ordinal, ExtensionDeclaration(id, extension.property), Collections.unmodifiableList(matches)))
            }
        }
        return Collections.unmodifiableList(visits)
    }

    private fun captureEndpoint(
        node: XdHierarchyNode, host: String, key: String, slot: XdHierarchyNode.LinkProperty,
        property: KProperty1<*, *>?, targetName: String?, identities: ModelIdentityChecks
    ): EndpointDeclaration {
        val address = "$host::$key"
        val name = kotlinName(node, key, slot, property?.name)
        val owner = fact(DeclarationFactKind.LINK_OWNER, node, slot, key, if (property != null) host else null)
        val id = DeclarationPropertyId(owner, name)
        identities.property(slot.property, id, address)
        val link = slot.delegate
        val targetType = link.oppositeEntityType
        val target = fact(DeclarationFactKind.LINK_TARGET, node, slot, key, targetName ?: safeTypeName(targetType))
        identities.target(targetType, target, address)
        // Preserve the raw reference for every end kind without resolving a reverse slot.
        val readable = link.usesGetter("getOppositeField", KProperty1::class.java, *oppositeFieldOwners)
        val reference = if (readable) link.oppositeField else null
        val known = if (readable && reference == null) OppositePropertyFact(null)
            else reference?.let { identities.trustedLinks[it] }?.let(::OppositePropertyFact)
        val oppositeFact = fact(DeclarationFactKind.OPPOSITE_PROPERTY, node, slot, key, known)
        val opposite = oppositeFact.property
        if (!readable) {
            // Each slot sharing this opaque delegate needs its own opposite fact.
            // Check that the facts agree, but never use one to fill a gap at another slot.
            identities.opaqueOpposite(link, oppositeFact, address)
        } else if (reference != null) {
            require(opposite != null) { "Opposite reference is present for $address" }
            identities.property(reference, opposite, address)
        }
        return EndpointDeclaration(id, link.dbPropertyName ?: name, link.dbPropertyName,
            target, opposite, link.dbOppositePropertyName, link.cardinality, link.endType,
            link.onDelete.declaration(), link.onTargetDelete.declaration(), node.entityType.category())
    }

    fun capture(
        node: XdHierarchyNode,
        indexLink: ((Int, Int, XdHierarchyNode, String) -> Unit)? = null,
        scalarOwner: ((String, XdHierarchyNode.SimpleProperty, Boolean) -> String)? = null
    ): TypeDeclaration {
        val owner = typeName(node)
        val ancestors = generateSequence(node.parentNode) { it.parentNode }.toList().asReversed().map(::typeName)
        val conditionalCandidates = linkedSetOf<String>()
        val scalars = node.simpleProperties.mapValues { (key, scalar) ->
            val property = trustedProperty(node, key, scalar)
            val declaringOwner = scalarOwner?.invoke(key, scalar, property != null) ?: owner
            captureScalar(node, declaringOwner, key, scalar, property, conditionalCandidates,
                wholeModel = scalarOwner != null)
        }
        val natural = node.entityType as? XdNaturalEntityType<*>
        val knownIndexes = if (natural == null ||
            natural.usesGetter("getCompositeIndices", List::class.java, XdNaturalEntityType::class.java)
        ) ExplicitIndexFacts() else null
        // The audited base accessor always supplies an empty list. Never read or copy an override.
        val indexes = fact(DeclarationFactKind.INDEXES, node, known = knownIndexes).indexes.mapIndexed { index, fields ->
            IndexDeclaration(owner, fields.mapIndexed { position, key ->
                scalars[key]?.let { IndexFieldDeclaration(it.databaseName, true) }
                    ?: resolveIndexField(node, key) { host -> indexLink?.invoke(index, position, host, key) }
                    ?: throw IllegalArgumentException("Cannot build composite index by property ${owner}::$key")
            })
        }
        return TypeDeclaration(
            name = owner,
            isAbstract = Modifier.isAbstract(node.entityType.javaClass.enclosingClass.modifiers),
            ancestors = ancestors,
            registrationCategory = if (natural == null) RegistrationCategory.NON_NATURAL else RegistrationCategory.NATURAL,
            scalars = scalars.values.toList(),
            conditionalRequiredCandidates = conditionalCandidates,
            indexes = indexes,
            identity = IdentityDeclaration("localEntityId", "LONG")
        )
    }

    private fun typeName(node: XdHierarchyNode): String =
        fact(DeclarationFactKind.TYPE_NAME, node, known = safeTypeName(node.entityType))

    private fun trustedProperty(node: XdHierarchyNode, key: String, slot: XdHierarchyNode.MetaProperty): KProperty1<*, *>? {
        if (node.hasRegisteredPropertyOrigin(key, slot)) return slot.property
        return reflected.getOrPut(node) {
            node.entityType.javaClass.enclosingClass.kotlin.declaredMemberProperties.associateBy { it.name }
        }[key]?.takeIf { it === slot.property }
    }

    private fun kotlinName(
        node: XdHierarchyNode, key: String, slot: XdHierarchyNode.MetaProperty, known: String?
    ): String = fact(DeclarationFactKind.KOTLIN_NAME, node, slot, key, known).also {
        require(it == key) { "Kotlin name does not match registered slot ${node.entityType.javaClass.name}::$key" }
    }

    private tailrec fun resolveIndexField(
        node: XdHierarchyNode, key: String, onLink: (XdHierarchyNode) -> Unit
    ): IndexFieldDeclaration? {
        // Match the legacy local scalar, local link, then parent lookup by Kotlin name.
        node.simpleProperties[key]?.let { scalar ->
            val delegate = scalar.delegate.storageDelegate()
            val name = databaseName(node, key, scalar, delegate)
            return IndexFieldDeclaration(name, true)
        }
        node.linkProperties[key]?.let { link ->
            val name = link.delegate.dbPropertyName ?: kotlinName(node, key, link, trustedProperty(node, key, link)?.name)
            onLink(node)
            return IndexFieldDeclaration(name, false)
        }
        return resolveIndexField(node.parentNode ?: return null, key, onLink)
    }

    private fun databaseName(
        node: XdHierarchyNode,
        key: String,
        scalar: XdHierarchyNode.SimpleProperty,
        storage: XdConstrainedProperty<*, *>,
        name: String? = null
    ): String {
        val known = if (storage.usesGetter("getDbPropertyName", String::class.java, XdConstrainedProperty::class.java)) {
            storage.dbPropertyName ?: name ?: kotlinName(node, key, scalar, trustedProperty(node, key, scalar)?.name)
        } else null
        return fact(DeclarationFactKind.DATABASE_NAME, node, scalar, key, known)
    }

    private fun captureScalar(
        node: XdHierarchyNode,
        owner: String,
        key: String,
        scalar: XdHierarchyNode.SimpleProperty,
        property: KProperty1<*, *>?,
        conditionalCandidates: MutableSet<String>,
        wholeModel: Boolean
    ): ScalarDeclaration {
        val name = kotlinName(node, key, scalar, property?.name)
        // A trusted property can have an unrepresentable logical type, such as a type variable.
        // Only whole-model capture accepts LOGICAL_TYPE at the exact current registered declaring slot in this case.
        // Do not infer the logical type from storage or a concrete subtype.
        // A representable reflected type is known and cannot be overridden.
        val reflectedType = property?.let(::reflectedLogicalType)
        require(wholeModel || property == null || reflectedType != null) { "Cannot identify simple property type name" }
        val type = fact(DeclarationFactKind.LOGICAL_TYPE, node, scalar, key, reflectedType)
        val direct = scalar.delegate
        val storage = direct.storageDelegate()
        val databaseName = databaseName(node, key, scalar, storage, name)
        val base = XdConstrainedProperty::class.java
        val kind = fact(DeclarationFactKind.KIND, node, scalar, key,
            if (direct.usesGetter("getPropertyType", PropertyType::class.java, base)) direct.propertyType else null)
        val indexed = fact(DeclarationFactKind.INDEXING_INTENT, node, scalar, key, direct.safeIndexingIntent())
        val requirement = fact(DeclarationFactKind.REQUIREMENT, node, scalar, key,
            if (storage.usesGetter("getRequirement", XdPropertyRequirement::class.java, base)) {
                DeclarationRequirement.valueOf(storage.requirement.name)
            } else null)
        val (descriptors, conditionalRequired) = constraints(node, key, scalar, direct, storage)
        val binding = fact(DeclarationFactKind.BINDING, node, scalar, key, direct.safeBinding())
        if (conditionalRequired) conditionalCandidates.add(databaseName)
        return ScalarDeclaration(DeclarationPropertyId(owner, name), databaseName, kind, type.name, type.parameters,
            indexed, requirement, descriptors, binding.descriptor)
    }

    private fun constraints(
        node: XdHierarchyNode,
        key: String,
        scalar: XdHierarchyNode.SimpleProperty,
        direct: XdConstrainedProperty<*, *>,
        storage: XdConstrainedProperty<*, *>
    ): Pair<List<ConstraintDeclaration>, Boolean> {
        // Legacy membership unwraps once. An inner wrapper has its own empty list.
        val sameList = direct !is XdWrappedProperty<*, *, *> || direct.wrapped === storage
        val list = storage.safeConstraintList()
        if (list != null) {
            val kind = DeclarationFactKind.CONSTRAINTS
            require(FactAddress(kind, node, scalar) !in supplied) {
                "Cannot override declaration fact ${kind.label} for ${node.entityType.javaClass.name}::$key"
            }
            var conditional = false
            val descriptors = List(list.size) { index ->
                val constraint = list[index]
                if (sameList && constraint is RequireIfConstraint<*, *>) conditional = true
                constraint.captureDeclaration()
            }
            val membership = fact(DeclarationFactKind.CONDITIONAL_REQUIRED, node, scalar, key, conditional)
            return descriptors to membership
        }

        val descriptors = fact(DeclarationFactKind.CONSTRAINTS, node, scalar, key, known = null).values
        val membership = fact(DeclarationFactKind.CONDITIONAL_REQUIRED, node, scalar, key, if (sameList) null else false)
        if (sameList) {
            val hasConditional = descriptors.any { it.implementationId == RequireIfConstraint::class.java.name }
            require(!membership || hasConditional) { "Conditional requiredness needs a constraint descriptor" }
            require(membership || !hasConditional) { "Conditional constraint descriptor needs conditional requiredness" }
        }
        return descriptors to membership
    }
}

private fun reflectedLogicalType(property: KProperty1<*, *>): LogicalScalarType? {
    return when (val javaType = property.returnType.javaType) {
        is Class<*> -> LogicalScalarType(javaType.simpleName)
        is ParameterizedType -> {
            val rawType = javaType.rawType as? Class<*> ?: return null
            LogicalScalarType(rawType.simpleName,
                javaType.actualTypeArguments.map { it.typeName.substringAfterLast(".").lowercase() }.toTypedArray())
        }
        else -> null
    }
}

private fun safeTypeName(type: XdEntityType<*>): String? =
    if (type.usesGetter("getEntityType", String::class.java, XdNaturalEntityType::class.java)) type.entityType else null

private fun XdEntityType<*>.category() =
    if (this is XdNaturalEntityType<*>) RegistrationCategory.NATURAL else RegistrationCategory.NON_NATURAL

private fun OnDeletePolicy.declaration(): DeclarationDeletePolicy = when (this) {
    OnDeletePolicy.FAIL -> DeclarationDeletePolicy.FAIL
    OnDeletePolicy.CLEAR -> DeclarationDeletePolicy.CLEAR
    OnDeletePolicy.CASCADE -> DeclarationDeletePolicy.CASCADE
    is OnDeletePolicy.FAIL_PER_TYPE -> DeclarationDeletePolicy.FAIL_PER_TYPE
    is OnDeletePolicy.FAIL_PER_ENTITY -> DeclarationDeletePolicy.FAIL_PER_ENTITY
}

// Only the base null and the shipped stored-reference accessors are audited.
private val oppositeFieldOwners = arrayOf(
    XdLink::class.java, XdManyChildrenToMultiParentLink::class.java, XdManyChildrenToParentLink::class.java,
    XdManyToManyLink::class.java, XdManyToOneOptionalLink::class.java, XdManyToOneRequiredLink::class.java,
    XdOneChildToMultiParentLink::class.java, XdOneChildToParentLink::class.java, XdOneToManyLink::class.java,
    XdOneToOneOptionalLink::class.java, XdOneToOneRequiredLink::class.java, XdParentToManyChildrenLink::class.java,
    XdParentToOneOptionalChildLink::class.java, XdParentToOneRequiredChildLink::class.java
)

/** Only audited method bodies are safe. An override can be final and still execute model code. */
private fun Any.usesGetter(name: String, returnType: Class<*>, vararg audited: Class<*>): Boolean {
    // A bridge with the exact descriptor still controls dispatch to its override.
    val method = javaClass.methods.singleOrNull {
        it.name == name && it.parameterCount == 0 && it.returnType === returnType && !Modifier.isStatic(it.modifiers)
    } ?: return false
    return audited.any { it === method.declaringClass }
}

private tailrec fun XdConstrainedProperty<*, *>.storageDelegate(): XdConstrainedProperty<*, *> =
    if (this is XdWrappedProperty<*, *, *>) wrapped.storageDelegate() else this

internal fun XdConstrainedProperty<*, *>.safeIndexingIntent(): IndexingIntent? {
    val storage = storageDelegate()
    // These final classes expose audited accessors.
    if (storage is XdProperty<*, *> || storage is XdNullableProperty<*, *>) return storage.indexingIntent
    // An inherited intent does not stand in for an unaudited legacy Boolean override.
    val base = XdConstrainedProperty::class.java
    if (!storage.usesGetter("getIndexingIntent", IndexingIntent::class.java, base) ||
        !storage.usesGetter("isAutoIndexed", java.lang.Boolean.TYPE, base)) return null
    return storage.indexingIntent
}

// On the supported JDK and Kotlin library, these exact representations use stored fields or
// array slots for size and indexed get. Class identity does not admit subclasses or list wrappers.
private val indexedConstraintListClasses = setOf(
    ArrayList::class.java,
    emptyList<Any>().javaClass,
    Arrays.asList(Unit).javaClass,
    Collections.emptyList<Any>().javaClass,
    Collections.singletonList(Unit).javaClass,
    Collections.nCopies(1, Unit).javaClass,
    java.util.List.of<Any>().javaClass,
    java.util.List.of(Unit).javaClass,
    java.util.List.of(Unit, Unit).javaClass,
    java.util.List.of(Unit, Unit, Unit).javaClass
)

private fun XdConstrainedProperty<*, *>.safeConstraintList(): List<PropertyConstraint<*>>? {
    if (!usesGetter("getConstraints", List::class.java, XdConstrainedProperty::class.java)) return null
    return constraints.takeIf { it.javaClass in indexedConstraintListClasses }
}

private fun XdConstrainedProperty<*, *>.safeBinding(): DirectBindingFact? = when (this) {
    is XdProperty<*, *> -> DirectBindingFact(binding?.let { CustomTypeDeclaration(clazz.name, it.javaClass.name) })
    is XdNullableProperty<*, *> -> DirectBindingFact(binding?.let { CustomTypeDeclaration(clazz.name, it.javaClass.name) })
    is XdCustomTypeProperty<*> -> null
    else -> DirectBindingFact(null)
}

private fun PropertyConstraint<*>.captureDeclaration(): ConstraintDeclaration {
    val implementationId = javaClass.name
    return when (this) {
        is length -> ConstraintDeclaration(
            ConstraintKind.LENGTH, implementationId,
            if (javaClass == length::class.java) ConstraintImplementation.BUILT_IN else ConstraintImplementation.SUBCLASS,
            minLength = min, maxLength = max
        )
        is inRange<*> -> ConstraintDeclaration(
            ConstraintKind.NUMERIC_RANGE, implementationId,
            if (javaClass == inRange::class.java) ConstraintImplementation.BUILT_IN else ConstraintImplementation.SUBCLASS,
            minValue = min, maxValue = max
        )
        else -> ConstraintDeclaration(ConstraintKind.CUSTOM, implementationId, ConstraintImplementation.CUSTOM)
    }
}
