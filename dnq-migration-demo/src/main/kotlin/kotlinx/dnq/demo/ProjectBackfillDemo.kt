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

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationHistoricalDirectedLink
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "project-backfill"
private const val SEED_MARKER = "xd-1293-project-backfill-demo"
private const val BACKFILL = "backfill-project-by-code"
private const val OBSERVE = "check-project-backfill"
private const val UNMATCHED = "ISSUE-00"
private const val RESOLVED_PROJECT = "web"
private val projectLink = MigrationHistoricalDirectedLink("Issue", "project", "Project")
private val completedScripts = setOf(BACKFILL, OBSERVE)
private val projects = setOf("core", RESOLVED_PROJECT)
private val issueCodes = sortedMapOf(UNMATCHED to "unknown", "ISSUE-17" to "core", "ISSUE-42" to "core", "ISSUE-99" to RESOLVED_PROJECT)
private val backfilled = issueCodes.mapValues { (_, code) -> code.takeIf(projects::contains) }
private val unassigned = issueCodes.mapValues { null }

internal fun runProjectBackfillDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(BackfillProject)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    XdModel.registerNode(if (create) UnlinkedProjectIssue else BackfilledProjectIssue)
    val before = if (create) null else readProjectBackfillState(base)
    if (before != null) {
        check(before.completed == if (repeat) completedScripts else emptySet()) { "Unexpected backfill script history" }
        check(before.links == if (repeat) backfilled else unassigned) { "Unexpected starting project assignments" }
    }

    var executions = 0
    var observations = 0
    val expectedRuns = if (phase == DemoPhase.MIGRATE || phase == DemoPhase.FAIL) 1 else 0
    val injected = if (phase == DemoPhase.FAIL) IllegalStateException("Demo failure after checked project assignments") else null
    val scripts = if (create) emptyList() else projectBackfillScripts(
        onBackfill = { check(++executions == expectedRuns) { "Unexpected backfill execution" } },
        onReadback = {
            check(++observations == expectedRuns) { "Unexpected observer execution" }
            if (injected != null) throw injected
        },
    )

    if (injected != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, OPEN_EXISTING, scripts) { error("Services started after backfill failed") }
        }.exceptionOrNull() ?: error("Startup succeeded without the expected failure")
        if (generateSequence(failure) { it.cause }.none { it === injected }) throw failure
    } else {
        withDemoStore(base, DATABASE, if (create) CREATE_ONLY else OPEN_EXISTING, scripts) { store ->
            store.transactional {
                if (create) {
                    for (project in projects) BackfillProject.new { code = project }
                    for ((key, requested) in issueCodes) UnlinkedProjectIssue.new { name = key; projectCode = requested }
                    MigrationDemoSeed.new { fingerprint = SEED_MARKER }
                } else {
                    val actual = BackfilledProjectIssue.all().toList().associate { it.name to it.project?.code }
                    check(actual == backfilled) { "Unexpected ordinary DNQ project assignments: $actual" }
                }
            }
        }
    }
    check(executions == expectedRuns && observations == expectedRuns) { "Unexpected script executions" }
    val after = readProjectBackfillState(base)
    check(after.issues.keys == issueCodes.keys && after.projects.keys == projects) { "Incomplete project backfill fixture" }
    if (before != null) check(after.issues == before.issues && after.projects == before.projects) { "A row identity changed" }
    val success = !create && injected == null
    check(after.links == if (success) backfilled else unassigned) { "Unexpected persisted project assignments: ${after.links}" }
    check(after.completed == if (success) completedScripts else emptySet()) { "Unexpected persisted backfill history" }
    if (success) check(after.bounds == ProjectBounds.OPTIONAL) { "Optional project layout was not installed" }
    if (create) check(!after.prepared) { "Project layout already exists in V1" }
    println("Project backfill ${phase.title}: prepared=${after.prepared}; completed=${after.completed.sorted()}; backfill executions=$executions; observer executions=$observations")
    for ((issue, project) in after.links.toSortedMap()) {
        println("$issue requested=${issueCodes.getValue(issue)} -> ${project ?: "unassigned"}")
    }
}

private fun projectBackfillScripts(onBackfill: () -> Unit, onReadback: () -> Unit): List<MigrationScript> = listOf(
    MigrationScript.addOptionalDirectedLink(BACKFILL, projectLink) {
        onBackfill()
        val byCode = rows("Project").groupBy { it.requireText("code") }
        val assignments = rows("Issue").mapNotNull { issue ->
            val code = issue.requireText("projectCode")
            val matches = byCode[code].orEmpty()
            check(matches.size <= 1) { "Ambiguous project code [$code] on ${issue.requireText("name")}" }
            matches.singleOrNull()?.let { issue to it }
        }
        assignPreparedLink(projectLink, assignments)
    },
    MigrationScript(OBSERVE, historicalLink = projectLink) {
        val actual = rows("Issue").associate { it.requireText("name") to it.linkedRow(projectLink)?.requireText("code") }
        check(actual == backfilled) { "Unexpected assignments inside the migration: $actual" }
        onReadback()
    },
)

internal enum class ProjectQualificationPhase { RESOLVE, REQUIRE, REPEAT }

internal fun runProjectQualificationDemo(base: Path, phase: ProjectQualificationPhase) {
    val resolve = phase == ProjectQualificationPhase.RESOLVE
    val repeat = phase == ProjectQualificationPhase.REPEAT
    val expected = backfilled + (UNMATCHED to RESOLVED_PROJECT)
    val before = readProjectBackfillState(base)
    check(before.completed == completedScripts) { "Run the optional V2 backfill first" }
    check(before.bounds == if (repeat) ProjectBounds.REQUIRED else ProjectBounds.OPTIONAL) { "Unexpected starting project bounds" }
    if (resolve) check(before.links == backfilled) { "Expected the original completed V2 assignments" }

    XdModel.registerNode(BackfillProject)
    XdModel.registerNode(if (resolve) BackfilledProjectIssue else RequiredBackfilledProjectIssue)
    val scripts = projectBackfillScripts(
        onBackfill = { error("Replayed completed project backfill") },
        onReadback = { error("Replayed completed project readback") },
    )
    withDemoStore(base, DATABASE, OPEN_EXISTING, scripts) { store ->
        if (resolve) {
            store.transactional {
                val issue = BackfilledProjectIssue.all().toList().single { it.name == UNMATCHED }
                check(issue.project == null)
                issue.projectCode = RESOLVED_PROJECT
                issue.project = BackfillProject.all().toList().single { it.code == RESOLVED_PROJECT }
            }
        } else {
            store.transactional(readonly = true) {
                val assigned = RequiredBackfilledProjectIssue.all().toList().associate { it.name to it.project.code }
                check(assigned == expected) { "Unexpected required DNQ project assignments: $assigned" }
            }
        }
    }

    val after = readProjectBackfillState(base)
    check(after.issues == before.issues && after.projects == before.projects) { "A row identity changed" }
    check(after.links == expected && after.completed == completedScripts) { "Unexpected project qualification state" }
    check(after.bounds == if (resolve) ProjectBounds.OPTIONAL else ProjectBounds.REQUIRED) { "Unexpected final project bounds" }
    println("Project backfill ${phase.name.lowercase()}: bounds=${after.bounds}; completed=${after.completed.sorted()}; no replay")
    println("$UNMATCHED -> ${after.links.getValue(UNMATCHED)}")
}

private enum class ProjectBounds { OPTIONAL, REQUIRED }

private data class BackfillState(
    val issues: Map<String, String>,
    val projects: Map<String, String>,
    val links: Map<String, String?>,
    val bounds: ProjectBounds?,
    val completed: Set<String>,
) {
    val prepared get() = bounds != null
}

private fun readProjectBackfillState(base: Path): BackfillState = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    fun identities(type: String, key: String) = tx.query("select from $type").use { rows ->
        rows.entityStream().iterator().asSequence().associate { entity ->
            val row = entity as EntityImpl
            checkNotNull(row.getProperty<String>(key)) to row.identity.toString()
        }
    }
    val issues = identities("Issue", "name")
    val projectIds = identities("Project", "code")
    val edgeLabel = edgeClassName("project")
    val outgoing = session.schema.getClass("Issue").getProperty(Vertex.getEdgeLinkFieldName(Direction.OUT, edgeLabel))
    val bounds = if (session.schema.getClass(edgeLabel) == null) {
        check(outgoing == null) { "Project BAG exists without its edge class" }
        null
    } else {
        checkNotNull(outgoing) { "Project edge exists without its outgoing BAG" }
        check(outgoing.max == "1") { "Unexpected project maximum: ${outgoing.max}" }
        when {
            outgoing.min == "0" && !outgoing.isMandatory && !outgoing.isNotNull -> ProjectBounds.OPTIONAL
            outgoing.min == "1" && outgoing.isMandatory && outgoing.isNotNull -> ProjectBounds.REQUIRED
            else -> error("Unexpected project bounds: min=${outgoing.min}, mandatory=${outgoing.isMandatory}, notNull=${outgoing.isNotNull}")
        }
    }
    val links = issues.mapValuesTo(linkedMapOf<String, String?>()) { null }
    if (bounds != null) {
        val issuesByRid = issues.entries.associate { (name, rid) -> rid to name }
        val projectsByRid = projectIds.entries.associate { (code, rid) -> rid to code }
        tx.query("select from $edgeLabel").use { rows ->
            for (record in rows.entityStream().iterator()) {
                val edge = record as EntityImpl
                fun endpoint(name: String): String = (edge.rawEntries.single { it.key == name && it.value.exists() }.value.value as RID).toString()
                val source = issuesByRid.getValue(endpoint("out"))
                val target = projectsByRid.getValue(endpoint("in"))
                check(links.put(source, target) == null) { "Multiple persisted projects for $source" }
            }
        }
    }
    BackfillState(issues, projectIds, links, bounds, session.completedDemoScripts())
}

class BackfillProject(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<BackfillProject>("Project")
    var code by xdRequiredStringProp()
}

class UnlinkedProjectIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<UnlinkedProjectIssue>("Issue")
    var name by xdRequiredStringProp()
    var projectCode by xdRequiredStringProp()
}

class BackfilledProjectIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<BackfilledProjectIssue>("Issue")
    var name by xdRequiredStringProp()
    var projectCode by xdRequiredStringProp()
    var project by xdLink0_1(BackfillProject)
}

class RequiredBackfilledProjectIssue(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<RequiredBackfilledProjectIssue>("Issue")
    var name by xdRequiredStringProp()
    var projectCode by xdRequiredStringProp()
    var project by xdLink1(BackfillProject)
}
