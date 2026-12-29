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
package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import jetbrains.exodus.query.metadata.MigrationSlot
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipScope
import kotlinx.dnq.util.bag

/** Width of a retired direction. Authorizes missing BAG declarations, never missing endpoint types. */
internal const val RETIRED_BAG = "dnqRetiredBag"

/** An exclusive migration's deletion authority, derived before any destructive operation. */
internal class MigrationRetirement(
    private val target: MigrationSchemaPlan,
    private val policy: MigrationCleanupPolicy,
    val obsoleteTypes: Map<String, TypeDeclaration>,
    private val protectedSlots: Set<MigrationSlot>,
    val retired: Set<String>,
) {
    private val deletedPayloads = hashSetOf<RID>()
    val needsWriter get() = retired.isNotEmpty() || obsoleteTypes.isNotEmpty() ||
        policy.purgeObsoleteData || deletedPayloads.isNotEmpty()

    fun willPurge(type: String) = policy.purgeObsoleteData && type in obsoleteTypes

    fun canPopulateObsolete(session: DatabaseSessionEmbedded, type: String, name: String): Boolean =
        type in obsoleteTypes && !protected(session, type, name)

    private fun labels(links: RelationshipScope) =
        if (links.createdHistoricalEdges.isEmpty()) retired else retired + links.createdHistoricalEdges

    /** Data removal is atomic with pending scripts and their completion IDs. */
    fun finish(session: DatabaseSessionEmbedded, links: RelationshipScope) {
        if (policy.purgeObsoleteData) {
            session.purgeRetiredEdges(labels(links), target.relationships)
            session.purgeObsoleteValues(target.scalars, obsoleteTypes.keys, policy, protectedSlots, deletedPayloads)
            if (obsoleteTypes.isNotEmpty()) session.deleteObsoleteRows(obsoleteTypes.keys, target.relationships)
        } else if (deletedPayloads.isNotEmpty()) {
            session.deleteUnreferencedMigrationBlobs(deletedPayloads, target.scalars.keys + obsoleteTypes.keys)
        }
        session.requireEmptyObsoleteTypes(obsoleteTypes.keys)
    }

    /** Property drops are nontransactional. The marker survives any interruption between drops. */
    fun cleanSchema(target: DiskMigrationTarget, links: RelationshipScope) {
        val edges = labels(links)
        if (edges.isEmpty() && obsoleteTypes.isEmpty()) return
        if (edges.isNotEmpty()) target.withSession { it.dropRetiredBags(edges) }
        target.inTransaction { session ->
            if (edges.isNotEmpty()) session.dropEmptyRetiredEdges(edges)
            if (obsoleteTypes.isNotEmpty()) session.dropEmptyEntityClasses(obsoleteTypes)
        }
    }

    private fun protected(session: DatabaseSessionEmbedded, type: String, name: String): Boolean {
        val cls = session.schema.getClass(type)
        val property = cls.getProperty(name)
        fun protectedAt(owner: String) = policy.isClientProperty(owner, name) ||
            (protectedSlots.isNotEmpty() && MigrationSlot(owner, name) in protectedSlots)
        if (property != null) return property.name != name || protectedAt(property.ownerClass.name)
        return protectedAt(type) || cls.allSuperClasses.any { protectedAt(it.name) }
    }

    fun removeValue(session: DatabaseSessionEmbedded, row: VertexEntityImpl, name: String) {
        val type = checkNotNull(row.schemaClassName)
        require(type in target.scalars || type in obsoleteTypes) { "Not an application row: $type" }
        require(HistoricalScriptEngine.isApplicationName(name) && !name.equals(LOCAL_ID, true) &&
            target.scalars[type]?.lookups?.keys.orEmpty().none { it.equals(name, true) } &&
            !protected(session, type, name) && !row.hasProperty(blobSizeProperty(name)) &&
            !row.hasProperty(blobHashProperty(name))) { "Not a removable obsolete field: $type.$name" }
        if (!row.hasProperty(name)) return
        when (row.getPropertyTypeInternal(name)?.publicPropertyType) {
            PropertyType.BOOLEAN, PropertyType.BYTE, PropertyType.SHORT, PropertyType.INTEGER, PropertyType.LONG,
            PropertyType.FLOAT, PropertyType.DOUBLE, PropertyType.STRING, PropertyType.EMBEDDEDSET -> row.removeProperty<Any?>(name)
            else -> error("Unsupported obsolete value: $type.$name")
        }
    }

    /** A delete removes both endpoint BAG entries even for a directed relationship.
     * Use the typed edge endpoints: retired BAG declarations may already be gone. */
    private fun requireRemovableEdge(session: DatabaseSessionEmbedded, label: String) {
        val edge = session.schema.getClass(label)
        val source = edge.getProperty("out").linkedClass.name
        val target = edge.getProperty("in").linkedClass.name
        require(!protected(session, source, "out_$label") && !protected(session, target, "in_$label")) {
            "Cannot delete client relationship: $label"
        }
    }

    fun delete(session: DatabaseSessionEmbedded, row: VertexEntityImpl, creation: MigrationCreation?, beforeDelete: () -> Unit) {
        val type = checkNotNull(row.schemaClassName)
        require(type in target.scalars || type in obsoleteTypes || creation?.ownsTemporaryRow(row) == true) {
            "Not an application row: $type"
        }
        val cls = session.schema.getClass(type)
        for ((name, entry) in row.rawEntries) {
            if (!entry.exists() || name.equals(LOCAL_ID, true) ||
                name == CHILD_TO_PARENT_FIELD || name == PARENT_TO_CHILD_FIELD) continue
            if (name.startsWith("out_") || name.startsWith("in_")) {
                if (row.bag(name)?.iterator()?.hasNext() == true) requireRemovableEdge(session, name.substringAfter('_'))
                continue
            }
            if (EntityImpl.isSystemProperty(name)) continue
            require(!protected(session, type, name)) { "Cannot delete client data: $type.$name" }
            val suffix = IGNORED_SUFFIXES.firstOrNull { name.startsWith("_") && name.endsWith(it, true) }
            if (suffix != null) {
                val owner = name.substring(1, name.length - suffix.length)
                require(owner.isEmpty() || !protected(session, type, owner)) {
                    "Cannot delete client payload: $type.$owner"
                }
            }
            val value = entry.value
            if (value is Identifiable) {
                val declaredType = cls.getProperty(name)?.type
                require(IGNORED_SUFFIXES.none { name.endsWith(it, true) } &&
                    row.getPropertyInternal<Any>(blobSizeProperty(name), false) is Long &&
                    (declaredType == null || declaredType == PropertyType.LINK)) {
                    "Unknown payload layout: $type.$name"
                }
                deletedPayloads.add(value.identity)
            }
        }
        beforeDelete()
        row.delete()
    }
}

internal fun DatabaseSessionEmbedded.requireEmptyObsoleteTypes(types: Set<String>) {
    for (type in types) check(countClass(type, false) == 0L) {
        "Obsolete class $type is not empty. Migrate its rows explicitly or enable purgeObsoleteData."
    }
}
