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
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "watchers"
private const val SEED_MARKER = "xd-1293-watchers-demo"
private const val ISSUE = "ISSUE-42"
private const val WATCHER = "Ada"
private const val REMOVE = "remove-watcher-from-issue-42"
private const val OBSERVE = "check-issue-42-watchers"
private const val ADD = "add-cam-to-issue-42-watchers"
private const val OBSERVE_ADD = "check-issue-42-watcher-addition"
private val watchers = listOf(WATCHER, "Bea", "Cam")
private val seeded = mapOf(ISSUE to setOf(WATCHER, "Bea"), "ISSUE-99" to setOf(WATCHER, "Cam"))
private val removed = seeded + (ISSUE to setOf("Bea"))
private val added = removed + (ISSUE to setOf("Bea", "Cam"))
private val afterRemoval = setOf(REMOVE, OBSERVE)
private val afterAddition = afterRemoval + setOf(ADD, OBSERVE_ADD)
private val watcherMembership = bidirectional(zeroOrMany("Issue", "watchers"), zeroOrMany("Watcher", "watchedIssues"))

internal fun runWatchersDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(WatchIssue)
    XdModel.registerNode(Watcher)
    val create = phase == DemoPhase.CREATE
    val removing = phase == DemoPhase.MIGRATE
    val adding = phase == DemoPhase.LATEST || phase == DemoPhase.FAIL
    val fail = if (phase == DemoPhase.FAIL) IllegalStateException("Demo failure after observing the added watcher") else null
    val before = if (create) emptySet() else readWatchersHistory(base)
    val repeatAfterAddition = phase == DemoPhase.REPEAT && before == afterAddition
    check(when (phase) {
        DemoPhase.CREATE, DemoPhase.MIGRATE -> before.isEmpty()
        DemoPhase.LATEST, DemoPhase.FAIL -> before == afterRemoval
        DemoPhase.REPEAT -> before == afterRemoval || before == afterAddition
    }) { "Unexpected script history for the selected watchers launch" }

    var removals = 0
    var additions = 0
    var observations = 0
    val includesAddition = adding || repeatAfterAddition
    val scripts = if (create) emptyList() else buildList {
        add(MigrationScript(REMOVE) {
            check(removing && ++removals == 1) { "Unexpected execution of '$REMOVE'" }
            checkWatcherLinks(seeded)
            val issue = rows("Issue").single { it.requireText("name") == ISSUE }
            val watcher = rows("Watcher").single { it.requireText("name") == WATCHER }
            issue.removeLink(watcherMembership.forward, watcher)
        })
        add(MigrationScript(OBSERVE) {
            check(removing && ++observations == 1) { "Unexpected execution of '$OBSERVE'" }
            checkWatcherLinks(removed)
        })
        if (includesAddition) {
            add(MigrationScript(ADD) {
                check(adding && ++additions == 1) { "Unexpected execution of '$ADD'" }
                checkWatcherLinks(removed)
                val issue = rows("Issue").single { it.requireText("name") == ISSUE }
                val cam = rows("Watcher").single { it.requireText("name") == "Cam" }
                issue.addLink(watcherMembership.forward, cam)
            })
            add(MigrationScript(OBSERVE_ADD) {
                check(adding && ++observations == 1) { "Unexpected execution of '$OBSERVE_ADD'" }
                checkWatcherLinks(added)
                if (fail != null) throw fail
            })
        }
    }

    val expectAddition = phase == DemoPhase.LATEST || repeatAfterAddition
    val expected = if (create) seeded else if (expectAddition) added else removed
    val mode = if (create) CREATE_ONLY else OPEN_EXISTING
    if (fail != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, mode, scripts) { error("Startup released the application after failure") }
        }.exceptionOrNull() ?: error("Startup did not fail after the addition")
        if (generateSequence(failure) { it.cause }.none { it === fail }) throw failure
        withDemoStore(base, DATABASE, OPEN_EXISTING) { it.checkApplicationWatchers(expected) }
    } else {
        withDemoStore(base, DATABASE, mode, scripts) { store ->
            if (create) store.transactional {
                val byName = watchers.associateWith { label -> Watcher.new { name = label } }
                for ((number, links) in seeded) WatchIssue.new {
                    name = number
                    links.forEach { this.watchers.add(byName.getValue(it)) }
                }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            store.checkApplicationWatchers(expected)
        }
    }
    val expectedRemovalRuns = if (removing) 1 else 0
    val expectedAdditionRuns = if (adding) 1 else 0
    check(removals == expectedRemovalRuns && additions == expectedAdditionRuns &&
        observations == expectedRemovalRuns + expectedAdditionRuns) { "Unexpected script execution counts" }
    val history = readWatchersHistory(base)
    val expectedIds = if (create) emptySet() else if (expectAddition) afterAddition else afterRemoval
    check(history == expectedIds) { "Unexpected persisted demo script history: $history" }
    val launch = if (repeatAfterAddition) "V3 repeat" else phase.title
    val addCount = if (includesAddition) "; addition executions=$additions" else ""
    println("Many-to-many watchers $launch: completed=${history.sorted()}; removal executions=$removals$addCount; observer executions=$observations")
    for ((issue, members) in expected) println("$issue -> ${members.sorted()}")
}

private fun TransientEntityStoreImpl.checkApplicationWatchers(expected: Map<String, Set<String>>) = transactional {
    val byIssue = WatchIssue.all().toList().associate { issue ->
        issue.name to issue.watchers.toList().map { it.name }.toSet()
    }
    val byWatcher = Watcher.all().toList().associate { watcher ->
        watcher.name to watcher.watchedIssues.toList().map { it.name }.toSet()
    }
    check(byIssue == expected && byWatcher == invert(expected)) {
        "Stored DNQ memberships differ: issues=$byIssue, watchers=$byWatcher"
    }
}

private fun MigrationRows.checkWatcherLinks(expected: Map<String, Set<String>>) {
    val (watchersLink, issuesLink) = watcherMembership
    val byIssue = rows("Issue").associate { issue ->
        issue.requireText("name") to issue.linkedRows(watchersLink).map { it.requireText("name") }.toSet()
    }
    val byWatcher = rows("Watcher").associate { watcher ->
        watcher.requireText("name") to watcher.linkedRows(issuesLink).map { it.requireText("name") }.toSet()
    }
    check(byIssue == expected && byWatcher == invert(expected)) {
        "Migration script saw unexpected memberships: issues=$byIssue, watchers=$byWatcher"
    }
}

private fun invert(assignments: Map<String, Set<String>>): Map<String, Set<String>> =
    watchers.associateWith { watcher ->
        buildSet { for ((issue, peers) in assignments) if (watcher in peers) add(issue) }
    }

private fun readWatchersHistory(base: Path): Set<String> = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    val issues = tx.query("select name from Issue order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    val installedWatchers = tx.query("select name from Watcher order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    check(issues == seeded.keys.sorted() && installedWatchers == watchers) { "Incomplete watchers demo seed" }
    session.completedDemoScripts()
}

class Watcher(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<Watcher>()

    var name by xdRequiredStringProp()
    val watchedIssues: XdMutableQuery<WatchIssue> by xdLink0_N(WatchIssue::watchers)
}

class WatchIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<WatchIssue>("Issue")

    var name by xdRequiredStringProp()
    val watchers: XdMutableQuery<Watcher> by xdLink0_N(Watcher::watchedIssues)
}
