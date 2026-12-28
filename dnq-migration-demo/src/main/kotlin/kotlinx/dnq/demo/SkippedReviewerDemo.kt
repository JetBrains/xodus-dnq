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
import kotlinx.dnq.migration.MigrationIntermediateScalar
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.optionalOne
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import java.nio.file.Path
import java.util.Locale

private const val ISSUE = "ISSUE-42"
private const val KAI = "Kai"
private const val SAM = "Sam"
// Scripts consume the V1/V2 reviewer relationship even when the V3 model has retired it.
private val historicalReviewerLink = directed(optionalOne("Issue", "reviewer"), "Reviewer")
private val normalizedQueue = MigrationIntermediateScalar("Issue", "normalizedQueue", String::class)
private val original = sortedMapOf("ISSUE-17" to KAI, ISSUE to KAI, "ISSUE-99" to SAM)
private val reassigned = original + (ISSUE to SAM)
private val rawQueues = mapOf("ISSUE-17" to "Triage", ISSUE to " Urgent ", "ISSUE-99" to "Backlog")

private fun normalize(queue: String): String = queue.trim().lowercase(Locale.ROOT)
private fun routingLabel(queue: String, reviewer: String): String = "$queue / $reviewer"

internal enum class ReviewerLeapCase(
    val database: String,
    val title: String,
    val producer: String,
    val consumer: String,
    val output: String,
    val intermediate: MigrationIntermediateScalar<String>? = null,
) {
    REVIEWER("reviewer-leap", "Reviewer leap", "reassign-historical-reviewer", "copy-historical-reviewer-name", "reviewerName"),
    ROUTING("routing-leap", "Routing leap", "prepare-routing", "record-routing", "routingLabel", normalizedQueue);

    val fingerprint get() = "xd-1293-$database-demo"

    fun finalValues(): Map<String, String> = when (this) {
        REVIEWER -> reassigned
        ROUTING -> reassigned.mapValues { (key, reviewer) -> routingLabel(normalize(rawQueues.getValue(key)), reviewer) }
    }
}

private enum class ReviewEpoch {
    V1, V2, V3;

    val links get() = if (this == V1) original else reassigned

    fun completed(demo: ReviewerLeapCase): Set<String> = when (this) {
        V1 -> emptySet()
        V2 -> setOf(demo.producer)
        V3 -> setOf(demo.producer, demo.consumer)
    }
}

private data class ReviewState(
    val issues: Map<String, String>,
    val reviewers: Map<String, String>,
    val links: Map<String, String>,
    val outputs: Map<String, String?>,
    val mandatory: Boolean,
    val notNull: Boolean,
    val queues: Map<String, String?>,
    val queueDeclared: Boolean,
    val completed: Set<String>,
) {
    fun checkEpoch(demo: ReviewerLeapCase, epoch: ReviewEpoch) {
        check(issues.keys == original.keys && reviewers.keys == setOf(KAI, SAM)) { "Unexpected demo identities" }
        check(completed == epoch.completed(demo) && links == epoch.links) { "Unexpected $epoch state: $this" }
        val final = epoch == ReviewEpoch.V3
        val expected = if (final) demo.finalValues() else original.mapValues { null }
        check(mandatory == final && notNull == final && outputs == expected) { "Unexpected $epoch ${demo.output}: $this" }
        if (demo.intermediate != null) {
            val expectedQueues = if (epoch == ReviewEpoch.V1) rawQueues.mapValues { null } else rawQueues.mapValues { normalize(it.value) }
            check((epoch == ReviewEpoch.V1 || queueDeclared) && queues == expectedQueues) { "Unexpected $epoch normalized queues: $this" }
        }
    }
}

/** Open the V1 store with neither a reviewer delegate nor a migration catalog. */
internal fun openWithoutReviewer(base: Path) {
    val demo = ReviewerLeapCase.REVIEWER
    val before = readReviewState(base, demo)
    before.checkEpoch(demo, ReviewEpoch.V1)
    XdModel.registerNodes(LeapIssueWithoutReviewer, LeapReviewer)
    withDemoStore(base, demo.database, OPEN_EXISTING) { store ->
        store.transactional {
            check(LeapIssueWithoutReviewer.all().toList().map { it.name }.toSet() == original.keys)
        }
    }
    check(readReviewState(base, demo) == before) { "Omitting reviewer changed stored data or history" }
    println("V3 opened without scripts; preserved ${before.links.size} reviewer assignments")
}

internal fun runSkippedReviewerDemo(base: Path, phase: DemoPhase, demo: ReviewerLeapCase) {
    val before = if (phase == DemoPhase.CREATE) null else readReviewState(base, demo)
    val prior = before?.let { state ->
        ReviewEpoch.entries.single { it.completed(demo) == state.completed }.also { state.checkEpoch(demo, it) }
    }
    val target = when (phase) {
        DemoPhase.CREATE -> ReviewEpoch.V1
        DemoPhase.MIGRATE -> ReviewEpoch.V2.also { check(prior == ReviewEpoch.V1) { "V2 requires V1" } }
        DemoPhase.FAIL, DemoPhase.LATEST -> ReviewEpoch.V3.also { check(prior != ReviewEpoch.V3) { "V3 already completed; use repeat" } }
        DemoPhase.REPEAT -> ReviewEpoch.V3.also { check(prior == ReviewEpoch.V3) { "Repeat requires V3" } }
    }
    XdModel.registerNode(LeapReviewer)
    XdModel.registerNode(when (demo) {
        ReviewerLeapCase.REVIEWER -> if (target == ReviewEpoch.V3) LeapIssueV3 else LeapIssueWithReviewer
        ReviewerLeapCase.ROUTING -> when (target) {
            ReviewEpoch.V1 -> LeapRoutedIssueV1
            ReviewEpoch.V2 -> LeapRoutedIssueV2
            ReviewEpoch.V3 -> LeapRoutedIssueV3
        }
    })

    val expectedMoves = if (prior == ReviewEpoch.V1) 1 else 0
    val expectedCopies = if (target == ReviewEpoch.V3 && prior != ReviewEpoch.V3) 1 else 0
    var moves = 0
    var copies = 0
    val deliberateFailure = if (phase == DemoPhase.FAIL) IllegalStateException("Demo V3 failure after writing ${demo.output}") else null
    val reassign = MigrationScript(demo.producer, produces = demo.intermediate) {
        check(++moves == expectedMoves) { "Unexpected V2 execution" }
        val issue = rows("Issue").single { it.requireText("name") == ISSUE }
        check(issue.linkedRow(historicalReviewerLink)?.requireText("name") == KAI)
        issue.setLink(historicalReviewerLink, rows("Reviewer").single { it.requireText("name") == SAM })
        demo.intermediate?.let { field ->
            for (row in rows("Issue")) row.writeIntermediate(field, normalize(row.requireText("queue")))
        }
    }
    val copy = MigrationScript(demo.consumer, consumes = demo.intermediate) {
        check(++copies == expectedCopies) { "Unexpected V3 execution" }
        for (issue in rows("Issue")) {
            val reviewer = checkNotNull(issue.linkedRow(historicalReviewerLink)) { "Missing reviewer on ${issue.requireText("name")}" }
                .requireText("name")
            val value = demo.intermediate?.let { routingLabel(issue.requireIntermediate(it), reviewer) } ?: reviewer
            issue.writeText(demo.output, value)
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
            withDemoStore(base, demo.database, mode, scripts) { error("Services started after the V3 migration failed") }
        }.exceptionOrNull() ?: error("Startup succeeded without the expected V3 failure")
        if (generateSequence(failure) { it.cause }.none { it === deliberateFailure }) throw failure
    } else {
        withDemoStore(base, demo.database, mode, scripts) { store ->
            store.transactional {
                when (target) {
                    ReviewEpoch.V1 -> {
                        val reviewers = listOf(KAI, SAM).associateWith { label -> LeapReviewer.new { name = label } }
                        for ((key, label) in original) {
                            val assigned = reviewers.getValue(label)
                            when (demo) {
                                ReviewerLeapCase.REVIEWER -> LeapIssueWithReviewer.new { name = key; reviewer = assigned }
                                ReviewerLeapCase.ROUTING -> LeapRoutedIssueV1.new {
                                    name = key
                                    reviewer = assigned
                                    queue = rawQueues.getValue(key)
                                }
                            }
                        }
                        MigrationDemoSeed.new { fingerprint = demo.fingerprint }
                    }
                    ReviewEpoch.V2 -> when (demo) {
                        ReviewerLeapCase.REVIEWER -> check(LeapIssueWithReviewer.all().toList().associate { it.name to it.reviewer?.name } == reassigned)
                        ReviewerLeapCase.ROUTING -> {
                            val issues = LeapRoutedIssueV2.all().toList()
                            check(issues.associate { it.name to it.reviewer?.name } == reassigned)
                            check(issues.associate { it.name to it.normalizedQueue } == rawQueues.mapValues { normalize(it.value) })
                        }
                    }
                    ReviewEpoch.V3 -> {
                        val values = when (demo) {
                            ReviewerLeapCase.REVIEWER -> LeapIssueV3.all().toList().associate { it.name to it.reviewerName }
                            ReviewerLeapCase.ROUTING -> LeapRoutedIssueV3.all().toList().associate { it.name to it.routingLabel }
                        }
                        check(values == demo.finalValues()) { "Unexpected V3 ${demo.output}: $values" }
                    }
                }
            }
        }
    }
    check(moves == expectedMoves && copies == expectedCopies) { "Unexpected executions: V2=$moves; V3=$copies" }
    val after = readReviewState(base, demo)
    val persisted = if (deliberateFailure == null) target else checkNotNull(prior)
    after.checkEpoch(demo, persisted)
    if (before != null) check(before.issues == after.issues && before.reviewers == after.reviewers) { "An original identity changed" }
    val launch = if (phase == DemoPhase.REPEAT) "V3 repeat" else phase.title
    println("${demo.title} $launch: persisted=$persisted; completed=${after.completed.sorted()}; V2 executions=$moves; V3 executions=$copies")
    for ((issue, reviewer) in after.links.toSortedMap()) {
        val queue = if (demo.intermediate == null) "" else "normalizedQueue=${after.queues.getValue(issue) ?: "unset"}; "
        println("$issue -> $reviewer; $queue${demo.output}=${after.outputs.getValue(issue) ?: "unset"}")
    }
}

internal fun compareSkippedReviewerRoutes(direct: Path, stepped: Path, demo: ReviewerLeapCase) {
    readReviewState(direct, demo).checkEpoch(demo, ReviewEpoch.V3)
    readReviewState(stepped, demo).checkEpoch(demo, ReviewEpoch.V3)
    val result = when (demo) {
        ReviewerLeapCase.REVIEWER -> "same retained reviewers, required names and completed IDs"
        ReviewerLeapCase.ROUTING -> "same retained reviewers and queues, required routing labels and completed IDs"
    }
    println("V1 → V3 matches V1 → V2 → V3: $result")
}

private fun readReviewState(base: Path, demo: ReviewerLeapCase): ReviewState = readSeededDemo(base, demo.database, demo.fingerprint) { session ->
    val tx = session.activeTransaction
    val issueClass = checkNotNull(session.schema.getClass("Issue"))
    val output = issueClass.getProperty(demo.output)
    val queueDeclared = demo.intermediate?.let { issueClass.getProperty(it.name) != null } == true
    val outputs = linkedMapOf<String, String?>()
    val queues = linkedMapOf<String, String?>()
    val issuesByRid = tx.query("select from Issue").use { rows ->
        rows.entityStream().iterator().asSequence().associate { entity ->
            val row = entity as EntityImpl
            val name = checkNotNull(row.getProperty<String>("name"))
            outputs[name] = row.getProperty<String>(demo.output)
            demo.intermediate?.let { queues[name] = row.getProperty<String>(it.name) }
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
        reviewersByRid.entries.associate { (rid, name) -> name to rid }, links, outputs,
        output?.isMandatory == true, output?.isNotNull == true, queues, queueDeclared, session.completedDemoScripts())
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

class LeapIssueWithoutReviewer(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapIssueWithoutReviewer>("Issue")
    var name by xdRequiredStringProp()
}

class LeapIssueV3(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapIssueV3>("Issue")
    var name by xdRequiredStringProp()
    var reviewerName by xdRequiredStringProp()
}

class LeapRoutedIssueV1(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapRoutedIssueV1>("Issue")
    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(LeapReviewer)
    var queue by xdRequiredStringProp()
}

class LeapRoutedIssueV2(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapRoutedIssueV2>("Issue")
    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(LeapReviewer)
    var queue by xdRequiredStringProp()
    var normalizedQueue by xdStringProp()
}

class LeapRoutedIssueV3(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LeapRoutedIssueV3>("Issue")
    var name by xdRequiredStringProp()
    var queue by xdRequiredStringProp()
    var routingLabel by xdRequiredStringProp()
}
