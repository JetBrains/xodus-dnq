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
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1_n
import jetbrains.exodus.query.metadata.AssociationEndType.ChildEnd
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndType.ParentEnd
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd
import kotlinx.dnq.util.LinkStorageRole.INCOMING
import kotlinx.dnq.util.LinkStorageRole.OUTGOING

internal data class RelationshipFootprint(
    val edgeLabels: Set<String>,
    val vertexFields: Map<String, Set<String>>,
)

internal data class StoredLink(val owner: String, val name: String, val target: String)

internal fun ExpectedRelationshipBinding.storedLink() = StoredLink(use.source, use.end.declaration.databaseName, use.target)

internal fun AssociationEndCardinality.withRequiredLink(required: Boolean): AssociationEndCardinality =
    if (isMultiple) (if (required) _1_n else _0_n) else (if (required) _1 else _0_1)

/** A model or local script definition, independent of any database session. */
internal class RelationshipGroup(
    val capture: CompleteDeclarationCapture,
    val mapping: ExpectedRelationshipMapping,
    val primary: ExpectedRelationshipBinding,
    val reciprocal: ExpectedRelationshipBinding?,
    val vertexContexts: Map<String, Set<String>>,
) {
    val directions = listOfNotNull(primary, reciprocal)
    val selections = directions.map { RelationshipSchemaSelection(it.use.end.declaration.property, it.use.end.slot) }
    val edgeLabels = directions.mapTo(linkedSetOf()) { it.label }
    val storage = directions.flatMap { it.edge.storage }
    val bags = storage.filter { it.role == OUTGOING || it.role == INCOMING }
    val fields = buildMap<String, MutableSet<String>> {
        for (field in storage) for (context in vertexContexts[field.owner] ?: setOf(field.owner)) {
            getOrPut(context) { linkedSetOf() }.add(field.name)
        }
    }
    val ownership = if (primary.use.end.declaration.endType == ChildEnd) {
        ParentLinks(checkNotNull(reciprocal).use.end.declaration.databaseName, primary.use.end.declaration.databaseName)
    } else null
    val directedSingleton = reciprocal == null && !primary.use.end.declaration.cardinality.isMultiple
    val exactStockDirected = directedSingleton && primary.use.end.declaration.run {
        databaseNameOverride == null && property.kotlinName == databaseName
    } && vertexContexts.all { (owner, contexts) ->
        val type = capture.declarations.types.getValue(owner)
        contexts.size == 1 && type.ancestors.isEmpty() && !type.isAbstract
    }

    /** Bind a minimum-only variant without changing either direction's storage identity or topology. */
    fun withBounds(bounds: Map<String, AssociationEndCardinality>): RelationshipGroup {
        if (bounds.isEmpty()) return this
        val edges = directions.associate { binding ->
            val cardinality = bounds[binding.label]
            binding.label to if (cardinality == null) binding.edge else {
                val use = binding.use
                val end = use.end.copy(declaration = use.end.declaration.copy(cardinality = cardinality))
                val adjusted = use.copy(end = end)
                binding.edge.copy(uses = listOf(adjusted), storage = adjusted.requirements(binding.label))
            }
        }
        val variant = ExpectedRelationshipMapping(ExpectedRelationshipTarget(edges, emptyList(), emptyList(), emptyMap()))
        fun select(binding: ExpectedRelationshipBinding) =
            variant.select(binding.use.end.declaration.property, binding.use.end.slot)
        return RelationshipGroup(capture, variant, select(primary), reciprocal?.let(::select), vertexContexts)
    }

    fun matches(definition: ScriptRelationship): Boolean {
        fun matchesEnd(end: ScriptRelationshipEnd, target: String) = directions.any {
            val declaration = it.use.end.declaration
            it.use.source == end.owner && it.use.target == target && declaration.databaseName == end.name &&
                declaration.cardinality.isMultiple == end.cardinality.isMultiple && declaration.endType == definition.role(end)
        }
        val reverse = definition.reverse
        return (reverse == null) == (reciprocal == null) && matchesEnd(definition.forward, definition.target) &&
            (reverse == null || matchesEnd(reverse, definition.forward.owner))
    }

    /** A pair can describe one retained inverse, never turn two current independent links into a pair. */
    fun extendsDirectedEnd(current: RelationshipGroup): Boolean {
        if (reciprocal == null || current.reciprocal != null) return false
        val active = current.primary
        return directions.any { end ->
            end.label == active.label && end.storedLink() == active.storedLink() &&
                end.use.effectiveSources == active.use.effectiveSources &&
                end.edge.storage.size == active.edge.storage.size &&
                end.edge.storage.indices.all { i ->
                    val left = end.edge.storage[i]
                    val right = active.edge.storage[i]
                    left.bounds?.isMultiple == right.bounds?.isMultiple && left.copy(bounds = right.bounds) == right
                }
        }
    }
}

/** One ordered set of physical directions and their logical groupings for this capture. */
internal class RelationshipPlan private constructor(
    val capture: CompleteDeclarationCapture,
    val mapping: ExpectedRelationshipMapping,
    val groups: List<RelationshipGroup>,
) {
    val footprint = footprint(groups)

    fun prepareNewStore(session: DatabaseSessionEmbedded) {
        if (groups.isNotEmpty()) {
            YouTrackDbRelationshipSchemaPreparation(capture, groups.flatMap { it.selections }, mapping).prepareNewStore(session)
        }
    }

    fun acquireOriginal(
        session: DatabaseSessionEmbedded, work: RelationshipWork? = null, admittedIndexes: Set<String> = emptySet(),
    ): RelationshipScope = RelationshipScope.prepare(this, session, admittedIndexes, work)

    companion object {
        fun create(capture: CompleteDeclarationCapture): RelationshipPlan =
            create(capture, ExpectedRelationshipMapping(capture, RelationshipLabelLayout.DNQ_RUNTIME))

        /** The native plan has consumed the declaration claims, not proved any installed index yet. */
        fun createForMigration(
            capture: CompleteDeclarationCapture, projection: ExpectedRelationshipTarget, indexes: NativeLinkIndexes?,
        ): RelationshipPlan {
            require(capture.indexLinkSlots.keys == indexes?.linkAddresses.orEmpty()) { "Incomplete native index selection" }
            val relationshipTarget = if (indexes != null && projection.indexFields.isNotEmpty())
                projection.copy(indexFields = emptyMap()) else projection
            return create(capture, ExpectedRelationshipMapping(relationshipTarget), indexes != null)
        }

        private fun create(
            capture: CompleteDeclarationCapture, mapping: ExpectedRelationshipMapping, indexesPlanned: Boolean = false,
        ): RelationshipPlan {
            val types = capture.declarations.types
            val contexts = mutableMapOf<String, MutableSet<String>>()
            val remaining = linkedMapOf<LinkSlotId, ExpectedRelationshipBinding>()
            val labels = hashSetOf<String>()
            val bagNames = hashSetOf<String>()
            for (type in types.values) {
                if (type.registrationCategory == NATURAL) {
                    for (owner in type.ancestors + type.name) contexts.getOrPut(owner) { linkedSetOf() }.add(type.name)
                }
                for (end in type.endpoints) {
                    val slot = LinkSlotId(type.name, end.property.kotlinName)
                    require(capture.hasRegisteredRelationshipOrigin(type, end, slot)) {
                        "Unsupported relationship origin for $slot"
                    }
                    val binding = mapping.select(end.property, slot)
                    require(binding.edge.uses.size == 1 && remaining.put(slot, binding) == null &&
                        labels.add(binding.label.lowercase())) { "Competing declared relationship label [${binding.label}]" }
                    for (field in binding.edge.storage) {
                        if (field.role == OUTGOING || field.role == INCOMING) bagNames.add(field.name.lowercase())
                    }
                }
            }
            require(capture.links.keys == remaining.keys && mapping.indexFields.isEmpty()) {
                "Unsupported existing relationship binding"
            }
            for (type in types.values) {
                require(type.name.lowercase() !in labels && type.scalars.none { it.databaseName.lowercase() in bagNames } &&
                    type.indexes.none { index ->
                        index.fields.any { if (it.isProperty) it.databaseName.lowercase() in bagNames else !indexesPlanned }
                    }
                ) { "Competing stock directed relationship declaration on ${type.name}" }
            }
            val groups = buildList {
                while (remaining.isNotEmpty()) {
                    val first = remaining.entries.first().value
                    remaining.remove(first.use.end.slot)
                    val second = first.use.end.declaration.oppositeProperty?.let { other ->
                        requireNotNull(remaining.remove(LinkSlotId(other.owner, other.kotlinName))) {
                            "Missing or competing reciprocal declaration for ${first.use.end.slot}"
                        }
                    }
                    val forward = first.use.end.declaration
                    val source = first.use.source
                    val target = first.use.target
                    require(source in contexts && target in contexts) {
                        "Unsupported relationship endpoints [$source, $target]"
                    }
                    val owners = mapOf(source to contexts.getValue(source), target to contexts.getValue(target))
                    if (second == null) {
                        require(forward.endType == DirectedAssociationEnd && forward.oppositeDatabaseNameOverride == null) {
                            "Expected a directed link without a declared inverse"
                        }
                        add(RelationshipGroup(capture, mapping, first, null, owners))
                    } else {
                        val child = second.use.end.declaration.endType == ChildEnd
                        val primary = if (child) second else first
                        val reciprocal = if (child) first else second
                        checkPair(capture, primary, reciprocal)
                        add(RelationshipGroup(capture, mapping, primary, reciprocal, owners))
                    }
                }
            }
            return RelationshipPlan(capture, mapping, groups)
        }

        private fun checkPair(
            capture: CompleteDeclarationCapture, primary: ExpectedRelationshipBinding, reciprocal: ExpectedRelationshipBinding,
        ) {
            val forward = primary.use.end.declaration
            val reverse = reciprocal.use.end.declaration
            // A modeled child has one parent at most; its parent end may have any of
            // DNQ's single or collection widths, independently of whether either end is required.
            val aggregation = forward.endType == ChildEnd && !forward.cardinality.isMultiple &&
                reverse.endType == ParentEnd
            val ordinary = forward.endType == UndirectedAssociationEnd && reverse.endType == UndirectedAssociationEnd
            require((aggregation || ordinary) && primary.use.target == reciprocal.use.source &&
                reciprocal.use.target == primary.use.source && forward.oppositeProperty == reverse.property &&
                reverse.oppositeProperty == forward.property) { "Unsupported reciprocal relationship binding" }
            fun checkOpposite(end: ExpectedRelationshipBinding, opposite: ExpectedRelationshipBinding) {
                val name = end.use.end.declaration.oppositeDatabaseNameOverride ?: return
                val actual = opposite.use.end.declaration.databaseName
                require(name == actual) {
                    "Conflicting relationship opposite ${opposite.use.source}.$name for ${end.use.end.slot}: " +
                        "the declared stored name is $actual"
                }
            }
            checkOpposite(primary, reciprocal)
            checkOpposite(reciprocal, primary)
            if (!aggregation) return
            for (binding in listOf(primary, reciprocal)) {
                require(capture.declarations.types.getValue(binding.use.source).scalars.none { scalar ->
                    scalar.databaseName.equals(PARENT_TO_CHILD_FIELD, ignoreCase = true) ||
                        scalar.databaseName.equals(CHILD_TO_PARENT_FIELD, ignoreCase = true)
                }) { "Aggregation role fields are reserved on [${binding.use.source}]" }
            }
        }

        fun footprint(groups: Iterable<RelationshipGroup>) = RelationshipFootprint(
            groups.flatMapTo(linkedSetOf()) { it.edgeLabels },
            buildMap<String, MutableSet<String>> {
                for (group in groups) for ((context, fields) in group.fields) {
                    if (context !in group.edgeLabels) getOrPut(context) { linkedSetOf() }.addAll(fields)
                }
            },
        )
    }
}
