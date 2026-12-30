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
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.dnq.migration.MigrationLink
import kotlinx.dnq.migration.MigrationLink.Kind.Many
import kotlinx.dnq.migration.MigrationLink.Kind.One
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
    private val protectedHistoricalEdges: Set<String>,
) {
    private val tx = session.activeTransaction
    private val capture = plan.capture
    private val original = layouts.associateBy { it.group }
    private val checks = BatchRelationshipChecks(layouts)
    // Only explicit compatible Kotlin overrides alias another declaring owner.
    // Historical descriptors use stored names, not the Kotlin property key.
    private val aliases = buildMap {
        for ((local, origin) in capture.inheritedLinkOrigins) {
            val end = capture.declarations.types.getValue(origin.host).endpoints.single { it.property.kotlinName == origin.key }
            put(local.host to end.databaseName, origin.host)
        }
    }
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
        return scriptGroup(canonical(link.definition))
    }

    private fun scriptGroup(definition: ScriptRelationship): RelationshipGroup {
        fun ScriptRelationshipEnd.withoutMinimum() =
            if (cardinality.requiresLink) copy(cardinality = cardinality.withRequiredLink(false)) else this
        val forward = definition.forward.withoutMinimum()
        val reverse = definition.reverse?.withoutMinimum()
        val shape = if (forward === definition.forward && reverse === definition.reverse) definition
            else definition.copy(forward = forward, reverse = reverse)
        return scriptGroups.getOrPut(shape) { selectScript(shape) }
    }

    private fun declaringOwner(owner: String, name: String): String =
        if (aliases.isEmpty()) owner else aliases[owner to name] ?: owner

    private fun canonical(definition: ScriptRelationship): ScriptRelationship {
        if (aliases.isEmpty()) return definition
        val (forward, _, reverse) = definition
        val source = declaringOwner(forward.owner, forward.name)
        val target = reverse?.let { declaringOwner(it.owner, it.name) } ?: definition.target
        if (source == forward.owner && target == definition.target) return definition
        return definition.copy(forward = forward.copy(owner = source), target = target, reverse = reverse?.copy(owner = target))
    }

    private fun RelationshipGroup.binding(link: MigrationLink<*>): ExpectedRelationshipBinding {
        val owner = declaringOwner(link.owner, link.name)
        return directions.single { it.use.source == owner && it.use.end.declaration.databaseName == link.name }
    }

    private fun selectScript(definition: ScriptRelationship): RelationshipGroup {
        val (owner, name) = definition.forward
        val candidate = current[StoredLink(owner, name, definition.target)]
        if (candidate?.matches(definition) == true) return candidate

        val declared = RelationshipPlan.create(projection.forScriptRelationship(definition)).groups.single()
        val overlaps = declared.edgeLabels.mapNotNull { claims[it.lowercase()] }
        if (overlaps.isNotEmpty()) {
            val surviving = overlaps.singleOrNull()?.let { original[it] }
            require(surviving != null && surviving.installed &&
                declared.extendsDirectedEnd(surviving.group)) {
                "Script relationship conflicts with current ownership of ${declared.edgeLabels}"
            }
        }
        val present = declared.edgeLabels.any { session.schema.getClass(it) != null }
        require(!present || declared.edgeLabels.all { session.schema.getClass(it) != null }) {
            "Partially installed historical relationship ${declared.edgeLabels}"
        }
        val installed = historicalCatalog().bindHistorical(declared, present)
        for (label in installed.edgeLabels) claims[label.lowercase()] = installed
        return installed
    }

    private fun historicalCatalog(): RelationshipSchema =
        historicalSchema ?: RelationshipSchema(session, admittedIndexes, ownedSchema = schema).also { historicalSchema = it }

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

    fun beforeDelete(row: VertexEntityImpl) {
        guard()
        checks.beforeDelete(session, row)
        schema.changed()
    }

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
        val bound = bind(group, create = false) ?: return emptyList()
        return bound.read(source, group.binding(link))
    }

    private enum class Edit { SET, ADD, REMOVE }

    private fun edit(
        link: MigrationLink<*>, source: VertexEntityImpl, target: VertexEntityImpl?, operation: Edit,
    ) {
        val group = resolve(link, multiple = operation != Edit.SET)
        requireWritable(group)
        operand(source, link.owner)
        if (target != null) operand(target, link.target)
        val binding = group.binding(link)
        val bound = bind(group, create = target != null && operation != Edit.REMOVE)
        if (bound == null) {
            checks.affected(binding.label, source)
            return
        }
        if (group.ownership != null && target != null && operation != Edit.REMOVE) {
            detachOtherRole(if (binding === group.primary) source else target, group)
        }
        applyEdit(bound, source, target, binding, operation)
    }

    // A write from either end may change both physical directions, including a retained
    // inverse of a current link. Check before allocating storage or displacing another owner.
    private fun requireWritable(group: RelationshipGroup) {
        if (protectedHistoricalEdges.isEmpty()) return
        val protected = group.edgeLabels.firstOrNull { it in protectedHistoricalEdges } ?: return
        val kind = if (group.ownership == null) "relationship" else "parent role"
        error("Cannot modify a client-owned historical $kind: $protected")
    }

    /** Each bound view owns one reciprocal pair. Vacate an alternative parent role
     * through its own writer before the new pair touches the child's ownership fields. */
    private fun detachOtherRole(child: VertexEntityImpl, next: RelationshipGroup) {
        val name = child.getProperty<String>(CHILD_TO_PARENT_FIELD)
        val inverse = child.getProperty<String>(PARENT_TO_CHILD_FIELD)
        if (name == null && inverse == null) return
        require(name != null && inverse != null) { "Incomplete containment hints on ${child.identity}" }
        val roles = ParentLinks(inverse, name)
        if (roles == next.ownership) return
        require(roles.childToParent != next.ownership?.childToParent) {
            "Containment hints disagree with selected parent role on ${child.identity}"
        }
        verifyParent(child, roles)
        val type = checkNotNull(capture.declarations.types[child.schemaClassName] ?: temporaryTypes[child.schemaClassName])
        val previous = checks.parentGroup(child, roles) ?: run {
            val boundGroups = scriptGroups.values.filterTo(linkedSetOf()) {
                it.ownership == roles && type.name in it.primary.use.effectiveSources
            }
            check(boundGroups.size <= 1) { "Ambiguous previous parent role on ${child.identity}" }
            boundGroups.singleOrNull() ?: scriptGroup(historicalCatalog().recoverParent(type.ancestors + type.name, roles))
        }
        requireWritable(previous)
        val bound = requireNotNull(bind(previous, create = false)) { "Missing previous parent storage on ${child.identity}" }
        bound.requireOccupiedParent(child, previous.primary)
        applyEdit(bound, child, null, previous.primary, Edit.SET)
    }

    private fun applyEdit(
        bound: BoundGroup, source: VertexEntityImpl, target: VertexEntityImpl?,
        binding: ExpectedRelationshipBinding, operation: Edit,
    ) {
        val changes = bound.edit(source, target, binding, operation)
        checks.affected(binding.label, source)
        for (edge in changes.removals) checks.affected(edge.binding.expected.label, edge.source)
        for (change in changes.parentChanges) checks.ownershipChanged(change.child)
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
        for (layout in original.values) if (!layout.installed) bind(layout.group, create = true)
        checks.finish(session, created)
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
            val roles = group.ownership
            val edges = view.outgoing(row, end.use.end.slot)
            if (roles != null && end === group.primary && edges.isNotEmpty()) verifyParent(row, roles)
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

        fun requireOccupiedParent(child: VertexEntityImpl, end: ExpectedRelationshipBinding) {
            check(view.countUpTo(child, end.use.end.slot, 2) == 1) {
                "Containment hints disagree with previous parent on ${child.identity}"
            }
            read(child, end)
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
