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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ExtentOpens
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
    private val selection = RelationshipSchemaSelection(property, slot, setOf(address))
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
            schema.getClass("Child").createProperty(HELPER, LINKBAG, schema.getClass("Target"))
            YouTrackDbRelationshipSchemaPreparation(capture, listOf(selection)).prepareNewStore(this)
            val source = candidateVertex("Child", 7, "source")
            val target = candidateVertex("Target", 5, "target")
            source.addEdge(target, EDGE)
            source.setProperty(HELPER, LinkBag(this).apply { add(target.identity) })
            candidateVertex("Child", 8, "empty")
        }
        block()
    }

    private fun DatabaseSessionEmbedded.view() = YouTrackDbBoundRelationshipView.prepare(this, capture, listOf(selection))

    @Test fun activeOverlayIncludesTemporaryRecordsAndTracksAddDeleteAndRollback() = fixture {
        val old = candidateWrite(commit = false) {
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val base = candidateVertex("Base", 4)
            base.addEdge(target, EDGE)
            val view = view()
            assertEquals(listOf(4L), view.sources(target, slot, "Base").map { it.localId })
            assertEquals(listOf(7L), view.sources(target, slot, "Child").map { it.localId })
            val first = candidateVertex("SubTarget", 12)
            val second = candidateVertex("Target", 1)
            val helper = source.raw(HELPER)
            val temporary = source.addEdge(first, EDGE)
            helper.add(first.identity)
            source.addEdge(second, EDGE)
            helper.add(second.identity)
            assertEquals(listOf("3-12", "4-1", "4-5"), view.targets(source, slot).map { it.toString() })
            assertEquals(listOf(source.identity), view.sources(first, slot, "Child").map { it.asOId() })
            for (limit in 0..4) assertEquals(minOf(3, limit), view.countUpTo(source, slot, limit))
            assertFailsWith<IllegalArgumentException> { view.countUpTo(source, slot, -1) }
            temporary.delete()
            assertTrue(helper.remove(first.identity))
            assertEquals(listOf(1L, 5L), view.targets(source, slot).map { it.localId })
            val persisted = view.outgoing(source, slot).single { it.rid.isPersistent }
            activeTransaction.loadEdge(persisted.rid).delete()
            assertTrue(helper.remove(target.identity))
            assertEquals(listOf(second.identity), view.targets(source, slot).map { it.asOId() })
            assertEquals(emptyList(), view.sources(target, slot, "Child"))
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

    @Test fun unlistedCommittedEdgeIsNotAnEmptyLinkInEitherDirection() = fixture {
        candidateWrite {
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val edge = source.raw(OUT).iterator().asSequence().single().primaryRid()
            assertTrue(source.raw(OUT).remove(edge))
            assertTrue(target.raw(IN).remove(edge))
            assertTrue(source.raw(HELPER).remove(target.identity))
        }
        candidateRead {
            val view = view()
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val idle = candidateRow("Child", "empty")
            assertEquals(emptyList(), view.targets(idle, slot))
            assertEquals(0, view.countUpTo(source, slot, 1)) // Not a full read.
            assertContains(assertFailsWith<IllegalStateException> { view.targets(source, slot) }.message.orEmpty(), OUT)
            assertContains(assertFailsWith<IllegalStateException> { view.sources(target, slot, "Child") }.message.orEmpty(), IN)
            assertFailsWith<IllegalStateException> { YouTrackDbRelationshipEditPlan.clear(view, source, slot) }
        }
    }

    @Test fun pendingEdgeIsStillVisibleWhenBothBagsOmitItBeforeOrAfterPreparation() = fixture {
        for (prepareFirst in listOf(false, true)) candidateWrite(false) {
            val source = candidateRow("Child", "empty")
            val prepared = if (prepareFirst) view() else null
            val target = candidateVertex("Target", 16)
            val rid = source.addEdge(target, EDGE).identity
            assertFalse(rid.isPersistent)
            assertTrue(source.raw(OUT).remove(rid))
            assertTrue(target.raw(IN).remove(rid))
            val view = prepared ?: view()
            val before = activeTransaction.mutationVersion
            assertContains(assertFailsWith<IllegalStateException> { view.targets(source, slot) }.message.orEmpty(), OUT)
            assertContains(assertFailsWith<IllegalStateException> { view.sources(target, slot, "Child") }.message.orEmpty(), IN)
            assertContains(assertFailsWith<IllegalStateException> {
                YouTrackDbRelationshipEditPlan.clear(view, source, slot)
            }.message.orEmpty(), OUT)
            assertEquals(before, activeTransaction.mutationVersion)
        }
    }

    @Test fun wrongEdgeAndOppositeIdsAreRejectedSeparatelyOnEachSide() = fixture {
        for (incoming in listOf(false, true)) for (wrongEdge in listOf(false, true)) candidateWrite(false) {
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val other = candidateVertex("Base", 6)
            val otherTarget = candidateVertex("Target", 10)
            val otherEdge = other.addEdge(otherTarget, EDGE)
            val view = view()
            val field = if (incoming) IN else OUT
            val owner = if (incoming) target else source
            val pair = owner.raw(field).iterator().asSequence().single()
            val edge = if (wrongEdge) otherEdge.identity else pair.primaryRid()
            val opposite = if (wrongEdge) pair.secondaryRid() else if (incoming) other.identity else otherTarget.identity
            owner.setPropertyInternal(field, LinkBag(this).apply { add(edge, opposite) })
            assertContains(assertFailsWith<IllegalStateException> { view.targets(source, slot) }.message.orEmpty(), field)
            assertContains(assertFailsWith<IllegalStateException> { view.sources(target, slot, "Child") }.message.orEmpty(), field)
        }
    }

    @Test fun requiredHelperMultiplicityAndRepeatedDirtyChangesAreNotLost() = fixture {
        candidateWrite(false) {
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val view = view()
            source.addEdge(target, EDGE)
            assertContains(assertFailsWith<IllegalStateException> { view.targets(source, slot) }.message.orEmpty(), HELPER)
            source.raw(HELPER).add(target.identity)
            assertEquals(listOf(5L, 5L), view.targets(source, slot).map { it.localId })
            source.setProperty("marker", "dirty")
            val plan = YouTrackDbRelationshipEditPlan.clear(view, source, slot)
            source.setProperty("marker", "dirtier")
            assertFailsWith<IllegalStateException> { plan.claim(this) }
            assertTrue(source.raw(HELPER).remove(target.identity))
            assertFailsWith<IllegalStateException> { view.sources(target, slot, "Child") }
            val omitted = listOf(selection.copy(requiredHelpers = emptySet()))
            assertFailsWith<IllegalArgumentException> { YouTrackDbBoundRelationshipView.prepare(this, capture, omitted) }
            assertContains(assertFailsWith<IllegalStateException> {
                YouTrackDbBoundRelationshipView.prepare(this, capture, omitted, setOf(address))
            }.message.orEmpty(), HELPER)
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbBoundRelationshipView.prepare(this, capture.copy(indexLinkSlots = emptyMap()), omitted)
            }
        }
    }

    @Test fun explicitNativeScopeCannotSilentlyIgnoreUndeclaredHelperMembers() {
        val native = listOf(selection.copy(requiredHelpers = emptySet()))
        RelationshipCandidateStore(folder.newFolder()).open {
            candidateWrite { candidateSetup(capture, native) }
            candidateWrite(false) {
                val source = candidateVertex("Child", 1)
                val target = candidateVertex("Target", 2)
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, native, setOf(address))
                val plan = YouTrackDbRelationshipEditPlan.add(view, source, slot, target)
                assertTrue(plan.additions.single().binding.requiredHelpers.isEmpty())
                source.setProperty(HELPER, LinkBag(this).apply { add(target.identity) })
                assertContains(assertFailsWith<IllegalStateException> {
                    YouTrackDbRelationshipEditPlan.add(view, source, slot, target)
                }.message.orEmpty(), "Occupied helper")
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
                val opened = ExtentOpens()
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, listOf(selection), extentOpens = opened)
                val extents = schema.getClass(EDGE).collectionIds.toList()
                assertEquals(extents, opened.ids)
                val baseline = stats.loadedRecords
                repeat(3) { step ->
                    empty.setProperty("step", step)
                    assertEquals(listOf(target.identity), view.targets(source, slot).map { it.asOId() })
                    assertEquals(listOf(source.identity), view.sources(target, slot, "Child").map { it.asOId() })
                    assertTrue(view.targets(empty, slot).isEmpty())
                }
                assertEquals(extents, opened.ids, "Repeated reads reopened the prepared edge class")
                assertEquals(baseline, stats.loadedRecords, "Unexpected additional storage loads after preparation")
            }
        }
    }

    private fun VertexEntityImpl.raw(field: String) = assertIs<LinkBag>(rawEntries.single { it.key == field }.value.value)

    private companion object {
        const val EDGE = "Base__peer_link"
        const val OUT = "out_Base__peer_link"
        const val IN = "in_Base__peer_link"
        const val HELPER = "peer_targetEntityId"
    }
}
