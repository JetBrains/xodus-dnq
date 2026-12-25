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
private const val OUTGOING = "out_reviewer_link"
private const val ISSUE = "ISSUE-42"
private const val DUPLICATE = "DUPLICATE"
private const val KAI = "Kai"
private const val SAM = "Sam"
private data class Assignment(val scope: Int, val reviewer: String?)
private val seeded = mapOf(ISSUE to Assignment(1, KAI), "ISSUE-17" to Assignment(2, KAI), "ISSUE-99" to Assignment(1, SAM))
private val cleared = seeded + (ISSUE to Assignment(1, null))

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
                store.transactional(readonly = true) {
                    val issues = UnindexedReview.all().toList()
                    check(issues.size == seeded.size && issues.associate { it.name to Assignment(it.scope, it.reviewer?.name) } == seeded)
                    val session = (store.persistentStore.currentTransaction as YTDBStoreTransactionImpl).activeYtdbSession()
                    session.checkNoReviewerHelper()
                    check(session.reviewerBackings().isEmpty()) { "Unexpected reviewer index in the unindexed store" }
                    println("Seeded ${issues.size} issues with no native reviewer index or reviewer helper")
                }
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

private fun TransientEntityStoreImpl.seedIssues(indexed: Boolean) = transactional {
    val reviewers = listOf(KAI, SAM).associateWith { label -> IndexedReviewer.new { name = label } }
    for ((key, assignment) in seeded) {
        val target = reviewers.getValue(checkNotNull(assignment.reviewer))
        if (indexed) IndexedReview.new { name = key; scope = assignment.scope; reviewer = target }
        else UnindexedReview.new { name = key; scope = assignment.scope; reviewer = target }
    }
    MigrationDemoSeed.new { fingerprint = SEED_MARKER }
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
    GremlinQueryCollector.withCollection {
        for (reviewer in reviewers) {
            for (scope in 1..2) {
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
