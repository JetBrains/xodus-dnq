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
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.CandidateEdge
import kotlinx.dnq.RelationshipCandidateStore
import kotlinx.dnq.assertCandidateGraph
import kotlinx.dnq.candidateCapture
import kotlinx.dnq.candidateRead
import kotlinx.dnq.candidateRow
import kotlinx.dnq.candidateSetup
import kotlinx.dnq.candidateVertex
import kotlinx.dnq.candidateWrite
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.LinkSlotId
import kotlinx.dnq.util.RelationshipSchemaSelection
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.fail

class HistoricalMembershipRemovalScriptTest {
    @Rule @JvmField val disk = historicalDisk()

    private val tags = DeclarationPropertyId("Article", "tagRefs")
    private val articles = DeclarationPropertyId("Tag", "articleRefs")
    private val selections = listOf(tags, articles).map { RelationshipSchemaSelection(it, LinkSlotId(it.owner, it.kotlinName)) }
    private val capture = candidateCapture(listOf(
        TypeDeclaration("Article", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(tags, "tags", "tags", "Tag", articles, "articles", _0_n, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Tag", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(articles, "articles", "articles", "Article", tags, "tags", _0_n, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
    ))

    @Test
    fun laterScriptReadsBothEndsAndCallerAbortRestoresRemovalAndHistory() {
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateSetup(capture, selections)
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
            candidateWrite {
                val a = candidateVertex("Article", 1, "A")
                val b = candidateVertex("Article", 2, "B")
                val x = candidateVertex("Tag", 1, "X")
                val y = candidateVertex("Tag", 2, "Y")
                for ((article, tag) in listOf(a to x, a to y, b to x)) {
                    article.addEdge(tag, FORWARD)
                    tag.addEdge(article, REVERSE)
                }
            }
        }
        val selection = assertNotNull(ExistingRelationshipMove.select(capture))
        val remove = MigrationScript("remove-existing-tag") {
            val x = row("Tag", "X")
            assertEquals(listOf("A", "B"), x.members("articles"))
            x.removeExistingLink("articles", row("Article", "A"))
        }
        val observe = MigrationScript("observe-removed-tag") {
            assertEquals(listOf("Y"), row("Article", "A").members("tags"))
            assertEquals(listOf("B"), row("Tag", "X").members("articles"))
            assertEquals(listOf("X"), row("Article", "B").members("tags"))
            assertEquals(listOf("A"), row("Tag", "Y").members("articles"))
        }
        val scripts = ScalarMigrationScripts(listOf(remove, observe))
        val scriptIds = listOf(remove.id, observe.id)
        val abort = IllegalStateException("caller rejected finalization after removal")
        assertSame(abort, assertFailsWith<IllegalStateException> {
            store.open(create = false) {
                val installed = candidateRead { selection.acquireOriginal(this) }
                candidateWrite {
                    val tx = activeTransaction
                    val outcome = assertNotNull(scripts.runPending(this, emptyMap(), installed))
                    assertSame(tx, activeTransaction)
                    assertEquals(emptyList(), scripts.pendingIds(this))
                    assertEquals(outcome.evidence, scripts.readState(this).relationshipReceipt)
                    throw abort
                }
            }
        })

        val receipt = store.open(create = false) {
            val installed = candidateRead {
                assertMembership("A" to "X", "A" to "Y", "B" to "X")
                assertEquals(scriptIds, scripts.pendingIds(this))
                assertNull(scripts.readState(this).relationshipReceipt)
                selection.acquireOriginal(this)
            }
            candidateWrite { assertNotNull(scripts.runPending(this, emptyMap(), installed)).evidence }
        }

        store.open(create = false) {
            candidateRead {
                assertMembership("A" to "Y", "B" to "X")
                assertEquals(emptyList(), scripts.pendingIds(this))
                assertEquals(receipt, scripts.readState(this).relationshipReceipt)
                selection.acquireOriginal(this).verifyPersistedOutcome(this, receipt)
            }
            candidateWrite { scripts.clearRelationshipVerification(this, receipt) }
        }
        val replay = ScalarMigrationScripts(scriptIds.map { id -> MigrationScript(id) { fail("Script $id replayed") } })
        store.open(create = false) {
            candidateWrite { assertNull(replay.runPending(this, emptyMap())) }
        }
    }

    private fun MigrationRows.row(type: String, marker: String) = rows(type, false).single { it.requireText("marker") == marker }
    private fun MigrationRow.members(name: String) = linkedRows(name).map { it.requireText("marker") }.sorted()

    private fun DatabaseSessionEmbedded.assertMembership(vararg memberships: Pair<String, String>) {
        val edges = memberships.flatMap { (article, tag) ->
            val source = candidateRow("Article", article).identity
            val target = candidateRow("Tag", tag).identity
            listOf(CandidateEdge(FORWARD, source, target), CandidateEdge(REVERSE, target, source))
        }
        assertCandidateGraph(capture, selections, *edges.toTypedArray())
    }

    private companion object {
        const val FORWARD = "Article__tags_link"
        const val REVERSE = "Tag__articles_link"
    }
}
