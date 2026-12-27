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
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Endpoint.Reference
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import kotlinx.dnq.CandidateEdge
import kotlinx.dnq.RelationshipCandidateStore
import kotlinx.dnq.candidateCapture
import kotlinx.dnq.candidateClass
import kotlinx.dnq.candidateRead
import kotlinx.dnq.candidateRow
import kotlinx.dnq.candidateVertex
import kotlinx.dnq.candidateWrite
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.ExpectedRelationshipMapping
import kotlinx.dnq.util.LinkSlotId
import kotlinx.dnq.util.RelationshipLabelLayout.DNQ_RUNTIME
import kotlinx.dnq.util.RelationshipSchemaSelection
import kotlinx.dnq.util.YouTrackDbRelationshipMembership
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

class HistoricalIssueMoveScriptTest {
    @Rule @JvmField val disk = historicalDisk()

    private val relationship = bidirectional(optionalOne("Issue", PROJECT), zeroOrMany("Project", ISSUES))
    private val one = DeclarationPropertyId("Issue", "projectRef")
    private val many = DeclarationPropertyId("Project", "issueList")
    private val selections = listOf(one, many).map { RelationshipSchemaSelection(it, LinkSlotId(it.owner, it.kotlinName)) }
    private val capture = candidateCapture(listOf(
        TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(one, PROJECT, PROJECT, "Project", many, ISSUES, _0_1, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Project", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(many, ISSUES, ISSUES, "Issue", one, PROJECT, _0_n, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
    ))

    private val membership = YouTrackDbRelationshipMembership(capture, selections, ExpectedRelationshipMapping(capture, DNQ_RUNTIME))

    @Test
    fun freshSecondScriptSeesMoveAndAbortDiscardsBothEndsAndHistory() {
        val groups = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass("Issue", 1)
                candidateClass("Project", 2)
                groups.prepareNewStore(this)
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
            candidateWrite { seed() }
        }
        val entered = mutableListOf<String>()
        val move = MigrationScript(MOVE) {
            entered += MOVE
            val issue = row("Issue", "I")
            assertEquals("P", issue.linkedRow(relationship.forward)?.label())
            issue.setLink(relationship.forward, row("Project", "Q"))
        }
        var failAfterRead = false
        var caught: Throwable? = null
        val observe = MigrationScript(OBSERVE) {
            entered += OBSERVE
            val issue = row("Issue", "I")
            assertEquals("Q", issue.linkedRow(relationship.forward)?.label())
            assertEquals(listOf("J"), row("Project", "P").linkedRows(relationship.reverse).map { it.label() })
            assertEquals(listOf("I", "K"), row("Project", "Q").linkedRows(relationship.reverse).map { it.label() }.sorted())
            if (failAfterRead) {
                // Catch the checked access error in the script. It must still abort the attempt.
                caught = assertFailsWith<IllegalArgumentException> { row("Project", "Q").linkedRow(relationship.forward) }
            }
        }
        val scripts = ScalarMigrationScripts(listOf(move, observe))
        val pending = listOf(MOVE, OBSERVE)

        fun assertOriginalOnReopen() = store.open(create = false) {
            candidateRead {
                assertPair(moveTarget = "P")
                val state = scripts.readState(this)
                assertEquals(pending, state.pendingIds)
                assertNull(state.relationshipReceipt)
            }
        }

        failAfterRead = true
        val reports = mutableListOf<String>()
        val failure = assertFailsWith<IllegalArgumentException> {
            store.open(create = false) {
                candidateWrite {
                    scripts.runPending(this, emptyMap(), reportFailure = reports::add,
                        operationLocalLink = groups.acquireOriginal(this))
                }
            }
        }
        assertSame(caught, failure)
        assertEquals(listOf(OBSERVE), reports)
        assertEquals(pending, entered)
        assertOriginalOnReopen()

        failAfterRead = false
        store.open(create = false) {
            candidateWrite(commit = false) {
                val tx = activeTransaction
                assertNull(scripts.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
                assertSame(tx, activeTransaction)
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
                assertNull(state.relationshipReceipt)
            }
        }
        assertEquals(pending + pending, entered)
        assertOriginalOnReopen()

        store.open(create = false) {
            candidateWrite {
                assertNull(scripts.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
            }
        }
        assertEquals(pending + pending + pending, entered)

        val replayProbe = ScalarMigrationScripts(pending.map { id -> MigrationScript(id) { fail("Script $id replayed") } })
        store.open(create = false) {
            candidateRead {
                assertPair(moveTarget = "Q")
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
                assertNull(state.relationshipReceipt)
            }
            candidateWrite {
                assertNull(replayProbe.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
            }
        }
    }

    @Test
    fun rejectsMalformedReceiptStorageWithoutRunningScripts() {
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        val scripts = ScalarMigrationScripts(listOf(MigrationScript(MOVE) { fail("Script entered with malformed receipt") }))
        store.open { candidateWrite { ScalarMigrationScripts(emptyList()).initializeNewDatabase(this) } }
        for (invalid in listOf(42, " ", "x".repeat(ExistingRelationshipMove.MAX_RECEIPT_LENGTH + 1))) {
            store.open(create = false) {
                candidateWrite {
                    activeTransaction.query("select from ${ScalarMigrationScripts.HISTORY_CLASS}").use { rows ->
                        rows.entityStream().iterator().asSequence().single().setProperty("pendingRelationshipReceipt", invalid)
                    }
                }
            }
            store.open(create = false) {
                candidateRead { assertFailsWith<IllegalStateException> { scripts.readState(this) } }
                candidateWrite { assertFailsWith<IllegalStateException> { scripts.runPending(this, emptyMap()) } }
            }
        }
    }

    private fun MigrationRows.row(type: String, label: String) = rows(type, false).single { it.label() == label }
    private fun MigrationRow.label() = requireText("marker")

    private fun DatabaseSessionEmbedded.seed() {
        val p = candidateVertex("Project", 1, "P")
        val q = candidateVertex("Project", 2, "Q")
        for ((id, marker, project) in listOf(Triple(1L, "I", p), Triple(2L, "J", p), Triple(3L, "K", q))) {
            val issue = candidateVertex("Issue", id, marker)
            issue.addEdge(project, FORWARD)
            project.addEdge(issue, BACK)
        }
    }

    private fun DatabaseSessionEmbedded.assertPair(moveTarget: String) {
        val edges = listOf("I" to moveTarget, "J" to "P", "K" to "Q").flatMap { (issue, project) ->
            val from = candidateRow("Issue", issue).identity
            val to = candidateRow("Project", project).identity
            listOf(CandidateEdge(FORWARD, from, to), CandidateEdge(BACK, to, from))
        }
        assertRuntimeGraph(membership, edges)
    }

    private companion object {
        const val PROJECT = "project"
        const val ISSUES = "issues"
        const val FORWARD = "project_link"
        const val BACK = "issues_link"
        const val MOVE = "move-issue"
        const val OBSERVE = "observe-moved-issue"
    }
}

/** The membership reader checks both bags against the physical edge extent; the fixture supplies the endpoints. */
internal fun DatabaseSessionEmbedded.assertRuntimeGraph(
    membership: YouTrackDbRelationshipMembership, expected: List<CandidateEdge>,
) {
    fun RID.reference() = Reference(Physical(collectionId, collectionPosition))
    val edges = membership.verify(this).inventory.edges
    assertEquals(expected.size, edges.size)
    assertEquals(expected.map { Triple(it.label, it.source.reference(), it.target.reference()) }.toSet(),
        edges.map { Triple(it.concrete, it.source, it.target) }.toSet())
}
