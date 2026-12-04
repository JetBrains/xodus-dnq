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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader.*

internal data class MigrationSlot(val owner: String, val name: String)

internal data class MigrationShape(val type: PropertyType, val mandatory: Boolean, val notNull: Boolean)
internal data class MigrationProperty(
    val origin: DeclarationPropertyId,
    val storageName: String,
    val installedOwner: String?,
    val effective: Map<String, MigrationShape>
)

internal enum class OwnershipField { OWNER, TYPE, MANDATORY, NOT_NULL, DECLARATION }

/** On a resolved check, DECLARATION means the context has no effective declaration. */
internal data class OwnershipCheck(
    val origin: DeclarationPropertyId,
    val context: String,
    val storageName: String,
    val expectedOwner: String?,
    val expected: MigrationShape,
    val observed: Property?,
    val differences: Set<OwnershipField>,
    val unresolved: String? = null
)
internal data class OwnershipConflict(val slot: MigrationSlot, val requirements: List<OwnershipCheck>)

internal enum class PresenceState { PRESENT, ABSENT, UNRESOLVED }
internal data class PresenceWitness(val concrete: String, val physical: Physical, val member: Member)
internal data class RawPresence(
    val state: PresenceState,
    val witnesses: List<PresenceWitness>,
    val coverage: Coverage,
    val scopeAgrees: Boolean
)

internal enum class IdentityState { UNIQUE, DUPLICATE, UNRESOLVED }
internal data class LocalPair(val classId: Long, val localId: Long)
internal data class RowClaim(val concrete: String, val physical: Physical, val localId: Claim)
internal data class IdentityDiagnostics(
    val classes: IdentityState,
    val pairs: IdentityState,
    val classClaims: Map<String, Claim>,
    val duplicateClasses: Map<Long, List<String>>,
    val duplicatePairs: Map<LocalPair, List<RowClaim>>,
    val unresolvedRows: List<RowClaim>,
    val classCoverage: Coverage,
    val rowCoverage: Coverage
)

internal data class MigrationDiagnostics(
    val rosterDifferences: Set<String>,
    val ownership: List<OwnershipCheck>,
    val conflicts: List<OwnershipConflict>,
    val presence: Map<Request, RawPresence>,
    val identity: IdentityDiagnostics
)

internal data class YouTrackDbMigrationComparison(
    val bounded: YouTrackDbSchemaComparison,
    val diagnostics: MigrationDiagnostics
)

/**
 * Borrows the active transaction under all five caller preconditions in
 * [YouTrackDbMigrationEvidenceReader], including exclusive application access.
 * Recovery callers supply a separate fresh read-only transaction.
 */
internal fun compareYouTrackDbMigration(
    session: DatabaseSessionEmbedded,
    desired: Map<String, YouTrackDbClassTarget>,
    ownership: List<MigrationProperty>,
    readEvidence: (DatabaseSessionEmbedded, Set<Request>) -> Evidence = YouTrackDbMigrationEvidenceReader()::read
): YouTrackDbMigrationComparison {
    val bounded = compareYouTrackDbSchema(desired, session.youTrackDbStoredSchema())
    val evidence = readEvidence(session, requests(ownership))
    return YouTrackDbMigrationComparison(bounded, migrationDiagnostics(bounded.actual, ownership, evidence))
}

private fun requests(properties: List<MigrationProperty>): Set<Request> =
    properties.mapNotNullTo(linkedSetOf()) { p -> p.installedOwner?.let { Request(it, p.storageName) } }

internal fun migrationDiagnostics(
    snapshot: YouTrackDbStoredSchema, properties: List<MigrationProperty>, evidence: Evidence
): MigrationDiagnostics {
    val views = SchemaViews(snapshot.classes, evidence.classes, evidence.fields)
    val checks = properties.flatMap { property ->
        property.effective.map { (context, expected) -> views.ownership(property, context, expected) }
    }
    val conflicts = checks.mapNotNull { check ->
        check.observed?.takeIf { check.unresolved == null }?.let { MigrationSlot(it.owner, check.storageName) to check }
    }.groupBy({ it.first }, { it.second }).mapNotNull { (slot, requirements) ->
        if (requirements.map { it.expected }.distinct().size > 1) OwnershipConflict(slot, requirements) else null
    }
    val attributed = attributedRows(evidence)
    val presence = requests(properties).associateWith { request ->
        val scope = views.agreedScope(request)
        val witnesses = attributed.mapNotNull { row ->
            row.members[request]?.takeIf {
                it.witnessed || it.state == Membership.PRESENT_NULL || it.state == Membership.PRESENT_VALUE
            }?.let { PresenceWitness(row.concrete, row.physical, it) }
        }
        val field = evidence.fields[request] ?: Coverage(listOf(Failure("No field coverage: $request")))
        val coverage = Coverage(field.failures + scope.orEmpty().filterNot {
            evidence.classes[it]?.application == true && it in evidence.extents
        }.map { Failure("No application extent coverage: $it") })
        val state = when {
            witnesses.any { views.sameContext(it.concrete, request.name) } -> PresenceState.PRESENT
            scope != null && coverage.complete -> PresenceState.ABSENT
            else -> PresenceState.UNRESOLVED
        }
        RawPresence(state, witnesses, coverage, scope != null)
    }
    return MigrationDiagnostics(views.differences(), checks, conflicts, presence, identity(views, evidence, attributed))
}

private fun Property.shape() = MigrationShape(type, mandatory, notNull)
private fun YouTrackDbStoredProperty.fact() = Property(name, owner, type, mandatory, notNull)

private class SchemaViews(
    val snapshot: Map<String, YouTrackDbStoredClass>, val live: Map<String, ClassFact>,
    private val fields: Map<Request, Coverage>
) {
    fun sameClass(name: String): Boolean {
        val before = snapshot[name] ?: return false
        val after = live[name] ?: return false
        return before.superClasses == after.parents && before.ancestors.toSet() == after.ancestors.toSet() &&
            (before.classification.kind == StoredSchemaKind.APPLICATION) == after.application
    }

    private fun sameProperty(name: String, field: String): Boolean {
        val before = snapshot.getValue(name)
        val after = live.getValue(name)
        return listOfNotNull(before.declaredProperties[field]?.fact()) == after.declared.filter { it.name == field } &&
            listOfNotNull(before.effectiveProperties[field]?.fact()) == after.effective.filter { it.name == field }
    }

    fun differences(): Set<String> = (snapshot.keys + live.keys).filterTo(linkedSetOf()) { name ->
        if (!sameClass(name)) true else {
            val before = snapshot.getValue(name)
            val after = live.getValue(name)
            val names = before.declaredProperties.keys + before.effectiveProperties.keys +
                after.declared.map { it.name } + after.effective.map { it.name }
            names.any { !sameProperty(name, it) }
        }
    }

    fun sameContext(name: String, field: String): Boolean =
        sameClass(name) && sameProperty(name, field)

    fun agreedScope(request: Request): Set<String>? {
        val (owner, field) = request
        val before = snapshot.values.filter { it.name == owner || owner in it.ancestors }.map { it.name }.toSet()
        val after = live.values.filter { it.name == owner || owner in it.ancestors }.map { it.name }.toSet()
        return before.takeIf { owner in it && it == after && it.all { name -> sameContext(name, field) } }
    }

    private fun installedSlotAgrees(owner: String, name: String): Boolean {
        // A retained class fact includes both property lists, even when a different class failed inventory.
        if (owner in snapshot || owner in live) return sameContext(owner, name)
        // Only a completed live inventory can report an unknown owner for this request.
        return fields[Request(owner, name)]?.failures?.contains(Failure("Unknown owner: $owner")) == true
    }

    fun ownership(p: MigrationProperty, context: String, expected: MigrationShape): OwnershipCheck {
        val name = p.storageName
        val observed = live[context]?.effective?.singleOrNull { it.name == name }
        val unresolved = when {
            p.installedOwner == null -> "Unknown installed owner"
            !sameContext(context, name) -> "Context roster unavailable or disagrees"
            observed != null && !sameContext(observed.owner, name) -> "Declaring roster unavailable or disagrees"
            observed != null && live.getValue(observed.owner).declared.count { it == observed } != 1 -> "Ambiguous declaration"
            !installedSlotAgrees(p.installedOwner, name) -> "Installed slot roster unavailable or disagrees"
            else -> null
        }
        val differences = when {
            unresolved != null -> emptySet()
            observed == null -> setOf(OwnershipField.DECLARATION)
            else -> buildSet {
                if (p.installedOwner != observed.owner) add(OwnershipField.OWNER)
                if (expected.type != observed.type) add(OwnershipField.TYPE)
                if (expected.mandatory != observed.mandatory) add(OwnershipField.MANDATORY)
                if (expected.notNull != observed.notNull) add(OwnershipField.NOT_NULL)
            }
        }
        return OwnershipCheck(p.origin, context, name, p.installedOwner, expected, observed, differences, unresolved)
    }

    fun applicationRostersAgree(): Boolean = snapshot.values.filter {
        it.classification.kind == StoredSchemaKind.APPLICATION
    }.map { it.name }.toSet() == live.values.filter { it.application }.map { it.name }.toSet() &&
        live.values.filter { it.application }.all { sameClass(it.name) }

    fun pairContextAgrees(name: String) = sameContext(name, LOCAL_ENTITY_ID_PROPERTY_NAME)
}

private fun attributedRows(evidence: Evidence): List<Row> {
    val owners = evidence.classes.values.filter { it.application }.flatMap { c ->
        c.collections.map { it to c.name }
    }.groupBy({ it.first }, { it.second })
    val failures = evidence.rowIdentity.failures.mapTo(hashSetOf()) { it.operation }
    // The reader can retain a row after recording a per-witness attribution failure.
    // Match the full operation to quarantine that witness, not unrelated valid rows.
    return evidence.rows.filter { row ->
        owners[row.physical.collection]?.singleOrNull() == row.concrete &&
            "Uncertain collection owner: ${row.physical.collection}" !in failures &&
            "Uncertain row attribution: ${row.physical}" !in failures
    }.distinctBy { it.physical }
}

private fun Claim?.validId(): Long? = this?.takeIf { it.kind == ClaimKind.VALUE }?.number

private fun identity(views: SchemaViews, evidence: Evidence, attributed: List<Row>): IdentityDiagnostics {
    val claims = evidence.classes.values.filter { it.application }.associate { it.name to checkNotNull(it.classId) }
    val classGroups = claims.entries.mapNotNull { (name, claim) ->
        claim.validId()?.takeIf { views.sameClass(name) }?.let { it to name }
    }.groupBy({ it.first }, { it.second })
    val byPhysical = attributed.associateBy { it.physical }
    val unresolved = mutableListOf<RowClaim>()
    val pairGroups = evidence.rows.distinctBy { it.physical }.mapNotNull { row ->
        val witness = RowClaim(row.concrete, row.physical, row.localId)
        val classId = claims[row.concrete].validId()
        val localId = row.localId.validId()
        if (byPhysical[row.physical] != row || !views.pairContextAgrees(row.concrete) ||
            classId == null || localId == null
        ) {
            unresolved += witness
            null
        } else LocalPair(classId, localId) to witness
    }.groupBy({ it.first }, { it.second })
    val duplicateClasses = classGroups.filterValues { it.size > 1 }
    val duplicatePairs = pairGroups.filterValues { it.size > 1 }
    val classComplete = evidence.classIdentity.complete && views.applicationRostersAgree()
    val pairComplete = classComplete && evidence.rowIdentity.complete && unresolved.isEmpty() &&
        claims.keys.all { views.pairContextAgrees(it) }
    fun status(duplicate: Boolean, complete: Boolean) = when {
        duplicate -> IdentityState.DUPLICATE
        complete -> IdentityState.UNIQUE
        else -> IdentityState.UNRESOLVED
    }
    return IdentityDiagnostics(status(duplicateClasses.isNotEmpty(), classComplete),
        status(duplicatePairs.isNotEmpty(), pairComplete), claims, duplicateClasses, duplicatePairs, unresolved,
        evidence.classIdentity, evidence.rowIdentity)
}
