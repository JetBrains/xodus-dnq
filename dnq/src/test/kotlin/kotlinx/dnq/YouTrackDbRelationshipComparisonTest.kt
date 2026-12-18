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
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package kotlinx.dnq

import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as StoredType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader as ScalarReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.*
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.LinkFinding.*
import kotlinx.dnq.util.LinkStorageRole.*
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.*

class YouTrackDbRelationshipComparisonTest {
    private val label = "A__Employer_link"
    private val outgoing = "out_A__Employer_link"
    private val incoming = "in_A__Employer_link"
    private val a = use("A", "A", "link", "Employer", "X", label, setOf("A", "Child"))
    private val b = use("B", "B", "link", "Employer", "Y", "B__Employer_link", setOf("B"))
    private val aOrigin = RelationshipOrigin("A", DeclarationPropertyId("A", "link"))
    private val bOrigin = RelationshipOrigin("B", DeclarationPropertyId("B", "link"))
    private val identityA = RelationshipIdentity(aOrigin, "A__Employer_link")
    private val identityB = RelationshipIdentity(bOrigin, "B__Employer_link")
    private val aId = Physical(10, 1)
    private val xId = Physical(12, 3)
    private val yId = Physical(14, 4)
    private val eId = Physical(20, 5)
    private val model = setOf("A", "B", "Child", "X", "Y")
    private val scalar: YouTrackDbMigrationComparison = compareScalar(StoredType.STRING)

    @Test
    fun exactIdentityKeepsOriginInstalledSlotAndVisitOfCompatibleRepeats() {
        val installed = use("A", "Child", "link", "Employer", "X", label, setOf("Child"))
        val repeat = installed.copy(visit = LinkSlotId("X", "opposite"))
        val result = compare(stored(), installed, repeat)
        assertEquals(emptyList(), result.conflicts)
        assertEquals(listOf(aOrigin, aOrigin), result.claims.map { it.origin })
        assertEquals(listOf(LinkSlotId("Child", "link"), LinkSlotId("Child", "link")),
            result.claims.map { it.use.end.slot })
        assertEquals(listOf(LinkSlotId("Child", "link"), LinkSlotId("X", "opposite")),
            result.claims.map { it.use.visit })
        assertEquals(listOf(
            ExpectedLinkStorage(label, "out", EDGE_OUT, "Child"),
            ExpectedLinkStorage(label, "in", EDGE_IN, "X"),
            ExpectedLinkStorage("Child", outgoing, OUTGOING, label, _0_1),
            ExpectedLinkStorage("X", incoming, INCOMING, label)
        ), result.claims.first().requirements)
        val inherited = compare(stored(), a)
        assertEquals(emptyList(), inherited.diagnostics)
        assertEquals(LinkFieldCheck(ExpectedLinkStorage("A", outgoing, OUTGOING, label, _0_1), "Child",
            property("A", StoredType.LINKBAG, label), FieldOwnership.INHERITED),
            inherited.fields.single { it.context == "Child" })

        val casePeer = a.copy(label = "A__employer_link")
        val exact = compare(stored(), a, casePeer, bindings = emptyMap())
        assertEquals(listOf("A__Employer_link", "A__employer_link"), exact.claims.map { it.label })
        assertEquals(listOf(
            LinkDiagnostic(UNRESOLVED, "A__Employer_link", null, null),
            LinkDiagnostic(UNRESOLVED, "A__employer_link", null, null)
        ), exact.diagnostics)
    }

    @Test
    fun independentNewNamesAndIncompatibleRepeatsConflictWithoutHidingUnknownUses() {
        val independent = use("A", "B", "other", "Employer", "X", label, setOf("B"))
        val unresolved = a.copy(target = "Uncaptured", visit = LinkSlotId("X", "back"))
        val noName = a.copy(label = null, provenance = null, visit = LinkSlotId("B", "unknown"))
        val result = compare(stored(), a, independent, unresolved, noName, bindings = emptyMap())
        assertEquals(listOf(a.useIdentity(), independent.useIdentity(), unresolved.useIdentity()),
            result.conflicts.single().claims.map { it.use.useIdentity() })
        assertEquals(label to null, result.conflicts.single().let { it.owner to it.field })
        assertEquals(listOf(true, true, false, false), result.claims.map { it.resolved })
        assertTrue(LinkDiagnostic(UNRESOLVED, "A", "link", null) in result.diagnostics)
        val repeat = compare(stored(), a, a.copy(target = "Y"))
        assertEquals(listOf(aOrigin, aOrigin), repeat.conflicts.single().claims.map { it.origin })
        assertEquals(listOf("X", "Y"), repeat.conflicts.single().claims.map { it.requirements[1].referent })
    }

    @Test
    fun independentProjectedNamesConflictWithoutAnyRepeatOrBinding() {
        val independent = use("B", "B", "other", "Employer", "Y", label, setOf("B"))
        val result = compare(stored(), a, independent, bindings = emptyMap())
        assertEquals(listOf(Triple(label, null, listOf(a.useIdentity(), independent.useIdentity()))),
            result.conflicts.map { Triple(it.owner, it.field, it.claims.map { claim -> claim.use.useIdentity() }) })
    }

    @Test
    fun aLegacyLookalikeIsNotAReplacementForAVerifiedBinding() {
        val legacy = "Employer_link"
        val view: Evidence = stored(legacy)
        val schema = view.copy(edges = listOf(EdgeFact(legacy, eId, ref(aId), ref(xId))))
        val unknown = compare(schema, a, bindings = emptyMap())
        assertEquals(listOf(LinkDiagnostic(UNRESOLVED, label, null, null),
            LinkDiagnostic(UNRESOLVED, legacy, null, null)), unknown.diagnostics)
        assertEquals(emptyList(), unknown.fields)
        assertEquals(legacy, unknown.evidence.edges.single().concrete)

        val verified = compare(schema, a, bindings = mapOf(identityA to legacy))
        assertEquals(emptyList(), verified.diagnostics)
        assertEquals(listOf("out", "in", "out_Employer_link", "in_Employer_link"),
            verified.fields.map { it.requirement.name }.distinct())
    }

    @Test
    fun verifiedSourceStillIdentifiesACrossedTargetBesideAnUnverifiedExactName() {
        val name = "B__Employer_link"
        val view: Evidence = stored(name)
        val result = compare(view.copy(edges = listOf(EdgeFact(name, eId, ref(aId), ref(yId)))), a, b,
            bindings = mapOf(identityA to name))
        assertEquals(listOf(false), result.claims.filter { it.origin == bOrigin }.map { it.verified })
        assertTrue(LinkDiagnostic(UNRESOLVED, name, null, null) in result.diagnostics)
        assertEquals(listOf(LinkDiagnostic(REFERENT, name, "in", EDGE_IN, "X", "Y", eId)),
            result.diagnostics.filter { it.row == eId })
    }

    @Test
    fun verifiedOutShapeIsCheckedBesideAnUnverifiedIndependentClaim() {
        val view: Evidence = stored().replace(label, cls("E", prop("out", property(label, StoredType.LINKBAG, "A")),
            prop("in", property(label, StoredType.LINK, "X"))))
        val result = compare(view, a, b.copy(label = label))
        assertEquals(listOf(aOrigin, bOrigin), result.conflicts.single().claims.map { it.origin })
        assertEquals(listOf(LinkDiagnostic(UNRESOLVED, label, null, null),
            LinkDiagnostic(TYPE, label, "out", EDGE_OUT, "LINK", "LINKBAG")),
            result.diagnostics.filter { it.context == label })
    }

    @Test
    fun aPartialLegacyBindingDoesNotProveExclusiveOwnershipOrProjectedAbsence() {
        val shared = "Employer_link"
        val view: Evidence = stored(shared)
        val result = compare(view.copy(edges = listOf(EdgeFact(shared, eId, ref(Physical(13, 2)), ref(yId)))),
            a, b, bindings = mapOf(identityA to shared))
        assertEquals(listOf(false), result.claims.filter { it.origin == bOrigin }.map { it.verified })
        assertEquals(listOf(LinkDiagnostic(UNRESOLVED, shared, null, null, observed = "B", row = eId),
            LinkDiagnostic(UNRESOLVED, "B__Employer_link", null, null)),
            result.diagnostics.filter { it.row == eId || it.context == "B__Employer_link" })
    }

    @Test
    fun ambiguousPairingDoesNotHideAnIndependentlyWitnessedEdgeInAVertexRole() {
        val shared = "Employer_link"
        val view: Evidence = stored(shared)
        fun diagnostics(target: Physical) =
            compare(view.copy(edges = listOf(EdgeFact(shared, eId, ref(Physical(99, 2)), ref(target)))),
                a, b, bindings = mapOf(identityA to shared, identityB to shared)).diagnostics.filter { it.row == eId }
        val unresolved = LinkDiagnostic(UNRESOLVED, shared, null, null, row = eId)
        assertEquals(listOf(unresolved, LinkDiagnostic(REFERENT, shared, "in", EDGE_IN, "vertex", shared, eId)),
            diagnostics(eId))
        assertEquals(listOf(unresolved), diagnostics(Physical(99, 3)))
    }

    @Test
    fun sharedBindingSelectsTheSameDeclarationForBothEndpoints() {
        val shared = "Employer_link"
        val bindings = mapOf(identityA to shared, identityB to shared)
        val untyped: ClassFact = cls("E", prop("out", property(shared, StoredType.LINK)),
            prop("in", property(shared, StoredType.LINK)))
        val fixture: Evidence = stored(shared).replace(shared, untyped)
        fun paired(source: Endpoint, target: Endpoint, vararg uses: ExpectedLinkUse,
                   closed: Set<String> = model): YouTrackDbRelationshipComparison =
            compare(fixture.copy(edges = listOf(EdgeFact(shared, eId, source, target))), *uses,
                bindings = bindings, closed = closed)
        val correct = paired(ref(aId), ref(xId), a, b)
        assertEquals(emptyList(), correct.conflicts)
        assertEquals(emptyList(), correct.diagnostics.filter { it.row == eId })
        assertEquals(listOf(
            LinkDiagnostic(UNRESOLVED, shared, "out", EDGE_OUT, "A"),
            LinkDiagnostic(UNRESOLVED, shared, "in", EDGE_IN, "X"),
            LinkDiagnostic(UNRESOLVED, shared, "out", EDGE_OUT, "B"),
            LinkDiagnostic(UNRESOLVED, shared, "in", EDGE_IN, "Y")
        ), correct.diagnostics.filter { it.context == shared })
        assertEquals(listOf(LinkDiagnostic(REFERENT, shared, "in", EDGE_IN, "X", "Y", eId)),
            paired(ref(aId), ref(yId), a, b).diagnostics.filter { it.row == eId })
        assertEquals(emptyList(), paired(ref(Physical(13, 2)), ref(yId), a, b).diagnostics.filter { it.row == eId })
        assertEquals(listOf(LinkDiagnostic(REFERENT, shared, "in", EDGE_IN, "Y", "X", eId)),
            paired(ref(Physical(13, 2)), ref(xId), a, b).diagnostics.filter { it.row == eId })

        val unknown = LinkDiagnostic(UNRESOLVED, shared, null, null, row = eId)
        assertEquals(listOf(unknown),
            paired(ref(Physical(99, 2)), ref(yId), a, b).diagnostics.filter { it.row == eId })
        val incomplete = paired(ref(aId), ref(yId), a, b, closed = model - "B")
        assertEquals(emptyList(), incomplete.conflicts)
        assertEquals(listOf(unknown.copy(observed = "A")), incomplete.diagnostics.filter { it.row == eId })
        assertTrue(LinkDiagnostic(UNRESOLVED, shared, null, null) in incomplete.diagnostics)

        val overlap = paired(ref(aId), ref(yId), a, b.copy(effectiveSources = setOf("A", "B")))
        assertEquals(listOf(aOrigin, bOrigin), overlap.conflicts.single().claims.map { it.origin })
        assertEquals(listOf(unknown.copy(observed = "A")), overlap.diagnostics.filter { it.row == eId })
    }

    @Test
    fun closedSharedSourcesCanAllExcludeTheWitnessWithoutSelectingAPair() {
        val shared = "Employer_link"
        val bindings = mapOf(identityA to shared, identityB to shared)
        val view: Evidence = stored(shared)
        val fixture: Evidence = view.copy(edges = listOf(EdgeFact(shared, eId, ref(xId), ref(yId))))
        fun rowDiagnostics(vararg uses: ExpectedLinkUse, closed: Set<String> = model): List<LinkDiagnostic> =
            compare(fixture, *uses, bindings = bindings, closed = closed).diagnostics.filter { it.row == eId }

        val unresolved = LinkDiagnostic(UNRESOLVED, shared, null, null, observed = "X", row = eId)
        assertEquals(listOf(unresolved), rowDiagnostics(a, b, closed = model - "B"))
        val unverified = use("X", "X", "link", "Employer", "Y", "X__Employer_link", setOf("X"))
        assertEquals(listOf(unresolved), rowDiagnostics(a, b, unverified))
        assertEquals(listOf(unresolved,
            LinkDiagnostic(REFERENT, shared, "out", EDGE_OUT, "applicable source class", "X", eId)),
            rowDiagnostics(a, b))
    }

    @Test
    fun schemaOrderOwnersAndTypesAreSeparateFromRawReferentsAndScalarMatch() {
        val inheritedOut: Property = property("Mixin", StoredType.LINK, "X")
        val own = mapOf(prop("in", property(label, StoredType.LINKBAG, "Child")),
            prop("weight", property(label, StoredType.INTEGER)))
        val fixture: Evidence = stored().replace(label, ClassFact(listOf("E", "Mixin"), own, own + prop("out", inheritedOut)))
            .replace("Mixin", cls(null, prop("out", inheritedOut)))
        val result = compare(fixture.copy(edges = listOf(EdgeFact(label, eId, ref(yId), Endpoint.Unresolved("no RID")))), a)
        assertSame(scalar, result.scalar)
        assertEquals(emptyList(), result.scalar.bounded.differences)
        val wrongScalar: YouTrackDbMigrationComparison = compareScalar(StoredType.INTEGER)
        assertSame(wrongScalar, compare(fixture, a, scalarResult = wrongScalar).scalar)
        val wrongCode = wrongScalar.bounded.actual.classes.getValue("A").effectiveProperties.getValue("code")
        assertEquals(listOf(YouTrackDbSchemaDifference.PropertyValue("A", wrongCode, SchemaPropertyField.TYPE,
            StoredType.STRING, StoredType.INTEGER)), wrongScalar.bounded.differences)
        assertEquals(listOf(
            LinkDiagnostic(BASE, label, null, null, "E", "E, Mixin"),
            LinkDiagnostic(EXTRA, label, "weight", null, observed = label),
            LinkDiagnostic(OWNER, label, "out", EDGE_OUT, label, "Mixin"),
            LinkDiagnostic(REFERENT, label, "out", EDGE_OUT, "A", "X"),
            LinkDiagnostic(TYPE, label, "in", EDGE_IN, "LINK", "LINKBAG"),
            LinkDiagnostic(REFERENT, label, "in", EDGE_IN, "X", "Child"),
            LinkDiagnostic(REFERENT, label, "out", EDGE_OUT, "A", "Y", eId),
            LinkDiagnostic(UNRESOLVED, label, "in", EDGE_IN, "X", row = eId)
        ), result.diagnostics)
    }

    @Test
    fun physicalReferencesNeedVerticesNotJustACollectionOrRecordId() {
        val view: Evidence = stored()
        val witnessedInWrongRole = EdgeFact(label, eId, ref(eId), ref(Physical(12, 8)))
        val result = compare(view.copy(edges = listOf(witnessedInWrongRole)), a)
        assertEquals(listOf(
            LinkDiagnostic(REFERENT, label, "out", EDGE_OUT, "A", label, eId),
            LinkDiagnostic(UNRESOLVED, label, "in", EDGE_IN, "X", row = eId)
        ), result.diagnostics)
    }

    @Test
    fun rawStatesAndOwnerVariantsDoNotAuditMembershipOrImplyAReverseLink() {
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val shadow: Property = property("Child", StoredType.LINKLIST, label)
        val broken: Property = property("Unknown", StoredType.LINKBAG, label)
        val observed = listOf<LiveField?>(null, live(bag, ValueState.NULL, null), live(bag, ValueState.EMPTY),
            live(bag, ValueState.POPULATED), LiveField(Attribution.Unknown, null, ValueState.UNRESOLVED),
            live(bag, ValueState.POPULATED, PropertyTypeInternal.LINKLIST))
        val edge = EdgeFact(label, eId, ref(aId), ref(xId))
        val view: Evidence = stored()
        val fixture = view.copy(edges = listOf(edge), vertices = observed.mapIndexed { i, value ->
            VertexFact("A", Physical(10, i.toLong() + 2), if (value == null) emptyMap() else mapOf(outgoing to value))
        } + VertexFact("A", aId, mapOf(outgoing to live(bag, ValueState.EMPTY))) +
            VertexFact("X", xId, mapOf(incoming to live(property("X", StoredType.LINKBAG, label), ValueState.EMPTY))))
        val clean = compare(fixture, a)
        assertEquals(observed, clean.raw.filter { it.vertex in (2L..7L).map { n -> Physical(10, n) } }.map { it.field })
        assertEquals(listOf(
            LinkDiagnostic(UNRESOLVED, "A", outgoing, OUTGOING, row = Physical(10, 6)),
            LinkDiagnostic(TYPE, "A", outgoing, OUTGOING, "LINKBAG", "LINKLIST", Physical(10, 7))
        ), clean.diagnostics)
        assertEquals(listOf(aId to OUTGOING, xId to INCOMING),
            clean.raw.filter { it.vertex == aId || it.vertex == xId }.map { it.vertex to it.requirement.role })
        assertEquals(listOf(edge), clean.evidence.edges)
        assertEquals(listOf(LinkSlotId("A", "link")), clean.claims.map { it.use.end.slot })

        val wrong = compare(fixture.replace("Child", cls("A", prop(outgoing, shadow))).replace("X",
            ClassFact(listOf("V"), emptyMap(), mapOf(prop(incoming, broken)))), a)
        assertEquals(listOf(FieldOwnership.DECLARED, FieldOwnership.SHADOWED, FieldOwnership.UNKNOWN),
            wrong.fields.filter { it.requirement.role in listOf(OUTGOING, INCOMING) }.map { it.ownership })
        assertEquals(listOf(
            LinkDiagnostic(OWNER, "Child", outgoing, OUTGOING, "A", "Child"),
            LinkDiagnostic(TYPE, "Child", outgoing, OUTGOING, "LINKBAG", "LINKLIST"),
            LinkDiagnostic(UNRESOLVED, "X", incoming, INCOMING, "X", "Unknown")
        ), wrong.diagnostics.filter { it.row == null })
    }

    @Test
    fun missingEdgeNeedsAClosedNativeExtentAndNoUnboundAlternative() {
        val view: Evidence = Evidence(mapOf(fact("E", cls()), fact("V", cls()), fact("A", cls("V")),
            fact("X", cls("V"))), mapOf("E" to emptySet()), emptyList(), emptyMap(), emptyList())
        assertEquals(listOf(LinkDiagnostic(MISSING, label, null, null)),
            compare(view, a, bindings = emptyMap()).diagnostics)
        assertEquals(listOf(LinkDiagnostic(UNRESOLVED, label, null, null)),
            compare(view.copy(completedEdgeExtents = emptyMap()), a, bindings = emptyMap()).diagnostics)
    }

    @Test
    fun verifiedMissingLabelIsIndependentOfAnUnverifiedClaimForThatName() {
        val absent = "B__Employer_link"
        val legacy = "Employer_link"
        val view: Evidence = stored(legacy)
        val partial: Evidence = view.copy(completedEdgeExtents = view.completedEdgeExtents - legacy)
        val bindings = mapOf(identityA to absent)
        val missing = LinkDiagnostic(MISSING, absent, null, null)
        val unresolved = LinkDiagnostic(UNRESOLVED, absent, null, null)
        val unboundLegacy = LinkDiagnostic(UNRESOLVED, legacy, null, null)
        assertEquals(listOf(missing, unboundLegacy), compare(view, a, bindings = bindings).diagnostics)
        assertEquals(listOf(unresolved, unboundLegacy), compare(view, b, bindings = bindings).diagnostics)
        assertEquals(listOf(unresolved, unboundLegacy), compare(partial, a, b, bindings = bindings).diagnostics)

        val mixed = compare(view, a, b, bindings = bindings)
        assertEquals(listOf(aOrigin to true, bOrigin to false),
            mixed.claims.filter { it.label == absent }.map { it.origin to it.verified })
        assertEquals(listOf(missing, unresolved, unboundLegacy), mixed.diagnostics)
    }

    private fun coverageFixture(): Evidence {
        val rawUndeclared: LiveField = LiveField(Attribution.Undeclared, PropertyTypeInternal.LINKLIST, ValueState.EMPTY)
        val view: Evidence = stored().replace("A", cls("V")).replace("Child", cls("A"))
            .replace("Y", cls("V", prop(incoming, property("Y", StoredType.LINKBAG, label))))
            .replace("YChild", cls("Y"))
            .replace("EdgeChild", ClassFact(listOf(label), emptyMap(), mapOf(
                prop("out", property(label, StoredType.LINK, "A")), prop("in", property(label, StoredType.LINK, "X")))))
        return view.copy(completedVertexExtents = view.completedVertexExtents + ("YChild" to setOf(15)),
            completedEdgeExtents = view.completedEdgeExtents + ("EdgeChild" to setOf(21)),
            vertices = view.vertices.map { if (it.id == aId) it.copy(fields = mapOf(outgoing to rawUndeclared)) else it })
    }

    @Test
    fun missingAndExtraRequireRelevantSubtypeCoverage() {
        val fixture: Evidence = coverageFixture()
        val missing = listOf(LinkDiagnostic(MISSING, "A", outgoing, OUTGOING, "A"),
            LinkDiagnostic(MISSING, "Child", outgoing, OUTGOING, "A"))
        val extra = LinkDiagnostic(EXTRA, "Y", incoming, INCOMING, observed = "Y")
        val form = LinkDiagnostic(TYPE, "A", outgoing, OUTGOING, "LINKBAG", "LINKLIST", aId)
        val complete = compare(fixture, a)
        assertEquals(listOf(missing[0], form, missing[1], extra), complete.diagnostics)
        assertEquals(FieldOwnership.UNDECLARED, complete.fields.first { it.context == "A" }.ownership)
        assertEquals(LiveField(Attribution.Undeclared, PropertyTypeInternal.LINKLIST, ValueState.EMPTY),
            complete.raw.single { it.vertex == aId }.field)

        val partial = compare(fixture.copy(completedVertexExtents = fixture.completedVertexExtents - "Child" - "YChild",
            completedEdgeExtents = fixture.completedEdgeExtents - "EdgeChild"), a)
        assertEquals(listOf(LinkDiagnostic(UNRESOLVED, label, null, null, "complete edge extent"),
            LinkDiagnostic(UNRESOLVED, "A", outgoing, OUTGOING, "complete vertex extent"),
            missing[0].copy(finding = UNRESOLVED), form, missing[1].copy(finding = UNRESOLVED),
            extra.copy(finding = UNRESOLVED)), partial.diagnostics)
    }

    @Test
    fun anUnscannedUnexpectedOwnerSubtypeDoesNotProveExtraAdjacency() {
        val view: Evidence = coverageFixture()
        val partial = compare(view.copy(completedVertexExtents = view.completedVertexExtents - "YChild"), a)
        assertEquals(listOf(LinkDiagnostic(UNRESOLVED, "Y", incoming, INCOMING, observed = "Y")),
            partial.diagnostics.filter { it.context == "Y" || it.context == label })
    }

    @Test
    fun anUnscannedEdgeSubtypeLeavesPayloadProvenButExtrasUnresolved() {
        val view: Evidence = coverageFixture().replace(label, cls("E",
            prop("out", property(label, StoredType.LINK, "A")), prop("in", property(label, StoredType.LINK, "X")),
            prop("weight", property(label, StoredType.INTEGER))))
        val partial = compare(view.copy(completedEdgeExtents = view.completedEdgeExtents - "EdgeChild"), a)
        val payload = LinkDiagnostic(PAYLOAD, label, "weight", null, observed = label)
        assertEquals(listOf(LinkDiagnostic(UNRESOLVED, label, null, null, "complete edge extent"),
            payload, LinkDiagnostic(UNRESOLVED, "Y", incoming, INCOMING, observed = "Y")),
            partial.diagnostics.filter { it.context == "Y" || it.context == label })
        assertEquals(listOf(payload.copy(finding = EXTRA)), compare(view, a).diagnostics.filter { it.context == label })
    }

    open class Base(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Base>("HelperBase", storeContainer = PreparationNoStore)
        val inherited by xdLink0_1(Destination, dbPropertyName = "same")
    }
    class Local(entity: Entity) : Base(entity) {
        companion object : XdNaturalEntityType<Local>("HelperLocal", storeContainer = PreparationNoStore) {
            override val compositeIndices: List<List<KProperty1<Local, *>>> get() = error("Use captured facts")
        }
        val local by xdLink0_1(Destination, dbPropertyName = "same")
    }
    class Indexed(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Indexed>("Index_Shared", storeContainer = PreparationNoStore) {
            override val compositeIndices = listOf(listOf(Indexed::code, Indexed::target), listOf(Indexed::code))
        }
        val code by xdStringProp()
        val target by xdLink0_1(Destination)
    }
    class Destination(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Destination>("Destination", storeContainer = PreparationNoStore)
    }

    @Test
    fun projectedInheritedAndLocalSameTargetConflictButCompatibleIndexRepeatsDoNot() = withPreparationHierarchy {
        XdModel.registerNode(Destination)
        val local = XdModel.registerNode(Local)
        val helper = "same_targetEntityId"
        val declared: Property = property("HelperLocal", StoredType.LINKBAG, "Destination")
        val addresses = listOf(IndexFieldAddress("HelperLocal", 0, 0), IndexFieldAddress("HelperLocal", 0, 1),
            IndexFieldAddress("HelperLocal", 1, 0), IndexFieldAddress("HelperLocal", 1, 1))
        val base = LinkSlotId("HelperBase", "inherited")
        val second = LinkSlotId("HelperLocal", "local")
        val witnesses: Evidence = Evidence(mapOf(fact("V", cls()), fact("HelperBase", cls("V")),
            fact("HelperLocal", cls("HelperBase", prop(helper, declared))), fact("Destination", cls("V"))),
            emptyMap(), emptyList(), mapOf("V" to emptySet(), "HelperBase" to setOf(2),
                "HelperLocal" to setOf(3), "Destination" to setOf(4)), emptyList())
        for ((key, slots) in listOf("local" to listOf(base, second, base, second),
                "inherited" to List(4) { base })) {
            val capture = XdModel.captureModelDeclarations(null, INDEXES.at(local,
                ExplicitIndexFacts(arrayOf("inherited", key), arrayOf("inherited", key))))
            val classes = setOf("HelperBase", "HelperLocal", "Destination")
            val result = compareYouTrackDbRelationships(scalar, capture.expectedRelationshipTarget(), classes, classes,
                RelationshipView(witnesses, installedIndexes = mapOf(addresses[0] to "installed")))
            assertEquals(addresses, result.dependencies.keys.toList())
            assertEquals(slots, result.dependencies.values.map { it.claims.single().use.end.slot })
            assertEquals(listOf("installed", null, null, null), result.dependencies.values.map { it.installedIndex })
            assertEquals(listOf(LinkFieldCheck(ExpectedLinkStorage("HelperLocal", helper, INDEX_HELPER, "Destination"),
                "HelperLocal", declared, FieldOwnership.DECLARED)), result.fields.filter { it.requirement.role == INDEX_HELPER })
            assertEquals(emptyList(), result.diagnostics.filter { it.role == INDEX_HELPER })
            if (key == "local") {
                val conflict = result.conflicts.single()
                assertEquals("HelperLocal" to helper, conflict.owner to conflict.field)
                assertEquals(listOf(base, second), conflict.claims.map { it.use.end.slot })
                assertEquals(listOf("Destination", "Destination"), conflict.claims.map { it.use.target })
            } else assertEquals(emptyList(), result.conflicts)

            val inherited: Property = property("HelperBase", StoredType.LINKBAG, "Destination")
            val wrong: Evidence = witnesses.replace("HelperBase", cls("V", prop(helper, inherited)))
                .replace("HelperLocal", ClassFact(listOf("HelperBase"), emptyMap(), mapOf(prop(helper, inherited))))
            assertEquals(listOf(LinkDiagnostic(OWNER, "HelperLocal", helper, INDEX_HELPER, "HelperLocal", "HelperBase")),
                compareYouTrackDbRelationships(scalar, capture.expectedRelationshipTarget(), classes, classes,
                    RelationshipView(wrong)).diagnostics.filter { it.role == INDEX_HELPER })
        }
    }

    @Test
    fun aLinkDependentCompositeKeepsItsScalarCompanionAndOnlySuppliedAssociations() = withPreparationHierarchy {
        XdModel.registerNode(Destination)
        val indexed = XdModel.registerNode(Indexed)
        val capture = XdModel.captureModelDeclarations(null, INDEXES.at(indexed,
            ExplicitIndexFacts(arrayOf("code", "target"), arrayOf("code"))))
        val scalarField = IndexFieldAddress("Index_Shared", 0, 0)
        val linkField = IndexFieldAddress("Index_Shared", 0, 1)
        val classes = setOf("Index_Shared", "Destination")
        val result = compareYouTrackDbRelationships(scalar, capture.expectedRelationshipTarget(), classes, classes,
            RelationshipView(stored(), installedIndexes = mapOf(scalarField to "installed")))
        assertEquals(listOf(scalarField, linkField), result.dependencies.keys.toList())
        assertEquals(listOf(IndexFieldDeclaration("code", true), IndexFieldDeclaration("target", false)),
            result.dependencies.values.map { it.declaration.field })
        assertEquals(listOf(null, LinkSlotId("Index_Shared", "target")),
            result.dependencies.values.map { it.declaration.link })
        assertEquals(listOf("installed", null), result.dependencies.values.map { it.installedIndex })
    }

    private val helper = "same_targetEntityId"

    private fun withIndexedHelper(ownerProperty: Property, check: (ExpectedRelationshipTarget, Evidence, Set<String>) -> Unit) =
        withPreparationHierarchy {
            XdModel.registerNode(Destination)
            val local = XdModel.registerNode(Local)
            val capture = XdModel.captureModelDeclarations(null, INDEXES.at(local, ExplicitIndexFacts(arrayOf("inherited"))))
            val classes = setOf("HelperBase", "HelperLocal", "HelperChild", "Destination")
            val view: Evidence = Evidence(mapOf(fact("V", cls()), fact("HelperBase", cls("V")),
                fact("HelperLocal", cls("HelperBase", prop(helper, ownerProperty))),
                fact("HelperChild", ClassFact(listOf("HelperLocal"), emptyMap(), mapOf(prop(helper, ownerProperty)))),
                fact("Destination", cls("V"))), emptyMap(), emptyList(),
                mapOf("V" to emptySet(), "HelperBase" to setOf(2), "HelperLocal" to setOf(3),
                    "Destination" to setOf(4), "HelperChild" to setOf(5)), emptyList())
            check(capture.expectedRelationshipTarget(), view, classes)
        }

    @Test
    fun coveredSubtypeInheritsOrShadowsTheIndexHelperWithoutItsOwnIndex() =
        withIndexedHelper(property("HelperLocal", StoredType.LINKBAG, "Destination")) { target, view, classes ->
            val shadow: Property = property("HelperChild", StoredType.LINKBAG, "HelperBase")
            val wrong: Evidence = view.replace("HelperChild", cls("HelperLocal", prop(helper, shadow)))
            val shadowed = compareYouTrackDbRelationships(scalar, target, classes, classes, RelationshipView(wrong))
            assertEquals(listOf(LinkDiagnostic(OWNER, "HelperChild", helper, INDEX_HELPER, "HelperLocal", "HelperChild"),
                LinkDiagnostic(REFERENT, "HelperChild", helper, INDEX_HELPER, "Destination", "HelperBase")),
                shadowed.diagnostics.filter { it.role == INDEX_HELPER })
            val inherited = compareYouTrackDbRelationships(scalar, target, classes, classes, RelationshipView(view))
            assertEquals(emptyList(), inherited.diagnostics.filter { it.role == INDEX_HELPER })
            assertEquals(LinkFieldCheck(ExpectedLinkStorage("HelperLocal", helper, INDEX_HELPER, "Destination"),
                "HelperChild", property("HelperLocal", StoredType.LINKBAG, "Destination"), FieldOwnership.INHERITED),
                inherited.fields.single { it.context == "HelperChild" && it.requirement.role == INDEX_HELPER })
            assertEquals(emptyList(), inherited.raw.filter { it.requirement.role == INDEX_HELPER })
        }

    @Test
    fun helperRejectsLinkListEvenWithTheRightOwnerAndTarget() =
        checkHelperShape(StoredType.LINKLIST, "Destination", TYPE, "LINKBAG", "LINKLIST")

    @Test
    fun helperRejectsTheWrongTargetEvenWithTheRightOwnerAndBagType() =
        checkHelperShape(StoredType.LINKBAG, "HelperBase", REFERENT, "Destination", "HelperBase")

    private fun checkHelperShape(type: StoredType, referent: String, finding: LinkFinding, expected: String, actual: String) =
        withIndexedHelper(property("HelperLocal", type, referent)) { target, view, classes ->
            val result = compareYouTrackDbRelationships(scalar, target, classes, classes, RelationshipView(view))
            assertEquals(listOf(LinkDiagnostic(finding, "HelperLocal", helper, INDEX_HELPER, expected, actual)),
                result.diagnostics.filter { it.role == INDEX_HELPER && it.context == "HelperLocal" })
        }

    @Test
    fun outgoingLimitsUseIndependentLiteralsForEveryRange() {
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val ranges = listOf(
            _0_1 to bag.copy(min = "0", max = "1", mandatory = false, notNull = false),
            _1 to bag.copy(min = "1", max = "1", mandatory = true, notNull = true),
            _0_n to bag.copy(min = "0", max = null, mandatory = false, notNull = true),
            _1_n to bag.copy(min = "1", max = null, mandatory = true, notNull = true)
        )
        for ((range, storedBag) in ranges) {
            fun check(readback: Property, vararg expected: LinkDiagnostic) =
                assertEquals(expected.toList(), compare(withOutgoing(storedBag = readback), a.withRange(range)).outgoingLimits,
                    "$range against $readback")

            check(storedBag)
            check(storedBag.copy(min = null), limit(MINIMUM, storedBag.min, null))
            if (range == _1) {
                check(storedBag.copy(min = "0"), limit(MINIMUM, "1", "0"))
                check(storedBag.copy(max = "5"), limit(MAXIMUM, "1", "5"))
            }
            val wrongMax = if (storedBag.max == "1") null else "1"
            check(storedBag.copy(max = wrongMax), limit(MAXIMUM, storedBag.max, wrongMax))
            check(storedBag.copy(mandatory = !storedBag.mandatory),
                limit(MANDATORY, storedBag.mandatory.toString(), (!storedBag.mandatory).toString()))
            if (range == _1 || range == _1_n) {
                check(storedBag.copy(notNull = false), limit(NOT_NULL, "true", "false"))
            } else {
                val optional: Property = storedBag.copy(notNull = !storedBag.notNull)
                val result = compare(withOutgoing(storedBag = optional), a.withRange(range))
                assertEquals(emptyList(), result.outgoingLimits)
                assertEquals(optional, result.fields.single { it.context == "A" && it.requirement.role == OUTGOING }.property)
            }
        }
    }

    @Test
    fun outgoingLimitsRequireVerifiedDirectionAndCompatibleStoredMetadata() {
        val exactBag: Property = property("A", StoredType.LINKBAG, label)
        val exact: Evidence = withOutgoing(storedBag = exactBag.copy(min = "0"))
        assertEquals(listOf(limit(MAXIMUM, "1", null)), compare(exact, a).outgoingLimits)
        assertEquals(listOf(limit(UNRESOLVED)), compare(exact, a, bindings = emptyMap()).outgoingLimits)

        val legacy = "Employer_link"
        val name = "out_Employer_link"
        val bag: Property = property("A", StoredType.LINKBAG, legacy)
        val observed: Property = bag.copy(min = "0")
        val verified = mapOf(identityA to legacy)
        val fixture: Evidence = withOutgoing(stored(legacy), observed, name)
        val max = limit(MAXIMUM, "1", null, name = name)
        val unknown = limit(UNRESOLVED, name = name)
        assertEquals(listOf(max), compare(fixture, a, bindings = verified).outgoingLimits)
        assertEquals(listOf(limit(UNRESOLVED)), compare(fixture, a, bindings = emptyMap()).outgoingLimits)
        val unresolved = listOf(unknown, unknown.copy(context = "Child"))
        val incomingOnA: Evidence = fixture.replace("A", cls("V", prop("in_Employer_link", observed)))
        val incomingOnly: Evidence = incomingOnA.replace("Child", cls("A"))
        assertEquals(unresolved, compare(incomingOnly, a, bindings = verified).outgoingLimits)
        val invalidBags: List<Property> = listOf(observed.copy(type = StoredType.LINKLIST),
            observed.copy(linkedType = StoredType.STRING), observed.copy(linkedClass = label))
        for (bad: Property in invalidBags) {
            assertEquals(unresolved, compare(withOutgoing(fixture, bad, name), a, bindings = verified).outgoingLimits)
        }
        val classLookalike: Evidence = fixture.replace(legacy, cls("V"))
        assertEquals(unresolved, compare(classLookalike, a, bindings = verified).outgoingLimits)
        val childFirst = a.copy(effectiveSources = linkedSetOf("Child", "A"))
        assertEquals(unresolved.reversed(), compare(classLookalike, childFirst, bindings = verified).outgoingLimits)
        assertEquals(unresolved, compare(classLookalike, childFirst, bindings = verified, closed = model - "A").outgoingLimits)
        val noReferent = compare(withOutgoing(fixture, observed.copy(linkedClass = null), name), a, bindings = verified)
        assertEquals(listOf(unknown, max), noReferent.outgoingLimits)
    }

    @Test
    fun reciprocalEndNeedsItsOwnOutgoingBag() {
        val back = use("X", "X", "back", "Employee", "A", "X__Employee_link", setOf("X")).withRange(_1_n)
        val backIdentity = RelationshipIdentity(RelationshipOrigin("X", DeclarationPropertyId("X", "back")), "X__Employee_link")
        val bindings = mapOf(identityA to label, backIdentity to "X__Employee_link")
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val view: Evidence = withOutgoing(storedBag = bag.copy(min = "0", max = "1")).replace("X__Employee_link", cls("E"))
        val complete = view.copy(completedEdgeExtents = view.completedEdgeExtents + ("X__Employee_link" to setOf(22)))
        val unmatched = compare(complete, a, back, bindings = bindings)
        assertEquals(listOf(limit(UNRESOLVED, owner = "X", name = "out_X__Employee_link")), unmatched.outgoingLimits)
        val backBag: Property = property("X", StoredType.LINKBAG, "X__Employee_link")
        val x: ClassFact = complete.classes.getValue("X")
        val fields = x.declared + ("out_X__Employee_link" to backBag.copy(min = "1", notNull = true))
        val matched = compare(complete.replace("X", x.copy(declared = fields, effective = fields)), a, back, bindings = bindings)
        assertEquals(listOf(limit(MANDATORY, "true", "false", "X", "out_X__Employee_link")), matched.outgoingLimits)
    }

    @Test
    fun outgoingLimitsFollowTheActualOwnerButNotAnInheritedShadow() {
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val observed: Property = bag.copy(min = "0")
        val inheritedUse = use("A", "Child", "link", "Employer", "X", label, setOf("Child"))
        val view: Evidence = withOutgoing(storedBag = observed)
        val drift = limit(MAXIMUM, "1", null)
        assertEquals(listOf(drift), compare(view, a, inheritedUse).outgoingLimits)
        assertEquals(listOf(drift), compare(view, inheritedUse).outgoingLimits)
        val grandchild = inheritedUse.copy(end = inheritedUse.end.copy(slot = LinkSlotId("Grandchild", "link")),
            effectiveSources = setOf("Grandchild"))
        val shadow = prop(outgoing, observed.copy(owner = "Child"))
        val withShadow: Evidence = view.replace("Child", cls("A", shadow))
        val sameName: Evidence = withShadow.replace("Grandchild", ClassFact(listOf("Child"), emptyMap(), mapOf(shadow)))
        val grandchildTarget = ExpectedRelationshipTarget(mapOf(label to ExpectedLinkEdge("E", listOf(grandchild),
            LinkProjectionStatus.RESOLVED, emptyList())), emptyList(), emptyList(), emptyMap())
        val sources = model + "Grandchild"
        val result = compareYouTrackDbRelationships(scalar, grandchildTarget, sources, sources,
            RelationshipView(sameName, mapOf(identityA to label)))
        assertTrue(result.claims.single().resolved)
        assertEquals(FieldOwnership.INHERITED, result.fields.single { it.requirement.role == OUTGOING }.ownership)
        assertEquals(listOf(limit(UNRESOLVED, owner = "Grandchild")), result.outgoingLimits)
        val unresolvedChild = listOf(limit(UNRESOLVED, owner = "Child"))
        val localShadow = compare(withShadow, inheritedUse)
        assertTrue(localShadow.claims.single().resolved)
        assertEquals(FieldOwnership.SHADOWED, localShadow.fields.single { it.requirement.role == OUTGOING }.ownership)
        assertEquals(unresolvedChild, localShadow.outgoingLimits)
        assertEquals(unresolvedChild,
            compare(view.replace("Child", cls("V", prop(outgoing, observed))), inheritedUse).outgoingLimits)
        val inconsistent = ClassFact(listOf("A"), emptyMap(), mapOf(prop(outgoing, observed.copy(max = "1"))))
        assertEquals(unresolvedChild, compare(view.replace("Child", inconsistent), inheritedUse).outgoingLimits)
    }

    @Test
    fun conflictingOutgoingReadbacksDoNotOverrideEachOther() {
        val initial: Property = property("A", StoredType.LINKBAG, label)
        val bag: Property = initial.copy(min = "0")
        val view: Evidence = withOutgoing(storedBag = bag).replace("B",
            cls("V", prop(outgoing, bag.copy(owner = "B", max = "5"))))
        val bindings = mapOf(identityA to label, identityB to label)
        val driftB = limit(MAXIMUM, "1", "5", owner = "B")
        assertEquals(listOf(limit(MAXIMUM, "1", null), driftB), compare(view, a, b, bindings = bindings).outgoingLimits)
        val child = ClassFact(listOf("A"), emptyMap(), mapOf(prop(outgoing, bag.copy(max = "1"))))
        assertEquals(listOf(limit(UNRESOLVED, owner = "Child"), limit(UNRESOLVED), driftB),
            compare(view.replace("Child", child), a, b, bindings = bindings).outgoingLimits)
    }

    @Test
    fun incompleteAncestryCanContestOnlyTheReadbackOfItsKnownOwner() {
        val initial: Property = property("A", StoredType.LINKBAG, label)
        val bag: Property = initial.copy(min = "0")
        val otherLabel = "B__Employer_link"
        val otherName = "out_B__Employer_link"
        val view: Evidence = withOutgoing(storedBag = bag)
            .replace("B", cls("V", prop(otherName, bag.copy(owner = "B", linkedClass = otherLabel, max = "5"))))
            .replace(otherLabel, cls("E"))
        val bindings = mapOf(identityA to label, identityB to otherLabel)
        val unknown = listOf(limit(UNRESOLVED), limit(UNRESOLVED, owner = "Child"))
        val driftA = limit(MAXIMUM, "1", null)
        val independent = listOf(limit(UNRESOLVED, owner = "B", name = otherName),
            limit(MAXIMUM, "1", "5", owner = "B", name = otherName))
        val child = ClassFact(listOf("A", "Missing"), emptyMap(), mapOf(prop(outgoing, bag)))
        fun readback(property: Property) = compare(
            view.replace("Child", child.copy(effective = mapOf(prop(outgoing, property)))), a, b, bindings = bindings
        ).outgoingLimits
        assertEquals(unknown + driftA + independent, readback(bag))
        val competing: Property = bag.copy(max = "1")
        for (lookalike: Property in listOf(competing.copy(type = StoredType.LINKLIST),
            competing.copy(linkedType = StoredType.STRING), competing.copy(linkedClass = "E"),
            competing.copy(owner = "B"))) {
            assertEquals(unknown + driftA + independent, readback(lookalike))
        }
        assertEquals(unknown + independent, readback(competing))
    }

    @Test
    fun omittedIntermediateCanContestOneSettingDespiteIncompleteAncestry() {
        val declared: Property = property("A", StoredType.LINKBAG, label)
        val bag: Property = declared.copy(min = "1")
        val otherLabel = "B__Employer_link"
        val otherName = "out_B__Employer_link"
        val view: Evidence = withOutgoing(storedBag = bag)
            .replace("B", cls("V", prop(otherName, bag.copy(owner = "B", linkedClass = otherLabel, min = "0", max = "5"))))
            .replace(otherLabel, cls("E"))
        val complete: Evidence = view.copy(completedVertexExtents = view.completedVertexExtents + ("Mid" to emptySet()),
            completedEdgeExtents = view.completedEdgeExtents + (otherLabel to emptySet()))
        val bindings = mapOf(identityA to label, identityB to otherLabel)
        val unknownA = limit(UNRESOLVED)
        val unknownChild = limit(UNRESOLVED, owner = "Child")
        val minA = limit(MINIMUM, "0", "1")
        val maxA = limit(MAXIMUM, "1", null)
        val maxB = limit(MAXIMUM, "1", "5", "B", otherName)
        val unknownB = limit(UNRESOLVED, owner = "B", name = otherName)
        fun checkView(midBases: List<String>, childBases: List<String>, mid: Property?,
                      vararg uses: ExpectedLinkUse): List<LinkDiagnostic> {
            val midFields: Map<String, Property> = if (mid == null) emptyMap() else mapOf(prop(outgoing, mid))
            val fixture: Evidence = complete.replace("Mid", ClassFact(midBases, emptyMap(), midFields))
                .replace("Child", ClassFact(childBases, emptyMap(), mapOf(prop(outgoing, bag))))
            return compare(fixture, *(uses.takeIf { it.isNotEmpty() } ?: arrayOf(a, b)), bindings = bindings).outgoingLimits
        }
        val singlePath = listOf("Mid")
        val missingAtLeaf = listOf("Mid", "Missing")
        val missingAtMid = listOf("A", "Missing")
        val throughA = listOf("A")
        assertEquals(listOf(minA, maxA, maxB), checkView(throughA, singlePath, bag))
        val contradiction: Property = bag.copy(max = "1")
        assertEquals(listOf(unknownChild, unknownA, minA, maxB), checkView(throughA, singlePath, contradiction))
        val incomplete = listOf(unknownA, unknownChild, minA)
        assertEquals(incomplete + listOf(maxA, unknownB, maxB), checkView(throughA, missingAtLeaf, bag))
        assertEquals(incomplete + listOf(unknownB, maxB), checkView(throughA, missingAtLeaf, contradiction))
        assertEquals(listOf(unknownB, maxB) + incomplete, checkView(throughA, missingAtLeaf, contradiction, b, a))
        assertEquals(incomplete + listOf(unknownB, maxB), checkView(missingAtMid, singlePath, bag.copy(max = "5")))
        assertEquals(incomplete + listOf(maxA, unknownB, maxB), checkView(throughA, missingAtLeaf, null))
        assertEquals(listOf(unknownChild, unknownA, minA, maxB),
            checkView(listOf("A", "Mid"), singlePath, contradiction))
    }

    @Test
    fun ambiguousLeafDoesNotEraseKnownReadbackOnAnAlternateBranch() {
        val declared: Property = property("A", StoredType.LINKBAG, label)
        val bag: Property = declared.copy(min = "1", max = "5")
        val conflicting: Property = bag.copy(max = null)
        val view: Evidence = withOutgoing(storedBag = bag)
        val complete: Evidence = view.copy(completedVertexExtents = view.completedVertexExtents +
            listOf("Left", "Mid", "Other").associateWith { emptySet<Int>() })
        fun inherited(bases: List<String>, readback: Property?): ClassFact =
            ClassFact(bases, emptyMap(), if (readback == null) emptyMap() else mapOf(prop(outgoing, readback)))
        val parents = listOf("Left", "Other", "Mid")
        val fork: Evidence = complete.replace("Left", inherited(listOf("A"), bag))
            .replace("Other", cls("V", prop(outgoing, bag.copy(owner = "Other"))))
            .replace("Child", inherited(parents, bag))
        val expected = listOf(limit(UNRESOLVED, owner = "Child"), limit(MINIMUM, "0", "1"))
        val max = limit(MAXIMUM, "1", "5")
        fun withMid(readback: Property?): Evidence = fork.replace("Mid", inherited(listOf("A"), readback))
        assertEquals(expected + max, compare(withMid(null), a).outgoingLimits)
        for (incompatible: Property in listOf(
            conflicting.copy(type = StoredType.LINKLIST), conflicting.copy(linkedType = StoredType.STRING),
            conflicting.copy(linkedClass = "E"), conflicting.copy(owner = "Other"), bag
        )) {
            assertEquals(expected + max, compare(withMid(incompatible), a).outgoingLimits)
        }
        val contested: Evidence = withMid(conflicting)
        val disputed = listOf(limit(UNRESOLVED, owner = "Child"), limit(UNRESOLVED), limit(MINIMUM, "0", "1"))
        assertEquals(disputed, compare(contested, a).outgoingLimits)
        val reordered = a.copy(effectiveSources = linkedSetOf("Child", "A"))
        assertEquals(disputed, compare(contested.replace("Child", inherited(parents.reversed(), bag)), reordered).outgoingLimits)
        val diamond = listOf("Left", "Mid")
        assertEquals(listOf(expected.last(), max),
            compare(withMid(bag).replace("Child", inherited(diamond, bag)), a).outgoingLimits)
        assertEquals(disputed, compare(contested.replace("Child", inherited(diamond, bag)), a).outgoingLimits)
        val locallyShadowed: Evidence = fork.replace("Mid", ClassFact(listOf("A"),
            mapOf(prop(outgoing, bag.copy(owner = "Mid"))), mapOf(prop(outgoing, conflicting))))
        assertEquals(expected + max, compare(locallyShadowed, a).outgoingLimits)
        val ambiguousMid: Evidence = fork.replace("Mid", inherited(listOf("A", "Other"), conflicting))
        assertEquals(expected + max, compare(ambiguousMid, a).outgoingLimits)

        val inheritedUse = use("A", "Child", "link", "Employer", "X", label, setOf("Child"))
        val incomplete: Evidence = withMid(bag).replace("Child", inherited(listOf("Mid", "Missing"), bag))
        assertEquals(listOf(limit(UNRESOLVED, owner = "Child")), compare(incomplete, inheritedUse).outgoingLimits)
    }

    @Test
    fun mixedRolePathsExposeVertexReadbacksButCannotTestifyThemselves() {
        val initial: Property = property("A", StoredType.LINKBAG, label)
        val declared: Property = initial.copy(min = "1", max = "5")
        val contradiction: Property = declared.copy(max = null)
        val other: Property = declared.copy(owner = "Other")
        val separate: Property = declared.copy(owner = "B", min = "0", max = "7")
        val view: Evidence = withOutgoing(storedBag = declared)
            .replace("Other", cls("V", prop(outgoing, other)))
            .replace("B", cls("V", prop(outgoing, separate)))
        val complete: Evidence = view.copy(completedVertexExtents = view.completedVertexExtents +
            listOf("Left", "Mid", "Other", "Mixed").associateWith { emptySet<Int>() })
        fun inherited(bases: List<String>, readback: Property): ClassFact =
            ClassFact(bases, emptyMap(), mapOf(prop(outgoing, readback)))
        val fork: Evidence = complete.replace("Left", inherited(listOf("A"), declared))
        val bindings = mapOf(identityA to label, RelationshipIdentity(bOrigin, label) to label)
        val disjoint = b.copy(label = label)
        fun checkPath(parents: List<String>, mid: Property, leaf: Property = declared): List<LinkDiagnostic> {
            val fixture: Evidence = fork.replace("Mid", inherited(listOf("A"), mid))
                .replace("Mixed", inherited(listOf("Mid", "E"), contradiction))
                .replace("Child", inherited(parents, leaf))
            return compare(fixture, a, disjoint, bindings = bindings).outgoingLimits
        }
        val unknownChild = limit(UNRESOLVED, owner = "Child")
        val minA = limit(MINIMUM, "0", "1")
        val maxA = limit(MAXIMUM, "1", "5")
        val maxB = limit(MAXIMUM, "1", "7", owner = "B")
        val agreed = listOf(unknownChild, minA, maxA, maxB)
        val disputed = listOf(unknownChild, limit(UNRESOLVED), minA, maxB)
        val parents = listOf("Left", "Other", "Mid")
        assertEquals(agreed, checkPath(parents, declared))
        assertEquals(disputed, checkPath(parents, contradiction))
        val mixedLeaf = listOf("Mid", "E")
        assertEquals(agreed, checkPath(mixedLeaf, declared))
        assertEquals(agreed, checkPath(mixedLeaf, declared, contradiction))
        assertEquals(disputed, checkPath(listOf("Mid"), declared, contradiction))
        val mixedBranch = listOf("Left", "Other", "Mixed")
        assertEquals(agreed, checkPath(mixedBranch, declared))

        assertEquals(disputed, checkPath(parents + "E", contradiction))
        assertEquals(disputed, checkPath(mixedBranch.reversed(), contradiction))
        // The missing base leaves B's same-label contract overlap unresolved.
        assertEquals(listOf(limit(UNRESOLVED), unknownChild, limit(UNRESOLVED, owner = "B"), minA),
            checkPath(mixedBranch + "Missing", contradiction))
    }

    @Test
    fun aContestedMaximumDoesNotHideTheSameDeclarationsMinimumDrift() {
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val observed: Property = bag.copy(min = "1")
        val view: Evidence = withOutgoing(storedBag = observed)
        val drift = listOf(limit(MINIMUM, "0", "1"), limit(MAXIMUM, "1", null))
        assertEquals(drift, compare(view, a).outgoingLimits)
        val unknownChild = limit(UNRESOLVED, owner = "Child")
        val shadow: Evidence = view.replace("Child", cls("A", prop(outgoing, observed.copy(owner = "Child", max = "1"))))
        val shadowResult = compare(shadow, a)
        assertEquals(listOf(unknownChild) + drift, shadowResult.outgoingLimits)
        assertTrue(LinkDiagnostic(OWNER, "Child", outgoing, OUTGOING, "A", "Child") in shadowResult.diagnostics)
        val child = ClassFact(listOf("A"), emptyMap(), mapOf(prop(outgoing, observed.copy(max = "1"))))
        assertEquals(listOf(unknownChild, limit(UNRESOLVED), drift.first()),
            compare(view.replace("Child", child), a).outgoingLimits)
    }

    @Test
    fun openVerifiedClaimCanContestAnInheritedSourceOnItsLabel() {
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val otherLabel = "X__Employee_link"
        val otherName = "out_$otherLabel"
        val other = use("X", "X", "back", "Employee", "A", otherLabel, setOf("X"))
        val otherIdentity = RelationshipIdentity(RelationshipOrigin("X", DeclarationPropertyId("X", "back")), otherLabel)
        val observed: Property = bag.copy(min = "0")
        val otherBag: Property = property("X", StoredType.LINKBAG, otherLabel)
        val view: Evidence = withOutgoing(storedBag = observed)
            .replace("A", cls("B", prop(outgoing, observed)))
            .replace("X", cls("V", prop(otherName, otherBag.copy(min = "0"))))
            .replace(otherLabel, cls("E"))
        val complete = view.copy(completedEdgeExtents = view.completedEdgeExtents + (otherLabel to setOf(22)))
        val rival = b.copy(label = label).withRange(_0_n)
        val bindings = mapOf(identityA to label, RelationshipIdentity(bOrigin, label) to label, otherIdentity to otherLabel)
        val unknownB = limit(UNRESOLVED, owner = "B")
        val driftOther = limit(MAXIMUM, "1", null, owner = "X", name = otherName)
        val independent = listOf(unknownB, limit(MAXIMUM, "1", null), driftOther)
        assertEquals(independent, compare(complete, a, rival, other, bindings = bindings).outgoingLimits)
        val open = model - "B"
        assertEquals(listOf(unknownB, limit(UNRESOLVED), driftOther),
            compare(complete, a, rival, other, bindings = bindings, closed = open).outgoingLimits)
        val disjoint: Evidence = complete.replace("A", cls("V", prop(outgoing, observed)))
        assertEquals(independent, compare(disjoint, a, rival, other, bindings = bindings, closed = open).outgoingLimits)
        val shared: ClassFact = disjoint.classes.getValue("Child").copy(bases = listOf("A", "B"))
        val overlapping: Evidence = disjoint.replace("Child", shared)
        assertEquals(listOf(unknownB, limit(UNRESOLVED), driftOther),
            compare(overlapping, a, rival, other, bindings = bindings, closed = open).outgoingLimits)
        val incomplete: Evidence = disjoint.replace("Unlisted", ClassFact(listOf("A", "Missing"), emptyMap(), emptyMap()))
        val partial = listOf(limit(UNRESOLVED), unknownB, limit(UNRESOLVED, owner = "X", name = otherName), driftOther)
        assertEquals(partial, compare(incomplete, a, rival, other, bindings = bindings, closed = open).outgoingLimits)
        val expanded = rival.copy(effectiveSources = setOf("B", "A", "Child"))
        assertEquals(listOf(unknownB, limit(UNRESOLVED), limit(UNRESOLVED, owner = "Child"), driftOther),
            compare(complete, a, expanded, other, bindings = bindings).outgoingLimits)
    }

    @Test
    fun outgoingLimitsCheckMultipleBasesWithoutTrustingMalformedPaths() {
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val observed: Property = bag.copy(min = "0")
        val child = ClassFact(listOf("A", "B"), emptyMap(), mapOf(prop(outgoing, observed)))
        val view: Evidence = withOutgoing(storedBag = observed).replace("Child", child)
        val inheritedUse = use("A", "Child", "link", "Employer", "X", label, setOf("Child"))
        assertEquals(listOf(limit(MAXIMUM, "1", null)), compare(view, inheritedUse).outgoingLimits)
        val shadow: Property = observed.copy(owner = "B")
        assertEquals(listOf(limit(UNRESOLVED, owner = "Child")),
            compare(view.replace("B", cls("V", prop(outgoing, shadow))), inheritedUse).outgoingLimits)
        for (badBase in listOf("Child", "Missing")) {
            assertEquals(listOf(limit(UNRESOLVED, owner = "Child")),
                compare(view.replace("Child", child.copy(bases = listOf("A", badBase))), inheritedUse).outgoingLimits)
        }
    }

    @Test
    fun contestedOutgoingLimitsDoNotHideIndependentDriftInAnIncompleteView() {
        val bag: Property = property("A", StoredType.LINKBAG, label)
        val view: Evidence = withOutgoing(storedBag = bag.copy(min = "0")).replace("B",
            cls("V", prop(outgoing, bag.copy(owner = "B", min = "0", max = "1", mandatory = true))))
        val partial = view.copy(completedEdgeExtents = emptyMap(), completedVertexExtents = emptyMap())
        val contest = a.withRange(_1)
        val bindings = mapOf(identityA to label, identityB to label)
        val unknownA = limit(UNRESOLVED)
        val unknownB = limit(UNRESOLVED, owner = "B")
        val driftB = limit(MANDATORY, "false", "true", owner = "B")
        assertEquals(listOf(unknownA, unknownB, driftB), compare(partial, a, contest, b, bindings = bindings).outgoingLimits)
        assertEquals(listOf(unknownA, unknownA.copy(context = "Child"), unknownB, driftB),
            compare(partial, a, a.copy(target = "Uncaptured"), b, bindings = bindings).outgoingLimits)
        assertEquals(listOf(unknownA), compare(partial, a.withRange(_0_n)).outgoingLimits)
        val driftA = limit(MAXIMUM, "1", null)
        assertEquals(listOf(unknownA, driftA), compare(partial, a).outgoingLimits)
        val unboundB = unknownB.copy(field = "out_B__Employer_link")
        assertEquals(listOf(unboundB, unknownA, driftA), compare(partial, a, b).outgoingLimits)
        assertEquals(listOf(unboundB, unknownA), compare(partial, a, b, closed = model - "B").outgoingLimits)
    }

    private fun ExpectedLinkUse.withRange(range: AssociationEndCardinality) =
        copy(end = end.copy(declaration = end.declaration.copy(cardinality = range)))

    private fun withOutgoing(evidence: Evidence = stored(), storedBag: Property, name: String = outgoing): Evidence =
        evidence.replace("A", cls("V", prop(name, storedBag)))
            .replace("Child", ClassFact(listOf("A"), emptyMap(), mapOf(prop(name, storedBag))))

    private fun limit(finding: LinkFinding, expected: String? = null, observed: String? = null,
                      owner: String = "A", name: String = outgoing) =
        LinkDiagnostic(finding, owner, name, OUTGOING, expected, observed)

    private fun compare(evidence: Evidence, vararg uses: ExpectedLinkUse,
                        bindings: Map<RelationshipIdentity, String> = mapOf(identityA to label),
                        closed: Set<String> = model,
                        scalarResult: YouTrackDbMigrationComparison = scalar): YouTrackDbRelationshipComparison {
        val target = ExpectedRelationshipTarget(uses.filter { it.label != null }.groupBy { it.label!! }
            .mapValues { ExpectedLinkEdge("E", it.value, LinkProjectionStatus.CONFLICT, emptyList()) },
            uses.filter { it.label == null }, emptyList(), emptyMap())
        return compareYouTrackDbRelationships(scalarResult, target, model, closed, RelationshipView(evidence, bindings))
    }

    private fun stored(name: String = label): Evidence {
        val outgoing = if (name == label) "out_A__Employer_link" else "out_Employer_link"
        val incoming = if (name == label) "in_A__Employer_link" else "in_Employer_link"
        val bag = prop(outgoing, property("A", StoredType.LINKBAG, name))
        return Evidence(linkedMapOf(fact("E", cls()), fact("V", cls()), fact("A", cls("V", bag)),
            fact("Child", ClassFact(listOf("A"), emptyMap(), mapOf(bag))), fact("B", cls("V")),
            fact("X", cls("V", prop(incoming, property("X", StoredType.LINKBAG, name)))), fact("Y", cls("V")),
            fact(name, cls("E", prop("out", property(name, StoredType.LINK, "A")),
                prop("in", property(name, StoredType.LINK, "X"))))),
            mapOf("E" to emptySet(), name to setOf(20)), emptyList(),
            mapOf("V" to emptySet(), "A" to setOf(10), "Child" to setOf(11), "X" to setOf(12), "B" to setOf(13),
                "Y" to setOf(14)), listOf(VertexFact("A", aId, emptyMap()), VertexFact("X", xId, emptyMap()),
                VertexFact("Y", yId, emptyMap()), VertexFact("B", Physical(13, 2), emptyMap())))
    }

    private fun use(origin: String, host: String, slot: String, raw: String, target: String, label: String,
                    applicable: Set<String>): ExpectedLinkUse {
        val address = LinkSlotId(host, slot)
        return ExpectedLinkUse(address, SelectedEnd(address, EndpointDeclaration(DeclarationPropertyId(origin, slot),
            raw, null, target, null, null, _0_1, DirectedAssociationEnd, FAIL, FAIL, NATURAL)),
            LinkProvenance(NATURAL, emptyList(), origin), target, applicable, label)
    }

    private fun compareScalar(type: StoredType): YouTrackDbMigrationComparison {
        val mapping: YouTrackDbPropertyMapping =
            YouTrackDbPropertyMapping("code", PropertyType.PRIMITIVE, StoredType.STRING)
        val field: YouTrackDbPropertyTarget = YouTrackDbPropertyTarget(mapping, false, false)
        val owner: YouTrackDbClassTarget = YouTrackDbClassTarget("A", mapOf("code" to field))
        val application = StoredSchemaClassification(StoredSchemaKind.APPLICATION, "scalar")
        val code = YouTrackDbStoredProperty("code", "A", type, null, null, false, false, application)
        val stored: YouTrackDbStoredClass = YouTrackDbStoredClass("A", emptyList(), emptyList(),
            mapOf("code" to code), mapOf("code" to code), application)
        val snapshot: YouTrackDbStoredSchema = YouTrackDbStoredSchema(mapOf("A" to stored))
        // Kotlin IR resolves the cross-module internal overload to the session extension.
        val bounded = Class.forName("jetbrains.exodus.query.metadata.YouTrackDbSchemaComparisonKt")
            .getDeclaredMethod("compareYouTrackDbSchema", Map::class.java, YouTrackDbStoredSchema::class.java)
            .invoke(null, mapOf("A" to owner), snapshot) as YouTrackDbSchemaComparison
        val coverage = ScalarReader.Coverage(emptyList())
        val detached = ScalarReader.Evidence(emptyMap(), emptyList(), emptyMap(), emptyMap(), coverage, coverage)
        return YouTrackDbMigrationComparison(bounded, migrationDiagnostics(snapshot, emptyList(), detached))
    }

    private fun ExpectedLinkUse.useIdentity() = Triple(end.declaration.property, end.slot, visit)
    private fun Evidence.replace(name: String, value: ClassFact): Evidence = copy(classes = classes + fact(name, value))
    private fun fact(name: String, value: ClassFact): Pair<String, ClassFact> = Pair(name, value)
    private fun prop(name: String, value: Property): Pair<String, Property> = Pair(name, value)
    private fun cls(base: String? = null, vararg props: Pair<String, Property>): ClassFact =
        ClassFact(listOfNotNull(base), props.toMap(), props.toMap())
    private fun property(owner: String, type: StoredType, referent: String? = null): Property =
        Property(owner, type, null, referent, null, null, false, false)
    private fun ref(id: Physical): Endpoint = Endpoint.Reference(id)
    private fun live(property: Property, state: ValueState, type: PropertyTypeInternal? = PropertyTypeInternal.LINKBAG):
        LiveField = LiveField(Attribution.Declared(property), type, state)
}
