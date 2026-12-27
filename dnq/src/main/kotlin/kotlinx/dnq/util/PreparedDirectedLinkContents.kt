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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import kotlinx.dnq.util.YouTrackDbRelationshipEndpoints.Edge

/** Evidence confined to the two exact vertex classes and one newly prepared directed edge extent. */
internal class PreparedDirectedLinkContents(
    private val label: String,
    private val outgoing: ExpectedLinkStorage,
    private val incoming: ExpectedLinkStorage,
    private val reserved: (String) -> Boolean,
    private val contexts: Map<String, Set<String>>,
    private val isOtherModeledBag: (String, String) -> Boolean,
) {
    private class Seen(val edge: Edge, var outgoing: Boolean = false, var incoming: Boolean = false)

    fun requireAbsent(session: DatabaseSessionEmbedded, requireEmptySources: Boolean = false, work: RelationshipWork? = null) {
        for (field in listOf(outgoing, incoming)) {
            visitFields(session, field, work) { vertex, _, present ->
                work?.let { it.absenceRows++ }
                check(!requireEmptySources || field != outgoing) {
                    "Scripts did not create missing relationship storage [${field.owner}.${field.name}] for ${vertex.identity}"
                }
                check(!present) { "Relationship storage [${field.name}] exists on ${vertex.identity} before link preparation" }
            }
        }
    }

    fun read(view: YouTrackDbBoundRelationshipView, required: Boolean = false): Map<Physical, Physical> = buildMap {
        verify(view, required) { edge -> put(edge.source.physical(), edge.target.physical()) }
    }

    fun requireCoverage(view: YouTrackDbBoundRelationshipView) = verify(view, required = true) {}

    fun requireRequiredRows(session: DatabaseSessionEmbedded, slot: LinkSlotId, assigned: (VertexEntityImpl) -> Boolean) {
        visitFields(session, outgoing) { vertex, _, _ ->
            check(assigned(vertex)) { "Missing required link $slot on ${vertex.identity}" }
        }
    }

    private fun verify(view: YouTrackDbBoundRelationshipView, required: Boolean, observe: (Edge) -> Unit) {
        val stamp = view.stamp()
        val edges = hashMapOf<RID, Seen>()
        view.visitScopeEdges(label) { edge ->
            check(edge.source.isPersistent && edge.target.isPersistent && edges.put(edge.rid, Seen(edge)) == null) {
                "Duplicate or unpersisted link operand: $edge"
            }
            observe(edge)
        }
        fun checkSide(field: ExpectedLinkStorage, out: Boolean) {
            visitFields(view.session, field) { vertex, bag, _ ->
                var assigned = false
                bag?.iterator()?.forEach { pair ->
                    val seen = checkNotNull(edges[pair.primaryRid()]) { "Orphan relationship member at ${vertex.identity}" }
                    val edge = seen.edge
                    check(if (out) !assigned && !seen.outgoing && edge.source == vertex.identity && edge.target == pair.secondaryRid()
                        else !seen.incoming && edge.target == vertex.identity && edge.source == pair.secondaryRid()) {
                        "Mismatched or repeated relationship member at ${vertex.identity} for ${edge.rid}"
                    }
                    if (out) {
                        seen.outgoing = true
                        assigned = true
                    } else seen.incoming = true
                }
                check(!out || !required || assigned) {
                    "Missing required relationship on [${field.owner}.${field.name}] for ${vertex.identity}"
                }
            }
        }
        checkSide(outgoing, out = true)
        checkSide(incoming, out = false)
        check(edges.values.all { it.outgoing && it.incoming }) { "Incomplete stored adjacency in [$label]" }
        view.requireCurrent(view.session, stamp)
    }

    private inline fun visitFields(
        session: DatabaseSessionEmbedded, field: ExpectedLinkStorage,
        work: RelationshipWork? = null,
        visit: (VertexEntityImpl, LinkBag?, Boolean) -> Unit,
    ) {
        val schema = session.schema
        val tx = session.activeTransaction
        for (owner in contexts.getValue(field.owner)) {
            val cls = checkNotNull(schema.getClass(owner))
            if (cls.isAbstract) continue
            for (collection in cls.collectionIds) {
                check(collection >= 0 && schema.getClassByCollectionId(collection)?.name == owner) {
                    "Uncertain prepared relationship extent for [$owner]"
                }
                work?.let { it.absenceOpens++ }
                YouTrackDbRelationshipEvidenceReader.openNativeExtent(session, collection).use { rows ->
                    while (rows.hasNext()) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException("Prepared relationship verification interrupted")
                        val row = rows.next()
                        val rid = row.identity
                        check(row is VertexEntityImpl && rid.collectionId == collection && rid.isPersistent) {
                            "Unexpected prepared relationship endpoint $rid in [$owner]"
                        }
                        // Read the caller's live vertex, including native BAG changes in the owned transaction.
                        val vertex = tx.loadVertex(rid) as VertexEntityImpl
                        check(vertex.identity == rid && vertex.getImmutableSchemaClass(session)?.name == owner) {
                            "Uncertain prepared relationship endpoint $rid in [$owner]"
                        }
                        var found = false
                        var bag: LinkBag? = null
                        for ((key, entry) in vertex.rawEntries) {
                            if (!reserved(key) || !entry.exists()) continue
                            if (key != field.name && isOtherModeledBag(owner, key)) continue
                            check(key == field.name && !found) { "Competing prepared link field [$owner.$key] on $rid" }
                            found = true
                            val value = entry.value
                            check((entry.type == null || entry.type == PropertyTypeInternal.LINKBAG) &&
                                (value == null || value is LinkBag)) { "Invalid prepared relationship bag [$owner.$key] on $rid" }
                            bag = value as LinkBag?
                        }
                        visit(vertex, bag, found)
                    }
                }
            }
        }
    }
}

private fun RID.physical() = Physical(collectionId, collectionPosition)
