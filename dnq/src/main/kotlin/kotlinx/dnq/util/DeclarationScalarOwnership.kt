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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.query.metadata.IndexDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.toYouTrackDbProperty
import kotlinx.dnq.util.ScalarOwnershipGap.*

internal enum class ScalarOwnershipGap {
    MISSING_ANCESTOR, NON_NATURAL_ANCESTOR, INVALID_LINEAGE, MISSING_SCALAR_EVIDENCE,
    UNSUPPORTED_STORAGE, COMPETING_DECLARATIONS, INVALID_STORED_NAME, RESERVED_NAME, INCOMPATIBLE_STORAGE
}

internal data class ExpectedScalarOwner(
    val declaringClass: String, val databaseName: String, val type: EngineType, val linkedType: EngineType?
)

/** Effective model inputs include inherited indexes. They describe neither individual writer calls nor final native flags. */
internal data class ScalarLookupRequirements(
    val mandatory: Boolean,
    val nonNull: Boolean,
    val conditionalRequiredCandidate: Boolean,
    val indexInputs: List<IndexDeclaration>
)

internal data class ExpectedScalarLookup(
    val candidates: List<VisibleScalar>,
    val selected: VisibleScalar?,
    val requirements: ScalarLookupRequirements,
    val owner: ExpectedScalarOwner?,
    val gaps: Set<ScalarOwnershipGap>
)

internal data class ExpectedScalarClass(
    val type: TypeDeclaration,
    val lineageGap: ScalarOwnershipGap?,
    val unmatchedSlots: Set<ScalarSlotId>,
    val lookups: Map<String, ExpectedScalarLookup>
)

/**
 * Projects expected scalar ownership on a fresh target without selecting associations.
 * With invalid lineage, the class retains only its local inputs and makes no ownership claim.
 */
internal fun CompleteDeclarationCapture.expectedScalarOwnership(): Map<String, ExpectedScalarClass> {
    val types = declarations.types
    val slotsByHost = scalarInstallers.keys.groupBy { it.host }
    val result = linkedMapOf<String, ExpectedScalarClass>()
    // A validated parent's lineage must be the exact prefix of its child's lineage.
    for ((name, type) in types.entries.sortedBy { it.value.ancestors.size }) {
        if (type.registrationCategory != NATURAL) continue
        val parent = type.ancestors.lastOrNull()?.let { result[it] }
        val lineageGap = when {
            name != type.name -> INVALID_LINEAGE
            type.ancestors.any { it !in types } -> MISSING_ANCESTOR
            type.ancestors.any { types.getValue(it).registrationCategory != NATURAL } -> NON_NATURAL_ANCESTOR
            type.ancestors.isEmpty() -> null
            parent == null || parent.type.ancestors != type.ancestors.dropLast(1) -> INVALID_LINEAGE
            else -> parent.lineageGap
        }
        val ancestry = if (lineageGap == null) type.ancestors.map { types.getValue(it) } + type else listOf(type)
        val context = scalarClassContext(name, type, ancestry)
        val registeredKeys = type.scalars.groupingBy { it.property.kotlinName }.eachCount()
        val unmatchedSlots = (if (lineageGap == null) parent?.unmatchedSlots.orEmpty() else emptySet()) +
            slotsByHost[name].orEmpty().filter { it.key !in registeredKeys }
        val scalarNames = context.scalarCandidates.keys + context.indexedScalars + context.conditionalRequiredCandidates
        val lookups = scalarNames.associateWith { databaseName ->
            val candidates = context.scalarCandidates[databaseName].orEmpty()
            val local = candidates.filter { it.slot.host == type.name }
            val inherited = if (lineageGap == null) parent?.lookups?.get(databaseName) else null
            val gaps = inherited?.gaps.orEmpty().toMutableSet()
            if (lineageGap != null) gaps.add(lineageGap)
            if (databaseName.isEmpty()) gaps.add(INVALID_STORED_NAME)
            if (databaseName == LOCAL_ENTITY_ID_PROPERTY_NAME) gaps.add(RESERVED_NAME)
            if (local.size > 1 || local.any { registeredKeys.getValue(it.slot.key) > 1 }) {
                gaps.add(COMPETING_DECLARATIONS)
            }
            // A slot without a declaration has no known stored name and may conflict with any lookup.
            if (unmatchedSlots.isNotEmpty() || candidates.isEmpty() || local.any { it.slot !in scalarInstallers }) {
                gaps.add(MISSING_SCALAR_EVIDENCE)
            }

            val localOwner = local.map { candidate ->
                candidate.localOwnerCandidate().also { if (it == null) gaps.add(UNSUPPORTED_STORAGE) }
            }.singleOrNull()
            val inheritedOwner = inherited?.owner
            if (inheritedOwner != null && localOwner != null &&
                (localOwner.type != inheritedOwner.type || localOwner.linkedType != inheritedOwner.linkedType)) {
                gaps.add(INCOMPATIBLE_STORAGE)
            }

            // The context includes local generated indexes and visible explicit indexes.
            // Reuse the parent's effective facts for generated indexes owned by ancestors.
            val indexes = (context.indexesByScalar[databaseName].orEmpty() +
                inherited?.requirements?.indexInputs.orEmpty()).distinct()
            val required = databaseName in context.required || indexes.any { it.unique }
            val requirements = ScalarLookupRequirements(mandatory = required, nonNull = required,
                conditionalRequiredCandidate = databaseName in context.conditionalRequiredCandidates, indexInputs = indexes)
            val owner = if (gaps.isEmpty()) inheritedOwner ?: localOwner else null
            ExpectedScalarLookup(candidates, context.effectiveScalars[databaseName], requirements, owner, gaps)
        }
        result[name] = ExpectedScalarClass(type, lineageGap, unmatchedSlots, lookups)
    }
    return result
}

private fun VisibleScalar.localOwnerCandidate(): ExpectedScalarOwner? {
    val mapping = try {
        declaration.toYouTrackDbProperty()
    } catch (_: IllegalArgumentException) {
        return null
    } catch (_: IllegalStateException) {
        return null
    }
    return ExpectedScalarOwner(slot.host, mapping.name, mapping.type, mapping.linkedType)
}
