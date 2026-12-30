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

import com.jetbrains.teamsys.dnq.database.IncomingLinkViolation
import com.jetbrains.teamsys.dnq.database.PerEntityIncomingLinkViolation
import com.jetbrains.teamsys.dnq.database.PerTypeIncomingLinkViolation
import com.jetbrains.teamsys.dnq.database.PropertyConstraint
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdEntityType
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdModelPlugin
import kotlinx.dnq.link.OnDeletePolicy
import kotlinx.dnq.link.XdLink
import kotlinx.dnq.simple.RequireIfConstraint
import kotlinx.dnq.simple.XdConstrainedProperty
import java.lang.reflect.Field
import kotlin.reflect.KProperty1
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.getExtensionDelegate
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaGetter


class XdHierarchyNode(val entityType: XdEntityType<*>, val parentNode: XdHierarchyNode?) {
    companion object {
        private val DELEGATE = Regex("(\\w+)\\\$delegate")
    }

    interface MetaProperty {
        val property: KProperty1<*, *>
        val dbPropertyName: String
    }

    data class SimpleProperty(override val property: KProperty1<*, *>, val delegate: XdConstrainedProperty<*, *>) : MetaProperty {
        override val dbPropertyName: String
            get() = delegate.dbPropertyName ?: property.name
    }

    data class LinkProperty(override val property: KProperty1<*, *>, val delegate: XdLink<*, *>) : MetaProperty {
        override val dbPropertyName: String
            get() = delegate.dbPropertyName ?: property.name
    }

    val entityConstructor = entityType.entityConstructor

    val children = mutableListOf<XdHierarchyNode>()
    val simpleProperties = LinkedHashMap<String, SimpleProperty>()
    val linkProperties = LinkedHashMap<String, LinkProperty>()

    /**
     * Only an actual JVM override of an ancestor's delegated link, using the same physical
     * name, shares its storage. A same-named extension or a separately named override does not.
     */
    internal fun inheritedLinkOrigin(key: String, slot: LinkProperty): XdHierarchyNode? {
        if (parentNode == null || linkProperties[key] !== slot) return null
        var ancestor = parentNode
        while (ancestor != null) {
            val inherited = ancestor.linkProperties[key]
            if (inherited != null) {
                if (inherited.dbPropertyName != slot.dbPropertyName) return null
                val getter = slot.property.javaGetter ?: return null
                val parentGetter = inherited.property.javaGetter ?: return null
                if (java.lang.reflect.Modifier.isStatic(getter.modifiers) ||
                    java.lang.reflect.Modifier.isStatic(parentGetter.modifiers) ||
                    java.lang.reflect.Modifier.isPrivate(parentGetter.modifiers) ||
                    parentGetter.name != getter.name || !parentGetter.parameterTypes.contentEquals(getter.parameterTypes) ||
                    !parentGetter.declaringClass.isAssignableFrom(getter.declaringClass)) return null
                return ancestor.inheritedLinkOrigin(key, inherited) ?: ancestor
            }
            ancestor = ancestor.parentNode
        }
        return null
    }

    // Only ordinary delegated registration records the member it selected for each local slot kind.
    private val declaredScalarOrigins = HashMap<String, KProperty1<*, *>>()
    private val declaredLinkOrigins = HashMap<String, KProperty1<*, *>>()
    private val registeredOpposites = HashMap<String, LinkProperty>()

    internal fun isRegisteredOpposite(key: String, slot: LinkProperty): Boolean =
        linkProperties[key] === slot && registeredOpposites[key] === slot

    internal data class PluginPropertyOrigin(
        val plugin: XdModelPlugin, val ordinal: Int, val receiver: XdEntityType<*>,
        val slot: MetaProperty, val competing: Boolean,
    )

    private val pluginOrigins = LinkedHashMap<String, PluginPropertyOrigin>()
    internal val pluginPropertyOrigins: Collection<PluginPropertyOrigin> get() = pluginOrigins.values

    // Reflection cache rebuilds can return different member objects. Use the origin recorded
    // by ordinary registration only if this is the current slot for this node, key and slot kind
    // and it holds the same registered member object. A replacement slot can keep that member.
    // Insertion and equality of different member objects do not prove origin.
    internal fun hasRegisteredPropertyOrigin(key: String, slot: MetaProperty): Boolean = when (slot) {
        is SimpleProperty -> simpleProperties[key] === slot && declaredScalarOrigins[key] === slot.property
        is LinkProperty -> linkProperties[key] === slot && declaredLinkOrigins[key] === slot.property
        else -> false
    }

    val customTargetDeletePolicies: Map<String, OnDeletePolicy>

    val requireIfConstraints = LinkedHashMap<String, MutableList<RequireIfConstraint<*, *>>>()
    val propertyConstraints = LinkedHashMap<String, MutableList<PropertyConstraint<*>>>()

    init {
        parentNode?.children?.add(this)

        val ctor = entityConstructor
        if (ctor != null) {
            initProperties(ctor(FakeEntity))
        }

        val naturalProperties = getAllProperties()

        for (property in naturalProperties) {
            for (constraint in getPropertyConstraints(property.delegate)) {
                when (constraint) {
                    is RequireIfConstraint<*, *> -> requireIfConstraints.getOrPut(property.dbPropertyName) { ArrayList(1) }.add(constraint)
                    else -> propertyConstraints.getOrPut(property.dbPropertyName) { ArrayList(1) }.add(constraint)
                }
            }
        }
        customTargetDeletePolicies = getAllLinks()
                .filter { link ->
                    val onTargetDelete = link.delegate.onTargetDelete
                    onTargetDelete is OnDeletePolicy.FAIL_PER_TYPE || onTargetDelete is OnDeletePolicy.FAIL_PER_ENTITY
                }
                .map { it.dbPropertyName to it.delegate.onTargetDelete }
                .toMap()

    }

    override fun toString(): String {
        return "${this::class.java.simpleName}(${entityType.entityType})"
    }

    private var arePropertiesInited = false

    private fun initProperties(xdFakeEntity: XdEntity) {
        if (arePropertiesInited) return
        parentNode?.initProperties(xdFakeEntity)

        arePropertiesInited = true

        val xdEntityClass = this.entityType.javaClass.enclosingClass
        xdEntityClass.getDelegatedFields().forEach { (property, delegateField) ->
            process(property, delegateField.get(xdFakeEntity), ordinaryDeclaration = true)
        }
    }

    fun createIncomingLinkViolation(linkName: String): IncomingLinkViolation {
        return when (val onTargetDeletePolicy = customTargetDeletePolicies[linkName]) {
            is OnDeletePolicy.FAIL_PER_TYPE -> PerTypeIncomingLinkViolation(linkName, onTargetDeletePolicy.message)
            is OnDeletePolicy.FAIL_PER_ENTITY -> PerEntityIncomingLinkViolation(linkName, onTargetDeletePolicy.message)
            else -> IncomingLinkViolation(linkName)
        }
    }

    fun resolveMetaProperty(prop: KProperty1<*, *>): MetaProperty? {
        return simpleProperties[prop.name]
                ?: linkProperties[prop.name]
                ?: this.parentNode?.resolveMetaProperty(prop)
    }

    fun process(property: KProperty1<*, *>, delegate: Any): Any? =
        process(property, delegate, ordinaryDeclaration = false)

    internal fun processPlugin(
        property: KProperty1<*, *>, delegate: Any, plugin: XdModelPlugin, ordinal: Int, receiver: XdEntityType<*>,
    ): Any? {
        val key = property.name
        val existingLink = linkProperties[key]
        // A reciprocal delegate may already have registered exactly this end. An explicit
        // installation is still needed, and a second installer cannot claim the same slot.
        val automatic = existingLink != null && existingLink.property == property && existingLink.delegate === delegate
        val competing = key in pluginOrigins || key in simpleProperties || existingLink != null && !automatic
        val processed = process(property, delegate) ?: return null
        val slot = when (delegate) {
            is XdConstrainedProperty<*, *> -> simpleProperties.getValue(key)
            else -> linkProperties.getValue(key)
        }
        pluginOrigins[key] = PluginPropertyOrigin(plugin, ordinal, receiver, slot, competing)
        return processed
    }

    private fun process(property: KProperty1<*, *>, delegate: Any, ordinaryDeclaration: Boolean): Any? {
        when (delegate) {
            is XdConstrainedProperty<*, *> -> {
                val key = property.name
                simpleProperties[key] = SimpleProperty(property, delegate)
                if (ordinaryDeclaration) declaredScalarOrigins[key] = property
            }
            is XdLink<*, *> -> {
                val oppositeField = delegate.oppositeField
                oppositeField?.let {
                    if (it.isAbstract) {
                        val xdEntityClass = this.entityType.javaClass.enclosingClass
                        throw UnsupportedOperationException("Property ${xdEntityClass.simpleName}#${property.name} " +
                                "has abstract opposite field ${delegate.oppositeEntityType.enclosingEntityClass.simpleName}::${it.name}")
                    }
                }

                val key = property.name
                linkProperties[key] = LinkProperty(property, delegate)
                if (ordinaryDeclaration) declaredLinkOrigins[key] = property
                oppositeField?.let {
                    // is bidirected
                    val extensionDelegate = try {
                        oppositeField.apply { isAccessible = true }.getExtensionDelegate()
                    } catch (e: Exception) {
                        null
                    }
                    if (extensionDelegate != null && extensionDelegate is XdLink<*, *>) {
                        val presented = XdModel[delegate.oppositeEntityType]
                                ?: XdModel.registerNode(delegate.oppositeEntityType)
                        val previous = presented.linkProperties[oppositeField.name]
                        if (previous == null || previous.property != oppositeField || previous.delegate !== extensionDelegate) {
                            val opposite = LinkProperty(oppositeField, extensionDelegate)
                            presented.linkProperties[oppositeField.name] = opposite
                            // An automatically discovered extension is not a declared class member.
                            if (ordinaryDeclaration) presented.registeredOpposites[oppositeField.name] = opposite
                        }
                    }
                }
            }
            else -> return null
        }
        return delegate
    }


    private fun <T : Any> Class<T>.getDelegatedFields(): List<Pair<KProperty1<*, *>, Field>> {
        return this.declaredFields.mapNotNull { field ->
            field.isAccessible = true
            val matchEntire = DELEGATE.matchEntire(field.name)
            if (matchEntire != null) {
                val (propertyName) = matchEntire.destructured
                val property = kotlin.declaredMemberProperties.firstOrNull { it.name == propertyName }
                if (property != null) {
                    Pair(property, field)
                } else {
                    null
                }
            } else {
                null
            }
        }
    }
}
