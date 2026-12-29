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
package kotlinx.dnq.migration

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.SessionListener
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.tx.Transaction
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import kotlinx.dnq.PreparationNoStore
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.store.container.PreparedEntityStore
import kotlinx.dnq.store.container.attachStore
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.ScalarSlotId
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.util.initMetaData
import kotlinx.dnq.withPreparationHierarchy
import kotlinx.dnq.xdStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StartupTransactionBudgetTest {
    @get:Rule val folder = TemporaryFolder()

    /** The one registered slot supplies real declaration/provenance; copies provide 99 distinct application fields. */
    class Entry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Entry>("BudgetEntry", storeContainer = PreparationNoStore)
        var field000 by xdStringProp(indexed = false)
    }

    @Test
    fun freshAndUpgradeStartupTransactionsStayBoundedForOneAndOneHundredIndexes() = withPreparationHierarchy {
        XdModel.registerNode(Entry)
        val registered = XdModel.captureModelDeclarations()
        val baseline = registered.withIndexCount(0)
        val results = listOf(1, 100).associateWith { count ->
            val desired = registered.withIndexCount(count)
            val freshHome = folder.newFolder("fresh-$count")
            val fresh = launch(freshHome, CREATE_ONLY, desired)
            assertBudget("fresh $count", fresh.starts)
            seed(freshHome)
            val freshIds = inspect(freshHome, count)
            val freshReopen = launch(freshHome, OPEN_EXISTING, desired)
            assertBudget("unchanged fresh $count", freshReopen.starts)
            assertEquals(freshIds, inspect(freshHome, count), "fresh index IDs changed after reopening")

            val upgradeHome = folder.newFolder("upgrade-$count")
            launch(upgradeHome, CREATE_ONLY, baseline).also { assertBudget("baseline $count", it.starts) }
            seed(upgradeHome)
            val beforeUpgrade = inspect(upgradeHome, 0)
            assertTrue(beforeUpgrade.indexIds.isEmpty())
            val upgrade = launch(upgradeHome, MIGRATE_EXISTING, desired)
            assertBudget("upgrade $count", upgrade.starts)
            val upgradedIds = inspect(upgradeHome, count)
            assertEquals(beforeUpgrade.rowId, upgradedIds.rowId, "upgrade changed the stored row ID")
            val upgradeReopen = launch(upgradeHome, OPEN_EXISTING, desired)
            assertBudget("unchanged upgraded $count", upgradeReopen.starts)
            assertEquals(upgradedIds, inspect(upgradeHome, count), "upgraded index IDs changed after reopening")
            Counts(fresh.starts, upgrade.starts, freshReopen.starts, upgradeReopen.starts)
        }
        println("DNQ migration transactions by index count: $results")
        assertEquals(results.getValue(1), results.getValue(100), "Transaction starts must not grow with index count")
    }

    class Retired(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Retired>("BudgetRetired", storeContainer = PreparationNoStore)
    }

    class Added(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Added>("BudgetAdded", storeContainer = PreparationNoStore)
        var code by xdStringProp(indexed = true)
    }

    @Test
    fun mixedUpgradeIncludesClassAllocatorsRetirementIndexBatchAndRuntime() = withPreparationHierarchy {
        val home = folder.newFolder("mixed")
        XdModel.registerNodes(Entry, Retired)
        launch(home, CREATE_ONLY, XdModel.captureModelDeclarations())
        seed(home)
        XdModel.hierarchy.clear()
        XdModel.registerNodes(Entry, Added)
        val current = XdModel.captureModelDeclarations()
        val mixed = launch(home, MIGRATE_EXISTING, current, initializeRuntime = true)
        val unchanged = launch(home, OPEN_EXISTING, current, initializeRuntime = true)
        println("DNQ transactions including runtime: mixed=${mixed.starts}, unchanged=${unchanged.starts}")
        assertBudget("mixed migration with runtime", mixed.starts)
        assertBudget("unchanged with runtime", unchanged.starts)
        assertTrue(mixed.starts > unchanged.starts)
        assertTrue(unchanged.starts >= 3, "The listener must observe both runtime transactions")
        inspect(home, 0)
    }

    @Test
    fun importStartsAreFixedPlusNonemptyBatchesAndIndependentOfIndexCount() = withPreparationHierarchy {
        XdModel.registerNode(Entry)
        val registered = XdModel.captureModelDeclarations()
        val results = linkedMapOf<Pair<Int, Int>, Int>()
        for ((indexes, batchSize) in listOf(1 to 1, 100 to 1, 100 to 2)) {
            val home = folder.newFolder("import-$indexes-$batchSize")
            val arms = AtomicInteger()
            val source = BudgetImportSource()
            val target = FreshDiskTarget(home.toPath(), "budget", "admin", "password", DiskStartupAssurances(true, true, true))
            val options = FreshImportOptions(
                validateDataAfterMigration = false, autoIndexSimpleProperties = true, entitiesPerTransaction = batchSize,
            )
            val report = FreshDiskImport(source, ScalarMigrationScripts(emptyList()), options, registered.withIndexCount(indexes))
                .run(target, configure = { addSessionListener(explicitStarts(arms)) }) { _, _ -> }
            assertEquals(2L, report.rows)
            assertEquals(0L, report.edgeBatches)
            assertEquals((2 / batchSize).toLong(), report.vertexBatches)
            results[indexes to batchSize] = arms.get()
            assertEquals(5L + report.vertexBatches, arms.get().toLong(),
                "Counter/schema/binding/restore/baseline are fixed; no empty vertex or edge batch")
            withDiskMigrationTarget(home.toPath(), "budget", "admin", "password", OPEN_EXISTING, target.assurances) { disk ->
                disk.readTransaction { session ->
                    for (i in 0 until indexes) {
                        val indexName = "BudgetEntry_field%03d".format(i)
                        assertTrue(session.schema.indexExists(indexName))
                    }
                    val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "BudgetEntry_field000"))
                    index.getRids(session, "seed").use { assertEquals(1L, it.count()) }
                    assertTrue(ScalarMigrationScripts(emptyList()).pendingIds(session).isEmpty())
                }
            }
        }
        println("DNQ import starts for (index count, vertex batch size): $results")
    }

    private class BudgetImportSource : FreshImportSource {
        private val rows = (0L..1L).map { id ->
            ImportRow(ImportId("BudgetEntry", 7, id), mapOf("field000" to if (id == 0L) "seed" else "other"), emptyMap())
        }
        private val references = mutableMapOf<ImportId, ImportReference>()
        override val identity = SourceIdentityMetadata(mapOf("BudgetEntry" to 7), 12, mapOf("BudgetEntry" to 9L), emptyMap())

        override fun visitRows(types: Set<String>, batchSize: Int, inspectLinks: Boolean, visit: (List<ImportRow>) -> Unit) {
            for (batch in rows.chunked(batchSize)) visit(batch)
        }

        override fun recordCommitted(rows: List<ImportRow>, references: List<ImportReference>) {
            for (reference in references) this.references[reference.id] = reference
        }

        override fun reference(id: ImportId): ImportReference = references.getValue(id)

        override fun visitLinks(types: Set<String>, visit: (ImportLinkRow) -> Unit) {
            for (row in rows) visit(ImportLinkRow(reference(row.id), emptyList(), ImportRoleHints(null, null)))
        }
    }

    private data class Counts(val fresh: Int, val upgrade: Int, val freshReopen: Int, val upgradeReopen: Int)
    private data class Launch(val starts: Int)
    private data class Evidence(val indexIds: Map<String, Number>, val rowId: String)

    private fun CompleteDeclarationCapture.withIndexCount(count: Int): CompleteDeclarationCapture {
        val original = declarations.types.getValue("BudgetEntry")
        val template = original.scalars.single()
        val fields = (0 until maxOf(count, 1)).map { position ->
            val name = "field%03d".format(position)
            template.copy(property = DeclarationPropertyId("BudgetEntry", name), databaseName = name,
                autoIndexed = position < count)
        }
        return copy(
            declarations = declarations.copy(types = declarations.types + ("BudgetEntry" to original.copy(scalars = fields))),
            scalarInstallers = fields.associate { ScalarSlotId("BudgetEntry", it.property.kotlinName) to null },
        )
    }

    private fun explicitStarts(begins: AtomicInteger): SessionListener = object : SessionListener {
        override fun onBeforeTxBegin(transaction: Transaction) {
            // Only an explicit DNQ caller of begin/beginReadOnly (possibly through its withTx
            // helper) counts. A native begin invoked beneath an engine method does not.
            val frames = Throwable().stackTrace
            val begin = frames.indexOfLast { frame ->
                frame.className.startsWith("com.jetbrains.youtrackdb.") &&
                    (frame.methodName == "begin" || frame.methodName == "beginReadOnly")
            }
            val caller = frames.getOrNull(begin + 1)
            if (begin < 0 || caller == null) return
            val direct = caller.className.startsWith("kotlinx.dnq.") ||
                caller.className == "jetbrains.exodus.entitystore.youtrackdb.TxUtilsKt"
            val graph = frames.any { it.className == "jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl" &&
                it.methodName == "begin" }
            if ((direct || graph) && frames.any {
                it.className.startsWith("kotlinx.dnq.migration.ScalarMigrationRunner") ||
                    it.className.startsWith("kotlinx.dnq.migration.FreshDiskImport") ||
                    it.className == "kotlinx.dnq.util.DNQMetaDataUtilKt" && it.methodName == "initMetaData"
            }) begins.incrementAndGet()
        }
    }

    private fun launch(
        home: File, mode: DiskStartupMode, capture: CompleteDeclarationCapture, initializeRuntime: Boolean = false,
    ): Launch {
        val begins = AtomicInteger()
        val params = YTDBDatabaseParams.builder()
            .withDatabasePath(home.path).withDatabaseName("budget").withDatabaseType(DatabaseType.DISK)
            .withAppUser("admin", "password").withCallFsync(true)
            .withAutoIndexSimpleProperties(false).withSkipSchemaApplication(true)
            .withCloseDatabaseInDbProvider(false).withConfigBuilder { addSessionListener(explicitStarts(begins)) }.build()
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
            if (mode == CREATE_ONLY) {
                manager.create("budget", DatabaseType.DISK, params.youTrackDBConfig, "admin", "password", "admin")
            }
            val runner = ScalarMigrationRunner(capture, ScalarMigrationScripts(emptyList()), mode)
            val target = DiskMigrationTarget(manager, params, mode)
            runner.prepareForRuntime(target)
            if (initializeRuntime) {
                val provider = target.openVerifiedRuntimeProvider()
                try {
                    val store = PreparedEntityStore(capture).attachStore(provider, "budget", runner.linkLabels)
                    try {
                        initMetaData(XdModel.hierarchy, store)
                        provider.withSession { session ->
                            assertTrue(session.schema.indexExists("BudgetAdded_code"))
                            assertFalse(session.schema.existsClass("BudgetRetired"))
                        }
                    } finally {
                        store.close()
                    }
                } finally {
                    provider.close()
                }
            }
        }
        return Launch(begins.get())
    }

    private fun seed(home: File) {
        val params = YTDBDatabaseParams.builder()
            .withDatabasePath(home.path).withDatabaseName("budget").withDatabaseType(DatabaseType.DISK)
            .withAppUser("admin", "password").withCallFsync(true).withSkipSchemaApplication(true).build()
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
            manager.open("budget", "admin", "password").use { session ->
                val transaction = session.begin()
                try {
                    session.newVertex("BudgetEntry").apply {
                        setProperty("localEntityId", 1L)
                        setProperty("field000", "seed")
                    }
                    transaction.commit()
                } finally {
                    if (transaction.isActive) transaction.rollback()
                }
            }
        }
    }

    private fun inspect(home: File, expected: Int): Evidence {
        val params = YTDBDatabaseParams.builder()
            .withDatabasePath(home.path).withDatabaseName("budget").withDatabaseType(DatabaseType.DISK)
            .withAppUser("admin", "password").withCallFsync(true).withSkipSchemaApplication(true).build()
        return (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
            manager.open("budget", "admin", "password").use { session ->
                session.beginReadOnly()
                try {
                    session.indexIds(expected)
                } finally {
                    session.activeTransaction.rollback()
                }
            }
        }
    }

    private fun DatabaseSessionEmbedded.indexIds(expected: Int): Evidence {
        val cls = assertNotNull(schema.getClass("BudgetEntry"))
        val row = activeTransaction.query("select from BudgetEntry").use { it.toList().single().asEntity() }
        assertEquals("seed", row.getProperty<String>("field000"), "seeded row must survive startup")
        val indexes = sharedContext.indexManager.getIndexes(this).filter {
            it.definition?.className == cls.name && it.name.startsWith("BudgetEntry_field")
        }.associateBy { it.name }
        val names = (0 until expected).mapTo(linkedSetOf()) { "BudgetEntry_field%03d".format(it) }
        assertEquals(names, indexes.keys, "committed application indexes")
        for (name in names) {
            val index = indexes.getValue(name)
            assertFalse(index.isUnique)
            assertEquals(listOf(name.removePrefix("BudgetEntry_")), index.definition.properties)
            assertNotNull(cls.getProperty(name.removePrefix("BudgetEntry_")))
        }
        if (expected > 0) {
            indexes.getValue("BudgetEntry_field000").getRids(this, "seed").use { rids ->
                assertEquals(listOf(row.identity.toString()), rids.map { it.toString() }.toList(),
                    "populated index must resolve the committed row")
            }
        }
        return Evidence(indexes.mapValues { it.value.indexId }, row.identity.toString())
    }

    private fun assertBudget(phase: String, starts: Int) {
        assertTrue(starts > 0, "$phase: listener did not observe DNQ transaction starts")
        assertTrue(starts <= 8, "$phase: $starts explicit DNQ transactions, expected at most 8")
    }

    private companion object {
        val CREATE_ONLY = DiskStartupMode.CREATE_ONLY
        val OPEN_EXISTING = DiskStartupMode.OPEN_EXISTING
        val MIGRATE_EXISTING = DiskStartupMode.MIGRATE_EXISTING
    }
}
