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
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.index.PropertyLinkBagSecondaryIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import com.jetbrains.youtrackdb.internal.core.storage.Storage
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndType.ChildEnd
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndType.ParentEnd
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.SchemaFacts
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd
import kotlinx.dnq.util.LinkStorageRole.INCOMING
import kotlinx.dnq.util.LinkStorageRole.OUTGOING

internal data class RelationshipFootprint(
    val edgeLabels: Set<String>,
    val vertexFields: Map<String, Set<String>>,
)

/** Model intent for one unchanged standalone relationship. It grants no storage access. */
internal class ExistingRelationshipMove private constructor(
    private val capture: CompleteDeclarationCapture,
    private val primary: ExpectedRelationshipBinding,
    private val reciprocal: ExpectedRelationshipBinding?,
    private val mapping: ExpectedRelationshipMapping,
    private val layout: RelationshipLabelLayout,
    private val exactStockDirected: Boolean = false,
    private val nativeGroupIndexes: Set<String>? = null,
) {
    val historicalOnly: Boolean get() = mapping.historicalIntent != null
    private val directions = listOfNotNull(primary, reciprocal)
    private val requiredSingleton = primary.use.end.declaration.cardinality == _1
    private val ownership = if (primary.use.end.declaration.endType == ChildEnd) {
        ParentLinks(checkNotNull(reciprocal).use.end.declaration.databaseName, primary.use.end.declaration.databaseName)
    } else null
    val selections: List<RelationshipSchemaSelection> = directions.map {
        RelationshipSchemaSelection(it.use.end.declaration.property, it.use.end.slot)
    }
    val edgeLabels: Set<String> = directions.mapTo(linkedSetOf()) { it.label }
    private val storage = directions.flatMap { it.edge.storage }
    private val bags = storage.filter { it.role == OUTGOING || it.role == INCOMING }
    val vertexFields: Map<String, Set<String>> = bags.groupBy({ it.owner }, { it.name }).mapValues { it.value.toSet() }
    private val nativeGroup get() = nativeGroupIndexes != null
    private val vertexContexts = vertexFields.keys.associateWith { context ->
        if (nativeGroup) capture.declarations.types.values.filter {
            it.registrationCategory == NATURAL && (it.name == context || context in it.ancestors)
        }.mapTo(linkedSetOf()) { it.name } else setOf(context)
    }
    private val fields = buildMap<String, MutableSet<String>> {
        for (field in storage) for (context in vertexContexts[field.owner] ?: setOf(field.owner)) {
            getOrPut(context) { linkedSetOf() }.add(field.name)
        }
    }
    private val classes = fields.keys

    private fun stockVariant(cardinality: AssociationEndCardinality): ExistingRelationshipMove {
        val use = primary.use
        val end = use.end.declaration
        val adjusted = use.copy(end = use.end.copy(declaration = end.copy(cardinality = cardinality)))
        val label = primary.label
        val edge = primary.edge.copy(uses = listOf(adjusted), storage = adjusted.requirements(label))
        val projected = ExpectedRelationshipMapping(
            ExpectedRelationshipTarget(mapOf(label to edge), emptyList(), emptyList(), emptyMap()),
        )
        return ExistingRelationshipMove(capture, projected.select(end.property, use.end.slot),
            null, projected, layout, exactStockDirected = exactStockDirected, nativeGroupIndexes = nativeGroupIndexes)
    }

    /** Metadata-only: a stored predecessor never serves as evidence of actual required coverage. */
    private fun localLayout(session: DatabaseSessionEmbedded): LocalLayout {
        if (!exactStockDirected && !nativeGroup) return LocalLayout(this, acquireOriginal(session))
        val absent = edgeLabels.none { session.schema.getClass(it) != null }
        if (absent) verifyGroupFootprint(session, present = false)
        if (reciprocal != null || primary.use.end.declaration.cardinality.isMultiple) {
            return LocalLayout(this, if (absent) null else acquireOriginal(session))
        }
        val outgoing = bags.single { it.role == OUTGOING }
        val field = session.schema.getClass(outgoing.owner)?.getProperty(outgoing.name)
        if (requiredSingleton && (absent ||
                field != null && field.min == "0" && field.max == "1" && !field.isMandatory && !field.isNotNull)) {
            val optional = stockVariant(_0_1)
            return LocalLayout(optional, if (absent) null else optional.acquireOriginal(session), tightenTo = this)
        }
        if (!requiredSingleton && !absent &&
            field != null && field.min == "1" && field.max == "1" && field.isMandatory && field.isNotNull) {
            val required = stockVariant(_1)
            return LocalLayout(this, required.acquireOriginal(session), relaxFrom = required)
        }
        return LocalLayout(this, if (absent) null else acquireOriginal(session))
    }

    companion object {
        private val edgeKeys = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)

        fun selectHistoricalDirected(
            capture: CompleteDeclarationCapture, owner: String, name: String, target: String,
        ): ExistingRelationshipMove {
            val layout = RelationshipLabelLayout.DNQ_RUNTIME
            require(owner != target && name.isNotBlank()) { "Invalid historical directed link intent" }
            requireConcreteStandalone(capture, owner)
            requireConcreteStandalone(capture, target)
            val current = select(capture, layout)
            val selected = if (current != null) {
                require(current.matchesDirectedSingleton(owner, name, target)) { "Historical link conflicts with the current model" }
                ExistingRelationshipMove(capture, current.primary, null, current.mapping, layout, exactStockDirected = true)
            } else {
                val mapping = ExpectedRelationshipMapping.historicalDirected(owner, name, target)
                val intent = checkNotNull(mapping.historicalIntent)
                ExistingRelationshipMove(capture, mapping.select(intent.declaration, intent.slot), null, mapping,
                    layout, exactStockDirected = true)
            }
            selected.requireUncontestedStockDeclarations()
            return selected
        }

        private fun requireCommitted(session: DatabaseSessionEmbedded) {
            val tx = session.activeTransaction
            check(tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty()) {
                "Relationship evidence requires a clean committed view"
            }
        }

        private fun requireCallerView(session: DatabaseSessionEmbedded, owned: OwnedRelationshipSchema? = null) {
            val tx = session.activeTransaction
            check(session.isActiveOnCurrentThread && tx.isActive &&
                (owned?.isCurrent(session) ?: (session.txSchemaState == null)) &&
                session.effectiveReadAtomicOperation === tx.atomicOperation && !tx.isCallBackProcessingInProgress &&
                session.hooks.isEmpty()) { "Relationship evidence requires the original unfiltered caller view" }
        }

        fun select(
            capture: CompleteDeclarationCapture,
            layout: RelationshipLabelLayout = RelationshipLabelLayout.HISTORICAL_QUALIFIED,
        ): ExistingRelationshipMove? {
            val types = capture.declarations.types
            val ends = types.values.flatMap { type -> type.endpoints.map { type to it } }
            if (ends.isEmpty() && capture.links.isEmpty()) return null
            require(ends.size in 1..2) { "Expected one standalone relationship" }
            val mapping = ExpectedRelationshipMapping(capture, layout)
            val bindings = selectBindings(capture, mapping, layout)
            return selectGroup(capture, mapping, layout, bindings)
        }

        fun selectOperationLocalGroups(
            capture: CompleteDeclarationCapture, admittedIndexes: Set<String> = emptySet(),
        ): OperationLocalGroups {
            val names = admittedIndexes.toSet()
            val layout = RelationshipLabelLayout.DNQ_RUNTIME
            val mapping = ExpectedRelationshipMapping(capture, layout)
            val bindings = selectBindings(capture, mapping, layout, nativeGroup = true)
            val byProperty = bindings.associateBy { it.use.end.declaration.property }
            val remaining = bindings.toMutableSet()
            val plans = buildList {
                for (binding in bindings) {
                    if (!remaining.remove(binding)) continue
                    val opposite = binding.use.end.declaration.oppositeProperty?.let {
                        requireNotNull(byProperty[it]) { "Missing reciprocal declaration for ${binding.use.end.slot}" }
                    }
                    require(opposite == null || remaining.remove(opposite)) {
                        "Competing reciprocal relationship at ${binding.use.end.slot}"
                    }
                    add(selectGroup(capture, mapping, layout, listOfNotNull(binding, opposite), names)
                        .also { it.requireUncontestedStockDeclarations() })
                }
            }
            require(plans.flatMap { it.edgeLabels }.let { labels ->
                labels.map { it.lowercase() }.toSet().size == labels.size
            }) { "Competing declared relationship labels" }
            return OperationLocalGroups(capture, mapping, plans, names)
        }

        private fun ExpectedRelationshipBinding.storedLink() = LocalLink(use.source, use.end.declaration.databaseName, use.target)

        private fun selectScriptGroup(
            capture: CompleteDeclarationCapture, definition: ScriptRelationship, admittedIndexes: Set<String>,
        ): ExistingRelationshipMove {
            val projected = capture.forScriptRelationship(definition)
            val layout = RelationshipLabelLayout.DNQ_RUNTIME
            val mapping = ExpectedRelationshipMapping(projected, layout)
            val bindings = selectBindings(projected, mapping, layout, nativeGroup = true)
            require(bindings.size == if (definition.reverse == null) 1 else 2) {
                "Invalid script relationship [${definition.forward.owner}.${definition.forward.name}]"
            }
            return selectGroup(projected, mapping, layout, bindings, admittedIndexes)
                .also { it.requireUncontestedStockDeclarations() }
        }

        private fun selectBindings(
            capture: CompleteDeclarationCapture, mapping: ExpectedRelationshipMapping, layout: RelationshipLabelLayout,
            nativeGroup: Boolean = false,
        ): List<ExpectedRelationshipBinding> {
            val ends = capture.declarations.types.values.flatMap { type -> type.endpoints.map { type to it } }
            val bindings = ends.map { (type, end) ->
                val slot = LinkSlotId(type.name, end.property.kotlinName)
                if (!nativeGroup) requireConcreteStandalone(capture, type.name)
                require(end.registrationCategory == NATURAL && end.installedExtension == null &&
                    end.property.owner == type.name) { "Unsupported existing relationship end $slot" }
                mapping.select(end.property, slot).also {
                    require(it.edge.uses.size == 1 && (nativeGroup || it.use.effectiveSources == setOf(type.name)) &&
                        it.indexFields.isEmpty()) { "Ambiguous or indexed relationship end $slot" }
                    if (layout == RelationshipLabelLayout.DNQ_RUNTIME || end.endType == DirectedAssociationEnd) {
                        val origin = requireNotNull(it.use.provenance) { "Missing relationship origin for $slot" }
                        require(origin.declaringType == type.name && origin.delegateTargetCategory == NATURAL &&
                            origin.installedPluginOrdinals.isEmpty()) { "Unsupported relationship origin for $slot" }
                    }
                }
            }
            require(capture.links.keys == bindings.mapTo(hashSetOf()) { it.use.end.slot } && mapping.indexFields.isEmpty()) {
                "Unsupported existing relationship binding"
            }
            return bindings
        }

        private fun selectGroup(
            capture: CompleteDeclarationCapture, mapping: ExpectedRelationshipMapping, layout: RelationshipLabelLayout,
            bindings: List<ExpectedRelationshipBinding>, nativeGroupIndexes: Set<String>? = null,
        ): ExistingRelationshipMove {
            val types = capture.declarations.types
            val child = bindings.singleOrNull {
                it.use.end.declaration.endType == ChildEnd && it.use.end.declaration.cardinality == _1
            }
            val primary = requireNotNull(
                child ?: bindings.singleOrNull { it.use.end.declaration.cardinality == _0_1 }
                    ?: bindings.takeIf { ends ->
                        ends.all { it.use.end.declaration.cardinality == _0_n } ||
                            ends.all { it.use.end.declaration.cardinality == _0_1 }
                    }?.minBy { it.use.source }
                    ?: bindings.singleOrNull()?.takeIf { it.use.end.declaration.cardinality == _1 }
                    ?: bindings.takeIf { nativeGroupIndexes != null }?.minBy { it.use.end.slot.host }
            ) { "Expected a supported singleton or optional-many relationship" }
            val forward = primary.use.end.declaration
            val reciprocal = bindings.singleOrNull { it !== primary }
            require(!primary.use.source.equals(primary.use.target, ignoreCase = true)) { "Unsupported existing relationship binding" }
            if (reciprocal == null) {
                if (nativeGroupIndexes == null) requireConcreteStandalone(capture, primary.use.target)
                else require(types[primary.use.target]?.registrationCategory == NATURAL) {
                    "Missing modeled relationship endpoint [${primary.use.target}]"
                }
                require(forward.endType == DirectedAssociationEnd && forward.oppositeProperty == null &&
                    forward.oppositeDatabaseNameOverride == null) {
                    "Expected a directed link without a declared inverse"
                }
            } else {
                val reverse = reciprocal.use.end.declaration
                val aggregation = primary === child && reverse.endType == ParentEnd && reverse.cardinality == _0_n
                val ordinary = forward.endType == UndirectedAssociationEnd && reverse.endType == UndirectedAssociationEnd &&
                    (nativeGroupIndexes != null || reverse.cardinality == _0_n || reverse.cardinality == _0_1)
                require((aggregation || ordinary) && primary.use.target == reciprocal.use.source &&
                    reciprocal.use.target == primary.use.source && forward.oppositeProperty == reverse.property &&
                    reverse.oppositeProperty == forward.property) { "Unsupported reciprocal relationship binding" }
                if (aggregation) {
                    require((forward.oppositeDatabaseNameOverride == null || forward.oppositeDatabaseNameOverride == reverse.databaseName) &&
                        (reverse.oppositeDatabaseNameOverride == null || reverse.oppositeDatabaseNameOverride == forward.databaseName)) {
                        "Conflicting aggregation role names"
                    }
                    for (binding in bindings) {
                        require(types.getValue(binding.use.source).scalars.none { scalar ->
                            scalar.databaseName.equals(PARENT_TO_CHILD_FIELD, ignoreCase = true) ||
                                scalar.databaseName.equals(CHILD_TO_PARENT_FIELD, ignoreCase = true)
                        }) { "Aggregation role fields are reserved on [${binding.use.source}]" }
                    }
                }
            }
            require((reciprocal == null || !primary.label.equals(reciprocal.label, ignoreCase = true)) && types.keys.none {
                it.equals(primary.label, ignoreCase = true) || reciprocal != null && it.equals(reciprocal.label, ignoreCase = true)
            }) { "Competing declared relationship label" }
            val legacyStock = nativeGroupIndexes != null && reciprocal == null && !forward.cardinality.isMultiple &&
                forward.databaseNameOverride == null && forward.property.kotlinName == forward.databaseName &&
                listOf(primary.use.source, primary.use.target).all { isConcreteStandalone(capture, it) }
            return ExistingRelationshipMove(capture, primary, reciprocal, mapping, layout,
                exactStockDirected = legacyStock, nativeGroupIndexes = nativeGroupIndexes)
        }

        private fun relationshipFootprint(plans: Iterable<ExistingRelationshipMove>) = RelationshipFootprint(
            plans.flatMapTo(linkedSetOf()) { it.edgeLabels },
            // Scalar comparison sees effective properties, including every inherited adjacency.
            buildMap<String, MutableSet<String>> {
                for (plan in plans) for ((context, fields) in plan.fields) {
                    if (context !in plan.edgeLabels) getOrPut(context) { linkedSetOf() }.addAll(fields)
                }
            },
        )

        private fun isConcreteStandalone(capture: CompleteDeclarationCapture, name: String): Boolean {
            val types = capture.declarations.types
            val type = types[name] ?: return false
            return type.registrationCategory == NATURAL && !type.isAbstract && type.ancestors.isEmpty() &&
                types.values.none { name in it.ancestors }
        }

        private fun requireConcreteStandalone(capture: CompleteDeclarationCapture, name: String) {
            require(name in capture.declarations.types) { "Missing modeled relationship endpoint [$name]" }
            require(isConcreteStandalone(capture, name)) { "Unsupported existing relationship endpoint [$name]" }
        }
    }

    internal interface OperationLocalAccess {
        fun linkedRow(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, definition: ScriptRelationship? = null,
        ): VertexEntityImpl?

        fun linkedRows(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, definition: ScriptRelationship? = null,
        ): List<VertexEntityImpl>

        fun setLink(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl?,
            definition: ScriptRelationship? = null,
        )

        fun addLink(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl,
            definition: ScriptRelationship? = null,
        )

        fun removeLink(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl,
            definition: ScriptRelationship? = null,
        )

        fun finish()
    }

    internal class OperationLocalGroups internal constructor(
        private val capture: CompleteDeclarationCapture,
        private val mapping: ExpectedRelationshipMapping,
        private val plans: List<ExistingRelationshipMove>,
        private val admittedIndexes: Set<String>,
    ) {
        val footprint = relationshipFootprint(plans)

        fun prepareNewStore(session: DatabaseSessionEmbedded) {
            if (plans.isNotEmpty()) {
                YouTrackDbRelationshipSchemaPreparation(capture, plans.flatMap { it.selections }, mapping).prepareNewStore(session)
            }
        }

        fun acquireOriginal(session: DatabaseSessionEmbedded): OperationLocalScope {
            requireCommitted(session)
            requireCallerView(session)
            return OperationLocalScope(capture, mapping, plans.map { it.localLayout(session) }, session.storage, footprint, admittedIndexes)
        }
    }

    internal data class LocalLayout(
        val plan: ExistingRelationshipMove, val installed: Installed?,
        val tightenTo: ExistingRelationshipMove? = null, val relaxFrom: ExistingRelationshipMove? = null,
    )

    internal class OperationLocalScope internal constructor(
        private val capture: CompleteDeclarationCapture,
        private val mapping: ExpectedRelationshipMapping,
        private val bindings: List<LocalLayout>,
        private val storage: Storage,
        footprint: RelationshipFootprint,
        private val admittedIndexes: Set<String>,
    ) {
        val needsFinalization = bindings.any { it.tightenTo != null }
        val needsRelaxation = bindings.any { it.relaxFrom != null }
        private var preparedSchema: OwnedRelationshipSchema? = null
        val hasAbsent = bindings.any { it.installed == null }
        val installedFootprint = if (!hasAbsent) footprint else
            bindings.mapNotNull { (plan, installed) -> if (installed == null) null else plan }
                .takeIf { it.isNotEmpty() }?.let(::relationshipFootprint)

        /** Called before any writer DDL. Only the known scalar relaxation callback may run before link relaxation. */
        fun prepareWriter(session: DatabaseSessionEmbedded, relaxScalars: ((DatabaseSessionEmbedded) -> Unit)? = null) {
            check(session.storage === storage && preparedSchema == null) { "Wrong target or already prepared relationship writer" }
            require(needsRelaxation || relaxScalars != null) { "No schema relaxation requested" }
            requireCommitted(session)
            requireCallerView(session)
            val owned = OwnedRelationshipSchema(session)
            if (relaxScalars != null) {
                owned.applyKnownChanges { relaxScalars(session) }
                requireCommitted(session)
                requireCallerView(session, owned)
            }
            for (binding in bindings) {
                val prior = binding.relaxFrom ?: continue
                val installed = checkNotNull(binding.installed)
                installed.verifyBinding(prior.observeBound(session))
                val outgoing = binding.plan.bags.single { it.role == OUTGOING }
                owned.applyKnownChanges { setOutgoingBounds(session, outgoing, required = false) }
                requireCallerView(session, owned)
                installed.verifyRelaxation(binding.plan.observeBound(session), outgoing)
            }
            preparedSchema = owned
        }

        fun open(session: DatabaseSessionEmbedded, work: RelationshipWork? = null): OperationLocalAccess {
            check(session.storage === storage) { "Wrong operation-local relationship target" }
            val owned = preparedSchema
            check(!needsRelaxation || owned != null) { "Relationship writer has not prepared required relaxation" }
            requireCallerView(session, owned)
            val schema = owned ?: OwnedRelationshipSchema(session)
            schema.work = work
            return LocalOperations(capture, mapping, bindings, session, schema, admittedIndexes)
        }
    }

    private data class LocalLink(val owner: String, val name: String, val target: String)
    private data class LocalEnd(
        val plan: ExistingRelationshipMove,
        val end: ExpectedRelationshipBinding,
        val cardinality: AssociationEndCardinality = end.use.end.declaration.cardinality,
    )

    private fun matches(definition: ScriptRelationship): Boolean {
        fun matchesEnd(end: ScriptRelationshipEnd, target: String) = directions.any {
            val declaration = it.use.end.declaration
            it.use.source == end.owner && it.use.target == target && declaration.databaseName == end.name &&
                declaration.cardinality == end.cardinality && declaration.endType == definition.role(end)
        }
        val reverse = definition.reverse
        return (reverse == null) == (reciprocal == null) && matchesEnd(definition.forward, definition.target) &&
            (reverse == null || matchesEnd(reverse, definition.forward.owner))
    }
    private enum class LocalEdit { SET, ADD, REMOVE }

    private class LocalOperations(
        private val capture: CompleteDeclarationCapture,
        private val mapping: ExpectedRelationshipMapping,
        layouts: List<LocalLayout>,
        private val session: DatabaseSessionEmbedded,
        private val schema: OwnedRelationshipSchema,
        private val admittedIndexes: Set<String>,
    ) : OperationLocalAccess {
        private val tx = session.activeTransaction
        private val original = layouts.associateBy { it.plan }
        private val current = buildMap {
            for ((plan) in layouts) for (binding in plan.directions) {
                val end = binding.use.end.declaration
                for (owner in binding.use.effectiveSources) {
                    val key = LocalLink(owner, end.databaseName, binding.use.target)
                    check(put(key, LocalEnd(plan, binding)) == null) { "Ambiguous current relationship [$owner.${end.databaseName}]" }
                }
            }
        }
        private val historical = mutableMapOf<LocalLink, LocalEnd>()
        private val scriptGroups = mutableMapOf<ScriptRelationship, ExistingRelationshipMove>()
        private val active = mutableMapOf<ExistingRelationshipMove, LocalBinding>()
        private val activeLabels = hashSetOf<String>()
        private var finished = false

        private fun guard() {
            check(!finished && schema.isCurrent(session) && session.isActiveOnCurrentThread &&
                !tx.isCallBackProcessingInProgress && session.hooks.isEmpty()) {
                "Operation-local relationships lost the owned writer view"
            }
        }

        private fun resolve(link: LocalLink, multiple: Boolean, definition: ScriptRelationship?): LocalEnd {
            guard()
            val resolved = if (definition != null) resolveScript(link, definition)
            else current[link] ?: historical.getOrPut(link) {
                val (owner, name, target) = link
                val ownerType = capture.declarations.types[owner]
                val visible = ownerType?.let { it.ancestors + owner }.orEmpty()
                require(!multiple && name.isNotBlank() && visible.none { type ->
                    capture.declarations.types.getValue(type).endpoints.any {
                        it.databaseName.equals(name, ignoreCase = true) || it.property.kotlinName.equals(name, ignoreCase = true)
                    }
                }) { "No exact declared relationship [$owner.$name]" }
                val label = edgeClassName(name)
                require(mapping.hasNoClaimOn(label)) { "Historical link conflicts with the current model [$owner.$name]" }
                require(session.schema.getClass(label) != null) { "No installed historical link [$owner.$name]" }
                for (endpoint in listOf(owner, target)) {
                    requireConcreteStandalone(capture, endpoint)
                    require(capture.declarations.types.keys.count { it.equals(endpoint, ignoreCase = true) } == 1) {
                        "Competing directed endpoint class [$endpoint]"
                    }
                }
                // A historical singleton and the equivalent explicit definition must share pending edits.
                resolveScript(link, ScriptRelationship(ScriptRelationshipEnd(owner, name, _0_1), target))
            }
            require(resolved.cardinality.isMultiple == multiple) {
                "Wrong cardinality for typed relationship [${link.owner}.${link.name}]"
            }
            return resolved
        }

        private fun resolveScript(link: LocalLink, definition: ScriptRelationship): LocalEnd {
            val plan = scriptGroups.getOrPut(definition) { selectScript(definition) }
            val end = plan.directions.single { it.use.source == link.owner }
            val selected = if (link.owner == definition.forward.owner) definition.forward else checkNotNull(definition.reverse)
            return LocalEnd(plan, end, selected.cardinality)
        }

        private fun selectScript(definition: ScriptRelationship): ExistingRelationshipMove {
            val (owner, name) = definition.forward
            val candidate = current[LocalLink(owner, name, definition.target)]?.plan
            if (candidate != null && (candidate.matches(definition) ||
                    original.getValue(candidate).tightenTo?.matches(definition) == true)) return candidate

            val declared = selectScriptGroup(capture, definition, admittedIndexes)

            val overlaps = original.values.filter { layout ->
                layout.plan.edgeLabels.any { label -> declared.edgeLabels.any { it.equals(label, ignoreCase = true) } }
            }
            if (overlaps.isNotEmpty()) {
                // A retained pair may extend one unchanged current directed end. It cannot replace a
                // modeled inverse, invent a pair between two current groups, or share pending DDL.
                val surviving = overlaps.singleOrNull()
                val end = surviving?.plan?.directions?.singleOrNull()
                require(surviving != null && surviving.installed != null && surviving.tightenTo == null &&
                    surviving.relaxFrom == null && end != null && declared.reciprocal != null &&
                    declared.directions.any { it.storedLink() == end.storedLink() &&
                        it.use.end.declaration.cardinality == end.use.end.declaration.cardinality }) {
                    "Script relationship conflicts with current ownership of ${declared.edgeLabels}"
                }
            }
            return declared
        }

        private fun operand(row: VertexEntityImpl, type: String) {
            require(row.boundedToSession === session && row.identity.isPersistent && tx.loadRecord(row.identity) === row) {
                "Foreign or stale operation-local operand at ${row.identity}"
            }
            val actual = capture.declarations.types[row.getImmutableSchemaClass(session)?.name]
            require(actual?.registrationCategory == NATURAL && !actual.isAbstract &&
                (type == actual.name || type in actual.ancestors)) {
                "Wrong-type operation-local operand at ${row.identity}; expected [$type]"
            }
        }

        private fun bind(plan: ExistingRelationshipMove, write: Boolean): LocalBinding? {
            active[plan]?.let { return it }
            for (label in plan.edgeLabels) {
                check(label.lowercase() !in activeLabels) { "Conflicting active relationship writer for [$label]" }
            }
            val declared = original[plan]
            val installed = declared?.installed
            val absent = declared != null && installed == null
            val layout = if (absent) {
                // Preflight proved the layout absent; DNQ reserves its native field names.
                if (!write) return null
                plan.prepareNewStore(session)
                for (label in plan.edgeLabels) {
                    check(schema.ownsTransaction(session)) { "Relationship layout lost the owned writer" }
                    session.schema.getClass(label).createIndex(legacyIndexName(label, edgeKeys, unique = true),
                        SchemaClass.INDEX_TYPE.UNIQUE, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
                }
                schema.claimNewLayout(plan.edgeLabels).also { guard() }
            } else null
            if (layout != null || declared == null) plan.observeBound(session, layout)
            return LocalBinding(plan, session, schema, layout, tighten = declared?.tightenTo != null).also { binding ->
                active[plan] = binding
                for (label in plan.edgeLabels) activeLabels.add(label.lowercase())
            }
        }

        private fun read(
            link: LocalLink, source: VertexEntityImpl, multiple: Boolean, definition: ScriptRelationship?,
        ): Collection<BoundRelationshipEdge> {
            val (plan, end) = resolve(link, multiple, definition)
            operand(source, link.owner)
            return bind(plan, write = false)?.read(source, end).orEmpty()
        }

        private fun edit(
            link: LocalLink, source: VertexEntityImpl, target: VertexEntityImpl?, operation: LocalEdit,
            definition: ScriptRelationship?,
        ) {
            val (plan, end, cardinality) = resolve(link, multiple = operation != LocalEdit.SET, definition = definition)
            operand(source, link.owner)
            if (target == null) {
                val declared = original[plan]
                require(operation == LocalEdit.SET && cardinality == _0_1 &&
                    (declared == null || declared.installed != null)) {
                    "Clearing requires an installed optional singleton [${link.owner}.${link.name}]"
                }
            } else operand(target, link.target)
            checkNotNull(bind(plan, write = target != null)).edit(source, target, end, operation)
        }

        override fun linkedRow(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, definition: ScriptRelationship?,
        ): VertexEntityImpl? = read(LocalLink(owner, name, targetType), source, multiple = false, definition = definition)
            .singleOrNull()?.target

        override fun linkedRows(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, definition: ScriptRelationship?,
        ): List<VertexEntityImpl> = read(LocalLink(owner, name, targetType), source, multiple = true, definition = definition)
            .map { it.target }

        override fun setLink(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl?,
            definition: ScriptRelationship?,
        ) = edit(LocalLink(owner, name, targetType), source, target, LocalEdit.SET, definition)

        override fun addLink(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl,
            definition: ScriptRelationship?,
        ) = edit(LocalLink(owner, name, targetType), source, target, LocalEdit.ADD, definition)

        override fun removeLink(
            owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl,
            definition: ScriptRelationship?,
        ) = edit(LocalLink(owner, name, targetType), source, target, LocalEdit.REMOVE, definition)

        override fun finish() {
            guard()
            for ((plan, installed, tightenTo) in original.values) {
                if (installed == null || tightenTo != null) bind(plan, write = true)
            }
            finished = true
            for ((plan, _, tightenTo) in original.values) {
                if (tightenTo != null) active.getValue(plan).tighten(tightenTo)
            }
        }
    }

    private class LocalBinding(
        private val plan: ExistingRelationshipMove, session: DatabaseSessionEmbedded,
        private val schema: OwnedRelationshipSchema, layout: OwnedNewRelationshipLayout?, tighten: Boolean,
    ) {
        private val view = YouTrackDbBoundRelationshipView.prepare(
            session, plan.capture, plan.selections, mapping = plan.mapping, ownedSchema = schema, newLayout = layout,
        )
        private val writer = YouTrackDbRelationshipWriter(session)
        private val changedSources = if (tighten) mutableSetOf<VertexEntityImpl>() else null

        fun read(row: VertexEntityImpl, end: ExpectedRelationshipBinding): Collection<BoundRelationshipEdge> {
            val edges = view.readOutgoing(row, end.use.end.slot)
            val inverse = if (end === plan.primary) plan.reciprocal else plan.primary
            val roles = plan.ownership
            if (roles != null && end === plan.primary) verifyParent(row, roles)
            if (inverse != null) for (edge in edges) {
                view.visitPeer()
                val reverse = view.peer(edge.target, inverse.use.end.slot, row)
                require(reverse != null && reverse.rid != edge.rid) { "Missing reciprocal relationship for ${edge.rid}" }
                if (roles != null && end !== plan.primary) verifyParent(edge.target, roles)
            }
            return edges
        }

        fun edit(source: VertexEntityImpl, target: VertexEntityImpl?, end: ExpectedRelationshipBinding, operation: LocalEdit) {
            val slot = end.use.end.slot
            val edit = when (operation) {
                LocalEdit.SET -> YouTrackDbRelationshipEditPlan.set(view, source, slot, target)
                LocalEdit.ADD -> YouTrackDbRelationshipEditPlan.add(view, source, slot, checkNotNull(target), allowExisting = true)
                LocalEdit.REMOVE -> YouTrackDbRelationshipEditPlan.remove(view, source, slot, checkNotNull(target))
            }
            writer.apply(edit)
            schema.changed()
            schema.work?.let { it.operations += edit.additions.size + edit.removals.size }
            changedSources?.let { touched ->
                for (edge in edit.removals) touched.add(edge.source)
                for (edge in edit.additions) touched.add(edge.source)
            }
        }

        fun tighten(required: ExistingRelationshipMove) {
            val session = view.session
            val slot = plan.primary.use.end.slot
            if (changedSources != null) for (row in changedSources) {
                check(view.countUpTo(row, slot, 1) != 0) { "Missing required link $slot on ${row.identity}" }
            }
            val outgoing = required.bags.single { it.role == OUTGOING }
            schema.applyKnownChanges { setOutgoingBounds(session, outgoing, required = true) }
        }
    }

    internal data class BindingFacts(val schema: SchemaFacts, val collections: Map<String, Set<Int>>) {
        fun withBounds(outgoing: ExpectedLinkStorage, required: Boolean): BindingFacts {
            val property = schema.classes.getValue(outgoing.owner).declared.getValue(outgoing.name)
            val bound = property.copy(min = if (required) "1" else "0", mandatory = required, notNull = required)
            val entry = outgoing.name to bound
            // One declaration changes every lookup that resolves to it, but not a shadowing field.
            val classes = schema.classes.mapValues { (name, row) ->
                when {
                    name == outgoing.owner -> row.copy(declared = row.declared + entry, effective = row.effective + entry)
                    row.effective[outgoing.name]?.owner == outgoing.owner -> row.copy(effective = row.effective + entry)
                    else -> row
                }
            }
            return copy(schema = schema.copy(classes = classes))
        }
    }

    private fun matchesDirectedSingleton(
        owner: String, name: String, target: String, cardinality: AssociationEndCardinality = _0_1,
    ): Boolean {
        val end = primary.use.end.declaration
        return layout == RelationshipLabelLayout.DNQ_RUNTIME && reciprocal == null && end.endType == DirectedAssociationEnd &&
            end.cardinality == cardinality && primary.use.source == owner && end.databaseName == name && primary.use.target == target
    }

    private fun stockField(name: String): Boolean =
        bags.any { name.equals(it.name, ignoreCase = true) }

    private fun requireUncontestedStockDeclarations() {
        require(capture.declarations.types.values.none { type ->
            edgeLabels.any { type.name.equals(it, ignoreCase = true) } ||
                type.scalars.any { scalar -> stockField(scalar.databaseName) } ||
                type.indexes.any { index -> index.fields.any { !it.isProperty || stockField(it.databaseName) } }
        }) { "Competing stock directed relationship declaration" }
    }

    /** Catalog proof only: no endpoint rows or index entries are opened for absent or unchanged startup. */
    private fun verifyGroupFootprint(session: DatabaseSessionEmbedded, present: Boolean) {
        val schema = session.schema
        val scope = if (historicalOnly) "historical" else "directed"
        for ((_, contexts) in vertexContexts) for (name in contexts) {
            val type = capture.declarations.types.getValue(name)
            val cls = schema.getClass(name)
            val parent = type.ancestors.lastOrNull() ?: "V"
            val bases = cls?.superClassesNames
            // DNQ can use concrete storage for a Kotlin-abstract base, but not the reverse.
            check(cls != null && cls.name == name && cls.isVertexType && (!cls.isAbstract || type.isAbstract) &&
                (cls.isAbstract || cls.collectionIds.isNotEmpty()) &&
                (bases?.singleOrNull() == parent || parent != "V" && bases?.size == 2 && "V" in bases && parent in bases)) {
                "Invalid $scope endpoint class [$name]"
            }
        }
        for (cls in schema.classes) {
            val label = edgeLabels.firstOrNull { it.equals(cls.name, ignoreCase = true) }
            check(label == null || present && cls.name == label) { "Competing $scope edge class [${cls.name}]" }
            check(cls.name in fields && cls.name !in edgeLabels ||
                cls.superClassesNames.none { it in fields }) { "Competing $scope subclass [${cls.name}]" }
            for (property in cls.declaredProperties) {
                if (!stockField(property.name) && edgeLabels.none { it.equals(property.linkedClass?.name, ignoreCase = true) }) continue
                check(present && bags.any { it.owner == cls.name && it.name == property.name }) {
                    "Unexpected $scope field [${cls.name}.${property.name}]"
                }
            }
        }

        val stock = edgeLabels.associateBy { legacyIndexName(it, edgeKeys, unique = true) }
        val outgoing = bags.filter { it.role == OUTGOING }.associateBy { it.name }
        val found = hashSetOf<String>()
        for (index in session.sharedContext.indexManager.getIndexes(session)) {
            val definition = index.definition
            val stockName = stock.keys.firstOrNull { it.equals(index.name, ignoreCase = true) }
            val edgeOwner = edgeLabels.any { it.equals(definition?.className, ignoreCase = true) }
            val keys = definition?.properties.orEmpty().map(IndexDefinitionFactory::extractFieldName)
            if (stockName == null && !edgeOwner && keys.none(::stockField)) continue

            // The caller has independently verified the whole definition; a name never admits an incoming
            // bag, wrong source class, or the backing of an absent relationship.
            if (present && stockName == null && !edgeOwner && index.name in nativeGroupIndexes.orEmpty() &&
                definition != null && admittedOutgoing(keys, definition.className,
                    (definition as? CompositeIndexDefinition)?.indexDefinitions ?: listOf(definition), outgoing)) continue

            check(present && stockName != null && stockName == index.name && found.add(index.name) &&
                index.type == SchemaClass.INDEX_TYPE.UNIQUE.name && definition != null && definition.className == stock[stockName] &&
                definition.properties == edgeKeys && definition.types.size == edgeKeys.size &&
                definition.types.all { it == PropertyTypeInternal.LINK }) { "Unexpected $scope relationship index [${index.name}]" }
        }
        if (exactStockDirected) {
            val expected = stock.keys.single()
            check((expected in found) == present) { "Missing stock $scope relationship index [$expected]" }
        }
    }

    private fun admittedOutgoing(
        fields: List<String>, context: String?, components: List<IndexDefinition>,
        outgoing: Map<String, ExpectedLinkStorage>,
    ): Boolean = fields.size == components.size && fields.indices.all { position ->
        val field = fields[position]
        !stockField(field) || outgoing[field]?.let { bag ->
            context != null && context in vertexContexts.getValue(bag.owner) && components[position] is PropertyLinkBagSecondaryIndexDefinition
        } == true
    }

    private fun observe(session: DatabaseSessionEmbedded): BindingFacts {
        requireCallerView(session)
        return observeBound(session)
    }

    /** Caller supplies the normal committed-schema guard or the private newly owned layout guard. */
    private fun observeBound(session: DatabaseSessionEmbedded, owned: OwnedNewRelationshipLayout? = null): BindingFacts {
        val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
        for ((selection, direction) in selections.zip(directions)) {
            fun bind(source: String, target: String? = null) {
                when (val bound = binder.bind(session, selection, source, target)) {
                    is RelationshipOperationCheck.Prepared -> Unit
                    is RelationshipOperationCheck.Rejected -> error("${bound.failure} ${bound.context}: ${bound.reason}")
                }
            }
            for (source in vertexContexts.getValue(direction.use.source)) bind(source)
            for (target in vertexContexts.getValue(direction.use.target)) {
                if (target != direction.use.target) bind(direction.use.source, target)
            }
        }
        val schema = session.schema
        if (nativeGroup || exactStockDirected) verifyGroupFootprint(session, present = true)
        if (!nativeGroup || ownership != null) for (cls in schema.classes) {
            if (!nativeGroup) {
                check(cls.superClassesNames.none { it in classes }) { "Competing relationship subclass [${cls.name}]" }
                for (bag in bags) {
                    check(cls.name == bag.owner || !cls.existsProperty(bag.name)) {
                        "Competing relationship field [${cls.name}.${bag.name}]"
                    }
                }
            }
            if (ownership != null && cls.name in fields && cls.name !in edgeLabels) {
                check(!cls.existsProperty(PARENT_TO_CHILD_FIELD) && !cls.existsProperty(CHILD_TO_PARENT_FIELD)) {
                    "Unexpected declared aggregation roles on [${cls.name}]"
                }
            }
        }
        val reader = YouTrackDbRelationshipEvidenceReader()
        val facts = reader.readSchemaFields(session, fields, primary.label)
        if (nativeGroup || reciprocal == null || primary.use.end.declaration.cardinality.isMultiple ||
            reciprocal.use.end.declaration.cardinality == _0_1 || ownership != null) for (field in storage) {
            val installed = schema.getClass(field.owner).getProperty(field.name)
            check(!installed.isReadonly && installed.regexp == null && installed.defaultValue == null &&
                (field.bounds != null || installed.min == null && installed.max == null &&
                    !installed.isMandatory && !installed.isNotNull)) {
                "Unsupported relationship constraints: ${field.owner}.${field.name}"
            }
        }
        for (bag in bags) if (bag.role == INCOMING) {
            val field = facts.classes.getValue(bag.owner).declared.getValue(bag.name)
            check(field.min == null && field.max == null && !field.mandatory && !field.notNull) {
                "Incompatible incoming bounds on [${bag.owner}.${bag.name}]"
            }
        }
        val collections = classes.associateWith { name ->
            val cls = checkNotNull(schema.getClass(name))
            check(if (name in edgeLabels) cls.isEdgeType && cls.collectionIds.isNotEmpty()
                else cls.isVertexType && (cls.isAbstract || cls.collectionIds.isNotEmpty())) {
                "Missing concrete relationship extent for [$name]"
            }
            val ids = if (cls.isAbstract) emptySet() else cls.collectionIds.toSet()
            ids.also {
                check(ids.all {
                    if (owned != null && name in owned.labels) owned.ownsCollection(session, name, it)
                    else it >= 0 && schema.getClassByCollectionId(it)?.name == name
                }) {
                    "Unknown relationship extent owner for [$name]: collections=$ids, reverse=" +
                        ids.associateWith { schema.getClassByCollectionId(it)?.name } + ", claims=" +
                        schema.classes.filter { cls -> cls.collectionIds.any { it in ids } }.map { it.name }
                }
            }
        }
        return BindingFacts(facts, collections)
    }

    /** Only for a runner-proven fresh target. Uses exactly the same physical projection as original binding. */
    fun prepareNewStore(session: DatabaseSessionEmbedded) {
        check(!historicalOnly) { "Historical intent cannot provision a relationship" }
        YouTrackDbRelationshipSchemaPreparation(capture, selections, mapping).prepareNewStore(session)
    }

    /** The runner owns launcher exclusion and calls this before any preparation or script. */
    fun acquireOriginal(session: DatabaseSessionEmbedded): Installed = Installed(session)

    /** Null grants no operation: only a retained-only intent may be wholly absent from the committed catalog. */
    fun acquireOriginalOrAbsent(session: DatabaseSessionEmbedded): Installed? {
        if (!historicalOnly) return acquireOriginal(session)
        requireCommitted(session)
        requireCallerView(session)
        if (session.schema.getClass(primary.label) != null) return acquireOriginal(session)
        verifyGroupFootprint(session, present = false)
        return null
    }

    inner class Installed internal constructor(session: DatabaseSessionEmbedded) {
        private val original = run {
            requireCommitted(session)
            observe(session)
        }

        internal fun verifyBinding(current: BindingFacts) {
            check(current == original) { "Installed relationship binding changed since original preflight" }
        }

        internal fun verifyRelaxation(current: BindingFacts, outgoing: ExpectedLinkStorage) {
            check(current == original.withBounds(outgoing, required = false)) {
                "Relationship relaxation changed more than its outgoing bounds"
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

private fun setOutgoingBounds(session: DatabaseSessionEmbedded, outgoing: ExpectedLinkStorage, required: Boolean) {
    val tx = session.activeTransaction
    val atomic = checkNotNull(tx.atomicOperation) { "Relationship bounds change needs an owned writable transaction" }
    fun requireCustody() {
        check(session.isActiveOnCurrentThread && session.activeTransactionOrNull === tx && tx.isActive &&
            tx.atomicOperation === atomic && session.effectiveReadAtomicOperation === atomic &&
            !tx.isCallBackProcessingInProgress) { "Relationship bounds change lost the caller transaction" }
    }
    val property = session.schema.getClass(outgoing.owner).getProperty(outgoing.name)
    property.setMin(if (required) "1" else "0")
    requireCustody()
    property.setMandatory(required)
    requireCustody()
    property.setNotNull(required)
    requireCustody()
}

