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
    private val phaseLink = link("BootstrapTicket", "phase", "BootstrapPhase")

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
            val ticket = query("BootstrapTicket").single()
            val phase = assertNotNull(ticket.getLink(phaseLink))
            val settings = query("BootstrapSettings").single()
            assertEquals(listOf("ACTIVE", "IDLE"), query("BootstrapPhase")
                .map { it.getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD) }.sorted())
            assertEquals("ACTIVE", phase.getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD))
            assertEquals("seed-settings", settings.getStringNotNull("marker"))
            ticket.setString("audit", "ACTIVE|seed-settings")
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

    @Test
    fun assigningAnEnumConstantIntroducedInASkippedReleaseRequiresItsBootstrap() =
        needsIntermediateBootstrap(useEnum = true)

    @Test
    fun readingASingletonIntroducedInASkippedReleaseRequiresItsBootstrap() =
        needsIntermediateBootstrap(useEnum = false)

    private fun needsIntermediateBootstrap(useEnum: Boolean) = isolated {
        install(PhaseV1, TicketV1)
        val ticketId = start(CREATE_ONLY) { store -> store.transactional {
            TicketV1.new { phase = PhaseV1.ACTIVE }.xdId
        } }
        // V2 adds a constant and a singleton. V3 is a data-only upgrade of the same model.
        install(PhaseV2, SettingsV1, TicketV2)
        val v2 = MigrationScript("initialize-audit") {
            query("BootstrapTicket").single().setString("audit", "prepared")
        }
        val dependency = if (useEnum) "BootstrapPhase.NEW" else "BootstrapSettings"
        val v3 = MigrationScript("use-$dependency") {
            val ticket = query("BootstrapTicket").single()
            assertEquals("prepared", ticket.getStringNotNull("audit"))
            if (useEnum) {
                val phase = query("BootstrapPhase").singleOrNull {
                    it.getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD) == "NEW"
                } ?: error("Missing $dependency")
                ticket.setLink(phaseLink, phase)
            } else {
                val settings = query("BootstrapSettings").singleOrNull() ?: error("Missing $dependency")
                ticket.setString("audit", settings.getStringNotNull("marker"))
            }
        }
        val catalog = listOf(v2, v3)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == "Missing $dependency" }, "$failure")
        readDisk { db ->
            assertEquals(listOf(v2.id, v3.id), ScalarMigrationScripts(catalog).pendingIds(db))
            assertEquals(2L, db.countClass("BootstrapPhase", false))
            assertEquals(0L, db.countClass("BootstrapSettings", false))
            db.activeTransaction.query("select from BootstrapTicket").use { rows ->
                assertEquals(null, rows.toList().single().getProperty<String>("audit"))
            }
        }

        // Boot the intermediate release, then run the very same consumer and verify a cold open.
        start(MIGRATE_EXISTING, listOf(v2)) { store -> store.transactional(readonly = true) {
            assertEquals("NEW", PhaseV2.NEW.name)
            assertEquals("seed-settings", SettingsV1.get().marker)
        } }
        start(MIGRATE_EXISTING, catalog) {}
        start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            val ticket = TicketV2.all().toList().single()
            assertEquals(ticketId, ticket.xdId)
            assertEquals(if (useEnum) "NEW" else "ACTIVE", ticket.phase.name)
            assertEquals(if (useEnum) "prepared" else "seed-settings", ticket.audit)
            assertEquals(1, SettingsV1.all().toList().size)
            assertEquals(1, PhaseV2.all().toList().count { it.name == "NEW" })
        } }
        readDisk { assertTrue(ScalarMigrationScripts(catalog).pendingIds(it).isEmpty()) }
    }

    @Test
    fun intermediateEnumAndSingletonAreVisibleToLaterScriptsButNotRetained() = isolated {
        install(SettingsV1)
        start(CREATE_ONLY) {}
        val provision = MigrationScript("bootstrap-intermediate") {
            val state = ensureEnum("TemporaryPhase", "READY") { setString("title", "Ready") }
            ensureSingleton("TemporarySettings") { setString("value", state.getStringNotNull("title")) }
        }
        val consume = MigrationScript("consume-intermediate") {
            val state = ensureEnum("TemporaryPhase", "READY") { error("Repeated enum creation") }
            val settings = ensureSingleton("TemporarySettings") { error("Repeated singleton creation") }
            val title = state.getStringNotNull("title")
            assertEquals(title, settings.getStringNotNull("value"))
            ensureSingleton("BootstrapSettings").setString("marker", title)
        }
        val catalog = listOf(provision, consume)
        start(MIGRATE_EXISTING, catalog) {}
        readDisk { db ->
            assertEquals(null, db.schema.getClass("TemporaryPhase"))
            assertEquals(null, db.schema.getClass("TemporarySettings"))
        }
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional(readonly = true) { assertEquals("Ready", SettingsV1.get().marker) }
        }
    }

    @Test
    fun onlyTheProvisioningApiCanCreateNativeSpecialRecords() = isolated {
        install(PhaseV1, SettingsV1)
        start(CREATE_ONLY) {}
        for (invalid in listOf<MigrationContext.() -> Unit>(
            { create("BootstrapSettings") },
            { create("BootstrapPhase") },
            { ensureSingleton("BootstrapPhase") },
            { ensureEnum("BootstrapSettings", "INVALID") },
            { ensureSingleton("BootstrapSettings").setBoolean("__DNQ_SINGLETON_INIT_PENDING__", true) },
            { ensureEnum("BootstrapPhase", "ACTIVE").setString(XdEnumEntity.ENUM_CONST_NAME_FIELD, "OTHER") },
        )) {
            val script = MigrationScript("invalid-bootstrap", body = invalid)
            rejectStart(MIGRATE_EXISTING, listOf(script))
            readDisk { db ->
                assertEquals(listOf(script.id), ScalarMigrationScripts(listOf(script)).pendingIds(db))
                assertEquals(2L, db.countClass("BootstrapPhase", false))
                assertEquals(1L, db.countClass("BootstrapSettings", false))
            }
        }
    }

    @Test
    fun retiresReferencedEnumConstantDirectly() = retireReferencedConstant(stepped = false)

    @Test
    fun retiresReferencedEnumConstantAfterAddingAConstant() = retireReferencedConstant(stepped = true)

    private fun retireReferencedConstant(stepped: Boolean) = isolated {
        install(PhaseV1, TicketV1)
        val (activeId, activeTicketId, idleTicketId) = start(CREATE_ONLY) { store ->
            store.transactional {
                val active = TicketV1.new { phase = PhaseV1.ACTIVE }
                val idle = TicketV1.new { phase = PhaseV1.IDLE }
                Triple(PhaseV1.ACTIVE.xdId, active.xdId, idle.xdId)
            }
        }
        val remap = MigrationScript("retire-idle-references") {
            val active = query("BootstrapPhase").single {
                it.getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD) == "ACTIVE"
            }
            query("BootstrapTicket").forEach { ticket ->
                val old = assertNotNull(ticket.getLink(phaseLink))
                val oldName = old.getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD)
                ticket.setString("audit", "$oldName->ACTIVE")
                if (oldName == "IDLE") ticket.setLink(phaseLink, active)
                assertEquals("ACTIVE", assertNotNull(ticket.getLink(phaseLink))
                    .getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD))
            }
        }
        val catalog = listOf(remap)
        if (stepped) {
            install(PhaseV2, TicketV2)
            start(MIGRATE_EXISTING, catalog) { store ->
                store.transactional(readonly = true) {
                    assertEquals(listOf("ACTIVE", "IDLE", "NEW"), PhaseV2.all().toList().map { it.name }.sorted())
                    assertEquals("ACTIVE", TicketV2.all().toList().single { it.audit == "IDLE->ACTIVE" }.phase.name)
                    assertTrue(PhaseV2.NEW.xdId != PhaseV2.ACTIVE.xdId)
                }
            }
        }

        install(PhaseV3, TicketV3)
        val retire = MigrationScript("delete-retired-enum-constants") {
            val constants = query("BootstrapPhase").toList()
            assertEquals(if (stepped) listOf("ACTIVE", "IDLE", "NEW") else listOf("ACTIVE", "IDLE"),
                constants.map { it.getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD) }.sorted())
            constants.filter { it.getStringNotNull(XdEnumEntity.ENUM_CONST_NAME_FIELD) != "ACTIVE" }
                .forEach { it.delete() }
        }
        val skippedRemap = MigrationScript(remap.id) { error("Retirement remap replayed") }
        val skippedRetire = MigrationScript(retire.id) { error("Retirement deletion replayed") }
        start(MIGRATE_EXISTING, listOf(if (stepped) skippedRemap else remap, retire)) { store ->
            store.transactional(readonly = true) {
                assertEquals(listOf("ACTIVE"), PhaseV3.all().toList().map { it.name })
                assertEquals(activeId, PhaseV3.ACTIVE.xdId)
            }
        }
        start(OPEN_EXISTING, listOf(skippedRemap, skippedRetire)) { store ->
            store.transactional(readonly = true) {
                assertEquals(listOf("ACTIVE"), PhaseV3.all().toList().map { it.name })
                assertEquals(activeId, PhaseV3.ACTIVE.xdId)
                val tickets = TicketV3.all().toList().associateBy { it.xdId }
                assertEquals(setOf(activeTicketId, idleTicketId), tickets.keys)
                assertEquals("ACTIVE->ACTIVE", tickets.getValue(activeTicketId).audit)
                assertEquals("IDLE->ACTIVE", tickets.getValue(idleTicketId).audit)
                assertEquals(activeId, tickets.getValue(activeTicketId).phase.xdId)
                assertEquals(activeId, tickets.getValue(idleTicketId).phase.xdId)
            }
        }
    }

    @Test
    fun migratesPopulatedSingletonAndRetriesFailedScriptWithoutReinitializingIt() = isolated {
        install(SettingsV1)
        val settingsId = start(CREATE_ONLY) { store ->
            store.transactional(readonly = true) { SettingsV1.get().xdId }
        }
        install(SettingsWithRegion)
        val interrupted = IllegalStateException("interrupted singleton migration")
        var abort = true
        val fill = MigrationScript("populate-singleton-region") {
            val settings = query("BootstrapSettings").single()
            assertEquals("seed-settings", settings.getStringNotNull("marker"))
            settings.setString("region", "seed-region")
            assertEquals("seed-region", settings.getStringNotNull("region"))
            if (abort) throw interrupted
        }
        val catalog = listOf(fill)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any { it === interrupted }, "$failure")
        readDisk { session ->
            assertEquals(listOf(fill.id), ScalarMigrationScripts(catalog).pendingIds(session))
            session.activeTransaction.query("select from BootstrapSettings").use {
                assertEquals(null, it.toList().single().getProperty<String>("region"))
            }
        }

        abort = false
        start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                assertEquals(settingsId, SettingsWithRegion.get().xdId)
                assertEquals("seed-region", SettingsWithRegion.get().region)
            }
        }
        val skipped = MigrationScript(fill.id) { error("Singleton migration replayed") }
        start(OPEN_EXISTING, listOf(skipped)) { store ->
            store.transactional(readonly = true) {
                assertEquals(1, SettingsWithRegion.all().toList().size)
                assertEquals(settingsId, SettingsWithRegion.get().xdId)
                assertEquals("seed-settings", SettingsWithRegion.get().marker)
                assertEquals("seed-region", SettingsWithRegion.get().region)
            }
        }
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

    class PhaseV3(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV3>("BootstrapPhase") {
            val ACTIVE by enumField { title = "active" }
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

    class SettingsWithRegion(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<SettingsWithRegion>("BootstrapSettings") {
            override fun SettingsWithRegion.initSingleton(): Unit =
                error("Populated singleton was initialized again")
        }
        var marker by xdRequiredStringProp()
        var region by xdRequiredStringProp(indexed = false)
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

    class TicketV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV3>("BootstrapTicket")
        var phase: PhaseV3 by xdLink1(PhaseV3)
        var audit by xdRequiredStringProp(indexed = false)
    }

    class TicketV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV2>("BootstrapTicket")
        var phase: PhaseV2 by xdLink1(PhaseV2)
        var audit by xdRequiredStringProp(indexed = false)
    }
}
