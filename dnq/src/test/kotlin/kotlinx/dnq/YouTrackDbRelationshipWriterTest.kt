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
package kotlinx.dnq

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipWriterTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val inherited = LinkSlotId("Base", "link")
    private val overridden = LinkSlotId("Child", "link")
    private val firstIndex = IndexFieldAddress("Child", 0, 0)
    private val secondIndex = IndexFieldAddress("Child", 1, 0)

    private fun model(required: Boolean): Pair<CompleteDeclarationCapture, List<RelationshipSchemaSelection>> {
        val indexes = if (required) listOf(
            IndexDeclaration("Child", listOf(IndexFieldDeclaration("db_link", false))),
            IndexDeclaration("Child", listOf(IndexFieldDeclaration("db_link", false), IndexFieldDeclaration("code", true)))
        ) else emptyList()
        val types = listOf(
            TypeDeclaration("Base", false, emptyList(), NATURAL, endpoints = listOf(
                endpoint("Base", if (required) _1 else _0_1))),
            TypeDeclaration("Child", false, listOf("Base"), NATURAL, indexes = indexes,
                endpoints = if (required) emptyList() else listOf(endpoint("Child", _0_n))),
            TypeDeclaration("Target", false, emptyList(), NATURAL)
        )
        val addresses = if (required) mapOf(firstIndex to inherited, secondIndex to inherited) else emptyMap()
        val capture = candidateCapture(types, addresses)
        val selections = if (required) listOf(RelationshipSchemaSelection(
            DeclarationPropertyId("Base", "link"), inherited, setOf(firstIndex, secondIndex))) else listOf(
            RelationshipSchemaSelection(DeclarationPropertyId("Base", "link"), inherited),
            RelationshipSchemaSelection(DeclarationPropertyId("Child", "link"), overridden))
        return capture to selections
    }

    private fun endpoint(owner: String, cardinality: AssociationEndCardinality) =
        EndpointDeclaration(DeclarationPropertyId(owner, "link"), "db_link", null, "Target", null, null,
            cardinality, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)

    private fun DatabaseSessionEmbedded.view(capture: CompleteDeclarationCapture,
                                             selections: List<RelationshipSchemaSelection>) =
        YouTrackDbBoundRelationshipView.prepare(this, capture, selections)

    private fun store(block: YouTrackDBImpl.() -> Unit) =
        RelationshipCandidateStore(folder.newFolder(), DISK).open { block() }

    @Test fun requiredInheritedSingletonReplacesWithOnePhysicalHelperAndSurvivesReopen() {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        val (capture, selections) = model(required = true)
        val (sourceId, oldId, newId) = store.open {
            candidateWrite {
                candidateClass("Base", 1)
                candidateClass("Child", 2, "Base")
                candidateClass("Target", 3)
                schema.getClass("Child").createProperty("db_link_targetEntityId", LINKBAG, schema.getClass("Target"))
                YouTrackDbRelationshipSchemaPreparation(capture, selections).prepareNewStore(this)
            }
            candidateWrite {
                val view = view(capture, selections)
                val source = candidateVertex("Child", 1, "source")
                val old = candidateVertex("Target", 2, "old")
                candidateVertex("Target", 3, "new")
                val receipt = YouTrackDbRelationshipWriter(this).apply(
                    YouTrackDbRelationshipEditPlan.set(view, source, inherited, old))
                assertTrue(receipt.removals.isEmpty())
                val edge = receipt.additions.single()
                assertEquals(source.identity to old.identity, edge.source.identity to edge.target.identity)
                assertEquals(edge.rid, view.outgoing(source, inherited).single().rid)
                assertTrue(receipt.parentChanges.isEmpty())
            }
            candidateRead {
                listOf(candidateRow("Child", "source"), candidateRow("Target", "old"),
                    candidateRow("Target", "new")).map { it.identity }
            }
        }
        val original = CandidateEdge("Base__db_link_link", sourceId, oldId, "db_link_targetEntityId")
        val replaced = original.copy(target = newId)
        store.open(create = false) {
            candidateRead { assertCandidateGraph(capture, selections, original) }
            candidateWrite {
                val source = candidateRow("Child", "source")
                val old = candidateRow("Target", "old")
                val newer = candidateRow("Target", "new")
                val view = view(capture, selections)
                val before = view.stamp()
                val writer = YouTrackDbRelationshipWriter(this)
                assertContains(assertFailsWith<IllegalStateException> {
                    writer.apply(YouTrackDbRelationshipEditPlan.set(view, source, inherited, source))
                }.message.orEmpty(), "CONFLICT")
                assertFailsWith<IllegalArgumentException> { YouTrackDbRelationshipEditPlan.set(view, source, inherited, null) }
                assertFailsWith<IllegalArgumentException> { YouTrackDbRelationshipEditPlan.clear(view, source, inherited) }
                val noop = writer.apply(YouTrackDbRelationshipEditPlan.set(view, source, inherited, old))
                assertTrue(noop.removals.isEmpty())
                assertTrue(noop.additions.isEmpty())
                assertEquals(before, view.stamp())
                val stale = YouTrackDbRelationshipEditPlan.set(view, source, inherited, newer)
                source.setProperty("touch", true)
                assertFailsWith<IllegalStateException> { writer.apply(stale) }
                assertEquals(listOf(oldId), view.targets(source, inherited).map { it.asOId() })
            }
            candidateRead { assertCandidateGraph(capture, selections, original) }
            for (commit in listOf(false, true)) {
                candidateWrite(commit) {
                    val source = candidateRow("Child", "source")
                    val newer = candidateRow("Target", "new")
                    val view = view(capture, selections)
                    val plan = YouTrackDbRelationshipEditPlan.set(view, source, inherited, newer)
                    val writer = YouTrackDbRelationshipWriter(this)
                    val receipt = writer.apply(plan)
                    assertEquals(listOf(oldId), receipt.removals.map { it.target.identity })
                    assertEquals(listOf(newId), receipt.additions.map { it.target.identity })
                    assertFailsWith<IllegalStateException> { writer.apply(plan) }
                    assertEquals(listOf(newId), view.targets(source, inherited).map { it.asOId() })
                    assertEquals(listOf(sourceId), view.sources(newer, inherited, "Child").map { it.asOId() })
                }
                candidateRead { assertCandidateGraph(capture, selections, if (commit) replaced else original) }
            }
        }
        store.open(create = false) {
            candidateRead {
                assertCandidateGraph(capture, selections, replaced)
                val view = view(capture, selections)
                assertEquals(listOf(newId), view.targets(candidateRow("Child", "source"), inherited).map { it.asOId() })
                assertEquals(listOf(sourceId), view.sources(candidateRow("Target", "new"), inherited, "Child").map { it.asOId() })
                assertTrue(view.sources(candidateRow("Target", "old"), inherited, "Child").isEmpty())
            }
        }
    }

    @Test fun sameSpellingChildOverrideIsIndependentAndOptionalLinksCanBeRemovedAndCleared() = store {
        val (capture, selections) = model(required = false)
        candidateWrite {
            candidateSetup(capture, selections)
            candidateVertex("Child", 1, "source")
            candidateVertex("Target", 2, "first")
            candidateVertex("Target", 3, "second")
        }
        val (sourceId, firstId, secondId) = candidateRead {
            listOf(candidateRow("Child", "source"), candidateRow("Target", "first"),
                candidateRow("Target", "second")).map { it.identity }
        }
        candidateWrite {
            val source = candidateRow("Child", "source")
            val first = candidateRow("Target", "first")
            val second = candidateRow("Target", "second")
            val view = view(capture, selections)
            val writer = YouTrackDbRelationshipWriter(this)
            writer.apply(YouTrackDbRelationshipEditPlan.set(view, source, inherited, first))
            writer.apply(YouTrackDbRelationshipEditPlan.add(view, source, overridden, second))
        }
        candidateRead {
            assertCandidateGraph(capture, selections,
                CandidateEdge("Base__db_link_link", sourceId, firstId),
                CandidateEdge("Child__db_link_link", sourceId, secondId))
            val view = view(capture, selections)
            val source = candidateRow("Child", "source")
            assertEquals(listOf(firstId), view.targets(source, inherited).map { it.asOId() })
            assertEquals(listOf(secondId), view.targets(source, overridden).map { it.asOId() })
            assertEquals(listOf(sourceId), view.sources(candidateRow("Target", "first"), inherited, "Child").map { it.asOId() })
            assertEquals(listOf(sourceId), view.sources(candidateRow("Target", "second"), overridden, "Child").map { it.asOId() })
        }
        candidateWrite {
            val source = candidateRow("Child", "source")
            val second = candidateRow("Target", "second")
            val view = view(capture, selections)
            val writer = YouTrackDbRelationshipWriter(this)
            val absent = writer.apply(YouTrackDbRelationshipEditPlan.remove(view, source, overridden,
                candidateRow("Target", "first")))
            assertTrue(absent.removals.isEmpty())
            assertTrue(absent.additions.isEmpty())
            writer.apply(YouTrackDbRelationshipEditPlan.add(view, source, overridden,
                candidateRow("Target", "first")))
            val removed = writer.apply(YouTrackDbRelationshipEditPlan.remove(view, source, overridden, second))
            assertEquals(listOf(secondId), removed.removals.map { it.target.identity })
        }
        candidateRead { assertCandidateGraph(capture, selections,
            CandidateEdge("Base__db_link_link", sourceId, firstId),
            CandidateEdge("Child__db_link_link", sourceId, firstId)) }
        candidateWrite {
            val source = candidateRow("Child", "source")
            val view = view(capture, selections)
            val writer = YouTrackDbRelationshipWriter(this)
            val cleared = writer.apply(YouTrackDbRelationshipEditPlan.clear(view, source, overridden))
            assertEquals(listOf(firstId), cleared.removals.map { it.target.identity })
            val unset = writer.apply(YouTrackDbRelationshipEditPlan.set(view, source, inherited, null))
            assertEquals(listOf(firstId), unset.removals.map { it.target.identity })
        }
        candidateRead { assertCandidateGraph(capture, selections) }
    }
}
