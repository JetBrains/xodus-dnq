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
package jetbrains.exodus.entitystore.youtrackdb.gremlin

import com.google.common.truth.Truth.assertThat
import com.jetbrains.youtrackdb.api.config.OrderByNullsPlacement
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.entitystore.youtrackdb.testutil.OTestMixin
import org.apache.tinkerpop.gremlin.process.traversal.P
import org.apache.tinkerpop.gremlin.process.traversal.Traversal
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.OptionsStrategy
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.LazyBarrierStrategy
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies
import org.apache.tinkerpop.gremlin.process.traversal.util.EmptyTraversalStrategies
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

/**
 * Checks that equivalent queries reuse the sorted root order without calling the library sorter.
 * Checks that each traversal keeps its own strategy list and options.
 */
class GremlinRootStrategyReuseTest : OTestMixin {

    @Rule
    @JvmField
    val youTrackDbRule = InMemoryYouTrackDB(initializeIssueSchema = false)

    override val youTrackDb = youTrackDbRule

    private val plain = GremlinQuery.all
    private val sorted = plain.then(GremlinBlock.Sort(GremlinBlock.Sort.ByProp("name"), GremlinBlock.SortDirection.ASC))
    private val aggregate = GremlinQuery.Aggregate(plain, plain) { P.without(it) }
    private val asc = YTDBQueryConfigParam.orderByNullsPlacementAsc.name
    private val desc = YTDBQueryConfigParam.orderByNullsPlacementDesc.name
    private val polymorphic = YTDBQueryConfigParam.polymorphicQuery.name
    private val valueKey = "source-value"
    private val nullsLast = mapOf(asc to OrderByNullsPlacement.LAST.name, desc to OrderByNullsPlacement.LAST.name)

    private var previousCollectorSwitch: Boolean? = null

    @Before
    fun isolateReuseState() {
        assumeFalse("The JVM system property enables the query collector",
            System.getProperty("dnq.query.collector.enabled") == "true")
        previousCollectorSwitch = GremlinQueryCollector.setEnabledForTests(false)
        GremlinQuery.clearRootStrategyOrdersForTests()
    }

    @After
    fun restoreCollectorSwitch() {
        previousCollectorSwitch?.let {
            GremlinQuery.clearRootStrategyOrdersForTests()
            GremlinQueryCollector.setEnabledForTests(it)
        }
    }

    // Compare sort counts, order, options, and isolation across plain, sorted, and Aggregate queries.
    // An Aggregate filters its left side using results collected from its right side.
    @Test
    fun `repeated starts reuse the sorted root order without sorting`(): Unit = withStoreTx { tx ->
        val counts = linkedMapOf<String, List<Int>>()
        val sharedProbe = SortProbe()
        val sharedBase = tx.g().withStrategies(sharedProbe)
        val filter = plain.then(GremlinBlock.HasLabel("Issue"))
        val cases = listOf("plain" to plain, "sorted" to sorted, "filter" to filter,
            "aggregate" to aggregate, "options" to plain)
        for ((name, query) in cases) {
            val probe = if (name == "options") SortProbe() else sharedProbe
            val base = if (name == "options") tx.g().withStrategies(probe) else sharedBase
            // Vary source options only in the options case.
            fun source(value: Int): GraphTraversalSource =
                if (name == "options") {
                    base.with(polymorphic, false).with(valueKey, value)
                        .with(asc, OrderByNullsPlacement.FIRST.name)
                        .with(desc, OrderByNullsPlacement.FIRST.name)
                } else {
                    base
                }

            val deltas = mutableListOf<Int>()
            // Count sorter runs during query start, not during source setup.
            fun start(gs: GraphTraversalSource): TraversalStrategies {
                val before = probe.sorts
                return query.start(gs).asAdmin().strategies.also { deltas += probe.sorts - before }
            }

            val firstSource = source(0)
            val nextSource = source(1)
            val lastSource = source(2)
            if (name == "options") {
                val expected = firstSource.strategies.filterNot { it is OptionsStrategy }
                for (gs in listOf(nextSource, lastSource)) {
                    val actual = gs.strategies.filterNot { it is OptionsStrategy }
                    assertThat(actual.size).isEqualTo(expected.size)
                    for (index in expected.indices) {
                        assertThat(actual[index]).isSameInstanceAs(expected[index])
                    }
                }
            }
            val cold = start(firstSource)
            val hit = start(firstSource)
            val next = start(nextSource)
            val last = start(lastSource)
            counts[name] = deltas.toList()
            println("Root sorts for $name (first, same source, next, last): $deltas")

            assertThat(hit).isNotSameInstanceAs(cold)
            assertThat(hit).isNotSameInstanceAs(next)
            assertThat(options(hit)).isNotSameInstanceAs(options(cold))
            assertThat(options(hit)).isNotSameInstanceAs(options(next))
            assertEquivalentOrder(cold, hit)
            assertEquivalentOrder(cold, next)
            assertEquivalentOrder(cold, last)
            assertConstraints(hit.toList())
            for ((strategies, value) in listOf(cold to 0, hit to 0, next to 1, last to 2)) {
                val expected = if (name == "options") nullsLast + mapOf(polymorphic to false, valueKey to value) else nullsLast
                assertThat(options(strategies).options).isEqualTo(expected)
                assertThat(strategies.getStrategy(GremlinCaseInsensitiveOrderStrategy::class.java).isPresent).isTrue()
                assertThat(strategies.getStrategy(LazyBarrierStrategy::class.java).isPresent).isEqualTo(query !== aggregate)
            }

            val clone = hit.clone()
            clone.removeStrategies(OptionsStrategy::class.java)
            assertThat(clone.getStrategy(OptionsStrategy::class.java).isPresent).isFalse()
            assertThat(options(hit).options).isEqualTo(options(cold).options)
            hit.removeStrategies(GremlinCaseInsensitiveOrderStrategy::class.java)
            assertThat(hit.getStrategy(GremlinCaseInsensitiveOrderStrategy::class.java).isPresent).isFalse()
            assertEquivalentOrder(cold, next)
            assertEquivalentOrder(cold, query.start(firstSource).asAdmin().strategies)
        }
        assertThat(counts).containsExactlyEntriesIn(mapOf(
            "plain" to listOf(1, 0, 0, 0),
            "sorted" to listOf(0, 0, 0, 0),
            "filter" to listOf(0, 0, 0, 0),
            "aggregate" to listOf(2, 0, 0, 0),
            "options" to listOf(1, 0, 0, 0)
        ))
    }

    // Measure only query starts. Source setup sorts on its own.
    @Test
    fun `concurrent starts keep their own options`() = withStoreTx { tx ->
        val workers = 6
        val probe = SortProbe()
        val base = tx.g().withStrategies(probe)
        val queries = listOf(plain, sorted, aggregate)
        val inputs = List(workers) { index ->
            base.with(polymorphic, index % 2 == 0).with(valueKey, index) to queries[index % queries.size]
        }

        val pool = Executors.newFixedThreadPool(workers)
        try {
            fun startOnWorkers(): List<TraversalStrategies> {
                val ready = CountDownLatch(workers)
                val start = CountDownLatch(1)
                val results = inputs.mapIndexed { index, (gs, query) ->
                    pool.submit<List<TraversalStrategies>> {
                        ready.countDown()
                        check(start.await(10, SECONDS))
                        List(8) {
                            val strategies = query.start(gs).asAdmin().strategies
                            assertThat(options(strategies).options)
                                .isEqualTo(nullsLast + mapOf(polymorphic to (index % 2 == 0), valueKey to index))
                            assertThat(strategies.getStrategy(LazyBarrierStrategy::class.java).isPresent)
                                .isEqualTo(query !== aggregate)
                            strategies
                        }
                    }
                }
                check(ready.await(10, SECONDS))
                start.countDown()
                return results.flatMap { it.get(10, SECONDS) }
            }

            // Warm each worker's source and query on the test thread.
            val warm = inputs.map { (gs, query) -> query.start(gs).asAdmin().strategies }
            val before = probe.sorts
            val reused = startOnWorkers()
            assertThat(probe.sorts - before).isEqualTo(0)

            // Let workers start together with an empty store.
            GremlinQuery.clearRootStrategyOrdersForTests()
            val overlap = startOnWorkers()
            assertPrivateStrategies(warm + reused + overlap)
        } finally {
            pool.shutdownNow()
            check(pool.awaitTermination(10, SECONDS))
        }
    }

    @Test
    fun `empty strategy containers do not share a stored order with plain ones`() = withStoreTx { tx ->
        val graph = tx.g().graph
        val emptyStrategies = EmptyTraversalStrategies.instance()
        val emptySource = GraphTraversalSource(graph, emptyStrategies)
        val plainSource = GraphTraversalSource(graph, DefaultTraversalStrategies())
        for (sources in listOf(listOf(emptySource, plainSource), listOf(plainSource, emptySource))) {
            GremlinQuery.clearRootStrategyOrdersForTests()
            for (source in sources + plainSource) {
                val strategies = plain.start(source).asAdmin().strategies
                if (source === plainSource) {
                    assertThat(options(strategies).options).isEqualTo(nullsLast)
                    assertThat(strategies.getStrategy(GremlinCaseInsensitiveOrderStrategy::class.java).isPresent)
                        .isTrue()
                } else {
                    assertThat(strategies).isSameInstanceAs(emptyStrategies)
                }
            }
        }
    }

    @Test
    fun `full store keeps saved orders and sorts unseen orders on each start`() = withStoreTx { tx ->
        val base = tx.g()
        val admitted = List(16) { SortProbe().let { it to base.withStrategies(it) } }
        val overflowProbe = SortProbe()
        val overflowSource = base.withStrategies(overflowProbe)
        for ((probe, source) in admitted) {
            val before = probe.sorts
            plain.start(source)
            assertThat(probe.sorts - before).isEqualTo(1)
        }

        repeat(2) {
            val before = overflowProbe.sorts
            plain.start(overflowSource)
            assertThat(overflowProbe.sorts - before).isEqualTo(1)
        }
        for ((probe, source) in admitted) {
            val before = probe.sorts
            plain.start(source)
            assertThat(probe.sorts - before).isEqualTo(0)
        }
    }

    private fun assertPrivateStrategies(results: List<TraversalStrategies>) {
        val containers = Collections.newSetFromMap(IdentityHashMap<TraversalStrategies, Boolean>())
        val optionInstances = Collections.newSetFromMap(IdentityHashMap<OptionsStrategy, Boolean>())
        for (strategies in results) {
            assertThat(containers.add(strategies)).isTrue()
            assertThat(optionInstances.add(options(strategies))).isTrue()
        }
    }

    // Require an OptionsStrategy in the strategy list.
    private fun options(strategies: TraversalStrategies): OptionsStrategy =
        strategies.getStrategy(OptionsStrategy::class.java).orElseThrow()

    // Compare iterator order with list order, then compare classes and non-option instances with the expected order.
    private fun assertEquivalentOrder(expected: TraversalStrategies, actual: TraversalStrategies) {
        val order = actual.toList()
        assertThat(actual.iterator().asSequence().toList()).containsExactlyElementsIn(order).inOrder()
        assertThat(order.map { it.javaClass }).containsExactlyElementsIn(expected.toList().map { it.javaClass }).inOrder()
        for ((first, second) in expected.toList().zip(order)) {
            if (first !is OptionsStrategy) assertThat(second).isSameInstanceAs(first)
        }
    }

    // Check category order and declared dependencies between strategies present in the list.
    private fun assertConstraints(order: List<TraversalStrategy<*>>) {
        val categories = order.map { TraversalStrategies.STRATEGY_CATEGORIES.indexOf(it.traversalCategory) }
        assertThat(categories).doesNotContain(-1)
        assertThat(categories).containsExactlyElementsIn(categories.sorted()).inOrder()
        val positions = order.mapIndexed { index, strategy -> strategy.javaClass to index }.toMap()
        for ((index, strategy) in order.withIndex()) {
            strategy.applyPrior().forEach { positions[it]?.let { prior -> assertThat(prior).isLessThan(index) } }
            strategy.applyPost().forEach { positions[it]?.let { post -> assertThat(post).isGreaterThan(index) } }
        }
    }

    /**
     * Counts runs of the library sorter, [TraversalStrategies.sortStrategies].
     * The library sorter calls `applyPrior()` once on each strategy per run.
     */
    private class SortProbe : AbstractTraversalStrategy<TraversalStrategy.OptimizationStrategy>(),
        TraversalStrategy.OptimizationStrategy {

        private val count = AtomicInteger()
        val sorts: Int get() = count.get()

        override fun applyPrior(): Set<Class<out TraversalStrategy.OptimizationStrategy>> {
            count.incrementAndGet()
            return emptySet()
        }

        override fun apply(traversal: Traversal.Admin<*, *>) = Unit
    }
}
