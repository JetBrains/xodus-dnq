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

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import kotlinx.dnq.singleton.SINGLETON_INIT_PENDING
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import java.io.InputStream
import java.nio.file.Path
import kotlin.time.Duration

/** An absent embedded DISK database. Keep exclusive custody through import and subsequent startup. */
class FreshDiskTarget(
    val directory: Path,
    val databaseName: String,
    val user: String,
    val password: String,
    val assurances: DiskStartupAssurances,
)

/** Low-level adapter options shared by DNQ and the optional source module. */
data class FreshImportOptions(
    val preflight: Boolean = false,
    val skipObsoleteData: Boolean = false,
    val validateDataAfterMigration: Boolean = true,
    val verifyReciprocalLinks: Boolean = false,
    val entitiesPerTransaction: Int = 100,
    val autoIndexSimpleProperties: Boolean = YTDBDatabaseParams.defaultAutoIndexSimpleProperties,
    /** Null follows validateDataAfterMigration, including when copying options with different settings. */
    val validateBlobs: Boolean? = null,
    /** Explicitly accept incomplete optional payloads on a qualifying source stream open failure. */
    val allowSourceBlobOpenFailure: Boolean = false,
) {
    init { require(entitiesPerTransaction > 0) { "Import batch size must be positive" } }
}

data class ImportFinding(val reason: String, val storedName: String, val count: Long, val exampleIds: List<ImportId>)
data class ImportPreflightReport(val blockers: List<ImportFinding>, val warnings: List<ImportFinding>, val rows: Long)
enum class ImportCheckStatus { SKIPPED, PASSED, INCOMPLETE, FAILED }

/** Select only the source data needed by one traversal; verification never reuses a copy-time stream. */
enum class ImportRowPass { PREFLIGHT, COPY, VERIFY_FIELDS, VERIFY_BLOBS, VERIFY_ALL }

/** A blocked inline preflight never creates a target. The report contains no source values. */
class ImportPreflightRejected(val report: ImportPreflightReport) :
    IllegalStateException("Xodus import preflight blocked (${report.blockers.sumOf { it.count }} findings)")

/** Already committed batches can remain in the private target. Never retry by adopting it. */
class FreshImportFailed internal constructor(
    val phase: String,
    val rowsCommitted: Long,
    val vertexBatches: Long,
    val edgesCommitted: Long,
    val edgeBatches: Long,
    val comparison: ImportCheckStatus,
    val reciprocalVerification: ImportCheckStatus,
    val baselineCommitted: Boolean,
    val blobComparison: ImportCheckStatus,
    val copiedProperties: Long,
    val copiedBlobs: Long,
    val skippedSourceBlobs: Long,
    val verifiedBlobs: Long,
    val skippedVerificationBlobs: Long,
    cause: Throwable,
) : IllegalStateException("Xodus import failed during $phase; " +
    "committed vertex batches: $vertexBatches ($rowsCommitted rows), edge batches: $edgeBatches ($edgesCommitted edges), " +
    "baseline confirmed: $baselineCommitted", cause) {
    /** Source adapters can replace foreign exceptions without losing durable progress or exposing store paths. */
    fun withSafeCause(cause: Throwable) = FreshImportFailed(
        phase, rowsCommitted, vertexBatches, edgesCommitted, edgeBatches, comparison, reciprocalVerification,
        baselineCommitted, blobComparison, copiedProperties, copiedBlobs, skippedSourceBlobs,
        verifiedBlobs, skippedVerificationBlobs, cause,
    )
}

data class FreshImportReport(
    val rows: Long,
    val edges: Long,
    val vertexBatches: Long,
    val edgeBatches: Long,
    val comparison: ImportCheckStatus,
    val reciprocalVerification: ImportCheckStatus,
    val preflight: ImportPreflightReport?,
    val omissions: List<ImportFinding>,
    val durations: Map<String, Duration>,
    val baselineCommitted: Boolean,
    val blobComparison: ImportCheckStatus,
    val copiedProperties: Long,
    val copiedBlobs: Long,
    val skippedSourceBlobs: Long,
    val verifiedBlobs: Long,
    val skippedVerificationBlobs: Long,
)

/** An ordinary property mapper cannot claim a generated field. */
fun isImportReservedPropertyName(name: String): Boolean =
    name.equals(SINGLETON_INIT_PENDING, ignoreCase = true) ||
    name.equals(PARENT_TO_CHILD_FIELD, ignoreCase = true) || name.equals(CHILD_TO_PARENT_FIELD, ignoreCase = true) ||
        YTDBVertexEntity.IGNORED_PROPERTY_NAMES.any { it.equals(name, ignoreCase = true) } ||
        YTDBVertexEntity.IGNORED_SUFFIXES.any { name.endsWith(it, ignoreCase = true) }

/** The importer owns the quiescent source for the entire call. Values and suppliers are callback-scoped. */
interface FreshImportSource {
    val identity: SourceIdentityMetadata

    /** Traverse exact selected types. Consume each batch before closing the source read scope. */
    fun visitRows(types: Set<String>, batchSize: Int, pass: ImportRowPass, visit: (List<ImportRow>) -> Unit)

    /** Save handles only after DNQ's vertex transaction commits. */
    fun recordCommitted(rows: List<ImportRow>, references: List<ImportReference>)

    /** Compare against handles saved during the copy, not newly inferred target identities. */
    fun reference(id: ImportId): ImportReference

    /** Include zero-link rows. Deduplicate live targets and do not resolve removed targets. */
    fun visitLinks(types: Set<String>, visit: (ImportLinkRow) -> Unit)
}

data class ImportId(val type: String, val typeId: Int, val localId: Long)

/** A detached committed handle. Does not expose a native record or target session. */
sealed interface ImportReference { val id: ImportId }
internal data class ImportRecord(override val id: ImportId, val rid: RID) : ImportReference

/** Null denotes a source-adapter classified open failure, never an empty stream or a read failure. */
class ImportPayload(val size: Long?, val open: () -> InputStream?)

data class ImportRoleHints(val parentToChild: Any?, val childToParent: Any?)

/** Ordinary names are already mapped and collision-checked, except original scalar/blob overlap. */
class ImportRow(
    val id: ImportId,
    val values: Map<String, Any>,
    val payloads: Map<String, ImportPayload>,
    val linkNames: Set<String> = emptySet(),
    val invalidMappedField: String? = null,
    /** Applied destinations may not silently disappear under skipObsoleteData. */
    val appliedProperties: Set<String> = emptySet(),
    val appliedPayloads: Set<String> = emptySet(),
    val appliedLinks: Set<String> = emptySet(),
)

class ImportLinkRow(val source: ImportReference, val links: List<ImportLinks>, val hints: ImportRoleHints)
class ImportLinks(
    val name: String,
    val targets: List<ImportReference>,
    val removedTargets: Int = 0,
    val omittedTargets: Int = 0,
    val applied: Boolean = false,
)

internal class ImportFindings {
    private class Finding {
        var count = 0L
        val examples = ArrayList<ImportId>(4)
    }

    private var entries: LinkedHashMap<Pair<String, String>, Finding>? = null
    val isEmpty get() = entries == null

    fun add(reason: String, name: String, id: ImportId? = null, count: Long = 1) {
        val findings = entries ?: linkedMapOf<Pair<String, String>, Finding>().also { entries = it }
        val entry = findings.getOrPut(reason to name, ::Finding)
        entry.count += count
        if (id != null && entry.examples.size < 4 && id !in entry.examples) entry.examples.add(id)
    }

    fun snapshot(): List<ImportFinding> = entries.orEmpty().map { (key, value) ->
        ImportFinding(key.first, key.second, value.count, value.examples.toList())
    }
}
