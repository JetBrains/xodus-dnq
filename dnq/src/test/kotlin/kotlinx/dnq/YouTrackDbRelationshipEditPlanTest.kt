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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType.*
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipEditPlanTest {
    @Rule @JvmField val folder = TemporaryFolder()

    @Test
    fun addRemoveClearAndNoopRetainTheExactPersistedGraphAndVersion() = store {
        val capture = model(_0_n)
        val selections = listOf(selection("Source", "links"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val source = candidateVertex("Source", 1, "source")
            val first = candidateVertex("Target", 1, "first")
            candidateVertex("Target", 2, "second")
            source.addEdge(first, "Source__links_link").setProperty("marker", "edge-one")
        }
        candidateWrite {
            val source = candidateRow("Source", "source")
            val first = candidateRow("Target", "first")
            val second = candidateRow("Target", "second")
            val edge = candidateRecord("Source__links_link", "edge-one")
            val view = view(capture, selections)
            val version = view.stamp()
            val add = YouTrackDbRelationshipEditPlan.add(view, source, LinkSlotId("Source", "links"), second)
            assertTrue(add.removals.isEmpty())
            assertEquals(listOf(Triple(source.identity, second.identity, "Source__links_link")), add.additions.map {
                Triple(it.source.identity, it.target.identity, it.binding.expected.label)
            })
            assertTrue(add.parentChanges.isEmpty())
            assertEquals(version, view.stamp())
            assertEquals(listOf(edge.identity to first.identity), outgoing(source, "out_Source__links_link"))
            assertEquals(emptyList(), outgoing(second, "in_Source__links_link"))

            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.add(view, source, LinkSlotId("Source", "links"), first)
            }
            assertEquals(version, view.stamp())
            val absent = YouTrackDbRelationshipEditPlan.remove(view, source, LinkSlotId("Source", "links"), second)
            assertTrue(absent.removals.isEmpty())
            assertTrue(absent.additions.isEmpty())
            val remove = YouTrackDbRelationshipEditPlan.remove(view, source, LinkSlotId("Source", "links"), first)
            assertEquals(listOf(Triple(edge.identity, source.identity, first.identity)), remove.removals.map {
                Triple(it.rid, it.source.identity, it.target.identity)
            })
            assertTrue(remove.additions.isEmpty())
            val clear = YouTrackDbRelationshipEditPlan.clear(view, source, LinkSlotId("Source", "links"))
            assertEquals(listOf(edge.identity), clear.removals.map { it.rid })
            assertEquals(version, view.stamp())
            assertEquals(listOf(edge.identity to first.identity), outgoing(source, "out_Source__links_link"))
            absent.claim(this)
            assertFailsWith<IllegalStateException> { absent.claim(this) }
        }
    }

    @Test
    fun singletonSetReplacesItsOldEdgeWithoutChangingNativeStorage() = store {
        val capture = model(_0_1)
        val selections = listOf(selection("Source", "links"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val source = candidateVertex("Source", 1, "source")
            val first = candidateVertex("Target", 1, "first")
            candidateVertex("Target", 2, "second")
            source.addEdge(first, "Source__links_link").setProperty("marker", "edge-one")
        }
        candidateWrite {
            val source = candidateRow("Source", "source")
            val first = candidateRow("Target", "first")
            val second = candidateRow("Target", "second")
            val edge = candidateRecord("Source__links_link", "edge-one")
            val view = view(capture, selections)
            val version = view.stamp()
            val same = YouTrackDbRelationshipEditPlan.set(view, source, LinkSlotId("Source", "links"), first)
            assertTrue(same.removals.isEmpty())
            assertTrue(same.additions.isEmpty())
            val replace = YouTrackDbRelationshipEditPlan.set(view, source, LinkSlotId("Source", "links"), second)
            assertEquals(listOf(edge.identity), replace.removals.map { it.rid })
            assertEquals(listOf(source.identity to second.identity), replace.additions.map { it.source.identity to it.target.identity })
            val unset = YouTrackDbRelationshipEditPlan.set(view, source, LinkSlotId("Source", "links"), null)
            assertEquals(listOf(edge.identity), unset.removals.map { it.rid })
            assertTrue(unset.additions.isEmpty())
            assertEquals(version, view.stamp())
            assertEquals(listOf(edge.identity to first.identity), outgoing(source, "out_Source__links_link"))
            assertEquals(listOf(edge.identity to source.identity), outgoing(first, "in_Source__links_link"))
            assertEquals(emptyList(), outgoing(second, "in_Source__links_link"))
        }
    }

    @Test
    fun finalCardinalityRejectsRemovalAndMaximumRejectsAddition() = store {
        val capture = model(_1)
        val selections = listOf(selection("Source", "links"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val source = candidateVertex("Source", 1, "source")
            val first = candidateVertex("Target", 1, "first")
            candidateVertex("Target", 2, "second")
            source.addEdge(first, "Source__links_link").setProperty("marker", "edge-one")
        }
        candidateWrite {
            val source = candidateRow("Source", "source")
            val first = candidateRow("Target", "first")
            val second = candidateRow("Target", "second")
            val view = view(capture, selections)
            val version = view.stamp()
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.clear(view, source, LinkSlotId("Source", "links"))
            }
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.remove(view, source, LinkSlotId("Source", "links"), first)
            }
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.set(view, source, LinkSlotId("Source", "links"), null)
            }
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.add(view, source, LinkSlotId("Source", "links"), second)
            }
            assertEquals(version, view.stamp())
            assertEquals(listOf(candidateRecord("Source__links_link", "edge-one").identity to first.identity),
                outgoing(source, "out_Source__links_link"))
        }
    }

    @Test
    fun plansBecomeStaleAfterAnUnrelatedWriteAndCannotBeClaimedFromAnotherTransaction() = store {
        val capture = model(_0_n)
        val selections = listOf(selection("Source", "links"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            candidateVertex("Source", 1, "source")
            candidateVertex("Target", 1, "first")
        }
        candidateWrite {
            val source = candidateRow("Source", "source")
            val first = candidateRow("Target", "first")
            val view = view(capture, selections)
            val version = view.stamp()
            val plan = YouTrackDbRelationshipEditPlan.add(view, source, LinkSlotId("Source", "links"), first)
            assertEquals(version, view.stamp())
            source.setProperty("marker", "changed")
            assertNotEquals(version, view.stamp())
            assertFailsWith<IllegalStateException> { plan.claim(this) }
            assertEquals(emptyList(), outgoing(source, "out_Source__links_link"))
        }
        lateinit var old: YouTrackDbRelationshipEditPlan
        candidateWrite {
            val view = view(capture, selections)
            old = YouTrackDbRelationshipEditPlan.clear(view, candidateRow("Source", "changed"), LinkSlotId("Source", "links"))
        }
        candidateWrite { assertFailsWith<IllegalStateException> { old.claim(this) } }
    }

    @Test
    fun reciprocalSingletonSetDisplacesBothPartnersAndPairsEachPhysicalEdge() = store {
        val capture = reciprocalModel()
        val selections = listOf(selection("Owner", "link"), selection("Target", "back"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val first = candidateVertex("Owner", 1, "first")
            val other = candidateVertex("Owner", 2, "other")
            val old = candidateVertex("Target", 1, "old")
            val replacement = candidateVertex("Target", 2, "replacement")
            first.addEdge(old, "Owner__link_link").setProperty("marker", "first-old")
            old.addEdge(first, "Target__back_link").setProperty("marker", "old-first")
            other.addEdge(replacement, "Owner__link_link").setProperty("marker", "other-replacement")
            replacement.addEdge(other, "Target__back_link").setProperty("marker", "replacement-other")
        }
        candidateWrite {
            val first = candidateRow("Owner", "first")
            val other = candidateRow("Owner", "other")
            val old = candidateRow("Target", "old")
            val replacement = candidateRow("Target", "replacement")
            val oldIds = setOf("first-old", "old-first", "other-replacement", "replacement-other")
                .map { marker ->
                    val label = if (marker == "first-old" || marker == "other-replacement")
                        "Owner__link_link" else "Target__back_link"
                    candidateRecord(label, marker).identity
                }.toSet()
            val view = view(capture, selections)
            val version = view.stamp()
            val plan = YouTrackDbRelationshipEditPlan.set(view, first, LinkSlotId("Owner", "link"), replacement)
            assertEquals(oldIds, plan.removals.map { it.rid }.toSet())
            assertEquals(4, plan.removals.size)
            assertEquals(setOf(Triple(first.identity, replacement.identity, "Owner__link_link"),
                Triple(replacement.identity, first.identity, "Target__back_link")), plan.additions.map {
                Triple(it.source.identity, it.target.identity, it.binding.expected.label)
            }.toSet())
            assertTrue(plan.parentChanges.isEmpty())
            assertEquals(version, view.stamp())
            assertEquals(listOf(candidateRecord("Owner__link_link", "first-old").identity to old.identity),
                outgoing(first, "out_Owner__link_link"))
            assertEquals(listOf(candidateRecord("Owner__link_link", "other-replacement").identity to replacement.identity),
                outgoing(other, "out_Owner__link_link"))
        }
    }

    @Test
    fun reciprocalReplacementCannotDisplaceAnOwnerWithARequiredLink() = store {
        val capture = reciprocalModel(ownerBounds = _1)
        val ownerSlot = LinkSlotId("Owner", "link")
        val backSlot = LinkSlotId("Target", "back")
        val selections = listOf(selection("Owner", "link"), selection("Target", "back"))
        candidateWrite {
            candidateSetup(capture, selections)
            val first = candidateVertex("Owner", 1, "first")
            val displaced = candidateVertex("Owner", 2, "displaced")
            val old = candidateVertex("Target", 1, "old")
            val replacement = candidateVertex("Target", 2, "replacement")
            first.addEdge(old, "Owner__link_link")
            old.addEdge(first, "Target__back_link")
            displaced.addEdge(replacement, "Owner__link_link")
            replacement.addEdge(displaced, "Target__back_link")
        }
        candidateWrite {
            val first = candidateRow("Owner", "first")
            val displaced = candidateRow("Owner", "displaced")
            val old = candidateRow("Target", "old")
            val replacement = candidateRow("Target", "replacement")
            val view = view(capture, selections)
            val before = view.stamp()

            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipWriter(this).apply(
                    YouTrackDbRelationshipEditPlan.set(view, first, ownerSlot, replacement))
            }

            assertEquals(before, view.stamp())
            assertEquals(listOf(old.identity), view.targets(first, ownerSlot).map { it.asOId() })
            assertEquals(listOf(replacement.identity), view.targets(displaced, ownerSlot).map { it.asOId() })
            assertEquals(listOf(first.identity), view.targets(old, backSlot).map { it.asOId() })
            assertEquals(listOf(displaced.identity), view.targets(replacement, backSlot).map { it.asOId() })
        }
    }

    @Test
    fun absentReciprocalAndWrongClassNewOperandAreRejectedBeforeAnyWrite() = store {
        val capture = reciprocalModel()
        val selections = listOf(selection("Owner", "link"), selection("Target", "back"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val source = candidateVertex("Owner", 1, "source")
            val target = candidateVertex("Target", 1, "target")
            candidateVertex("Owner", 2, "wrong")
            candidateVertex("Target", 2, "validNew")
            source.addEdge(target, "Owner__link_link").setProperty("marker", "forward")
        }
        candidateWrite {
            val source = candidateRow("Owner", "source")
            val target = candidateRow("Target", "target")
            val wrong = candidateRow("Owner", "wrong")
            val validNew = candidateRow("Target", "validNew")
            val view = view(capture, selections)
            val version = view.stamp()
            assertContains(assertFailsWith<IllegalStateException> {
                YouTrackDbRelationshipEditPlan.set(view, wrong, LinkSlotId("Owner", "link"), source)
            }.message.orEmpty(), "CONFLICT")
            // The forward edge targeted by these operations has no matching logical inverse.
            assertContains(assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.set(view, source, LinkSlotId("Owner", "link"), validNew)
            }.message.orEmpty(), "reciprocal")
            assertContains(assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.remove(view, source, LinkSlotId("Owner", "link"), target)
            }.message.orEmpty(), "reciprocal")
            assertEquals(version, view.stamp())
            assertEquals(listOf(candidateRecord("Owner__link_link", "forward").identity to target.identity),
                outgoing(source, "out_Owner__link_link"))
        }
    }

    @Test
    fun missingOldEdgeAndIncompatibleNewTargetNeverTurnIntoAnImplicitReplacement() = store {
        val capture = model(_0_1)
        val selections = listOf(selection("Source", "links"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            candidateVertex("Source", 1, "source")
            candidateVertex("Source", 2, "wrong")
            candidateVertex("Target", 1, "absent")
        }
        candidateWrite {
            val source = candidateRow("Source", "source")
            val absent = candidateRow("Target", "absent")
            val wrong = candidateRow("Source", "wrong")
            val view = view(capture, selections)
            val version = view.stamp()
            val noOp = YouTrackDbRelationshipEditPlan.remove(view, source, LinkSlotId("Source", "links"), absent)
            assertTrue(noOp.removals.isEmpty())
            assertTrue(noOp.additions.isEmpty())
            assertFailsWith<IllegalStateException> {
                YouTrackDbRelationshipEditPlan.set(view, source, LinkSlotId("Source", "links"), wrong)
            }
            assertEquals(version, view.stamp())
            assertEquals(emptyList(), outgoing(source, "out_Source__links_link"))
        }
    }

    @Test
    fun crossSlotReparentReportsLiteralHintTransitionWithoutTouchingStoredEdges() = store {
        val capture = containmentModel()
        val selections = listOf(selection("Parent", "alpha"), selection("Parent", "beta"),
            selection("Child", "alphaParent"), selection("Child", "betaParent"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val old = candidateVertex("Parent", 1, "old")
            candidateVertex("Parent", 2, "new")
            val child = candidateVertex("Child", 1, "child")
            old.addEdge(child, "Parent__alpha_link").setProperty("marker", "old-child")
            child.addEdge(old, "Child__alphaParent_link").setProperty("marker", "child-old")
            child.setProperty(PARENT_TO_CHILD_FIELD, "alpha")
            child.setProperty(CHILD_TO_PARENT_FIELD, "alphaParent")
        }
        candidateWrite {
            val old = candidateRow("Parent", "old")
            val next = candidateRow("Parent", "new")
            val child = candidateRow("Child", "child")
            val parentEdge = candidateRecord("Parent__alpha_link", "old-child")
            val childEdge = candidateRecord("Child__alphaParent_link", "child-old")
            val view = view(capture, selections)
            val version = view.stamp()
            val plan = YouTrackDbRelationshipEditPlan.add(view, next, LinkSlotId("Parent", "beta"), child)
            assertEquals(setOf(parentEdge.identity, childEdge.identity), plan.removals.map { it.rid }.toSet())
            assertEquals(setOf(Triple(next.identity, child.identity, "Parent__beta_link"),
                Triple(child.identity, next.identity, "Child__betaParent_link")), plan.additions.map {
                Triple(it.source.identity, it.target.identity, it.binding.expected.label)
            }.toSet())
            assertEquals(listOf(ParentChange(child, ParentLinks("alpha", "alphaParent"),
                ParentLinks("beta", "betaParent"))), plan.parentChanges)
            assertEquals(version, view.stamp())
            assertEquals("alpha", child.getProperty<String>(PARENT_TO_CHILD_FIELD))
            assertEquals("alphaParent", child.getProperty<String>(CHILD_TO_PARENT_FIELD))
            assertEquals(listOf(parentEdge.identity to child.identity), outgoing(old, "out_Parent__alpha_link"))
            assertEquals(listOf(childEdge.identity to old.identity), outgoing(child, "out_Child__alphaParent_link"))
            assertEquals(emptyList(), outgoing(next, "out_Parent__beta_link"))
        }
    }

    @Test
    fun contradictoryContainmentHintsRejectReparentWithoutMutatingTheGraph() = store {
        val capture = containmentModel()
        val selections = listOf(selection("Parent", "alpha"), selection("Parent", "beta"),
            selection("Child", "alphaParent"), selection("Child", "betaParent"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val old = candidateVertex("Parent", 1, "old")
            candidateVertex("Parent", 2, "new")
            val child = candidateVertex("Child", 1, "child")
            old.addEdge(child, "Parent__alpha_link").setProperty("marker", "old-child")
            child.addEdge(old, "Child__alphaParent_link").setProperty("marker", "child-old")
            child.setProperty(PARENT_TO_CHILD_FIELD, "beta")
            child.setProperty(CHILD_TO_PARENT_FIELD, "betaParent")
        }
        candidateWrite {
            val old = candidateRow("Parent", "old")
            val next = candidateRow("Parent", "new")
            val child = candidateRow("Child", "child")
            val view = view(capture, selections)
            val version = view.stamp()
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.add(view, next, LinkSlotId("Parent", "beta"), child)
            }
            assertEquals(version, view.stamp())
            assertEquals(listOf(candidateRecord("Parent__alpha_link", "old-child").identity to child.identity),
                outgoing(old, "out_Parent__alpha_link"))
            assertEquals("beta", child.getProperty<String>(PARENT_TO_CHILD_FIELD))
        }
    }

    @Test
    fun populatedContainmentWithoutHintsCannotBeSilentlyReparented() = store {
        val capture = containmentModel()
        val selections = listOf(selection("Parent", "alpha"), selection("Parent", "beta"),
            selection("Child", "alphaParent"), selection("Child", "betaParent"))
        candidateWrite { candidateSetup(capture, selections) }
        candidateWrite {
            val old = candidateVertex("Parent", 1, "old")
            candidateVertex("Parent", 2, "new")
            val child = candidateVertex("Child", 1, "child")
            old.addEdge(child, "Parent__alpha_link").setProperty("marker", "old-child")
            child.addEdge(old, "Child__alphaParent_link").setProperty("marker", "child-old")
        }
        candidateWrite {
            val old = candidateRow("Parent", "old")
            val next = candidateRow("Parent", "new")
            val child = candidateRow("Child", "child")
            val view = view(capture, selections)
            val version = view.stamp()
            assertFailsWith<IllegalArgumentException> {
                YouTrackDbRelationshipEditPlan.add(view, next, LinkSlotId("Parent", "beta"), child)
            }
            assertEquals(version, view.stamp())
            assertEquals(listOf(candidateRecord("Parent__alpha_link", "old-child").identity to child.identity),
                outgoing(old, "out_Parent__alpha_link"))
            assertNull(child.getProperty<String>(PARENT_TO_CHILD_FIELD))
        }
    }

    private fun containmentModel() = candidateCapture(listOf(
        TypeDeclaration("Parent", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId("Parent", "alpha"), "alpha", null, "Child",
                DeclarationPropertyId("Child", "alphaParent"), null, _0_n, ParentEnd, CLEAR, FAIL, NATURAL),
            EndpointDeclaration(DeclarationPropertyId("Parent", "beta"), "beta", null, "Child",
                DeclarationPropertyId("Child", "betaParent"), null, _0_n, ParentEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Child", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId("Child", "alphaParent"), "alphaParent", null, "Parent",
                DeclarationPropertyId("Parent", "alpha"), null, _0_1, ChildEnd, CLEAR, FAIL, NATURAL),
            EndpointDeclaration(DeclarationPropertyId("Child", "betaParent"), "betaParent", null, "Parent",
                DeclarationPropertyId("Parent", "beta"), null, _0_1, ChildEnd, CLEAR, FAIL, NATURAL)))
    ))

    private fun reciprocalModel(ownerBounds: AssociationEndCardinality = _0_1) = candidateCapture(listOf(
        TypeDeclaration("Owner", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId("Owner", "link"), "link", null, "Target",
                DeclarationPropertyId("Target", "back"), null, ownerBounds, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Target", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId("Target", "back"), "back", null, "Owner",
                DeclarationPropertyId("Owner", "link"), null, _0_1, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL)))
    ))

    private fun store(block: com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl.() -> Unit) {
        RelationshipCandidateStore(folder.newFolder()).open { block() }
    }

    private fun DatabaseSessionEmbedded.view(capture: CompleteDeclarationCapture, selections: List<RelationshipSchemaSelection>) =
        YouTrackDbBoundRelationshipView.prepare(this, capture, selections)

    private fun DatabaseSessionEmbedded.outgoing(vertex: VertexEntityImpl, field: String): List<Pair<RID, RID>> =
        vertex.rawEntries.firstOrNull { it.key == field }?.value?.value?.let { stored ->
            (stored as com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag).iterator().asSequence().map {
                it.primaryRid() to it.secondaryRid()
            }.toList()
        } ?: emptyList()

    private fun model(bounds: AssociationEndCardinality): CompleteDeclarationCapture = candidateCapture(listOf(
        TypeDeclaration("Source", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId("Source", "links"), "links", null, "Target", null, null,
                bounds, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Target", false, emptyList(), NATURAL)
    ))

    private fun selection(owner: String, key: String) =
        RelationshipSchemaSelection(DeclarationPropertyId(owner, key), LinkSlotId(owner, key))
}
