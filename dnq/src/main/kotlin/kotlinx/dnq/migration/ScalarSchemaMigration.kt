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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.IGNORED_SUFFIXES
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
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
import kotlinx.dnq.util.RelationshipFootprint

/**
 * Borrowed-transaction primitives for an initialized, exclusively held DNQ database. The runner
 * proves origin/history, unfiltered and safely decodable access, and excludes independent schema
 * or data writers from preflight through postcommit cleanup. Scripts have no native schema access.
 * Only scalar declarations and requirement flags are changed here; values and indexes are not dropped.
 */
internal class ScalarSchemaMigration private constructor(
    private val original: Comparison,
    val writableFields: Map<String, Set<String>>,
) {
    private data class HistoricalSlot(val type: PropertyType, val need: IntermediateScalarNeed, val modeled: Boolean)
    private data class StorageTarget(
        val classes: Map<String, ExpectedStoredScalarClass>,
        val historical: Map<MigrationSlot, HistoricalSlot>,
        val generated: GeneratedStoragePlan? = null,
    )

    private data class Change(
        val type: PropertyType, val original: Property?, val required: Boolean,
        val nonPrimitive: NativeNonPrimitiveScalarTarget.Layout? = null,
    ) {
        val relaxesRequirement: Boolean get() = original != null && !required
    }
    private data class Comparison(
        val changes: Map<MigrationSlot, Change>,
        val obsolete: Map<MigrationSlot, PropertyType>,
        val generated: List<GeneratedStorageSlot>,
        val retainedEdges: Set<String>,
        val protectedEdges: Set<String>,
    )

    val retainedEdges get() = original.retainedEdges
    val retiringEdges get() = if (original.protectedEdges.isEmpty()) retainedEdges else retainedEdges - original.protectedEdges

    val needsPreparation: Boolean get() = original.generated.isNotEmpty() || original.changes.values.any { it.original == null }
    val needsRelaxation: Boolean get() = original.changes.values.any { it.relaxesRequirement }
    private val tightening = buildMap {
        for ((slot, change) in original.changes) if (change.required) put(slot, change.type)
    }
    val needsFinalization: Boolean get() = tightening.isNotEmpty()
    val needsCleanup: Boolean get() = original.obsolete.isNotEmpty()

    /** Create new fields as optional before scripts, then tighten them in the same transaction. */
    fun prepare(session: DatabaseSessionEmbedded) {
        if (!needsPreparation) return
        session.checkMigrationView()
        for ((slot, change) in original.changes) {
            if (change.original != null) continue
            val owner = checkNotNull(session.schema.getClass(slot.owner)) { "Missing scalar owner ${slot.owner}" }
            // Declaration absence does not prove that records lack this name. Use native checked DDL.
            createScalar(owner, slot.name, change.type, change.nonPrimitive, required = false)
        }
        for (slot in original.generated) slot.prepare(session)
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

    /** Run after scripts, in their transaction. DNQ checks modified values, not backfill coverage. */
    fun finalizeSchema(session: DatabaseSessionEmbedded) {
        if (!needsFinalization) return
        session.checkMigrationView()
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

    /** Drop only declarations whose surviving index dependencies were excluded during preflight. */
    fun cleanup(session: DatabaseSessionEmbedded) {
        if (!needsCleanup) return
        check(!session.isClosed && session.isActiveOnCurrentThread && session.activeTransactionOrNull == null &&
            session.hooks.isEmpty()) { "Obsolete scalar cleanup requires an unfiltered session outside a transaction" }
        for ((slot, type) in original.obsolete) {
            val property = changedProperty(session, slot, type)
            check(property.retirable() && !property.isMandatory && !property.isNotNull) {
                "Changed obsolete scalar ${slot.owner}.${slot.name}"
            }
        }
        // Drop payload companions first, so an interrupted cleanup still identifies their owner.
        for (slot in original.obsolete.keys) if (slot.name.generatedPayloadOwner() != null) {
            session.schema.getClass(slot.owner).dropProperty(slot.name)
        }
        for (slot in original.obsolete.keys) if (slot.name.generatedPayloadOwner() == null) {
            session.schema.getClass(slot.owner).dropProperty(slot.name)
        }
    }

    companion object {
        /**
         * A fresh, already-created class roster has no installed scalar declarations to compare.
         * Create each physical owner slot exactly once, including its final requirement flags.
         */
        fun prepareFresh(session: DatabaseSessionEmbedded, classes: Map<String, ExpectedStoredScalarClass>) {
            session.checkMigrationView()
            val slots = linkedSetOf<MigrationSlot>()
            for ((context, cls) in classes) for ((name, lookup) in cls.lookups) {
                val slot = checkNotNull(lookup.slot)
                check(slot.name == name && slot.owner in classes) {
                    "Invalid physical scalar owner: $context.$name ($slot)"
                }
                if (!slots.add(slot)) continue
                val type = checkNotNull(lookup.type)
                val declaration = checkNotNull(lookup.selected?.limits?.declaration)
                val owner = checkNotNull(session.schema.getClass(slot.owner)) { "Missing scalar owner ${slot.owner}" }
                createScalar(owner, slot.name, type, NativeNonPrimitiveScalarTarget.from(declaration),
                    required = lookup.mandatory == true)
            }
        }

        private fun createScalar(
            owner: SchemaClass, name: String, type: PropertyType,
            nonPrimitive: NativeNonPrimitiveScalarTarget.Layout?, required: Boolean,
        ) {
            val property = if (nonPrimitive != null) NativeNonPrimitiveScalarTarget.prepare(owner, name, nonPrimitive)
                else owner.createProperty(name, type).also {
                    if (type == PropertyType.STRING) it.setCollate(CaseInsensitiveCollate.NAME)
                    if (type == PropertyType.BOOLEAN) it.setDefaultValue("false")
                }
            if (required) {
                property.setMandatory(true)
                property.setNotNull(true)
            }
        }

        /** CREATE_ONLY callers use the same declaration gate before opening any storage. */
        fun validateTarget(
            target: Map<String, ExpectedStoredScalarClass>,
            historical: List<IntermediateScalarPlan>,
        ) {
            validateClasses(target)
            projectHistorical(target, historical)
        }

        /**
         * Reject changes to an existing class before adding vertices. New classes are not
         * evidence of an existing parent, a scalar declaration or a committed script input.
         * Full binding follows the commit, when the engine exposes the new hierarchy.
         */
        fun checkClassExtension(
            target: MigrationSchemaPlan,
            session: DatabaseSessionEmbedded,
            historical: List<IntermediateScalarPlan>,
            cleanup: MigrationCleanupPolicy,
            obsoleteIndexes: Set<String>,
            additions: Set<String>,
            obsoleteTypes: Set<String> = emptySet(),
        ): Set<String> {
            val relationships = target.relationships.footprint
            val desired = projectHistorical(target.scalars, historical).copy(generated = target.generated)
            for ((slot, field) in desired.historical) {
                check(slot.owner !in additions || field.need != IntermediateScalarNeed.CONSUME) {
                    "Missing required historical scalar: ${slot.owner}.${slot.name}"
                }
            }
            return compare(session, desired.copy(classes = desired.classes - additions), relationships,
                relationships, cleanup, allowCleanup = true, ignoredIndexes = obsoleteIndexes, obsoleteTypes).retainedEdges
        }

        /** Compare against a clean installed snapshot before schema, scripts or history can write. */
        fun preflight(
            target: MigrationSchemaPlan,
            session: DatabaseSessionEmbedded,
            historical: List<IntermediateScalarPlan> = emptyList(),
            relationship: RelationshipFootprint? = target.relationships.footprint,
            storedRelationship: RelationshipFootprint? = relationship,
            cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
            allowCleanup: Boolean = false,
            ignoredIndexes: Set<String> = emptySet(),
            obsoleteTypes: Set<String> = emptySet(),
        ): ScalarSchemaMigration {
            session.checkCleanView()
            val desired = projectHistorical(target.scalars, historical).copy(generated = target.generated)
            val original = compare(session, desired, relationship, storedRelationship, cleanup, allowCleanup, ignoredIndexes, obsoleteTypes)
            val schema = session.schema
            val writable = buildMap {
                for ((name, cls) in desired.classes) {
                    if (schema.getClass(name).isAbstract) continue
                    put(name, cls.lookups.entries.mapNotNullTo(linkedSetOf()) { (key, lookup) ->
                        val declaration = lookup.selected?.limits?.declaration
                        val history = desired.historical[checkNotNull(lookup.slot)]
                        // Scripts transform stored values, not live entities. Kotlin validators may
                        // depend on other fields that later scripts have not yet populated.
                        key.takeIf { lookup.type in scalarTypes && declaration?.kind == ModelPropertyType.PRIMITIVE &&
                            declaration.customType == null && (history == null || history.need == IntermediateScalarNeed.PRODUCE) }
                    })
                }
            }
            return ScalarSchemaMigration(original, writable)
        }

        private const val HISTORY_CLASS = "DnqMigrationHistory"
        private val nativeName = Regex("[A-Za-z][A-Za-z0-9_]*")
        private val storedFieldName = Regex("[A-Za-z_][A-Za-z0-9_]*")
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

        private fun validateClasses(target: Map<String, ExpectedStoredScalarClass>) {
            val names = hashSetOf<String>()
            val layoutBySlot = hashMapOf<MigrationSlot, Triple<PropertyType, NativeNonPrimitiveScalarTarget.Layout?, Boolean>>()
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
                    val declaration = checkNotNull(expected.selected?.limits?.declaration) { "Unproved scalar declaration: $path" }
                    val special = NativeNonPrimitiveScalarTarget.from(declaration)
                    val logicalType = declaration.primitiveTypeName?.lowercase()
                    val supported = if (special != null) type == special.type else
                        declaration.kind == ModelPropertyType.PRIMITIVE &&
                            declaration.parameters.isNullOrEmpty() &&
                            logicalType != null && scalarTypes[type]?.logicalNames?.contains(logicalType) == true &&
                            declaration.customType == null
                    // Constraints (including conditional requirements) execute in DNQ, not native DDL.
                    check(supported && expected.gaps.isEmpty() &&
                        required == expected.notNull && scalarNames.add(name.lowercase()) && allowedScalarName(name)
                    ) { "Unsupported or unproved scalar declaration: $path (${expected.gaps})" }
                    val layout = Triple(type, special, required)
                    val existing = layoutBySlot.putIfAbsent(slot, layout)
                    check(existing == null || existing == layout) { "Conflicting physical scalar layout for $slot" }
                }
            }
        }

        private fun allowedScalarName(name: String): Boolean =
            storedFieldName.matches(name) && !name.equals(LOCAL_ID, true) && !name.isAggregationRoleName() &&
                !name.startsWith("out_", true) && !name.startsWith("in_", true) &&
                IGNORED_SUFFIXES.none { name.endsWith(it, true) }

        /**
         * Supply an optional storage shape for historical-only slots. An exact modeled match keeps
         * its target shape, including final requirements; the historical entry still controls access.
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
                // A shipped producer/consumer pair can outlive an entirely removed class.
                // Completed scripts need no storage, but a pending script still needs its exact owner.
                if (owner !in target && need == IntermediateScalarNeed.RETAIN) continue
                val cls = checkNotNull(target[owner]) { "Unknown historical scalar owner: $owner" }
                val slot = MigrationSlot(owner, name)
                check(allowedScalarName(name) && HistoricalScriptEngine.isApplicationName(name) && slot !in slots) {
                    "Invalid or duplicate historical scalar: $slot"
                }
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
                        (prior == null || prior.slot == slot && prior.type == historicalLookup.type)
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
            cleanup: MigrationCleanupPolicy,
            allowCleanup: Boolean,
            ignoredIndexes: Set<String>,
            obsoleteTypes: Set<String>,
        ): Comparison {
            val schema = session.schema
            val generated = target.generated
            val stored = session.youTrackDbStoredScalarSchema(target.classes.mapValues { (type, cls) ->
                val helpers = generated?.effective?.get(type).orEmpty()
                if (helpers.isEmpty()) cls.lookups.keys else cls.lookups.keys + helpers.keys
            })
            val vertices = if (obsoleteTypes.isEmpty()) target.classes.keys else target.classes.keys + obsoleteTypes
            val retained = RetainedRelationshipSchema.discover(
                session, stored, vertices, relationship, storedRelationship, ignoredIndexes, cleanup,
            )
            if (obsoleteTypes.isNotEmpty()) for (label in retained.protectedEdges) {
                val edge = schema.getClass(label)
                check(edge.declaredProperties.none { it.linkedClass?.name in obsoleteTypes }) {
                    "Cannot remove an endpoint of client relationship $label"
                }
            }
            val application = stored.classes.filterNot { cls ->
                cls.name in youTrackDbEngineSchemaClasses || storedRelationship?.edgeLabels?.contains(cls.name) == true ||
                    cls.name in retained.edges ||
                    cls.name == HISTORY_CLASS &&
                    schema.getClass(cls.name).let { !it.isVertexType && !it.isEdgeType }
            }
            val appNames = application.mapTo(hashSetOf()) { it.name }
            check(appNames.size == application.size && appNames == vertices) {
                "Unsupported class roster: missing ${vertices - appNames}, extra ${appNames - vertices}"
            }
            val addGenerated = generated?.missing(session, stored, target.classes.keys).orEmpty()
            val obsolete = linkedMapOf<MigrationSlot, Property>()
            val generatedFamilies = hashMapOf<MigrationSlot, Set<MigrationSlot>>()
            val client = hashSetOf<MigrationSlot>()
            for (cls in application) {
                if (cls.name in obsoleteTypes) continue
                val desired = target.classes.getValue(cls.name)
                // DNQ installs each vertex over V before adding its modeled parent.
                // Kotlin-abstract DNQ types can still have a concrete native vertex class.
                check(cls.parents == listOf(SchemaClass.VERTEX_CLASS_NAME) + desired.parents &&
                    cls.ancestors.toSet() == desired.ancestors.toSet() + SchemaClass.VERTEX_CLASS_NAME &&
                    (!cls.abstract || desired.abstract)) {
                    "Unsupported class shape: ${cls.name}, stored parents ${cls.parents}, requested parents ${desired.parents}"
                }
                val relationshipFields = storedRelationship?.vertexFields?.get(cls.name).orEmpty()
                val retainedFields = retained.vertexFields[cls.name].orEmpty()
                val helpers = generated?.effective?.get(cls.name).orEmpty()
                for ((name, lookup) in cls.effective) {
                    if (name == LOCAL_ID || name in desired.lookups || name in relationshipFields ||
                        name in retainedFields || name in helpers || lookup == Lookup.Absent) continue
                    val actual = (lookup as? Lookup.Found)?.property
                    val unsupported = "Unsupported stored fields on ${cls.name}: $name"
                    check(actual != null && actual.owner in appNames && actual.name == name) { unsupported }
                    val slot = MigrationSlot(actual.owner, actual.name)
                    if (slot in client || slot in obsolete) continue
                    val reserved = name.isAggregationRoleName() || name.generatedPayloadOwner() != null
                    if (!reserved && cleanup.isClientProperty(slot.owner, slot.name)) {
                        client += slot
                        continue
                    }
                    val owner = schema.getClass(slot.owner)
                    val property = owner.getProperty(slot.name)
                    check(!owner.isStrictMode && property != null && property.retirable()) { unsupported }
                    val family = generatedFamilies[slot] ?: generatedFamily(owner, slot.name, property).also { members ->
                        if (members != null) for (member in members) generatedFamilies[member] = members
                    }
                    check(family != null || allowedScalarName(name)) { unsupported }
                    if (reserved && family != null) {
                        check(family.none { member -> generated?.effective?.get(member.owner)?.containsKey(member.name) == true }) {
                            "Incompatible generated family at $slot"
                        }
                    }
                    if (family != null && family.any { cleanup.isClientProperty(it.owner, it.name) }) {
                        client.addAll(family)
                        continue
                    }
                    // Protect target and historical slots even where the installed declaration is hidden by a shadow.
                    val contexts = sequenceOf(owner) + owner.allSubclasses.asSequence()
                    check(contexts.none { context ->
                        target.classes[context.name]?.lookups?.keys.orEmpty().any { it.equals(slot.name, ignoreCase = true) } ||
                            generated?.effective?.get(context.name)?.keys.orEmpty().any { it.equals(slot.name, true) } ||
                            context.getProperty(slot.name)?.ownerClass?.name != slot.owner ||
                            context.declaredProperties.any {
                                it.name.equals(slot.name, ignoreCase = true) && (context.name != slot.owner || it.name != slot.name)
                            }
                    }) { unsupported }
                    check(allowCleanup || !actual.mandatory && !actual.notNull) {
                        "Obsolete scalar $slot has active requirements; run a migration to relax it"
                    }
                    obsolete[slot] = actual
                }
            }

            // Native schema does not install Kotlin constraints. Compare only physical limits,
            // while retaining captured declarations and all installed-layout safety checks below.
            val physical = if (target.classes.values.none { cls -> cls.lookups.values.any { lookup ->
                lookup.selected?.limits?.declaration?.constraints?.isNotEmpty() == true ||
                    lookup.candidates.any { it.limits.declaration.constraints.isNotEmpty() }
            } }) target.classes else target.classes.mapValues { (_, cls) ->
                cls.copy(lookups = cls.lookups.mapValues { (_, lookup) ->
                    fun storageRegistration(registration: ScalarRegistration): ScalarRegistration {
                        val declaration = registration.limits.declaration
                        return if (declaration.constraints.isEmpty()) registration else registration.copy(
                            limits = declaration.copy(constraints = emptyList()).expectedYouTrackDbScalarLimits())
                    }
                    lookup.copy(selected = lookup.selected?.let(::storageRegistration),
                        candidates = lookup.candidates.map(::storageRegistration))
                })
            }
            val report = compareYouTrackDbStoredScalars(physical, stored)
            check(report.classGaps.isEmpty() && report.expectedSlotConflicts.isEmpty() && report.collapsedSlots.isEmpty()) {
                "Unproved scalar schema: classes ${report.classGaps}, conflicting slots ${report.expectedSlotConflicts.keys}, " +
                    "collapsed slots ${report.collapsedSlots.keys}"
            }
            val changes = buildMap {
                for ((slot, extra) in obsolete) {
                    if (extra.mandatory || extra.notNull) put(slot, Change(extra.type, extra, required = false))
                }
                for (finding in report.findings) {
                    val expected = finding.expected
                    val path = "${finding.context}.${finding.name}"
                    val slot = checkNotNull(expected.slot)
                    val type = checkNotNull(expected.type)
                    check(finding.coverage.isEmpty()) { "Unproved scalar storage: $path (${finding.coverage})" }
                    val actual = (finding.lookup as? Lookup.Found)?.property
                    val historical = target.historical[slot]
                    val special = NativeNonPrimitiveScalarTarget.from(checkNotNull(expected.selected).limits.declaration)
                    if (actual == null) {
                        check(finding.lookup == Lookup.Absent && finding.installed == PresenceState.ABSENT &&
                            finding.differences == absentFacets && finding.unresolved.isEmpty()) { "Unproved absence: $path" }
                        if (historical != null) {
                            if (historical.need == IntermediateScalarNeed.RETAIN && !historical.modeled) continue
                            check(historical.need != IntermediateScalarNeed.CONSUME) {
                                "Missing required historical scalar: $path"
                            }
                        }
                        put(slot, Change(type, null, expected.mandatory == true, special))
                    } else {
                        val property = checkNotNull(schema.getClass(actual.owner)?.getProperty(actual.name))
                        val defaultValue = if (type == PropertyType.BOOLEAN) "false" else null
                        val compatible = if (special != null) NativeNonPrimitiveScalarTarget.matches(property, special) else
                            actual.min == null && actual.max == null && !property.isReadonly &&
                                property.regexp == null && property.defaultValue == defaultValue && property.linkedType == null &&
                                property.linkedClass == null
                        check(compatible) { "Unsupported stored scalar layout: $path" }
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
            val remove = if (allowCleanup && cleanup.removeObsoleteScalarDeclarations) {
                val candidates = obsolete.mapValuesTo(linkedMapOf()) { it.value.type }
                if (cleanup.purgeObsoleteData) for ((slot, field) in target.historical) {
                    if (!field.modeled && !cleanup.isClientProperty(slot.owner, slot.name) &&
                        (slot in changes || schema.getClass(slot.owner)?.getProperty(slot.name) != null)) {
                        candidates[slot] = field.type
                    }
                }
                if (candidates.isNotEmpty()) excludeIndexedDeclarations(session, candidates, ignoredIndexes)
                for ((_, family) in generatedFamilies) {
                    if (family.any { it !in candidates }) candidates.keys.removeAll(family)
                }
                candidates
            } else emptyMap()
            return Comparison(changes, remove, addGenerated, retained.edges, retained.protectedEdges)
        }

        /** Reserved names prove no ownership by themselves. Bind the actual payload/role family. */
        private fun generatedFamily(owner: SchemaClass, name: String, property: SchemaProperty): Set<MigrationSlot>? {
            fun checked(name: String, type: PropertyType, found: SchemaProperty): MigrationSlot {
                val slot = GeneratedStorageSlot(owner.name, name, type)
                check(slot.matches(found)) { "Incompatible retired generated field ${owner.name}.$name" }
                return slot.key
            }
            // Declaration drops are nontransactional. Only the surviving declarations are
            // relevant to retirement; active generated families are checked separately.
            if (name.isAggregationRoleName()) {
                check(name in aggregationRoleNames) { "Aliased aggregation role ${owner.name}.$name" }
                return aggregationRoleNames.mapNotNullTo(linkedSetOf()) { role ->
                    owner.getProperty(role)?.let { checked(role, PropertyType.STRING, it) }
                }
            }
            val decoded = name.generatedPayloadOwner()
            val payload = decoded ?: name.takeIf { property.type == PropertyType.LINK } ?: return null
            val size = blobSizeProperty(payload)
            val hash = blobHashProperty(payload)
            check(decoded == null || name == size || name == hash) { "Aliased payload companion ${owner.name}.$name" }
            val sizeField = owner.getProperty(size)
            val hashField = owner.getProperty(hash)
            if (decoded == null && sizeField == null && hashField == null) return null
            val value = owner.getProperty(payload)
            check(value != null && value.name == payload && value.ownerClass.name == owner.name &&
                value.type == PropertyType.LINK && NativeNonPrimitiveScalarTarget.matchesRetired(value)) {
                "Unproved payload companion ${owner.name}.$name"
            }
            return buildSet {
                add(MigrationSlot(owner.name, payload))
                sizeField?.let { add(checked(size, PropertyType.LONG, it)) }
                hashField?.let { add(checked(hash, PropertyType.INTEGER, it)) }
            }
        }

        private fun excludeIndexedDeclarations(
            session: DatabaseSessionEmbedded,
            remove: MutableMap<MigrationSlot, PropertyType>,
            obsoleteIndexes: Set<String>,
        ) {
            val schema = session.schema
            // An index on a subclass can depend on a declaration on its parent. Keep the
            // declaration whenever its backing survives; no rows or index entries are needed.
            for (index in session.sharedContext.indexManager.getIndexes(session)) {
                if (index.name in obsoleteIndexes) continue
                val definition = index.definition ?: continue
                val owner = definition.className ?: continue
                val context = schema.getClass(owner) ?: continue
                // The native property list is undecorated; a key spec can include COLLATE or BY VALUE.
                for (field in definition.properties) {
                    val property = context.getProperty(field) ?: continue
                    remove.remove(MigrationSlot(property.ownerClass.name, property.name))
                }
                if (remove.isEmpty()) break
            }
        }

        private fun SchemaProperty.retirable(): Boolean =
            NativeNonPrimitiveScalarTarget.matchesRetired(this) ||
            type in scalarTypes && min == null && max == null && !isReadonly && regexp == null &&
                linkedType == null && linkedClass == null && defaultValue == (if (type == PropertyType.BOOLEAN) "false" else null) &&
                (collate.javaClass == DefaultCollate::class.java ||
                    type == PropertyType.STRING && collate.javaClass == CaseInsensitiveCollate::class.java)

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
    }
}
