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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

class OperationLocalLinkScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    private val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
    private val capture = candidateCapture(listOf(
        TypeDeclaration(project.owner, false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId(project.owner, project.name), project.name, null, project.target,
                null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration(project.target, false, emptyList(), NATURAL),
    ))

    @Test
    fun ordinaryScriptsUseOnlyTheSelectedRelationshipPathAndObservePendingAssignments() {
        val selected = assertNotNull(ExistingRelationshipMove.selectOperationLocal(capture))
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass(project.owner, 1)
                candidateClass(project.target, 2)
                candidateVertex(project.owner, 1, "a")
                candidateVertex(project.owner, 2, "b")
                candidateVertex(project.target, 1, "p")
                candidateVertex(project.target, 2, "q")
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
        }
        val readOnly = ScalarMigrationScripts(listOf(MigrationScript("read-only") { assertNull(issue("a").linkedRow(project)) }))
        val refused = IllegalStateException("No layout materialized")
        assertSame(refused, assertFailsWith<IllegalStateException> {
            store.open(create = false) {
                val original = candidateRead { selected.acquireOriginal(this) }
                candidateWrite {
                    readOnly.runPending(this, emptyMap(), operationLocalLink = original, finalizeOutcome = { outcome ->
                        assertNull(outcome)
                        assertNull(schema.getClass(LABEL))
                        throw refused
                    })
                }
            }
        })
        var saved: MigrationRow? = null
        val set = MigrationScript("assign-projects") {
            assertNull(issue("a").linkedRow(project))
            val p = target("p")
            saved = p
            issue("a").setLink(project, p)
            issue("b").setLink(project, p)
        }
        fun MigrationRows.assertAssignments() {
            assertEquals("p", assertNotNull(issue("a").linkedRow(project)).requireText("marker"))
            assertEquals("p", assertNotNull(issue("b").linkedRow(project)).requireText("marker"))
        }
        var caught: Throwable? = null
        val badObserver = MigrationScript("observe-projects") {
            assertAssignments()
            caught = assertFailsWith<IllegalArgumentException> { issue("a").linkedRow(project.copy(name = "different")) }
        }
        val invalid = ScalarMigrationScripts(listOf(set, badObserver))
        val rejected = assertFailsWith<IllegalArgumentException> {
            store.open(create = false) {
                val original = candidateRead { selected.acquireOriginal(this) }
                candidateWrite { invalid.runPending(this, emptyMap(), operationLocalLink = original) }
            }
        }
        assertSame(assertNotNull(caught), rejected)

        val foreign = assertNotNull(saved)
        val stale = ScalarMigrationScripts(listOf(MigrationScript("stale-handle") { issue("a").setLink(project, foreign) }))
        val success = ScalarMigrationScripts(listOf(set, MigrationScript("observe-projects") { assertAssignments() }))
        val outcome = store.open(create = false) {
            val original = candidateRead {
                assertNull(schema.getClass(LABEL))
                assertEquals(listOf("read-only"), readOnly.pendingIds(this))
                assertEquals(listOf("assign-projects", "observe-projects"), success.pendingIds(this))
                selected.acquireOriginal(this)
            }
            assertFailsWith<IllegalArgumentException> {
                candidateWrite { stale.runPending(this, emptyMap(), operationLocalLink = original) }
            }
            candidateWrite {
                val tx = activeTransaction
                val result = assertNotNull(success.runPending(this, emptyMap(), operationLocalLink = original))
                assertSame(tx, activeTransaction)
                assertEquals(emptyList(), success.pendingIds(this))
                result
            }
        }

        store.open(create = false) {
            val installed = candidateRead {
                assertAssignment("a", "p")
                assertAssignment("b", "p")
                assertEquals(outcome.evidence, success.readState(this).relationshipReceipt)
                outcome.verifyPersisted(this)
                selected.acquireOriginal(this)
            }
            candidateWrite { success.clearRelationshipVerification(this, outcome.evidence) }
            val legacy = assertNotNull(installed.legacyInstalled)
            val unrelatedProof = candidateRead { assertNotNull(selected.acquireOriginal(this).legacyInstalled) }
            val mismatched = ScalarMigrationScripts(listOf(MigrationScript("foreign-proof") {
                fail("A script ran with a legacy proof not granted by its operation-local scope")
            }))
            assertFailsWith<IllegalStateException> {
                candidateWrite { mismatched.runPending(this, emptyMap(), relationship = unrelatedProof, operationLocalLink = installed) }
            }
            val mixed = ScalarMigrationScripts(listOf(MigrationScript("legacy-move") {
                assertAssignments()
                caught = assertFailsWith<IllegalStateException> { issue("a").moveExistingLink(project.name, target("q")) }
            }))
            val conflict = assertFailsWith<IllegalStateException> {
                candidateWrite { mixed.runPending(this, emptyMap(), relationship = legacy, operationLocalLink = installed) }
            }
            assertSame(assertNotNull(caught), conflict)
            val legacyOnly = ScalarMigrationScripts(listOf(MigrationScript("legacy-move") {
                issue("a").moveExistingLink(project.name, target("q"))
            }))
            candidateWrite {
                assertNotNull(legacyOnly.runPending(this, emptyMap(), relationship = legacy, operationLocalLink = installed))
            }
        }
        store.open(create = false) {
            candidateRead {
                assertAssignment("a", "q")
                assertAssignment("b", "p")
                assertEquals(emptyList(), success.pendingIds(this))
            }
        }
    }

    private fun MigrationRows.issue(marker: String) = rows(project.owner).single { it.requireText("marker") == marker }
    private fun MigrationRows.target(marker: String) = rows(project.target).single { it.requireText("marker") == marker }

    private fun DatabaseSessionEmbedded.assertAssignment(source: String, target: String) {
        val row = candidateRow(project.owner, source)
        val peer = assertNotNull(row.bag("out_$LABEL")).iterator().asSequence().single().secondaryRid()
        assertEquals(candidateRow(project.target, target).identity.key(), peer.key())
    }

    private fun RID.key() = collectionId to collectionPosition

    private companion object {
        const val LABEL = "project_link"
    }
}
