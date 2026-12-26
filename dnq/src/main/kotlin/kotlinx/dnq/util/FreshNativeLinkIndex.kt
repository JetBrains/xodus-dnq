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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexLookup
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.linkTargetEntityIdPropertyName
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.CommittedIndexView
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.ModelIndexDefinition
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.PhysicalIndexView
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.VertexFact
import jetbrains.exodus.query.metadata.inPhysicalIndexView
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.matchesScalar
import jetbrains.exodus.query.metadata.rejection

/** Opt-in intent. Only the identities proved during readiness may be admitted to the runtime. */
internal class NativeLinkIndexes private constructor(
    private val entries: List<Entry>,
    val linkAddresses: Set<IndexFieldAddress>,
    private val phases: DeclarationIndexPhases,
    private val evidence: YouTrackDbIndexEvidence,
    private val stock: StockNativeIndexScope,
) {
    val lookups: List<NativeLinkIndexLookup> = entries.map(Entry::lookup)
    private val names = lookups.mapTo(linkedSetOf(), NativeLinkIndexLookup::indexName)

    /** The runner owns exclusive custody of a newly created store and has committed its typed schema. */
    fun buildNew(session: DatabaseSessionEmbedded) = phases.build(session, names, emptySet(), requireEmpty = true)

    /** Outside a transaction; verify surviving indexes and build only missing ones in declaration order. */
    fun buildPopulated(session: DatabaseSessionEmbedded) = phases.build(session, names, emptySet())

    /** Metadata only. Independent schema preflight must authorize any preparation of an absent or weaker input. */
    fun inspect(
        session: DatabaseSessionEmbedded,
        allowMissing: Boolean,
        allowPredecessor: Boolean = allowMissing,
    ): Set<String> {
        val origin = CommittedIndexView(session)
        val installed = session.inPhysicalIndexView<Set<String>>({ throw it.rejection("native application indexes") }) { view ->
            stock.verifyMetadata(session, view)
            val predecessors = mutableMapOf<String, AssociationEndCardinality>()
            val installedLinkOnly = mutableMapOf<IndexFieldAddress, NativeLinkBindingRequest>()
            val notReady = buildSet<ModelIndexDefinition> {
                if (allowMissing || allowPredecessor) for (entry in entries) {
                    val (scopeReady, installedBounds) = entry.keyInputs(session)
                    if (allowPredecessor && installedBounds != null && installedBounds != entry.bounds) {
                        predecessors[entry.lookup.edgeClass] = installedBounds
                    }
                    if (scopeReady && installedBounds != null) continue
                    check(allowMissing) { "Unprepared index key fields for [${entry.lookup.indexName}]" }
                    // This is just an unused catalog name, not missing native definition evidence.
                    view.requireAbsentCatalogName(entry.lookup.indexName)
                    add(entry.backing)
                    if (installedBounds != null) {
                        installedLinkOnly[entry.address] = NativeLinkBindingRequest(entry.slot, setOf(entry.lookup.sourceClass))
                    }
                }
            }
            val binder = evidence.inspectingBindings(predecessors)
            if (installedLinkOnly.isNotEmpty()) {
                // A missing or still-optional scalar does not excuse a malformed installed link.
                val links = binder.readVerified(session, installedLinkOnly)
                if (links is NativeLinkBindingEvidence.Rejected) error("${links.kind}: ${links.reason}")
            }
            val checks = phases.compareReadyNative(session, view, notReady, binder).iterator()
            buildSet {
                for (entry in entries) {
                    if (entry.backing in notReady) continue
                    val result = checks.next()
                    val name = entry.lookup.indexName
                    val status = result.check.status
                    if (status != COMPATIBLE && !(allowMissing && status == CONFIRMED_MISSING)) {
                        throw result.check.rejection(name)
                    }
                    check(result.name == name) { "Unexpected native index identity ${result.name}; expected $name" }
                    if (status == COMPATIBLE) add(name)
                }
            }
        }
        origin.requireCurrent(session)
        return installed
    }

    private class Entry(
        val backing: ModelIndexDefinition,
        val lookup: NativeLinkIndexLookup,
        val address: IndexFieldAddress,
        val slot: LinkSlotId,
        val bounds: AssociationEndCardinality,
        private val incomingBag: String,
    ) {
        fun keyInputs(session: DatabaseSessionEmbedded): KeyInputs {
            val schema = session.schema
            val owner = checkNotNull(schema.getClass(lookup.sourceClass)?.takeIf { it.name == lookup.sourceClass }) {
                "Missing native index owner [${lookup.sourceClass}]"
            }
            val target = checkNotNull(schema.getClass(lookup.targetClass)?.takeIf { it.name == lookup.targetClass }) {
                "Missing native index target [${lookup.targetClass}]"
            }
            val edge = schema.getClass(lookup.edgeClass)
            val outgoing = owner.getProperty(lookup.outgoingBag)
            val incoming = target.getProperty(incomingBag)
            val missingLink = edge == null && outgoing == null && incoming == null
            check(missingLink || edge != null && outgoing != null && incoming != null) {
                "Incomplete native index link storage for [${lookup.indexName}]"
            }
            val scalar = backing.fields[1]
            val scope = owner.getProperty(lookup.scopeProperty)
            val scopeReady = scope?.matchesScalar(lookup.scopeProperty, scalar) == true
            check(scopeReady || scope == null || scope.matchesScalar(lookup.scopeProperty, scalar.copy(optional = true))) {
                "Incompatible native index scope [${lookup.sourceClass}.${lookup.scopeProperty}]"
            }
            if (missingLink) return KeyInputs(scopeReady, null)
            check(outgoing != null && outgoing.type == LINKBAG && outgoing.ownerClass.name == lookup.sourceClass &&
                outgoing.linkedClass?.name == lookup.edgeClass) { "Incompatible native BAG for [${lookup.indexName}]" }
            val observed = if (outgoing.isMandatory) _1 else _0_1
            check(outgoing.min == observed.minimumLinks && outgoing.max == observed.maximumLinks &&
                outgoing.isNotNull == observed.requiresLink) { "Unsupported native BAG bounds for [${lookup.indexName}]" }
            return KeyInputs(scopeReady, observed)
        }
    }

    private data class KeyInputs(val scopeReady: Boolean, val installedBounds: AssociationEndCardinality?)

    companion object {
        fun select(capture: CompleteDeclarationCapture): NativeLinkIndexes? {
            val types = capture.declarations.types
            val count = types.values.sumOf { it.indexes.size }
            if (count == 0 && capture.indexLinkSlots.isEmpty()) return null
            val plan = capture.planIndexes(autoIndex = false)
            require(plan.model.required.size == count && plan.model.coverage.size == count) {
                "Expected exactly one native backing per application index declaration"
            }
            val coverage = plan.model.coverage.associateBy { it.backing }
            require(coverage.size == count) { "Ambiguous application index declarations" }
            val projection = capture.expectedRelationshipTarget(RelationshipLabelLayout.DNQ_RUNTIME)
            val mapping = ExpectedRelationshipMapping(projection)
            val adapter = ExpectedNativeLinkIndexAdapter(projection)
            val slots = linkedMapOf<IndexFieldAddress, LinkSlotId>()
            val entries = plan.planExpectedNativeIndexes(adapter).map { (backing, expected) ->
                val owner = types.getValue(backing.owner)
                val ordinal = requireNotNull(coverage.getValue(backing).declaredIndexPosition) { "Expected a declared application index" }
                val declaration = owner.indexes[ordinal]
                require(declaration.owner == owner.name && backing.unique && expected.size == 2 &&
                    expected[0] is ExpectedNativeIndexField.Link && expected[1] is ExpectedNativeIndexField.Scalar) {
                    "Expected an ordered native application index [link, scope] on ${owner.name}"
                }
                val keys = capture.indexKeys.getValue(owner.name)[ordinal]
                val address = IndexFieldAddress(owner.name, ordinal, 0)
                val slot = LinkSlotId(owner.name, keys[0])
                slots[address] = slot
                val end = requireNotNull(owner.endpoints.singleOrNull { it.property.kotlinName == slot.key }) {
                    "Missing or ambiguous native index link $slot"
                }
                val origin = capture.links[slot]
                require(end.property.owner == owner.name && end.databaseName == declaration.fields[0].databaseName &&
                    (end.cardinality == _0_1 || end.cardinality == _1) && end.endType == DirectedAssociationEnd &&
                    end.registrationCategory == NATURAL && end.installedExtension == null &&
                    origin?.declaringType == owner.name && origin.delegateTargetCategory == NATURAL &&
                    origin.installedPluginOrdinals.isEmpty()) { "Expected a directed singleton declared at $slot" }
                for (name in setOf(owner.name, end.oppositeType)) {
                    val type = requireNotNull(types[name]) { "Missing native index endpoint $name" }
                    require(type.registrationCategory == NATURAL && !type.isAbstract && type.ancestors.isEmpty() &&
                        types.values.none { name in it.ancestors }) { "Unsupported native index endpoint $name" }
                }
                val scope = owner.scalars.singleOrNull { it.property.kotlinName == keys[1] }
                val scalar = backing.fields[1]
                require(scope != null && scope.property.owner == owner.name && scope.requirement == REQUIRED &&
                    scope.databaseName == declaration.fields[1].databaseName && scalar.resolved && scalar.keyType == INTEGER &&
                    scalar.optional == false && scalar.declaration == scope.property) {
                    "Native index scope must resolve to one required local integer on ${owner.name}"
                }
                val link = (expected[0] as ExpectedNativeIndexField.Link).binding
                val binding = mapping.select(end.property, slot)
                require(binding.edge.uses.size == 1 && link.declaringClass == owner.name && link.targetVertexClass == end.oppositeType &&
                    !link.propertyName.equals(scope.databaseName, ignoreCase = true) &&
                    types.keys.none { it.equals(link.edgeClass, ignoreCase = true) }) { "Ambiguous native index storage at $slot" }
                val name = legacyIndexName(owner.name, listOf(link.propertyName, scope.databaseName), unique = true)
                val lookup = NativeLinkIndexLookup(name, owner.name, end.databaseName, link.propertyName, link.edgeClass,
                    link.targetVertexClass, scope.databaseName)
                Entry(backing, lookup, address, slot, end.cardinality,
                    binding.edge.storage.single { it.role == LinkStorageRole.INCOMING }.name)
            }
            require(slots == capture.indexLinkSlots) { "Missing or ambiguous ordered native index links" }
            val reserved = types.keys.mapTo(hashSetOf()) {
                legacyIndexName(it, listOf(LOCAL_ENTITY_ID_PROPERTY_NAME), unique = false)
            }
            for (label in projection.edges.keys) {
                reserved.add(legacyIndexName(label, listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true))
            }
            val names = reserved.toMutableSet()
            for (entry in entries) {
                val name = entry.lookup.indexName
                require(names.none { it.equals(name, ignoreCase = true) }) { "Conflicting planned index name '$name'" }
                names.add(name)
            }
            val helpers = mutableMapOf<String, MutableSet<String>>()
            for ((label, edge) in projection.edges) for (use in edge.uses) {
                val logical = linkTargetEntityIdPropertyName(use.end.declaration.databaseName)
                val normalized = linkTargetEntityIdPropertyName(label)
                for (endpoint in use.effectiveSources + use.target) {
                    helpers.getOrPut(endpoint) { hashSetOf() }.addAll(listOf(logical, normalized))
                }
            }
            val stock = StockNativeIndexScope(types.keys + projection.edges.keys, names, helpers)
            val evidence = YouTrackDbIndexEvidence(capture, mapping, stock)
            val phases = DeclarationIndexPhases(plan, adapter, evidence, reserved, stock::verifyMetadata)
            return NativeLinkIndexes(entries, slots.keys.toSet(), phases, evidence, stock)
        }
    }
}

/** Stock runtime permits only the modeled native applications and separately managed identity/edge backings. */
internal class StockNativeIndexScope(
    private val owners: Set<String>,
    private val allowedNames: Set<String>,
    private val helpers: Map<String, Set<String>>,
) {
    fun verifyMetadata(session: DatabaseSessionEmbedded, view: PhysicalIndexView) {
        view.requireOnlyOwnedIndexes(owners, allowedNames)
        for ((owner, names) in helpers) {
            val cls = session.schema.getClass(owner) ?: continue
            val helper = names.firstOrNull(cls::existsProperty)
            check(helper == null) { "Cannot exclude existing helper [$owner.$helper]" }
        }
    }

    fun requireNoOccupiedHelper(row: VertexFact) {
        val helper = helpers[row.concrete]?.firstOrNull { it in row.fields }
        check(helper == null) { "Occupied helper [${row.concrete}.$helper] on ${row.id}" }
    }
}
