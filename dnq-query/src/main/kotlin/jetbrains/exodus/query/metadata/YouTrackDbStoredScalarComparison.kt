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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup

internal data class MigrationSlot(val owner: String, val name: String)

internal enum class PresenceState { PRESENT, ABSENT, UNRESOLVED }

internal data class ScalarRegistration(val host: String, val key: String, val limits: YouTrackDbExpectedScalarLimits)

/** A null expected fact is unknown. A reduced endpoint can separately prove that no bound is set. */
internal data class ExpectedStoredScalarLookup(
    val slot: MigrationSlot?, val type: EngineType?,
    val selected: ScalarRegistration?, val candidates: List<ScalarRegistration>,
    val mandatory: Boolean?, val notNull: Boolean?, val indexInputs: List<IndexDeclaration> = emptyList(),
    val conditionalRequiredCandidate: Boolean = false, val gaps: Set<String> = emptySet()
)

internal data class ExpectedStoredScalarClass(
    val parents: List<String>, val ancestors: List<String>, val lookups: Map<String, ExpectedStoredScalarLookup>,
    val gaps: Set<String> = emptySet(), val abstract: Boolean = false
)

internal enum class ScalarFacet { INSTALLED_SLOT, EFFECTIVE_LOOKUP, OWNER, LOCAL, TYPE, LOWER, UPPER, MANDATORY, NOT_NULL }

internal enum class ScalarCoverageGap {
    EXPECTED_CLASS, STORED_CLASS, MODELED_ANCESTRY, EXPECTED_LOOKUP, DECLARATION_ROSTER, EFFECTIVE_LOOKUP, UNMODELED_SHADOW
}

internal data class ScalarEndpointObservation(val raw: String?, val value: Long?, val unresolved: Boolean)

internal data class StoredScalarFinding(
    val context: String, val name: String, val expected: ExpectedStoredScalarLookup, val lookup: Lookup?,
    val installed: PresenceState,
    val lower: ScalarEndpointObservation?, val upper: ScalarEndpointObservation?,
    val differences: Set<ScalarFacet>, val unresolved: Set<ScalarFacet>,
    val coverage: Map<String, Set<ScalarCoverageGap>>
) {
    val agrees get() = differences.isEmpty() && unresolved.isEmpty() && coverage.isEmpty()
}

internal data class StoredScalarConflict(
    val facets: Set<ScalarFacet>, val first: StoredScalarFinding, val second: StoredScalarFinding
)

internal data class StoredScalarComparison(
    val findings: List<StoredScalarFinding>,
    val classGaps: Map<String, Set<ScalarCoverageGap>>,
    val expectedSlotConflicts: Map<MigrationSlot, List<StoredScalarConflict>>,
    val collapsedSlots: Map<MigrationSlot, List<StoredScalarFinding>>,
    val expected: Map<String, ExpectedStoredScalarClass>, val stored: YouTrackDbStoredScalarSchema
) {
    val agrees get() = classGaps.isEmpty() && expectedSlotConflicts.isEmpty() &&
        collapsedSlots.isEmpty() && findings.all { it.agrees }
}

internal fun compareYouTrackDbStoredScalars(
    expected: Map<String, ExpectedStoredScalarClass>, stored: YouTrackDbStoredScalarSchema
): StoredScalarComparison = ScalarRosters(expected, stored).compare()

private class ScalarRosters(
    private val expected: Map<String, ExpectedStoredScalarClass>, private val stored: YouTrackDbStoredScalarSchema
) {
    private val actual = stored.classes.groupBy { it.name }
    private val expectedAncestry = expected.mapValues { (_, cls) -> cls.parents + cls.ancestors }
    private val actualAncestry = actual.mapValues { (_, entries) -> entries.flatMap { it.parents + it.ancestors } }
    private val expectedClaims = expectedAncestry.mapValues { ancestry(it.value, expectedAncestry::get) }
    private val actualClaims = actualAncestry.mapValues { ancestry(it.value, actualAncestry::get) }
    private val declarationsByOwner = actual.mapValues { (_, entries) -> entries.singleOrNull()?.declared?.groupBy { it.name } }
    // Preserve roster order and use both kinds of links so disputed descendants are not lost.
    private val descendants = buildMap<String, MutableList<String>> {
        for (name in expected.keys + actual.keys) {
            val model = expectedClaims[name].orEmpty()
            for (root in model) getOrPut(root) { arrayListOf() }.add(name)
            for (root in actualClaims[name].orEmpty()) {
                if (root !in model) getOrPut(root) { arrayListOf() }.add(name)
            }
        }
    }

    private fun actualClass(name: String) = actual[name]?.singleOrNull()

    private fun ancestry(start: List<String>, links: (String) -> List<String>?): Set<String> = buildSet {
        val pending = ArrayDeque(start)
        while (pending.isNotEmpty()) {
            val name = pending.removeFirst()
            if (add(name)) pending.addAll(links(name).orEmpty())
        }
    }

    private fun consistent(
        names: Set<String>, parents: (String) -> List<String>?, reported: (String) -> List<String>?
    ): Set<String> {
        val closures = names.associateWith { ancestry(parents(it).orEmpty(), parents) }
        val clean = names.filterTo(hashSetOf()) { name ->
            val reachable = closures.getValue(name)
            parents(name) != null && name !in reachable && reachable == reported(name)?.toSet()
        }
        return clean.filterTo(hashSetOf()) { closures.getValue(it).all(clean::contains) }
    }

    private val completeExpected = consistent(expected.keys, { expected[it]?.parents }, { expected[it]?.ancestors })
    private val completeActual = consistent(actual.keys, { actualClass(it)?.parents }, { actualClass(it)?.ancestors })

    private fun classGaps(name: String): Set<ScalarCoverageGap> = buildSet {
        val model = expected[name]
        if (model != null && (name !in completeExpected || model.gaps.isNotEmpty())) add(ScalarCoverageGap.EXPECTED_CLASS)
        if (name !in completeActual) add(ScalarCoverageGap.STORED_CLASS)
        val native = actualClass(name)
        if (model != null && native != null && model.ancestors.toSet() != native.ancestors.filter { it in expected }.toSet()) {
            add(ScalarCoverageGap.MODELED_ANCESTRY)
        }
    }

    private fun declarations(slot: MigrationSlot) = declarationsByOwner[slot.owner]?.let { it[slot.name].orEmpty() }

    private fun uniqueDeclaration(slot: MigrationSlot) = declarations(slot)?.singleOrNull()?.takeIf { it.owner == slot.owner }

    private val inheritedCoverage = hashMapOf<MigrationSlot, Map<String, Set<ScalarCoverageGap>>>()

    private fun coverageFor(context: String, key: String, slot: MigrationSlot?): Map<String, Set<ScalarCoverageGap>> {
        // A modeled descendant is already in its owner's scope. A foreign claim can add a
        // context outside that scope and must neither reuse nor populate the shared result.
        if (slot == null || slot.owner !in descendants ||
            (context != slot.owner && slot.owner !in expectedClaims.getValue(context))) {
            return coverage(context, key, slot)
        }
        return inheritedCoverage.getOrPut(slot) { coverage(slot.owner, key, slot) }
    }

    private fun coverage(context: String, key: String, slot: MigrationSlot?): Map<String, Set<ScalarCoverageGap>> {
        val root = slot?.owner ?: context
        val names = linkedSetOf(root, context).apply { addAll(descendants[root].orEmpty()) }
        // Ancestors contribute class evidence but need no lookup claim above the audited scope.
        val ancestors = buildSet {
            for (name in names) {
                addAll(expectedClaims[name].orEmpty())
                addAll(actualClaims[name].orEmpty())
            }
        }
        return (names + ancestors).associateWith { name -> buildSet {
            addAll(classGaps(name))
            if (name !in names) return@buildSet
            val model = expected[name]
            if ((name == root || name == context || model != null) && model?.lookups?.get(key)?.let {
                    it.slot?.name == key && it.selected != null && it.gaps.isEmpty()
                } != true) add(ScalarCoverageGap.EXPECTED_LOOKUP)
            val native = actualClass(name)
            val local = declarations(MigrationSlot(name, key))
            if (local == null || local.size > 1 || local.any { it.owner != name }) add(ScalarCoverageGap.DECLARATION_ROSTER)
            when (val lookup = native?.effective?.get(key)) {
                is Lookup.Found -> {
                    if (uniqueDeclaration(MigrationSlot(lookup.property.owner, key)) != lookup.property) {
                        add(ScalarCoverageGap.DECLARATION_ROSTER)
                    } else if (model == null && slot != null && lookup.property.owner != root) {
                        add(ScalarCoverageGap.UNMODELED_SHADOW)
                    }
                    if (!local.isNullOrEmpty() && local.singleOrNull() != lookup.property) add(ScalarCoverageGap.EFFECTIVE_LOOKUP)
                }
                Lookup.Absent -> if ((native?.ancestors.orEmpty() + name).any {
                    declarations(MigrationSlot(it, key))?.isEmpty() != true
                }) add(ScalarCoverageGap.EFFECTIVE_LOOKUP)
                else -> add(ScalarCoverageGap.EFFECTIVE_LOOKUP)
            }
            if (model == null && !local.isNullOrEmpty()) add(ScalarCoverageGap.UNMODELED_SHADOW)
        } }.filterValues { it.isNotEmpty() }
    }

    private fun finding(
        context: String, name: String, target: ExpectedStoredScalarLookup, slot: MigrationSlot?
    ): StoredScalarFinding {
        val coverage = coverageFor(context, name, slot)
        // Unmodelled shadows block agreement but do not invalidate a complete native inventory.
        val complete = coverage.values.all { it.all { gap -> gap == ScalarCoverageGap.UNMODELED_SHADOW } }
        val installed = when {
            slot == null -> PresenceState.UNRESOLVED
            uniqueDeclaration(slot) != null -> PresenceState.PRESENT
            complete && declarations(slot)?.isEmpty() == true -> PresenceState.ABSENT
            else -> PresenceState.UNRESOLVED
        }
        // A corroborated lookup proves facts about this definition, even when scope coverage has gaps.
        val lookup = actualClass(context)?.effective?.get(name)
        val property = (lookup as? Lookup.Found)?.property
        val limits = target.selected?.limits
        val width = property?.type?.takeIf { it == target.type }
            ?.let { limits?.declaration?.supportedYouTrackDbScalarWidth(it) }
        val min = property?.min?.toLongOrNull()
        val max = property?.max?.toLongOrNull()
        val inverted = width != null && min != null && max != null && min > max
        fun endpoint(raw: String?, parsed: Long?) = ScalarEndpointObservation(
            raw, parsed?.takeIf { width != null && it in width },
            width == null || inverted || (raw != null && (parsed == null || parsed !in width))
        )
        val lower = property?.let { endpoint(it.min, min) }
        val upper = property?.let { endpoint(it.max, max) }
        val differences = linkedSetOf<ScalarFacet>()
        val unresolved = linkedSetOf<ScalarFacet>()
        fun compare(facet: ScalarFacet, expected: Any?, observed: Any?, known: Boolean = expected != null && observed != null) {
            if (!known) unresolved += facet else if (expected != observed) differences += facet
        }
        fun compareEndpoint(
            facet: ScalarFacet, expected: ExpectedScalarEndpoint?, observed: ScalarEndpointObservation?,
            unset: Long?, weaker: (Long, Long) -> Boolean
        ) {
            compare(facet, expected?.candidate, observed?.value, expected?.unresolved == false && observed?.unresolved == false)
            // A valid contribution can prove drift even when the exact expected bound is unknown.
            val candidate = expected?.candidate
            val stored = observed?.value ?: unset
            if (expected?.unresolved == true && observed?.unresolved == false &&
                candidate != null && width != null && candidate in width && stored != null && weaker(stored, candidate)
            ) differences += facet
        }
        compare(ScalarFacet.INSTALLED_SLOT, PresenceState.PRESENT, installed, installed != PresenceState.UNRESOLVED)
        compare(ScalarFacet.EFFECTIVE_LOOKUP, true, property != null, property != null || (lookup == Lookup.Absent && complete))
        if (property != null) {
            compare(ScalarFacet.OWNER, slot?.owner, property.owner)
            compare(ScalarFacet.LOCAL, slot?.let { it.owner == context }, property.owner == context)
            compare(ScalarFacet.TYPE, target.type, property.type)
            compare(ScalarFacet.MANDATORY, target.mandatory, property.mandatory)
            compare(ScalarFacet.NOT_NULL, target.notNull, property.notNull)
            compareEndpoint(ScalarFacet.LOWER, limits?.lower, lower, width?.first) { stored, candidate -> stored < candidate }
            compareEndpoint(ScalarFacet.UPPER, limits?.upper, upper, width?.last) { stored, candidate -> stored > candidate }
        }
        return StoredScalarFinding(context, name, target, lookup, installed, lower, upper, differences, unresolved, coverage)
    }

    fun compare(): StoredScalarComparison {
        val claims = expected.flatMap { (context, cls) -> cls.lookups.map { (name, target) ->
            val slot = target.slot?.takeIf { it.name == name }
            slot to finding(context, name, target, slot)
        } }
        val findings = claims.map { it.second }
        val valid = claims.mapNotNull { (slot, finding) -> slot?.let { it to finding } }
        val shared = valid.groupBy({ it.first }, { it.second }).mapValues { (_, group) ->
            conflicts(group)
        }.filterValues { it.isNotEmpty() }
        // The reader proves native identity. Group by slot only when the roster has one declaration at that slot.
        val collapsed = valid.mapNotNull { claim ->
            val property = (claim.second.lookup as? Lookup.Found)?.property ?: return@mapNotNull null
            val slot = MigrationSlot(property.owner, property.name)
            slot.takeIf { uniqueDeclaration(it) == property }?.let { it to claim }
        }.groupBy({ it.first }, { it.second })
            .filterValues { group -> group.map { it.first }.distinct().size > 1 }
            .mapValues { (_, group) -> group.map { it.second } }
        return StoredScalarComparison(findings, expected.keys.associateWith(::classGaps).filterValues { it.isNotEmpty() },
            shared, collapsed, expected, stored)
    }
}

private fun conflicts(group: List<StoredScalarFinding>): List<StoredScalarConflict> {
    if (group.size < 2) return emptyList()
    val first = group.first().expected
    val limits = first.selected?.limits
    // Equal physical claims cannot conflict, regardless of registration or index provenance.
    // Pairwise compatibility alone is not transitive when a claim has unknown facets.
    if (group.all {
            val other = it.expected
            val bounds = other.selected?.limits
            first.type == other.type && first.mandatory == other.mandatory && first.notNull == other.notNull &&
                limits?.lower == bounds?.lower && limits?.upper == bounds?.upper
        }) return emptyList()

    return buildList {
        for (i in group.indices) for (j in i + 1 until group.size) {
            conflict(group[i], group[j])?.let(::add)
        }
    }
}

private fun conflict(first: StoredScalarFinding, second: StoredScalarFinding): StoredScalarConflict? {
    val a = first.expected
    val b = second.expected
    val left = a.selected?.limits
    val right = b.selected?.limits
    val width = a.type?.takeIf { it == b.type }?.let { type ->
        left?.declaration?.supportedYouTrackDbScalarWidth(type)
            ?.takeIf { right?.declaration?.supportedYouTrackDbScalarWidth(type) == it }
    }
    val facets = buildSet {
        if (a.type != null && b.type != null && a.type != b.type) add(ScalarFacet.TYPE)
        if (a.mandatory != null && b.mandatory != null && a.mandatory != b.mandatory) add(ScalarFacet.MANDATORY)
        if (a.notNull != null && b.notNull != null && a.notNull != b.notNull) add(ScalarFacet.NOT_NULL)
        if (width != null) {
            fun check(
                facet: ScalarFacet, x: ExpectedScalarEndpoint?, y: ExpectedScalarEndpoint?,
                unset: Long, weaker: (Long, Long) -> Boolean
            ) {
                if (x == null || y == null) return
                // A stricter contribution rules out the exact endpoint without resolving the partial endpoint.
                fun provesWeaker(exact: ExpectedScalarEndpoint, partial: ExpectedScalarEndpoint): Boolean {
                    val candidate = partial.candidate ?: return false
                    return candidate in width && weaker(exact.candidate ?: unset, candidate)
                }
                val differs = when {
                    !x.unresolved && !y.unresolved -> x.candidate != y.candidate
                    !x.unresolved -> provesWeaker(x, y)
                    !y.unresolved -> provesWeaker(y, x)
                    else -> false
                }
                if (differs) add(facet)
            }
            check(ScalarFacet.LOWER, left?.lower, right?.lower, width.first) { exact, candidate -> exact < candidate }
            check(ScalarFacet.UPPER, left?.upper, right?.upper, width.last) { exact, candidate -> exact > candidate }
        }
    }
    return facets.takeIf { it.isNotEmpty() }?.let { StoredScalarConflict(it, first, second) }
}
