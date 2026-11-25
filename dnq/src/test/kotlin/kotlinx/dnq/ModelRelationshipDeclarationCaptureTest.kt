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
import kotlinx.dnq.store.container.StoreContainer
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.KOTLIN_NAME
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_INSTALL_ORIGINS
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_OWNER
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_TARGET
import kotlinx.dnq.util.DeclarationFactKind.Companion.OPPOSITE_PROPERTY
import kotlinx.dnq.util.DeclarationFactKind.Companion.TYPE_NAME
import kotlinx.dnq.util.XdHierarchyNode.LinkProperty
import org.junit.Test
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1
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
    }

    class L(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<L>(NoStore) {
            override val entityType get() = access.read("L")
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

    private class Plugin(var current: List<KProperty1<out XdEntity, *>>) : XdModelPlugin {
        override val typeExtensions get() = access.read(current)
    }

    private fun install(vararg plugins: XdModelPlugin) = XdModel.withPlugins(object : XdModelPlugins {
        override val plugins = plugins.toList()
    })

    private fun isolated(block: () -> Unit) {
        val hierarchy = HashMap(XdModel.hierarchy)
        val plugins = XdModel.plugins.toList()
        XdModel.hierarchy.clear()
        XdModel.plugins.clear()
        try {
            block()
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
        assertEquals(miss.links + (LinkSlotId("Z", "cross") to LinkProvenance(NATURAL, emptyList())), paired.links)
        child.linkProperties["back"] = back
        rename("pp", "qq")
        val hit = guarded { XdModel.captureModelDeclarations(null, lName) }
        assertEquals(DeclarationPropertyId("Child", "back"), hit.end("Child", "back").property)
        assertEquals(DirectedAssociationEnd, hit.end("Child", "back").endType)
        assertEquals("local", hit.end("Child", "back").databaseName)
        assertEquals(miss.end("Z", "inherited"), hit.end("Z", "inherited"))
        assertEquals(miss.end("Z", "parentRole"), hit.end("Z", "parentRole"))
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
    fun refusalAndFreshRetryDoNotDispatchToApplicationReceivers() = isolated {
        val gap = XdModel.registerNode(Gap)
        val l = XdModel.registerNode(L)
        blocked { XdModel[L] }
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
        val noPlugins = guarded { XdModel.captureModelDeclarations(null, lName, mName, opposite, backReference, autoOwner, autoName) }
        assertEquals(emptyList(), noPlugins.extensionVisits)
        assertEquals(auto, noPlugins.end("N", "automatic").oppositeProperty)
        assertEquals(expectedN, noPlugins.end("P", "automaticBack").oppositeProperty)
        assertEquals(emptyList(), noPlugins.links.getValue(LinkSlotId("P", "automaticBack")).installedPluginOrdinals)

        val first = Plugin(listOf(L::chosen, M::selected, P::naturalPlugin))
        val second = Plugin(listOf(P::naturalPlugin))
        install(first, second)
        val chosen = l.linkProperties.getValue("chosen")
        val selected = m.linkProperties.getValue("selected")
        val natural = p.linkProperties.getValue("naturalPlugin")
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
        val facts = arrayOf(lName, mName, opposite, backReference, autoOwner, autoName,
            LINK_INSTALL_ORIGINS.at(p, InstalledLinkOrigins(), autoBack),
            LINK_OWNER.at(l, container, chosen), KOTLIN_NAME.at(l, "chosen", chosen),
            LINK_INSTALL_ORIGINS.at(l, InstalledLinkOrigins(0), chosen),
            LINK_OWNER.at(m, container, selected), KOTLIN_NAME.at(m, "selected", selected),
            LINK_INSTALL_ORIGINS.at(m, InstalledLinkOrigins(0), selected),
            LINK_OWNER.at(p, container, natural), KOTLIN_NAME.at(p, "naturalPlugin", natural),
            LINK_INSTALL_ORIGINS.at(p, InstalledLinkOrigins(0, 1), natural),
            LINK_OWNER.at(m, container, duplicate), KOTLIN_NAME.at(m, "chosen", duplicate),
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
            val result = XdModel.captureModelDeclarations(batch, *facts)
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
            assertEquals(listOf(0, 1), result.links.getValue(LinkSlotId("P", "naturalPlugin")).installedPluginOrdinals)
            assertEquals(emptyList(), result.links.getValue(LinkSlotId("M", "chosen")).installedPluginOrdinals)
            assertEquals(emptyList(), result.links.getValue(LinkSlotId("P", "automaticBack")).installedPluginOrdinals)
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
}

private var ModelRelationshipDeclarationCaptureTest.P.automaticBack: ModelRelationshipDeclarationCaptureTest.N?
    by xdLink0_1(ModelRelationshipDeclarationCaptureTest.N::automatic)
private var ModelRelationshipDeclarationCaptureTest.P.naturalPlugin by xdLink0_1(ModelRelationshipDeclarationCaptureTest.P)
private var ModelRelationshipDeclarationCaptureTest.L.chosen by xdLink0_1(ModelRelationshipDeclarationCaptureTest.P)
private var ModelRelationshipDeclarationCaptureTest.M.selected by xdLink0_1(ModelRelationshipDeclarationCaptureTest.P)
