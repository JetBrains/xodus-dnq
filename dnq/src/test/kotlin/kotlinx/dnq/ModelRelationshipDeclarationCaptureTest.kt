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
package kotlinx.dnq

import jetbrains.exodus.database.TransientEntityStore
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.ExtensionDeclaration
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.*
import kotlinx.dnq.link.*
import kotlinx.dnq.simple.wrap
import kotlinx.dnq.simple.xdNullableProp
import kotlinx.dnq.store.container.StoreContainer
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.KOTLIN_NAME
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_DECLARING_RECEIVER
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_INSTALL_ORIGINS
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_OWNER
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_TARGET
import kotlinx.dnq.util.DeclarationFactKind.Companion.LOGICAL_TYPE
import kotlinx.dnq.util.DeclarationFactKind.Companion.OPPOSITE_PROPERTY
import kotlinx.dnq.util.DeclarationFactKind.Companion.SCALAR_INSTALLER
import kotlinx.dnq.util.DeclarationFactKind.Companion.SCALAR_OWNER
import kotlinx.dnq.util.DeclarationFactKind.Companion.TYPE_NAME
import kotlinx.dnq.util.XdHierarchyNode.LinkProperty
import org.junit.Test
import java.lang.ref.Reference
import java.lang.reflect.TypeVariable
import kotlin.jvm.internal.Reflection
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaType
import kotlin.test.*

class ModelRelationshipDeclarationCaptureTest {
    class A(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<A>(storeContainer = NoStore)
        var back by xdLink0_1(Z)
        var p by xdLink0_1(B)
    }

    class B(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<B>(storeContainer = NoStore)
        var q by xdLink0_1(A)
    }

    abstract class Base(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Base>(storeContainer = NoStore)
        open var back by xdLink0_1(Z, dbPropertyName = "boss")
    }

    class Child(entity: Entity) : Base(entity) {
        companion object : XdNaturalEntityType<Child>(storeContainer = NoStore)
        override var back by xdLink0_1(Z, dbPropertyName = "local")
    }

    class Z(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Z>(storeContainer = NoStore)
        val first by xdLink0_N(A, onDelete = OnDeletePolicy.FAIL_PER_TYPE { _, _ -> error("Delete callback") },
            onTargetDelete = OnDeletePolicy.FAIL_PER_ENTITY { error("Target delete callback") })
        var cross by xdLink0_1(A)
        var inherited by xdLink0_1(Child)
        var alpha by xdLink0_1(Z)
        var omega by xdLink0_1(Z)
        var bare by xdLink0_1(A)
        var parentRole by xdLink0_1(Child)
        var childRole by xdLink0_1(L)
    }

    private object OpaqueA : XdEntityType<A>(NoStore) {
        override val entityType get() = access.read("A")
        override fun equals(other: Any?) = access.read(this === other)
        override fun hashCode() = access.read(System.identityHashCode(this))
    }

    class L(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<L>(NoStore) {
            override val entityType get() = access.read("L")
            override fun equals(other: Any?) = access.read(this === other)
            override fun hashCode() = access.read(System.identityHashCode(this))
        }
        var parent by xdLink0_1(Z)
    }

    class M(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<M>(NoStore) {
            override val entityType get() = access.read("M")
        }
    }

    class P(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<P>(storeContainer = NoStore)
    }

    class N(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<N>(storeContainer = NoStore)
        var automatic: P? by xdLink0_1(P::automaticBack)
    }

    class Host(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Host>(storeContainer = NoStore)
        var ordinary by xdStringProp()
        val reflected: String get() = access.read("reflected")
    }

    class Aa(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Aa>(storeContainer = NoStore)
        var ordinary by xdStringProp(dbName = "member_value")
        var parent by xdLink0_1(Z)
    }

    class BB(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BB>(storeContainer = NoStore)
    }

    abstract class Box<T>(entity: Entity, fromStorage: (String?) -> T, toStorage: (T) -> String?) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Box<*>>(storeContainer = NoStore)
        var item by xdNullableProp<Box<T>, String>(dbName = "item_value").wrap(fromStorage, toStorage)
    }

    class StringBox(entity: Entity) : Box<String?>(entity, { convert(it) }, { convert(it) }) {
        companion object : XdNaturalEntityType<StringBox>(storeContainer = NoStore) {
            fun convert(value: String?) = access.read(value)
        }
        var label by xdStringProp()
    }

    class Gap(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Gap>(storeContainer = NoStore) {
            override val compositeIndices: List<List<KProperty1<Gap, *>>>
                get() = access.read(listOf(listOf(Gap::opaque, Gap::text)))
            override fun initEntityType(): Unit = error("Bootstrap")
        }
        var good by goodProvider
        var opaque by xdLink0_1(L)
        var text by xdStringProp()
    }

    private class Probe {
        var calls = 0
        var armed = false
        fun <T> read(value: T): T {
            calls++
            check(!armed) { "Application access" }
            return value
        }
    }

    private companion object {
        val access = Probe()
        val goodProvider = XdPropertyCachedProvider {
            access.read(XdToOneOptionalLink<Gap, L>(L, null, OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL))
        }
    }

    private object NoStore : StoreContainer {
        override val store: TransientEntityStore get() = error("Store access")
    }

    private open class Plugin(var current: List<KProperty1<out XdEntity, *>>) : XdModelPlugin {
        override val typeExtensions get() = access.read(current)
    }

    private class OtherPlugin : Plugin(emptyList())

    private fun install(vararg plugins: XdModelPlugin) = XdModel.withPlugins(object : XdModelPlugins {
        override val plugins = plugins.toList()
    })

    private fun <T> isolated(block: () -> T): T {
        val hierarchy = HashMap(XdModel.hierarchy)
        val plugins = XdModel.plugins.toList()
        XdModel.hierarchy.clear()
        XdModel.plugins.clear()
        try {
            return block()
        } finally {
            XdModel.hierarchy.clear()
            XdModel.hierarchy.putAll(hierarchy)
            XdModel.plugins.clear()
            XdModel.plugins.addAll(plugins)
        }
    }

    private fun <T> guarded(block: () -> T): T {
        val before = access.calls
        access.armed = true
        try {
            return block()
        } finally {
            access.armed = false
            assertEquals(before, access.calls)
        }
    }

    private fun blocked(block: () -> Any?) {
        val before = access.calls
        access.armed = true
        try {
            assertEquals("Application access", assertFailsWith<IllegalStateException> { block() }.message)
        } finally {
            access.armed = false
        }
        assertEquals(before + 1, access.calls)
    }

    private fun XdHierarchyNode.replace(key: String, delegate: XdLink<*, *>): LinkProperty =
        linkProperties.getValue(key).copy(delegate = delegate).also { linkProperties[key] = it }

    @Suppress("UNCHECKED_CAST")
    private fun <R : XdEntity, V> XdHierarchyNode.ref(key: String) =
        linkProperties.getValue(key).property as KProperty1<R, V>

    private open class RawLink<T : XdEntity>(target: XdEntityType<T>, kind: AssociationEndType) :
        XdLink<XdEntity, T>(target, null, null, _0_1, kind, OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL) {
        override fun isDefined(thisRef: XdEntity, property: KProperty<*>) = error("Link read")
    }

    private fun CompleteDeclarationCapture.end(host: String, key: String) =
        declarations.types.getValue(host).endpoints.single { it.property.kotlinName == key }

    @Test
    fun rawEndpointsPreserveNamesRolesOwnersAndBothCategorySources() = isolated {
        val z = XdModel.registerNode(Z)
        val a = XdModel.registerNode(A)
        val b = XdModel.registerNode(B)
        val child = XdModel.registerNode(Child)
        val base = checkNotNull(child.parentNode)
        val l = XdModel.registerNode(L)
        val back = child.linkProperties.remove("back")!!
        val cross = z.replace("cross", XdOneToOneOptionalLink(OpaqueA, a.ref<A, Z?>("back"), null, null,
            OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL))
        z.replace("inherited", XdOneToOneOptionalLink(Child, base.ref<Base, Z?>("back"), null, "boss",
            OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL))
        z.replace("alpha", XdOneToOneOptionalLink(Z, z.ref<Z, Z?>("omega"), "zz", "aa",
            OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL))
        z.replace("omega", XdOneToOneOptionalLink(Z, z.ref<Z, Z?>("alpha"), "aa", "zz",
            OnDeletePolicy.FAIL, OnDeletePolicy.CLEAR))
        z.replace("bare", RawLink(A, UndirectedAssociationEnd))
        z.replace("parentRole", XdParentToOneOptionalChildLink(Child, base.ref<Base, Z?>("back"), "kids", null))
        z.replace("childRole", XdOneChildToParentLink(L, l.ref<L, Z?>("parent"), "dad", null))
        l.replace("parent", XdParentToOneOptionalChildLink(Z, z.ref<Z, L?>("childRole"), "kid", null))
        fun rename(p: String?, q: String?) {
            a.replace("p", XdOneToOneOptionalLink(B, b.ref<B, A?>("q"), "pp", q, OnDeletePolicy.FAIL, OnDeletePolicy.CLEAR))
            b.replace("q", XdOneToOneOptionalLink(A, a.ref<A, B?>("p"), "qq", p, OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL))
        }
        rename(null, null)
        val lName = TYPE_NAME.at(l, "L")
        val miss = guarded { XdModel.captureModelDeclarations(null, lName, LINK_TARGET.at(z, "A", cross)) }
        assertEquals(EndpointDeclaration(DeclarationPropertyId("Z", "first"), "first", null, "A", null, null,
            _0_n, DirectedAssociationEnd, FAIL_PER_TYPE, FAIL_PER_ENTITY, NATURAL), miss.end("Z", "first"))
        assertEquals(EndpointDeclaration(DeclarationPropertyId("Base", "back"), "boss", "boss", "Z", null, null,
            _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL), miss.end("Base", "back"))
        assertTrue(miss.declarations.types.getValue("Base").isAbstract)
        assertEquals(listOf("Base"), miss.declarations.types.getValue("Child").ancestors)
        assertEquals(emptyList(), miss.declarations.types.getValue("Child").endpoints)
        assertEquals("Child", miss.end("Z", "inherited").oppositeType)
        assertEquals(DeclarationPropertyId("Base", "back"), miss.end("Z", "inherited").oppositeProperty)
        assertEquals("boss", miss.end("Z", "inherited").oppositeDatabaseNameOverride)
        assertEquals(EndpointDeclaration(DeclarationPropertyId("Z", "cross"), "cross", null, "A",
            DeclarationPropertyId("A", "back"), null, _0_1, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL), miss.end("Z", "cross"))
        assertEquals(NON_NATURAL, miss.links.getValue(LinkSlotId("Z", "cross")).delegateTargetCategory)
        assertEquals(NATURAL, miss.declarations.types.getValue("A").registrationCategory)
        assertEquals(DeclarationPropertyId("A", "back"), miss.end("A", "back").property)
        assertEquals(listOf("zz", "aa"), listOf(miss.end("Z", "alpha"), miss.end("Z", "omega")).map { it.databaseName })
        assertEquals(DeclarationPropertyId("Z", "omega"), miss.end("Z", "alpha").oppositeProperty)
        assertEquals(DeclarationPropertyId("Z", "alpha"), miss.end("Z", "omega").oppositeProperty)
        assertNull(miss.end("Z", "bare").oppositeProperty)
        assertNull(miss.end("Z", "bare").oppositeDatabaseNameOverride)
        assertEquals(EndpointDeclaration(DeclarationPropertyId("Z", "parentRole"), "kids", "kids", "Child",
            DeclarationPropertyId("Base", "back"), null, _0_1, ParentEnd, CASCADE, CLEAR, NATURAL), miss.end("Z", "parentRole"))
        assertEquals(EndpointDeclaration(DeclarationPropertyId("Z", "childRole"), "dad", "dad", "L",
            DeclarationPropertyId("L", "parent"), null, _1, ChildEnd, CLEAR, CASCADE, NATURAL), miss.end("Z", "childRole"))
        assertEquals(NON_NATURAL, miss.declarations.types.getValue("L").registrationCategory)
        assertEquals(EndpointDeclaration(DeclarationPropertyId("L", "parent"), "kid", "kid", "Z",
            DeclarationPropertyId("Z", "childRole"), null, _0_1, ParentEnd, CASCADE, CLEAR, NON_NATURAL), miss.end("L", "parent"))
        assertFalse(miss.declarations.types.getValue("Child").endpoints.any { it.property.kotlinName == "back" })
        assertEquals(listOf("pp", "qq"), listOf(miss.end("A", "p").databaseName, miss.end("B", "q").databaseName))
        assertEquals(DeclarationPropertyId("B", "q"), miss.end("A", "p").oppositeProperty)
        assertEquals(DeclarationPropertyId("A", "p"), miss.end("B", "q").oppositeProperty)
        assertNull(miss.end("A", "p").oppositeDatabaseNameOverride)
        assertNull(miss.end("B", "q").oppositeDatabaseNameOverride)

        z.replace("cross", XdOneToOneOptionalLink(A, a.ref<A, Z?>("back"), null, null, OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL))
        val paired = guarded { XdModel.captureModelDeclarations(null, lName) }
        assertEquals(miss.declarations, paired.declarations)
        assertEquals(miss.links + (LinkSlotId("Z", "cross") to LinkProvenance(NATURAL, emptyList(), "Z")), paired.links)
        val parentVisit = LinkSlotId("Z", "parentRole")
        val inheritedOnly = paired.expectedRelationshipTarget()
        assertEquals(DeclarationPropertyId("Base", "back"),
            inheritedOnly.missingOpposites.single { it.slot == parentVisit }.declaration.oppositeProperty)
        assertTrue(DeclarationSchemaContexts(paired).associations.none { it.visit == parentVisit })
        val boss = inheritedOnly.edges.getValue("Base__boss_link").uses.single()
        assertEquals(LinkSlotId("Base", "back"), boss.end.slot)
        assertEquals("Base", boss.provenance?.declaringType)
        assertEquals(setOf("Base", "Child"), boss.effectiveSources)
        child.linkProperties["back"] = back
        rename("pp", "qq")
        val hit = guarded { XdModel.captureModelDeclarations(null, lName) }
        assertEquals(DeclarationPropertyId("Child", "back"), hit.end("Child", "back").property)
        assertEquals(DirectedAssociationEnd, hit.end("Child", "back").endType)
        assertEquals("local", hit.end("Child", "back").databaseName)
        assertEquals(miss.end("Z", "inherited"), hit.end("Z", "inherited"))
        assertEquals(miss.end("Z", "parentRole"), hit.end("Z", "parentRole"))
        val pair = DeclarationSchemaContexts(hit).associations.single { it.visit == parentVisit }
        assertEquals(LinkSlotId("Z", "parentRole"), pair.first.slot)
        assertEquals(LinkSlotId("Child", "back"), pair.second?.slot)
        val local = hit.expectedRelationshipTarget()
        assertTrue(local.missingOpposites.none { it.slot == parentVisit })
        assertEquals(boss, local.edges.getValue("Base__boss_link").uses.single())
        assertEquals(LinkSlotId("Child", "back"),
            local.edges.getValue("Child__local_link").uses.single { it.visit == parentVisit }.end.slot)
        assertEquals("qq", hit.end("A", "p").oppositeDatabaseNameOverride)
        assertEquals("pp", hit.end("B", "q").oppositeDatabaseNameOverride)

        z.replace("childRole", XdOneChildToParentLink(A, a.ref<A, Z?>("back"), "dad", null))
        val naturalParent = guarded { XdModel.captureModelDeclarations(null, lName) }
        assertEquals("A", naturalParent.end("Z", "childRole").oppositeType)
        assertEquals(DeclarationPropertyId("A", "back"), naturalParent.end("Z", "childRole").oppositeProperty)
        assertEquals(NATURAL, naturalParent.declarations.types.getValue("A").registrationCategory)
        val naturalAlias = object : XdNaturalEntityType<L>("L", NoStore) {}
        val sameHost = z.replace("childRole", XdOneChildToParentLink(naturalAlias, l.ref<L, Z?>("parent"), "dad", null))
        val alias = guarded { XdModel.captureModelDeclarations(null, lName) }
        assertEquals(hit.end("Z", "childRole"), alias.end("Z", "childRole"))
        assertEquals(NATURAL, alias.links.getValue(LinkSlotId("Z", "childRole")).delegateTargetCategory)
        assertEquals(NON_NATURAL, alias.declarations.types.getValue("L").registrationCategory)
        l.linkProperties.remove("parent")
        val childMiss = guarded { XdModel.captureModelDeclarations(null, lName,
            OPPOSITE_PROPERTY.at(z, OppositePropertyFact(DeclarationPropertyId("L", "parent")), sameHost)) }
        assertEquals(hit.end("Z", "childRole"), childMiss.end("Z", "childRole"))
        assertEquals(emptyList(), childMiss.declarations.types.getValue("L").endpoints)
        XdModel.hierarchy.remove("Child")
        val absentHost = guarded { XdModel.captureModelDeclarations(null, lName,
            OPPOSITE_PROPERTY.at(z, OppositePropertyFact(DeclarationPropertyId("L", "parent")), sameHost)) }
        assertFalse("Child" in absentHost.declarations.types)
        assertEquals(hit.end("Z", "inherited"), absentHost.end("Z", "inherited"))
    }

    @Test
    fun directedOppositeIsRawEvenWithoutALocalMatch() = isolated {
        val a = XdModel.registerNode(A)
        val b = XdModel.registerNode(B)
        val knownAbsent = guarded { XdModel.captureModelDeclarations() }
        assertEquals(DirectedAssociationEnd, knownAbsent.end("A", "back").endType)
        assertNull(knownAbsent.end("A", "back").oppositeProperty)

        val raw = b.ref<B, A?>("q")
        b.linkProperties.remove("q")
        val delegate = object : RawLink<Z>(Z, DirectedAssociationEnd) {
            override val oppositeField get() = access.read(raw)
        }
        blocked { delegate.oppositeField }
        val slot = a.replace("back", delegate)
        guarded {
            val message = "Missing declaration fact opposite property identity for ${A.javaClass.name}::back"
            fun checkMissing(vararg facts: DeclarationFact<*>) {
                assertEquals(message, assertFailsWith<MissingDeclarationFact> {
                    XdModel.captureModelDeclarations(null, *facts)
                }.message)
            }
            val opposite = OppositePropertyFact(DeclarationPropertyId("B", "q"))
            checkMissing()
            checkMissing(OPPOSITE_PROPERTY.at(b, opposite, slot))
            val result = XdModel.captureModelDeclarations(null, OPPOSITE_PROPERTY.at(a, opposite, slot))
            assertEquals(emptyList(), result.declarations.types.getValue("B").endpoints)
            assertEquals(EndpointDeclaration(DeclarationPropertyId("A", "back"), "back", null, "Z",
                DeclarationPropertyId("B", "q"), null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL),
                result.end("A", "back"))
            checkMissing()
        }
    }

    @Test
    fun sharedOpaqueOppositeRequiresIndependentSlotFactsThatAgree() = isolated {
        val a = XdModel.registerNode(A)
        val b = XdModel.registerNode(B)
        val raw = b.ref<B, A?>("q")
        val first = DeclarationPropertyId("B", "q")
        val second = DeclarationPropertyId("A", "p")
        val otherOwner = DeclarationPropertyId("A", "q")
        val otherName = DeclarationPropertyId("B", "other")
        fun fact(key: String, id: DeclarationPropertyId?) =
            OPPOSITE_PROPERTY.at(a, OppositePropertyFact(id), a.linkProperties.getValue(key))

        guarded {
            assertNull(XdModel.captureModelDeclarations().end("A", "back").oppositeProperty)
            assertEquals("Cannot override declaration fact opposite property identity for ${A.javaClass.name}::back",
                assertFailsWith<IllegalArgumentException> { XdModel.captureModelDeclarations(null, fact("back", first)) }.message)
        }

        class Opaque : RawLink<B>(B, DirectedAssociationEnd) {
            override val oppositeField get() = access.read(raw)
            override fun equals(other: Any?) = access.read(other is Opaque)
            override fun hashCode() = access.read(0)
            override fun toString() = access.read("opaque link")
        }
        val shared = Opaque()
        blocked { shared.oppositeField }
        blocked { shared.equals(shared) }
        blocked { shared.hashCode() }
        blocked { shared.toString() }
        val originalP = a.linkProperties.getValue("p")
        val back = a.replace("back", shared)
        val p = a.replace("p", shared)
        assertNotSame(back, p)
        assertSame(back.delegate, p.delegate)
        assertTrue(a.hasRegisteredPropertyOrigin("back", back))
        assertTrue(a.hasRegisteredPropertyOrigin("p", p))

        fun checkEnds(result: CompleteDeclarationCapture, backId: DeclarationPropertyId?, pId: DeclarationPropertyId?) {
            for ((key, id) in listOf("back" to backId, "p" to pId)) {
                assertEquals(EndpointDeclaration(DeclarationPropertyId("A", key), key, null, "B", id, null,
                    _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL), result.end("A", key))
            }
        }
        fun checkMissing(key: String, other: DeclarationFact<*>) {
            assertEquals("Missing declaration fact opposite property identity for ${A.javaClass.name}::$key",
                assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(null, other) }.message)
        }

        for ((earlier, later) in listOf("back" to "p", "p" to "back")) {
            // Change the real slot encounter order, not only the order of supplied facts.
            a.linkProperties[later] = a.linkProperties.remove(later)!!
            assertEquals(listOf(earlier, later), a.linkProperties.keys.toList())
            guarded {
                checkMissing(earlier, fact(later, null))
                checkMissing(later, fact(earlier, first))
                for ((left, right) in listOf(
                    first to second, second to first, first to null, null to first,
                    first to otherOwner, first to otherName
                )) {
                    val leftFact = fact(earlier, left)
                    val rightFact = fact(later, right)
                    for (facts in listOf(arrayOf(leftFact, rightFact), arrayOf(rightFact, leftFact))) {
                        assertEquals("Conflicting raw opposite property identity for A::$later",
                            assertFailsWith<IllegalArgumentException> { XdModel.captureModelDeclarations(null, *facts) }.message)
                    }
                }
                checkEnds(XdModel.captureModelDeclarations(null, fact("back", first),
                    fact("p", DeclarationPropertyId("B", "q"))), first, first)
                checkEnds(XdModel.captureModelDeclarations(null, fact("p", null), fact("back", null)), null, null)
                checkMissing(later, fact(earlier, null))
            }
        }

        val distinct = Opaque()
        assertNotSame(shared, distinct)
        assertEquals(shared, distinct)
        a.replace("p", distinct)
        guarded {
            checkEnds(XdModel.captureModelDeclarations(null, fact("back", first), fact("p", second)), first, second)
        }

        a.linkProperties["p"] = originalP
        val q = b.replace("q", shared)
        assertNotSame(a, b)
        assertNotSame(back, q)
        assertSame(back.delegate, q.delegate)
        assertTrue(a.hasRegisteredPropertyOrigin("back", back))
        assertTrue(b.hasRegisteredPropertyOrigin("q", q))
        val later = when (XdModel.hierarchy.keys.last()) {
            "A" -> "A::back"
            "B" -> "B::q"
            else -> error("Expected host A or B")
        }
        val backFact = fact("back", first)
        fun qFact(id: DeclarationPropertyId) = OPPOSITE_PROPERTY.at(b, OppositePropertyFact(id), q)
        guarded {
            checkMissing("back", qFact(first))
            assertEquals("Missing declaration fact opposite property identity for ${B.javaClass.name}::q",
                assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(null, backFact) }.message)
            assertEquals("Conflicting raw opposite property identity for $later",
                assertFailsWith<IllegalArgumentException> {
                    XdModel.captureModelDeclarations(null, backFact, qFact(second))
                }.message)
            val recovered = XdModel.captureModelDeclarations(null, qFact(DeclarationPropertyId("B", "q")), backFact)
            assertEquals(DeclarationPropertyId("B", "q"), recovered.end("A", "back").oppositeProperty)
            assertEquals(DeclarationPropertyId("B", "q"), recovered.end("B", "q").oppositeProperty)
        }
    }

    @Test
    fun targetNamesAgreeByIdentityWithoutReplacingExactSlotEvidence() = isolated {
        val a = XdModel.registerNode(A)
        val back = a.replace("back", RawLink(OpaqueA, DirectedAssociationEnd))
        val p = a.replace("p", RawLink(OpaqueA, DirectedAssociationEnd))
        assertEquals(listOf("back", "p"), a.linkProperties.keys.toList())
        blocked { OpaqueA.entityType }
        blocked { OpaqueA.hashCode() }
        blocked { OpaqueA.equals(A) }
        val backFact = LINK_TARGET.at(a, "A", back)
        val pFact = LINK_TARGET.at(a, "A", p)
        guarded {
            val missing = "Missing declaration fact link target type name for ${A.javaClass.name}::p"
            assertEquals(missing, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, backFact)
            }.message)
            assertEquals("Conflicting link target type name for A::p", assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(null, backFact, LINK_TARGET.at(a, "B", p))
            }.message)
            val recovered = XdModel.captureModelDeclarations(null, pFact, backFact)
            assertEquals("A", recovered.end("A", "back").oppositeType)
            assertEquals("A", recovered.end("A", "p").oppositeType)
            assertEquals(NON_NATURAL, recovered.links.getValue(LinkSlotId("A", "p")).delegateTargetCategory)
            assertEquals(NATURAL, recovered.declarations.types.getValue("A").registrationCategory)
            assertEquals(missing, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, backFact)
            }.message)
        }
    }

    @Test
    fun unequalTargetFactsStayWithTheirAddressesInEitherInputOrder() = isolated {
        val a = XdModel.registerNode(A)
        val back = a.replace("back", RawLink(OpaqueA, DirectedAssociationEnd))
        val p = a.replace("p", RawLink(L, DirectedAssociationEnd))
        val backFact = LINK_TARGET.at(a, "A", back)
        val pFact = LINK_TARGET.at(a, "L", p)
        blocked { L.entityType }
        guarded {
            for (facts in listOf(arrayOf(backFact, pFact), arrayOf(pFact, backFact))) {
                val result = XdModel.captureModelDeclarations(null, *facts)
                assertEquals("A", result.end("A", "back").oppositeType)
                assertEquals("L", result.end("A", "p").oppositeType)
            }
            assertEquals("Missing declaration fact link target type name for ${A.javaClass.name}::back",
                assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(null, pFact) }.message)
        }
    }

    @Test
    fun suppliedSlotOwnerMustAgreeWithAnIdenticalTrustedMember() = isolated {
        val l = XdModel.registerNode(L)
        val m = XdModel.registerNode(M)
        val copy = l.linkProperties.getValue("parent").copy()
        m.linkProperties["parent"] = copy
        val facts = arrayOf(TYPE_NAME.at(l, "L"), TYPE_NAME.at(m, "M"), KOTLIN_NAME.at(m, "parent", copy))
        guarded {
            val missing = "Missing declaration fact link declaration owner for ${M.javaClass.name}::parent"
            assertEquals(missing, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, *facts)
            }.message)
            assertEquals("Conflicting property origin for M::parent", assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(null, *facts, LINK_OWNER.at(m, "M", copy))
            }.message)
            val recovered = XdModel.captureModelDeclarations(null, *facts, LINK_OWNER.at(m, "L", copy))
            assertEquals(DeclarationPropertyId("L", "parent"), recovered.end("L", "parent").property)
            assertEquals(DeclarationPropertyId("L", "parent"), recovered.end("M", "parent").property)
        }
    }

    @Test
    fun refusalAndFreshRetryDoNotDispatchToApplicationReceivers() = isolated {
        val gap = XdModel.registerNode(Gap)
        val l = XdModel.registerNode(L)
        blocked { XdModel[L] }
        blocked { L.equals(OpaqueA) }
        blocked { L.hashCode() }
        blocked { l.toString() }
        blocked { XdModel.registerNode(L) }
        blocked { Gap.compositeIndices }
        blocked { goodProvider.provideDelegate(null, Gap::good) }
        assertEquals("Store access", assertFailsWith<IllegalStateException> { L.entityStore }.message)
        val opaque = object : KProperty1<L, Z?> by L::parent {
            override val name get() = access.read("parent")
            override fun equals(other: Any?) = access.read(this === other)
            override fun hashCode() = access.read(0)
            override fun toString() = access.read("property")
        }
        // The stored getter does not make the returned reference safe to inspect.
        val delegate = object : RawLink<L>(L, UndirectedAssociationEnd) {
            override val oppositeField get() = access.read(opaque)
        }
        blocked { delegate.oppositeField }
        blocked { opaque.name }
        blocked { opaque.equals(L::parent) }
        val slot = gap.replace("opaque", delegate)
        val name = TYPE_NAME.at(l, "L")
        val opposite = OppositePropertyFact(DeclarationPropertyId("L", "parent"))
        val fact = OPPOSITE_PROPERTY.at(gap, opposite, slot)
        val indexes = INDEXES.at(gap, ExplicitIndexFacts(arrayOf("opaque", "text")))
        val message = "Missing declaration fact opposite property identity for ${Gap.javaClass.name}::opaque"
        guarded {
            assertEquals(message, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, name, indexes)
            }.message)
            assertEquals("Missing declaration fact explicit indexes for ${Gap.javaClass.name}",
                assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(null, name, fact) }.message)
            val result = XdModel.captureModelDeclarations(null, name, indexes, fact)
            val captured = result.declarations.types.getValue("Gap")
            assertEquals(listOf("good", "opaque"), captured.endpoints.map { it.property.kotlinName })
            assertEquals(EndpointDeclaration(DeclarationPropertyId("Gap", "good"), "good", null, "L", null, null,
                _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL), captured.endpoints.first())
            assertEquals(DeclarationPropertyId("L", "parent"), result.end("Gap", "opaque").oppositeProperty)
            assertEquals(listOf(IndexFieldDeclaration("opaque", false), IndexFieldDeclaration("text", true)),
                captured.indexes.single().fields)
            assertEquals(result, XdModel.captureModelDeclarations(null, name, indexes, fact))
            assertEquals(message, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, name, indexes, OPPOSITE_PROPERTY.at(l, opposite, slot))
            }.message)
            assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(null, name, indexes, fact, LINK_TARGET.at(gap, "L", slot))
            }
            val replaced = gap.replace("opaque", XdOneToOneOptionalLink(L, opaque, null, null, OnDeletePolicy.CLEAR, OnDeletePolicy.FAIL))
            assertEquals(message, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, name, indexes, fact)
            }.message)
            assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(null, name, indexes, OPPOSITE_PROPERTY.at(gap, OppositePropertyFact(null), replaced))
            }
            assertEquals(result, XdModel.captureModelDeclarations(null, name, indexes, OPPOSITE_PROPERTY.at(gap, opposite, replaced)))
            assertEquals(message, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, name, indexes)
            }.message)
        }
    }

    @Test
    fun currentPluginTraversalIsOrderedAndIndependentOfInstallation() = isolated {
        val l = XdModel.registerNode(L)
        val m = XdModel.registerNode(M)
        val n = XdModel.registerNode(N)
        val p = XdModel.hierarchy.getValue("P")
        val z = XdModel.registerNode(Z)
        val a = XdModel.registerNode(A)
        XdModel.registerNode(B)
        XdModel.registerNode(Child)
        val lName = TYPE_NAME.at(l, "L")
        val mName = TYPE_NAME.at(m, "M")
        val container = "kotlinx.dnq.ModelRelationshipDeclarationCaptureTestKt"
        val auto = DeclarationPropertyId(container, "automaticBack")
        val original = n.linkProperties.getValue("automatic")
        val opposite = OPPOSITE_PROPERTY.at(n, OppositePropertyFact(auto), original)
        val expectedN = DeclarationPropertyId("N", "automatic")
        val autoBack = p.linkProperties.getValue("automaticBack")
        val backReference = OPPOSITE_PROPERTY.at(p, OppositePropertyFact(expectedN), autoBack)
        val autoOwner = LINK_OWNER.at(p, container, autoBack)
        val autoName = KOTLIN_NAME.at(p, "automaticBack", autoBack)
        val noPlugins = guarded {
            assertEquals("Missing declaration fact opposite property identity for ${N.javaClass.name}::automatic",
                assertFailsWith<MissingDeclarationFact> {
                    XdModel.captureModelDeclarations(null, lName, mName, backReference, autoOwner, autoName)
                }.message)
            val conflict = OPPOSITE_PROPERTY.at(n, OppositePropertyFact(DeclarationPropertyId("Other", "automaticBack")), original)
            val lastAddress = XdModel.hierarchy.keys.last { it == "N" || it == "P" }
            val message = if (lastAddress == "N") "Conflicting property origin for N::automatic"
                else "Conflicting property origin for P::automaticBack"
            assertEquals(message, assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(null, lName, mName, conflict, backReference, autoOwner, autoName)
            }.message)
            XdModel.captureModelDeclarations(null, lName, mName, opposite, backReference, autoOwner, autoName)
        }
        assertEquals(emptyList(), noPlugins.extensionVisits)
        assertEquals(emptyList(), noPlugins.pluginClasses)
        assertEquals(auto, noPlugins.end("N", "automatic").oppositeProperty)
        assertEquals(auto, noPlugins.end("P", "automaticBack").property)
        assertEquals(expectedN, noPlugins.end("P", "automaticBack").oppositeProperty)
        val automatic = LinkSlotId("P", "automaticBack")
        assertEquals(LinkProvenance(NATURAL, emptyList()), noPlugins.links.getValue(automatic))
        assertEquals(auto, noPlugins.expectedRelationshipTarget().unlabeledUses.single { it.end.slot == automatic }
            .end.declaration.property)
        val proven = guarded {
            XdModel.captureModelDeclarations(null, lName, mName, opposite, backReference, autoOwner, autoName,
                LINK_DECLARING_RECEIVER.at(p, "P", autoBack))
        }
        val backed = proven.expectedRelationshipTarget().edges.getValue("P__automaticBack_link").uses.single()
        assertEquals(automatic, backed.end.slot)
        assertEquals(auto, backed.end.declaration.property)
        assertEquals("P", backed.provenance?.declaringType)

        val first = Plugin(listOf(L::chosen, M::selected, P::naturalPlugin))
        val second = Plugin(listOf(P::naturalPlugin))
        install(first)
        val overwritten = p.linkProperties.getValue("naturalPlugin")
        install(second)
        val chosen = l.linkProperties.getValue("chosen")
        val selected = m.linkProperties.getValue("selected")
        val natural = p.linkProperties.getValue("naturalPlugin")
        assertNotSame(overwritten, natural)
        val parent = l.linkProperties.getValue("parent")
        val duplicate = chosen.copy()
        m.linkProperties["chosen"] = duplicate
        val candidates = arrayOf(PluginLinkCandidate(l, "parent", parent), PluginLinkCandidate(l, "chosen", chosen),
            PluginLinkCandidate(m, "selected", selected), PluginLinkCandidate(m, "chosen", duplicate))
        val current = listOf(M::selected, L::chosen, M::selected, P::naturalPlugin)
        first.current = object : AbstractList<KProperty1<out XdEntity, *>>() {
            override val size get() = access.read(current.size)
            override fun get(index: Int) = access.read(current[index])
        }
        second.current = listOf(L::chosen)
        blocked { first.typeExtensions }
        blocked { first.current.iterator().hasNext() }
        val chosenOrigins = LINK_INSTALL_ORIGINS.at(l, InstalledLinkOrigins(0), chosen)
        val naturalOrigin = LINK_INSTALL_ORIGINS.at(p, InstalledLinkOrigins(1), natural)
        val copiedOwner = LINK_OWNER.at(m, container, duplicate)
        val facts = arrayOf(lName, mName, opposite, backReference, autoOwner, autoName,
            LINK_INSTALL_ORIGINS.at(p, InstalledLinkOrigins(), autoBack),
            LINK_OWNER.at(l, container, chosen), KOTLIN_NAME.at(l, "chosen", chosen),
            chosenOrigins,
            LINK_OWNER.at(m, container, selected), KOTLIN_NAME.at(m, "selected", selected),
            LINK_INSTALL_ORIGINS.at(m, InstalledLinkOrigins(0), selected),
            LINK_OWNER.at(p, container, natural), KOTLIN_NAME.at(p, "naturalPlugin", natural),
            naturalOrigin,
            copiedOwner, KOTLIN_NAME.at(m, "chosen", duplicate),
            LINK_INSTALL_ORIGINS.at(m, InstalledLinkOrigins(), duplicate))
        val q = ExtensionVisitFact(DeclarationPropertyId(container, "selected"), 2)
        val r = ExtensionVisitFact(DeclarationPropertyId(container, "chosen"), 1, 3)
        val s = ExtensionVisitFact(DeclarationPropertyId(container, "naturalPlugin"))
        val secondVisit = PluginOccurrenceFact(1, second, ExtensionVisitFact(DeclarationPropertyId(container, "chosen"), 1, 3))
        val entry = PluginOccurrenceFact(0, first, q, r, q, s)
        val batch = PluginTraversalFacts(candidates, entry, secondVisit)
        candidates[3] = candidates[1]
        guarded {
            val missing = "Missing declaration fact extension traversal for plugin #0 (${first.javaClass.name})"
            assertEquals(missing, assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(null, *facts) }.message)
            val missingOrigin = "Missing declaration fact link installation origins for ${L.javaClass.name}::chosen"
            assertEquals(missingOrigin, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(batch, *facts.filter { it !== chosenOrigins }.toTypedArray())
            }.message)
            val withoutNaturalOrigin = facts.filter { it !== naturalOrigin }.toTypedArray()
            assertEquals("Missing declaration fact link installation origins for ${P.javaClass.name}::naturalPlugin",
                assertFailsWith<MissingDeclarationFact> {
                    XdModel.captureModelDeclarations(batch, *withoutNaturalOrigin,
                        LINK_INSTALL_ORIGINS.at(p, InstalledLinkOrigins(0), overwritten))
                }.message)
            assertEquals("Invalid link installation origin for P::naturalPlugin", assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(batch, *withoutNaturalOrigin,
                    LINK_INSTALL_ORIGINS.at(p, InstalledLinkOrigins(0, 1), natural))
            }.message)
            val otherOwner = LINK_OWNER.at(m, "M", duplicate)
            val address = XdModel.hierarchy.keys.last { it == "L" || it == "M" }
            assertEquals("Conflicting property origin for $address::chosen", assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(batch, *facts.filter { it !== copiedOwner }.toTypedArray(), otherOwner)
            }.message)
            val result = XdModel.captureModelDeclarations(batch, *facts)
            assertEquals(DeclarationPropertyId(container, "chosen"), result.end("M", "chosen").property)
            assertEquals(listOf(first.javaClass.name, first.javaClass.name), result.pluginClasses)
            fun visit(ordinal: Int, name: String, vararg matches: LinkSlotId) =
                ExtensionVisit(ordinal, ExtensionDeclaration(first.javaClass.name, DeclarationPropertyId(container, name)), matches.toList())
            assertEquals(listOf(visit(0, "selected", LinkSlotId("M", "selected")),
                visit(0, "chosen", LinkSlotId("L", "chosen"), LinkSlotId("M", "chosen")),
                visit(0, "selected", LinkSlotId("M", "selected")), visit(0, "naturalPlugin"),
                visit(1, "chosen", LinkSlotId("L", "chosen"), LinkSlotId("M", "chosen"))), result.extensionVisits)
            assertEquals(listOf("parent", "chosen"), result.declarations.types.getValue("L").endpoints.map { it.property.kotlinName })
            assertEquals(NATURAL, result.end("P", "naturalPlugin").registrationCategory)
            assertEquals(NON_NATURAL, result.end("L", "chosen").registrationCategory)
            assertEquals(listOf(0), result.links.getValue(LinkSlotId("L", "chosen")).installedPluginOrdinals)
            assertEquals(listOf(1), result.links.getValue(LinkSlotId("P", "naturalPlugin")).installedPluginOrdinals)
            assertEquals(emptyList(), result.links.getValue(LinkSlotId("M", "chosen")).installedPluginOrdinals)
            assertEquals(emptyList(), result.links.getValue(LinkSlotId("P", "automaticBack")).installedPluginOrdinals)
            val reversed = PluginTraversalFacts(batch.candidates.toTypedArray(), secondVisit, entry)
            assertEquals(result.extensionVisits, XdModel.captureModelDeclarations(reversed, *facts).extensionVisits)
            assertEquals(result, XdModel.captureModelDeclarations(batch, *facts))
            assertEquals(missing, assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(null, *facts) }.message)
            val previous = first.current
            first.current = emptyList()
            second.current = emptyList()
            val empty = PluginTraversalFacts(batch.candidates.toTypedArray(), PluginOccurrenceFact(0, first), PluginOccurrenceFact(1, second))
            assertEquals(emptyList(), XdModel.captureModelDeclarations(empty, *facts).extensionVisits)
            first.current = previous
            second.current = listOf(L::chosen)
            assertEquals("Missing declaration fact extension traversal for plugin #1 (${second.javaClass.name})",
                assertFailsWith<MissingDeclarationFact> {
                    XdModel.captureModelDeclarations(PluginTraversalFacts(batch.candidates.toTypedArray(), entry), *facts)
                }.message)
            for (bad in listOf(PluginTraversalFacts(candidates, entry, secondVisit),
                PluginTraversalFacts(batch.candidates.toTypedArray(), entry, entry, secondVisit),
                PluginTraversalFacts(batch.candidates.toTypedArray(), PluginOccurrenceFact(0, second), secondVisit),
                PluginTraversalFacts(batch.candidates.toTypedArray(), PluginOccurrenceFact(0, first,
                    ExtensionVisitFact(DeclarationPropertyId(container, "chosen"), 3, 1)), secondVisit))) {
                assertFailsWith<IllegalArgumentException> { XdModel.captureModelDeclarations(bad, *facts) }
            }
            l.linkProperties["parent"] = parent.copy()
            assertFailsWith<IllegalArgumentException> { XdModel.captureModelDeclarations(batch, *facts) }
            assertFailsWith<UnsupportedOperationException> { (result.extensionVisits as MutableList<*>).clear() }
            assertFailsWith<UnsupportedOperationException> { (result.extensionVisits[1].matches as MutableList<*>).clear() }
            assertFailsWith<UnsupportedOperationException> { (result.links as MutableMap<*, *>).clear() }
            assertFailsWith<UnsupportedOperationException> {
                (result.links.getValue(LinkSlotId("L", "chosen")).installedPluginOrdinals as MutableList<*>).clear()
            }
            l.linkProperties.clear()
            XdModel.plugins.clear()
            assertEquals(listOf("parent", "chosen"), result.declarations.types.getValue("L").endpoints.map { it.property.kotlinName })
            assertEquals(listOf(LinkSlotId("L", "chosen"), LinkSlotId("M", "chosen")), result.extensionVisits[1].matches)
        }
        assertSame(z, XdModel.hierarchy["Z"])
        assertSame(a, XdModel.hierarchy["A"])
    }

    private fun registerCopiedSlotHosts(sourceFirst: Boolean): Pair<XdHierarchyNode, XdHierarchyNode> {
        // These keys collide, so both insertion orders can be exercised in the real hierarchy map.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        if (sourceFirst) XdModel.registerNodes(Aa, BB) else XdModel.registerNodes(BB, Aa)
        assertEquals(if (sourceFirst) listOf("Aa", "BB") else listOf("BB", "Aa"), XdModel.hierarchy.keys.toList())
        return XdModel.hierarchy.getValue("Aa") to XdModel.hierarchy.getValue("BB")
    }

    private fun CompleteDeclarationCapture.scalar(host: String, key: String) =
        declarations.types.getValue(host).scalars.single { it.property.kotlinName == key }

    @Test
    fun onlyWholeModelRecoversAnUnrepresentableTrustedScalarAtItsDeclaringSlot() = isolated {
        val child = XdModel.registerNode(StringBox)
        val parent = XdModel.hierarchy.getValue("Box")
        assertSame(parent, child.parentNode)
        assertFalse("item" in child.simpleProperties)
        val item = parent.simpleProperties.getValue("item")
        assertTrue(parent.hasRegisteredPropertyOrigin("item", item))
        assertIs<TypeVariable<*>>(item.property.returnType.javaType)
        val label = child.simpleProperties.getValue("label")
        assertTrue(child.hasRegisteredPropertyOrigin("label", label))
        blocked { StringBox.convert("value") }

        val type = LogicalScalarType("Pair", arrayOf("int", "long"))
        val recovery = LOGICAL_TYPE.at(parent, type, item)
        val knownLabelOverride = LOGICAL_TYPE.at(child, LogicalScalarType("String"), label)
        fun checkMissing(vararg facts: DeclarationFact<*>) {
            assertEquals("Missing declaration fact logical scalar type for ${Box.javaClass.name}::item",
                assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(null, *facts) }.message)
        }
        guarded {
            checkMissing()
            checkMissing(LOGICAL_TYPE.at(child, type, item))
            checkMissing(LOGICAL_TYPE.at(parent, type, item.copy()))
            assertEquals("Cannot identify simple property type name",
                assertFailsWith<IllegalArgumentException> { parent.captureTypeDeclaration(recovery) }.message)
            assertEquals("Cannot override declaration fact logical scalar type for ${StringBox.javaClass.name}::label",
                assertFailsWith<IllegalArgumentException> {
                    XdModel.captureModelDeclarations(null, recovery, knownLabelOverride)
                }.message)
            val result = XdModel.captureModelDeclarations(null, recovery)
            assertEquals(listOf("Box"), result.declarations.types.getValue("StringBox").ancestors)
            val scalar = result.scalar("Box", "item")
            assertEquals(DeclarationPropertyId("Box", "item"), scalar.property)
            assertEquals("item_value", scalar.databaseName)
            assertEquals("Pair", scalar.primitiveTypeName)
            assertEquals(listOf("int", "long"), scalar.parameters)
            assertEquals(mapOf(ScalarSlotId("Box", "item") to null, ScalarSlotId("StringBox", "label") to null),
                result.scalarInstallers)
            checkMissing()
        }
    }

    @Test
    fun copiedExtensionReceiverFactsMustAgreeWithoutFillingMissingFacts() {
        for (sourceFirst in listOf(true, false)) isolated {
            val (source, copyHost) = registerCopiedSlotHosts(sourceFirst)
            val plugin = Plugin(listOf(Aa::pluginLink))
            install(plugin)
            val original = source.linkProperties.getValue("pluginLink")
            val copy = original.copy()
            copyHost.linkProperties["pluginLink"] = copy
            assertSame(original.property, copy.property)
            val property = DeclarationPropertyId("kotlinx.dnq.ModelRelationshipDeclarationCaptureTestKt", "pluginLink")
            val traversal = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(0, plugin, ExtensionVisitFact(property)))
            val facts = arrayOf(
                LINK_OWNER.at(source, property.owner, original), KOTLIN_NAME.at(source, "pluginLink", original),
                LINK_INSTALL_ORIGINS.at(source, InstalledLinkOrigins(0), original),
                LINK_OWNER.at(copyHost, property.owner, copy), KOTLIN_NAME.at(copyHost, "pluginLink", copy),
                LINK_INSTALL_ORIGINS.at(copyHost, InstalledLinkOrigins(), copy)
            )
            val sourceReceiver = LINK_DECLARING_RECEIVER.at(source, "Aa", original)
            val copyReceiver = LINK_DECLARING_RECEIVER.at(copyHost, "Aa", copy)
            val sourceSlot = LinkSlotId("Aa", "pluginLink")
            val copySlot = LinkSlotId("BB", "pluginLink")
            val label = "Aa__pluginLink_link"
            guarded {
                val last = if (sourceFirst) "BB" else "Aa"
                assertEquals("Conflicting link declaration receiver for $last::pluginLink",
                    assertFailsWith<IllegalArgumentException> {
                        XdModel.captureModelDeclarations(traversal, *facts, sourceReceiver,
                            LINK_DECLARING_RECEIVER.at(copyHost, "BB", copy))
                    }.message)

                for ((fact, proven, unknown) in listOf(
                    Triple(sourceReceiver, sourceSlot, copySlot), Triple(copyReceiver, copySlot, sourceSlot)
                )) {
                    val capture = XdModel.captureModelDeclarations(traversal, *facts, fact)
                    assertEquals("Aa", capture.links.getValue(proven).declaringType)
                    assertNull(capture.links.getValue(unknown).declaringType)
                    val target = capture.expectedRelationshipTarget()
                    assertEquals(proven, target.edges.getValue(label).uses.single().end.slot)
                    assertEquals(unknown, target.unlabeledUses.single().end.slot)
                }

                val capture = XdModel.captureModelDeclarations(traversal, *facts, sourceReceiver, copyReceiver)
                assertEquals("Aa", capture.links.getValue(sourceSlot).declaringType)
                assertEquals("Aa", capture.links.getValue(copySlot).declaringType)
                val target = capture.expectedRelationshipTarget()
                assertFalse("BB__pluginLink_link" in target.edges)
                val edge = target.edges.getValue(label)
                assertEquals(LinkProjectionStatus.CONFLICT, edge.status)
                assertTrue(edge.storage.isEmpty())
                assertEquals(if (sourceFirst) listOf(sourceSlot, copySlot) else listOf(copySlot, sourceSlot),
                    edge.uses.map { it.end.slot })
                assertTrue(edge.uses.all { it.end.declaration.property == property && it.target == "Aa" })
            }
        }
    }

    @Test
    fun memberProofRejectsInstallerClaimsAcrossHostsAndSlotKinds() {
        for (sourceFirst in listOf(true, false)) isolated {
            val (source, copyHost) = registerCopiedSlotHosts(sourceFirst)
            val memberScalar = source.simpleProperties.getValue("ordinary")
            val memberLink = source.linkProperties.getValue("parent")
            assertTrue(source.hasRegisteredPropertyOrigin("ordinary", memberScalar))
            assertTrue(source.hasRegisteredPropertyOrigin("parent", memberLink))
            val scalarCopy = memberScalar.copy()
            val linkCopy = memberLink.copy()
            val scalarFromLink = memberScalar.copy(property = memberLink.property)
            val linkFromScalar = memberLink.copy(property = memberScalar.property)
            copyHost.simpleProperties["ordinary"] = scalarCopy
            copyHost.simpleProperties["parent"] = scalarFromLink
            copyHost.linkProperties["parent"] = linkCopy
            copyHost.linkProperties["ordinary"] = linkFromScalar
            val plugin = Plugin(emptyList())
            install(plugin)
            val batch = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(0, plugin))
            val scalarType = LOGICAL_TYPE.at(copyHost, LogicalScalarType("String"), scalarCopy)
            val crossType = LOGICAL_TYPE.at(copyHost, LogicalScalarType("Z"), scalarFromLink)
            val facts = arrayOf(
                SCALAR_OWNER.at(copyHost, "Aa", scalarCopy), KOTLIN_NAME.at(copyHost, "ordinary", scalarCopy),
                SCALAR_OWNER.at(copyHost, "Aa", scalarFromLink), KOTLIN_NAME.at(copyHost, "parent", scalarFromLink),
                LINK_OWNER.at(copyHost, "Aa", linkCopy), KOTLIN_NAME.at(copyHost, "parent", linkCopy),
                LINK_OWNER.at(copyHost, "Aa", linkFromScalar), KOTLIN_NAME.at(copyHost, "ordinary", linkFromScalar)
            )
            blocked { plugin.typeExtensions }
            guarded {
                for ((key, slot) in copyHost.linkProperties) {
                    for (origin in listOf(InstalledLinkOrigins(), InstalledLinkOrigins(0))) {
                        assertEquals("Cannot override declaration fact link installation origins for ${BB.javaClass.name}::$key",
                            assertFailsWith<IllegalArgumentException> {
                                XdModel.captureModelDeclarations(batch, *facts, scalarType, crossType,
                                    LINK_INSTALL_ORIGINS.at(copyHost, origin, slot))
                            }.message)
                    }
                }
                for ((key, slot) in copyHost.simpleProperties) {
                    for (origin in listOf(ScalarInstallerFact.NoPlugin, ScalarInstallerFact.Occurrence(plugin, 0))) {
                        assertEquals("Cannot override declaration fact scalar installer occurrence for ${BB.javaClass.name}::$key",
                            assertFailsWith<IllegalArgumentException> {
                                XdModel.captureModelDeclarations(batch, *facts, scalarType, crossType,
                                    SCALAR_INSTALLER.at(copyHost, origin, slot))
                            }.message)
                    }
                }
                for ((key, type) in listOf("ordinary" to crossType, "parent" to scalarType)) {
                    assertEquals("Missing declaration fact logical scalar type for ${BB.javaClass.name}::$key",
                        assertFailsWith<MissingDeclarationFact> {
                            XdModel.captureModelDeclarations(batch, *facts, type)
                        }.message)
                }
                val last = if (sourceFirst) "BB" else "Aa"
                assertEquals("Conflicting logical scalar type for $last::ordinary", assertFailsWith<IllegalArgumentException> {
                    XdModel.captureModelDeclarations(batch, *facts, crossType,
                        LOGICAL_TYPE.at(copyHost, LogicalScalarType("Int"), scalarCopy))
                }.message)
                assertEquals("Conflicting logical scalar type for BB::parent", assertFailsWith<IllegalArgumentException> {
                    XdModel.captureModelDeclarations(batch, *facts, scalarType,
                        LOGICAL_TYPE.at(copyHost, LogicalScalarType("String"), scalarFromLink))
                }.message)
                val result = XdModel.captureModelDeclarations(batch, *facts, scalarType, crossType)
                assertEquals(mapOf(ScalarSlotId("Aa", "ordinary") to null, ScalarSlotId("BB", "ordinary") to null,
                    ScalarSlotId("BB", "parent") to null), result.scalarInstallers)
                assertEquals(setOf(LinkSlotId("Aa", "parent"), LinkSlotId("BB", "parent"), LinkSlotId("BB", "ordinary")),
                    result.links.keys)
                assertTrue(result.links.values.all { it.installedPluginOrdinals.isEmpty() })
                assertEquals("String", result.scalar("BB", "ordinary").primitiveTypeName)
                assertEquals("Z", result.scalar("BB", "parent").primitiveTypeName)
                assertEquals(DeclarationPropertyId("Aa", "ordinary"), result.end("BB", "ordinary").property)
                assertEquals(DeclarationPropertyId("Aa", "parent"), result.end("BB", "parent").property)
                val original = LinkSlotId("Aa", "parent")
                val copied = LinkSlotId("BB", "parent")
                assertEquals("Aa", result.links.getValue(original).declaringType)
                assertEquals("Aa", result.links.getValue(copied).declaringType)
                val target = result.expectedRelationshipTarget()
                assertFalse("BB__parent_link" in target.edges)
                val edge = target.edges.getValue("Aa__parent_link")
                assertEquals(LinkProjectionStatus.CONFLICT, edge.status)
                assertTrue(edge.storage.isEmpty())
                assertEquals(if (sourceFirst) listOf(original, copied) else listOf(copied, original),
                    edge.uses.map { it.end.slot })
                assertTrue(edge.uses.all { it.end.declaration.property == DeclarationPropertyId("Aa", "parent") })
            }
        }
    }

    @Test
    fun equalButDistinctMemberReferenceRequiresItsOwnInstallerFact() {
        for (sourceFirst in listOf(true, false)) isolated {
            val (source, copyHost) = registerCopiedSlotHosts(sourceFirst)
            val member = source.simpleProperties.getValue("ordinary")
            assertTrue(source.hasRegisteredPropertyOrigin("ordinary", member))
            // A fresh Kotlin Reflect class wrapper gives this fixture its own member references.
            val reflected = Reflection.createKotlinClass(Aa::class.java).declaredMemberProperties
                .single { it.name == "ordinary" }
            assertNotSame(member.property, reflected)
            assertEquals(member.property, reflected)
            assertEquals(member.property.hashCode(), reflected.hashCode())
            val copy = member.copy(property = reflected)
            copyHost.simpleProperties["ordinary"] = copy
            assertFalse(copyHost.hasRegisteredPropertyOrigin("ordinary", copy))

            val plugin = Plugin(emptyList())
            install(plugin)
            val batch = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(0, plugin))
            val facts = arrayOf<DeclarationFact<*>>(
                SCALAR_OWNER.at(copyHost, "Aa", copy),
                KOTLIN_NAME.at(copyHost, "ordinary", copy),
                LOGICAL_TYPE.at(copyHost, LogicalScalarType("String"), copy)
            )
            blocked { plugin.typeExtensions }
            guarded {
                assertEquals("Missing declaration fact scalar installer occurrence for ${BB.javaClass.name}::ordinary",
                    assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(batch, *facts) }.message)
                val result = XdModel.captureModelDeclarations(batch, *facts,
                    SCALAR_INSTALLER.at(copyHost, ScalarInstallerFact.NoPlugin, copy))
                assertEquals(mapOf(ScalarSlotId("Aa", "ordinary") to null, ScalarSlotId("BB", "ordinary") to null),
                    result.scalarInstallers)
                assertEquals(listOf(Plugin::class.java.name), result.pluginClasses)
                assertEquals(emptyList(), result.extensionVisits)
                for (host in listOf("Aa", "BB")) {
                    val scalar = result.scalar(host, "ordinary")
                    assertEquals(DeclarationPropertyId("Aa", "ordinary"), scalar.property)
                    assertEquals("member_value", scalar.databaseName)
                    assertEquals("String", scalar.primitiveTypeName)
                    assertNull(scalar.parameters)
                }
            }
        }
    }

    @Test
    fun suppliedScalarTypesAgreeByReferenceWithoutTransferringSlotFacts() {
        for (sourceFirst in listOf(true, false)) isolated {
            val (source, copyHost) = registerCopiedSlotHosts(sourceFirst)
            val plugin = Plugin(listOf(Aa::extra))
            install(plugin)
            plugin.current = emptyList()
            val batch = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(0, plugin))
            val installed = source.simpleProperties.getValue("extra")
            val manual = installed.copy(delegate = source.simpleProperties.getValue("ordinary").delegate)
            copyHost.simpleProperties["extra"] = manual
            val owner = "kotlinx.dnq.ModelRelationshipDeclarationCaptureTestKt"
            val installedFacts = arrayOf<DeclarationFact<*>>(
                SCALAR_OWNER.at(source, owner, installed), KOTLIN_NAME.at(source, "extra", installed),
                SCALAR_INSTALLER.at(source, ScalarInstallerFact.Occurrence(plugin, 0), installed)
            )
            fun capture(
                sourceType: LogicalScalarType, copyType: LogicalScalarType?, copyInstaller: Boolean = true,
                slot: XdHierarchyNode.SimpleProperty = manual
            ): CompleteDeclarationCapture {
                val facts = installedFacts.toMutableList()
                facts += LOGICAL_TYPE.at(source, sourceType, installed)
                facts += SCALAR_OWNER.at(copyHost, owner, slot)
                facts += KOTLIN_NAME.at(copyHost, "extra", slot)
                if (copyType != null) facts += LOGICAL_TYPE.at(copyHost, copyType, slot)
                if (copyInstaller) facts += SCALAR_INSTALLER.at(copyHost, ScalarInstallerFact.NoPlugin, slot)
                return XdModel.captureModelDeclarations(batch, *facts.toTypedArray())
            }
            blocked { plugin.typeExtensions }
            guarded {
                val plain = LogicalScalarType("String")
                assertEquals("Missing declaration fact scalar installer occurrence for ${BB.javaClass.name}::extra",
                    assertFailsWith<MissingDeclarationFact> { capture(plain, plain, copyInstaller = false) }.message)
                assertEquals("Missing declaration fact logical scalar type for ${BB.javaClass.name}::extra",
                    assertFailsWith<MissingDeclarationFact> { capture(plain, null) }.message)
                // Supply detached shapes to exercise parameter consistency independently of the installed delegate.
                val ordered = LogicalScalarType("Shape", arrayOf("left", "right"))
                val last = if (sourceFirst) "BB" else "Aa"
                for ((first, second) in listOf(
                    plain to LogicalScalarType("Int"),
                    ordered to LogicalScalarType("Shape", arrayOf("right", "left")),
                    plain to LogicalScalarType("String", emptyArray())
                )) {
                    assertEquals("Conflicting logical scalar type for $last::extra",
                        assertFailsWith<IllegalArgumentException> { capture(first, second) }.message)
                }
                val matching = capture(ordered, LogicalScalarType("Shape", arrayOf("left", "right")))
                assertEquals(listOf("left", "right"), matching.scalar("BB", "extra").parameters)
                val result = capture(plain, LogicalScalarType("String"))
                assertEquals(0, result.scalarInstallers.getValue(ScalarSlotId("Aa", "extra")))
                assertNull(result.scalarInstallers.getValue(ScalarSlotId("BB", "extra")))
                assertEquals("extra", result.scalar("Aa", "extra").databaseName)
                assertEquals("member_value", result.scalar("BB", "extra").databaseName)
                assertEquals(DeclarationPropertyId(owner, "extra"), result.scalar("Aa", "extra").property)
                assertEquals(result.scalar("Aa", "extra").property, result.scalar("BB", "extra").property)
                assertNull(result.scalar("BB", "extra").parameters)

                val namesake = manual.copy(property = Aa::extra)
                assertNotSame(installed.property, namesake.property)
                copyHost.simpleProperties["extra"] = namesake
                val independent = capture(plain, LogicalScalarType("Int"), slot = namesake)
                assertEquals(independent.scalar("Aa", "extra").property, independent.scalar("BB", "extra").property)
                assertEquals("String", independent.scalar("Aa", "extra").primitiveTypeName)
                assertEquals("Int", independent.scalar("BB", "extra").primitiveTypeName)
                copyHost.simpleProperties.clear()
                assertEquals("member_value", result.scalar("BB", "extra").databaseName)
                assertNull(result.scalarInstallers.getValue(ScalarSlotId("BB", "extra")))
            }
        }
    }

    @Test
    fun verifiedNonExtensionScalarCannotHaveAPluginInstaller() = isolated {
        val host = XdModel.registerNode(Host)
        val plugin = Plugin(emptyList())
        install(plugin)
        val batch = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(0, plugin))
        val javaClass = host.entityType.javaClass.enclosingClass
        val klass = javaClass.kotlin
        // Pin the actual kotlin-reflect 2.1.0 collection, not the filtered member list.
        val data = checkNotNull(((klass as Any).javaClass.getMethod("getData").invoke(klass) as Lazy<*>).value)
        val members = data.javaClass.getDeclaredField("declaredNonStaticMembers\$delegate")
            .apply { isAccessible = true }.get(data) as Function0<*>
        val pinnedMembers = members()
        try {
            assertSame(klass, javaClass.kotlin)
            val property = klass.declaredMemberProperties.single { it.name == "reflected" }
            host.process(property, host.simpleProperties.getValue("ordinary").delegate)
            val slot = host.simpleProperties.getValue("reflected")
            assertFalse(host.hasRegisteredPropertyOrigin("reflected", slot))
            assertSame(property, slot.property)
            guarded {
                val impossible = SCALAR_INSTALLER.at(host, ScalarInstallerFact.Occurrence(plugin, 0), slot)
                val message = "Cannot override declaration fact scalar installer occurrence for ${Host.javaClass.name}::reflected"
                assertEquals(message, assertFailsWith<IllegalArgumentException> {
                    XdModel.captureModelDeclarations(batch, impossible)
                }.message)
                val result = XdModel.captureModelDeclarations(batch)
                assertEquals(mapOf(ScalarSlotId("Host", "ordinary") to null, ScalarSlotId("Host", "reflected") to null),
                    result.scalarInstallers)
                assertEquals(DeclarationPropertyId("Host", "reflected"), result.scalar("Host", "reflected").property)
            }
            assertSame(property, javaClass.kotlin.declaredMemberProperties.single { it.name == "reflected" })
        } finally {
            Reference.reachabilityFence(pinnedMembers)
            Reference.reachabilityFence(klass)
        }
    }

    @Test
    fun survivingScalarInstallerIsAnExactOccurrenceIndependentOfOwnerAndVisits() {
        val first = captureScalarInstallation(0)
        val second = captureScalarInstallation(1)
        val otherClass = captureScalarInstallation(1, distinctSecond = true)
        assertNotEquals(first, second)
        assertEquals(first.copy(scalarInstallers = second.scalarInstallers), second)
        assertNotEquals(second, otherClass)
        assertEquals(second.copy(pluginClasses = otherClass.pluginClasses), otherClass)
    }

    private fun captureScalarInstallation(ordinal: Int, distinctSecond: Boolean = false): CompleteDeclarationCapture = isolated {
        val host = XdModel.registerNode(Host)
        val plugin = Plugin(emptyList())
        val second = if (distinctSecond) OtherPlugin() else plugin
        plugin.current = if (ordinal == 0) listOf(Host::x) else emptyList()
        install(plugin)
        val beforeSecond = host.simpleProperties["x"]
        assertEquals(ordinal == 0, beforeSecond != null)
        plugin.current = emptyList()
        second.current = if (ordinal == 1) listOf(Host::x) else emptyList()
        install(second)
        second.current = emptyList()

        val slot = host.simpleProperties.getValue("x")
        if (ordinal == 0) assertSame(beforeSecond, slot)
        val slotId = ScalarSlotId("Host", "x")
        val ordinarySlotId = ScalarSlotId("Host", "ordinary")
        val batch = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(1, second), PluginOccurrenceFact(0, plugin))
        val ownerId = "kotlinx.dnq.ModelRelationshipDeclarationCaptureTestKt"
        val name = KOTLIN_NAME.at(host, "x", slot)
        val type = LOGICAL_TYPE.at(host, LogicalScalarType("String"), slot)
        val owner = SCALAR_OWNER.at(host, ownerId, slot)
        val installer = if (ordinal == 0) plugin else second
        fun installingOccurrence() = SCALAR_INSTALLER.at(host, ScalarInstallerFact.Occurrence(installer, ordinal), slot)
        fun checkMissing(label: String, vararg facts: DeclarationFact<*>) {
            assertEquals("Missing declaration fact $label for ${Host.javaClass.name}::x",
                assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations(batch, *facts) }.message)
        }

        blocked { installer.typeExtensions }
        guarded {
            val missingInstaller = "scalar installer occurrence"
            checkMissing("scalar declaration owner", name, type, installingOccurrence())
            checkMissing("scalar declaration owner", name, type, installingOccurrence(), SCALAR_OWNER.at(host, ownerId, slot.copy()))
            checkMissing(missingInstaller, name, type, owner)
            checkMissing(missingInstaller, name, type, owner,
                SCALAR_INSTALLER.at(host, ScalarInstallerFact.Occurrence(installer, null), slot))
            checkMissing(missingInstaller, name, type, owner,
                SCALAR_INSTALLER.at(host, ScalarInstallerFact.Occurrence(installer, ordinal), slot.copy()))
            val result = XdModel.captureModelDeclarations(batch, name, type, owner, installingOccurrence())
            val ordinary = host.simpleProperties.getValue("ordinary")
            val expected = mapOf(ordinarySlotId to null, slotId to if (ordinal == 0) 0 else 1)
            assertEquals(expected, result.scalarInstallers)
            assertEquals(emptyList(), result.extensionVisits)
            assertEquals(listOf(plugin.javaClass.name, second.javaClass.name), result.pluginClasses)
            assertEquals(listOf(DeclarationPropertyId("Host", "ordinary"), DeclarationPropertyId(ownerId, "x")),
                result.declarations.types.getValue("Host").scalars.map { it.property })
            checkMissing(missingInstaller, name, type, owner)
            assertEquals(result, XdModel.captureModelDeclarations(batch, name, type, owner, installingOccurrence()))

            val invalid = listOf(ScalarInstallerFact.Occurrence(installer, 2),
                ScalarInstallerFact.Occurrence(Plugin(emptyList()), ordinal))
            for (occurrence in invalid) {
                val fact = SCALAR_INSTALLER.at(host, occurrence, slot)
                val message = "Invalid scalar installer occurrence #${occurrence.ordinal} for ${Host.javaClass.name}::x"
                assertEquals(message, assertFailsWith<IllegalArgumentException> {
                    XdModel.captureModelDeclarations(batch, name, type, owner, fact)
                }.message)
            }
            for (extra in listOf(installingOccurrence(),
                SCALAR_INSTALLER.at(host, ScalarInstallerFact.NoPlugin, ordinary),
                SCALAR_OWNER.at(host, "Host", ordinary))) {
                val failure = assertFailsWith<IllegalArgumentException> {
                    XdModel.captureModelDeclarations(batch, name, type, owner, installingOccurrence(), extra)
                }
                assertFalse(failure is MissingDeclarationFact)
            }

            // A later non-plugin write replaces the slot, not its declaration identity.
            host.process(Host::x, slot.delegate)
            val current = host.simpleProperties.getValue("x")
            assertNotSame(slot, current)
            val currentName = KOTLIN_NAME.at(host, "x", current)
            val currentType = LOGICAL_TYPE.at(host, LogicalScalarType("String"), current)
            val currentOwner = SCALAR_OWNER.at(host, ownerId, current)
            checkMissing(missingInstaller, currentName, currentType, currentOwner, installingOccurrence())
            val manual = XdModel.captureModelDeclarations(batch, currentName, currentType, currentOwner,
                SCALAR_INSTALLER.at(host, ScalarInstallerFact.NoPlugin, current))
            assertEquals(mapOf(ordinarySlotId to null, slotId to null), manual.scalarInstallers)
            assertEquals(result.declarations, manual.declarations)

            assertFailsWith<UnsupportedOperationException> { (result.pluginClasses as MutableList<*>).clear() }
            assertFailsWith<UnsupportedOperationException> { (result.scalarInstallers as MutableMap<*, *>).clear() }
            host.simpleProperties.clear()
            XdModel.plugins.clear()
            assertEquals(listOf(plugin.javaClass.name, second.javaClass.name), result.pluginClasses)
            assertEquals(expected, result.scalarInstallers)
            result
        }
    }
}

private var ModelRelationshipDeclarationCaptureTest.P.automaticBack: ModelRelationshipDeclarationCaptureTest.N?
    by xdLink0_1(ModelRelationshipDeclarationCaptureTest.N::automatic)
private var ModelRelationshipDeclarationCaptureTest.P.naturalPlugin by xdLink0_1(ModelRelationshipDeclarationCaptureTest.P)
private var ModelRelationshipDeclarationCaptureTest.L.chosen by xdLink0_1(ModelRelationshipDeclarationCaptureTest.P)
private var ModelRelationshipDeclarationCaptureTest.M.selected by xdLink0_1(ModelRelationshipDeclarationCaptureTest.P)
private var ModelRelationshipDeclarationCaptureTest.Host.x by xdStringProp()
private var ModelRelationshipDeclarationCaptureTest.Aa.extra by xdStringProp()
private var ModelRelationshipDeclarationCaptureTest.Aa.pluginLink by xdLink0_1(ModelRelationshipDeclarationCaptureTest.Aa)
