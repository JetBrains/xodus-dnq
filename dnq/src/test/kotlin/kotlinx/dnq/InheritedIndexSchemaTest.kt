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

import YouTrackDBFactory
import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.exception.ValidationException
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexException
import com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import com.sun.management.ThreadMXBean
import jetbrains.exodus.database.TransientEntityStore
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProviderImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddy
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddyImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.setClassIdIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationType
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.SchemaApplicationResult
import jetbrains.exodus.query.metadata.EntityMetaDataImpl
import jetbrains.exodus.query.metadata.IndexFieldImpl
import jetbrains.exodus.query.metadata.IndexImpl
import jetbrains.exodus.query.metadata.IndexCreationPlan
import jetbrains.exodus.query.metadata.InheritedScalarDeclaration
import jetbrains.exodus.query.metadata.ModelIndexOrigin
import jetbrains.exodus.query.metadata.PhysicalIndexDefinition
import jetbrains.exodus.query.metadata.PhysicalIndexStatus
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.INCOMPATIBLE
import jetbrains.exodus.query.metadata.StartupIndexBatch
import jetbrains.exodus.query.metadata.StartupIndexFields
import jetbrains.exodus.query.metadata.StartupIndexOmissionCheck
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import jetbrains.exodus.query.metadata.applyIndices
import jetbrains.exodus.query.metadata.applySchema
import jetbrains.exodus.query.metadata.buildPhysicalIndexPhase
import jetbrains.exodus.query.metadata.buildStartupPhysicalIndexesInTransaction
import jetbrains.exodus.query.metadata.comparePhysicalIndexes
import jetbrains.exodus.query.metadata.groupStartupRequests
import jetbrains.exodus.query.metadata.omittedInheritedScalarIndices
import jetbrains.exodus.query.metadata.planIndexCreation
import jetbrains.exodus.query.metadata.verifyPhysicalIndexPhase
import jetbrains.exodus.query.metadata.validateInstalledStartupIndexes
import kotlinx.dnq.query.eq
import kotlinx.dnq.simple.xdNullableProp
import kotlinx.dnq.simple.xdProp
import kotlinx.dnq.store.container.StoreContainer
import kotlinx.dnq.store.container.createTransientEntityStore
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXES
import kotlinx.dnq.util.DeclarationFactKind.Companion.INHERITED_SCALAR_INDEXES
import kotlinx.dnq.util.ExplicitIndexFacts
import kotlinx.dnq.util.InheritedScalarBindings
import kotlinx.dnq.util.bag
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.initMetaData
import kotlinx.dnq.util.planIndexes
import kotlinx.dnq.util.planLiveDeclarationIndexes
import org.joda.time.DateTime
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KProperty1
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class InheritedIndexSchemaTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder(File(System.getProperty("exodus.tests.buildDirectory")))

    open class IndexRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexRoot>()

        var key by xdRequiredIntProp(dbName = "k", unique = true)
        var other by xdIntProp()
    }

    open class IndexChild(entity: Entity) : IndexRoot(entity) {
        companion object : XdNaturalEntityType<IndexChild>()
    }

    class IndexGrandchild(entity: Entity) : IndexChild(entity) {
        companion object : XdNaturalEntityType<IndexGrandchild>()
    }

    class IndexOverride(entity: Entity) : IndexRoot(entity) {
        companion object : XdNaturalEntityType<IndexOverride>()

        var explicitlyDeclaredKey by xdRequiredIntProp(dbName = "k", unique = true)
    }

    class ScalarKeys(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ScalarKeys>() {
            override val compositeIndices = listOf(listOf(ScalarKeys::text))
        }

        var flag by xdProp<ScalarKeys, Boolean>(unique = true, default = { _, _ -> false })
        var byteKey by xdProp<ScalarKeys, Byte>(unique = true, default = { _, _ -> 0 })
        var shortKey by xdProp<ScalarKeys, Short>(unique = true, default = { _, _ -> 0 })
        var intKey by xdRequiredIntProp(unique = true)
        var longKey by xdProp<ScalarKeys, Long>(unique = true, default = { _, _ -> 0L })
        var floatKey by xdProp<ScalarKeys, Float>(unique = true, default = { _, _ -> 0f })
        var doubleKey by xdProp<ScalarKeys, Double>(unique = true, default = { _, _ -> 0.0 })
        var text by xdStringProp()
    }

    class BadFields(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BadFields>()
        var key by xdRequiredIntProp(dbName = "a b", unique = true)
    }

    open class EarlierParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<EarlierParent>("ScalarParent")
        var key by xdNullableProp<EarlierParent, Int>(dbName = "k", indexed = false)
    }

    open class LaterParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LaterParent>("ScalarParent")
    }

    class LaterChild(entity: Entity) : LaterParent(entity) {
        companion object : XdNaturalEntityType<LaterChild>("ScalarChild")
        var key by xdRequiredIntProp(dbName = "k", unique = true)
    }

    open class RefillRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RefillRoot>()

        var key by xdProp<RefillRoot, Int>(dbName = "k", unique = true, default = { _, _ -> 0 }, indexed = false)
        var other by xdNullableProp<RefillRoot, Int>(indexed = false)
    }

    class RefillChild(entity: Entity) : RefillRoot(entity) {
        companion object : XdNaturalEntityType<RefillChild>()
    }

    class RefillSibling(entity: Entity) : RefillRoot(entity) {
        companion object : XdNaturalEntityType<RefillSibling>()
    }

    class RedeclaredRefillSibling(entity: Entity) : RefillRoot(entity) {
        companion object : XdNaturalEntityType<RedeclaredRefillSibling>()

        var alias by xdProp<RedeclaredRefillSibling, Int>(dbName = "k", unique = true, default = { _, _ -> 0 }, indexed = false)
    }

    class ExplicitRefillSibling(entity: Entity) : RefillRoot(entity) {
        companion object : XdNaturalEntityType<ExplicitRefillSibling>() {
            override val compositeIndices = listOf(listOf(ExplicitRefillSibling::key, ExplicitRefillSibling::key))
        }
    }

    open class CaseSeedRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CaseSeedRoot>("CaseRoot")
    }

    class CaseSeedChild(entity: Entity) : CaseSeedRoot(entity) {
        companion object : XdNaturalEntityType<CaseSeedChild>("CaseChild")

        var historical by xdIntProp(dbName = "K_unique")
    }

    open class CaseRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CaseRoot>()

        var key by xdProp<CaseRoot, Int>(dbName = "k", unique = true, default = { _, _ -> 0 }, indexed = false)
    }

    class CaseChild(entity: Entity) : CaseRoot(entity) {
        companion object : XdNaturalEntityType<CaseChild>()

        var historical by xdNullableProp<CaseChild, Int>(dbName = "K_unique", indexed = false)
    }

    class CaseSibling(entity: Entity) : CaseRoot(entity) {
        companion object : XdNaturalEntityType<CaseSibling>()
    }

    open class QuotedRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<QuotedRoot>()

        var key by xdProp<QuotedRoot, Int>(dbName = "`other`", unique = true, default = { _, _ -> 0 }, indexed = false)
        var other by xdNullableProp<QuotedRoot, Int>(indexed = false)
    }

    class QuotedChild(entity: Entity) : QuotedRoot(entity) {
        companion object : XdNaturalEntityType<QuotedChild>()
    }

    class QuotedSibling(entity: Entity) : QuotedRoot(entity) {
        companion object : XdNaturalEntityType<QuotedSibling>()
    }

    open class PinRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PinRoot>()
        open var key by xdNullableProp<PinRoot, Int>(dbName = "a_b_unique", indexed = true)
        var quoted by xdNullableProp<PinRoot, Int>(dbName = "`other`", indexed = false)
        var other by xdNullableProp<PinRoot, Int>(indexed = false)
        var ridAlias by xdNullableProp<PinRoot, Int>(dbName = "@rid", indexed = false)
        var capitalized by xdNullableProp<PinRoot, Int>(dbName = "LocalEntityId", indexed = false)
    }

    open class PinChild(entity: Entity) : PinRoot(entity) {
        companion object : XdNaturalEntityType<PinChild>(), XdInheritedScalarIndexes<PinChild> {
            override var nonUniqueIndexedProperties = emptyList<KProperty1<in PinChild, *>>()
            var collide = false
            var uniqueOther = false
            override val compositeIndices
                get() = when {
                    collide -> listOf(listOf(PinChild::a, PinChild::b))
                    uniqueOther -> listOf(listOf(PinChild::a))
                    else -> emptyList()
                }
        }
        var a by xdNullableProp<PinChild, Int>(indexed = false)
        var b by xdNullableProp<PinChild, Int>(indexed = false)
    }

    class PinGrandchild(entity: Entity) : PinChild(entity) { companion object : XdNaturalEntityType<PinGrandchild>() }
    class PinSibling(entity: Entity) : PinRoot(entity) {
        companion object : XdNaturalEntityType<PinSibling>() {
            @Suppress("unused")
            val nonUniqueIndexedProperties: List<KProperty1<in PinSibling, *>> get() = error("Unopted getter must not run")
        }
    }

    private val pinField = "a_b_unique"
    private val pinName = "PinChild_$pinField"
    private val pinOwners = listOf("PinRoot", "PinChild", "PinGrandchild", "PinSibling")
    private val pinIds = pinOwners.map { "${it}_localEntityId" }.toSet()

    private fun withPinModel(vararg extra: XdEntityType<*>, block: () -> Unit) = try {
        withModel(PinRoot, PinChild, PinGrandchild, PinSibling, *extra, controls = emptyList(), block = block)
    } finally {
        PinChild.nonUniqueIndexedProperties = emptyList()
        PinChild.collide = false
        PinChild.uniqueOther = false
    }

    @Test
    fun explicitInheritedIndexCreation() = withPinModel {
        for ((i, reference) in listOf<KProperty1<in PinChild, *>>(PinRoot::key, PinChild::key).withIndex()) {
            for (auto in listOf(false, true)) {
                PinChild.nonUniqueIndexedProperties = listOf(reference)
                val expected = pinIds + pinName +
                    (if (auto) listOf("PinRoot_$pinField") else emptyList())
                withStore("pin-$i-$auto", autoIndex = auto, allowLegacy = false) { provider, store ->
                    val work = observeWork(store)
                    initialize(store)
                    assertEquals(if (auto) listOf(false, true) else listOf(true),
                        work.submissions.filter { it.first == pinName }.map { it.second })
                    assertEquals(1, work.builds.count { it == pinName })
                    assertEquals(listOf(pinName), work.active)
                    assertCatalog(provider, "pin creation auto=$auto", expected)
                    seedPinRows(provider)
                    assertPinRows(provider)
                }
            }
        }
    }

    private class SchemaWork : YTDBModelMetaData.SchemaWorkObserver {
        val submissions = ArrayList<Pair<String, Boolean>>()
        val builds = ArrayList<String>()
        var buildCalls = 0
        var originalRoutes = emptyList<Pair<Boolean, List<String>>>()
        var desired = emptyMap<String, Set<DeferredIndex>>()
        val routes = ArrayList<Pair<Boolean, List<String>>>()
        val active = ArrayList<String>()
        val lookups = ArrayList<Pair<String, Boolean>>()

        override fun startupIndexRequest(request: DeferredIndex, explicit: Boolean) {
            submissions.add(request.indexName to explicit)
        }

        override fun originalIndexPlan(plan: IndexCreationPlan) {
            originalRoutes = buildList {
                add(true to plan.transactional.values.flatten().map { it.indexName })
                if (plan.nonTransactional.isNotEmpty()) {
                    add(false to plan.nonTransactional.values.flatten().map { it.indexName })
                }
            }
        }

        override fun desiredIndexes(indices: Map<String, Set<DeferredIndex>>) {
            desired = indices
        }

        override fun build(indices: Map<String, Set<DeferredIndex>>, transactional: Boolean) {
            buildCalls++
            val names = indices.values.flatten().map { it.indexName }
            routes.add(transactional to names)
            builds.addAll(names)
        }

        override fun activeName(name: String) { active.add(name) }
        override fun associationLookup(name: String, hit: Boolean) { lookups.add(name to hit) }

        fun assertNoBuild() {
            assertEquals(0, buildCalls)
        }
    }

    private fun observeWork(store: TransientEntityStoreImpl) = observeWork(store.modelMetaData as YTDBModelMetaData)

    private fun observeWork(model: YTDBModelMetaData) = SchemaWork().also { model.schemaWorkObserver = it }

    @Test
    fun explicitInheritanceSurvivesNestedAndRepeatedPreparation() = withPinModel {
        PinChild.nonUniqueIndexedProperties = listOf(PinChild::key)
        withStore("pin-nested", autoIndex = false) { provider, store ->
            val model = store.modelMetaData as YTDBModelMetaData
            val work = observeWork(store)
            model.buildModel {
                initialize(store)
                assertEquals(emptyList(), work.active)
                model.prepare()
                assertEquals(emptyList(), work.active)
            }
            assertEquals(listOf(pinName), work.active)
            val installed = indexSnapshot(provider)
            PinChild.nonUniqueIndexedProperties = emptyList()
            model.init()
            assertEquals(listOf(pinName, pinName), work.active)
            assertEquals(installed, indexSnapshot(provider))
        }
    }

    @Test
    fun explicitInheritedIndexInstalledNullPolicy() {
        for (metadata in listOf(
            mapOf("ignoreNullValues" to false), mapOf("ignoreNullValues" to true),
            mapOf("ignoreNullValues" to false, "extra" to true), mapOf("ignoreNullValues" to "false")
        )) withPinModel {
            val name = "pin-policy-${metadata.values.joinToString("-")}-${metadata.values.first().javaClass.simpleName}"
            val before = withStore(name, autoIndex = false) { provider, store ->
                initialize(store)
                seedIndex(provider, "PinChild", pinName, "NOTUNIQUE", listOf(pinField), metadata)
            }
            PinChild.nonUniqueIndexedProperties = listOf(PinChild::key)
            withStore(name, autoIndex = false) { provider, store ->
                val work = observeWork(store)
                if (metadata == mapOf("ignoreNullValues" to false)) {
                    initialize(store)
                    assertEquals(listOf(pinName), work.active)
                } else {
                    assertTrue(assertFailsWith<IllegalStateException> { initialize(store) }.message.orEmpty().contains(pinName))
                    assertEquals(emptyList(), work.active)
                    work.assertNoBuild()
                }
                assertEquals(before, indexSnapshot(provider))
            }
        }
    }

    @Test
    fun explicitInheritedIndexKeepsCaseOnlyNamesDistinct() = withPinModel {
        PinChild.nonUniqueIndexedProperties = listOf(PinRoot::capitalized)
        withStore("pin-case", autoIndex = false) { provider, store ->
            initialize(store)
            val name = "PinChild_LocalEntityId"
            assertCatalog(provider, "case-only names", pinIds + name)
            provider.withSession { session ->
                val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
                assertEquals(listOf("LocalEntityId"), index.definition.properties)
            }
        }
    }

    @Test
    fun declarationOnlyBackingPreservesIndependentOmissionOnStrictReopen() {
        for (reference in listOf(PinRoot::other, PinRoot::capitalized)) withPinModel(ScalarKeys) {
            val field = if (reference == PinRoot::other) "other" else "LocalEntityId"
            val name = "PinChild_$field"
            val row = scalarValues(1, false, "Alpha")
            val expected = scalarIndexes + pinIds + "PinRoot_$pinField" + name
            val before = withStore("reopen-$field", allowLegacy = false) { provider, store ->
                initialize(store)
                provider.withSession { insertScalar(it, row, 1) }
                val metadata = if (field == "other") mapOf("ignoreNullValues" to false) else null
                seedIndex(provider, "PinChild", name, "NOTUNIQUE", listOf(field), metadata)
            }
            PinChild.nonUniqueIndexedProperties = listOf(reference)
            withStore("reopen-$field", allowLegacy = false) { provider, store ->
                val work = observeWork(store)
                initialize(store)
                assertEquals(listOf(name), work.active)
                assertCatalog(provider, "strict reopen with $name", expected)
                assertEquals(before, indexSnapshot(provider))
                assertEquals(scalarIndexes, work.builds.filter { it.startsWith("${scalarOwner}_") }.toSet())
                provider.withSession { assertScalarRows(it, listOf(row)) }
            }
        }
    }

    open class ComparisonRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ComparisonRoot>(storeContainer = PreparationNoStore)
        val rootKey by xdRequiredIntProp(dbName = "root_key", unique = true)
        val bucket by xdIntProp(dbName = "bucket_key", indexed = false)
        val incidental by xdIntProp()
    }

    open class ComparisonChild(entity: Entity) : ComparisonRoot(entity) {
        companion object : XdNaturalEntityType<ComparisonChild>(storeContainer = PreparationNoStore),
            XdInheritedScalarIndexes<ComparisonChild> {
            override val nonUniqueIndexedProperties = listOf(ComparisonRoot::bucket)
        }
        val childKey by xdRequiredIntProp(dbName = "child_key", unique = true)
    }

    class ComparisonLeaf(entity: Entity) : ComparisonChild(entity) {
        companion object : XdNaturalEntityType<ComparisonLeaf>(storeContainer = PreparationNoStore)
    }

    class ComparisonSibling(entity: Entity) : ComparisonRoot(entity) {
        companion object : XdNaturalEntityType<ComparisonSibling>(storeContainer = PreparationNoStore)
    }

    @Test
    fun declarationPlansCompareWithCommittedChildPin() = compareDeclarationPlans(false, COMPATIBLE)

    @Test
    fun declarationPlansConfirmMissingChildPin() = compareDeclarationPlans(null, CONFIRMED_MISSING)

    @Test
    fun declarationPlansRejectChildPinThatIgnoresNulls() = compareDeclarationPlans(true, INCOMPATIBLE)

    private fun compareDeclarationPlans(pinIgnoresNulls: Boolean?, pinStatus: PhysicalIndexStatus) =
        withPreparationHierarchy {
            XdModel.registerNodes(ComparisonRoot, ComparisonChild, ComparisonLeaf, ComparisonSibling)
            val nodes = XdModel.hierarchy
            val child = nodes.getValue("ComparisonChild")
            val pin = INHERITED_SCALAR_INDEXES.at(child,
                InheritedScalarBindings(nodes).resolveIndexFacts(child, ComparisonChild.nonUniqueIndexedProperties))
            val captured = XdModel.captureModelDeclarations(null, pin)
            val rootUnique = "ComparisonRoot_root_key_unique"
            val childUnique = "ComparisonChild_child_key_unique"
            val childPin = "ComparisonChild_bucket_key"
            val directory = "declaration-comparison-$pinStatus"

            fun rows(s: DatabaseSessionEmbedded) = s.activeTransaction.query("select from ComparisonRoot").use { result ->
                result.vertexStream().toList().associate { row ->
                    checkNotNull(row.getProperty<Int>("root_key")) to (row.identity to
                        listOf("child_key", "bucket_key", "incidental").map { row.getProperty<Int>(it) })
                }
            }
            val (seededCatalog, committedRows) = withStore(directory, autoIndex = false, allowLegacy = false) { provider, _ ->
                provider.withSession { s ->
                    s.withTx {
                        val root = s.schema.createVertexClass("ComparisonRoot")
                        val branch = s.schema.createClass("ComparisonChild", root)
                        s.schema.createClass("ComparisonLeaf", branch)
                        s.schema.createClass("ComparisonSibling", root)
                        root.createProperty("root_key", PropertyType.INTEGER).setMandatory(true).setNotNull(true)
                        branch.createProperty("child_key", PropertyType.INTEGER).setMandatory(true).setNotNull(true)
                        root.createProperty("bucket_key", PropertyType.INTEGER)
                        root.createProperty("incidental", PropertyType.INTEGER)
                    }
                }
                val includeNulls = mapOf("ignoreNullValues" to false)
                seedIndex(provider, "ComparisonRoot", rootUnique, "UNIQUE", listOf("root_key"), includeNulls)
                seedIndex(provider, "ComparisonChild", childUnique, "UNIQUE", listOf("child_key"), includeNulls)
                if (pinIgnoresNulls != null) seedIndex(provider, "ComparisonChild", childPin, "NOTUNIQUE",
                    listOf("bucket_key"), mapOf("ignoreNullValues" to pinIgnoresNulls))
                val catalog = indexSnapshot(provider)
                val installed = setOf(rootUnique, childUnique) + if (pinIgnoresNulls == null) emptySet() else setOf(childPin)
                assertCatalog(provider, directory, installed)
                provider.withSession { s ->
                    s.withTx {
                        for ((i, owner) in listOf("ComparisonChild", "ComparisonLeaf", "ComparisonLeaf",
                            "ComparisonSibling", "ComparisonRoot").withIndex()) {
                            s.activeTransaction.newVertex(owner).apply {
                                setProperty("root_key", i + 1)
                                if (i < 3) setProperty("child_key", 10 * (i + 1))
                                if (i != 2) setProperty("bucket_key", 7)
                                setProperty("incidental", 100 + i)
                            }
                        }
                    }
                    catalog to s.withTx(::rows)
                }
            }

            withStore(directory, autoIndex = false, allowLegacy = false) { provider, _ ->
                val autoIndex = provider.autoIndexSimpleProperties
                assertFalse(autoIndex)
                val plans = mapOf(
                    "live" to planLiveDeclarationIndexes(nodes, autoIndex, pin).lowerPhysicalIndexes(),
                    "captured" to captured.planIndexes(autoIndex).lowerPhysicalIndexes()
                )
                provider.withSession { s ->
                    s.beginReadOnly()
                    val tx = s.activeTransaction
                    val manager = s.sharedContext.indexManager
                    val rootScope = listOf("ComparisonRoot", "ComparisonChild", "ComparisonLeaf", "ComparisonSibling")
                    val childScope = listOf("ComparisonChild", "ComparisonLeaf")
                    fun verifyIndex(
                        name: String, kind: String, field: String, scope: List<String>,
                        ignoresNulls: Boolean, lookups: Map<Int?, List<Int>>
                    ) {
                        val index = checkNotNull(manager.getIndex(s, name)) { name }
                        assertEquals(scope.first(), index.definition.className, name)
                        assertEquals(listOf(field), index.definition.fieldsToIndex, name)
                        assertEquals(listOf(PropertyTypeInternal.INTEGER), index.definition.types.toList(), name)
                        assertEquals(kind, index.type, name)
                        assertEquals(ignoresNulls, index.definition.isNullValuesIgnored, name)
                        val expectedCollections = scope.flatMap { owner ->
                            s.schema.getClass(owner).collectionIds.map { checkNotNull(s.getCollectionNameById(it)) }
                        }.toSet()
                        assertEquals(expectedCollections, index.collections, name)
                        for ((key, rowKeys) in lookups) {
                            val expected = rowKeys.map { committedRows.getValue(it).first }.toSet()
                            assertEquals(expected, index.getRids(s, key).use { it.toList().toSet() }, "$name key=$key")
                        }
                    }
                    fun verifyUnchanged() {
                        assertEquals(seededCatalog, indexSnapshot(s))
                        assertEquals(committedRows, rows(s))
                        verifyIndex(rootUnique, "UNIQUE", "root_key", rootScope, false,
                            (1..5).associate { it to listOf(it) })
                        verifyIndex(childUnique, "UNIQUE", "child_key", childScope, false,
                            (1..3).associate { it * 10 to listOf(it) })
                        if (pinIgnoresNulls == null) {
                            assertNull(manager.getIndex(s, childPin))
                        } else {
                            verifyIndex(childPin, "NOTUNIQUE", "bucket_key", childScope, pinIgnoresNulls,
                                mapOf(7 to listOf(1, 2), null to if (pinIgnoresNulls) emptyList() else listOf(3)))
                        }
                    }
                    try {
                        assertEquals(listOf(listOf(10, 7, 100), listOf(20, 7, 101), listOf(30, null, 102),
                            listOf(null, 7, 103), listOf(null, 7, 104)), (1..5).map { committedRows.getValue(it).second })
                        verifyUnchanged()
                        val status = tx.status
                        val version = tx.mutationVersion
                        for ((route, plan) in plans) {
                            assertEquals(3, plan.size, route)
                            assertEquals(mapOf<String?, List<String?>>(
                                rootUnique to listOf("root_key"), childUnique to listOf("child_key"),
                                childPin to listOf("bucket_key")
                            ), plan.associate { it.name to it.keys }, route)
                            val pinPlan = plan.single { it.name == childPin }
                            assertEquals("ComparisonChild", pinPlan.backing.owner, route)
                            assertFalse(pinPlan.backing.unique, route)
                            assertEquals(ModelIndexOrigin.EXPLICIT, pinPlan.coverage.single().origin, route)
                            val results = s.comparePhysicalIndexes(plan)
                            assertEquals(plan, results.map { it.planned }, route)
                            assertEquals(mapOf<String?, PhysicalIndexStatus>(
                                rootUnique to COMPATIBLE, childUnique to COMPATIBLE, childPin to pinStatus
                            ), results.associate { it.planned.name to it.status }, "$route: $results")
                            assertSame(tx, s.activeTransaction, route)
                            assertEquals(status, tx.status, route)
                            assertEquals(version, tx.mutationVersion, route)
                            verifyUnchanged()
                        }
                    } finally {
                        s.activeTransactionOrNull?.rollback()
                    }
                }
            }
        }

    open class OptionalIndexParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalIndexParent>("IndexParent", storeContainer = PreparationNoStore)
        val code by xdIntProp()
    }

    open class OptionalIndexChild(entity: Entity) : OptionalIndexParent(entity) {
        companion object : XdNaturalEntityType<OptionalIndexChild>("IndexChild", storeContainer = PreparationNoStore) {
            override val compositeIndices = listOf(listOf(OptionalIndexChild::code))
        }
    }

    class OptionalIndexGrandchild(entity: Entity) : OptionalIndexChild(entity) {
        companion object : XdNaturalEntityType<OptionalIndexGrandchild>("IndexGrandchild", storeContainer = PreparationNoStore)
    }

    class OptionalIndexSibling(entity: Entity) : OptionalIndexParent(entity) {
        companion object : XdNaturalEntityType<OptionalIndexSibling>("IndexSibling", storeContainer = PreparationNoStore)
    }

    @Test
    fun liveInheritedOptionalScalarBuild() = verifyInheritedOptionalScalarBuild("live", false)

    @Test
    fun detachedInheritedOptionalScalarBuild() = verifyInheritedOptionalScalarBuild("detached", true)

    private fun verifyInheritedOptionalScalarBuild(route: String, detached: Boolean) {
        val parent = "IndexParent"
        val child = "IndexChild"
        val grandchild = "IndexGrandchild"
        val sibling = "IndexSibling"
        val parentIndex = "IndexParent_code"
        val childIndex = "IndexChild_code_unique"
        val names = setOf(parentIndex, childIndex)
        lateinit var plan: List<PhysicalIndexDefinition>
        lateinit var control: List<PhysicalIndexDefinition>
        withPreparationHierarchy {
            XdModel.registerNodes(OptionalIndexParent, OptionalIndexChild, OptionalIndexGrandchild, OptionalIndexSibling)
            val nodes = XdModel.hierarchy
            val keys = OptionalIndexChild.compositeIndices.single().map { it.name }.toTypedArray()
            val fact = INDEXES.at(nodes.getValue(child), ExplicitIndexFacts(keys))
            val capture = if (detached) XdModel.captureModelDeclarations(null, fact).also { nodes.clear() } else null
            fun lower(autoIndex: Boolean) = (capture?.planIndexes(autoIndex)
                ?: planLiveDeclarationIndexes(nodes, autoIndex, fact)).lowerPhysicalIndexes()
            plan = lower(true)
            control = lower(false)
        }

        val directory = "optional-inherited-$route"
        fun rows(s: DatabaseSessionEmbedded) = s.activeTransaction.query("select from $parent").use { result ->
            result.vertexStream().toList().associate { it.identity to it.getProperty<Int>("code") }
        }
        fun insert(s: DatabaseSessionEmbedded, owner: String, code: Int? = null) {
            val row = s.activeTransaction.newVertex(owner)
            if (code != null) row.setProperty("code", code)
        }

        val verify: (DatabaseSessionEmbedded) -> Unit = withStore(directory) { provider, _ ->
            provider.withSession { s ->
                s.withTx {
                    val base = s.schema.createVertexClass(parent)
                    val branch = s.schema.createClass(child, base)
                    s.schema.createClass(grandchild, branch)
                    s.schema.createClass(sibling, base)
                    base.createProperty("code", PropertyType.INTEGER)
                }
                s.withTx {
                    insert(s, child, 41)
                    insert(s, grandchild, 42)
                }
                val seeds = s.withTx(::rows)
                assertEquals(listOf(41, 42), seeds.values.filterNotNull().sorted())
                s.withTx {
                    val compared = s.comparePhysicalIndexes(plan)
                    assertEquals(mapOf<String?, PhysicalIndexStatus>(
                        parentIndex to CONFIRMED_MISSING, childIndex to CONFIRMED_MISSING
                    ), compared.associate { it.planned.name to it.status }, "$route: $compared")
                    assertEquals(listOf(CONFIRMED_MISSING), s.comparePhysicalIndexes(control).map { it.status })
                }
                assertEquals(listOf(parentIndex, childIndex), plan.map { it.name })
                assertEquals(listOf(childIndex), control.map { it.name })
                for (definition in plan + control) {
                    val branch = definition.name == childIndex
                    assertEquals(if (branch) child else parent, definition.backing.owner)
                    assertEquals(branch, definition.backing.unique)
                    assertTrue(definition.backing.includesNulls)
                    assertEquals(listOf("code"), definition.keys)
                    val field = definition.backing.fields.single()
                    assertEquals(DeclarationPropertyId(parent, "code"), field.declaration)
                    assertEquals(true, field.optional)
                }

                val before = s.withTx { indexSnapshot(s) }
                s.buildPhysicalIndexPhase(plan, names, emptySet())
                val built = s.withTx { indexSnapshot(s) }
                assertEquals(names, built.keys - before.keys)
                assertEquals(before, built - names)
                for ((owner, code) in listOf(parent to 41, sibling to 42)) {
                    s.withTx {
                        insert(s, owner)
                        insert(s, owner, code)
                    }
                }
                for ((owner, code) in listOf(child to 42, grandchild to 41)) {
                    val duplicate = assertFailsWith<RecordDuplicatedException> { s.withTx { insert(s, owner, code) } }
                    assertEquals(childIndex, duplicate.indexName)
                    assertEquals(code, duplicate.key)
                }
                val committed = s.withTx(::rows)
                assertEquals(mapOf<Int?, Int>(null to 2, 41 to 2, 42 to 2), committed.values.groupingBy { it }.eachCount())
                assertEquals(seeds, committed.filterKeys { it in seeds })

                fun checkContents(s: DatabaseSessionEmbedded) {
                    s.verifyPhysicalIndexPhase(plan, names)
                    s.withTx {
                        assertEquals(committed, rows(s))
                        assertEquals(built, indexSnapshot(s))
                        assertEquals(listOf(COMPATIBLE, COMPATIBLE), s.comparePhysicalIndexes(plan).map { it.status })
                        val scopes = mapOf(parentIndex to listOf(parent, child, grandchild, sibling),
                            childIndex to listOf(child, grandchild))
                        for ((name, scope) in scopes) {
                            val index = checkNotNull(s.sharedContext.indexManager.getIndex(s, name))
                            val expected = if (name == parentIndex) committed else seeds
                            assertEquals(scope.flatMap { owner ->
                                s.schema.getClass(owner).collectionIds.map { checkNotNull(s.getCollectionNameById(it)) }
                            }.toSet(), index.collections, name)
                            for (key in listOf(null, 41, 42, 99)) {
                                val ids = expected.filterValues { it == key }.keys
                                val found = index.getRids(s, key).use { it.toList() }
                                assertEquals(ids.size, found.size, "$name key=$key")
                                assertEquals(ids, found.toSet(), "$name key=$key")
                            }
                        }
                    }
                }
                checkContents(s)
                ::checkContents
            }
        }
        withStore(directory) { provider, _ -> provider.withSession { verify(it) } }
    }

    @Test
    fun livePopulatedDeclarationBuild() = verifyPopulatedDeclarationBuild("live", false, true)

    @Test
    fun liveDescendantOnlyDeclarationBuild() = verifyPopulatedDeclarationBuild("live", false, false)

    @Test
    fun detachedPopulatedDeclarationBuild() = verifyPopulatedDeclarationBuild("detached", true, true)

    @Test
    fun detachedDescendantOnlyDeclarationBuild() = verifyPopulatedDeclarationBuild("detached", true, false)

    private fun verifyPopulatedDeclarationBuild(route: String, detached: Boolean, ownerRows: Boolean) {
        val directory = "declaration-build-$route-ownerRows-$ownerRows"
        val root = "ComparisonRoot"
        val child = "ComparisonChild"
        val leaf = "ComparisonLeaf"
        val sibling = "ComparisonSibling"
        val rootUnique = "ComparisonRoot_root_key_unique"
        val childUnique = "ComparisonChild_child_key_unique"
        val childPin = "ComparisonChild_bucket_key"
        val childScope = listOf(child, leaf)
        val owners = mapOf(1 to child, 2 to leaf, 3 to leaf, 4 to sibling, 5 to root, 6 to sibling)
            .filterKeys { ownerRows || it != 1 }
        val buckets = mapOf(1 to 7, 2 to 7, 3 to null, 4 to 7, 5 to 7, 6 to null)
        val duplicateKeys = mapOf(1 to 10, 2 to 20, 3 to 20)
        fun rows(s: DatabaseSessionEmbedded) = s.activeTransaction.query("select from ComparisonRoot").use { result ->
            result.vertexStream().toList().associate { row ->
                checkNotNull(row.getProperty<Int>("root_key")) to
                    (row.identity to listOf(row.getProperty<Int>("child_key"), row.getProperty<Int>("bucket_key")))
            }
        }

        val defaultFallback = YTDBDatabaseParams.builder().build().allowNonTransactionalIndexFallback
        assertTrue(defaultFallback)
        val (plan, before, committed) = withStore(directory, autoIndex = false, allowLegacy = defaultFallback) { provider, _ ->
            val autoIndex = provider.autoIndexSimpleProperties
            assertFalse(autoIndex)
            lateinit var plan: List<PhysicalIndexDefinition>
            withPreparationHierarchy {
                XdModel.registerNodes(ComparisonRoot, ComparisonChild, ComparisonLeaf, ComparisonSibling)
                val nodes = XdModel.hierarchy
                val node = nodes.getValue(child)
                val pin = INHERITED_SCALAR_INDEXES.at(node,
                    InheritedScalarBindings(nodes).resolveIndexFacts(node, ComparisonChild.nonUniqueIndexedProperties))
                val modelPlan = if (detached) XdModel.captureModelDeclarations(null, pin).planIndexes(autoIndex)
                    else planLiveDeclarationIndexes(nodes, autoIndex, pin)
                // Attempt the pin first so the unique failure tests a surviving phase build.
                plan = modelPlan.lowerPhysicalIndexes().sortedBy { it.name != childPin }
            }
            provider.withSession { s ->
                s.withTx {
                    val base = s.schema.createVertexClass(root)
                    val branch = s.schema.createClass(child, base)
                    s.schema.createClass(leaf, branch)
                    s.schema.createClass(sibling, base)
                    base.createProperty("root_key", PropertyType.INTEGER).setMandatory(true).setNotNull(true)
                    base.createProperty("bucket_key", PropertyType.INTEGER)
                    branch.createProperty("child_key", PropertyType.INTEGER).setMandatory(true).setNotNull(true)
                }
            }
            val catalog = seedIndex(provider, root, rootUnique, "UNIQUE", listOf("root_key"),
                mapOf("ignoreNullValues" to false))
            val committed = provider.withSession { s ->
                s.withTx {
                    for ((key, owner) in owners) {
                        s.activeTransaction.newVertex(owner).apply {
                            setProperty("root_key", key)
                            duplicateKeys[key]?.let { setProperty("child_key", it) }
                            buckets[key]?.let { setProperty("bucket_key", it) }
                        }
                    }
                }
                s.withTx(::rows)
            }
            Triple(plan, catalog, committed)
        }
        assertEquals(3, plan.size)
        assertEquals(mapOf<String?, List<String?>>(
            rootUnique to listOf("root_key"), childUnique to listOf("child_key"), childPin to listOf("bucket_key")
        ), plan.associate { it.name to it.keys })
        val pin = plan.single { it.name == childPin }
        val requiredUnique = plan.single { it.name == childUnique }
        assertEquals(child, pin.backing.owner)
        assertFalse(pin.backing.unique)
        assertEquals(ModelIndexOrigin.EXPLICIT, pin.coverage.single().origin)
        assertEquals(child, requiredUnique.backing.owner)
        assertTrue(requiredUnique.backing.unique)

        val names = plan.mapTo(linkedSetOf()) { checkNotNull(it.name) }
        fun verify(provider: YTDBDatabaseProvider, installed: Set<String>, corrected: Boolean = false) =
            provider.withSession { s ->
                s.verifyPhysicalIndexPhase(plan, installed + rootUnique)
                assertFalse(provider.autoIndexSimpleProperties)
                assertFalse(s.storage.contextConfiguration.getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT))
                s.withTx {
                    assertEquals(before.keys + installed, s.schema.indexes.toSet())
                    val keys = if (corrected) duplicateKeys + (3 to 30) else duplicateKeys
                    assertEquals(owners.keys, committed.keys)
                    assertEquals(owners.keys.associateWith { key ->
                        committed.getValue(key).first to listOf(keys[key], buckets[key])
                    }, rows(s))
                    for (owner in listOf(root, child, leaf, sibling)) {
                        val count = owners.values.count { it == owner }.toLong()
                        assertEquals(count, s.countCollectionElements(s.schema.getClass(owner).collectionIds, false), owner)
                    }
                    val comparison = s.comparePhysicalIndexes(plan)
                    assertEquals(plan, comparison.map { it.planned })
                    assertEquals(mapOf<String?, PhysicalIndexStatus>(
                        rootUnique to COMPATIBLE,
                        childPin to if (childPin in installed) COMPATIBLE else CONFIRMED_MISSING,
                        childUnique to if (childUnique in installed) COMPATIBLE else CONFIRMED_MISSING
                    ), comparison.associate { it.planned.name to it.status }, "$directory: $comparison")
                    val manager = s.sharedContext.indexManager
                    fun index(name: String, field: String, kind: String, scope: List<String>, lookups: Map<Int?, List<Int>>) {
                        val index = checkNotNull(manager.getIndex(s, name)) { name }
                        assertEquals(scope.first(), index.definition.className, name)
                        assertEquals(listOf(field), index.definition.fieldsToIndex, name)
                        assertEquals(listOf(PropertyTypeInternal.INTEGER), index.definition.types.toList(), name)
                        assertEquals(kind, index.type, name)
                        assertFalse(index.definition.isNullValuesIgnored, name)
                        assertEquals(scope.flatMap { owner ->
                            s.schema.getClass(owner).collectionIds.map { checkNotNull(s.getCollectionNameById(it)) }
                        }.toSet(), index.collections, name)
                        for ((key, ids) in lookups) {
                            val expected = ids.map { committed.getValue(it).first }
                            val actual = index.getRids(s, key).use { it.toList() }
                            assertEquals(expected.size, actual.size, "$name key=$key")
                            assertEquals(expected.toSet(), actual.toSet(), "$name key=$key")
                        }
                    }
                    index(rootUnique, "root_key", "UNIQUE", listOf(root, child, leaf, sibling),
                        owners.keys.associate { (it as Int?) to listOf(it) })
                    if (childPin in installed) {
                        index(childPin, "bucket_key", "NOTUNIQUE", childScope,
                            mapOf(7 to if (ownerRows) listOf(1, 2) else listOf(2), null to listOf(3)))
                    } else assertNull(manager.getIndex(s, childPin))
                    if (childUnique in installed) {
                        index(childUnique, "child_key", "UNIQUE", childScope,
                            mapOf(10 to if (ownerRows) listOf(1) else emptyList(), 20 to listOf(2), 30 to listOf(3),
                                null to emptyList()))
                    } else assertNull(manager.getIndex(s, childUnique))
                    indexSnapshot(s).also { assertEquals(before, it - installed) }
                }
            }

        withStore(directory, autoIndex = false, allowLegacy = false) { provider, _ ->
            assertFalse(provider.allowNonTransactionalIndexFallback)
            var creationReturned = false
            val error = assertFailsWith<IndexException> {
                provider.withSession { s ->
                    val tx = s.begin()
                    try {
                        assertTrue(s.buildStartupPhysicalIndexesInTransaction(
                            plan, setOf(childPin), provider.allowNonTransactionalIndexFallback, emptySet()
                        ).isEmpty())
                        creationReturned = true
                        tx.commit()
                    } finally {
                        if (s.isTxActive) tx.rollback()
                    }
                }
            }
            assertTrue(creationReturned, "Strict creation must return before commit rejects it")
            assertTrue(error.message.orEmpty().contains("YTDB-1064") && error.message.orEmpty().contains("'$childPin'"))
            println("$directory strict commit: ${error.message}")
            assertEquals(before, verify(provider, emptySet()))
        }

        fun buildWithFallback(provider: YTDBDatabaseProvider, expectedTail: Set<String>) = provider.withSession { s ->
            val tail = s.withTx {
                s.buildStartupPhysicalIndexesInTransaction(
                    plan, names, provider.allowNonTransactionalIndexFallback, emptySet()
                )
            }
            assertEquals(expectedTail, tail)
            s.buildPhysicalIndexPhase(plan, selected = tail, requiredInstalled = names - tail)
        }

        var surviving = before
        repeat(2) { attempt ->
            withStore(directory, autoIndex = false, allowLegacy = defaultFallback) { provider, _ ->
                assertTrue(provider.allowNonTransactionalIndexFallback)
                assertEquals(surviving, verify(provider, if (attempt == 0) emptySet() else setOf(childPin)))
                val error = assertFailsWith<RecordDuplicatedException> {
                    buildWithFallback(provider, if (attempt == 0) setOf(childPin, childUnique) else setOf(childUnique))
                }
                assertEquals(childUnique, error.indexName)
                assertEquals(20, error.key)
                assertTrue(error.suppressed.isEmpty())
                val actual = verify(provider, setOf(childPin))
                if (attempt == 0) surviving = actual else assertEquals(surviving, actual)
                val pinId = actual.getValue(childPin).first
                println("$directory fallback attempt=${attempt + 1}: ${error.indexName}, key=${error.key}, pin ID=$pinId")
            }
        }
        val built = withStore(directory, autoIndex = false, allowLegacy = defaultFallback) { provider, _ ->
            assertEquals(surviving, verify(provider, setOf(childPin)))
            provider.withSession { s ->
                s.withTx { s.activeTransaction.command("update ComparisonLeaf set child_key = 30 where root_key = 3") }
            }
            buildWithFallback(provider, setOf(childUnique))
            verify(provider, setOf(childPin, childUnique), corrected = true).also {
                assertEquals(surviving, it - childUnique)
            }
        }
        withStore(directory, autoIndex = false, allowLegacy = false) { provider, _ ->
            assertEquals(built, verify(provider, setOf(childPin, childUnique), corrected = true))
            println("$directory reopened: pin ID=${built.getValue(childPin).first}, unique ID=${built.getValue(childUnique).first}")
        }
    }

    @Test
    fun sharedBackingWithFalseMetadataKeepsIndependentTarget() = withPinModel(ScalarKeys) {
        val installed = withStore("shared-false", allowLegacy = false) { provider, store ->
            interruptAfterDdl(store, provider)
            seedIndex(provider, "PinChild", pinName, "NOTUNIQUE", listOf(pinField), mapOf("ignoreNullValues" to false))
        }
        PinChild.nonUniqueIndexedProperties = listOf(PinRoot::key)
        withStore("shared-false", allowLegacy = false) { provider, store ->
            val work = observeWork(store)
            initialize(store)
            assertEquals(listOf(pinName), work.active)
            assertEquals(scalarIndexes, work.builds.filter { it.startsWith("${scalarOwner}_") }.toSet())
            assertCatalog(provider, "shared backing keeps the model target",
                scalarIndexes + pinIds + setOf("PinRoot_$pinField", pinName))
            assertEquals(installed.getValue(pinName), indexSnapshot(provider).getValue(pinName))
        }
    }

    open class CasePeerParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CasePeerParent>()
        var upper by xdNullableProp<CasePeerParent, Int>(dbName = "Key", indexed = false)
        var cross by xdNullableProp<CasePeerParent, Int>(dbName = "b_Key", indexed = false)
        var backing by xdNullableProp<CasePeerParent, Int>(dbName = "b_Key_Unique", indexed = false)
        var suffix by xdNullableProp<CasePeerParent, Int>(dbName = "Unique", indexed = false)
    }

    class CasePeerChild(entity: Entity) : CasePeerParent(entity) {
        companion object : XdNaturalEntityType<CasePeerChild>("Child"), XdInheritedScalarIndexes<CasePeerChild> {
            override val nonUniqueIndexedProperties = listOf(CasePeerParent::upper)
        }
        var key by xdRequiredIntProp(unique = true)
    }

    class CrossPeer(entity: Entity) : CasePeerParent(entity) {
        companion object : XdNaturalEntityType<CrossPeer>("A"), XdInheritedScalarIndexes<CrossPeer> {
            override val nonUniqueIndexedProperties = listOf(CasePeerParent::cross, CasePeerParent::backing)
        }
    }

    class CrossOrdinary(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CrossOrdinary>("A_B")
        var key by xdRequiredIntProp(unique = true)
    }

    class LeafPeer(entity: Entity) : CasePeerParent(entity) {
        companion object : XdNaturalEntityType<LeafPeer>("RefillChild_k"), XdInheritedScalarIndexes<LeafPeer> {
            override val nonUniqueIndexedProperties = listOf(CasePeerParent::suffix)
        }
    }

    class ParentPeer(entity: Entity) : CasePeerParent(entity) {
        companion object : XdNaturalEntityType<ParentPeer>("RefillRoot_k"), XdInheritedScalarIndexes<ParentPeer> {
            override val nonUniqueIndexedProperties = listOf(CasePeerParent::suffix)
        }
    }

    @Test
    fun declarationOnlyCasePeersPreserveStrictPopulatedReopen() {
        withModel(CasePeerParent, CasePeerChild, controls = emptyList()) {
            assertStrictPeerReopen("Child", "key", mapOf("Child_Key" to ("Child" to "Key")), setOf("Child_key"))
        }
        withModel(CasePeerParent, CrossPeer, CrossOrdinary, controls = emptyList()) {
            assertStrictPeerReopen("A_B", "key", mapOf("A_b_Key" to ("A" to "b_Key"),
                "A_b_Key_Unique" to ("A" to "b_Key_Unique")), setOf("A_B_key"))
        }
    }

    @Test
    fun inheritedOmissionIgnoresVerifiedLeafAndParentCasePeers() = withModel(CasePeerParent, LeafPeer, ParentPeer) {
        assertStrictPeerReopen(root, "k", mapOf(
            "${child}_k_Unique" to ("${child}_k" to "Unique"),
            "${root}_k_Unique" to ("${root}_k" to "Unique")
        ), full - reduced, seedPeers = true)
    }

    private fun assertStrictPeerReopen(
        owner: String, field: String, peers: Map<String, Pair<String, String>>, omitted: Set<String>,
        seedPeers: Boolean = false
    ) {
        val unique = "${owner}_${field}_unique"
        val expected = XdModel.hierarchy.keys.map { "${it}_localEntityId" }.toSet() + peers.keys + unique
        val dir = "strict-peer-$owner"
        fun inspect(provider: YTDBDatabaseProvider, populated: Boolean) = provider.withSession { session ->
            val manager = session.sharedContext.indexManager
            for ((name, binding) in peers + (unique to (owner to field))) {
                val (indexOwner, key) = binding
                val index = checkNotNull(manager.getIndex(session, name))
                assertEquals(indexOwner, index.definition.className)
                assertEquals(listOf(key), index.definition.properties)
                assertEquals(PropertyTypeInternal.INTEGER, index.definition.types.single())
                assertEquals(if (name == unique) "UNIQUE" else "NOTUNIQUE", index.type)
                assertEquals(session.schema.getClass(indexOwner).polymorphicCollectionIds
                    .map { session.getCollectionNameById(it) }.toSet(), index.collections)
            }
            if (populated) session.withTx {
                val row = it.activeTransaction.query("select from $owner").use { result ->
                    result.vertexStream().map { vertex -> vertex.getProperty<Int>(field) to vertex.identity }.toList().single()
                }
                assertEquals(42, row.first)
                val backing = checkNotNull(manager.getIndex(it, unique))
                assertEquals(listOf(row.second), backing.getRids(it, 42).use { ids -> ids.toList() })
            }
            indexSnapshot(session)
        }
        if (seedPeers) withStore(dir, allowLegacy = false) { provider, store ->
            interruptAfterDdl(store, provider)
            for ((name, binding) in peers) seedIndex(provider, binding.first, name, "NOTUNIQUE", listOf(binding.second))
            provider.withSession { assertFoldedCatalogWork(it, peers.keys.first()) }
        }
        var before: Map<String, Pair<Int, List<String>>>? = null
        for (reopen in listOf(false, true)) withStore(dir, allowLegacy = false) { provider, store ->
            val work = observeWork(store)
            initialize(store)
            assertEquals(peers.keys, work.active.toSet())
            assertTrue(unique in work.builds)
            assertTrue(work.builds.none { it in omitted })
            assertCatalog(provider, dir, expected)
            val snapshot = inspect(provider, reopen)
            if (reopen) assertEquals(before, snapshot) else {
                before = snapshot
                provider.withSession { insertScalar(it, mapOf(field to 42), 1, owner) }
            }
        }
    }

    private fun assertFoldedCatalogWork(session: DatabaseSessionEmbedded, exact: String) {
        val installed = checkNotNull(session.sharedContext.indexManager.getIndex(session, exact))
        for (size in listOf(1, 32)) for (probes in listOf(1, 64)) {
            var loads = 0
            var names = 0
            val check = StartupIndexOmissionCheck().apply { recordInstalledDeclaration(exact) }
            val entries = List(size) { i ->
                object : Index by installed {
                    override fun getName(): String {
                        names++
                        return if (i == 0) exact else exact.lowercase()
                    }
                }
            }
            val batch = StartupIndexBatch(session, check) { loads++; entries }
            assertEquals(0, loads)
            repeat(probes) {
                assertEquals(if (size == 1) null else size - 1, batch.catalogByName[exact.lowercase()]?.size)
            }
            assertEquals(1, loads)
            assertEquals(size, names)
        }
    }

    private class CustomCollate : DefaultCollate() {
        override fun equals(other: Any?) = other is CustomCollate
        override fun hashCode() = 1
    }

    @Test
    fun explicitFactoryTypeAndCollationEvidence() = withPinModel(ScalarKeys) {
        PinChild.nonUniqueIndexedProperties = listOf(PinRoot::key)
        withStore("collation-evidence", allowLegacy = false) { provider, store ->
            interruptAfterDdl(store, provider)
            val model = store.modelMetaData as YTDBModelMetaData
            val entities = model.entitiesMetaData
            val redundant = DeferredIndex(scalarOwner, setOf("intKey"), unique = false)
            provider.withSession { session ->
                val original = session.withTx {
                    it.applySchema(entities, indexForEverySimpleProperty = true)
                }
                session.withTx {
                    fun bind(type: PropertyTypeInternal) = it.validateInstalledStartupIndexes(
                        original.indices, emptyList(), explicitIndexes = original.explicitIndexes
                    ) { request, provided ->
                        assertEquals(PropertyTypeInternal.INTEGER, checkNotNull(provided).types.single())
                        PropertyIndexDefinition(request.ownerVertexName, pinField, type)
                    }
                    assertEquals(pinName, bind(PropertyTypeInternal.INTEGER).single().request.indexName)
                    assertTrue(assertFailsWith<IllegalStateException> { bind(PropertyTypeInternal.LINK) }
                        .message.orEmpty().contains("Cannot bind explicit index '$pinName'"))
                }
                // Apply the original requests on empty classes before checking installed collation.
                val withoutRedundant = original.indices + (scalarOwner to (original.indices.getValue(scalarOwner) - redundant))
                session.withTx { it.applyIndices(withoutRedundant) }
                val installed = checkNotNull(session.sharedContext.indexManager.getIndex(session, pinName))
                assertTrue(installed.metadata.isNullOrEmpty())
                val shared = CustomCollate()
                val actual = checkNotNull(installed.definition)
                val saved = actual.collate
                try {
                    actual.collate = shared
                    for (candidate in listOf(shared, CustomCollate())) session.withTx {
                        val check = StartupIndexOmissionCheck()
                        it.validateInstalledStartupIndexes(
                            original.indices, emptyList(), check, original.explicitIndexes, original.declarationOnlyNames
                        ) { _, definition -> checkNotNull(definition).apply { collate = candidate } }
                        val uncertain = candidate !== shared
                        assertEquals(uncertain, check.uncertain)
                    }
                } finally {
                    actual.collate = saved
                }
            }
        }
    }

    @Test
    fun explicitInheritedIndexPopulatedBuildRoutes() = withPinModel {
        val before = withStore("pin-populated", autoIndex = false) { provider, store ->
            initialize(store)
            seedPinRows(provider)
            assertCatalog(provider, "before adding pin", pinIds)
            indexSnapshot(provider)
        }
        PinChild.nonUniqueIndexedProperties = listOf(PinRoot::key)
        withStore("pin-populated", autoIndex = false, allowLegacy = false) { provider, store ->
            val error = assertFailsWith<IndexException> { initialize(store) }
            assertTrue(error.message.orEmpty().contains("YTDB-1064") && error.message.orEmpty().contains("'$pinName'"))
            assertEquals(before, indexSnapshot(provider))
        }
        val built = withStore("pin-populated", autoIndex = false) { provider, store ->
            initialize(store)
            assertCatalog(provider, "after fallback", pinIds + pinName)
            assertPinRows(provider)
            indexSnapshot(provider).also { assertEquals(before, it - pinName) }
        }
        withStore("pin-populated", autoIndex = false, allowLegacy = false) { provider, store ->
            initialize(store)
            assertEquals(built, indexSnapshot(provider))
            assertPinRows(provider)
        }
    }

    @Test
    fun explicitInheritedIndexRejectsInvalidBindingsAndInstalledConflict() = withPinModel {
        val quotedName = "PinChild_`other`"
        for ((reference, message) in listOf<Pair<KProperty1<in PinChild, *>, String>>(
            PinChild::a to "expected an unambiguous inherited scalar",
            PinRoot::quoted to "Cannot bind explicit index '$quotedName'",
            PinRoot::ridAlias to "Cannot bind explicit index 'PinChild_@rid'"
        )) withStore("invalid-${reference.name}", autoIndex = false) { provider, store ->
            PinChild.nonUniqueIndexedProperties = listOf(reference)
            val work = observeWork(store)
            assertTrue(assertFailsWith<RuntimeException> { initialize(store) }.message.orEmpty().contains(message))
            work.assertNoBuild()
            assertTrue(work.active.isEmpty())
            if (reference == PinRoot::ridAlias) provider.withSession { session ->
                val field = session.schema.getClass("PinChild").getProperty("@rid")
                assertEquals("PinRoot", field.ownerClass.name)
                assertEquals(PropertyType.INTEGER, field.type)
            }
            assertCatalog(provider, "invalid declaration", emptySet())
        }
        val installedCases = mapOf<String, KProperty1<in PinChild, *>>(
            quotedName to PinRoot::quoted, pinName to PinRoot::key, "PinChild_LocalEntityId" to PinRoot::capitalized
        )
        for ((name, reference) in installedCases) {
            PinChild.nonUniqueIndexedProperties = emptyList()
            val seed = withStore("wrong-${reference.name}", autoIndex = false) { provider, store ->
                initialize(store)
                seedIndex(provider, "PinChild", name, "NOTUNIQUE", listOf("other"))
            }
            PinChild.nonUniqueIndexedProperties = listOf(reference)
            withStore("wrong-${reference.name}", autoIndex = false) { provider, store ->
                val work = observeWork(store)
                val field = if (name == pinName) pinField else "LocalEntityId"
                if (name != quotedName) assertStartupConflict(name, "fields requested [$field], installed [other]") {
                    initialize(store)
                } else assertTrue(assertFailsWith<IllegalStateException> { initialize(store) }
                    .message.orEmpty().contains("Cannot bind explicit index '$name'"))
                work.assertNoBuild()
                assertEquals(seed, indexSnapshot(provider))
            }
        }
    }

    @Test
    fun explicitInheritedIndexRejectsPlannedCollisionBeforeBuilds() {
        for (populated in listOf(false, true)) withPinModel {
            val directory = "pin-collision-$populated"
            val before = withStore(directory, autoIndex = false) { provider, store ->
                if (populated) {
                    initialize(store)
                    seedPinRows(provider)
                }
                indexSnapshot(provider)
            }
            PinChild.nonUniqueIndexedProperties = listOf(PinRoot::key)
            PinChild.collide = true
            withStore(directory) { provider, store ->
                val work = observeWork(store)
                assertEquals("Conflicting planned index requests for '$pinName'",
                    assertFailsWith<IllegalStateException> { initialize(store) }.message)
                work.assertNoBuild()
                assertEquals(before, indexSnapshot(provider))
            }
        }
    }

    open class LateRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LateRoot>()
        var endpoint by xdNullableProp<LateRoot, Int>(dbName = "link_in_out_unique", indexed = true)
        var pair by xdNullableProp<LateRoot, Int>(dbName = "out_a_link_out_b_link_unique", indexed = false)
    }

    class LateChild(entity: Entity) : LateRoot(entity) {
        companion object : XdNaturalEntityType<LateChild>("Back"), XdInheritedScalarIndexes<LateChild> {
            override val nonUniqueIndexedProperties = listOf<KProperty1<in LateChild, *>>(LateChild::endpoint, LateRoot::pair)
        }
    }

    class AmbiguousPin(entity: Entity) : PinRoot(entity) {
        companion object : XdNaturalEntityType<AmbiguousPin>(), XdInheritedScalarIndexes<AmbiguousPin> {
            override val nonUniqueIndexedProperties = listOf(PinRoot::key)
        }
        var alias by xdNullableProp<AmbiguousPin, Int>(dbName = "a_b_unique", indexed = false)
    }

    class OverriddenPin(entity: Entity) : PinRoot(entity) {
        companion object : XdNaturalEntityType<OverriddenPin>(), XdInheritedScalarIndexes<OverriddenPin> {
            override val nonUniqueIndexedProperties = listOf(PinRoot::key)
        }
        override var key: Int?
            get() = null
            set(value) { super.key = value }
    }

    @Test
    fun explicitInheritanceRejectsAliasAmbiguityAndOverriddenGetter() {
        for (child in listOf(AmbiguousPin, OverriddenPin)) withModel(child, controls = emptyList()) {
            withStore("binding-${child.entityType}", autoIndex = false) { provider, store ->
                val work = observeWork(store)
                assertTrue(assertFailsWith<IllegalArgumentException> { initialize(store) }
                    .message.orEmpty().contains("expected an unambiguous inherited scalar"))
                work.assertNoBuild()
                assertCatalog(provider, child.entityType, emptySet())
            }
        }
    }

    @Test
    fun inheritedBindingSharesAncestorAndColdReferenceWork() = withPinModel {
        val nodes = XdModel.hierarchy.toMap()
        val work = InheritedScalarBindings.Work()
        val bindings = InheritedScalarBindings(nodes, work)
        val cold = listOf<KProperty1<in PinChild, *>>(PinChild::key, PinChild::key, PinRoot::key, PinRoot::key)
        val child = nodes.getValue("PinChild")
        val declaration = InheritedScalarDeclaration(pinField, "PinRoot", "Integer")
        assertEquals(listOf(declaration), bindings.resolve(child, cold))
        assertEquals(2, work.enclosingClassResolutions)
        assertEquals(1, work.getterSearches)
        val initial = Triple(work.modeledVisits, work.reflectedMembers, work.coldReferences)
        assertEquals(2, initial.third)
        assertEquals(listOf(declaration), bindings.resolve(child, cold))
        assertEquals(initial, Triple(work.modeledVisits, work.reflectedMembers, work.coldReferences))
        assertEquals(2, work.enclosingClassResolutions)
        assertEquals(1, work.getterSearches)
        for ((i, name) in listOf("PinGrandchild", "PinSibling").withIndex()) {
            val node = nodes.getValue(name)
            val visits = work.modeledVisits
            val members = work.reflectedMembers
            assertEquals(listOf(declaration), bindings.resolve(node, listOf(PinRoot::key)))
            assertEquals(visits + 2, work.modeledVisits)
            assertEquals(members + node.entityType.javaClass.enclosingClass.declaredMethods.size, work.reflectedMembers)
            assertEquals(2, work.coldReferences)
            assertEquals(3 + i, work.enclosingClassResolutions)
            assertEquals(2 + i, work.getterSearches)
        }
        assertFailsWith<IllegalArgumentException> {
            bindings.resolve(nodes.getValue("PinSibling"), listOf(PinChild::key))
        }
    }

    private val endpointIndex = "Back_link_in_out_unique"
    private val compositeIndex = "Back_out_a_link_out_b_link_unique"

    private fun withLateModel(block: () -> Unit) = withModel(LateChild, controls = emptyList(), block = block)

    private fun YTDBModelMetaData.link(name: String, opposite: String? = null, type: AssociationType? = null) =
        addAssociation(
            "Back", "Back", type ?: if (opposite == null) AssociationType.Directed else AssociationType.Undirected,
            name, AssociationEndCardinality._0_n, false, false, false, false,
            opposite, AssociationEndCardinality._0_n, false, false, false, false
        )

    private fun YTDBModelMetaData.composite(vararg links: String) {
        val metadata = getEntityMetaData("Back") as EntityMetaDataImpl
        metadata.ownIndexes = setOf(IndexImpl().apply {
            ownerEntityType = "Back"
            fields = links.map { link -> IndexFieldImpl().apply { name = link; isProperty = false } }
        })
    }

    private fun lateState(provider: YTDBDatabaseProvider) = provider.withSession { session ->
        session.schema.classes.associate { it.name to it.properties.map { prop -> prop.name }.toSet() } to indexSnapshot(session)
    }

    private fun expectAssociationConflict(name: String, block: () -> Unit) =
        assertEquals("Association index '$name' requests UNIQUE but active explicit backing is NOTUNIQUE",
            assertFailsWith<IllegalStateException>(block = block).message)

    @Test
    fun rejectsDirectedAndWholeBatchBeforeBuild() = withLateModel {
        for (legacy in listOf(false, true)) for (batch in listOf("directed", "batch", "body")) {
            withStore("late-$legacy-$batch", autoIndex = batch == "directed", allowLegacy = legacy) { provider, store ->
                initialize(store)
                val model = store.modelMetaData as YTDBModelMetaData
                if (batch == "directed") model.composite("Back", "missing") else model.composite("extra")
                val before = lateState(provider)
                val work = observeWork(store)
                when (batch) {
                    "directed" -> expectAssociationConflict(endpointIndex) { model.link("Back") }
                    "batch" -> expectAssociationConflict(endpointIndex) {
                        model.batchAssociations { model.link("extra"); model.link("Back") }
                    }
                    else -> {
                        val body = IllegalArgumentException("batch body")
                        val actual = assertFailsWith<IllegalArgumentException> {
                            model.batchAssociations { model.link("extra"); model.link("Back"); throw body }
                        }
                        assertTrue(body === actual)
                        assertTrue(actual.suppressed.single().message.orEmpty().contains(endpointIndex))
                    }
                }
                assertEquals(endpointIndex to true, work.lookups.single { it.second })
                work.assertNoBuild()
                assertEquals(before, lateState(provider))
            }
        }
    }

    @Test
    fun onlyCommittedFirstEndSurvivesTargetOnlyConflicts() = withLateModel {
        for (legacy in listOf(false, true)) for (composite in listOf(false, true)) {
            withStore("target-$legacy-$composite", autoIndex = false, allowLegacy = legacy) { provider, store ->
                initialize(store)
                val model = store.modelMetaData as YTDBModelMetaData
                val edge = if (composite) provider.withSession { session ->
                    model.getOrCreateEdgeClass(session, "a", "Back", "Back")
                    val (source, target, added) = session.withTx {
                        val from = it.activeTransaction.newVertex("Back").apply { setProperty("localEntityId", 1L) }
                        val to = it.activeTransaction.newVertex("Back").apply { setProperty("localEntityId", 2L) }
                        Triple(from, to, from.addEdge(to, "a_link"))
                    }
                    val stock = indexSnapshot(session).getValue("a_link_in_out_unique")
                    model.composite("a", "b")
                    Triple(source.identity, target.identity, added.identity) to stock
                } else null
                val beforeConflict = indexSnapshot(provider)
                val work = observeWork(store)
                val rejected = if (composite) "b" else "Back"
                val hit = if (composite) compositeIndex else endpointIndex
                expectAssociationConflict(hit) {
                    model.link("a", rejected, if (composite) AssociationType.Undirected else AssociationType.Aggregation)
                }
                assertEquals(hit to true, work.lookups.single { it.second })
                val stockName = "a_link_in_out_unique"
                if (edge == null) assertEquals(listOf(stockName), work.builds)
                else assertTrue(work.builds.all { it == stockName })
                val (schema, catalog) = lateState(provider)
                assertTrue("a_link" in schema)
                assertFalse("${rejected}_link" in schema)
                assertEquals(beforeConflict - stockName, catalog - stockName)
                assertTrue(stockName in catalog)
                val fields = schema.getValue("Back")
                assertTrue("out_a_link" in fields && "in_a_link" in fields)
                assertFalse("out_${rejected}_link" in fields || "in_${rejected}_link" in fields)
                assertFalse(fields.any { it.endsWith("_targetEntityId") })
                if (edge != null) provider.withSession { session ->
                    val (identity, originalStock) = edge
                    val (source, target, rid) = identity
                    assertEquals(originalStock, catalog.getValue(stockName))
                    session.withTx {
                        val from = it.activeTransaction.loadVertex(source) as VertexEntityImpl
                        val to = it.activeTransaction.loadVertex(target) as VertexEntityImpl
                        val forward = checkNotNull(from.bag("out_a_link")).iterator().asSequence().single()
                        val incoming = checkNotNull(to.bag("in_a_link")).iterator().asSequence().single()
                        assertEquals(rid to target, forward.primaryRid() to forward.secondaryRid())
                        assertEquals(rid to source, incoming.primaryRid() to incoming.secondaryRid())
                        assertEquals(rid, it.activeTransaction.loadEdge(rid).identity)
                        assertNativeEntries(it, "a_link", stockName, listOf("in", "out"), mapOf(CompositeKey(target, source) to rid))
                    }
                }
            }
        }
    }

    @Test
    fun laterThreadReusesBackingAcrossPermittedAndRejectedApplications() {
        for (legacy in listOf(false, true)) {
            withLateWorker(legacy) { provider, store, work, before ->
                val model = store.modelMetaData as YTDBModelMetaData
                model.composite("a", "b", "missing")
                for (i in 1..4) model.link("miss$i")
                model.batchAssociations { model.link("mixed"); model.link("a", "b") }
                model.composite("d", "c")
                model.link("c", "d")
                expectAssociationConflict(endpointIndex) { model.link("Back") }
                model.link("BACK")
                assertEquals(12, work.lookups.size)
                assertEquals(listOf(endpointIndex to true), work.lookups.filter { it.second })
                assertEquals(2, work.active.size)
                val (schema, catalog) = lateState(provider)
                assertFalse("Back_link" in schema)
                assertTrue(listOf("BACK_link_in_out_unique", "mixed_link_in_out_unique",
                    "a_link_in_out_unique", "b_link_in_out_unique",
                    "Back_out_c_link_out_d_link_unique").all { it in catalog })
                assertEquals(before.getValue(compositeIndex), catalog.getValue(compositeIndex))
                provider.withSession { session ->
                    val rows = session.withTx {
                        val entities = List(3) { n ->
                            it.activeTransaction.newVertex("Back").apply { setProperty("localEntityId", n.toLong()) }
                        }
                        for ((n, source) in entities.withIndex()) {
                            val target = entities[(n + 1) % entities.size]
                            source.addEdge(target, "c_link")
                            target.addEdge(source, "d_link")
                        }
                        entities
                    }.map { it.identity }
                    session.withTx {
                        val expected = rows.withIndex().associate { (n, source) ->
                            CompositeKey(rows[(n + rows.lastIndex) % rows.size], rows[(n + 1) % rows.size]) to source
                        }
                        assertNativeEntries(it, "Back", "Back_out_c_link_out_d_link_unique",
                            listOf("out_d_link by value", "out_c_link by value"), expected)
                    }
                }
            }
        }
    }

    private fun assertNativeEntries(
        session: DatabaseSessionEmbedded, owner: String, name: String, fields: List<String>, expected: Map<CompositeKey, RID>,
    ) {
        val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
        assertEquals(owner, index.definition.className, name)
        assertEquals(fields, index.definition.fieldsToIndex, name)
        val rows = index.stream(session).use { it.map { entry -> entry.first to entry.second }.toList() }
        assertEquals(expected.size, rows.size, name)
        assertEquals(expected.map { (key, rid) -> key to rid }.toSet(), rows.toSet(), name)
        for ((key, rid) in expected) {
            assertEquals(listOf(rid), index.getRids(session, key).use { it.toList() }, "$name key=$key")
        }
    }

    private fun withLateWorker(
        legacy: Boolean,
        callbacks: (YTDBDatabaseProvider, TransientEntityStoreImpl, SchemaWork, Map<String, Pair<Int, List<String>>>) -> Unit
    ) {
        val dir = Files.createTempDirectory("dnq-late-index-").toFile()
        var owned: OpenStore? = null
        fun clean(fixture: OpenStore?) {
            try {
                fixture?.close()
            } finally {
                dir.deleteRecursively()
            }
        }
        val worker = try {
            val name = "late-reopen-$legacy"
            val (work, before) = withModel(LateChild, controls = emptyList()) {
                val snapshot = withStore(name, false, legacy, dir) { provider, store ->
                    initialize(store)
                    indexSnapshot(provider)
                }
                val (provider, store) = openStore(dir, name, false, legacy).also { owned = it }
                val work = observeWork(store)
                initialize(store)
                assertEquals(setOf(endpointIndex, compositeIndex), work.active.toSet())
                assertEquals(snapshot, indexSnapshot(provider))
                work to snapshot
            }
            val fixture = checkNotNull(owned)
            LateWorker {
                try {
                    callbacks(fixture.provider, fixture.store, work, before)
                } finally {
                    clean(fixture)
                }
            }.start()
        } catch (e: Throwable) {
            runCatching { clean(owned) }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
        worker.await(30, TimeUnit.SECONDS)
    }

    private class LateWorker(action: () -> Unit) {
        private val task = FutureTask({ action() }, Unit)
        private val thread = Thread(task, "late-index-application").apply { isDaemon = true }

        fun start() = apply { thread.start() }

        fun await(time: Long, unit: TimeUnit) {
            try {
                task.get(time, unit)
            } catch (e: TimeoutException) {
                thread.interrupt()
                throw e
            } catch (e: InterruptedException) {
                thread.interrupt()
                Thread.currentThread().interrupt()
                throw e
            }
        }
    }

    @Test
    fun lateWorkerTimesOutBeforeCleaningUpMonitorBlockedWork() {
        val monitor = Any()
        val entered = CountDownLatch(1)
        val cleanups = AtomicInteger()
        val worker = synchronized(monitor) {
            LateWorker {
                try {
                    entered.countDown()
                    synchronized(monitor) { }
                } finally {
                    cleanups.incrementAndGet()
                }
            }.start().also {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertFailsWith<TimeoutException> { it.await(10, TimeUnit.MILLISECONDS) }
                assertEquals(0, cleanups.get())
            }
        }
        worker.await(5, TimeUnit.SECONDS)
        assertEquals(1, cleanups.get())
    }

    @Test
    fun associationGuardProbesWithoutTraversingBacking() = withLateModel {
        withStore("guard-work", autoIndex = false) { _, store ->
            val model = store.modelMetaData as YTDBModelMetaData
            val miss = DeferredIndex("extra_link", setOf("in", "out"), true)
            val hit = DeferredIndex("Back_link", setOf("in", "out"), true)
            assertEquals(endpointIndex, hit.indexName)
            val requests = SchemaApplicationResult(linkedMapOf(
                miss.ownerVertexName to setOf(miss), hit.ownerVertexName to setOf(hit)
            ))
            for (size in listOf(0, 1, 128)) {
                val names = if (size == 0) emptySet() else (1 until size).map { "untouched$it" }.toSet() + endpointIndex
                val probes = mutableListOf<String>()
                val backing = object : Set<String> by names {
                    override fun contains(element: String): Boolean {
                        probes += element
                        return element in names
                    }
                    override fun iterator(): Iterator<String> = error("Association guard traversed the proof set")
                }
                if (size == 0) model.checkAssociationIndexes(requests, backing)
                else expectAssociationConflict(endpointIndex) { model.checkAssociationIndexes(requests, backing) }
                assertEquals(if (size == 0) emptyList() else listOf(miss.indexName, hit.indexName), probes)
            }
        }
    }

    @Test
    fun skippedOrFailedApplicationDoesNotPublishOrReuseBacking() = withLateModel {
        for (mode in listOf("skip", "fail", "drop")) {
            val skip = mode == "skip"
            withStore("late-no-proof-$mode", autoIndex = false) { provider, store ->
                initialize(store)
                val delegate = YTDBSchemaBuddyImpl(provider, autoInitialize = false)
                var skipApplication = false
                var failInitialization = false
                var dropBeforeVerification = false
                val config = object : YTDBDatabaseProvider by provider {
                    override val skipSchemaApplication: Boolean get() = skipApplication
                }
                val buddy = object : YTDBSchemaBuddy by delegate {
                    override fun initialize(session: DatabaseSessionEmbedded) {
                        if (failInitialization) throw InterruptedSetup()
                        delegate.initialize(session)
                        if (dropBeforeVerification) session.withTx {
                            it.sharedContext.indexManager.dropIndex(it, compositeIndex)
                        }
                    }
                }
                val model = YTDBModelMetaData(config, buddy)
                store.modelMetaData = model
                val work = observeWork(model)
                initialize(store)
                assertEquals(setOf(endpointIndex, compositeIndex), work.active.toSet())
                work.active.clear()
                skipApplication = skip
                failInitialization = mode == "fail"
                dropBeforeVerification = mode == "drop"
                when (mode) {
                    "skip" -> model.init()
                    "fail" -> assertFailsWith<InterruptedSetup> { model.init() }
                    else -> {
                        assertEquals("Missing installed explicit index '$compositeIndex' after schema application",
                            assertFailsWith<IllegalStateException> { model.init() }.message)
                        assertFalse(compositeIndex in indexSnapshot(provider))
                        assertTrue(endpointIndex in indexSnapshot(provider))
                    }
                }
                assertEquals(emptyList(), work.active)
                skipApplication = false
                failInitialization = false
                model.link("Back")
                assertEquals(emptyList(), work.lookups)
                assertTrue("Back_link" in lateState(provider).first)
            }
        }
    }

    @Test
    fun activeBackingDoesNotChangeAdHocCreation() = withLateModel {
        withStore("late-ad-hoc", autoIndex = false) { provider, store ->
            initialize(store)
            val model = store.modelMetaData as YTDBModelMetaData
            val before = indexSnapshot(provider)
            val work = observeWork(store)
            provider.withSession { model.getOrCreateEdgeClass(it, "Back", "Back", "Back") }
            assertEquals(emptyList(), work.lookups)
            assertEquals(before, indexSnapshot(provider))
            assertTrue("Back_link" in lateState(provider).first)
        }
    }

    @Test
    fun failedExplicitStartupKeepsRowsAndRetriesOrdinarily() = withPinModel {
        val directory = "pin-real-failure"
        val unique = "PinChild_a_unique"
        withStore(directory, autoIndex = false) { provider, store ->
            initialize(store)
            provider.withSession { session ->
                for (id in 1L..2L) insertScalar(session, mapOf("a" to 5, pinField to 42), id, "PinChild")
            }
        }
        PinChild.nonUniqueIndexedProperties = listOf(PinRoot::key)
        PinChild.uniqueOther = true
        for (legacy in listOf(false, true)) {
            withStore(directory, autoIndex = false, allowLegacy = legacy) { provider, store ->
                val work = observeWork(store)
                if (legacy) assertEquals(unique, assertFailsWith<RecordDuplicatedException> { initialize(store) }.indexName)
                else assertTrue(assertFailsWith<IndexException> { initialize(store) }.message.orEmpty().contains("YTDB-1064"))
                assertEquals(emptyList(), work.active)
                assertFalse(unique in indexSnapshot(provider))
                provider.withSession { session ->
                    session.withTx {
                        it.activeTransaction.query("select from PinChild order by localEntityId").use { result ->
                            val rows = result.vertexStream().toList()
                            assertEquals(listOf(1L, 2L), rows.map { row -> row.getProperty<Long>("localEntityId") })
                            assertEquals(listOf(42, 42), rows.map { row -> row.getProperty<Int>(pinField) })
                            if (legacy) rows.last().setProperty("a", 6)
                        }
                    }
                }
            }
        }
        val complete = withStore(directory, autoIndex = false) { provider, store ->
            initialize(store)
            assertCatalog(provider, "corrected retry", pinIds + setOf(pinName, unique))
            indexSnapshot(provider)
        }
        withStore(directory, autoIndex = false, allowLegacy = false) { provider, store ->
            initialize(store)
            assertEquals(complete, indexSnapshot(provider))
        }
    }

    @Test
    fun startupFieldCacheSharesExactHitsAndMissesWithDefinitionFactory() = withPinModel {
        withStore("pin-live-cache", autoIndex = false) { provider, store ->
            initialize(store)
            provider.withSession { session ->
                val owner = session.schema.getClass("PinChild")
                val liveReads = ArrayList<String>()
                val fields = StartupIndexFields(object : SchemaClass by owner {
                    override fun getProperty(propertyName: String): SchemaProperty? {
                        liveReads.add(propertyName)
                        return owner.getProperty(propertyName)
                    }
                })
                val request = DeferredIndex("PinChild", setOf(pinField), unique = false)
                repeat(3) {
                    assertEquals(pinField, fields.getProperty(pinField)?.name)
                    assertEquals(null, fields.getProperty("missing"))
                    assertEquals(listOf(pinField), fields.definition(request, "NOTUNIQUE")?.properties)
                }
                assertEquals(listOf(pinField, "missing"), liveReads)
            }
        }
    }

    private fun seedPinRows(provider: YTDBDatabaseProvider) = provider.withSession { session ->
        for ((owner, id) in listOf("PinChild" to 1L, "PinGrandchild" to 2L, "PinSibling" to 3L, "PinChild" to 4L)) {
            insertScalar(session, if (id == 4L) emptyMap() else mapOf(pinField to 42), id, owner)
        }
    }

    private fun assertPinRows(provider: YTDBDatabaseProvider) = provider.withSession { session ->
        session.withTx {
            val index = checkNotNull(it.sharedContext.indexManager.getIndex(it, pinName))
            val property = it.schema.getClass("PinChild").getProperty(pinField)
            assertEquals("PinRoot", property.ownerClass.name)
            assertFalse(property.isMandatory)
            assertFalse(property.isNotNull)
            assertEquals("NOTUNIQUE", index.type)
            assertEquals(listOf(PropertyTypeInternal.INTEGER), index.definition.types.toList())
            assertEquals("PinChild", index.definition.className)
            assertEquals(listOf(pinField), index.definition.fieldsToIndex)
            val expectedCoverage = listOf("PinChild", "PinGrandchild").flatMap { owner ->
                it.schema.getClass(owner).collectionIds.map(it::getCollectionNameById)
            }.toSet()
            assertEquals(expectedCoverage, index.collections)
            val rows = it.activeTransaction.query("select from PinRoot").use { result ->
                result.vertexStream().toList().associateBy { row -> checkNotNull(row.getProperty<Long>("localEntityId")) }
            }
            val values: Map<Long, Int?> = rows.mapValues { it.value.getProperty(pinField) }
            assertEquals(mapOf<Long, Int?>(1L to 42, 2L to 42, 3L to 42, 4L to null), values)
            for ((key, ids) in mapOf(42 to listOf(1L, 2L), null to listOf(4L))) {
                val expected = ids.map { rows.getValue(it).identity }.toSet()
                assertEquals(expected, index.getRids(it, key).use { rids -> rids.toList().toSet() })
            }
        }
    }

    class ScalarCollision(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ScalarCollision>() {
            override val compositeIndices = listOf(listOf(ScalarCollision::a, ScalarCollision::b))
        }

        var a by xdIntProp()
        var b by xdIntProp()
        var scalar by xdIntProp(dbName = "a_b_unique")
    }

    class LinkCollision(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LinkCollision>() {
            override val compositeIndices = listOf(listOf(LinkCollision::target, LinkCollision::z))
        }

        var target by xdLink0_1(IndexRoot, "b")
        var z by xdIntProp()
        var scalar by xdIntProp(dbName = "out_b_link_z_unique")
    }

    class MixedIndexes(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MixedIndexes>() {
            var includeReverse = false
            override val compositeIndices
                get() = listOf(listOf(MixedIndexes::text, MixedIndexes::code)) +
                    if (includeReverse) listOf(listOf(MixedIndexes::code, MixedIndexes::text)) else emptyList()
        }

        var text by xdStringProp()
        var code by xdIntProp()
        var safe by xdRequiredIntProp(unique = true)
    }

    open class HistoryBaseV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HistoryBaseV1>("HistoryBase")

        var key by xdRequiredIntProp(dbName = "k")
    }

    class HistoryChildV1(entity: Entity) : HistoryBaseV1(entity) {
        companion object : XdNaturalEntityType<HistoryChildV1>("HistoryChild") {
            override val compositeIndices = listOf(listOf(HistoryChildV1::key, HistoryChildV1::bucket))
        }

        var bucket by xdRequiredIntProp()
    }

    open class HistoryBaseV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HistoryBaseV2>("HistoryBase")

        var key by xdProp<HistoryBaseV2, Int>(dbName = "k", unique = true, default = { _, _ -> 0 }, indexed = false)
    }

    class HistoryChildV2(entity: Entity) : HistoryBaseV2(entity) {
        companion object : XdNaturalEntityType<HistoryChildV2>("HistoryChild")

        var bucket by xdProp<HistoryChildV2, Int>(require = true, default = { _, _ -> 0 }, indexed = false)
    }

    class HistorySibling(entity: Entity) : HistoryBaseV2(entity) {
        companion object : XdNaturalEntityType<HistorySibling>()
    }

    class ModeledBucketChild(entity: Entity) : HistoryBaseV2(entity) {
        companion object : XdNaturalEntityType<ModeledBucketChild>(HistorySibling.entityType)

        var bucket by xdProp<ModeledBucketChild, Int>(unique = true, default = { _, _ -> 0 }, indexed = false)
    }

    open class BooleanRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BooleanRoot>()
        var key by xdProp<BooleanRoot, Boolean>(dbName = "k", unique = true, indexed = false, default = { _, _ -> false })
    }
    class BooleanChild(entity: Entity) : BooleanRoot(entity) { companion object : XdNaturalEntityType<BooleanChild>() }
    class BooleanSibling(entity: Entity) : BooleanRoot(entity) { companion object : XdNaturalEntityType<BooleanSibling>() }

    open class ByteRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ByteRoot>()
        var key by xdProp<ByteRoot, Byte>(dbName = "k", unique = true, indexed = false, default = { _, _ -> 0 })
    }
    class ByteChild(entity: Entity) : ByteRoot(entity) { companion object : XdNaturalEntityType<ByteChild>() }
    class ByteSibling(entity: Entity) : ByteRoot(entity) { companion object : XdNaturalEntityType<ByteSibling>() }

    open class ShortRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ShortRoot>()
        var key by xdProp<ShortRoot, Short>(dbName = "k", unique = true, indexed = false, default = { _, _ -> 0 })
    }
    class ShortChild(entity: Entity) : ShortRoot(entity) { companion object : XdNaturalEntityType<ShortChild>() }
    class ShortSibling(entity: Entity) : ShortRoot(entity) { companion object : XdNaturalEntityType<ShortSibling>() }

    open class DateTimeRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DateTimeRoot>()
        var key by xdProp<DateTimeRoot, DateTime>(dbName = "k", unique = true, indexed = false, default = { _, _ -> DateTime(0L) })
    }
    class DateTimeChild(entity: Entity) : DateTimeRoot(entity) { companion object : XdNaturalEntityType<DateTimeChild>() }
    class DateTimeSibling(entity: Entity) : DateTimeRoot(entity) { companion object : XdNaturalEntityType<DateTimeSibling>() }

    open class FloatRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<FloatRoot>()
        var key by xdProp<FloatRoot, Float>(dbName = "k", unique = true, indexed = false, default = { _, _ -> 0f })
    }
    class FloatChild(entity: Entity) : FloatRoot(entity) { companion object : XdNaturalEntityType<FloatChild>() }
    class FloatSibling(entity: Entity) : FloatRoot(entity) { companion object : XdNaturalEntityType<FloatSibling>() }

    open class DoubleRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DoubleRoot>()
        var key by xdProp<DoubleRoot, Double>(dbName = "k", unique = true, indexed = false, default = { _, _ -> 0.0 })
    }
    class DoubleChild(entity: Entity) : DoubleRoot(entity) { companion object : XdNaturalEntityType<DoubleChild>() }
    class DoubleSibling(entity: Entity) : DoubleRoot(entity) { companion object : XdNaturalEntityType<DoubleSibling>() }

    open class StringRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<StringRoot>()
        var key by xdProp<StringRoot, String>(dbName = "k", unique = true, indexed = false, default = { _, _ -> "" })
    }
    class StringChild(entity: Entity) : StringRoot(entity) { companion object : XdNaturalEntityType<StringChild>() }
    class StringSibling(entity: Entity) : StringRoot(entity) { companion object : XdNaturalEntityType<StringSibling>() }

    open class IndexedByteRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedByteRoot>()
        var key by xdProp<IndexedByteRoot, Byte>(dbName = "k", unique = true, default = { _, _ -> 0 })
    }
    class IndexedByteLeft(entity: Entity) : IndexedByteRoot(entity) { companion object : XdNaturalEntityType<IndexedByteLeft>() }
    class IndexedByteRight(entity: Entity) : IndexedByteRoot(entity) { companion object : XdNaturalEntityType<IndexedByteRight>() }

    @Test
    fun originalAutomaticByteRequestsBlockUniqueOnlyReductionButAllowPairOmission() = withModel(
        IndexedByteRoot, IndexedByteLeft, IndexedByteRight, controls = emptyList()
    ) {
        val owner = IndexedByteRoot.entityType
        val leaves = listOf(IndexedByteLeft.entityType, IndexedByteRight.entityType)
        val family = listOf(owner) + leaves
        val ordinary = family.associateWith { DeferredIndex(it, setOf("k"), unique = false) }
        val unique = family.associateWith { DeferredIndex(it, setOf("k"), unique = true) }
        val expectedRequests = (ordinary.values + unique.values).associateWith { listOf(false) }

        withStore("indexed-byte-unique-only") { provider, store ->
            interruptAfterDdl(store, provider)
            val entities = checkNotNull(store.modelMetaData).entitiesMetaData.toList()
            val original = provider.withSession { session ->
                session.withTx { it.applySchema(entities, indexForEverySimpleProperty = true) }
            }
            val declarations = family.associateWith { InheritedScalarDeclaration("k", owner, "byte") }
            provider.withSession { session ->
                session.withTx { tx ->
                    val check = StartupIndexOmissionCheck()
                    val batch = StartupIndexBatch(tx, check)
                    fun uniqueOnlyOmissions(result: SchemaApplicationResult): Set<DeferredIndex>? {
                        val requests = checkNotNull(groupStartupRequests(result, emptyList()))
                        return tx.omittedInheritedScalarIndices(entities, result, requests, batch, check, declarations)
                    }

                    assertEquals(expectedRequests.keys, original.indices.values.flatten().filter { "k" in it.properties }.toSet())
                    assertEquals(emptySet(), uniqueOnlyOmissions(original))
                    val withoutOrdinary = original.copy(indices = original.indices.mapValues { (name, requests) ->
                        requests - ordinary.getValue(name)
                    })
                    assertEquals(leaves.mapTo(HashSet(), unique::getValue), uniqueOnlyOmissions(withoutOrdinary))
                    // Either original child NOTUNIQUE alone blocks the whole UNIQUE-only family.
                    for (leaf in leaves) {
                        val withChildRequest = withoutOrdinary.copy(indices = withoutOrdinary.indices +
                            (leaf to (withoutOrdinary.indices.getValue(leaf) + ordinary.getValue(leaf))))
                        assertEquals(emptySet(), uniqueOnlyOmissions(withChildRequest))
                    }
                    assertFalse(check.uncertain)
                }
            }
        }

        withStore("indexed-byte") { provider, store ->
            val submitted = ArrayList<Pair<DeferredIndex, Boolean>>()
            (store.modelMetaData as YTDBModelMetaData).schemaWorkObserver = object : YTDBModelMetaData.SchemaWorkObserver {
                override fun startupIndexRequest(request: DeferredIndex, explicit: Boolean) {
                    if ("k" in request.properties) submitted.add(request to explicit)
                }
            }
            initialize(store)
            assertEquals(expectedRequests, submitted.groupBy({ it.first }, { it.second }))
            val backing = unique.getValue(owner).indexName
            assertCatalog(provider, "automatic byte pairs omitted", family.map { "${it}_localEntityId" }.toSet() + backing)
            provider.withSession { session ->
                val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, backing))
                val definition = index.definition
                assertEquals("UNIQUE", index.type)
                assertEquals(owner, definition.className)
                assertEquals(listOf("k"), definition.properties)
                assertEquals(PropertyTypeInternal.BYTE, definition.types.single())
                assertEquals<Class<*>>(DefaultCollate::class.java, definition.collate.javaClass)
                assertFalse(definition.isNullValuesIgnored)
                val collections = family.flatMap { name ->
                    val cls = session.schema.getClass(name)
                    val field = cls.getProperty("k")
                    assertEquals(owner, field.ownerClass.name)
                    assertEquals(PropertyType.BYTE, field.type)
                    assertTrue(field.isMandatory && field.isNotNull)
                    cls.collectionIds.map { checkNotNull(session.getCollectionNameById(it)) }.also {
                        assertTrue(it.isNotEmpty(), name)
                    }
                }.toSet()
                assertEquals(collections, index.collections)
            }
        }
    }

    private val types = listOf(RefillRoot, RefillChild, RefillSibling)
    private val owners = types.map { it.entityType }
    private val root = RefillRoot.entityType
    private val child = RefillChild.entityType
    private val sibling = RefillSibling.entityType
    private val system = setOf("OFunction.name", "ORole.name", "OSecurityPolicy.name", "OUser.name", "nameIndex")
    private fun familyNames(owners: Collection<String>) = owners.flatMap {
        listOf("${it}_k_unique", "${it}_localEntityId")
    }.toSet()
    private val full = familyNames(owners)
    private val reduced = full - setOf("${child}_k_unique", "${sibling}_k_unique")

    private data class Family(val types: List<XdEntityType<*>>, val type: PropertyType, val first: Any, val second: Any) {
        val owners = types.map { it.entityType }
        val root = owners.first()
        val leaves = owners.drop(1)
        val unique = "${root}_k_unique"
        val retained = owners.map { "${it}_localEntityId" }.toSet() + unique
    }

    private val scalarFamilies = listOf(
        Family(types, PropertyType.INTEGER, 1, 2),
        Family(listOf(BooleanRoot, BooleanChild, BooleanSibling), PropertyType.BOOLEAN, false, true),
        Family(listOf(ByteRoot, ByteChild, ByteSibling), PropertyType.BYTE, 1.toByte(), 2.toByte()),
        Family(listOf(ShortRoot, ShortChild, ShortSibling), PropertyType.SHORT, 1.toShort(), 2.toShort()),
        Family(listOf(DateTimeRoot, DateTimeChild, DateTimeSibling), PropertyType.LONG, 1L, 2L),
        Family(listOf(FloatRoot, FloatChild, FloatSibling), PropertyType.FLOAT, 1.25f, 2.5f),
        Family(listOf(DoubleRoot, DoubleChild, DoubleSibling), PropertyType.DOUBLE, 1.25, 2.5),
        Family(listOf(StringRoot, StringChild, StringSibling), PropertyType.STRING, "Alpha", "Beta"),
    )

    @Test
    fun inheritedScalarStartupAndReopen() = withModel(ScalarKeys, controls = scalarFamilies.flatMap { it.types }) {
        val expected = scalarFamilies.flatMap { it.retained }.toSet()
        val directory = "inherited-scalar-keys"
        val installed = withStore(directory, allowLegacy = false) { provider, store ->
            initialize(store)
            assertCatalog(provider, "fresh inherited scalar setup", scalarIndexes + expected)
            provider.withSession { session ->
                for (family in scalarFamilies) {
                    assertFamilyDefinitions(session, family, family.retained)
                    val (left, right) = family.leaves
                    val firstInput = if (family.type == PropertyType.BOOLEAN) emptyMap() else mapOf("k" to family.first)
                    insertScalar(session, firstInput, 1, left)
                    assertFamilyRows(session, family, listOf(family.first))
                    val duplicate = if (family.type == PropertyType.STRING) "ALPHA" else family.first
                    val error = assertFailsWith<RecordDuplicatedException> {
                        insertScalar(session, mapOf("k" to duplicate), 2, right)
                    }
                    assertEquals(family.unique, error.indexName)
                    val missing = assertFailsWith<ValidationException> {
                        insertScalar(session, mapOf("k" to family.second), 2, right) { it.removeProperty("k") }
                    }
                    assertTrue(missing.message.orEmpty().contains(".k' is mandatory"))
                    val explicitNull = assertFailsWith<ValidationException> {
                        insertScalar(session, mapOf("k" to null), 2, right)
                    }
                    assertTrue(explicitNull.message.orEmpty().contains(".k' cannot be null"))
                    insertScalar(session, mapOf("k" to family.second), 2, right)
                    assertFamilyRows(session, family)
                }
            }
            indexSnapshot(provider)
        }
        for (allowLegacy in listOf(false, true)) withStore(directory, allowLegacy = allowLegacy) { provider, store ->
            initialize(store)
            assertCatalog(provider, "populated inherited scalar reopen", scalarIndexes + expected)
            assertEquals(installed, indexSnapshot(provider))
            provider.withSession { session ->
                for (family in scalarFamilies) {
                    assertFamilyDefinitions(session, family, family.retained)
                    assertFamilyRows(session, family)
                }
            }
        }
    }

    private fun assertFamilyDefinitions(session: DatabaseSessionEmbedded, family: Family, names: Set<String>) {
        val ownedIds = family.owners.associateWith { owner ->
            session.schema.getClass(owner).collectionIds.toList().also { ids ->
                assertTrue(ids.isNotEmpty())
                ids.forEach { assertEquals(owner, session.schema.getClassByCollectionId(it)?.name) }
            }
        }
        val allIds = ownedIds.values.flatten()
        assertEquals(allIds.size, allIds.toSet().size)
        for (owner in family.owners) for (field in listOf("k", "localEntityId")) {
            val type = if (field == "k") family.type else PropertyType.LONG
            val collation = if (type == PropertyType.STRING) "ci" else "default"
            val property = session.schema.getClass(owner).getProperty(field)
            assertEquals(field, property.name)
            assertEquals(family.root, property.ownerClass.name, "$owner.$field")
            assertEquals(type, property.type)
            assertEquals(collation, property.collate.name)
            assertTrue(property.isMandatory && property.isNotNull)
            val name = "${owner}_$field" + if (field == "k") "_unique" else ""
            if (name !in names) continue
            val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
            assertEquals(if (field == "k") "UNIQUE" else "NOTUNIQUE", index.type)
            assertEquals(owner, index.definition.className)
            assertEquals(listOf(field), index.definition.properties)
            assertEquals(type.name, index.definition.types.single().name)
            assertEquals(collation, index.definition.collate.name)
            assertFalse(index.definition.isNullValuesIgnored)
            val ids = if (owner == family.root) allIds else ownedIds.getValue(owner)
            assertEquals(ids.map { checkNotNull(session.getCollectionNameById(it)) }.toSet(), index.collections)
        }
    }

    private fun assertFamilyRows(
        session: DatabaseSessionEmbedded, family: Family, expected: List<Any> = listOf(family.first, family.second),
        indexed: Boolean = true
    ) = session.withTx {
        val manager = session.sharedContext.indexManager
        family.leaves.forEachIndexed { n, leaf ->
            session.activeTransaction.query("select from $leaf").use { result ->
                val rows = result.vertexStream().toList()
                assertEquals(expected.drop(n).take(1), rows.map { it.getProperty<Any>("k") }, leaf)
                for (row in rows) {
                    val id = n + 1L
                    assertEquals(id, row.getProperty<Long>("localEntityId"))
                    if (!indexed) continue
                    for ((name, key) in mapOf(family.unique to expected[n], "${leaf}_localEntityId" to id, "${family.root}_localEntityId" to id)) {
                        val index = checkNotNull(manager.getIndex(session, name))
                        val found = index.getRids(session, index.definition.collate.transform(key)).use { it.toList() }
                        assertEquals(listOf(row.identity), found, name)
                    }
                }
            }
        }
    }

    @Test
    fun inheritedNonIntegerInstalledAndFailureHistories() {
        val family = scalarFamilies.single { it.type == PropertyType.BYTE }
        val (left, right) = family.leaves
        val leafUnique = "${left}_k_unique"
        withModel(ScalarKeys, controls = family.types) {
            for (kind in listOf("NOTUNIQUE", "UNIQUE", "both", "uncertain")) {
                val directory = "inherited-leaf-$kind"
                val seed = withStore(directory) { provider, store ->
                    interruptAfterDdl(store, provider)
                    if (kind == "both") seedIndex(provider, right, "${right}_k_unique", "UNIQUE", listOf("k"))
                    if (kind == "uncertain") seedIndex(
                        provider, family.root, family.unique, "UNIQUE", listOf("k"), mapOf("fixture" to true)
                    ) else seedIndex(provider, left, leafUnique, if (kind == "both") "UNIQUE" else kind, listOf("k"))
                }
                for (legacy in listOf(false, true)) withStore(directory, allowLegacy = legacy) { provider, store ->
                    if (kind == "NOTUNIQUE") {
                        assertStartupConflict(leafUnique, "kind requested UNIQUE, installed NOTUNIQUE") { initialize(store) }
                        assertEquals(seed, indexSnapshot(provider))
                    } else {
                        initialize(store)
                        val expected = family.retained + leafUnique +
                            if (kind == "UNIQUE") emptySet() else setOf("${right}_k_unique")
                        assertCatalog(provider, "$kind inherited history", scalarIndexes + expected)
                        assertEquals(seed, indexSnapshot(provider).filterKeys { it in seed })
                        provider.withSession { assertFamilyDefinitions(it, family, expected) }
                    }
                }
            }
        }
        withModel(controls = family.types) {
            val directory = "inherited-byte-retry"
            val retained = "${left}_localEntityId"
            val seed = withStore(directory) { provider, store ->
                interruptAfterDdl(store, provider)
                val snapshot = seedIndex(provider, left, retained, "NOTUNIQUE", listOf("localEntityId"))
                provider.withSession {
                    insertScalar(it, mapOf("k" to family.first), 1, left)
                    insertScalar(it, mapOf("k" to family.first), 2, right)
                }
                snapshot
            }
            withStore(directory, allowLegacy = false) { provider, store ->
                val error = assertFailsWith<IndexException> { initialize(store) }
                assertTrue(error.message.orEmpty().contains("YTDB-1064") && error.message.orEmpty().contains("'${family.unique}'"))
                assertCatalog(provider, "strict retained build rolls back", setOf(retained))
                assertEquals(seed, indexSnapshot(provider))
            }
            val survivors = withStore(directory) { provider, store ->
                val error = assertFailsWith<RecordDuplicatedException> { initialize(store) }
                assertEquals(family.unique, error.indexName)
                assertEquals(family.first, error.key)
                assertTrue(error.suppressed.isEmpty())
                // The legacy tail builds the sibling ID before the parent UNIQUE.
                val expected = setOf(retained, "${right}_localEntityId")
                assertCatalog(provider, "failed retained build", expected)
                provider.withSession { session ->
                    assertFamilyDefinitions(session, family, expected)
                    assertEquals(null, session.sharedContext.indexManager.getIndex(session, family.unique))
                    assertFamilyRows(session, family, listOf(family.first, family.first), indexed = false)
                    session.withTx { it.activeTransaction.command("update $right set k = 2 where localEntityId = 2") }
                }
                indexSnapshot(provider).also { assertEquals(seed, it.filterKeys { name -> name in seed }) }
            }
            for (legacy in listOf(true, false)) withStore(directory, allowLegacy = legacy) { provider, store ->
                initialize(store)
                assertCatalog(provider, "corrected inherited startup", family.retained)
                assertEquals(survivors, indexSnapshot(provider).filterKeys { it in survivors })
                provider.withSession { assertFamilyRows(it, family) }
            }
        }
    }

    class Extra0(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra0>() }
    class Extra1(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra1>() }
    class Extra3(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra3>() }
    class Extra4(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra4>() }
    class Extra5(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra5>() }
    class Extra6(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra6>() }
    class Extra7(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra7>() }
    class Extra8(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra8>() }
    class Extra9(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra9>() }
    class Extra11(entity: Entity) : XdEntity(entity) { companion object : XdNaturalEntityType<Extra11>() }

    @Test
    fun inheritedOmissionPreservesPopulatedBuildOrder() {
        val family = scalarFamilies.single { it.type == PropertyType.BYTE }
        val (left, right) = family.leaves
        val extra = arrayOf(Extra0, Extra1, Extra3, Extra4, Extra5, Extra6, Extra7, Extra8, Extra9, Extra11)
        val extraOwners = extra.map { it.entityType }
        withModel(*extra, controls = family.types) {
            val directory = "inherited-byte-build-order"
            val leafIds = family.leaves.map { "${it}_localEntityId" }.toSet()
            val seed = withStore(directory) { provider, store ->
                interruptAfterDdl(store, provider)
                for (leaf in family.leaves) seedIndex(provider, leaf, "${leaf}_localEntityId", "NOTUNIQUE", listOf("localEntityId"))
                provider.withSession { session ->
                    insertScalar(session, mapOf("k" to family.first), 1, left)
                    insertScalar(session, mapOf("k" to family.first), 2, right)
                    for (owner in extraOwners) insertScalar(session, emptyMap(), 1, owner)
                }
                indexSnapshot(provider)
            }
            val survivors = withStore(directory) { provider, store ->
                val error = assertFailsWith<RecordDuplicatedException> { initialize(store) }
                assertEquals(family.unique, error.indexName)
                assertEquals(family.first, error.key)
                assertTrue(error.suppressed.isEmpty())
                // With 13 pending owners, Extra11 follows ByteRoot. In an 11-owner map it comes first.
                val earlier = listOf("Extra3", "Extra4", "Extra5", "Extra6", "Extra7", "Extra8", "Extra9")
                assertCatalog(provider, "retained order after failed build", leafIds + earlier.map { "${it}_localEntityId" })
                provider.withSession { session ->
                    assertEquals(null, session.sharedContext.indexManager.getIndex(session, family.unique))
                    assertFamilyRows(session, family, listOf(family.first, family.first), indexed = false)
                    session.withTx { it.activeTransaction.command("update $right set k = 2 where localEntityId = 2") }
                }
                indexSnapshot(provider).also { assertEquals(seed, it.filterKeys { name -> name in seed }) }
            }
            withStore(directory) { provider, store ->
                initialize(store)
                assertCatalog(
                    provider, "corrected startup preserves retained work", family.retained + extraOwners.map { "${it}_localEntityId" }
                )
                assertEquals(survivors, indexSnapshot(provider).filterKeys { it in survivors })
                provider.withSession { assertFamilyRows(it, family) }
            }
        }
    }

    @Test
    fun deeperLiveByteFamilyRetainsLeafCopies() {
        val family = scalarFamilies.single { it.type == PropertyType.BYTE }
        val left = family.leaves.first()
        withModel(controls = family.types) {
            val directory = "deeper-live-byte-family"
            withStore(directory) { provider, store ->
                interruptAfterDdl(store, provider)
                provider.withSession { session ->
                    session.withTx {
                        val grandchild = it.schema.createVertexClass("ByteGrandchild")
                        grandchild.addSuperClass(it.schema.getClass(left))
                        it.setClassIdIfAbsent(grandchild)
                        val greatGrandchild = it.schema.createVertexClass("ByteGreatGrandchild")
                        greatGrandchild.addSuperClass(grandchild)
                        it.setClassIdIfAbsent(greatGrandchild)
                    }
                }
            }
            withStore(directory, allowLegacy = false) { provider, store ->
                initialize(store)
                assertCatalog(provider, "deeper live byte topology", familyNames(family.owners))
                provider.withSession { session ->
                    val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, "${left}_k_unique"))
                    assertEquals("UNIQUE", index.type)
                    assertEquals(left, index.definition.className)
                    val covered = listOf(left, "ByteGrandchild", "ByteGreatGrandchild").flatMap { owner ->
                        session.schema.getClass(owner).collectionIds.map { id -> checkNotNull(session.getCollectionNameById(id)) }
                    }
                    assertEquals(covered.toSet(), index.collections)
                }
            }
        }
    }

    @Test
    fun firstOrdinarySetupAfterImport() = withModel {
        withStore("first-after-import") { provider, store ->
            val keys = mapOf(child to 42, sibling to 43)
            val classIds = owners.withIndex().associate { (n, owner) -> owner to n + 10 }
            val allocators = owners.associate { localEntityIdSequenceName(it) to 20L } +
                (CLASS_ID_SEQUENCE_NAME to classIds.values.max().toLong())
            provider.withSession { session ->
                session.createSequencesIfAbsent(allocators)
                session.withTx {
                    for ((owner, id) in classIds) {
                        val cls = session.schema.createVertexClass(owner)
                        cls.setCustom(CLASS_ID_CUSTOM_PROPERTY_NAME, id.toString())
                        cls.createProperty("localEntityId", PropertyType.LONG)
                        assertEquals(listOf("V"), cls.superClassesNames)
                    }
                }
                session.withTx {
                    for ((owner, key) in keys) {
                        session.activeTransaction.newVertex(owner).apply {
                            setProperty("localEntityId", 20L)
                            setProperty("k", key)
                        }
                    }
                }
            }
            assertCatalog(provider, "after import before DNQ setup", emptySet())

            val allocation = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
            check(allocation.isThreadAllocatedMemorySupported && allocation.isThreadAllocatedMemoryEnabled)
            val bytesBefore = allocation.currentThreadAllocatedBytes
            val start = System.nanoTime()
            initMetaData(XdModel.hierarchy, store)
            val elapsed = System.nanoTime() - start
            val allocated = allocation.currentThreadAllocatedBytes - bytesBefore
            println("first post-import startup: netNs=$elapsed startupThreadBytes=$allocated")

            // The imported localEntityId declarations remain local on this pin.
            assertCatalog(provider, "ordinary post-import setup", full)
            val actual = inventory(provider, "ordinary post-import setup", full, importedIds = true)
            println("post-import definitions: ${actual.definitions}")
            provider.withSession { session ->
                session.withTx {
                    for ((owner, id) in classIds) {
                        assertEquals(id.toString(), session.schema.getClass(owner).getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME))
                    }
                    for ((name, value) in allocators) {
                        assertEquals(value, session.metadata.sequenceLibrary.getSequence(name).current(session))
                    }
                }
            }
            assertRecoveredKeys(provider)
            val duplicate = assertFailsWith<RecordDuplicatedException> {
                provider.withSession { session ->
                    session.withTx {
                        session.activeTransaction.newVertex(sibling).apply {
                            setProperty("localEntityId", 21L)
                            setProperty("k", keys.getValue(child))
                        }
                    }
                }
            }
            assertEquals("${root}_k_unique", duplicate.indexName)
            assertEquals(42, duplicate.key)
            assertRecoveredKeys(provider)
            store.transactional {
                for ((owner, key) in keys) {
                    assertEquals(listOf(key to 20L), store.queryEngine.queryGetAll(owner, false)
                        .map { (it.getProperty("k") as Int) to it.id.localId })
                }
                assertEquals(listOf(42, 43), store.queryEngine.queryGetAll(root)
                    .map { it.getProperty("k") as Int }.sorted())
            }
        }
    }

    @Test
    fun ordinaryStartupAndReopen() {
        withModel(controls = listOf(IndexRoot, IndexChild, IndexGrandchild, IndexOverride)) {
            withStore("deeper-and-redeclared") { provider, store ->
                initialize(store, provider, candidate = true)
                val expected = listOf(IndexRoot, IndexChild, IndexGrandchild, IndexOverride).flatMap {
                    listOf("k", "k_unique", "other", "localEntityId").map { field -> "${it.entityType}_$field" }
                }.toSet()
                val omitted = setOf("IndexRoot_k", "IndexChild_other", "IndexOverride_other",
                    "IndexChild_k", "IndexChild_k_unique", "IndexGrandchild_other",
                    "IndexGrandchild_k", "IndexGrandchild_k_unique")
                assertCatalog(provider, "deeper and redeclared", expected - omitted)
            }
        }
        verifyQualifiedStartupAndReopen()
        verifyQuotedField()
        for (leaf in listOf(RedeclaredRefillSibling, ExplicitRefillSibling)) {
            val family = listOf(RefillRoot, RefillChild, leaf)
            withModel(controls = family) {
                withStore("ambiguous-${leaf.entityType}") { provider, store ->
                    initialize(store, provider, candidate = true)
                    assertCatalog(provider, "ambiguous ${leaf.entityType}", familyNames(family.map { it.entityType }))
                }
            }
        }
    }

    private val scalarTypes = mapOf(
        "flag" to PropertyType.BOOLEAN, "byteKey" to PropertyType.BYTE, "shortKey" to PropertyType.SHORT,
        "intKey" to PropertyType.INTEGER, "longKey" to PropertyType.LONG, "floatKey" to PropertyType.FLOAT,
        "doubleKey" to PropertyType.DOUBLE, "text" to PropertyType.STRING
    )
    private val scalarOwner = ScalarKeys.entityType
    private val scalarIndexes = scalarTypes.keys.map { "${scalarOwner}_${it}_unique" }.toSet() +
        "${scalarOwner}_localEntityId"

    @Test
    fun sameClassScalarStartupAndReopen() = withModel(ScalarKeys, controls = emptyList()) {
        val first = scalarValues(1, false, "Alpha")
        val second = scalarValues(2, true, "Beta")
        for (allowLegacy in listOf(false, true)) {
            val directory = "scalar-keys-$allowLegacy"
            val installed = withStore(directory, allowLegacy = allowLegacy) { provider, store ->
                initialize(store)
                val ids = scalarInventory(provider, scalarIndexes)
                provider.withSession { session ->
                    // Omitted input can become the first valid false. Check duplicate false separately.
                    insertScalar(session, first - "flag", 1)
                    assertScalarRows(session, listOf(first))
                    for (field in scalarTypes.keys) {
                        val duplicate = if (field == "text") "ALPHA" else first.getValue(field)
                        val error = assertFailsWith<RecordDuplicatedException> {
                            insertScalar(session, second + (field to duplicate), 2)
                        }
                        assertEquals("${scalarOwner}_${field}_unique", error.indexName)
                    }
                    for (field in scalarTypes.keys) {
                        val missing = assertFailsWith<ValidationException> {
                            insertScalar(session, second, 2) { it.removeProperty(field) }
                        }
                        assertTrue(missing.message.orEmpty().contains(".$field' is mandatory"))
                        val explicitNull = assertFailsWith<ValidationException> {
                            insertScalar(session, second + (field to null), 2)
                        }
                        assertTrue(explicitNull.message.orEmpty().contains(".$field' cannot be null"))
                    }
                    insertScalar(session, second, 2)
                    assertScalarRows(session, listOf(first, second))
                }
                ids
            }
            withStore(directory, allowLegacy = allowLegacy) { provider, store ->
                initialize(store)
                assertEquals(installed, scalarInventory(provider, scalarIndexes))
                provider.withSession { assertScalarRows(it, listOf(first, second)) }
            }
        }
    }

    @Test
    fun sameClassInstalledExtrasRemainUntouched() = withModel(ScalarKeys, controls = emptyList()) {
        val automatic = "${scalarOwner}_intKey"
        val unique = "${automatic}_unique"
        val compatible = withStore("scalar-installed") { provider, store ->
            interruptAfterDdl(store, provider)
            seedIndex(provider, scalarOwner, automatic, "NOTUNIQUE", listOf("intKey"))
            seedIndex(provider, scalarOwner, unique, "UNIQUE", listOf("intKey"))
        }
        val unrelated = withStore("scalar-unrelated-definition") { provider, store ->
            interruptAfterDdl(store, provider)
            seedIndex(provider, scalarOwner, automatic, "NOTUNIQUE", listOf("longKey"))
        }
        for (allowLegacy in listOf(false, true)) {
            withStore("scalar-installed", allowLegacy = allowLegacy) { provider, store ->
                initialize(store)
                scalarInventory(provider, scalarIndexes + automatic)
                assertEquals(compatible, indexSnapshot(provider).filterKeys { it in compatible })
            }
            withStore("scalar-unrelated-definition", allowLegacy = allowLegacy) { provider, store ->
                initialize(store)
                assertCatalog(provider, "unused definition remains unchanged", scalarIndexes + automatic)
                assertEquals(unrelated, indexSnapshot(provider).filterKeys { it in unrelated })
            }
        }
    }

    @Test
    fun sameClassTargetUsesCompatibleBackingOnEarlierParentField() {
        withModel(EarlierParent, controls = emptyList()) {
            withStore("earlier-parent") { provider, store ->
                initialize(store)
                assertCatalog(provider, "earlier parent unindexed key", setOf("ScalarParent_localEntityId"))
            }
        }
        withModel(LaterParent, LaterChild, controls = emptyList()) {
            withStore("earlier-parent") { provider, store ->
                initialize(store)
                assertCatalog(provider, "live inherited field", setOf(
                    "ScalarParent_localEntityId", "ScalarChild_localEntityId", "ScalarChild_k_unique"
                ))
                provider.withSession { session ->
                    val owner = session.schema.getClass("ScalarChild")
                    val property = owner.getProperty("k")
                    assertEquals("ScalarParent", property.ownerClass.name)
                    assertTrue(property.isMandatory && property.isNotNull)
                    val unique = checkNotNull(session.sharedContext.indexManager.getIndex(session, "ScalarChild_k_unique"))
                    assertEquals(listOf("k"), unique.definition.properties)
                    assertEquals("ScalarChild", unique.definition.className)
                    assertEquals(owner.polymorphicCollectionIds.map { session.getCollectionNameById(it) }.toSet(), unique.collections)
                }
            }
        }
    }

    @Test
    fun unresolvedInheritedCollectionNameRequiresOriginalBatch() = withModel(ScalarKeys) {
        withStore("unresolved-inherited-collection") { provider, store ->
            interruptAfterDdl(store, provider)
            val entities = checkNotNull(store.modelMetaData).entitiesMetaData.toList()
            val declarations = owners.associateWith { InheritedScalarDeclaration("k", root, "int") }
            provider.withSession { session ->
                val original = session.withTx {
                    it.applySchema(entities, indexForEverySimpleProperty = true)
                }
                session.withTx {
                    val requests = checkNotNull(groupStartupRequests(original, emptyList()))
                    val batch = StartupIndexBatch(it)
                    fun verifyValidScalar(check: StartupIndexOmissionCheck) {
                        it.validateInstalledStartupIndexes(original.indices, emptyList(), check)
                        assertFalse(check.uncertain)
                    }
                    fun omitted(check: StartupIndexOmissionCheck) =
                        it.omittedInheritedScalarIndices(entities, original, requests, batch, check, declarations)

                    val resolved = checkNotNull(omitted(StartupIndexOmissionCheck().also(::verifyValidScalar)))
                    assertEquals(full - reduced, resolved.map { request -> request.indexName }.toSet())

                    val missingName = StartupIndexOmissionCheck()
                    verifyValidScalar(missingName)
                    val owner = it.schema.getClass(root)
                    val collections = owner.polymorphicCollectionIds.map { id -> checkNotNull(it.getCollectionNameById(id)) }
                    // Replace one lookup result in the existing evidence cache, not in the database.
                    missingName.coverageByOwner[root] = (collections.drop(1) + listOf(null)).toSet()
                    assertEquals(null, omitted(missingName))
                    assertTrue(missingName.uncertain)

                    // An actual extra subclass proves a local topology mismatch, not missing evidence.
                    it.schema.createVertexClass("ExtraRefillLeaf").addSuperClass(owner)
                    val mismatch = StartupIndexOmissionCheck()
                    verifyValidScalar(mismatch)
                    assertEquals(emptySet(), omitted(mismatch))
                    assertFalse(mismatch.uncertain)
                }
            }
        }
    }

    @Test
    fun sameClassPopulatedBuildFailureAndRetry() = withModel(ScalarKeys, controls = emptyList()) {
        val directory = "scalar-retry"
        val first = scalarValues(1, false, "Alpha")
        val corrected = scalarValues(2, true, "Beta")
        val failedName = "${scalarOwner}_intKey_unique"
        withStore(directory) { provider, store ->
            interruptAfterDdl(store, provider)
            provider.withSession {
                insertScalar(it, first, 1)
                insertScalar(it, corrected + ("intKey" to 1), 2)
            }
        }
        withStore(directory, allowLegacy = false) { provider, store ->
            val error = assertFailsWith<IndexException> { initialize(store) }
            assertTrue(error.message.orEmpty().contains("YTDB-1064"))
            assertCatalog(provider, "strict populated rollback", emptySet())
        }
        withStore(directory) { provider, store ->
            val error = assertFailsWith<RecordDuplicatedException> { initialize(store) }
            assertEquals(failedName, error.indexName)
            assertEquals(1, error.key)
            assertTrue(error.suppressed.isEmpty())
            provider.withSession { session ->
                assertFalse(session.schema.indexExists(failedName))
                assertEquals(null, session.sharedContext.indexManager.getIndex(session, failedName))
                assertTrue((session.schema.indexes - system).all { it in scalarIndexes })
                session.withTx { it.activeTransaction.command("update $scalarOwner set intKey = 2 where localEntityId = 2") }
            }
        }
        withStore(directory) { provider, store ->
            initialize(store)
            scalarInventory(provider, scalarIndexes)
            provider.withSession { assertScalarRows(it, listOf(first, corrected)) }
        }
    }

    private fun scalarValues(n: Int, flag: Boolean, text: String): Map<String, Any> = mapOf(
        "flag" to flag, "byteKey" to n.toByte(), "shortKey" to n.toShort(), "intKey" to n, "longKey" to n.toLong(),
        "floatKey" to n.toFloat(), "doubleKey" to n.toDouble(), "text" to text
    )

    private fun insertScalar(
        session: DatabaseSessionEmbedded, values: Map<String, Any?>, id: Long, owner: String = scalarOwner,
        beforeValidation: (Vertex) -> Unit = {}
    ) {
        session.begin()
        try {
            val row = session.activeTransaction.newVertex(owner)
            row.setProperty("localEntityId", id)
            values.forEach { (field, value) -> row.setProperty(field, value) }
            beforeValidation(row)
            session.commit()
        } finally {
            if (session.isTxActive) session.rollback()
        }
    }

    private fun assertScalarRows(session: DatabaseSessionEmbedded, expected: List<Map<String, Any>>) {
        session.withTx {
            it.activeTransaction.query("select from $scalarOwner order by localEntityId").use { result ->
                val rows = result.vertexStream().map { row ->
                    scalarTypes.keys.associateWith { field -> row.getProperty<Any>(field) }
                }.toList()
                assertEquals(expected, rows)
            }
        }
    }

    private fun scalarInventory(provider: YTDBDatabaseProvider, expected: Set<String>): Map<String, Int> {
        assertCatalog(provider, "same-class scalar inventory", expected)
        return provider.withSession { session ->
            val owner = session.schema.getClass(scalarOwner)
            val coverage = owner.polymorphicCollectionIds.map { session.getCollectionNameById(it) }.toSet()
            expected.associateWith { name ->
                val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
                val field = name.removePrefix("${scalarOwner}_").removeSuffix("_unique")
                val type = scalarTypes[field] ?: PropertyType.LONG
                val collate = if (type == PropertyType.STRING) "ci" else "default"
                val property = owner.getProperty(field)
                assertEquals(scalarOwner, property.ownerClass.name, name)
                assertEquals(type, property.type, name)
                assertEquals(collate, property.collate.name, name)
                assertTrue(property.isMandatory && property.isNotNull, name)
                val definition = index.definition
                assertEquals(scalarOwner, definition.className, name)
                assertEquals(listOf(if (collate == "ci") "$field collate ci" else field), definition.fieldsToIndex, name)
                assertEquals(type.name, definition.types.single().name, name)
                assertEquals(collate, definition.collate.name, name)
                assertFalse(definition.isNullValuesIgnored, name)
                assertEquals(if (name.endsWith("_unique")) "UNIQUE" else "NOTUNIQUE", index.type, name)
                assertEquals(coverage, index.collections, name)
                index.indexId
            }
        }
    }

    private fun verifyQuotedField() = withModel(QuotedRoot, QuotedChild, QuotedSibling) {
        val names = listOf(QuotedRoot, QuotedChild, QuotedSibling).map { it.entityType }
        val expected = names.flatMap { listOf("${it}_localEntityId", "${it}_`other`_unique") }.toSet()
        for (candidate in listOf(false, true)) withStore("quoted-$candidate") { provider, store ->
            initialize(store, provider, candidate)
            assertCatalog(provider, "quoted candidate=$candidate", expected + if (candidate) reduced else full)
            provider.withSession { session ->
                for (owner in names) {
                    val cls = session.schema.getClass(owner)
                    for (field in listOf("`other`", "other")) {
                        val property = checkNotNull(cls.getProperty(field))
                        assertEquals(field, property.name)
                        assertEquals("INTEGER", property.type.name)
                        assertEquals(QuotedRoot.entityType, property.ownerClass.name)
                        assertEquals(field != "other", property.isMandatory)
                        assertEquals(field != "other", property.isNotNull)
                    }
                    val name = "${owner}_`other`_unique"
                    val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
                    assertEquals("UNIQUE", index.type, name)
                    assertEquals(owner, index.definition.className, name)
                    assertEquals(listOf("other"), index.definition.fieldsToIndex, name)
                    println("quoted candidate=$candidate $name fields=${index.definition.fieldsToIndex}")
                }
            }
        }
    }

    private fun verifyQualifiedStartupAndReopen() = withModel {
        println("engineJar=${DatabaseSessionEmbedded::class.java.protectionDomain.codeSource.location}")
        val original = withStore("original") { provider, store ->
            initialize(store, provider)
            assertCatalog(provider, "fresh full", full)
            inventory(provider, "fresh full", full)
        }
        val fresh = withStore("fresh") { provider, store ->
            initialize(store, provider, candidate = true)
            assertCatalog(provider, "fresh reduced", reduced)
            inventory(provider, "fresh reduced", reduced)
        }
        assertEquals(original.definitions.filterKeys { it in reduced }, fresh.definitions)
        withStore("fresh") { provider, store ->
            assertEquals(fresh, inventory(provider, "completed reopen before setup", reduced))
            initialize(store, provider, candidate = true)
            assertEquals(fresh, inventory(provider, "completed reopen after setup", reduced))
        }

        for (existingField in listOf(null, "k", "other")) {
            val directory = existingField ?: "ddl-only"
            val seed = withStore(directory) { provider, store ->
                interruptAfterDdl(store, provider)
                inventory(provider, "$directory DDL committed", emptySet())
                if (existingField == null) return@withStore null

                provider.withSession { session ->
                    session.begin()
                    session.schema.getClass(root).createIndex(
                        "${root}_k_unique", SchemaClass.INDEX_TYPE.UNIQUE, existingField
                    )
                    session.commit()
                }
                inventory(provider, "$directory seeded", setOf("${root}_k_unique"), existingField)
            }
            for (allowLegacy in if (existingField == "other") listOf(false, true) else listOf(true)) {
                withStore(directory, allowLegacy = allowLegacy) { provider, store ->
                    if (seed != null) {
                        assertEquals(seed, inventory(provider, "$directory before setup", seed.definitions.keys, existingField!!))
                    } else {
                        inventory(provider, "$directory before setup", emptySet())
                    }
                    if (existingField == "other") {
                        println("wrong-field start fallback=$allowLegacy")
                        assertStartupConflict("${root}_k_unique", "fields requested [k], installed [other]") {
                            initialize(store, provider, candidate = allowLegacy)
                        }
                        println("wrong-field end fallback=$allowLegacy")
                        assertCatalog(provider, "wrong field rejected", seed!!.definitions.keys)
                        assertEquals(seed, inventory(provider, "wrong field unchanged", seed.definitions.keys, "other"))
                    } else {
                        initialize(store, provider, candidate = true)
                        val actual = inventory(provider, "$directory reopen after setup", reduced)
                        assertEquals(fresh.definitions, actual.definitions)
                        if (seed != null) assertEquals(seed.ids.getValue("${root}_k_unique"), actual.ids.getValue("${root}_k_unique"))
                    }
                }
            }
        }
    }

    @Test
    fun modeledDifferentFieldCompetitor() {
        val base = HistoryBaseV2.entityType
        val firstLeaf = HistoryChildV2.entityType
        val secondLeaf = HistorySibling.entityType
        val history = familyNames(listOf(base, firstLeaf, secondLeaf))
        for (withCompetitor in listOf(false, true)) withModel(
            HistoryBaseV2, HistoryChildV2, if (withCompetitor) ModeledBucketChild else HistorySibling
        ) {
            val modeled = if (withCompetitor) history + "${secondLeaf}_bucket_unique" else history
            val expected = if (withCompetitor) modeled else modeled - setOf("${firstLeaf}_k_unique", "${secondLeaf}_k_unique")
            withStore("modeled-competitor-$withCompetitor") { provider, store ->
                initialize(store, provider, candidate = true)
                assertCatalog(provider, "modeled competitor=$withCompetitor", reduced + expected)
                inventory(provider, "modeled independent family", reduced)
            }
        }
    }

    @Test
    fun historicalOnlyScalarComposite() {
        val base = HistoryBaseV2.entityType
        val firstLeaf = HistoryChildV2.entityType
        val secondLeaf = HistorySibling.entityType
        val composite = "${firstLeaf}_bucket_k_unique"
        val seed = setOf("${base}_localEntityId", "${firstLeaf}_localEntityId", composite)
        val history = familyNames(listOf(base, firstLeaf, secondLeaf)) + composite
        val directories = listOf("history-public", "history-candidate")

        fun snapshot(provider: YTDBDatabaseProvider, expected: Set<String>): Map<String, Int> {
            assertCatalog(provider, "historical indexes", expected)
            return provider.withSession { session ->
                val manager = session.sharedContext.indexManager
                session.begin()
                (expected - full).associateWith { name ->
                    val index = checkNotNull(manager.getIndex(session, name))
                    val owner = listOf(base, firstLeaf, secondLeaf).single { name.startsWith("${it}_") }
                    val fields = if (name == composite) listOf("k", "bucket")
                    else listOf(name.removePrefix("${owner}_").removeSuffix("_unique"))
                    val coveredClasses = if (owner == base) {
                        setOf(base, firstLeaf) + if (history.all { it in expected }) setOf(secondLeaf) else emptySet()
                    } else setOf(owner)
                    val collections = coveredClasses.flatMap {
                        session.schema.getClass(it).collectionIds.map { id ->
                            checkNotNull(session.getCollectionNameById(id))
                        }
                    }.toSet()
                    val definition = index.definition
                    assertEquals(owner, definition.className, name)
                    assertEquals(fields, definition.fieldsToIndex, name)
                    assertEquals(fields.map { if (it == "localEntityId") "LONG" else "INTEGER" },
                        definition.types.map { it.name }, name)
                    assertEquals(if (name.endsWith("_unique")) "UNIQUE" else "NOTUNIQUE", index.type, name)
                    assertEquals("BTREE", index.algorithm, name)
                    val parts = if (name == composite) (definition as CompositeIndexDefinition).indexDefinitions
                    else listOf(definition)
                    assertEquals(fields.map { "default" }, parts.map { it.collate.name }, name)
                    assertEquals(collections, index.collections, name)
                    assertTrue(index.metadata.isNullOrEmpty(), name)
                    assertFalse(definition.isNullValuesIgnored, name)
                    assertEquals(false, definition.toMap(session)["nullValuesIgnored"], name)
                    index.indexId
                }.also { session.commit() }
            }
        }

        val seeded = withModel(HistoryBaseV1, HistoryChildV1, controls = emptyList()) {
            directories.associateWith { directory ->
                withStore(directory, autoIndex = false) { provider, store ->
                    initialize(store)
                    snapshot(provider, seed)
                }
            }
        }
        // The same V2 model without this installed composite reduces in the modeled control.
        withModel(HistoryBaseV2, HistoryChildV2, HistorySibling) {
            for ((i, directory) in directories.withIndex()) withStore(directory) { provider, store ->
                assertEquals(seeded.getValue(directory), snapshot(provider, seed))
                val candidate = i == 1
                initialize(store, provider, candidate)
                val controls = if (candidate) reduced else full
                inventory(provider, directory, controls)
                val after = snapshot(provider, history + controls)
                assertEquals(seeded.getValue(directory), after.filterKeys { it in seed })
                println("$directory preserved $composite id=${after.getValue(composite)}")
            }
        }
        verifyCaseVariant()
    }

    private fun verifyCaseVariant() {
        val leaf = CaseChild.entityType
        val historical = "${leaf}_K_unique"
        val requested = "${leaf}_k_unique"
        val directory = "historical-case-variant"
        val seed = withModel(CaseSeedRoot, CaseSeedChild, controls = emptyList()) {
            withStore(directory) { provider, store ->
                initialize(store)
                assertCatalog(provider, "case-variant seed", setOf("${CaseSeedRoot.entityType}_localEntityId", "${leaf}_localEntityId", historical))
                indexSnapshot(provider).getValue(historical)
            }
        }
        withModel(CaseRoot, CaseChild, CaseSibling) {
            val caseOwners = listOf(CaseRoot.entityType, leaf, CaseSibling.entityType)
            withStore("case-without-history") { provider, store ->
                initialize(store, provider, candidate = true)
                assertCatalog(provider, "case model without history reduces",
                    familyNames(caseOwners) - setOf(requested, "${CaseSibling.entityType}_k_unique") + reduced)
            }
            withStore(directory) { provider, store ->
                provider.withSession { session ->
                    val manager = session.sharedContext.indexManager
                    assertEquals(null, manager.getIndex(session, requested))
                    assertEquals(seed, indexSnapshot(session).getValue(historical))
                }
                initialize(store, provider, candidate = true)
                assertCatalog(provider, "case variant retained both copies", familyNames(caseOwners) + historical + reduced)
                assertEquals(seed, indexSnapshot(provider).getValue(historical))
                provider.withSession { session ->
                    val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, historical))
                    assertEquals("NOTUNIQUE", index.type)
                    assertEquals(leaf, index.definition.className)
                    assertEquals(listOf("K_unique"), index.definition.fieldsToIndex)
                    assertEquals(session.schema.getClass(leaf).collectionIds
                        .map { checkNotNull(session.getCollectionNameById(it)) }.toSet(), index.collections)
                    println("case variant preserved $historical id=${index.indexId}")
                }
            }
        }
    }

    @Test
    fun mixedInstalledDefinitions() = withModel(MixedIndexes) {
        val fresh = withStore("mixed") { provider, store ->
            initialize(store, provider, candidate = true)
            inventory(provider, "mixed fresh", reduced) to mixedInventory(provider, listOf("text", "code"))
        }

        val mixedOwner = MixedIndexes.entityType
        val compositeName = "${mixedOwner}_code_text_unique"
        val reversed = listOf("code", "text")
        val seed = withStore("mixed-conflict") { provider, store ->
            interruptAfterDdl(store, provider)
            seedIndex(provider, mixedOwner, compositeName, "UNIQUE", reversed)
        }
        for (allowLegacy in listOf(false, true)) withStore("mixed-conflict", allowLegacy = allowLegacy) { provider, store ->
            assertStartupConflict(compositeName, "fields requested [text, code], installed [code, text]") {
                initialize(store, provider, candidate = true)
            }
            assertEquals(seed, indexSnapshot(provider))
        }

        withStore("mixed") { provider, store ->
            assertEquals(fresh, inventory(provider, "mixed before reopen setup", reduced) to mixedInventory(provider, listOf("text", "code")))
            initialize(store, provider, candidate = true)
            assertEquals(fresh, inventory(provider, "mixed compatible reopen", reduced) to mixedInventory(provider, listOf("text", "code")))
        }

        val first = listOf("text", "code")
        try {
            MixedIndexes.includeReverse = true
            val both = withStore("mixed-both") { provider, store ->
                initialize(store, provider, candidate = true)
                assertCatalog(provider, "fresh planned-only alternate order", full + mixedInventory(provider, first).keys)
                indexSnapshot(provider)
            }
            withStore("mixed-both") { provider, store ->
                assertStartupConflict(compositeName, "fields requested [code, text], installed [text, code]") {
                    initialize(store, provider, candidate = true)
                }
                assertEquals(both, indexSnapshot(provider))
            }

            // Diagnostic only: nonempty metadata makes the matching order uncertain, not a hard conflict.
            for (reverse in listOf(false, true)) {
                val directory = "mixed-uncertain-$reverse"
                val uncertain = withStore(directory) { provider, store ->
                    interruptAfterDdl(store, provider)
                    seedIndex(provider, mixedOwner, compositeName, "UNIQUE", first, mapOf("fixtureUncertainty" to true))
                }
                MixedIndexes.includeReverse = reverse
                withStore(directory) { provider, store ->
                    if (reverse) {
                        assertStartupConflict(compositeName, "fields requested [code, text], installed [text, code]") {
                            initialize(store, provider, candidate = true)
                        }
                        assertEquals(uncertain, indexSnapshot(provider))
                    } else {
                        initialize(store, provider, candidate = true)
                        assertCatalog(provider, "uncertain matching order", full + mixedInventory(provider, first, uncertain = true).keys)
                        assertEquals(uncertain, indexSnapshot(provider).filterKeys { it in uncertain })
                    }
                }
            }
        } finally {
            MixedIndexes.includeReverse = false
        }
    }

    private fun mixedInventory(
        provider: YTDBDatabaseProvider, compositeFields: List<String>, uncertain: Boolean = false
    ): Map<String, Int> =
        provider.withSession { session ->
            val owner = MixedIndexes.entityType
            val requests = mapOf(
                "${owner}_text" to listOf("text"),
                "${owner}_code" to listOf("code"),
                "${owner}_localEntityId" to listOf("localEntityId"),
                "${owner}_code_text_unique" to compositeFields,
                "${owner}_safe_unique" to listOf("safe")
            )
            assertEquals(requests.keys, session.schema.indexes.filter { it.startsWith("${owner}_") }.toSet())
            requests.mapValues { (name, fields) ->
                val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
                val definition = index.definition
                assertEquals(owner, definition.className, name)
                assertEquals(fields.map { if (it == "text") "text collate ci" else it }, definition.fieldsToIndex, name)
                val parts = if (definition is CompositeIndexDefinition) definition.indexDefinitions else listOf(definition)
                assertEquals(fields.map { if (it == "text") "ci" else "default" }, parts.map { it.collate.name }, name)
                assertEquals(fields.map { mapOf("text" to "STRING", "code" to "INTEGER", "safe" to "INTEGER", "localEntityId" to "LONG").getValue(it) },
                    definition.types.map { it.name }, name)
                assertEquals(if (name.endsWith("_unique")) "UNIQUE" else "NOTUNIQUE", index.type, name)
                assertEquals("BTREE", index.algorithm, name)
                assertEquals(uncertain && fields.size > 1, !index.metadata.isNullOrEmpty(), name)
                assertFalse(definition.isNullValuesIgnored, name)
                assertEquals(session.schema.getClass(owner).polymorphicCollectionIds
                    .map { checkNotNull(session.getCollectionNameById(it)) }.toSet(), index.collections, name)
                index.indexId
            }
        }

    @Test
    fun completeBatchCollisions() {
        for ((type, shared, fields) in listOf(
            Triple(ScalarCollision, "a_b_unique", listOf("a", "b")),
            Triple(LinkCollision, "out_b_link_z_unique", listOf("out_b_link by value", "z"))
        )) withModel(type, *if (type == LinkCollision) arrayOf(IndexRoot) else emptyArray()) {
            val name = "${type.entityType}_$shared"
            // A link and a scalar requesting the same name conflict even with an empty catalog.
            fun assertPlanConflict(attempt: () -> Unit) {
                val failure = assertFailsWith<IllegalStateException>(block = attempt)
                assertTrue(failure.message.orEmpty().contains(name))
            }
            val seed = withStore("${type.entityType}-seed") { provider, store ->
                interruptAfterDdl(store, provider)
                seedIndex(provider, type.entityType, name, "NOTUNIQUE", listOf(shared))
            }
            for (allowLegacy in listOf(false, true)) {
                withStore("${type.entityType}-seed", allowLegacy = allowLegacy) { provider, store ->
                    if (type == LinkCollision) assertPlanConflict { initialize(store) }
                    else assertStartupConflict(name, "kind requested UNIQUE, installed NOTUNIQUE") { initialize(store) }
                    assertEquals(seed, indexSnapshot(provider))
                }
                fun absent(candidate: Boolean) = withStore(
                    "${type.entityType}-$allowLegacy-$candidate", allowLegacy = allowLegacy
                ) { provider, store ->
                    println("collision start $name fallback=$allowLegacy candidate=$candidate")
                    if (type == LinkCollision) assertPlanConflict { initialize(store, provider, candidate) }
                    else {
                        val failure = assertFailsWith<IndexException> { initialize(store, provider, candidate) }
                        assertTrue(failure.message.orEmpty().contains(name))
                    }
                    assertCatalog(provider, "collision rollback", emptySet())
                }
                absent(false)
                absent(true)
            }
            withStore("${type.entityType}-noncollision", autoIndex = false) { provider, store ->
                initialize(store, provider, candidate = true)
                assertEquals(fields, indexSnapshot(provider).getValue(name).second)
                inventory(provider, "noncollision permits reduction", reduced)
            }
        }
    }

    private fun assertStartupConflict(name: String, difference: String, attempt: () -> Unit) {
        val failure = assertFailsWith<IllegalStateException>(block = attempt)
        assertEquals("Installed index '$name' conflicts with startup request: $difference", failure.message)
        println(failure.message)
    }

    private fun seedIndex(
        provider: YTDBDatabaseProvider, owner: String, name: String, kind: String, fields: List<String>,
        metadata: Map<String, Any>? = null
    ) = provider.withSession { session ->
        session.begin()
        session.schema.getClass(owner).createIndex(name, kind, null, metadata, *fields.toTypedArray())
        session.commit()
        val installed = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
        assertEquals(kind, installed.type)
        assertEquals(metadata, installed.metadata?.takeUnless { it.isEmpty() })
        val seed = indexSnapshot(session)
        assertEquals(fields, seed.getValue(name).second.map { it.substringBefore(" collate ") })
        seed
    }

    private fun indexSnapshot(provider: YTDBDatabaseProvider) = provider.withSession { indexSnapshot(it) }

    private fun indexSnapshot(session: DatabaseSessionEmbedded) = session.schema.indexes.associateWith { name ->
        val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
        index.indexId to index.definition.fieldsToIndex
    }

    @Test
    fun ordinaryStartupFailureAndRetry() = withModel {
        for ((strict, candidate) in listOf(true to true, false to false, false to true)) {
            val directory = "retry-$strict-$candidate"
            val survivingChild = if (candidate) setOf("${child}_localEntityId") else familyNames(listOf(child))
            withStore(directory) { provider, store ->
                interruptAfterDdl(store, provider)
                assertCatalog(provider, "$directory DDL committed", emptySet())
                provider.withSession { session ->
                    session.begin()
                    val populated = if (strict) listOf(child, sibling) else listOf(root, sibling)
                    populated.forEachIndexed { n, owner ->
                        session.activeTransaction.newVertex(owner).apply {
                            setProperty("localEntityId", n.toLong())
                            setProperty("k", 42)
                        }
                    }
                    session.commit()
                }
            }
            var partial: Inventory? = null
            repeat(2) { attempt ->
                withStore(directory, allowLegacy = !strict) { provider, store ->
                    val uniqueName = "${root}_k_unique"
                    if (strict) {
                        val error = assertFailsWith<IndexException> { initialize(store, provider, true) }
                        assertTrue(error.message.orEmpty().contains("YTDB-1064"))
                        assertTrue(error.message.orEmpty().contains("'$uniqueName'"))
                    } else {
                        val error = assertFailsWith<RecordDuplicatedException> {
                            initialize(store, provider, candidate)
                        }
                        assertEquals(uniqueName, error.indexName)
                        assertEquals(42, error.key)
                        assertTrue(error.suppressed.isEmpty())
                        println("$directory attempt=$attempt duplicate ${error.indexName} key=${error.key}")
                    }
                    val expected = if (strict) emptySet() else survivingChild
                    assertCatalog(provider, "$directory failed attempt=$attempt", expected)
                    val actual = inventory(provider, "$directory failed attempt=$attempt", expected)
                    if (attempt == 0) partial = actual else assertEquals(partial, actual)
                    provider.withSession { session ->
                        assertFalse(session.schema.indexExists(uniqueName))
                        assertEquals(null, session.sharedContext.indexManager.getIndex(session, uniqueName))
                    }
                }
            }
            val expected = if (candidate) reduced else full
            val recovered = withStore(directory, allowLegacy = !strict) { provider, store ->
                provider.withSession { session ->
                    session.begin()
                    if (strict) {
                        session.activeTransaction.command("delete vertex $child")
                        session.activeTransaction.command("delete vertex $sibling")
                    } else {
                        session.activeTransaction.command("update $sibling set k = 43 where localEntityId = 1")
                    }
                    session.commit()
                }
                initialize(store, provider, candidate)
                assertCatalog(provider, "$directory corrected retry", expected)
                val actual = inventory(provider, "$directory corrected retry", expected)
                val survivors = checkNotNull(partial)
                assertEquals(survivors.ids, actual.ids.filterKeys { it in survivors.ids })
                assertEquals(survivors.definitions, actual.definitions.filterKeys { it in survivors.definitions })
                if (!strict) assertRecoveredKeys(provider)
                actual
            }
            withStore(directory) { provider, _ ->
                assertEquals(recovered, inventory(provider, "$directory persisted", expected))
                if (!strict) assertRecoveredKeys(provider)
            }
        }
    }

    private fun assertRecoveredKeys(provider: YTDBDatabaseProvider) = provider.withSession { session ->
        session.begin()
        val rows = session.activeTransaction.query("select from $root").use { result ->
            result.vertexStream().map { checkNotNull(it.getProperty<Int>("k")) to it.identity }.toList()
        }
        assertEquals(listOf(42, 43), rows.map { it.first }.sorted())
        val unique = checkNotNull(session.sharedContext.indexManager.getIndex(session, "${root}_k_unique"))
        for ((key, rid) in rows) assertEquals(listOf(rid), unique.getRids(session, key).use { it.toList() })
        session.commit()
    }

    private fun <T> withModel(
        vararg extra: XdEntityType<*>, controls: List<XdEntityType<*>> = types, block: () -> T
    ): T {
        val previousHierarchy = XdModel.hierarchy.toMap()
        XdModel.hierarchy.clear()
        try {
            XdModel.registerNodes(*(controls + extra).toTypedArray())
            return block()
        } finally {
            XdModel.hierarchy.clear()
            XdModel.hierarchy.putAll(previousHierarchy)
        }
    }

    open class PairNamespace(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairNamespace>()
    }

    abstract class PairOwner(entity: Entity) : PairNamespace(entity) {
        companion object : XdNaturalEntityType<PairOwner>()
        var number by xdRequiredIntProp(unique = true)
    }

    class PairLeft(entity: Entity) : PairOwner(entity) {
        companion object : XdNaturalEntityType<PairLeft>(), XdInheritedScalarIndexes<PairLeft> {
            override var nonUniqueIndexedProperties = emptyList<KProperty1<in PairLeft, *>>()
        }
    }

    class PairRight(entity: Entity) : PairOwner(entity) {
        companion object : XdNaturalEntityType<PairRight>() {
            var independentlyUnique = false
            override val compositeIndices
                get() = if (independentlyUnique) listOf(listOf(PairRight::number)) else emptyList()
        }
    }

    private val pairOwners = listOf("PairOwner", "PairLeft", "PairRight")
    private val pairOwnerUnique = "PairOwner_number_unique"
    private val pairLocals = (pairOwners + "PairNamespace").mapTo(HashSet()) { "${it}_localEntityId" }
    private val pairChildren = listOf("PairLeft", "PairRight").flatMap { listOf("${it}_number", "${it}_number_unique") }.toSet()
    private val pairRetained = pairLocals + pairOwnerUnique
    private val pairBaseline = pairRetained + pairChildren
    private val pairFull = pairBaseline + "PairOwner_number"

    private fun pairInventory(provider: YTDBDatabaseProvider, expected: Set<String>, phase: String): Map<String, Int> {
        assertCatalog(provider, phase, expected)
        return provider.withSession { session ->
            expected.associateWith { name ->
                val owner = name.substringBefore('_')
                val local = name.endsWith("_localEntityId")
                val unique = name.endsWith("_unique")
                val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
                assertEquals(if (unique) "UNIQUE" else "NOTUNIQUE", index.type)
                assertEquals(listOf(if (local) "localEntityId" else "number"), index.definition.properties)
                assertEquals(if (local) "LONG" else "INTEGER", index.definition.types.single().name)
                assertEquals(owner, index.definition.className)
                assertEquals("default", index.definition.collate.name)
                assertFalse(index.definition.isNullValuesIgnored)
                assertEquals("BTREE", index.algorithm)
                val coveredClasses = when (owner) {
                    "PairNamespace" -> (pairOwners + owner).toSet()
                    "PairOwner" -> pairOwners.toSet()
                    else -> setOf(owner)
                }
                val coveredNames = coveredClasses.flatMap { cls ->
                    session.schema.getClass(cls).collectionIds.map { checkNotNull(session.getCollectionNameById(it)) }
                }.toSet()
                assertEquals(coveredNames, index.collections, name)
                index.indexId
            }
        }

    }

    @Test
    fun inheritedUniquePairFreshAndPopulatedReopen() = withModel(PairLeft, PairRight, controls = emptyList()) {
        withStore("pair-full") { provider, store ->
            // The ordinary exact baseline has the two copies on each child. The full seam
            // additionally builds the parent NOTUNIQUE, which the existing selector omits.
            // The fixture initializer replaces the original model.
            initialize(store, provider)
            pairInventory(provider, pairFull, "full")
        }
        for (strict in listOf(false, true)) {
            val name = "pair-reopen-$strict"
            lateinit var idSnapshot: Map<String, Int>
            withStore(name, allowLegacy = !strict) { provider, store ->
                val work = observeWork(store)
                initialize(store)
                assertEquals(pairFull.associateWith { if (it in pairLocals) 2 else 1 }, work.submissions.groupingBy { it.first }.eachCount())
                assertEquals(pairRetained, work.builds.toSet())
                idSnapshot = pairInventory(provider, pairRetained, "fresh $name")
                provider.withSession { session ->
                    session.withTx {
                        for ((position, owner) in pairOwners.drop(1).withIndex()) {
                            it.activeTransaction.newVertex(owner).apply {
                                setProperty("localEntityId", position.toLong())
                                setProperty("number", position + 10)
                            }
                        }
                    }
                }
            }
            withStore(name, allowLegacy = !strict) { provider, store ->
                initialize(store)
                assertEquals(idSnapshot, pairInventory(provider, pairRetained, "populated $name"))
                provider.withSession { session ->
                    session.withTx {
                        val rows = it.activeTransaction.query("select from PairOwner order by number").use { rs ->
                            rs.vertexStream().map { vertex -> vertex.getProperty<Int>("number") }.toList()
                        }
                        assertEquals(listOf(10, 11), rows)
                    }
                }
            }
        }
    }

    @Test
    fun inheritedUniquePairRetainsInstalledAndExplicitRequests() {
        withModel(PairLeft, PairRight, controls = emptyList(), block = ::verifyPairRetention)
    }

    private fun verifyPairRetention() {
        val seed = withStore("pair-partially-installed") { provider, store ->
            interruptAfterDdl(store, provider)
            seedIndex(provider, "PairLeft", "PairLeft_number", "NOTUNIQUE", listOf("number"))
            seedIndex(provider, "PairRight", "PairRight_number_unique", "UNIQUE", listOf("number"))
        }
        withStore("pair-partially-installed") { provider, store ->
            initialize(store)
            val existingCopies = setOf("PairLeft_number", "PairRight_number_unique")
            val installed = pairInventory(provider, pairRetained + existingCopies, "partially installed")
            for (name in existingCopies) {
                assertEquals(seed.getValue(name).first, installed.getValue(name))
            }
        }
        PairLeft.nonUniqueIndexedProperties = listOf(PairLeft::number)
        try {
            withStore("pair-explicit") { provider, store ->
                val work = observeWork(store)
                initialize(store)
                val protected = setOf("PairLeft_number", "PairLeft_number_unique")
                assertEquals(listOf(false, true), work.submissions.filter { it.first == "PairLeft_number" }.map { it.second })
                pairInventory(provider, pairRetained + protected, "explicit child request")
                assertEquals(listOf("PairLeft_number"), work.active)
            }
        } finally {
            PairLeft.nonUniqueIndexedProperties = emptyList()
        }
        PairRight.independentlyUnique = true
        try {
            withStore("pair-independent-unique") { provider, store ->
                val work = observeWork(store)
                initialize(store)
                assertEquals(2, work.submissions.count { it.first == "PairRight_number_unique" })
                pairInventory(provider, pairRetained + setOf("PairRight_number", "PairRight_number_unique"),
                    "independent UNIQUE child request")
            }
        } finally {
            PairRight.independentlyUnique = false
        }
    }

    open class SpanRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<SpanRoot>()
        open var number by xdIntProp()
        var label by xdStringProp()
        var upper by xdNullableProp<SpanRoot, Int>(dbName = "Number", indexed = false)
    }

    open class SpanMiddle(entity: Entity) : SpanRoot(entity) {
        companion object : XdNaturalEntityType<SpanMiddle>()
    }

    open class SpanLeaf(entity: Entity) : SpanMiddle(entity) {
        companion object : XdNaturalEntityType<SpanLeaf>(), XdInheritedScalarIndexes<SpanLeaf> {
            override var nonUniqueIndexedProperties = emptyList<KProperty1<in SpanLeaf, *>>()
        }
    }

    class SpanSibling(entity: Entity) : SpanMiddle(entity) {
        companion object : XdNaturalEntityType<SpanSibling>()
    }

    class SpanDeep(entity: Entity) : SpanLeaf(entity) {
        companion object : XdNaturalEntityType<SpanDeep>()
    }

    class SpanAlias(entity: Entity) : SpanMiddle(entity) {
        companion object : XdNaturalEntityType<SpanAlias>()
        var alternate by xdIntProp(dbName = "number")
    }

    class SpanOverride(entity: Entity) : SpanMiddle(entity) {
        companion object : XdNaturalEntityType<SpanOverride>()
        override var number: Int
            get() = super.number
            set(value) { super.number = value }
    }

    @Test
    fun twoHopKeepsCopiesForAliasesAndAlternateGetters() = withModel(SpanAlias, SpanOverride, controls = spanTypes) {
        withStore("two-hop-modeled-mismatch") { provider, store ->
            initialize(store)
            assertCatalog(provider, "modeled ambiguity", spanRetained + setOf(
                "SpanAlias_localEntityId", "SpanAlias_number", "SpanOverride_localEntityId", "SpanOverride_number"
            ))
        }
    }

    private val spanFields = mapOf("label" to "STRING", "number" to "INTEGER")
    // Keep the two-hop startup fixtures free of deeper candidates: on reopen those restore the full batch.
    private val spanTypes = listOf(SpanRoot, SpanMiddle, SpanLeaf, SpanSibling)
    private val spanOwners = spanTypes.map { it.entityType }
    private val spanCopies = listOf("SpanLeaf", "SpanSibling").flatMap { owner ->
        spanFields.keys.map { "${owner}_$it" }
    }.toSet()
    private val spanRetained = spanOwners.map { "${it}_localEntityId" }.toSet() +
        spanFields.keys.map { "SpanRoot_$it" }

    private fun spanInventory(provider: YTDBDatabaseProvider, expected: Set<String>): Map<String, Int> {
        assertCatalog(provider, "two-hop inventory", expected)
        return provider.withSession { session ->
            expected.associateWith { name ->
                val (owner, field) = name.split('_')
                val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
                val cls = session.schema.getClass(owner)
                assertEquals(owner, index.definition.className)
                assertEquals(listOf(field), index.definition.properties)
                assertEquals(spanFields[field] ?: "LONG", index.definition.types.single().name)
                assertEquals(if (field == "label") "ci" else "default", index.definition.collate.name)
                assertEquals("NOTUNIQUE", index.type)
                assertFalse(index.definition.isNullValuesIgnored)
                assertEquals(cls.polymorphicCollectionIds.map { session.getCollectionNameById(it) }.toSet(), index.collections)
                if (owner == "SpanRoot") {
                    assertEquals(spanOwners.toSet(), cls.polymorphicCollectionIds.map {
                        checkNotNull(session.schema.getClassByCollectionId(it)).name
                    }.toSet())
                }
                index.indexId
            }
        }
    }

    @Test
    fun twoHopFreshAndPopulatedReopen() = withModel(controls = spanTypes) {
        for (allowLegacy in listOf(false, true)) {
            val directory = "two-hop-$allowLegacy"
            val before = withStore(directory, allowLegacy = allowLegacy) { provider, store ->
                val work = observeWork(store)
                initialize(store)
                assertEquals(spanCopies, work.submissions.map { it.first }.toSet().intersect(spanCopies))
                assertEquals(spanRetained, work.builds.toSet())
                provider.withSession { session ->
                    for ((i, owner) in spanOwners.withIndex()) {
                        insertScalar(session, mapOf("number" to 7, "label" to if (i % 2 == 0) "Alpha" else "aLPHA"),
                            i + 1L, owner)
                    }
                    insertScalar(session, mapOf("number" to 7, "label" to "Alpha"), 5, "SpanLeaf")
                    insertScalar(session, emptyMap(), 6, "SpanLeaf")
                }
                spanInventory(provider, spanRetained)
            }
            withStore(directory, allowLegacy = allowLegacy) { provider, store ->
                val work = observeWork(store)
                initialize(store)
                // Strict mode passes installed requests to the builder, which skips them by exact name.
                assertEquals(if (allowLegacy) emptySet() else spanRetained, work.builds.toSet())
                assertTrue(work.submissions.map { it.first }.containsAll(spanCopies))
                assertEquals(before, spanInventory(provider, spanRetained))
                val scopes = mapOf(
                    "SpanRoot" to listOf(1L, 2L, 3L, 4L, 5L),
                    "SpanMiddle" to listOf(2L, 3L, 4L, 5L),
                    "SpanLeaf" to listOf(3L, 5L), "SpanSibling" to listOf(4L)
                )
                store.transactional(readonly = true) {
                    for ((owner, ids) in scopes) {
                        for ((field, value) in listOf("number" to 7, "label" to "alpha")) {
                            val rows = store.queryEngine.query(owner, eq(field, value))
                            assertEquals(ids, rows.map { it.id.localId }.sorted(), "$owner.$field")
                        }
                        val rows = store.queryEngine.query(owner, eq("number", null))
                        assertEquals(if (owner == "SpanSibling") emptyList() else listOf(6L),
                            rows.map { it.id.localId }, "$owner.number missing")
                    }
                }
                provider.withSession { session ->
                    session.withTx {
                        for ((owner, ids) in scopes) {
                            assertSpanIds(it, owner, "number = 7 order by localEntityId", ids)
                            assertSpanIds(it, owner, "label = 'alpha' order by localEntityId", ids)
                            assertSpanIds(it, owner, "label like 'Al%' order by localEntityId", ids)
                            assertSpanIds(it, owner, "number between 6 and 8 order by localEntityId desc limit 1", ids.takeLast(1))
                            assertSpanIds(it, owner, "number is null order by localEntityId",
                                if (owner == "SpanSibling") emptyList() else listOf(6L))
                        }
                    }
                }
            }
        }
    }


    private fun assertSpanIds(session: DatabaseSessionEmbedded, owner: String, suffix: String, expected: List<Long>) {
        session.activeTransaction.query("select from $owner where $suffix").use { rows ->
            assertEquals(expected, rows.vertexStream().map { it.getProperty<Long>("localEntityId") }.toList(), "$owner: $suffix")
        }
    }

    @Test
    fun twoHopCollisionsAndVisibility() = withModel(controls = spanTypes) {
        withStore("two-hop-visibility") { provider, store ->
            initialize(store)
            spanInventory(provider, spanRetained)
            val prefix = "x".repeat(10_000)
            val left = prefix + "a"
            val right = prefix + "b"
            val absent = prefix + "c"
            provider.withSession { writer ->
                val index = checkNotNull(writer.sharedContext.indexManager.getIndex(writer, "SpanRoot_label"))
                val length = index.keyPrefixLength()
                assertTrue(length in 1 until prefix.length)
                assertEquals(setOf(prefix.take(length)), listOf(left, right, absent).map {
                    (index.definition.collate.transform(it) as String).take(length)
                }.toSet())
                insertScalar(writer, mapOf("label" to left, "number" to 1), 10, "SpanLeaf")
                insertScalar(writer, mapOf("label" to "Beta", "number" to 2), 11, "SpanSibling")
                fun reads(session: DatabaseSessionEmbedded, changed: Boolean) {
                    for ((owner, leftIds, rightIds) in listOf(
                        Triple("SpanRoot", listOf(10L), if (changed) listOf(11L, 12L) else emptyList()),
                        Triple("SpanMiddle", listOf(10L), if (changed) listOf(11L, 12L) else emptyList()),
                        Triple("SpanLeaf", listOf(10L), if (changed) listOf(12L) else emptyList()),
                        Triple("SpanSibling", emptyList(), if (changed) listOf(11L) else emptyList())
                    )) {
                        assertSpanIds(session, owner, "label = '$left' order by localEntityId", leftIds)
                        assertSpanIds(session, owner, "label = '$right' order by localEntityId", rightIds)
                        assertSpanIds(session, owner, "label = '$absent'", emptyList())
                    }
                }
                fun independent(changed: Boolean) = provider.withSession { reader ->
                    assertTrue(reader !== writer)
                    reader.withTx { reads(it, changed) }
                }
                for (commit in listOf(false, true)) {
                    writer.begin()
                    try {
                        writer.activeTransaction.command("update SpanSibling set label = '$right', number = 1 where localEntityId = 11")
                        writer.activeTransaction.newVertex("SpanLeaf").apply {
                            setProperty("label", right)
                            setProperty("number", 1)
                            setProperty("localEntityId", 12L)
                        }
                        reads(writer, true)
                        independent(false)
                        if (commit) writer.commit() else writer.rollback()
                    } finally {
                        if (writer.isTxActive) writer.rollback()
                    }
                    independent(commit)
                }
            }
        }
    }

    @Test
    fun twoHopInstalledAndExplicitStay() = withModel(controls = spanTypes) {
        val installed = "SpanLeaf_label"
        val seed = withStore("two-hop-installed") { provider, store ->
            interruptAfterDdl(store, provider)
            seedIndex(provider, "SpanLeaf", installed, "NOTUNIQUE", listOf("label")).getValue(installed).first
        }
        withStore("two-hop-installed") { provider, store ->
            initialize(store)
            assertEquals(seed, spanInventory(provider, spanRetained + installed).getValue(installed))
        }
        SpanLeaf.nonUniqueIndexedProperties = listOf(SpanLeaf::number)
        try {
            withStore("two-hop-explicit") { provider, store ->
                val work = observeWork(store)
                initialize(store)
                assertEquals(listOf(false, true), work.submissions.filter { it.first == "SpanLeaf_number" }.map { it.second })
                assertEquals(listOf("SpanLeaf_number"), work.active)
                spanInventory(provider, spanRetained + "SpanLeaf_number")
                Unit
            }
        } finally {
            SpanLeaf.nonUniqueIndexedProperties = emptyList()
        }
    }

    @Test
    fun twoHopPendingBackingInMixedRoutesAndRetainedFailure() = withModel(ScalarKeys, controls = spanTypes) {
        val directory = "two-hop-retry"
        val failed = "${scalarOwner}_intKey_unique"
        val retained = spanRetained + scalarIndexes
        val omissions = spanCopies + spanFields.keys.map { "SpanMiddle_$it" } + scalarTypes.keys.map { "${scalarOwner}_$it" }
        val expectedRoutes = withStore(directory) { provider, store ->
            interruptAfterDdl(store, provider)
            provider.withSession {
                insertScalar(it, mapOf("number" to 7, "label" to "Alpha"), 10, "SpanLeaf")
                insertScalar(it, scalarValues(1, false, "Beta"), 1)
                insertScalar(it, scalarValues(2, true, "Gamma") + ("intKey" to 1), 2)
                it.withTx { tx ->
                    val plan = tx.planIndexCreation(tx.applySchema(store.modelMetaData, true))
                    listOf(true to plan.transactional, false to plan.nonTransactional).map { (transactional, bucket) ->
                        transactional to bucket.values.flatten().map { it.indexName }.filterNot { it in omissions }
                    }
                }
            }
        }
        withStore(directory, allowLegacy = false) { provider, store ->
            assertTrue(assertFailsWith<IndexException> { initialize(store) }.message.orEmpty().contains("YTDB-1064"))
            assertCatalog(provider, "strict rollback", emptySet())
        }
        val partial = withStore(directory) { provider, store ->
            val work = observeWork(store)
            val duplicate = assertFailsWith<RecordDuplicatedException> { initialize(store) }
            assertEquals(failed, duplicate.indexName)
            assertEquals(1, duplicate.key)
            assertTrue(duplicate.suppressed.isEmpty())
            assertEquals(expectedRoutes, work.routes)
            assertEquals(retained, work.builds.toSet())
            val (transactional, legacy) = expectedRoutes.map { it.second }
            assertEquals(listOf("SpanSibling_localEntityId"), transactional)
            assertTrue(failed in legacy)
            assertCatalog(provider, "transactional bucket and legacy prefix",
                (transactional + legacy.takeWhile { it != failed }).toSet())
            provider.withSession { session ->
                session.withTx { it.activeTransaction.command("update $scalarOwner set intKey = 2 where localEntityId = 2") }
            }
            indexSnapshot(provider)
        }
        withStore(directory) { provider, store ->
            initialize(store)
            assertCatalog(provider, "retry", retained)
            assertEquals(partial, indexSnapshot(provider).filterKeys { it in partial })
            provider.withSession { session -> session.withTx {
                assertSpanIds(it, "SpanLeaf", "number = 7", listOf(10L))
            } }
        }
    }

    @Test
    fun installedCasePeersDoNotChangeTwoHopTarget() =
        withModel(ScalarKeys, controls = spanTypes) {
            val historical = "SpanLeaf_Number"
            for (collides in listOf(false, true)) {
                val directory = "two-hop-case-$collides"
                val name = if (collides) historical else "historicalLabel"
                val seed = withStore(directory) { provider, store ->
                    interruptAfterDdl(store, provider)
                    if (!collides) seedIndex(provider, "SpanLeaf", "HistoricalLabel", "NOTUNIQUE", listOf("number"))
                    seedIndex(provider, "SpanLeaf", name, "NOTUNIQUE", listOf("number"))
                }
                withStore(directory) { provider, store ->
                    initialize(store)
                    val additional = if (collides) emptySet() else setOf("HistoricalLabel")
                    assertCatalog(provider, "two-hop folded peer", spanRetained + name + scalarIndexes + additional)
                    assertEquals(seed, indexSnapshot(provider).filterKeys { it in seed })
                }
            }
        }

    @Test
    fun modelDerivedScalarIndexesStayStableOnPopulatedReopen() =
        withModel(DeepLeft, DeepRight, ScalarKeys, controls = emptyList()) {
            val retained = deepOwners.map { "${it}_localEntityId" }.toSet() +
                setOf("DeepRoot_key_unique", "DeepRoot_bucket") + scalarIndexes
            for (allowLegacy in listOf(false, true)) {
                val directory = "deep-reopen-$allowLegacy"
                val (desired, catalog) = withStore(directory, allowLegacy = allowLegacy) { provider, store ->
                    val work = observeWork(store)
                    initMetaData(XdModel.hierarchy, store)
                    assertCatalog(provider, "deep first setup (legacy=$allowLegacy)", retained)
                    assertDeepBackings(provider)
                    provider.withSession {
                        insertScalar(it, mapOf("key" to 11, "bucket" to 7), 1, "DeepLeft")
                        insertScalar(it, mapOf("key" to 12, "bucket" to 7), 2, "DeepRight")
                    }
                    work.desired to indexSnapshot(provider)
                }
                withStore(directory, allowLegacy = allowLegacy) { provider, store ->
                    val work = observeWork(store)
                    initMetaData(XdModel.hierarchy, store)
                    assertEquals(desired, work.desired)
                    assertCatalog(provider, "deep reopen (legacy=$allowLegacy)", retained)
                    assertEquals(catalog, indexSnapshot(provider))
                    assertTrue(work.builds.all { it in catalog })
                    assertDeepBackings(provider)
                    provider.withSession { session ->
                        session.withTx { assertSpanIds(it, "DeepRoot", "bucket = 7 order by localEntityId", listOf(1L, 2L)) }
                        val duplicate = assertFailsWith<RecordDuplicatedException> {
                            insertScalar(session, mapOf("key" to 11, "bucket" to 8), 3, "DeepRight")
                        }
                        assertEquals("DeepRoot_key_unique", duplicate.indexName)
                    }
                }
            }
        }

    private object DeepStore : StoreContainer {
        val current = ThreadLocal<TransientEntityStore>()
        override val store: TransientEntityStore get() = checkNotNull(current.get())
    }

    open class DeepRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DeepRoot>(storeContainer = DeepStore)
        var key by xdRequiredIntProp(unique = true)
        open var bucket by xdIntProp()
    }

    open class DeepA(entity: Entity) : DeepRoot(entity) {
        companion object : XdNaturalEntityType<DeepA>(storeContainer = DeepStore)
    }

    open class DeepB(entity: Entity) : DeepRoot(entity) {
        companion object : XdNaturalEntityType<DeepB>(storeContainer = DeepStore)
    }

    open class DeepAA(entity: Entity) : DeepA(entity) {
        companion object : XdNaturalEntityType<DeepAA>(storeContainer = DeepStore)
    }

    open class DeepBB(entity: Entity) : DeepB(entity) {
        companion object : XdNaturalEntityType<DeepBB>(storeContainer = DeepStore)
    }

    class DeepLeft(entity: Entity) : DeepAA(entity) {
        companion object : XdNaturalEntityType<DeepLeft>(storeContainer = DeepStore)
    }

    class DeepRight(entity: Entity) : DeepBB(entity) {
        companion object : XdNaturalEntityType<DeepRight>(storeContainer = DeepStore)
    }

    private fun <T> withFreshDeepSetup(
        name: String, allowLegacy: Boolean, path: File = temporaryFolder.root,
        beforeIndices: (YTDBDatabaseProvider) -> Unit = {},
        block: (YTDBDatabaseProvider, TransientEntityStoreImpl, SchemaWork) -> T
    ): T = openStore(path, name, autoIndex = true, allowLegacy = allowLegacy, createOnly = true).use { (provider, store) ->
        val work = observeWork(store)
        val init = Class.forName("kotlinx.dnq.util.DNQMetaDataUtilKt").getDeclaredMethod(
            "initMetaData", Map::class.java, TransientEntityStoreImpl::class.java, Function0::class.java,
            CompleteDeclarationCapture::class.java
        )
        init.isAccessible = true
        val before: () -> Unit = { beforeIndices(provider) }
        init.invoke(null, XdModel.hierarchy, store, before, null)
        block(provider, store, work)
    }

    private val deepOwners = listOf("DeepRoot", "DeepA", "DeepB", "DeepAA", "DeepBB", "DeepLeft", "DeepRight")
    private val depthOmissions = setOf("DeepAA_key", "DeepAA_key_unique", "DeepBB_key", "DeepBB_key_unique",
        "DeepLeft_key", "DeepLeft_key_unique", "DeepRight_key", "DeepRight_key_unique", "DeepLeft_bucket", "DeepRight_bucket")

    internal fun withDeepVerification(
        path: File, allowLegacy: Boolean, block: (TransientEntityStoreImpl) -> Unit
    ) = withModel(DeepLeft, DeepRight, controls = emptyList()) {
        withFreshDeepSetup("deep-verification", allowLegacy, path) { provider, store, _ ->
            assertDeepBackings(provider)
            val previous = DeepStore.current.get()
            DeepStore.current.set(store)
            try {
                block(store)
            } finally {
                if (previous == null) DeepStore.current.remove() else DeepStore.current.set(previous)
            }
        }
    }

    private fun assertDeepBackings(provider: YTDBDatabaseProvider, extraOwners: List<String> = emptyList()) = provider.withSession { session ->
        val names = session.schema.indexes
        assertTrue(names.intersect(depthOmissions).isEmpty())
        val collections = (deepOwners + extraOwners).flatMap { owner ->
            session.schema.getClass(owner).collectionIds.map { id -> checkNotNull(session.getCollectionNameById(id)) }
        }.toSet()
        for ((field, unique) in listOf("key" to true, "bucket" to false)) {
            val name = "DeepRoot_${field}${if (unique) "_unique" else ""}"
            val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
            assertEquals(if (unique) "UNIQUE" else "NOTUNIQUE", index.type)
            assertEquals("DeepRoot", index.definition.className)
            assertEquals(listOf(field), index.definition.properties)
            assertEquals(listOf(PropertyTypeInternal.INTEGER), index.definition.types.toList())
            assertEquals<Class<*>>(DefaultCollate::class.java, index.definition.collate.javaClass)
            assertFalse(index.definition.isNullValuesIgnored)
            assertEquals(collections, index.collections)
            assertFalse(index.isRebuilding)
            assertTrue(index.indexId >= 0)
        }
    }

    @Test
    fun depthIndependentFirstSetupPreservesRoutedOrderAndBackings() = withModel(DeepLeft, DeepRight, controls = emptyList()) {
        val localIds = deepOwners.map { "${it}_localEntityId" }.toSet()
        val retained = localIds + setOf("DeepRoot_key_unique", "DeepRoot_bucket")
        val earlierOmissions = setOf(
            "DeepRoot_key", "DeepA_key", "DeepA_key_unique", "DeepB_key", "DeepB_key_unique",
            "DeepA_bucket", "DeepB_bucket", "DeepAA_bucket", "DeepBB_bucket"
        )
        val omissions = earlierOmissions + depthOmissions
        val originalNames = retained + omissions
        val submissions = originalNames.associate { (it to false) to if (it in localIds) 2 else 1 }
        for (allowLegacy in listOf(false, true)) {
            val mode = if (allowLegacy) "fallback enabled" else "strict"
            openStore(
                temporaryFolder.root, "deep-public-$allowLegacy", autoIndex = true,
                allowLegacy = allowLegacy, createOnly = true
            ).use { (provider, store) ->
                val model = store.modelMetaData
                val work = observeWork(store)
                initMetaData(XdModel.hierarchy, store)
                assertSame(model, store.modelMetaData, mode)
                assertEquals(submissions, work.submissions.groupingBy { it }.eachCount(), mode)
                assertEquals(listOf(true), work.originalRoutes.map { it.first }, mode)
                val originalOrder = work.originalRoutes.single().second
                assertEquals(originalNames.associateWith { 1 }, originalOrder.groupingBy { it }.eachCount(), mode)
                assertEquals(listOf(true to originalOrder.filterNot { it in omissions }), work.routes, mode)
                assertCatalog(provider, mode, retained)
                assertDeepBackings(provider)
            }
        }
    }

    @Test
    fun firstUseRejectsExistingStoreBeforeSetup() {
        val name = "deep-verification"
        withStore(name) { provider, _ ->
            provider.withSession { session ->
                session.withTx {
                    it.schema.createVertexClass("Unrelated")
                    it.activeTransaction.newVertex("Unrelated").setProperty("marker", 17)
                }
            }
        }
        val failure = assertFailsWith<IllegalStateException> {
            withDeepVerification(temporaryFolder.root, allowLegacy = false) { error("Verification entered an existing store") }
        }
        assertEquals("First setup requires a new database: $name", failure.message)
        withStore(name) { provider, _ ->
            provider.withSession { session ->
                session.withTx {
                    assertNull(it.schema.getClass("DeepRoot"))
                    val markers = it.activeTransaction.query("select from Unrelated").use { rows ->
                        rows.vertexStream().map { row -> row.getProperty<Int>("marker") }.toList()
                    }
                    assertEquals(listOf(17), markers)
                }
            }
        }
    }

    @Test
    fun compatibleLiveDescendantDoesNotChangeDesiredIndexes() = withModel(DeepLeft, DeepRight, controls = emptyList()) {
        withFreshDeepSetup("deep-late-topology", allowLegacy = false, beforeIndices = { provider ->
            provider.withSession { session ->
                session.withTx {
                    val leaf = it.schema.createVertexClass("UnexpectedLeaf")
                    leaf.addSuperClass(it.schema.getClass("DeepRight"))
                    it.setClassIdIfAbsent(leaf)
                }
            }
        }) { provider, _, work ->
            assertEquals(listOf(true), work.routes.map { it.first })
            assertTrue(work.builds.none(depthOmissions::contains))
            assertDeepBackings(provider, extraOwners = listOf("UnexpectedLeaf"))
        }
    }

    class DeepOverride(entity: Entity) : DeepAA(entity) {
        companion object : XdNaturalEntityType<DeepOverride>(storeContainer = DeepStore)
        override var bucket: Int
            get() = super.bucket
            set(value) { super.bucket = value }
    }

    class DeepAlias(entity: Entity) : DeepAA(entity) {
        companion object : XdNaturalEntityType<DeepAlias>(storeContainer = DeepStore)
        var alias by xdIntProp(dbName = "bucket")
    }

    class DeepExplicit(entity: Entity) : DeepBB(entity) {
        companion object : XdNaturalEntityType<DeepExplicit>(storeContainer = DeepStore), XdInheritedScalarIndexes<DeepExplicit> {
            override val nonUniqueIndexedProperties = listOf(DeepExplicit::bucket)
        }
    }

    class DeepIndependent(entity: Entity) : DeepBB(entity) {
        companion object : XdNaturalEntityType<DeepIndependent>(storeContainer = DeepStore) {
            override val compositeIndices = listOf(listOf(DeepIndependent::key))
        }
    }

    @Test
    fun depthIndependentRetainsAmbiguousAndProtectedCopies() = withModel(
        DeepLeft, DeepRight, DeepOverride, DeepAlias, DeepExplicit, DeepIndependent, controls = emptyList()
    ) {
        withFreshDeepSetup("deep-protected", allowLegacy = false) { provider, _, work ->
            val protected = setOf("DeepOverride_bucket", "DeepAlias_bucket", "DeepExplicit_bucket",
                "DeepIndependent_key", "DeepIndependent_key_unique")
            assertTrue(work.builds.containsAll(protected))
            assertTrue(indexSnapshot(provider).keys.containsAll(protected))
            assertTrue(work.builds.none(depthOmissions::contains))
            assertTrue("DeepExplicit_bucket" in work.active)
        }
    }

    @Test
    fun modelTargetDoesNotCompleteAnInstalledRedundantPair() = withModel(DeepLeft, DeepRight, controls = emptyList()) {
        val ordinary = "DeepRight_key"
        val unique = "DeepRight_key_unique"
        for ((installed, missing) in listOf(unique to ordinary, ordinary to unique)) {
            val kind = if (installed == unique) "UNIQUE" else "NOTUNIQUE"
            var id: Int? = null
            withFreshDeepSetup("deep-partial-$kind", allowLegacy = false, beforeIndices = { provider ->
                val seeded = seedIndex(provider, "DeepRight", installed, kind, listOf("key"))
                id = seeded.getValue(installed).first
                assertTrue(missing !in seeded, missing)
            }) { provider, _, work ->
                val catalog = indexSnapshot(provider)
                assertEquals(checkNotNull(id), catalog.getValue(installed).first)
                assertTrue(missing !in catalog, missing)
                assertTrue(missing !in work.builds, missing)
                val removed = depthOmissions - installed
                assertTrue(catalog.keys.none(removed::contains))
                assertTrue(work.builds.none(removed::contains))
            }
        }
    }

    @Test
    fun installedDeepBackingPreservesDesiredIndexes() = withModel(DeepLeft, DeepRight, controls = emptyList()) {
        val backing = "DeepRoot_bucket"
        var id: Int? = null
        withFreshDeepSetup("deep-installed-backing", allowLegacy = false, beforeIndices = { provider ->
            id = seedIndex(provider, "DeepRoot", backing, "NOTUNIQUE", listOf("bucket")).getValue(backing).first
        }) { provider, _, work ->
            assertEquals(listOf(true), work.routes.map { it.first })
            assertTrue(backing in work.builds)
            assertTrue(work.builds.none(depthOmissions::contains))
            val catalog = indexSnapshot(provider)
            assertEquals(checkNotNull(id), catalog.getValue(backing).first)
            assertDeepBackings(provider)
        }
    }

    @Test
    fun incompatibleDeepBackingIsReportedWithoutBuildingCopies() =
        withModel(DeepLeft, DeepRight, controls = emptyList()) {
            val backing = "DeepRoot_bucket"
            var seeded: Map<String, Pair<Int, List<String>>>? = null
            val failure = assertFailsWith<java.lang.reflect.InvocationTargetException> {
                withFreshDeepSetup("deep-incompatible-backing", allowLegacy = false, beforeIndices = { provider ->
                    seeded = seedIndex(provider, "DeepRoot", backing, "NOTUNIQUE", listOf("key"))
                }) { _, _, _ -> error("Startup accepted an incompatible ancestor index") }
            }.targetException
            assertIs<IllegalStateException>(failure)
            assertTrue(failure.message.orEmpty().contains("Cannot reconcile required index '$backing'"))
            withStore("deep-incompatible-backing") { provider, _ ->
                assertEquals(seeded, indexSnapshot(provider))
            }
        }

    @Test
    fun reportsLiveShadowInsteadOfBuildingCopies() = withModel(DeepLeft, DeepRight, controls = emptyList()) {
        val failure = assertFailsWith<java.lang.reflect.InvocationTargetException> {
            withFreshDeepSetup("deep-two-hop-shadow", allowLegacy = false, beforeIndices = { provider ->
                provider.withSession { session ->
                    session.withTx { it.schema.getClass("DeepBB").createProperty("bucket", PropertyType.INTEGER) }
                }
            }) { _, _, _ -> error("Startup accepted a different field binding") }
        }.targetException
        assertIs<IllegalStateException>(failure)
        assertTrue(failure.message.orEmpty().contains("Cannot reconcile required index 'DeepRoot_bucket'"))
        withStore("deep-two-hop-shadow") { provider, _ ->
            assertCatalog(provider, "no copy repair for unmodeled shadow", emptySet())
        }
    }

    private class InterruptedSetup : RuntimeException()

    private fun interruptAfterDdl(store: TransientEntityStoreImpl, provider: YTDBDatabaseProvider) {
        assertFailsWith<InterruptedSetup> { initialize(store, provider, true) { throw InterruptedSetup() } }
    }

    private fun initialize(
        store: TransientEntityStoreImpl,
        provider: YTDBDatabaseProvider? = null,
        candidate: Boolean = false,
        beforeIndices: (() -> Unit)? = null
    ) {
        if (provider != null && (!candidate || beforeIndices != null)) {
            // Only the full-inventory and interrupted-DDL controls need the private seam.
            val constructor = YTDBModelMetaData::class.java.getDeclaredConstructor(
                YTDBDatabaseProvider::class.java, YTDBSchemaBuddy::class.java, Function0::class.java
            )
            constructor.isAccessible = true
            store.modelMetaData = constructor.newInstance(
                provider, YTDBSchemaBuddyImpl(provider, autoInitialize = false), beforeIndices
            )
        }
        initMetaData(XdModel.hierarchy, store)
    }

    private fun <T> withStore(
        name: String,
        autoIndex: Boolean = true,
        allowLegacy: Boolean = true,
        path: File = temporaryFolder.root,
        block: (YTDBDatabaseProvider, TransientEntityStoreImpl) -> T
    ): T = openStore(path, name, autoIndex, allowLegacy).use {
        block(it.provider, it.store)
    }

    private data class OpenStore(
        val provider: YTDBDatabaseProvider, val store: TransientEntityStoreImpl, val database: YouTrackDBImpl
    ) : AutoCloseable {
        override fun close() {
            database.use { try { store.close() } finally { provider.close() } }
            assertFalse(database.isOpen)
        }
    }

    private fun openStore(
        path: File, name: String, autoIndex: Boolean, allowLegacy: Boolean, createOnly: Boolean = false
    ): OpenStore {
        val params = YTDBDatabaseParams.builder()
            .withDatabaseType(DatabaseType.DISK)
            .withDatabasePath(path.absolutePath)
            .withDatabaseName(name)
            .withAppUser("admin", "password")
            .withAutoIndexSimpleProperties(autoIndex)
            .withAllowNonTransactionalIndexFallback(allowLegacy)
            .build()
        val database = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
        try {
            if (createOnly) {
                check(!database.exists(name)) { "First setup requires a new database: $name" }
                database.create(name, params.databaseType, params.appUser.name, params.appUser.password, "admin")
            }
            val provider = YTDBDatabaseProviderImpl(params, database)
            try {
                return OpenStore(provider, createTransientEntityStore(provider, name), database)
            } catch (e: Throwable) {
                runCatching { provider.close() }.exceptionOrNull()?.let(e::addSuppressed)
                throw e
            }
        } catch (e: Throwable) {
            runCatching { database.close() }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    private fun assertCatalog(provider: YTDBDatabaseProvider, phase: String, expected: Set<String>) {
        provider.withSession { session ->
            val names = session.schema.indexes
            println("$phase: total=${names.size}, ${names.sorted()}")
            assertEquals(system + expected, names.toSet(), phase)
            assertFalse(session.storage.contextConfiguration
                .getValueAsBoolean(GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT))
        }
    }

    private data class Inventory(val definitions: Map<String, String>, val ids: Map<String, Int>)

    private fun inventory(
        provider: YTDBDatabaseProvider,
        phase: String,
        expected: Set<String>,
        existingField: String = "k",
        importedIds: Boolean = false
    ): Inventory = provider.withSession { session ->
        val indexes = session.sharedContext.indexManager
        val names = session.schema.indexes.filter { name -> owners.any { name.startsWith("${it}_") } }.toSortedSet()
        println("$phase: application=${names.size}, total=${session.schema.indexes.size}, $names")
        assertEquals(expected, names, phase)
        val definitions = names.associateWith { name ->
            val owner = owners.single { name.startsWith("${it}_") }
            val index = checkNotNull(indexes.getIndex(session, name)) { name }
            val field = if (name == "${root}_k_unique") existingField else name.removePrefix("${owner}_").removeSuffix("_unique")
            val type = if (field == "localEntityId") "LONG" else "INTEGER"
            val kind = if (name.endsWith("_unique")) "UNIQUE" else "NOTUNIQUE"
            val definition = index.definition
            val coverage = session.schema.getClass(owner).polymorphicCollectionIds
                .map { checkNotNull(session.getCollectionNameById(it)) }.toSortedSet()
            assertEquals(owner, definition.className, name)
            assertEquals(listOf(field), definition.fieldsToIndex, name)
            assertEquals(type, definition.types.single().name, name)
            assertEquals(kind, index.type, name)
            assertEquals("BTREE", index.algorithm, name)
            assertEquals("default", definition.collate.name, name)
            assertFalse(definition.isNullValuesIgnored, name)
            assertEquals(coverage, index.collections, name)
            // Collection numbers can differ across databases because sibling creation order differs.
            val coveredClasses = session.schema.getClass(owner).polymorphicCollectionIds
                .map { checkNotNull(session.schema.getClassByCollectionId(it)).name }.toSortedSet()
            val expectedClasses = when (owner) {
                root -> owners.toSet()
                else -> setOf(owner)
            }
            assertEquals(expectedClasses, coveredClasses, name)
            "$owner:$kind:$field:$type:$coveredClasses"
        }
        owners.forEach { owner ->
            val cls = session.schema.getClass(owner)
            for ((field, type) in listOf("k" to "INTEGER", "other" to "INTEGER", "localEntityId" to "LONG")) {
                val property = cls.getProperty(field)
                val expectedOwner = if (importedIds && field == "localEntityId") owner else root
                assertEquals(expectedOwner, property.ownerClass.name, "$owner.$field")
                if (importedIds) println("post-import $owner.$field owner=${property.ownerClass.name}")
                assertEquals(type, property.type.name)
                assertEquals("default", property.collate.name)
                assertEquals(field != "other", property.isMandatory)
                assertEquals(field != "other", property.isNotNull)
            }
        }
        Inventory(definitions, names.associateWith { checkNotNull(indexes.getIndex(session, it)).indexId })
    }
}
