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

import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.jvm.internal.CallableReference
import kotlin.jvm.internal.MutablePropertyReference1Impl
import kotlin.jvm.internal.PropertyReference1Impl
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.jvm.javaGetter

/**
 * Inactive, explicit typed query operands in input order. A reference to a base declaration on a
 * child selects that declaration, not whichever getter a virtual invocation might dispatch to.
 * No live model objects survive the operation. This is neither installation nor membership proof.
 */
internal class RelationshipMemberSelection private constructor(
    val capture: CompleteDeclarationCapture,
    val bindings: List<ExpectedRelationshipBinding>
) {
    companion object {
        /** Keep registration stable through both capture and selection. Never join a previous capture to a later registry. */
        fun capture(
            source: XdNaturalEntityType<*>, members: List<KProperty1<*, *>>,
            traversal: PluginTraversalFacts? = null, vararg facts: DeclarationFact<*>
        ): RelationshipMemberSelection {
            val registry = XdModel.hierarchy
            val sourceName = requireNotNull(registry.entries.singleOrNull { it.value.entityType === source }?.key) {
                "Expected exactly one registered query source"
            }
            val capture = XdModel.captureModelDeclarations(traversal, *facts)
            val mapping = ExpectedRelationshipMapping(capture)
            val types = capture.declarations.types
            val lineage = types.getValue(sourceName).ancestors + sourceName
            val entityClass = source.enclosingEntityClass
            val bindings = members.map { reference ->
                val method = memberGetter(reference, entityClass)
                val host = requireNotNull(lineage.singleOrNull {
                    registry.getValue(it).entityType.javaClass.enclosingClass === method.declaringClass
                }) { "No unique registered declaring class for $method on [$sourceName]" }
                val node = registry.getValue(host)
                val origin = requireNotNull(node.linkProperties.entries.singleOrNull { (key, slot) ->
                    node.hasRegisteredPropertyOrigin(key, slot) && slot.property.javaGetter == method
                }) { "No unique ordinary registered link for $method" }
                val slot = LinkSlotId(host, origin.key)
                require(origin.key !in node.simpleProperties) { "Ambiguous scalar and link at $slot" }
                val endpoint = requireNotNull(types.getValue(host).endpoints.singleOrNull {
                    it.property.kotlinName == origin.key
                }) { "No unique captured endpoint at $slot" }
                require(endpoint.property.owner == host && capture.links[slot]?.declaringType == host) {
                    "Unproved declaring member at $slot"
                }
                mapping.select(endpoint.property, slot).also {
                    require(sourceName in it.use.effectiveSources) { "Source [$sourceName] outside $slot" }
                }
            }
            return RelationshipMemberSelection(capture, bindings)
        }

        internal fun memberGetter(reference: KProperty1<*, *>, source: Class<*>): Method {
            // Reject opaque implementations before inspecting their virtual metadata. Only ordinary
            // compiler-generated unbound property references are operands of this entry point.
            val type = reference.javaClass
            require(reference is CallableReference &&
                (type.superclass === PropertyReference1Impl::class.java ||
                    type.superclass === MutablePropertyReference1Impl::class.java) &&
                type.getDeclaredAnnotation(Metadata::class.java)?.kind == 3 &&
                reference.boundReceiver === CallableReference.NO_RECEIVER) { "Expected an unbound member reference" }
            val receiver = requireNotNull(reference.owner as? KClass<*>) { "Expected a member, not an extension" }.java
            require(receiver.isAssignableFrom(source)) { "Incompatible query receiver for ${source.name}" }
            val method = requireNotNull(reference.javaGetter) { "Missing JVM member getter" }
            require(method.declaringClass.isAssignableFrom(receiver) && method.parameterCount == 0 &&
                !Modifier.isStatic(method.modifiers) && !method.isBridge && !method.isSynthetic) {
                "Unproved member getter $method"
            }
            return method
        }
    }
}
