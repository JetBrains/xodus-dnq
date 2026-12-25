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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.linkTargetEntityIdPropertyName
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Property
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.SchemaFacts
import kotlinx.dnq.util.LinkStorageRole.INCOMING
import kotlinx.dnq.util.LinkStorageRole.OUTGOING
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat

/** Model intent for one unchanged standalone move. It grants no storage access. */
internal class ExistingRelationshipMove private constructor(
    private val capture: CompleteDeclarationCapture,
    private val one: ExpectedRelationshipBinding,
    private val many: ExpectedRelationshipBinding?,
    private val mapping: ExpectedRelationshipMapping,
    layout: RelationshipLabelLayout,
) {
    private val directions = listOfNotNull(one, many)
    val selections: List<RelationshipSchemaSelection> = directions.map {
        RelationshipSchemaSelection(it.use.end.declaration.property, it.use.end.slot)
    }
    val edgeLabels: Set<String> = directions.mapTo(linkedSetOf()) { it.label }
    private val receiptKind = if (many == null) "1-directed" else "1"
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

    companion object {
        const val MAX_RECEIPT_LENGTH = 256

        fun select(
            capture: CompleteDeclarationCapture,
            layout: RelationshipLabelLayout = RelationshipLabelLayout.HISTORICAL_QUALIFIED,
        ): ExistingRelationshipMove? {
            val types = capture.declarations.types
            val ends = types.values.flatMap { type -> type.endpoints.map { type to it } }
            if (ends.isEmpty() && capture.links.isEmpty()) return null
            require(ends.size in 1..2) { "Expected one standalone relationship" }
            val mapping = ExpectedRelationshipMapping(capture, layout)
            fun requireConcreteStandalone(name: String) {
                val type = requireNotNull(types[name]) { "Missing modeled relationship endpoint [$name]" }
                require(type.registrationCategory == NATURAL && !type.isAbstract && type.ancestors.isEmpty() &&
                    types.values.none { name in it.ancestors }) { "Unsupported existing relationship endpoint [$name]" }
            }
            val bindings = ends.map { (type, end) ->
                val slot = LinkSlotId(type.name, end.property.kotlinName)
                requireConcreteStandalone(type.name)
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
            val one = requireNotNull(bindings.singleOrNull { it.use.end.declaration.cardinality == _0_1 }) {
                "Expected exactly one optional singleton end"
            }
            val forward = one.use.end.declaration
            val many = bindings.singleOrNull { it !== one }
            require(one.use.source != one.use.target &&
                capture.links.keys == bindings.mapTo(hashSetOf()) { it.use.end.slot } && mapping.indexFields.isEmpty()) {
                "Unsupported existing relationship binding"
            }
            if (many == null) {
                requireConcreteStandalone(one.use.target)
                require(forward.endType == DirectedAssociationEnd && forward.oppositeProperty == null &&
                    forward.oppositeDatabaseNameOverride == null) {
                    "Expected an optional directed singleton without a declared inverse"
                }
            } else {
                val reverse = many.use.end.declaration
                require(forward.endType == UndirectedAssociationEnd && reverse.endType == UndirectedAssociationEnd &&
                    reverse.cardinality == _0_n && one.use.target == many.use.source && many.use.target == one.use.source &&
                    forward.oppositeProperty == reverse.property && reverse.oppositeProperty == forward.property) {
                    "Unsupported reciprocal relationship binding"
                }
            }
            require((many == null || !one.label.equals(many.label, ignoreCase = true)) && types.keys.none {
                it.equals(one.label, ignoreCase = true) || many != null && it.equals(many.label, ignoreCase = true)
            }) { "Competing declared relationship label" }
            return ExistingRelationshipMove(capture, one, many, mapping, layout)
        }
    }

    private data class BindingFacts(val schema: SchemaFacts, val collections: Map<String, Set<Int>>) {
        fun digest() = witness {
            for ((owner, ids) in collections.toSortedMap()) {
                writeUTF(owner)
                writeInt(ids.size)
                for (id in ids.sorted()) writeInt(id)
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

    private data class Move(val source: Physical, val former: Physical, val destination: Physical) {
        fun digest(members: List<Members>) = witness {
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
                fun writeRole(role: Map<Physical, Physical>) {
                    writeInt(role.size)
                    for (peer in role.keys.sortedWith(compareBy(Physical::collection, Physical::position))) {
                        physical(peer)
                        if (peer != newPeer) physical(role.getValue(peer))
                    }
                }
                writeRole(ends.outgoing)
                writeRole(ends.incoming)
            }
        }
    }

    private fun requireCommitted(session: DatabaseSessionEmbedded) {
        val tx = session.activeTransaction
        check(tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty()) {
            "Relationship evidence requires a clean committed view"
        }
    }

    private fun observe(session: DatabaseSessionEmbedded): BindingFacts {
        val tx = session.activeTransaction
        check(session.isActiveOnCurrentThread && tx.isActive && session.txSchemaState == null &&
            session.effectiveReadAtomicOperation === tx.atomicOperation && !tx.isCallBackProcessingInProgress &&
            session.hooks.isEmpty()) { "Relationship evidence requires the original unfiltered caller view" }
        val binder = YouTrackDbRelationshipOperationBinding(capture, mapping)
        for (selection in selections) {
            when (val bound = binder.bind(session, selection, selection.slot.host)) {
                is RelationshipOperationCheck.Prepared -> Unit
                is RelationshipOperationCheck.Rejected -> error("${bound.failure} ${bound.context}: ${bound.reason}")
            }
        }
        val schema = session.schema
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
        }
        val reader = YouTrackDbRelationshipEvidenceReader()
        val facts = reader.readSchemaFields(session, fields, one.label)
        if (many == null) for (field in storage) {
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
                check(ids.all { it >= 0 && schema.getClassByCollectionId(it)?.name == name }) {
                    "Unknown relationship extent owner for [$name]"
                }
            }
        }
        return BindingFacts(facts, collections)
    }

    /** Only for a runner-proven fresh target. Uses exactly the same physical projection as original binding. */
    fun prepareNewStore(session: DatabaseSessionEmbedded) {
        YouTrackDbRelationshipSchemaPreparation(capture, selections, mapping).prepareNewStore(session)
    }

    /** The runner owns launcher exclusion and calls this before any preparation or script. */
    fun acquireOriginal(session: DatabaseSessionEmbedded): Installed = Installed(session)

    inner class Installed internal constructor(session: DatabaseSessionEmbedded) {
        private val original = run {
            requireCommitted(session)
            observe(session)
        }

        fun verifyPersisted(session: DatabaseSessionEmbedded) {
            requireCommitted(session)
            verifyCurrent(session)
        }

        internal fun verifyCurrent(session: DatabaseSessionEmbedded) {
            check(observe(session) == original) { "Installed relationship binding changed since original preflight" }
        }

        internal fun evidence(source: Physical, former: Physical, destination: Physical, membership: String): String =
            listOf(receiptKind, source.collection, source.position, former.collection, former.position,
                destination.collection, destination.position, original.digest(), membership).joinToString(":")

        fun verifyPersistedOutcome(session: DatabaseSessionEmbedded, evidence: String) {
            requireCommitted(session)
            require(evidence.length <= MAX_RECEIPT_LENGTH) { "Oversized existing move receipt" }
            val parts = evidence.split(':')
            require(parts.size == 9 && parts[0] == receiptKind && parts[8].matches(Regex("[0-9a-f]{64}"))) {
                "Invalid existing move receipt"
            }
            fun id(index: Int): Physical {
                val collection = parts[index].toIntOrNull()
                val position = parts[index + 1].toLongOrNull()
                require(collection != null && collection >= 0 && position != null && position >= 0) {
                    "Invalid physical identity in existing move receipt"
                }
                return Physical(collection, position)
            }
            val source = id(1)
            val former = id(3)
            val destination = id(5)
            require(source != former && source != destination && former != destination) { "Duplicate move receipt identities" }
            check(parts[7] == original.digest()) { "Existing move receipt does not match the installed binding" }
            open(session).verifyPersistedMembership(source, former, destination, parts[8])
        }

        fun open(session: DatabaseSessionEmbedded): Operations = Operations(session, this)
    }

    private data class Members(val outgoing: Map<Physical, Physical>, val incoming: Map<Physical, Physical>) {
        fun without(peer: Physical) = Members(outgoing - peer, incoming - peer)
        fun with(peer: Physical, out: Physical?, back: Physical?) = Members(
            if (out == null) outgoing else outgoing + (peer to out),
            if (back == null) incoming else incoming + (peer to back),
        )
    }

    /** Bounded detached proof; persistence and clearing are the runner's responsibility. */
    inner class Outcome internal constructor(private val installed: Installed, val evidence: String) {
        fun verifyPersisted(session: DatabaseSessionEmbedded) = installed.verifyPersistedOutcome(session, evidence)
    }

    inner class Operations internal constructor(private val session: DatabaseSessionEmbedded, private val installed: Installed) {
        private val view = run {
            installed.verifyCurrent(session)
            YouTrackDbBoundRelationshipView.prepare(session, capture, selections, mapping = mapping)
        }
        var outcome: Outcome? = null
            private set

        private fun requireEnd(source: VertexEntityImpl, name: String, expected: ExpectedRelationshipBinding) {
            require(view.type(source) == expected.use.source && expected.use.end.declaration.databaseName == name) {
                "No matching installed relationship end [$name] on ${source.identity}"
            }
        }

        private fun opposite(binding: ExpectedRelationshipBinding) = if (binding === one) many else one

        private fun checkHelpers(vertex: VertexEntityImpl) {
            check(vertex.rawEntries.none { it.key in helpers && it.value.exists() }) {
                "Unexpected stored relationship index helper on ${vertex.identity}"
            }
        }

        private fun checked(source: VertexEntityImpl, binding: ExpectedRelationshipBinding): List<BoundRelationshipEdge> {
            check(view.type(source) == binding.use.source)
            checkHelpers(source)
            val outgoing = view.readOutgoing(source, binding.use.end.slot)
            val reciprocal = opposite(binding)
            if (reciprocal != null) view.checkReciprocal(source, reciprocal.use.end.slot, outgoing)
            else outgoing.forEach { checkHelpers(it.target) }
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

        fun linkedRow(source: VertexEntityImpl, name: String): VertexEntityImpl? {
            requireEnd(source, name, one)
            return read(source, one).singleOrNull()?.target
        }

        fun linkedRows(source: VertexEntityImpl, name: String): List<VertexEntityImpl> {
            val reciprocal = requireNotNull(many) { "No declared reciprocal collection end [$name]" }
            requireEnd(source, name, reciprocal)
            return read(source, reciprocal).map { it.target }
        }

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
            if (many != null) return members(target, many)
            check(view.type(target) == one.use.target)
            checkHelpers(target)
            val incoming = view.readIncomingFromSingletons(target, one.use.end.slot, one.use.source)
            return Members(emptyMap(), incoming.associate { it.source.key() to it.rid.key() })
        }

        internal fun verifyPersistedMembership(source: Physical, former: Physical, destination: Physical, expected: String) {
            fun load(id: Physical): VertexEntityImpl {
                val row = session.activeTransaction.loadVertex(RecordId(id.collection, id.position)) as VertexEntityImpl
                check(row.identity.key() == id) { "Unexpected persisted move endpoint $id" }
                return row
            }
            val current = listOf(members(load(source), one), targetMembers(load(former)), targetMembers(load(destination)))
            check(Move(source, former, destination).digest(current) == expected) { "Persisted move membership differs" }
        }

        /** If native application or readback fails, the caller must abort its transaction. */
        fun moveExistingLink(source: VertexEntityImpl, name: String, destination: VertexEntityImpl) {
            check(outcome == null) { "Only one existing relationship move is supported" }
            requireEnd(source, name, one)
            require(view.type(destination) == one.use.target) { "Wrong destination type for [$name]" }
            val current = checked(source, one)
            val former = requireNotNull(current.singleOrNull()?.target) { "A move requires an assigned source" }
            require(former !== destination) { "A move requires a different destination" }
            val from = source.identity.key()
            val old = former.identity.key()
            val to = destination.identity.key()
            val sourceBefore = members(source, one, current)
            val formerBefore = targetMembers(former)
            val destinationBefore = targetMembers(destination)
            check(listOf(from, old, to).all { it.position >= 0 } &&
                listOf(formerBefore.without(from), destinationBefore).all { state ->
                    (state.outgoing.values + state.incoming.values).all { it.position >= 0 }
                }) { "A move requires persistent affected rows and unaffected edge identities" }
            val plan = YouTrackDbRelationshipEditPlan.set(view, source, one.use.end.slot, destination)
            val expectedRemovals = (sourceBefore.outgoing.values + sourceBefore.incoming.values).toSet()
            check(plan.parentChanges.isEmpty() && plan.removals.size == directions.size &&
                plan.removals.mapTo(hashSetOf()) { it.rid.key() } == expectedRemovals &&
                plan.additions.size == directions.size && plan.additions.any { it.source === source && it.target === destination } &&
                (many == null || plan.additions.any { it.source === destination && it.target === source })) {
                "Unexpected existing move plan"
            }

            val written = YouTrackDbRelationshipWriter(session).apply(plan).additions
            val forward = written.single { it.source === source }.rid.key()
            val reverse = if (many == null) null else written.single { it.source === destination }.rid.key()
            val sourceAfter = sourceBefore.without(old).with(to, forward, reverse)
            val formerAfter = formerBefore.without(from)
            val destinationAfter = destinationBefore.with(from, reverse, forward)
            check(members(source, one) == sourceAfter && targetMembers(former) == formerAfter &&
                targetMembers(destination) == destinationAfter) { "Unexpected native move membership" }
            val membership = Move(from, old, to).digest(listOf(sourceAfter, formerAfter, destinationAfter))
            outcome = Outcome(installed, installed.evidence(from, old, to, membership))
        }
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
