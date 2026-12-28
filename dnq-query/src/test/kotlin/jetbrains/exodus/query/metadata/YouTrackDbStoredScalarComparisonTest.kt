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
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.ClassFact
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Property
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTrackDbStoredScalarComparisonTest {
    @Test
    fun `compares own and inherited rules without joining namesakes or changing provenance`() {
        val root = rule("Source", "Parent", "Parent", range(1, 25), range(5, 20))
        val child = rule("ChildSource", "Child", "Parent", range(5, 20))
        val index = IndexDeclaration("Other", listOf(IndexFieldDeclaration("score", true)))
        val expected = mapOf("Parent" to model(root, abstract = true), "Child" to model(child, "Parent"),
            "Other" to model(rule("Other", "Other", "Other", range(9, 18)).copy(indexInputs = listOf(index))))
        val parent = Property("Parent", "score", EngineType.INTEGER, "+05", "020", false, false)
        val other = Property("Other", "score", EngineType.INTEGER, "9", "18", false, false)
        val actual = arrayOf(native("Parent", parent, abstract = true), native("Child", parent, "Parent"), native("Other", other))
        val result = compare(expected, *actual)
        assertTrue(result.agrees)
        assertEquals(ScalarEndpointObservation("+05", 5, false), result.findings.first().lower)
        assertEquals(listOf(range(1, 25), range(5, 20)), root.selected!!.limits.declaration.constraints)
        assertEquals(DeclarationPropertyId("ChildSource", "value"), child.selected!!.limits.declaration.property)
        assertEquals("Child" to "registrationKey", child.selected.host to child.selected.key)
        assertSame(child.selected, result.findings[1].expected.candidates.single())
        assertEquals(listOf(index), result.findings.last().expected.indexInputs)
    }

    @Test
    fun `equal bounds do not hide a local shadow and lookup does not prove installation`() {
        val expected = mapOf("Parent" to model(rule("Parent", "Parent", "Parent")),
            "Child" to model(rule("Child", "Child", "Parent"), "Parent"))
        val parent = Property("Parent", "score", EngineType.INTEGER, null, null, false, false)
        val shadow = Property("Child", "score", EngineType.INTEGER, null, null, false, false)
        val facts = arrayOf(native("Parent", parent), native("Child", shadow, "Parent"))
        val result = compare(expected, *facts)
        assertEquals(setOf(ScalarFacet.OWNER, ScalarFacet.LOCAL), result.findings.last().differences)
        assertEquals(PresenceState.PRESENT, result.findings.last().installed)

        val local = expected + ("Child" to model(rule("Child", "Child", "Child"), "Parent"))
        val inherited = compare(local, native("Parent", parent), native("Child", parent, "Parent"))
        assertEquals(setOf(ScalarFacet.INSTALLED_SLOT, ScalarFacet.OWNER, ScalarFacet.LOCAL), inherited.findings.last().differences)
        assertEquals(PresenceState.ABSENT, inherited.findings.last().installed)
        assertEquals(setOf("Parent", "Child"), inherited.collapsedSlots.getValue(MigrationSlot("Parent", "score"))
            .map { it.context }.toSet())
        assertTrue(inherited.expectedSlotConflicts.isEmpty())
    }

    @Test
    fun `proves missing properties only with complete modeled and descendant coverage`() {
        val expected = mapOf("Root" to model(rule("Root", "Root", "Root")),
            "Abstract" to model(rule("Root", "Root", "Root"), "Root", abstract = true),
            "Empty" to ExpectedStoredScalarClass(emptyList(), emptyList(), emptyMap(), abstract = true))
        val root = absent("Root")
        val abstract = absent("Abstract", "Root").copy(abstract = true)
        val empty = native("Empty", null, abstract = true)
        val live = absent("Live", "Root")
        val missing = compare(expected, root, abstract, empty, live)
        assertEquals(setOf(ScalarFacet.EFFECTIVE_LOOKUP, ScalarFacet.INSTALLED_SLOT), missing.findings.first().differences)
        assertNull(missing.findings.first().lower)
        assertTrue(missing.classGaps.isEmpty())

        val incomplete = compare(expected, root, abstract, live.copy(effective = emptyMap()))
        assertEquals(setOf(ScalarCoverageGap.EFFECTIVE_LOOKUP), incomplete.findings.first().coverage["Live"])
        assertEquals(setOf(ScalarCoverageGap.STORED_CLASS), incomplete.classGaps["Empty"])
        assertEquals(PresenceState.UNRESOLVED, incomplete.findings.first().installed)
        assertTrue(incomplete.findings.first().differences.isEmpty())
        assertFalse(incomplete.agrees)
    }

    @Test
    fun `proves local absence only when relevant ancestor classes agree`() {
        val expected = mapOf(
            "A" to ExpectedStoredScalarClass(emptyList(), emptyList(), emptyMap()),
            "B" to ExpectedStoredScalarClass(listOf("A"), listOf("A"), emptyMap()),
            "C" to model(rule("C", "C", "C"), "B").copy(ancestors = listOf("B", "A"))
        )
        val reversed = compare(expected, native("A", null, "B"), native("B", null),
            absent("C", "A").copy(ancestors = listOf("A", "B")))
        val finding = reversed.findings.single()
        assertEquals(PresenceState.UNRESOLVED, finding.installed)
        assertEquals(setOf(ScalarFacet.INSTALLED_SLOT, ScalarFacet.EFFECTIVE_LOOKUP), finding.unresolved)
        assertTrue(finding.differences.isEmpty())
        assertEquals(mapOf("A" to setOf(ScalarCoverageGap.MODELED_ANCESTRY),
            "B" to setOf(ScalarCoverageGap.MODELED_ANCESTRY)), finding.coverage)

        val aligned = compare(expected, native("A", null), native("B", null, "A"),
            absent("C", "B").copy(ancestors = listOf("B", "A")))
        val missing = aligned.findings.single()
        assertTrue(missing.coverage.isEmpty())
        assertTrue(missing.unresolved.isEmpty())
        assertEquals(PresenceState.ABSENT, missing.installed)
        assertEquals(setOf(ScalarFacet.INSTALLED_SLOT, ScalarFacet.EFFECTIVE_LOOKUP), missing.differences)
    }

    @Test
    fun `keeps known drift and conflicts when a descendant has contradictory ancestry or lookups`() {
        val parent = rule("Parent", "Parent", "Parent", range(5, 10))
        val child = rule("Child", "Child", "Parent", range(7, 10))
        val expected = mapOf("Parent" to model(parent), "Child" to model(child, "Parent"))
        val stored = Property("Parent", "score", EngineType.INTEGER, "6", "10", true, false)
        val shadow = Property("Child", "score", EngineType.INTEGER, "6", "10", true, false)
        val lookup = native("Child", stored, "Parent")
        for (fact in listOf(lookup.copy(ancestors = emptyList()), lookup.copy(declared = listOf(shadow)))) {
            val result = compare(expected, native("Parent", stored), fact)
            assertFalse(result.agrees)
            assertTrue(result.findings.all { "Child" in it.coverage })
            assertEquals(PresenceState.PRESENT, result.findings.first().installed)
            assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.MANDATORY), result.findings.first().differences)
            val conflict = result.expectedSlotConflicts.getValue(MigrationSlot("Parent", "score")).single()
            assertEquals(setOf(ScalarFacet.LOWER), conflict.facets)
            assertSame(child, conflict.second.expected)
            assertTrue(result.collapsedSlots.isEmpty())
        }
    }

    @Test
    fun `covers live descendant declarations without auditing unrelated names or inventing a model lookup`() {
        val expected = mapOf("Root" to model(rule("Root", "Root", "Root")))
        val root = Property("Root", "score", EngineType.INTEGER, null, null, false, false)
        val shadow = Property("Live", "score", EngineType.INTEGER, null, null, false, false)
        val unrelated = Property("Other", "score", EngineType.INTEGER, "99", null, true, true)
        val outside = native("Other", unrelated)
        assertTrue(compare(expected, native("Root", root), native("Live", root, "Root"), outside).agrees)
        val result = compare(expected, native("Root", root), native("Live", shadow, "Root"), outside)
        assertEquals(mapOf("Live" to setOf(ScalarCoverageGap.UNMODELED_SHADOW)), result.findings.single().coverage)
        assertTrue(result.findings.single().differences.isEmpty())
        assertFalse(result.agrees)
    }

    @Test
    fun `covers a competing inherited lookup on an unmodeled descendant`() {
        val expected = mapOf("Root" to model(rule("Root", "Root", "Root", range(5))))
        val root = Property("Root", "score", EngineType.INTEGER, "5", null, false, false)
        val other = Property("Other", "score", EngineType.INTEGER, "9", null, false, false)
        val rootClass = native("Root", root)
        val otherClass = native("Other", other)
        val live = ClassFact("Live", listOf("Other", "Root"), listOf("Other", "Root"), false,
            emptyList(), mapOf("score" to Lookup.Found(other)))

        val result = compare(expected, rootClass, otherClass, live)
        val finding = result.findings.single()
        assertEquals(mapOf("Live" to setOf(ScalarCoverageGap.UNMODELED_SHADOW)), finding.coverage)
        assertEquals(Lookup.Found(root), finding.lookup)
        assertEquals(PresenceState.PRESENT, finding.installed)
        assertTrue(finding.differences.isEmpty())
        assertFalse(finding.agrees)
        assertFalse(result.agrees)
        assertEquals(Lookup.Found(other), result.stored.classes.single { it.name == "Live" }.effective["score"])

        val inherited = live.copy(parents = listOf("Root", "Other"), ancestors = listOf("Root", "Other"),
            effective = mapOf("score" to Lookup.Found(root)))
        assertTrue(compare(expected, rootClass, otherClass, inherited).agrees)
    }

    @Test
    fun `wrong slot name does not create an expected shared slot conflict`() {
        val slot = MigrationSlot("Root", "rank")
        val invalid = rule("Score", "Root", "Root").copy(slot = slot, mandatory = true)
        val rank = rule("Rank", "Root", "Root").copy(slot = slot)
        val expected = mapOf("Root" to model(invalid).copy(lookups = mapOf("score" to invalid, "rank" to rank)))
        val score = Property("Root", "score", EngineType.INTEGER, null, null, true, false)
        val storedRank = Property("Root", "rank", EngineType.INTEGER, null, null, false, false)
        val root = native("Root", score).copy(declared = listOf(score, storedRank),
            effective = mapOf("score" to Lookup.Found(score), "rank" to Lookup.Found(storedRank)))

        val result = compare(expected, root)
        val finding = result.findings.single { it.name == "score" }
        assertEquals(PresenceState.UNRESOLVED, finding.installed)
        assertEquals(setOf(ScalarCoverageGap.EXPECTED_LOOKUP), finding.coverage["Root"])
        assertSame(invalid, finding.expected)
        assertTrue(result.findings.single { it.name == "rank" }.agrees)
        assertTrue(result.expectedSlotConflicts.isEmpty())
    }

    @Test
    fun `wrong slot name does not create a collapsed slot`() {
        val parent = rule("Parent", "Parent", "Parent")
        val child = rule("Child", "Child", "Child")
        val invalid = child.copy(slot = MigrationSlot("Child", "rank"))
        val score = Property("Parent", "score", EngineType.INTEGER, null, null, false, false)
        val root = native("Parent", score)
        val inherited = native("Child", score, "Parent")
        val expected = mapOf("Parent" to model(parent), "Child" to model(invalid, "Parent"))

        val result = compare(expected, root, inherited)
        val finding = result.findings.single { it.context == "Child" }
        assertEquals(PresenceState.UNRESOLVED, finding.installed)
        assertEquals(setOf(ScalarCoverageGap.EXPECTED_LOOKUP), finding.coverage["Child"])
        assertEquals(Lookup.Found(score), finding.lookup)
        assertTrue(result.collapsedSlots.isEmpty())

        val incomplete = expected + ("Child" to model(child.copy(gaps = setOf("competing declarations")), "Parent"))
        val collapse = compare(incomplete, root, inherited).collapsedSlots.getValue(MigrationSlot("Parent", "score"))
        assertEquals(setOf("Parent", "Child"), collapse.map { it.context }.toSet())
    }

    @Test
    fun `reports class specific flag conflicts without making missing ancestry look complete`() {
        val parent = rule("Parent", "Parent", "Parent")
        val child = parent.copy(mandatory = true, indexInputs = listOf(
            IndexDeclaration("Child", listOf(IndexFieldDeclaration("score", true)))))
        val expected = mapOf("Parent" to model(parent), "Child" to model(child, "Parent").copy(ancestors = emptyList()))
        val stored = Property("Parent", "score", EngineType.INTEGER, null, null, false, false)
        val result = compare(expected, native("Parent", stored), native("Child", stored, "Parent"))
        assertTrue(ScalarCoverageGap.EXPECTED_CLASS in result.classGaps.getValue("Child"))
        assertFalse(result.findings.first().agrees)
        assertEquals(setOf(ScalarFacet.MANDATORY), result.findings.last().differences)
        assertEquals(setOf(ScalarFacet.MANDATORY),
            result.expectedSlotConflicts.getValue(MigrationSlot("Parent", "score")).single().facets)
    }

    @Test
    fun `unknown first claim cannot mask conflicting siblings on a shared slot`() {
        val root = rule("Root", "Root", "Root").copy(mandatory = null)
        val expected = mapOf("Root" to model(root),
            "Optional" to model(root.copy(mandatory = false), "Root"),
            "Required" to model(root.copy(mandatory = true), "Root"))
        val result = compare(expected, absent("Root"), absent("Optional", "Root"), absent("Required", "Root"))
        val conflict = result.expectedSlotConflicts.getValue(MigrationSlot("Root", "score")).single()
        assertEquals("Optional" to "Required", conflict.first.context to conflict.second.context)
        assertEquals(setOf(ScalarFacet.MANDATORY), conflict.facets)
    }

    @Test
    fun `unrelated claim never extends or borrows the shared coverage scope`() {
        val rule = rule("Root", "Root", "Root")
        val classes = mapOf("Foreign" to model(rule), "Child" to model(rule, "Root"), "Root" to model(rule))
        for (expected in listOf(classes, classes.entries.reversed().associate { it.toPair() })) {
            val result = compare(expected, absent("Root"), absent("Child", "Root"), native("Foreign", null))
            val findings = result.findings.associateBy { it.context }
            assertEquals(PresenceState.ABSENT, findings.getValue("Root").installed)
            assertEquals(PresenceState.ABSENT, findings.getValue("Child").installed)
            assertEquals(PresenceState.UNRESOLVED, findings.getValue("Foreign").installed)
            assertEquals(setOf(ScalarCoverageGap.EFFECTIVE_LOOKUP), findings.getValue("Foreign").coverage["Foreign"])
        }
    }

    @Test
    fun `reports a shared slot minimum conflict from a stricter known contribution`() {
        val opaque = range(7).copy(implementation = ConstraintImplementation.SUBCLASS)
        val child = rule("Child", "Child", "Parent", range(5, 10), opaque)
        assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(4, 10)), child, ScalarFacet.LOWER)
        assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(4, 10).copy(minValue = null)), child,
            ScalarFacet.LOWER)
        for (min in listOf(5L, 6L)) {
            assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(min, 10)), child)
        }
        assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(4, 10), opaque), child)
        val unset = rule("Parent", "Parent", "Parent", range(4, 10).copy(minValue = null))
        assertSharedSlotFacets(unset, rule("Child", "Child", "Parent", range(Int.MIN_VALUE.toLong(), 10), opaque))
        assertSharedSlotFacets(unset, rule("Child", "Child", "Parent", range(Int.MIN_VALUE.toLong(), 10)), ScalarFacet.LOWER)
    }

    @Test
    fun `reports a shared slot maximum conflict from a stricter known contribution`() {
        val opaque = range(4, 8).copy(implementation = ConstraintImplementation.SUBCLASS, minValue = null)
        val child = rule("Child", "Child", "Parent", range(4, 10), opaque)
        assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(4, 11)), child, ScalarFacet.UPPER)
        assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(4)), child, ScalarFacet.UPPER)
        for (max in listOf(10L, 9L)) {
            assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(4, max)), child)
        }
        assertSharedSlotFacets(rule("Parent", "Parent", "Parent", range(4, 11), opaque), child)
        val unset = rule("Parent", "Parent", "Parent", range(4))
        assertSharedSlotFacets(unset, rule("Child", "Child", "Parent", range(4, Int.MAX_VALUE.toLong()), opaque))
        assertSharedSlotFacets(unset, rule("Child", "Child", "Parent", range(4, Int.MAX_VALUE.toLong())), ScalarFacet.UPPER)
    }

    @Test
    fun `does not promote uncorroborated lookup or hide differences on unrelated branches`() {
        val foo = rule("Root", "Root", "Root")
        val bar = rule("Other", "Other", "Other").copy(gaps = setOf("competing declarations"))
        val root = Property("Root", "score", EngineType.INTEGER, null, null, false, true)
        val other = Property("Other", "score", EngineType.INTEGER, null, null, true, true)
        val expected = mapOf("Root" to model(foo), "Other" to model(bar))
        val unresolved = native("Other", other).copy(declared = listOf(other, other),
            effective = mapOf("score" to Lookup.Unresolved(other)))
        val result = compare(expected, native("Root", root), unresolved)
        assertTrue(result.findings.first().coverage.isEmpty())
        assertEquals(setOf(ScalarFacet.NOT_NULL), result.findings.first().differences)
        assertEquals(Lookup.Unresolved(other), result.findings.last().lookup)
        assertEquals(PresenceState.UNRESOLVED, result.findings.last().installed)
        assertTrue(result.findings.last().differences.isEmpty())
    }

    @Test
    fun `distinguishes missing and extra endpoints from malformed width overflow and inversion`() {
        val expected = rule("Root", "Root", "Root", range(5))
        val stored = Property("Root", "score", EngineType.INTEGER, null, "9", false, false)
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), findings(expected, stored).differences)
        for (raw in listOf("invalid", "-2147483649")) {
            val partial = findings(expected, stored.copy(min = raw))
            assertEquals(raw, partial.lower?.raw)
            assertEquals(setOf(ScalarFacet.LOWER), partial.unresolved)
            assertEquals(setOf(ScalarFacet.UPPER), partial.differences)
        }
        val inverted = findings(expected, stored.copy(min = "2147483648"))
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), inverted.unresolved)
        assertTrue(inverted.differences.isEmpty())

        val opaque = range(7).copy(implementation = ConstraintImplementation.SUBCLASS)
        val candidate = rule("Root", "Root", "Root", range(5, 10), opaque)
        val partial = findings(candidate, stored.copy(min = "5"))
        assertEquals(ExpectedScalarEndpoint(5, true), partial.expected.selected!!.limits.lower)
        assertEquals(setOf(ScalarFacet.LOWER), partial.unresolved)
        assertEquals(setOf(ScalarFacet.UPPER), partial.differences)
    }

    @Test
    fun `does not agree when only stored endpoints are unreadable`() {
        val expected = mapOf("Root" to model(rule("Root", "Root", "Root", range(5, 10))))
        val stored = Property("Root", "score", EngineType.INTEGER, "invalid", "10", false, false)
        for ((property, unresolved) in listOf(
            stored to setOf(ScalarFacet.LOWER),
            stored.copy(min = "11") to setOf(ScalarFacet.LOWER, ScalarFacet.UPPER)
        )) {
            val result = compare(expected, native("Root", property))
            val finding = result.findings.single()
            assertEquals(unresolved, finding.unresolved)
            assertTrue(finding.differences.isEmpty())
            assertTrue(finding.coverage.isEmpty())
            assertTrue(result.classGaps.isEmpty())
            assertFalse(finding.agrees)
            assertFalse(result.agrees)
        }
    }

    @Test
    fun `proves a weaker stored minimum without resolving the exact expected minimum`() {
        val opaque = range(7).copy(implementation = ConstraintImplementation.SUBCLASS)
        val expected = rule("Root", "Root", "Root", range(5, 10), opaque)
        val stored = Property("Root", "score", EngineType.INTEGER, "4", "10", false, false)
        for ((minimum, differences) in listOf(
            "4" to setOf(ScalarFacet.LOWER), null to setOf(ScalarFacet.LOWER),
            "5" to emptySet(), "6" to emptySet(), "invalid" to emptySet(), "-2147483649" to emptySet()
        )) {
            val finding = findings(expected, stored.copy(min = minimum))
            assertEquals("minimum: $minimum", differences, finding.differences)
            assertEquals(setOf(ScalarFacet.LOWER), finding.unresolved)
            assertEquals(minimum, finding.lower?.raw)
            assertFalse(finding.agrees)
        }
        val inverted = findings(expected, stored.copy(max = "3"))
        assertTrue(inverted.differences.isEmpty())
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), inverted.unresolved)
    }

    @Test
    fun `proves a weaker stored maximum without resolving the exact expected maximum`() {
        val opaque = range(5, 8).copy(implementation = ConstraintImplementation.SUBCLASS, minValue = null)
        val expected = rule("Root", "Root", "Root", range(5, 10), opaque)
        val stored = Property("Root", "score", EngineType.INTEGER, "5", "11", false, false)
        for ((maximum, differences) in listOf(
            "11" to setOf(ScalarFacet.UPPER), null to setOf(ScalarFacet.UPPER),
            "10" to emptySet(), "9" to emptySet(), "invalid" to emptySet(), "2147483648" to emptySet()
        )) {
            val finding = findings(expected, stored.copy(max = maximum))
            assertEquals("maximum: $maximum", differences, finding.differences)
            assertEquals(setOf(ScalarFacet.UPPER), finding.unresolved)
            assertEquals(maximum, finding.upper?.raw)
            assertFalse(finding.agrees)
        }
        val inverted = findings(expected, stored.copy(min = "12"))
        assertTrue(inverted.differences.isEmpty())
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), inverted.unresolved)
    }

    @Test
    fun `an unset endpoint is not weaker than an unresolved candidate at the width edge`() {
        val unknown = ConstraintDeclaration(ConstraintKind.CUSTOM, "opaque", ConstraintImplementation.SUBCLASS)
        val expected = rule("Root", "Root", "Root", range(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()), unknown)
        val stored = Property("Root", "score", EngineType.INTEGER, null, null, false, false)
        val finding = findings(expected, stored)
        assertTrue(finding.differences.isEmpty())
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), finding.unresolved)
        assertFalse(finding.agrees)
    }

    @Test
    fun `matching native types do not override the logical width`() {
        val rule = rule("Root", "Root", "Root", range(5, 10), logical = "Int", type = EngineType.LONG)
        val stored = Property("Root", "score", EngineType.LONG, "5", "10", false, false)
        val result = compare(mapOf("Root" to model(rule)), native("Root", stored))
        val finding = result.findings.single()
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), finding.unresolved)
        assertTrue(finding.differences.isEmpty())
        assertTrue(finding.coverage.isEmpty())
        assertFalse(finding.agrees)
        assertFalse(result.agrees)
    }

    @Test
    fun `compares exact integral widths and direct UTF-16 lengths only under compatible semantics`() {
        data class Edge(val type: EngineType, val logical: String, val min: Long, val rawMin: String)
        for ((type, logical, min, rawMin) in listOf(
            Edge(EngineType.BYTE, "Byte", -128, "-128"), Edge(EngineType.SHORT, "Short", -32768, "-32768"),
            Edge(EngineType.INTEGER, "Int", -2147483648, "-2147483648"),
            Edge(EngineType.LONG, "Long", Long.MIN_VALUE, "-9223372036854775808")
        )) {
            val target = rule("Root", "Root", "Root", range(min), logical = logical, type = type)
            assertTrue(findings(target, Property("Root", "score", type, rawMin, null, false, false)).agrees)
        }
        val length = ConstraintDeclaration(ConstraintKind.LENGTH, "jetbrains.exodus.entitystore.constraints.length",
            ConstraintImplementation.BUILT_IN, minLength = "😀".length, maxLength = Int.MAX_VALUE)
        val target = rule("Root", "Root", "Root", length, logical = "String", type = EngineType.STRING)
        val text = Property("Root", "score", EngineType.STRING, "2", "2147483647", false, false)
        assertTrue(findings(target, text).agrees)
        assertEquals(setOf(ScalarFacet.LOWER), findings(target, text.copy(min = "1")).differences)
        assertEquals(setOf(ScalarFacet.LOWER), findings(target, text.copy(min = "-1")).unresolved)
        val indirect = rule("Root", "Root", "Root", length, logical = "String", type = EngineType.STRING, kind = PropertyType.TEXT)
        val time = rule("Root", "Root", "Root", range(2), logical = "DateTime", type = EngineType.LONG)
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), findings(indirect, text).unresolved)
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), findings(time, text.copy(type = EngineType.LONG)).unresolved)
        val mismatch = findings(target.copy(notNull = true), text.copy(type = EngineType.INTEGER, mandatory = true))
        assertEquals(setOf(ScalarFacet.TYPE, ScalarFacet.MANDATORY, ScalarFacet.NOT_NULL), mismatch.differences)
        assertEquals(setOf(ScalarFacet.LOWER, ScalarFacet.UPPER), mismatch.unresolved)
    }

    private fun assertSharedSlotFacets(
        parent: ExpectedStoredScalarLookup, child: ExpectedStoredScalarLookup, vararg facets: ScalarFacet
    ) {
        // Unreadable stored endpoints cannot prove drift for either rule.
        val stored = Property("Parent", "score", EngineType.INTEGER, "invalid", "invalid", false, false)
        val parentEntry = "Parent" to model(parent)
        val childEntry = "Child" to model(child, "Parent")
        for (expected in listOf(mapOf(parentEntry, childEntry), mapOf(childEntry, parentEntry))) {
            val result = compare(expected, native("Parent", stored), native("Child", stored, "Parent"))
            assertTrue(result.findings.all { it.differences.isEmpty() })
            assertTrue(result.collapsedSlots.isEmpty())
            val slot = MigrationSlot("Parent", "score")
            val conflicts = if (facets.isEmpty()) emptyMap() else mapOf(slot to listOf(facets.toSet()))
            assertEquals("pair order: ${expected.keys}", conflicts,
                result.expectedSlotConflicts.mapValues { (_, entries) -> entries.map { it.facets } })
        }
    }

    private fun findings(target: ExpectedStoredScalarLookup, property: Property) =
        compare(mapOf("Root" to model(target)), native("Root", property)).findings.single()

    private fun compare(expected: Map<String, ExpectedStoredScalarClass>, vararg actual: ClassFact) =
        compareYouTrackDbStoredScalars(expected, YouTrackDbStoredScalarSchema(actual.toList()))

    private fun model(rule: ExpectedStoredScalarLookup, parent: String? = null, abstract: Boolean = false) =
        ExpectedStoredScalarClass(listOfNotNull(parent), listOfNotNull(parent), mapOf("score" to rule), abstract = abstract)

    private fun native(name: String, property: Property?, parent: String? = null, abstract: Boolean = false) =
        ClassFact(name, listOfNotNull(parent), listOfNotNull(parent), abstract,
            listOfNotNull(property?.takeIf { it.owner == name }), property?.let { mapOf("score" to Lookup.Found(it)) }.orEmpty())

    private fun absent(name: String, parent: String? = null) =
        native(name, null, parent).copy(effective = mapOf("score" to Lookup.Absent))

    private fun rule(
        origin: String, host: String, owner: String, vararg constraints: ConstraintDeclaration,
        logical: String = "Int", type: EngineType = EngineType.INTEGER, kind: PropertyType = PropertyType.PRIMITIVE
    ): ExpectedStoredScalarLookup {
        val limits = ScalarDeclaration(DeclarationPropertyId(origin, "value"), "score", kind, logical, null,
            IndexingIntent.DEFAULT, DeclarationRequirement.OPTIONAL, constraints.toList()).expectedYouTrackDbScalarLimits()
        val registration = ScalarRegistration(host, "registrationKey", limits)
        return ExpectedStoredScalarLookup(MigrationSlot(owner, "score"), type, registration, listOf(registration), false, false)
    }

    private fun range(min: Long, max: Long? = null) = ConstraintDeclaration(
        ConstraintKind.NUMERIC_RANGE, "jetbrains.exodus.entitystore.constraints.inRange",
        ConstraintImplementation.BUILT_IN, minValue = min, maxValue = max
    )
}
