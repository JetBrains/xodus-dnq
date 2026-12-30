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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import jetbrains.exodus.query.metadata.MigrationSlot
import kotlinx.dnq.singleton.SINGLETON_INIT_PENDING
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD

/** An explicit, transaction-local sweep. No application extent is visited during ordinary migration. */
internal fun DatabaseSessionEmbedded.purgeObsoleteValues(
    target: Map<String, ExpectedStoredScalarClass>,
    obsoleteTypes: Set<String>,
    cleanup: MigrationCleanupPolicy,
    protectedSlots: Set<MigrationSlot>,
    retiredBlobs: MutableSet<RID> = hashSetOf(),
) {
    check(cleanup.purgeObsoleteData) { "Value purge requires explicit cleanup policy" }
    val native = activeTransaction
    for (type in target.keys + obsoleteTypes) {
        val cls = checkNotNull(schema.getClass(type)) { "Missing purge class: $type" }
        check(cls.name == type && cls.isVertexType) { "Unexpected purge class: $type" }
        val doomed = type in obsoleteTypes
        val lineage = listOf(cls) + cls.allSuperClasses
        val effective = target[type]?.lookups?.keys.orEmpty()
        val protectedNames = protectedSlots.filterTo(HashSet()) { slot ->
            lineage.any { it.name == slot.owner }
        }.mapTo(HashSet()) { it.name }
        fun client(name: String): Boolean = lineage.any { cleanup.isClientProperty(it.name, name) }
        fun protected(name: String): Boolean = name in protectedNames
        fun retained(name: String): Boolean = !doomed && (name in effective || protected(name) || client(name))
        val rows = migrationRecords(cls.collectionIds) { native.loadVertexOrNull(it) as EntityImpl? }
        for (row in rows) {
            check(row.schemaClassName == type) { "Unexpected purge collection member: $type" }
            inspectPurgeRow(row, cls, doomed, ::retained, ::client, ::protected, retiredBlobs)
        }
    }
    deleteUnreferencedMigrationBlobs(retiredBlobs, target.keys)
}

/** A deleted row contributes only payload candidates; surviving payload owners are authoritative. */
internal fun DatabaseSessionEmbedded.deleteUnreferencedMigrationBlobs(
    candidates: MutableSet<RID>, survivingTypes: Set<String>,
) {
    if (candidates.isEmpty()) return
    val native = activeTransaction
    for (type in survivingTypes) {
        val ids = schema.getClass(type).collectionIds
        for (row in migrationRecords(ids) { native.loadVertexOrNull(it) as EntityImpl? }) {
            for ((_, entry) in row.rawEntries) {
                if (!entry.exists()) continue
                val value = entry.value as? Identifiable ?: continue
                if (candidates.remove(value.identity) && candidates.isEmpty()) return
            }
        }
    }
    for (rid in candidates) native.loadBlob(rid).delete()
}

private val ordinaryTypes = setOf(PropertyType.BOOLEAN, PropertyType.STRING, PropertyType.BYTE,
    PropertyType.SHORT, PropertyType.INTEGER, PropertyType.LONG, PropertyType.FLOAT, PropertyType.DOUBLE,
    PropertyType.EMBEDDEDLIST, PropertyType.EMBEDDEDSET, PropertyType.EMBEDDEDMAP)

private fun inspectPurgeRow(
    row: EntityImpl,
    cls: SchemaClass,
    doomed: Boolean,
    retained: (String) -> Boolean,
    client: (String) -> Boolean,
    protected: (String) -> Boolean,
    retiredBlobs: MutableSet<RID>,
) {
    val type = cls.name
    val entries = buildMap {
        for ((name, entry) in row.rawEntries) if (entry.exists()) put(name, entry.value)
    }
    fun retainPayload(name: String): Boolean =
        retained(name) || retained(blobSizeProperty(name)) || retained(blobHashProperty(name))
    for ((name, value) in entries) {
        if (name == SINGLETON_INIT_PENDING || name.equals(LOCAL_ID, true) ||
            name.startsWith("out_", true) || name.startsWith("in_", true) ||
            name == CHILD_TO_PARENT_FIELD || name == PARENT_TO_CHILD_FIELD ||
            EntityImpl.isSystemProperty(name)) continue
        if (doomed && (client(name) || protected(name))) {
            error("Protected value on obsolete class: $type.$name")
        }
        // Check the field itself before interpreting reserved suffixes: a protected
        // extension can be named like another property's size or hash companion.
        if (retained(name)) continue
        val companion = companionOwner(name)
        if (companion != null) {
            check(name == blobSizeProperty(companion) || name == blobHashProperty(companion)) {
                "Ambiguous blob companion: $type.$name"
            }
            if (doomed && (client(companion) || protected(companion))) {
                error("Protected blob on obsolete class: $type.$companion")
            }
            if (retainPayload(companion)) continue
            check(value == null || if (name.equals(blobSizeProperty(companion), true)) value is Long else value is Int) {
                "Unknown blob metadata: $type.$name"
            }
            row.removeProperty<Any?>(name)
            continue
        }
        if (IGNORED_SUFFIXES.any { name.endsWith(it, true) } ||
            (name.startsWith("_") && !HistoricalScriptEngine.isApplicationName(name))) {
            error("Unknown reserved field: $type.$name")
        }
        val declaration = cls.getProperty(name)
        check(declaration == null || declaration.name == name) { "Ambiguous stored field: $type.$name" }
        if (value is Identifiable) {
            if (retainPayload(name)) continue
            check(entries[blobSizeProperty(name)] is Long && (declaration == null || declaration.type == PropertyType.LINK)) {
                "Unknown blob layout: $type.$name"
            }
            retiredBlobs.add(value.identity)
        } else {
            check((declaration == null || declaration.type in ordinaryTypes) &&
                ordinaryValue(value)) { "Unknown stored value: $type.$name" }
        }
        row.removeProperty<Any?>(name)
    }
}

private fun companionOwner(name: String): String? {
    if (!name.startsWith('_')) return null
    val suffix = IGNORED_SUFFIXES.firstOrNull { name.endsWith(it, true) } ?: return null
    return name.substring(1, name.length - suffix.length).takeIf { it.isNotEmpty() }
}

private fun ordinaryValue(value: Any?): Boolean = when (value) {
    null, is Boolean, is String, is Byte, is Short, is Int, is Long, is Float, is Double -> true
    is Collection<*> -> value.all { ordinaryValue(it) }
    is Map<*, *> -> value.all { (key, entry) -> ordinaryValue(key) && ordinaryValue(entry) }
    else -> false
}
