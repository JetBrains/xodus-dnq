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

import YouTrackDBFactory
import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexException
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.sun.management.ThreadMXBean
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
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import kotlinx.dnq.simple.xdNullableProp
import kotlinx.dnq.simple.xdProp
import kotlinx.dnq.store.container.createTransientEntityStore
import kotlinx.dnq.util.initMetaData
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
        var scalar by xdIntProp(dbName = "b_targetEntityId_z_unique")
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
                assertCatalog(provider, "deeper and redeclared", expected)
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
                        assertCatalog(provider, "uncertain matching order", full + mixedInventory(provider, first, true).keys)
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
                "${owner}_code_text_unique" to compositeFields
            )
            assertEquals(requests.keys, session.schema.indexes.filter { it.startsWith("${owner}_") }.toSet())
            requests.mapValues { (name, fields) ->
                val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
                val definition = index.definition
                assertEquals(owner, definition.className, name)
                assertEquals(fields.map { if (it == "text") "text collate ci" else it }, definition.fieldsToIndex, name)
                val parts = if (definition is CompositeIndexDefinition) definition.indexDefinitions else listOf(definition)
                assertEquals(fields.map { if (it == "text") "ci" else "default" }, parts.map { it.collate.name }, name)
                assertEquals(fields.map { mapOf("text" to "STRING", "code" to "INTEGER", "localEntityId" to "LONG").getValue(it) },
                    definition.types.map { it.name }, name)
                assertEquals(if (fields.size == 1) "NOTUNIQUE" else "UNIQUE", index.type, name)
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
            Triple(ScalarCollision, "a_b_unique", setOf("a", "b")),
            Triple(LinkCollision, "b_targetEntityId_z_unique", setOf("b_targetEntityId", "z"))
        )) withModel(type, *if (type == LinkCollision) arrayOf(IndexRoot) else emptyArray()) {
            val name = "${type.entityType}_$shared"
            val seed = withStore("${type.entityType}-seed") { provider, store ->
                interruptAfterDdl(store, provider)
                seedIndex(provider, type.entityType, name, "NOTUNIQUE", listOf(shared))
            }
            for (allowLegacy in listOf(false, true)) {
                withStore("${type.entityType}-seed", allowLegacy = allowLegacy) { provider, store ->
                    assertStartupConflict(name, "kind requested UNIQUE, installed NOTUNIQUE") { initialize(store) }
                    assertEquals(seed, indexSnapshot(provider))
                }
                fun absent(candidate: Boolean) = withStore(
                    "${type.entityType}-$allowLegacy-$candidate", allowLegacy = allowLegacy
                ) { provider, store ->
                    println("collision start $name fallback=$allowLegacy candidate=$candidate")
                    val failure = assertFailsWith<IndexException> {
                        initialize(store, provider, candidate)
                    }
                    assertTrue(failure.message.orEmpty().contains(name))
                    assertCatalog(provider, "collision rollback", emptySet())
                    println("collision end $name fallback=$allowLegacy candidate=$candidate failure=$failure")
                }
                absent(false)
                absent(true)
            }
            withStore("${type.entityType}-noncollision", autoIndex = false) { provider, store ->
                initialize(store, provider, candidate = true)
                assertEquals(fields, indexSnapshot(provider).getValue(name).second.toSet())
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
        block: (YTDBDatabaseProvider, TransientEntityStoreImpl) -> T
    ): T {
        val params = YTDBDatabaseParams.builder()
            .withDatabaseType(DatabaseType.DISK)
            .withDatabasePath(temporaryFolder.root.absolutePath)
            .withDatabaseName(name)
            .withAppUser("admin", "password")
            .withAutoIndexSimpleProperties(autoIndex)
            .withAllowNonTransactionalIndexFallback(allowLegacy)
            .build()
        val database = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
        val result = database.use {
            val provider = YTDBDatabaseProviderImpl(params, database)
            val store = createTransientEntityStore(provider, name)
            try {
                block(provider, store)
            } finally {
                store.close()
                provider.close()
            }
        }
        assertFalse(database.isOpen)
        return result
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
