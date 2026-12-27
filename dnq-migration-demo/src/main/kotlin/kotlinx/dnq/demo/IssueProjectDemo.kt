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

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationRows
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.bidirectional
import kotlinx.dnq.migration.optionalOne
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "issues"
private const val SEED_MARKER = "xd-1293-issue-project-demo"
private const val ISSUE = "ISSUE-42"
private const val TRIAGE = "Triage"
private const val DELIVERY = "Delivery"
private const val MOVE = "move-issue-42"
private const val OBSERVE = "check-issue-42-move"
private val seeded = mapOf("ISSUE-17" to TRIAGE, ISSUE to TRIAGE, "ISSUE-99" to DELIVERY)
private val moved = seeded + (ISSUE to DELIVERY)
private val projects = listOf(DELIVERY, TRIAGE)
private val projectMembership = bidirectional(optionalOne("Issue", "project"), zeroOrMany("Project", "issues"))

internal fun runIssueProjectDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(Issue)
    XdModel.registerNode(Project)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    val deliberateFailure = if (phase == DemoPhase.FAIL) IllegalStateException("Demo failure after moving and reading $ISSUE") else null
    val completed = setOf(MOVE, OBSERVE)
    if (!create) {
        check(readIssueProjectHistory(base) == if (repeat) completed else emptySet()) {
            "Unexpected script history for the selected Issue → Project launch"
        }
    }

    var moveRuns = 0
    var observerRuns = 0
    val scripts = if (create) emptyList() else listOf(
        MigrationScript(MOVE) {
            check(!repeat && ++moveRuns == 1) { "Unexpected execution of '$MOVE'" }
            checkScriptLinks(seeded)
            val issue = rows("Issue").single { it.requireText("name") == ISSUE }
            val delivery = rows("Project").single { it.requireText("name") == DELIVERY }
            issue.setLink(projectMembership.forward, delivery)
        },
        MigrationScript(OBSERVE) {
            check(!repeat && ++observerRuns == 1) { "Unexpected execution of '$OBSERVE'" }
            checkScriptLinks(moved)
            if (deliberateFailure != null) throw deliberateFailure
        },
    )

    val expectMoved = !create && deliberateFailure == null
    val expected = if (expectMoved) moved else seeded
    val mode = if (create) CREATE_ONLY else OPEN_EXISTING
    if (deliberateFailure != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, mode, scripts) { error("Startup released the application after a failed script") }
        }.exceptionOrNull() ?: error("Startup completed without the expected script failure")
        if (generateSequence(failure) { it.cause }.none { it === deliberateFailure }) throw failure
        withDemoStore(base, DATABASE, OPEN_EXISTING) { it.checkApplicationLinks(expected) }
    } else {
        withDemoStore(base, DATABASE, mode, scripts) { store ->
            if (create) store.transactional {
                val byName = projects.associateWith { label -> Project.new { name = label } }
                for ((number, label) in seeded) Issue.new { name = number; project = byName.getValue(label) }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            store.checkApplicationLinks(expected)
        }
    }
    val expectedRuns = if (phase == DemoPhase.MIGRATE || phase == DemoPhase.FAIL) 1 else 0
    check(moveRuns == expectedRuns && observerRuns == expectedRuns) { "Unexpected script execution counts" }
    val history = readIssueProjectHistory(base)
    check(history == if (expectMoved) completed else emptySet()) { "Unexpected persisted demo script history: $history" }
    println("Issue → Project ${phase.title}: completed=${history.sorted()}; move executions=$moveRuns; observer executions=$observerRuns")
    for ((issue, project) in expected) println("$issue -> $project")
}

private fun TransientEntityStoreImpl.checkApplicationLinks(expected: Map<String, String>) = transactional {
    val assignments = Issue.all().toList().associate { it.name to it.project?.name }
    val members = Project.all().toList().associate { project ->
        project.name to project.issues.toList().map { it.name }.toSet()
    }
    check(assignments == expected && members == memberships(expected)) {
        "Stored DNQ relationship differs: assignments=$assignments, memberships=$members"
    }
}

private fun MigrationRows.checkScriptLinks(expected: Map<String, String>) {
    val (projectLink, issuesLink) = projectMembership
    val assignments = rows("Issue").associate { it.requireText("name") to it.linkedRow(projectLink)?.requireText("name") }
    val members = rows("Project").associate { project ->
        project.requireText("name") to project.linkedRows(issuesLink).map { it.requireText("name") }.toSet()
    }
    check(assignments == expected && members == memberships(expected)) {
        "Migration script saw unexpected links: assignments=$assignments, memberships=$members"
    }
}

private fun memberships(assignments: Map<String, String>): Map<String, Set<String>> =
    assignments.entries.groupBy({ it.value }, { it.key }).mapValues { it.value.toSet() }

private fun readIssueProjectHistory(base: Path): Set<String> = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    val issues = tx.query("select name from Issue order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    val installedProjects = tx.query("select name from Project order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    check(issues == seeded.keys.sorted() && installedProjects == projects) { "Incomplete Issue → Project demo seed" }
    session.completedDemoScripts()
}

class Project(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<Project>()

    var name by xdRequiredStringProp()
    val issues: XdMutableQuery<Issue> by xdLink0_N(Issue::project)
}

class Issue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<Issue>()

    var name by xdRequiredStringProp()
    var project: Project? by xdLink0_1(Project::issues)
}
