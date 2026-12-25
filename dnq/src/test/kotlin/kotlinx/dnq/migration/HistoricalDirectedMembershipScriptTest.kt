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
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

class HistoricalDirectedMembershipScriptTest {
    @Rule @JvmField val disk = historicalDisk()

    private val capture = candidateCapture(listOf(
        TypeDeclaration(ISSUE, false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId(ISSUE, WATCHERS), WATCHERS, null, WATCHER, null, null,
                _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration(WATCHER, false, emptyList(), NATURAL),
    ))

    @Test
    fun laterScriptsReadSeparateDirectedEditsAndFailedAttemptsLeaveNoHistory() {
        val selected = assertNotNull(ExistingRelationshipMove.select(capture, DNQ_RUNTIME))
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass(ISSUE, 1)
                candidateClass(WATCHER, 2)
                selected.prepareNewStore(this)
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
            candidateWrite {
                val change = candidateVertex(ISSUE, 1, "change")
                val other = candidateVertex(ISSUE, 2, "other")
                val drop = candidateVertex(WATCHER, 1, "drop")
                val keep = candidateVertex(WATCHER, 2, "keep")
                candidateVertex(WATCHER, 3, "new")
                change.addEdge(drop, LABEL)
                change.addEdge(keep, LABEL)
                other.addEdge(keep, LABEL)
            }
        }
        val before = setOf("drop", "keep")
        val added = before + "new"
        val removed = added - "drop"
        val entered = mutableListOf<String>()
        fun observer(id: String, expected: Set<String>) = MigrationScript(id) {
            entered += id
            assertEquals(expected.sorted(), row(ISSUE, "change").watchers())
            assertEquals(listOf("keep"), row(ISSUE, "other").watchers())
        }
        val v2 = listOf(MigrationScript("add-watcher") {
            entered += "add-watcher"
            val source = row(ISSUE, "change")
            assertEquals(before.sorted(), source.watchers())
            source.addExistingLink(WATCHERS, row(WATCHER, "new"))
        }, observer("observe-add", added))
        val v3 = v2 + listOf(MigrationScript("remove-watcher") {
            entered += "remove-watcher"
            val source = row(ISSUE, "change")
            assertEquals(added.sorted(), source.watchers())
            source.removeExistingLink(WATCHERS, row(WATCHER, "drop"))
        }, observer("observe-remove", removed))

        fun attempt(scripts: List<MigrationScript>, abort: IllegalStateException? = null): String = store.open(create = false) {
            val installed = candidateRead { selected.acquireOriginal(this) }
            candidateWrite {
                val tx = activeTransaction
                val catalog = ScalarMigrationScripts(scripts)
                val receipt = assertNotNull(catalog.runPending(this, emptyMap(), installed)).evidence
                assertSame(tx, activeTransaction)
                assertEquals(emptyList(), catalog.pendingIds(this))
                assertEquals(receipt, catalog.readState(this).relationshipReceipt)
                if (abort != null) throw abort
                receipt
            }
        }

        val full = ScalarMigrationScripts(v3)
        fun reopen(expected: Set<String>, pending: List<String>, receipt: String? = null) = store.open(create = false) {
            candidateRead {
                assertPhysicalBags(expected)
                val state = full.readState(this)
                assertEquals(pending, state.pendingIds)
                assertEquals(receipt, state.relationshipReceipt)
                if (receipt != null) selected.acquireOriginal(this).verifyPersistedOutcome(this, receipt)
            }
            if (receipt != null) candidateWrite { full.clearRelationshipVerification(this, receipt) }
        }

        val addIds = v2.map { it.id }
        val allIds = v3.map { it.id }
        val removeIds = allIds.drop(v2.size)
        val addFailure = IllegalStateException("caller aborted after the add batch")
        assertSame(addFailure, assertFailsWith<IllegalStateException> { attempt(v2, addFailure) })
        reopen(before, allIds)
        reopen(added, removeIds, attempt(v2))
        assertEquals(addIds + addIds, entered)

        val removeFailure = IllegalStateException("caller aborted after the remove batch")
        assertSame(removeFailure, assertFailsWith<IllegalStateException> { attempt(v3, removeFailure) })
        reopen(added, removeIds)
        reopen(removed, emptyList(), attempt(v3))
        assertEquals(addIds + addIds + removeIds + removeIds, entered)

        store.open(create = false) {
            val replay = ScalarMigrationScripts(allIds.map { id -> MigrationScript(id) { fail("Script $id replayed") } })
            candidateWrite { assertNull(replay.runPending(this, emptyMap())) }
        }
    }

    private fun MigrationRows.row(type: String, marker: String) = rows(type, false).single { it.requireText("marker") == marker }
    private fun MigrationRow.watchers() = linkedRows(WATCHERS).map { it.requireText("marker") }.sorted()

    private fun DatabaseSessionEmbedded.assertPhysicalBags(expected: Set<String>) {
        val changed = candidateRow(ISSUE, "change")
        val unchanged = candidateRow(ISSUE, "other")
        val watchers = listOf("drop", "keep", "new").associateWith { candidateRow(WATCHER, it) }
        assertEquals(expected.map { watchers.getValue(it).identity.key() }.toSet(), changed.peers("out_$LABEL"))
        assertEquals(setOf(watchers.getValue("keep").identity.key()), unchanged.peers("out_$LABEL"))
        for ((name, watcher) in watchers) {
            val incoming = buildSet {
                if (name in expected) add(changed.identity.key())
                if (name == "keep") add(unchanged.identity.key())
            }
            assertEquals(incoming, watcher.peers("in_$LABEL"), name)
        }
    }

    private fun VertexEntityImpl.peers(field: String) =
        bag(field)?.iterator()?.asSequence()?.map { it.secondaryRid().key() }?.toSet().orEmpty()

    private fun RID.key() = collectionId to collectionPosition

    private companion object {
        const val ISSUE = "Issue"
        const val WATCHER = "Watcher"
        const val WATCHERS = "watchers"
        const val LABEL = "watchers_link"
    }
}
