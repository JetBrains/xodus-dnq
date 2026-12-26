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
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "approvals"
private const val SEED_MARKER = "xd-1293-one-to-one-approval-demo"
private const val ISSUE = "ISSUE-42"
private const val DISPLACED_ISSUE = "ISSUE-99"
private const val DESTINATION = "Bea"
private const val MOVE = "replace-issue-42-approval"
private const val OBSERVE = "check-issue-42-approval-replacement"
private val approvers = listOf("Ada", DESTINATION, "Cam")
private val seeded: Map<String, String?> = mapOf("ISSUE-17" to "Cam", ISSUE to "Ada", DISPLACED_ISSUE to DESTINATION)
private val moved = seeded + mapOf(ISSUE to DESTINATION, DISPLACED_ISSUE to null)
private val completed = setOf(MOVE, OBSERVE)

internal fun runOneToOneApprovalDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(ApprovalIssue)
    XdModel.registerNode(Approver)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    val fail = if (phase == DemoPhase.FAIL) IllegalStateException("Demo failure after observing displaced approval") else null
    if (!create) check(readApprovalHistory(base) == if (repeat) completed else emptySet()) {
        "Unexpected script history for the selected approval launch"
    }

    val approval = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
    fun MigrationRows.checkApprovalLinks(expected: Map<String, String?>) {
        val (approver, issue) = approval
        val byIssue = rows("Issue").associate { it.requireText("name") to it.linkedRow(approver)?.requireText("name") }
        val byApprover = rows("Approver").associate { it.requireText("name") to it.linkedRow(issue)?.requireText("name") }
        check(byIssue == expected && byApprover == invert(expected)) {
            "Migration script saw unexpected approval pairs: issues=$byIssue, approvers=$byApprover"
        }
    }

    var moveRuns = 0
    var observerRuns = 0
    val scripts = if (create) emptyList() else listOf(
        MigrationScript(MOVE) {
            check(!repeat && ++moveRuns == 1) { "Unexpected execution of '$MOVE'" }
            checkApprovalLinks(seeded)
            val issue = rows("Issue").single { it.requireText("name") == ISSUE }
            val approver = rows("Approver").single { it.requireText("name") == DESTINATION }
            issue.setLink(approval.forward, approver)
        },
        MigrationScript(OBSERVE) {
            check(!repeat && ++observerRuns == 1) { "Unexpected execution of '$OBSERVE'" }
            checkApprovalLinks(moved)
            if (fail != null) throw fail
        },
    )

    val expectMove = !create && fail == null
    val expected = if (expectMove) moved else seeded
    if (fail != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, OPEN_EXISTING, scripts) { error("Startup released the application after failure") }
        }.exceptionOrNull() ?: error("Startup did not fail after the replacement")
        if (generateSequence(failure) { it.cause }.none { it === fail }) throw failure
        withDemoStore(base, DATABASE, OPEN_EXISTING) { it.checkApplicationApprovals(expected) }
    } else {
        withDemoStore(base, DATABASE, if (create) CREATE_ONLY else OPEN_EXISTING, scripts) { store ->
            if (create) store.transactional {
                val byName = approvers.associateWith { label -> Approver.new { name = label } }
                for ((number, label) in seeded) ApprovalIssue.new { name = number; approver = label?.let(byName::getValue) }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            store.checkApplicationApprovals(expected)
        }
    }
    val expectedRuns = if (phase == DemoPhase.MIGRATE || fail != null) 1 else 0
    check(moveRuns == expectedRuns && observerRuns == expectedRuns) { "Unexpected script execution counts" }
    val history = readApprovalHistory(base)
    check(history == if (expectMove) completed else emptySet()) { "Unexpected persisted approval history: $history" }
    println("One-to-one approval ${phase.title}: completed=${history.sorted()}; move executions=$moveRuns; observer executions=$observerRuns")
    for ((issue, approver) in expected) println("$issue -> ${approver ?: "unassigned"}")
}

private fun TransientEntityStoreImpl.checkApplicationApprovals(expected: Map<String, String?>) = transactional {
    val byIssue = ApprovalIssue.all().toList().associate { it.name to it.approver?.name }
    val byApprover = Approver.all().toList().associate { it.name to it.issue?.name }
    check(byIssue == expected && byApprover == invert(expected)) {
        "Stored approval pairs differ: issues=$byIssue, approvers=$byApprover"
    }
}

private fun invert(assignments: Map<String, String?>): Map<String, String?> =
    approvers.associateWith { approver -> assignments.entries.singleOrNull { it.value == approver }?.key }

private fun readApprovalHistory(base: Path): Set<String> = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    val issues = tx.query("select name from Issue order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    val installedApprovers = tx.query("select name from Approver order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    check(issues == seeded.keys.sorted() && installedApprovers == approvers) { "Incomplete one-to-one approval demo seed" }
    session.completedDemoScripts()
}

class Approver(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<Approver>()

    var name by xdRequiredStringProp()
    var issue: ApprovalIssue? by xdLink0_1(ApprovalIssue::approver)
}

class ApprovalIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ApprovalIssue>("Issue")

    var name by xdRequiredStringProp()
    var approver: Approver? by xdLink0_1(Approver::issue)
}
