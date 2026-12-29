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

import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.xdRequiredStringProp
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
    fun interruptedPartialIndexBatchRefusesStartupUntilRegistrationsAreResolved() = isolated {
        interruptedIndexBatch(AFTER_FIRST_INDEX, 1)
    }

    @Test
    fun interruptedCompleteIndexBatchRefusesStartupUntilConfirmation() = isolated {
        interruptedIndexBatch(AFTER_ALL_INDEXES, 2)
    }

    private fun interruptedIndexBatch(point: Int, expectedRegistrations: Int) {
        install(Entry)
        start(DiskStartupMode.CREATE_ONLY) { store ->
            store.transactional { Entry.new { name = "original" } }
        }
        crash(point)
        val names = listOf("CrashEntry_name", "CrashEntry_tag")
        readDisk { db ->
            assertEquals(expectedRegistrations, names.count(db.schema::indexExists))
            db.activeTransaction.query("select name, tag from CrashEntry").use {
                val row = it.toList().single()
                assertEquals("updated", row.getProperty<String>("name"))
                assertEquals("group", row.getProperty<String>("tag"))
            }
        }
        install(IndexedEntry)
        val catalog = listOf(MigrationScript(UPDATE) { error("Replayed a committed script") })
        val remaining = names.toMutableSet()
        repeat(expectedRegistrations) {
            val readFailure = rejectStart(DiskStartupMode.OPEN_EXISTING, catalog)
            val retryFailure = rejectStart(DiskStartupMode.MIGRATE_EXISTING, catalog)
            val blocked = remaining.single { name -> "Unconfirmed index build '$name'" in retryFailure.message.orEmpty() }
            assertTrue("Unconfirmed index build '$blocked'" in readFailure.message.orEmpty(), "$readFailure")
            // Resolving one member must not grant permission to trust the rest of the batch.
            disk { db -> db.sharedContext.indexManager.dropIndex(db, blocked) }
            remaining.remove(blocked)
        }
        start(DiskStartupMode.MIGRATE_EXISTING, catalog) { store ->
            assertEquals("updated", store.transactional(readonly = true) { IndexedEntry.all().toList().single().name })
        }
        readDisk { db ->
            assertFalse(ScalarMigrationScripts(catalog).readState(db).abandonedBuild)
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

        private fun update(afterWrite: () -> Unit) = MigrationScript(UPDATE) {
            val entry = rows("CrashEntry").single()
            check(entry.requireText("name") == "original")
            entry.writeText("name", "updated")
            afterWrite()
        }

        private fun indexUpdate() = MigrationScript(UPDATE) {
            val entry = rows("CrashEntry").single()
            check(entry.requireText("name") == "original")
            entry.writeText("name", "updated")
            entry.writeText("tag", "group")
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
