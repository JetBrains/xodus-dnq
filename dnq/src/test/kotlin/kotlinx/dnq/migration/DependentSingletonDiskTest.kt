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
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.singleton.XdSingletonEntityType
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdBooleanProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DependentSingletonDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun dependentNativeInitializationRollsBackTogetherAndRetriesWithoutReplayingScripts() = isolated {
        install(Seed)
        start(CREATE_ONLY) {}
        // The dependency forces the prerequisite to finish first, regardless of type iteration order.
        install(Seed, DependentSettings, PrerequisiteSettings)
        PrerequisiteSettings.initializations = 0
        DependentSettings.initializations = 0
        DependentSettings.failInitialization = true
        val provision = MigrationScript("provision-dependent-settings") {
            ensureSingleton("DependentPrerequisiteSettings") {
                setString("title", "chosen-by-script")
            }
            ensureSingleton("DependentSettings") {
                setString("owner", "chosen-by-script")
            }
        }
        val catalog = listOf(provision)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any {
            it.message == "dependent initializer failed after prerequisite returned"
        }, "$failure")
        assertEquals(1, PrerequisiteSettings.initializations)
        assertEquals(1, DependentSettings.initializations)
        readDisk { db ->
            assertTrue(ScalarMigrationScripts(catalog).pendingIds(db).isEmpty())
            db.activeTransaction.query("select from DependentPrerequisiteSettings").use { rows ->
                val prerequisite = rows.toList().single()
                assertEquals("chosen-by-script", prerequisite.getProperty<String>("title"))
                assertNull(prerequisite.getProperty<String>("ready"))
            }
            db.activeTransaction.query("select from DependentSettings").use { rows ->
                val dependent = rows.toList().single()
                assertEquals("chosen-by-script", dependent.getProperty<String>("owner"))
                assertNull(dependent.getProperty<String>("summary"))
            }
        }

        DependentSettings.failInitialization = false
        val noReplay = listOf(MigrationScript(provision.id) { error("Provisioning script replayed") })
        val ids = start(OPEN_EXISTING, noReplay) { store ->
            store.transactional(readonly = true) {
                val prerequisite = PrerequisiteSettings.get()
                val dependent = DependentSettings.get()
                assertEquals("chosen-by-script", prerequisite.title)
                assertEquals("ready", prerequisite.ready)
                assertEquals("chosen-by-script", dependent.owner)
                assertEquals("chosen-by-script/ready", dependent.summary)
                assertEquals(1, PrerequisiteSettings.all().toList().size)
                assertEquals(1, DependentSettings.all().toList().size)
                prerequisite.xdId to dependent.xdId
            }
        }
        assertEquals(2, PrerequisiteSettings.initializations)
        assertEquals(2, DependentSettings.initializations)
        start(OPEN_EXISTING, noReplay) { store ->
            store.transactional(readonly = true) {
                assertEquals(ids.first, PrerequisiteSettings.get().xdId)
                assertEquals(ids.second, DependentSettings.get().xdId)
                assertEquals("chosen-by-script/ready", DependentSettings.get().summary)
            }
        }
        assertEquals(2, PrerequisiteSettings.initializations)
        assertEquals(2, DependentSettings.initializations)
        readDisk { assertTrue(ScalarMigrationScripts(noReplay).pendingIds(it).isEmpty()) }
    }

    @Test
    fun abortedEarlyLookupDoesNotSuppressTheSameStoresInitializationPass() = isolated {
        install(Seed)
        start(CREATE_ONLY) {}
        install(Seed, EarlyLookup, PrerequisiteSettings)
        PrerequisiteSettings.initializations = 0
        val script = MigrationScript("same-store-retry") {
            ensureSingleton("DependentPrerequisiteSettings") { setString("title", "from-script") }
        }
        start(MIGRATE_EXISTING, listOf(script)) { store ->
            assertEquals(2, PrerequisiteSettings.initializations)
            store.transactional(readonly = true) {
                val settings = PrerequisiteSettings.get()
                assertEquals("from-script", settings.title)
                assertEquals("ready", settings.ready)
            }
        }
    }

    class EarlyLookup(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<EarlyLookup>() {
            override fun initEntityType() {
                // A type hook can read the singleton before the normal singleton pass.
                StaticStoreContainer.store.transactional(isNew = true) { tx ->
                    assertEquals("ready", PrerequisiteSettings.get().ready)
                    assertEquals("ready", PrerequisiteSettings.get().ready)
                    assertEquals(1, PrerequisiteSettings.initializations)
                    tx.abort()
                }
            }
        }
    }

    @Test
    fun applicationManagedCompletionPreservesScriptDefaultsAndLaterAdminEdits() = isolated {
        install(Seed)
        start(CREATE_ONLY) {}
        install(Seed, ApplicationSettings)
        val provision = MigrationScript("provision-application-settings") {
            ensureSingleton("DependentApplicationSettings") {
                setString("owner", "chosen-by-script")
                setBoolean("initializationPending", true)
            }
        }
        val catalog = listOf(provision)
        val id = start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional {
                val settings = ApplicationSettings.all().toList().single()
                assertEquals("chosen-by-script", settings.owner)
                assertTrue(settings.initializationPending)
                assertNull(settings.value)
                settings.initializeAfterMigration()
                assertEquals("chosen-by-script", settings.owner)
                assertEquals("application-default", settings.value)
                settings.xdId
            }
        }
        val noReplay = listOf(MigrationScript(provision.id) { error("Application script replayed") })
        start(OPEN_EXISTING, noReplay) { store ->
            store.transactional {
                val settings = ApplicationSettings.all().toList().single()
                assertEquals(id, settings.xdId)
                assertEquals(false, settings.initializationPending)
                settings.owner = "admin-edited-owner"
                settings.value = "admin-edited-value"
            }
        }
        start(OPEN_EXISTING, noReplay) { store ->
            store.transactional {
                val settings = ApplicationSettings.all().toList().single()
                settings.initializeAfterMigration()
                assertEquals(id, settings.xdId)
                assertEquals(false, settings.initializationPending)
                assertEquals("admin-edited-owner", settings.owner)
                assertEquals("admin-edited-value", settings.value)
            }
        }
        readDisk { assertTrue(ScalarMigrationScripts(noReplay).pendingIds(it).isEmpty()) }
    }

    private fun ApplicationSettings.initializeAfterMigration() {
        if (initializationPending) {
            if (owner == null) owner = "application-default-owner"
            value = "application-default"
            initializationPending = false
        }
    }

    class Seed(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Seed>("DependentSeed")
    }

    class PrerequisiteSettings(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<PrerequisiteSettings>("DependentPrerequisiteSettings") {
            var initializations = 0
            override fun PrerequisiteSettings.initSingleton() {
                initializations++
                if (title == null) title = "default-title"
                ready = "ready"
            }
        }
        var title by xdStringProp(indexed = false)
        var ready by xdStringProp(indexed = false)
    }

    class DependentSettings(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<DependentSettings>("DependentSettings") {
            var initializations = 0
            var failInitialization = false
            override fun DependentSettings.initSingleton() {
                val prerequisite = PrerequisiteSettings.get()
                initializations++
                if (owner == null) owner = "default-owner"
                summary = "${prerequisite.title}/${prerequisite.ready}"
                if (failInitialization) error("dependent initializer failed after prerequisite returned")
            }
        }
        var owner by xdStringProp(indexed = false)
        var summary by xdStringProp(indexed = false)
    }

    class ApplicationSettings(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ApplicationSettings>("DependentApplicationSettings")
        var owner by xdStringProp(indexed = false)
        var value by xdStringProp(indexed = false)
        var initializationPending by xdBooleanProp(indexed = false)
    }
}
