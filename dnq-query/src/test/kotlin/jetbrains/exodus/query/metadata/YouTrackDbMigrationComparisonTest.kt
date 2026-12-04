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

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.*
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader.*
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader.ClaimKind.*
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader.Membership.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.test.*

class YouTrackDbMigrationComparisonTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    private val p = Request("A", "p")
    private val string = MigrationShape(STRING, false, false)
    private val complete = Coverage(emptyList())
    private val application = StoredSchemaClassification(StoredSchemaKind.APPLICATION, "Test application declaration")

    private fun target(owner: String? = "A", name: String = "p", origin: String = "Source",
                       vararg contexts: Pair<String, MigrationShape>) =
        MigrationProperty(DeclarationPropertyId(origin, name), name, owner, contexts.toMap())

    private fun prop(owner: String) = Property("p", owner, STRING, false, false)
    private fun value(n: Long) = Claim(VALUE, n)

    private fun cls(name: String, id: Claim, collection: Int, parent: String = "V",
                    declared: List<Property> = emptyList(), effective: List<Property> = declared) =
        ClassFact(name, listOf(parent), if (parent == "V") listOf("V") else listOf(parent, "V"),
            declared, effective, listOf(collection), true, false, false, true, id)

    private fun row(concrete: String, collection: Int, position: Long, local: Claim,
                    members: Map<Request, Member> = emptyMap()) =
        Row(Physical(collection, position), concrete, concrete, 1, local, members, null)

    private val v = ClassFact("V", emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        true, false, true, false, null)
    private val a = cls("A", Claim(VALUE, 0, "0"), 10, declared = listOf(prop("A")))
    private val inherited = cls("Child", Claim(VALUE, 1, "1"), 11, "A", effective = listOf(prop("A")))
    private val shadow = inherited.copy(declared = listOf(prop("Child")), effective = listOf(prop("Child")))
    private val b = cls("B", Claim(VALUE, 2, "2"), 12)

    private fun evidence(vararg classes: ClassFact, rows: List<Row> = emptyList(),
                         fields: Map<Request, Coverage> = emptyMap(), classIdentity: Coverage = complete,
                         rowIdentity: Coverage = complete, extent: Coverage = complete) =
        Evidence((listOf(v) + classes).associateBy { it.name }, rows,
            classes.filter { it.application }.associate { it.name to extent },
            fields, classIdentity, rowIdentity)

    private fun snapshot(e: Evidence): YouTrackDbStoredSchema {
        fun Property.stored() = YouTrackDbStoredProperty(name, owner, type, null, null, mandatory, notNull, application)
        return YouTrackDbStoredSchema(e.classes.mapValues { (_, cls) ->
            YouTrackDbStoredClass(cls.name, cls.parents, cls.ancestors, cls.declared.associate { it.name to it.stored() },
                cls.effective.associate { it.name to it.stored() },
                if (cls.application) application else StoredSchemaClassification(StoredSchemaKind.INFRASTRUCTURE, "Base"))
        })
    }

    private fun diagnose(e: Evidence, vararg inputs: MigrationProperty) =
        migrationDiagnostics(snapshot(e), inputs.toList(), e)

    @Test
    fun equalValuedOwnerTransitionsAndUnknownSlot() {
        val toInherited = diagnose(evidence(a, inherited, fields = mapOf(Request("Child", "p") to complete)),
            target("Child", contexts = arrayOf("Child" to string))).ownership.single()
        assertEquals("Child", toInherited.expectedOwner)
        assertEquals("A", toInherited.observed?.owner)
        assertEquals(setOf(OwnershipField.OWNER), toInherited.differences)
        assertNull(toInherited.unresolved)

        val toOwn = diagnose(evidence(a, shadow, fields = mapOf(p to complete)),
            target(contexts = arrayOf("Child" to string))).ownership.single()
        assertEquals("A", toOwn.expectedOwner)
        assertEquals("Child", toOwn.observed?.owner)
        assertEquals(setOf(OwnershipField.OWNER), toOwn.differences)
        assertNull(toOwn.unresolved)

        val unknown = diagnose(evidence(a), target(null, contexts = arrayOf("A" to string)))
        assertEquals("Unknown installed owner", unknown.ownership.single().unresolved)
        assertTrue(unknown.presence.isEmpty())
    }

    @Test
    fun shadowDoesNotResolveOwnershipWhenExpectedSlotDisagrees() {
        val missingInventory = Coverage(listOf(Failure("Schema inventory: A", "cannot read")))
        val live = evidence(shadow, fields = mapOf(p to missingInventory), classIdentity = missingInventory,
            rowIdentity = missingInventory, extent = missingInventory)
        val inputs = listOf(target(contexts = arrayOf("Child" to string)))
        val roster = snapshot(evidence(a, shadow))
        val unread = migrationDiagnostics(roster, inputs, live).ownership.single()
        assertEquals("Child", unread.observed?.owner)
        assertEquals("Installed slot roster unavailable or disagrees", unread.unresolved)
        assertTrue(unread.differences.isEmpty())

        val noProperty = evidence(a.copy(declared = emptyList(), effective = emptyList()), shadow,
            fields = mapOf(p to complete))
        val changed = migrationDiagnostics(roster, inputs, noProperty).ownership.single()
        assertEquals("Installed slot roster unavailable or disagrees", changed.unresolved)
        assertTrue(changed.differences.isEmpty())
        val absent = migrationDiagnostics(snapshot(noProperty), inputs, noProperty).ownership.single()
        assertNull(absent.unresolved)
        assertEquals(setOf(OwnershipField.OWNER), absent.differences)

        val unknown = Request("NoSuchClass", "p")
        val noClass = noProperty.copy(fields = mapOf(unknown to Coverage(listOf(Failure("Unknown owner: NoSuchClass")))))
        val missing = diagnose(noClass, target("NoSuchClass", contexts = arrayOf("Child" to string))).ownership.single()
        assertNull(missing.unresolved)
        assertEquals(setOf(OwnershipField.OWNER), missing.differences)
    }

    @Test
    fun missingInstalledOwnerRequiresCompletedLiveInventory() {
        seed()
        db.withSession { s ->
            val tx = s.begin()
            try {
                val input = target("NewOwner", contexts = arrayOf("Child" to string))
                val missingSlot = target("Empty", contexts = arrayOf("Child" to string))
                val missing = compareYouTrackDbMigration(s, boundedTarget(), listOf(input, missingSlot))
                assertFalse("NewOwner" in missing.bounded.actual.classes)
                assertFalse("p" in missing.bounded.actual.classes.getValue("Empty").declaredProperties)
                assertEquals(listOf("NewOwner", "Empty"), missing.diagnostics.ownership.map { it.expectedOwner })
                for (check in missing.diagnostics.ownership) {
                    assertEquals("Child", check.observed?.owner)
                    assertNull(check.unresolved)
                    assertEquals(setOf(OwnershipField.OWNER), check.differences)
                }

                val owner = s.schema.createClass("NewOwner", s.schema.getClass("V")).setCustom("classId", "5")
                assertEquals("NewOwner", owner.createProperty("p", STRING).ownerClass.name)
                val reader = YouTrackDbMigrationEvidenceReader(object : Reads() {
                    override fun classes(schema: Schema) = super.classes(schema).map { cls ->
                        if (cls.name != "NewOwner") cls else object : SchemaClass by cls {
                            override fun getDeclaredProperties() = throw IllegalStateException("NewOwner properties unavailable")
                        }
                    }
                })
                val request = Request("NewOwner", "p")
                val evidence = reader.read(s, setOf(request))
                assertFalse("NewOwner" in evidence.classes)
                val absent = target("NewOwner", contexts = arrayOf("Empty" to string))
                val (check, noDeclaration) =
                    migrationDiagnostics(missing.bounded.actual, listOf(input, absent), evidence).ownership
                assertEquals("Child", check.observed?.owner)
                assertEquals("Installed slot roster unavailable or disagrees", check.unresolved)
                assertTrue(check.differences.isEmpty())
                assertNull(noDeclaration.observed)
                assertEquals("Installed slot roster unavailable or disagrees", noDeclaration.unresolved)
                assertTrue(noDeclaration.differences.isEmpty())
            } finally {
                tx.rollback()
            }
        }
    }

    @Test
    fun missingEffectiveDeclarationRequiresReadableContext() {
        seed()
        observe { s ->
            val input = target("Empty", contexts = arrayOf("Empty" to string))
            val comparison = compareYouTrackDbMigration(s, emptyMap(), listOf(input))
            assertFalse("p" in comparison.bounded.actual.classes.getValue("Empty").effectiveProperties)
            val check = comparison.diagnostics.ownership.single()
            assertEquals("Empty", check.context)
            assertEquals("Empty", check.expectedOwner)
            assertEquals("p", check.storageName)
            assertNull(check.observed)
            assertNull(check.unresolved)
            assertEquals(setOf(OwnershipField.DECLARATION), check.differences)
            assertTrue(comparison.diagnostics.conflicts.isEmpty())

            val reader = YouTrackDbMigrationEvidenceReader(object : Reads() {
                override fun classes(schema: Schema) = super.classes(schema).map { cls ->
                    if (cls.name != "Empty") cls else object : SchemaClass by cls {
                        override fun getDeclaredProperties() = throw IllegalStateException("Empty properties unavailable")
                    }
                }
            })
            val evidence = reader.read(s, setOf(Request("Empty", "p")))
            assertFalse("Empty" in evidence.classes)
            val incomplete = migrationDiagnostics(comparison.bounded.actual, listOf(input), evidence).ownership.single()
            assertNull(incomplete.observed)
            assertEquals("Context roster unavailable or disagrees", incomplete.unresolved)
            assertTrue(incomplete.differences.isEmpty())
        }
    }

    @Test
    fun missingLiveDeclarationDoesNotResolveOwnershipWhenSnapshotDeclaresIt() {
        val declared = b.copy(declared = listOf(prop("B")), effective = listOf(prop("B")))
        val before = snapshot(evidence(a, declared))
        val live = evidence(a, b, fields = mapOf(p to complete))
        val input = target("A", contexts = arrayOf("B" to string))

        val check = migrationDiagnostics(before, listOf(input), live).ownership.single()

        assertNull(check.observed)
        assertEquals("Context roster unavailable or disagrees", check.unresolved)
        assertTrue(check.differences.isEmpty())
    }

    @Test
    fun retainedDescendantKeepsEffectivePropertiesWhenAncestorInventoryFails() {
        seed()
        observe { s ->
            val before = s.youTrackDbStoredSchema()
            val reader = YouTrackDbMigrationEvidenceReader(object : Reads() {
                override fun classes(schema: Schema) = super.classes(schema).map { cls ->
                    if (cls.name != "A") cls else object : SchemaClass by cls {
                        override fun getDeclaredProperties() = throw IllegalStateException("A properties unavailable")
                    }
                }
            })
            val evidence = reader.read(s, setOf(Request("A", "p"), Request("Inherited", "missing")))
            assertFalse("A" in evidence.classes)
            val retained = evidence.classes.getValue("Inherited")
            assertEquals(listOf("A"), retained.parents)
            assertEquals(listOf("A", "V"), retained.ancestors)
            assertFalse(retained.declared.any { it.name == "p" })
            assertEquals(Property("p", "A", STRING, false, false), retained.effective.single { it.name == "p" })

            val inherited = target("A", contexts = arrayOf("Inherited" to string))
            val absent = target("Inherited", "missing", contexts = arrayOf("Inherited" to string))
            val (inheritedCheck, absentCheck) = migrationDiagnostics(before, listOf(inherited, absent), evidence).ownership
            assertEquals("A", inheritedCheck.observed?.owner)
            assertEquals("Declaring roster unavailable or disagrees", inheritedCheck.unresolved)
            assertTrue(inheritedCheck.differences.isEmpty())
            assertNull(absentCheck.observed)
            assertNull(absentCheck.unresolved)
            assertEquals(setOf(OwnershipField.DECLARATION), absentCheck.differences)
        }
    }

    @Test
    fun sharedDeclarationConflictsOnlyForIncompatibleRequirements() {
        val first = target(origin = "First", contexts = arrayOf("A" to string))
        val second = target(origin = "Second", contexts = arrayOf("Child" to string))
        val disagreement = MigrationShape(INTEGER, true, true)
        val compatible = diagnose(evidence(a, inherited, fields = mapOf(p to complete)), first, second)
        assertEquals(listOf("First", "Second"), compatible.ownership.map { it.origin.owner })
        assertEquals(setOf(p), compatible.presence.keys)
        assertTrue(compatible.ownership.all { it.unresolved == null && it.differences.isEmpty() })
        assertTrue(compatible.conflicts.isEmpty())

        val changed = second.copy(effective = mapOf("Child" to disagreement))
        val missing = target("A", contexts = arrayOf("B" to string))
        val mixed = diagnose(evidence(a, inherited, b, fields = mapOf(p to complete)), first, changed, missing)
        val missingCheck = mixed.ownership.single { it.context == "B" }
        assertNull(missingCheck.observed)
        assertNull(missingCheck.unresolved)
        assertEquals(setOf(OwnershipField.DECLARATION), missingCheck.differences)
        val conflict = mixed.conflicts.single()
        assertEquals(MigrationSlot("A", "p"), conflict.slot)
        assertEquals(listOf("A", "Child"), conflict.requirements.map { it.context })
        assertEquals(setOf(OwnershipField.TYPE, OwnershipField.MANDATORY, OwnershipField.NOT_NULL),
            conflict.requirements.last().differences)

        val mandatoryOnly = changed.copy(effective = mapOf("Child" to string.copy(mandatory = true)))
        val notNullOnly = changed.copy(effective = mapOf("Child" to string.copy(notNull = true)))
        val mandatory = diagnose(evidence(a, inherited, fields = mapOf(p to complete)), first, mandatoryOnly)
        val notNull = diagnose(evidence(a, inherited, fields = mapOf(p to complete)), first, notNullOnly)
        assertEquals(setOf(OwnershipField.MANDATORY), mandatory.ownership.last().differences)
        assertEquals(setOf(OwnershipField.NOT_NULL), notNull.ownership.last().differences)
        for (result in listOf(mandatory, notNull)) {
            val only = result.conflicts.single()
            assertEquals(MigrationSlot("A", "p"), only.slot)
            assertEquals(listOf("A", "Child"), only.requirements.map { it.context })
        }

        val separate = diagnose(evidence(a, shadow, fields = mapOf(p to complete)), first, changed)
        assertEquals(listOf("A", "Child"), separate.ownership.map { it.observed?.owner })
        assertTrue(separate.conflicts.isEmpty())
    }

    @Test
    fun duplicateClassClaimsInEmptyClassesAndWithDisjointLocals() {
        val same = b.copy(classId = Claim(VALUE, 0, "0"))
        for (rows in listOf(emptyList(), listOf(row("A", 10, 3, value(7)), row("B", 12, 3, value(8))))) {
            val identity = diagnose(evidence(a, same, rows = rows)).identity
            assertEquals(IdentityState.DUPLICATE, identity.classes)
            assertEquals(mapOf(0L to listOf("A", "B")), identity.duplicateClasses)
            assertEquals(IdentityState.UNIQUE, identity.pairs)
            assertTrue(identity.duplicatePairs.isEmpty())
        }
        val failure = Failure("Class Hidden: MISSING")
        val hidden = cls("Hidden", Claim(MISSING), 13)
        val partial = diagnose(evidence(a, same, hidden, classIdentity = Coverage(listOf(failure)))).identity
        assertEquals(IdentityState.DUPLICATE, partial.classes)
        assertEquals(mapOf(0L to listOf("A", "B")), partial.duplicateClasses)
        assertEquals(IdentityState.UNRESOLVED, partial.pairs)
    }

    @Test
    fun changedAncestryDoesNotSupplyDecisiveDuplicateWitnesses() {
        val base = v.copy(name = "E", vertex = false, edge = true)
        val middle = cls("Middle", Claim(VALUE, 9, "9"), 13)
        val x = cls("X", Claim(VALUE, 2, "2"), 14, "Middle")
        val foreign = row("X", 14, 3, value(7))
        val bRow = row("B", 12, 3, value(7))
        val live = evidence(base, a, b, middle, x, rows = listOf(bRow, foreign))
        val edgeMiddle = middle.copy(parents = listOf("E"), ancestors = listOf("E"), vertex = false, edge = true,
            application = false, classId = null)
        val edgeX = x.copy(ancestors = listOf("Middle", "E"), vertex = false, edge = true,
            application = false, classId = null)
        val vertexMiddle = middle.copy(parents = listOf("A"), ancestors = listOf("A", "V"))
        val vertexX = x.copy(ancestors = listOf("Middle", "A", "V"))
        for ((oldMiddle, oldX) in listOf(edgeMiddle to edgeX, vertexMiddle to vertexX)) {
            val before = snapshot(evidence(base, oldMiddle, oldX, a, b))
            val disputed = migrationDiagnostics(before, emptyList(), live).identity
            assertEquals(IdentityState.UNRESOLVED, disputed.classes)
            assertEquals(IdentityState.UNRESOLVED, disputed.pairs)
            assertEquals(Claim(VALUE, 2, "2"), disputed.classClaims["X"])
            assertTrue(disputed.duplicateClasses.isEmpty())
            assertTrue(disputed.duplicatePairs.isEmpty())
            assertEquals(listOf(RowClaim("X", Physical(14, 3), value(7))), disputed.unresolvedRows)

            val agreedA = a.copy(classId = Claim(VALUE, 2, "2"))
            val agreed = migrationDiagnostics(before, emptyList(),
                evidence(base, agreedA, b, middle, x, rows = listOf(row("A", 10, 3, value(7)), bRow, foreign))).identity
            assertEquals(IdentityState.DUPLICATE, agreed.classes)
            assertEquals(IdentityState.DUPLICATE, agreed.pairs)
            assertEquals(mapOf(2L to listOf("A", "B")), agreed.duplicateClasses)
            assertEquals(mapOf(LocalPair(2, 7) to listOf(
                RowClaim("A", Physical(10, 3), value(7)), RowClaim("B", Physical(12, 3), value(7)))), agreed.duplicatePairs)
        }
    }

    @Test
    fun sameLocalInBaseAndChildUsesConcreteClassIds() {
        val identity = diagnose(evidence(a, inherited, rows = listOf(
            row("A", 10, 3, value(7)), row("Child", 11, 3, value(7))))).identity
        assertEquals(IdentityState.UNIQUE, identity.classes)
        assertEquals(IdentityState.UNIQUE, identity.pairs)
        assertTrue(identity.duplicatePairs.isEmpty())
        assertTrue(identity.unresolvedRows.isEmpty())
    }

    @Test
    fun invalidClassClaimsDoNotBecomePairsEvenWithCompleteRows() {
        val unread = Failure("Class ID: A", "cannot read")
        for (claim in listOf(Claim(MISSING), Claim(NULL), Claim(MALFORMED, raw = "x"),
            Claim(NEGATIVE, -1, "-1"), Claim(UNREADABLE, failure = unread))) {
            val failure = claim.failure ?: Failure("Class A: ${claim.kind}")
            val e = evidence(a.copy(classId = claim), classIdentity = Coverage(listOf(failure)),
                rows = listOf(row("A", 10, 3, value(7)), row("A", 10, 4, value(7))))
            val identity = diagnose(e).identity
            assertEquals(IdentityState.UNRESOLVED, identity.classes)
            assertEquals(IdentityState.UNRESOLVED, identity.pairs)
            assertEquals(claim, identity.classClaims.getValue("A"))
            assertEquals(listOf(RowClaim("A", Physical(10, 3), value(7)), RowClaim("A", Physical(10, 4), value(7))),
                identity.unresolvedRows)
            assertTrue(identity.duplicatePairs.isEmpty())
            assertTrue(identity.rowCoverage.complete)
        }
    }

    @Test
    fun completeNameCoverageDoesNotHideOffTargetDuplicatesOrInvalidLocal() {
        val bad = row("B", 12, 5, Claim(MALFORMED, raw = "java.lang.Integer"))
        val e = evidence(a, b, fields = mapOf(p to complete),
            rowIdentity = Coverage(listOf(Failure("Row Physical(collection=12, position=5): MALFORMED"))),
            rows = listOf(row("A", 10, 3, value(7), mapOf(p to Member(ABSENT))),
                row("B", 12, 3, value(7)), row("B", 12, 4, value(7)), bad))
        val result = diagnose(e, target(contexts = arrayOf("A" to string)))
        assertEquals(PresenceState.ABSENT, result.presence.getValue(p).state)
        assertEquals(IdentityState.UNIQUE, result.identity.classes)
        assertEquals(IdentityState.DUPLICATE, result.identity.pairs)
        assertEquals(mapOf(LocalPair(2, 7) to listOf(
            RowClaim("B", Physical(12, 3), value(7)), RowClaim("B", Physical(12, 4), value(7)))),
            result.identity.duplicatePairs)
        assertEquals(listOf(RowClaim("B", Physical(12, 5), Claim(MALFORMED, raw = "java.lang.Integer"))),
            result.identity.unresolvedRows)
        val withoutDuplicate = diagnose(e.copy(rows = e.rows.filterNot { it.physical == Physical(12, 4) }),
            target(contexts = arrayOf("A" to string)))
        assertEquals(IdentityState.UNRESOLVED, withoutDuplicate.identity.pairs)
        assertEquals(PresenceState.ABSENT, withoutDuplicate.presence.getValue(p).state)
    }

    @Test
    fun rowIdentityCoverageIsRequiredEvenWithoutInvalidRows() {
        val e = evidence(a, rowIdentity = Coverage(listOf(Failure("Collection 10", "open failed"))),
            extent = Coverage(listOf(Failure("Collection 10", "open failed"))))
        val identity = diagnose(e).identity
        assertEquals(IdentityState.UNIQUE, identity.classes)
        assertEquals(IdentityState.UNRESOLVED, identity.pairs)
        assertTrue(identity.unresolvedRows.isEmpty())
    }

    @Test
    fun negativeLocalClaimsNeverBecomePairs() {
        val negative = Claim(NEGATIVE, -1)
        val coverage = Coverage(listOf(Failure("Row Physical(collection=10, position=3): NEGATIVE"),
            Failure("Row Physical(collection=10, position=4): NEGATIVE")))
        val e = evidence(a, rows = listOf(row("A", 10, 3, negative), row("A", 10, 4, negative)),
            rowIdentity = coverage)
        val identity = diagnose(e).identity
        assertEquals(IdentityState.UNIQUE, identity.classes)
        assertEquals(IdentityState.UNRESOLVED, identity.pairs)
        assertTrue(identity.duplicatePairs.isEmpty())
        assertEquals(listOf(RowClaim("A", Physical(10, 3), negative), RowClaim("A", Physical(10, 4), negative)),
            identity.unresolvedRows)
    }

    @Test
    fun repeatedDetachedPhysicalRowNeverCreatesADuplicate() {
        // Defensive input only. The reader emits at most one row per physical identity.
        val record = row("A", 10, 3, value(7), mapOf(p to Member(PRESENT_VALUE, true)))
        val e = evidence(a, rows = listOf(record, record), fields = mapOf(p to complete))
        val result = diagnose(e, target(contexts = arrayOf("A" to string)))
        assertEquals(IdentityState.UNIQUE, result.identity.pairs)
        assertTrue(result.identity.duplicatePairs.isEmpty())
        assertEquals(listOf(PresenceWitness("A", Physical(10, 3), Member(PRESENT_VALUE, true))),
            result.presence.getValue(p).witnesses)
    }

    @Test
    fun uncertainAttributionDoesNotBecomePairWitness() {
        seed()
        observe { s ->
            val aCollection = s.nativeRows("A").single().identity.collectionId
            val (misplaced, unaffected) = s.nativeRows("B")
            val reader = YouTrackDbMigrationEvidenceReader(object : Reads() {
                override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
                    val cursor = super.open(session, collection)
                    if (collection != aCollection) return cursor
                    return object : Cursor by cursor {
                        private var foreign: RecordAbstract? = misplaced

                        override fun hasNext() = foreign != null || cursor.hasNext()

                        override fun next(): RecordAbstract = foreign?.also { foreign = null } ?: cursor.next()
                    }
                }
            })
            val input = target("B", contexts = arrayOf("B" to string.copy(mandatory = true)))
            val result = compareYouTrackDbMigration(s, boundedTarget(), listOf(input), reader::read).diagnostics
            val raw = result.presence.getValue(Request("B", "p"))
            assertEquals(PresenceState.PRESENT, raw.state)
            assertEquals(listOf(PresenceWitness("B", unaffected.physical(), Member(PRESENT_VALUE, true))), raw.witnesses)
            assertEquals(IdentityState.UNRESOLVED, result.identity.pairs)
            assertTrue(result.identity.duplicatePairs.isEmpty())
            assertEquals(listOf(RowClaim("B", misplaced.physical(), value(7))), result.identity.unresolvedRows)
        }
    }

    @Test
    fun onlyPositiveWitnessesProvePresenceWithIncompleteCoverage() {
        val observed = Failure("Raw value p: Physical(collection=11, position=6)", "read")
        val paging = Failure("Collection 11", "paging")
        val coverage = Coverage(listOf(paging, observed))
        val e = evidence(a, shadow, rows = listOf(
            row("A", 10, 3, value(7), mapOf(p to Member(UNRESOLVED))),
            row("Child", 11, 4, value(8), mapOf(p to Member(PRESENT_NULL, true))),
            row("Child", 11, 5, value(9), mapOf(p to Member(PRESENT_VALUE, true))),
            row("Child", 11, 6, value(10), mapOf(p to Member(UNRESOLVED, true, observed)))),
            fields = mapOf(p to coverage), rowIdentity = Coverage(listOf(paging)))
            .let { it.copy(extents = it.extents + ("Child" to Coverage(listOf(paging)))) }
        val inputs = target(contexts = arrayOf("A" to string, "Child" to string))
        val raw = diagnose(e, inputs).presence.getValue(p)
        assertEquals(PresenceState.PRESENT, raw.state)
        assertEquals(listOf(
            PresenceWitness("Child", Physical(11, 4), Member(PRESENT_NULL, true)),
            PresenceWitness("Child", Physical(11, 5), Member(PRESENT_VALUE, true)),
            PresenceWitness("Child", Physical(11, 6), Member(UNRESOLVED, true, observed))), raw.witnesses)
        val unknown = diagnose(e.copy(rows = e.rows.take(1), fields = mapOf(p to Coverage(listOf(paging)))),
            inputs).presence.getValue(p)
        assertEquals(PresenceState.UNRESOLVED, unknown.state)
        assertTrue(unknown.witnesses.isEmpty())
    }

    @Test
    fun mismatchedScopeAndEffectivePropertyDoNotSupportAgreement() {
        val e = evidence(a, shadow, b, fields = mapOf(p to complete),
            rows = listOf(row("Child", 11, 3, value(7), mapOf(p to Member(PRESENT_NULL, true)))))
        val stale = snapshot(evidence(a, inherited, b))
        val result = migrationDiagnostics(stale, listOf(target(contexts = arrayOf("Child" to string))), e)
        assertEquals(setOf("Child"), result.rosterDifferences)
        assertEquals("Context roster unavailable or disagrees", result.ownership.single().unresolved)
        assertEquals(PresenceState.UNRESOLVED, result.presence.getValue(p).state)
        assertFalse(result.presence.getValue(p).scopeAgrees)
        assertEquals(listOf(PresenceWitness("Child", Physical(11, 3), Member(PRESENT_NULL, true))),
            result.presence.getValue(p).witnesses)
        assertEquals(IdentityState.UNIQUE, result.identity.pairs)
    }

    @Test
    fun agreeingOwnerWitnessProvesPresenceWhenDescendantDisagrees() {
        val live = evidence(a, shadow, b, fields = mapOf(p to complete),
            rows = listOf(row("A", 10, 3, value(7), mapOf(p to Member(PRESENT_VALUE, true)))))
        val before = snapshot(evidence(a, inherited, b))
        val input = target("A", contexts = arrayOf("A" to string))

        val raw = migrationDiagnostics(before, listOf(input), live).presence.getValue(p)

        assertEquals(PresenceState.PRESENT, raw.state)
        assertFalse(raw.scopeAgrees)
        assertEquals(listOf(PresenceWitness("A", Physical(10, 3), Member(PRESENT_VALUE, true))), raw.witnesses)
    }

    @Test
    fun agreeingWitnessAfterDisputedWitnessProvesPresence() {
        val live = evidence(a, shadow, b, fields = mapOf(p to complete), rows = listOf(
            row("Child", 11, 3, value(8), mapOf(p to Member(PRESENT_NULL, true))),
            row("A", 10, 4, value(7), mapOf(p to Member(PRESENT_VALUE, true)))))
        val before = snapshot(evidence(a, inherited, b))
        val input = target("A", contexts = arrayOf("A" to string))

        val raw = migrationDiagnostics(before, listOf(input), live).presence.getValue(p)

        assertEquals(PresenceState.PRESENT, raw.state)
        assertFalse(raw.scopeAgrees)
        assertEquals(listOf(
            PresenceWitness("Child", Physical(11, 3), Member(PRESENT_NULL, true)),
            PresenceWitness("A", Physical(10, 4), Member(PRESENT_VALUE, true))), raw.witnesses)
    }

    @Test
    fun matchingUnscannedEdgeScopeCannotProveAbsence() {
        val slot = Request("TestEdge", "payload")
        val input = target("TestEdge", "payload", contexts = arrayOf("TestEdge" to string))
        val property = Property("payload", "TestEdge", STRING, false, false)
        val base = v.copy(name = "E", vertex = false, edge = true)
        val edge = cls("TestEdge", Claim(MISSING), 13, declared = listOf(property)).copy(
            parents = listOf("E"), ancestors = listOf("E"), vertex = false, edge = true, application = false, classId = null)
        // Even a populated edge cannot contribute a field witness to the application scan.
        val detached = diagnose(evidence(base, edge, fields = mapOf(slot to complete)), input).presence.getValue(slot)
        assertEquals(PresenceState.UNRESOLVED, detached.state)
        assertTrue(detached.scopeAgrees)
        assertEquals(listOf(Failure("No application extent coverage: TestEdge")), detached.coverage.failures)

        seed()
        db.withTxSession { s ->
            s.schema.getClass("TestEdge").createProperty("payload", STRING)
            val a = s.newVertex("A").also { it.setProperty("localEntityId", 19L) }
            val b = s.newVertex("A").also { it.setProperty("localEntityId", 20L) }
            a.addEdge(b, "TestEdge").setProperty("payload", "keep")
        }
        observe { s ->
            assertEquals("keep", s.nativeRows("TestEdge").single().getProperty<String>("payload"))
            val raw = compareYouTrackDbMigration(s, boundedTarget(), listOf(input)).diagnostics.presence.getValue(slot)
            assertEquals(PresenceState.UNRESOLVED, raw.state)
            assertTrue(raw.scopeAgrees)
            assertTrue(raw.witnesses.isEmpty())
        }
    }

    @Test
    fun partiallyCoveredScopeCannotProveAbsence() {
        seed()
        db.withTxSession { s -> s.schema.getClass("V").createProperty("neverWritten", STRING) }
        val slot = Request("V", "neverWritten")
        val input = target("V", "neverWritten", contexts = arrayOf("A" to string))
        observe { s ->
            val reader = YouTrackDbMigrationEvidenceReader()
            val result = compareYouTrackDbMigration(s, boundedTarget(), listOf(input)) { session, requested ->
                reader.read(session, requested).also { evidence ->
                    assertTrue("V" in evidence.classes.getValue("A").ancestors)
                    assertTrue(evidence.extents.getValue("A").complete)
                    assertFalse("V" in evidence.extents)
                    assertTrue(evidence.fields.getValue(slot).complete)
                }
            }
            val raw = result.diagnostics.presence.getValue(slot)
            assertTrue(raw.scopeAgrees)
            assertTrue(raw.witnesses.isEmpty())
            assertEquals(PresenceState.UNRESOLVED, raw.state)
            assertEquals(listOf(Failure("No application extent coverage: V")), raw.coverage.failures)
        }
    }

    private fun boundedTarget(): Map<String, YouTrackDbClassTarget> {
        fun field(name: String, mandatory: Boolean = false, notNull: Boolean = false) =
            name to YouTrackDbPropertyTarget(YouTrackDbPropertyMapping(name, PropertyType.PRIMITIVE, STRING),
                mandatory, notNull)
        fun type(name: String, vararg fields: Pair<String, YouTrackDbPropertyTarget>) =
            YouTrackDbClassTarget(name, fields.toMap())
        return listOf(type("A", field("p"), field("flags", notNull = true)),
            type("Child", field("p"), field("flags", notNull = true)),
            type("Inherited", field("p"), field("flags", notNull = true)),
            type("B", field("p", mandatory = true)), type("Empty")).associateBy { it.name }
    }

    private val installedP = listOf(target(contexts = arrayOf("A" to string, "Child" to string, "Inherited" to string)))

    @Test
    fun readerReceivesOnlyDistinctInstalledSlots() {
        seed()
        observe { s ->
            val inputs = installedP + target(origin = "Second", contexts = arrayOf("Child" to string)) +
                target("A", "flags", contexts = arrayOf("Inherited" to string.copy(notNull = true))) +
                target("B", contexts = arrayOf("B" to string.copy(mandatory = true))) +
                target(null, "ignored", contexts = arrayOf("A" to string)) +
                target("NoSuchClass", "missing", contexts = arrayOf("A" to string))
            val reader = YouTrackDbMigrationEvidenceReader()
            var reads = 0
            compareYouTrackDbMigration(s, boundedTarget(), inputs) { session, requested ->
                assertSame(s, session)
                assertEquals(setOf(Request("A", "p"), Request("A", "flags"), Request("B", "p"),
                    Request("NoSuchClass", "missing")), requested)
                reads++
                reader.read(session, requested)
            }
            assertEquals(1, reads)
        }
    }

    @Test
    fun boundedMatchStillReportsOwnShadowAndOffTargetIdentityConflicts() {
        seed()
        observe { s ->
            val result = compareYouTrackDbMigration(s, boundedTarget(), installedP)
            assertTrue(result.bounded.differences.isEmpty(), result.bounded.differences.toString())
            assertTrue(result.bounded.flagConflicts.isEmpty())
            assertTrue(result.bounded.unresolved.isEmpty())
            val report = result.diagnostics
            assertTrue(report.rosterDifferences.isEmpty())
            val shadow = report.ownership.single { it.context == "Child" }
            assertEquals(setOf(OwnershipField.OWNER), shadow.differences)
            assertEquals("Child", shadow.observed?.owner)
            assertEquals(mapOf(2L to listOf("B", "Empty")), report.identity.duplicateClasses)
            assertEquals(setOf(LocalPair(2, 7)), report.identity.duplicatePairs.keys)
            assertEquals(2, report.identity.duplicatePairs.getValue(LocalPair(2, 7)).map { it.physical }.distinct().size)
            assertEquals(setOf(p), report.presence.keys)

            val offTarget = compareYouTrackDbMigration(s, boundedTarget() - setOf("B", "Empty"), installedP)
            val actualOnly = offTarget.bounded.differences.filterIsInstance<YouTrackDbSchemaDifference.ActualOnlyClass>()
            assertEquals(setOf("B", "Empty"), actualOnly.map { it.actual.name }.toSet())
            assertEquals(mapOf(2L to listOf("B", "Empty")), offTarget.diagnostics.identity.duplicateClasses)
            val pair = offTarget.diagnostics.identity.duplicatePairs.getValue(LocalPair(2, 7))
            assertEquals(listOf("B", "B"), pair.map { it.concrete })
        }
    }

    @Test
    fun repeatedPhysicalSightingDoesNotCreateADuplicatePair() {
        seed()
        observe { s ->
            val physical = s.nativeRows("A").single().physical()
            var sightings = 0
            val reader = YouTrackDbMigrationEvidenceReader(object : Reads() {
                override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
                    val cursor = super.open(session, collection)
                    if (collection != physical.collection) return cursor
                    return object : Cursor by cursor {
                        private var repeat: RecordAbstract? = null

                        override fun hasNext() = repeat != null || cursor.hasNext()

                        override fun next(): RecordAbstract {
                            sightings++
                            val previous = repeat
                            if (previous != null) {
                                repeat = null
                                return previous
                            }
                            return cursor.next().also { repeat = it }
                        }
                    }
                }
            })
            val report = compareYouTrackDbMigration(s, boundedTarget(), installedP, reader::read).diagnostics
            assertEquals(2, sightings)
            assertTrue(report.identity.rowCoverage.complete)
            assertEquals(setOf(LocalPair(2, 7)), report.identity.duplicatePairs.keys)
            assertEquals(listOf(PresenceWitness("A", physical, Member(PRESENT_VALUE, true))),
                report.presence.getValue(p).witnesses.filter { it.concrete == "A" })
        }
    }

    @Test
    fun pendingSchemaVisibilityAtBothReadBoundaries() {
        seed()
        db.withSession { s ->
            val tx = s.begin()
            try {
                val a = s.schema.getClass("A")
                val pending = s.schema.createClass("Pending", a).setCustom("classId", "5")
                pending.createProperty("newKey", BOOLEAN)
                val shape = MigrationShape(BOOLEAN, false, false)
                val own = target("Pending", "newKey", contexts = arrayOf("Pending" to shape))
                val result = compareYouTrackDbMigration(s, boundedTarget(), installedP + own)
                val snapshotSeesPending = result.bounded.actual.classes["Pending"]
                    ?.declaredProperties?.containsKey("newKey") == true
                val check = result.diagnostics.ownership.single { it.context == "Pending" }
                val raw = result.diagnostics.presence.getValue(p)
                assertNotNull(s.schema.getClass("Pending").getProperty("newKey"))
                assertEquals(snapshotSeesPending, check.unresolved == null)
                assertEquals(snapshotSeesPending, raw.scopeAgrees)
                assertEquals(PresenceState.PRESENT, raw.state)
                assertEquals(listOf(PresenceWitness("A", s.nativeRows("A").single().physical(), Member(PRESENT_VALUE, true))),
                    raw.witnesses.filter { it.concrete == "A" })
                assertTrue(snapshotSeesPending, "Both boundaries expose pending class and property DDL on this pin")
                assertTrue(result.diagnostics.rosterDifferences.isEmpty(), result.diagnostics.rosterDifferences.toString())

                a.createProperty("anotherKey", BOOLEAN)
                val inheritedKey = target("A", "anotherKey", contexts = arrayOf("Child" to shape))
                val later = compareYouTrackDbMigration(s, boundedTarget(), installedP + own + inheritedKey)
                val classes = listOf("A", "Child", "Inherited", "Pending")
                val views = classes.associateWith { name ->
                    val snapshot = later.bounded.actual.classes.getValue(name).effectiveProperties["anotherKey"]?.owner
                    val live = s.schema.getClass(name).getProperty("anotherKey")?.ownerClass?.name
                    snapshot to live
                }
                // On this engine pin the first snapshot read stays fixed while live DDL continues.
                assertEquals(mapOf("A" to (null to "A"), "Child" to (null to "A"),
                    "Inherited" to (null to "A"), "Pending" to (null to "A")), views)
                assertEquals(setOf("A", "Child", "Inherited", "Pending"), later.diagnostics.rosterDifferences)
                val changes = later.diagnostics.ownership.single { it.storageName == "anotherKey" }
                assertEquals("Context roster unavailable or disagrees", changes.unresolved)
                assertTrue(changes.differences.isEmpty())
                assertEquals(PresenceState.UNRESOLVED,
                    later.diagnostics.presence.getValue(Request("A", "anotherKey")).state)
                assertEquals(PresenceState.PRESENT, later.diagnostics.presence.getValue(p).state)
            } finally {
                tx.rollback()
            }
        }
    }

    @Test fun pendingNullThenFreshCommit() = pendingNull(commit = true)
    @Test fun pendingNullThenFreshRollback() = pendingNull(commit = false)

    private fun pendingNull(commit: Boolean) {
        seed()
        db.withTxSession { s ->
            for (name in listOf("A", "Child")) for (row in s.nativeRows(name)) row.removeProperty<Any?>("p")
        }
        db.withSession { s ->
            val tx = s.begin()
            try {
                val absent = compareYouTrackDbMigration(s, boundedTarget(), installedP).diagnostics.presence.getValue(p)
                assertEquals(PresenceState.ABSENT, absent.state)
                assertTrue(absent.witnesses.isEmpty())

                val descendant = s.nativeRows("Child").single { it.getProperty<Long>("localEntityId") == 0L }
                val rid = descendant.identity
                val physical = Physical(rid.collectionId, rid.collectionPosition)
                descendant.setProperty("p", null)
                val present = compareYouTrackDbMigration(s, boundedTarget(), installedP).diagnostics.presence.getValue(p)
                assertEquals(PresenceState.PRESENT, present.state)
                assertEquals(listOf(PresenceWitness("Child", physical, Member(PRESENT_NULL, true))), present.witnesses)
                assertEquals(PresenceState.ABSENT, absent.state)
                assertTrue(absent.witnesses.isEmpty())
                s.schema.getClass("A").createProperty("commitProbe", BOOLEAN)
                if (commit) tx.commit() else tx.rollback()
            } finally {
                s.activeTransactionOrNull?.rollback()
            }
        }
        observe { s ->
            val comparison = compareYouTrackDbMigration(s, boundedTarget(), installedP)
            val fresh = comparison.diagnostics.presence.getValue(p)
            assertTrue(comparison.diagnostics.rosterDifferences.isEmpty())
            assertEquals(commit, "commitProbe" in comparison.bounded.actual.classes.getValue("A").declaredProperties)
            assertEquals(commit, s.schema.getClass("A").getProperty("commitProbe") != null)
            assertEquals(if (commit) PresenceState.PRESENT else PresenceState.ABSENT, fresh.state)
            assertEquals(if (commit) listOf("Child" to PRESENT_NULL) else emptyList(),
                fresh.witnesses.map { it.concrete to it.member.state })
            val child = s.nativeRows("Child").single { it.getProperty<Long>("localEntityId") == 0L }
            assertEquals(commit, child.rawEntries.any { it.key == "p" && it.value.exists() })
        }
    }

    @Test
    fun deletingPendingWitnessClearsPresenceInSameTransaction() {
        seed()
        db.withSession { s ->
            val tx = s.begin()
            try {
                val slot = Request("A", "transientProbe")
                val inputs = listOf(target("A", "transientProbe", contexts = arrayOf("A" to string)))
                val pending = s.newVertex("A") as EntityImpl
                pending.setProperty("localEntityId", 19L)
                pending.setProperty("transientProbe", "pending")
                val present = compareYouTrackDbMigration(s, boundedTarget(), inputs).diagnostics.presence.getValue(slot)
                assertEquals(PresenceState.PRESENT, present.state)
                assertEquals(listOf(PresenceWitness("A", pending.physical(), Member(PRESENT_VALUE, true))), present.witnesses)
                pending.delete()
                val after = compareYouTrackDbMigration(s, boundedTarget(), inputs).diagnostics.presence.getValue(slot)
                assertEquals(PresenceState.ABSENT, after.state)
                assertTrue(after.witnesses.isEmpty())
                assertSame(tx, s.activeTransaction)
            } finally {
                tx.rollback()
            }
        }
    }

    @Test
    fun repeatedReadsAndInjectedFailurePreserveIndependentNativeState() {
        seed()
        db.withTxSession { s ->
            s.schema.createVertexClass("Indexed").setCustom("classId", "10")
                .also { it.createProperty("key", STRING) }
                .createIndex("retainedIndex", "NOTUNIQUE", "key")
            s.metadata.sequenceLibrary.createSequence("retainedSequence", DBSequence.SEQUENCE_TYPE.ORDERED,
                DBSequence.CreateParams().setStart(41).setIncrement(3))
        }

        var prepares = 0
        var applications = 0
        val model = object : ModelMetaDataImpl() {
            override fun prepare(): MutableMap<String, EntityMetaData> {
                prepares++
                return super.prepare()
            }

            override fun onPrepared(entities: MutableCollection<EntityMetaData>) {
                applications++
            }
        }.apply { entity("A") { property("p", "string") } }
        val desired = model.youTrackDbSchemaTarget()

        db.withSession { s ->
            val tx = s.begin()
            val configuration = requireNotNull(s.configuration)
            val flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED
            val previous = configuration.setValue(flag, false)
            try {
                assertFalse(configuration.getValueAsBoolean(flag))
                s.nativeRows("Child").single { it.getProperty<Long>("localEntityId") == 0L }.setProperty("p", "pending")
                tx.query("SELECT 1 AS value").use { sentinel ->
                    val before = s.independentState()
                    assertTrue(before.any { it.startsWith("index:retainedIndex:NOTUNIQUE:") })
                    assertTrue("sequence:RETAINEDSEQUENCE:ORDERED:41" in before)
                    assertTrue(before.any { it.startsWith("row:OSequence:") })
                    assertTrue(before.any { it.startsWith("row:Child:") && it.contains("p=pending") })
                    val registrations = s.activeQueries.toMap()
                    assertTrue(registrations.isNotEmpty())
                    val version = tx.mutationVersion
                    val status = tx.status
                    val hooks = s.hooks.toList()
                    val readOperation = s.effectiveReadAtomicOperation
                    assertTrue(hooks.isEmpty())
                    assertSame(tx.atomicOperation, readOperation)
                    var opened = 0
                    var closed = 0
                    var inventories = 0
                    var fail = false
                    var failInventory = false
                    val failure = CancellationException("injected iterator failure")
                    val inventoryFailure = CancellationException("injected inventory failure")
                    val reader = YouTrackDbMigrationEvidenceReader(object : Reads() {
                        override fun classes(schema: Schema): Collection<SchemaClass> {
                            inventories++
                            if (failInventory) throw inventoryFailure
                            return super.classes(schema)
                        }

                        override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
                            val cursor = super.open(session, collection).also { opened++ }
                            return object : Cursor by cursor {
                                override fun hasNext() = if (fail) throw failure else cursor.hasNext()
                                override fun close() = cursor.close().also { closed++ }
                            }
                        }
                    })
                    fun preserved(expectedReads: Int, expectedHooks: List<RecordHook> = hooks) {
                        assertSame(tx, s.activeTransaction)
                        assertTrue(tx.isActive)
                        assertEquals(version, tx.mutationVersion)
                        assertEquals(status, tx.status)
                        val nativeHooks = s.hooks.toList()
                        assertEquals(expectedHooks, nativeHooks)
                        expectedHooks.zip(nativeHooks).forEach { (expected, actual) -> assertSame(expected, actual) }
                        assertSame(readOperation, s.effectiveReadAtomicOperation)
                        assertSame(tx.atomicOperation, s.effectiveReadAtomicOperation)
                        assertEquals(before, s.independentState())
                        assertEquals(registrations.keys, s.activeQueries.keys)
                        registrations.forEach { (id, query) -> assertSame(query, s.activeQueries[id]) }
                        assertFalse(sentinel.isClosed)
                        assertEquals(0, prepares)
                        assertEquals(0, applications)
                        assertEquals(expectedReads, inventories)
                        assertTrue(opened > 0)
                        assertEquals(opened, closed)
                    }
                    repeat(2) { attempt ->
                        compareYouTrackDbMigration(s, desired, installedP, reader::read)
                        preserved(attempt + 1)
                    }
                    fail = true
                    assertSame(failure, assertFailsWith<CancellationException> {
                        compareYouTrackDbMigration(s, desired, installedP, reader::read)
                    })
                    preserved(3)
                    val hook = object : RecordHook {
                        override fun onUnregister() = Unit
                        override fun onTrigger(type: RecordHook.TYPE, record: DBRecord) = Unit
                    }
                    s.registerHook(hook)
                    try {
                        val expectedHooks = hooks + hook
                        assertEquals(expectedHooks, s.hooks.toList())
                        compareYouTrackDbMigration(s, desired, installedP, reader::read)
                        preserved(4, expectedHooks)

                        // With a hook installed the reader does not reach the cursor boundary.
                        failInventory = true
                        assertSame(inventoryFailure, assertFailsWith<CancellationException> {
                            compareYouTrackDbMigration(s, desired, installedP, reader::read)
                        })
                        preserved(5, expectedHooks)
                    } finally {
                        s.unregisterHook(hook)
                    }
                    assertEquals(1, sentinel.next().getProperty<Int>("value"))
                }
            } finally {
                configuration.setValue(flag, previous)
                tx.rollback()
            }
        }
    }

    private fun seed() = YouTrackDbMigrationEvidenceReaderTest.seedMigrationFixture(db)

    private fun <T> observe(block: (DatabaseSessionEmbedded) -> T): T = db.openSession().use { s ->
        s.beginReadOnly()
        try {
            block(s)
        } finally {
            s.activeTransaction.rollback()
        }
    }

    private fun RecordAbstract.physical() = Physical(identity.collectionId, identity.collectionPosition)

    private fun DatabaseSessionEmbedded.nativeRows(name: String) =
        schema.getClass(name).collectionIds.filter { it != -1 }.flatMap { id ->
            RecordIteratorCollection<EntityImpl>(this, id, true).use { cursor -> cursor.asSequence().toList() }
        }

    /** Native declarations, index metadata, sequence records and raw rows, separate from both readers. */
    private fun DatabaseSessionEmbedded.independentState(): List<String> = buildList {
        val session = this@independentState
        val configuration = requireNotNull(session.configuration)
        add("settings:${configuration.contextKeys.sorted().associateWith { configuration.getValue<Any?>(it, null) }}")
        add("active:${session.isActiveOnCurrentThread}:${session.isClosed}:${db.provider.skipSchemaApplication}")
        for (c in session.schema.classes.sortedBy { it.name }) {
            add("class:${c.name}:${c.superClassesNames}:${c.isAbstract}:${c.collectionIds.toList()}:" +
                c.customKeys.sorted().associateWith { c.getCustom(it) })
            for (property in c.declaredProperties.sortedBy { it.name }) {
                add("property:${c.name}:${property.name}:${property.type}:${property.linkedType}:${property.linkedClass?.name}:" +
                    "${property.isMandatory}:${property.isNotNull}:${property.min}:${property.max}:${property.defaultValue}")
            }
            for (index in (c as SchemaClassInternal).indexesInternal.sortedBy { it.name }) {
                val definition = index.definition
                add("index:${index.name}:${index.type}:${definition.className}:${definition.properties}:${definition.types.toList()}")
            }
        }
        for (name in session.metadata.sequenceLibrary.sequenceNames.sorted()) {
            val sequence = checkNotNull(session.metadata.sequenceLibrary.getSequence(name))
            add("sequence:$name:${sequence.sequenceType}:${sequence.current(session)}")
        }
        for (name in listOf("A", "Child", "B", "Empty", "Indexed", "OSequence")) {
            addAll(session.nativeRows(name).map { row ->
                val rid = row.identity
                val raw = row.rawEntries.filter { it.value.exists() }.associate { it.key to it.value.value }.toSortedMap()
                "row:$name:${rid.collectionId}:${rid.collectionPosition}:${row.version}:$raw"
            }.sorted())
        }
    }
}
