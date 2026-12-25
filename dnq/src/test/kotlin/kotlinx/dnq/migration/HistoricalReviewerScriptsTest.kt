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

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.UNIQUE
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.RelationshipCandidateStore
import kotlinx.dnq.candidateCapture
import kotlinx.dnq.candidateClass
import kotlinx.dnq.candidateRead
import kotlinx.dnq.candidateRow
import kotlinx.dnq.candidateVertex
import kotlinx.dnq.candidateWrite
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.RelationshipLabelLayout.DNQ_RUNTIME
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

class HistoricalReviewerScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    private val reviewer = MigrationHistoricalDirectedLink(ISSUE, "reviewer", REVIEWER)
    private val issue = TypeDeclaration(ISSUE, false, emptyList(), NATURAL)
    private val reviewerType = TypeDeclaration(REVIEWER, false, emptyList(), NATURAL)
    private val current = candidateCapture(listOf(issue.copy(endpoints = listOf(
        EndpointDeclaration(DeclarationPropertyId(ISSUE, reviewer.name), reviewer.name, null, REVIEWER, null, null,
            _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))), reviewerType))
    private val retained = candidateCapture(listOf(issue, reviewerType))

    @Test
    fun laterScriptReadsMovedHistoricalReviewerAndCallerRollsBackOnFailure() {
        val store = store()
        val selection = assertNotNull(ExistingRelationshipMove.selectHistoricalDirected(retained, ISSUE, reviewer.name, REVIEWER))
        val move = MigrationScript("move-reviewer", historicalLink = reviewer) {
            issue().moveExistingLink(reviewer, rows(REVIEWER).single { it.requireText("marker") == "new" })
        }
        val failure = IllegalStateException("consumer rejected derived name")
        fun read(abort: Boolean) = MigrationScript("derive-reviewer-name", historicalLink = reviewer) {
            val row = issue()
            val value = assertNotNull(row.linkedRow(reviewer)).requireText("marker")
            assertEquals("new", value)
            row.writeText(REVIEWER_NAME, value)
            if (abort) throw failure
        }
        val scripts = ScalarMigrationScripts(listOf(move, read(false)))
        assertEquals(reviewer, scripts.historicalLink)
        assertSame(failure, assertFailsWith<IllegalStateException> {
            store.open(create = false) {
                val installed = candidateRead { selection.acquireOriginal(this) }
                candidateWrite { ScalarMigrationScripts(listOf(move, read(true))).runPending(this, writes, installed) }
            }
        })
        val receipt = store.open(create = false) {
            val installed = candidateRead {
                assertPersisted("old", reviewerName = null)
                val state = scripts.readState(this)
                assertEquals(listOf("move-reviewer", "derive-reviewer-name"), state.pendingIds)
                assertTrue(state.historicalLinkPending)
                assertNull(state.relationshipReceipt)
                selection.acquireOriginal(this)
            }
            candidateWrite {
                val tx = activeTransaction
                val outcome = assertNotNull(scripts.runPending(this, writes, installed))
                assertSame(tx, activeTransaction)
                outcome.evidence
            }
        }
        store.open(create = false) {
            candidateRead {
                assertPersisted("new", reviewerName = "new")
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
                assertFalse(state.historicalLinkPending)
                assertEquals(receipt, state.relationshipReceipt)
                selection.acquireOriginal(this).verifyPersistedOutcome(this, receipt)
            }
            candidateWrite { scripts.clearRelationshipVerification(this, receipt) }
        }
        val replay = ScalarMigrationScripts(listOf("move-reviewer", "derive-reviewer-name").map { id ->
            MigrationScript(id, historicalLink = reviewer) { fail("Script $id replayed") }
        })
        store.open(create = false) { candidateWrite { assertNull(replay.runPending(this, emptyMap())) } }
    }

    @Test
    fun historicalAccessNeedsExactBindingAndThisScriptsGrant() {
        val store = store()
        val selection = assertNotNull(ExistingRelationshipMove.selectHistoricalDirected(current, ISSUE, reviewer.name, REVIEWER))
        val granted = MigrationScript("granted", historicalLink = reviewer) { fail("Started an unbound or failed batch") }
        var caught: Throwable? = null
        fun reject(operation: MigrationRows.() -> Unit): MigrationRows.() -> Unit = {
            caught = assertFailsWith<IllegalArgumentException> { operation(this) }
        }
        val catalogs = listOf(
            listOf(MigrationScript("plain", body = reject { issue().linkedRow(reviewer) }), granted),
            listOf(MigrationScript("name", historicalLink = reviewer, body = reject { issue().linkedRow(reviewer.name) })),
            listOf(MigrationScript("alias", historicalLink = reviewer, body = reject { issue().linkedRow(reviewer.copy(name = "Reviewer")) })),
            listOf(MigrationScript("owner", historicalLink = reviewer, body = reject { rows(REVIEWER).first().linkedRow(reviewer) })),
            listOf(MigrationScript("target", historicalLink = reviewer, body = reject { issue().moveExistingLink(reviewer, issue()) })),
        ).map(::ScalarMigrationScripts)
        store.open(create = false) {
            candidateWrite {
                assertFailsWith<IllegalStateException> { ScalarMigrationScripts(listOf(granted)).runPending(this, emptyMap()) }
            }
            val installed = candidateRead { selection.acquireOriginal(this) }
            for (scripts in catalogs) {
                val failure = assertFailsWith<IllegalArgumentException> {
                    candidateWrite { scripts.runPending(this, emptyMap(), installed) }
                }
                assertSame(assertNotNull(caught), failure)
            }
            candidateRead { assertPersisted("old", reviewerName = null) }
        }
        assertFailsWith<IllegalArgumentException> {
            ScalarMigrationScripts(listOf(granted, MigrationScript("competing", historicalLink = reviewer.copy(target = "Alias")) {}))
        }
    }

    @Test
    fun initiallySkippedClaimStaysRetainedWithoutCreatingStorage() {
        val skipped = MigrationScript("skipped", historicalLink = reviewer) { fail("Fresh schema ran skipped script") }
        val store = store(installLink = false, initial = ScalarMigrationScripts(listOf(skipped)))
        val later = MigrationScript("unrelated") { issue().writeText(REVIEWER_NAME, "ordinary scalar") }
        val scripts = ScalarMigrationScripts(listOf(skipped, later))
        assertEquals(reviewer, scripts.historicalLink)
        store.open(create = false) {
            candidateRead {
                val state = scripts.readState(this)
                assertEquals(listOf("unrelated"), state.pendingIds)
                assertFalse(state.historicalLinkPending)
            }
            candidateWrite { assertNull(scripts.runPending(this, writes)) }
            candidateRead {
                assertNull(schema.getClass(LABEL))
                assertNull(schema.getClass(ISSUE).getProperty("out_$LABEL"))
                assertNull(schema.getClass(REVIEWER).getProperty("in_$LABEL"))
                assertEquals("ordinary scalar", candidateRow(ISSUE, "change").getProperty<String>(REVIEWER_NAME))
            }
        }
    }

    private fun store(installLink: Boolean = true, initial: ScalarMigrationScripts = ScalarMigrationScripts(emptyList())) =
        RelationshipCandidateStore(disk.newFolder(), DISK).also { store ->
            store.open {
                candidateWrite {
                    candidateClass(ISSUE, 1)
                    candidateClass(REVIEWER, 2)
                    schema.getClass(ISSUE).createProperty(REVIEWER_NAME, PropertyType.STRING)
                    if (installLink) assertNotNull(ExistingRelationshipMove.select(current, DNQ_RUNTIME)).prepareNewStore(this)
                    initial.initializeNewDatabase(this)
                }
                if (installLink) candidateWrite {
                    schema.getClass(LABEL).createIndex("${LABEL}_in_out_unique", UNIQUE, "in", "out")
                }
                candidateWrite {
                    val old = candidateVertex(REVIEWER, 1, "old")
                    val next = candidateVertex(REVIEWER, 2, "new")
                    val change = candidateVertex(ISSUE, 1, "change")
                    val other = candidateVertex(ISSUE, 2, "other")
                    if (installLink) {
                        change.addEdge(old, LABEL)
                        other.addEdge(next, LABEL)
                    }
                }
            }
        }

    private fun MigrationRows.issue() = rows(ISSUE).single { it.requireText("marker") == "change" }

    private fun DatabaseSessionEmbedded.assertPersisted(assigned: String, reviewerName: String?) {
        val changed = candidateRow(ISSUE, "change")
        val unchanged = candidateRow(ISSUE, "other")
        assertEquals(reviewerName, changed.getProperty<String>(REVIEWER_NAME))
        val reviewers = listOf("old", "new").associateWith { candidateRow(REVIEWER, it) }
        val changedPeer = assertNotNull(changed.bag("out_$LABEL")).iterator().asSequence().single().secondaryRid()
        val unchangedPeer = assertNotNull(unchanged.bag("out_$LABEL")).iterator().asSequence().single().secondaryRid()
        assertEquals(reviewers.getValue(assigned).identity.key(), changedPeer.key())
        assertEquals(reviewers.getValue("new").identity.key(), unchangedPeer.key())
    }

    private fun RID.key() = collectionId to collectionPosition

    private companion object {
        const val ISSUE = "Issue"
        const val REVIEWER = "Reviewer"
        const val LABEL = "reviewer_link"
        const val REVIEWER_NAME = "reviewerName"
        val writes = mapOf(ISSUE to setOf(REVIEWER_NAME))
    }
}
