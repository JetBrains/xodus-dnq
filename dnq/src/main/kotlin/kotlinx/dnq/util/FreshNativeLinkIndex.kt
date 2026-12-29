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

import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import jetbrains.exodus.entitystore.youtrackdb.NativeIndexKey
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexLookup
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.BoundPhaseIndex
import jetbrains.exodus.query.metadata.CommittedIndexView
import jetbrains.exodus.query.metadata.ModelIndexCoverage
import jetbrains.exodus.query.metadata.ModelIndexDefinition
import jetbrains.exodus.query.metadata.NativeIndexDefinition
import jetbrains.exodus.query.metadata.NativeIndexScopeCheck
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.PhysicalIndexView
import jetbrains.exodus.query.metadata.inPhysicalIndexView
import jetbrains.exodus.query.metadata.isBareIndexKey
import jetbrains.exodus.query.metadata.isPlainScalar
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.lowerIndexDefinitionsForComparison
import jetbrains.exodus.query.metadata.matchesScalar
import jetbrains.exodus.query.metadata.rejection
import java.util.IdentityHashMap

/** Opt-in intent. Only the identities proved during readiness may be admitted to the runtime. */
internal class NativeLinkIndexes private constructor(
    private val entries: List<Entry>,
    val linkAddresses: Set<IndexFieldAddress>,
    internal val phases: DeclarationIndexPhases,
    private val evidence: YouTrackDbIndexEvidence,
    private val verifyCatalog: (PhysicalIndexView, Set<String>) -> Unit,
) {
    val lookups: List<NativeLinkIndexLookup> = entries.mapNotNull(Entry::lookup)
    val names: Set<String> = entries.mapTo(linkedSetOf(), Entry::name)

    /** Outside a transaction; verify surviving definitions and build only missing ones in declaration order. */
    fun buildPopulated(
        session: DatabaseSessionEmbedded,
        ignoredIndexes: Set<String> = emptySet(),
        beforeCreate: (String) -> Unit = {},
    ) = phases.build(session, names, emptySet(), ignoredIndexes = ignoredIndexes, beforeCreate = beforeCreate)

    /**
     * Create exactly the planned names previously proved absent by the readiness inspection.
     * Neither selection nor DDL opens a transaction; the caller must inspect the committed
     * catalog once afterward, even if a duplicate fill fails.
     */
    internal fun createMissing(
        session: DatabaseSessionEmbedded, missing: Set<String>, beforeCreate: (String) -> Unit = {},
    ) {
        check(!session.isTxActive) { "Non-transactional index creation requires no active transaction" }
        require(names.containsAll(missing)) { "Unknown native index names: ${missing - names}" }
        val batch = entries.mapNotNullTo(ArrayList(missing.size)) { if (it.name in missing) it.definition else null }
        phases.createMissing(session, batch, beforeCreate)
    }

    /** Model inputs only; the runner uses their committed definitions to rule out client ownership. */
    fun recoveryInputs(names: Set<String>): Map<String, Set<String>> = buildMap<String, MutableSet<String>> {
        for (entry in this@NativeLinkIndexes.entries) {
            if (entry.name !in names) continue
            val keys = entry.definition.native?.components?.map { it.property }
                ?: entry.definition.modeled.keys.map { checkNotNull(it) }
            getOrPut(entry.backing.owner) { linkedSetOf() }.addAll(keys)
        }
    }

    /** Metadata only. Independent schema preflight must authorize preparation of any absent or weaker input. */
    fun inspect(
        session: DatabaseSessionEmbedded,
        allowMissing: Boolean,
        allowPredecessor: Boolean = allowMissing,
        ignoredIndexes: Set<String> = emptySet(),
        recoveryBatch: Set<String>? = null,
    ): Set<String> {
        val origin = CommittedIndexView(session)
        val installed = session.inPhysicalIndexView<Set<String>>(
            { throw it.rejection("native application indexes") }, allowScalarPredecessor = allowPredecessor,
        ) { view ->
            verifyCatalog(view, ignoredIndexes)
            if (recoveryBatch != null) view.requireExactCatalogNames(recoveryBatch)
            val predecessors = mutableMapOf<String, AssociationEndCardinality>()
            val installedLinkOnly = mutableMapOf<IndexFieldAddress, NativeLinkBindingRequest>()
            val linkPresence = mutableMapOf<LinkInput, Boolean>()
            val schema = session.schema
            val notReady = buildSet<ModelIndexDefinition> {
                if (allowMissing || allowPredecessor) for (entry in entries) {
                    var present = 0
                    for (input in entry.links.values) if (linkPresence.getOrPut(input) {
                        input.checkInstalled(schema, entry.name, allowPredecessor, predecessors)
                    }) present++
                    if (entry.scalarsReady(schema, allowPredecessor) && present == entry.links.size) continue
                    check(allowMissing && recoveryBatch == null) { "Unprepared index key fields for [${entry.name}]" }
                    // This is just an unused catalog name, not missing native definition evidence.
                    view.requireAbsentCatalogName(entry.name)
                    add(entry.backing)
                    if (present != 0) {
                        val classes = when (val scope = view.nativeSourceScope(entry.backing.owner, entry.requestOwners)) {
                            is NativeIndexScopeCheck.Resolved -> scope.sourceClasses
                            is NativeIndexScopeCheck.Rejected -> throw scope.check.rejection(entry.name)
                        }
                        for ((address, input) in entry.links) if (linkPresence.getValue(input)) {
                            installedLinkOnly[address] = NativeLinkBindingRequest(input.slot, classes)
                        }
                    }
                }
            }
            val binder = evidence.inspectingBindings(predecessors)
            if (installedLinkOnly.isNotEmpty()) {
                // An unavailable key never excuses a malformed or shadowed installed key BAG.
                val links = binder.readVerified(session, installedLinkOnly)
                if (links is NativeLinkBindingEvidence.Rejected) error("${links.kind}: ${links.reason}")
            }
            val checks = phases.compareReadyNative(session, view, notReady, binder).iterator()
            buildSet {
                for (entry in entries) {
                    if (entry.backing in notReady) continue
                    val result = checks.next()
                    val status = result.check.status
                    val expectedMissing = allowMissing && status == CONFIRMED_MISSING &&
                        (recoveryBatch == null || entry.name in recoveryBatch)
                    if (status != COMPATIBLE && !expectedMissing) {
                        throw result.check.rejection(entry.name)
                    }
                    check(result.backing === entry.backing && result.name == entry.name) {
                        "Unexpected native index identity ${result.name}; expected ${entry.name}"
                    }
                    if (status == COMPATIBLE) add(entry.name)
                }
            }
        }
        origin.requireCurrent(session)
        return installed
    }

    private class Entry(
        val backing: ModelIndexDefinition,
        val name: String,
        val definition: BoundPhaseIndex,
        val lookup: NativeLinkIndexLookup?,
        val links: Map<IndexFieldAddress, LinkInput>,
        val requestOwners: Set<String>,
    ) {
        fun scalarsReady(schema: Schema, allowPredecessor: Boolean): Boolean {
            val owner = checkNotNull(schema.getClass(backing.owner)?.takeIf { it.name == backing.owner }) {
                "Missing native index owner [${backing.owner}]"
            }
            var ready = true
            for (scalar in backing.fields) {
                if (!scalar.field.isProperty) continue
                val name = scalar.field.databaseName
                val installed = owner.getProperty(name)
                if (installed == null) {
                    ready = false
                } else check(installed.matchesScalar(name, scalar, allowPredecessor)) {
                    "Incompatible native index scalar [${backing.owner}.$name]"
                }
            }
            return ready
        }
    }

    private class LinkInput(
        val slot: LinkSlotId,
        val field: ExpectedNativeLinkField,
        private val incoming: String,
        private val bounds: AssociationEndCardinality,
    ) {
        fun checkInstalled(
            schema: Schema,
            indexName: String,
            allowPredecessor: Boolean,
            predecessors: MutableMap<String, AssociationEndCardinality>,
        ): Boolean {
            val owner = checkNotNull(schema.getClass(field.declaringClass)?.takeIf { it.name == field.declaringClass }) {
                "Missing native BAG owner [${field.declaringClass}]"
            }
            val target = checkNotNull(schema.getClass(field.targetVertexClass)?.takeIf { it.name == field.targetVertexClass }) {
                "Missing native index target [${field.targetVertexClass}]"
            }
            val edge = schema.getClass(field.edgeClass)
            val out = owner.getProperty(field.propertyName)
            val back = target.getProperty(incoming)
            if (edge == null && out == null && back == null) return false
            check(edge?.name == field.edgeClass && out != null && back != null) {
                "Incomplete native index link storage for [$indexName] at $slot"
            }
            check(out.type == LINKBAG && out.ownerClass.name == field.declaringClass && out.linkedClass?.name == field.edgeClass) {
                "Incompatible native BAG for [$indexName] at $slot"
            }
            fun matches(candidate: AssociationEndCardinality) = out.min == candidate.minimumLinks &&
                out.max == candidate.maximumLinks && out.isMandatory == candidate.requiresLink && out.isNotNull == candidate.requiresLink
            if (matches(bounds)) return true
            val predecessor = bounds.withRequiredLink(!bounds.requiresLink)
            check(allowPredecessor && matches(predecessor)) {
                "Unsupported native BAG bounds for [$indexName] at $slot"
            }
            val old = predecessors.put(field.edgeClass, predecessor)
            check(old == null || old == predecessor) { "Inconsistent native BAG bounds at $slot" }
            return true
        }
    }

    companion object {
        fun select(
            capture: CompleteDeclarationCapture,
            plan: DeclarationIndexPlan = capture.planIndexes(autoIndex = false),
            projection: ExpectedRelationshipTarget = capture.expectedRelationshipTarget(RelationshipLabelLayout.DNQ_RUNTIME),
        ): NativeLinkIndexes? {
            val types = capture.declarations.types
            require(plan.indexLinkSlots == capture.indexLinkSlots) { "Missing or ambiguous ordered native index links" }
            require(plan.model.coverage.count { it.declaredIndexPosition != null } == types.values.sumOf { it.indexes.size }) {
                "Incomplete application index declaration plan"
            }
            if (plan.model.required.isEmpty()) return null
            val mapping = ExpectedRelationshipMapping(projection)
            val adapter = ExpectedNativeLinkIndexAdapter(projection)
            val coverage = IdentityHashMap<ModelIndexDefinition, MutableList<ModelIndexCoverage>>()
            for (request in plan.model.coverage) coverage.getOrPut(request.backing) { arrayListOf() }.add(request)
            val addresses = linkedSetOf<IndexFieldAddress>()
            val inputs = HashMap<LinkSlotId, LinkInput>()
            val modeled = IdentityHashMap<ModelIndexDefinition, jetbrains.exodus.query.metadata.PhysicalIndexDefinition>()
            for (definition in lowerIndexDefinitionsForComparison(plan.model)) modeled[definition.backing] = definition
            val entries = plan.planExpectedNativeIndexes(adapter).map { (backing, expected) ->
                val requests = coverage.getValue(backing)
                val links = linkedMapOf<IndexFieldAddress, LinkInput>()
                val native: NativeIndexDefinition? = if (expected.any { it is ExpectedNativeIndexField.Link })
                    lowerExpectedNativeIndex(backing, expected) else null
                val keys = native?.components?.map { it.property } ?: expected.map {
                    (it as ExpectedNativeIndexField.Scalar).field.field.databaseName
                }
                val logical = if (native != null) ArrayList<NativeIndexKey>(expected.size) else null
                for ((position, field) in expected.withIndex()) {
                    when (field) {
                        is ExpectedNativeIndexField.Scalar -> with(field.field) {
                            val key = this.field.databaseName
                            require(isPlainScalar(key)) { "Unresolved native index scalar ${backing.owner}.$key" }
                            logical?.add(NativeIndexKey.Scalar(key, keyType, comparison == CaseInsensitiveCollate::class.java.name))
                        }
                        is ExpectedNativeIndexField.Link -> with(field.binding) {
                            for (request in requests) {
                                val address = request.linkAddress(position)
                                val slot = plan.indexLinkSlots.getValue(address)
                                val input = inputs.getOrPut(slot) {
                                    val type = types.getValue(slot.host)
                                    val end = requireNotNull(type.endpoints.singleOrNull { it.property.kotlinName == slot.key }) {
                                        "Missing or ambiguous native index link $slot"
                                    }
                                    require(capture.hasRegisteredRelationshipOrigin(type, end, slot)) {
                                        "Unsupported native index link $slot"
                                    }
                                    val binding = mapping.select(end.property, slot)
                                    val incoming = binding.edge.storage.single { it.role == LinkStorageRole.INCOMING }
                                    require(binding.use.target == targetVertexClass && incoming.owner == targetVertexClass &&
                                        types.keys.none { it.equals(edgeClass, ignoreCase = true) }) { "Ambiguous native index storage at $slot" }
                                    LinkInput(slot, field.binding, incoming.name, end.cardinality)
                                }
                                require(input.field == field.binding && addresses.add(address)) { "Ambiguous native index field at $address" }
                                links[address] = input
                            }
                            checkNotNull(logical).add(NativeIndexKey.Link(backing.fields[position].field.databaseName,
                                propertyName, edgeClass, targetVertexClass))
                        }
                    }
                }
                require(keys.isNotEmpty() && keys.all(String::isBareIndexKey) && keys.toSet().size == keys.size) {
                    "Invalid or repeated physical index fields on ${backing.owner}: $keys"
                }
                val name = legacyIndexName(backing.owner, keys, backing.unique)
                val lookup = logical?.let { NativeLinkIndexLookup(name, backing.owner, it, backing.unique) }
                val requestOwners = if (links.isEmpty()) emptySet() else requests.mapTo(linkedSetOf()) { it.request.owner }
                Entry(backing, name, BoundPhaseIndex(modeled.getValue(backing), native), lookup, links, requestOwners)
            }
            require(addresses == capture.indexLinkSlots.keys) { "Incomplete native index link selection" }
            val reserved = types.keys.mapTo(hashSetOf()) {
                legacyIndexName(it, listOf(LOCAL_ENTITY_ID_PROPERTY_NAME), unique = false)
            }
            for (label in projection.edges.keys) {
                reserved.add(legacyIndexName(label, listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true))
            }
            val names = reserved.toMutableSet()
            for (entry in entries) {
                require(names.none { it.equals(entry.name, ignoreCase = true) }) { "Conflicting planned index name '${entry.name}'" }
                names.add(entry.name)
            }
            val owners = types.keys + projection.edges.keys
            val verifyCatalog: (PhysicalIndexView, Set<String>) -> Unit = { view, ignored ->
                view.requireOnlyOwnedIndexes(owners, if (ignored.isEmpty()) names else names + ignored)
            }
            val evidence = YouTrackDbIndexEvidence(capture, mapping)
            val phases = DeclarationIndexPhases(plan, adapter, evidence, reserved) { _, view, ignored -> verifyCatalog(view, ignored) }
            return NativeLinkIndexes(entries, addresses, phases, evidence, verifyCatalog)
        }
    }
}
