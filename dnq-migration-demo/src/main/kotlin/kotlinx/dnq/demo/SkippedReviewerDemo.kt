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

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationHistoricalDirectedLink
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "reviewer-leap"
private const val SEED_MARKER = "xd-1293-reviewer-leap-demo"
private const val REASSIGN = "reassign-historical-reviewer"
private const val COPY_NAME = "copy-historical-reviewer-name"
private const val ISSUE = "ISSUE-42"
private const val KAI = "Kai"
private const val SAM = "Sam"
private val reviewerLink = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
private val original = sortedMapOf("ISSUE-17" to KAI, ISSUE to KAI, "ISSUE-99" to SAM)
private val reassigned = original + (ISSUE to SAM)

private enum class ReviewEpoch(val completed: Set<String>) {
    V1(emptySet()), V2(setOf(REASSIGN)), V3(setOf(REASSIGN, COPY_NAME));

    val links get() = if (this == V1) original else reassigned
}

private data class ReviewState(
    val issues: Map<String, String>,
    val reviewers: Map<String, String>,
    val links: Map<String, String>,
    val names: Map<String, String?>,
    val required: Boolean,
    val completed: Set<String>,
) {
    fun checkEpoch(epoch: ReviewEpoch) {
        check(issues.keys == original.keys && reviewers.keys == setOf(KAI, SAM)) { "Unexpected demo identities" }
        check(completed == epoch.completed && links == epoch.links) { "Unexpected $epoch state: $this" }
        val expectedNames = if (epoch == ReviewEpoch.V3) reassigned else original.mapValues { null }
        check(required == (epoch == ReviewEpoch.V3) && names == expectedNames) { "Unexpected $epoch reviewer names: $this" }
    }
}

internal fun runSkippedReviewerDemo(base: Path, phase: DemoPhase) {
    val before = if (phase == DemoPhase.CREATE) null else readReviewState(base)
    val prior = before?.let { state -> ReviewEpoch.entries.single { it.completed == state.completed }.also(state::checkEpoch) }
    val target = when (phase) {
        DemoPhase.CREATE -> ReviewEpoch.V1
        DemoPhase.MIGRATE -> ReviewEpoch.V2.also { check(prior == ReviewEpoch.V1) { "V2 requires V1" } }
        DemoPhase.FAIL, DemoPhase.LATEST -> ReviewEpoch.V3.also { check(prior != ReviewEpoch.V3) { "V3 already completed; use repeat" } }
        DemoPhase.REPEAT -> ReviewEpoch.V3.also { check(prior == ReviewEpoch.V3) { "Repeat requires V3" } }
    }
    XdModel.registerNode(LeapReviewer)
    XdModel.registerNode(if (target == ReviewEpoch.V3) LeapIssueV3 else LeapIssueWithReviewer)

    val expectedMoves = if (prior == ReviewEpoch.V1) 1 else 0
    val expectedCopies = if (target == ReviewEpoch.V3 && prior != ReviewEpoch.V3) 1 else 0
    var moves = 0
    var copies = 0
    val deliberateFailure = if (phase == DemoPhase.FAIL) IllegalStateException("Demo V3 failure after copying reviewer names") else null
    val reassign = MigrationScript(REASSIGN, historicalLink = reviewerLink) {
        check(++moves == expectedMoves) { "Unexpected V2 execution" }
        val issue = rows("Issue").single { it.requireText("name") == ISSUE }
        check(issue.linkedRow(reviewerLink)?.requireText("name") == KAI)
        issue.moveExistingLink(reviewerLink, rows("Reviewer").single { it.requireText("name") == SAM })
    }
    val copy = MigrationScript(COPY_NAME, historicalLink = reviewerLink) {
        check(++copies == expectedCopies) { "Unexpected V3 execution" }
        for (issue in rows("Issue")) {
            val reviewer = checkNotNull(issue.linkedRow(reviewerLink)) { "Missing reviewer on ${issue.requireText("name")}" }
            issue.writeText("reviewerName", reviewer.requireText("name"))
        }
        if (deliberateFailure != null) throw deliberateFailure
    }
    val scripts = when (target) {
        ReviewEpoch.V1 -> emptyList()
        ReviewEpoch.V2 -> listOf(reassign)
        ReviewEpoch.V3 -> listOf(reassign, copy)
    }
    val mode = if (target == ReviewEpoch.V1) CREATE_ONLY else OPEN_EXISTING
    if (deliberateFailure != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, mode, scripts) { error("Services started after the V3 migration failed") }
        }.exceptionOrNull() ?: error("Startup succeeded without the expected V3 failure")
        if (generateSequence(failure) { it.cause }.none { it === deliberateFailure }) throw failure
    } else {
        withDemoStore(base, DATABASE, mode, scripts) { store ->
            store.transactional {
                when (target) {
                    ReviewEpoch.V1 -> {
                        val reviewers = listOf(KAI, SAM).associateWith { label -> LeapReviewer.new { name = label } }
                        for ((key, label) in original) LeapIssueWithReviewer.new { name = key; reviewer = reviewers.getValue(label) }
                        MigrationDemoSeed.new { fingerprint = SEED_MARKER }
                    }
                    ReviewEpoch.V2 -> check(LeapIssueWithReviewer.all().toList().associate { it.name to it.reviewer?.name } == reassigned)
                    ReviewEpoch.V3 -> check(LeapIssueV3.all().toList().associate { it.name to it.reviewerName } == reassigned)
                }
            }
        }
    }
    check(moves == expectedMoves && copies == expectedCopies) { "Unexpected executions: V2=$moves; V3=$copies" }
    val after = readReviewState(base)
    val persisted = if (deliberateFailure == null) target else checkNotNull(prior)
    after.checkEpoch(persisted)
    if (before != null) check(before.issues == after.issues && before.reviewers == after.reviewers) { "An original identity changed" }
    val launch = if (phase == DemoPhase.REPEAT) "V3 repeat" else phase.title
    println("Reviewer leap $launch: persisted=$persisted; completed=${after.completed.sorted()}; V2 executions=$moves; V3 executions=$copies")
    for ((issue, reviewer) in after.links.toSortedMap()) {
        println("$issue -> $reviewer; reviewerName=${after.names.getValue(issue) ?: "unset"}")
    }
}

internal fun compareSkippedReviewerRoutes(direct: Path, stepped: Path) {
    readReviewState(direct).checkEpoch(ReviewEpoch.V3)
    readReviewState(stepped).checkEpoch(ReviewEpoch.V3)
    println("V1 → V3 matches V1 → V2 → V3: same retained reviewers, required names and completed IDs")
}

private fun readReviewState(base: Path): ReviewState = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    val reviewerName = checkNotNull(session.schema.getClass("Issue")).getProperty("reviewerName")
    val names = linkedMapOf<String, String?>()
    val issuesByRid = tx.query("select from Issue").use { rows ->
        rows.entityStream().iterator().asSequence().associate { entity ->
            val row = entity as EntityImpl
            val name = checkNotNull(row.getProperty<String>("name"))
            names[name] = row.getProperty<String>("reviewerName")
            row.identity.toString() to name
        }
    }
    val reviewersByRid = tx.query("select from Reviewer").use { rows ->
        rows.entityStream().iterator().asSequence().associate { entity ->
            val row = entity as EntityImpl
            row.identity.toString() to checkNotNull(row.getProperty<String>("name"))
        }
    }
    val links = tx.query("select from ${edgeClassName("reviewer")}").use { rows ->
        buildMap {
            for (entity in rows.entityStream().iterator()) {
                val edge = entity as EntityImpl
                fun endpoint(name: String): String = (edge.rawEntries.single { it.key == name && it.value.exists() }.value.value as RID).toString()
                val source = issuesByRid.getValue(endpoint("out"))
                val target = reviewersByRid.getValue(endpoint("in"))
                check(put(source, target) == null) { "Multiple persisted reviewers for $source" }
            }
        }
    }
    ReviewState(issuesByRid.entries.associate { (rid, name) -> name to rid },
        reviewersByRid.entries.associate { (rid, name) -> name to rid }, links, names,
        reviewerName?.let { it.isMandatory && it.isNotNull } == true, session.completedDemoScripts())
}

class LeapReviewer(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapReviewer>("Reviewer")
    var name by xdRequiredStringProp()
}

class LeapIssueWithReviewer(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapIssueWithReviewer>("Issue")
    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(LeapReviewer)
}

class LeapIssueV3(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapIssueV3>("Issue")
    var name by xdRequiredStringProp()
    var reviewerName by xdRequiredStringProp()
}
