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

import YouTrackDBFactory
import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupAssurances
import kotlinx.dnq.migration.DiskStartupMode
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.Migration
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdRequiredStringProp
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

private const val DATABASE = "people"
private const val USER = "admin"
private const val PASSWORD = "dnq-demo-local-only"
private const val SEED_CLASS = "MigrationDemoSeed"
private const val SEED_MARKER = "xd-1293-display-name-demo"
private const val SCRIPT = "populate-person-display-name"

private val assurances = DiskStartupAssurances(true, true, true)
private val seed = listOf(PersonRow("Alice", "Brown"), PersonRow("John", "Smith"))
private val migrated = seed.map { it.copy(displayName = "${it.firstName} ${it.lastName}") }

internal enum class DemoPhase(val title: String) {
    CREATE("V1"), FAIL("rollback"), MIGRATE("V2"), LATEST("V3"), REPEAT("V2 repeat")
}

private enum class Scenario {
    SCALAR, ISSUE_PROJECT, REVIEWER, WATCHERS, LEAP, REVIEWER_LEAP, ROUTING_LEAP, CONTACT_LEAP, DIRECTED_WATCHERS,
    APPROVAL, REQUIRED_OWNER, FOLDER, INDEPENDENT_LINKS, TWO_LOCAL_MOVES, MIXED_LINKS, PROJECT_BACKFILL, PROJECT_FIRST_USE, REQUIRED_PROJECT_LEAP
}

fun main(args: Array<String>) {
    val command = args.firstOrNull()
    if (command == "by-value-after-scripts" || command == "by-value-backfill" ||
        command == "by-value-first-use" || command == "scheduled-indexes") {
        val usage = "Usage: dnq-migration-demo $command <seed|prepare|repair|open> <directory>"
        require(args.size == 3) { usage }
        val phase = when (args[1]) {
            "seed" -> IndexRecoveryPhase.SEED
            "prepare" -> IndexRecoveryPhase.PREPARE
            "repair" -> IndexRecoveryPhase.REPAIR
            "open" -> IndexRecoveryPhase.OPEN
            else -> throw IllegalArgumentException(usage)
        }
        val base = demoDirectory(args[2])
        withDemoLock(base) {
            XdModel.registerNode(MigrationDemoSeed)
            when (command) {
                "by-value-backfill" -> runByValueBackfillDemo(base, phase)
                "by-value-first-use" -> runByValueBackfillDemo(base, phase, operationLocal = true)
                "scheduled-indexes" -> runScheduledIndexesDemo(base, phase)
                else -> runByValueCleanupDemo(base, phase)
            }
        }
        return
    }
    if (args.firstOrNull() == "by-value") {
        val usage = "Usage: dnq-migration-demo by-value <seed|create|prepare|clear|open> <directory>"
        require(args.size == 3) { usage }
        val phase = when (args[1]) {
            "seed" -> IndexDemoPhase.SEED
            "create" -> IndexDemoPhase.CREATE
            "prepare" -> IndexDemoPhase.PREPARE
            "clear" -> IndexDemoPhase.CLEAR
            "open" -> IndexDemoPhase.OPEN
            else -> throw IllegalArgumentException(usage)
        }
        val base = demoDirectory(args[2])
        withDemoLock(base) {
            XdModel.registerNode(MigrationDemoSeed)
            runByValueIndexDemo(base, phase)
        }
        return
    }
    val scenario = when (args.firstOrNull()) {
        "issue-project" -> Scenario.ISSUE_PROJECT
        "reviewer" -> Scenario.REVIEWER
        "watchers" -> Scenario.WATCHERS
        "leap" -> Scenario.LEAP
        "reviewer-leap" -> Scenario.REVIEWER_LEAP
        "routing-leap" -> Scenario.ROUTING_LEAP
        "contact-leap" -> Scenario.CONTACT_LEAP
        "directed-watchers" -> Scenario.DIRECTED_WATCHERS
        "approval" -> Scenario.APPROVAL
        "required-owner" -> Scenario.REQUIRED_OWNER
        "folder" -> Scenario.FOLDER
        "independent-links" -> Scenario.INDEPENDENT_LINKS
        "two-local-moves" -> Scenario.TWO_LOCAL_MOVES
        "mixed-links" -> Scenario.MIXED_LINKS
        "project-backfill" -> Scenario.PROJECT_BACKFILL
        "project-first-use" -> Scenario.PROJECT_FIRST_USE
        "required-project-leap" -> Scenario.REQUIRED_PROJECT_LEAP
        else -> Scenario.SCALAR
    }
    if (scenario == Scenario.REVIEWER_LEAP && args.getOrNull(1) == "omit") {
        require(args.size == 3) { "Usage: dnq-migration-demo reviewer-leap omit <directory>" }
        val base = demoDirectory(args[2])
        withDemoLock(base) {
            XdModel.registerNode(MigrationDemoSeed)
            openWithoutReviewer(base)
        }
        return
    }
    if (scenario == Scenario.PROJECT_BACKFILL) {
        val qualification = when (args.getOrNull(1)) {
            "resolve" -> ProjectQualificationPhase.RESOLVE
            "v3" -> ProjectQualificationPhase.REQUIRE
            "required-repeat" -> ProjectQualificationPhase.REPEAT
            else -> null
        }
        if (qualification != null) {
            require(args.size == 3) { "Usage: dnq-migration-demo project-backfill <resolve|v3|required-repeat> <directory>" }
            val base = demoDirectory(args[2])
            withDemoLock(base) {
                XdModel.registerNode(MigrationDemoSeed)
                runProjectQualificationDemo(base, qualification)
            }
            return
        }
    }
    val isLeap = scenario == Scenario.LEAP || scenario == Scenario.REVIEWER_LEAP || scenario == Scenario.ROUTING_LEAP ||
        scenario == Scenario.REQUIRED_PROJECT_LEAP || scenario == Scenario.MIXED_LINKS || scenario == Scenario.CONTACT_LEAP
    if (isLeap && args.getOrNull(1) == "compare") {
        require(args.size == 4) { "Usage: dnq-migration-demo ${args[0]} compare <direct-directory> <stepped-directory>" }
        val direct = demoDirectory(args[2])
        val stepped = demoDirectory(args[3])
        require(direct != stepped) { "Use distinct databases for the two upgrade routes" }
        withDemoLock(direct) {
            withDemoLock(stepped) {
                when (scenario) {
                    Scenario.LEAP -> compareSkippedScalarRoutes(direct, stepped)
                    Scenario.REVIEWER_LEAP -> compareSkippedReviewerRoutes(direct, stepped, ReviewerLeapCase.REVIEWER)
                    Scenario.ROUTING_LEAP -> compareSkippedReviewerRoutes(direct, stepped, ReviewerLeapCase.ROUTING)
                    Scenario.REQUIRED_PROJECT_LEAP -> compareRequiredProjectLeapRoutes(direct, stepped)
                    Scenario.MIXED_LINKS -> compareMixedLinks(direct, stepped)
                    Scenario.CONTACT_LEAP -> compareContactLeap(direct, stepped)
                    else -> error("Not a skipped-version scenario")
                }
            }
        }
        return
    }
    val phaseIndex = if (scenario == Scenario.SCALAR) 0 else 1
    val hasV3 = isLeap || scenario == Scenario.DIRECTED_WATCHERS || scenario == Scenario.WATCHERS
    val usage = "Usage: dnq-migration-demo [issue-project|reviewer|watchers|leap|reviewer-leap|routing-leap|contact-leap|directed-watchers|approval|required-owner|folder|independent-links|two-local-moves|mixed-links|project-backfill|project-first-use|required-project-leap] <phase> <directory>"
    require(args.size == phaseIndex + 2) { usage }
    val phase = when (args[phaseIndex]) {
        "v1" -> DemoPhase.CREATE
        "v2" -> DemoPhase.MIGRATE
        "v3" -> if (hasV3) DemoPhase.LATEST else throw IllegalArgumentException(usage)
        "repeat" -> DemoPhase.REPEAT
        "fail" -> when (scenario) {
            Scenario.ISSUE_PROJECT, Scenario.APPROVAL, Scenario.FOLDER, Scenario.INDEPENDENT_LINKS,
            Scenario.TWO_LOCAL_MOVES, Scenario.PROJECT_BACKFILL, Scenario.PROJECT_FIRST_USE -> DemoPhase.FAIL
            else -> if (hasV3) DemoPhase.FAIL else throw IllegalArgumentException(usage)
        }
        else -> throw IllegalArgumentException(usage)
    }
    val base = demoDirectory(args[phaseIndex + 1])
    withDemoLock(base) {
        XdModel.registerNode(MigrationDemoSeed)
        when (scenario) {
            Scenario.ISSUE_PROJECT -> runIssueProjectDemo(base, phase)
            Scenario.REVIEWER -> runDirectedReviewerDemo(base, phase)
            Scenario.WATCHERS -> runWatchersDemo(base, phase)
            Scenario.LEAP -> runSkippedScalarDemo(base, phase)
            Scenario.REVIEWER_LEAP -> runSkippedReviewerDemo(base, phase, ReviewerLeapCase.REVIEWER)
            Scenario.ROUTING_LEAP -> runSkippedReviewerDemo(base, phase, ReviewerLeapCase.ROUTING)
            Scenario.DIRECTED_WATCHERS -> runDirectedWatchersDemo(base, phase)
            Scenario.APPROVAL -> runOneToOneApprovalDemo(base, phase)
            Scenario.REQUIRED_OWNER -> runRequiredOwnerDemo(base, phase)
            Scenario.FOLDER -> runParentChildDemo(base, phase)
            Scenario.INDEPENDENT_LINKS -> runIndependentLinksDemo(base, phase)
            Scenario.TWO_LOCAL_MOVES -> runIndependentLinksDemo(base, phase, moveBoth = true)
            Scenario.MIXED_LINKS -> runMixedLinksDemo(base, phase)
            Scenario.CONTACT_LEAP -> runContactLeap(base, phase)
            Scenario.PROJECT_BACKFILL -> runProjectBackfillDemo(base, phase)
            Scenario.PROJECT_FIRST_USE -> runProjectFirstUseDemo(base, phase)
            Scenario.REQUIRED_PROJECT_LEAP -> runRequiredProjectLeapDemo(base, phase)
            Scenario.SCALAR -> if (phase == DemoPhase.CREATE) createV1(base)
            else launchV2(base, repeat = phase == DemoPhase.REPEAT)
        }
    }
}

private fun demoDirectory(path: String): Path = Path.of(path).toRealPath().also {
    require(Files.isDirectory(it)) { "Expected a dedicated demo directory: $it" }
}

private inline fun withDemoLock(base: Path, action: () -> Unit) {
    // The operator reserves this directory for the demo. This lock excludes other demo launches.
    FileChannel.open(base.resolve(".dnq-migration-demo.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { lockFile ->
        checkNotNull(lockFile.tryLock()) { "The demo is already running at $base" }.use { action() }
    }
}

private fun createV1(base: Path) {
    XdModel.registerNode(PersonV1)
    withDemoStore(base, DATABASE, CREATE_ONLY) { store ->
        store.transactional {
            for (person in seed) {
                PersonV1.new { firstName = person.firstName; lastName = person.lastName }
            }
            MigrationDemoSeed.new { fingerprint = SEED_MARKER }
        }
    }
    val state = readDemo(base)
    state.checkV1()
    state.report("V1", 0)
}

private fun launchV2(base: Path, repeat: Boolean) {
    // The app checks its own fixture before invoking migration. DNQ still checks origin and history.
    val before = readDemo(base)
    if (repeat) before.checkV2() else before.checkV1()

    XdModel.registerNode(PersonV2)
    var executions = 0
    val script = MigrationScript(SCRIPT) {
        executions++
        check(!repeat && executions == 1) { "Script '$SCRIPT' executed more than once for the demo" }
        for (person in query("Person")) {
            person.setString("displayName", "${person.getStringNotNull("firstName")} ${person.getStringNotNull("lastName")}")
        }
    }
    withDemoStore(base, DATABASE, OPEN_EXISTING, listOf(script)) { store ->
        check(store.transactional { PersonV2.all().toList().map { it.displayName }.sorted() } == migrated.map { it.displayName }) {
            "The V2 application cannot read the migrated people"
        }
    }
    check(executions == if (repeat) 0 else 1) { "Unexpected V2 script executions: $executions" }
    val persisted = readDemo(base)
    persisted.checkV2()
    persisted.report(if (repeat) "V2 repeat" else "V2", executions)
}

private data class PersonRow(val firstName: String, val lastName: String, val displayName: String? = null)
private enum class DisplayName { ABSENT, OPTIONAL, REQUIRED }

private data class DemoState(val people: List<PersonRow>, val displayName: DisplayName, val completed: Set<String>) {
    fun checkV1() {
        check(people == seed && displayName != DisplayName.REQUIRED && completed.isEmpty()) {
            "Expected the complete V1 demo dataset with no completed scripts"
        }
    }

    fun checkV2() {
        check(people == migrated && displayName == DisplayName.REQUIRED && completed == setOf(SCRIPT)) {
            "Expected the complete V2 demo with required displayName and completed script '$SCRIPT'"
        }
    }

    fun report(launch: String, executions: Int) {
        println("$launch: displayName=$displayName; completed=$completed; script executions=$executions")
        people.forEach { println("${it.firstName} ${it.lastName}${it.displayName?.let { name -> " -> $name" }.orEmpty()}") }
    }
}

private fun readDemo(base: Path): DemoState = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val personClass = checkNotNull(session.schema.getClass("Person")) { "Missing demo Person class: $base" }
    val display = personClass.getProperty("displayName")
    val displayState = if (display == null) DisplayName.ABSENT else {
        check(display.type == PropertyType.STRING && display.isMandatory == display.isNotNull) {
            "Unexpected stored demo displayName definition: $base"
        }
        if (display.isMandatory) DisplayName.REQUIRED else DisplayName.OPTIONAL
    }
    val people = session.activeTransaction.query(
        "select firstName, lastName, displayName from Person order by firstName"
    ).use { rows ->
        rows.toList().map {
            PersonRow(checkNotNull(it.getProperty<String>("firstName")),
                checkNotNull(it.getProperty<String>("lastName")), it.getProperty<String>("displayName"))
        }
    }
    DemoState(people, displayState, session.completedDemoScripts())
}

internal fun <T> withDemoStore(
    base: Path,
    database: String,
    mode: DiskStartupMode,
    scripts: List<Migration> = emptyList(),
    started: (TransientEntityStoreImpl) -> T,
): T = StaticStoreContainer.withMigratedDiskStore(
    base, database, USER, PASSWORD, mode, assurances, scripts, autoIndexSimpleProperties = false, services = started,
)

internal inline fun <T> withDemoNativeLinkReads(action: () -> T): T {
    val property = "dnq.query.directLinkIndex.enabled"
    val previous = System.setProperty(property, "true")
    try {
        return action()
    } finally {
        if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
    }
}

/** Read-only app-fixture guard and persisted-state diagnostic; migration itself always uses DNQ startup. */
internal fun <T> readSeededDemo(
    base: Path,
    database: String,
    fingerprint: String,
    read: (DatabaseSessionEmbedded) -> T,
): T {
    val path = base.resolve(database)
    check(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
        "The existing demo database is missing: $path"
    }
    val params = YTDBDatabaseParams.builder().withDatabasePath(base.toString()).withDatabaseName(database)
        .withDatabaseType(DatabaseType.DISK).withAppUser(USER, PASSWORD).build()
    return (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        manager.open(database, USER, PASSWORD).use { session ->
            session.beginReadOnly()
            val tx = session.activeTransaction
            try {
                check(session.schema.getClass(SEED_CLASS)?.name == SEED_CLASS) { "Not a seeded demo database: $path" }
                val fingerprints = tx.query("select fingerprint from $SEED_CLASS").use { rows ->
                    rows.toList().map { it.getProperty<String>("fingerprint") }
                }
                check(fingerprints == listOf(fingerprint)) { "Invalid demo seed marker: $path" }
                read(session)
            } finally {
                tx.rollback()
            }
        }
    }
}

// Diagnostics for the demo only, not a public migration-history API.
internal fun DatabaseSessionEmbedded.completedDemoScripts(): Set<String> {
    check(schema.getClass("DnqMigrationHistory") != null) { "Missing demo migration history" }
    val completed = activeTransaction.query("select completedIds from DnqMigrationHistory").use { rows ->
        rows.toList().singleOrNull()?.getProperty<Set<String>>("completedIds")?.toSet()
    }
    return checkNotNull(completed) { "Incomplete demo migration history" }
}

class PersonV1(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<PersonV1>("Person")

    var firstName by xdRequiredStringProp()
    var lastName by xdRequiredStringProp()
}

class PersonV2(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<PersonV2>("Person")

    var firstName by xdRequiredStringProp()
    var lastName by xdRequiredStringProp()
    var displayName by xdRequiredStringProp()
}

class MigrationDemoSeed(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<MigrationDemoSeed>(SEED_CLASS)

    var fingerprint by xdRequiredStringProp()
}
