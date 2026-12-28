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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import jetbrains.exodus.query.metadata.ExpectedStoredScalarLookup
import jetbrains.exodus.query.metadata.MigrationSlot
import jetbrains.exodus.query.metadata.ScalarRegistration
import jetbrains.exodus.query.metadata.StoredScalarComparison
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.compareYouTrackDbStoredScalars
import jetbrains.exodus.query.metadata.expectedYouTrackDbScalarLimits
import jetbrains.exodus.query.metadata.youTrackDbStoredScalarSchema

internal class DeclarationStoredScalarComparison(
    val ownership: Map<String, ExpectedScalarClass>,
    val comparison: StoredScalarComparison
) {
    val incompleteClasses: Set<String> get() = comparison.classGaps.keys

    fun finding(context: String, databaseName: String): DeclarationScalarFinding {
        val finding = comparison.findings.single { it.context == context && it.name == databaseName }
        val observed = (finding.lookup as? Lookup.Found)?.property
        return DeclarationScalarFinding(
            observed?.owner, finding.lower?.raw, finding.lower?.value, finding.lookup == Lookup.Absent,
            finding.expected.mandatory, finding.expected.notNull, finding.differences.map { it.name }.toSet(),
            finding.agrees
        )
    }
}

/** A DNQ view of finding facts without query-internal types. */
internal data class DeclarationScalarFinding(
    val storedOwner: String?,
    val rawMinimum: String?,
    val parsedMinimum: Long?,
    val storedLookupAbsent: Boolean,
    val expectedMandatory: Boolean?,
    val expectedNotNull: Boolean?,
    val differences: Set<String>,
    val agrees: Boolean
)

/** Compares captured declarations to fresh schema facts in the caller's active transaction. */
internal fun CompleteDeclarationCapture.compareStoredScalars(
    session: DatabaseSessionEmbedded
): DeclarationStoredScalarComparison {
    val ownership = expectedScalarOwnership()
    val expected = ownership.toStoredScalarTarget()
    val keys = expected.values.flatMapTo(linkedSetOf()) { it.lookups.keys }
    val stored = session.youTrackDbStoredScalarSchema(keys)
    return DeclarationStoredScalarComparison(ownership, compareYouTrackDbStoredScalars(expected, stored))
}

internal fun Map<String, ExpectedScalarClass>.toStoredScalarTarget(
    requiredKeysByOwner: Map<String, Set<String>>? = null,
): Map<String, ExpectedStoredScalarClass> =
    mapValues { (_, cls) ->
        ExpectedStoredScalarClass(
            parents = listOfNotNull(cls.type.ancestors.lastOrNull()),
            ancestors = cls.type.ancestors,
            lookups = cls.lookups.mapValues { (_, lookup) -> lookup.toComparisonLookup(requiredKeysByOwner) },
            gaps = buildSet {
                cls.lineageGap?.let { add(it.name) }
                if (cls.unmatchedSlots.isNotEmpty()) add("UNMATCHED_SCALAR_SLOTS")
            },
            abstract = cls.type.isAbstract
        )
    }

private fun ExpectedScalarLookup.toComparisonLookup(
    requiredKeysByOwner: Map<String, Set<String>>?,
): ExpectedStoredScalarLookup {
    // An inherited property has one native set of flags. Requirements from a descendant alias
    // or index apply to logical writes in that subtree, not to the storage owner and siblings.
    val physical = if (requiredKeysByOwner != null && owner != null) {
        val registration = candidates.first { it.slot.host == owner.declaringClass }
        registration.declaration.requirement == REQUIRED ||
            registration.slot.key in requiredKeysByOwner.getValue(owner.declaringClass)
    } else null
    return ExpectedStoredScalarLookup(
        slot = owner?.let { MigrationSlot(it.declaringClass, it.databaseName) },
        type = owner?.type,
        selected = selected?.toRegistration(),
        candidates = candidates.map { it.toRegistration() },
        mandatory = provedFlag(physical ?: requirements.mandatory),
        notNull = provedFlag(physical ?: requirements.nonNull),
        indexInputs = requirements.indexInputs,
        conditionalRequiredCandidate = requirements.conditionalRequiredCandidate,
        gaps = gaps.map { it.name }.toSet()
    )
}

// Explicit requirements survive incomplete context. Missing evidence cannot prove that a flag is false.
private fun ExpectedScalarLookup.provedFlag(required: Boolean): Boolean? =
    if (required || gaps.isEmpty()) required else null

private fun VisibleScalar.toRegistration() =
    ScalarRegistration(slot.host, slot.key, declaration.expectedYouTrackDbScalarLimits())
