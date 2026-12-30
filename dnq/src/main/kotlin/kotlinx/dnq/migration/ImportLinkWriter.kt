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
package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared
import com.jetbrains.youtrackdb.internal.core.storage.PhysicalPosition
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.ExpectedRelationshipBinding
import kotlinx.dnq.util.RelationshipGroup
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.bag
import kotlinx.dnq.util.requiresLink

internal data class ImportLinkCounts(val edges: Long, val batches: Long, val rows: Long)
internal class ImportReciprocityFailure(message: String) : IllegalStateException(message)

/** A name-resolved, schema-bound link pass. The source owns traversal and committed identity mapping. */
internal class ImportLinkWriter(private val plan: MigrationSchemaPlan, private val options: FreshImportOptions) {
    private data class End(val binding: ExpectedRelationshipBinding, val group: RelationshipGroup)
    private data class EdgeWrite(val from: ImportRecord, val to: ImportRecord, val end: End)
    private data class RoleWrite(val end: ExpectedRelationshipBinding, val parentToChild: String, val childToParent: String)
    private data class Prepared(val edges: List<EdgeWrite>, val role: RoleWrite?)

    private val byType = buildMap<String, Map<String, End>> {
        val candidates = mutableMapOf<String, MutableMap<String, End>>()
        for (group in plan.relationships.groups) for (binding in group.directions) {
            for (type in binding.use.effectiveSources) {
                val names = candidates.getOrPut(type) { linkedMapOf() }
                check(names.put(binding.use.end.declaration.databaseName, End(binding, group)) == null) {
                    "Conflicting stored link ${type}.${binding.use.end.declaration.databaseName}"
                }
            }
        }
        putAll(candidates)
    }
    private val types = plan.relationships.capture.declarations.types
    private val inverseIndexes by lazy(LazyThreadSafetyMode.NONE) {
        plan.relationships.groups.mapNotNull { group ->
            group.reciprocal?.let { it.label to legacyIndexName(it.label, listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true) }
        }.toMap()
    }
    private val ownedByType = buildMap<String, MutableList<RelationshipGroup>> {
        for (group in plan.relationships.groups) if (group.ownership != null) {
            for (type in group.primary.use.effectiveSources) getOrPut(type) { arrayListOf() }.add(group)
        }
    }

    /** Preflight does not resolve targets or open a target transaction. */
    fun inspect(row: ImportRow, blockers: ImportFindings, warnings: ImportFindings) {
        val ends = byType[row.id.type].orEmpty()
        for (name in row.linkNames) if (name !in ends) {
            (if (name in row.appliedLinks || !options.skipObsoleteData) blockers else warnings)
                .add("Unknown link", name, row.id)
        }
        for (name in row.appliedLinks) if (name !in ends && name !in row.linkNames) {
            blockers.add("Unknown mapped link", name, row.id)
        }
    }

    private fun record(reference: ImportReference): ImportRecord = reference as? ImportRecord
        ?: error("Import link endpoint ${reference.id} is not a committed target record")

    private fun prepare(row: ImportLinkRow, warnings: ImportFindings): Prepared {
        val source = record(row.source)
        val ends = byType[source.id.type].orEmpty()
        val seenNames = hashSetOf<String>()
        val edges = arrayListOf<EdgeWrite>()
        var owner: RelationshipGroup? = null
        val hints = row.hints
        var filteredHintedRole = false
        for (link in row.links) {
            check(seenNames.add(link.name)) { "Duplicate link name ${source.id} ${link.name}" }
            val end = ends[link.name]
            if (end == null) {
                check(options.skipObsoleteData && !link.applied) { "Unmapped link ${source.id} ${link.name}" }
                warnings.add("Unknown link", link.name, source.id, 1L + link.targets.size)
                if (hints.childToParent == link.name) filteredHintedRole = true
                continue
            }
            if (link.omittedTargets != 0) {
                check(options.skipObsoleteData) { "Unmapped link targets ${source.id} ${link.name}" }
                warnings.add("Omitted link targets", link.name, source.id, link.omittedTargets.toLong())
            }
            val role = end.group.ownership
            if ((link.omittedTargets != 0 || link.removedTargets != 0) && link.targets.isEmpty() &&
                role != null && end.binding === end.group.primary &&
                hints.childToParent == role.childToParent && hints.parentToChild == role.parentToChild) {
                filteredHintedRole = true
            }
            val distinct = hashSetOf<ImportId>()
            var count = 0
            for (reference in link.targets) {
                if (!distinct.add(reference.id)) continue
                val target = checkedTarget(source, link.name, end, reference)
                edges.add(EdgeWrite(source, target, end))
                count++
                if (end.group.ownership != null && end.binding === end.group.primary) {
                    check(owner == null) { "Multiple parents for ${source.id}" }
                    owner = end.group
                }
            }
            val cardinality = end.binding.use.end.declaration.cardinality
            check((cardinality.isMultiple || count <= 1) && (!cardinality.requiresLink || count > 0)) {
                "Invalid link cardinality for ${source.id} ${link.name}: $count"
            }
        }
        // Missing names matter just as much as present but empty names, including on an empty graph.
        for ((name, end) in ends) if (name !in seenNames && end.binding.use.end.declaration.cardinality.requiresLink) {
            error("Missing required link ${source.id} $name")
        }
        val ownership = ownedByType[source.id.type].orEmpty()
        check(owner != null || ownership.isEmpty()) { "Missing required parent for ${source.id}" }
        val parentToChild = owner?.ownership?.parentToChild
        val childToParent = owner?.ownership?.childToParent
        val hasHints = hints.parentToChild != null || hints.childToParent != null
        if (hasHints && (hints.parentToChild != parentToChild || hints.childToParent != childToParent)) {
            check(filteredHintedRole || owner == null && ownership.isEmpty()) {
                "Contradictory ownership hints on ${source.id}"
            }
            warnings.add("Filtered ownership hints", source.id.type, source.id)
        }
        return Prepared(edges, if (owner == null) null else RoleWrite(owner.primary, parentToChild!!, childToParent!!))
    }

    private fun checkedTarget(source: ImportRecord, name: String, end: End, reference: ImportReference): ImportRecord {
        val target = record(reference)
        val targetType = types[target.id.type]
        check(targetType != null && !targetType.isAbstract &&
            (target.id.type == end.binding.use.target || end.binding.use.target in targetType.ancestors)) {
            "Invalid target ${target.id} for ${source.id} $name"
        }
        return target
    }

    /** Batch by actual edges. A zero-edge source still receives every shape and minimum check. */
    fun copy(
        target: DiskMigrationTarget, source: FreshImportSource, types: Set<String>, warnings: ImportFindings,
        committed: (edges: Long, batches: Long) -> Unit,
    ): ImportLinkCounts {
        val batch = ArrayList<EdgeWrite>(options.entitiesPerTransaction)
        val roles = linkedMapOf<ImportId, RoleWrite>()
        var edges = 0L
        var batches = 0L
        var rows = 0L
        fun flush() {
            if (batch.isEmpty()) return
            target.inTransaction({ session ->
                val tx = session.activeTransaction
                var previous: ImportRecord? = null
                var from: VertexEntityImpl? = null
                for (write in batch) {
                    if (write.from != previous) {
                        previous = write.from
                        from = tx.loadVertex(write.from.rid) as VertexEntityImpl
                    }
                    roles[write.from.id]?.takeIf { it.end === write.end.binding }?.let { role ->
                        from!!.setProperty(PARENT_TO_CHILD_FIELD, role.parentToChild)
                        from!!.setProperty(CHILD_TO_PARENT_FIELD, role.childToParent)
                    }
                    val to = tx.loadVertex(write.to.rid) as VertexEntityImpl
                    from!!.addEdge(to, write.end.binding.label)
                }
            }) {
                edges += batch.size
                batches++
                committed(edges, batches)
            }
            batch.clear()
            roles.clear()
        }
        source.visitLinks(types) { row ->
            rows++
            val prepared = prepare(row, warnings)
            if (prepared.edges.isNotEmpty()) {
                for (write in prepared.edges) {
                    if (prepared.role?.end === write.end.binding) roles[write.from.id] = prepared.role
                    batch.add(write)
                    if (batch.size == options.entitiesPerTransaction) flush()
                }
            }
        }
        flush()
        return ImportLinkCounts(edges, batches, rows)
    }

    /** Compare physical outgoing memberships against filtered, distinct mapped source targets. */
    fun compare(target: DiskMigrationTarget, source: FreshImportSource, types: Set<String>, verifyReciprocal: Boolean = false) {
        val batch = ArrayList<ImportLinkRow>(options.entitiesPerTransaction)
        val counts = hashMapOf<String, Long>()
        fun flush() {
            if (batch.isEmpty()) return
            target.readTransaction { session ->
                val tx = session.activeTransaction
                val inverses = if (verifyReciprocal) mutableMapOf<String, Index>() else null
                for (row in batch) {
                    val from = record(row.source)
                    val vertex = tx.loadVertex(from.rid) as VertexEntityImpl
                    val expected = hashMapOf<String, MutableSet<RID>>()
                    for (link in row.links) {
                        val end = byType[from.id.type]?.get(link.name)
                        if (end == null) {
                            check(options.skipObsoleteData && !link.applied) { "Unmapped link ${from.id} ${link.name}" }
                            continue
                        }
                        val wanted = expected.getOrPut(end.binding.label) { hashSetOf() }
                        for (reference in link.targets) {
                            wanted.add(checkedTarget(from, link.name, end, reference).rid)
                        }
                    }
                    var ownership: RelationshipGroup? = null
                    for (end in byType[from.id.type].orEmpty().values) {
                        val label = end.binding.label
                        val wanted = expected[label]
                        var actual = 0L
                        val pairs = vertex.bag("out_$label")?.iterator()
                        while (pairs != null && pairs.hasNext()) {
                            val peer = pairs.next().secondaryRid()
                            check(wanted?.remove(peer) == true) { "Unexpected or duplicate copied edge ${from.id} $label -> $peer" }
                            actual++
                            if (inverses != null && end.group.reciprocal != null && end.binding === end.group.primary) {
                                val opposite = end.group.reciprocal.label
                                val index = inverses.getOrPut(opposite) { session.inverseIndex(opposite) }
                                session.requireInverse(end.group, index, from.rid, peer)
                            }
                        }
                        check(wanted.isNullOrEmpty()) { "Missing copied edges on ${from.id} $label: ${wanted?.size}" }
                        if (verifyReciprocal) counts[label] = counts.getOrDefault(label, 0L) + actual
                        if (actual != 0L && end.group.ownership != null && end.binding === end.group.primary) ownership = end.group
                    }
                    val role = ownership?.ownership
                    check(vertex.getProperty<String>(PARENT_TO_CHILD_FIELD) == role?.parentToChild &&
                        vertex.getProperty<String>(CHILD_TO_PARENT_FIELD) == role?.childToParent) {
                        "Imported ownership hints differ for ${from.id}"
                    }
                }
            }
            batch.clear()
        }
        source.visitLinks(types) { row ->
            batch.add(row)
            if (batch.size == options.entitiesPerTransaction) flush()
        }
        flush()
        if (verifyReciprocal) for (group in plan.relationships.groups) if (group.reciprocal != null) {
            if (counts.getOrDefault(group.primary.label, 0L) != counts.getOrDefault(group.reciprocal.label, 0L)) {
                throw ImportReciprocityFailure("Mismatched reciprocal edge counts ${group.primary.label} and ${group.reciprocal.label}")
            }
        }
    }

    /** Independent opt-in proof when no source comparison was requested. Cursor positions, not records, cross reads. */
    fun verifyReciprocal(target: DiskMigrationTarget) {
        for (group in plan.relationships.groups) {
            val opposite = group.reciprocal ?: continue
            val collections = target.readTransaction { session ->
                val primary = checkNotNull(session.schema.getClass(group.primary.label))
                checkNotNull(session.schema.getClass(opposite.label))
                if (session.countClass(primary.name, false) != session.countClass(opposite.label, false)) {
                    throw ImportReciprocityFailure("Mismatched reciprocal edge counts ${primary.name} and ${opposite.label}")
                }
                primary.collectionIds
            }
            for (collection in collections) {
                if (collection == SchemaShared.ABSTRACT_COLLECTION_ID ||
                    SchemaShared.isProvisionalCollectionId(collection)) continue
                var cursor: PhysicalPosition? = null
                while (true) {
                    val previous = cursor
                    cursor = target.readTransaction { session ->
                        val page = if (previous == null)
                            session.storage.ceilingPhysicalPositions(session, collection, PhysicalPosition(0L), 64)
                        else session.storage.higherPhysicalPositions(session, collection, previous, 64)
                        if (page.isEmpty()) null else {
                            val index = session.inverseIndex(opposite.label)
                            for (position in page) {
                                val edge = session.activeTransaction.loadEdgeOrNull(
                                    RecordId(collection, position.collectionPosition)) as EdgeEntityImpl? ?: continue
                                session.requireInverse(group, index, checkNotNull(edge.fromLink).identity, checkNotNull(edge.toLink).identity)
                            }
                            page.last()
                        }
                    } ?: break
                }
            }
        }
    }

    private fun DatabaseSessionEmbedded.inverseIndex(label: String): Index {
        val name = inverseIndexes.getValue(label)
        return checkNotNull(sharedContext.indexManager.getIndex(this, name)) { "Missing opposite edge index $name" }
    }

    private fun DatabaseSessionEmbedded.requireInverse(group: RelationshipGroup, index: Index, from: RID, to: RID) {
        if (!index.getRids(this, CompositeKey(from, to)).use { it.findAny().isPresent }) {
            throw ImportReciprocityFailure("Missing reciprocal edge ${group.primary.label} $from -> $to in ${group.reciprocal?.label}")
        }
    }
}
