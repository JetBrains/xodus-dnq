/*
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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.rejection
import jetbrains.exodus.query.metadata.requireAbsentPhysicalIndexCatalogName

/** Opt-in intent. Its identity is only eligible for runtime use after [verifyInstalled] succeeds. */
internal class FreshNativeLinkIndex private constructor(
    val linkAddress: IndexFieldAddress,
    val linkSlot: LinkSlotId,
    val logicalLink: String,
    val scopeProperty: String,
    private val field: ExpectedNativeLinkField,
    val indexName: String,
    private val phases: DeclarationIndexPhases,
) {
    val sourceClass get() = linkAddress.owner
    val outgoingBag get() = field.propertyName
    val edgeClass get() = field.edgeClass
    val targetClass get() = field.targetVertexClass

    /** The runner owns exclusive custody of a newly created store and has committed its typed schema. */
    fun buildNew(session: DatabaseSessionEmbedded) = phases.build(session, setOf(indexName), emptySet(), requireEmpty = true)

    /**
     * No active transaction. The launcher owns the same exclusive store through preflight and readiness.
     * Install only a missing backing; an existing one must pass the same definition and exact entry checks.
     */
    fun buildPopulated(session: DatabaseSessionEmbedded) = phases.build(session, setOf(indexName), emptySet())

    /** No graph or index-entry reads here. On reopen even a confirmed missing definition is fatal. */
    fun verifyInstalled(session: DatabaseSessionEmbedded) {
        val result = phases.compare(session).single()
        if (result.check.status != COMPATIBLE) throw result.check.rejection(indexName)
        verifyIdentity(result)
    }

    /** Only for an independently proved absent link. The typed BAG cannot yet be compared. */
    fun requireCatalogMissingBeforeLinkPreparation(session: DatabaseSessionEmbedded) =
        session.requireAbsentPhysicalIndexCatalogName(indexName)

    /** Cleanup may not execute against an installed or unproved destination backing. */
    fun requireMissingBeforeScripts(session: DatabaseSessionEmbedded) {
        val result = phases.compare(session).single()
        when (result.check.status) {
            CONFIRMED_MISSING -> verifyIdentity(result)
            COMPATIBLE -> {
                verifyIdentity(result)
                error("Pending native-index cleanup requires missing backing [$indexName]")
            }
            else -> throw result.check.rejection(indexName)
        }
    }

    private fun verifyIdentity(result: DeclarationIndexCheck) {
        check(result.name == indexName) { "Unexpected native index identity ${result.name}; expected $indexName" }
    }

    companion object {
        fun select(capture: CompleteDeclarationCapture): FreshNativeLinkIndex? {
            val types = capture.declarations.types
            val owners = types.values.filter { it.indexes.isNotEmpty() }
            if (owners.isEmpty() && capture.indexLinkSlots.isEmpty()) return null
            val owner = requireNotNull(owners.singleOrNull()) { "Expected one native application index owner" }
            val declaration = requireNotNull(owner.indexes.singleOrNull()) { "Expected one native application index" }
            val fields = declaration.fields
            require(declaration.owner == owner.name && fields.size == 2 && !fields[0].isProperty && fields[1].isProperty) {
                "Expected an ordered native application index [link, scope] on ${owner.name}"
            }
            val names = requireNotNull(capture.indexKeys[owner.name]?.singleOrNull()?.takeIf { it.size == fields.size }) {
                "Missing ordered native index keys on ${owner.name}"
            }
            val address = IndexFieldAddress(owner.name, 0, 0)
            val slot = LinkSlotId(owner.name, names[0])
            require(capture.indexLinkSlots == mapOf(address to slot)) { "Missing or ambiguous native index link $slot" }
            val end = requireNotNull(owner.endpoints.singleOrNull()) { "Expected one declared link on ${owner.name}" }
            val origin = capture.links[slot]
            require(end.property.owner == owner.name && end.property.kotlinName == slot.key &&
                end.databaseName == fields[0].databaseName && end.cardinality == _0_1 &&
                end.endType == DirectedAssociationEnd && end.registrationCategory == NATURAL &&
                end.installedExtension == null && origin?.declaringType == owner.name &&
                origin.delegateTargetCategory == NATURAL && origin.installedPluginOrdinals.isEmpty() &&
                types.values.sumOf { it.endpoints.size } == 1 && capture.links.keys == setOf(slot)
            ) { "Expected an optional directed singleton declared at $slot" }
            for (name in setOf(owner.name, end.oppositeType)) {
                val type = requireNotNull(types[name]) { "Missing native index endpoint $name" }
                require(type.registrationCategory == NATURAL && !type.isAbstract && type.ancestors.isEmpty() &&
                    types.values.none { name in it.ancestors }) { "Unsupported native index endpoint $name" }
            }
            val scope = requireNotNull(owner.scalars.singleOrNull { it.property.kotlinName == names[1] }) {
                "Missing or ambiguous native index scope on ${owner.name}: ${names[1]}"
            }
            require(scope.property.owner == owner.name && scope.databaseName == fields[1].databaseName &&
                scope.requirement == REQUIRED) { "Native index scope must be a required local integer" }

            val plan = capture.planIndexes(autoIndex = false)
            val backing = requireNotNull(plan.model.required.singleOrNull()) { "Expected exactly one application backing" }
            val scalar = backing.fields[1]
            require(backing.owner == owner.name && backing.unique && scalar.resolved && scalar.keyType == INTEGER &&
                scalar.optional == false && scalar.declaration == scope.property) {
                "Native index scope must resolve to one required integer field: ${scope.databaseName}"
            }
            val projection = capture.expectedRelationshipTarget(RelationshipLabelLayout.DNQ_RUNTIME)
            val adapter = ExpectedNativeLinkIndexAdapter(projection)
            val expected = plan.planExpectedNativeIndexes(adapter).single()
            val link = (expected.fields[0] as ExpectedNativeIndexField.Link).binding
            require(link.declaringClass == owner.name && link.targetVertexClass == end.oppositeType &&
                !link.propertyName.equals(scope.databaseName, ignoreCase = true) &&
                types.keys.none { it.equals(link.edgeClass, ignoreCase = true) }) { "Ambiguous native index storage at $slot" }
            val reserved = types.keys.mapTo(hashSetOf()) {
                legacyIndexName(it, listOf(LOCAL_ENTITY_ID_PROPERTY_NAME), unique = false)
            }
            reserved.add(legacyIndexName(link.edgeClass, listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true))
            val name = legacyIndexName(owner.name, listOf(link.propertyName, scope.databaseName), unique = true)
            val phases = DeclarationIndexPhases(plan, adapter,
                YouTrackDbIndexEvidence(capture, ExpectedRelationshipMapping(projection), stockIndexNames = reserved + name), reserved)
            return FreshNativeLinkIndex(address, slot, end.databaseName, scope.databaseName, link, name, phases)
        }
    }
}
