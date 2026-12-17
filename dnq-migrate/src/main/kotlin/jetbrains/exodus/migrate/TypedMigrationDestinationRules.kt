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
package jetbrains.exodus.migrate

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.exception.SchemaException
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.linkTargetEntityIdPropertyName
import jetbrains.exodus.entitystore.youtrackdb.asEdgeClass
import jetbrains.exodus.migrate.MigrationFieldKind.*
import jetbrains.shaded.exodus.entitystore.Entity
import jetbrains.shaded.exodus.entitystore.EntityId
import jetbrains.shaded.exodus.entitystore.EntityRemovedInDatabaseException
import jetbrains.shaded.exodus.entitystore.PersistentEntity
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import jetbrains.shaded.exodus.entitystore.StoreTransaction
import org.apache.tinkerpop.gremlin.structure.Graph

private val blobSizeSuffix = blobSizeProperty("").drop(1)

/**
 * Checks planned destinations before target writes. Reads source metadata and selected properties
 * in a read-only transaction without opening blob payloads.
 * Checks stored names for collisions and names listed by the target for unambiguous lookup.
 * Unchanged names claim space too, so a mapping cannot overwrite or hide data that stays put.
 */
internal fun preflightTypedDestinations(source: PersistentEntityStore, mappings: TypedMigrationMappings) {
    source.withReadonlyTx { it.preflightTypedDestinations(mappings) }
}

internal fun StoreTransaction.preflightTypedDestinations(mappings: TypedMigrationMappings, typedCopy: Boolean = false) {
    run {
        val classes = DestinationSlots("target schema")
        val types = entityTypes
        for (type in types) classes.claimClass(type, type.persistedName(), "vertex $type", changed = false)
        val incoming = HashMap<EntityId, DestinationSlots>()
        for (type in types) {
            for (entity in getAll(type)) {
                val fields = DestinationSlots("entity ${entity.id}")
                val blobs = recordedSourceBlobs(entity as PersistentEntity, typedCopy).map { it.identity.name }
                entity.claimDataFields(mappings, fields, blobs, incomingOnly = false)
                for (original in entity.linkNames) {
                    val name = mappings.destination(type, LINK, original)
                    val changed = name != original
                    val edgeClass = name.asEdgeClass
                    val persistedClass = edgeClass.persistedName()
                    val outKey = Vertex.getEdgeLinkFieldName(Direction.OUT, edgeClass).persistedName()
                    val label = outKey.enumeratedLinkName()
                    if (changed) {
                        entity.requireValidDestination(LINK, original, name,
                            edgeClass == persistedClass && label == name &&
                                    !Graph.Hidden.isHidden(edgeClass) && isTargetClass(edgeClass))
                    }

                    // Different sources can share the same edge class and incoming link field.
                    // On one source, distinct original links must not merge under one label.
                    val originalOwner = "link $original"
                    val sharedOwner = "link $name"
                    classes.claimClass(edgeClass, persistedClass, sharedOwner, changed)
                    fields.claimLabel(LINK, label, originalOwner, changed)
                    fields.claimField(linkTargetEntityIdPropertyName(name), originalOwner, changed)
                    fields.claimPersistedField(outKey, originalOwner, changed)
                    val targets = entity.getLinks(original).iterator()
                    // An edge reserves fields at both ends. The incoming field can collide with data on its target.
                    val inKey = Vertex.getEdgeLinkFieldName(Direction.IN, edgeClass).persistedName()
                    while (targets.hasNext()) {
                        val id = targets.nextId() ?: continue
                        incoming.getOrPut(id) { DestinationSlots("entity $id", trackBlobLabels = false) }
                            .claimPersistedField(inKey, sharedOwner, changed)
                    }
                }
            }
        }
        // Only data fields can intersect IN adjacency. Release each target's claims
        // from the graph-wide map before adding the current target's data fields.
        val targets = incoming.entries.iterator()
        while (targets.hasNext()) {
            val (id, fields) = targets.next()
            targets.remove()
            val entity = try {
                getEntity(id)
            } catch (_: EntityRemovedInDatabaseException) {
                continue
            }
            // All live entities already validated their recorded names in the first pass.
            entity.claimDataFields(mappings, fields, entity.blobNames, incomingOnly = true)
        }
    }
}

private fun Entity.claimDataFields(
    mappings: TypedMigrationMappings, fields: DestinationSlots, blobs: Iterable<String>, incomingOnly: Boolean
) {
    fields.claimField(YTDBVertexEntity.LOCAL_ENTITY_ID_PROPERTY_NAME, "entity id", applied = false)
    for (original in propertyNames) {
        val replacement = if (mappings.hasStringMappings(type, original)) {
            mappings.explicitReplacement(type, original, getProperty(original))
        } else null
        val name = mappings.destination(type, PROPERTY, original)
        val applied = name != original || replacement != null
        if (applied) {
            requireValidDestination(PROPERTY, original, name,
                name.isTargetField() && name !in YTDBVertexEntity.IGNORED_PROPERTY_NAMES &&
                        YTDBVertexEntity.IGNORED_SUFFIXES.none(name::endsWith))
        }
        requireMigrationDestination(incomingOnly || replacement == null || replacement.isWellFormedUtf16()) {
            "Unrepresentable explicit string replacement on $id: $original"
        }
        val owner = "property $original"
        fields.claimField(name, owner, applied)
        // Either marker hides a property from enumeration, even when the marker is kept data.
        fields.claimField(blobSizeProperty(name), owner, applied, visibilityOnly = true)
        fields.claimField(blobHashProperty(name), owner, applied, visibilityOnly = true)
    }
    for (original in blobs) {
        val name = mappings.destination(type, BLOB, original)
        val changed = name != original
        val sizeField = blobSizeProperty(name)
        if (changed) {
            requireValidDestination(BLOB, original, name,
                name.isTargetField() && sizeField.isTargetField() && sizeField.enumeratedBlobName() == name)
        }
        val owner = "blob $original"
        fields.claimField(name, owner, changed)
        fields.claimField(sizeField, owner, changed)
        fields.claimField(blobHashProperty(name), owner, changed)
    }
}

private fun Entity.requireValidDestination(kind: MigrationFieldKind, original: String, name: String, valid: Boolean) {
    requireMigrationDestination(valid && name.isWellFormedUtf16()) { "Invalid $kind destination on $id: $original -> $name" }
}

// Vertex fields also have a leading-character rule and graph-booked prefixes.
private fun String.isTargetField(): Boolean =
    (firstOrNull()?.let { it.isLetter() || it == '_' } == true) &&
            !startsWith(Vertex.DIRECTION_IN_PREFIX) && !startsWith(Vertex.DIRECTION_OUT_PREFIX) &&
            SchemaShared.checkPropertyNameIfValid(this) == null

private fun isTargetClass(name: String): Boolean = try {
    SchemaShared.checkClassNameIfValid(name) == null
} catch (_: SchemaException) {
    false
}

private fun String.isWellFormedUtf16(): Boolean = codePoints().noneMatch { it in 0xD800..0xDFFF }

// Schema names and schemaless field keys both round-trip through UTF-8.
private fun String.persistedName(): String =
    if (any(Char::isSurrogate)) String(toByteArray(Charsets.UTF_8), Charsets.UTF_8) else this

private fun String.enumeratedBlobName(): String = substring(1).substringBefore(blobSizeSuffix)
private fun String.enumeratedLinkName(): String =
    substringAfter(Vertex.DIRECTION_OUT_PREFIX).substringBefore(YTDBVertexEntity.EDGE_CLASS_SUFFIX)

private class DestinationSlots(private val scope: String, private val trackBlobLabels: Boolean = true) {
    private class Claim(val owner: String, var applied: Boolean) {
        // One distinct kept owner is enough to detect any later applied claim against this slot.
        var otherOwner: String? = null

        fun conflict(next: String, applied: Boolean): String? = when {
            next == owner -> if (applied) otherOwner else null
            this.applied || applied -> owner
            else -> null
        }

        fun remember(next: String, applied: Boolean) {
            if (next == owner) this.applied = this.applied || applied
            else otherOwner = next
        }
    }

    private val physical = HashMap<String, Claim>()
    private val visibility = HashMap<String, Claim>()
    private var labels: HashMap<Pair<MigrationFieldKind, String>, Claim>? = null

    fun claimClass(live: String, persisted: String, owner: String, changed: Boolean) {
        record(physical, live, live, owner, changed)
        if (persisted != live) record(physical, persisted, persisted, owner, changed)
    }

    fun claimField(raw: String, owner: String, applied: Boolean, visibilityOnly: Boolean = false) =
        claimPersistedField(raw.persistedName(), owner, applied, visibilityOnly)

    fun claimPersistedField(key: String, owner: String, applied: Boolean, visibilityOnly: Boolean = false) {
        val other = (if (visibilityOnly) physical else visibility)[key]
        rejectConflict(key, owner, other?.conflict(owner, applied))
        record(if (visibilityOnly) visibility else physical, key, key, owner, applied, exclusive = !visibilityOnly)
        // Blob enumeration uses persisted size-suffix keys regardless of the value type.
        if (trackBlobLabels && !visibilityOnly && key.endsWith(blobSizeSuffix)) {
            claimLabel(BLOB, key.enumeratedBlobName(), owner, applied)
        }
    }

    fun claimLabel(kind: MigrationFieldKind, name: String, owner: String, changed: Boolean) {
        val labels = labels ?: HashMap<Pair<MigrationFieldKind, String>, Claim>().also { labels = it }
        record(labels, kind to name, name, owner, changed)
    }

    private fun <K> record(
        slots: HashMap<K, Claim>, key: K, name: String, owner: String, applied: Boolean, exclusive: Boolean = true
    ) {
        val previous = slots[key]
        if (previous == null) {
            slots[key] = Claim(owner, applied)
        } else {
            if (exclusive) rejectConflict(name, owner, previous.conflict(owner, applied))
            previous.remember(owner, applied)
        }
    }

    private fun rejectConflict(name: String, owner: String, conflict: String?) {
        requireMigrationDestination(conflict == null) { "Destination collision on $scope at $name: $conflict and $owner" }
    }
}
