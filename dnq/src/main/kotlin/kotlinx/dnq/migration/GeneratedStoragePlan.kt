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

import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import jetbrains.exodus.query.metadata.MigrationSlot
import jetbrains.exodus.query.metadata.PropertyType as ModelType
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.youTrackDbStoredScalarSchema
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipPlan

internal data class GeneratedStorageSlot(val owner: String, val name: String, val type: PropertyType) {
    val key get() = MigrationSlot(owner, name)

    fun prepare(session: DatabaseSessionEmbedded) {
        session.schema.getClass(owner).createProperty(name, type)
    }

    fun matches(property: SchemaProperty): Boolean = property.name == name && property.ownerClass.name == owner &&
        property.type == type && property.linkedType == null && property.linkedClass == null &&
        property.min == null && property.max == null && property.regexp == null && property.defaultValue == null &&
        !property.isMandatory && !property.isNotNull && !property.isReadonly && property.collate is DefaultCollate
}

/** Generated helpers have physical owners and effective reachability, but are never application fields. */
internal class GeneratedStoragePlan(
    classes: Map<String, ExpectedStoredScalarClass>,
    relationships: RelationshipPlan,
) {
    private val payloads = linkedMapOf<MigrationSlot, ModelType>()
    private val byOwner = linkedMapOf<String, MutableMap<String, GeneratedStorageSlot>>()
    val effective: Map<String, Map<String, GeneratedStorageSlot>>

    init {
        for (cls in classes.values) for (lookup in cls.lookups.values) {
            val declaration = checkNotNull(lookup.selected).limits.declaration
            if (declaration.kind != ModelType.BLOB && declaration.kind != ModelType.TEXT) continue
            val slot = checkNotNull(lookup.slot)
            val prior = payloads.putIfAbsent(slot, declaration.kind)
            check(prior == null || prior == declaration.kind) { "Incompatible inherited payload kind at $slot" }
        }
        for ((slot, kind) in payloads) {
            add(slot.owner, blobSizeProperty(slot.name), PropertyType.LONG)
            if (kind == ModelType.TEXT) add(slot.owner, blobHashProperty(slot.name), PropertyType.INTEGER)
        }
        val roleOwners = relationships.groups.mapNotNullTo(hashSetOf()) { group ->
            group.primary.use.source.takeIf { group.ownership != null }
        }
        for (owner in roleOwners) {
            if (classes.getValue(owner).ancestors.any { it in roleOwners }) continue
            for (name in aggregationRoleNames) add(owner, name, PropertyType.STRING)
        }
        effective = buildMap {
            for ((context, cls) in classes) {
                val slots = buildMap {
                    for (owner in cls.ancestors + context) for ((name, slot) in byOwner[owner].orEmpty()) {
                        check(put(name, slot) == null && cls.lookups.keys.none { it.equals(name, true) }) {
                            "Competing generated field $context.$name"
                        }
                    }
                }
                if (slots.isNotEmpty()) put(context, slots)
            }
        }
    }

    private fun add(owner: String, name: String, type: PropertyType) {
        val fields = byOwner.getOrPut(owner) { linkedMapOf() }
        check(fields.keys.none { it.equals(name, true) }) { "Competing generated field $owner.$name" }
        fields[name] = GeneratedStorageSlot(owner, name, type)
    }

    /** Fresh stores have no old data or declarations to change. */
    fun prepareNewStore(session: DatabaseSessionEmbedded) {
        for (slots in byOwner.values) for (slot in slots.values) slot.prepare(session)
    }

    /** Import binds a committed, complete layout; it may never request repair. */
    fun verifyInstalled(session: DatabaseSessionEmbedded) {
        if (effective.isEmpty()) return
        val stored = session.youTrackDbStoredScalarSchema(effective.mapValues { it.value.keys })
        check(missing(session, stored, effective.keys, allowMissing = false).isEmpty())
    }

    /** Existing migration compares the same committed facts as the scalar plan. */
    fun missing(
        session: DatabaseSessionEmbedded,
        stored: YouTrackDbStoredScalarSchema,
        modeled: Set<String>,
        allowMissing: Boolean = true,
    ): List<GeneratedStorageSlot> {
        if (effective.isEmpty()) return emptyList()
        val schema = session.schema
        val absent = linkedSetOf<GeneratedStorageSlot>()
        val verified = hashSetOf<GeneratedStorageSlot>()
        val seen = hashSetOf<String>()
        for (cls in stored.classes) {
            if (cls.name !in modeled) continue
            seen.add(cls.name)
            for ((name, slot) in effective[cls.name].orEmpty()) {
                check(cls.declared.none { it.name.equals(name, true) && (cls.name != slot.owner || it.name != name) }) {
                    "Shadowed or aliased generated field ${cls.name}.$name"
                }
                when (val lookup = cls.effective[name]) {
                    Lookup.Absent -> {
                        check(allowMissing) { "Missing generated field ${cls.name}.$name" }
                        absent.add(slot)
                    }
                    is Lookup.Found -> {
                        check(lookup.property.owner == slot.owner && lookup.property.name == name &&
                            lookup.property.type == slot.type) { "Incompatible generated field ${cls.name}.$name" }
                        if (verified.add(slot)) {
                            val property = checkNotNull(schema.getClass(slot.owner).getProperty(name))
                            check(slot.matches(property)) { "Incompatible generated field ${slot.owner}.$name" }
                        }
                    }
                    else -> error("Unproved generated field ${cls.name}.$name")
                }
            }
        }
        // Name/ID corroboration above checks installed lookups; every affected context must appear.
        check(effective.keys.none { it in modeled && it !in seen }) { "Missing generated field class" }
        check(absent.none { it in verified }) { "Inconsistent inherited generated declarations" }
        if (absent.isEmpty()) return emptyList()

        // For each generated family, absence must be complete. In particular a size without a
        // hash is not permission to interpret old binary values as TEXT.
        fun requireTogether(family: List<GeneratedStorageSlot>) {
            check(family.none { it in absent } || family.all { it in absent }) {
                "Partial generated declarations on ${family.first().owner}: ${family.map { it.name }}"
            }
        }
        for ((slot, kind) in payloads) if (slot.owner in modeled && kind == ModelType.TEXT) {
            val fields = byOwner.getValue(slot.owner)
            requireTogether(listOf(fields.getValue(blobSizeProperty(slot.name)), fields.getValue(blobHashProperty(slot.name))))
        }
        for ((owner, fields) in byOwner) if (owner in modeled && PARENT_TO_CHILD_FIELD in fields) {
            requireTogether(aggregationRoleNames.map(fields::getValue))
        }
        requireUnused(session, modeled, absent)
        return absent.toList()
    }

    /** Only changed layouts inspect values. Do not claim checked DDL rewrites old encoded fields. */
    private fun requireUnused(session: DatabaseSessionEmbedded, modeled: Set<String>, absent: Set<GeneratedStorageSlot>) {
        val missingPayloads = payloads.keys.filterTo(hashSetOf()) { slot ->
            byOwner.getValue(slot.owner).getValue(blobSizeProperty(slot.name)) in absent
        }
        val tx = session.activeTransaction
        for ((context, fields) in effective) {
            if (context !in modeled) continue
            val names = hashSetOf<String>()
            for (field in fields.values) if (field in absent) names.add(field.name.lowercase())
            if (names.isEmpty()) continue
            val cls = session.schema.getClass(context)
            for (slot in missingPayloads) if (fields[blobSizeProperty(slot.name)]?.owner == slot.owner) {
                names.add(slot.name.lowercase())
            }
            for (row in session.migrationRecords(cls.collectionIds) { tx.loadVertexOrNull(it) as EntityImpl? }) {
                check(row.schemaClassName == context) { "Unexpected generated field extent for $context" }
                check(row.rawEntries.none { it.value.exists() && it.key.lowercase() in names }) {
                    "Cannot install generated declarations over existing values on $context at ${row.identity}"
                }
            }
        }
    }
}

internal val aggregationRoleNames = listOf(PARENT_TO_CHILD_FIELD, CHILD_TO_PARENT_FIELD)
internal fun String.isAggregationRoleName() = aggregationRoleNames.any { equals(it, true) }

internal fun String.generatedPayloadOwner(): String? {
    if (!startsWith('_')) return null
    val suffix = payloadSuffixes.firstOrNull { endsWith(it, true) } ?: return null
    return substring(1, length - suffix.length).takeIf { it.isNotEmpty() }
}

private val payloadSuffixes = listOf(blobSizeProperty("").removePrefix("_"), blobHashProperty("").removePrefix("_"))
