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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.dnq.migration.MigrationLink
import kotlinx.dnq.migration.MigrationLink.Kind.Many
import kotlinx.dnq.migration.MigrationLink.Kind.One
import kotlinx.dnq.migration.ScriptRelationship

/** One transaction, with a logical view for each script definition over shared physical edits. */
internal class RelationshipOperations(
    plan: RelationshipPlan,
    layouts: List<RelationshipLayout>,
    private val session: DatabaseSessionEmbedded,
    private val schema: OwnedRelationshipSchema,
    private val admittedIndexes: Set<String>,
    private val createdHistoricalEdges: MutableSet<String>,
) {
    private val tx = session.activeTransaction
    private val capture = plan.capture
    private val original = layouts.associateBy { it.group }
    private val current = buildMap {
        for (layout in layouts) for (binding in layout.group.directions) {
            val key = binding.storedLink()
            check(put(key, layout.group) == null) { "Ambiguous current relationship [$key]" }
        }
    }
    private val projection by lazy(LazyThreadSafetyMode.NONE) { ScriptRelationshipProjection(capture) }
    private val temporaryTypes = mutableMapOf<String, TypeDeclaration>()
    private val created = Collections.newSetFromMap(IdentityHashMap<VertexEntityImpl, Boolean>())
    private val temporaryEdges = linkedSetOf<String>()
    val temporaryEdgeLabels: Set<String> get() = temporaryEdges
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

    private fun resolve(link: MigrationLink<*>, multiple: Boolean): RelationshipGroup {
        guard()
        require(link.cardinality.isMultiple == multiple) {
            "Wrong cardinality for typed relationship [${link.owner}.${link.name}]"
        }
        return scriptGroups.getOrPut(link.definition) { selectScript(link.definition) }
    }

    private fun RelationshipGroup.binding(link: MigrationLink<*>) = directions.single {
        it.use.source == link.owner && it.use.end.declaration.databaseName == link.name && it.use.target == link.target
    }

    private fun selectScript(definition: ScriptRelationship): RelationshipGroup {
        val (owner, name) = definition.forward
        val candidate = current[StoredLink(owner, name, definition.target)]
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
        val stored = historicalSchema ?: RelationshipSchema(session, admittedIndexes, ownedSchema = schema)
            .also { historicalSchema = it }
        stored.validate(declared, present)
        for (label in declared.edgeLabels) claims[label.lowercase()] = declared
        return declared
    }

    fun registerCreated(row: VertexEntityImpl) {
        guard()
        require(row.boundedToSession === session && tx.loadRecord(row.identity) === row) {
            "Foreign or stale created operand at ${row.identity}"
        }
        val name = row.getImmutableSchemaClass(session)?.name
        val actual = capture.declarations.types[name] ?: temporaryTypes[name]
        require(actual?.registrationCategory == NATURAL && !actual.isAbstract && actual.name == name) {
            "Unregistered created endpoint class [$name]"
        }
        created.add(row)
    }

    fun isCreated(row: VertexEntityImpl): Boolean = row in created

    /** Deleted records no longer resolve to their original transaction-local object. */
    fun forEachCreated(action: (VertexEntityImpl) -> Unit) {
        check(schema.isCurrent(session)) { "Created row enumeration lost the owned writer view" }
        for (row in created) if (tx.loadVertexOrNull(row.identity) === row) action(row)
    }

    fun createTemporaryClass(name: String): SchemaClass {
        guard()
        require(name !in capture.declarations.types && name !in temporaryTypes &&
            session.schema.getClass(name) == null) { "Temporary class already exists [$name]" }
        val type = TypeDeclaration(name, false, emptyList(), NATURAL)
        val cls = schema.createTemporaryVertex(name)
        temporaryTypes[name] = type
        projection.registerTemporary(type)
        historicalSchema = null
        return cls
    }

    private fun operand(row: VertexEntityImpl, type: String) {
        require(row.boundedToSession === session &&
            (row.identity.isPersistent || row in created) && tx.loadRecord(row.identity) === row) {
            "Foreign or stale operation-local operand at ${row.identity}"
        }
        val name = row.getImmutableSchemaClass(session)?.name
        val actual = capture.declarations.types[name] ?: temporaryTypes[name]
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
            val temporary = group.directions.any { it.use.source in temporaryTypes || it.use.target in temporaryTypes }
            schema.installHistorical(session, group, temporary).also {
                if (temporary) temporaryEdges.addAll(group.edgeLabels) else createdHistoricalEdges.addAll(group.edgeLabels)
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
        link: MigrationLink<*>, source: VertexEntityImpl, multiple: Boolean,
    ): Collection<BoundRelationshipEdge> {
        val group = resolve(link, multiple)
        operand(source, link.owner)
        val bound = bind(group, create = false)
        if (bound == null) {
            check(!link.cardinality.requiresLink) { "Missing required link [${link.owner}.${link.name}]" }
            return emptyList()
        }
        return bound.read(source, group.binding(link))
    }

    private enum class Edit { SET, ADD, REMOVE }

    private fun edit(
        link: MigrationLink<*>, source: VertexEntityImpl, target: VertexEntityImpl?, operation: Edit,
    ) {
        val group = resolve(link, multiple = operation != Edit.SET)
        operand(source, link.owner)
        if (target == null) {
            require(operation == Edit.SET && link.cardinality == _0_1 && original[group]?.installed != false) {
                "Clearing requires an installed optional singleton [${link.owner}.${link.name}]"
            }
        } else operand(target, link.target)
        val bound = bind(group, create = target != null && operation != Edit.REMOVE) ?: return
        val binding = group.binding(link)
        val changes = bound.edit(source, target, binding, operation)
        if (changedSources.isNotEmpty()) {
            changedSources[binding.label]?.add(source)
            for (edge in changes.removals) changedSources[edge.binding.expected.label]?.add(edge.source)
            for (edge in changes.additions) changedSources[edge.binding.expected.label]?.add(edge.source)
        }
    }

    fun linkedRow(link: MigrationLink<One>, source: VertexEntityImpl): VertexEntityImpl? =
        read(link, source, multiple = false).singleOrNull()?.target

    fun linkedRows(link: MigrationLink<Many>, source: VertexEntityImpl): List<VertexEntityImpl> =
        read(link, source, multiple = true).map { it.target }

    fun setLink(link: MigrationLink<One>, source: VertexEntityImpl, target: VertexEntityImpl?) =
        edit(link, source, target, Edit.SET)

    fun addLink(link: MigrationLink<Many>, source: VertexEntityImpl, target: VertexEntityImpl) =
        edit(link, source, target, Edit.ADD)

    fun removeLink(link: MigrationLink<Many>, source: VertexEntityImpl, target: VertexEntityImpl) =
        edit(link, source, target, Edit.REMOVE)

    fun finish() {
        guard()
        val requiredBySource = if (created.isEmpty()) null else
            mutableMapOf<String, MutableList<Pair<RelationshipGroup, ExpectedRelationshipBinding>>>()
        for (layout in original.values) {
            if (!layout.installed) bind(layout.group, create = true)
            for (end in layout.finalGroup.directions) {
                if (!end.use.end.declaration.cardinality.requiresLink) continue
                if (requiredBySource != null) {
                    requiredBySource.getOrPut(end.use.source) { arrayListOf() }.add(layout.group to end)
                }
                for (row in changedSources[end.label].orEmpty()) {
                    if (row !in created && tx.loadVertexOrNull(row.identity) === row) {
                        checkNotNull(bind(layout.group, create = true)).checkRequired(row, end)
                    }
                }
            }
        }
        if (!requiredBySource.isNullOrEmpty()) forEachCreated { row ->
            val type = capture.declarations.types[row.schemaClassName] ?: return@forEachCreated
            fun checkOwner(owner: String) {
                for ((group, end) in requiredBySource[owner].orEmpty()) {
                    checkNotNull(bind(group, create = true)).checkRequired(row, end)
                }
            }
            checkOwner(type.name)
            for (ancestor in type.ancestors) checkOwner(ancestor)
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

        fun checkRequired(row: VertexEntityImpl, end: ExpectedRelationshipBinding) {
            val slot = end.use.end.slot
            check(view.countUpTo(row, slot, 1) != 0) { "Missing required link $slot on ${row.identity}" }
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
