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
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PreparedLinkScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    private val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
    private val capture = candidateCapture(listOf(
        TypeDeclaration(project.owner, false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId(project.owner, project.name), project.name, null, project.target,
                null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration(project.target, false, emptyList(), NATURAL),
    ))

    @Test
    fun explicitPreparationIsUniqueAndPrecedesAnyObserver() {
        fun prepare(id: String) = MigrationScript.addOptionalDirectedLink(id, project) {}
        val observe = MigrationScript(OBSERVE, historicalLink = project) {}
        assertNull(ScalarMigrationScripts(listOf(observe)).optionalDirectedLinkPreparation)
        assertEquals(project, ScalarMigrationScripts(listOf(prepare(PREPARE), observe)).optionalDirectedLinkPreparation)
        assertFailsWith<IllegalArgumentException> { ScalarMigrationScripts(listOf(prepare(PREPARE), prepare("another"))) }
        assertFailsWith<IllegalArgumentException> { ScalarMigrationScripts(listOf(observe, prepare(PREPARE))) }
    }

    @Test
    fun onlyThePreparerCanSubmitOneBatchAndAnObserverReadsItsPendingAssignments() {
        val selected = assertNotNull(ExistingRelationshipMove.selectPreparedDirected(capture, project.owner, project.name, project.target))
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass(project.owner, 1)
                candidateClass(project.target, 2)
                for ((index, marker) in listOf("a", "b", "unmatched").withIndex()) candidateVertex(project.owner, index.toLong(), marker)
                candidateVertex(project.target, 1, "p")
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
            candidateRead { assertNull(selected.acquirePreparedOrAbsent(this)) }
            candidateWrite {
                selected.prepareAbsentLink(this)
                schema.getClass(LABEL).createIndex("${LABEL}_in_out_unique", UNIQUE, "in", "out")
            }
        }

        var oldHandle: MigrationRow? = null
        val prepare = MigrationScript.addOptionalDirectedLink(PREPARE, project) {
            val a = issue("a")
            oldHandle = a
            val target = rows(project.target).single()
            assignPreparedLink(project, listOf(a to target, issue("b") to target))
        }
        fun MigrationRows.assertAssignments() {
            assertEquals("p", assertNotNull(issue("a").linkedRow(project)).requireText("marker"))
            assertEquals("p", assertNotNull(issue("b").linkedRow(project)).requireText("marker"))
            assertNull(issue("unmatched").linkedRow(project))
        }
        val observe = MigrationScript(OBSERVE, historicalLink = project) { assertAssignments() }
        var caught: Throwable? = null
        val unauthorized = MigrationScript(OBSERVE, historicalLink = project) {
            assertAssignments()
            caught = assertFailsWith<IllegalArgumentException> { assignPreparedLink(project, emptyList()) }
        }
        val scripts = ScalarMigrationScripts(listOf(prepare, observe))
        val receipt = store.open(create = false) {
            val installed = candidateRead {
                val state = scripts.readState(this)
                assertEquals(listOf(PREPARE, OBSERVE), state.pendingIds)
                assertTrue(state.optionalDirectedLinkPreparationPending)
                assertNotNull(selected.acquirePreparedOrAbsent(this))
            }
            val failure = assertFailsWith<IllegalArgumentException> {
                candidateWrite { ScalarMigrationScripts(listOf(prepare, unauthorized)).runPending(this, emptyMap(), installed) }
            }
            assertSame(assertNotNull(caught), failure)
            val stale = assertNotNull(oldHandle)
            val bad = MigrationScript.addOptionalDirectedLink(PREPARE, project) {
                assignPreparedLink(project, listOf(stale to rows(project.target).single()))
            }
            assertFailsWith<IllegalArgumentException> {
                candidateWrite { ScalarMigrationScripts(listOf(bad)).runPending(this, emptyMap(), installed) }
            }
            val repeated = MigrationScript.addOptionalDirectedLink(PREPARE, project) {
                assignPreparedLink(project, emptyList())
                assignPreparedLink(project, emptyList())
            }
            assertFailsWith<IllegalStateException> {
                candidateWrite { ScalarMigrationScripts(listOf(repeated)).runPending(this, emptyMap(), installed) }
            }
            val empty = candidateRead {
                val state = scripts.readState(this)
                assertEquals(listOf(PREPARE, OBSERVE), state.pendingIds)
                assertNull(state.relationshipReceipt)
                assertNotNull(selected.acquirePreparedOrAbsent(this))
            }
            candidateWrite {
                val tx = activeTransaction
                val outcome = assertNotNull(scripts.runPending(this, emptyMap(), empty))
                assertSame(tx, activeTransaction)
                assertFalse(scripts.readState(this).optionalDirectedLinkPreparationPending)
                outcome.evidence
            }
        }
        store.open(create = false) {
            candidateRead {
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
                assertEquals(receipt, state.relationshipReceipt)
                assertEquals(2, assertNotNull(candidateRow(project.target, "p").bag("in_$LABEL")).iterator().asSequence().count())
                selected.acquireOriginal(this).verifyPersistedOutcome(this, receipt)
            }
        }
    }

    private fun MigrationRows.issue(marker: String) = rows(project.owner).single { it.requireText("marker") == marker }

    private companion object {
        const val PREPARE = "prepare-project"
        const val OBSERVE = "observe-project"
        const val LABEL = "project_link"
    }
}
