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

import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdSetProp
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MigrationProcessRecoveryTest : SchemaEvolutionTestBase() {
    class Entry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Entry>("CrashEntry") {
            var afterCommit: (() -> Unit)? = null
            override fun initEntityType() { afterCommit?.invoke() }
        }
        var name by xdRequiredStringProp(indexed = false)
    }

    class Prepared(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Prepared>("CrashPrepared")
        var detail by xdRequiredStringProp(indexed = false)
    }

    class IndexedEntry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedEntry>("CrashEntry")
        var name by xdRequiredStringProp(indexed = true)
        var tag by xdRequiredStringProp(indexed = true)
    }

    @Test
    fun restartUsesDurableHistoryOnBothSidesOfAnAbruptProcessExit() = isolated {
        install(Entry)
        start(DiskStartupMode.CREATE_ONLY) { store ->
            store.transactional { Entry.new { name = "original" } }
        }
        crash(BEFORE_COMMIT)
        readDisk { db ->
            assertEquals(listOf(UPDATE), ScalarMigrationScripts(listOf(update {})).pendingIds(db))
            db.activeTransaction.query("select name from CrashEntry").use {
                assertEquals("original", it.toList().single().getProperty<String>("name"))
            }
        }
        crash(AFTER_COMMIT)
        start(DiskStartupMode.CREATE_OR_MIGRATE, listOf(update { error("Replayed a committed script") })) { store ->
            assertEquals("updated", store.transactional(readonly = true) { Entry.all().toList().single().name })
        }
    }

    @Test
    fun committedClassPreparationSurvivesProcessExitBeforeWriter() = isolated {
        install(Entry)
        start(DiskStartupMode.CREATE_ONLY) { store ->
            store.transactional { Entry.new { name = "original" } }
        }
        crash(AFTER_CLASS_PREPARATION)
        val classId = readDisk { db ->
            val prepared = assertNotNull(db.schema.getClass("CrashPrepared"))
            assertEquals(listOf(UPDATE), ScalarMigrationScripts(listOf(update {})).pendingIds(db))
            db.activeTransaction.query("select name from CrashEntry").use {
                assertEquals("original", it.toList().single().getProperty<String>("name"))
            }
            prepared.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)
        }
        install(Entry, Prepared)
        start(DiskStartupMode.MIGRATE_EXISTING, listOf(update {})) { store ->
            assertEquals("updated", store.transactional(readonly = true) { Entry.all().toList().single().name })
        }
        readDisk { db ->
            assertEquals(classId, assertNotNull(db.schema.getClass("CrashPrepared")).getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME))
        }
        start(DiskStartupMode.CREATE_OR_MIGRATE, listOf(update { error("Replayed a committed script") })) { store ->
            assertEquals("updated", store.transactional(readonly = true) { Entry.all().toList().single().name })
        }
    }

    @Test
    fun migrationRecoversAnInterruptedPartialIndexBatch() = isolated {
        seedIndexBatch()
        crash(AFTER_FIRST_INDEX)
        recoverIndexBatch(1, DiskStartupMode.MIGRATE_EXISTING)
    }

    @Test
    fun createOrMigrateRecoversACompleteUnconfirmedIndexBatch() = isolated {
        seedIndexBatch()
        crash(AFTER_ALL_INDEXES)
        recoverIndexBatch(2, DiskStartupMode.CREATE_OR_MIGRATE)
    }

    @Test
    fun interruptionDuringRetryStillRequiresConfirmationOfTheWholeBatch() = isolated {
        seedIndexBatch()
        crash(AFTER_ALL_INDEXES)
        // The retry must schedule both indexes again or this second child cannot reach its stop.
        crash(AFTER_FIRST_INDEX)
        recoverIndexBatch(1, DiskStartupMode.MIGRATE_EXISTING)
    }

    private fun seedIndexBatch() {
        install(Entry)
        start(DiskStartupMode.CREATE_ONLY) { store ->
            store.transactional { Entry.new { name = "original" } }
        }
    }

    private fun recoverIndexBatch(expectedRegistrations: Int, mode: DiskStartupMode) {
        val catalog = completedCatalog()
        val localIndexId = readDisk { db ->
            assertEquals(expectedRegistrations, INDEX_NAMES.count(db.schema::indexExists))
            val history = ScalarMigrationScripts(catalog).readState(db, inspectIndexRecovery = true)
            assertEquals(INDEX_NAMES, history.indexBuild)
            assertTrue(history.pendingIds.isEmpty())
            db.activeTransaction.query("select name, tag from CrashEntry").use {
                val row = it.toList().single()
                assertEquals("updated", row.getProperty<String>("name"))
                assertEquals("group", row.getProperty<String>("tag"))
            }
            assertNotNull(db.sharedContext.indexManager.getIndex(db, ID_INDEX)).indexId
        }
        install(IndexedEntry)
        val readFailure = rejectStart(DiskStartupMode.OPEN_EXISTING, catalog)
        assertTrue(readFailure is IndexRecoveryRefused, "$readFailure")
        readDisk { db -> assertEquals(expectedRegistrations, INDEX_NAMES.count(db.schema::indexExists)) }
        start(mode, catalog) { store ->
            assertEquals("updated", store.transactional(readonly = true) { IndexedEntry.all().toList().single().name })
        }
        readDisk { db ->
            assertFalse(ScalarMigrationScripts(catalog).readState(db).abandonedBuild)
            assertEquals(localIndexId, assertNotNull(db.sharedContext.indexManager.getIndex(db, ID_INDEX)).indexId)
            val row = db.activeTransaction.query("select from CrashEntry").use {
                (it.entityStream().iterator().next() as EntityImpl).identity
            }
            for ((name, value) in listOf("CrashEntry_name" to "updated", "CrashEntry_tag" to "group")) {
                val index = assertNotNull(db.sharedContext.indexManager.getIndex(db, name))
                index.getRids(db, value).use { assertEquals(listOf(row), it.toList(), name) }
                index.getRids(db, "missing").use { assertTrue(it.toList().isEmpty(), name) }
            }
        }
        start(DiskStartupMode.OPEN_EXISTING, catalog) { store ->
            assertEquals("group", store.transactional(readonly = true) { IndexedEntry.all().toList().single().tag })
        }
    }

    @Test
    fun changedDefinitionRefusesWithoutDroppingTheOtherMarkedRegistration() = isolated {
        seedIndexBatch()
        crash(AFTER_ALL_INDEXES)
        install(IndexedEntry)
        disk { db ->
            db.sharedContext.indexManager.dropIndex(db, "CrashEntry_tag")
            db.schema.getClass("CrashEntry").createIndex("CrashEntry_tag", "NOTUNIQUE", "name")
        }
        assertBatchRefusal(INDEX_NAMES, "CrashEntry_tag")
    }

    @Test
    fun clientOwnedMarkedInputRefusesWithoutDroppingTheBatch() = isolated {
        seedIndexBatch()
        crash(AFTER_ALL_INDEXES)
        install(IndexedEntry)
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, field -> owner == "CrashEntry" && field == "tag" })
        assertBatchRefusal(INDEX_NAMES, "client-owned", policy)
    }

    @Test
    fun markedInputProtectedByASurvivingClientIndexRefusesTheBatch() = isolated {
        seedIndexBatch()
        crash(AFTER_ALL_INDEXES)
        install(IndexedEntry)
        val clientIndex = "client_name_and_region"
        disk { db ->
            db.schema.getClass("CrashEntry").apply {
                createProperty("clientRegion", PropertyType.STRING)
                createIndex(clientIndex, "NOTUNIQUE", "name", "clientRegion")
            }
        }
        val before = readDisk { db -> assertNotNull(db.sharedContext.indexManager.getIndex(db, clientIndex)).indexId }
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, field ->
            owner == "CrashEntry" && field == "clientRegion"
        })
        assertBatchRefusal(INDEX_NAMES, "protected", policy)
        readDisk { db -> assertEquals(before, assertNotNull(db.sharedContext.indexManager.getIndex(db, clientIndex)).indexId) }
    }

    @Test
    fun foreignAndInternalNamesAreNotRecoveryAuthority() = isolated {
        seedIndexBatch()
        crash(AFTER_ALL_INDEXES)
        install(IndexedEntry)
        val foreign = "NativeForeign_value"
        disk { db ->
            db.schema.createVertexClass("NativeForeign").apply {
                createProperty("value", PropertyType.STRING)
                createIndex(foreign, "NOTUNIQUE", "value")
            }
        }
        for (invalid in listOf(ID_INDEX, foreign)) {
            val names = INDEX_NAMES + invalid
            setMarker(names)
            assertBatchRefusal(names, invalid)
        }
    }

    @Test
    fun absentUniqueRegistrationLetsPendingRepairRunBeforeRefill() = isolated {
        install(Entry)
        start(DiskStartupMode.CREATE_ONLY, completedCatalog()) { store ->
            store.transactional { repeat(2) { Entry.new { name = "duplicate" } } }
        }
        install(UniqueEntry)
        val indexName = "CrashEntry_name_unique"
        setMarker(setOf(indexName))
        val repair = MigrationScript("repair-unique") {
            query("CrashEntry").last().setString("name", "repaired")
        }
        assertTrue(rejectStart(DiskStartupMode.OPEN_EXISTING, completedCatalog() + repair) is IndexRecoveryRefused)
        start(DiskStartupMode.MIGRATE_EXISTING, completedCatalog() + repair) { store ->
            assertEquals(setOf("duplicate", "repaired"), store.transactional(readonly = true) {
                UniqueEntry.all().toList().mapTo(hashSetOf()) { it.name }
            })
        }
        readDisk { db ->
            assertFalse(ScalarMigrationScripts(completedCatalog() + repair).readState(db).abandonedBuild)
            val index = assertNotNull(db.sharedContext.indexManager.getIndex(db, indexName))
            index.getRids(db, "repaired").use { assertEquals(1L, it.count()) }
        }
    }

    @Test
    fun recoveryRebuildsTheMarkedSetAndByValueBackingsWithColdHits() = isolated {
        install(IndexedGroup, IndexedPeer)
        val catalog = completedCatalog()
        start(DiskStartupMode.CREATE_ONLY, catalog) { store ->
            store.transactional {
                val peer = IndexedPeer.new()
                IndexedGroup.new { label = "combined"; target = peer; tags = setOf("element") }
            }
        }
        val indexes = setOf("CrashGroup_tags", "CrashGroup_label_out_CrashGroup__target_link_unique")
        setMarker(indexes)
        start(DiskStartupMode.MIGRATE_EXISTING, catalog) { }
        readDisk { db ->
            val owner = db.activeTransaction.query("select from CrashGroup").use { it.vertexStream().findFirst().orElseThrow().identity }
            val peer = db.activeTransaction.query("select from CrashPeer").use { it.vertexStream().findFirst().orElseThrow().identity }
            val set = assertNotNull(db.sharedContext.indexManager.getIndex(db, indexes.first()))
            val mixed = assertNotNull(db.sharedContext.indexManager.getIndex(db, indexes.last()))
            set.getRids(db, "element").use { assertEquals(listOf(owner), it.toList()) }
            mixed.getRids(db, CompositeKey("combined", peer)).use { assertEquals(listOf(owner), it.toList()) }
            assertTrue(ScalarMigrationScripts(catalog).readState(db).indexBuild.isEmpty())
        }
    }

    class IndexedPeer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedPeer>("CrashPeer")
    }

    class IndexedGroup(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedGroup>("CrashGroup") {
            override val compositeIndices = listOf(listOf(IndexedGroup::label, IndexedGroup::target))
        }
        var label by xdRequiredStringProp(indexed = false)
        var target: IndexedPeer by xdLink1(IndexedPeer)
        var tags by xdSetProp<IndexedGroup, String>()
    }

    class UniqueEntry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UniqueEntry>("CrashEntry")
        var name by xdRequiredStringProp(unique = true, indexed = false)
    }

    private fun completedCatalog() = listOf(MigrationScript(UPDATE) { error("Replayed a committed script") })

    private fun setMarker(names: Set<String>) = disk { db ->
        val tx = db.begin()
        try {
            ScalarMigrationScripts(completedCatalog()).markIndexBuild(db, names)
            tx.commit()
        } finally {
            if (tx.isActive) tx.rollback()
        }
    }

    private fun assertBatchRefusal(
        names: Set<String>, reason: String, cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
    ) {
        fun registrations() = readDisk { db ->
            val history = ScalarMigrationScripts(completedCatalog()).readState(db, inspectIndexRecovery = true)
            assertEquals(names, history.indexBuild)
            assertTrue(history.pendingIds.isEmpty())
            (names + ID_INDEX).associateWith {
                val index = assertNotNull(db.sharedContext.indexManager.getIndex(db, it))
                index.indexId to index.definition?.properties
            }
        }
        val before = registrations()
        var ran = false
        val pending = MigrationScript("must-not-run-during-refused-recovery") { ran = true }
        val failure = rejectStart(DiskStartupMode.MIGRATE_EXISTING, completedCatalog() + pending, cleanup)
        assertTrue(failure is IndexRecoveryRefused && reason in failure.message.orEmpty(), "$failure")
        assertFalse(ran)
        assertEquals(before, registrations())
    }

    private fun crash(point: Int) {
        // Gradle may put only its worker launcher on java.class.path, with tests in a child loader.
        val classpath = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).path }
            .plus(System.getProperty("java.class.path").split(File.pathSeparator)).distinct().joinToString(File.pathSeparator)
        val log = folder.newFile("child-$point.log")
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx768m", "-cp", classpath,
            MigrationProcessRecoveryTest::class.java.name, folder.root.absolutePath, point.toString(),
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Child stalled: ${log.readText()}")
            assertEquals(point, process.exitValue(), log.readText())
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    companion object {
        private const val BEFORE_COMMIT = 71
        private const val AFTER_COMMIT = 72
        private const val AFTER_CLASS_PREPARATION = 73
        private const val AFTER_FIRST_INDEX = 74
        private const val AFTER_ALL_INDEXES = 75
        private const val UPDATE = "update-entry"
        private const val ID_INDEX = "CrashEntry_localEntityId"
        private val INDEX_NAMES = setOf("CrashEntry_name", "CrashEntry_tag")

        private fun update(afterWrite: () -> Unit) = MigrationScript(UPDATE) {
            val entry = query("CrashEntry").single()
            check(entry.getStringNotNull("name") == "original")
            entry.setString("name", "updated")
            afterWrite()
        }

        private fun indexUpdate() = MigrationScript(UPDATE) {
            val entry = query("CrashEntry").single()
            check(entry.getStringNotNull("name") == "original")
            entry.setString("name", "updated")
            entry.setString("tag", "group")
        }

        /** Only the isolated child JVM halts. Normal cleanup would mask an interrupted transaction. */
        @JvmStatic fun main(args: Array<String>) {
            val point = args[1].toInt()
            if (point == AFTER_CLASS_PREPARATION) XdModel.registerNodes(Entry, Prepared)
            else if (point == AFTER_FIRST_INDEX || point == AFTER_ALL_INDEXES) XdModel.registerNode(IndexedEntry)
            else XdModel.registerNode(Entry)
            if (point == AFTER_COMMIT) Entry.afterCommit = { Runtime.getRuntime().halt(AFTER_COMMIT) }
            val script = if (point == AFTER_FIRST_INDEX || point == AFTER_ALL_INDEXES) indexUpdate()
                else update { if (point == BEFORE_COMMIT) Runtime.getRuntime().halt(BEFORE_COMMIT) }
            if (point == AFTER_CLASS_PREPARATION || point == AFTER_FIRST_INDEX || point == AFTER_ALL_INDEXES) {
                val stop = when (point) {
                    AFTER_CLASS_PREPARATION -> MigrationBoundary.CLASSES_PREPARED
                    AFTER_FIRST_INDEX -> MigrationBoundary.BEFORE_INDEX
                    else -> MigrationBoundary.INDEX_BATCH_CREATED
                }
                withDiskMigrationTarget(
                    Path.of(args[0]), "schema-evolution", "admin", "password", DiskStartupMode.MIGRATE_EXISTING,
                    DiskStartupAssurances(true, true, true),
                ) { target ->
                    // Pin the durable side of this boundary. Immediately halting after DDL
                    // can discard buffered WAL records and instead exercise an earlier state.
                    val storage = target.withSession { it.storage }
                    var started = 0
                    ScalarMigrationRunner(
                        XdModel.captureMigrationDeclarations(), ScalarMigrationScripts(listOf(script)),
                        DiskStartupMode.MIGRATE_EXISTING,
                        observe = { boundary, _ ->
                            if (boundary == stop && (stop != MigrationBoundary.BEFORE_INDEX || ++started == 2)) {
                                storage.synch()
                                Runtime.getRuntime().halt(point)
                            }
                        },
                    ).prepareForRuntime(target)
                }
            } else {
                StaticStoreContainer.withMigratedDiskStore(
                    Path.of(args[0]), "schema-evolution", "admin", "password", DiskStartupMode.MIGRATE_EXISTING,
                    DiskStartupAssurances(true, true, true), listOf(script), autoIndexSimpleProperties = false,
                ) { error("Unexpected service publication before the requested process stop") }
            }
            error("Unexpected completion before the requested process stop")
        }
    }
}
