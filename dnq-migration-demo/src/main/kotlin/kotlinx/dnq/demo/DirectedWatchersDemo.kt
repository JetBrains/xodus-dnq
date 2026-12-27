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
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "subscriptions"
private const val SEED_MARKER = "xd-1293-directed-collection-demo"
private const val ISSUE = "ISSUE-42"
private const val ADD = "add-cam-to-issue-42"
private const val CHECK_ADD = "check-issue-42-subscription-addition"
private const val REMOVE = "remove-ada-from-issue-42"
private const val CHECK_REMOVE = "check-issue-42-subscription-removal"
private val watchers = listOf("Ada", "Bea", "Cam")
private val seeded = mapOf(ISSUE to setOf("Ada", "Bea"), "ISSUE-99" to setOf("Ada", "Cam"))
private val added = seeded + (ISSUE to setOf("Ada", "Bea", "Cam"))
private val removed = seeded + (ISSUE to setOf("Bea", "Cam"))
private val afterAdd = setOf(ADD, CHECK_ADD)
private val afterRemove = afterAdd + setOf(REMOVE, CHECK_REMOVE)
private val subscriptions = directed(zeroOrMany("Issue", "watchers"), "Watcher")

internal fun runDirectedWatchersDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(SubscriptionIssue)
    XdModel.registerNode(Subscriber)
    val create = phase == DemoPhase.CREATE
    val adding = phase == DemoPhase.MIGRATE
    val repeat = phase == DemoPhase.REPEAT
    val fail = if (phase == DemoPhase.FAIL) IllegalStateException("Deliberate failure after observing the removal") else null
    val beforeIds = when (phase) {
        DemoPhase.CREATE, DemoPhase.MIGRATE -> emptySet()
        DemoPhase.FAIL, DemoPhase.LATEST -> afterAdd
        DemoPhase.REPEAT -> afterRemove
    }
    if (!create) check(readSubscriptionHistory(base) == beforeIds) {
        "Unexpected script history for the selected directed collection launch"
    }

    var addRuns = 0
    var removeRuns = 0
    var observerRuns = 0
    val scripts = if (create) emptyList() else buildList {
        add(MigrationScript(ADD) {
            check(adding && ++addRuns == 1) { "Unexpected execution of '$ADD'" }
            checkMembership(seeded)
            val issue = rows("Issue").single { it.requireText("name") == ISSUE }
            val cam = rows("Watcher").single { it.requireText("name") == "Cam" }
            issue.addLink(subscriptions, cam)
        })
        add(MigrationScript(CHECK_ADD) {
            check(adding && ++observerRuns == 1) { "Unexpected execution of '$CHECK_ADD'" }
            checkMembership(added)
        })
        if (!adding) {
            add(MigrationScript(REMOVE) {
                check(!repeat && ++removeRuns == 1) { "Unexpected execution of '$REMOVE'" }
                checkMembership(added)
                val issue = rows("Issue").single { it.requireText("name") == ISSUE }
                val ada = rows("Watcher").single { it.requireText("name") == "Ada" }
                issue.removeLink(subscriptions, ada)
            })
            add(MigrationScript(CHECK_REMOVE) {
                check(!repeat && ++observerRuns == 1) { "Unexpected execution of '$CHECK_REMOVE'" }
                checkMembership(removed)
                if (fail != null) throw fail
            })
        }
    }
    val expected = when (phase) {
        DemoPhase.CREATE -> seeded
        DemoPhase.MIGRATE, DemoPhase.FAIL -> added
        DemoPhase.LATEST, DemoPhase.REPEAT -> removed
    }
    if (fail != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, OPEN_EXISTING, scripts) { error("Startup released the application after failure") }
        }.exceptionOrNull() ?: error("Startup did not fail after the removal")
        if (generateSequence(failure) { it.cause }.none { it === fail }) throw failure
        withDemoStore(base, DATABASE, OPEN_EXISTING) { it.checkApplicationMembership(expected) }
    } else {
        withDemoStore(base, DATABASE, if (create) CREATE_ONLY else OPEN_EXISTING, scripts) { store ->
            if (create) store.transactional {
                val byName = watchers.associateWith { label -> Subscriber.new { name = label } }
                for ((number, links) in seeded) SubscriptionIssue.new {
                    name = number
                    links.forEach { this.watchers.add(byName.getValue(it)) }
                }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            store.checkApplicationMembership(expected)
        }
    }

    val expectedAdd = if (adding) 1 else 0
    val expectedRemove = if (phase == DemoPhase.LATEST || fail != null) 1 else 0
    check(addRuns == expectedAdd && removeRuns == expectedRemove && observerRuns == expectedAdd + expectedRemove) {
        "Unexpected script execution counts"
    }
    val completed = readSubscriptionHistory(base)
    val expectedIds = when (phase) {
        DemoPhase.CREATE -> emptySet()
        DemoPhase.MIGRATE, DemoPhase.FAIL -> afterAdd
        DemoPhase.LATEST, DemoPhase.REPEAT -> afterRemove
    }
    check(completed == expectedIds) { "Unexpected persisted script history: $completed" }
    val launch = if (repeat) "V3 repeat" else phase.title
    println("Directed watchers $launch: completed=${completed.sorted()}; add executions=$addRuns; removal executions=$removeRuns; observer executions=$observerRuns")
    for ((issue, members) in expected) println("$issue -> ${members.sorted()}")
}

private fun MigrationRows.checkMembership(expected: Map<String, Set<String>>) {
    val actual = rows("Issue").associate { issue ->
        issue.requireText("name") to issue.linkedRows(subscriptions).map { it.requireText("name") }.toSet()
    }
    check(actual == expected) { "Migration script saw unexpected directed memberships: $actual" }
}

private fun TransientEntityStoreImpl.checkApplicationMembership(expected: Map<String, Set<String>>) = transactional {
    val actual = SubscriptionIssue.all().toList().associate { issue ->
        issue.name to issue.watchers.toList().map { it.name }.toSet()
    }
    check(actual == expected) { "Stored DNQ memberships differ: $actual" }
}

private fun readSubscriptionHistory(base: Path): Set<String> = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    val issues = tx.query("select name from Issue order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    val installedWatchers = tx.query("select name from Watcher order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    check(issues == seeded.keys.sorted() && installedWatchers == watchers) { "Incomplete directed collection demo seed" }
    session.completedDemoScripts()
}

class Subscriber(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<Subscriber>("Watcher")

    var name by xdRequiredStringProp()
}

class SubscriptionIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<SubscriptionIssue>("Issue")

    var name by xdRequiredStringProp()
    val watchers: XdMutableQuery<Subscriber> by xdLink0_N(Subscriber)
}
