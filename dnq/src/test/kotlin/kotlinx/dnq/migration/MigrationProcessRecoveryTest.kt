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

import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MigrationProcessRecoveryTest : SchemaEvolutionTestBase() {
    class Entry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Entry>("CrashEntry") {
            var afterCommit: (() -> Unit)? = null
            override fun initEntityType() { afterCommit?.invoke() }
        }
        var name by xdRequiredStringProp(indexed = false)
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
        private const val UPDATE = "update-entry"

        private fun update(afterWrite: () -> Unit) = MigrationScript(UPDATE) {
            val entry = rows("CrashEntry").single()
            check(entry.requireText("name") == "original")
            entry.writeText("name", "updated")
            afterWrite()
        }

        /** Only the isolated child JVM halts. Normal cleanup would mask an interrupted transaction. */
        @JvmStatic fun main(args: Array<String>) {
            val point = args[1].toInt()
            XdModel.registerNode(Entry)
            if (point == AFTER_COMMIT) Entry.afterCommit = { Runtime.getRuntime().halt(AFTER_COMMIT) }
            val script = update { if (point == BEFORE_COMMIT) Runtime.getRuntime().halt(BEFORE_COMMIT) }
            StaticStoreContainer.withMigratedDiskStore(
                Path.of(args[0]), "schema-evolution", "admin", "password", DiskStartupMode.MIGRATE_EXISTING,
                DiskStartupAssurances(true, true, true), listOf(script), autoIndexSimpleProperties = false,
            ) { error("Unexpected service publication before the requested process stop") }
        }
    }
}
