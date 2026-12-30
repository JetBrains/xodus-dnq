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
package jetbrains.exodus.migrate

import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdEnumEntity
import kotlinx.dnq.XdEnumEntityType
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.singleton.XdSingletonEntityType
import kotlinx.dnq.xdStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class XodusImportLookupIdentityTest {
    @get:Rule val temporary = TemporaryFolder()

    class PrimaryPhase(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PrimaryPhase>("PrimaryPhase") {
            val ACTIVE by enumField { description = "initialized" }
            val NEW by enumField { description = "new" }
        }
        var description by xdStringProp(indexed = false)
    }

    class OtherPhase(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<OtherPhase>("OtherPhase") {
            val ACTIVE by enumField { description = "other" }
        }
        var description by xdStringProp(indexed = false)
    }

    open class Settings(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<Settings>("Settings") {
            override fun Settings.initSingleton() { marker = "created" }
        }
        var marker by xdStringProp(indexed = false)
    }

    class SpecializedSettings(entity: Entity) : Settings(entity) {
        companion object : XdNaturalEntityType<SpecializedSettings>("SpecializedSettings")
    }

    @Test fun `case colliding enum names in one runtime scope refuse before baseline`() =
        withImportModel(PrimaryPhase) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("PrimaryPhase").setProperty(XdEnumEntity.ENUM_CONST_NAME_FIELD, "ACTIVE")
                    tx.newEntity("PrimaryPhase").setProperty(XdEnumEntity.ENUM_CONST_NAME_FIELD, "active")
                }
                val failure = assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
                assertTrue(generateSequence(failure) { it.cause }.any {
                    it.message?.contains("Ambiguous enum name") == true
                }, "$failure")
                assertFails { f.withRuntime { } }
                f.assertSourceRemains()
            }
        }

    @Test fun `singleton descendants also count as competing runtime candidates`() =
        withImportModel(Settings, SpecializedSettings) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Settings").setProperty("marker", "base")
                    tx.newEntity("SpecializedSettings").setProperty("marker", "child")
                }
                val failure = assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
                assertTrue(generateSequence(failure) { it.cause }.any {
                    it.message?.contains("Ambiguous singleton") == true
                }, "$failure")
                assertFails { f.withRuntime { } }
                f.assertSourceRemains()
            }
        }

    @Test fun `missing singleton is allocated once after import and keeps its ID cold`() =
        withImportModel(ImportedItem, Settings) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("Item").setProperty("title", "source") }
                assertEquals(1L, f.import().rows)
                repeat(2) {
                    f.withRuntime { store -> store.transactional(readonly = true) {
                        val settings = Settings.get()
                        assertEquals(0L, settings.entity.id.localId)
                        assertEquals("created", settings.marker)
                        assertEquals(1, Settings.all().toList().size)
                    } }
                }
            }
        }

    @Test fun `first upgrade fills missing identities without replacing imported values or replaying baseline`() =
        withImportModel(PrimaryPhase, Settings) {
            for (importSettings in listOf(false, true)) ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("PrimaryPhase").apply {
                        setProperty(XdEnumEntity.ENUM_CONST_NAME_FIELD, "ACTIVE")
                        setProperty("description", "old label")
                    }
                    if (importSettings) tx.newEntity("Settings").setProperty("marker", "admin")
                }
                val baseline = MigrationScript("before-import") { error("Replayed imported history") }
                assertTrue(f.import(scripts = listOf(baseline)).baselineCommitted)
                val provision = MigrationScript("after-import") {
                    val active = ensureEnum("PrimaryPhase", "ACTIVE") { error("Lost imported identity") }
                    assertEquals(0L, active.localId)
                    assertEquals("old label", active.getString("description"))
                    val added = ensureEnum("PrimaryPhase", "NEW") { setString("description", "pending") }
                    assertEquals(1L, added.localId)
                    val settings = ensureSingleton("Settings") { setString("marker", "provisioned") }
                    assertEquals(if (importSettings) "admin" else "provisioned", settings.getString("marker"))
                }
                val noReplay = MigrationScript(provision.id) { error("Replayed first upgrade") }
                for (script in listOf(provision, noReplay)) {
                    f.withRuntime(listOf(baseline, script)) { store -> store.transactional(readonly = true) {
                        assertEquals(mapOf(0L to "initialized", 1L to "new"),
                            PrimaryPhase.all().toList().associate { it.entity.id.localId to it.description })
                        val settings = Settings.all().toList().single()
                        assertEquals(0L, settings.entity.id.localId)
                        assertEquals(if (importSettings) "admin" else "created", settings.marker)
                    } }
                }
            }
        }

    @Test fun `unrelated enum constants and singleton reuse imported identities across cold starts`() =
        withImportModel(PrimaryPhase, OtherPhase, Settings) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("PrimaryPhase").setProperty(XdEnumEntity.ENUM_CONST_NAME_FIELD, "ACTIVE")
                    tx.newEntity("OtherPhase").setProperty(XdEnumEntity.ENUM_CONST_NAME_FIELD, "ACTIVE")
                    tx.newEntity("Settings").setProperty("marker", "imported")
                }
                assertEquals(3L, f.import().rows)
                repeat(2) {
                    f.withRuntime { store -> store.transactional(readonly = true) {
                        val primary = PrimaryPhase.all().toList().single { it.name == "ACTIVE" }
                        val other = OtherPhase.all().toList().single()
                        assertEquals(0L, primary.entity.id.localId)
                        assertEquals(0L, other.entity.id.localId)
                        assertEquals(primary.entity.id, PrimaryPhase.ACTIVE.entity.id)
                        assertEquals(other.entity.id, OtherPhase.ACTIVE.entity.id)
                        assertEquals("initialized", PrimaryPhase.ACTIVE.description)
                        assertEquals("other", OtherPhase.ACTIVE.description)
                        assertEquals(1L, PrimaryPhase.NEW.entity.id.localId)
                        assertEquals(2, PrimaryPhase.all().toList().size)
                        assertEquals(0L, Settings.get().entity.id.localId)
                        assertEquals("imported", Settings.get().marker)
                        assertEquals(1, Settings.all().toList().size)
                    } }
                }
            }
        }
}
