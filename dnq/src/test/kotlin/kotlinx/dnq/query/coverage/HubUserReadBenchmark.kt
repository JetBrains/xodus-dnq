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
package kotlinx.dnq.query.coverage

import com.jetbrains.youtrackdb.api.DatabaseType
import jetbrains.exodus.database.TransientEntityStore
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.EntityId
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.query.XdQuery
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.exclude
import kotlinx.dnq.query.firstOrNull
import kotlinx.dnq.query.mapDistinct
import kotlinx.dnq.query.query
import kotlinx.dnq.query.singleOrNull
import kotlinx.dnq.query.sortedBy
import kotlinx.dnq.query.take
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.initMetaData
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Locale
import kotlin.math.ceil

/**
 * Measures Hub query shapes through DNQ sessions against an in-memory store.
 * The opt-in benchmark requires a dedicated Java Virtual Machine (JVM) for the test.
 * It clears the shared model hierarchy, replaces the shared store, and changes a JVM property.
 * This single-class command gives the benchmark its own test JVM. Run it from the repository root:
 * ```
 * DNQ_HUB_READ_BENCHMARK=1 ./gradlew :dnq:test --rerun \
 *   --tests 'kotlinx.dnq.query.coverage.HubUserReadBenchmark'
 * ```
 * Set DNQ_HUB_READ_LARGE_LINK to change the large link size from 1000. It must exceed 32.
 * The benchmark uses 1000 warmup runs and 800 samples per scenario and mode.
 *
 * For the base comparison, create a detached worktree at commit 1530b293 and copy only this source
 * file to the same path there. Run the same command in that worktree with the same settings.
 * Compare both modes of the large link and the "non-unique filter and sort" control.
 * The command forces a fresh test run.
 */
class HubUserReadBenchmark {
    class HubReadUser(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HubReadUser>()

        var login by xdRequiredStringProp(unique = true)
        var displayName by xdRequiredStringProp(unique = false, indexed = true)
        var cohort by xdRequiredIntProp()
        var profile by xdLink1(HubReadProfile)
    }

    class HubReadProfile(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HubReadProfile>()

        val attributes by xdChildren0_N(HubReadAttribute::profile)
    }

    class HubReadAttribute(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HubReadAttribute>()

        var profile: HubReadProfile by xdParent(HubReadProfile::attributes)
        var prototype by xdLink1(HubReadPrototype)
    }

    class HubReadPrototype(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HubReadPrototype>()
    }

    class PolyProfile(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PolyProfile>()
        val children by xdChildren0_N(PolyChild::polyProfile)
    }

    abstract class PolyChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PolyChild>()
        var polyProfile: PolyProfile by xdParent(PolyProfile::children)
    }

    class ConcreteChild(entity: Entity) : PolyChild(entity) {
        companion object : XdNaturalEntityType<ConcreteChild>()
    }

    private data class Fixture(
        val users: List<HubReadUser>,
        val smallProfile: HubReadProfile,
        val largeProfile: HubReadProfile,
        val smallAttributes: List<HubReadAttribute>,
        val largeAttributes: List<HubReadAttribute>,
        val unusedPrototypes: List<HubReadPrototype>,
        val sweep: Map<HubReadProfile, List<HubReadAttribute>>,
        val polyProfile: PolyProfile,
        val polyChildren: List<ConcreteChild>,
    )

    private data class Scenario(
        val name: String,
        val expected: List<List<EntityId>>,
        val read: () -> List<List<EntityId>>
    )

    private companion object {
        const val USER_COUNT = 1000
        const val SMALL_LINK_SIZE = 5
        const val DIRECT_CHILDREN_BOUND = 32
        const val PROTOTYPE_COUNT = 10
        val SWEEP = listOf(16, 31, 32, 33, 64)
        const val ROUNDS = 20
        const val WARMUP_PER_ROUND = 50
        const val SAMPLES_PER_ROUND = 40
        const val SWITCH = "dnq.query.directReads.enabled"
    }

    @Test
    fun `measure Hub reads and check ordered results in both switch modes`() {
        assumeTrue("Set DNQ_HUB_READ_BENCHMARK=1 to run", System.getenv("DNQ_HUB_READ_BENCHMARK") == "1")
        val largeSize = (System.getenv("DNQ_HUB_READ_LARGE_LINK") ?: "1000").toInt()
        require(largeSize > DIRECT_CHILDREN_BOUND) {
            "DNQ_HUB_READ_LARGE_LINK must exceed $DIRECT_CHILDREN_BOUND"
        }
        val databaseHome = Files.createTempDirectory("dnq-hub-read").toFile()
        val previous = System.getProperty(SWITCH)
        try {
            XdModel.hierarchy.clear()
            XdModel.registerNodes(
                HubReadUser, HubReadProfile, HubReadAttribute, HubReadPrototype,
                PolyProfile, PolyChild, ConcreteChild,
            )
            val store = StaticStoreContainer.init(databaseHome, "hubReadBenchmark", DatabaseType.MEMORY)
            val provider = StaticStoreContainer.dbProvider
            val database = StaticStoreContainer.db
            try {
                initMetaData(XdModel.hierarchy, store)
                val fixture = store.transactional { seed(largeSize) }
                val scenarios = store.transactional(readonly = true) { scenarios(fixture) }
                println(measure(store, scenarios, largeSize))
            } finally {
                try {
                    store.close()
                } finally {
                    try {
                        provider?.close()
                    } finally {
                        database?.close()
                    }
                }
            }
        } finally {
            if (previous == null) System.clearProperty(SWITCH) else System.setProperty(SWITCH, previous)
            XdModel.hierarchy.clear()
            check(databaseHome.deleteRecursively()) { "Could not delete $databaseHome" }
        }
    }

    private fun login(index: Int) = "user-" + index.toString().padStart(4, '0')

    private fun seed(largeSize: Int): Fixture {
        val users = List(USER_COUNT) { index ->
            HubReadUser.new {
                login = login(index)
                displayName = "name-${index % 32}"
                cohort = index % 32
                profile = HubReadProfile.new()
            }
        }
        val prototypes = List(PROTOTYPE_COUNT) { HubReadPrototype.new() }
        fun addAttributes(parent: HubReadProfile, size: Int): List<HubReadAttribute> {
            val attributes = List(size) { index ->
                HubReadAttribute.new { prototype = prototypes[index % SMALL_LINK_SIZE] }
            }
            // Attach in reverse so link insertion order cannot satisfy the result check.
            attributes.asReversed().forEach { it.profile = parent }
            return attributes
        }

        val smallProfile = users[0].profile
        val largeProfile = users[1].profile
        val polyProfile = PolyProfile.new()
        return Fixture(
            users, smallProfile, largeProfile,
            addAttributes(smallProfile, SMALL_LINK_SIZE), addAttributes(largeProfile, largeSize),
            prototypes.drop(SMALL_LINK_SIZE),
            SWEEP.associate { size -> HubReadProfile.new().let { it to addAttributes(it, size) } },
            polyProfile, List(SMALL_LINK_SIZE) { ConcreteChild.new { this.polyProfile = polyProfile } },
        )
    }

    private fun equality() = HubReadUser.all().query(HubReadUser::login eq login(0))

    private fun singleIds() = listOfNotNull(equality().singleOrNull()?.entity?.id)

    private fun <T : XdEntity> XdQuery<T>.readIds() = toList().map { it.entity.id }

    private fun unusedPrototypes(profile: HubReadProfile) =
        HubReadPrototype.all().exclude(profile.attributes.mapDistinct(HubReadAttribute::prototype))

    private fun scenarios(fixture: Fixture): List<Scenario> {
        // Derive membership from committed fixture entities, not from the queries under test.
        fun orderedIds(entities: List<XdEntity>) = entities.map { it.entity.id }.sortedBy { it.localId }
        val user = listOf(fixture.users[0].entity.id)
        val small = orderedIds(fixture.smallAttributes)
        val large = orderedIds(fixture.largeAttributes)
        val unusedIds = fixture.unusedPrototypes.map { it.entity.id }.toSet()
        // Exclusion keeps the left operand's order. Use the plain scan as the order reference.
        val unused = HubReadPrototype.all().readIds().filter { it in unusedIds }
        check(unused.size == unusedIds.size && unused.toSet() == unusedIds)
        val control = fixture.users.indices.reversed()
            .filter { it % 32 == 0 }
            .map { fixture.users[it].entity.id }
        return listOf(
            Scenario("unique equality / singleOrNull", listOf(user)) { listOf(singleIds()) },
            Scenario("unique equality / take(2)", listOf(user)) {
                listOf(equality().take(2).readIds())
            },
            Scenario("five children", listOf(small)) {
                listOf(fixture.smallProfile.attributes.readIds())
            },
            Scenario("children firstOrNull", listOf(small.take(1))) {
                listOf(listOfNotNull(fixture.smallProfile.attributes.firstOrNull()?.entity?.id))
            },
            Scenario("five polymorphic children", listOf(orderedIds(fixture.polyChildren))) {
                listOf(fixture.polyProfile.children.readIds())
            },
            Scenario("exclude mapped prototypes", listOf(unused)) {
                listOf(unusedPrototypes(fixture.smallProfile).readIds())
            },
            Scenario("composite Hub read", listOf(user, user, user, small, unused)) {
                val first = singleIds()
                val second = singleIds()
                val page = equality().take(2).toList()
                val profiles = page.map { it.profile }
                val children = profiles.flatMap { it.attributes.readIds() }
                val remaining = profiles.flatMap { unusedPrototypes(it).readIds() }
                listOf(first, second, page.map { it.entity.id }, children, remaining)
            },
            Scenario("large children link", listOf(large)) {
                listOf(fixture.largeProfile.attributes.readIds())
            },
            Scenario("non-unique filter and sort", listOf(control)) {
                val results = HubReadUser.all().query(HubReadUser::cohort eq 0)
                    .sortedBy(HubReadUser::login, asc = false)
                listOf(results.readIds())
            },
            Scenario("non-unique string equality miss", listOf(emptyList())) {
                listOf(HubReadUser.all().query(HubReadUser::displayName eq "missing").readIds())
            }
        ) + fixture.sweep.map { (profile, attributes) ->
            Scenario("${attributes.size} children", listOf(orderedIds(attributes))) {
                listOf(profile.attributes.readIds())
            }
        }
    }

    private fun measure(
        store: TransientEntityStore,
        scenarios: List<Scenario>,
        largeSize: Int
    ): String = buildString {
        val diagnostics = System.getProperty("dnq.query.collector.enabled") == "true" ||
            System.getProperty("dnq.query.fullscan.detection.enabled") == "true"
        if (diagnostics) appendLine("Diagnostics enabled. New direct reads are off in both switch positions.")
        val warmup = ROUNDS * WARMUP_PER_ROUND
        val sampleCount = ROUNDS * SAMPLES_PER_ROUND
        appendLine(
            "Store: memory. Users: $USER_COUNT. Ordinary profiles: ${USER_COUNT + SWEEP.size}. Prototypes: $PROTOTYPE_COUNT."
        )
        appendLine("Children per measured link: $SMALL_LINK_SIZE or $largeSize.")
        appendLine("Sweep: $SWEEP. The separate polymorphic link has $SMALL_LINK_SIZE children.")
        appendLine("Per scenario and mode: $warmup warmup runs, $sampleCount samples, $ROUNDS rounds.")
        appendLine("Each sample includes one read-only DNQ transaction from start through close.")
        appendLine("It includes query construction, iteration, and ordered entity identifier collection.")
        appendLine("It excludes fixture setup and validation. Times are in microseconds.")
        appendLine("%-32s | %-20s | %9s | %9s | %9s | %9s".format(
            Locale.ROOT, "Scenario", "Mode", "Mean", "p50", "p90", "p99"
        ))
        for (scenario in scenarios) {
            val samples = List(2) { LongArray(sampleCount) }
            fun runRounds(runs: Int, record: Boolean) {
                repeat(ROUNDS) { round ->
                    // Reverse mode order every round to balance drift between the modes.
                    repeat(2) { position ->
                        val mode = (round + position) % 2
                        System.setProperty(SWITCH, (mode == 0).toString())
                        repeat(runs) { i ->
                            val started = System.nanoTime()
                            val actual = store.transactional(readonly = true) { scenario.read() }
                            val elapsed = System.nanoTime() - started
                            check(actual == scenario.expected) {
                                "${scenario.name}, mode $mode: expected ${scenario.expected}, got $actual"
                            }
                            if (record) samples[mode][round * runs + i] = elapsed
                        }
                    }
                }
            }
            runRounds(WARMUP_PER_ROUND, record = false)
            runRounds(SAMPLES_PER_ROUND, record = true)

            samples.forEachIndexed { mode, times ->
                times.sort()
                fun percentile(p: Double) = times[ceil(p * times.size).toInt() - 1] / 1000.0
                val label = when {
                    diagnostics && mode == 0 -> "off (switch on)"
                    diagnostics -> "off (switch off)"
                    mode == 0 -> "new direct reads on"
                    else -> "new direct reads off"
                }
                appendLine("%-32s | %-20s | %9.2f | %9.2f | %9.2f | %9.2f".format(
                    Locale.ROOT, scenario.name, label, times.average() / 1000,
                    percentile(0.50), percentile(0.90), percentile(0.99)
                ))
            }
        }
    }
}
