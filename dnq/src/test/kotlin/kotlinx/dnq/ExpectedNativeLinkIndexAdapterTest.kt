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

import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import kotlinx.dnq.util.LinkProjectionStatus.*
import kotlinx.dnq.util.LinkStorageRole.*
import kotlinx.dnq.util.NativeLinkIndexResult.Complete
import kotlinx.dnq.util.NativeLinkIndexResult.Rejected
import org.junit.Test
import kotlin.test.assertEquals

class ExpectedNativeLinkIndexAdapterTest {
    private val localSlot = LinkSlotId("S", "back")
    private val peerSlot = LinkSlotId("Base", "peer")
    private val local = use(localSlot, "Z", setOf("S", "Sub"), "S__local_link", LinkSlotId("Z", "forward"))
    private val peer = use(peerSlot, "V", setOf("Base", "S", "Sub"), "Base__local_link")
    private val localStorage = ExpectedLinkStorage("S", "out_S__local_link", OUTGOING, "S__local_link", _0_1)
    private val peerStorage = ExpectedLinkStorage("Base", "out_Base__local_link", OUTGOING, "Base__local_link", _0_1)
    private val localBinding = ExpectedNativeLinkField("S", "out_S__local_link", "S__local_link", "Z")
    private val peerBinding = ExpectedNativeLinkField("Base", "out_Base__local_link", "Base__local_link", "V")
    private val localEdge = ExpectedLinkEdge("E", listOf(local), RESOLVED, listOf(
        ExpectedLinkStorage("S__local_link", "out", EDGE_OUT, "S"),
        ExpectedLinkStorage("S__local_link", "in", EDGE_IN, "Z"),
        localStorage,
        ExpectedLinkStorage("Z", "in_S__local_link", INCOMING, "S__local_link")
    ))
    private val peerEdge = ExpectedLinkEdge("E", listOf(peer), RESOLVED, listOf(peerStorage))
    private val localAddress = IndexFieldAddress("Sub", 3, 1)
    private val peerAddress = IndexFieldAddress("Sub", 3, 0)
    private val batch = linkedMapOf(peerAddress to peerSlot, localAddress to localSlot)

    @Test
    fun linkOnlyUsesSelectedEndAndTypedOutgoingField() {
        val address = IndexFieldAddress("S", 0, 0)
        assertEquals(Complete(mapOf(address to localBinding)), resolve(mapOf(address to localSlot)))
    }

    @Test
    fun mixedOrdersKeepOnlyTheOriginalLinkAddress() {
        for (address in listOf(localAddress, localAddress.copy(fieldPosition = 0))) {
            assertEquals(Complete(mapOf(address to localBinding)), resolve(mapOf(address to localSlot)))
        }
    }

    @Test
    fun inheritedBatchKeepsBothDeclaringClassesAndCollapsesAgreeingVisits() {
        val repeated = localEdge.copy(uses = listOf(local, local.copy(visit = localSlot)))
        assertEquals(Complete(mapOf(peerAddress to peerBinding, localAddress to localBinding)),
            resolve(batch, repeated))
    }

    @Test
    fun inheritedSlotKeepsBothOriginalAddresses() {
        val secondAddress = localAddress.copy(indexPosition = 4)
        assertEquals(Complete(mapOf(localAddress to localBinding, secondAddress to localBinding)),
            resolve(mapOf(localAddress to localSlot, secondAddress to localSlot)))
    }

    @Test
    fun selfLinkUsesOutgoingStorageWhenIncomingHasTheSameOwner() {
        val slot = LinkSlotId("S", "parent")
        val label = "S__parent"
        val self = use(slot, "S", setOf("S"), label)
        val edge = ExpectedLinkEdge("E", listOf(self), RESOLVED, listOf(
            ExpectedLinkStorage(label, "out", EDGE_OUT, "S"),
            ExpectedLinkStorage(label, "in", EDGE_IN, "S"),
            ExpectedLinkStorage("S", "out_S__parent", OUTGOING, label, _0_1),
            ExpectedLinkStorage("S", "in_S__parent", INCOMING, label)
        ))
        val adapter = ExpectedNativeLinkIndexAdapter(ExpectedRelationshipTarget(
            mapOf(label to edge), emptyList(), emptyList(), emptyMap()
        ))
        val address = IndexFieldAddress("S", 0, 0)
        assertEquals(Complete(mapOf(address to ExpectedNativeLinkField("S", "out_S__parent", label, "S"))),
            adapter.resolveExpected(mapOf(address to slot)))
    }

    @Test
    fun rejectsWrongEffectiveSourceAfterValidLink() {
        val inapplicable = localEdge.copy(uses = listOf(local.copy(effectiveSources = setOf("S"))))
        assertEquals(Rejected(localAddress, "Sub is not an effective source for $localSlot"),
            resolve(batch, inapplicable))
    }

    @Test
    fun rejectsStaleSlotEvenWhenItMatchesAVisit() {
        val stale = local.visit
        assertEquals(Rejected(localAddress, "No selected use for $stale"),
            resolve(batch + (localAddress to stale)))
    }

    @Test
    fun rejectsMissingTypedOutgoingStorage() {
        for (edge in listOf(localEdge.copy(storage = localEdge.storage - localStorage),
            localEdge.copy(storage = listOf(localStorage.copy(referent = null))),
            localEdge.copy(status = UNRESOLVED))) {
            assertEquals(Rejected(localAddress, "Missing expected typed outgoing storage for $localSlot"),
                resolve(batch, edge))
        }
    }

    @Test
    fun rejectsConflictingApplicableUses() {
        val disagreement = listOf(local, local.copy(target = "Other"))
        for (edge in listOf(localEdge.copy(uses = disagreement),
            localEdge.copy(uses = disagreement, status = CONFLICT, storage = emptyList()))) {
            assertEquals(Rejected(localAddress, "Conflicting expected outgoing facts for $localSlot"),
                resolve(batch, edge))
        }
    }

    @Test
    fun helperNameCollisionDoesNotHideDistinctNativeFields() {
        val helper = ExpectedLinkStorage("Sub", "local_targetEntityId", INDEX_HELPER, null)
        val fields = batch.mapValues { (_, slot) ->
            ExpectedLinkIndexField(IndexFieldDeclaration("local", false), slot, helper, CONFLICT)
        }
        assertEquals(Complete(mapOf(peerAddress to peerBinding, localAddress to localBinding)),
            resolve(batch, indexFields = fields))
    }

    private fun resolve(
        links: Map<IndexFieldAddress, LinkSlotId>,
        edge: ExpectedLinkEdge = localEdge,
        indexFields: Map<IndexFieldAddress, ExpectedLinkIndexField> = emptyMap()
    ): NativeLinkIndexResult = ExpectedNativeLinkIndexAdapter(ExpectedRelationshipTarget(
        mapOf("S__local_link" to edge, "Base__local_link" to peerEdge), emptyList(), emptyList(), indexFields
    )).resolveExpected(links)

    private fun use(slot: LinkSlotId, target: String, sources: Set<String>, label: String, visit: LinkSlotId = slot) =
        ExpectedLinkUse(visit, SelectedEnd(slot, EndpointDeclaration(
            DeclarationPropertyId(slot.host, slot.key), "local", null, target, null, null,
            _0_1, DirectedAssociationEnd, FAIL, FAIL, NATURAL
        )), null, target, sources, label)
}
