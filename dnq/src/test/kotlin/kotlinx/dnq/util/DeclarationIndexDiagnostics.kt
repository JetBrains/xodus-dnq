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
package kotlinx.dnq.util

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.NativeIndexComponent.LinkBagByValue
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Endpoint.Reference
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ValueState

/** Evidence for explicit integrity diagnostics; metadata-only builds never reconstruct graph membership. */
internal interface NativeIndexPhaseEvidence : NativeLinkBindingReader {
    fun readMembership(
        session: DatabaseSessionEmbedded,
        requests: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
    ): CheckedIndexMembership
}

internal class CheckedIndexMembership(
    val checked: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
    val membership: VerifiedIndexMembership
)

internal fun CompleteDeclarationCapture.nativeIndexPhases(
    autoIndex: Boolean, separatelyManagedNames: Set<String>
): DeclarationIndexPhases {
    val target = expectedRelationshipTarget()
    val binding = YouTrackDbIndexEvidence(this, ExpectedRelationshipMapping(target))
    return DeclarationIndexPhases(planIndexes(autoIndex), ExpectedNativeLinkIndexAdapter(target),
        binding.withMembership(), separatelyManagedNames)
}

private fun YouTrackDbIndexEvidence.withMembership(): NativeIndexPhaseEvidence =
    object : NativeIndexPhaseEvidence, NativeLinkBindingReader by this@withMembership {
        override fun readMembership(
            session: DatabaseSessionEmbedded,
            requests: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
        ) = this@withMembership.readMembership(session, requests)
    }

/** Explicit integrity diagnostic. Never use as a readiness or build prerequisite. */
internal fun DeclarationIndexPhases.verifyEntries(session: DatabaseSessionEmbedded, due: Set<String>) {
    check(!session.isTxActive) { "Index entry verification requires a fresh committed view" }
    if (due.isEmpty()) return
    session.withTx {
        session.inPhysicalIndexView({ throw it.rejection("catalog") }) { view ->
            inspectCatalog?.invoke(session, view, emptySet())
            val comparison = DeclarationIndexComparison(session, view, modeled)
            val indexes = comparison.phase(plan, expected, reader, separatelyManagedNames)
                .filter { it.name in due }
            require(indexes.size == due.size) { "Unknown entry verification names: ${due - indexes.map { it.name }.toSet()}" }
            val evidence = when (val binding = reader) {
                is NativeIndexPhaseEvidence -> binding
                is YouTrackDbIndexEvidence -> binding.withMembership()
                else -> error("No membership evidence for explicit index diagnostic")
            }
            comparison.verifyEntries(session, view, indexes, evidence)
        }
    }
}

internal fun NativeLinkIndexes.verifyEntries(session: DatabaseSessionEmbedded) = phases.verifyEntries(session, names)

private fun DeclarationIndexComparison.verifyEntries(
    session: DatabaseSessionEmbedded,
    view: PhysicalIndexView,
    indexes: List<BoundPhaseIndex>,
    reader: NativeIndexPhaseEvidence,
) {
    val origin = CommittedIndexView(session)
    val sources = indexes.map { index ->
        val result = index.compare(view)
        if (result.status != COMPATIBLE) throw result.rejection(index.name)
        val backing = index.modeled.backing
        val classes = when (val scope = view.nativeSourceScope(backing.owner, emptySet())) {
            is NativeIndexScopeCheck.Resolved -> scope.sourceClasses
            is NativeIndexScopeCheck.Rejected -> throw scope.check.rejection(index.name)
        }
        val fields = index.native?.components ?: backing.fields.map { NativeIndexComponent.Scalar(it) }
        IndexEntrySource(index.name, classes, fields, backing.includesNulls)
    }
    val requests = buildMap {
        for (index in indexes) {
            if (index.native == null) continue
            for (request in index.modeled.coverage) for ((position, field) in request.request.fields.withIndex()) {
                if (field.field.isProperty) continue
                val address = request.linkAddress(position)
                put(address, bindings.getValue(address))
            }
        }
    }
    val membership = if (requests.isEmpty()) VerifiedIndexMembership(origin, emptyMap())
    else {
        val proof = reader.readMembership(session, requests)
        check(proof.checked == requests) { "Incomplete or different membership coverage for ${requests.keys}" }
        proof.membership
    }
    origin.requireCurrent(session)
    for ((name, entries) in session.readIndexSources(sources, membership)) {
        when (val check = view.compareEntries(name, entries)) {
            NativeIndexEntryCheck.Verified -> Unit
            is NativeIndexEntryCheck.DefinitionRejected -> throw check.check.rejection(name)
            is NativeIndexEntryCheck.Unreadable -> throw IllegalStateException("Cannot verify '$name'", check.cause)
            is NativeIndexEntryCheck.Different -> error("Incomplete or unexpected index entries for '$name': $check")
        }
    }
    origin.requireCurrent(session)
}

/** Independently reconstructed membership for a committed view. */
internal fun YouTrackDbIndexEvidence.readMembership(
    session: DatabaseSessionEmbedded,
    requests: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
): CheckedIndexMembership {
    val origin = CommittedIndexView(session)
    val slots = requests.values.mapTo(linkedSetOf()) { it.slot }
    val selected = slots.map { selections.getValue(it) }
    val inventory = YouTrackDbRelationshipMembership(capture, selected, mapping).verify(session).inventory
    val bags = mutableMapOf<IndexBagField, MutableMap<RID, VerifiedIndexBag>>()
    val labels = hashSetOf<String>()
    for ((address, binding) in requests) {
        check(binding.edgeClass in inventory.completedEdgeExtents) { "Missing edge extent at $address" }
        labels.add(binding.edgeClass)
        val link = LinkBagByValue(binding.declaringClass, binding.propertyName, binding.edgeClass)
        for (source in binding.checkedSourceClasses) {
            check(source in inventory.completedVertexExtents) { "Missing source extent for $source at $address" }
            bags.getOrPut(IndexBagField(source, link)) { mutableMapOf() }
        }
    }
    val edges = mutableMapOf<Physical, MutableMap<String, MutableMap<RID, RID>>>()
    for (edge in inventory.edges) {
        if (edge.concrete !in labels) continue
        val source = (edge.source as Reference).id
        val fields = edges.getOrPut(source) { mutableMapOf() }
        fields.getOrPut(edge.concrete) { mutableMapOf() }[edge.id.rid()] = (edge.target as Reference).id.rid()
    }
    val byClass = bags.entries.groupBy { it.key.sourceClass }
    for (row in inventory.vertices) {
        val fields = byClass[row.concrete] ?: continue
        val id = row.id.rid()
        val targets = edges[row.id]
        for ((key, roster) in fields) {
            val link = key.field
            val state = when (row.fields[link.property]?.state) {
                null -> VerifiedIndexBag.State.ABSENT
                ValueState.NULL -> VerifiedIndexBag.State.NULL
                ValueState.EMPTY -> VerifiedIndexBag.State.EMPTY
                ValueState.POPULATED -> VerifiedIndexBag.State.POPULATED
                else -> error("Unverified bag ${row.concrete}.${link.property} on $id")
            }
            roster[id] = VerifiedIndexBag(state, targets?.get(link.edgeClass).orEmpty())
        }
    }
    return CheckedIndexMembership(requests, VerifiedIndexMembership(origin, bags))
}

private fun Physical.rid(): RID = RecordId(collection, position)

internal fun YouTrackDbRelationshipSchemaPreparation.verifyInstalled(session: DatabaseSessionEmbedded) {
    preflight(YouTrackDbRelationshipEvidenceReader().readSchema(session), false)
}
