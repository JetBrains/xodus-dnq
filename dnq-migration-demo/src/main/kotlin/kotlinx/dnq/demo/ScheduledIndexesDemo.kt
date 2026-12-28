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
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.requiredOne
import kotlinx.dnq.query.and
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "scheduled-indexes"
private const val MARKER = "xd-1293-two-native-indexes"
private const val ASSIGN = "assign-project-and-scope"
private const val REPAIR = "split-project-scope"
private const val REVIEW_INDEX = "Issue_out_Issue__reviewer_link_scope_unique"
private const val PROJECT_INDEX = "Issue_out_Issue__project_link_scope_unique"
private val projectLink = directed(requiredOne("Issue", "project"), "Project")

internal fun runScheduledIndexesDemo(base: Path, phase: IndexRecoveryPhase) {
    XdModel.registerNodes(Reviewer, IndependentLinkProject)
    if (phase == IndexRecoveryPhase.SEED) {
        XdModel.registerNode(ReviewIssue)
        withDemoStore(base, DATABASE, CREATE_ONLY) { store ->
            store.transactional {
                IndependentLinkProject.new { name = "Core" }
                for ((key, label) in listOf("ISSUE-42" to "Kai", "ISSUE-17" to "Sam")) {
                    val person = Reviewer.new { name = label }
                    ReviewIssue.new { name = key; reviewer = person }
                }
                MigrationDemoSeed.new { fingerprint = MARKER }
            }
        }
        println("Seeded two issues with different reviewers; neither project link nor scope exists")
        return
    }

    XdModel.registerNode(ScheduledIssue)
    val firstIndex = readSeededDemo(base, DATABASE, MARKER) { session ->
        val history = session.completedDemoScripts()
        val first = session.sharedContext.indexManager.getIndex(session, REVIEW_INDEX)
        if (phase == IndexRecoveryPhase.PREPARE) {
            check(history.isEmpty() && first == null) { "Expected the original seed before the first upgrade" }
        } else {
            check(ASSIGN in history && first != null) { "Run prepare first" }
            if (phase == IndexRecoveryPhase.REPAIR) {
                check(REPAIR !in history && !session.schema.indexExists(PROJECT_INDEX))
                println("Backfill committed; first index ${first.indexId} survived the duplicate project key")
            }
        }
        first?.indexId
    }
    val executed = mutableListOf<String>()
    val scripts = buildList {
        add(MigrationScript(ASSIGN) {
            check(phase == IndexRecoveryPhase.PREPARE) { "Backfill replayed" }
            executed += ASSIGN
            val core = rows("Project").single()
            for (issue in rows("Issue")) {
                issue.setLink(projectLink, core)
                issue.writeValue("scope", Int::class, 1)
            }
        })
        if (phase != IndexRecoveryPhase.PREPARE) add(MigrationScript(REPAIR) {
            check(phase == IndexRecoveryPhase.REPAIR) { "Repair replayed or ran during ordinary open" }
            executed += REPAIR
            val issue = rows("Issue").single { it.requireText("name") == "ISSUE-17" }
            check(issue.value("scope", Int::class) == 1)
            issue.writeValue("scope", Int::class, 2)
        })
    }
    val mode = if (phase == IndexRecoveryPhase.OPEN) OPEN_EXISTING else MIGRATE_EXISTING
    withDemoStore(base, DATABASE, mode, scripts) { store ->
        check(phase != IndexRecoveryPhase.PREPARE) { "The duplicate project key must block startup" }
        store.transactional(readonly = true) {
            val project = IndependentLinkProject.all().toList().single()
            val reviewers = Reviewer.all().toList().associateBy { it.name }
            withDemoNativeLinkReads {
                GremlinQueryCollector.withCollection {
                    for ((label, scope, key) in listOf(Triple("Kai", 1, "ISSUE-42"), Triple("Sam", 2, "ISSUE-17"))) {
                        val reviewer = reviewers.getValue(label)
                        val start = GremlinQueryCollector.snapshot()
                        val byReviewer = ScheduledIssue.filter { (it.reviewer eq reviewer) and (it.scope eq scope) }.toList().single()
                        val byProject = ScheduledIssue.filter { (it.project eq project) and (it.scope eq scope) }.toList().single()
                        check(byReviewer.xdId == byProject.xdId && byProject.name == key)
                        for (index in listOf(REVIEW_INDEX, PROJECT_INDEX)) {
                            check(GremlinQueryCollector.countSince(start) { it == "NativeLinkIndex($index)" } == 1)
                        }
                        println("$label / ${project.name} / $scope -> $key via both native indexes")
                    }
                }
            }
        }
    }
    check(executed == if (phase == IndexRecoveryPhase.REPAIR) listOf(REPAIR) else emptyList())
    readSeededDemo(base, DATABASE, MARKER) { session ->
        check(session.completedDemoScripts() == setOf(ASSIGN, REPAIR))
        check(session.sharedContext.indexManager.getIndex(session, REVIEW_INDEX)?.indexId == checkNotNull(firstIndex))
    }
    println("Reused reviewer index $firstIndex; executed=$executed")
}

class ScheduledIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ScheduledIssue>("Issue") {
        override val compositeIndices = listOf(
            listOf(ScheduledIssue::reviewer, ScheduledIssue::scope),
            listOf(ScheduledIssue::project, ScheduledIssue::scope),
        )
    }
    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(Reviewer)
    var project by xdLink1(IndependentLinkProject)
    var scope by xdRequiredIntProp()
}
