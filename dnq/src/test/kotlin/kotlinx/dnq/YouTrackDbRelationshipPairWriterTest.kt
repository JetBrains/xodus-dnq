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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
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

class YouTrackDbRelationshipPairWriterTest {
    @Rule @JvmField val folder = TemporaryFolder()

    @Test
    fun singletonPairDisplacesBothPartnersButRejectsMissingReciprocalBindingWithoutChangingHelpers() {
        val ownerSlot = LinkSlotId("Owner", "link")
        val backSlot = LinkSlotId("Target", "back")
        val address = IndexFieldAddress("Owner", 0, 0)
        val capture = candidateCapture(listOf(
            TypeDeclaration("Owner", false, emptyList(), NATURAL, indexes = listOf(
                IndexDeclaration("Owner", listOf(IndexFieldDeclaration("link", false)))), endpoints = listOf(
                EndpointDeclaration(DeclarationPropertyId("Owner", "link"), "link", null, "Target",
                    DeclarationPropertyId("Target", "back"), null, _0_1, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration("Target", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(DeclarationPropertyId("Target", "back"), "back", null, "Owner",
                    DeclarationPropertyId("Owner", "link"), null, _0_1, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL)))
        ), mapOf(address to ownerSlot))
        val ownerSelection = RelationshipSchemaSelection(DeclarationPropertyId("Owner", "link"), ownerSlot, setOf(address))
        val selections = listOf(ownerSelection, RelationshipSchemaSelection(DeclarationPropertyId("Target", "back"), backSlot))
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass("Owner", 1)
                candidateClass("Target", 2)
                schema.getClass("Owner").createProperty("link_targetEntityId", LINKBAG, schema.getClass("Target"))
                YouTrackDbRelationshipSchemaPreparation(capture, selections).prepareNewStore(this)
                val first = candidateVertex("Owner", 1, "first")
                val other = candidateVertex("Owner", 2, "other")
                val old = candidateVertex("Target", 1, "old")
                val replacement = candidateVertex("Target", 2, "replacement")
                first.addEdge(old, "Owner__link_link")
                old.addEdge(first, "Target__back_link")
                other.addEdge(replacement, "Owner__link_link")
                replacement.addEdge(other, "Target__back_link")
                first.setProperty("link_targetEntityId", LinkBag(this).apply { add(old.identity) })
                other.setProperty("link_targetEntityId", LinkBag(this).apply { add(replacement.identity) })
            }
        }
        fun DatabaseSessionEmbedded.expectedOld() {
            val first = candidateRow("Owner", "first").identity
            val other = candidateRow("Owner", "other").identity
            val old = candidateRow("Target", "old").identity
            val replacement = candidateRow("Target", "replacement").identity
            assertCandidateGraph(capture, selections,
                CandidateEdge("Owner__link_link", first, old, "link_targetEntityId"),
                CandidateEdge("Target__back_link", old, first),
                CandidateEdge("Owner__link_link", other, replacement, "link_targetEntityId"),
                CandidateEdge("Target__back_link", replacement, other))
        }
        store.open(create = false) {
            candidateRead { expectedOld() }
            candidateWrite {
                val first = candidateRow("Owner", "first")
                val replacement = candidateRow("Target", "replacement")
                val limited = YouTrackDbBoundRelationshipView.prepare(this, capture, listOf(ownerSelection))
                val before = activeTransaction.mutationVersion
                assertContains(assertFailsWith<IllegalStateException> {
                    YouTrackDbRelationshipWriter(this).apply(
                        YouTrackDbRelationshipEditPlan.set(limited, first, ownerSlot, replacement))
                }.message.orEmpty(), "No prepared selection")
                assertEquals(before, activeTransaction.mutationVersion)
            }
            candidateRead { expectedOld() }
            candidateWrite {
                val first = candidateRow("Owner", "first")
                val other = candidateRow("Owner", "other")
                val old = candidateRow("Target", "old")
                val replacement = candidateRow("Target", "replacement")
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, selections)
                val receipt = YouTrackDbRelationshipWriter(this).apply(
                    YouTrackDbRelationshipEditPlan.set(view, first, ownerSlot, replacement))
                assertEquals(setOf(
                    Triple(first.identity, old.identity, "Owner__link_link"),
                    Triple(old.identity, first.identity, "Target__back_link"),
                    Triple(other.identity, replacement.identity, "Owner__link_link"),
                    Triple(replacement.identity, other.identity, "Target__back_link")),
                    receipt.removals.map { Triple(it.source.identity, it.target.identity, it.binding.expected.label) }.toSet())
                assertEquals(4, receipt.removals.size)
                assertEquals(setOf(
                    Triple(first.identity, replacement.identity, "Owner__link_link"),
                    Triple(replacement.identity, first.identity, "Target__back_link")),
                    receipt.additions.map { Triple(it.source.identity, it.target.identity, it.binding.expected.label) }.toSet())
                assertEquals(2, receipt.additions.size)
                assertTrue(receipt.parentChanges.isEmpty())
            }
        }
        store.open(create = false) {
            candidateRead {
                val first = candidateRow("Owner", "first").identity
                val replacement = candidateRow("Target", "replacement").identity
                assertCandidateGraph(capture, selections,
                    CandidateEdge("Owner__link_link", first, replacement, "link_targetEntityId"),
                    CandidateEdge("Target__back_link", replacement, first))
            }
        }
    }

    @Test
    fun crossSlotContainmentReparentAndClearUpdateBothLiteralMetadataFields() {
        val capture = candidateCapture(listOf(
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
        val selections = listOf("Parent" to "alpha", "Parent" to "beta", "Child" to "alphaParent", "Child" to "betaParent")
            .map { (owner, key) -> RelationshipSchemaSelection(DeclarationPropertyId(owner, key), LinkSlotId(owner, key)) }
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateSetup(capture, selections)
                val old = candidateVertex("Parent", 1, "old")
                candidateVertex("Parent", 2, "new")
                val child = candidateVertex("Child", 1, "child")
                old.addEdge(child, "Parent__alpha_link")
                child.addEdge(old, "Child__alphaParent_link")
                child.setProperty("__PARENT_TO_CHILD_LINK_NAME__", "alpha")
                child.setProperty("__CHILD_TO_PARENT_LINK_NAME__", "alphaParent")
            }
        }
        store.open(create = false) {
            candidateRead {
                val old = candidateRow("Parent", "old").identity
                val child = candidateRow("Child", "child")
                assertCandidateGraph(capture, selections,
                    CandidateEdge("Parent__alpha_link", old, child.identity),
                    CandidateEdge("Child__alphaParent_link", child.identity, old))
                assertEquals("alpha", child.getProperty<String>(PARENT_TO_CHILD_FIELD))
                assertEquals("alphaParent", child.getProperty<String>(CHILD_TO_PARENT_FIELD))
            }
            candidateWrite {
                val next = candidateRow("Parent", "new")
                val child = candidateRow("Child", "child")
                val receipt = YouTrackDbRelationshipWriter(this).apply(YouTrackDbRelationshipEditPlan.add(
                    YouTrackDbBoundRelationshipView.prepare(this, capture, selections), next, LinkSlotId("Parent", "beta"), child))
                assertEquals(2, receipt.removals.size)
                assertEquals(setOf("Parent__alpha_link", "Child__alphaParent_link"), receipt.removals.map { it.binding.expected.label }.toSet())
                assertEquals(setOf("Parent__beta_link", "Child__betaParent_link"), receipt.additions.map { it.binding.expected.label }.toSet())
                assertEquals(listOf(ParentChange(child, ParentLinks("alpha", "alphaParent"),
                    ParentLinks("beta", "betaParent"))), receipt.parentChanges)
            }
        }
        store.open(create = false) {
            candidateRead {
                val next = candidateRow("Parent", "new").identity
                val child = candidateRow("Child", "child")
                assertCandidateGraph(capture, selections,
                    CandidateEdge("Parent__beta_link", next, child.identity),
                    CandidateEdge("Child__betaParent_link", child.identity, next))
                assertEquals("beta", child.getProperty<String>("__PARENT_TO_CHILD_LINK_NAME__"))
                assertEquals("betaParent", child.getProperty<String>("__CHILD_TO_PARENT_LINK_NAME__"))
            }
            candidateWrite {
                val child = candidateRow("Child", "child")
                val receipt = YouTrackDbRelationshipWriter(this).apply(YouTrackDbRelationshipEditPlan.clear(
                    YouTrackDbBoundRelationshipView.prepare(this, capture, selections), child, LinkSlotId("Child", "betaParent")))
                assertEquals(2, receipt.removals.size)
                assertTrue(receipt.additions.isEmpty())
                assertEquals(listOf(ParentChange(child, ParentLinks("beta", "betaParent"), null)), receipt.parentChanges)
            }
        }
        store.open(create = false) {
            candidateRead {
                assertCandidateGraph(capture, selections)
                val child = candidateRow("Child", "child")
                assertFalse(child.hasProperty("__PARENT_TO_CHILD_LINK_NAME__"))
                assertFalse(child.hasProperty("__CHILD_TO_PARENT_LINK_NAME__"))
            }
        }
    }
}
