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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationHistoricalDirectedLink
import kotlinx.dnq.migration.MigrationLinkCollection
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "mixed-links"
private const val MARKER = "xd-1293-mixed-links"
private const val ASSIGN = "assign-project-and-review-team"
private const val SUMMARIZE = "summarize-review-team"
private val completed = setOf(ASSIGN, SUMMARIZE)
private val before = mapOf("ISSUE-42" to "Kai / - / Ada, Bea", "ISSUE-17" to "Sam / - / Bea, Cam")
private val after = before + ("ISSUE-42" to "Sam / Core / Ada, Cam")

private fun summary(reviewer: String?, project: String?, watchers: List<String>) =
    "${reviewer ?: "-"} / ${project ?: "-"} / ${watchers.sorted().joinToString()}"

internal fun runMixedLinksDemo(base: Path, phase: DemoPhase) {
    val create = phase == DemoPhase.CREATE
    val v2 = phase == DemoPhase.MIGRATE
    val previous = if (create) emptySet() else readMixedState(base)
    when (phase) {
        DemoPhase.CREATE, DemoPhase.MIGRATE -> check(previous.isEmpty())
        DemoPhase.FAIL, DemoPhase.LATEST -> check(previous.isEmpty() || previous == setOf(ASSIGN))
        DemoPhase.REPEAT -> check(previous == completed)
    }
    XdModel.registerNodes(Reviewer, IndependentLinkProject, Subscriber)
    XdModel.registerNode(when {
        create -> MixedIssueV1
        v2 -> MixedIssueV2
        else -> MixedIssueV3
    })
    val abort = if (phase == DemoPhase.FAIL) IllegalStateException("Abort after writing the mixed-link summary") else null
    val ran = mutableListOf<String>()
    val scripts = buildList {
        if (create) return@buildList
        add(MigrationScript(ASSIGN) {
            ran += ASSIGN
            val reviewer = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
            val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
            val watchers = MigrationLinkCollection("Issue", "watchers", "Watcher")
            val issue = rows("Issue").single { it.requireText("name") == "ISSUE-42" }
            issue.setLink(reviewer, rows("Reviewer").single { it.requireText("name") == "Sam" })
            issue.setLink(project, rows("Project").single())
            val members = rows("Watcher").associateBy { it.requireText("name") }
            issue.addLink(watchers, members.getValue("Cam"))
            issue.removeLink(watchers, members.getValue("Bea"))
        })
        if (!v2) add(MigrationScript(SUMMARIZE) {
            ran += SUMMARIZE
            val reviewer = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
            val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
            val watchers = MigrationLinkCollection("Issue", "watchers", "Watcher")
            for (issue in rows("Issue")) {
                val text = summary(issue.linkedRow(reviewer)?.requireText("name"), issue.linkedRow(project)?.requireText("name"),
                    issue.linkedRows(watchers).map { it.requireText("name") })
                check(text == after.getValue(issue.requireText("name"))) { "Unexpected pending assignments: $text" }
                issue.writeText("summary", text)
            }
            if (abort != null) throw abort
        })
    }
    if (abort != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, OPEN_EXISTING, scripts) { error("Failed migration released services") }
        }.exceptionOrNull() ?: error("Expected the V3 migration to abort")
        if (generateSequence(failure) { it.cause }.none { it === abort }) throw failure
    } else {
        withDemoStore(base, DATABASE, if (create) CREATE_ONLY else OPEN_EXISTING, scripts) { store ->
            store.transactional {
                when {
                    create -> {
                        val kai = Reviewer.new { name = "Kai" }
                        val sam = Reviewer.new { name = "Sam" }
                        IndependentLinkProject.new { name = "Core" }
                        val ada = Subscriber.new { name = "Ada" }
                        val bea = Subscriber.new { name = "Bea" }
                        val cam = Subscriber.new { name = "Cam" }
                        MixedIssueV1.new { name = "ISSUE-42"; reviewer = kai; watchers.add(ada); watchers.add(bea) }
                        MixedIssueV1.new { name = "ISSUE-17"; reviewer = sam; watchers.add(bea); watchers.add(cam) }
                        MigrationDemoSeed.new { fingerprint = MARKER }
                    }
                    v2 -> check(MixedIssueV2.all().toList().associate { issue ->
                        issue.name to summary(issue.reviewer?.name, issue.project?.name, issue.watchers.toList().map { it.name })
                    } == after)
                    else -> check(MixedIssueV3.all().toList().associate { issue ->
                        check(issue.summary == summary(issue.reviewer?.name, issue.project?.name, issue.watchers.toList().map { it.name }))
                        issue.name to issue.summary
                    } == after)
                }
            }
        }
    }
    val expected = scripts.map { it.id }
    check(ran == expected.filterNot { it in previous }) { "Unexpected executions: $ran" }
    val persisted = readMixedState(base)
    check(persisted == if (abort == null) expected.toSet() else previous)
    println("Mixed links ${if (phase == DemoPhase.REPEAT) "V3 repeat" else phase.title}: ran=$ran; completed=$persisted")
    for ((name, value) in if (ASSIGN in persisted) after else before) println("$name -> $value")
}

/** Inspect the committed state independently of the model, including after a failed launch. */
private fun readMixedState(base: Path) = readSeededDemo(base, DATABASE, MARKER) { session ->
    val ids = session.completedDemoScripts()
    val assigned = ASSIGN in ids
    val finalized = SUMMARIZE in ids
    check((session.schema.getClass("project_link") != null) == assigned)
    val property = session.schema.getClass("Issue").getProperty("summary")
    check((property?.isMandatory == true) == finalized && (property?.isNotNull == true) == finalized)
    fun rows(type: String) = session.activeTransaction.query("select from $type").use { results ->
        results.entityStream().iterator().asSequence().map { it as EntityImpl }.toList()
    }
    val names: Map<RID, String> = listOf("Reviewer", "Project", "Watcher").flatMap(::rows).associate {
        it.identity to checkNotNull(it.getProperty<String>("name"))
    }
    val values = rows("Issue").associate { issue ->
        fun targets(field: String): List<String> {
            val bag = issue.rawEntries.singleOrNull { it.key == "out_${field}_link" && it.value.exists() }?.value?.value as? LinkBag
            return bag?.iterator()?.asSequence()?.map { names.getValue(it.secondaryRid()) }?.toList().orEmpty()
        }
        val result = summary(targets("reviewer").single(), targets("project").singleOrNull(), targets("watchers"))
        check(issue.getProperty<String>("summary") == if (finalized) result else null)
        checkNotNull(issue.getProperty<String>("name")) to result
    }
    check(values == if (assigned) after else before) { "Unexpected committed assignments: $values" }
    ids
}

internal fun compareMixedLinks(direct: Path, stepped: Path) {
    check(readMixedState(direct) == completed && readMixedState(stepped) == completed)
    println("V1 → V3 matches V1 → V2 → V3: same reviewer, project, watchers, required summaries and completed IDs")
}

class MixedIssueV1(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<MixedIssueV1>("Issue")
    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(Reviewer)
    val watchers by xdLink0_N(Subscriber)
}

class MixedIssueV2(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<MixedIssueV2>("Issue")
    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(Reviewer)
    var project by xdLink0_1(IndependentLinkProject)
    val watchers by xdLink0_N(Subscriber)
}

class MixedIssueV3(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<MixedIssueV3>("Issue")
    var name by xdRequiredStringProp()
    var reviewer by xdLink0_1(Reviewer)
    var project by xdLink0_1(IndependentLinkProject)
    val watchers by xdLink0_N(Subscriber)
    var summary by xdRequiredStringProp()
}
