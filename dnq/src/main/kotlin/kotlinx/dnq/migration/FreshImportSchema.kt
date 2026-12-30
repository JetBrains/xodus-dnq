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

import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.util.LinkStorageRole
import kotlinx.dnq.util.OwnedRelationshipSchema
import kotlinx.dnq.util.YouTrackDbRelationshipSchemaPreparation
import kotlinx.dnq.util.changeBounds
import kotlinx.dnq.util.requiresLink
import kotlinx.dnq.util.withRequiredLink

/** Derive one import-only layout from the same plan used after import. Only outgoing minima change. */
internal class FreshImportSchema(private val plan: MigrationSchemaPlan, val identity: ImportedIdentityPlan) {
    private val relationships = plan.relationships
    private val types = relationships.capture.declarations.types
    private val directions = relationships.groups.flatMap { it.directions }
    private val deferred = buildMap {
        for (binding in directions) {
            val bounds = binding.use.end.declaration.cardinality
            if (bounds.requiresLink) put(binding.label, bounds.withRequiredLink(false))
        }
    }
    private val selections = relationships.groups.flatMap { it.selections }
    private val relaxed = YouTrackDbRelationshipSchemaPreparation(relationships.capture, selections,
        relationships.mapping.withOutgoingBounds(deferred))
    private val finalBounds = YouTrackDbRelationshipSchemaPreparation(relationships.capture, selections, relationships.mapping)
    private val pairing = relationships.freshPairingMetadata()
    private val incomingContexts = buildMap<String, MutableList<String>> {
        for ((name, type) in types) for (ancestor in type.ancestors) {
            getOrPut(ancestor) { arrayListOf() }.add(name)
        }
    }
    private val bagNames = buildMap<String, MutableSet<String>> {
        for (binding in directions) for (field in binding.edge.storage) {
            if (field.role == LinkStorageRole.OUTGOING || field.role == LinkStorageRole.INCOMING) {
                getOrPut(field.owner) { linkedSetOf() }.add(field.name)
            }
        }
    }

    fun prepareRelationships(session: DatabaseSessionEmbedded) {
        if (directions.isNotEmpty()) relaxed.prepareNewStore(session)
    }

    /** Called in a clean transaction after every planned declaration has committed. */
    fun bind(session: DatabaseSessionEmbedded) {
        verifyImportedCounters(session, identity)
        plan.generated.verifyInstalled(session)
        val schema = session.schema
        val roster = buildMap {
            for (name in types.keys) {
                val cls = checkNotNull(schema.getClass(name)) { "Missing import class [$name]" }
                check(cls.name == name && cls.isVertexType && !cls.isAbstract && cls.requireClassId() == identity.classIds.getValue(name)) {
                    "Incompatible import class identity [$name]"
                }
                put(name, cls.declaredProperties.associateBy { it.name })
            }
            for (label in relationships.footprint.edgeLabels) {
                val edge = checkNotNull(schema.getClass(label)) { "Missing import relationship [$label]" }
                put(label, edge.declaredProperties.associateBy { it.name })
            }
        }
        fun field(cls: SchemaClass, owner: String, name: String): SchemaProperty {
            val declared = checkNotNull(roster.getValue(owner)[name]) { "Missing import declaration [$owner.$name]" }
            val effective = cls.getProperty(name)
            check(declared.id != null && effective != null && effective.id == declared.id && effective.name == name &&
                effective.ownerClass.name == owner && declared.ownerClass.name == owner) {
                "Unproved import property identity [${cls.name}.$name] on [$owner]"
            }
            return declared
        }
        for ((name, type) in types) {
            val cls = schema.getClass(name)
            val owner = type.ancestors.firstOrNull() ?: name
            val expectedParents = listOfNotNull(SchemaClass.VERTEX_CLASS_NAME, type.ancestors.lastOrNull())
            check(cls.superClassesNames.toList() == expectedParents) { "Incompatible import class parents [$name]" }
            val allowed = buildSet {
                if (owner == name) add(LOCAL_ID)
                addAll(bagNames[name].orEmpty())
                for ((key, slot) in plan.generated.effective[name].orEmpty()) if (slot.owner == name) add(key)
                for ((key, lookup) in plan.scalars.getValue(name).lookups) if (lookup.slot?.owner == name) add(key)
            }
            check(roster.getValue(name).keys == allowed) { "Unexpected import declaration roster [$name]" }
            val local = field(cls, owner, LOCAL_ID)
            check(local.type == PropertyType.LONG && local.isMandatory && local.isNotNull &&
                local.hasPlainLayout(defaultValue = null, collate = DefaultCollate.NAME)) { "Incompatible import identity [$name.$LOCAL_ID]" }
            checkLocalIndex(session, name)
            for ((key, lookup) in plan.scalars.getValue(name).lookups) {
                val property = field(cls, checkNotNull(lookup.slot).owner, key)
                val layout = NativeNonPrimitiveScalarTarget.from(checkNotNull(lookup.selected).limits.declaration)
                val plain = property.hasPlainLayout(
                    defaultValue = if (lookup.type == PropertyType.BOOLEAN) "false" else null,
                    collate = if (lookup.type == PropertyType.STRING) CaseInsensitiveCollate.NAME else DefaultCollate.NAME,
                )
                check(property.type == lookup.type && property.isMandatory == lookup.mandatory &&
                    property.isNotNull == lookup.notNull &&
                    (if (layout == null) plain else NativeNonPrimitiveScalarTarget.matches(property, layout))) {
                    "Incompatible import scalar [$name.$key]"
                }
            }
        }
        if (directions.isNotEmpty()) {
            relaxed.preflight(YouTrackDbRelationshipEvidenceReader().readSchema(session), allowCreate = false)
            for (binding in directions) {
                val label = binding.label
                val edge = schema.getClass(label)
                check(edge.getCustom(RETIRED_BAG) == null && edge.getCustom(OPPOSITE) == null) {
                    "Unexpected predecessor relationship metadata [$label]"
                }
                for (storage in binding.edge.storage) {
                    val declaring = field(schema.getClass(storage.owner), storage.owner, storage.name)
                    check(declaring.collate.name == DefaultCollate.NAME && !declaring.isReadonly &&
                        declaring.defaultValue == null && declaring.regexp == null &&
                        (storage.role == LinkStorageRole.OUTGOING || declaring.min == null && declaring.max == null &&
                            !declaring.isMandatory && !declaring.isNotNull)) {
                        "Incompatible import relationship property [${storage.owner}.${storage.name}]"
                    }
                    val inherited = when (storage.role) {
                        LinkStorageRole.OUTGOING -> binding.use.effectiveSources
                        LinkStorageRole.INCOMING -> incomingContexts[storage.owner].orEmpty()
                        else -> emptyList()
                    }
                    for (context in inherited) if (context != storage.owner) {
                        field(schema.getClass(context), storage.owner, storage.name)
                    }
                }
                verifyEdgeIndex(session, label)
            }
        }
        for (request in plan.setIndexes.values) verifySetIndex(session, request)
    }

    fun finalize(session: DatabaseSessionEmbedded) {
        if (deferred.isNotEmpty()) {
            val writer = OwnedRelationshipSchema(session)
            for (group in relationships.groups) if (group.edgeLabels.any(deferred::containsKey)) {
                writer.changeBounds(session, group, deferred.keys, required = true)
            }
        }
        session.applyPairingChanges(pairing)
    }

    fun confirmFinalLayout(session: DatabaseSessionEmbedded) {
        if (deferred.isNotEmpty()) finalBounds.preflight(YouTrackDbRelationshipEvidenceReader().readSchema(session), allowCreate = false)
        for ((label, opposite) in pairing) {
            check(session.schema.getClass(label).getCustom(OPPOSITE) == opposite) { "Unconfirmed import pairing [$label]" }
        }
    }

    private fun SchemaProperty.hasPlainLayout(defaultValue: String?, collate: String): Boolean =
        linkedType == null && linkedClass == null && min == null && max == null && !isReadonly && regexp == null &&
            this.defaultValue == defaultValue && this.collate.name == collate

    private fun checkLocalIndex(session: DatabaseSessionEmbedded, name: String) {
        val key = legacyIndexName(name, listOf(LOCAL_ID), unique = false)
        val index = session.sharedContext.indexManager.getIndex(session, key)
        val definition = index?.definition
        check(index?.type == SchemaClass.INDEX_TYPE.NOTUNIQUE.name && !index.isRebuilding &&
            definition?.className == name && definition.isAutomatic && definition.properties == listOf(LOCAL_ID) &&
            definition.types.singleOrNull() == PropertyTypeInternal.LONG) { "Incompatible import identity index [$key]" }
    }
}
