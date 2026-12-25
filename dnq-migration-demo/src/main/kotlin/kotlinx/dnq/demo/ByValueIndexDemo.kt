/*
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
package kotlinx.dnq.demo

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.PREPARE_NATIVE_LINK_INDEX
import kotlinx.dnq.migration.DiskStartupMode.PREPARE_NATIVE_LINK_INDEX_AFTER_SCRIPTS
import kotlinx.dnq.migration.MigrationHistoricalDirectedLink
import kotlinx.dnq.migration.MigrationRow
import kotlinx.dnq.migration.MigrationRows
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.and
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "by-value"
private const val SEED_MARKER = "xd-1293-by-value-reviewer-demo"
private const val CLEANUP_MARKER = "xd-1293-by-value-after-scripts-demo"
private const val BACKFILL_MARKER = "xd-1293-by-value-backfill-demo"
private const val LOCAL_BACKFILL_MARKER = "xd-1293-by-value-first-use-demo"
private const val CLEANUP = "separate-reviewer-scopes"
private const val BACKFILL = "populate-native-reviewer"
private const val OBSERVE_BACKFILL = "verify-native-reviewer-population"
private const val LOCAL_BACKFILL = "set-native-reviewer-links"
private const val OBSERVE_LOCAL_BACKFILL = "check-local-native-reviewer-links"
private const val OUTGOING = "out_reviewer_link"
private const val ISSUE = "ISSUE-42"
private const val CLEANUP_ISSUE = "ISSUE-17"
private const val REMAINING_DUPLICATE = "ISSUE-77"
private const val DUPLICATE = "DUPLICATE"
private const val KAI = "Kai"
private const val SAM = "Sam"
private data class Assignment(val scope: Int, val reviewer: String?)
private val seeded = mapOf(ISSUE to Assignment(1, KAI), CLEANUP_ISSUE to Assignment(2, KAI), "ISSUE-99" to Assignment(1, SAM))
private val cleared = seeded + (ISSUE to Assignment(1, null))
private val afterCleanup = seeded + (REMAINING_DUPLICATE to Assignment(1, KAI))
private val cleanupSeed = afterCleanup + (CLEANUP_ISSUE to Assignment(1, KAI))
private val repaired = afterCleanup + (REMAINING_DUPLICATE to Assignment(3, KAI))
private val repairedBackfill = seeded + ("ISSUE-00" to Assignment(3, null))
private val indexedBackfill = repairedBackfill + (CLEANUP_ISSUE to Assignment(1, KAI))
private val reviewerBackfill = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
private val backfillIds = setOf(BACKFILL, OBSERVE_BACKFILL)
private val localBackfillIds = setOf(LOCAL_BACKFILL, OBSERVE_LOCAL_BACKFILL)

internal enum class IndexDemoPhase { SEED, CREATE, PREPARE, CLEAR, OPEN }

internal fun runByValueIndexDemo(base: Path, phase: IndexDemoPhase) {
    XdModel.registerNode(IndexedReviewer)
    XdModel.registerNode(if (phase == IndexDemoPhase.SEED) UnindexedReview else IndexedReview)
    val mode = when (phase) {
        IndexDemoPhase.SEED, IndexDemoPhase.CREATE -> CREATE_ONLY
        IndexDemoPhase.PREPARE -> PREPARE_NATIVE_LINK_INDEX
        else -> OPEN_EXISTING
    }
    val originalIds = if (mode == CREATE_ONLY) null else readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
        if (phase == IndexDemoPhase.PREPARE) session.issueIds() else null
    }
    withDemoStore(base, DATABASE, mode) { store ->
        if (mode == CREATE_ONLY) store.seedIssues(indexed = phase == IndexDemoPhase.CREATE)
        when (phase) {
            IndexDemoPhase.SEED -> {
                store.checkUnindexedIssues(seeded)
                println("Seeded ${seeded.size} issues with no native reviewer index or reviewer helper")
                return@withDemoStore
            }
            IndexDemoPhase.CREATE, IndexDemoPhase.PREPARE -> store.checkDuplicateReviewer()
            IndexDemoPhase.CLEAR -> store.transactional {
                val issue = IndexedReview.all().toList().single { it.name == ISSUE }
                check(issue.scope == 1 && issue.reviewer?.name == KAI) { "Expected $ISSUE to be assigned to $KAI in scope 1" }
                issue.reviewer = null
            }
            IndexDemoPhase.OPEN -> Unit
        }
        val expected = if (phase == IndexDemoPhase.CLEAR || phase == IndexDemoPhase.OPEN) cleared else seeded
        store.checkReviewerQueries(expected, originalIds)
    }
}

internal enum class IndexRecoveryPhase { SEED, PREPARE, REPAIR, OPEN }

internal fun runByValueCleanupDemo(base: Path, phase: IndexRecoveryPhase) {
    val unindexed = phase == IndexRecoveryPhase.SEED || phase == IndexRecoveryPhase.REPAIR
    XdModel.registerNode(IndexedReviewer)
    XdModel.registerNode(if (unindexed) UnindexedReview else IndexedReview)

    val before = if (phase == IndexRecoveryPhase.SEED) null else readSeededDemo(base, DATABASE, CLEANUP_MARKER) { session ->
        session.issueIds() to session.completedDemoScripts()
    }
    if (phase == IndexRecoveryPhase.REPAIR) {
        check(before?.second == setOf(CLEANUP)) { "The cleanup must have committed before repairing the remaining duplicate" }
    }
    var runs = 0
    val scripts = if (unindexed) emptyList() else listOf(MigrationScript(CLEANUP) {
        check(phase == IndexRecoveryPhase.PREPARE && CLEANUP !in checkNotNull(before).second && ++runs == 1) {
            "Unexpected cleanup script execution"
        }
        val issue = rows("Issue").single { it.requireText("name") == CLEANUP_ISSUE }
        check(issue.value("scope", Int::class) == 1) { "Unexpected starting scope on $CLEANUP_ISSUE" }
        issue.writeValue("scope", Int::class, 2)
        println("Cleanup assigned $CLEANUP_ISSUE to scope 2")
    })
    val mode = when (phase) {
        IndexRecoveryPhase.SEED -> CREATE_ONLY
        IndexRecoveryPhase.PREPARE -> PREPARE_NATIVE_LINK_INDEX_AFTER_SCRIPTS
        else -> OPEN_EXISTING
    }
    withDemoStore(base, DATABASE, mode, scripts) { store ->
        when (phase) {
            IndexRecoveryPhase.SEED -> {
                store.seedIssues(indexed = false, assignments = cleanupSeed, fingerprint = CLEANUP_MARKER)
                store.checkUnindexedIssues(cleanupSeed)
                println("Seeded ${cleanupSeed.size} issues with a duplicate reviewer/scope key and no native index")
            }
            IndexRecoveryPhase.REPAIR -> {
                store.checkUnindexedIssues(afterCleanup)
                store.transactional {
                    UnindexedReview.all().toList().single { it.name == REMAINING_DUPLICATE }.scope = 3
                }
                println("Cleanup scope and completion survived the failed index build; repaired $REMAINING_DUPLICATE in V1")
            }
            IndexRecoveryPhase.PREPARE, IndexRecoveryPhase.OPEN -> {
                check(runs == if (CLEANUP in checkNotNull(before).second) 0 else 1) { "Unexpected cleanup execution count" }
                store.checkReviewerQueries(repaired, before.first)
                println("Cleanup executions during this launch: $runs")
            }
        }
    }
}

internal fun runByValueBackfillDemo(base: Path, phase: IndexRecoveryPhase, operationLocal: Boolean = false) {
    val marker = if (operationLocal) LOCAL_BACKFILL_MARKER else BACKFILL_MARKER
    val completed = if (operationLocal) localBackfillIds else backfillIds
    XdModel.registerNode(IndexedReviewer)
    XdModel.registerNode(when (phase) {
        IndexRecoveryPhase.SEED -> NoReviewerIssue
        IndexRecoveryPhase.REPAIR -> UnindexedReview
        else -> IndexedReview
    })
    val before = if (phase == IndexRecoveryPhase.SEED) null else readSeededDemo(base, DATABASE, marker) { session ->
        session.issueIds() to session.completedDemoScripts()
    }
    val pending = before?.second?.isEmpty() == true
    if (phase == IndexRecoveryPhase.REPAIR || phase == IndexRecoveryPhase.OPEN) {
        check(before?.second == completed) { "Expected both backfill scripts to be completed" }
    }
    var runs = 0
    var observations = 0
    val expectedRuns = if (phase == IndexRecoveryPhase.PREPARE && pending) 1 else 0
    val onBackfill = { check(++runs == expectedRuns) { "Unexpected relationship backfill execution" } }
    val onReadback = { check(++observations == expectedRuns) { "Unexpected backfill observer execution" } }
    val scripts = when {
        phase == IndexRecoveryPhase.SEED -> emptyList()
        operationLocal -> listOf(
            MigrationScript(LOCAL_BACKFILL) {
                onBackfill()
                val link = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
                for ((issue, reviewer) in reviewerAssignments()) issue.setLink(link, reviewer)
            },
            MigrationScript(OBSERVE_LOCAL_BACKFILL) {
                onReadback()
                val link = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
                checkPendingReviewerAssignments(link)
            },
        )
        else -> listOf(
            MigrationScript.addOptionalDirectedLink(BACKFILL, reviewerBackfill) {
                onBackfill()
                assignPreparedLink(reviewerBackfill, reviewerAssignments())
            },
            MigrationScript(OBSERVE_BACKFILL, historicalLink = reviewerBackfill) {
                onReadback()
                checkPendingReviewerAssignments(reviewerBackfill)
            },
        )
    }
    val mode = when (phase) {
        IndexRecoveryPhase.SEED -> CREATE_ONLY
        IndexRecoveryPhase.PREPARE -> PREPARE_NATIVE_LINK_INDEX_AFTER_SCRIPTS
        else -> OPEN_EXISTING
    }
    withDemoStore(base, DATABASE, mode, scripts) { store ->
        when (phase) {
            IndexRecoveryPhase.SEED -> store.transactional {
                for (name in listOf(KAI, SAM)) IndexedReviewer.new { this.name = name }
                for ((key, assignment) in indexedBackfill) NoReviewerIssue.new {
                    name = key
                    scope = assignment.scope
                }
                MigrationDemoSeed.new { fingerprint = marker }
                println("Seeded ${indexedBackfill.size} issues with no reviewer relationship or native index")
            }
            IndexRecoveryPhase.REPAIR -> {
                store.checkUnindexedIssues(indexedBackfill)
                store.transactional {
                    UnindexedReview.all().toList().single { it.name == CLEANUP_ISSUE }.scope = 2
                }
                check(runs == 0 && observations == 0) { "V2 repair replayed the backfill" }
                println("Backfill and script IDs survived; repaired the remaining duplicate in unindexed V2")
            }
            IndexRecoveryPhase.PREPARE, IndexRecoveryPhase.OPEN -> {
                check(runs == expectedRuns && observations == expectedRuns) { "Unexpected script executions" }
                store.checkReviewerQueries(repairedBackfill, checkNotNull(before).first)
                println("Reviewer backfill executions=$runs; observer executions=$observations")
            }
        }
    }
}

private fun MigrationRows.reviewerAssignments(): List<Pair<MigrationRow, MigrationRow>> {
    val reviewers = rows("Reviewer").associateBy { it.requireText("name") }
    return rows("Issue").mapNotNull { issue ->
        indexedBackfill.getValue(issue.requireText("name")).reviewer?.let { issue to reviewers.getValue(it) }
    }
}

private fun MigrationRows.checkPendingReviewerAssignments(link: MigrationHistoricalDirectedLink) {
    val reviewers = rows("Issue").associate { it.requireText("name") to it.linkedRow(link)?.requireText("name") }
    check(reviewers == indexedBackfill.mapValues { it.value.reviewer }) { "Unexpected pending reviewer links" }
    println("Backfill observer saw the new reviewer assignments")
}

private fun TransientEntityStoreImpl.seedIssues(
    indexed: Boolean, assignments: Map<String, Assignment> = seeded, fingerprint: String = SEED_MARKER,
) = transactional {
    val reviewers = listOf(KAI, SAM).associateWith { label -> IndexedReviewer.new { name = label } }
    for ((key, assignment) in assignments) {
        val target = reviewers.getValue(checkNotNull(assignment.reviewer))
        if (indexed) IndexedReview.new { name = key; scope = assignment.scope; reviewer = target }
        else UnindexedReview.new { name = key; scope = assignment.scope; reviewer = target }
    }
    MigrationDemoSeed.new { this.fingerprint = fingerprint }
}

private fun TransientEntityStoreImpl.checkUnindexedIssues(expected: Map<String, Assignment>) = transactional(readonly = true) {
    val issues = UnindexedReview.all().toList()
    check(issues.size == expected.size && issues.associate { it.name to Assignment(it.scope, it.reviewer?.name) } == expected) {
        "Unexpected unindexed Issue assignments"
    }
    val session = (persistentStore.currentTransaction as YTDBStoreTransactionImpl).activeYtdbSession()
    session.checkNoReviewerHelper()
    check(session.reviewerBackings().isEmpty()) { "Unexpected reviewer index in the unindexed store" }
}

private fun TransientEntityStoreImpl.checkDuplicateReviewer() {
    try {
        transactional {
            val kai = IndexedReviewer.all().toList().single { it.name == KAI }
            IndexedReview.new { name = DUPLICATE; scope = 1; reviewer = kai }
        }
        error("Duplicate reviewer and scope committed")
    } catch (failure: ConstraintsValidationException) {
        val violation = failure.causes.singleOrNull() as? UniqueIndexViolationException
        check(violation?.type == "Issue" && violation.propertyName == "reviewer") { failure }
    }
    println("Duplicate ($KAI, 1) refused")
}

private fun DatabaseSessionEmbedded.issueIds(): Map<String, String> = activeTransaction.query("select from Issue").use { rows ->
    rows.entityStream().iterator().asSequence().associate { entity ->
        val row = entity as EntityImpl
        checkNotNull(row.getProperty<String>("name")) to row.identity.toString()
    }
}

private fun DatabaseSessionEmbedded.checkNoReviewerHelper() {
    val issue = checkNotNull(schema.getClass("Issue"))
    check(issue.getProperty("reviewer_targetEntityId") == null && issue.getProperty("reviewer_link_targetEntityId") == null) {
        "Unexpected legacy reviewer helper"
    }
}

private fun DatabaseSessionEmbedded.reviewerBackings() =
    sharedContext.indexManager.getClassInvolvedIndexes(this, "Issue", setOf(OUTGOING, "scope"))
        .filter { it.definition.className == "Issue" && it.definition.fieldsToIndex == listOf("$OUTGOING by value", "scope") }

private fun TransientEntityStoreImpl.checkReviewerQueries(
    expected: Map<String, Assignment>, originalIds: Map<String, String>?,
) = transactional(readonly = true) {
    val issues = IndexedReview.all().toList()
    check(issues.size == expected.size && issues.associate { it.name to Assignment(it.scope, it.reviewer?.name) } == expected) {
        "Stored review assignments differ from $expected"
    }
    val session = (persistentStore.currentTransaction as YTDBStoreTransactionImpl).activeYtdbSession()
    if (originalIds != null) {
        check(session.issueIds() == originalIds) { "A populated Issue identity changed during index preparation" }
        println("Preserved ${originalIds.size} populated Issue identities")
    }
    session.checkNoReviewerHelper()
    val index = session.reviewerBackings().single()
    check(index.type == "UNIQUE" && !index.definition.isNullValuesIgnored) { "Unexpected reviewer index definition" }
    println("${index.name}: UNIQUE ($OUTGOING BY VALUE, scope), no reviewer helper")

    val reviewers = IndexedReviewer.all().toList().sortedBy { it.name }
    val route = "NativeLinkIndex(${index.name})"
    val scopes = expected.values.mapTo(sortedSetOf()) { it.scope }
    GremlinQueryCollector.withCollection {
        for (reviewer in reviewers) {
            for (scope in scopes) {
                val before = GremlinQueryCollector.snapshot()
                val rows = IndexedReview.filter { (it.reviewer eq reviewer) and (it.scope eq scope) }.toList()
                check(GremlinQueryCollector.countSince(before) { it == route } == 1) {
                    "DNQ lookup for (${reviewer.name}, $scope) did not execute $route exactly once"
                }
                val fromScan = issues.filter { it.scope == scope && it.reviewer == reviewer }.map { it.entityId }
                check(rows.map { it.entityId } == fromScan) { "Unexpected DNQ lookup for (${reviewer.name}, $scope)" }
                println("(${reviewer.name}, $scope) -> ${rows.map { it.name }}")
            }
        }
    }
    println("Observed ordinary DNQ filter via $route")
}

class IndexedReviewer(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<IndexedReviewer>("Reviewer")

    var name by xdRequiredStringProp()
}

class NoReviewerIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<NoReviewerIssue>("Issue")

    var name by xdRequiredStringProp()
    var scope by xdRequiredIntProp()
}

class UnindexedReview(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<UnindexedReview>("Issue")

    var name by xdRequiredStringProp()
    var scope by xdRequiredIntProp()
    var reviewer by xdLink0_1(IndexedReviewer)
}

class IndexedReview(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<IndexedReview>("Issue") {
        override val compositeIndices = listOf(listOf(IndexedReview::reviewer, IndexedReview::scope))
    }

    var name by xdRequiredStringProp()
    var scope by xdRequiredIntProp()
    var reviewer by xdLink0_1(IndexedReviewer)
}
