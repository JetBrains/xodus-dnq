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
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BootstrapEvolutionDiskTest : SchemaEvolutionTestBase() {
    private val phaseLink = directed(requiredOne("BootstrapTicket", "phase"), "BootstrapPhase")

    @Test
    fun scriptsSeePersistedEnumAndSingletonBeforeBootstrapAndSurviveFailedInitialization() = isolated {
        install(PhaseV1, SettingsV1, TicketV1)
        val (phaseId, settingsId, ticketId) = start(CREATE_ONLY) { store ->
            store.transactional {
                val phase = PhaseV1.ACTIVE
                val settings = SettingsV1.get()
                val ticket = TicketV1.new { this.phase = phase }
                Triple(phase.xdId, settings.xdId, ticket.xdId)
            }
        }

        val script = MigrationScript("audit-bootstrap-entities") {
            val ticket = rows("BootstrapTicket").single()
            val phase = assertNotNull(ticket.linkedRow(phaseLink))
            val settings = rows("BootstrapSettings").single()
            assertEquals(listOf("ACTIVE", "IDLE"), rows("BootstrapPhase")
                .map { it.requireText(XdEnumEntity.ENUM_CONST_NAME_FIELD) }.sorted())
            assertEquals("ACTIVE", phase.requireText(XdEnumEntity.ENUM_CONST_NAME_FIELD))
            assertEquals("seed-settings", settings.requireText("marker"))
            ticket.writeText("audit", "ACTIVE|seed-settings")
        }
        val catalog = listOf(script)
        install(PhaseV2, SettingsV2, FailingTicket)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any {
            it.message == "ticket initializer failed after migration"
        }, "$failure")
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(session))
            session.activeTransaction.query("select from BootstrapTicket").use {
                assertEquals("ACTIVE|seed-settings", it.toList().single().getProperty<String>("audit"))
            }
            session.activeTransaction.query("select from BootstrapPhase").use {
                assertEquals(listOf("ACTIVE", "IDLE"), it.toList().map { row ->
                    assertNotNull(row.getProperty<String>(XdEnumEntity.ENUM_CONST_NAME_FIELD))
                }.sorted())
            }
        }

        install(PhaseV2, SettingsV2, TicketV2)
        val skipped = MigrationScript(script.id) { error("Committed script replayed on reopen") }
        val newIds = (1..2).map {
            start(OPEN_EXISTING, listOf(skipped)) { store ->
                store.transactional(readonly = true) {
                    val ticket = TicketV2.all().toList().single()
                    assertEquals(ticketId, ticket.xdId)
                    assertEquals("ACTIVE|seed-settings", ticket.audit)
                    assertEquals(phaseId, ticket.phase.xdId)
                    assertEquals(phaseId, PhaseV2.ACTIVE.xdId)
                    assertEquals(listOf("ACTIVE", "IDLE", "NEW"), PhaseV2.all().toList().map { it.name }.sorted())
                    assertEquals(1, SettingsV2.all().toList().size)
                    assertEquals(settingsId, SettingsV2.get().xdId)
                    assertEquals("seed-settings", SettingsV2.get().marker)
                    PhaseV2.NEW.xdId
                }
            }
        }
        assertEquals(newIds[0], newIds[1])
        readDisk { assertEquals(emptyList(), ScalarMigrationScripts(listOf(skipped)).pendingIds(it)) }
    }

    class PhaseV1(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV1>("BootstrapPhase") {
            val ACTIVE by enumField { title = "active" }
            val IDLE by enumField { title = "idle" }
        }
        var title by xdRequiredStringProp()
    }

    class PhaseV2(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV2>("BootstrapPhase") {
            val ACTIVE by enumField { title = "active" }
            val IDLE by enumField { title = "idle" }
            val NEW by enumField { title = "new" }
        }
        var title by xdRequiredStringProp()
    }

    class SettingsV1(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<SettingsV1>("BootstrapSettings") {
            override fun SettingsV1.initSingleton() { marker = "seed-settings" }
        }
        var marker by xdRequiredStringProp()
    }

    class SettingsV2(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<SettingsV2>("BootstrapSettings") {
            override fun SettingsV2.initSingleton() { marker = "duplicate-settings" }
        }
        var marker by xdRequiredStringProp()
    }

    class TicketV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV1>("BootstrapTicket")
        var phase: PhaseV1 by xdLink1(PhaseV1)
    }

    class FailingTicket(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<FailingTicket>("BootstrapTicket") {
            override fun initEntityType(): Unit = error("ticket initializer failed after migration")
        }
        var phase: PhaseV2 by xdLink1(PhaseV2)
        var audit by xdRequiredStringProp(indexed = false)
    }

    class TicketV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV2>("BootstrapTicket")
        var phase: PhaseV2 by xdLink1(PhaseV2)
        var audit by xdRequiredStringProp(indexed = false)
    }
}
