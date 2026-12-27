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

import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationRows
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.optionalOne
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "reviews"
private const val SEED_MARKER = "xd-1293-one-way-reviewer-demo"
private const val ISSUE = "ISSUE-42"
private const val OLD_REVIEWER = "Kai"
private const val NEW_REVIEWER = "Sam"
private const val MOVE = "reassign-reviewer"
private const val OBSERVE = "check-reviewer-reassignment"
private val reviewers = listOf(OLD_REVIEWER, NEW_REVIEWER)
private val seeded = mapOf("ISSUE-00" to null, "ISSUE-17" to OLD_REVIEWER, ISSUE to OLD_REVIEWER, "ISSUE-99" to NEW_REVIEWER)
private val moved = seeded + (ISSUE to NEW_REVIEWER)
private val reviewerLink = directed(optionalOne("Issue", "reviewer"), "Reviewer")

internal fun runDirectedReviewerDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(ReviewIssue)
    XdModel.registerNode(Reviewer)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    val completed = setOf(MOVE, OBSERVE)
    if (!create) {
        check(readReviewerHistory(base) == if (repeat) completed else emptySet()) {
            "Unexpected script history for the selected one-way reviewer launch"
        }
    }

    var moveRuns = 0
    var observerRuns = 0
    val scripts = if (create) emptyList() else listOf(
        MigrationScript(MOVE) {
            check(!repeat && ++moveRuns == 1) { "Unexpected execution of '$MOVE'" }
            checkReviewerLinks(seeded)
            val issue = rows("Issue").single { it.requireText("name") == ISSUE }
            val reviewer = rows("Reviewer").single { it.requireText("name") == NEW_REVIEWER }
            issue.setLink(reviewerLink, reviewer)
        },
        MigrationScript(OBSERVE) {
            check(!repeat && ++observerRuns == 1) { "Unexpected execution of '$OBSERVE'" }
            checkReviewerLinks(moved)
        },
    )

    val expected = if (create) seeded else moved
    val mode = if (create) CREATE_ONLY else OPEN_EXISTING
    withDemoStore(base, DATABASE, mode, scripts) { store ->
        store.transactional {
            if (create) {
                val byName = reviewers.associateWith { label -> Reviewer.new { name = label } }
                for ((number, label) in seeded) {
                    ReviewIssue.new { name = number; reviewer = label?.let(byName::getValue) }
                }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            val actual = ReviewIssue.all().toList().associate { it.name to it.reviewer?.name }
            check(actual == expected) { "Stored DNQ reviewer links differ: $actual" }
        }
    }

    val expectedRuns = if (phase == DemoPhase.MIGRATE) 1 else 0
    check(moveRuns == expectedRuns && observerRuns == expectedRuns) { "Unexpected script execution counts" }
    val history = readReviewerHistory(base)
    check(history == if (create) emptySet() else completed) { "Unexpected persisted demo script history: $history" }
    println("One-way reviewer ${phase.title}: completed=${history.sorted()}; move executions=$moveRuns; observer executions=$observerRuns")
    for ((issue, reviewer) in expected) println("$issue -> ${reviewer ?: "unassigned"}")
}

private fun MigrationRows.checkReviewerLinks(expected: Map<String, String?>) {
    val actual = rows("Issue").associate { it.requireText("name") to it.linkedRow(reviewerLink)?.requireText("name") }
    check(actual == expected) { "Migration script saw unexpected reviewer assignments: $actual" }
}

private fun readReviewerHistory(base: Path): Set<String> = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    val issues = tx.query("select name from Issue order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    val installedReviewers = tx.query("select name from Reviewer order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    check(issues == seeded.keys.sorted() && installedReviewers == reviewers) { "Incomplete one-way reviewer demo seed" }
    session.completedDemoScripts()
}

class Reviewer(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<Reviewer>()

    var name by xdRequiredStringProp()
}

class ReviewIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ReviewIssue>("Issue")

    var name by xdRequiredStringProp()
    var reviewer: Reviewer? by xdLink0_1(Reviewer)
}
