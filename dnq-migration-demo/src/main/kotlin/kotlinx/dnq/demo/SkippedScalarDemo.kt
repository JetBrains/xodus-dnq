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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.Migration
import kotlinx.dnq.migration.MigrationContext
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import java.nio.file.Path
import java.util.Locale

private const val DATABASE = "versioned-people"
private const val SEED_MARKER = "xd-1293-skipped-scalar-demo"
private const val PRODUCER = "prepare-normalized-name"
private const val CONSUMER = "publish-display-name"
private const val NORMALIZED_NAME = "normalizedName"
private val people = listOf(LeapValues(" Alice ", "Brown"), LeapValues("John", " Smith "))

private enum class Version(val completed: Set<String>) {
    V1(emptySet()), V2(setOf(PRODUCER)), V3(setOf(PRODUCER, CONSUMER))
}

private data class LeapValues(
    val firstName: String,
    val lastName: String,
    val normalizedName: String? = null,
    val displayName: String? = null,
) {
    fun at(version: Version): LeapValues {
        if (version == Version.V1) return this
        val intermediate = normalize(firstName, lastName)
        return copy(normalizedName = intermediate, displayName = if (version == Version.V3) display(intermediate) else null)
    }
}

private data class LeapRow(val id: Long, val values: LeapValues)

private data class LeapState(
    val rows: List<LeapRow>,
    val completed: Set<String>,
    val normalizedDeclared: Boolean,
    val displayRequired: Boolean,
) {
    fun checkVersion(expected: Version) {
        check(completed == expected.completed) { "Expected $expected completed scripts, found $completed" }
        check(rows.map { it.values } == people.map { it.at(expected) }) { "Unexpected $expected persisted people: $rows" }
        check(expected != Version.V1 || !normalizedDeclared) { "Unexpected V1 normalizedName declaration" }
        check(expected != Version.V2 || normalizedDeclared) { "Missing persisted V2 normalizedName declaration" }
        check(displayRequired == (expected == Version.V3)) { "Unexpected stored displayName requirement for $expected" }
    }
}

private fun normalize(first: String, last: String): String = "${first.trim()} ${last.trim()}".lowercase(Locale.ROOT)
private fun display(intermediate: String): String = "Customer: $intermediate"

internal fun runSkippedScalarDemo(base: Path, phase: DemoPhase) {
    val before = if (phase == DemoPhase.CREATE) null else readLeap(base)
    val prior = before?.let { state ->
        val version = checkNotNull(Version.entries.singleOrNull { it.completed == state.completed }) {
            "Unexpected skipped-version demo history: ${state.completed}"
        }
        state.checkVersion(version)
        version
    }
    val target = when (phase) {
        DemoPhase.CREATE -> Version.V1
        DemoPhase.MIGRATE -> Version.V2.also { check(prior == Version.V1) { "V2 requires the V1 demo" } }
        DemoPhase.LATEST, DemoPhase.FAIL -> Version.V3.also { check(prior != Version.V3) { "V3 already completed; use repeat" } }
        DemoPhase.REPEAT -> Version.V3.also { check(prior == Version.V3) { "Repeat requires the V3 demo" } }
    }
    XdModel.registerNode(when (target) {
        Version.V1 -> PersonV1
        Version.V2 -> IntermediatePerson
        Version.V3 -> PersonV2
    })

    val expectsProducer = prior == Version.V1
    val expectsConsumer = target == Version.V3 && prior != Version.V3
    var producerRuns = 0
    var consumerRuns = 0
    val deliberateFailure = if (phase == DemoPhase.FAIL) IllegalStateException("Demo V3 script failure after writing") else null
    val scripts = buildList<Migration> {
        // Register the consumer first. The producer's lower ordinal still places it first on a direct upgrade.
        if (target == Version.V3) {
            add(MigrationScript(CONSUMER) {
                check(expectsConsumer && ++consumerRuns == 1) { "Unexpected V3 script execution" }
                for (person in query("Person")) {
                    person.setString("displayName", display(person.getStringNotNull(NORMALIZED_NAME)))
                }
                if (deliberateFailure != null) throw deliberateFailure
            })
        }
        if (target != Version.V1) {
            add(NormalizeName { check(expectsProducer && ++producerRuns == 1) { "Unexpected V2 script execution" } })
        }
    }

    val mode = if (target == Version.V1) CREATE_ONLY else OPEN_EXISTING
    if (deliberateFailure != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, mode, scripts) { error("Startup released the application after a failed V3 script") }
        }.exceptionOrNull() ?: error("Startup completed without the expected V3 script failure")
        if (generateSequence(failure) { it.cause }.none { it === deliberateFailure }) throw failure
    } else {
        withDemoStore(base, DATABASE, mode, scripts) { store ->
            store.transactional {
                when (target) {
                    Version.V1 -> {
                        for (person in people) PersonV1.new { firstName = person.firstName; lastName = person.lastName }
                        MigrationDemoSeed.new { fingerprint = SEED_MARKER }
                    }
                    Version.V2 -> check(IntermediatePerson.all().toList().map { it.normalizedName }.toSet() ==
                        people.mapTo(hashSetOf()) { it.at(target).normalizedName }) { "Unexpected V2 application values" }
                    Version.V3 -> check(PersonV2.all().toList().map { it.displayName }.toSet() ==
                        people.mapTo(hashSetOf()) { it.at(target).displayName }) { "Unexpected V3 application values" }
                }
            }
        }
    }
    check(producerRuns == if (expectsProducer) 1 else 0) { "Unexpected V2 script executions: $producerRuns" }
    check(consumerRuns == if (expectsConsumer) 1 else 0) { "Unexpected V3 script executions: $consumerRuns" }
    val after = readLeap(base)
    after.checkVersion(if (deliberateFailure == null) target else checkNotNull(prior))
    if (prior == Version.V1 && target == Version.V3) {
        check(!after.normalizedDeclared) { "Direct upgrade declared an unmodeled historical scalar" }
    }
    if (before != null) {
        check(before.rows.indices.all { before.rows[it].id == after.rows[it].id }) { "An original Person identity changed" }
    }
    val launch = if (phase == DemoPhase.REPEAT) "V3 repeat" else phase.title
    println("Leap $launch: completed=${after.completed.sorted()}; V2 executions=$producerRuns; V3 executions=$consumerRuns")
    after.rows.forEach { println("${it.values.firstName.trim()} ${it.values.lastName.trim()}: ${it.values.displayName ?: "no display name"}") }
}

private class NormalizeName(private val entered: () -> Unit) : Migration {
    override val id = PRODUCER
    override val ordinal = 900

    override fun MigrationContext.migrate() {
        entered()
        for (person in query("Person")) {
            val value = normalize(person.getStringNotNull("firstName"), person.getStringNotNull("lastName"))
            person.setString(NORMALIZED_NAME, value)
        }
    }
}

internal fun compareSkippedScalarRoutes(direct: Path, stepped: Path) {
    val first = readLeap(direct)
    val second = readLeap(stepped)
    first.checkVersion(Version.V3)
    second.checkVersion(Version.V3)
    check(first.rows.indices.all { first.rows[it].values == second.rows[it].values }) { "Direct and stepped values differ" }
    println("V1 → V3 matches V1 → V2 → V3: same final values, required displayName, and completed IDs")
}

private fun readLeap(base: Path): LeapState = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val cls = checkNotNull(session.schema.getClass("Person")) { "Missing demo Person class" }
    val intermediate = cls.getProperty("normalizedName")
    val display = cls.getProperty("displayName")
    check(intermediate == null || intermediate.type == PropertyType.STRING && !intermediate.isMandatory && !intermediate.isNotNull) {
        "Unexpected persisted normalizedName declaration"
    }
    check(display == null || display.type == PropertyType.STRING && display.isMandatory == display.isNotNull) {
        "Unexpected persisted displayName declaration"
    }
    val rows = session.activeTransaction.query(
        "select $LOCAL_ENTITY_ID_PROPERTY_NAME, firstName, lastName, normalizedName, displayName from Person order by $LOCAL_ENTITY_ID_PROPERTY_NAME"
    ).use { result ->
        result.toList().map {
            LeapRow(checkNotNull(it.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)), LeapValues(
                checkNotNull(it.getProperty<String>("firstName")), checkNotNull(it.getProperty<String>("lastName")),
                it.getProperty<String>("normalizedName"), it.getProperty<String>("displayName")))
        }
    }
    LeapState(rows, session.completedDemoScripts(), intermediate != null, display?.isMandatory == true)
}

class IntermediatePerson(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<IntermediatePerson>("Person")

    var firstName by xdRequiredStringProp()
    var lastName by xdRequiredStringProp()
    var normalizedName by xdStringProp()
}
