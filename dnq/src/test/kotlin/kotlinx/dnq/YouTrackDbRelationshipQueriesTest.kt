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

package kotlinx.dnq

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipQueriesTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val inherited = LinkSlotId("Base", "link")
    private val overridden = LinkSlotId("Child", "link")
    private val other = LinkSlotId("Other", "link")
    private val extra = LinkSlotId("Base", "extra")
    private val unrelatedLink = LinkSlotId("OtherTarget", "link")

    private fun endpoint(owner: String, name: String, target: String = "Target") =
        EndpointDeclaration(DeclarationPropertyId(owner, name), "db_$name", null, target, null, null,
            _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)

    private val capture = candidateCapture(listOf(
        TypeDeclaration("Base", false, emptyList(), NATURAL,
            endpoints = listOf(endpoint("Base", "link"), endpoint("Base", "extra"))),
        TypeDeclaration("Child", false, listOf("Base"), NATURAL,
            endpoints = listOf(endpoint("Child", "link"))),
        TypeDeclaration("Other", false, emptyList(), NATURAL,
            endpoints = listOf(endpoint("Other", "link"))),
        TypeDeclaration("Target", false, emptyList(), NATURAL),
        TypeDeclaration("OtherTarget", false, emptyList(), NATURAL,
            endpoints = listOf(endpoint("OtherTarget", "link", "OtherTarget")))
    ))
    private val selections = listOf(inherited, overridden, other, extra, unrelatedLink).map {
        RelationshipSchemaSelection(DeclarationPropertyId(it.host, it.key), it)
    }

    @Test fun diskQueriesResolveBindingsAndPreserveLogicalOrderThroughPendingCommitAndReopen() {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateSetup(capture, selections)
                candidateVertex("Base", 90, "base")
                candidateVertex("Child", 80, "inherited")
                candidateVertex("Child", 70, "override")
                candidateVertex("Child", 60, "both")
                candidateVertex("Child", 40, "empty")
                candidateVertex("Other", 50, "other")
                candidateVertex("Target", 30, "first")
                candidateVertex("Target", 10, "second")
                candidateVertex("Target", 20, "third")
                candidateVertex("OtherTarget", 1, "unrelated")
            }
            candidateWrite {
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, selections)
                val writer = YouTrackDbRelationshipWriter(this)
                fun add(source: String, slot: LinkSlotId, target: String) {
                    val sourceType = when (source) {
                        "base" -> "Base"
                        "other" -> "Other"
                        else -> "Child"
                    }
                    writer.apply(YouTrackDbRelationshipEditPlan.add(view,
                        candidateRow(sourceType, source), slot, candidateRow("Target", target)))
                }
                add("base", inherited, "first")
                add("base", inherited, "second")
                add("base", extra, "third")
                add("inherited", inherited, "first")
                add("override", overridden, "first")
                add("both", inherited, "first")
                add("both", overridden, "first")
                add("both", overridden, "second")
                add("other", other, "first")
            }
        }
        val ids = store.open(create = false) {
            candidateRead {
                mapOf("base" to candidateRow("Base", "base").identity,
                    "inherited" to candidateRow("Child", "inherited").identity,
                    "override" to candidateRow("Child", "override").identity,
                    "both" to candidateRow("Child", "both").identity,
                    "other" to candidateRow("Other", "other").identity,
                    "first" to candidateRow("Target", "first").identity,
                    "second" to candidateRow("Target", "second").identity,
                    "third" to candidateRow("Target", "third").identity)
            }
        }
        fun id(marker: String): RID = ids.getValue(marker)
        val committed = arrayOf(
            CandidateEdge("Base__db_link_link", id("base"), id("first")),
            CandidateEdge("Base__db_link_link", id("base"), id("second")),
            CandidateEdge("Base__db_extra_link", id("base"), id("third")),
            CandidateEdge("Base__db_link_link", id("inherited"), id("first")),
            CandidateEdge("Child__db_link_link", id("override"), id("first")),
            CandidateEdge("Base__db_link_link", id("both"), id("first")),
            CandidateEdge("Child__db_link_link", id("both"), id("first")),
            CandidateEdge("Child__db_link_link", id("both"), id("second")),
            CandidateEdge("Other__db_link_link", id("other"), id("first")))
        val added = CandidateEdge("Base__db_link_link", id("inherited"), id("second"))

        store.open(create = false) {
            candidateRead {
                assertCandidateGraph(capture, selections, *committed)
                val query = YouTrackDbRelationshipQueries(
                    YouTrackDbBoundRelationshipView.prepare(this, capture, selections), capture, selections)
                val base = candidateRow("Base", "base")
                val both = candidateRow("Child", "both")
                val first = candidateRow("Target", "first")
                val second = candidateRow("Target", "second")
                val third = candidateRow("Target", "third")
                val unrelated = candidateRow("OtherTarget", "unrelated")
                assertEquals(listOf(id("second"), id("first")), query.forward(base, "db_link").map { it.asOId() })
                assertEquals(listOf(id("second"), id("third"), id("first")),
                    query.forward(base, listOf("db_link", "db_extra", "db_link")).map { it.asOId() })
                assertFailsWith<IllegalStateException> { query.forward(base, "link") }
                assertEquals(emptyList(), query.forward(base, emptyList()))
                assertEquals(listOf(id("first")), query.forward(both, inherited).map { it.asOId() })
                assertEquals(listOf(id("second"), id("first")),
                    query.forward(both, overridden).map { it.asOId() })
                assertFailsWith<IllegalStateException> { query.forward(both, "db_link") }
                assertFailsWith<IllegalStateException> { query.hasLink(both, "db_link") }
                assertTrue(query.hasLink(base, "db_link"))
                assertTrue(query.hasLink(base, "db_link", second))
                assertFalse(query.hasLink(base, "db_link", third))
                assertFailsWith<IllegalStateException> { query.hasLink(base, "db_link", unrelated) }
                assertFalse(query.hasLink(candidateRow("Child", "empty"), "db_extra"))
                assertEquals(emptyList(), query.forward(candidateRow("Child", "empty"), inherited))
                assertEquals(emptyList(), query.reverse(unrelated, "db_link"))
                val all = listOf(id("base"), id("both"), id("override"), id("inherited"), id("other"))
                assertEquals(all, query.reverse(first, "db_link").map { it.asOId() })
                assertEquals(all, query.reverse(first, "db_link", polymorphic = false).map { it.asOId() })
                val subset = selections.dropLast(1)
                val relevant = YouTrackDbRelationshipQueries(
                    YouTrackDbBoundRelationshipView.prepare(this, capture, subset), capture, subset)
                assertEquals(all, relevant.reverse(first, "db_link").map { it.asOId() })
                assertFailsWith<IllegalStateException> { relevant.reverse(unrelated, "db_link") }
                assertFailsWith<IllegalStateException> { query.reverse(first, "db_link", "Child") }
                assertFailsWith<IllegalStateException> { query.reverse(first, "db_link", "Base") }
                assertEquals(listOf(id("base")),
                    query.reverse(first, "db_link", "Base", polymorphic = false).map { it.asOId() })
                assertEquals(listOf(id("base"), id("both"), id("inherited")),
                    query.reverse(first, inherited).map { it.asOId() })
                assertEquals(listOf(id("both"), id("inherited")),
                    query.reverse(first, inherited, "Child", polymorphic = false).map { it.asOId() })
                assertEquals(listOf(id("base")),
                    query.reverse(first, inherited, "Base", polymorphic = false).map { it.asOId() })
                assertEquals(listOf(id("both"), id("override")),
                    query.reverse(first, overridden).map { it.asOId() })
                assertEquals(all, query.reverse(listOf(second, first, second), "db_link").map { it.asOId() })
                assertEquals(emptyList(), query.reverse(emptyList(), "db_link"))
            }
            candidateWrite(commit = false) {
                val source = candidateRow("Child", "inherited")
                val second = candidateRow("Target", "second")
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, selections)
                val query = YouTrackDbRelationshipQueries(view, capture, selections)
                assertEquals(emptyList(), query.forward(source, extra))
                YouTrackDbRelationshipWriter(this).apply(
                    YouTrackDbRelationshipEditPlan.add(view, source, inherited, second))
                assertEquals(listOf(id("second"), id("first")), query.forward(source, inherited).map { it.asOId() })
                assertEquals(listOf(id("base"), id("inherited")),
                    query.reverse(second, inherited).map { it.asOId() })
            }
            candidateRead {
                assertCandidateGraph(capture, selections, *committed)
                val query = YouTrackDbRelationshipQueries(
                    YouTrackDbBoundRelationshipView.prepare(this, capture, selections), capture, selections)
                assertEquals(listOf(id("first")),
                    query.forward(candidateRow("Child", "inherited"), inherited).map { it.asOId() })
            }
            candidateWrite {
                val source = candidateRow("Child", "inherited")
                val second = candidateRow("Target", "second")
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, selections)
                YouTrackDbRelationshipWriter(this).apply(
                    YouTrackDbRelationshipEditPlan.add(view, source, inherited, second))
            }
        }
        store.open(create = false) {
            candidateRead {
                assertCandidateGraph(capture, selections, *committed, added)
                val query = YouTrackDbRelationshipQueries(
                    YouTrackDbBoundRelationshipView.prepare(this, capture, selections), capture, selections)
                assertEquals(listOf(id("second"), id("first")),
                    query.forward(candidateRow("Child", "inherited"), inherited).map { it.asOId() })
                assertEquals(listOf(id("base"), id("inherited")),
                    query.reverse(candidateRow("Target", "second"), inherited).map { it.asOId() })
            }
        }
    }
}
