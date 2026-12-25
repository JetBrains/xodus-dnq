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

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupAssurances
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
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

fun main(args: Array<String>) {
    require(args.size == 2 && args[0] in listOf("v1", "v2", "repeat")) {
        "Usage: dnq-migration-demo <v1|v2|repeat> <existing-dedicated-directory>"
    }
    val base = Path.of(args[1]).toRealPath()
    require(Files.isDirectory(base)) { "Expected a dedicated demo directory: $base" }
    // The operator reserves this directory for the demo. This lock excludes other demo launches.
    FileChannel.open(base.resolve(".dnq-migration-demo.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { lockFile ->
        checkNotNull(lockFile.tryLock()) { "The demo is already running at $base" }.use {
            XdModel.registerNode(MigrationDemoSeed)
            if (args[0] == "v1") createV1(base) else launchV2(base, repeat = args[0] == "repeat")
        }
    }
}

private fun createV1(base: Path) {
    XdModel.registerNode(PersonV1)
    StaticStoreContainer.withMigratedDiskStore(base, DATABASE, USER, PASSWORD, CREATE_ONLY, assurances) { store ->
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
        for (person in rows("Person")) {
            person.writeText("displayName", "${person.requireText("firstName")} ${person.requireText("lastName")}")
        }
    }
    StaticStoreContainer.withMigratedDiskStore(base, DATABASE, USER, PASSWORD, OPEN_EXISTING, assurances, listOf(script)) { store ->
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

/** Read-only app-fixture guard and persisted-state diagnostic; migration itself always uses DNQ startup. */
private fun readDemo(base: Path): DemoState {
    val path = base.resolve(DATABASE)
    check(Files.isDirectory(path, NOFOLLOW_LINKS) && path.toRealPath() == path) {
        "The existing demo database is missing: $path"
    }
    val params = YTDBDatabaseParams.builder().withDatabasePath(base.toString()).withDatabaseName(DATABASE)
        .withDatabaseType(DatabaseType.DISK).withAppUser(USER, PASSWORD).build()
    return (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        manager.open(DATABASE, USER, PASSWORD).use { session ->
            session.beginReadOnly()
            val tx = session.activeTransaction
            try {
                check(session.schema.getClass(SEED_CLASS)?.name == SEED_CLASS) { "Not a seeded demo database: $path" }
                val fingerprints = tx.query("select fingerprint from $SEED_CLASS").use { rows ->
                    rows.toList().map { it.getProperty<String>("fingerprint") }
                }
                check(fingerprints == listOf(SEED_MARKER)) { "Invalid demo seed marker: $path" }
                val personClass = checkNotNull(session.schema.getClass("Person")) { "Missing demo Person class: $path" }
                val display = personClass.getProperty("displayName")
                val displayState = if (display == null) DisplayName.ABSENT else {
                    check(display.type == PropertyType.STRING && display.isMandatory == display.isNotNull) {
                        "Unexpected stored demo displayName definition: $path"
                    }
                    if (display.isMandatory) DisplayName.REQUIRED else DisplayName.OPTIONAL
                }
                val people = tx.query("select firstName, lastName, displayName from Person order by firstName").use { rows ->
                    rows.toList().map {
                        PersonRow(checkNotNull(it.getProperty<String>("firstName")),
                            checkNotNull(it.getProperty<String>("lastName")), it.getProperty<String>("displayName"))
                    }
                }
                // Diagnostics for this demo only, not a public migration-history API.
                check(session.schema.getClass("DnqMigrationHistory") != null) { "Missing demo migration history: $path" }
                val history = tx.query("select completedIds from DnqMigrationHistory").use { rows ->
                    rows.toList().singleOrNull()?.getProperty<Set<String>>("completedIds")?.toSet()
                }
                DemoState(people, displayState, checkNotNull(history) { "Incomplete demo migration history: $path" })
            } finally {
                tx.rollback()
            }
        }
    }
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
