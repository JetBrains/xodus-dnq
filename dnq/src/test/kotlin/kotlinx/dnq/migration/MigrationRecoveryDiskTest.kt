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

import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MigrationRecoveryDiskTest : SchemaEvolutionTestBase() {
    class Entry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Entry>("RecoveryEntry") {
            var initializationFailure: Exception? = null
            override fun initEntityType() { initializationFailure?.let { throw it } }
        }
        var name by xdRequiredStringProp(indexed = false)
    }

    class UniqueEntry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UniqueEntry>("RecoveryEntry") {
            override val compositeIndices = listOf(listOf(UniqueEntry::name))
        }
        var name by xdRequiredStringProp(indexed = false)
    }

    private val assurances = DiskStartupAssurances(true, true, true)
    private val failures = mutableListOf<Pair<MigrationRecovery, Throwable>>()

    private fun launch(
        scripts: List<Migration>, mode: DiskStartupMode = MIGRATE_EXISTING,
        reportingFailure: Exception? = null, services: () -> Unit = { error("Unexpected service publication") },
    ) = StaticStoreContainer.withMigratedDiskStore(
        folder.root.toPath(), "schema-evolution", "admin", "password", mode, assurances, scripts,
        autoIndexSimpleProperties = false, onStartupFailure = { recovery, cause ->
            failures.add(recovery to cause)
            if (reportingFailure != null) throw reportingFailure
        },
    ) { services() }

    @Test
    fun failedScriptReportsConfirmedRollbackEvenWhenTheReporterThrows() = isolated {
        install(Entry)
        start(CREATE_ONLY) { store -> store.transactional { Entry.new { name = "before" } } }
        val problem = IllegalStateException("script failed")
        val reporter = IllegalArgumentException("reporter failed")
        val catalog = listOf(MigrationScript("edit") {
            query("RecoveryEntry").single().setString("name", "pending")
            throw problem
        })
        assertSame(problem, assertFails { launch(catalog, reportingFailure = reporter) })
        assertEquals(MigrationRecovery.MIGRATION_ROLLED_BACK to problem, failures.single())
        assertTrue(reporter in problem.suppressed)
        readDisk { db -> assertEquals(listOf("edit"), ScalarMigrationScripts(catalog).pendingIds(db)) }
        start(OPEN_EXISTING) { store ->
            assertEquals("before", store.transactional(readonly = true) { Entry.all().toList().single().name })
        }
    }

    @Test
    fun duplicateBuildRequiresRepairWithoutReplayingCommittedScripts() = isolated {
        install(Entry)
        start(CREATE_ONLY) { store -> store.transactional { repeat(2) { Entry.new { name = "same" } } } }
        install(UniqueEntry)
        var runs = 0
        val catalog = listOf(MigrationScript("once") { runs++ })
        val failure = assertFails { launch(catalog) }
        assertIs<UniqueIndexViolationException>(failure)
        assertEquals(MigrationRecovery.INDEX_REPAIR_REQUIRED to failure, failures.single())
        val repair = MigrationScript("repair") { query("RecoveryEntry").first().setString("name", "distinct") }
        start(MIGRATE_EXISTING, catalog + repair) { store ->
            assertEquals(setOf("same", "distinct"), store.transactional(readonly = true) {
                UniqueEntry.all().toList().map { it.name }.toSet()
            })
        }
        assertEquals(1, runs)
    }

    @Test
    fun interruptedBuildReportsUnconfirmedIndexesNotScriptRollback() = isolated {
        install(Entry)
        start(CREATE_ONLY) { store -> store.transactional { Entry.new { name = "before" } } }
        install(UniqueEntry)
        val scripts = listOf(MigrationScript("edit") { query("RecoveryEntry").single().setString("name", "after") })
        val stop = IllegalStateException("stop before external build")
        withDiskMigrationTarget(folder.root.toPath(), "schema-evolution", "admin", "password", MIGRATE_EXISTING, assurances) { target ->
            val runner = ScalarMigrationRunner(XdModel.captureMigrationDeclarations(), ScalarMigrationScripts(scripts),
                MIGRATE_EXISTING, observe = { boundary, _ -> if (boundary == MigrationBoundary.BEFORE_INDEX) throw stop })
            assertSame(stop, assertFails { runner.prepareForRuntime(target) })
            assertEquals(MigrationRecovery.INDEXES_UNCONFIRMED, target.recoveryAfter(stop))
        }
        start(MIGRATE_EXISTING, listOf(MigrationScript("edit") { error("Replayed") })) { store ->
            assertEquals("after", store.transactional(readonly = true) { UniqueEntry.all().toList().single().name })
        }
    }

    @Test
    fun rejectionAtCommitDoesNotClaimThatTheWriterRolledBack() = isolated {
        install(UniqueEntry)
        start(CREATE_ONLY) { store ->
            store.transactional {
                UniqueEntry.new { name = "one" }
                UniqueEntry.new { name = "two" }
            }
        }
        var bodyCompleted = false
        val catalog = listOf(MigrationScript("collide") {
            query("RecoveryEntry").single { it.getStringNotNull("name") == "two" }.setString("name", "one")
            bodyCompleted = true
        })
        val failure = assertFails { launch(catalog) }
        assertTrue(bodyCompleted)
        assertEquals(MigrationRecovery.COMMIT_UNCERTAIN to failure, failures.single())
        readDisk { db -> assertEquals(listOf("collide"), ScalarMigrationScripts(catalog).pendingIds(db)) }
    }

    @Test
    fun blockedOpenReportsIndexInterventionWithoutAdmittingServices() = isolated {
        install(UniqueEntry)
        start(CREATE_ONLY) {}
        disk { db ->
            db.begin()
            ScalarMigrationScripts(emptyList()).markIndexBuild(db, setOf("RecoveryEntry_name_unique"))
            db.commit()
        }
        val failure = assertFails { launch(emptyList(), OPEN_EXISTING) }
        assertEquals(MigrationRecovery.INDEX_REPAIR_REQUIRED to failure, failures.single())
        readDisk { db -> assertTrue(db.schema.indexExists("RecoveryEntry_name_unique")) }
    }

    @Test
    fun initializationFailureIsNotARollbackAndServiceFailuresAreNotStartupFailures() = isolated {
        install(Entry)
        val catalog = listOf(MigrationScript("baseline") { error("Baseline script must not run") })
        val initializer = IllegalStateException("initializer failed")
        Entry.initializationFailure = initializer
        try {
            assertSame(initializer, assertFails { launch(catalog, CREATE_ONLY) })
        } finally {
            Entry.initializationFailure = null
        }
        assertEquals(MigrationRecovery.RUNTIME_INITIALIZATION_FAILED to initializer, failures.single())
        val service = IllegalStateException("service failed")
        assertSame(service, assertFails { launch(catalog, OPEN_EXISTING) { throw service } })
        assertEquals(1, failures.size)
    }
}
