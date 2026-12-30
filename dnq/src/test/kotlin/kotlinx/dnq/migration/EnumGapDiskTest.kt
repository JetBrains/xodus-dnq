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
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EnumGapDiskTest : SchemaEvolutionTestBase() {
    private val phaseLink = link("GapTicket", "phase", "GapPhase")
    private val nameField = XdEnumEntity.ENUM_CONST_NAME_FIELD

    @Test fun directUpgradeReusesSurvivingConstant() = upgrade(stepped = false, deleteLegacy = false)
    @Test fun steppedUpgradeReusesSurvivingConstant() = upgrade(stepped = true, deleteLegacy = false)
    @Test fun directUpgradeRecreatesExplicitlyDeletedConstant() = upgrade(stepped = false, deleteLegacy = true)
    @Test fun steppedUpgradeRecreatesExplicitlyDeletedConstant() = upgrade(stepped = true, deleteLegacy = true)

    private fun upgrade(stepped: Boolean, deleteLegacy: Boolean) = isolated {
        install(PhaseV1, TicketV1)
        val (ticketId, originalId) = start(CREATE_ONLY) { store -> store.transactional {
            TicketV1.new { phase = PhaseV1.LEGACY }.xdId to PhaseV1.LEGACY.xdId
        } }

        var legacyCreated = 0
        var interimCreated = 0
        val remove = MigrationScript("remove-gap-legacy") {
            val ticket = query("GapTicket").single()
            val old = assertNotNull(ticket.getLink(phaseLink))
            assertEquals("LEGACY", old.getStringNotNull(nameField))
            val keep = query("GapPhase").single { it.getStringNotNull(nameField) == "KEEP" }
            ticket.setLink(phaseLink, keep)
            old.delete()
        }
        val middle = if (deleteLegacy) listOf(remove) else emptyList()
        if (stepped) {
            // The Kotlin declaration is gone on both routes. The optional script also removes the row.
            install(PhaseV2, TicketV2)
            start(MIGRATE_EXISTING, middle) { store -> store.transactional(readonly = true) {
                val expected = if (deleteLegacy) listOf("INTERIM", "KEEP") else listOf("INTERIM", "KEEP", "LEGACY")
                assertEquals(expected, PhaseV2.all().toList().map { it.name }.sorted())
                val ticket = TicketV2.all().toList().single()
                assertEquals(ticketId, ticket.xdId)
                assertEquals(if (deleteLegacy) PhaseV2.KEEP.xdId else originalId, ticket.phase.xdId)
                assertEquals("intermediate-native", PhaseV2.INTERIM.title)
            } }
        }
        val restore = MigrationScript("restore-gap-legacy") {
            val legacy = ensureEnum("GapPhase", "LEGACY") {
                legacyCreated++
                setString("title", "script-legacy")
            }
            assertEquals("LEGACY", legacy.getStringNotNull(nameField))
            val interim = ensureEnum("GapPhase", "INTERIM") {
                interimCreated++
                setString("title", "interim-script")
            }
            assertEquals("INTERIM", interim.getStringNotNull(nameField))
            val ticket = query("GapTicket").single()
            ticket.setLink(phaseLink, legacy)
            ticket.setString("audit", "${legacy.getStringNotNull("title")}|${interim.getStringNotNull("title")}")
        }
        val consume = MigrationScript("consume-gap-constants") {
            val ticket = query("GapTicket").single()
            val linked = assertNotNull(ticket.getLink(phaseLink))
            val legacy = ensureEnum("GapPhase", "LEGACY") { error("Restored constant initialized twice") }
            val interim = ensureEnum("GapPhase", "INTERIM") { error("Intermediate constant initialized twice") }
            assertEquals(legacy.localId, linked.localId)
            assertEquals("${legacy.getStringNotNull("title")}|${interim.getStringNotNull("title")}", ticket.getStringNotNull("audit"))
        }
        // Only a stepped upgrade ever runs V2's initializer for INTERIM.
        val catalog = middle + listOf(restore, consume)
        val legacyTitle = if (deleteLegacy) "script-legacy" else "v1-legacy"
        val interimTitle = if (stepped) "intermediate-native" else "interim-script"
        install(PhaseFinal, TicketFinal)
        val latestId = start(MIGRATE_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            val ticket = TicketFinal.all().toList().single()
            assertEquals(ticketId, ticket.xdId)
            assertEquals(PhaseFinal.LEGACY.xdId, ticket.phase.xdId)
            assertEquals("final-legacy", ticket.phase.title)
            assertEquals("final-legacy", PhaseFinal.LEGACY.title)
            assertEquals("KEEP", PhaseFinal.KEEP.name)
            assertEquals(listOf("INTERIM", "KEEP", "LEGACY"), PhaseFinal.all().toList().map { it.name }.sorted())
            assertEquals("$legacyTitle|$interimTitle", ticket.audit)
            ticket.phase.xdId
        } }
        assertEquals(if (deleteLegacy) 1 else 0, legacyCreated)
        assertEquals(if (stepped) 0 else 1, interimCreated)
        if (deleteLegacy) assertTrue(latestId != originalId) else assertEquals(originalId, latestId)

        val skipped = catalog.map { MigrationScript(it.id) { error("Committed gap script replayed: ${it.id}") } }
        start(OPEN_EXISTING, skipped) { store -> store.transactional(readonly = true) {
            val ticket = TicketFinal.all().toList().single()
            assertEquals(ticketId, ticket.xdId)
            assertEquals(latestId, ticket.phase.xdId)
            assertEquals(interimTitle, PhaseFinal.all().toList().single { it.name == "INTERIM" }.title)
            assertEquals("final-legacy", ticket.phase.title)
            assertEquals("$legacyTitle|$interimTitle", ticket.audit)
        } }
    }

    class PhaseV1(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV1>("GapPhase") {
            val KEEP by enumField { title = "keep" }
            val LEGACY by enumField { title = "v1-legacy" }
        }
        var title by xdRequiredStringProp()
    }

    class PhaseV2(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV2>("GapPhase") {
            val KEEP by enumField { title = "keep" }
            val INTERIM by enumField { title = "intermediate-native" }
        }
        var title by xdRequiredStringProp()
    }

    class PhaseFinal(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseFinal>("GapPhase") {
            val KEEP by enumField { title = "keep" }
            val LEGACY by enumField { title = "final-legacy" }
        }
        var title by xdRequiredStringProp()
    }

    class TicketV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV1>("GapTicket")
        var phase: PhaseV1 by xdLink1(PhaseV1)
    }

    class TicketV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV2>("GapTicket")
        var phase: PhaseV2 by xdLink1(PhaseV2)
    }

    class TicketFinal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketFinal>("GapTicket")
        var phase: PhaseFinal by xdLink1(PhaseFinal)
        var audit by xdRequiredStringProp(indexed = false)
    }
}
