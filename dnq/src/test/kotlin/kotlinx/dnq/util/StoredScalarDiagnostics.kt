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
import jetbrains.exodus.query.metadata.StoredScalarComparison
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.compareYouTrackDbStoredScalars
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
