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
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfigBuilder
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.XdEnumEntity.Companion.ENUM_CONST_NAME_FIELD
import kotlinx.dnq.XdEnumEntityType
import kotlinx.dnq.XdModel
import kotlinx.dnq.migration.HistoricalScriptEngine.Companion.rawValue
import kotlinx.dnq.singleton.XdSingletonEntityType
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Adapter entry; does not open a target or return a capability usable by a subsequent import. */
fun preflightFreshImport(source: FreshImportSource, options: FreshImportOptions): ImportPreflightReport =
    StaticStoreContainer.withStartupCustody {
        FreshDiskImport(source, ScalarMigrationScripts(emptyList()), options, XdModel.captureMigrationDeclarations()).preflight()
    }

/** Adapter entry; DNQ alone creates, populates and initializes the absent target. Does not start DNQ. */
fun importFreshDisk(
    source: FreshImportSource,
    target: FreshDiskTarget,
    scripts: List<Migration>,
    options: FreshImportOptions,
): FreshImportReport = importFreshDisk(source, target, scripts, options) { _, _ -> }

internal enum class FreshImportBoundary { SCHEMA_COMMITTED, BASELINE_PREPARED, BASELINE_COMMITTED }

internal fun importFreshDisk(
    source: FreshImportSource,
    target: FreshDiskTarget,
    scripts: List<Migration>,
    options: FreshImportOptions,
    observe: (FreshImportBoundary, DiskMigrationTarget) -> Unit,
): FreshImportReport = StaticStoreContainer.withStartupCustody {
    check(!java.lang.Boolean.getBoolean("dnq.skipSchemaApplication")) { "XD-1293: cannot bypass DISK import readiness" }
    FreshDiskImport(source, ScalarMigrationScripts(scripts), options, XdModel.captureMigrationDeclarations())
        .run(target, observe = observe)
}

internal class FreshDiskImport(
    private val source: FreshImportSource,
    private val scripts: ScalarMigrationScripts,
    private val options: FreshImportOptions,
    capture: CompleteDeclarationCapture,
) {
    private val schema = MigrationSchemaPlan(capture, scripts.retainedIntermediates(), options.autoIndexSimpleProperties)
    private val sourceIdentity = source.identity
    private val types = capture.declarations.types
    private val unknown = sourceIdentity.typeIds.keys - types.keys
    private val selected = sourceIdentity.typeIds.keys - unknown
    private val identity = planImportedIdentity(sourceIdentity, types.keys)
    private val layout = FreshImportSchema(schema, identity)
    private val scalars = ImportScalarWriter(schema, options)
    private val relationships = ImportLinkWriter(schema, options)
    private val uniqueness = ImportLookupUniqueness()
    private val warnings = ImportFindings()
    private val durations = linkedMapOf<String, Duration>()
    private val counts = mutableMapOf<String, Long>()
    private var rows = 0L
    private var vertexBatches = 0L
    private var edges = 0L
    private var edgeBatches = 0L
    private var baselineCommitted = false
    private var comparison = ImportCheckStatus.SKIPPED
    private var reciprocity = ImportCheckStatus.SKIPPED
    private var phase = "create"

    fun preflight(): ImportPreflightReport {
        val blockers = ImportFindings()
        val warnings = ImportFindings()
        var scanned = 0L
        for (type in unknown) (if (options.skipObsoleteData) warnings else blockers).add("unmapped type", type)
        source.visitRows(selected, options.entitiesPerTransaction, inspectLinks = true) { batch ->
            for (row in batch) {
                scanned++
                try {
                    checkRowId(row)
                } catch (_: IllegalArgumentException) {
                    blockers.add("invalid source identity", row.id.type, row.id)
                    continue
                } catch (_: IllegalStateException) {
                    blockers.add("invalid source identity", row.id.type, row.id)
                    continue
                }
                val conflict = row.invalidMappedField
                if (conflict != null) blockers.add("property mapping collision", conflict, row.id)
                else scalars.inspect(row, blockers, warnings)
                relationships.inspect(row, blockers, warnings)
            }
        }
        return ImportPreflightReport(blockers.snapshot(), warnings.snapshot(), scanned)
    }

    fun run(
        request: FreshDiskTarget,
        configure: YouTrackDBConfigBuilder.() -> Unit = {},
        observe: (FreshImportBoundary, DiskMigrationTarget) -> Unit,
    ): FreshImportReport {
        val preflight = if (options.preflight) during("preflight", ::preflight) else null
        if (preflight != null && preflight.blockers.isNotEmpty()) throw ImportPreflightRejected(preflight)
        require(options.skipObsoleteData || unknown.isEmpty()) { "Unmapped source types: $unknown" }
        for (type in unknown) warnings.add("unmapped type", type)
        phase = "create"
        try {
            return withFreshDiskImportTarget(request, configure) { target ->
                during("schema") {
                    target.inTransaction { it.createFreshSchema(schema, types.values, layout) }
                    observe(FreshImportBoundary.SCHEMA_COMMITTED, target)
                }
                during("binding") { target.readTransaction(layout::bind) }
                during("vertices") { copyVertices(target) }
                val links = during("links") {
                    relationships.copy(target, source, selected, warnings) { edges, batches ->
                        this.edges = edges
                        edgeBatches = batches
                    }
                }
                check(links.rows == rows) { "Source link pass covered ${links.rows} rows, expected $rows" }
                val compare = options.validateDataAfterMigration
                val verify = options.verifyReciprocalLinks
                if (compare) during(if (verify) "comparison and reciprocity" else "comparison") {
                    try {
                        compareVertices(target)
                        relationships.compare(target, source, selected, verifyReciprocal = verify)
                        comparison = ImportCheckStatus.PASSED
                        if (verify) reciprocity = ImportCheckStatus.PASSED
                    } catch (failure: ImportReciprocityFailure) {
                        reciprocity = ImportCheckStatus.FAILED
                        throw failure
                    } catch (failure: Exception) {
                        comparison = ImportCheckStatus.FAILED
                        throw failure
                    }
                } else if (verify) during("reciprocity") {
                    try {
                        relationships.verifyReciprocal(target)
                        reciprocity = ImportCheckStatus.PASSED
                    } catch (failure: Exception) {
                        reciprocity = ImportCheckStatus.FAILED
                        throw failure
                    }
                }
                during("restore constraints") { target.inTransaction(layout::finalize) }
                during("application indexes") { target.buildFreshIndexes(schema) }
                during("baseline") {
                    target.inTransaction({ session ->
                        layout.confirmFinalLayout(session)
                        session.confirmFreshApplicationIndexes(schema)
                        scripts.initializeNewDatabase(session)
                        observe(FreshImportBoundary.BASELINE_PREPARED, target)
                    }) { baselineCommitted = true }
                    observe(FreshImportBoundary.BASELINE_COMMITTED, target)
                }
                phase = "release"
                FreshImportReport(rows, links.edges, vertexBatches, links.batches, comparison, reciprocity,
                    preflight, warnings.snapshot(), durations.toMap(), baselineCommitted)
            }
        } catch (failure: Exception) {
            throw FreshImportFailed(phase, rows, vertexBatches, edges, edgeBatches, comparison, reciprocity,
                baselineCommitted, request, failure)
        }
    }

    private fun copyVertices(target: DiskMigrationTarget) {
        source.visitRows(selected, options.entitiesPerTransaction, inspectLinks = false) { batch ->
            check(batch.isNotEmpty() && batch.size <= options.entitiesPerTransaction) { "Invalid source row batch size" }
            target.inTransaction({ session ->
                batch.map { row ->
                    checkRowId(row)
                    check(row.invalidMappedField == null) { "Property mapping collision at ${row.id}" }
                    val vertex = session.newVertex(row.id.type) as VertexEntityImpl
                    vertex.setProperty(LOCAL_ID, row.id.localId, PropertyType.LONG)
                    scalars.write(session, vertex, row, warnings)
                    uniqueness.admit(row.id, vertex)
                    vertex
                }
            }) { vertices ->
                ++vertexBatches
                rows += batch.size
                val committed = vertices.mapIndexed { i, vertex ->
                    val id = batch[i].id
                    if (options.validateDataAfterMigration) counts.merge(id.type, 1, Long::plus)
                    val rid = vertex.identity
                    check(rid.isPersistent) { "Uncommitted target identity for $id" }
                    ImportRecord(id, RecordId(rid.collectionId, rid.collectionPosition))
                }
                source.recordCommitted(batch, committed)
            }
        }
    }

    private fun compareVertices(target: DiskMigrationTarget) {
        var compared = 0L
        source.visitRows(selected, options.entitiesPerTransaction, inspectLinks = false) { batch ->
            target.readTransaction { session ->
                for (row in batch) {
                    val reference = source.reference(row.id) as ImportRecord
                    val vertex = session.activeTransaction.loadVertex(reference.rid) as VertexEntityImpl
                    check(reference.id == row.id && vertex.schemaClassName == row.id.type && vertex.rawValue(LOCAL_ID) == row.id.localId) {
                        "Imported identity differs for ${row.id}"
                    }
                    scalars.compare(session, vertex, row)
                    compared++
                }
            }
        }
        check(compared == rows) { "Source comparison covered $compared rows, expected $rows" }
        target.readTransaction { session ->
            for (name in types.keys) check(session.countClass(name, false) == (counts[name] ?: 0L)) {
                "Imported count differs for $name"
            }
            verifyImportedCounters(session, identity)
        }
    }

    private fun checkRowId(row: ImportRow) {
        val (name, typeId, localId) = row.id
        val type = types[name]
        require(name in selected && type != null && !type.isAbstract && type.registrationCategory == NATURAL) {
            "Source record has no concrete destination: ${row.id}"
        }
        identity.requireImportedId(name, typeId, localId)
    }

    private fun <T> during(name: String, work: () -> T): T {
        phase = name
        val start = TimeSource.Monotonic.markNow()
        return work().also { durations[name] = start.elapsedNow() }
    }

    /** Ordinary initializers use polymorphic firstOrNull. Refuse candidates they could confuse. */
    private inner class ImportLookupUniqueness {
        private val singletons = hashSetOf<String>()
        private val enums = hashMapOf<String, MutableSet<Any>>()
        private val collation = CaseInsensitiveCollate()
        private val scopes = buildMap<String, List<Pair<String, Boolean>>> {
            val special = XdModel.hierarchy.mapNotNull { (name, node) ->
                when (node.entityType) {
                    is XdEnumEntityType<*> -> name to true
                    is XdSingletonEntityType<*> -> name to false
                    else -> null
                }
            }.toMap()
            if (special.isNotEmpty()) for ((name, type) in types) {
                val scopes = (type.ancestors + name).mapNotNull { root -> special[root]?.let { root to it } }
                if (scopes.isNotEmpty()) put(name, scopes)
            }
        }

        fun admit(id: ImportId, vertex: VertexEntityImpl) {
            val scopes = scopes[id.type] ?: return
            for ((owner, isEnum) in scopes) {
                val unique = if (!isEnum) singletons.add(owner) else {
                    val name = checkNotNull(vertex.rawValue(ENUM_CONST_NAME_FIELD) as? String) { "Missing enum name at $id" }
                    enums.getOrPut(owner) { hashSetOf() }.add(checkNotNull(collation.transform(name)))
                }
                check(unique) { "Ambiguous ${if (isEnum) "enum name" else "singleton"} in $owner at $id" }
            }
        }
    }
}
