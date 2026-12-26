/*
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
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import com.jetbrains.youtrackdb.internal.core.storage.Storage
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.linkTargetEntityIdPropertyName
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
import kotlinx.dnq.migration.MigrationHistoricalDirectedLink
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
    private val preparedContract: Boolean = false,
    private val directRequiredPreparation: Boolean = false,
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
    private val fields = storage.groupBy({ it.owner }, { it.name }).mapValues { it.value.toSet() }
    private val helpers = edgeLabels.mapTo(hashSetOf(), ::linkTargetEntityIdPropertyName).also {
        if (layout == RelationshipLabelLayout.DNQ_RUNTIME) {
            for (binding in directions) it.add(linkTargetEntityIdPropertyName(binding.use.end.declaration.databaseName))
        }
    }
    private val classes = fields.keys
    private val preparedContents = if (preparedContract) directedContents() else null

    private fun directedContents() = PreparedDirectedLinkContents(
        primary.label, bags.single { it.role == OUTGOING }, bags.single { it.role == INCOMING }, ::stockField,
    )

    companion object {
        const val MAX_RECEIPT_LENGTH = 256
        private val edgeKeys = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
        private const val PREPARED_ASSIGNMENTS_RECEIPT = "1-prepared-assignments"
        private const val FINALIZED_REQUIRED_RECEIPT = "1-finalized-required-assignments"
        private const val OPERATION_LOCAL_RECEIPT = "1-operation-local-directed"
        private const val TWO_DIRECTED_MOVES_RECEIPT = "1-two-directed-moves"
        private const val COMPOUND_RADIX = 36

        /** The optional predecessor is an expected storage contract, not a second current declaration. */
        fun selectRequiredDirectedTightening(
            capture: CompleteDeclarationCapture, owner: String, name: String, target: String,
        ): RequiredDirectedTightening? {
            val layout = RelationshipLabelLayout.DNQ_RUNTIME
            val current = requireNotNull(select(capture, layout)) { "Missing current declaration for link tightening" }
            val end = current.primary.use.end.declaration
            require(!owner.equals(target, ignoreCase = true) && end.databaseNameOverride == null &&
                end.property.kotlinName == name && current.matchesDirectedSingleton(owner, name, target, end.cardinality) &&
                (end.cardinality == _0_1 || end.cardinality == _1)) {
                "Tightening requires the exact current stock directed singleton"
            }
            current.requireUncontestedStockDeclarations()
            if (end.cardinality == _0_1) return null

            val required = ExistingRelationshipMove(capture, current.primary, null, current.mapping, layout,
                exactStockDirected = true)
            val use = current.primary.use
            val optionalUse = use.copy(end = use.end.copy(declaration = end.copy(cardinality = _0_1)))
            val label = current.primary.label
            val optionalEdge = current.primary.edge.copy(uses = listOf(optionalUse), storage = optionalUse.requirements(label))
            val optionalMapping = ExpectedRelationshipMapping(
                ExpectedRelationshipTarget(mapOf(label to optionalEdge), emptyList(), emptyList(), emptyMap()),
            )
            val optional = ExistingRelationshipMove(capture,
                optionalMapping.select(end.property, use.end.slot), null, optionalMapping, layout, exactStockDirected = true)
            return RequiredDirectedTightening(optional, required)
        }

        fun selectOperationLocal(capture: CompleteDeclarationCapture): OperationLocalDirected? {
            val ends = capture.declarations.types.values.flatMap { it.endpoints }
            val end = ends.singleOrNull() ?: return null
            if (end.endType != DirectedAssociationEnd || end.cardinality != _0_1 ||
                end.databaseNameOverride != null || end.property.kotlinName != end.databaseName) return null
            return OperationLocalDirected(selectPreparedDirected(capture, end.property.owner, end.databaseName, end.oppositeType))
        }

        fun selectPreparedDirected(
            capture: CompleteDeclarationCapture, owner: String, name: String, target: String,
        ): ExistingRelationshipMove {
            val layout = RelationshipLabelLayout.DNQ_RUNTIME
            val current = requireNotNull(select(capture, layout)) { "Missing current declaration for prepared link" }
            val end = current.primary.use.end.declaration
            require(!owner.equals(target, ignoreCase = true) && current.matchesDirectedSingleton(owner, name, target) &&
                end.databaseNameOverride == null && end.property.kotlinName == name) {
                "Preparation requires the exact current stock optional directed singleton"
            }
            return ExistingRelationshipMove(capture, current.primary, null, current.mapping, layout,
                exactStockDirected = true, preparedContract = true).also { it.requireUncontestedStockDeclarations() }
        }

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

        /** Preflight custody only. Bind the typed descriptor against installed storage when a script actually uses it. */
        fun acquireInstalledOperationLocal(
            capture: CompleteDeclarationCapture,
            session: DatabaseSessionEmbedded,
            legacyInstalled: Installed? = null,
        ): OperationLocalScope {
            requireCommitted(session)
            requireCallerView(session)
            legacyInstalled?.requireLocalLegacy(capture, session)
            val storage = session.storage
            return object : OperationLocalScope {
                override val legacyInstalled = legacyInstalled

                override fun open(session: DatabaseSessionEmbedded): OperationLocalAccess {
                    check(session.storage === storage) { "Wrong installed operation-local relationship target" }
                    requireCallerView(session)
                    return InstalledLocalOperations(capture, session)
                }
            }
        }

        /** Current preparation and metadata proof, separate from a script's authority to use an installed link. */
        fun selectIndependentDirected(
            capture: CompleteDeclarationCapture, grant: MigrationHistoricalDirectedLink?,
        ): IndependentDirected? {
            val ends = capture.declarations.types.values.flatMap { it.endpoints }
            if (ends.size < 2 || ends.any { it.endType != DirectedAssociationEnd }) return null
            val layout = RelationshipLabelLayout.DNQ_RUNTIME
            val mapping = ExpectedRelationshipMapping(capture, layout)
            val plans = ends.map { end ->
                selectCurrentStockDirected(capture, mapping, end.property.owner, end.databaseName, end.oppositeType)
            }.sortedBy { it.primary.label }
            require(capture.links.keys == plans.mapTo(hashSetOf()) { it.primary.use.end.slot } &&
                plans.map { it.primary.label.lowercase() }.toSet().size == plans.size) {
                "Competing independent directed relationship labels"
            }
            val operation = grant?.let {
                requireNotNull(plans.singleOrNull { plan -> plan.matchesDirectedSingleton(it.owner, it.name, it.target) }) {
                    "Directed relationship grant does not match exactly one current end"
                }
            }
            return IndependentDirected(plans, operation)
        }

        private fun selectCurrentStockDirected(
            capture: CompleteDeclarationCapture, mapping: ExpectedRelationshipMapping,
            owner: String, name: String, target: String,
        ): ExistingRelationshipMove {
            val end = requireNotNull(capture.declarations.types[owner]?.endpoints?.singleOrNull { it.databaseName == name }) {
                "No exact declared installed link [$owner.$name]"
            }
            require(end.endType == DirectedAssociationEnd && end.cardinality == _0_1 && end.oppositeType == target &&
                end.registrationCategory == NATURAL && end.property.owner == owner && end.property.kotlinName == name &&
                end.databaseNameOverride == null && end.oppositeProperty == null && end.oppositeDatabaseNameOverride == null &&
                end.installedExtension == null) { "Not an exact stock optional directed link [$owner.$name -> $target]" }
            val slot = LinkSlotId(owner, name)
            val binding = mapping.select(end.property, slot)
            val origin = requireNotNull(binding.use.provenance) { "Missing runtime relationship origin for $slot" }
            require(binding.edge.uses.size == 1 && binding.use.effectiveSources == setOf(owner) &&
                binding.indexFields.isEmpty() && origin.declaringType == owner &&
                origin.delegateTargetCategory == NATURAL && origin.installedPluginOrdinals.isEmpty()) {
                "Unsupported stock directed binding at $slot"
            }
            return stockDirected(capture, mapping, binding, owner, target)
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

        private fun requireCallerView(session: DatabaseSessionEmbedded) {
            val tx = session.activeTransaction
            check(session.isActiveOnCurrentThread && tx.isActive && session.txSchemaState == null &&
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
            val bindings = ends.map { (type, end) ->
                val slot = LinkSlotId(type.name, end.property.kotlinName)
                requireConcreteStandalone(capture, type.name)
                require(end.registrationCategory == NATURAL && end.installedExtension == null &&
                    end.property.owner == type.name) { "Unsupported existing relationship end $slot" }
                mapping.select(end.property, slot).also {
                    require(it.edge.uses.size == 1 && it.use.effectiveSources == setOf(type.name) &&
                        it.indexFields.isEmpty()) { "Ambiguous or indexed relationship end $slot" }
                    if (layout == RelationshipLabelLayout.DNQ_RUNTIME || end.endType == DirectedAssociationEnd) {
                        val origin = requireNotNull(it.use.provenance) { "Missing relationship origin for $slot" }
                        require(origin.declaringType == type.name && origin.delegateTargetCategory == NATURAL &&
                            origin.installedPluginOrdinals.isEmpty()) { "Unsupported relationship origin for $slot" }
                    }
                }
            }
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
            ) { "Expected a supported singleton or optional-many relationship" }
            val forward = primary.use.end.declaration
            val reciprocal = bindings.singleOrNull { it !== primary }
            require(primary.use.source != primary.use.target &&
                capture.links.keys == bindings.mapTo(hashSetOf()) { it.use.end.slot } && mapping.indexFields.isEmpty()) {
                "Unsupported existing relationship binding"
            }
            if (reciprocal == null) {
                requireConcreteStandalone(capture, primary.use.target)
                require(forward.endType == DirectedAssociationEnd && forward.oppositeProperty == null &&
                    forward.oppositeDatabaseNameOverride == null) {
                    "Expected a directed link without a declared inverse"
                }
            } else {
                val reverse = reciprocal.use.end.declaration
                val aggregation = primary === child && reverse.endType == ParentEnd && reverse.cardinality == _0_n
                val ordinary = forward.endType == UndirectedAssociationEnd && reverse.endType == UndirectedAssociationEnd &&
                    (reverse.cardinality == _0_n || reverse.cardinality == _0_1)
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
            return ExistingRelationshipMove(capture, primary, reciprocal, mapping, layout)
        }

        private fun requireConcreteStandalone(capture: CompleteDeclarationCapture, name: String) {
            val types = capture.declarations.types
            val type = requireNotNull(types[name]) { "Missing modeled relationship endpoint [$name]" }
            require(type.registrationCategory == NATURAL && !type.isAbstract && type.ancestors.isEmpty() &&
                types.values.none { name in it.ancestors }) { "Unsupported existing relationship endpoint [$name]" }
        }
    }

    internal class OperationLocalDirected internal constructor(private val selected: ExistingRelationshipMove) {
        private val legacy by lazy {
            ExistingRelationshipMove(selected.capture, selected.primary, null, selected.mapping, selected.layout, exactStockDirected = true)
        }
        val footprint = RelationshipFootprint(selected.edgeLabels, selected.vertexFields)

        fun prepareNewStore(session: DatabaseSessionEmbedded) = selected.prepareNewStore(session)

        fun acquireOriginal(session: DatabaseSessionEmbedded): OperationLocalOriginal {
            requireCommitted(session)
            requireCallerView(session)
            val installed = if (session.schema.getClass(selected.primary.label) == null) {
                selected.verifyStockDirectedFootprint(session, present = false)
                checkNotNull(selected.preparedContents).requireAbsent(session)
                null
            } else legacy.acquireOriginal(session)
            return OperationLocalOriginal(selected, session.storage, installed)
        }

        fun isReceipt(evidence: String): Boolean = evidence.startsWith("$OPERATION_LOCAL_RECEIPT:")

        fun verifyReceipt(session: DatabaseSessionEmbedded, evidence: String) {
            require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized operation-local relationship receipt" }
            val parts = evidence.split(':')
            require(parts.size == 3 && parts[0] == OPERATION_LOCAL_RECEIPT &&
                parts[2].matches(Regex("[0-9a-f]{64}"))) { "Invalid operation-local relationship receipt" }
            val installed = selected.acquireOriginal(session)
            installed.verifyOperationLocalBindingWitness(parts[1])
            installed.open(session).verifyPreparedAssignments(parts[2])
        }
    }

    internal interface OperationLocalScope {
        val legacyInstalled: Installed?
        fun open(session: DatabaseSessionEmbedded): OperationLocalAccess
    }

    internal interface OperationLocalAccess {
        fun linkedRow(owner: String, name: String, targetType: String, source: VertexEntityImpl): VertexEntityImpl?
        fun setLink(owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl)
        fun finish(): Outcome?
    }

    internal class OperationLocalOriginal internal constructor(
        private val selected: ExistingRelationshipMove,
        private val storage: Storage,
        override val legacyInstalled: Installed?,
    ) : OperationLocalScope {
        val installed: Boolean get() = legacyInstalled != null

        override fun open(session: DatabaseSessionEmbedded): OperationLocalOperations {
            check(session.storage === storage) { "Wrong operation-local relationship target" }
            requireCallerView(session)
            return OperationLocalOperations(selected, session, legacyInstalled)
        }

        fun verifyPersisted(session: DatabaseSessionEmbedded) {
            check(session.storage === storage) { "Wrong operation-local relationship target" }
            if (legacyInstalled != null) legacyInstalled.verifyPersisted(session) else {
                requireCommitted(session)
                requireCallerView(session)
                selected.verifyStockDirectedFootprint(session, present = false)
            }
        }
    }

    internal class OperationLocalOperations internal constructor(
        private val selected: ExistingRelationshipMove,
        private val session: DatabaseSessionEmbedded,
        private val installed: Installed?,
    ) : OperationLocalAccess {
        private val tx = session.activeTransaction
        private val atomic = checkNotNull(tx.atomicOperation) { "Operation-local relationships require an owned writer" }
        private val expected = linkedMapOf<Physical, Physical>()
        private val existing by lazy { installed?.open(session) }
        private var layout: OwnedNewRelationshipLayout? = null
        private var view: YouTrackDbBoundRelationshipView? = null
        private var finished = false

        private fun requireWriter() {
            check(!finished && session.activeTransactionOrNull === tx && tx.isActive && tx.atomicOperation === atomic &&
                session.effectiveReadAtomicOperation === atomic && session.isActiveOnCurrentThread &&
                !tx.isCallBackProcessingInProgress && session.hooks.isEmpty()) {
                "Operation-local relationship lost the owned writer view"
            }
        }

        private fun guard() {
            requireWriter()
            check(layout?.isCurrent(session) ?: (session.txSchemaState == null)) {
                "Operation-local relationship lost its exact schema view"
            }
        }

        private fun operand(vertex: VertexEntityImpl, type: String) {
            require(vertex.boundedToSession === session && vertex.identity.isPersistent &&
                tx.loadRecord(vertex.identity) === vertex && vertex.getImmutableSchemaClass(session)?.name == type) {
                "Foreign, stale or wrong-type operation-local operand at ${vertex.identity}; expected [$type]"
            }
        }

        private fun bindIntent(owner: String, name: String, targetType: String, source: VertexEntityImpl) {
            guard()
            require(selected.matchesDirectedSingleton(owner, name, targetType)) { "No exact declared operation-local link [$owner.$name]" }
            operand(source, owner)
        }

        override fun linkedRow(owner: String, name: String, targetType: String, source: VertexEntityImpl): VertexEntityImpl? {
            bindIntent(owner, name, targetType, source)
            return view?.readOutgoing(source, selected.primary.use.end.slot)?.singleOrNull()?.target
                ?: existing?.linkedRow(source, name)
        }

        override fun setLink(owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl) {
            bindIntent(owner, name, targetType, source)
            operand(target, targetType)
            check(installed == null) { "Operation-local mutation requires a link newly created by this writer" }
            val active = view ?: createLayout()
            val plan = YouTrackDbRelationshipEditPlan.assignVacantDirected(
                active, selected.primary.use.end.slot, listOf(source to target),
            )
            YouTrackDbRelationshipWriter(session).apply(plan)
            check(expected.put(source.identity.key(), target.identity.key()) == null)
            check(active.readOutgoing(source, selected.primary.use.end.slot).single().target === target) {
                "Wrong pending operation-local membership"
            }
        }

        private fun createLayout(): YouTrackDbBoundRelationshipView {
            val label = selected.primary.label
            selected.verifyStockDirectedFootprint(session, present = false)
            checkNotNull(selected.preparedContents).requireAbsent(session)
            selected.prepareNewStore(session)
            requireWriter()
            session.schema.getClass(label).createIndex(legacyIndexName(label, edgeKeys, unique = true),
                SchemaClass.INDEX_TYPE.UNIQUE, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
            val owned = OwnedNewRelationshipLayout(session, label)
            layout = owned
            guard()
            selected.observeBound(session, owned)
            return YouTrackDbBoundRelationshipView.prepareOwnedNew(
                session, selected.capture, selected.selections.single(), selected.mapping, owned,
            ).also { view = it }
        }

        override fun finish(): Outcome? {
            guard()
            val active = view
            if (active == null) {
                check(layout == null) { "Incomplete operation-local relationship preparation" }
                finished = true
                return null
            }
            val actual = checkNotNull(selected.preparedContents).read(active)
            check(expected.isNotEmpty() && actual == expected) { "Unexpected operation-local relationship membership" }
            guard()
            val observed = selected.observeBound(session, checkNotNull(layout))
            val receipt = "$OPERATION_LOCAL_RECEIPT:${observed.digest(allocatedEdge = selected.primary.label)}:${assignmentWitness(actual)}"
            finished = true
            return selected.Outcome(receipt, OperationLocalDirected(selected)::verifyReceipt)
        }
    }

    internal class RequiredDirectedTightening internal constructor(
        private val optional: ExistingRelationshipMove,
        private val required: ExistingRelationshipMove,
    ) {
        private val outgoing = required.bags.single { it.role == OUTGOING }
        private val contents = optional.directedContents()
        private val prepared by lazy {
            ExistingRelationshipMove(optional.capture, optional.primary, null, optional.mapping, optional.layout,
                exactStockDirected = true, preparedContract = true, directRequiredPreparation = true)
        }
        val footprint = RelationshipFootprint(required.edgeLabels, required.vertexFields)

        /** The direct attempt starts from the same exact, empty optional backing as ordinary backfill. */
        fun prepareAbsentLink(session: DatabaseSessionEmbedded) = prepared.prepareAbsentLink(session)

        fun acquirePreparedOrAbsent(session: DatabaseSessionEmbedded): Installed? = prepared.acquirePreparedOrAbsent(session)

        /** After scripts and before the runner writes the receipt or completion IDs, still in its writer. */
        fun finalizePrepared(session: DatabaseSessionEmbedded, outcome: Outcome?): Outcome {
            val proof = checkNotNull(outcome?.pendingRequired) { "Missing pending required assignment coverage" }
            val receipt = proof.seal(session, prepared, outgoing)
            return required.Outcome(receipt, ::verifyFinalizedReceipt)
        }

        /** Check observed final metadata and every physical membership in the fresh committed view. */
        fun verifyFinalizedReceipt(session: DatabaseSessionEmbedded, evidence: String) {
            require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized required transition receipt" }
            val parts = evidence.split(':')
            require(parts.size == 3 && parts[0] == FINALIZED_REQUIRED_RECEIPT &&
                parts[2].matches(Regex("[0-9a-f]{64}"))) { "Invalid required transition receipt" }
            val installed = verifyRequired(session)
            installed.verifyBindingWitness(parts[1])
            installed.open(session).verifyRequiredMembershipWitness(contents, parts[2])
        }

        /** Null is exact required metadata; a non-null proof covers every current source under launcher custody. */
        fun acquireOriginal(session: DatabaseSessionEmbedded): OptionalCoverage? {
            requireCommitted(session)
            requireCallerView(session)
            val field = session.schema.getClass(outgoing.owner)?.getProperty(outgoing.name)
            if (field == null || field.min != "0" || field.max != "1" || field.isMandatory || field.isNotNull) {
                verifyRequired(session)
                return null
            }
            val original = optional.acquireOriginal(session)
            original.open(session).requireCoverage(contents)
            return OptionalCoverage(session.storage, original, outgoing)
        }

        /** Exact typed and stock index metadata only, in the caller's committed view. */
        fun verifyRequired(session: DatabaseSessionEmbedded): Installed = required.acquireOriginal(session)
    }

    internal class OptionalCoverage internal constructor(
        private val storage: Storage,
        private val original: Installed,
        private val outgoing: ExpectedLinkStorage,
    ) {
        private var consumed = false

        /** Only the launcher may carry this proof from its original read into the owned schema transaction. */
        fun tighten(session: DatabaseSessionEmbedded) {
            check(session.storage === storage && !consumed) { "Wrong target or spent relationship coverage" }
            original.verifyPersisted(session)
            consumed = true
            tightenOutgoing(session, outgoing)
        }
    }

    /** Short-lived owned-writer evidence; the finalized receipt retains no transaction handles. */
    internal class PendingRequiredAssignments internal constructor(
        private val owner: ExistingRelationshipMove,
        private val installed: Installed,
        private val view: YouTrackDbBoundRelationshipView,
        private val coveredStamp: Long,
        private val membershipWitness: String,
    ) {
        private var consumed = false

        fun seal(session: DatabaseSessionEmbedded, expected: ExistingRelationshipMove, outgoing: ExpectedLinkStorage): String {
            check(owner === expected && !consumed) { "Wrong or spent pending required assignment proof" }
            view.requireCurrent(session, coveredStamp)
            installed.verifyCurrent(session)
            val requiredWitness = installed.expectedRequiredBindingWitness(outgoing)
            consumed = true
            tightenOutgoing(session, outgoing)
            return "$FINALIZED_REQUIRED_RECEIPT:$requiredWitness:$membershipWitness"
        }
    }

    internal class IndependentDirected internal constructor(
        private val plans: List<ExistingRelationshipMove>,
        private val granted: ExistingRelationshipMove?,
    ) {
        val footprint = RelationshipFootprint(
            plans.flatMapTo(linkedSetOf()) { it.edgeLabels },
            plans.flatMap { it.bags }.groupBy({ it.owner }, { it.name }).mapValues { it.value.toSet() },
        )

        /** Current declarations share typed preparation, never a descriptor-driven bootstrap. */
        fun prepareNewStore(session: DatabaseSessionEmbedded) {
            val first = plans.first()
            YouTrackDbRelationshipSchemaPreparation(first.capture, plans.flatMap { it.selections }, first.mapping)
                .prepareNewStore(session)
        }

        fun acquireOriginal(session: DatabaseSessionEmbedded): IndependentInstalled {
            val ordered = plans.map { it.acquireOriginal(session) }
            val operation = granted?.let { ordered[plans.indexOf(it)] }
            return IndependentInstalled(footprint, ordered, operation)
        }

        fun isOperationLocalReceipt(evidence: String) = evidence.startsWith("$TWO_DIRECTED_MOVES_RECEIPT:")

        fun verifyOperationLocalReceipt(session: DatabaseSessionEmbedded, evidence: String) {
            check(granted == null && plans.size == 2) { "A legacy compound receipt requires exactly its two ungranted bindings" }
            require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized compound relationship receipt" }
            val parts = evidence.split(':')
            require(parts.size == 14 && parts[0] == TWO_DIRECTED_MOVES_RECEIPT &&
                parts.last().matches(Regex("[0-9a-f]{64}"))) { "Invalid compound relationship receipt" }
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
            acquireOriginal(session).verifyCompound(session, moves, parts.last())
        }
    }

    internal class IndependentInstalled internal constructor(
        val footprint: RelationshipFootprint,
        private val ordered: List<Installed>,
        val operation: Installed?,
    ) {

        fun verifyPersisted(session: DatabaseSessionEmbedded) {
            for (installed in ordered) installed.verifyPersisted(session)
        }

        internal fun verifyCompound(session: DatabaseSessionEmbedded, moves: List<Move>, expected: String) {
            val actual = compoundWitness(ordered) { index, installed ->
                installed.open(session).currentMoveMembership(moves[index])
            }
            check(actual == expected) { "Compound relationship receipt does not match both installed moves" }
        }
    }

    private data class LocalLink(val owner: String, val name: String, val target: String)

    private class InstalledLocalOperations(
        private val capture: CompleteDeclarationCapture,
        private val session: DatabaseSessionEmbedded,
    ) : OperationLocalAccess {
        private val tx = session.activeTransaction
        private val atomic = checkNotNull(tx.atomicOperation) { "Installed local relationships require an owned writer" }
        private val current by lazy { ExpectedRelationshipMapping(capture, RelationshipLabelLayout.DNQ_RUNTIME) }
        private val edits = mutableMapOf<LocalLink, LocalInstalledBinding>()
        private var finished = false

        private fun guard() {
            check(!finished && session.activeTransactionOrNull === tx && tx.atomicOperation === atomic) {
                "Installed local relationships lost the owned writer"
            }
            requireCallerView(session)
        }

        private fun bind(link: LocalLink): LocalInstalledBinding = edits.getOrPut(link) {
            val (owner, name, target) = link
            val ends = capture.declarations.types[owner]?.endpoints.orEmpty()
            val plan = if (ends.any { it.databaseName == name }) {
                selectCurrentStockDirected(capture, current, owner, name, target)
            } else {
                val mapping = ExpectedRelationshipMapping.historicalDirected(owner, name, target)
                val intent = checkNotNull(mapping.historicalIntent)
                val binding = mapping.select(intent.declaration, intent.slot)
                require(name.isNotBlank() && ends.none {
                    it.databaseName.equals(name, ignoreCase = true) || it.property.kotlinName.equals(name, ignoreCase = true)
                } && current.hasNoClaimOn(binding.label)) { "Historical link conflicts with the current model [$owner.$name]" }
                stockDirected(capture, mapping, binding, owner, target)
            }
            LocalInstalledBinding(plan, session)
        }

        override fun linkedRow(owner: String, name: String, targetType: String, source: VertexEntityImpl): VertexEntityImpl? {
            guard()
            return bind(LocalLink(owner, name, targetType)).linkedRow(source)
        }

        override fun setLink(owner: String, name: String, targetType: String, source: VertexEntityImpl, target: VertexEntityImpl) {
            guard()
            bind(LocalLink(owner, name, targetType)).setLink(source, target)
        }

        override fun finish(): Outcome? {
            guard()
            finished = true
            for (edit in edits.values) edit.verifyPending()
            return null
        }
    }

    /** In-memory expectations for edited rows and both ends; nothing here is a recovery receipt. */
    private class LocalInstalledBinding(private val plan: ExistingRelationshipMove, private val session: DatabaseSessionEmbedded) {
        private val bound = plan.observe(session)
        private val view = YouTrackDbBoundRelationshipView.prepare(session, plan.capture, plan.selections, mapping = plan.mapping)
        private val slot = plan.primary.use.end.slot
        private val owner = plan.primary.use.source
        private val targetType = plan.primary.use.target
        private data class SourceMembership(val target: Physical, val edge: Physical)
        private val expectedOutgoing = mutableMapOf<VertexEntityImpl, SourceMembership>()
        private val expectedIncoming = mutableMapOf<VertexEntityImpl, Map<Physical, Physical>>()

        private fun checkVertex(row: VertexEntityImpl, type: String) {
            require(view.type(row) == type && row.identity.isPersistent) { "Expected persistent [$type] relationship endpoint" }
            check(row.rawEntries.none { it.key in plan.helpers && it.value.exists() }) {
                "Unexpected stored relationship index helper on ${row.identity}"
            }
        }

        private fun outgoing(source: VertexEntityImpl): BoundRelationshipEdge? {
            checkVertex(source, owner)
            val rows = view.readOutgoing(source, slot)
            val edge = rows.singleOrNull()
            check(rows.isEmpty() || edge != null) { "Multiple optional directed targets on ${source.identity}" }
            edge?.let { checkVertex(it.target, targetType) }
            return edge
        }

        private fun incoming(target: VertexEntityImpl): Map<Physical, Physical> {
            checkVertex(target, targetType)
            return view.readIncomingFromExactSource(target, slot, owner).associate { it.source.key() to it.rid.key() }
        }

        private fun BoundRelationshipEdge.membership() = SourceMembership(target.identity.key(), rid.key())

        fun linkedRow(source: VertexEntityImpl): VertexEntityImpl? {
            val edge = outgoing(source)
            expectedOutgoing[source]?.let { check(edge?.membership() == it) { "Pending installed source membership changed" } }
            return edge?.target
        }

        fun setLink(source: VertexEntityImpl, target: VertexEntityImpl) {
            val old = outgoing(source)
            checkVertex(target, targetType)
            expectedOutgoing[source]?.let { check(old?.membership() == it) { "Pending installed source membership changed" } }
            if (old?.target === target) return
            val from = source.identity.key()
            val destination = incoming(target)
            expectedIncoming[target]?.let { check(destination == it) { "Pending installed target membership changed" } }
            check(from !in destination) { "Unexpected incoming edge from ${source.identity}" }
            val former = old?.target
            val remaining = former?.let {
                val before = incoming(it)
                expectedIncoming[it]?.let { expected -> check(before == expected) { "Pending installed target membership changed" } }
                check(before[from] == old.rid.key()) { "Unproved former incoming edge from ${source.identity}" }
                before - from
            }
            val edit = YouTrackDbRelationshipEditPlan.set(view, source, slot, target)
            check(edit.parentChanges.isEmpty() && edit.removals.singleOrNull()?.rid == old?.rid &&
                edit.removals.size == if (old == null) 0 else 1) { "Unexpected installed relationship removals" }
            val added = edit.additions.single()
            check(added.source === source && added.target === target) { "Unexpected installed relationship addition" }
            val written = YouTrackDbRelationshipWriter(session).apply(edit).additions.single().membership()
            val after = destination + (from to written.edge)
            check(outgoing(source)?.membership() == written && incoming(target) == after &&
                (former == null || incoming(former) == remaining)) { "Unexpected pending installed relationship membership" }
            expectedOutgoing[source] = written
            expectedIncoming[target] = after
            if (former != null) expectedIncoming[former] = checkNotNull(remaining)
        }

        fun verifyPending() {
            if (expectedOutgoing.isEmpty()) return
            check(plan.observe(session) == bound) { "Installed local relationship binding changed within the writer" }
            for ((source, expected) in expectedOutgoing) {
                check(outgoing(source)?.membership() == expected) { "Pending installed source membership changed" }
            }
            for ((target, expected) in expectedIncoming) {
                check(incoming(target) == expected) { "Pending installed target membership changed" }
            }
        }
    }

    private data class BindingFacts(val schema: SchemaFacts, val collections: Map<String, Set<Int>>) {
        fun digest(tightened: ExpectedLinkStorage? = null, allocatedEdge: String? = null) = witness {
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
                val field = tightened?.takeIf { it.owner == name }?.name
                properties(cls.declared, field)
                properties(cls.effective, field)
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

    private fun stockField(name: String): Boolean =
        bags.any { name.equals(it.name, ignoreCase = true) } || helpers.any { name.equals(it, ignoreCase = true) }

    private fun requireUncontestedStockDeclarations() {
        require(capture.declarations.types.values.none { type ->
            type.name.equals(primary.label, ignoreCase = true) ||
                type.scalars.any { scalar -> stockField(scalar.databaseName) } ||
                type.indexes.any { index -> index.fields.any { !it.isProperty || stockField(it.databaseName) } }
        }) { "Competing stock directed relationship declaration" }
    }

    /** Catalog proof only: no endpoint rows or index entries are opened for absent or unchanged startup. */
    private fun verifyStockDirectedFootprint(session: DatabaseSessionEmbedded, present: Boolean) {
        val schema = session.schema
        val label = primary.label
        val scope = if (historicalOnly) "historical" else "directed"
        for (name in vertexFields.keys) {
            val cls = schema.getClass(name)
            check(cls != null && cls.name == name && !cls.isAbstract && cls.isVertexType &&
                cls.superClassesNames.singleOrNull() == "V" && cls.collectionIds.isNotEmpty()) {
                "Invalid $scope endpoint class [$name]"
            }
        }
        for (cls in schema.classes) {
            check(!cls.name.equals(label, ignoreCase = true) || present && cls.name == label) {
                "Competing $scope edge class [${cls.name}]"
            }
            check(cls.superClassesNames.none { it in classes }) { "Competing $scope subclass [${cls.name}]" }
            for (property in cls.declaredProperties) {
                if (!stockField(property.name) && !property.linkedClass?.name.equals(label, ignoreCase = true)) continue
                check(present && bags.any { it.owner == cls.name && it.name == property.name }) {
                    "Unexpected $scope field [${cls.name}.${property.name}]"
                }
            }
        }

        val expectedIndex = legacyIndexName(label, edgeKeys, unique = true)
        var found = false
        for (index in session.sharedContext.indexManager.getIndexes(session)) {
            val definition = index.definition
            val competingField = definition?.properties.orEmpty().any { stockField(IndexDefinitionFactory.extractFieldName(it)) }
            if (!index.name.equals(expectedIndex, ignoreCase = true) &&
                !definition?.className.equals(label, ignoreCase = true) && !competingField) continue
            check(present && !found && index.name == expectedIndex && index.type == SchemaClass.INDEX_TYPE.UNIQUE.name &&
                definition?.className == label && definition.properties == edgeKeys && definition.types.size == edgeKeys.size &&
                definition.types.all { it == PropertyTypeInternal.LINK }) { "Unexpected $scope relationship index [${index.name}]" }
            found = true
        }
        check(found == present) { "Missing stock $scope relationship index [$expectedIndex]" }
    }

    private fun observe(session: DatabaseSessionEmbedded): BindingFacts {
        requireCallerView(session)
        return observeBound(session)
    }

    /** Caller supplies the normal committed-schema guard or the private newly owned layout guard. */
    private fun observeBound(session: DatabaseSessionEmbedded, owned: OwnedNewRelationshipLayout? = null): BindingFacts {
        val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
        for (selection in selections) {
            when (val bound = binder.bind(session, selection, selection.slot.host)) {
                is RelationshipOperationCheck.Prepared -> Unit
                is RelationshipOperationCheck.Rejected -> error("${bound.failure} ${bound.context}: ${bound.reason}")
            }
        }
        val schema = session.schema
        if (exactStockDirected) verifyStockDirectedFootprint(session, present = true)
        for (cls in schema.classes) {
            check(cls.superClassesNames.none { it in classes }) { "Competing relationship subclass [${cls.name}]" }
            for (bag in bags) {
                check(cls.name == bag.owner || !cls.existsProperty(bag.name)) {
                    "Competing relationship field [${cls.name}.${bag.name}]"
                }
            }
            check(cls.name !in vertexFields || helpers.none(cls::existsProperty)) {
                "Unexpected relationship index helper on [${cls.name}]"
            }
            if (ownership != null && cls.name in vertexFields) {
                check(!cls.existsProperty(PARENT_TO_CHILD_FIELD) && !cls.existsProperty(CHILD_TO_PARENT_FIELD)) {
                    "Unexpected declared aggregation roles on [${cls.name}]"
                }
            }
        }
        val reader = YouTrackDbRelationshipEvidenceReader()
        val facts = reader.readSchemaFields(session, fields, primary.label)
        if (reciprocal == null || collectionOnly || replacementOnly || ownership != null) for (field in storage) {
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
            check((if (name in edgeLabels) cls.isEdgeType else cls.isVertexType) && cls.collectionIds.isNotEmpty()) {
                "Missing concrete relationship extent for [$name]"
            }
            cls.collectionIds.toSet().also { ids ->
                check(ids.all {
                    if (owned?.label == name) owned.ownsCollection(session, it)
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

    /** The runner owns the schema transaction, including creation of the stock edge index before commit. */
    fun prepareAbsentLink(session: DatabaseSessionEmbedded) {
        val contents = checkNotNull(preparedContents) { "Link creation requires explicit preparation intent" }
        requireCommitted(session)
        requireCallerView(session)
        verifyStockDirectedFootprint(session, present = false)
        contents.requireAbsent(session)
        prepareNewStore(session)
    }

    /** In the original committed pending view, prove no layout or a fully installed, empty layout. */
    fun acquirePreparedOrAbsent(session: DatabaseSessionEmbedded): Installed? {
        val contents = checkNotNull(preparedContents) { "Expected an explicit prepared link selection" }
        requireCommitted(session)
        requireCallerView(session)
        if (session.schema.getClass(primary.label) == null) {
            verifyStockDirectedFootprint(session, present = false)
            contents.requireAbsent(session)
            return null
        }
        return Installed(session, preparedPending = true).also { it.open(session).requireEmptyPreparedLink() }
    }

    /** The runner owns launcher exclusion and calls this before any preparation or script. */
    fun acquireOriginal(session: DatabaseSessionEmbedded): Installed = Installed(session)

    /** Null grants no operation: only a retained-only intent may be wholly absent from the committed catalog. */
    fun acquireOriginalOrAbsent(session: DatabaseSessionEmbedded): Installed? {
        if (!historicalOnly) return acquireOriginal(session)
        requireCommitted(session)
        requireCallerView(session)
        if (session.schema.getClass(primary.label) != null) return acquireOriginal(session)
        verifyStockDirectedFootprint(session, present = false)
        return null
    }

    inner class Installed internal constructor(session: DatabaseSessionEmbedded, private val preparedPending: Boolean = false) {
        private val storage = session.storage
        private val original = run {
            requireCommitted(session)
            observe(session)
        }

        internal fun requireLocalLegacy(capture: CompleteDeclarationCapture, session: DatabaseSessionEmbedded) {
            val end = primary.use.end.declaration
            require(session.storage === storage && this@ExistingRelationshipMove.capture === capture && !historicalOnly &&
                !preparedPending && !preparedContract &&
                matchesDirectedSingleton(primary.use.source, end.databaseName, primary.use.target) &&
                capture.declarations.types.values.sumOf { it.endpoints.size } == 1) {
                "Legacy fallback requires this store's exact current optional directed singleton"
            }
            verifyCurrent(session)
        }

        fun matchesHistoricalLink(owner: String, name: String, target: String): Boolean =
            exactStockDirected && !preparedContract && this@ExistingRelationshipMove.matchesDirectedSingleton(owner, name, target)

        fun matchesPreparedLink(owner: String, name: String, target: String): Boolean =
            preparedContract && this@ExistingRelationshipMove.matchesDirectedSingleton(owner, name, target)

        internal fun requirePreparedPending() {
            check(preparedContract && preparedPending) { "Prepared assignment requires original empty evidence" }
        }

        internal fun assignmentEvidence(membershipWitness: String): String =
            "$PREPARED_ASSIGNMENTS_RECEIPT:${original.digest()}:$membershipWitness"

        /** Projection of the three allowed flags from independently checked optional facts, not an installed observation. */
        internal fun expectedRequiredBindingWitness(outgoing: ExpectedLinkStorage): String = original.digest(outgoing)

        internal fun addCompoundBindingWitness(output: DataOutputStream) {
            output.writeUTF(primary.label)
            output.writeUTF(original.digest())
        }

        internal fun verifyOperationLocalBindingWitness(expected: String) {
            check(original.digest(allocatedEdge = primary.label) == expected) {
                "Operation-local receipt does not match the installed relationship binding"
            }
        }

        internal fun verifyBindingWitness(expected: String) {
            check(original.digest() == expected) { "Receipt does not match the installed relationship binding" }
        }

        fun verifyPersisted(session: DatabaseSessionEmbedded) {
            requireCommitted(session)
            verifyCurrent(session)
        }

        internal fun verifyCurrent(session: DatabaseSessionEmbedded) {
            check(observe(session) == original) { "Installed relationship binding changed since original preflight" }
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
            if (preparedContract) {
                require(parts.size == 3 && parts[0] == PREPARED_ASSIGNMENTS_RECEIPT &&
                    parts[2].matches(Regex("[0-9a-f]{64}"))) { "Invalid prepared assignments receipt" }
                check(parts[1] == original.digest()) { "Prepared receipt does not match the installed binding" }
                open(session).verifyPreparedAssignments(parts[2])
                return
            }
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

    /** Bounded receipt; a direct batch also carries an owned-writer proof until finalization. */
    inner class Outcome internal constructor(
        val evidence: String,
        private val verify: (DatabaseSessionEmbedded, String) -> Unit,
        internal val pendingRequired: PendingRequiredAssignments? = null,
    ) {
        internal constructor(installed: Installed, evidence: String, pendingRequired: PendingRequiredAssignments? = null) :
            this(evidence, installed::verifyPersistedOutcome, pendingRequired)

        fun verifyPersisted(session: DatabaseSessionEmbedded) = verify(session, evidence)
    }

    inner class Operations internal constructor(private val session: DatabaseSessionEmbedded, private val installed: Installed) {
        private val view = run {
            installed.verifyCurrent(session)
            YouTrackDbBoundRelationshipView.prepare(session, capture, selections, mapping = mapping)
        }
        var outcome: Outcome? = null
            private set
        private var assignedPreparedLink = false

        internal fun requireCoverage(contents: PreparedDirectedLinkContents) = contents.requireCoverage(view)

        internal fun requireEmptyPreparedLink() {
            val contents = checkNotNull(preparedContents)
            check(contents.read(view).isEmpty()) { "Prepared relationship must be initially empty" }
        }

        internal fun verifyPreparedAssignments(expected: String) {
            val contents = checkNotNull(preparedContents)
            check(assignmentWitness(contents.read(view)) == expected) { "Persisted prepared membership differs" }
        }

        internal fun verifyRequiredMembershipWitness(contents: PreparedDirectedLinkContents, expected: String) {
            check(assignmentWitness(contents.read(view, required = true)) == expected) { "Finalized required membership differs" }
        }

        /** One caller-owned batch, including an explicit checked empty batch. */
        fun assignPreparedLink(name: String, assignments: List<Pair<VertexEntityImpl, VertexEntityImpl>>) {
            installed.requirePreparedPending()
            require(name == primary.use.end.declaration.databaseName) { "Wrong prepared link [$name]" }
            check(!assignedPreparedLink && outcome == null) { "Only one prepared assignment batch is supported" }
            requireCommitted(session)
            requireEmptyPreparedLink()
            val plan = YouTrackDbRelationshipEditPlan.assignVacantDirected(view, primary.use.end.slot, assignments)
            assignedPreparedLink = true
            if (plan.additions.isEmpty() && !directRequiredPreparation) return
            val expected = plan.additions.associate { it.source.identity.key() to it.target.identity.key() }
            if (plan.additions.isNotEmpty()) YouTrackDbRelationshipWriter(session).apply(plan)
            val actual = checkNotNull(preparedContents).read(view, required = directRequiredPreparation)
            check(actual == expected) { "Pending prepared membership differs from the assignment batch" }
            check(actual.isNotEmpty()) { "Direct required transition requires existing source assignments" }
            val membershipWitness = assignmentWitness(actual)
            val pending = if (directRequiredPreparation) {
                PendingRequiredAssignments(this@ExistingRelationshipMove, installed, view, view.stamp(), membershipWitness)
            } else null
            outcome = Outcome(installed, installed.assignmentEvidence(membershipWitness), pending)
        }

        private fun opposite(binding: ExpectedRelationshipBinding) = if (binding === primary) reciprocal else primary

        private fun namedEnd(source: VertexEntityImpl, name: String, cardinality: AssociationEndCardinality): ExpectedRelationshipBinding {
            val type = view.type(source)
            return requireNotNull(directions.singleOrNull {
                it.use.source == type && it.use.end.declaration.cardinality == cardinality &&
                    it.use.end.declaration.databaseName == name
            }) { "No declared $cardinality end [$name] on ${source.identity}" }
        }

        private fun checkHelpers(vertex: VertexEntityImpl) {
            check(vertex.rawEntries.none { it.key in helpers && it.value.exists() }) {
                "Unexpected stored relationship index helper on ${vertex.identity}"
            }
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
            checkHelpers(source)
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
                outgoing.forEach { checkHelpers(it.target) }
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
            checkHelpers(target)
            val incoming = view.readIncomingFromExactSource(target, primary.use.end.slot, primary.use.source)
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
            require(!preparedContract) { "Prepared links accept only the checked assignment batch" }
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

private fun tightenOutgoing(session: DatabaseSessionEmbedded, outgoing: ExpectedLinkStorage) {
    val tx = session.activeTransaction
    val atomic = checkNotNull(tx.atomicOperation) { "Required relationship tightening needs an owned writable transaction" }
    fun requireCustody() {
        check(session.isActiveOnCurrentThread && session.activeTransactionOrNull === tx && tx.isActive &&
            tx.atomicOperation === atomic && session.effectiveReadAtomicOperation === atomic &&
            !tx.isCallBackProcessingInProgress) { "Required relationship tightening lost the caller transaction" }
    }
    val property = session.schema.getClass(outgoing.owner).getProperty(outgoing.name)
    property.setMin("1")
    requireCustody()
    property.setMandatory(true)
    requireCustody()
    property.setNotNull(true)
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

private fun DataOutputStream.properties(properties: Map<String, Property>, tightened: String?) {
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
        val required = name == tightened
        nullable(if (required) "1" else field.min)
        nullable(field.max)
        writeBoolean(required || field.mandatory)
        writeBoolean(required || field.notNull)
    }
}
