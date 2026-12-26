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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.index.PropertyLinkBagSecondaryIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import com.jetbrains.youtrackdb.internal.core.storage.Storage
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
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Property
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.SchemaFacts
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.migration.ScriptRelationship
import kotlinx.dnq.migration.ScriptRelationshipEnd
import kotlinx.dnq.util.LinkStorageRole.INCOMING
import kotlinx.dnq.util.LinkStorageRole.OUTGOING
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat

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
    private val collectionOnly = primary.use.end.declaration.cardinality == _0_n
    private val directedCollection = collectionOnly && reciprocal == null
    private val requiredSingleton = primary.use.end.declaration.cardinality == _1
    private val singletonCardinality = if (requiredSingleton) _1 else _0_1
    private val ownership = if (primary.use.end.declaration.endType == ChildEnd) {
        ParentLinks(checkNotNull(reciprocal).use.end.declaration.databaseName, primary.use.end.declaration.databaseName)
    } else null
    private val replacementOnly = reciprocal?.use?.end?.declaration?.cardinality == _0_1
    // Four nonnegative Int/Long coordinate pairs need at most 4 × (1+6+1+13) chars.
    // With the kind and two hex digests, the replacement receipt fits the existing 256-char bound.
    private val receiptRadix = if (replacementOnly) 36 else 10
    val selections: List<RelationshipSchemaSelection> = directions.map {
        RelationshipSchemaSelection(it.use.end.declaration.property, it.use.end.slot)
    }
    val edgeLabels: Set<String> = directions.mapTo(linkedSetOf()) { it.label }
    private val receiptKind = when {
        replacementOnly -> "1-replace"
        directedCollection -> "1-directed-removal"
        collectionOnly -> "1-removal"
        ownership != null -> "1-aggregation"
        requiredSingleton -> "1-directed-required"
        reciprocal == null -> "1-directed"
        else -> "1"
    }
    private val additionReceiptKind = if (directedCollection) "1-directed-add" else "1-reciprocal-add"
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

    private fun directedContents(binding: ExpectedRelationshipBinding = primary): PreparedDirectedLinkContents {
        val storage = binding.edge.storage
        return PreparedDirectedLinkContents(binding.label, storage.single { it.role == OUTGOING },
            storage.single { it.role == INCOMING }, ::stockField, vertexContexts) { owner, name ->
            bags.any { it.name == name && owner in vertexContexts.getValue(it.owner) }
        }
    }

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
        const val MAX_RECEIPT_LENGTH = 256
        private val edgeKeys = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
        private const val PREPARED_ASSIGNMENTS_RECEIPT = "1-prepared-assignments"
        private const val FINALIZED_REQUIRED_RECEIPT = "1-finalized-required-assignments"
        private const val OPERATION_LOCAL_RECEIPT = "1-operation-local-directed"
        private const val TWO_DIRECTED_MOVES_RECEIPT = "1-two-directed-moves"
        private const val COMPOUND_RADIX = 36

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

        private fun stockDirected(
            capture: CompleteDeclarationCapture, mapping: ExpectedRelationshipMapping, binding: ExpectedRelationshipBinding,
            owner: String, target: String,
        ): ExistingRelationshipMove {
            require(!owner.equals(target, ignoreCase = true)) { "Stock directed endpoints must be distinct" }
            for (endpoint in listOf(owner, target)) {
                requireConcreteStandalone(capture, endpoint)
                require(capture.declarations.types.keys.count { it.equals(endpoint, ignoreCase = true) } == 1) {
                    "Competing directed endpoint class [$endpoint]"
                }
            }
            return ExistingRelationshipMove(capture, binding, null, mapping, RelationshipLabelLayout.DNQ_RUNTIME,
                exactStockDirected = true).also { it.requireUncontestedStockDeclarations() }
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

    private fun verifyFinalizedReceipt(session: DatabaseSessionEmbedded, evidence: String) {
        require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized required transition receipt" }
        val parts = evidence.split(':')
        require(parts.size == 3 && parts[0] == FINALIZED_REQUIRED_RECEIPT &&
            parts[2].matches(Regex("[0-9a-f]{64}"))) { "Invalid required transition receipt" }
        val installed = acquireOriginal(session)
        installed.verifyBindingWitness(parts[1])
        installed.open(session).verifyRequiredMembershipWitness(directedContents(), parts[2])
    }

    private fun verifyFirstUseReceipt(session: DatabaseSessionEmbedded, evidence: String) =
        verifyOptionalAssignmentsReceipt(session, evidence, firstUse = true)

    private fun verifyOptionalAssignmentsReceipt(session: DatabaseSessionEmbedded, evidence: String, firstUse: Boolean) {
        require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized optional relationship receipt" }
        val parts = evidence.split(':')
        val kind = if (firstUse) OPERATION_LOCAL_RECEIPT else PREPARED_ASSIGNMENTS_RECEIPT
        require(parts.size == 3 && parts[0] == kind &&
            parts[2].matches(Regex("[0-9a-f]{64}"))) { "Invalid optional relationship receipt" }
        val installed = acquireOriginal(session)
        if (firstUse) installed.verifyOperationLocalBindingWitness(parts[1]) else installed.verifyBindingWitness(parts[1])
        installed.open(session).verifyPreparedAssignments(directedContents(), parts[2])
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

        fun finish(): Outcome?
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

        fun isOperationLocalReceipt(evidence: String): Boolean {
            val kind = evidence.substringBefore(':')
            return kind == OPERATION_LOCAL_RECEIPT || kind == TWO_DIRECTED_MOVES_RECEIPT ||
                kind == PREPARED_ASSIGNMENTS_RECEIPT || kind == FINALIZED_REQUIRED_RECEIPT ||
                plans.size > 1 && plans.any { it.recognizesOldEditKind(kind) }
        }

        fun verifyOperationLocalReceipt(session: DatabaseSessionEmbedded, evidence: String) {
            requireCommitted(session)
            requireCallerView(session)
            require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized operation-local relationship receipt" }
            val kind = evidence.substringBefore(':')
            when (kind) {
                OPERATION_LOCAL_RECEIPT, PREPARED_ASSIGNMENTS_RECEIPT, FINALIZED_REQUIRED_RECEIPT -> {
                    val plan = plans.singleOrNull()
                    require(plan != null && plan.exactStockDirected &&
                        plan.requiredSingleton == (kind == FINALIZED_REQUIRED_RECEIPT)) {
                        "Existing relationship receipt requires its exact stock directed bounds"
                    }
                    when (kind) {
                        OPERATION_LOCAL_RECEIPT -> plan.verifyFirstUseReceipt(session, evidence)
                        PREPARED_ASSIGNMENTS_RECEIPT -> plan.verifyOptionalAssignmentsReceipt(session, evidence, firstUse = false)
                        else -> plan.verifyFinalizedReceipt(session, evidence)
                    }
                }
                TWO_DIRECTED_MOVES_RECEIPT -> verifyCompoundReceipt(session, evidence)
                else -> {
                    val parts = evidence.split(':')
                    require(parts.size >= 3 && plans.size > 1) { "Invalid legacy relationship receipt" }
                    val proved = plans.asSequence().filter { it.recognizesOldEditKind(kind) }.mapNotNull { plan ->
                        plan.localLayout(session).takeIf { it.tightenTo == null && it.relaxFrom == null }?.installed
                    }.singleOrNull { it.matchesBindingWitness(parts[parts.lastIndex - 1]) }
                    checkNotNull(proved) { "Legacy receipt has no unique installed relationship binding" }
                    proved.verifyPersistedOutcome(session, evidence)
                }
            }
        }

        /** Only interrupted migrations from the former two-move writer use this encoding. */
        private fun verifyCompoundReceipt(session: DatabaseSessionEmbedded, evidence: String) {
            check(plans.size == 2 && plans.all { it.exactStockDirected && !it.requiredSingleton }) {
                "A legacy compound receipt requires exactly its two optional directed bindings"
            }
            val parts = evidence.split(':')
            require(parts.size == 14 && parts.last().matches(Regex("[0-9a-f]{64}"))) {
                "Invalid compound relationship receipt"
            }
            fun id(index: Int): Physical {
                val collection = parts[index].toIntOrNull(COMPOUND_RADIX)
                val position = parts[index + 1].toLongOrNull(COMPOUND_RADIX)
                require(collection != null && collection >= 0 && collection.toString(COMPOUND_RADIX) == parts[index] &&
                    position != null && position >= 0 && position.toString(COMPOUND_RADIX) == parts[index + 1]) {
                    "Invalid physical identity in compound relationship receipt"
                }
                return Physical(collection, position)
            }
            val moves = listOf(Move(id(1), id(3), id(5)), Move(id(7), id(9), id(11)))
            require(moves.all { it.source != it.former && it.source != it.destination && it.former != it.destination }) {
                "Duplicate operand in compound relationship receipt"
            }
            val ordered = plans.sortedBy { it.primary.label }.map { it.acquireOriginal(session) }
            val actual = compoundWitness(ordered) { index, installed ->
                installed.open(session).currentMoveMembership(moves[index])
            }
            check(actual == parts.last()) { "Compound relationship receipt does not match both installed moves" }
        }
    }

    internal data class LocalLayout(
        val plan: ExistingRelationshipMove, val installed: Installed?,
        val tightenTo: ExistingRelationshipMove? = null, val relaxFrom: ExistingRelationshipMove? = null,
    ) {
        fun verifyWriterBinding(facts: BindingFacts) {
            if (relaxFrom != null) {
                checkNotNull(installed).verifyRelaxation(facts, plan.bags.single { it.role == OUTGOING })
            } else installed?.verifyBinding(facts)
        }
    }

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
        val legacyInstalled = bindings.singleOrNull()?.takeUnless { needsFinalization || needsRelaxation ||
            it.plan.vertexContexts.values.any { contexts -> contexts.size != 1 } ||
            it.plan.vertexFields.keys.any { vertex -> !isConcreteStandalone(capture, vertex) }
        }?.installed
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
                checkNotNull(binding.installed).verifyBinding(prior.observeBound(session))
                val outgoing = binding.plan.bags.single { it.role == OUTGOING }
                owned.applyKnownChanges { setOutgoingBounds(session, outgoing, required = false) }
                requireCallerView(session, owned)
                binding.verifyWriterBinding(binding.plan.observeBound(session))
            }
            preparedSchema = owned
        }

        fun open(session: DatabaseSessionEmbedded): OperationLocalAccess {
            check(session.storage === storage) { "Wrong operation-local relationship target" }
            val owned = preparedSchema
            check(!needsRelaxation || owned != null) { "Relationship writer has not prepared required relaxation" }
            requireCallerView(session, owned)
            return LocalOperations(capture, mapping, bindings, session, owned ?: OwnedRelationshipSchema(session), admittedIndexes)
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
                val retained = ExpectedRelationshipMapping.historicalDirected(owner, name, target)
                val intent = checkNotNull(retained.historicalIntent)
                val binding = retained.select(intent.declaration, intent.slot)
                require(mapping.hasNoClaimOn(binding.label)) { "Historical link conflicts with the current model [$owner.$name]" }
                require(session.schema.getClass(binding.label) != null) { "No installed historical link [$owner.$name]" }
                LocalEnd(stockDirected(capture, retained, binding, owner, target), binding)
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

        private fun bind(plan: ExistingRelationshipMove, write: Boolean, onlyIfEmpty: Boolean = false): LocalBinding? {
            active[plan]?.let { return it }
            for (label in plan.edgeLabels) {
                check(label.lowercase() !in activeLabels) { "Conflicting active relationship writer for [$label]" }
            }
            val declared = original[plan]
            val installed = declared?.installed
            val absent = declared != null && installed == null
            val layout = if (absent) {
                plan.verifyGroupFootprint(session, present = false)
                for (direction in plan.directions) plan.directedContents(direction).requireAbsent(session, requireEmptySources = onlyIfEmpty)
                if (!write) return null
                plan.prepareNewStore(session)
                for (label in plan.edgeLabels) {
                    check(schema.ownsTransaction(session)) { "Relationship layout lost the owned writer" }
                    session.schema.getClass(label).createIndex(legacyIndexName(label, edgeKeys, unique = true),
                        SchemaClass.INDEX_TYPE.UNIQUE, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
                }
                schema.claimNewLayout(plan.edgeLabels).also { guard() }
            } else null
            val facts = plan.observeBound(session, layout)
            declared?.verifyWriterBinding(facts)
            return LocalBinding(plan, session, schema, layout, facts).also { binding ->
                active[plan] = binding
                for (label in plan.edgeLabels) activeLabels.add(label.lowercase())
            }
        }

        private fun read(
            link: LocalLink, source: VertexEntityImpl, multiple: Boolean, definition: ScriptRelationship?,
        ): List<BoundRelationshipEdge> {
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

        override fun finish(): Outcome? {
            guard()
            for ((plan, installed, tightenTo) in original.values) {
                if (installed == null || tightenTo != null) bind(plan, write = true, onlyIfEmpty = true)
            }
            finished = true
            // Verify every edited graph and every tightening candidate before changing required bounds.
            var receipt: Outcome? = null
            for ((plan, binding) in active) {
                val required = original[plan]?.tightenTo != null
                val assignments = binding.verifyPending(required)
                if (!required && original.keys.singleOrNull() === plan && !assignments.isNullOrEmpty()) {
                    receipt = binding.firstUseReceipt(assignments)
                }
            }
            for ((plan, _, tightenTo) in original.values) {
                if (tightenTo != null) active.getValue(plan).tighten(tightenTo)
            }
            return receipt
        }
    }

    /** In-memory expectations for edited adjacencies, derived from the exact native plan and checked on readback. */
    private class LocalBinding(
        private val plan: ExistingRelationshipMove, private val session: DatabaseSessionEmbedded,
        private val schema: OwnedRelationshipSchema, private val layout: OwnedNewRelationshipLayout?, private val facts: BindingFacts,
    ) {
        private val view = YouTrackDbBoundRelationshipView.prepare(
            session, plan.capture, plan.selections, mapping = plan.mapping, ownedSchema = schema, newLayout = layout,
        )
        private data class Adjacency(val row: VertexEntityImpl, val end: ExpectedRelationshipBinding, val outgoing: Boolean)
        private val expected = mutableMapOf<Adjacency, Map<Physical, Physical>>()
        private val expectedParents = mutableMapOf<VertexEntityImpl, ParentLinks?>()

        private fun opposite(end: ExpectedRelationshipBinding) = if (end === plan.primary) plan.reciprocal else plan.primary

        private fun outgoing(
            row: VertexEntityImpl, end: ExpectedRelationshipBinding, allowUnassigned: Boolean = false,
        ): List<BoundRelationshipEdge> {
            val slot = end.use.end.slot
            val edges = if (allowUnassigned) view.outgoing(row, slot) else view.readOutgoing(row, slot)
            opposite(end)?.let { view.checkReciprocal(row, it.use.end.slot, edges) }
            val roles = plan.ownership
            if (roles != null) {
                verifyParent(row, roles.takeIf { end === plan.primary })
                for (edge in edges) verifyParent(edge.target, roles.takeIf { end !== plan.primary })
            }
            return edges
        }

        fun read(
            row: VertexEntityImpl, end: ExpectedRelationshipBinding, allowUnassigned: Boolean = false,
        ): List<BoundRelationshipEdge> {
            val edges = outgoing(row, end, allowUnassigned)
            opposite(end)?.let { inverse ->
                for (edge in edges) check(outgoing(edge.target, inverse).any { it.target === row }) {
                    "Missing reciprocal bag member for ${edge.rid}"
                }
            }
            expected[Adjacency(row, end, outgoing = true)]?.let { peers ->
                check(edges.size == peers.size && edges.all { peers[it.target.identity.key()] == it.rid.key() }) {
                    "Pending outgoing membership changed"
                }
            }
            return edges
        }

        private fun membership(key: Adjacency, allowUnassigned: Boolean = false): MutableMap<Physical, Physical> = with(key) {
            val peers = mutableMapOf<Physical, Physical>()
            fun record(peer: Physical, edge: Physical) {
                check(peers.put(peer, edge) == null) { "Duplicate physical relationship member" }
            }
            if (outgoing) {
                for (edge in outgoing(row, end, allowUnassigned)) record(edge.target.identity.key(), edge.rid.key())
            } else {
                for (edge in view.readIncoming(row, end.use.end.slot)) {
                    record(edge.source.key(), edge.rid.key())
                }
            }
            peers
        }

        private fun verifyParent(child: VertexEntityImpl, roles: ParentLinks?) {
            fun property(name: String, expected: String?) {
                var found = false
                for ((key, entry) in child.rawEntries) if (key.equals(name, ignoreCase = true) && entry.exists()) {
                    check(!found && expected != null && key == name && entry.value == expected &&
                        (entry.type == null || entry.type == PropertyTypeInternal.STRING)) { "Invalid physical parent role [$name]" }
                    found = true
                }
                check(found == (expected != null)) { "Missing physical parent role [$name]" }
            }
            property(PARENT_TO_CHILD_FIELD, roles?.parentToChild)
            property(CHILD_TO_PARENT_FIELD, roles?.childToParent)
        }

        fun edit(source: VertexEntityImpl, target: VertexEntityImpl?, end: ExpectedRelationshipBinding, operation: LocalEdit) {
            val current = read(source, end, allowUnassigned = layout != null)
            val alreadyLinked = current.any { it.target === target }
            if (operation == LocalEdit.ADD && alreadyLinked || operation == LocalEdit.REMOVE && !alreadyLinked) return

            val slot = end.use.end.slot
            val edit = when (operation) {
                LocalEdit.SET -> YouTrackDbRelationshipEditPlan.set(view, source, slot, target)
                LocalEdit.ADD -> YouTrackDbRelationshipEditPlan.add(view, source, slot, checkNotNull(target))
                LocalEdit.REMOVE -> YouTrackDbRelationshipEditPlan.remove(view, source, slot, checkNotNull(target))
            }
            val changed = mutableMapOf<Adjacency, MutableMap<Physical, Physical>>()
            fun inspect(key: Adjacency): MutableMap<Physical, Physical> = changed.getOrPut(key) {
                membership(key, allowUnassigned = layout != null).also { current ->
                    expected[key]?.let { check(it == current) { "Pending physical membership changed" } }
                }
            }
            fun inspectEdge(from: VertexEntityImpl, to: VertexEntityImpl, binding: ExpectedRelationshipBinding) {
                inspect(Adjacency(from, binding, outgoing = true))
                inspect(Adjacency(to, binding, outgoing = false))
            }
            for (edge in edit.removals) inspectEdge(edge.source, edge.target, edge.binding.expected)
            for (edge in edit.additions) inspectEdge(edge.source, edge.target, edge.binding.expected)
            for ((child, before) in edit.parentChanges) {
                check(child !in expectedParents || expectedParents[child] == before) { "Pending physical parent roles changed" }
                verifyParent(child, before)
            }
            val written = YouTrackDbRelationshipWriter(session).apply(edit)
            fun update(edge: BoundRelationshipEdge, added: Boolean) {
                val (from, to, binding, rid) = edge
                fun updateMembers(key: Adjacency, peer: Physical) {
                    val members = changed.getValue(key)
                    if (added) check(members.put(peer, rid.key()) == null)
                    else check(members.remove(peer) == rid.key())
                }
                updateMembers(Adjacency(from, binding.expected, outgoing = true), to.identity.key())
                updateMembers(Adjacency(to, binding.expected, outgoing = false), from.identity.key())
            }
            for (edge in written.removals) update(edge, added = false)
            for (edge in written.additions) update(edge, added = true)
            for ((key, peers) in changed) check(membership(key) == peers) { "Unexpected native relationship membership" }
            for ((child, _, after) in written.parentChanges) {
                verifyParent(child, after)
                expectedParents[child] = after
            }
            expected.putAll(changed)
        }

        fun verifyPending(required: Boolean): Map<Physical, Physical>? {
            check(plan.observeBound(session, layout) == facts) { "Relationship layout changed within the owned writer" }
            for ((key, peers) in expected) check(membership(key) == peers) { "Pending physical membership changed" }
            for ((child, roles) in expectedParents) verifyParent(child, roles)
            if (layout != null) {
                if (plan.exactStockDirected) return firstUseAssignments(required)
                for (direction in plan.directions) {
                    view.visitScopeEdges(direction.label) { edge ->
                        val source = session.activeTransaction.loadVertex(edge.source) as VertexEntityImpl
                        val installed = expected[Adjacency(source, direction, outgoing = true)]
                        check(installed?.get(edge.target.key()) == edge.rid.key()) {
                            "Untracked relationship membership in new extent [${direction.label}]"
                        }
                    }
                    if (direction.use.end.declaration.cardinality.requiresLink) {
                        plan.directedContents(direction).requireRequiredRows(view, direction.use.end.slot)
                    }
                }
            }
            if (required) plan.directedContents().requireCoverage(view)
            return null
        }

        fun tighten(required: ExistingRelationshipMove) {
            check(schema.isCurrent(session)) { "Required relationship tightening lost the owned schema" }
            val outgoing = required.bags.single { it.role == OUTGOING }
            schema.applyKnownChanges { setOutgoingBounds(session, outgoing, required = true) }
            check(required.observeBound(session, layout) == facts.withBounds(outgoing, required = true)) {
                "Required relationship tightening changed more than its outgoing bounds"
            }
        }

        private fun firstUseAssignments(required: Boolean): Map<Physical, Physical> {
            val assignments = plan.directedContents().read(view, required)
            var sources = 0
            for ((adjacency, peers) in expected) if (adjacency.outgoing) {
                sources++
                check(peers.keys.single() == assignments[adjacency.row.identity.key()]) {
                    "Unexpected operation-local relationship membership in new extent"
                }
            }
            check(sources == assignments.size) { "Unexpected assignments in new extent" }
            return assignments
        }

        fun firstUseReceipt(assignments: Map<Physical, Physical>): Outcome {
            val receipt = "$OPERATION_LOCAL_RECEIPT:${facts.digest(allocatedEdge = plan.primary.label)}:" +
                assignmentWitness(assignments)
            return plan.Outcome(receipt, plan::verifyFirstUseReceipt)
        }
    }

    internal data class BindingFacts(val schema: SchemaFacts, val collections: Map<String, Set<Int>>) {
        fun withBounds(outgoing: ExpectedLinkStorage, required: Boolean): BindingFacts {
            val row = schema.classes.getValue(outgoing.owner)
            fun adjust(fields: Map<String, Property>): Map<String, Property> = fields + (outgoing.name to
                fields.getValue(outgoing.name).copy(min = if (required) "1" else "0", mandatory = required, notNull = required))
            val bound = row.copy(declared = adjust(row.declared), effective = adjust(row.effective))
            return copy(schema = schema.copy(classes = schema.classes + (outgoing.owner to bound)))
        }

        fun digest(allocatedEdge: String? = null) = witness {
            for ((owner, ids) in collections.toSortedMap()) {
                writeUTF(owner)
                writeInt(ids.size)
                if (owner == allocatedEdge) {
                    check(ids.size == 1) { "Expected one newly allocated relationship collection [$owner]" }
                    writeInt(0) // The exact scoped provisional collection receives its persistent coordinate at commit.
                } else for (id in ids.sorted()) writeInt(id)
            }
            writeUTF("")
            for ((name, cls) in schema.classes.toSortedMap()) {
                writeUTF(name)
                writeBoolean(name in schema.abstractClasses)
                writeInt(cls.bases.size)
                for (base in cls.bases.sorted()) writeUTF(base)
                properties(cls.declared)
                properties(cls.effective)
            }
        }
    }

    internal data class Move(val source: Physical, val former: Physical, val destination: Physical) {
        internal fun digest(members: List<Members>, ownership: ParentLinks?) = witness {
            physical(source)
            physical(former)
            physical(destination)
            // New edge coordinates are assigned at commit. Normalize only the moved peer's
            // new bag entries, not any other relationship at either destination.
            for ((index, ends) in members.withIndex()) {
                val newPeer = when (index) {
                    0 -> destination
                    2 -> source
                    else -> null
                }
                ends.writeWitness(this, newPeer)
            }
            if (ownership != null) {
                writeUTF(ownership.parentToChild)
                writeUTF(ownership.childToParent)
            }
        }
    }

    private data class MembershipEdit(val source: Physical, val target: Physical) {
        fun digest(sourceMembers: Members, targetMembers: Members, added: Boolean = false) = witness {
            physical(source)
            physical(target)
            // Normalize only the entries for newly allocated edges between these two endpoints.
            sourceMembers.writeWitness(this, target.takeIf { added })
            targetMembers.writeWitness(this, source.takeIf { added })
        }
    }

    private data class Replacement(
        val pairedPrimary: Physical,
        val pairedReciprocal: Physical,
        val releasedPrimary: Physical,
        val releasedReciprocal: Physical,
    ) {
        fun digest(paired: Members, partner: Members, released: Members, otherReleased: Members) = witness {
            physical(pairedPrimary)
            physical(pairedReciprocal)
            physical(releasedPrimary)
            physical(releasedReciprocal)
            paired.writeWitness(this, pairedReciprocal)
            partner.writeWitness(this, pairedPrimary)
            released.writeWitness(this)
            otherReleased.writeWitness(this)
        }
    }

    private fun matchesDirectedSingleton(
        owner: String, name: String, target: String, cardinality: AssociationEndCardinality = _0_1,
    ): Boolean {
        val end = primary.use.end.declaration
        return layout == RelationshipLabelLayout.DNQ_RUNTIME && reciprocal == null && end.endType == DirectedAssociationEnd &&
            end.cardinality == cardinality && primary.use.source == owner && end.databaseName == name && primary.use.target == target
    }

    private fun recognizesOldEditKind(kind: String): Boolean =
        kind == receiptKind || collectionOnly && kind == additionReceiptKind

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
        for (cls in schema.classes) {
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
        if (nativeGroup || reciprocal == null || collectionOnly || replacementOnly || ownership != null) for (field in storage) {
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

        fun matchesHistoricalLink(owner: String, name: String, target: String): Boolean =
            exactStockDirected && this@ExistingRelationshipMove.matchesDirectedSingleton(owner, name, target)

        internal val bindingWitness: String get() = original.digest()

        internal fun addCompoundBindingWitness(output: DataOutputStream) {
            output.writeUTF(primary.label)
            output.writeUTF(bindingWitness)
        }

        internal fun verifyOperationLocalBindingWitness(expected: String) {
            check(original.digest(allocatedEdge = primary.label) == expected) {
                "Operation-local receipt does not match the installed relationship binding"
            }
        }

        internal fun matchesBindingWitness(expected: String): Boolean = bindingWitness == expected

        internal fun verifyBindingWitness(expected: String) {
            check(matchesBindingWitness(expected)) { "Receipt does not match the installed relationship binding" }
        }

        fun verifyPersisted(session: DatabaseSessionEmbedded) {
            requireCommitted(session)
            verifyCurrent(session)
        }

        internal fun verifyCurrent(session: DatabaseSessionEmbedded) = verifyBinding(observe(session))

        internal fun verifyBinding(current: BindingFacts) {
            check(current == original) { "Installed relationship binding changed since original preflight" }
        }

        internal fun verifyRelaxation(current: BindingFacts, outgoing: ExpectedLinkStorage) {
            check(current == original.withBounds(outgoing, required = false)) {
                "Relationship relaxation changed more than its outgoing bounds"
            }
        }

        internal fun evidence(membership: String, vararg affected: Physical, added: Boolean = false): String = buildString {
            append(if (added) additionReceiptKind else receiptKind)
            for (id in affected) append(':').append(id.collection.toString(receiptRadix))
                .append(':').append(id.position.toString(receiptRadix))
            append(':').append(original.digest()).append(':').append(membership)
        }

        fun verifyPersistedOutcome(session: DatabaseSessionEmbedded, evidence: String) {
            requireCommitted(session)
            require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized existing relationship receipt" }
            val parts = evidence.split(':')
            val expectedSize = when {
                collectionOnly -> 7
                replacementOnly -> 11
                else -> 9
            }
            require(parts.size == expectedSize) { "Invalid existing relationship receipt size" }
            val membership = parts.last()
            val added = collectionOnly && parts[0] == additionReceiptKind
            require((parts[0] == receiptKind || added) && membership.matches(Regex("[0-9a-f]{64}"))) {
                "Invalid existing relationship receipt"
            }
            fun id(index: Int): Physical {
                val collection = parts[index].toIntOrNull(receiptRadix)
                val position = parts[index + 1].toLongOrNull(receiptRadix)
                require(collection != null && collection >= 0 && position != null && position >= 0) {
                    "Invalid physical identity in existing move receipt"
                }
                require(!replacementOnly ||
                    parts[index] == collection.toString(receiptRadix) && parts[index + 1] == position.toString(receiptRadix)
                ) { "Noncanonical physical identity in replacement receipt" }
                return Physical(collection, position)
            }
            val source = id(1)
            val other = id(3)
            require(source != other) { "Duplicate relationship receipt identities" }
            check(parts[parts.lastIndex - 1] == original.digest()) { "Relationship receipt does not match the installed binding" }
            if (collectionOnly) {
                open(session).verifyPersistedMembershipEdit(source, other, membership, added)
            } else if (replacementOnly) {
                val released = id(5)
                val otherReleased = id(7)
                require(setOf(source, other, released, otherReleased).size == 4) { "Duplicate replacement receipt identities" }
                open(session).verifyPersistedReplacement(source, other, released, otherReleased, membership)
            } else {
                val destination = id(5)
                require(source != destination && other != destination) { "Duplicate move receipt identities" }
                open(session).verifyPersistedMove(source, other, destination, membership)
            }
        }

        fun open(session: DatabaseSessionEmbedded): Operations = Operations(session, this)
    }

    internal data class Members(val outgoing: Map<Physical, Physical>, val incoming: Map<Physical, Physical>) {
        fun without(peer: Physical) = Members(outgoing - peer, incoming - peer)
        fun with(peer: Physical, out: Physical?, back: Physical?) = Members(
            if (out == null) outgoing else outgoing + (peer to out),
            if (back == null) incoming else incoming + (peer to back),
        )

        fun stable(includePeers: Boolean = false): Boolean {
            fun checked(role: Map<Physical, Physical>) =
                role.all { (peer, edge) -> edge.position >= 0 && (!includePeers || peer.position >= 0) }
            return checked(outgoing) && checked(incoming)
        }

        fun writeWitness(output: DataOutputStream, newPeer: Physical? = null) {
            fun writeRole(role: Map<Physical, Physical>) {
                output.writeInt(role.size)
                for (peer in role.keys.sortedWith(compareBy(Physical::collection, Physical::position))) {
                    output.physical(peer)
                    if (peer != newPeer) output.physical(role.getValue(peer))
                }
            }
            writeRole(outgoing)
            writeRole(incoming)
        }
    }

    inner class Outcome internal constructor(
        val evidence: String,
        private val verify: (DatabaseSessionEmbedded, String) -> Unit,
    ) {
        internal constructor(installed: Installed, evidence: String) : this(evidence, installed::verifyPersistedOutcome)

        fun verifyPersisted(session: DatabaseSessionEmbedded) = verify(session, evidence)
    }

    inner class Operations internal constructor(private val session: DatabaseSessionEmbedded, private val installed: Installed) {
        private val view = run {
            installed.verifyCurrent(session)
            YouTrackDbBoundRelationshipView.prepare(session, capture, selections, mapping = mapping)
        }
        var outcome: Outcome? = null
            private set

        internal fun verifyPreparedAssignments(contents: PreparedDirectedLinkContents, expected: String) {
            check(assignmentWitness(contents.read(view)) == expected) { "Persisted prepared membership differs" }
        }

        internal fun verifyRequiredMembershipWitness(contents: PreparedDirectedLinkContents, expected: String) {
            check(assignmentWitness(contents.read(view, required = true)) == expected) { "Finalized required membership differs" }
        }

        private fun opposite(binding: ExpectedRelationshipBinding) = if (binding === primary) reciprocal else primary

        private fun namedEnd(source: VertexEntityImpl, name: String, cardinality: AssociationEndCardinality): ExpectedRelationshipBinding {
            val type = view.type(source)
            return requireNotNull(directions.singleOrNull {
                it.use.source == type && it.use.end.declaration.cardinality == cardinality &&
                    it.use.end.declaration.databaseName == name
            }) { "No declared $cardinality end [$name] on ${source.identity}" }
        }

        private fun checkOwnership(vertex: VertexEntityImpl, child: Boolean) {
            val roles = ownership ?: return
            var parentRole = false
            var childRole = false
            for ((key, entry) in vertex.rawEntries) {
                val parent = key.equals(PARENT_TO_CHILD_FIELD, ignoreCase = true)
                if ((!parent && !key.equals(CHILD_TO_PARENT_FIELD, ignoreCase = true)) || !entry.exists()) continue
                val name = if (parent) PARENT_TO_CHILD_FIELD else CHILD_TO_PARENT_FIELD
                val value = if (parent) roles.parentToChild else roles.childToParent
                check(child && key == name && !(if (parent) parentRole else childRole) &&
                    (entry.type == null || entry.type == PropertyTypeInternal.STRING) && value == entry.value) {
                    "Contradictory aggregation role [$key] on ${vertex.identity}"
                }
                if (parent) parentRole = true else childRole = true
            }
            check(!child || parentRole && childRole) { "Missing aggregation roles on ${vertex.identity}" }
        }

        private fun checked(source: VertexEntityImpl, binding: ExpectedRelationshipBinding): List<BoundRelationshipEdge> {
            check(view.type(source) == binding.use.source)
            checkOwnership(source, child = binding === primary)
            val outgoing = view.readOutgoing(source, binding.use.end.slot)
            val reciprocal = opposite(binding)
            if (reciprocal != null) {
                view.checkReciprocal(source, reciprocal.use.end.slot, outgoing)
                if (ownership != null && binding !== primary) outgoing.forEach { checkOwnership(it.target, child = true) }
            } else {
                check(!directedCollection || outgoing.size <= 1 ||
                    outgoing.mapTo(hashSetOf()) { it.target.identity }.size == outgoing.size) {
                    "Duplicate relationship member on ${source.identity}"
                }
            }
            return outgoing
        }

        private fun read(source: VertexEntityImpl, binding: ExpectedRelationshipBinding): List<BoundRelationshipEdge> {
            val outgoing = checked(source, binding)
            val reciprocal = opposite(binding) ?: return outgoing
            for (edge in outgoing) {
                check(checked(edge.target, reciprocal).any { it.target === source }) {
                    "Missing reciprocal relationship bag member for ${edge.rid}"
                }
            }
            return outgoing
        }

        fun linkedRow(source: VertexEntityImpl, name: String): VertexEntityImpl? =
            read(source, namedEnd(source, name, singletonCardinality)).singleOrNull()?.target

        fun linkedRows(source: VertexEntityImpl, name: String): List<VertexEntityImpl> =
            read(source, namedEnd(source, name, _0_n)).map { it.target }

        private fun members(
            source: VertexEntityImpl,
            binding: ExpectedRelationshipBinding,
            edges: List<BoundRelationshipEdge> = checked(source, binding),
        ): Members {
            val outgoing = edges.associate { it.target.identity.key() to it.rid.key() }
            val reciprocal = opposite(binding) ?: return Members(outgoing, emptyMap())
            // checked independently joined both raw bags to current native edge endpoint rows.
            val backField = reciprocal.edge.storage.single { it.role == INCOMING }.name
            val incoming = buildMap {
                source.bag(backField)?.iterator()?.forEach { put(it.secondaryRid().key(), it.primaryRid().key()) }
            }
            return Members(outgoing, incoming)
        }

        private fun targetMembers(target: VertexEntityImpl): Members {
            if (reciprocal != null) return members(target, reciprocal)
            check(view.type(target) == primary.use.target)
            val incoming = view.readIncoming(target, primary.use.end.slot, exactSource = primary.use.source)
            return Members(emptyMap(), incoming.associate { it.source.key() to it.rid.key() })
        }

        private fun load(id: Physical): VertexEntityImpl {
            val row = session.activeTransaction.loadVertex(RecordId(id.collection, id.position)) as VertexEntityImpl
            check(row.identity.key() == id) { "Unexpected persisted relationship endpoint $id" }
            return row
        }

        internal fun currentMoveMembership(move: Move): String {
            val (source, former, destination) = move
            val current = listOf(members(load(source), primary), targetMembers(load(former)), targetMembers(load(destination)))
            return move.digest(current, ownership)
        }

        internal fun verifyPersistedMove(source: Physical, former: Physical, destination: Physical, expected: String) {
            check(currentMoveMembership(Move(source, former, destination)) == expected) { "Persisted move membership differs" }
        }

        internal fun verifyPersistedMembershipEdit(source: Physical, target: Physical, expected: String, added: Boolean) {
            val sourceMembers = members(load(source), primary)
            val targetMembers = targetMembers(load(target))
            val forward = sourceMembers.outgoing[target]
            val back = sourceMembers.incoming[target]
            check((forward != null) == added && (back != null) == (added && reciprocal != null) &&
                targetMembers.incoming[source] == forward && targetMembers.outgoing[source] == back &&
                MembershipEdit(source, target).digest(sourceMembers, targetMembers, added) == expected) {
                "Persisted edited membership differs"
            }
        }

        /** A checked add on the declared collection; an existing coherent member is a no-op. */
        fun addExistingLink(source: VertexEntityImpl, name: String, target: VertexEntityImpl) =
            editCollection(source, name, target, added = true)

        /** Remove one existing member; the caller aborts on a failed native application or readback. */
        fun removeExistingLink(source: VertexEntityImpl, name: String, target: VertexEntityImpl) =
            editCollection(source, name, target, added = false)

        private fun editCollection(source: VertexEntityImpl, name: String, target: VertexEntityImpl, added: Boolean) {
            require(collectionOnly) { "Membership edits require an optional-many relationship without a singleton end" }
            val direction = namedEnd(source, name, _0_n)
            val opposite = opposite(direction)
            require(view.type(target) == direction.use.target) { "Wrong target type for [$name]" }
            val from = source.identity.key()
            val to = target.identity.key()
            fun readTarget() = if (opposite == null) targetMembers(target) else members(target, opposite)
            val beforeSource = members(source, direction)
            val beforeTarget = readTarget()
            val forward = beforeSource.outgoing[to]
            val back = beforeSource.incoming[to]
            check(beforeTarget.incoming[from] == forward && beforeTarget.outgoing[from] == back &&
                (opposite == null || (forward == null) == (back == null) && (forward == null || forward != back))) {
                "Unproved membership at [$name]"
            }
            if (added && forward != null) return
            require(added || forward != null) { "No existing membership at [$name] for ${target.identity}" }
            check(outcome == null) { "Only one existing relationship edit is supported" }
            val survivingSource = if (added) beforeSource else beforeSource.without(to)
            val survivingTarget = if (added) beforeTarget else beforeTarget.without(from)
            val includePeers = added || directedCollection
            check(from.position >= 0 && to.position >= 0 && survivingSource.stable(includePeers) &&
                survivingTarget.stable(includePeers)) { "Edit requires persistent endpoints and unaffected members" }

            val slot = direction.use.end.slot
            val plan = if (added) YouTrackDbRelationshipEditPlan.add(view, source, slot, target)
                else YouTrackDbRelationshipEditPlan.remove(view, source, slot, target)
            check(plan.parentChanges.isEmpty() && if (added) {
                plan.removals.isEmpty() && plan.additions.size == directions.size &&
                    plan.additions.any { it.source === source && it.target === target } &&
                    (opposite == null || plan.additions.any { it.source === target && it.target === source })
            } else {
                plan.additions.isEmpty() && plan.removals.size == directions.size &&
                    plan.removals.mapTo(hashSetOf()) { it.rid.key() } == setOfNotNull(forward, back)
            }) { "Unexpected collection edit plan" }

            val receipt = YouTrackDbRelationshipWriter(session).apply(plan)
            val addedForward = if (added) receipt.additions.single { it.source === source }.rid.key() else null
            val addedBack = if (added && opposite != null) receipt.additions.single { it.source === target }.rid.key() else null
            val afterSource = survivingSource.with(to, addedForward, addedBack)
            val afterTarget = survivingTarget.with(from, addedBack, addedForward)
            check(members(source, direction) == afterSource && readTarget() == afterTarget) {
                "Unexpected native collection membership"
            }
            // Canonical endpoint order is independent of which declared end initiated the edit.
            val edit = if (direction === primary) MembershipEdit(from, to) else MembershipEdit(to, from)
            val membership = if (direction === primary) edit.digest(afterSource, afterTarget, added)
                else edit.digest(afterTarget, afterSource, added)
            outcome = Outcome(installed, installed.evidence(membership, edit.source, edit.target, added = added))
        }

        internal fun verifyPersistedReplacement(
            paired: Physical, partner: Physical, released: Physical, otherReleased: Physical, expected: String,
        ) {
            val reciprocal = checkNotNull(reciprocal)
            val actual = Replacement(paired, partner, released, otherReleased).digest(
                members(load(paired), primary), members(load(partner), reciprocal),
                members(load(released), primary), members(load(otherReleased), reciprocal),
            )
            check(actual == expected) { "Persisted replacement membership differs" }
        }

        private fun replaceOccupiedPair(
            source: VertexEntityImpl, direction: ExpectedRelationshipBinding, destination: VertexEntityImpl,
        ) {
            val opposite = checkNotNull(opposite(direction))
            val current = checked(source, direction)
            val former = requireNotNull(current.singleOrNull()?.target) { "A replacement requires an assigned source" }
            require(former !== destination) { "A replacement requires a different destination" }
            val occupied = checked(destination, opposite)
            val displaced = requireNotNull(occupied.singleOrNull()?.target) { "A replacement requires an assigned destination" }
            val from = source.identity.key()
            val to = destination.identity.key()
            val prior = former.identity.key()
            val displacedId = displaced.identity.key()
            val ids = setOf(from, to, prior, displacedId)
            check(ids.size == 4 && ids.all { it.position >= 0 }) { "A replacement requires two persistent, distinct pairs" }

            fun oldEdges(
                from: Physical, before: Members, to: Physical, oppositeBefore: Members,
            ): Pair<Physical, Physical> {
                val out = before.outgoing.getValue(to)
                val back = before.incoming.getValue(to)
                check(out != back && oppositeBefore.incoming[from] == out && oppositeBefore.outgoing[from] == back) {
                    "Unproved occupied reciprocal pair"
                }
                return out to back
            }
            val (oldForward, oldBack) = oldEdges(from, members(source, direction, current), prior, members(former, opposite))
            val (displacedForward, displacedBack) =
                oldEdges(to, members(destination, opposite, occupied), displacedId, members(displaced, direction))
            val removals = setOf(oldForward, oldBack, displacedForward, displacedBack)
            val plan = YouTrackDbRelationshipEditPlan.set(view, source, direction.use.end.slot, destination)
            check(removals.size == 4 && plan.parentChanges.isEmpty() && plan.removals.size == 4 &&
                plan.removals.mapTo(hashSetOf()) { it.rid.key() } == removals && plan.additions.size == 2 &&
                plan.additions.any { it.source === source && it.target === destination } &&
                plan.additions.any { it.source === destination && it.target === source }) { "Unexpected replacement plan" }

            val additions = YouTrackDbRelationshipWriter(session).apply(plan).additions
            val forward = additions.single { it.source === source }.rid.key()
            val reverse = additions.single { it.source === destination }.rid.key()
            val vacant = Members(emptyMap(), emptyMap())
            val sourceAfter = vacant.with(to, forward, reverse)
            val destinationAfter = vacant.with(from, reverse, forward)
            check(members(source, direction) == sourceAfter && members(destination, opposite) == destinationAfter &&
                members(former, opposite) == vacant && members(displaced, direction) == vacant) {
                "Unexpected native replacement membership"
            }

            val canonical = if (direction === primary) Replacement(from, to, displacedId, prior)
                else Replacement(to, from, prior, displacedId)
            val membership = if (direction === primary) canonical.digest(sourceAfter, destinationAfter, vacant, vacant)
                else canonical.digest(destinationAfter, sourceAfter, vacant, vacant)
            outcome = Outcome(installed, installed.evidence(membership,
                canonical.pairedPrimary, canonical.pairedReciprocal, canonical.releasedPrimary, canonical.releasedReciprocal))
        }

        /** If native application or readback fails, the caller must abort its transaction. */
        fun moveExistingLink(source: VertexEntityImpl, name: String, destination: VertexEntityImpl) {
            check(outcome == null) { "Only one existing relationship move is supported" }
            val direction = namedEnd(source, name, singletonCardinality)
            require(view.type(destination) == direction.use.target) { "Wrong destination type for [$name]" }
            if (replacementOnly) {
                replaceOccupiedPair(source, direction, destination)
                return
            }
            val current = checked(source, primary)
            val former = requireNotNull(current.singleOrNull()?.target) { "A move requires an assigned source" }
            require(former !== destination) { "A move requires a different destination" }
            val from = source.identity.key()
            val old = former.identity.key()
            val to = destination.identity.key()
            val sourceBefore = members(source, primary, current)
            val formerBefore = targetMembers(former)
            val destinationBefore = targetMembers(destination)
            check(listOf(from, old, to).all { it.position >= 0 } && formerBefore.without(from).stable() &&
                destinationBefore.stable()) { "A move requires persistent affected rows and unaffected edge identities" }
            val plan = YouTrackDbRelationshipEditPlan.set(view, source, primary.use.end.slot, destination)
            val expectedRemovals = (sourceBefore.outgoing.values + sourceBefore.incoming.values).toSet()
            check(plan.parentChanges.isEmpty() && plan.removals.size == directions.size &&
                plan.removals.mapTo(hashSetOf()) { it.rid.key() } == expectedRemovals &&
                plan.additions.size == directions.size && plan.additions.any { it.source === source && it.target === destination } &&
                (reciprocal == null || plan.additions.any { it.source === destination && it.target === source })) {
                "Unexpected existing move plan"
            }

            val written = YouTrackDbRelationshipWriter(session).apply(plan).additions
            val forward = written.single { it.source === source }.rid.key()
            val reverse = if (reciprocal == null) null else written.single { it.source === destination }.rid.key()
            val sourceAfter = sourceBefore.without(old).with(to, forward, reverse)
            val formerAfter = formerBefore.without(from)
            val destinationAfter = destinationBefore.with(from, reverse, forward)
            check(members(source, primary) == sourceAfter && targetMembers(former) == formerAfter &&
                targetMembers(destination) == destinationAfter) { "Unexpected native move membership" }
            val membership = Move(from, old, to).digest(listOf(sourceAfter, formerAfter, destinationAfter), ownership)
            outcome = Outcome(installed, installed.evidence(membership, from, old, to))
        }
    }
}

private inline fun compoundWitness(
    ordered: List<ExistingRelationshipMove.Installed>,
    membership: (Int, ExistingRelationshipMove.Installed) -> String,
) = witness {
    for ((index, installed) in ordered.withIndex()) {
        installed.addCompoundBindingWitness(this)
        // The per-move digest binds its decoded operands as well as both checked adjacency roles.
        writeUTF(membership(index, installed))
    }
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

private fun assignmentWitness(assignments: Map<Physical, Physical>) = witness {
    // All edges are new. Their RIDs are checked against both bags but are allocated at commit.
    writeInt(assignments.size)
    for (source in assignments.keys.sortedWith(compareBy(Physical::collection, Physical::position))) {
        physical(source)
        physical(assignments.getValue(source))
    }
}

private fun RID.key() = Physical(collectionId, collectionPosition)

private inline fun witness(write: DataOutputStream.() -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use(write)
    return HexFormat.of().formatHex(digest.digest())
}

private fun DataOutputStream.physical(id: Physical) {
    writeInt(id.collection)
    writeLong(id.position)
}

private fun DataOutputStream.properties(properties: Map<String, Property>) {
    fun nullable(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }
    writeInt(properties.size)
    for ((name, field) in properties.toSortedMap()) {
        writeUTF(name)
        writeUTF(field.owner)
        writeUTF(field.type.name)
        nullable(field.linkedType?.name)
        nullable(field.linkedClass)
        nullable(field.min)
        nullable(field.max)
        writeBoolean(field.mandatory)
        writeBoolean(field.notNull)
    }
}
