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
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

class HistoricalReviewerScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    private val reviewer = directed(optionalOne(ISSUE, "reviewer"), REVIEWER)
    private val issue = TypeDeclaration(ISSUE, false, emptyList(), NATURAL)
    private val reviewerType = TypeDeclaration(REVIEWER, false, emptyList(), NATURAL)
    private val current = candidateCapture(listOf(issue.copy(endpoints = listOf(
        EndpointDeclaration(DeclarationPropertyId(ISSUE, reviewer.name), reviewer.name, null, REVIEWER, null, null,
            _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))), reviewerType))
    private val retained = candidateCapture(listOf(issue, reviewerType))

    @Test
    fun laterScriptReadsMovedHistoricalReviewerAndCallerRollsBackOnFailure() {
        val store = store()
        val groups = RelationshipPlan.create(retained)
        val move = MigrationScript("move-reviewer") {
            issue().setLink(reviewer, rows(REVIEWER).single { it.requireText("marker") == "new" })
        }
        val failure = IllegalStateException("consumer rejected derived name")
        fun read(abort: Boolean) = MigrationScript("derive-reviewer-name") {
            val row = issue()
            val value = assertNotNull(row.linkedRow(reviewer)).requireText("marker")
            assertEquals("new", value)
            row.writeText(REVIEWER_NAME, value)
            if (abort) throw failure
        }
        val scripts = ScalarMigrationScripts(listOf(move, read(false)))
        assertSame(failure, assertFailsWith<IllegalStateException> {
            store.open(create = false) {
                candidateWrite {
                    ScalarMigrationScripts(listOf(move, read(true))).runPending(this, writes,
                        operationLocalLink = groups.acquireOriginal(this))
                }
            }
        })
        store.open(create = false) {
            candidateRead {
                assertPersisted("old", reviewerName = null)
                val state = scripts.readState(this)
                assertEquals(listOf("move-reviewer", "derive-reviewer-name"), state.pendingIds)
            }
            candidateWrite {
                val tx = activeTransaction
                scripts.runPending(this, writes, operationLocalLink = groups.acquireOriginal(this))
                assertSame(tx, activeTransaction)
            }
        }
        store.open(create = false) {
            candidateRead {
                assertPersisted("new", reviewerName = "new")
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
            }
        }
        val replay = ScalarMigrationScripts(listOf("move-reviewer", "derive-reviewer-name").map { id ->
            MigrationScript(id) { fail("Script $id replayed") }
        })
        store.open(create = false) { candidateWrite { replay.runPending(this, emptyMap()) } }
    }

    @Test
    fun historicalAccessNeedsAnExactTypedDescriptorAndValidOperands() {
        val store = store()
        val groups = RelationshipPlan.create(retained)
        val unbound = ScalarMigrationScripts(listOf(MigrationScript("unbound") { issue().linkedRow(reviewer) }))
        val operations: List<MigrationRows.() -> Unit> = listOf(
            { issue().linkedRow(directed(optionalOne(ISSUE, reviewer.name), ISSUE)) },
            { rows(REVIEWER).first().linkedRow(reviewer) },
            { issue().setLink(reviewer, issue()) },
        )
        store.open(create = false) {
            assertFailsWith<IllegalStateException> { candidateWrite { unbound.runPending(this, emptyMap()) } }
            val read = MigrationScript("read-absent") {
                assertNull(issue().linkedRow(directed(optionalOne(ISSUE, "different"), REVIEWER)))
                assertEquals("old", issue().linkedRow(reviewer)?.requireText("marker"))
            }
            candidateWrite {
                ScalarMigrationScripts(listOf(read)).runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this))
            }
            candidateRead { assertNull(schema.getClass("Issue__different_link")) }
            for ((index, operation) in operations.withIndex()) {
                var caught: Throwable? = null
                val scripts = ScalarMigrationScripts(listOf(MigrationScript("wrong-operation-$index") {
                    caught = assertFails { operation(this) }
                }))
                val failure = assertFails {
                    candidateWrite {
                        scripts.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this))
                    }
                }
                assertSame(caught ?: throw failure, failure)
                candidateRead {
                    val state = scripts.readState(this)
                    assertEquals(listOf("wrong-operation-$index"), state.pendingIds)
                }
            }
            candidateRead { assertPersisted("old", reviewerName = null) }
        }
    }

    @Test
    fun initiallySkippedHistoricalScriptDoesNotCreateStorage() {
        val skipped = MigrationScript("skipped") { fail("Fresh schema ran skipped script") }
        val store = store(installLink = false, initial = ScalarMigrationScripts(listOf(skipped)))
        val later = MigrationScript("unrelated") { issue().writeText(REVIEWER_NAME, "ordinary scalar") }
        val scripts = ScalarMigrationScripts(listOf(skipped, later))
        val groups = RelationshipPlan.create(retained)
        store.open(create = false) {
            candidateRead { assertEquals(listOf("unrelated"), scripts.pendingIds(this)) }
            candidateWrite {
                scripts.runPending(this, writes, operationLocalLink = groups.acquireOriginal(this))
            }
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
                    if (installLink) RelationshipPlan.create(current).prepareNewStore(this)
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
        const val LABEL = "Issue__reviewer_link"
        const val REVIEWER_NAME = "reviewerName"
        val writes = mapOf(ISSUE to setOf(REVIEWER_NAME))
    }
}
