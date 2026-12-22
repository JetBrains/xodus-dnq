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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.SchemaFacts
import kotlinx.dnq.util.LinkStorageRole.*
import kotlinx.dnq.util.RelationshipBindingFailure.*
import kotlinx.dnq.util.RelationshipOperationCheck.*

internal enum class RelationshipBindingFailure { CONFLICT, UNVERIFIABLE }

internal sealed interface RelationshipOperationCheck {
    /** A prepared operand in the caller's current schema view, not a result of a store write. */
    data class Prepared(
        val expected: ExpectedRelationshipBinding, val sourceContext: String, val targetContext: String,
        val outgoing: ExpectedLinkStorage, val incoming: ExpectedLinkStorage, val targetVertexClass: String,
        val requiredHelpers: Map<IndexFieldAddress, ExpectedLinkStorage>
    ) : RelationshipOperationCheck

    data class Rejected(
        val failure: RelationshipBindingFailure, val slot: LinkSlotId?, val context: String, val reason: String,
        val helperAddress: IndexFieldAddress? = null
    ) : RelationshipOperationCheck
}

/** Inactive schema-only preflight for an operation. Neither entry changes the caller's transaction. */
internal class YouTrackDbRelationshipOperationBinding(capture: CompleteDeclarationCapture) {
    private data class FieldCheck(val context: String, val field: ExpectedLinkStorage, val address: IndexFieldAddress?)

    private val types = capture.declarations.types
    private val mapping = ExpectedRelationshipMapping(capture)
    private val reader = YouTrackDbRelationshipEvidenceReader()

    // The existing selector throws on rejection. Diagnose edge conflicts from the same typed
    // projection only when needed; never interpret the exception's text as a status.
    private val conflictedSlots by lazy {
        buildSet {
            for (edge in capture.expectedRelationshipTarget().edges.values) {
                if (edge.status == LinkProjectionStatus.CONFLICT) for (use in edge.uses) add(use.end.slot)
            }
        }
    }

    fun bindByName(
        session: DatabaseSessionEmbedded, name: String, source: String, target: String? = null,
        requiredHelpers: Set<IndexFieldAddress> = emptySet()
    ): RelationshipOperationCheck {
        val type = types[source]?.takeIf { it.registrationCategory == NATURAL }
            ?: return Rejected(UNVERIFIABLE, null, source, "No captured source class [$source]")
        var selected: RelationshipSchemaSelection? = null
        for (host in type.ancestors + source) {
            val declaration = types[host]
                ?: return Rejected(UNVERIFIABLE, null, source, "Missing captured ancestor [$host]")
            for (end in declaration.endpoints) if (end.databaseName == name) {
                val slot = LinkSlotId(host, end.property.kotlinName)
                if (selected != null) {
                    return Rejected(CONFLICT, slot, source, "Ambiguous name [$source.$name]: ${selected.slot} and $slot")
                }
                selected = RelationshipSchemaSelection(end.property, slot, requiredHelpers)
            }
        }
        return bind(session, selected ?: return Rejected(UNVERIFIABLE, null, source, "No captured link [$source.$name]"),
            source, target)
    }

    fun bind(
        session: DatabaseSessionEmbedded, selection: RelationshipSchemaSelection, source: String, target: String? = null
    ): RelationshipOperationCheck {
        val (declaration, slot, requiredHelpers) = selection
        fun reject(failure: RelationshipBindingFailure, reason: String, context: String = source,
                   address: IndexFieldAddress? = null) = Rejected(failure, slot, context, reason, address)
        val canonical = types[slot.host]?.endpoints?.singleOrNull { it.property.kotlinName == slot.key }?.property
            ?: return reject(UNVERIFIABLE, "No captured declaration at $slot")
        if (declaration != canonical) return reject(CONFLICT, "Declaration $declaration does not match $canonical at $slot")
        val binding = try {
            mapping.select(declaration, slot)
        } catch (rejection: IllegalArgumentException) {
            val conflict = mapping.indexFields.values.any { it.link == slot && it.status == LinkProjectionStatus.CONFLICT } ||
                slot in conflictedSlots
            val failedHelper = requiredHelpers.firstOrNull { address ->
                val field = mapping.indexFields[address]
                field?.link == slot && field.status != LinkProjectionStatus.RESOLVED
            }
            return reject(if (conflict) CONFLICT else UNVERIFIABLE, rejection.message.orEmpty(), address = failedHelper)
        }
        val sourceType = types[source]?.takeIf { it.registrationCategory == NATURAL }
            ?: return reject(UNVERIFIABLE, "No captured source class [$source]")
        if (source !in binding.use.effectiveSources) return reject(CONFLICT, "Source [$source] is outside $slot")
        val targetContext = target ?: binding.use.target
        val targetType = types[targetContext]?.takeIf { it.registrationCategory == NATURAL }
            ?: return reject(UNVERIFIABLE, "No captured target class [$targetContext]", targetContext)
        if (targetContext != binding.use.target && binding.use.target !in targetType.ancestors) {
            return reject(CONFLICT, "Target [$targetContext] is outside [${binding.use.target}]", targetContext)
        }
        val outgoing = binding.edge.storage.single { it.role == OUTGOING }
        val incoming = binding.edge.storage.single { it.role == INCOMING }
        if (outgoing.name != Vertex.getEdgeLinkFieldName(Direction.OUT, binding.label) ||
            incoming.name != Vertex.getEdgeLinkFieldName(Direction.IN, binding.label)) {
            return reject(CONFLICT, "Native field names disagree with the projection for [${binding.label}]")
        }
        val helpers = if (requiredHelpers.isEmpty()) emptyMap() else buildMap {
            for (address in requiredHelpers) {
                val claim = mapping.indexFields[address]
                    ?: return reject(UNVERIFIABLE, "No captured helper claim at $address", address = address)
                if (claim.link != slot) return reject(CONFLICT, "Helper claim at $address selects ${claim.link}", address = address)
                val helper = claim.helper
                    ?: return reject(UNVERIFIABLE, "Missing helper at $address", address = address)
                if ((helper.owner != source && helper.owner !in sourceType.ancestors) || mapping.indexFields.values.any {
                    it.helper?.owner == helper.owner && it.helper.name == helper.name && it.link != slot
                }) return reject(CONFLICT, "Unusable helper [${helper.owner}.${helper.name}] at $address", address = address)
                put(address, helper)
            }
        }
        if (session.activeTransactionOrNull?.isActive != true) return reject(UNVERIFIABLE, "No active caller transaction")
        val checks = buildList {
            fun include(field: ExpectedLinkStorage, context: String, address: IndexFieldAddress? = null) {
                add(FieldCheck(context, field, address))
                if (context != field.owner) add(FieldCheck(field.owner, field, address))
            }
            for (field in binding.edge.storage) include(field, when (field.role) {
                OUTGOING -> source
                INCOMING -> targetContext
                else -> binding.label
            })
            for ((address, helper) in helpers) include(helper, source, address)
        }
        val fields = mutableMapOf<String, MutableSet<String>>()
        for ((context, field) in checks) fields.getOrPut(context) { hashSetOf() }.add(field.name)
        val facts = reader.readSchemaFields(session, fields, binding.label)
        checkInstalled(facts, binding, source, targetContext, checks)?.let { return it }
        val installedTarget = checkNotNull(facts.classes.getValue(binding.label).declared.getValue("in").linkedClass)
        return Prepared(binding, source, targetContext, outgoing, incoming, installedTarget, helpers)
    }

    private fun checkInstalled(
        facts: SchemaFacts, binding: ExpectedRelationshipBinding, source: String, target: String, checks: List<FieldCheck>
    ): Rejected? {
        val slot = binding.use.end.slot
        val classes = facts.classes
        val edge = classes[binding.label] ?: return Rejected(UNVERIFIABLE, slot, source, "Missing edge [${binding.label}]")
        if (binding.edge.base !in classes || "V" !in classes) {
            return Rejected(UNVERIFIABLE, slot, source, "Missing native vertex or edge base")
        }
        if (edge.bases.singleOrNull() != binding.edge.base || binding.label in facts.abstractClasses ||
            edge.declared.keys.any { it != "out" && it != "in" }) {
            return Rejected(CONFLICT, slot, source, "Incompatible edge class [${binding.label}]")
        }
        val checked = hashSetOf<String>()
        for (context in listOf(source, target)) {
            var name = context
            while (name != "V" && checked.add(name)) {
                val modeled = types[name]?.takeIf { it.registrationCategory == NATURAL }
                    ?: return Rejected(UNVERIFIABLE, slot, context, "Missing captured vertex [$name]")
                val parent = modeled.ancestors.lastOrNull() ?: "V"
                val installed = classes[name]
                    ?: return Rejected(UNVERIFIABLE, slot, context, "Missing installed vertex [$name]")
                val bases = installed.bases
                if (!(bases.singleOrNull() == parent || parent != "V" && bases.size == 2 && "V" in bases && parent in bases) ||
                    !modeled.isAbstract && name in facts.abstractClasses) {
                    return Rejected(CONFLICT, slot, context, "Incompatible vertex [$name], expected modeled base [$parent]")
                }
                name = parent
            }
        }
        val lineages = mutableMapOf<String, Set<String>>()
        for ((context, field, address) in checks) {
            val lineage = lineages.getOrPut(context) {
                buildSet {
                    val pending = ArrayDeque(listOf(context))
                    while (pending.isNotEmpty()) {
                        val next = pending.removeFirst()
                        if (add(next)) classes[next]?.bases?.let(pending::addAll)
                    }
                }
            }
            fun reject(failure: RelationshipBindingFailure, reason: String) =
                Rejected(failure, slot, context, "$reason [${context}.${field.name}]", address)
            if (lineage.any { it != field.owner && classes[it]?.declared?.containsKey(field.name) == true }) {
                return reject(CONFLICT, "Expected sole declaring owner [${field.owner}] for")
            }
            val seen = installedRelationshipField(classes, field, context, lineage)
            val observed = seen.property ?: return reject(UNVERIFIABLE, "Missing field")
            if (seen.ownership == FieldOwnership.UNKNOWN) return reject(UNVERIFIABLE, "Unproved owner of")
            if (observed.owner != field.owner || seen.ownership == FieldOwnership.SHADOWED) {
                return reject(CONFLICT, "Expected owner [${field.owner}] for")
            }
            if (context != field.owner) continue // Shape was read from the same proved declaration.
            compareLinkPropertyShape(field, observed) { finding, needed, found ->
                return reject(if (finding == LinkFinding.UNRESOLVED) UNVERIFIABLE else CONFLICT,
                    "$finding expected [$needed], found [$found] for")
            }
            val bounds = field.bounds
            if (bounds != null && (observed.min != bounds.minimumLinks || observed.max != bounds.maximumLinks ||
                    observed.mandatory != bounds.requiresLink || observed.notNull != bounds.requiresLink)) {
                return reject(CONFLICT, "Incompatible outgoing bounds for")
            }
        }
        return null
    }
}
