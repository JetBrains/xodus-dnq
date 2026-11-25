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
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.*
import kotlinx.dnq.simple.requireIf
import kotlinx.dnq.store.container.StoreContainer
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.KOTLIN_NAME
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_INSTALL_ORIGINS
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_OWNER
import kotlinx.dnq.util.DeclarationFactKind.Companion.OPPOSITE_PROPERTY
import kotlinx.dnq.util.DeclarationFactKind.Companion.TYPE_NAME
import org.joda.time.DateTime
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.*

private val ModelDeclarationSchemaTargetTest.L.q by xdLink0_1(ModelDeclarationSchemaTargetTest.Z)
private val ModelDeclarationSchemaTargetTest.L.r by xdLink0_1(ModelDeclarationSchemaTargetTest.Z)

class ModelDeclarationSchemaTargetTest {
    private object NoStore : StoreContainer {
        override val store: TransientEntityStore get() = error("Store")
    }

    abstract class P(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<P>(storeContainer = NoStore) {
            override val compositeIndices: List<List<KProperty1<P, *>>> get() = error("Index getter")
            override fun initEntityType(): Unit = error("Bootstrap")
            fun predicate(): Boolean = error("Predicate")
        }
        val id by xdRequiredStringProp(unique = true)
        val original by xdRequiredStringProp(dbName = "shadow")
        val dates by xdSetProp<P, DateTime>()
        val conditional by xdStringProp(constraints = { requireIf { predicate() } })
        val link by xdLink0_1(P)
    }

    class S(entity: Entity) : P(entity) {
        companion object : XdNaturalEntityType<S>(storeContainer = NoStore)
        val replacement by xdIntProp(dbName = "shadow")
        val text by xdBlobStringProp()
        val blob by xdBlobProp()
    }

    class Z(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Z>(storeContainer = NoStore)
        val childRole: L by xdParent<Z, L>(L::parent, "dad")
        val good by xdLink0_1(L)
    }

    class L(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<L>(NoStore) {
            var nameReads = 0
                private set
            override val entityType: String
                get() {
                    nameReads++
                    return "L"
                }
        }
        val parent: Z? by xdChild0_1<L, Z>(Z::childRole, "kid")
    }

    @Test
    fun contextsAndActualTargetSurviveOnlyWithFreshCompleteEvidence() = isolated {
        XdModel.registerNode(S)
        val node = XdModel.hierarchy.getValue("P")
        val indexes = INDEXES.at(node, ExplicitIndexFacts(arrayOf("link", "dates")))
        val plugin = object : XdModelPlugin {
            override val typeExtensions: List<KProperty1<out XdEntity, *>> get() = error("Plugin getter")
        }
        XdModel.plugins.add(plugin)
        val batch = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(0, plugin))
        val traps = mapOf<String, () -> Any?>("Store" to { P.entityStore }, "Bootstrap" to { P.initEntityType() },
            "Index getter" to { P.compositeIndices }, "Predicate" to { P.predicate() },
            "Plugin getter" to { plugin.typeExtensions })
        for ((message, trap) in traps) assertEquals(message, assertFailsWith<IllegalStateException> { trap() }.message)
        assertEquals("Store", assertFailsWith<IllegalStateException> { P.all() }.message)
        assertEquals("Store", assertFailsWith<IllegalStateException> { S.new() }.message)
        fun refuse() = assertEquals("Missing declaration fact extension traversal for plugin #0 (${plugin.javaClass.name})",
            assertFailsWith<MissingDeclarationFact> { XdModel.declarationSchemaTarget(null, indexes) }.message)
        refuse()
        val (p, s) = DeclarationSchemaContexts(XdModel.captureModelDeclarations(batch, indexes)).classes
            .let { it.getValue("P") to it.getValue("S") }
        assertTrue(p.type.isAbstract)
        assertEquals(listOf("P"), s.type.ancestors)
        for (context in listOf(p, s)) {
            assertEquals(setOf("shadow"), context.required)
            assertEquals(setOf("conditional"), context.conditionalRequiredCandidates)
            assertEquals(setOf("id", "dates"), context.indexedScalars)
            val dates = context.effectiveScalars.getValue("dates")
            assertEquals(ScalarSlotId("P", "dates"), dates.slot)
            assertEquals(DeclarationPropertyId("P", "dates"), dates.declaration.property)
        }
        assertEquals(DeclarationPropertyId("P", "original"), p.effectiveScalars.getValue("shadow").declaration.property)
        assertEquals(ScalarSlotId("S", "replacement"), s.effectiveScalars.getValue("shadow").slot)
        assertEquals(DeclarationPropertyId("S", "replacement"), s.effectiveScalars.getValue("shadow").declaration.property)
        val id = IndexFieldDeclaration("id", true)
        assertEquals(listOf(IndexDeclaration("P", listOf(id)),
            IndexDeclaration("P", listOf(IndexFieldDeclaration("link", false), IndexFieldDeclaration("dates", true)))), p.ownIndexes)
        assertEquals(listOf(IndexDeclaration("S", listOf(id))), s.ownIndexes)
        val base = mapOf("id" to "STRING true true", "shadow" to "STRING true true", "dates" to "EMBEDDEDSET/LONG true true",
            "conditional" to "STRING false false", "localEntityId" to "LONG true true")
        assertDeclarationTargets(XdModel.declarationSchemaTarget(batch, indexes), mapOf("P" to base, "S" to
            base + mapOf("shadow" to "INTEGER true true", "text" to "LINK false false", "blob" to "LINK false false")))
        refuse()
    }

    @Test
    fun realEntryRefusesAnEmittingEndWithNoClassContext() = isolated {
        val l = XdModel.registerNode(L)
        val z = XdModel.registerNode(Z)
        val readsBeforeCapture = L.nameReads
        assertEquals("L", L.entityType)
        assertEquals(readsBeforeCapture + 1, L.nameReads)
        val facts = arrayOf(TYPE_NAME.at(l, "L"),
            OPPOSITE_PROPERTY.at(z, OppositePropertyFact(DeclarationPropertyId("L", "parent")), z.linkProperties.getValue("childRole")),
            OPPOSITE_PROPERTY.at(l, OppositePropertyFact(DeclarationPropertyId("Z", "childRole")), l.linkProperties.getValue("parent")))
        val selected = DeclarationSchemaContexts(XdModel.captureModelDeclarations(null, *facts)).associations
        val parentFirst = selected.single { it.visit == LinkSlotId("Z", "childRole") }
        fun literal(end: SelectedEnd?) = end?.let {
            val d = it.declaration
            listOf(it.slot.host, d.databaseName, d.cardinality, d.onDelete, d.onTargetDelete)
        }
        // The single-child aggregation delegates fix these policies. The directed delegate has different defaults.
        assertEquals(listOf("L", "kid", _0_1, CASCADE, CLEAR), literal(parentFirst.first))
        assertEquals(listOf("Z", "dad", _1, CLEAR, CASCADE), literal(parentFirst.second))
        assertEquals(listOf("Z", "good", _0_1, CLEAR, FAIL), literal(selected.single { it.second == null }.first))
        fun refuse(key: String, vararg current: DeclarationFact<*>) =
            assertEquals("Association [Z::$key] requires missing class [L]",
                assertFailsWith<IllegalArgumentException> { XdModel.declarationSchemaTarget(null, *current) }.message)
        refuse("childRole", *facts)
        val child = z.linkProperties.remove("childRole")!!
        refuse("good", facts[0], facts[2])
        z.linkProperties.remove("good")
        z.linkProperties["childRole"] = child
        val parent = l.linkProperties.remove("parent")!!
        assertDeclarationTargets(XdModel.declarationSchemaTarget(null, facts[0], facts[1]),
            mapOf("Z" to mapOf("localEntityId" to "LONG true true")))
        l.linkProperties["parent"] = parent
        assertEquals(readsBeforeCapture + 1, L.nameReads)

        var current: List<KProperty1<out XdEntity, *>>? = listOf(L::q, L::r)
        val plugin = object : XdModelPlugin {
            override val typeExtensions get() = current ?: error("Plugin traversal")
        }
        XdModel.withPlugins(object : XdModelPlugins {
            override val plugins = listOf(plugin)
        })
        val candidates = l.linkProperties.map { (key, slot) -> PluginLinkCandidate(l, key, slot) }.toTypedArray()
        val extensions = listOf("r", "q", "q").map { key ->
            val position = candidates.indexOfFirst { it.key == key }
            ExtensionVisitFact(pluginLinkId(key), position)
        }
        val extensionFacts = candidates.filter { it.key != "parent" }.flatMap { candidate ->
            val id = pluginLinkId(candidate.key)
            listOf(LINK_OWNER.at(l, id.owner, candidate.slot), KOTLIN_NAME.at(l, id.kotlinName, candidate.slot),
                LINK_INSTALL_ORIGINS.at(l, InstalledLinkOrigins(0), candidate.slot))
        }
        current = null
        assertEquals("Plugin traversal", assertFailsWith<IllegalStateException> { plugin.typeExtensions }.message)
        val traversal = PluginTraversalFacts(candidates, PluginOccurrenceFact(0, plugin, *extensions.toTypedArray()))
        val pluginSelection = DeclarationSchemaContexts(
            XdModel.captureModelDeclarations(traversal, *facts, *extensionFacts.toTypedArray())).associations
        assertEquals(listOf(LinkSlotId("Z", "childRole"), LinkSlotId("L", "r"), LinkSlotId("L", "q"), LinkSlotId("L", "q")),
            pluginSelection.map { it.visit })
        assertEquals(listOf("kid", "r", "q", "q"), pluginSelection.map { it.first.declaration.databaseName })
    }

    @Test
    fun selectionUsesLocalKotlinNamesAndBothTargetCategories() {
        fun end(host: String, key: String, target: String, opposite: String?, role: AssociationEndType, db: String = key) =
            EndpointDeclaration(DeclarationPropertyId(host, key), db, null, target,
                opposite?.let { DeclarationPropertyId("Base", it) }, "wrong_db", _0_1, role, CLEAR, FAIL, NATURAL)
        val a = TypeDeclaration("A", true, emptyList(), NATURAL, endpoints = listOf(
            end("A", "back", "Z", "cross", UndirectedAssociationEnd)))
        val z = TypeDeclaration("Z", false, emptyList(), NATURAL, endpoints = listOf(
            end("Z", "cross", "A", "back", UndirectedAssociationEnd),
            end("Z", "inherited", "S", "back", UndirectedAssociationEnd),
            end("Z", "parentRole", "S", "back", ParentEnd),
            end("Z", "naturalChild", "A", "back", ChildEnd),
            end("Z", "alpha", "Z", "omega", UndirectedAssociationEnd, "zz"),
            end("Z", "omega", "Z", "alpha", UndirectedAssociationEnd, "aa"),
            end("Z", "tie", "Z", "tie", UndirectedAssociationEnd)))
        val s = TypeDeclaration("S", false, listOf("A"), NATURAL)
        val l = TypeDeclaration("L", false, emptyList(), NON_NATURAL)
        val types = ModelDeclarations(listOf(a, z, s, l).associateBy { it.name })
        val cross = LinkSlotId("Z", "cross")
        val naturalChild = LinkSlotId("Z", "naturalChild")
        val links = z.endpoints.associate {
            LinkSlotId("Z", it.property.kotlinName) to LinkProvenance(NATURAL, emptyList())
        } + (naturalChild to LinkProvenance(NON_NATURAL, emptyList()))
        val capture = CompleteDeclarationCapture(types, links, emptyList(), emptyList(), emptyMap())
        fun selected(input: CompleteDeclarationCapture) = DeclarationSchemaContexts(input).associations.map {
            "${it.first.slot.host}.${it.first.declaration.databaseName}->${it.second?.declaration?.databaseName}"
        }
        assertEquals(listOf("A.back->cross", "Z.aa->zz", "Z.tie->tie"), selected(capture))
        DeclarationSchemaContexts(capture).requireClosedClasses()
        assertEquals(listOf("A.back->cross", "Z.cross->back", "Z.aa->zz", "Z.tie->tie"),
            selected(capture.copy(links = links + (cross to LinkProvenance(NON_NATURAL, emptyList())))))
        val local = s.copy(endpoints = listOf(end("S", "back", "Z", null, DirectedAssociationEnd, "local")))
        assertEquals(listOf("A.back->cross", "Z.parentRole->local", "Z.aa->zz", "Z.tie->tie", "S.local->null"),
            selected(capture.copy(declarations = ModelDeclarations(types.types + ("S" to local)))))
        val missingParent = capture.copy(declarations = ModelDeclarations(types.types + ("S" to s.copy(ancestors = listOf("L")))))
        assertEquals("Class [S] requires missing superclass [L]", assertFailsWith<IllegalArgumentException> {
            DeclarationSchemaContexts(missingParent).requireClosedClasses()
        }.message)
    }

    private fun pluginLinkId(key: String) = DeclarationPropertyId("kotlinx.dnq.ModelDeclarationSchemaTargetTestKt", key)

    private fun isolated(test: () -> Unit) {
        val nodes = HashMap(XdModel.hierarchy)
        val plugins = XdModel.plugins.toList()
        XdModel.hierarchy.clear()
        XdModel.plugins.clear()
        try {
            test()
        } finally {
            XdModel.hierarchy.clear()
            XdModel.hierarchy.putAll(nodes)
            XdModel.plugins.clear()
            XdModel.plugins.addAll(plugins)
        }
    }
}
