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
import jetbrains.exodus.entitystore.Entity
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

private const val DATABASE = "independent-links"
private const val SEED_MARKER = "xd-1293-independent-links-demo"
private const val MOVE = "move-reviewer-only"
private const val OBSERVE = "observe-reviewer-only"
private const val ISSUE = "ISSUE-42"
private const val KAI = "Kai"
private const val SAM = "Sam"
private const val CORE = "Core"
private const val WEB = "Web"
private val reviewerLink = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
private data class Assignments(val reviewer: String?, val project: String?)
private val seeded = sortedMapOf(
    "ISSUE-00" to Assignments(null, WEB),
    "ISSUE-17" to Assignments(KAI, null),
    ISSUE to Assignments(KAI, CORE),
    "ISSUE-99" to Assignments(SAM, WEB),
)
private val moved = seeded + (ISSUE to Assignments(SAM, CORE))

internal fun runIndependentLinksDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNodes(IndependentLinkIssue, Reviewer, IndependentLinkProject)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    val completed = setOf(MOVE, OBSERVE)
    if (!create) check(readIndependentLinkHistory(base) == if (repeat) completed else emptySet()) {
        "Unexpected script history for the selected two-link launch"
    }

    var moves = 0
    var observations = 0
    val expectedRuns = if (phase == DemoPhase.MIGRATE || phase == DemoPhase.FAIL) 1 else 0
    val injected = if (phase == DemoPhase.FAIL) IllegalStateException("Demo failure after moving and reading the reviewer") else null
    val scripts = if (create) emptyList() else listOf(
        MigrationScript(MOVE, historicalLink = reviewerLink) {
            check(++moves == expectedRuns) { "Unexpected execution of '$MOVE'" }
            val issue = rows("Issue").single { it.requireText("name") == ISSUE }
            check(issue.linkedRow(reviewerLink)?.requireText("name") == KAI)
            issue.moveExistingLink(reviewerLink, rows("Reviewer").single { it.requireText("name") == SAM })
        },
        MigrationScript(OBSERVE, historicalLink = reviewerLink) {
            check(++observations == expectedRuns) { "Unexpected execution of '$OBSERVE'" }
            val actual = rows("Issue").associate { it.requireText("name") to it.linkedRow(reviewerLink)?.requireText("name") }
            check(actual == moved.mapValues { it.value.reviewer }) { "Unexpected reviewer assignments in the migration: $actual" }
            if (injected != null) throw injected
        },
    )

    val expected = if (create || injected != null) seeded else moved
    if (injected != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, OPEN_EXISTING, scripts) { error("Services started after the migration failed") }
        }.exceptionOrNull() ?: error("Startup succeeded without the expected failure")
        if (generateSequence(failure) { it.cause }.none { it === injected }) throw failure
        withDemoStore(base, DATABASE, OPEN_EXISTING) { it.checkAssignments(expected) }
    } else {
        withDemoStore(base, DATABASE, if (create) CREATE_ONLY else OPEN_EXISTING, scripts) { store ->
            if (create) store.transactional {
                val reviewers = listOf(KAI, SAM).associateWith { label -> Reviewer.new { name = label } }
                val projects = listOf(CORE, WEB).associateWith { label -> IndependentLinkProject.new { name = label } }
                for ((key, assignments) in seeded) IndependentLinkIssue.new {
                    name = key
                    reviewer = assignments.reviewer?.let(reviewers::getValue)
                    project = assignments.project?.let(projects::getValue)
                }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            store.checkAssignments(expected)
        }
    }
    check(moves == expectedRuns && observations == expectedRuns) { "Unexpected script executions" }
    val history = readIndependentLinkHistory(base)
    check(history == if (create || injected != null) emptySet() else completed) { "Unexpected script history: $history" }
    println("Independent links ${phase.title}: completed=${history.sorted()}; move executions=$moves; observer executions=$observations")
    for ((issue, assignments) in expected) {
        println("$issue -> reviewer=${assignments.reviewer ?: "unassigned"}; project=${assignments.project ?: "unassigned"}")
    }
}

private fun TransientEntityStoreImpl.checkAssignments(expected: Map<String, Assignments>) = transactional(readonly = true) {
    val issues = IndependentLinkIssue.all().toList()
    val actual = issues.associate { it.name to Assignments(it.reviewer?.name, it.project?.name) }
    check(issues.size == expected.size && actual == expected) { "Stored reviewer/project assignments differ: $actual" }
}

private fun readIndependentLinkHistory(base: Path): Set<String> =
    readSeededDemo(base, DATABASE, SEED_MARKER) { it.completedDemoScripts() }

class IndependentLinkIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<IndependentLinkIssue>("Issue")

    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(Reviewer)
    var project by xdLink0_1(IndependentLinkProject)
}

class IndependentLinkProject(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<IndependentLinkProject>("Project")

    var name by xdRequiredStringProp()
}
