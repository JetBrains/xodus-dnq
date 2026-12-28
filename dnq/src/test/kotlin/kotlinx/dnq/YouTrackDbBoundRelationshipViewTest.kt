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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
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

class YouTrackDbBoundRelationshipViewTest {
    @Rule @JvmField val folder = TemporaryFolder()
    private val property = DeclarationPropertyId("Base", "peers")
    private val slot = LinkSlotId("Base", "peers")
    private val address = IndexFieldAddress("Child", 0, 0)
    private val selection = RelationshipSchemaSelection(property, slot)
    private val capture = candidateCapture(listOf(
        TypeDeclaration("Base", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(property, "peer", null, "Target", null, null, _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Child", false, listOf("Base"), NATURAL, indexes = listOf(
            IndexDeclaration("Child", listOf(IndexFieldDeclaration("peer", false))))),
        TypeDeclaration("Target", false, emptyList(), NATURAL),
        TypeDeclaration("SubTarget", false, listOf("Target"), NATURAL)
    ), mapOf(address to slot))

    private fun fixture(block: YouTrackDBImpl.() -> Unit) = RelationshipCandidateStore(folder.newFolder()).open {
        candidateWrite {
            candidateClass("Base", 1)
            candidateClass("Child", 2, "Base")
            candidateClass("Target", 4)
            candidateClass("SubTarget", 3, "Target")
            YouTrackDbRelationshipSchemaPreparation(capture, listOf(selection)).prepareNewStore(this)
            val source = candidateVertex("Child", 7, "source")
            val target = candidateVertex("Target", 5, "target")
            source.addEdge(target, EDGE)
            candidateVertex("Child", 8, "empty")
        }
        block()
    }

    private fun DatabaseSessionEmbedded.view(work: RelationshipWork? = null) =
        YouTrackDbBoundRelationshipView.prepare(this, capture, listOf(selection), setOf(address), work = work)

    @Test fun wideRowBagLookupUsesExactNamesAndRejectsNonBags() = fixture {
        candidateWrite(commit = false) {
            val source = candidateRow("Child", "source")
            repeat(128) { source.setProperty("padding$it", it) }
            source.setPropertyInternal("nullProbe", null)
            assertNull(source.bag("nullProbe"))
            assertNull(source.bag("missing"))
            assertNull(source.bag("OUT_$EDGE"))
            val bag = assertNotNull(source.bag("out_$EDGE"))
            assertEquals(candidateRow("Target", "target").identity, bag.iterator().asSequence().single().secondaryRid())
            assertFailsWith<IllegalStateException> { source.bag("padding127") }
        }
    }

    @Test fun activeOverlayIncludesTemporaryRecordsAndTracksAddDeleteAndRollback() = fixture {
        val old = candidateWrite(commit = false) {
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val base = candidateVertex("Base", 4)
            base.addEdge(target, EDGE)
            val view = view()
            assertEquals(listOf(4L), view.sources(target, slot, "Base", capture).map { it.localId })
            assertEquals(listOf(7L), view.sources(target, slot, "Child", capture).map { it.localId })
            val first = candidateVertex("SubTarget", 12)
            val second = candidateVertex("Target", 1)
            val temporary = source.addEdge(first, EDGE)
            source.addEdge(second, EDGE)
            assertEquals(listOf("3-12", "4-1", "4-5"), view.targets(source, slot).map { it.toString() })
            assertEquals(listOf(source.identity), view.sources(first, slot, "Child", capture).map { it.asOId() })
            for (limit in 0..4) assertEquals(minOf(3, limit), view.countUpTo(source, slot, limit))
            assertFailsWith<IllegalArgumentException> { view.countUpTo(source, slot, -1) }
            temporary.delete()
            assertEquals(listOf(1L, 5L), view.targets(source, slot).map { it.localId })
            val persisted = view.outgoing(source, slot).single { it.rid.isPersistent }
            activeTransaction.loadEdge(persisted.rid).delete()
            assertEquals(listOf(second.identity), view.targets(source, slot).map { it.asOId() })
            assertEquals(emptyList(), view.sources(target, slot, "Child", capture))
            view
        }
        candidateRead {
            assertFailsWith<IllegalStateException> { old.stamp() }
            val fresh = view()
            assertEquals(listOf(5L), fresh.targets(candidateRow("Child", "source"), slot).map { it.localId })
            activeTransaction.rollback()
            beginReadOnly()
            assertFailsWith<IllegalStateException> { fresh.stamp() }
        }
    }

    @Test fun repeatedEdgesAndDirtyChangesAreNotLost() = fixture {
        candidateWrite(false) {
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val view = view()
            val repeated = source.addEdge(target, EDGE)
            assertEquals(listOf(5L, 5L), view.targets(source, slot).map { it.localId })
            source.setProperty("marker", "dirty")
            val plan = YouTrackDbRelationshipEditPlan.clear(view, source, slot)
            source.setProperty("marker", "dirtier")
            assertFailsWith<IllegalStateException> { plan.claim(this) }
            repeated.delete()
            assertEquals(listOf(5L), view.targets(source, slot).map { it.localId })
            assertEquals(listOf(7L), view.sources(target, slot, "Child", capture).map { it.localId })
        }
    }

    @Test fun nativeScopeMustAccountForEachCapturedIndexOccurrence() = fixture {
        candidateRead {
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbBoundRelationshipView.prepare(this, capture, listOf(selection))
            }
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbBoundRelationshipView.prepare(this, capture.copy(indexLinkSlots = emptyMap()),
                    listOf(selection), setOf(address))
            }
        }
    }

    @Test fun preparedReadsStayLocalAcrossMutationsAtFixedDegree() = fixture {
        for (amount in listOf(8, 120)) {
            candidateWrite {
                repeat(amount) { i -> candidateVertex("Base", amount + i.toLong()).addEdge(candidateVertex("Target", 500L + amount + i), EDGE) }
            }
            candidateWrite(false) {
                val source = candidateRow("Child", "source")
                val target = candidateRow("Target", "target")
                val empty = candidateRow("Child", "empty")
                val work = RelationshipWork()
                val view = view(work)
                assertEquals(0L, work.bagPairs, "Preparing bindings must not walk native BAGs")
                repeat(3) { step ->
                    empty.setProperty("step", step)
                    assertEquals(listOf(target.identity), view.targets(source, slot).map { it.asOId() })
                    assertEquals(listOf(source.identity), view.sources(target, slot, "Child", capture).map { it.asOId() })
                    assertTrue(view.targets(empty, slot).isEmpty())
                }
                assertTrue(work.bagPairs in 6L..12L, "Fixed-degree reads consumed ${work.bagPairs} BAG pairs with $amount unrelated edges")
            }
        }
    }

    private companion object {
        const val EDGE = "Base__peer_link"
    }
}
