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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdLink1_N
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelationshipBoundsTransitionTest : SchemaEvolutionTestBase() {
    @Test
    fun changesBothInstalledReciprocalMinimaAndRollsBackEitherTransition() = isolated {
        install(OptionalProject, OptionalIssue)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = OptionalProject.new { code = "left" }
                OptionalProject.new { code = "right" }
                OptionalIssue.new { code = "assigned"; project = left }
                OptionalIssue.new { code = "waiting" }
            }
        }
        val indexName = "BoundsProject_out_BoundsProject__issues_link"
        fun readState(pending: List<String>, scripts: List<MigrationScript>, required: Boolean,
                      issues: Map<String, List<String>>, projects: Map<String, List<String>>) = readDisk { session ->
            assertEquals(pending, ScalarMigrationScripts(scripts).pendingIds(session))
            session.assertBounds("BoundsIssue", "project", required, "1")
            session.assertBounds("BoundsProject", "issues", required, null)
            assertEquals(issues, session.memberships("BoundsIssue", "project"))
            assertEquals(projects, session.memberships("BoundsProject", "issues"))
            assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName)).indexId
        }
        val seedIssues = mapOf("assigned" to listOf("left"), "waiting" to emptyList())
        val seedProjects = mapOf("left" to listOf("assigned"), "right" to emptyList())
        val backing = readState(emptyList(), emptyList(), false, seedIssues, seedProjects)

        val (optionalIssues, optionalProject) = bidirectional(
            zeroOrMany("BoundsProject", "issues"), optionalOne("BoundsIssue", "project"),
        )
        val (requiredIssues, requiredProject) = bidirectional(
            oneOrMany("BoundsProject", "issues"), requiredOne("BoundsIssue", "project"),
        )
        install(RequiredProject, RequiredIssue)
        var moved = false
        val badTightening = MigrationScript("assign-waiting-issue") {
            val right = row("BoundsProject", "right")
            right.addLink(optionalIssues, row("BoundsIssue", "assigned"))
            assertEquals(emptyList(), row("BoundsProject", "left").linkedRows(optionalIssues))
            moved = true
        }
        val rejected = rejectStart(OPEN_EXISTING, listOf(badTightening))
        assertTrue(moved && rejected.hasCauseMessage("Missing required link", "issues"))
        assertEquals(backing, readState(listOf(badTightening.id), listOf(badTightening), false, seedIssues, seedProjects))

        val fill = MigrationScript(badTightening.id) {
            val waiting = row("BoundsIssue", "waiting")
            row("BoundsProject", "right").addLink(requiredIssues, waiting)
            assertEquals("right", waiting.linkedRow(requiredProject)?.requireText("code"))
        }
        start(OPEN_EXISTING, listOf(fill)) { store ->
            store.transactional(readonly = true) {
                val waiting = RequiredIssue.all().toList().single { it.code == "waiting" }
                assertEquals("right", waiting.project.code)
                assertEquals(listOf("waiting"), waiting.project.issues.toList().map { it.code })
            }
        }
        val filledIssues = seedIssues + ("waiting" to listOf("right"))
        val filledProjects = seedProjects + ("right" to listOf("waiting"))
        assertEquals(backing, readState(emptyList(), listOf(fill), true, filledIssues, filledProjects))

        install(OptionalProject, OptionalIssue)
        var cleared = false
        val abortRelaxation = MigrationScript("clear-assigned-issue") {
            row("BoundsIssue", "assigned").setLink(optionalProject, null)
            assertEquals(emptyList(), row("BoundsProject", "left").linkedRows(optionalIssues))
            cleared = true
            error("abort after reciprocal relaxation")
        }
        val failedRelaxation = rejectStart(OPEN_EXISTING, listOf(fill, abortRelaxation))
        assertTrue(cleared && failedRelaxation.hasCauseMessage("abort after reciprocal relaxation"))
        assertEquals(backing, readState(listOf(abortRelaxation.id), listOf(fill, abortRelaxation), true, filledIssues, filledProjects))
        val clear = MigrationScript(abortRelaxation.id) { row("BoundsIssue", "assigned").setLink(optionalProject, null) }
        start(OPEN_EXISTING, listOf(fill, clear)) { store ->
            store.transactional(readonly = true) {
                val assigned = OptionalIssue.all().toList().single { it.code == "assigned" }
                assertNull(assigned.project)
                assertEquals(emptyList(), OptionalProject.all().toList().single { it.code == "left" }.issues.toList())
            }
        }
        assertEquals(backing, readState(emptyList(), listOf(fill, clear), false,
            filledIssues + ("assigned" to emptyList()), filledProjects + ("left" to emptyList())))
    }

    @Test fun directRequiredDirectedUpgradeChecksDisplacedHistoricalSource() = displacedPair(stepped = false)
    @Test fun steppedUpgradePreservesTheSameDisplacedPairEdits() = displacedPair(stepped = true)

    private fun displacedPair(stepped: Boolean) = isolated {
        install(PairedDesk, PairedTicket)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = PairedDesk.new { code = "left" }
                PairedDesk.new { code = "right" }
                PairedTicket.new { code = "assigned"; desk = left }
                PairedTicket.new { code = "waiting" }
            }
        }
        val (historicDesk, historicTicket) = bidirectional(
            optionalOne("BoundsTicket", "desk"), optionalOne("BoundsDesk", "ticket"),
        )
        val currentDesk = directed(requiredOne("BoundsTicket", "desk"), "BoundsDesk")
        var moved = false
        val displace = MigrationScript("displace-ticket") {
            val left = row("BoundsDesk", "left")
            left.setLink(historicTicket, row("BoundsTicket", "waiting"))
            val old = row("BoundsTicket", "assigned")
            assertNull(old.linkedRow(if (stepped) historicDesk else currentDesk))
            moved = true
        }
        val repair = MigrationScript("reassign-displaced-ticket") {
            val old = row("BoundsTicket", "assigned")
            row("BoundsDesk", "right").setLink(historicTicket, old)
            assertEquals("right", old.linkedRow(if (stepped) historicDesk else currentDesk)?.requireText("code"))
        }
        val scripts = listOf(displace, repair)
        if (stepped) {
            start(OPEN_EXISTING, scripts) { assertTrue(moved) }
            install(DirectedDesk, RequiredDirectedTicket)
        } else {
            install(DirectedDesk, RequiredDirectedTicket)
            val rejected = rejectStart(OPEN_EXISTING, scripts.take(1))
            assertTrue(moved && rejected.hasCauseMessage("Missing required link", "desk"), "Must reject after displacement, not at bind")
            readDisk { session ->
                assertEquals(listOf(displace.id, repair.id), ScalarMigrationScripts(scripts).pendingIds(session))
                session.assertBounds("BoundsTicket", "desk", false, "1")
                assertEquals(mapOf("assigned" to listOf("left"), "waiting" to emptyList()),
                    session.memberships("BoundsTicket", "desk"))
                assertEquals(mapOf("left" to listOf("assigned"), "right" to emptyList()),
                    session.memberships("BoundsDesk", "ticket"))
            }
        }
        start(OPEN_EXISTING, scripts) { store ->
            store.transactional(readonly = true) {
                assertEquals(mapOf("assigned" to "right", "waiting" to "left"),
                    RequiredDirectedTicket.all().toList().associate { it.code to it.desk.code })
            }
        }
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(scripts).pendingIds(session))
            session.assertBounds("BoundsTicket", "desk", true, "1")
            session.assertBounds("BoundsDesk", "ticket", false, "1")
            assertEquals(mapOf("left" to listOf("waiting"), "right" to listOf("assigned")),
                session.memberships("BoundsDesk", "ticket"))
        }
    }

    @Test
    fun historicalPairCannotClaimAProvisionalDirectedInstallation() = isolated {
        install(DirectedDesk, BareTicket)
        start(CREATE_ONLY) { store ->
            store.transactional {
                DirectedDesk.new { code = "desk" }
                BareTicket.new { code = "ticket" }
            }
        }
        install(DirectedDesk, RequiredDirectedTicket)
        val current = directed(requiredOne("BoundsTicket", "desk"), "BoundsDesk")
        val (historical, _) = bidirectional(optionalOne("BoundsTicket", "desk"), optionalOne("BoundsDesk", "ticket"))
        var installed = false
        val attempt = MigrationScript("provisional-direction") {
            val ticket = row("BoundsTicket", "ticket")
            val desk = row("BoundsDesk", "desk")
            ticket.setLink(current, desk)
            assertEquals("desk", ticket.linkedRow(current)?.requireText("code"))
            installed = true
            ticket.setLink(historical, desk)
        }
        val failure = rejectStart(OPEN_EXISTING, listOf(attempt))
        assertTrue(installed && failure.hasCauseMessage("conflicts with current ownership"))
        readDisk { session ->
            assertNull(session.schema.getClass("BoundsTicket__desk_link"))
            assertNull(session.schema.getClass("BoundsDesk__ticket_link"))
            assertEquals(listOf(attempt.id), ScalarMigrationScripts(listOf(attempt)).pendingIds(session))
        }
    }

    private fun Throwable.hasCauseMessage(vararg parts: String) = generateSequence(this) { it.cause }.any { failure ->
        parts.all { it in failure.message.orEmpty() }
    }

    private fun MigrationRows.row(type: String, code: String) = rows(type).single { it.requireText("code") == code }

    private fun DatabaseSessionEmbedded.memberships(type: String, link: String): Map<String, List<String>> =
        activeTransaction.query("select from $type").use { rows ->
            rows.vertexStream().iterator().asSequence().associate { source ->
                assertNotNull(source.getProperty<String>("code")) to source.getVertices(Direction.OUT, "${type}__${link}_link")
                    .map { assertNotNull(it.getProperty<String>("code")) }.sorted()
            }
        }

    private fun DatabaseSessionEmbedded.assertBounds(owner: String, link: String, required: Boolean, max: String?) {
        val property = assertNotNull(schema.getClass(owner).getProperty("out_${owner}__${link}_link"))
        assertEquals(if (required) "1" else "0", property.min)
        assertEquals(max, property.max)
        assertEquals(required, property.isMandatory)
        assertEquals(required, property.isNotNull)
    }

    class OptionalProject(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalProject>("BoundsProject") {
            override val nonUniqueCompositeIndices = listOf(listOf(OptionalProject::issues))
        }
        var code by xdRequiredStringProp(indexed = false)
        val issues: XdMutableQuery<OptionalIssue> by xdLink0_N(OptionalIssue::project)
    }

    class OptionalIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalIssue>("BoundsIssue")
        var code by xdRequiredStringProp(indexed = false)
        var project: OptionalProject? by xdLink0_1(OptionalProject::issues)
    }

    class RequiredProject(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredProject>("BoundsProject") {
            override val nonUniqueCompositeIndices = listOf(listOf(RequiredProject::issues))
        }
        var code by xdRequiredStringProp(indexed = false)
        val issues: XdMutableQuery<RequiredIssue> by xdLink1_N(RequiredIssue::project)
    }

    class RequiredIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredIssue>("BoundsIssue")
        var code by xdRequiredStringProp(indexed = false)
        var project: RequiredProject by xdLink1(RequiredProject::issues)
    }

    class PairedDesk(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedDesk>("BoundsDesk")
        var code by xdRequiredStringProp(indexed = false)
        var ticket: PairedTicket? by xdLink0_1(PairedTicket::desk)
    }

    class PairedTicket(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedTicket>("BoundsTicket")
        var code by xdRequiredStringProp(indexed = false)
        var desk: PairedDesk? by xdLink0_1(PairedDesk::ticket)
    }

    class DirectedDesk(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedDesk>("BoundsDesk")
        var code by xdRequiredStringProp(indexed = false)
    }

    class BareTicket(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareTicket>("BoundsTicket")
        var code by xdRequiredStringProp(indexed = false)
    }

    class RequiredDirectedTicket(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredDirectedTicket>("BoundsTicket")
        var code by xdRequiredStringProp(indexed = false)
        var desk: DirectedDesk by xdLink1(DirectedDesk)
    }
}
