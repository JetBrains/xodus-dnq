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

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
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
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProvisionedGraphDiskTest : SchemaEvolutionTestBase() {
    private val regionLink = link("GraphPhase", "region", "GraphRegion")
    private val phaseLink = link("GraphTicket", "phase", "GraphPhase")
    private val settingsPhaseLink = link("GraphSettings", "phase", "GraphPhase")
    private val nameField = XdEnumEntity.ENUM_CONST_NAME_FIELD

    @Test fun missingRequiredScalarRollsBackGraphAndHistoryBeforeRetry() = repair(missingScalar = true)

    @Test fun missingRequiredLinkRollsBackGraphAndHistoryBeforeRetry() = repair(missingScalar = false)

    private fun repair(missingScalar: Boolean) = isolated {
        install(PhaseV1, TicketV1)
        val (ticketId, baseId) = start(CREATE_ONLY) { store -> store.transactional {
            TicketV1.new { phase = PhaseV1.BASE }.xdId to PhaseV1.BASE.xdId
        } }

        var supplyRegionTitle = !missingScalar
        var supplyReadyRegion = missingScalar
        var assignments = 0
        val prepare = MigrationScript("graph-prepare-enums") {
            val ticket = query("GraphTicket").single()
            ticket.setString("audit", "prepared")
            // GraphRegion did not exist in the source release. Both the new enum constant and
            // the old BASE constant must satisfy GraphPhase's newly required region link.
            val region = ensureEnum("GraphRegion", "NORTH") {
                if (supplyRegionTitle) setString("title", "north from script")
            }
            ensureEnum("GraphPhase", "BASE") {
                error("Existing BASE constant was initialized again")
            }.setLink(regionLink, region)
            ensureEnum("GraphPhase", "READY") {
                setString("title", "ready from script")
                if (supplyReadyRegion) setLink(regionLink, region)
            }
        }
        val provisionSettings = MigrationScript("graph-provision-settings") {
            val ready = ensureEnum("GraphPhase", "READY") {
                error("READY was initialized twice")
            }
            val settings = ensureSingleton("GraphSettings") {
                setString("marker", "migrated setting")
                setLink(settingsPhaseLink, ready)
            }
            assertEquals(ready.localId, assertNotNull(settings.getLink(settingsPhaseLink)).localId)
        }
        val assign = MigrationScript("graph-assign-survivor") {
            val ready = ensureEnum("GraphPhase", "READY") {
                error("READY was initialized by its consumer")
            }
            val settings = ensureSingleton("GraphSettings") {
                error("Settings were initialized by their consumer")
            }
            assertEquals(ready.localId, assertNotNull(settings.getLink(settingsPhaseLink)).localId)
            val ticket = query("GraphTicket").single()
            assertEquals("prepared", ticket.getStringNotNull("audit"))
            ticket.setLink(phaseLink, ready)
            ticket.setString("audit", "assigned")
            assignments++
        }
        val catalog = listOf(prepare, provisionSettings, assign)
        install(RegionV2, PhaseV2, SettingsV2, TicketV2)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        val detail = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue(if (missingScalar) "GraphRegion.title" in detail
            else "Missing required link" in detail && "region" in detail, detail)
        assertEquals(1, assignments, "All pending scripts must run before graph validation")
        readDisk { db ->
            assertEquals(catalog.map { it.id }, ScalarMigrationScripts(catalog).pendingIds(db))
            // Class preparation commits separately; only the writer's rows and IDs roll back.
            assertEquals(0L, db.countClass("GraphRegion", false))
            assertEquals(0L, db.countClass("GraphSettings", false))
            db.activeTransaction.query("select from GraphPhase").use { rows ->
                assertEquals(listOf("BASE"), rows.toList().map { it.getProperty<String>(nameField) })
            }
            db.activeTransaction.query("select from GraphTicket").use { rows ->
                val ticket = rows.vertexStream().iterator().asSequence().single()
                assertNull(ticket.getProperty<String>("audit"))
                assertEquals("BASE", ticket.getVertices(Direction.OUT, "GraphTicket__phase_link")
                    .single().getProperty<String>(nameField))
            }
        }

        supplyRegionTitle = true
        supplyReadyRegion = true
        val (readyId, regionId, settingsId) = start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                val ticket = TicketV2.all().toList().single()
                val ready = PhaseV2.READY
                val region = RegionV2.NORTH
                val settings = SettingsV2.get()
                assertEquals(ticketId, ticket.xdId)
                assertEquals(baseId, PhaseV2.BASE.xdId)
                assertEquals(ready.xdId, ticket.phase.xdId)
                assertEquals("assigned", ticket.audit)
                assertEquals(region.xdId, ready.region.xdId)
                assertEquals(region.xdId, PhaseV2.BASE.region.xdId)
                assertEquals("ready initialized", ready.title)
                assertEquals("north initialized", region.title)
                assertEquals(ready.xdId, settings.phase.xdId)
                assertEquals("migrated setting", settings.marker)
                assertEquals("north initialized", settings.initialized)
                assertEquals(2, PhaseV2.all().toList().size)
                assertEquals(1, RegionV2.all().toList().size)
                assertEquals(1, SettingsV2.all().toList().size)
                Triple(ready.xdId, region.xdId, settings.xdId)
            }
        }
        assertEquals(2, assignments)
        readDisk { assertTrue(ScalarMigrationScripts(catalog).pendingIds(it).isEmpty()) }
        start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            val ticket = TicketV2.all().toList().single()
            assertEquals(ticketId, ticket.xdId)
            assertEquals(readyId, ticket.phase.xdId)
            assertEquals("assigned", ticket.audit)
            assertEquals(regionId, ticket.phase.region.xdId)
            assertEquals(regionId, PhaseV2.BASE.region.xdId)
            assertEquals(settingsId, SettingsV2.get().xdId)
            assertEquals(readyId, SettingsV2.get().phase.xdId)
            assertEquals("migrated setting", SettingsV2.get().marker)
            assertEquals("north initialized", SettingsV2.get().initialized)
        } }
        assertEquals(2, assignments, "Committed scripts must not replay on cold open")
    }

    class RegionV2(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<RegionV2>("GraphRegion") {
            val NORTH by enumField { title = "north initialized" }
        }
        var title by xdRequiredStringProp(indexed = false)
    }

    class PhaseV1(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV1>("GraphPhase") {
            val BASE by enumField { title = "base old" }
        }
        var title by xdRequiredStringProp(indexed = false)
    }

    class PhaseV2(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV2>("GraphPhase") {
            val BASE by enumField { title = "base initialized"; region = RegionV2.NORTH }
            val READY by enumField { title = "ready initialized"; region = RegionV2.NORTH }
        }
        var title by xdRequiredStringProp(indexed = false)
        var region: RegionV2 by xdLink1(RegionV2)
    }

    class SettingsV2(entity: Entity) : XdEntity(entity) {
        companion object : XdSingletonEntityType<SettingsV2>("GraphSettings") {
            override fun SettingsV2.initSingleton() { initialized = phase.region.title }
        }
        var phase: PhaseV2 by xdLink1(PhaseV2)
        var marker by xdRequiredStringProp(indexed = false)
        var initialized by xdStringProp(indexed = false)
    }

    class TicketV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV1>("GraphTicket")
        var phase: PhaseV1 by xdLink1(PhaseV1)
    }

    class TicketV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV2>("GraphTicket")
        var phase: PhaseV2 by xdLink1(PhaseV2)
        var audit by xdStringProp(indexed = false)
    }
}
