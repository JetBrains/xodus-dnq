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

import com.jetbrains.teamsys.dnq.database.ConstraintsUtil.isEmptyPrimitiveProperty
import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.DeclarationRequirement
import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import jetbrains.exodus.query.metadata.ExpectedStoredScalarLookup
import jetbrains.exodus.query.metadata.IndexingIntent
import jetbrains.exodus.query.metadata.MigrationSlot
import jetbrains.exodus.query.metadata.PresenceState
import jetbrains.exodus.query.metadata.PropertyType as ModelPropertyType
import jetbrains.exodus.query.metadata.ScalarDeclaration
import jetbrains.exodus.query.metadata.ScalarFacet
import jetbrains.exodus.query.metadata.ScalarRegistration
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Property
import jetbrains.exodus.query.metadata.compareYouTrackDbStoredScalars
import jetbrains.exodus.query.metadata.expectedYouTrackDbScalarLimits
import jetbrains.exodus.query.metadata.youTrackDbEngineSchemaClasses
import jetbrains.exodus.query.metadata.youTrackDbStoredScalarSchema
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.RelationshipFootprint
import kotlinx.dnq.util.expectedScalarOwnership
import kotlinx.dnq.util.toStoredScalarTarget

/**
 * Borrowed-transaction primitives for an initialized, exclusively held DNQ database. The runner
 * proves origin/history, unfiltered and safely decodable access, and excludes independent schema
 * or data writers from preflight through fresh verification. Scripts have no native schema access.
 * No class, relationship, index, bound or destructive migration is performed here.
 */
internal class ScalarSchemaMigration private constructor(
    private val target: StorageTarget,
    private val relationship: RelationshipFootprint?,
    private val original: Comparison,
    val writableFields: Map<String, Set<String>>,
    val requirements: ScalarRequirementPlan,
) {
    private data class HistoricalSlot(val type: PropertyType, val need: IntermediateScalarNeed, val modeled: Boolean)
    private data class StorageTarget(
        val classes: Map<String, ExpectedStoredScalarClass>,
        val historical: Map<MigrationSlot, HistoricalSlot>,
    )

    private data class Change(val type: PropertyType, val original: Property?, val required: Boolean) {
        val relaxesRequirement: Boolean get() = original != null && !required
    }
    private data class Comparison(
        val changes: Map<MigrationSlot, Change>,
        val absentRetained: Set<MigrationSlot>,
        val retainedRelationships: RetainedRelationshipSchema,
    )

    val needsPreparation: Boolean get() = original.changes.values.any { it.original == null }
    val needsRelaxation: Boolean get() = original.changes.values.any { it.relaxesRequirement }
    private val tightening = buildMap {
        for ((slot, change) in original.changes) if (change.required) put(slot, change.type)
    }
    val needsFinalization: Boolean get() = tightening.isNotEmpty() || requirements.byExtent.isNotEmpty()

    /** May commit independently. New fields start optional, including fields required by the target. */
    fun prepare(session: DatabaseSessionEmbedded) {
        if (!needsPreparation) return
        session.checkMigrationView()
        for ((slot, change) in original.changes) {
            if (change.original != null) continue
            val owner = session.schema.getClass(slot.owner) as SchemaClassInternal
            // Preflight proved this field physically absent in the whole extent. There is nothing
            // for the engine's create-property type check or data-rewrite pass to examine.
            val linkedType: PropertyTypeInternal? = null
            val property = owner.createProperty(slot.name, PropertyTypeInternal.convertFromPublicType(change.type), linkedType, true)
            if (change.type == PropertyType.STRING) property.setCollate(CaseInsensitiveCollate.NAME)
            if (change.type == PropertyType.BOOLEAN) property.setDefaultValue("false")
        }
    }

    /** The caller supplies its owned writer after compatible preparation, before scripts and completion IDs. */
    fun relaxSchema(session: DatabaseSessionEmbedded) {
        if (!needsRelaxation) return
        session.checkCleanView()
        for ((slot, change) in original.changes) {
            if (!change.relaxesRequirement) continue
            val installed = checkNotNull(change.original)
            val property = changedProperty(session, slot, change.type)
            check(property.isMandatory == installed.mandatory && property.isNotNull == installed.notNull) {
                "Changed installed scalar requirements: ${slot.owner}.${slot.name}"
            }
            if (installed.mandatory) property.setMandatory(false)
            if (installed.notNull) property.setNotNull(false)
        }
    }

    /** Run after scripts, in their transaction. All affected rows must pass before any tightening. */
    fun finalizeSchema(session: DatabaseSessionEmbedded) {
        if (!needsFinalization) return
        session.checkMigrationView()
        validateRequiredRows(session, requirements.byExtent)
        for ((slot, type) in tightening) {
            val property = changedProperty(session, slot, type)
            if (!property.isMandatory) property.setMandatory(true)
            if (!property.isNotNull) property.setNotNull(true)
        }
    }

    private fun changedProperty(session: DatabaseSessionEmbedded, slot: MigrationSlot, type: PropertyType): SchemaProperty {
        val property = checkNotNull(session.schema.getClass(slot.owner)?.getProperty(slot.name)) {
            "Missing changed scalar ${slot.owner}.${slot.name}"
        }
        check(property.ownerClass.name == slot.owner && property.name == slot.name && property.type == type) {
            "Changed scalar slot ${slot.owner}.${slot.name}"
        }
        return property
    }

    /** Recheck metadata in a fresh committed view. Exact-schema restarts never enumerate records. */
    fun verifyPersisted(session: DatabaseSessionEmbedded) {
        session.checkCleanView()
        // At readiness the runner has bound the complete target, including layouts created by scripts.
        val current = compare(session, target, relationship, relationship, original.absentRetained)
        check(current.changes.isEmpty()) { "Scalar schema changes not persisted: ${current.changes.keys}" }
        check(current.retainedRelationships == original.retainedRelationships) {
            "Retained relationship schema changed during scalar migration"
        }
        if (tightening.isNotEmpty()) validateRequiredRows(session, emptyMap())
    }

    private fun validateRequiredRows(
        session: DatabaseSessionEmbedded, scoped: Map<String, Map<MigrationSlot, PropertyType>>,
    ) {
        visitAffectedRows(session, target.classes, tightening, scoped) { row, fields ->
            for ((slot, type) in fields) {
                val value = row.rawEntries.firstOrNull { it.key == slot.name && it.value.exists() }?.value?.value
                check(value?.javaClass == scalarTypes.getValue(type).javaClass && !isEmptyPrimitiveProperty(value)) {
                    "Required scalar ${slot.owner}.${slot.name} missing, null, empty or wrong type on ${row.schemaClassName} at ${row.identity}"
                }
            }
        }
    }

    companion object {
        /** CREATE_ONLY callers use the same declaration gate before opening any storage. */
        fun validateTarget(
            target: CompleteDeclarationCapture,
            relationship: RelationshipFootprint? = null,
            historical: List<IntermediateScalarPlan> = emptyList(),
        ) {
            projectHistorical(projectTarget(target, relationship), historical)
        }

        /** Compare against a clean installed snapshot before schema, scripts or history can write. */
        fun preflight(
            target: CompleteDeclarationCapture,
            session: DatabaseSessionEmbedded,
            relationship: RelationshipFootprint? = null,
            historical: List<IntermediateScalarPlan> = emptyList(),
            storedRelationship: RelationshipFootprint? = relationship,
            requireUnchanged: Boolean = false,
            declarations: CompleteDeclarationCapture? = null,
            validateScopedRequirements: Boolean = false,
        ): ScalarSchemaMigration {
            session.checkCleanView()
            val desired = projectHistorical(projectTarget(target, relationship), historical)
            val original = compare(session, desired, relationship, storedRelationship)
            check(!requireUnchanged || original.changes.isEmpty()) {
                "Relationship addition requires unchanged scalar declarations"
            }
            val added = original.changes.filterValues { it.original == null }
            val inspect = buildMap {
                for ((slot, change) in added) put(slot, change.type)
                for ((slot, history) in desired.historical) {
                    if (history.need != IntermediateScalarNeed.RETAIN) put(slot, history.type)
                }
            }
            if (inspect.isNotEmpty()) visitAffectedRows(session, desired.classes, inspect) { row, fields ->
                for ((slot, type) in fields) {
                    for ((key, entry) in row.rawEntries) {
                        if (!key.equals(slot.name, ignoreCase = true) || !entry.exists()) continue
                        check(slot !in added) {
                            "Undeclared scalar ${slot.owner}.${slot.name} already has storage at ${row.identity}"
                        }
                        val value = entry.value
                        check(key == slot.name && (value == null || value.javaClass == scalarTypes.getValue(type).javaClass)) {
                            "Incompatible historical scalar ${slot.owner}.${slot.name} at ${row.identity}"
                        }
                    }
                }
            }
            val schema = session.schema
            val writable = buildMap {
                for ((name, cls) in desired.classes) {
                    if (schema.getClass(name).isAbstract) continue
                    if (desired.historical.isEmpty()) put(name, cls.lookups.keys)
                    else put(name, cls.lookups.entries.mapNotNullTo(linkedSetOf()) { (key, lookup) ->
                        val history = desired.historical[checkNotNull(lookup.slot)]
                        key.takeIf { history == null || history.need == IntermediateScalarNeed.PRODUCE }
                    })
                }
            }
            val requirements = if (declarations == null) ScalarRequirementPlan.EMPTY else ScalarRequirementPlan(
                desired.classes, if (declarations === target) emptyMap() else declarations.expectedScalarOwnership(),
                validateScopedRequirements,
            )
            return ScalarSchemaMigration(desired, relationship, original, writable, requirements)
        }

        private const val HISTORY_CLASS = "DnqMigrationHistory"
        private val nativeName = Regex("[A-Za-z][A-Za-z0-9_]*")
        private val absentFacets = setOf(ScalarFacet.INSTALLED_SLOT, ScalarFacet.EFFECTIVE_LOOKUP)
        private val flagFacets = setOf(ScalarFacet.MANDATORY, ScalarFacet.NOT_NULL)
        private val limitFacets = setOf(ScalarFacet.LOWER, ScalarFacet.UPPER)
        private data class ScalarType(val logicalNames: Set<String>, val javaClass: Class<*>)

        // The script engine writes the native scalar domain, not payload/custom/collection layouts.
        private val scalarTypes = mapOf(
            PropertyType.BOOLEAN to ScalarType(setOf("boolean"), Boolean::class.javaObjectType),
            PropertyType.STRING to ScalarType(setOf("string"), String::class.java),
            PropertyType.BYTE to ScalarType(setOf("byte"), Byte::class.javaObjectType),
            PropertyType.SHORT to ScalarType(setOf("short"), Short::class.javaObjectType),
            PropertyType.INTEGER to ScalarType(setOf("int", "integer"), Int::class.javaObjectType),
            PropertyType.LONG to ScalarType(setOf("long", "datetime"), Long::class.javaObjectType),
            PropertyType.FLOAT to ScalarType(setOf("float"), Float::class.javaObjectType),
            PropertyType.DOUBLE to ScalarType(setOf("double"), Double::class.javaObjectType),
        )

        private fun projectTarget(
            capture: CompleteDeclarationCapture, relationship: RelationshipFootprint?,
        ): Map<String, ExpectedStoredScalarClass> {
            check(relationship != null || capture.links.isEmpty() &&
                capture.declarations.types.values.none { it.endpoints.isNotEmpty() }
            ) { "Relationship declarations require an eligible existing relationship" }
            check(capture.declarations.types.values.none { it.indexes.isNotEmpty() } &&
                capture.indexKeys.values.all { it.isEmpty() } && capture.inheritedScalarIndexes.values.all { it.isEmpty() }
            ) { "Application index declarations are outside scalar migration" }
            val target = capture.expectedScalarOwnership().toStoredScalarTarget()
            val names = hashSetOf<String>()
            val requiredBySlot = hashMapOf<MigrationSlot, Boolean>()
            for ((context, cls) in target) {
                check(nativeName.matches(context) && names.add(context.lowercase()) && !context.equals(HISTORY_CLASS, true) &&
                    youTrackDbEngineSchemaClasses.none { it.equals(context, true) } && cls.gaps.isEmpty()
                ) { "Reserved, ambiguous or unproved scalar model class: $context (${cls.gaps})" }
                val scalarNames = hashSetOf<String>()
                for ((name, expected) in cls.lookups) {
                    val path = "$context.$name"
                    val slot = checkNotNull(expected.slot) { "Unproved scalar owner: $path (${expected.gaps})" }
                    val required = checkNotNull(expected.mandatory) { "Unproved scalar requirement: $path" }
                    val type = checkNotNull(expected.type) { "Unproved scalar type: $path" }
                    val declaration = expected.selected?.limits?.declaration
                    val logicalType = declaration?.primitiveTypeName?.lowercase()
                    check(expected.gaps.isEmpty() && !expected.conditionalRequiredCandidate &&
                        expected.indexInputs.isEmpty() && required == expected.notNull &&
                        declaration?.kind == ModelPropertyType.PRIMITIVE && declaration.customType == null &&
                        declaration.parameters.isNullOrEmpty() && declaration.constraints.isEmpty() &&
                        declaration.indexingIntent != IndexingIntent.FORCE_ON &&
                        logicalType != null && scalarTypes[type]?.logicalNames?.contains(logicalType) == true &&
                        scalarNames.add(name.lowercase()) && allowedScalarName(name)
                    ) { "Unsupported or unproved scalar declaration: $path (${expected.gaps})" }
                    val existing = requiredBySlot.putIfAbsent(slot, required)
                    check(existing == null || existing == required) { "Conflicting scalar requirements for $slot" }
                }
            }
            return target
        }

        private fun allowedScalarName(name: String): Boolean =
            nativeName.matches(name) && !name.equals(LOCAL_ID, true) &&
                !name.startsWith("out_", true) && !name.startsWith("in_", true) &&
                IGNORED_SUFFIXES.none { name.endsWith(it, true) }

        /**
         * Project the physical comparison only. Historical slots never become part of the application
         * model and have no influence on final requiredness.
         */
        private fun projectHistorical(
            target: Map<String, ExpectedStoredScalarClass>,
            historical: List<IntermediateScalarPlan>,
        ): StorageTarget {
            if (historical.isEmpty()) return StorageTarget(target, emptyMap())
            val slots = linkedMapOf<MigrationSlot, HistoricalSlot>()
            val lookups = linkedMapOf<MigrationSlot, ExpectedStoredScalarLookup>()
            for ((field, need) in historical) {
                val (owner, name, klass) = field
                val cls = checkNotNull(target[owner]) { "Unknown historical scalar owner: $owner" }
                val slot = MigrationSlot(owner, name)
                check(allowedScalarName(name) && slot !in slots) { "Invalid or duplicate historical scalar: $slot" }
                val (type, scalar) = checkNotNull(scalarTypes.entries.singleOrNull { it.value.javaClass == klass.javaObjectType }) {
                    "Unsupported historical scalar type for $slot: $klass"
                }
                slots[slot] = HistoricalSlot(type, need, modeled = name in cls.lookups)
                val declaration = ScalarDeclaration(
                    DeclarationPropertyId(owner, name), name, ModelPropertyType.PRIMITIVE, scalar.logicalNames.first(),
                    null, IndexingIntent.FORCE_OFF, DeclarationRequirement.OPTIONAL,
                )
                val selected = ScalarRegistration(owner, name, declaration.expectedYouTrackDbScalarLimits())
                lookups[slot] = ExpectedStoredScalarLookup(slot, type, selected, listOf(selected), false, false)
            }
            return StorageTarget(target.mapValues { (context, cls) ->
                val inherited = lookups.filterKeys { it.owner == context || it.owner in cls.ancestors }
                if (inherited.isEmpty()) return@mapValues cls
                val fields = cls.lookups.toMutableMap()
                for ((slot, historicalLookup) in inherited) {
                    val prior = fields[slot.name]
                    check(fields.keys.none { it != slot.name && it.equals(slot.name, true) } &&
                        (prior == null || prior.slot == slot && prior.type == historicalLookup.type &&
                            prior.mandatory == false && prior.notNull == false)
                    ) { "Historical scalar collision at $context.${slot.name}: expected $slot" }
                    if (prior == null) fields[slot.name] = historicalLookup
                }
                cls.copy(lookups = fields)
            }, slots)
        }

        private fun compare(
            session: DatabaseSessionEmbedded,
            target: StorageTarget,
            relationship: RelationshipFootprint?,
            storedRelationship: RelationshipFootprint?,
            verifyAbsent: Set<MigrationSlot>? = null,
        ): Comparison {
            val schema = session.schema
            val stored = session.youTrackDbStoredScalarSchema(target.classes.values.flatMapTo(hashSetOf()) { it.lookups.keys })
            val retained = RetainedRelationshipSchema.discover(session, stored, target.classes.keys, relationship, storedRelationship)
            val application = stored.classes.filterNot { cls ->
                cls.name in youTrackDbEngineSchemaClasses || storedRelationship?.edgeLabels?.contains(cls.name) == true ||
                    cls.name in retained.edges ||
                    cls.name == HISTORY_CLASS &&
                    schema.getClass(cls.name).let { !it.isVertexType && !it.isEdgeType }
            }
            val appNames = application.mapTo(hashSetOf()) { it.name }
            check(appNames.size == application.size && appNames == target.classes.keys) {
                "Unsupported class roster: missing ${target.classes.keys - appNames}, extra ${appNames - target.classes.keys}"
            }
            for (cls in application) {
                val desired = target.classes.getValue(cls.name)
                // DNQ installs each vertex over V before adding its modeled parent.
                // Kotlin-abstract DNQ types can still have a concrete native vertex class.
                check(cls.parents == listOf(SchemaClass.VERTEX_CLASS_NAME) + desired.parents &&
                    cls.ancestors.toSet() == desired.ancestors.toSet() + SchemaClass.VERTEX_CLASS_NAME &&
                    (!cls.abstract || desired.abstract)) { "Unsupported class shape: ${cls.name}" }
                val relationshipFields = storedRelationship?.vertexFields?.get(cls.name).orEmpty()
                val retainedFields = retained.vertexFields[cls.name].orEmpty()
                val extra = cls.effective.filter { (name, lookup) -> name != LOCAL_ID && name !in desired.lookups &&
                    name !in relationshipFields && name !in retainedFields && lookup != Lookup.Absent }
                check(extra.isEmpty()) { "Unsupported stored fields on ${cls.name}: ${extra.keys}" }
            }

            val report = compareYouTrackDbStoredScalars(target.classes, stored)
            check(report.classGaps.isEmpty() && report.expectedSlotConflicts.isEmpty() && report.collapsedSlots.isEmpty()) {
                "Unproved scalar schema: classes ${report.classGaps}, conflicting slots ${report.expectedSlotConflicts.keys}, " +
                    "collapsed slots ${report.collapsedSlots.keys}"
            }
            val absentRetained = linkedSetOf<MigrationSlot>()
            val changes = buildMap {
                for (finding in report.findings) {
                    val expected = finding.expected
                    val path = "${finding.context}.${finding.name}"
                    val slot = checkNotNull(expected.slot)
                    val type = checkNotNull(expected.type)
                    check(finding.coverage.isEmpty()) { "Unproved scalar storage: $path (${finding.coverage})" }
                    val actual = (finding.lookup as? Lookup.Found)?.property
                    val historical = target.historical[slot]
                    if (actual == null) {
                        check(finding.lookup == Lookup.Absent && finding.installed == PresenceState.ABSENT &&
                            finding.differences == absentFacets && finding.unresolved.isEmpty()) { "Unproved absence: $path" }
                        if (historical != null) {
                            val retainAbsent = if (verifyAbsent == null) {
                                historical.need == IntermediateScalarNeed.RETAIN && !historical.modeled
                            } else slot in verifyAbsent
                            if (retainAbsent) {
                                absentRetained += slot
                                continue
                            }
                            check(verifyAbsent == null && historical.need != IntermediateScalarNeed.CONSUME) {
                                "Missing required historical scalar: $path"
                            }
                        }
                        put(slot, Change(type, null, expected.mandatory == true))
                    } else {
                        check(verifyAbsent == null || slot !in verifyAbsent) { "Unexpected historical scalar: $path" }
                        val property = checkNotNull(schema.getClass(actual.owner)?.getProperty(actual.name))
                        val defaultValue = if (type == PropertyType.BOOLEAN) "false" else null
                        check(actual.min == null && actual.max == null && !property.isReadonly &&
                            property.regexp == null && property.defaultValue == defaultValue && property.linkedType == null &&
                            property.linkedClass == null) { "Unsupported stored scalar layout: $path" }
                        if (historical != null) {
                            val collate = property.collate.javaClass
                            check(collate == DefaultCollate::class.java ||
                                type == PropertyType.STRING && collate == CaseInsensitiveCollate::class.java
                            ) { "Unsupported historical scalar collation: $path" }
                        }
                        // For unbounded Float/Double, both endpoints are proved absent by the raw
                        // metadata above; the accepted limits comparator cannot parse their domain.
                        check(finding.unresolved.all { it in limitFacets } && finding.differences.all { it in flagFacets }) {
                            "Unsupported scalar change: $path (${finding.differences}, stored ${actual.owner}:${actual.type}, " +
                                "target ${slot.owner}:$type)"
                        }
                        if (finding.differences.isNotEmpty()) {
                            val required = expected.mandatory == true
                            // Intermediate plans attest an already-optional historical layout;
                            // they do not authorize a requirement change.
                            check(required || historical == null) { "Cannot weaken historical scalar requirement: $path" }
                            put(slot, Change(type, actual, required))
                        }
                    }
                }
            }
            return Comparison(changes, absentRetained, retained)
        }

        private fun DatabaseSessionEmbedded.checkMigrationView() {
            check(!isClosed && isActiveOnCurrentThread) { "Inactive scalar migration session" }
            val tx = activeTransaction
            check(tx.isActive && effectiveReadAtomicOperation === tx.atomicOperation && hooks.isEmpty()) {
                "Scalar migration requires a single unfiltered transaction view"
            }
        }

        private fun DatabaseSessionEmbedded.checkCleanView() {
            checkMigrationView()
            val tx = activeTransaction
            check(txSchemaState == null && tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty()) {
                "Scalar migration comparison requires a clean stored view"
            }
        }

        private inline fun <T : Any> visitAffectedRows(
            session: DatabaseSessionEmbedded,
            target: Map<String, ExpectedStoredScalarClass>,
            fields: Map<MigrationSlot, T>,
            byExtent: Map<String, Map<MigrationSlot, T>> = emptyMap(),
            visit: (EntityImpl, Map<MigrationSlot, T>) -> Unit,
        ) {
            val schema = session.schema
            for ((name, cls) in target) {
                val relevant = buildMap {
                    byExtent[name]?.let { putAll(it) }
                    for (lookup in cls.lookups.values) {
                        val slot = checkNotNull(lookup.slot)
                        fields[slot]?.let { put(slot, it) }
                    }
                }
                if (relevant.isEmpty()) continue
                val actual = checkNotNull(schema.getClass(name)) { "Missing scalar class: $name" }
                val collections = actual.collectionIds
                check(actual.isAbstract || collections.any { it != SchemaShared.ABSTRACT_COLLECTION_ID }) {
                    "Missing collections for scalar class $name"
                }
                for (id in collections) {
                    if (id == SchemaShared.ABSTRACT_COLLECTION_ID) continue
                    check(schema.getClassByCollectionId(id)?.name == name) { "Unproved collection $id for $name" }
                    RecordIteratorCollection<EntityImpl>(session, id, true).use { rows ->
                        while (rows.hasNext()) {
                            val row = rows.next()
                            check(row.identity.collectionId == id && row.schemaClassName == name) {
                                "Unexpected record ${row.identity} in scalar class $name"
                            }
                            visit(row, relevant)
                        }
                    }
                }
            }
        }
    }
}
