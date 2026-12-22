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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.*
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.RelationshipSchemaSelection
import kotlinx.dnq.util.YouTrackDbRelationshipMembership
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal data class CandidateEdge(val label: String, val source: RID, val target: RID, val helper: String? = null)

/** Each expectation comes from a fixture, not from an edit receipt or the mapped lookup. */
internal fun DatabaseSessionEmbedded.assertCandidateGraph(
    capture: CompleteDeclarationCapture, selections: List<RelationshipSchemaSelection>, vararg edges: CandidateEdge
) {
    val evidence = YouTrackDbRelationshipMembership(capture, selections).verify(this)
    val remaining = evidence.inventory.edges.toMutableList()
    val pairs = mutableMapOf<Physical, MutableMap<String, MutableList<BagMember>>>()
    fun record(vertex: Physical, field: String, first: Physical, second: Physical) {
        pairs.getOrPut(vertex) { mutableMapOf() }.getOrPut(field) { mutableListOf() }.add(BagMember(first, second))
    }
    fun RID.physical() = Physical(collectionId, collectionPosition)
    for (edge in edges) {
        val source = edge.source.physical()
        val target = edge.target.physical()
        val raw = assertNotNull(remaining.find {
            it.concrete == edge.label && it.source == Endpoint.Reference(source) && it.target == Endpoint.Reference(target)
        }, "Missing $edge in $remaining")
        remaining.remove(raw)
        record(source, "out_${edge.label}", raw.id, target)
        record(target, "in_${edge.label}", raw.id, source)
        if (edge.helper != null) record(source, edge.helper, target, target)
    }
    assertTrue(remaining.isEmpty(), "Unexpected edges: $remaining")
    fun Map<Physical, Map<String, List<BagMember>>>.counts() = mapValues { (_, fields) ->
        fields.mapValues { (_, members) -> members.groupingBy { it }.eachCount() }
    }
    assertEquals(pairs.counts(), evidence.members.counts())
}
