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

import com.jetbrains.youtrackdb.api.DatabaseType
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.CREATE_OR_MIGRATE
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.initMetaData
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CreateOrMigrateDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun ordinaryAndMigratingLaunchersKeepTheSameDefaultIndexes() = isolated {
        install(Person)
        val home = folder.newFolder("shared-policy")
        fun indexId() = checkNotNull(StaticStoreContainer.dbProvider).withSession { session ->
            checkNotNull(session.sharedContext.indexManager.getIndex(session, "Person_name")).indexId
        }
        var original: Number? = null
        isolated {
            val store = StaticStoreContainer.init(home, "people", DatabaseType.DISK)
            try {
                initMetaData(XdModel.hierarchy, store)
                store.transactional { Person.new { name = "Dana" } }
                original = indexId()
            } finally {
                try { store.close() } finally { checkNotNull(StaticStoreContainer.dbProvider).close() }
            }
        }
        StaticStoreContainer.withMigratedDiskStore(
            home.toPath(), "memory", "admin", "admin", CREATE_OR_MIGRATE, DiskStartupAssurances(true, true, true),
        ) { store ->
            assertEquals(original, indexId())
            assertEquals("Dana", store.transactional { Person.all().toList().single().name })
        }
    }

    @Test
    fun ordinaryDiskLauncherRejectsSkipSwitchBeforeAttachingUninitializedDatabase() = isolated {
        install(Person)
        val home = folder.newFolder("uninitialized")
        withDiskMigrationTarget(
            home.toPath(), "memory", "admin", "admin", CREATE_ONLY,
            DiskStartupAssurances(true, true, true),
        ) { target ->
            assertTrue(target.exclusivelyCreated)
        }

        val previous = System.setProperty("dnq.skipSchemaApplication", "true")
        try {
            val failure = assertFailsWith<IllegalStateException> {
                StaticStoreContainer.init(home, "people", DatabaseType.DISK)
            }
            assertTrue(failure.message.orEmpty().contains("dnq.skipSchemaApplication"))
            assertTrue(failure.message.orEmpty().contains("DISK startup readiness"))
            assertNull(StaticStoreContainer.db)
            assertNull(StaticStoreContainer.dbProvider)
            assertFailsWith<IllegalStateException> { StaticStoreContainer.store }
        } finally {
            if (previous == null) System.clearProperty("dnq.skipSchemaApplication")
            else System.setProperty("dnq.skipSchemaApplication", previous)
        }
        withDiskMigrationTarget(
            home.toPath(), "memory", "admin", "admin", OPEN_EXISTING,
            DiskStartupAssurances(true, true, true),
        ) { target ->
            assertFalse(target.exclusivelyCreated)
        }
    }

    @Test
    fun freshStoreSkipsSuppliedScriptsRecordsTheirIdsAndReopensWithoutReplaying() = isolated {
        install(Person)
        var skippedRuns = 0
        val initial = MigrationScript("initial") { skippedRuns++; error("Fresh scripts must not run") }
        start(CREATE_OR_MIGRATE, listOf(initial)) { store ->
            store.transactional { Person.new { name = "Dana" } }
        }
        assertEquals(0, skippedRuns)
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(listOf(initial)).pendingIds(session))
        }

        var laterRuns = 0
        val later = MigrationScript("later") {
            laterRuns++
            query("Person").single().setString("note", "upgraded")
        }
        repeat(2) {
            start(CREATE_OR_MIGRATE, listOf(initial, later)) { store ->
                assertEquals("upgraded", store.transactional { Person.all().toList().single().note })
            }
        }
        assertEquals(0, skippedRuns)
        assertEquals(1, laterRuns)
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(listOf(initial, later)).pendingIds(session))
        }
    }

    @Test
    fun failedPendingUpgradeRollsBackAndRetryRunsItExactlyOnce() = isolated {
        install(Person)
        start(CREATE_OR_MIGRATE) { store ->
            store.transactional { Person.new { name = "Dana" } }
        }
        var failures = 0
        val failing = MigrationScript("set-note") {
            failures++
            query("Person").single().setString("note", "uncommitted")
            error("upgrade interrupted")
        }
        rejectStart(CREATE_OR_MIGRATE, listOf(failing))
        assertEquals(1, failures)
        readDisk { session ->
            assertEquals(listOf(failing.id), ScalarMigrationScripts(listOf(failing)).pendingIds(session))
            session.activeTransaction.query("select note from Person").use { rows ->
                assertEquals(null, rows.toList().single().getProperty<String>("note"))
            }
        }

        var retries = 0
        val repaired = MigrationScript("set-note") {
            retries++
            query("Person").single().setString("note", "committed")
        }
        repeat(2) {
            start(CREATE_OR_MIGRATE, listOf(repaired)) { store ->
                assertEquals("committed", store.transactional { Person.all().toList().single().note })
            }
        }
        assertEquals(1, retries)
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(listOf(repaired)).pendingIds(session))
        }
    }

    @Test
    fun refusesToAdoptAnExistingEmptyDirectory() = isolated {
        install(Person)
        val empty = folder.root.toPath().resolve("schema-evolution")
        Files.createDirectory(empty)
        rejectStart(CREATE_OR_MIGRATE)
        assertTrue(Files.isDirectory(empty))
    }

    @Test
    fun refusesToAdoptAnExistingNativeDatabaseWithoutMigrationHistory() = isolated {
        install(Person)
        val path = folder.root.toPath().resolve("schema-evolution")
        withDiskMigrationTarget(
            folder.root.toPath(), "schema-evolution", "admin", "password", CREATE_ONLY,
            DiskStartupAssurances(true, true, true),
        ) { target ->
            assertTrue(target.exclusivelyCreated)
        }
        rejectStart(CREATE_OR_MIGRATE)
        assertTrue(Files.isDirectory(path))
        withDiskMigrationTarget(
            folder.root.toPath(), "schema-evolution", "admin", "password", OPEN_EXISTING,
            DiskStartupAssurances(true, true, true),
        ) { target ->
            assertFalse(target.exclusivelyCreated)
        }
    }

    class Person(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Person>("Person")
        var name by xdRequiredStringProp()
        var note by xdStringProp()
    }
}
