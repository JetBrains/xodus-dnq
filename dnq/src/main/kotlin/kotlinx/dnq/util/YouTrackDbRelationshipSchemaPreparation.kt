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
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.SchemaFacts
import kotlinx.dnq.util.LinkStorageRole.*

internal data class RelationshipSchemaSelection(
    val declaration: DeclarationPropertyId,
    val slot: LinkSlotId,
    val requiredHelpers: Set<IndexFieldAddress> = emptySet()
)

/** An inactive setup and readback boundary. Neither method certifies writer selection or stored members. */
internal class YouTrackDbRelationshipSchemaPreparation(
    capture: CompleteDeclarationCapture,
    selections: List<RelationshipSchemaSelection>,
    mapping: ExpectedRelationshipMapping = ExpectedRelationshipMapping(capture),
) {
    private val edges = linkedMapOf<String, String>()
    private val fields = buildMap<Pair<String, String>, ExpectedLinkStorage> {
        val descendants = mutableMapOf<String, MutableList<String>>()
        for (type in capture.declarations.types.values) if (type.registrationCategory == NATURAL) {
            for (base in type.ancestors) descendants.getOrPut(base) { mutableListOf() }.add(type.name)
        }
        fun include(context: String, field: ExpectedLinkStorage) {
            val previous = putIfAbsent(context to field.name, field)
            require(previous == null || previous == field) { "Conflicting field [$context.${field.name}]" }
        }
        for ((declaration, slot, helpers) in selections) {
            val binding = mapping.select(declaration, slot)
            edges[binding.label] = binding.edge.base
            for (field in binding.edge.storage) {
                include(field.owner, field)
                when (field.role) {
                    OUTGOING -> for (context in binding.use.effectiveSources) include(context, field)
                    INCOMING -> for (context in descendants[field.owner].orEmpty()) include(context, field)
                    else -> Unit
                }
            }
            for (address in helpers) {
                val helper = requireNotNull(binding.indexFields[address]?.helper) { "No helper for $address at $slot" }
                require(helper.owner in binding.use.effectiveSources && mapping.indexFields.values.none {
                    it.helper?.owner == helper.owner && it.helper.name == helper.name && it.link != slot
                }) { "Ambiguous helper [${helper.owner}.${helper.name}] for $address at $slot" }
                include(helper.owner, helper)
                for (context in descendants[helper.owner].orEmpty()) include(context, helper)
            }
        }
    }
    private val coveredClasses = fields.keys.mapTo(hashSetOf()) { it.first }
    private data class VertexContract(val parent: String, val requiresConcrete: Boolean)
    private val vertices = buildMap<String, VertexContract> {
        for ((context, _) in fields.keys) if (context !in edges) {
            var name = context
            require(name != "V" && name != "E") { "Reserved relationship class [$name]" }
            while (name != "V" && name !in this) {
                val type = requireNotNull(capture.declarations.types[name]?.takeIf { it.registrationCategory == NATURAL }) {
                    "Missing modeled vertex [$name]"
                }
                val parent = type.ancestors.lastOrNull() ?: "V"
                put(name, VertexContract(parent, !type.isAbstract))
                name = parent
            }
        }
    }

    /** The caller owns a new preparation store. The caller commits and obtains a fresh view for readback. */
    fun prepareNewStore(session: DatabaseSessionEmbedded) {
        val (missingEdges, missingFields) = preflight(YouTrackDbRelationshipEvidenceReader().readSchema(session), true)
        val schema = session.schema
        for (label in missingEdges) {
            // createEdgeClass also installs endpoint properties, without the required referents.
            schema.createClass(label, schema.getClass(edges.getValue(label)))
        }
        for (field in missingFields) {
            val prop = schema.getClass(field.owner).createProperty(field.name, field.role.propertyType,
                schema.getClass(requireNotNull(field.referent)))
            field.bounds?.let { bounds ->
                prop.setMin(bounds.minimumLinks)
                bounds.maximumLinks?.let { prop.setMax(it) }
                if (bounds.requiresLink) {
                    prop.setMandatory(true)
                    prop.setNotNull(true)
                }
            }
        }
    }

    /** Read-only. The caller provides a fresh active transaction over the committed schema. */
    fun verifyInstalled(session: DatabaseSessionEmbedded) {
        preflight(YouTrackDbRelationshipEvidenceReader().readSchema(session), false)
    }

    private fun preflight(facts: SchemaFacts, allowCreate: Boolean): Pair<List<String>, List<ExpectedLinkStorage>> {
        val (stored, abstractClasses) = facts
        for ((name, vertex) in vertices) {
            val parent = vertex.parent
            val bases = stored[name]?.bases
            // DNQ adds the modeled parent to a vertex initially created over V.
            check(bases?.singleOrNull() == parent ||
                parent != "V" && bases?.size == 2 && "V" in bases && parent in bases) {
                "Vertex [$name] requires direct base [$parent]"
            }
            check(!vertex.requiresConcrete || name !in abstractClasses) { "Modeled concrete vertex [$name] is abstract" }
        }
        val missingEdges = buildList {
            for ((label, base) in edges) {
                check(base in stored) { "Missing edge base [$base]" }
                val cls = stored[label]
                if (cls == null) {
                    check(allowCreate) { "Missing edge [$label]" }
                    add(label)
                } else {
                    check(label !in abstractClasses) { "Abstract edge [$label] cannot hold relationship records" }
                    check(cls.bases.singleOrNull() == base && cls.declared.keys.all { it == "out" || it == "in" }) {
                        "Incompatible edge [$label]: expected direct base [$base] and only endpoint fields"
                    }
                }
            }
        }
        for ((name, cls) in stored) {
            check(name in coveredClasses || cls.bases.none { it in coveredClasses }) {
                "Uncovered subclass [$name] of a relationship class"
            }
        }
        val lineages = mutableMapOf<String, Set<String>>()
        fun lineage(context: String) = lineages.getOrPut(context) {
            buildSet {
                val pending = ArrayDeque(listOf(context))
                while (pending.isNotEmpty()) {
                    val name = pending.removeFirst()
                    if (!add(name)) continue
                    val cls = stored[name]
                    if (cls != null) pending.addAll(cls.bases)
                    else pending.addLast(checkNotNull(edges[name]) { "Missing schema class [$name]" })
                }
            }
        }
        val missingFields = buildList {
            for ((key, field) in fields) {
                val (context, name) = key
                val owner = field.owner
                val bases = lineage(context)
                check(owner in bases && bases.none {
                    it != owner && (stored[it]?.declared?.containsKey(name) == true || fields[it to name]?.owner == it)
                }) { "Shadowed field [$context.$name]: expected sole owner [$owner]" }
                val declared = stored[owner]?.declared?.get(name)
                if (declared == null) {
                    check(allowCreate && field.role != INDEX_HELPER && stored[context]?.effective?.get(name) == null) {
                        "Missing ${field.role} declaration [$owner.$name] for [$context]"
                    }
                    if (context == owner) add(field)
                    continue
                }
                val seen = installedRelationshipField(stored, field, context, bases)
                val ownership = if (context == owner) FieldOwnership.DECLARED else FieldOwnership.INHERITED
                check(seen.property == declared && seen.ownership == ownership) {
                    "Unverified owner of field [$context.$name]: expected [$owner]"
                }
                if (context != owner) continue
                compareLinkPropertyShape(field, declared) { finding, expected, actual ->
                    error("Incompatible field [$owner.$name]: $finding expected [$expected], found [$actual]")
                }
                field.bounds?.let { bounds ->
                    check(declared.min == bounds.minimumLinks && declared.max == bounds.maximumLinks &&
                        declared.mandatory == bounds.requiresLink && declared.notNull == bounds.requiresLink) {
                        "Incompatible outgoing bounds for [$owner.$name]: expected $bounds, found $declared"
                    }
                }
            }
        }
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Relationship schema check interrupted")
        return missingEdges to missingFields
    }
}
