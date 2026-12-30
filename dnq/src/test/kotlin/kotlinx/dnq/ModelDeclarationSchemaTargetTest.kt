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
import jetbrains.exodus.entitystore.constraints.inRange
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.IndexingIntent.*
import jetbrains.exodus.query.metadata.RegistrationCategory.*
import kotlinx.dnq.link.OnDeletePolicy
import kotlinx.dnq.link.XdLink
import kotlinx.dnq.link.XdOneToOneOptionalLink
import kotlinx.dnq.simple.custom.type.XdCustomTypeBindingRegistry
import kotlinx.dnq.simple.requireIf
import kotlinx.dnq.simple.xdNullableProp
import kotlinx.dnq.singleton.XdSingletonEntityType
import kotlinx.dnq.store.container.StoreContainer
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.INHERITED_SCALAR_INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.KOTLIN_NAME
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_INSTALL_ORIGINS
import kotlinx.dnq.util.DeclarationFactKind.Companion.LINK_OWNER
import kotlinx.dnq.util.DeclarationFactKind.Companion.LOGICAL_TYPE
import kotlinx.dnq.util.DeclarationFactKind.Companion.OPPOSITE_PROPERTY
import kotlinx.dnq.util.DeclarationFactKind.Companion.SCALAR_INSTALLER
import kotlinx.dnq.util.DeclarationFactKind.Companion.SCALAR_OWNER
import kotlinx.dnq.util.DeclarationFactKind.Companion.TYPE_NAME
import kotlinx.dnq.util.LinkProjectionStatus.*
import kotlinx.dnq.util.LinkStorageRole.*
import org.joda.time.DateTime
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.*

private fun XdModel.declarationSchemaTarget(
    traversal: PluginTraversalFacts? = null, vararg facts: DeclarationFact<*>
): Map<String, YouTrackDbDeclarationTarget> =
    DeclarationSchemaContexts(captureModelDeclarations(traversal, *facts)).also { it.requireClosedClasses() }
        .classes.mapValues { (name, context) ->
            YouTrackDbDeclarationTarget(name, context.effectiveScalars.values.map { it.declaration },
                context.required + context.indexesByScalar.filterValues { indexes -> indexes.any { it.unique } }.keys)
        }

private val ModelDeclarationSchemaTargetTest.L.q by xdLink0_1(ModelDeclarationSchemaTargetTest.Z)
private val ModelDeclarationSchemaTargetTest.L.r by xdLink0_1(ModelDeclarationSchemaTargetTest.Z)
private val ModelDeclarationSchemaTargetTest.S.installed by xdStringProp()
private val ModelDeclarationSchemaTargetTest.A.ordered: ModelDeclarationSchemaTargetTest.C?
    by xdLink0_1<ModelDeclarationSchemaTargetTest.A, ModelDeclarationSchemaTargetTest.C>(ModelDeclarationSchemaTargetTest.C::orderedBack)

private val ModelDeclarationSchemaTargetTest.M.pair: ModelDeclarationSchemaTargetTest.B?
    by xdLink0_1<ModelDeclarationSchemaTargetTest.M, ModelDeclarationSchemaTargetTest.B>(ModelDeclarationSchemaTargetTest.B::pairBack)
private val ModelDeclarationSchemaTargetTest.M.child: ModelDeclarationSchemaTargetTest.B
    by xdParent<ModelDeclarationSchemaTargetTest.M, ModelDeclarationSchemaTargetTest.B>(ModelDeclarationSchemaTargetTest.B::parentBack)

internal object PreparationNoStore : StoreContainer {
    override val store: TransientEntityStore get() = error("Store")
}

internal fun withPreparationHierarchy(test: () -> Unit) {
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

class ModelDeclarationSchemaTargetTest {
    abstract class P(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<P>(storeContainer = PreparationNoStore) {
            override val compositeIndices: List<List<KProperty1<P, *>>> get() = error("Index getter")
            override fun initEntityType(): Unit = error("Bootstrap")
            fun predicate(): Boolean = error("Predicate")
        }
        val id by xdRequiredStringProp(unique = true, indexed = true)
        val original by xdRequiredStringProp(dbName = "shadow", indexed = null)
        val dates by xdSetProp<P, DateTime>()
        val conditional by xdStringProp(indexed = false, constraints = { requireIf { predicate() } })
        val link by xdLink0_1(P)
    }

    class S(entity: Entity) : P(entity) {
        companion object : XdNaturalEntityType<S>(storeContainer = PreparationNoStore)
        val replacement by xdIntProp(dbName = "shadow")
        val idReplacement by xdIntProp(dbName = "id")
        val conditionalReplacement by xdIntProp(dbName = "conditional")
        val text by xdBlobStringProp()
        val blob by xdBlobProp()
    }

    class Z(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Z>(storeContainer = PreparationNoStore)
        val childRole: L by xdParent<Z, L>(L::parent, "dad")
        val good by xdLink0_1(L)
    }

    class L(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<L>(PreparationNoStore) {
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

    class B(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<B>(PreparationNoStore) {
            override val entityType = "B"
        }
        val pairBack: M? by xdLink0_1<B, M>(M::pair)
        val parentBack: M? by xdChild0_1<B, M>(M::child)
    }

    class M(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<M>(PreparationNoStore) {
            override val entityType = "M"
        }
    }

    class A(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<A>(PreparationNoStore) {
            override val entityType = "A"
        }
    }

    class C(entity: Entity) : XdEntity(entity) {
        companion object : XdEntityType<C>(PreparationNoStore) {
            override val entityType = "C"
        }
        val orderedBack: A? by xdLink0_1<C, A>(A::ordered)
    }

    open class PinRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PinRoot>(storeContainer = PreparationNoStore)
        val serial by xdRequiredStringProp(unique = true, indexed = false)
        val other by xdStringProp(dbName = "other_db", indexed = false)
    }

    open class PinChild(entity: Entity) : PinRoot(entity) {
        companion object : XdNaturalEntityType<PinChild>(storeContainer = PreparationNoStore),
            XdInheritedScalarIndexes<PinChild> {
            override val nonUniqueIndexedProperties: List<KProperty1<in PinChild, *>>
                get() = error("Pin getter")
        }
    }

    class PinLeaf(entity: Entity) : PinChild(entity) {
        companion object : XdNaturalEntityType<PinLeaf>(storeContainer = PreparationNoStore)
    }

    @Test
    fun capturedPinsStayOrderedAndSeparateFromDetachedUniqueIndexes() = isolated {
        val leaf = XdModel.registerNode(PinLeaf)
        val child = leaf.parentNode!!
        val bindings = InheritedScalarBindings(XdModel.hierarchy)
        val resolved = bindings.resolveIndexFacts(child, listOf(PinChild::other, PinRoot::serial, PinRoot::other))
        val capture = XdModel.captureModelDeclarations(null, INHERITED_SCALAR_INDEXES.at(child, resolved))
        val withoutPins = XdModel.captureModelDeclarations(null,
            INHERITED_SCALAR_INDEXES.at(child, bindings.resolveIndexFacts(child, emptyList())))
        val pins = listOf(
            CapturedInheritedScalarIndex(ScalarSlotId("PinRoot", "other"), "other_db", "String"),
            CapturedInheritedScalarIndex(ScalarSlotId("PinRoot", "serial"), "serial", "String")
        )
        assertEquals(mapOf("PinRoot" to emptyList(), "PinChild" to pins, "PinLeaf" to emptyList()),
            capture.inheritedScalarIndexes)
        val livePins = bindings.resolve(child, listOf(PinRoot::other, PinRoot::serial))
        assertEquals(withoutPins.declarations, capture.declarations)
        val root = capture.declarations.types.getValue("PinRoot")
        assertTrue(root.scalars.all { it.indexingIntent == FORCE_OFF })
        assertEquals(DeclarationRequirement.UNIQUE, root.scalars.single { it.databaseName == "serial" }.requirement)
        assertFailsWith<UnsupportedOperationException> {
            (capture.inheritedScalarIndexes as MutableMap).clear()
        }
        assertFailsWith<UnsupportedOperationException> {
            (capture.inheritedScalarIndexes.getValue("PinChild") as MutableList).clear()
        }

        XdModel.hierarchy.clear()
        val baseline = withoutPins.prepareRuntimeModel().prepare()
        val rebuilt = capture.prepareRuntimeModel().prepare()
        for ((name, metadata) in rebuilt) {
            val entity = metadata as EntityMetaDataImpl
            val expectedPins = if (name == "PinChild") livePins else emptyList()
            assertEquals(expectedPins, entity.inheritedScalarIndexes)
            val optedOut = entity.getPropertyMetaData("other_db") as SimplePropertyMetaDataImpl
            assertEquals(FORCE_OFF, optedOut.indexingIntent)
            assertFalse(optedOut.isAutoIndexed)
            fun keys(indexes: Set<Index>) = indexes.map { index ->
                index.ownerEntityType to index.fields.map { it.name to it.isProperty }
            }
            assertEquals(listOf(name to listOf("serial" to true)), keys(entity.ownIndexes))
            assertEquals(keys(baseline.getValue(name).ownIndexes), keys(entity.ownIndexes))
        }
        val childPins = (rebuilt.getValue("PinChild") as EntityMetaDataImpl).inheritedScalarIndexes
        assertFailsWith<UnsupportedOperationException> { childPins.clear() }
    }

    @Test
    fun captureRequiresCurrentResolvedPinFacts() = isolated {
        val child = XdModel.registerNode(PinChild)
        val root = child.parentNode!!
        val bindings = InheritedScalarBindings(XdModel.hierarchy)
        val kind = INHERITED_SCALAR_INDEXES
        assertEquals("Missing declaration fact inherited non-unique indexes for ${PinChild.javaClass.name}",
            assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations() }.message)

        val wrongRequester = bindings.resolveIndexFacts(root, emptyList())
        assertEquals("Inherited non-unique indexes do not address type [PinChild]",
            assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(null, kind.at(child, wrongRequester))
            }.message)

        val resolved = bindings.resolveIndexFacts(child, listOf(PinRoot::other))
        val slot = root.simpleProperties.getValue("other")
        root.simpleProperties["other"] = slot.copy()
        assertEquals("Invalid inherited non-unique index on PinChild for PinRoot::other",
            assertFailsWith<IllegalArgumentException> {
                XdModel.captureModelDeclarations(null, kind.at(child, resolved))
            }.message)
        val current = InheritedScalarBindings(XdModel.hierarchy).resolveIndexFacts(child, listOf(PinRoot::other))
        assertEquals(listOf(ScalarSlotId("PinRoot", "other")),
            XdModel.captureModelDeclarations(null, kind.at(child, current))
                .inheritedScalarIndexes.getValue("PinChild").map { it.slot })
    }

    @Test
    fun contextsAndActualTargetSurviveOnlyWithFreshCompleteEvidence() = isolated {
        val child = XdModel.registerNode(S)
        val node = XdModel.hierarchy.getValue("P")
        val indexes = INDEXES.at(node, ExplicitIndexFacts(arrayOf("link", "dates")))
        var extensions: List<KProperty1<out XdEntity, *>>? = listOf(S::installed)
        val plugin = object : XdModelPlugin {
            override val typeExtensions get() = extensions ?: error("Plugin getter")
        }
        XdModel.withPlugins(object : XdModelPlugins {
            override val plugins = listOf(plugin)
        })
        extensions = null
        val installed = child.simpleProperties.getValue("installed")
        val facts = arrayOf(indexes, KOTLIN_NAME.at(child, "installed", installed),
            LOGICAL_TYPE.at(child, LogicalScalarType("String"), installed),
            SCALAR_OWNER.at(child, "kotlinx.dnq.ModelDeclarationSchemaTargetTestKt", installed),
            SCALAR_INSTALLER.at(child, ScalarInstallerFact.Occurrence(plugin, 0), installed))
        val installedId = DeclarationPropertyId("kotlinx.dnq.ModelDeclarationSchemaTargetTestKt", "installed")
        val batch = PluginTraversalFacts(emptyArray(), PluginOccurrenceFact(0, plugin, ExtensionVisitFact(installedId)))
        val traps = mapOf<String, () -> Any?>("Store" to { P.entityStore }, "Bootstrap" to { P.initEntityType() },
            "Index getter" to { P.compositeIndices }, "Predicate" to { P.predicate() },
            "Plugin getter" to { plugin.typeExtensions })
        for ((message, trap) in traps) assertEquals(message, assertFailsWith<IllegalStateException> { trap() }.message)
        assertEquals("Store", assertFailsWith<IllegalStateException> { P.all() }.message)
        assertEquals("Store", assertFailsWith<IllegalStateException> { S.new() }.message)
        fun refuse() {
            val message = "Missing declaration fact extension traversal for plugin #0 (${plugin.javaClass.name})"
            assertEquals(message, assertFailsWith<MissingDeclarationFact> {
                XdModel.declarationSchemaTarget(null, *facts)
            }.message)
            assertEquals(message, assertFailsWith<MissingDeclarationFact> {
                XdModel.captureModelDeclarations(null, *facts).prepareRuntimeModel()
            }.message)
        }
        refuse()
        val capture = XdModel.captureModelDeclarations(batch, *facts)
        assertEquals(listOf(ExtensionVisit(0, ExtensionDeclaration(plugin.javaClass.name, installedId), emptyList())),
            capture.extensionVisits)
        assertEquals(0, capture.scalarInstallers.getValue(ScalarSlotId("S", "installed")))
        val (p, s) = DeclarationSchemaContexts(capture).classes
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
        for ((dbName, key) in listOf("id" to "idReplacement", "conditional" to "conditionalReplacement")) {
            val winner = s.effectiveScalars.getValue(dbName)
            assertEquals(ScalarSlotId("S", key), winner.slot)
            assertEquals(DeclarationPropertyId("S", key), winner.declaration.property)
            assertEquals(DeclarationRequirement.OPTIONAL, winner.declaration.requirement)
        }
        val extension = s.effectiveScalars.getValue("installed")
        assertEquals(ScalarSlotId("S", "installed"), extension.slot)
        assertEquals(DeclarationPropertyId("kotlinx.dnq.ModelDeclarationSchemaTargetTestKt", "installed"),
            extension.declaration.property)
        val id = IndexFieldDeclaration("id", true)
        assertEquals(listOf(IndexDeclaration("P", listOf(id)),
            IndexDeclaration("P", listOf(IndexFieldDeclaration("link", false), IndexFieldDeclaration("dates", true)))), p.ownIndexes)
        assertEquals(listOf(IndexDeclaration("S", listOf(id))), s.ownIndexes)
        val base = mapOf("id" to "STRING true true", "shadow" to "STRING true true", "dates" to "EMBEDDEDSET/LONG true true",
            "conditional" to "STRING false false", "localEntityId" to "LONG true true")
        val expected = mapOf("P" to base, "S" to base + mapOf(
            "id" to "INTEGER true true", "conditional" to "INTEGER false false", "shadow" to "INTEGER true true",
            "text" to "LINK false false", "blob" to "LINK false false", "installed" to "STRING false false"))
        assertDeclarationTargets(XdModel.declarationSchemaTarget(batch, *facts), expected)
        assertEquals(mapOf("P" to NATURAL, "S" to NATURAL), capture.declarations.types.mapValues { it.value.registrationCategory })
        assertEquals(IdentityDeclaration("localEntityId", "LONG"), p.type.identity)
        val intents = mapOf("id" to FORCE_ON, "shadow" to DEFAULT, "dates" to DEFAULT, "conditional" to FORCE_OFF)
        for ((key, intent) in intents) {
            assertEquals(intent, p.effectiveScalars.getValue(key).declaration.indexingIntent, key)
        }
        val first = capture.prepareRuntimeModel()
        assertRuntimeTargets(first, expected)
        refuse()
        val prepared = first.prepare()
        fun assertGraph(graph: ModelMetaDataImpl, present: Boolean, probe: Boolean = false) {
            assertEquals(if (probe) setOf("P", "S", "Probe") else setOf("P", "S"), graph.prepare().keys)
            val parent = graph.prepare().getValue("P")
            val sub = graph.prepare().getValue("S")
            assertTrue(parent.isAbstract)
            assertFalse(sub.isAbstract)
            assertEquals(listOf("P"), parent.thisAndSuperTypes.toList())
            assertEquals(listOf("S", "P"), sub.thisAndSuperTypes.toList())
            assertEquals(listOf("S"), parent.allSubTypes.toList())
            for (entity in listOf(parent, sub)) {
                assertSame(graph, entity.modelMetaData)
                assertNull(entity.getPropertyMetaData("localEntityId"))
                assertEquals(setOf("shadow"), entity.requiredProperties)
                assertEquals(setOf("conditional"), entity.getRequiredIfProperties(null))
                val dates = entity.getPropertyMetaData("dates") as SimplePropertyMetaDataImpl
                assertEquals(listOf("datetime"), dates.typeParameterNames)
                assertTrue(dates.isAutoIndexed)
                val ends = entity.associationEndsMetaData.toList()
                assertEquals(if (present) listOf("link") else emptyList(), ends.map { it.name })
                if (present) assertEnd(ends.single(), "P", DirectedAssociationEnd, _0_1, false, true, false, false)
            }
            for ((key, intent) in intents) {
                assertEquals(intent, (parent.getPropertyMetaData(key) as SimplePropertyMetaDataImpl).indexingIntent, key)
            }
            assertFalse((parent.getPropertyMetaData("conditional") as SimplePropertyMetaDataImpl).isAutoIndexed)
            assertEquals("String", (parent.getPropertyMetaData("shadow") as SimplePropertyMetaDataImpl).primitiveTypeName)
            assertEquals("int", (sub.getPropertyMetaData("shadow") as SimplePropertyMetaDataImpl).primitiveTypeName)
            assertEquals(PropertyType.TEXT, sub.getPropertyMetaData("text")!!.type)
            assertEquals(PropertyType.BLOB, sub.getPropertyMetaData("blob")!!.type)
            val composite = "P" to listOf("link" to false, "dates" to true)
            val pUnique = "P" to listOf("id" to true)
            val sUnique = "S" to listOf("id" to true)
            fun facts(indexes: Set<Index>) = indexes.map { index ->
                index.ownerEntityType to index.fields.map { it.name to it.isProperty }
            }.toSet()
            assertEquals(setOf(pUnique, composite), facts(parent.ownIndexes))
            assertEquals(setOf(sUnique), facts(sub.ownIndexes))
            assertEquals(setOf(pUnique, sUnique, composite), facts(sub.indexes))
        }
        assertGraph(first, true)
        first.init()
        assertNotSame(prepared, first.prepare())
        val initialized = first.prepare()
        assertGraph(first, true)
        first.addEntityMetaData(EntityMetaDataImpl().apply { type = "Probe" })
        assertNotSame(initialized, first.prepare())
        assertGraph(first, true, probe = true)
        val repeatedCapture = XdModel.captureModelDeclarations(batch, *facts)
        assertEquals(capture, repeatedCapture)
        assertSame(node, XdModel.hierarchy.getValue("P"))
        assertSame(child, XdModel.hierarchy.getValue("S"))
        assertEquals(setOf("P", "S"), XdModel.hierarchy.keys)
        assertSame(installed, child.simpleProperties.getValue("installed"))
        val second = repeatedCapture.prepareRuntimeModel()
        assertGraph(second, true)
        val a = first.prepare().getValue("P")
        val b = second.prepare().getValue("P")
        assertNotSame(a, b)
        val datesA = a.getPropertyMetaData("dates") as SimplePropertyMetaDataImpl
        val datesB = b.getPropertyMetaData("dates") as SimplePropertyMetaDataImpl
        assertNotSame(datesA, datesB)
        assertNotSame(datesA.typeParameterNames, datesB.typeParameterNames)
        datesA.typeParameterNames!!.add("changed")
        datesA.indexingIntent = FORCE_OFF
        val indexA = a.ownIndexes.single { it.fields.size == 2 }
        val indexB = b.ownIndexes.single { it.fields.size == 2 }
        assertNotSame(indexA, indexB)
        assertNotSame(indexA.fields, indexB.fields)
        assertNotSame(indexA.fields[0], indexB.fields[0])
        (indexA.fields[0] as IndexFieldImpl).name = "changed"
        assertNotSame(a.getAssociationEndMetaData("link"), b.getAssociationEndMetaData("link"))
        first.removeAssociation("P", "link")
        first.init()
        assertNull(a.getAssociationEndMetaData("link"))
        assertNull(first.prepare().getValue("S").getAssociationEndMetaData("link"))
        assertGraph(second, true)
        val capturedDates = p.effectiveScalars.getValue("dates").declaration
        assertEquals(listOf("datetime"), capturedDates.parameters)
        assertFailsWith<UnsupportedOperationException> { (capturedDates.parameters as MutableList<String>).add("mutated") }
        child.simpleProperties.remove("installed")
        assertNotNull(capture.declarations.types.getValue("S").scalars.find { it.databaseName == "installed" })
        assertNotNull(second.prepare().getValue("S").getPropertyMetaData("installed"))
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
        assertEquals(LinkSlotId("L", "parent"), parentFirst.first.slot)
        assertEquals(LinkSlotId("Z", "childRole"), parentFirst.second?.slot)
        assertEquals(DeclarationPropertyId("L", "parent"), parentFirst.second?.declaration?.oppositeProperty)
        assertEquals(listOf("L", "kid", _0_1, CASCADE, CLEAR), literal(parentFirst.first))
        assertEquals(listOf("Z", "dad", _1, CLEAR, CASCADE), literal(parentFirst.second))
        assertEquals(listOf("Z", "good", _0_1, CLEAR, FAIL), literal(selected.single { it.second == null }.first))
        fun refuse(key: String, vararg current: DeclarationFact<*>) =
            assertEquals("Association [Z::$key] requires missing class [L]",
                assertFailsWith<IllegalArgumentException> { XdModel.declarationSchemaTarget(null, *current) }.message)
        val good = z.linkProperties.remove("good")!!
        refuse("childRole", *facts)
        assertEquals("Association [Z::childRole] requires missing class [L]", assertFailsWith<IllegalArgumentException> {
            XdModel.captureModelDeclarations(null, *facts).prepareRuntimeModel()
        }.message)
        val child = z.linkProperties.remove("childRole")!!
        z.linkProperties["good"] = good
        refuse("good", facts[0], facts[2])
        z.linkProperties.remove("good")
        z.linkProperties["childRole"] = child
        val parent = l.linkProperties.remove("parent")!!
        assertDeclarationTargets(XdModel.declarationSchemaTarget(null, facts[0], facts[1]),
            mapOf("Z" to mapOf("localEntityId" to "LONG true true")))
        val missing = XdModel.captureModelDeclarations(null, facts[0], facts[1])
        assertTrue(DeclarationSchemaContexts(missing).associations.none { it.visit == LinkSlotId("Z", "childRole") })
        val unresolved = missing.expectedRelationshipTarget().missingOpposites.single()
        assertEquals(LinkSlotId("Z", "childRole"), unresolved.slot)
        assertEquals(DeclarationPropertyId("L", "parent"), unresolved.declaration.oppositeProperty)
        assertTrue(missing.prepareRuntimeModel().prepare().getValue("Z").associationEndsMetaData.isEmpty())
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
        assertEquals(ChildEnd, pluginSelection.first().selectingKind)
        assertEquals(ParentEnd, pluginSelection.first().first.declaration.endType)
    }

    @Test
    fun nonNaturalPluginVisitsDoNotEmitResolvedUndirectedOrChildEnds() = isolated {
        val b = XdModel.registerNode(B)
        val m = XdModel.registerNode(M)
        val plugin = object : XdModelPlugin {
            override val typeExtensions: List<KProperty1<out XdEntity, *>> = listOf(M::pair, M::child)
        }
        XdModel.withPlugins(object : XdModelPlugins {
            override val plugins = listOf(plugin)
        })
        val candidates = XdModel.hierarchy.values.flatMap { host ->
            host.linkProperties.map { (key, slot) -> PluginLinkCandidate(host, key, slot) }
        }
        val roles = listOf(Triple("pair", "pairBack", UndirectedAssociationEnd), Triple("child", "parentBack", ChildEnd))
        val facts = mutableListOf<DeclarationFact<*>>(TYPE_NAME.at(b, "B"), TYPE_NAME.at(m, "M"))
        val visits = roles.map { (key, reverse) ->
            val id = pluginLinkId(key)
            val slot = m.linkProperties.getValue(key)
            facts.addAll(listOf(LINK_OWNER.at(m, id.owner, slot), KOTLIN_NAME.at(m, key, slot),
                LINK_INSTALL_ORIGINS.at(m, InstalledLinkOrigins(0), slot),
                OPPOSITE_PROPERTY.at(m, OppositePropertyFact(DeclarationPropertyId("B", reverse)), slot),
                OPPOSITE_PROPERTY.at(b, OppositePropertyFact(id), b.linkProperties.getValue(reverse))))
            ExtensionVisitFact(id, candidates.indexOfFirst { it.host === m && it.key == key })
        }
        val traversal = PluginTraversalFacts(candidates.toTypedArray(), PluginOccurrenceFact(0, plugin, *visits.toTypedArray()))
        val capture = XdModel.captureModelDeclarations(traversal, *facts.toTypedArray())
        assertEquals(setOf(LinkSlotId("M", "pair"), LinkSlotId("M", "child"), LinkSlotId("B", "pairBack"),
            LinkSlotId("B", "parentBack")), capture.links.keys)
        assertEquals(listOf(listOf(LinkSlotId("M", "pair")), listOf(LinkSlotId("M", "child"))),
            capture.extensionVisits.map { it.matches })
        val types = capture.declarations.types
        assertEquals(mapOf("B" to NON_NATURAL, "M" to NON_NATURAL), types.mapValues { it.value.registrationCategory })
        val sourceType = types.getValue("M")
        for ((key, reverse, role) in roles) {
            val source = sourceType.endpoints.single { it.property.kotlinName == key }
            assertTrue(sourceType.name > source.oppositeType)
            val target = types.getValue(source.oppositeType).endpoints.single { it.property == source.oppositeProperty }
            assertEquals(role, source.endType)
            assertEquals(DeclarationPropertyId("B", reverse), target.property)
            assertEquals(pluginLinkId(key), target.oppositeProperty)
            assertEquals(NON_NATURAL, capture.links.getValue(LinkSlotId("M", key)).delegateTargetCategory)
        }
        assertEquals(emptyList(), DeclarationSchemaContexts(capture).associations)
        assertDeclarationTargets(XdModel.declarationSchemaTarget(traversal, *facts.toTypedArray()), emptyMap())
        val failure = assertFailsWith<IllegalStateException> { capture.prepareRuntimeModel() }.message!!
        assertTrue("M.pair -> B.pairBack needs B.pairBack -> M.pair" in failure)
        assertFalse("M.child" in failure)

        // With a natural source, the same local reverse slots are selected.
        val natural = capture.copy(declarations = ModelDeclarations(types +
            ("M" to types.getValue("M").copy(registrationCategory = NATURAL))), extensionVisits = emptyList())
        val selected = DeclarationSchemaContexts(natural).associations.associate { it.visit to listOf(it.first.slot, it.second?.slot) }
        assertEquals(mapOf(LinkSlotId("M", "pair") to listOf(LinkSlotId("M", "pair"), LinkSlotId("B", "pairBack")),
            LinkSlotId("M", "child") to listOf(LinkSlotId("B", "parentBack"), LinkSlotId("M", "child"))), selected)
    }

    @Test
    fun orderedNonNaturalUndirectedPluginVisitSelectsLocalReverse() = isolated {
        val a = XdModel.registerNode(A)
        val c = XdModel.registerNode(C)
        val plugin = object : XdModelPlugin {
            override val typeExtensions: List<KProperty1<out XdEntity, *>> = listOf(A::ordered)
        }
        XdModel.withPlugins(object : XdModelPlugins {
            override val plugins = listOf(plugin)
        })
        val candidates = XdModel.hierarchy.values.flatMap { host ->
            host.linkProperties.map { (key, slot) -> PluginLinkCandidate(host, key, slot) }
        }
        val id = pluginLinkId("ordered")
        val traversal = PluginTraversalFacts(candidates.toTypedArray(), PluginOccurrenceFact(0, plugin,
            ExtensionVisitFact(id, candidates.indexOfFirst { it.host === a && it.key == "ordered" })))
        val slot = a.linkProperties.getValue("ordered")
        val reverse = DeclarationPropertyId("C", "orderedBack")
        val capture = XdModel.captureModelDeclarations(traversal, TYPE_NAME.at(a, "A"), TYPE_NAME.at(c, "C"),
            LINK_OWNER.at(a, id.owner, slot), KOTLIN_NAME.at(a, id.kotlinName, slot),
            LINK_INSTALL_ORIGINS.at(a, InstalledLinkOrigins(0), slot),
            OPPOSITE_PROPERTY.at(a, OppositePropertyFact(reverse), slot),
            OPPOSITE_PROPERTY.at(c, OppositePropertyFact(id), c.linkProperties.getValue("orderedBack")))
        val source = LinkSlotId("A", "ordered")
        assertEquals(listOf(source), capture.extensionVisits.single().matches)
        assertEquals(mapOf("A" to NON_NATURAL, "C" to NON_NATURAL),
            capture.declarations.types.mapValues { it.value.registrationCategory })
        assertEquals(NON_NATURAL, capture.links.getValue(source).delegateTargetCategory)
        val selected = DeclarationSchemaContexts(capture).associations.single()
        assertEquals(source, selected.visit)
        assertEquals(listOf(source, LinkSlotId("C", "orderedBack")), listOf(selected.first.slot, selected.second?.slot))
        assertEquals(UndirectedAssociationEnd, selected.first.declaration.endType)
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
        val capture = CompleteDeclarationCapture(types, links, emptyList(), emptyList(), emptyMap(),
            mapOf("A" to emptyList(), "S" to emptyList(), "Z" to emptyList()),
            types.types.keys.associateWith { emptyList() })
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
        val message = "Class [S] requires missing superclass [L]"
        assertEquals(message, assertFailsWith<IllegalArgumentException> {
            DeclarationSchemaContexts(missingParent).requireClosedClasses()
        }.message)
        assertEquals(message, assertFailsWith<IllegalArgumentException> {
            missingParent.prepareRuntimeModel()
        }.message)
    }

    @Test
    fun expectedLinksPreservePhysicalRolesAndLiteralNames() {
        val employer = endpoint("Person", "employer", "Company", bounds = _0_1)
        val person = vertex("Person", employer,
            endpoint("Person", "upper", "Company", "Employer", bounds = _0_n),
            endpoint("Person", "slash", "Country", "Country/Region"),
            endpoint("Person", "underscore", "Country", "Country_Region"),
            endpoint("Person", "company", "Company", opposite = "staff", kind = ChildEnd, bounds = _1))
        val company = vertex("Company",
            endpoint("Company", "staff", "Person", opposite = "company", kind = ParentEnd, bounds = _1_n))
        val together = projected(person, company, vertex("Country"), vertex("Employee").copy(ancestors = listOf("Person")))
        val target = together.copy(declarations = ModelDeclarations(together.declarations.types + listOf(
            vertex("person", endpoint("person", "employer", "Company")),
            vertex("Other", endpoint("Other", "employer", "Country"))
        ).associateBy { it.name }), links = together.links + mapOf(
            LinkSlotId("person", "employer") to LinkProvenance(NATURAL, emptyList(), "person"),
            LinkSlotId("Other", "employer") to LinkProvenance(NATURAL, emptyList(), "Other")
        )).expectedRelationshipTarget()
        assertEquals(setOf("Person__employer_link", "Person__Employer_link", "Person__Country/Region_link",
            "Person__Country_Region_link", "Company__staff_link", "Person__company_link", "person__employer_link",
            "Other__employer_link"), target.edges.keys)
        val direct = target.edges.getValue("Person__employer_link")
        assertEquals(together.expectedRelationshipTarget().edges.getValue("Person__employer_link"), direct)
        assertEquals("E", direct.base)
        assertEquals(RESOLVED, direct.status)
        val use = direct.uses.single()
        assertEquals(DeclarationPropertyId("Person", "employer"), use.end.declaration.property)
        assertEquals(LinkSlotId("Person", "employer"), use.end.slot)
        assertEquals(setOf("Person", "Employee"), use.effectiveSources)
        assertEquals(listOf(
            ExpectedLinkStorage("Person__employer_link", "out", EDGE_OUT, "Person"),
            ExpectedLinkStorage("Person__employer_link", "in", EDGE_IN, "Company"),
            ExpectedLinkStorage("Person", "out_Person__employer_link", OUTGOING, "Person__employer_link", _0_1),
            ExpectedLinkStorage("Company", "in_Person__employer_link", INCOMING, "Person__employer_link")
        ), direct.storage)
        assertEquals(listOf(LinkStorageKind.LINK, LinkStorageKind.LINK, LinkStorageKind.LINKBAG, LinkStorageKind.LINKBAG),
            direct.storage.map { it.role.kind })
        assertEquals(listOf(
            ExpectedLinkStorage("Company__staff_link", "out", EDGE_OUT, "Company"),
            ExpectedLinkStorage("Company__staff_link", "in", EDGE_IN, "Person"),
            ExpectedLinkStorage("Company", "out_Company__staff_link", OUTGOING, "Company__staff_link", _1_n),
            ExpectedLinkStorage("Person", "in_Company__staff_link", INCOMING, "Company__staff_link")
        ), target.edges.getValue("Company__staff_link").storage)
        assertEquals(listOf(
            ExpectedLinkStorage("Person__company_link", "out", EDGE_OUT, "Person"),
            ExpectedLinkStorage("Person__company_link", "in", EDGE_IN, "Company"),
            ExpectedLinkStorage("Person", "out_Person__company_link", OUTGOING, "Person__company_link", _1),
            ExpectedLinkStorage("Company", "in_Person__company_link", INCOMING, "Person__company_link")
        ), target.edges.getValue("Person__company_link").storage)
        assertEquals(ExpectedLinkStorage("Person", "out_Person__Employer_link", OUTGOING, "Person__Employer_link", _0_n),
            target.edges.getValue("Person__Employer_link").storage[2])
        assertEquals(listOf("out_Person__Country/Region_link", "in_Person__Country/Region_link"),
            target.edges.getValue("Person__Country/Region_link").storage.drop(2).map { it.name })
        assertEquals(listOf("person", "Company"), target.edges.getValue("person__employer_link").storage.take(2).map { it.referent })
        assertEquals(listOf("Other", "Country"), target.edges.getValue("Other__employer_link").storage.take(2).map { it.referent })
    }

    @Test
    fun samePairConflictsEvenWithEqualStorageAndUnknownOriginGetsNoLabel() {
        val input = projected(vertex("Origin"), vertex("Target"), vertex("Installed",
            endpoint("File", "one", "Target", "shared"), endpoint("File", "two", "Target", "shared"),
            endpoint("File", "unknown", "Target"), endpoint("File", "bad", "Target", "_bad"),
            endpoint("File", "slash", "Target", "bad/")), vertex("Bad__Type", endpoint("Bad__Type", "valid", "Target")))
        val one = LinkSlotId("Installed", "one")
        val two = LinkSlotId("Installed", "two")
        val known = LinkProvenance(NATURAL, listOf(0), "Origin")
        val target = input.copy(links = input.links + mapOf(one to known, two to known,
            LinkSlotId("Installed", "bad") to known, LinkSlotId("Installed", "slash") to known,
            LinkSlotId("Installed", "unknown") to known.copy(declaringType = null))).expectedRelationshipTarget()
        val edge = target.edges.getValue("Origin__shared_link")
        assertEquals(CONFLICT, edge.status)
        assertTrue(edge.storage.isEmpty())
        assertEquals(listOf(DeclarationPropertyId("File", "one"), DeclarationPropertyId("File", "two")),
            edge.uses.map { it.end.declaration.property })
        assertEquals(listOf(one, two), edge.uses.map { it.end.slot })
        assertEquals(listOf(setOf("Installed"), setOf("Installed")), edge.uses.map { it.effectiveSources })
        assertEquals(setOf(LinkSlotId("Installed", "unknown"), LinkSlotId("Installed", "bad"),
            LinkSlotId("Installed", "slash"), LinkSlotId("Bad__Type", "valid")), target.unlabeledUses.map { it.end.slot }.toSet())
    }

    @Test
    fun invalidUnderscoresLeaveEitherNamingComponentUnlabeled() {
        for ((declaringType, raw) in listOf(
            "_Person" to "employer", "Person_" to "employer", "Per__son" to "employer",
            "Person" to "_employer", "Person" to "employer_", "Person" to "em__ployer"
        )) {
            val target = projected(vertex(declaringType, endpoint(declaringType, "employer", "Company", raw)),
                vertex("Company")).expectedRelationshipTarget()
            assertTrue(target.edges.isEmpty(), "$declaringType / $raw")
            val use = target.unlabeledUses.single()
            assertNull(use.label)
            assertEquals(LinkSlotId(declaringType, "employer"), use.end.slot)
            assertEquals(declaringType, use.provenance?.declaringType)
            assertEquals(raw, use.end.declaration.databaseName)
        }
    }

    @Test
    fun sameOriginChecksEachSelectedUseBeforeSharingStorageAndBindingIndexFields() {
        val back = LinkSlotId("S", "back")
        val field = IndexFieldAddress("Sub", 0, 1)
        fun project(directedTarget: String) = projected(
            vertex("A", endpoint("A", "other", "A", "local")),
            vertex("Z", endpoint("Z", "parentRole", "S", "kids", "back", ParentEnd)),
            vertex("S", endpoint("S", "back", directedTarget, "local")),
            vertex("Sub").copy(ancestors = listOf("S"), indexes = listOf(IndexDeclaration("Sub",
                listOf(IndexFieldDeclaration("code", true), IndexFieldDeclaration("local", false)))))
        ).copy(indexLinkSlots = mapOf(field to back)).expectedRelationshipTarget()

        val conflict = project("A")
        val edge = conflict.edges.getValue("S__local_link")
        assertEquals(CONFLICT, edge.status)
        assertTrue(edge.storage.isEmpty())
        assertEquals(listOf(LinkSlotId("Z", "parentRole"), LinkSlotId("S", "back")), edge.uses.map { it.visit })
        assertEquals(listOf("Z", "A"), edge.uses.map { it.target })
        assertEquals(listOf(back, back), edge.uses.map { it.end.slot })
        assertEquals(listOf(DeclarationPropertyId("S", "back"), DeclarationPropertyId("S", "back")),
            edge.uses.map { it.end.declaration.property })
        assertTrue(edge.uses.all { it.effectiveSources == setOf("S", "Sub") })
        assertEquals(listOf(IndexFieldAddress("Sub", 0, 0), field), conflict.indexFields.keys.toList())
        assertEquals(ExpectedLinkIndexField(IndexFieldDeclaration("code", true), null, null),
            conflict.indexFields.getValue(IndexFieldAddress("Sub", 0, 0)))
        assertEquals(ExpectedLinkIndexField(IndexFieldDeclaration("local", false), back, CONFLICT),
            conflict.indexFields.getValue(field))

        val identical = project("Z")
        val shared = identical.edges.getValue("S__local_link")
        assertEquals(RESOLVED, shared.status)
        assertEquals(listOf(LinkSlotId("Z", "parentRole"), LinkSlotId("S", "back")), shared.uses.map { it.visit })
        assertEquals(listOf("Z", "Z"), shared.uses.map { it.target })
        assertEquals(listOf(
            ExpectedLinkStorage("S__local_link", "out", EDGE_OUT, "S"),
            ExpectedLinkStorage("S__local_link", "in", EDGE_IN, "Z"),
            ExpectedLinkStorage("S", "out_S__local_link", OUTGOING, "S__local_link", _0_1),
            ExpectedLinkStorage("Z", "in_S__local_link", INCOMING, "S__local_link")
        ), shared.storage)
        assertEquals(ExpectedLinkIndexField(IndexFieldDeclaration("local", false), back, RESOLVED),
            identical.indexFields.getValue(field))
    }

    private fun vertex(name: String, vararg ends: EndpointDeclaration) =
        TypeDeclaration(name, false, emptyList(), NATURAL, endpoints = ends.toList())

    private fun endpoint(owner: String, key: String, target: String, raw: String = key, opposite: String? = null,
                         kind: AssociationEndType = DirectedAssociationEnd, bounds: AssociationEndCardinality = _0_1) =
        EndpointDeclaration(DeclarationPropertyId(owner, key), raw, null, target,
            opposite?.let { DeclarationPropertyId(target, it) }, null, bounds, kind, CLEAR, FAIL, NATURAL)

    private fun projected(vararg vertices: TypeDeclaration) = CompleteDeclarationCapture(
        ModelDeclarations(vertices.associateBy { it.name }), vertices.flatMap { type ->
            type.endpoints.map { LinkSlotId(type.name, it.property.kotlinName) to LinkProvenance(NATURAL, emptyList(), type.name) }
        }.toMap(), emptyList(), emptyList(), emptyMap(),
        inheritedScalarIndexes = emptyMap(), indexKeys = emptyMap()
    )

    private fun pluginLinkId(key: String) = DeclarationPropertyId("kotlinx.dnq.ModelDeclarationSchemaTargetTestKt", key)

    private fun isolated(test: () -> Unit) = withPreparationHierarchy(test)

    class PairA(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairA>(storeContainer = PreparationNoStore)
        val p: PairB? by xdLink0_1<PairA, PairB>(PairB::q, "pp")
    }

    class PairB(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairB>(storeContainer = PreparationNoStore)
        val q: PairA? by xdLink0_1<PairB, PairA>(PairA::p, "qq")
    }

    @Test
    fun reciprocalKotlinSlotsDoNotReplaceSourcePairingNames() = isolated {
        val a = XdModel.registerNode(PairA)
        val b = XdModel.registerNode(PairB)
        fun capturePair() = XdModel.captureModelDeclarations(null,
            OPPOSITE_PROPERTY.at(a, OppositePropertyFact(DeclarationPropertyId("PairB", "q")), a.linkProperties.getValue("p")),
            OPPOSITE_PROPERTY.at(b, OppositePropertyFact(DeclarationPropertyId("PairA", "p")), b.linkProperties.getValue("q")))
        val original = capturePair()
        assertEquals(listOf("pp" to "qq"), DeclarationSchemaContexts(original).associations.map {
            it.first.declaration.databaseName to it.second!!.declaration.databaseName
        })
        val legacyFailure = assertFailsWith<IllegalStateException> {
            LinkValidator().apply {
                oneMore("PairA", a.linkProperties.getValue("p"))
                oneMore("PairB", b.linkProperties.getValue("q"))
            }.validate()
        }.message!!
        assertTrue("PairA.pp -> PairB.q needs PairB.q -> PairA.pp" in legacyFailure)
        assertTrue("PairB.qq -> PairA.p needs PairA.p -> PairB.qq" in legacyFailure)
        assertEquals(legacyFailure, assertFailsWith<IllegalStateException> { original.prepareRuntimeModel() }.message)
        a.linkProperties["p"] = a.linkProperties.getValue("p").copy(delegate =
            XdOneToOneOptionalLink(PairB, PairB::q, "pp", "qq", OnDeletePolicy.CASCADE, OnDeletePolicy.CLEAR))
        b.linkProperties["q"] = b.linkProperties.getValue("q").copy(delegate =
            XdOneToOneOptionalLink(PairA, PairA::p, "qq", "pp", OnDeletePolicy.FAIL, OnDeletePolicy.CASCADE))
        val prepared = capturePair().prepareRuntimeModel()
        val pp = prepared.prepare().getValue("PairA").getAssociationEndMetaData("pp")!!
        val qq = prepared.prepare().getValue("PairB").getAssociationEndMetaData("qq")!!
        assertEnd(pp, "PairB", UndirectedAssociationEnd, _0_1, true, false, false, true)
        assertEnd(qq, "PairA", UndirectedAssociationEnd, _0_1, false, false, true, false)
        assertSame(qq, pp.associationMetaData.getOppositeEnd(pp))
        assertSame(pp, qq.associationMetaData.getOppositeEnd(qq))

        // Invoke only the legacy registration helpers, not store initialization or writer hooks.
        val legacyClass = Class.forName("kotlinx.dnq.util.DNQMetaDataUtilKt")
        val link = legacyClass.getDeclaredMethod("addLinkMetaData", ModelMetaDataImpl::class.java, Map::class.java,
            String::class.java, XdHierarchyNode.LinkProperty::class.java, XdHierarchyNode::class.java).apply { isAccessible = true }
        val legacy = ModelMetaDataImpl()
        legacy.buildModel {
            for ((name, node) in XdModel.hierarchy) {
                legacy.addEntityMetaData(name, node, null, null, emptyList(), null, null, null, null, null)
            }
            val pairing = LinkValidator()
            for ((name, node) in XdModel.hierarchy) for (slot in node.linkProperties.values) {
                pairing.oneMore(name, slot)
                link.invoke(null, legacy, XdModel.hierarchy, name, slot, node)
            }
            pairing.validate()
        }
        fun endFacts(end: AssociationEndMetaData) = listOf(end.name, end.cardinality, end.associationEndType,
            end.oppositeEntityMetaData.type, end.cascadeDelete, end.clearOnDelete,
            end.targetCascadeDelete, end.targetClearOnDelete)
        assertEquals(endFacts(pp), endFacts(legacy.prepare().getValue("PairA").getAssociationEndMetaData("pp")!!))
        assertEquals(endFacts(qq), endFacts(legacy.prepare().getValue("PairB").getAssociationEndMetaData("qq")!!))
        assertTrue(prepared.hasAssociation("PairA", "PairB", "pp"))
        prepared.removeAssociation("PairA", "pp")
        assertFalse(prepared.hasAssociation("PairA", "PairB", "pp"))
        assertNull(prepared.prepare().getValue("PairB").getAssociationEndMetaData("qq"))
        assertNotNull(legacy.prepare().getValue("PairB").getAssociationEndMetaData("qq"))
        assertFailsWith<IllegalStateException> { original.prepareRuntimeModel() }
    }

    @Test
    fun orderedVisitsValidateEvenWhenNeitherEndEmits() {
        val f = EndpointDeclaration(DeclarationPropertyId("Plugin", "f"), "forward", null, "R", null, "reverse",
            _0_1, UndirectedAssociationEnd, FAIL, FAIL, NATURAL)
        val r = EndpointDeclaration(DeclarationPropertyId("Plugin", "r"), "reverse", null, "F", null, "forward",
            _0_1, UndirectedAssociationEnd, FAIL, FAIL, NON_NATURAL)
        val forward = LinkSlotId("F", "f")
        val reverse = LinkSlotId("R", "r")
        fun capture(natural: Boolean, vararg visits: LinkSlotId, source: EndpointDeclaration = f): CompleteDeclarationCapture {
            val category = if (natural) NATURAL else NON_NATURAL
            val types = ModelDeclarations(linkedMapOf(
                "F" to TypeDeclaration("F", false, emptyList(), category, endpoints = listOf(source.copy(registrationCategory = category))),
                "R" to TypeDeclaration("R", false, emptyList(), NON_NATURAL, endpoints = listOf(r))))
            return CompleteDeclarationCapture(types, emptyMap(), visits.map { slot ->
                ExtensionVisit(0, ExtensionDeclaration("Plugin", DeclarationPropertyId("Plugin", slot.key)), listOf(slot))
            }, listOf("Plugin"), emptyMap(), if (natural) mapOf("F" to emptyList()) else emptyMap(),
                types.types.keys.associateWith { emptyList() })
        }
        for ((input, expectedOrder) in listOf(
            capture(false, forward, forward, reverse) to listOf(forward, forward, reverse),
            capture(false, forward, reverse, forward) to listOf(forward, reverse, forward),
            capture(true, reverse) to listOf(forward, reverse)
        )) {
            val contexts = DeclarationSchemaContexts(input)
            assertEquals(expectedOrder, contexts.visits.map { it.slot })
            assertTrue(contexts.associations.isEmpty())
            if (expectedOrder == listOf(forward, reverse, forward)) {
                assertTrue(assertFailsWith<IllegalStateException> { input.prepareRuntimeModel() }.message!!
                    .endsWith("F.forward -> R.reverse needs R.reverse -> F.forward"))
            } else {
                val graph = input.prepareRuntimeModel().prepare()
                assertEquals(contexts.classes.keys, graph.keys)
                assertTrue(graph.values.all { it.associationEndsMetaData.isEmpty() })
            }
        }
        val naturalFirst = capture(true, reverse, reverse)
        assertTrue(DeclarationSchemaContexts(naturalFirst).associations.isEmpty())
        assertTrue(assertFailsWith<IllegalStateException> { naturalFirst.prepareRuntimeModel() }.message!!
            .endsWith("R.reverse -> F.forward needs F.forward -> R.reverse"))
        assertEquals("Undirected link F.forward does not have the oppositeField. It seems, something dramatic went wrong...",
            assertFailsWith<IllegalStateException> {
                capture(true, source = f.copy(oppositeDatabaseNameOverride = null)).prepareRuntimeModel()
            }.message)
    }

    @Test
    fun legacyValidationPreservesLiveReadOrderAndFailurePrecedence() {
        val trace = mutableListOf<String>()
        val target = object : XdEntityType<PairB>(PreparationNoStore) {
            override val entityType: String
                get() {
                    trace += "target"
                    if (failTarget) error("target failed")
                    return "PairB"
                }
            var failTarget = true
        }
        var nameFailure: Int? = 1
        var reads = 0
        val source = object : KProperty1<PairA, PairB?> by PairA::p {
            override val name: String
                get() {
                    trace += "source"
                    if (++reads == nameFailure) error("name failed")
                    return "p"
                }
        }
        var missing = false
        val opposite = object : KProperty1<PairB, PairA?> by PairB::q {
            override val name: String get() = "q".also { trace += "opposite name" }
        }
        fun slot(kind: AssociationEndType, overrideName: String? = null) = XdHierarchyNode.LinkProperty(source,
            object : XdLink<PairA, PairB>(target, null, overrideName, _0_1, kind, OnDeletePolicy.FAIL, OnDeletePolicy.FAIL) {
                override val oppositeField get() = (if (missing) null else opposite).also { trace += "opposite getter" }
                override fun isDefined(thisRef: PairA, property: kotlin.reflect.KProperty<*>): Boolean = error("Link access")
            })
        val validator = LinkValidator()
        fun check(expected: List<String>) {
            assertEquals(expected, trace)
            trace.clear()
        }
        validator.oneMore("PairA", slot(DirectedAssociationEnd))
        check(emptyList())
        val undirected = slot(UndirectedAssociationEnd)
        assertEquals("name failed", assertFailsWith<IllegalStateException> { validator.oneMore("PairA", undirected) }.message)
        check(listOf("source"))
        nameFailure = null
        assertEquals("target failed", assertFailsWith<IllegalStateException> { validator.oneMore("PairA", undirected) }.message)
        check(listOf("source", "target"))
        target.failTarget = false
        missing = true
        nameFailure = reads + 2
        assertEquals("name failed", assertFailsWith<IllegalStateException> { validator.oneMore("PairA", undirected) }.message)
        check(listOf("source", "target", "opposite getter", "source"))
        nameFailure = null
        validator.validate()
        missing = false
        repeat(2) {
            validator.oneMore("PairA", undirected)
            check(listOf("source", "target", "opposite getter", "opposite name"))
        }
        validator.oneMore("PairA", slot(UndirectedAssociationEnd, "q"))
        check(listOf("source", "target"))
        validator.addPair("PairB", "q", "PairA", "p")
        validator.validate()
    }

    @Test
    fun preparedGraphResolvesSelfAndAggregationAndOmitsUnpairedAggregationEnds() {
        fun end(host: String, name: String, target: String, opposite: String?, kind: AssociationEndType,
                cardinality: AssociationEndCardinality = _0_1, onDelete: DeclarationDeletePolicy = FAIL,
                onTargetDelete: DeclarationDeletePolicy = FAIL, oppositeDbName: String? = null) =
            EndpointDeclaration(DeclarationPropertyId(host, name), "db_$name", null, target,
                opposite?.let { DeclarationPropertyId(target, it) }, oppositeDbName, cardinality, kind, onDelete, onTargetDelete, NATURAL)
        val a = TypeDeclaration("A", true, emptyList(), NATURAL, endpoints = listOf(
            end("A", "alpha", "A", "omega", UndirectedAssociationEnd, _1_n, CLEAR, oppositeDbName = "db_omega"),
            end("A", "omega", "A", "alpha", UndirectedAssociationEnd, onTargetDelete = CASCADE, oppositeDbName = "db_alpha"),
            end("A", "children", "B", "parent", ParentEnd, _0_n, CASCADE, CLEAR),
            end("A", "missingChild", "B", null, ParentEnd)))
        val b = TypeDeclaration("B", false, listOf("A"), NATURAL, endpoints = listOf(
            end("B", "parent", "A", "children", ChildEnd, _1, CLEAR, CASCADE),
            end("B", "missingParent", "A", null, ChildEnd),
            end("B", "direct", "A", null, DirectedAssociationEnd)))
        val links = listOf(a, b).flatMap { type ->
            type.endpoints.map { endpoint ->
                LinkSlotId(type.name, endpoint.property.kotlinName) to LinkProvenance(NATURAL, emptyList())
            }
        }.toMap()
        val input = CompleteDeclarationCapture(ModelDeclarations(linkedMapOf("A" to a, "B" to b)),
            links, emptyList(), emptyList(), emptyMap(), mapOf("A" to emptyList(), "B" to emptyList()),
            mapOf("A" to emptyList(), "B" to emptyList()))
        assertEquals(listOf("alpha", "children", "direct"), DeclarationSchemaContexts(input).associations.map { it.visit.key })
        val graph = input.prepareRuntimeModel().prepare()
        val parent = graph.getValue("A")
        val child = graph.getValue("B")
        assertEquals(setOf("db_alpha", "db_omega", "db_children"), parent.associationEndsMetaData.map { it.name }.toSet())
        assertEquals(setOf("db_alpha", "db_omega", "db_children", "db_parent", "db_direct"),
            child.associationEndsMetaData.map { it.name }.toSet())
        val alpha = parent.getAssociationEndMetaData("db_alpha")!!
        val omega = parent.getAssociationEndMetaData("db_omega")!!
        val children = parent.getAssociationEndMetaData("db_children")!!
        val owner = child.getAssociationEndMetaData("db_parent")!!
        assertEnd(alpha, "A", UndirectedAssociationEnd, _1_n, false, true, false, false)
        assertEnd(omega, "A", UndirectedAssociationEnd, _0_1, false, false, true, false)
        assertEnd(children, "B", ParentEnd, _0_n, true, false, false, true)
        assertEnd(owner, "A", ChildEnd, _1, false, true, true, false)
        assertEnd(child.getAssociationEndMetaData("db_direct")!!, "A", DirectedAssociationEnd, _0_1, false, false, false, false)
        assertSame(omega, alpha.associationMetaData.getOppositeEnd(alpha))
        assertSame(owner, children.associationMetaData.getOppositeEnd(children))
        assertSame(children, child.getAssociationEndMetaData("db_children"))
    }

    class GuardedEnum(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<GuardedEnum>(storeContainer = PreparationNoStore) {
            val value by enumField { error("Enum update") }
        }
    }

    class GuardedSingleton(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<GuardedSingleton>(storeContainer = PreparationNoStore) {
            override fun GuardedSingleton.initSingleton(): Unit = error("Singleton initialization")
        }
        val token by xdNullableProp<GuardedSingleton, ModelDeclarationCaptureTest.Token>(
            binding = ModelDeclarationCaptureTest.TrappingBinding)
        val limited by xdLongProp<GuardedSingleton> {
            constraints.add(inRange<Long?>(-8, 12))
        }
    }

    @Test
    fun preparesDescriptiveFactsWithoutBindingsConstraintsOrApplicationBootstrap() = isolated {
        XdModel.registerNodes(GuardedEnum, GuardedSingleton)
        assertEquals(1, GuardedEnum.constants.size)
        assertEquals("Store", assertFailsWith<IllegalStateException> { GuardedEnum.value }.message)
        assertEquals("Store", assertFailsWith<IllegalStateException> { GuardedSingleton.get() }.message)
        val binding = ModelDeclarationCaptureTest.TrappingBinding
        val tokenClass = ModelDeclarationCaptureTest.Token::class.java
        val priorBinding = XdCustomTypeBindingRegistry[tokenClass]
        assertEquals("Binding class getter", assertFailsWith<IllegalStateException> { binding.clazz }.message)
        val capture = XdModel.captureModelDeclarations()
        val declarations = capture.declarations.types.getValue("GuardedSingleton").scalars.associateBy { it.databaseName }
        val token = declarations.getValue("token")
        assertEquals(CustomTypeDeclaration(tokenClass.name, binding.javaClass.name), token.customType)
        assertEquals(ConstraintKind.NUMERIC_RANGE, declarations.getValue("limited").constraints.single().kind)
        assertEquals(listOf(-8L to 12L), declarations.getValue("limited").constraints.map { it.minValue to it.maxValue })
        fun check(graph: ModelMetaDataImpl) {
            assertEquals(setOf("XdEnumEntity", "GuardedEnum", "GuardedSingleton"), graph.prepare().keys)
            val singleton = graph.prepare().getValue("GuardedSingleton")
            val raw = singleton.getPropertyMetaData("token") as SimplePropertyMetaDataImpl
            assertEquals(PropertyType.PRIMITIVE, raw.type)
            assertEquals("Token", raw.primitiveTypeName)
            assertNull(singleton.initializer)
            assertSame(priorBinding, XdCustomTypeBindingRegistry[tokenClass])
            assertEquals(setOf("__ENUM_CONST_NAME__"), graph.prepare().getValue("GuardedEnum").requiredProperties)
        }
        val graph = capture.prepareRuntimeModel()
        check(graph)
        graph.init()
        check(graph)
        check(XdModel.captureModelDeclarations().prepareRuntimeModel())
        assertEquals(1, GuardedEnum.constants.size)
    }

    private fun assertEnd(
        end: AssociationEndMetaData, target: String, kind: AssociationEndType, cardinality: AssociationEndCardinality,
        cascade: Boolean, clear: Boolean, targetCascade: Boolean, targetClear: Boolean
    ) {
        assertEquals(target, end.oppositeEntityMetaData.type)
        assertEquals(kind, end.associationEndType)
        assertEquals(cardinality, end.cardinality)
        assertEquals(listOf(cascade, clear, targetCascade, targetClear),
            listOf(end.cascadeDelete, end.clearOnDelete, end.targetCascadeDelete, end.targetClearOnDelete))
    }
}
