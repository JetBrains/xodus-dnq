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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract
import com.jetbrains.youtrackdb.internal.core.record.impl.EdgeEntityImpl

/**
 * Reads the active caller transaction outside temporary fresh-committed read blocks.
 * Requires the DNQ admin view, undamaged data, and no concurrent database changes.
 * Stored values must not run application code on decode. The caller must not serialize
 * a record and then undo a change to it in this transaction.
 */
internal class YouTrackDbRelationshipEvidenceReader(private val extentOpens: ExtentOpens? = null) {
    // Counts native acquisition attempts without replacing or wrapping the cursor.
    class ExtentOpens {
        private val attempts = mutableListOf<Int>()
        val ids: List<Int> get() = attempts.toList()
        fun opening(id: Int) { attempts.add(id) }
    }

    data class Property(
        val owner: String, val type: PropertyType, val linkedType: PropertyType?,
        val linkedClass: String?, val min: String?, val max: String?, val mandatory: Boolean, val notNull: Boolean
    )

    data class ClassFact(
        val bases: List<String>, val declared: Map<String, Property>, val effective: Map<String, Property>
    )

    data class Physical(val collection: Int, val position: Long)
    sealed interface Endpoint {
        data class Reference(val id: Physical) : Endpoint
        data class Unresolved(val reason: String) : Endpoint
    }

    data class EdgeFact(val concrete: String, val id: Physical, val source: Endpoint, val target: Endpoint)

    // Returned only after every exact extent closes successfully. Endpoint resolution is independent.
    data class Evidence(
        val classes: Map<String, ClassFact>, val completedEdgeExtents: Map<String, Set<Int>>,
        val edges: List<EdgeFact>
    )

    fun read(session: DatabaseSessionEmbedded): Evidence {
        check(session.activeTransaction.isActive) { "Relationship evidence requires an active transaction" }
        check(session.hooks.isEmpty()) { "Session READ hooks can mutate relationship evidence" }

        val schema = session.schema
        val classes = schema.classes.associateBy { it.name }
        val facts = classes.mapValues { (_, cls) ->
            ClassFact(
                cls.superClassesNames.toList(),
                cls.declaredProperties.associate { it.name to it.copyFact() },
                cls.propertiesMap.keys.associateWith { checkNotNull(cls.getProperty(it)).copyFact() }
            )
        }
        val extents = classes.filterValues { it.isEdgeType }.mapValues { (name, cls) ->
            cls.collectionIds.filter { it != ABSTRACT_COLLECTION_ID }.toSet().also { ids ->
                check(cls.isAbstract || ids.isNotEmpty()) { "No own edge extent for $name" }
            }
        }
        val owners = mutableMapOf<Int, String>()
        for ((name, ids) in extents) for (id in ids) {
            check(schema.getClassByCollectionId(id)?.name == name && owners.put(id, name) == null) {
                "Uncertain edge extent owner: $id for $name"
            }
        }

        val seen = mutableSetOf<Physical>()
        val edges = buildList {
            for ((id, owner) in owners) {
                extentOpens?.opening(id)
                RecordIteratorCollection<RecordAbstract>(session, id, true).use { cursor ->
                    for (record in cursor) {
                        val edge = record as? EdgeEntityImpl ?: error("Non-edge record in edge extent $id")
                        val rid = edge.identity
                        val physical = rid.copyId()
                        check(rid.isUsable() && physical.collection == id &&
                            edge.getImmutableSchemaClass(session)?.name == owner && seen.add(physical)) {
                            "Uncertain edge identity or class: $physical in $owner"
                        }
                        val entries = edge.rawEntries
                        fun endpoint(field: String): Endpoint {
                            val value = entries.singleOrNull { it.key == field && it.value.exists() }?.value?.value
                            return if (value is RID && value.isUsable()) Endpoint.Reference(value.copyId())
                            else Endpoint.Unresolved("No usable raw RID for $field")
                        }
                        add(EdgeFact(owner, physical, endpoint("out"), endpoint("in")))
                    }
                }
            }
        }
        return Evidence(facts, extents, edges)
    }

    private fun SchemaProperty.copyFact() =
        Property(ownerClass.name, type, linkedType, linkedClass?.name, min, max, isMandatory, isNotNull)

    // Temporary records can belong to provisional collections.
    private fun RID.isUsable() = (collectionId >= 0 && isPersistent) ||
        (collectionId != -1 && (this as? RecordIdInternal)?.isTemporary == true)
    private fun RID.copyId() = Physical(collectionId, collectionPosition)
}
