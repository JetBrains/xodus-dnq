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

import jetbrains.exodus.query.metadata.AssociationEndType
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.DeclarationRequirement.UNIQUE
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.IndexDeclaration
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.ScalarDeclaration
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.YouTrackDbDeclarationTarget
import kotlinx.dnq.XdModel

internal data class VisibleScalar(val slot: ScalarSlotId, val declaration: ScalarDeclaration)
internal data class SelectedEnd(val slot: LinkSlotId, val declaration: EndpointDeclaration)
internal data class SelectedAssociation(
    val visit: LinkSlotId, val first: SelectedEnd, val second: SelectedEnd?, val selectingKind: AssociationEndType
)

internal data class DeclarationClassContext(
    val type: TypeDeclaration,
    val scalarCandidates: Map<String, List<VisibleScalar>>,
    val required: Set<String>,
    val conditionalRequiredCandidates: Set<String>,
    val ownIndexes: List<IndexDeclaration>,
    val indexesByScalar: Map<String, List<IndexDeclaration>>
) {
    val effectiveScalars = scalarCandidates.mapValues { (_, candidates) -> candidates.last() }
    val indexedScalars: Set<String> get() = indexesByScalar.keys
}

internal fun scalarClassContext(name: String, type: TypeDeclaration, ancestry: List<TypeDeclaration>): DeclarationClassContext {
    val visible = ancestry.flatMap { host ->
        host.scalars.map { VisibleScalar(ScalarSlotId(host.name, it.property.kotlinName), it) }
    }
    // Gather requirements and index facts before choosing one scalar per database name.
    // A child declaration can replace the inherited scalar type without removing those constraints.
    val required = visible.filter { it.declaration.requirement == REQUIRED }.map { it.declaration.databaseName }.toSet()
    val unique = visible.filter { it.declaration.requirement == UNIQUE }.map {
        IndexDeclaration(name, listOf(IndexFieldDeclaration(it.declaration.databaseName, true)))
    }
    val indexesByScalar = (unique + ancestry.flatMap { it.indexes }).flatMap { index ->
        index.fields.filter { it.isProperty }.distinct().map { it.databaseName to index }
    }.groupBy({ it.first }, { it.second })
    return DeclarationClassContext(type, visible.groupBy { it.declaration.databaseName }, required,
        ancestry.flatMap { it.conditionalRequiredCandidates }.toSet(), unique + type.indexes, indexesByScalar)
}

internal class DeclarationSchemaContexts(capture: CompleteDeclarationCapture) {
    private val types = capture.declarations.types
    val classes = types.filterValues { it.registrationCategory == NATURAL }.mapValues { (name, type) ->
        val ancestry = (type.ancestors + name).map { ancestor ->
            requireNotNull(types[ancestor]) { "Class [$name] requires missing superclass [$ancestor]" }
        }
        scalarClassContext(name, type, ancestry)
    }

    private val local = types.mapValues { (host, type) ->
        type.endpoints.associate { end ->
            val key = end.property.kotlinName
            key to SelectedEnd(LinkSlotId(host, key), end)
        }
    }
    val visits = classes.keys.flatMap { local.getValue(it).values } +
        capture.extensionVisits.flatMap { visit -> visit.matches.map { local.getValue(it.host).getValue(it.key) } }

    val associations: List<SelectedAssociation> = visits.mapNotNull { source ->
        val (slot, end) = source
        if (end.endType == DirectedAssociationEnd) return@mapNotNull SelectedAssociation(slot, source, null, end.endType)
        val target = local[end.oppositeType]?.get(end.oppositeProperty?.kotlinName) ?: return@mapNotNull null
        val natural = slot.host in classes
        when (end.endType) {
            UndirectedAssociationEnd -> if (slot.host < end.oppositeType ||
                (slot.host == end.oppositeType && end.databaseName <= target.declaration.databaseName) ||
                (natural && capture.links.getValue(slot).delegateTargetCategory != NATURAL)
            ) SelectedAssociation(slot, source, target, end.endType) else null
            ParentEnd -> SelectedAssociation(slot, source, target, end.endType)
            ChildEnd -> if (natural && end.oppositeType !in classes)
                SelectedAssociation(slot, target, source, end.endType) else null
            DirectedAssociationEnd -> error("Directed end already selected")
        }
    }

    fun requireClosedClasses() {
        for ((name, context) in classes) {
            val parent = context.type.ancestors.lastOrNull() ?: continue
            require(parent in classes) { "Class [$name] requires missing superclass [$parent]" }
        }
        // Selection can skip a visit or change the order of its endpoints.
        // Require classes for the endpoints of the selected associations, not for every visit.
        for ((visit, first, second) in associations) {
            val target = second?.slot?.host ?: first.declaration.oppositeType
            for (host in listOf(first.slot.host, target)) {
                require(host in classes) { "Association [${visit.host}::${visit.key}] requires missing class [$host]" }
            }
        }
    }
}

internal fun XdModel.declarationSchemaTarget(
    traversal: PluginTraversalFacts? = null, vararg facts: DeclarationFact<*>
): Map<String, YouTrackDbDeclarationTarget> =
    DeclarationSchemaContexts(captureModelDeclarations(traversal, *facts)).also { it.requireClosedClasses() }
        .classes.mapValues { (name, context) ->
            YouTrackDbDeclarationTarget(name, context.effectiveScalars.values.map { it.declaration },
                context.required + context.indexedScalars)
        }
