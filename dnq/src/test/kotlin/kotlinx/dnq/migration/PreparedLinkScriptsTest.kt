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
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PreparedLinkScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    private val project = directed(optionalOne("Issue", "project"), "Project")
    private val capture = candidateCapture(listOf(
        TypeDeclaration(project.owner, false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId(project.owner, project.name), project.name, null, project.target,
                null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration(project.target, false, emptyList(), NATURAL),
    ))

    @Test
    fun emptySourceInstallsTheCurrentLayoutAtCompletionWithoutATypedCall() {
        val groups = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val store = store(emptySource = true)
        val scripts = ScalarMigrationScripts(listOf(MigrationScript("empty-owner") {
            assertTrue(rows(project.owner).none())
        }))
        store.open(create = false) {
            candidateRead { assertNull(schema.getClass(LABEL)) }
            candidateWrite {
                assertNull(scripts.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
            }
        }
        store.open(create = false) {
            candidateRead {
                assertNotNull(schema.getClass(LABEL))
                assertNotNull(schema.getClass(project.owner).getProperty("out_$LABEL"))
                assertNotNull(schema.getClass(project.target).getProperty("in_$LABEL"))
                assertEquals(emptyList(), scripts.pendingIds(this))
            }
        }
    }

    @Test
    fun firstUseAssignsExistingIssuesAndCaughtRefusalRestoresAbsence() {
        val groups = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val store = store()
        var oldHandle: MigrationRow? = null
        val assign = MigrationScript(ASSIGN) {
            val a = issue("a")
            val target = rows(project.target).single()
            oldHandle = target
            a.setLink(project, target)
            issue("b").setLink(project, target)
        }
        fun MigrationRows.assertAssignments() {
            assertEquals("p", assertNotNull(issue("a").linkedRow(project)).requireText("marker"))
            assertEquals("p", assertNotNull(issue("b").linkedRow(project)).requireText("marker"))
            assertNull(issue("unmatched").linkedRow(project))
        }
        val observe = MigrationScript(OBSERVE) { assertAssignments() }
        var caught: Throwable? = null
        val wrongDescriptor = MigrationScript(OBSERVE) {
            assertAssignments()
            val other = directed(optionalOne(project.owner, "different"), project.target)
            caught = assertFails { issue("a").linkedRow(other) }
        }
        val scripts = ScalarMigrationScripts(listOf(assign, observe))
        val outcome = store.open(create = false) {
            val failure = assertFails {
                candidateWrite {
                    ScalarMigrationScripts(listOf(assign, wrongDescriptor)).runPending(this, emptyMap(),
                        operationLocalLink = groups.acquireOriginal(this))
                }
            }
            assertSame(caught ?: throw failure, failure)
            val foreign = assertNotNull(oldHandle)
            val bad = MigrationScript(ASSIGN) { issue("a").setLink(project, foreign) }
            candidateRead {
                assertNull(schema.getClass(LABEL))
                val state = scripts.readState(this)
                assertEquals(listOf(ASSIGN, OBSERVE), state.pendingIds)
                assertNull(state.relationshipReceipt)
            }
            assertFailsWith<IllegalArgumentException> {
                candidateWrite {
                    ScalarMigrationScripts(listOf(bad)).runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this))
                }
            }
            candidateWrite {
                val tx = activeTransaction
                val result = assertNotNull(scripts.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
                assertSame(tx, activeTransaction)
                result
            }
        }
        store.open(create = false) {
            candidateRead {
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
                assertEquals(outcome.evidence, state.relationshipReceipt)
                assertEquals(2, assertNotNull(candidateRow(project.target, "p").bag("in_$LABEL")).iterator().asSequence().count())
                outcome.verifyPersisted(this)
            }
        }
    }

    private fun store(emptySource: Boolean = false) = RelationshipCandidateStore(disk.newFolder(), DISK).also { store ->
        store.open {
            candidateWrite {
                candidateClass(project.owner, 1)
                candidateClass(project.target, 2)
                if (!emptySource) {
                    for ((index, marker) in listOf("a", "b", "unmatched").withIndex()) {
                        candidateVertex(project.owner, index.toLong(), marker)
                    }
                }
                candidateVertex(project.target, 1, "p")
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
        }
    }

    private fun MigrationRows.issue(marker: String) = rows(project.owner).single { it.requireText("marker") == marker }

    private companion object {
        const val ASSIGN = "prepare-project"
        const val OBSERVE = "observe-project"
        const val LABEL = "project_link"
    }
}
