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

class HistoricalMembershipRemovalScriptTest {
    @Rule @JvmField val disk = historicalDisk()

    private val relationship = bidirectional(zeroOrMany("Article", "tags"), zeroOrMany("Tag", "articles"))
    private val tags = DeclarationPropertyId("Article", "tagRefs")
    private val articles = DeclarationPropertyId("Tag", "articleRefs")
    private val selections = listOf(tags, articles).map { RelationshipSchemaSelection(it, LinkSlotId(it.owner, it.kotlinName)) }
    private val capture = candidateCapture(listOf(
        TypeDeclaration("Article", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(tags, "tags", "tags", "Tag", articles, "articles", _0_n, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Tag", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(articles, "articles", "articles", "Article", tags, "tags", _0_n, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
    ))

    private val membership = YouTrackDbRelationshipMembership(capture, selections, ExpectedRelationshipMapping(capture, DNQ_RUNTIME))

    @Test
    fun laterScriptReadsBothEndsAndCallerAbortRestoresRemovalAndHistory() {
        val groups = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass("Article", 1)
                candidateClass("Tag", 2)
                groups.prepareNewStore(this)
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
        val remove = MigrationScript("remove-existing-tag") {
            val x = row("Tag", "X")
            assertEquals(listOf("A", "B"), x.members(relationship.reverse))
            x.removeLink(relationship.reverse, row("Article", "A"))
        }
        val observe = MigrationScript("observe-removed-tag") {
            assertEquals(listOf("Y"), row("Article", "A").members(relationship.forward))
            assertEquals(listOf("B"), row("Tag", "X").members(relationship.reverse))
            assertEquals(listOf("X"), row("Article", "B").members(relationship.forward))
            assertEquals(listOf("A"), row("Tag", "Y").members(relationship.reverse))
        }
        val scripts = ScalarMigrationScripts(listOf(remove, observe))
        val scriptIds = listOf(remove.id, observe.id)
        val abort = IllegalStateException("caller rejected finalization after removal")
        assertSame(abort, assertFailsWith<IllegalStateException> {
            store.open(create = false) {
                candidateWrite {
                    val tx = activeTransaction
                    assertNull(scripts.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
                    assertSame(tx, activeTransaction)
                    val state = scripts.readState(this)
                    assertEquals(emptyList(), state.pendingIds)
                    assertNull(state.relationshipReceipt)
                    throw abort
                }
            }
        })

        store.open(create = false) {
            candidateRead {
                assertMembership("A" to "X", "A" to "Y", "B" to "X")
                val state = scripts.readState(this)
                assertEquals(scriptIds, state.pendingIds)
                assertNull(state.relationshipReceipt)
            }
            candidateWrite {
                assertNull(scripts.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
            }
        }

        store.open(create = false) {
            candidateRead {
                assertMembership("A" to "Y", "B" to "X")
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
                assertNull(state.relationshipReceipt)
            }
            val replay = ScalarMigrationScripts(scriptIds.map { id -> MigrationScript(id) { fail("Script $id replayed") } })
            candidateWrite {
                assertNull(replay.runPending(this, emptyMap(), operationLocalLink = groups.acquireOriginal(this)))
            }
        }
    }

    private fun MigrationRows.row(type: String, marker: String) = rows(type, false).single { it.requireText("marker") == marker }
    private fun MigrationRow.members(link: MigrationLink<MigrationLink.Kind.Many>) =
        linkedRows(link).map { it.requireText("marker") }.sorted()

    private fun DatabaseSessionEmbedded.assertMembership(vararg memberships: Pair<String, String>) {
        val edges = memberships.flatMap { (article, tag) ->
            val source = candidateRow("Article", article).identity
            val target = candidateRow("Tag", tag).identity
            listOf(CandidateEdge(FORWARD, source, target), CandidateEdge(REVERSE, target, source))
        }
        assertRuntimeGraph(membership, edges)
    }

    private companion object {
        const val FORWARD = "tags_link"
        const val REVERSE = "articles_link"
    }
}
