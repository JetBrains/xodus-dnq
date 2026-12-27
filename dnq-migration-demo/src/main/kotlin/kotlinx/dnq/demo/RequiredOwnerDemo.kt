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

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationRows
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.requiredOne
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "owners"
private const val SEED_MARKER = "xd-1293-required-owner-demo"
private const val ISSUE = "ISSUE-42"
private const val OLD_OWNER = "Kai"
private const val NEW_OWNER = "Sam"
private const val MOVE = "reassign-required-owner"
private const val OBSERVE = "check-required-owner-reassignment"
private val owners = listOf(OLD_OWNER, NEW_OWNER)
private val seeded = mapOf("ISSUE-17" to OLD_OWNER, ISSUE to OLD_OWNER, "ISSUE-99" to NEW_OWNER)
private val moved = seeded + (ISSUE to NEW_OWNER)
private val ownerLink = directed(requiredOne("Issue", "owner"), "Owner")

internal fun runRequiredOwnerDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(OwnedIssue)
    XdModel.registerNode(IssueOwner)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    val completed = setOf(MOVE, OBSERVE)
    if (!create) {
        check(readRequiredOwnerHistory(base) == if (repeat) completed else emptySet()) {
            "Unexpected script history for the selected required-owner launch"
        }
    }

    var moveRuns = 0
    var observerRuns = 0
    val scripts = if (create) emptyList() else listOf(
        MigrationScript(MOVE) {
            check(!repeat && ++moveRuns == 1) { "Unexpected execution of '$MOVE'" }
            checkOwnerLinks(seeded)
            val issue = rows("Issue").single { it.requireText("name") == ISSUE }
            val owner = rows("Owner").single { it.requireText("name") == NEW_OWNER }
            issue.setLink(ownerLink, owner)
        },
        MigrationScript(OBSERVE) {
            check(!repeat && ++observerRuns == 1) { "Unexpected execution of '$OBSERVE'" }
            checkOwnerLinks(moved)
        },
    )

    val expected = if (create) seeded else moved
    val mode = if (create) CREATE_ONLY else OPEN_EXISTING
    withDemoStore(base, DATABASE, mode, scripts) { store ->
        store.transactional {
            if (create) {
                val byName = owners.associateWith { label -> IssueOwner.new { name = label } }
                for ((number, label) in seeded) OwnedIssue.new { name = number; owner = byName.getValue(label) }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            val actual = OwnedIssue.all().toList().associate { it.name to it.owner.name }
            check(actual == expected) { "Stored DNQ required owners differ: $actual" }
        }
    }
    val expectedRuns = if (phase == DemoPhase.MIGRATE) 1 else 0
    check(moveRuns == expectedRuns && observerRuns == expectedRuns) { "Unexpected script execution counts" }
    val history = readRequiredOwnerHistory(base)
    check(history == if (create) emptySet() else completed) { "Unexpected persisted demo script history: $history" }
    println("Required owner ${phase.title}: completed=${history.sorted()}; move executions=$moveRuns; observer executions=$observerRuns")
    for ((issue, owner) in expected) println("$issue -> $owner")
}

private fun MigrationRows.checkOwnerLinks(expected: Map<String, String>) {
    val actual = rows("Issue").associate { it.requireText("name") to it.linkedRow(ownerLink)?.requireText("name") }
    check(actual == expected) { "Migration script saw unexpected required owners: $actual" }
}

private fun readRequiredOwnerHistory(base: Path): Set<String> = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val issue = checkNotNull(session.schema.getClass("Issue")) { "Missing required-owner demo Issue class" }
    val property = issue.getProperty(Vertex.getEdgeLinkFieldName(Direction.OUT, edgeClassName("owner")))
    check(property != null && property.type == PropertyType.LINKBAG && property.isMandatory && property.isNotNull &&
        property.min == "1" && property.max == "1") { "Stored Issue.owner is not required exactly once" }
    val tx = session.activeTransaction
    val issues = tx.query("select name from Issue order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    val installedOwners = tx.query("select name from Owner order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    check(issues == seeded.keys.sorted() && installedOwners == owners) { "Incomplete required-owner demo seed" }
    session.completedDemoScripts()
}

class IssueOwner(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<IssueOwner>("Owner")

    var name by xdRequiredStringProp()
}

class OwnedIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<OwnedIssue>("Issue")

    var name by xdRequiredStringProp()
    var owner: IssueOwner by xdLink1(IssueOwner)
}
