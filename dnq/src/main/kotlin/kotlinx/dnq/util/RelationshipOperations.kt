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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.migration.RETIRED_BAG
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd

/** One transaction, with a logical view for each script definition over shared physical edits. */
internal class RelationshipOperations(
    plan: RelationshipPlan,
    layouts: List<RelationshipLayout>,
    private val session: DatabaseSessionEmbedded,
    private val schema: OwnedRelationshipSchema,
    private val admittedIndexes: Set<String>,
    private val createdHistoricalEdges: MutableSet<String>,
) {
    private class End(
        val group: RelationshipGroup, val binding: ExpectedRelationshipBinding,
        val cardinality: AssociationEndCardinality = binding.use.end.declaration.cardinality,
    )

    private val tx = session.activeTransaction
    private val capture = plan.capture
    private val mapping = plan.mapping
    private val original = layouts.associateBy { it.group }
    private val current = buildMap {
        for (layout in layouts) for (binding in layout.group.directions) {
            val end = End(layout.group, binding)
            for (owner in binding.use.effectiveSources) {
                val key = StoredLink(owner, binding.use.end.declaration.databaseName, binding.use.target)
                check(put(key, end) == null) { "Ambiguous current relationship [$owner.${key.name}]" }
            }
        }
    }
    private val historical = mutableMapOf<StoredLink, End>()
    private val projection by lazy(LazyThreadSafetyMode.NONE) { ScriptRelationshipProjection(capture) }
    private val scriptGroups = mutableMapOf<ScriptRelationship, RelationshipGroup>()
    private val bindings = mutableMapOf<RelationshipGroup, BoundGroup>()
    // A historical descriptor may edit the same physical direction as a current writer view.
    private val changedSources = buildMap<String, MutableSet<VertexEntityImpl>> {
        for (layout in layouts) for (label in layout.tightening) put(label, linkedSetOf())
    }
    private var historicalSchema: RelationshipSchema? = null
    private var finished = false

    // Reserve all modeled labels before the first script. A retained pair can also claim its
    // surviving directed end; it cannot bind a second, incompatible inverse to that same end.
    private val claims by lazy(LazyThreadSafetyMode.NONE) {
        val result = mutableMapOf<String, RelationshipGroup>()
        for (group in original.keys) for (label in group.edgeLabels) result[label.lowercase()] = group
        result
    }

    private fun guard() {
        check(!finished && schema.isCurrent(session) && session.isActiveOnCurrentThread &&
            !tx.isCallBackProcessingInProgress && session.hooks.isEmpty()) {
            "Relationship operations lost the owned writer view"
        }
    }

    private fun resolve(link: StoredLink, multiple: Boolean, definition: ScriptRelationship?): End {
        guard()
        val resolved = if (definition != null) resolveScript(link, definition)
        else current[link] ?: historical.getOrPut(link) {
            val (owner, name, target) = link
            val visible = capture.declarations.types[owner]?.let { it.ancestors + owner }.orEmpty()
            require(!multiple && name.isNotBlank() && visible.none { type ->
                capture.declarations.types.getValue(type).endpoints.any {
                    it.databaseName.equals(name, ignoreCase = true) || it.property.kotlinName.equals(name, ignoreCase = true)
                }
            }) { "No exact declared relationship [$owner.$name]" }
            val label = edgeClassName(name)
            require(mapping.hasNoClaimOn(label)) { "Historical link conflicts with the current model [$owner.$name]" }
            require(session.schema.getClass(label) != null) { "No installed historical link [$owner.$name]" }
            for (endpoint in listOf(owner, target)) {
                val types = capture.declarations.types
                val type = requireNotNull(types[endpoint]) { "Missing modeled relationship endpoint [$endpoint]" }
                require(type.registrationCategory == NATURAL && !type.isAbstract && type.ancestors.isEmpty() &&
                    types.values.none { endpoint in it.ancestors }) { "Unsupported existing relationship endpoint [$endpoint]" }
            }
            resolveScript(link, ScriptRelationship(ScriptRelationshipEnd(owner, name, _0_1), target))
        }
        require(resolved.cardinality.isMultiple == multiple) {
            "Wrong cardinality for typed relationship [${link.owner}.${link.name}]"
        }
        return resolved
    }

    private fun resolveScript(link: StoredLink, definition: ScriptRelationship): End {
        val group = scriptGroups.getOrPut(definition) { selectScript(definition) }
        val binding = group.directions.single { it.storedLink() == link }
        val selected = definition.forward.takeIf { it.owner == link.owner && it.name == link.name }
            ?: checkNotNull(definition.reverse)
        return End(group, binding, selected.cardinality)
    }

    private fun selectScript(definition: ScriptRelationship): RelationshipGroup {
        val (owner, name) = definition.forward
        val candidate = current[StoredLink(owner, name, definition.target)]?.group
        if (candidate != null && (candidate.matches(definition) ||
                original.getValue(candidate).finalGroup.matches(definition))) return candidate

        val declared = RelationshipPlan.create(projection.forScriptRelationship(definition)).groups.single()
        val overlaps = declared.edgeLabels.mapNotNull { claims[it.lowercase()] }
        if (overlaps.isNotEmpty()) {
            val surviving = overlaps.singleOrNull()?.let { original[it] }
            require(surviving != null && surviving.installed && surviving.relaxing.isEmpty() &&
                declared.extendsDirectedEnd(surviving.group)) {
                "Script relationship conflicts with current ownership of ${declared.edgeLabels}"
            }
        }
        val present = declared.edgeLabels.any { session.schema.getClass(it) != null }
        require(!present || declared.edgeLabels.all { session.schema.getClass(it) != null }) {
            "Partially installed historical relationship ${declared.edgeLabels}"
        }
        val stored = historicalSchema ?: RelationshipSchema(session, admittedIndexes).also { historicalSchema = it }
        stored.validate(declared, present)
        for (label in declared.edgeLabels) claims[label.lowercase()] = declared
        return declared
    }

    private fun operand(row: VertexEntityImpl, type: String) {
        require(row.boundedToSession === session && row.identity.isPersistent && tx.loadRecord(row.identity) === row) {
            "Foreign or stale operation-local operand at ${row.identity}"
        }
        val name = row.getImmutableSchemaClass(session)?.name
        val actual = capture.declarations.types[name]
        require(actual?.registrationCategory == NATURAL && !actual.isAbstract &&
            (type == actual.name || type in actual.ancestors)) {
            "Wrong-type operation-local operand at ${row.identity}; expected [$type]"
        }
    }

    private fun bind(group: RelationshipGroup, create: Boolean): BoundGroup? {
        bindings[group]?.let { return it }
        val declared = original[group]
        val historicalAbsent = declared == null && group.edgeLabels.all { session.schema.getClass(it) == null }
        if (historicalAbsent && !create) return null
        val layout = if (historicalAbsent) {
            historicalSchema = null
            schema.installHistorical(session, group).also {
                createdHistoricalEdges.addAll(group.edgeLabels)
                guard()
            }
        } else if (declared != null && !declared.installed) {
            if (!create) return null
            historicalSchema = null
            schema.install(session, group).also { guard() }
        } else null
        return BoundGroup(group, session, schema, layout, historical = declared == null).also { bindings[group] = it }
    }

    private fun read(
        link: StoredLink, source: VertexEntityImpl, multiple: Boolean, definition: ScriptRelationship?,
    ): Collection<BoundRelationshipEdge> {
        val end = resolve(link, multiple, definition)
        operand(source, link.owner)
        val bound = bind(end.group, create = false)
        if (bound == null) {
            check(!end.cardinality.requiresLink) { "Missing required link [${link.owner}.${link.name}]" }
            return emptyList()
        }
        return bound.read(source, end.binding)
    }

    private enum class Edit { SET, ADD, REMOVE }

    private fun edit(
        link: StoredLink, source: VertexEntityImpl, target: VertexEntityImpl?, operation: Edit,
        definition: ScriptRelationship?,
    ) {
        val end = resolve(link, multiple = operation != Edit.SET, definition)
        operand(source, link.owner)
        if (target == null) {
            require(operation == Edit.SET && end.cardinality == _0_1 && original[end.group]?.installed != false) {
                "Clearing requires an installed optional singleton [${link.owner}.${link.name}]"
            }
        } else operand(target, link.target)
        val bound = bind(end.group, create = target != null && operation != Edit.REMOVE) ?: return
        val changes = bound.edit(source, target, end.binding, operation)
        if (changedSources.isNotEmpty()) {
            changedSources[end.binding.label]?.add(source)
            for (edge in changes.removals) changedSources[edge.binding.expected.label]?.add(edge.source)
            for (edge in changes.additions) changedSources[edge.binding.expected.label]?.add(edge.source)
        }
    }

    fun linkedRow(
        owner: String, name: String, targetType: String, source: VertexEntityImpl, definition: ScriptRelationship? = null,
    ): VertexEntityImpl? = read(StoredLink(owner, name, targetType), source, multiple = false, definition)
        .singleOrNull()?.target

    fun linkedRows(
        owner: String, name: String, targetType: String, source: VertexEntityImpl, definition: ScriptRelationship? = null,
    ): List<VertexEntityImpl> = read(StoredLink(owner, name, targetType), source, multiple = true, definition).map { it.target }

    fun setLink(
        owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl?,
        definition: ScriptRelationship? = null,
    ) = edit(StoredLink(owner, name, targetType), source, target, Edit.SET, definition)

    fun addLink(
        owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl,
        definition: ScriptRelationship? = null,
    ) = edit(StoredLink(owner, name, targetType), source, target, Edit.ADD, definition)

    fun removeLink(
        owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl,
        definition: ScriptRelationship? = null,
    ) = edit(StoredLink(owner, name, targetType), source, target, Edit.REMOVE, definition)

    fun finish() {
        guard()
        for (layout in original.values) {
            if (!layout.installed) bind(layout.group, create = true)
            for (end in layout.group.directions) {
                val touched = changedSources[end.label] ?: continue
                if (touched.isNotEmpty()) checkNotNull(bind(layout.group, create = true)).checkChangedSources(end, touched)
            }
        }
        finished = true
        for (layout in original.values) if (layout.tightening.isNotEmpty()) {
            schema.changeBounds(session, layout.group, layout.tightening, required = true)
        }
    }

    private class BoundGroup(
        private val group: RelationshipGroup, session: DatabaseSessionEmbedded,
        private val schema: OwnedRelationshipSchema, layout: OwnedNewRelationshipLayout?,
        private val historical: Boolean,
    ) {
        private val view = YouTrackDbBoundRelationshipView.prepare(
            session, group.capture, group.selections, mapping = group.mapping, ownedSchema = schema, newLayout = layout,
        )
        private val writer = YouTrackDbRelationshipWriter(session)

        fun read(row: VertexEntityImpl, end: ExpectedRelationshipBinding): Collection<BoundRelationshipEdge> {
            val edges = view.readOutgoing(row, end.use.end.slot)
            val roles = group.ownership
            if (roles != null && end === group.primary) verifyParent(row, roles)
            // Current pairs are maintained by the writer. A retained inverse might instead have
            // been left behind by a later, independently directed edit.
            val inverse = if (end === group.primary) group.reciprocal else group.primary
            if (historical && inverse != null) {
                checkInverseCount(row, inverse, edges.size)
                for (edge in edges) {
                    view.visitPeer()
                    val reverse = view.peer(edge.target, inverse.use.end.slot, row)
                    require(reverse != null && reverse.rid != edge.rid) { "Missing reciprocal relationship for ${edge.rid}" }
                }
            }
            if (roles != null && end !== group.primary) for (edge in edges) verifyParent(edge.target, roles)
            return edges
        }

        // Peer checks alone miss an orphaned inverse when a directed script cleared the last link.
        // Never walk an unbounded BAG to prove absence: stop at the first surplus membership.
        private fun checkInverseCount(row: VertexEntityImpl, inverse: ExpectedRelationshipBinding, expected: Int) {
            val incoming = inverse.edge.storage.single { it.role == LinkStorageRole.INCOMING }
            val entries = row.bag(incoming.name)?.iterator()
            var count = 0
            while (count < expected && entries != null && entries.hasNext()) {
                entries.next()
                schema.work?.let { it.bagPairs++ }
                count++
            }
            require(count == expected && entries?.hasNext() != true) {
                "Inconsistent reciprocal membership on ${row.identity} for ${inverse.label}"
            }
        }

        fun edit(
            source: VertexEntityImpl, target: VertexEntityImpl?, end: ExpectedRelationshipBinding, operation: Edit,
        ): YouTrackDbRelationshipEditPlan {
            val slot = end.use.end.slot
            val edit = when (operation) {
                Edit.SET -> YouTrackDbRelationshipEditPlan.set(view, source, slot, target)
                Edit.ADD -> YouTrackDbRelationshipEditPlan.add(view, source, slot, checkNotNull(target), allowExisting = true)
                Edit.REMOVE -> YouTrackDbRelationshipEditPlan.remove(view, source, slot, checkNotNull(target))
            }
            writer.apply(edit)
            schema.changed()
            schema.work?.let { it.operations += edit.additions.size + edit.removals.size }
            return edit
        }

        fun checkChangedSources(end: ExpectedRelationshipBinding, touched: Set<VertexEntityImpl>) {
            val slot = end.use.end.slot
            for (row in touched) {
                check(view.countUpTo(row, slot, 1) != 0) { "Missing required link $slot on ${row.identity}" }
            }
        }
    }
}

/** Only the child stores these roles. Its parent may carry roles for a different aggregation. */
internal fun verifyParent(child: VertexEntityImpl, roles: ParentLinks?) {
    var parentRole = false
    var childRole = false
    for ((key, entry) in child.rawEntries) {
        val parent = key.equals(PARENT_TO_CHILD_FIELD, ignoreCase = true)
        if ((!parent && !key.equals(CHILD_TO_PARENT_FIELD, ignoreCase = true)) || !entry.exists()) continue
        val name = if (parent) PARENT_TO_CHILD_FIELD else CHILD_TO_PARENT_FIELD
        val value = if (parent) roles?.parentToChild else roles?.childToParent
        check(value != null && key == name && !(if (parent) parentRole else childRole) &&
            (entry.type == null || entry.type == PropertyTypeInternal.STRING) && entry.value == value) {
            "Contradictory aggregation role [$key] on ${child.identity}"
        }
        if (parent) parentRole = true else childRole = true
    }
    check(roles == null || parentRole && childRole) { "Missing aggregation roles on ${child.identity}" }
}
