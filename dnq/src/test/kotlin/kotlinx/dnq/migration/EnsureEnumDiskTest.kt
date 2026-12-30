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
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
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

class EnsureEnumDiskTest : SchemaEvolutionTestBase() {
    private val phaseLink = link("EnsuredTicket", "phase", "EnsuredPhase")
    private val nameField = XdEnumEntity.ENUM_CONST_NAME_FIELD

    @Test
    fun ensuresSkippedConstantAndLinksTicketOnDirectUpgrade() = upgrade(stepped = false)

    @Test
    fun ensuresSkippedConstantAndLinksTicketOnSteppedUpgrade() = upgrade(stepped = true)

    private fun upgrade(stepped: Boolean) = isolated {
        install(PhaseV1, TicketV1)
        val (ticketId, activeId) = start(CREATE_ONLY) { store -> store.transactional {
            TicketV1.new { phase = PhaseV1.ACTIVE }.xdId to PhaseV1.ACTIVE.xdId
        } }

        var created = 0
        val introduce = MigrationScript("ensure-skipped-phase") {
            val phase = ensureEnum("EnsuredPhase", "on_hold") {
                created++
                setString("title", "waiting")
            }
            assertEquals("on_hold", phase.getStringNotNull(nameField))
            assertEquals(phase.localId, ensureEnum("EnsuredPhase", "ON_HOLD") {
                error("Existing enum constant was initialized again")
            }.localId)
        }
        val assign = MigrationScript("assign-skipped-phase") {
            val phase = ensureEnum("EnsuredPhase", "on_hold") {
                error("Existing enum constant was initialized by consumer")
            }
            val ticket = query("EnsuredTicket").single()
            ticket.setLink(phaseLink, phase)
            ticket.setString("audit", phase.getStringNotNull("title"))
        }
        val scripts = listOf(introduce, assign)
        var steppedId: Long? = null
        if (stepped) {
            install(PhaseV2, TicketV2)
            start(MIGRATE_EXISTING, listOf(introduce)) { store -> store.transactional(readonly = true) {
                assertEquals("on_hold", PhaseV2.ON_HOLD.name)
                assertEquals("waiting", PhaseV2.ON_HOLD.title)
            } }
            steppedId = storedPhaseId("on_hold")
        }
        install(PhaseV3, TicketV3)
        val runtimeId = start(MIGRATE_EXISTING, scripts) { store -> store.transactional(readonly = true) {
            val ticket = TicketV3.all().toList().single()
            assertEquals(ticketId, ticket.xdId)
            assertEquals(activeId, PhaseV3.ACTIVE.xdId)
            assertEquals(PhaseV3.ON_HOLD.xdId, ticket.phase.xdId)
            assertEquals("waiting", ticket.audit)
            assertEquals("on_hold", ticket.phase.name)
            assertEquals(2, PhaseV3.all().toList().size)
            PhaseV3.ON_HOLD.xdId
        } }
        assertEquals(1, created)
        val storedId = storedPhaseId("on_hold")
        if (stepped) assertEquals(steppedId, storedId)
        start(OPEN_EXISTING, scripts) { store -> store.transactional(readonly = true) {
            assertEquals(runtimeId, PhaseV3.ON_HOLD.xdId)
            assertEquals(runtimeId, TicketV3.all().toList().single().phase.xdId)
            assertEquals("refreshed", PhaseV3.ON_HOLD.title)
            assertEquals(2, PhaseV3.all().toList().size)
        } }
        assertEquals(storedId, storedPhaseId("on_hold"))
        assertEquals(1, created)
    }

    @Test
    fun caughtCreationCallbackFailureStillRollsBackMigration() = isolated {
        install(PhaseV1, TicketV1)
        start(CREATE_ONLY) { store -> store.transactional { TicketV1.new { phase = PhaseV1.ACTIVE } } }
        install(PhaseV3, TicketV3)
        val failed = MigrationScript("ensure-phase-after-caught-failure") {
            try {
                ensureEnum("EnsuredPhase", "on_hold") {
                    setString("title", "uncommitted")
                    error("callback failed")
                }
            } catch (e: IllegalStateException) {
                assertEquals("callback failed", e.message)
            }
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(failed))
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == "callback failed" }, "$failure")
        readDisk { db ->
            assertEquals(0L, db.activeTransaction.query("select from EnsuredPhase").use { rows ->
                rows.toList().count { it.getProperty<String>(nameField) == "on_hold" }.toLong()
            })
            assertEquals(listOf(failed.id), ScalarMigrationScripts(listOf(failed)).pendingIds(db))
            db.activeTransaction.query("select from EnsuredTicket").use { rows ->
                assertEquals(null, rows.toList().single().getProperty<String>("audit"))
            }
        }
        val repaired = MigrationScript(failed.id) {
            val phase = ensureEnum("EnsuredPhase", "on_hold") { setString("title", "committed") }
            query("EnsuredTicket").single().setString("audit", phase.getStringNotNull("title"))
        }
        start(MIGRATE_EXISTING, listOf(repaired)) { store -> store.transactional(readonly = true) {
            assertEquals("committed", TicketV3.all().toList().single().audit)
            assertEquals("refreshed", PhaseV3.ON_HOLD.title)
            assertEquals(2, PhaseV3.all().toList().size)
        } }
    }

    @Test
    fun rejectsAmbiguousStoredConstantIncludingCaseVariants() = isolated {
        install(PhaseV1, TicketV1)
        start(CREATE_ONLY) {}
        // Model a malformed existing database; ordinary scripts cannot write the identity field.
        disk { db ->
            val tx = db.begin()
            for ((i, key) in listOf("on_hold", "ON_HOLD").withIndex()) {
                db.newVertex("EnsuredPhase").apply {
                    setProperty(LOCAL_ENTITY_ID_PROPERTY_NAME, 100L + i)
                    setProperty(nameField, key)
                    setProperty("title", key)
                }
            }
            tx.commit()
        }
        val lookup = MigrationScript("reject-ambiguous-phase") {
            ensureEnum("EnsuredPhase", "on_hold") {
                error("Ambiguous enum was initialized instead of rejected")
            }
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(lookup))
        assertTrue("Multiple matching records" in failure.message.orEmpty(), "$failure")
        readDisk { db ->
            db.activeTransaction.query("select from EnsuredPhase").use { rows ->
                assertEquals(listOf("ACTIVE", "ON_HOLD", "on_hold"),
                    rows.toList().map { assertNotNull(it.getProperty<String>(nameField)) }.sorted())
            }
            assertEquals(listOf(lookup.id), ScalarMigrationScripts(listOf(lookup)).pendingIds(db))
        }
    }

    private fun storedPhaseId(name: String): Long = readDisk { db ->
        db.activeTransaction.query("select from EnsuredPhase").use { rows ->
            val phase = rows.toList().single { it.getProperty<String>(nameField) == name }
            assertNotNull(phase.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME))
        }
    }

    class PhaseV1(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV1>("EnsuredPhase") {
            val ACTIVE by enumField { title = "active" }
        }
        var title by xdRequiredStringProp()
    }

    class PhaseV2(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV2>("EnsuredPhase") {
            val ACTIVE by enumField { title = "active" }
            val ON_HOLD by enumField(dbName = "on_hold") { title = "waiting" }
        }
        var title by xdRequiredStringProp()
    }

    class PhaseV3(entity: Entity) : XdEnumEntity(entity) {
        companion object : XdEnumEntityType<PhaseV3>("EnsuredPhase") {
            val ACTIVE by enumField { title = "active" }
            val ON_HOLD by enumField(dbName = "on_hold") { title = "refreshed" }
        }
        var title by xdRequiredStringProp()
    }

    class TicketV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV1>("EnsuredTicket")
        var phase: PhaseV1 by xdLink1(PhaseV1)
    }

    class TicketV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV2>("EnsuredTicket")
        var phase: PhaseV2 by xdLink1(PhaseV2)
    }

    class TicketV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TicketV3>("EnsuredTicket")
        var phase: PhaseV3 by xdLink1(PhaseV3)
        var audit by xdRequiredStringProp(indexed = false)
    }
}
