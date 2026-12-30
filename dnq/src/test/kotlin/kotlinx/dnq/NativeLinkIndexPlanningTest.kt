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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.ModelIndexCoverage
import jetbrains.exodus.query.metadata.ModelIndexDefinition
import jetbrains.exodus.query.metadata.ModelIndexField
import jetbrains.exodus.query.metadata.ModelIndexOrigin
import jetbrains.exodus.query.metadata.ModelIndexPlan
import kotlinx.dnq.util.DeclarationIndexPlan
import kotlinx.dnq.util.ExpectedNativeIndexField.Link
import kotlinx.dnq.util.ExpectedNativeIndexField.Scalar
import kotlinx.dnq.util.ExpectedNativeLinkField
import kotlinx.dnq.util.IndexFieldAddress
import kotlinx.dnq.util.LinkSlotId
import kotlinx.dnq.util.NativeLinkIndexAdapter
import kotlinx.dnq.util.NativeLinkIndexPlanningFailure
import kotlinx.dnq.util.NativeLinkIndexResult
import kotlinx.dnq.util.planExpectedNativeIndexes
import org.junit.Test
import java.util.TreeMap
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NativeLinkIndexPlanningTest {
    private val code = ModelIndexField(IndexFieldDeclaration("code_db", true),
        DeclarationPropertyId("Root", "code"), EngineType.STRING, "case-insensitive", false, mapOf("option" to "value"))
    private val peer = ModelIndexField(IndexFieldDeclaration("peer_db", false),
        DeclarationPropertyId("Root", "peer"), EngineType.LINK, null, null, null)
    private val local = peer.copy(field = IndexFieldDeclaration("local_db", false),
        declaration = DeclarationPropertyId("Sub", "local"))

    private val peerAddress = IndexFieldAddress("Sub", 2, 0)
    private val localAddress = IndexFieldAddress("Sub", 2, 2)
    private val peerSlot = LinkSlotId("Root", "peer")
    private val localSlot = LinkSlotId("Sub", "local")
    private val peerBinding = ExpectedNativeLinkField("Root", "out_Root__peer", "Root__peer", "V")
    private val localBinding = ExpectedNativeLinkField("Sub", "out_Sub__local", "Sub__local", "Z")
    private val mixed = ModelIndexDefinition("Sub", listOf(peer, code, local), unique = true)
    private val mixedRequest = ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, mixed, mixed, declaredIndexPosition = 2)
    private val mixedSlots = mapOf(peerAddress to peerSlot, localAddress to localSlot)

    @Test
    fun derivesOnlyLinksAndRestoresFullDeclaredOrder() {
        val slots = mixedSlots + mapOf(
            IndexFieldAddress("Sub", 2, 1) to LinkSlotId("Decoy", "scalar"),
            IndexFieldAddress("Sub", 0, 0) to LinkSlotId("Decoy", "otherIndex")
        )
        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(linkedMapOf(
            localAddress to localBinding, peerAddress to peerBinding)))
        val definition = plan(listOf(mixedRequest), slots).planExpectedNativeIndexes(adapter).single()

        assertEquals(listOf(listOf(
            IndexFieldAddress("Sub", 2, 0) to LinkSlotId("Root", "peer"),
            IndexFieldAddress("Sub", 2, 2) to LinkSlotId("Sub", "local")
        )), adapter.calls)
        assertSame(mixed, definition.backing)
        assertEquals(listOf(Link(ExpectedNativeLinkField("Root", "out_Root__peer", "Root__peer", "V")),
            Scalar(code), Link(ExpectedNativeLinkField("Sub", "out_Sub__local", "Sub__local", "Z"))), definition.fields)
        assertSame(code, (definition.fields[1] as Scalar).field)
    }

    @Test
    fun missingLaterSlotPreventsAnyAdapterCall() {
        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(emptyMap()))
        val failure = assertFailsWith<NativeLinkIndexPlanningFailure> {
            plan(listOf(mixedRequest), mapOf(peerAddress to peerSlot)).planExpectedNativeIndexes(adapter)
        }
        assertEquals(IndexFieldAddress("Sub", 2, 2), failure.address)
        assertEquals("Missing registered link slot", failure.reason)
        assertTrue(adapter.calls.isEmpty())
    }

    @Test
    fun missingReplyAddressFailsEvenWhenAnotherLinkWasResolved() {
        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(mapOf(peerAddress to peerBinding)))
        val failure = assertFailsWith<IllegalArgumentException> {
            plan(listOf(mixedRequest), mixedSlots).planExpectedNativeIndexes(adapter)
        }
        assertTrue(failure.message.orEmpty().contains("Missing: [IndexFieldAddress(owner=Sub, indexPosition=2, fieldPosition=2)]"))
        assertEquals(1, adapter.calls.size)
    }

    @Test
    fun rejectsComparatorAliasedReplyAddress() {
        val fields = TreeMap<IndexFieldAddress, ExpectedNativeLinkField>(
            compareBy(IndexFieldAddress::owner, IndexFieldAddress::indexPosition))
        fields[peerAddress] = peerBinding
        assertEquals(listOf(peerAddress), fields.keys.toList())
        assertEquals(peerBinding, fields[localAddress])

        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(fields))
        val failure = assertFailsWith<IllegalArgumentException>("Accepted a comparator-aliased address") {
            plan(listOf(mixedRequest), mixedSlots).planExpectedNativeIndexes(adapter)
        }
        assertTrue(failure.message.orEmpty().contains("Missing: [IndexFieldAddress(owner=Sub, indexPosition=2, fieldPosition=2)]"))
        assertEquals(1, adapter.calls.size)
    }

    @Test
    fun rejectsDuplicateStructuralReplyAddress() {
        val duplicate = peerAddress.copy()
        val fields = TreeMap<IndexFieldAddress, ExpectedNativeLinkField>(compareBy(
            IndexFieldAddress::owner, IndexFieldAddress::indexPosition, IndexFieldAddress::fieldPosition,
            { it === duplicate }
        ))
        fields[peerAddress] = peerBinding
        fields[duplicate] = peerBinding
        fields[localAddress] = localBinding
        assertEquals(listOf(peerAddress, peerAddress, localAddress), fields.keys.toList())

        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(fields))
        val failure = assertFailsWith<NativeLinkIndexPlanningFailure>("Accepted a duplicate structural address") {
            plan(listOf(mixedRequest), mixedSlots).planExpectedNativeIndexes(adapter)
        }
        assertEquals(IndexFieldAddress("Sub", 2, 0), failure.address)
        assertEquals("Duplicate reply address", failure.reason)
        assertEquals(1, adapter.calls.size)
    }

    @Test
    fun rejectsBlankDeclaringClass() = assertBlankIdentifier(localBinding.copy(declaringClass = " "), "declaringClass")

    @Test
    fun rejectsEmptyPropertyName() = assertBlankIdentifier(localBinding.copy(propertyName = ""), "propertyName")

    @Test
    fun rejectsBlankEdgeClass() = assertBlankIdentifier(localBinding.copy(edgeClass = "\t"), "edgeClass")

    @Test
    fun rejectsBlankTargetVertexClass() =
        assertBlankIdentifier(localBinding.copy(targetVertexClass = "  "), "targetVertexClass")

    private fun assertBlankIdentifier(binding: ExpectedNativeLinkField, identifier: String) {
        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(mapOf(
            peerAddress to peerBinding, localAddress to binding)))
        val failure = assertFailsWith<NativeLinkIndexPlanningFailure>("Accepted blank $identifier at an exact address") {
            plan(listOf(mixedRequest), mixedSlots).planExpectedNativeIndexes(adapter)
        }
        assertEquals(IndexFieldAddress("Sub", 2, 2), failure.address)
        assertEquals("Blank storage identifier: $identifier", failure.reason)
        assertEquals(1, adapter.calls.size)
    }

    @Test
    fun surplusReplyAddressFailsEvenWhenAllLinksWereResolved() {
        val scalarAddress = IndexFieldAddress("Sub", 2, 1)
        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(mapOf(
            peerAddress to peerBinding, localAddress to localBinding, scalarAddress to peerBinding)))
        val failure = assertFailsWith<IllegalArgumentException> {
            plan(listOf(mixedRequest), mixedSlots).planExpectedNativeIndexes(adapter)
        }
        assertTrue(failure.message.orEmpty().contains("Surplus: [IndexFieldAddress(owner=Sub, indexPosition=2, fieldPosition=1)]"))
        assertEquals(1, adapter.calls.size)
    }

    @Test
    fun preservesAddressedRejection() {
        val adapter = RecordingAdapter(NativeLinkIndexResult.Rejected(localAddress, "Ambiguous expected storage"))
        val failure = assertFailsWith<NativeLinkIndexPlanningFailure> {
            plan(listOf(mixedRequest), mixedSlots).planExpectedNativeIndexes(adapter)
        }
        assertEquals(IndexFieldAddress("Sub", 2, 2), failure.address)
        assertEquals("Ambiguous expected storage", failure.reason)
        assertEquals(1, adapter.calls.size)
    }

    private val pin = ModelIndexDefinition("Root", listOf(code, peer), unique = false)
    private val rootRequest = ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, pin, pin, declaredIndexPosition = 3)
    private val subRequest = rootRequest.copy(request = pin.copy(owner = "Sub"), declaredIndexPosition = 4)
    private val rootOccurrence = IndexFieldAddress("Root", 3, 1)
    private val subOccurrence = IndexFieldAddress("Sub", 4, 1)
    private val sharedSlots = mapOf(rootOccurrence to peerSlot, subOccurrence to peerSlot)

    @Test
    fun sharedBackingUsesBothOccurrencesOfTheSameSlot() {
        val adapter = sharedReply(peerBinding)
        val definition = plan(listOf(rootRequest, subRequest), sharedSlots).planExpectedNativeIndexes(adapter).single()
        assertEquals(listOf(listOf(
            IndexFieldAddress("Root", 3, 1) to LinkSlotId("Root", "peer"),
            IndexFieldAddress("Sub", 4, 1) to LinkSlotId("Root", "peer")
        )), adapter.calls)
        assertSame(pin, definition.backing)
        assertEquals(listOf(Scalar(code), Link(peerBinding)), definition.fields)
    }

    @Test
    fun sharedBackingRejectsAnyBindingDifferenceEvenWithTheSamePropertyName() {
        for (binding in listOf(peerBinding.copy(declaringClass = "OtherRoot"),
            peerBinding.copy(edgeClass = "OtherEdge"), peerBinding.copy(targetVertexClass = "OtherTarget"))) {
            val failure = assertFailsWith<IllegalArgumentException>(message = "Accepted $binding") {
                plan(listOf(rootRequest, subRequest), sharedSlots).planExpectedNativeIndexes(sharedReply(binding))
            }
            assertTrue(failure.message.orEmpty().contains("Conflicting ordered fields"))
        }
    }

    @Test
    fun sharedBackingRejectsDifferentScalarMetadataWithTheSameName() {
        val sub = subRequest.copy(request = subRequest.request.copy(fields = listOf(code.copy(optional = true), peer)))
        val failure = assertFailsWith<IllegalArgumentException> {
            plan(listOf(rootRequest, sub), sharedSlots).planExpectedNativeIndexes(sharedReply(peerBinding))
        }
        assertTrue(failure.message.orEmpty().contains("Conflicting ordered fields"))
    }

    @Test
    fun equalButReferenceDistinctBackingsDoNotRequireAgreement() {
        val other = pin.copy()
        assertEquals(pin, other)
        assertNotSame(pin, other)
        val alternate = peerBinding.copy(targetVertexClass = "OtherTarget")
        val definitions = plan(listOf(rootRequest, subRequest.copy(backing = other)), sharedSlots, listOf(other, pin))
            .planExpectedNativeIndexes(sharedReply(alternate))

        assertEquals(2, definitions.size)
        assertSame(other, definitions[0].backing)
        assertEquals(listOf(Scalar(code), Link(alternate)), definitions[0].fields)
        assertSame(pin, definitions[1].backing)
        assertEquals(listOf(Scalar(code), Link(peerBinding)), definitions[1].fields)
    }

    @Test
    fun scalarOnlyInputNeverCallsAdapter() {
        val scalar = ModelIndexDefinition("Root", listOf(code), unique = false)
        val request = ModelIndexCoverage(ModelIndexOrigin.AUTOMATIC, scalar, scalar)
        val adapter = RecordingAdapter(NativeLinkIndexResult.Complete(emptyMap()))
        val definition = plan(listOf(request), mixedSlots).planExpectedNativeIndexes(adapter).single()
        assertTrue(adapter.calls.isEmpty())
        assertSame(scalar, definition.backing)
        assertEquals(listOf(Scalar(code)), definition.fields)
    }

    private fun sharedReply(subBinding: ExpectedNativeLinkField) = RecordingAdapter(
        NativeLinkIndexResult.Complete(mapOf(rootOccurrence to peerBinding, subOccurrence to subBinding)))

    private fun plan(
        requests: List<ModelIndexCoverage>,
        slots: Map<IndexFieldAddress, LinkSlotId>,
        backings: List<ModelIndexDefinition> = listOf(requests.first().backing)
    ) = DeclarationIndexPlan(ModelIndexPlan(backings, requests), slots, emptyMap())

    private class RecordingAdapter(private val result: NativeLinkIndexResult) : NativeLinkIndexAdapter {
        val calls = mutableListOf<List<Pair<IndexFieldAddress, LinkSlotId>>>()

        override fun resolveExpected(links: Map<IndexFieldAddress, LinkSlotId>): NativeLinkIndexResult {
            calls += links.toList()
            return result
        }
    }
}
