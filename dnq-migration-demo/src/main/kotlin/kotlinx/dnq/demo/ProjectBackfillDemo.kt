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
import kotlinx.dnq.migration.MigrationRow
import kotlinx.dnq.migration.MigrationRows
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val BACKFILL = "backfill-project-by-code"
private const val OBSERVE = "check-project-backfill"
private const val FIRST_USE = "set-project-link-at-first-use"
private const val OBSERVE_FIRST_USE = "check-project-first-use"
private const val UNMATCHED = "ISSUE-00"
private const val RESOLVED_PROJECT = "web"
private val projectLink = MigrationHistoricalDirectedLink("Issue", "project", "Project")
private val completedScripts = setOf(BACKFILL, OBSERVE)
private val completedFirstUse = setOf(FIRST_USE, OBSERVE_FIRST_USE)
private val projectCodes = setOf("core", RESOLVED_PROJECT)

private enum class ProjectFixture(val database: String, firstCode: String) {
    BACKFILL("project-backfill", "unknown"),
    FIRST_USE_LINK("project-first-use", "unknown"),
    LEAP("required-project-leap", RESOLVED_PROJECT);

    val fingerprint = "xd-1293-$database-demo"
    val completion get() = if (this == FIRST_USE_LINK) completedFirstUse else completedScripts
    val issueCodes = sortedMapOf(UNMATCHED to firstCode, "ISSUE-17" to "core", "ISSUE-42" to "core", "ISSUE-99" to RESOLVED_PROJECT)
    val backfilled = issueCodes.mapValues { (_, code) -> code.takeIf(projectCodes::contains) }
    val unassigned = issueCodes.mapValues { null }
}

internal fun runProjectBackfillDemo(base: Path, phase: DemoPhase) = runProjectBackfillDemo(base, phase, ProjectFixture.BACKFILL)

internal fun runProjectFirstUseDemo(base: Path, phase: DemoPhase) = runProjectBackfillDemo(base, phase, ProjectFixture.FIRST_USE_LINK)

private fun runProjectBackfillDemo(base: Path, phase: DemoPhase, fixture: ProjectFixture) {
    XdModel.registerNode(BackfillProject)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    val firstUse = fixture == ProjectFixture.FIRST_USE_LINK
    XdModel.registerNode(if (create) UnlinkedProjectIssue else BackfilledProjectIssue)
    val before = if (create) null else readProjectBackfillState(base, fixture)
    if (before != null) {
        check(before.completed == if (repeat) fixture.completion else emptySet()) { "Unexpected backfill script history" }
        check(before.links == if (repeat) fixture.backfilled else fixture.unassigned) { "Unexpected starting project assignments" }
    }

    var executions = 0
    var observations = 0
    val expectedRuns = if (phase == DemoPhase.MIGRATE || phase == DemoPhase.FAIL) 1 else 0
    val injected = if (phase == DemoPhase.FAIL) IllegalStateException("Demo failure after checked project assignments") else null
    val onBackfill = { check(++executions == expectedRuns) { "Unexpected backfill execution" } }
    val onReadback = {
        check(++observations == expectedRuns) { "Unexpected observer execution" }
        if (injected != null) throw injected
    }
    val scripts = when {
        create -> emptyList()
        firstUse -> firstUseProjectScripts(fixture.backfilled, onBackfill, onReadback)
        else -> projectBackfillScripts(fixture.backfilled, onBackfill, onReadback)
    }

    if (injected != null) {
        expectProjectBackfillFailure(base, fixture, scripts, injected)
    } else {
        withDemoStore(base, fixture.database, if (create) CREATE_ONLY else OPEN_EXISTING, scripts) { store ->
            store.transactional {
                if (create) {
                    for (project in projectCodes) BackfillProject.new { code = project }
                    for ((key, requested) in fixture.issueCodes) UnlinkedProjectIssue.new { name = key; projectCode = requested }
                    MigrationDemoSeed.new { fingerprint = fixture.fingerprint }
                } else {
                    val actual = BackfilledProjectIssue.all().toList().associate { it.name to it.project?.code }
                    check(actual == fixture.backfilled) { "Unexpected ordinary DNQ project assignments: $actual" }
                }
            }
        }
    }
    check(executions == expectedRuns && observations == expectedRuns) { "Unexpected script executions" }
    val after = readProjectBackfillState(base, fixture)
    check(after.issues.keys == fixture.issueCodes.keys && after.projects.keys == projectCodes) { "Incomplete project backfill fixture" }
    if (before != null) after.checkIdentity(before)
    val success = !create && injected == null
    check(after.links == if (success) fixture.backfilled else fixture.unassigned) { "Unexpected persisted project assignments: ${after.links}" }
    check(after.completed == if (success) fixture.completion else emptySet()) { "Unexpected persisted backfill history" }
    if (success) check(after.bounds == ProjectBounds.OPTIONAL) { "Optional project layout was not installed" }
    if (create || firstUse && injected != null) check(!after.prepared) { "Unexpected persisted project layout" }
    val title = if (firstUse) "Project first use" else "Project backfill"
    println("$title ${phase.title}: prepared=${after.prepared}; completed=${after.completed.sorted()}; backfill executions=$executions; observer executions=$observations")
    for ((issue, project) in after.links.toSortedMap()) {
        println("$issue requested=${fixture.issueCodes.getValue(issue)} -> ${project ?: "unassigned"}")
    }
}

private fun expectProjectBackfillFailure(base: Path, fixture: ProjectFixture, scripts: List<MigrationScript>, injected: Throwable) {
    val failure = runCatching {
        withDemoStore(base, fixture.database, OPEN_EXISTING, scripts) { error("Services started after backfill failed") }
    }.exceptionOrNull() ?: error("Startup succeeded without the expected failure")
    if (generateSequence(failure) { it.cause }.none { it === injected }) throw failure
}

private fun projectBackfillScripts(
    expected: Map<String, String?>, onBackfill: () -> Unit, onReadback: () -> Unit,
): List<MigrationScript> = listOf(
    MigrationScript.addOptionalDirectedLink(BACKFILL, projectLink) {
        onBackfill()
        assignPreparedLink(projectLink, projectAssignments())
    },
    MigrationScript(OBSERVE, historicalLink = projectLink) {
        val actual = rows("Issue").associate { it.requireText("name") to it.linkedRow(projectLink)?.requireText("code") }
        check(actual == expected) { "Unexpected assignments inside the migration: $actual" }
        onReadback()
    },
)

private fun firstUseProjectScripts(
    expected: Map<String, String?>, onBackfill: () -> Unit, onReadback: () -> Unit,
): List<MigrationScript> = listOf(
    MigrationScript(FIRST_USE) {
        onBackfill()
        val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
        for ((issue, target) in projectAssignments()) issue.setLink(project, target)
    },
    MigrationScript(OBSERVE_FIRST_USE) {
        val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
        val actual = rows("Issue").associate { it.requireText("name") to it.linkedRow(project)?.requireText("code") }
        check(actual == expected) { "Unexpected assignments inside the migration: $actual" }
        onReadback()
    },
)

private fun MigrationRows.projectAssignments(): List<Pair<MigrationRow, MigrationRow>> {
    val byCode = rows("Project").groupBy { it.requireText("code") }
    return rows("Issue").mapNotNull { issue ->
        val code = issue.requireText("projectCode")
        val matches = byCode[code].orEmpty()
        check(matches.size <= 1) { "Ambiguous project code [$code] on ${issue.requireText("name")}" }
        matches.singleOrNull()?.let { issue to it }
    }
}

internal enum class ProjectQualificationPhase { RESOLVE, REQUIRE, REPEAT }

internal fun runProjectQualificationDemo(base: Path, phase: ProjectQualificationPhase) {
    val fixture = ProjectFixture.BACKFILL
    val resolve = phase == ProjectQualificationPhase.RESOLVE
    val repeat = phase == ProjectQualificationPhase.REPEAT
    val expected = fixture.backfilled + (UNMATCHED to RESOLVED_PROJECT)
    val before = readProjectBackfillState(base, fixture)
    check(before.completed == completedScripts) { "Run the optional V2 backfill first" }
    check(before.bounds == if (repeat) ProjectBounds.REQUIRED else ProjectBounds.OPTIONAL) { "Unexpected starting project bounds" }
    if (resolve) check(before.links == fixture.backfilled) { "Expected the original completed V2 assignments" }

    XdModel.registerNode(BackfillProject)
    XdModel.registerNode(if (resolve) BackfilledProjectIssue else RequiredBackfilledProjectIssue)
    val scripts = projectBackfillScripts(
        fixture.backfilled,
        onBackfill = { error("Replayed completed project backfill") },
        onReadback = { error("Replayed completed project readback") },
    )
    withDemoStore(base, fixture.database, OPEN_EXISTING, scripts) { store ->
        if (resolve) {
            store.transactional {
                val issue = BackfilledProjectIssue.all().toList().single { it.name == UNMATCHED }
                check(issue.project == null)
                issue.projectCode = RESOLVED_PROJECT
                issue.project = BackfillProject.all().toList().single { it.code == RESOLVED_PROJECT }
            }
        } else store.checkRequiredProjects(expected)
    }

    val after = readProjectBackfillState(base, fixture)
    after.checkIdentity(before)
    check(after.links == expected && after.completed == completedScripts) { "Unexpected project qualification state" }
    check(after.bounds == if (resolve) ProjectBounds.OPTIONAL else ProjectBounds.REQUIRED) { "Unexpected final project bounds" }
    println("Project backfill ${phase.name.lowercase()}: bounds=${after.bounds}; completed=${after.completed.sorted()}; no replay")
    println("$UNMATCHED -> ${after.links.getValue(UNMATCHED)}")
}

internal fun runRequiredProjectLeapDemo(base: Path, phase: DemoPhase) {
    val fixture = ProjectFixture.LEAP
    if (phase == DemoPhase.CREATE || phase == DemoPhase.MIGRATE) {
        runProjectBackfillDemo(base, phase, fixture)
        return
    }

    val before = readProjectBackfillState(base, fixture)
    val pending = before.completed.isEmpty()
    val injected = if (phase == DemoPhase.FAIL) IllegalStateException("Demo direct upgrade failed after reading pending assignments") else null
    check(pending || before.completed == completedScripts) { "Unexpected project leap history" }
    check((phase == DemoPhase.REPEAT) == (before.bounds == ProjectBounds.REQUIRED)) { "Unexpected project leap bounds" }
    check(injected == null || pending) { "Only a direct V1 upgrade has assignments to roll back" }

    XdModel.registerNodes(BackfillProject, RequiredBackfilledProjectIssue)
    val expectedRuns = if (pending) 1 else 0
    var backfills = 0
    var observations = 0
    val scripts = projectBackfillScripts(
        fixture.backfilled,
        onBackfill = { check(++backfills == expectedRuns) { "Unexpected project leap backfill" } },
        onReadback = {
            check(++observations == expectedRuns) { "Unexpected project leap observer" }
            if (injected != null) throw injected
        },
    )
    if (injected != null) expectProjectBackfillFailure(base, fixture, scripts, injected)
    else withDemoStore(base, fixture.database, OPEN_EXISTING, scripts) { it.checkRequiredProjects(fixture.backfilled) }

    val after = readProjectBackfillState(base, fixture)
    after.checkIdentity(before)
    check(backfills == expectedRuns && observations == expectedRuns) { "Unexpected project leap executions" }
    if (injected != null) {
        check(after.bounds == ProjectBounds.OPTIONAL && after.links == fixture.unassigned && after.completed.isEmpty()) {
            "Direct failure left assignment, required bounds or script history"
        }
    } else after.checkRequired(fixture)
    val title = if (phase == DemoPhase.REPEAT) "V3 repeat" else phase.title
    println("Required project leap $title: bounds=${after.bounds}; completed=${after.completed.sorted()}; backfill executions=$backfills; observer executions=$observations")
    for ((issue, project) in after.links.toSortedMap()) println("$issue -> ${project ?: "unassigned"}")
}

internal fun compareRequiredProjectLeapRoutes(direct: Path, stepped: Path) {
    val fixture = ProjectFixture.LEAP
    readProjectBackfillState(direct, fixture).checkRequired(fixture)
    readProjectBackfillState(stepped, fixture).checkRequired(fixture)
    println("V1 → V3 matches V1 → V2 → V3: same required projects and completed IDs")
}

private fun TransientEntityStoreImpl.checkRequiredProjects(expected: Map<String, String?>) = transactional(readonly = true) {
    val issues = RequiredBackfilledProjectIssue.all().toList()
    val assigned = issues.associate { it.name to it.project.code }
    check(issues.size == expected.size && assigned == expected) { "Unexpected required DNQ project assignments: $assigned" }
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

    fun checkIdentity(before: BackfillState) {
        check(issues == before.issues && projects == before.projects) { "A row identity changed" }
    }

    fun checkRequired(fixture: ProjectFixture) {
        check(issues.keys == fixture.issueCodes.keys && projects.keys == projectCodes &&
            bounds == ProjectBounds.REQUIRED && links == fixture.backfilled && completed == completedScripts) {
            "Unexpected required project state: $this"
        }
    }
}

private fun readProjectBackfillState(base: Path, fixture: ProjectFixture): BackfillState = readSeededDemo(base, fixture.database, fixture.fingerprint) { session ->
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
