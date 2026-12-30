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
import kotlinx.dnq.XdEnumEntity
import kotlinx.dnq.XdEnumEntityType
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.singleton.XdSingletonEntityType
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** V2 adds both types, V3 removes them, V4 brings both back under the same stored names. */
class ProvisioningLeapDiskTest : SchemaEvolutionTestBase() {
    class Account(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Account>()
        var previous by xdStringProp(indexed = false)
    }

    class Mode(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<Mode>() {
            val ON by enumField { title = "enabled" }
        }
        var title by xdRequiredStringProp(indexed = false)
    }

    class Policy(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<Policy>() {
            override fun Policy.initSingleton() {
                if (version == null) version = "V2"
                if (mode == null) mode = Mode.ON
                initialized = version
            }
        }
        var version by xdStringProp(indexed = false)
        var initialized by xdStringProp(indexed = false)
        var mode: Mode? by xdLink0_1(Mode)
    }

    @Test fun skippedTypesExistOnlyDuringTheWriter() = upgrade(bootV2 = false, bootV3 = true)
    @Test fun retiredTypesCanBeReintroducedAfterPhysicalRemoval() = upgrade(bootV2 = true, bootV3 = true)
    @Test fun freshIntermediateBaselineUsesRuntimeSeedsWithoutRunningTheProducer() =
        upgrade(bootV2 = true, bootV3 = false, freshV2 = true)
    @Test fun oneWriterCanDeleteAndRecreateProvisionalRecords() = upgrade(bootV2 = false, bootV3 = false)
    @Test fun oneWriterCanDeleteAndRecreatePersistedRecords() = upgrade(bootV2 = true, bootV3 = false)

    private fun upgrade(bootV2: Boolean, bootV3: Boolean, freshV2: Boolean = false) = isolated {
        val mode = link("Policy", "mode", "Mode")
        val ran = mutableListOf<String>()
        fun MigrationContext.provision(version: String) {
            val enabled = ensureEnum("Mode", "ON") { setString("title", "enabled") }
            val policy = ensureSingleton("Policy") {
                setString("version", version)
                setLink(mode, enabled)
            }
            assertEquals(version, policy.getString("version"))
            assertEquals(enabled.localId, policy.getLink(mode)?.localId)
        }
        val introduce = MigrationScript("introduce-policy") {
            ran += "V2"
            provision("V2")
        }
        val retire = MigrationScript("retire-policy") {
            ran += "V3"
            val policy = ensureSingleton("Policy") { error("Lost V2 policy") }
            val enabled = ensureEnum("Mode", "ON") { error("Lost V2 mode") }
            val selected = assertNotNull(policy.getLink(mode))
            assertEquals(enabled.localId, selected.localId)
            val oldValue = policy.getStringNotNull("version") + ":" + selected.getStringNotNull("title")
            query("Account").single().setString("previous", oldValue)
            policy.setLink(mode, null)
            policy.delete()
            enabled.delete()
            assertTrue(query("Policy").none())
            assertTrue(query("Mode").none())
        }
        val restore = MigrationScript("restore-policy") {
            ran += "V4"
            assertTrue(query("Policy").none())
            assertTrue(query("Mode").none())
            provision("V4")
        }
        if (freshV2) install(Account, Mode, Policy) else install(Account)
        val accountId = start(CREATE_ONLY, if (freshV2) listOf(introduce) else emptyList()) { store ->
            store.transactional { Account.new().xdId }
        }
        if (bootV2 && !freshV2) {
            install(Account, Mode, Policy)
            start(MIGRATE_EXISTING, listOf(introduce)) { store -> store.transactional(readonly = true) {
                assertEquals("V2", Policy.get().initialized)
                assertEquals(Mode.ON, Policy.get().mode)
            } }
        }
        if (bootV3) {
            install(Account)
            start(MIGRATE_EXISTING, listOf(introduce, retire)) { store -> store.transactional(readonly = true) {
                assertEquals("V2:enabled", Account.all().toList().single().previous)
            } }
            readDisk { db ->
                assertNull(db.schema.getClass("Policy"))
                assertNull(db.schema.getClass("Mode"))
                assertNull(db.schema.getClass("Policy__mode_link"))
            }
        }
        install(Account, Mode, Policy)
        val catalog = listOf(introduce, retire, restore)
        for (startup in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
            start(startup, catalog) { store -> store.transactional(readonly = true) {
                val account = Account.all().toList().single()
                assertEquals(accountId, account.xdId)
                assertEquals("V2:enabled", account.previous)
                val policy = Policy.all().toList().single()
                assertEquals("V4", policy.version)
                assertEquals("V4", policy.initialized)
                assertEquals(Mode.all().toList().single(), policy.mode)
                assertEquals(Mode.ON, policy.mode)
            } }
        }
        assertEquals(if (freshV2) listOf("V3", "V4") else listOf("V2", "V3", "V4"), ran)
    }
}
