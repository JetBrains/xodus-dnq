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
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnsureSingletonDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun initializesScriptCreatedNativeSingletonAfterFailedBootstrapWithoutReplayingScript() =
        newlyCreatedNativeSingleton(purge = false)

    @Test
    fun purgePreservesInitializationOfScriptCreatedNativeSingletonAfterFailedBootstrap() =
        newlyCreatedNativeSingleton(purge = true)

    private fun newlyCreatedNativeSingleton(purge: Boolean) = isolated {
        install(Seed)
        start(CREATE_ONLY) {}
        install(Seed, ScriptedSettings)
        ScriptedSettings.failInitialization = true
        ScriptedSettings.initializations = 0
        val script = MigrationScript("ensure-scripted-settings") {
            val settings = ensureSingleton("EnsureScriptedSettings") {
                setString("requiredFromScript", "supplied")
            }
            assertEquals(settings.localId, ensureSingleton("EnsureScriptedSettings") {
                error("Existing singleton was initialized by the script again")
            }.localId)
        }
        val catalog = listOf(script)
        val cleanup = MigrationCleanupPolicy(purgeObsoleteData = purge)
        val failure = rejectStart(MIGRATE_EXISTING, catalog, cleanup)
        assertTrue(generateSequence(failure) { it.cause }.any {
            it.message == "singleton bootstrap failed"
        }, "$failure")
        assertEquals(1, ScriptedSettings.initializations)
        readDisk { session ->
            assertTrue(ScalarMigrationScripts(catalog).pendingIds(session).isEmpty())
            session.activeTransaction.query("select from EnsureScriptedSettings").use { rows ->
                val settings = rows.toList().single()
                assertEquals("supplied", settings.getProperty<String>("requiredFromScript"))
                assertNull(settings.getProperty<String>("initialized"))
            }
        }

        ScriptedSettings.failInitialization = false
        val noReplay = listOf(MigrationScript(script.id) { error("Committed singleton script replayed") })
        val id = start(OPEN_EXISTING, noReplay) { store ->
            store.transactional(readonly = true) {
                val settings = ScriptedSettings.get()
                assertEquals("supplied", settings.requiredFromScript)
                assertEquals("initialized", settings.initialized)
                assertEquals(1, ScriptedSettings.all().toList().size)
                settings.xdId
            }
        }
        assertEquals(2, ScriptedSettings.initializations)
        start(OPEN_EXISTING, noReplay) { store ->
            store.transactional(readonly = true) {
                assertEquals(id, ScriptedSettings.get().xdId)
                assertEquals("initialized", ScriptedSettings.get().initialized)
            }
        }
        assertEquals(2, ScriptedSettings.initializations)
    }

    @Test
    fun doesNotChangeExistingNativeOrAdministrativeSingletons() = isolated {
        install(ExistingSettings, Administrator)
        val (settingsId, adminId) = start(CREATE_ONLY) { store ->
            store.transactional {
                ExistingSettings.get().xdId to Administrator.new { value = "operator" }.xdId
            }
        }
        val script = MigrationScript("ensure-existing-singletons") {
            ensureSingleton("EnsureExistingSettings") { error("Existing native singleton was modified") }
            ensureSingleton("EnsureAdministrator") { error("Existing administrator was modified") }
        }
        repeat(2) { opening ->
            start(if (opening == 0) MIGRATE_EXISTING else OPEN_EXISTING, listOf(script)) { store ->
                store.transactional(readonly = true) {
                    assertEquals(settingsId, ExistingSettings.get().xdId)
                    assertEquals("original", ExistingSettings.get().value)
                    assertEquals(adminId, Administrator.all().toList().single().xdId)
                    assertEquals("operator", Administrator.all().toList().single().value)
                }
            }
        }
    }

    @Test
    fun createsOrdinaryApplicationSingletonWithoutNativeInitialization() = isolated {
        install(Seed)
        start(CREATE_ONLY) {}
        install(Seed, ApplicationSettings)
        val script = MigrationScript("ensure-application-settings") {
            ensureSingleton("EnsureApplicationSettings") { setString("value", "from-script") }
        }
        val id = start(MIGRATE_EXISTING, listOf(script)) { store ->
            store.transactional(readonly = true) {
                assertEquals("from-script", ApplicationSettings.all().toList().single().value)
                ApplicationSettings.all().toList().single().xdId
            }
        }
        start(OPEN_EXISTING, listOf(MigrationScript(script.id) { error("Application script replayed") })) { store ->
            store.transactional(readonly = true) {
                val settings = ApplicationSettings.all().toList().single()
                assertEquals(id, settings.xdId)
                assertEquals("from-script", settings.value)
            }
        }
    }

    @Test
    fun rejectsTwoDirectSingletonMatches() = ambiguousSingleton(descendants = false)

    @Test
    fun rejectsTwoDescendantSingletonMatches() = ambiguousSingleton(descendants = true)

    private fun ambiguousSingleton(descendants: Boolean) = isolated {
        install(ApplicationSettings, DerivedSettings)
        start(CREATE_ONLY) { store ->
            store.transactional {
                repeat(2) { index ->
                    if (descendants) DerivedSettings.new { value = "child-$index" }
                    else ApplicationSettings.new { value = "root-$index" }
                }
            }
        }
        val script = MigrationScript("ambiguous-application-settings") {
            ensureSingleton("EnsureApplicationSettings") { error("Ambiguous row was modified") }
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(script))
        assertTrue("Multiple matching records" in failure.message.orEmpty(), "$failure")
        readDisk { session ->
            assertEquals(listOf(script.id), ScalarMigrationScripts(listOf(script)).pendingIds(session))
            session.activeTransaction.query("select from EnsureApplicationSettings").use { rows ->
                assertEquals(setOf(if (descendants) "child-0" else "root-0",
                    if (descendants) "child-1" else "root-1"),
                    rows.toList().map { it.getProperty<String>("value") }.toSet())
            }
        }
    }

    class Seed(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Seed>("EnsureSeed")
    }

    class ScriptedSettings(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<ScriptedSettings>("EnsureScriptedSettings") {
            var failInitialization = false
            var initializations = 0
            override fun ScriptedSettings.initSingleton() {
                initializations++
                initialized = "initialized"
                if (failInitialization) error("singleton bootstrap failed")
            }
        }
        var requiredFromScript by xdRequiredStringProp(indexed = false)
        var initialized by xdStringProp(indexed = false)
    }

    class ExistingSettings(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<ExistingSettings>("EnsureExistingSettings") {
            override fun ExistingSettings.initSingleton() { value = "original" }
        }
        var value by xdRequiredStringProp(indexed = false)
    }

    class Administrator(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Administrator>("EnsureAdministrator")
        var value by xdRequiredStringProp(indexed = false)
    }

    open class ApplicationSettings(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ApplicationSettings>("EnsureApplicationSettings")
        var value by xdRequiredStringProp(indexed = false)
    }

    class DerivedSettings(entity: Entity) : ApplicationSettings(entity) {
        companion object : XdNaturalEntityType<DerivedSettings>("EnsureDerivedSettings")
    }
}
