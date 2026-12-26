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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.*
import kotlinx.dnq.simple.*
import kotlinx.dnq.util.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXING_INTENT
import kotlinx.dnq.util.DeclarationFactKind.Companion.INHERITED_SCALAR_INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.KOTLIN_NAME
import kotlinx.dnq.util.DeclarationFactKind.Companion.LOGICAL_TYPE
import kotlinx.dnq.util.DeclarationFactKind.Companion.SCALAR_OWNER
import org.junit.Test
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1
import kotlin.test.*

class DeclarationIndexPlanningTest {
    open class Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Root>(storeContainer = PreparationNoStore)

        val serial by xdRequiredStringProp(unique = true, indexed = false)
        val inheritedUnique by xdRequiredIntProp(unique = true)
        val pinned by xdIntProp(dbName = "pin_db", indexed = false)
        val defaultInt by xdIntProp()
        val explicitNull by xdIntProp(indexed = null)
        val defaultBoolean by xdBooleanProp()
        val members by xdSetProp<Root, String>()
        val body by xdBlobProp()
        val inheritedPeer by xdLink0_1(Root, dbPropertyName = "ancestor_peer_db")
    }

    open class Child(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<Child>(storeContainer = PreparationNoStore),
            XdInheritedScalarIndexes<Child> {
            override val compositeIndices: List<List<KProperty1<Child, *>>>
                get() = error("Opaque composite getter")
            override val nonUniqueIndexedProperties: List<KProperty1<in Child, *>>
                get() = error("Opaque pin getter")
        }

        val own by xdRequiredIntProp(unique = true, indexed = false)
        val localOptional by xdIntProp(dbName = "local_db", indexed = false)
        val forcedBoolean by xdBooleanProp(indexed = true)
        val peer by xdLink0_1(Root, dbPropertyName = "peer_db")
    }

    class Leaf(entity: Entity) : Child(entity) {
        companion object : XdNaturalEntityType<Leaf>(storeContainer = PreparationNoStore)
    }

    class AliasChild(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<AliasChild>(storeContainer = PreparationNoStore) {
            override val compositeIndices: List<List<KProperty1<AliasChild, *>>>
                get() = error("Opaque composite getter")
        }

        val alias by xdIntProp(dbName = "serial", indexed = false)
    }

    open class BoundaryRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BoundaryRoot>(storeContainer = PreparationNoStore)

        open val shadow by xdIntProp(dbName = "base")
        val upper by xdRequiredIntProp(dbName = "Code")
        val rid by xdIntProp(dbName = "@rid")
        val decorated by xdIntProp(dbName = "target BY KEY")
        val quoted by xdIntProp(dbName = "`target`")
        val collides by xdIntProp(dbName = "collision")
    }

    class BoundaryChild(entity: Entity) : BoundaryRoot(entity) {
        companion object : XdNaturalEntityType<BoundaryChild>(storeContainer = PreparationNoStore)

        override val shadow by xdIntProp(dbName = "child")
        val lower by xdIntProp(dbName = "code")
        val alias by xdIntProp(dbName = "collision")
    }

    class Opaque(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Opaque>(storeContainer = PreparationNoStore)

        val code by object : XdMutableConstrainedProperty<Opaque, Int?>(
            null, emptyList(), XdPropertyRequirement.OPTIONAL, PropertyType.PRIMITIVE
        ) {
            override val indexingIntent: IndexingIntent get() = error("Opaque intent getter")
            override val isAutoIndexed: Boolean get() = error("Opaque legacy getter")
            override fun isDefined(thisRef: Opaque, property: KProperty<*>) = error("Storage")
            override fun getValue(thisRef: Opaque, property: KProperty<*>): Int? = error("Storage")
            override fun setValue(thisRef: Opaque, property: KProperty<*>, value: Int?): Unit = error("Storage")
        }
    }

    @Test
    fun `each route plans declaration origins with the same explicit setting`() = withPreparationHierarchy {
        XdModel.registerNode(Leaf)
        val nodes = XdModel.hierarchy
        val child = nodes.getValue("Child")
        val composite = INDEXES.at(child, ExplicitIndexFacts(
            arrayOf("serial"), arrayOf("peer", "pinned", "localOptional"), arrayOf("defaultInt", "peer"),
            arrayOf("defaultInt", "inheritedPeer")))
        val resolved = InheritedScalarBindings(nodes).resolveIndexFacts(child, listOf(Root::pinned, Root::explicitNull))
        val pins = INHERITED_SCALAR_INDEXES.at(child, resolved)
        val captured = XdModel.captureModelDeclarations(null, composite, pins)

        fun live(vararg facts: DeclarationFact<*>, autoIndex: Boolean = false) =
            planLiveDeclarationIndexes(nodes, autoIndex, *facts)

        assertFailsWith<MissingDeclarationFact> { live(pins) }
        assertFailsWith<MissingDeclarationFact> { live(composite) }
        val liveOff = live(composite, pins)
        val liveOn = live(composite, pins, autoIndex = true)
        nodes.clear()

        val serial = scalar("Root", "serial", EngineType.STRING, comparison = ci, optional = false)
        val inherited = scalar("Root", "inheritedUnique", optional = false)
        val pinned = scalar("Root", "pinned", field = "pin_db")
        val nullable = scalar("Root", "explicitNull")
        val defaultInt = scalar("Root", "defaultInt")
        val force = scalar("Child", "forcedBoolean", EngineType.BOOLEAN)
        val link = ModelIndexField(IndexFieldDeclaration("peer_db", false), null, EngineType.LINK, null, null, null)
        val inheritedLink = ModelIndexField(
            IndexFieldDeclaration("ancestor_peer_db", false), null, EngineType.LINK, null, null, null
        )

        val rootSerial = definition("Root", true, serial)
        val rootUnique = definition("Root", true, inherited)
        val rootInt = definition("Root", false, defaultInt)
        val rootNullable = definition("Root", false, nullable)
        val childNullable = definition("Child", false, nullable)
        val childGenerated = definition("Child", true, scalar("Child", "own", optional = false))
        val childSerial = definition("Child", true, serial)
        val localMember = scalar("Child", "localOptional", field = "local_db", optional = false)
        val linkFirst = definition("Child", true, link, pinned, localMember)
        val scalarFirst = definition("Child", true, defaultInt, link)
        val inheritedLinkIndex = definition("Child", true, defaultInt, inheritedLink)
        val childPin = definition("Child", false, pinned)
        val childDeclarations =
            listOf(childGenerated, childSerial, linkFirst, scalarFirst, inheritedLinkIndex, childPin, childNullable)
        val childForce = definition("Child", false, force)
        val expectedPlan = { autoIndex: Boolean ->
            val required = listOf(rootSerial, rootUnique) + (if (autoIndex) listOf(rootInt, rootNullable) else emptyList()) +
                childDeclarations + childForce
            ModelIndexPlan(required, buildList<ModelIndexCoverage> {
                add(explicit(rootSerial))
                add(explicit(rootUnique))
                if (autoIndex) {
                    add(automatic("Root", inherited, rootUnique))
                    add(automatic("Root", defaultInt, rootInt))
                    add(automatic("Root", nullable, rootNullable))
                }
                add(explicit(childGenerated))
                add(explicit(childSerial, 0))
                add(explicit(linkFirst, 1))
                add(explicit(scalarFirst, 2))
                add(explicit(inheritedLinkIndex, 3))
                add(explicit(childPin))
                add(explicit(childNullable))
                if (autoIndex) {
                    add(automatic("Child", inherited, rootUnique))
                    add(automatic("Child", defaultInt, rootInt))
                    add(automatic("Child", nullable, childNullable))
                }
                add(automatic("Child", force, childForce))
                if (autoIndex) {
                    add(automatic("Leaf", inherited, rootUnique))
                    add(automatic("Leaf", defaultInt, rootInt))
                    add(automatic("Leaf", nullable, childNullable))
                }
                add(automatic("Leaf", force, childForce))
            })
        }
        val expectedOff = expectedPlan(false)
        val expectedOn = expectedPlan(true)
        val capturedOff = captured.planIndexes(false)
        val capturedOn = captured.planIndexes(true)
        assertEquals(expectedOff, liveOff.model)
        assertEquals(expectedOff, capturedOff.model)
        assertEquals(expectedOn, liveOn.model)
        assertEquals(expectedOn, capturedOn.model)
        assertEquals(liveOff.model, capturedOff.model)
        assertEquals(liveOn.model, capturedOn.model)
        val expectedLookups = listOf(
            IndexFieldAddress("Child", 1, 0) to LinkSlotId("Child", "peer"),
            IndexFieldAddress("Child", 2, 1) to LinkSlotId("Child", "peer"),
            IndexFieldAddress("Child", 3, 1) to LinkSlotId("Root", "inheritedPeer")
        )
        for (plan in listOf(liveOff, liveOn, capturedOff, capturedOn)) {
            assertTrue(plan.model.coverage.all { it.request.includesNulls && it.backing.includesNulls })
            val visited = mutableListOf<Pair<String, Int?>>()
            val physical = lowerPhysicalIndexPlan(plan.model) {
                val source = it.request.owner to it.declaredIndexPosition
                visited += source
                when (source) {
                    "Child" to 1 -> mapOf(0 to "out_peer_link")
                    "Child" to 2 -> mapOf(1 to "out_peer_link")
                    "Child" to 3 -> mapOf(1 to "out_ancestor_link")
                    else -> error("Unexpected outgoing bag lookup for $source")
                }
            }
            assertEquals(listOf<Pair<String, Int?>>("Child" to 1, "Child" to 2, "Child" to 3), visited)
            assertEquals(
                listOf<List<String?>>(listOf("out_peer_link", "pin_db", "local_db"), listOf("defaultInt", "out_peer_link"),
                    listOf("defaultInt", "out_ancestor_link")),
                physical.filter { it.backing in listOf(linkFirst, scalarFirst, inheritedLinkIndex) }.map { it.keys }
            )
            assertEquals("Root", physical.first().backing.owner)
            assertNull(physical.first { it.backing.owner == "Child" }.coverage.single().declaredIndexPosition)
            assertEquals(expectedLookups.toMap(), plan.indexLinkSlots)
            val lookups = mutableListOf<Pair<IndexFieldAddress, LinkSlotId>>()
            val fromSlots = plan.lowerPhysicalIndexes { address, slot ->
                lookups += address to slot
                when (slot) {
                    LinkSlotId("Child", "peer") -> "out_peer_link"
                    LinkSlotId("Root", "inheritedPeer") -> "out_ancestor_link"
                    else -> error("Unexpected link slot $slot")
                }
            }
            assertEquals(expectedLookups, lookups)
            assertEquals(physical, fromSlots)
        }

        val logical = captured.prepareRuntimeModel().prepare().mapValues { (_, type) ->
            type.ownIndexes.map { index -> index.fields.map { it.name } }.toSet()
        }
        assertEquals(mapOf(
            "Root" to setOf(listOf("serial"), listOf("inheritedUnique")),
            "Child" to setOf(listOf("serial"), listOf("inheritedUnique"), listOf("own"),
                listOf("peer_db", "pin_db", "local_db"), listOf("defaultInt", "peer_db"), listOf("defaultInt", "ancestor_peer_db")),
            "Leaf" to setOf(listOf("serial"), listOf("inheritedUnique"), listOf("own"))
        ), logical)
    }

    @Test
    fun `a database alias does not prove a copied constraint or identify a composite slot`() = withPreparationHierarchy {
        val child = XdModel.registerNode(AliasChild)
        val fact = INDEXES.at(child, ExplicitIndexFacts(arrayOf("alias", "serial")))
        val rootKey = scalar("Root", "serial", EngineType.STRING, comparison = ci, optional = false)
        val ambiguousRoot = unknown("Root", "serial", "serial", EngineType.STRING)
        val alias = unknown("AliasChild", "alias", "serial")
        val required = listOf(
            definition("Root", true, rootKey),
            definition("Root", true, scalar("Root", "inheritedUnique", optional = false)),
            definition("AliasChild", true, ambiguousRoot),
            definition("AliasChild", true, alias, ambiguousRoot)
        )
        val expected = ModelIndexPlan(required, required.take(3).map { explicit(it) } + explicit(required[3], 0))
        assertEquals(expected, planLiveDeclarationIndexes(XdModel.hierarchy, false, fact).model)
        assertEquals(expected, XdModel.captureModelDeclarations(null, fact).planIndexes(false).model)
    }

    @Test
    fun `both routes use the registered link host and skip a scalar shadow`() = withPreparationHierarchy {
        XdModel.registerNode(ModelDeclarationCaptureTest.Plain)
        val node = XdModel.registerNode(ModelDeclarationCaptureTest.LinkIndexChild)
        val nodes = XdModel.hierarchy
        val indexes = INDEXES.at(node, ExplicitIndexFacts(arrayOf("code", "target")))
        val localLive = planLiveDeclarationIndexes(nodes, false, indexes)
        val local = XdModel.captureModelDeclarations(null, indexes)

        val override = node.linkProperties.remove("target")!!
        val inheritedLive = planLiveDeclarationIndexes(nodes, false, indexes)
        val inherited = XdModel.captureModelDeclarations(null, indexes)

        node.linkProperties["target"] = override
        val scalar = node.simpleProperties.remove("shadow")!!
        node.simpleProperties["target"] = scalar
        val shadowFacts = arrayOf(indexes, KOTLIN_NAME.at(node, "target", scalar),
            SCALAR_OWNER.at(node, "Index_Child", scalar), LOGICAL_TYPE.at(node, LogicalScalarType("String"), scalar))
        val shadowLive = planLiveDeclarationIndexes(nodes, false, *shadowFacts)
        val shadow = XdModel.captureModelDeclarations(null, *shadowFacts)
        nodes.clear()

        val address = IndexFieldAddress("Index_Child", 0, 1)
        val scalarAddress = IndexFieldAddress("Index_Child", 0, 0)
        val localSlot = LinkSlotId("Index_Child", "target")
        val inheritedSlot = LinkSlotId("Index_Base", "target")
        for ((slot, routes) in listOf(
            localSlot to listOf(localLive, local.planIndexes(false)),
            inheritedSlot to listOf(inheritedLive, inherited.planIndexes(false))
        )) {
            for (route in routes) {
                assertEquals(mapOf(address to slot), route.indexLinkSlots)
                val visited = mutableListOf<Pair<IndexFieldAddress, LinkSlotId>>()
                val definition = route.lowerPhysicalIndexes { found, registered ->
                    visited += found to registered
                    "candidate"
                }.single()
                assertEquals(listOf(address to slot), visited)
                assertEquals(listOf("code", "candidate"), definition.keys)
                assertEquals(IndexFieldDeclaration("db_link", false), definition.backing.fields[1].field)
                assertFalse(definition.backing.fields[1].resolved)
            }
        }
        for (route in listOf(shadowLive, shadow.planIndexes(false),
            shadow.copy(indexLinkSlots = mapOf(address to localSlot)).planIndexes(false))) {
            assertEquals(emptyMap(), route.indexLinkSlots)
            val definition = route.lowerPhysicalIndexes { _, _ -> error("Scalar shadow has no link slot") }.single()
            assertEquals(listOf("code", "target"), definition.keys)
        }

        val malformed = listOf(
            emptyMap(),
            mapOf(address to inheritedSlot), // Both slots exist. Only the local override supplies this occurrence.
            mapOf(address to LinkSlotId("Index_Child", "wrong")),
            mapOf(IndexFieldAddress("Index_Base", 0, 1) to localSlot),
            mapOf(IndexFieldAddress("Index_Child", 1, 1) to localSlot),
            mapOf(scalarAddress to localSlot)
        )
        for (slots in malformed) {
            val route = local.copy(indexLinkSlots = slots).planIndexes(false)
            assertEquals(emptyMap(), route.indexLinkSlots)
            val definition = route.lowerPhysicalIndexes { _, _ -> error("No trusted occurrence") }.single()
            assertEquals(listOf("code", null), definition.keys)
            assertNull(definition.name)
        }

        val withStrayScalar = local.copy(indexLinkSlots = local.indexLinkSlots + (scalarAddress to inheritedSlot))
        val route = withStrayScalar.planIndexes(false)
        assertEquals(mapOf(address to localSlot), route.indexLinkSlots)
        assertEquals(listOf("code", "candidate"), route.lowerPhysicalIndexes { found, slot ->
            assertEquals(address, found)
            assertEquals(localSlot, slot)
            "candidate"
        }.single().keys)

        val localType = local.declarations.types.getValue("Index_Child")
        val changedEndpoint = localType.copy(endpoints = localType.endpoints.map { it.copy(databaseName = "other_db") })
        val contradictory = local.copy(declarations = ModelDeclarations(
            local.declarations.types + ("Index_Child" to changedEndpoint)
        )).planIndexes(false)
        assertEquals(emptyMap(), contradictory.indexLinkSlots)
        assertNull(contradictory.lowerPhysicalIndexes { _, _ -> error("Contradictory endpoint") }.single().name)
    }

    @Test
    fun `database aliases keep distinct requests and repeated registered slots`() = withPreparationHierarchy {
        XdModel.registerNode(ModelDeclarationCaptureTest.Plain)
        XdModel.registerNode(ModelDeclarationCaptureTest.OtherIndexTarget)
        val node = XdModel.registerNode(ModelDeclarationCaptureTest.SharedLinkIndexChild)
        val nodes = XdModel.hierarchy
        val indexes = INDEXES.at(node, ExplicitIndexFacts(
            arrayOf("code", "target"), arrayOf("code", "second"), arrayOf("target")))
        val live = planLiveDeclarationIndexes(nodes, false, indexes)
        val captured = XdModel.captureModelDeclarations(null, indexes)
        nodes.clear()

        val first = IndexFieldAddress("Index_Shared", 0, 1)
        val second = IndexFieldAddress("Index_Shared", 1, 1)
        val third = IndexFieldAddress("Index_Shared", 2, 0)
        val inheritedSlot = LinkSlotId("Index_Base", "target")
        val localSlot = LinkSlotId("Index_Shared", "second")
        val expected = listOf(first to inheritedSlot, second to localSlot, third to inheritedSlot)
        for (plan in listOf(live, captured.planIndexes(false))) {
            assertEquals(expected.toMap(), plan.indexLinkSlots)
            val unbound = plan.lowerPhysicalIndexes()
            assertEquals(unbound[0].backing, unbound[1].backing)
            assertNotSame(unbound[0].backing, unbound[1].backing)
            assertEquals(listOf<Int?>(0, 1, 2), unbound.map { it.coverage.single().declaredIndexPosition })
            assertTrue(unbound.all { it.name == null })
            val visited = mutableListOf<Pair<IndexFieldAddress, LinkSlotId>>()
            val ordered = plan.lowerPhysicalIndexes { address, slot ->
                visited += address to slot
                when (slot) {
                    inheritedSlot -> "base_candidate"
                    localSlot -> "local_candidate"
                    else -> error("Unexpected link slot $slot")
                }
            }
            assertEquals(expected, visited)
            assertEquals(listOf(listOf("code", "base_candidate"), listOf("code", "local_candidate"),
                listOf("base_candidate")), ordered.map { it.keys })
        }

        val swapped = captured.copy(indexLinkSlots = mapOf(first to localSlot, second to inheritedSlot, third to inheritedSlot))
            .planIndexes(false)
        assertEquals(mapOf(third to inheritedSlot), swapped.indexLinkSlots)
        assertEquals(listOf(listOf("code", null), listOf("code", null), listOf("base_candidate")),
            swapped.lowerPhysicalIndexes { address, slot ->
                assertEquals(third, address)
                assertEquals(inheritedSlot, slot)
                "base_candidate"
            }.map { it.keys })
    }

    @Test
    fun `shadowed aliases and parsed names cannot share but case distinct keys can`() = withPreparationHierarchy {
        XdModel.registerNode(BoundaryChild)
        val captured = XdModel.captureModelDeclarations()
        val base = scalar("BoundaryRoot", "shadow", field = "base")
        val upper = scalar("BoundaryRoot", "upper", field = "Code", optional = false)
        val rid = unknown("BoundaryRoot", "rid", "@rid")
        val decorated = unknown("BoundaryRoot", "decorated", "target BY KEY")
        val quoted = unknown("BoundaryRoot", "quoted", "`target`")
        val collision = scalar("BoundaryRoot", "collides", field = "collision")
        val shadowed = unknown("BoundaryRoot", "shadow", "base")
        val child = scalar("BoundaryChild", "shadow", field = "child")
        val lower = scalar("BoundaryChild", "lower", field = "code")
        val alias = unknown("BoundaryChild", "alias", "collision")
        val root = "BoundaryRoot"
        val leaf = "BoundaryChild"
        val rootFields = listOf(base, upper, rid, decorated, quoted, collision)
        val leafFields = listOf(shadowed, rid, decorated, quoted, alias, child, lower)
        val expected = ModelIndexPlan(
            rootFields.map { definition(root, false, it) } + leafFields.map { definition(leaf, false, it) },
            rootFields.map { automatic(root, it, definition(root, false, it)) } +
                automatic(leaf, shadowed, definition(leaf, false, shadowed)) +
                automatic(leaf, upper, definition(root, false, upper)) +
                leafFields.drop(1).map { automatic(leaf, it, definition(leaf, false, it)) }
        )
        assertEquals(expected, planLiveDeclarationIndexes(XdModel.hierarchy, true).model)
        assertEquals(expected, captured.planIndexes(true).model)
        val disabled = ModelIndexPlan(emptyList(), emptyList())
        assertEquals(disabled, planLiveDeclarationIndexes(XdModel.hierarchy, false).model)
        assertEquals(disabled, captured.planIndexes(false).model)
    }

    @Test
    fun `both settings require current exact intent without calling opaque accessors`() = withPreparationHierarchy {
        val node = XdModel.registerNode(Opaque)
        val nodes = XdModel.hierarchy
        val slot = node.simpleProperties.getValue("code")
        val stale = INDEXING_INTENT.at(node, IndexingIntent.FORCE_ON, slot.copy())
        val current = INDEXING_INTENT.at(node, IndexingIntent.FORCE_ON, slot)
        val field = scalar("Opaque", "code")
        val backing = definition("Opaque", false, field)
        val expected = ModelIndexPlan(listOf(backing), listOf(automatic("Opaque", field, backing)))
        for (autoIndex in listOf(false, true)) {
            for (facts in listOf(emptyArray<DeclarationFact<*>>(), arrayOf(stale))) {
                val live = assertFailsWith<MissingDeclarationFact> {
                    planLiveDeclarationIndexes(nodes, autoIndex, *facts)
                }
                val captured = assertFailsWith<MissingDeclarationFact> {
                    XdModel.captureModelDeclarations(null, *facts).planIndexes(autoIndex)
                }
                val diagnostic = "Missing declaration fact auto-indexing for ${Opaque.javaClass.name}::code"
                assertEquals(diagnostic, live.message)
                assertEquals(diagnostic, captured.message)
            }
            assertEquals(expected, planLiveDeclarationIndexes(nodes, autoIndex, current).model)
            assertEquals(expected, XdModel.captureModelDeclarations(null, current).planIndexes(autoIndex).model)
        }
    }

    open class ProofRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ProofRoot>(storeContainer = PreparationNoStore)

        val disabled by xdIntProp(indexed = false)
        val pinned by xdIntProp(indexed = false)
        val eligible by xdIntProp()
    }

    class ProofPlain(entity: Entity) : ProofRoot(entity) {
        companion object : XdNaturalEntityType<ProofPlain>(storeContainer = PreparationNoStore)
    }

    class ProofPinned(entity: Entity) : ProofRoot(entity) {
        companion object : XdNaturalEntityType<ProofPinned>(storeContainer = PreparationNoStore),
            XdInheritedScalarIndexes<ProofPinned> {
            override val compositeIndices: List<List<KProperty1<ProofPinned, *>>>
                get() = error("Opaque composite getter")
            override val nonUniqueIndexedProperties: List<KProperty1<in ProofPinned, *>>
                get() = error("Opaque pin getter")
        }
    }

    @Test
    fun captureSkipsOnlyDisabledAutomaticGetterProofs() = withPreparationHierarchy {
        XdModel.registerNode(ProofPlain)
        val child = XdModel.registerNode(ProofPinned)
        val composite = INDEXES.at(child, ExplicitIndexFacts(arrayOf("disabled", "pinned")))
        val pins = INHERITED_SCALAR_INDEXES.at(child,
            InheritedScalarBindings(XdModel.hierarchy).resolveIndexFacts(child, listOf(ProofRoot::pinned)))
        val capture = XdModel.captureModelDeclarations(null, composite, pins)
        val eligible = scalar("ProofRoot", "eligible")
        val enabledBacking = definition("ProofRoot", false, eligible)
        val disabled = scalar("ProofRoot", "disabled")
        val pinned = scalar("ProofRoot", "pinned")
        val explicitIndex = definition("ProofPinned", true, disabled, pinned)
        val pinnedIndex = definition("ProofPinned", false, pinned)
        for (autoIndex in listOf(false, true)) {
            val plan = capture.planIndexes(autoIndex).model
            val automaticCoverage = plan.coverage.filter { it.origin == ModelIndexOrigin.AUTOMATIC }
            assertEquals(
                if (autoIndex) listOf("ProofRoot", "ProofPinned", "ProofPlain").map {
                    automatic(it, eligible, enabledBacking)
                } else emptyList(),
                automaticCoverage, "Automatic coverage with autoIndex=$autoIndex"
            )
            if (autoIndex) {
                val backing = plan.required.single { it == enabledBacking }
                automaticCoverage.forEach { assertSame(backing, it.backing) }
            }
            assertEquals(listOf(explicit(explicitIndex, 0), explicit(pinnedIndex)),
                plan.coverage.filter { it.origin == ModelIndexOrigin.EXPLICIT },
                "Explicit coverage with autoIndex=$autoIndex")
        }
        val onlyEligible = setOf(ScalarSlotId("ProofRoot", "eligible"))
        assertEquals(mapOf("ProofPlain" to onlyEligible, "ProofPinned" to onlyEligible),
            capture.originalInheritedGetters, "Retained inherited getter proofs")
    }

    @Test
    fun liveAutomaticIndexesRequireOriginalGetterForAncestorReuse() = withPreparationHierarchy {
        XdModel.registerNode(InheritedIndexSchemaTest.SpanOverride)
        assertSpanNumberBackings(planLiveDeclarationIndexes(XdModel.hierarchy, true))
    }

    @Test
    fun detachedAutomaticIndexesRequireOriginalGetterForAncestorReuse() = withPreparationHierarchy {
        XdModel.registerNode(InheritedIndexSchemaTest.SpanOverride)
        val captured = XdModel.captureModelDeclarations()
        XdModel.hierarchy.clear()
        assertSpanNumberBackings(captured.planIndexes(true))

        val unproved = captured.copy(originalInheritedGetters = emptyMap()).planIndexes(true)
        val number = unproved.model.coverage.single {
            it.request.owner == "SpanMiddle" && it.request.fields.single().field.databaseName == "number"
        }
        assertEquals("SpanMiddle", number.backing.owner)
        assertEquals("SpanMiddle_number", unproved.lowerPhysicalIndexes().single { it.backing === number.backing }.name)
    }

    private fun assertSpanNumberBackings(plan: DeclarationIndexPlan) {
        val root = "SpanRoot"
        val middle = "SpanMiddle"
        val override = "SpanOverride"
        val indexes = plan.lowerPhysicalIndexes()
        val numbers = plan.model.coverage.filter { it.request.fields.single().field.databaseName == "number" }
        assertEquals(listOf(root, middle, override), numbers.map { it.request.owner })
        for (request in numbers) {
            assertEquals(ModelIndexOrigin.AUTOMATIC, request.origin)
            assertFalse(request.request.unique)
            assertNull(request.declaredIndexPosition)
            assertEquals(DeclarationPropertyId(root, "number"), request.request.fields.single().declaration)
        }
        fun assertBacking(owner: String, backingOwner: String, name: String) {
            val request = numbers.single { it.request.owner == owner }
            assertEquals(backingOwner, request.backing.owner, "$owner.number backing owner")
            assertEquals(name, indexes.single { index -> index.coverage.any { it === request } }.name,
                "$owner.number planned name")
        }
        assertBacking(root, root, "SpanRoot_number")
        assertBacking(middle, root, "SpanRoot_number")
        assertBacking(override, override, "SpanOverride_number")

        val label = plan.model.coverage.single {
            it.request.owner == override && it.request.fields.single().field.databaseName == "label"
        }
        assertEquals(root, label.backing.owner)
        assertEquals("SpanRoot_label", indexes.single { it.backing === label.backing }.name)
    }

    private val ci = "com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate"

    private fun scalar(
        owner: String, key: String, type: EngineType = EngineType.INTEGER, field: String = key,
        comparison: String = "com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate", optional: Boolean = true
    ) = ModelIndexField(IndexFieldDeclaration(field, true), DeclarationPropertyId(owner, key),
        type, comparison, optional, emptyMap())

    private fun unknown(owner: String, key: String, field: String, type: EngineType = EngineType.INTEGER) =
        ModelIndexField(IndexFieldDeclaration(field, true), DeclarationPropertyId(owner, key), type, null, null, null)

    private fun definition(owner: String, unique: Boolean, vararg fields: ModelIndexField) =
        ModelIndexDefinition(owner, fields.toList(), unique)

    private fun explicit(backing: ModelIndexDefinition, position: Int? = null) =
        ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, backing, backing, position)

    private fun automatic(owner: String, field: ModelIndexField, backing: ModelIndexDefinition) =
        ModelIndexCoverage(ModelIndexOrigin.AUTOMATIC, definition(owner, false, field), backing)
}
