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

import com.jetbrains.youtrackdb.api.config.OrderByNullsPlacement
import com.jetbrains.youtrackdb.api.gremlin.tokens.YTDBQueryConfigParam
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.youtrackdb.DeclaredLinkLabels
import org.apache.tinkerpop.gremlin.process.traversal.P
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.OptionsStrategy
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.LazyBarrierStrategy
import org.apache.tinkerpop.gremlin.process.traversal.util.DefaultTraversalStrategies
import java.util.concurrent.ConcurrentHashMap

sealed class GremlinQuery {

    // Labels inside filter blocks require whole-operand composition to preserve the driver.
    // Query nodes are immutable. Reuse cached child boundaries when persistent trees are extended.
    internal val membershipBoundary: Boolean by lazy { computeMembershipBoundary() }

    companion object {
        @JvmStatic
        val all = Where(GremlinBlock.All)

        @JvmStatic
        val none = Where(GremlinBlock.None)

        /**
         * Caps the number of stored orders to bound memory use.
         * At the limit, a query with no stored order uses the sorting path.
         */
        private const val ROOT_STRATEGY_ORDER_LIMIT = 16

        /**
         * Query threads share this map for lookups and inserts.
         * Only tests clear entries.
         * Each stored order holds the sorted strategy instances, with `null` in place of [OptionsStrategy].
         * The map holds no query options, query shapes, or traversal strategy lists.
         */
        private val rootStrategyOrders = ConcurrentHashMap<RootStrategyKey, List<TraversalStrategy<*>?>>()

        /** Clears stored orders between tests. Call when no queries are starting. */
        internal fun clearRootStrategyOrdersForTests() {
            synchronized(rootStrategyOrders) { rootStrategyOrders.clear() }
        }

        private val edgeEndpoints = setOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)

        private fun hasCommittedUniqueLinkIndex(gs: GraphTraversalSource, edgeLabel: String): Boolean {
            val session = (gs.graph as? YTDBGraphEmbedded)?.underlyingDatabaseSession ?: return false
            val edgeClass = session.schema.getClass(edgeLabel) ?: return false
            // This lookup returns committed indexes minus transaction drops.
            val indexes = session.sharedContext.indexManager.getClassInvolvedIndexes(session, edgeClass.name, edgeEndpoints)
            for (index in indexes) {
                if (index.type != SchemaClass.INDEX_TYPE.UNIQUE.name) continue
                val definition = index.definition
                if (definition.className != edgeClass.name) continue
                val properties = definition.properties
                if (properties.size == edgeEndpoints.size && edgeEndpoints.all { it in properties }) {
                    // A walk over a parent label can also see edges from its subclasses.
                    return edgeClass.subclasses.isEmpty()
                }
            }
            return false
        }

        private fun optionsWithNullsLast(strategies: TraversalStrategies): OptionsStrategy {
            val builder = OptionsStrategy.build()
            strategies.getStrategy(OptionsStrategy::class.java).ifPresent { existing ->
                existing.options.forEach { (key, value) -> builder.with(key, value) }
            }
            return builder
                .with(
                    YTDBQueryConfigParam.orderByNullsPlacementAsc.name,
                    OrderByNullsPlacement.LAST.name
                )
                .with(
                    YTDBQueryConfigParam.orderByNullsPlacementDesc.name,
                    OrderByNullsPlacement.LAST.name
                )
                .create()
        }

        private fun extractOptionsStrategy(strategies: TraversalStrategies): OptionsStrategy? =
            strategies.getStrategy(OptionsStrategy::class.java).orElse(null)

        /**
         * Creates an anonymous child traversal that carries [optionsStrategy], if any.
         *
         * When [optionsStrategy] is provided, it is added to the anonymous child traversal.
         * This propagates query-level config (e.g. `polymorphicQuery`) so that provider
         * optimization strategies (such as `YTDBGraphStepStrategy`) can read it when they
         * are applied to the child traversal.
         *
         * Only [OptionsStrategy] is propagated — not the full strategy list — to avoid
         * interfering with TinkerPop's own strategy application on child traversals.
         * The graph reference is not needed: TinkerPop propagates it automatically when
         * the child traversal is integrated into the parent (`union()`, `flatMap()`).
         *
         * The child's strategies container is replaced with a fresh [DefaultTraversalStrategies]
         * before adding [optionsStrategy]. `__.start()` aliases its strategies field to the
         * shared `TraversalStrategies.GlobalCache[EmptyGraph]` singleton; mutating it races
         * across threads (`ConcurrentModificationException` in `sortStrategies`) and leaks
         * options globally. A private container eliminates both issues — the child's
         * strategies are only probed via `getStrategy(OptionsStrategy.class)` before
         * TinkerPop's `lock()` overwrites them with the parent's.
         *
         * `GraphTraversal.with()` cannot be used here: it is a step modulator (configures
         * the preceding step), not traversal-wide config. Anonymous traversals need the
         * [OptionsStrategy] set directly via the admin API.
         */
        private fun anonymousChild(optionsStrategy: OptionsStrategy?): YT {
            val child = `__`.start<Any>()
            if (optionsStrategy != null) {
                val admin = child.asAdmin()
                admin.strategies = DefaultTraversalStrategies().apply { addStrategies(optionsStrategy) }
            }
            return child.asYT()
        }
    }

    fun then(block: GremlinBlock): GremlinQuery = when {
        block is GremlinBlock.All -> this
        block.type == BlockType.SLICE -> Slice.of(this, block)
        block is GremlinBlock.Sort -> SortBy.of(this, block)
        block.type == BlockType.ORDER -> Order.of(this, block)
        block is GremlinBlock.HasLabel -> Labeled.of(this, block.entityType)
        block is GremlinBlock.InLink -> FollowLink(this, LinkDirection.IN, block.linkName)
        block is GremlinBlock.OutLink -> FollowLink(this, LinkDirection.OUT, block.linkName)

        block is GremlinBlock.AndThen -> throw IllegalArgumentException("Nested andThen is not allowed")

        else -> when (this) {
            is Where -> Where(this.block.andThen(block))
            // Wrap (don't collapse): AndThen routes through ByIds.startTraversal/continueTraversal, so
            // the chained block lands on the direct `V(ids)` load. Collapsing to
            // `Where(IdWithin.andThen(block))` would instead emit `V().hasId(within).<block>` — a full
            // vertex scan, defeating the by-id direct access. (asBlock()=IdWithin is still used by the
            // set combiners; only this chaining path must avoid it.)
            is ByIds -> AndThen(this, block)
            is Labeled -> Labeled(this.inner.then(block), this.label)
            is AndThen -> AndThen(this.inner, this.block.andThen(block))
            else -> AndThen(this, block)
        }
    }

    internal fun start(
        gs: GraphTraversalSource,
        targetClass: (RID) -> String?,
        terminalResultLimit: Boolean
    ): YT = start(gs, targetClass, terminalResultLimit, DeclaredLinkLabels.EMPTY)

    internal fun start(
        gs: GraphTraversalSource,
        targetClass: (RID) -> String?,
        terminalResultLimit: Boolean,
        declaredLinks: DeclaredLinkLabels,
    ): YT = start(gs, lowerLinkEquality(gs, targetClass, terminalResultLimit, declaredLinks), declaredLinks)

    // Select once for the final tree. Recursive traversal construction never selects an access path.
    private fun lowerLinkEquality(
        gs: GraphTraversalSource,
        targetClass: (RID) -> String?,
        terminalResultLimit: Boolean,
        declaredLinks: DeclaredLinkLabels,
    ): GremlinQuery {
        fun orderKind(block: GremlinBlock): Int? = when (block) {
            GremlinBlock.Dedup, GremlinBlock.Reverse -> 0
            is GremlinBlock.Sort -> 1
            is GremlinBlock.AndThen -> orderKind(block.left)?.let { left -> orderKind(block.right)?.let { left + it } }
            else -> null
        }
        fun validSlice(block: GremlinBlock): Boolean = when (block) {
            is GremlinBlock.Limit, is GremlinBlock.Skip, is GremlinBlock.Tail -> true
            is GremlinBlock.AndThen -> validSlice(block.left) && validSlice(block.right)
            else -> false
        }
        var core: GremlinQuery = this
        var sorted = false
        var sliced = terminalResultLimit
        val wrappers = mutableListOf<GremlinQuery>()
        while (true) {
            val wrapper = core
            core = when (wrapper) {
                is SortBy -> { sorted = true; wrapper.inner }
                is ReversedOrder -> wrapper.inner
                is Order -> {
                    val kind = orderKind(wrapper.orderBlock) ?: return this
                    sorted = sorted || kind > 0
                    wrapper.inner
                }
                is Slice -> {
                    if (!validSlice(wrapper.sliceBlock)) return this
                    sliced = true
                    wrapper.inner
                }
                else -> break
            }
            wrappers += wrapper
        }
        if (sorted && sliced) return this
        val labeled = core as? Labeled ?: return this
        val link = (labeled.inner as? Where)?.block as? GremlinBlock.HasLinkTo ?: return this
        val resolvedTargetClass = targetClass(link.rid) ?: return this
        var physical: GremlinQuery = ByIds(listOf(link.rid), resolvedTargetClass)
            .then(GremlinBlock.InLink(link.linkName))
            .then(GremlinBlock.HasLabel(labeled.label))
        val edgeLabels = declaredLinks.labels(link.linkName)
        if (edgeLabels.size != 1 || !hasCommittedUniqueLinkIndex(gs, edgeLabels.single())) {
            physical = physical.then(GremlinBlock.Dedup)
        }
        for (wrapper in wrappers.asReversed()) {
            physical = when (wrapper) {
                is SortBy -> wrapper.copy(inner = physical)
                is ReversedOrder -> wrapper.copy(inner = physical)
                is Order -> wrapper.copy(inner = physical)
                is Slice -> wrapper.copy(inner = physical)
                else -> error("Unexpected result wrapper")
            }
        }
        return physical
    }

    /**
     * Matches queries that start with the same strategy instances in the same order and agree on
     * whether they contain an [Aggregate], a query node that filters its left side using results
     * collected from its right side. An Aggregate changes the root order by removing [LazyBarrierStrategy].
     *
     * Library strategy equality is class-based and can treat instances with different state as equal.
     * The key compares instance identity at each position to keep those instances distinct.
     * The library sorter uses only strategy classes, categories, and declared `applyPrior` and
     * `applyPost` dependencies. Reuse assumes those dependencies stay stable for each instance.
     * Queries eligible for reuse install [OptionsStrategy].
     * The key ignores the source [OptionsStrategy] because option values do not affect the order.
     */
    private class RootStrategyKey(strategies: TraversalStrategies, private val aggregate: Boolean) {
        private val ordered = strategies.filterNot { it is OptionsStrategy }
        private val identityHash = ordered.fold(aggregate.hashCode()) { hash, strategy ->
            31 * hash + System.identityHashCode(strategy)
        }

        override fun hashCode(): Int = identityHash

        override fun equals(other: Any?): Boolean =
            other is RootStrategyKey && aggregate == other.aggregate && ordered.size == other.ordered.size &&
                ordered.indices.all { ordered[it] === other.ordered[it] }
    }

    /**
     * Gives each traversal its own strategy list and fills the `null` slot with that query's options.
     * [DefaultTraversalStrategies] has no public way to load an already sorted order.
     * The subclass fills the protected set directly to avoid sorting.
     * Later `addStrategies`, `removeStrategies`, and `clone` calls keep the behavior of [DefaultTraversalStrategies].
     */
    private class OrderedRootStrategies(order: List<TraversalStrategy<*>?>, options: OptionsStrategy) :
        DefaultTraversalStrategies() {
        init {
            order.forEach { traversalStrategies.add(it ?: options) }
        }
    }

    fun start(gs: GraphTraversalSource): YT = start(gs, this, DeclaredLinkLabels.EMPTY)

    private fun start(gs: GraphTraversalSource, physical: GremlinQuery, declaredLinks: DeclaredLinkLabels): YT {
        val shape = if (GremlinQueryCollector.enabled) GremlinQueryShape.of(this) else null
        if (shape != null) GremlinQueryCollector.record(shape)
        val traversal = physical.startTraversal(gs, declaredLinks).traversal
        // Keep source options and set both sort directions to NULLS LAST without changing bytecode.
        // Provider strategies also read root options for nested traversals.
        val admin = traversal.asAdmin()
        val sourceStrategies = admin.strategies
        val options = optionsWithNullsLast(sourceStrategies)
        val aggregate = containsAggregate()
        // The collector adds a diagnostic strategy for each query shape.
        // Other container types keep their own strategy update behavior.
        val key = if (shape == null && sourceStrategies.javaClass == DefaultTraversalStrategies::class.java) {
            RootStrategyKey(sourceStrategies, aggregate)
        } else {
            null
        }
        // Reuse path: install the stored order without calling the library sorter.
        if (key != null) {
            val order = rootStrategyOrders[key]
            if (order != null) {
                admin.strategies = OrderedRootStrategies(order, options)
                return traversal
            }
        }

        // DefaultTraversalStrategies.addStrategies sorts the root order.
        // Removing LazyBarrierStrategy from DefaultTraversalStrategies sorts it again.
        admin.strategies = sourceStrategies.clone().apply {
            addStrategies(
                options,
//                GremlinCaseInsensitiveHasStrategy.instance(),
                GremlinCaseInsensitiveOrderStrategy.instance()
            )
        }
        if (aggregate) {
            // LazyBarrierStrategy inserts a `NoOpBarrierStep` after flat-map steps to bulk traversers.
            // An Aggregate already collects its whole right side into a side effect, and its left side
            // is an embedded child whose `V()` must stay directly followed by its `hasLabel(...)`
            // (see [Aggregate]). Only queries that contain an Aggregate are affected.
            admin.strategies.removeStrategies(LazyBarrierStrategy::class.java)
        }
        if (shape != null) admin.strategies.addStrategies(GremlinTranslationOutcomeStrategy(shape))
        // Skip the snapshot and lock when the store is full.
        if (key != null && rootStrategyOrders.size < ROOT_STRATEGY_ORDER_LIMIT) {
            val order = admin.strategies.map { if (it is OptionsStrategy) null else it }
            synchronized(rootStrategyOrders) {
                // Check again because another query can fill the last slot before this insert.
                if (rootStrategyOrders.size < ROOT_STRATEGY_ORDER_LIMIT) {
                    rootStrategyOrders.putIfAbsent(key, order)
                }
            }
        }
        return traversal
    }

    /** Whether this query is, or contains, an [Aggregate]. */
    internal fun containsAggregate(): Boolean = when (this) {
        is Aggregate -> true
        is Labeled -> inner.containsAggregate()
        is AndThen -> inner.containsAggregate()
        is FollowLink -> inner.containsAggregate()
        is SortBy -> inner.containsAggregate()
        is Order -> inner.containsAggregate()
        is ReversedOrder -> inner.containsAggregate()
        is Slice -> inner.containsAggregate()
        is UnionAll -> subqueries.any { it.containsAggregate() }
        is Where, is ByIds, is NestedCondition -> false
    }

    abstract fun shortName(): String

    protected data class YTBuilder(
        val traversal: YT,
        val counter: Int,
        val declaredLinks: DeclaredLinkLabels,
    ) {
        companion object {
            fun of(
                t: GraphTraversal<*, *>,
                declaredLinks: DeclaredLinkLabels,
                block: GremlinBlock? = null,
                counter: Int = 0,
            ) = YTBuilder(
                block?.traverse(t.asYT(), declaredLinks) ?: t.asYT(),
                counter,
                declaredLinks,
            )
        }

        fun combine(block: GremlinBlock) =
            YTBuilder(block.traverse(traversal, declaredLinks), counter, declaredLinks)
    }

    protected abstract fun startTraversal(gs: GraphTraversalSource, declaredLinks: DeclaredLinkLabels): YTBuilder
    protected abstract fun continueTraversal(
        t: YT,
        paramCounter: Int,
        ignoreSort: Boolean,
        declaredLinks: DeclaredLinkLabels,
    ): YTBuilder

    sealed class ConditionCombiner(
        val combineBlocks: (GremlinBlock, GremlinBlock) -> GremlinBlock,
        val combineIds: (List<RID>, List<RID>) -> List<RID>
    ) {
        data object Intersect : ConditionCombiner(
            combineBlocks = { a, b ->
                when {
                    a is GremlinBlock.None || b is GremlinBlock.None -> GremlinBlock.None
                    a is GremlinBlock.All -> b
                    b is GremlinBlock.All -> a
                    a == b -> a
                    else -> GremlinBlock.And(a, b)
                }
            },
            combineIds = { a, b -> a.filter(b::contains) }
        )

        data object Union : ConditionCombiner(
            combineBlocks = { a, b ->
                when {
                    a is GremlinBlock.None -> b
                    b is GremlinBlock.None -> a
                    a is GremlinBlock.All || b is GremlinBlock.All -> GremlinBlock.All
                    a == b -> a
                    else -> GremlinBlock.Or(a, b)
                }
            },
            combineIds = { a, b -> a + b.filter { !a.contains(it) } }
        )

        data object Difference : ConditionCombiner(
            combineBlocks = { a, b ->
                when {
                    a is GremlinBlock.None -> GremlinBlock.None
                    a is GremlinBlock.All -> GremlinBlock.Not(b)
                    b is GremlinBlock.All -> GremlinBlock.None
                    b is GremlinBlock.None -> a
                    a == b -> GremlinBlock.None
                    else -> GremlinBlock.And(a, GremlinBlock.Not(b))
                }
            },
            combineIds = { a, b -> a.filter { !b.contains(it) } }
        )

    }

    fun union(other: GremlinQuery): GremlinQuery =
        combineEfficient(other, ConditionCombiner.Union)
            ?: run {
                fun flatSubqueries(q: GremlinQuery): List<GremlinQuery> =
                    if (q is Order && q.inner is UnionAll && q.orderBlock == GremlinBlock.Dedup)
                        q.inner.subqueries
                    else listOf(q)
                UnionAll(flatSubqueries(this) + flatSubqueries(other)).then(GremlinBlock.Dedup)
            }

    fun intersect(other: GremlinQuery): GremlinQuery =
        combineEfficient(other, ConditionCombiner.Intersect)
            ?: Aggregate(this, other) { P.within(it) }

    fun difference(other: GremlinQuery): GremlinQuery =
        combineEfficient(other, ConditionCombiner.Difference)
            ?: Aggregate(this, other) { P.without(it) }

    fun unionAll(vararg queries: GremlinQuery) = UnionAll(listOf(this, *queries))

    /**
     * For an existence / `contains()` check: an equivalent query that loads [id] directly via
     * `g.V(id)` (a positional load through [ByIds]) and then applies this query's own filters — or
     * `null` when this query's shape cannot be soundly reduced to a single source vertex.
     *
     * It is sound only for filter-shaped queries whose result vertices are exactly their source
     * vertices that pass a filter: [Where] / [Labeled], plus sort/order/reverse wrappers (which do
     * not change the membership set). [FollowLink] and the aggregate forms map to *different*
     * vertices than their sources, and [Slice] (take/skip) depends on position, so those return
     * `null` and the caller must fall back to filtering the full traversal by id.
     *
     * This avoids the `g.V().hasLabel(T).hasId(rid)` → `SELECT FROM T WHERE @rid` class-extent scan
     * that an appended `hasId` produces (the id lands as a `~id.eq` predicate the planner can't
     * direct-fetch).
     */
    internal fun restrictToId(id: RID): GremlinQuery? = when (this) {
        is Where -> ByIds(listOf(id)).then(block)
        is Labeled -> inner.restrictToId(id)?.then(GremlinBlock.HasLabel(label))
        is SortBy -> inner.restrictToId(id)
        is Order -> inner.restrictToId(id)
        is ReversedOrder -> inner.restrictToId(id)
        else -> null
    }

    sealed class Condition(private val _block: GremlinBlock) : GremlinQuery() {
        override fun startTraversal(gs: GraphTraversalSource, declaredLinks: DeclaredLinkLabels): YTBuilder =
            YTBuilder.of(gs.V(), declaredLinks, _block)
        override fun continueTraversal(
            t: YT, paramCounter: Int, ignoreSort: Boolean, declaredLinks: DeclaredLinkLabels
        ): YTBuilder =
            YTBuilder.of(t.V(), declaredLinks, _block, paramCounter)

        override fun shortName(): String = _block.shortName

        fun combineBinary(other: Condition, combiner: (GremlinBlock, GremlinBlock) -> GremlinBlock): Condition =
            Where.of(combiner(_block, other._block))

        fun combineUnary(combiner: (GremlinBlock) -> GremlinBlock): Condition =
            Where.of(combiner(_block))

        fun asBlock() = _block
    }

    data class Where(val block: GremlinBlock) : Condition(block) {

        companion object {
            fun of(block: GremlinBlock): Where {
                require(block.type == BlockType.CONDITION || block.type == BlockType.COMBINE)
                return Where(block.simplify() ?: block)
            }
        }
    }

    // todo: think how to preserve the order of the parameters
    // todo: handle Take & Skip differently too
    // [entityType], when known, is the schema class the ids belong to. It does not change which
    // records match (an id already identifies exactly one record); it lets the query target
    // `FROM <entityType>` instead of `FROM V`. This matters in non-start positions (e.g. inside a
    // union, built via [continueTraversal]) where we can't use the direct `gs.V(ids)` form and would
    // otherwise emit `g.V().hasId(within)` → a full scan of every vertex.
    data class ByIds(val ids: List<RID>, val entityType: String? = null) : Condition(GremlinBlock.IdWithin(ids)) {
        // Direct by-id access: both positions use `V(ids)` (the ids go on the GraphStep → YTDB's
        // getElementsByIds, an O(1) positional load per id), NOT `V().hasId(...)` which the SQL
        // planner runs as `FETCH FROM CLASS` (a scan of the whole class extent + filter). [entityType],
        // when known, is kept only as a cheap residual label filter — the direct branch still applies
        // any remaining HasContainers — it no longer affects whether a scan happens.
        // gs.V() with no IDs traverses every vertex — wrong for an empty by-IDs query
        // (which can arise from optimiser reductions like ByIds(x).difference(ByIds(x))).
        override fun startTraversal(gs: GraphTraversalSource, declaredLinks: DeclaredLinkLabels): YTBuilder =
            if (ids.isEmpty()) YTBuilder.of(gs.V(), declaredLinks, GremlinBlock.None)
            else YTBuilder(gs.V(*ids.toTypedArray()).asYT(), 0, declaredLinks)
                .let { if (entityType != null) it.combine(GremlinBlock.HasLabel(entityType)) else it }

        override fun continueTraversal(
            t: YT, paramCounter: Int, ignoreSort: Boolean, declaredLinks: DeclaredLinkLabels
        ): YTBuilder =
            if (ids.isEmpty()) YTBuilder.of(t.V(), declaredLinks, GremlinBlock.None, paramCounter)
            else YTBuilder(t.V(*ids.toTypedArray()).asYT(), paramCounter, declaredLinks)
                .let { if (entityType != null) it.combine(GremlinBlock.HasLabel(entityType)) else it }
    }

    data class NestedCondition(val structure: List<String>, val condition: Condition) : Condition(
        buildBlock(structure, condition)
    ) {
        companion object {
            private fun buildBlock(structure: List<String>, condition: Condition): GremlinBlock {
                val chain = structure
                    .fold(GremlinBlock.All as GremlinBlock) { a, b ->
                        a.andThen(GremlinBlock.OutLink(b))
                    }
                    .andThen(condition.asBlock())
                val where = GremlinBlock.Where(chain)
                return where.simplify() ?: where
            }
        }
    }

    sealed class Chained(
        private val _inner: GremlinQuery,
        private val _block: GremlinBlock,
        private val dependsOnOrder: Boolean = false,
        private val isOrder: Boolean = false
    ) : GremlinQuery() {

        override fun startTraversal(gs: GraphTraversalSource, declaredLinks: DeclaredLinkLabels): YTBuilder =
            _inner.startTraversal(gs, declaredLinks).combine(_block)

        override fun continueTraversal(
            t: YT, paramCounter: Int, ignoreSort: Boolean, declaredLinks: DeclaredLinkLabels
        ): YTBuilder =
            _inner
                .continueTraversal(t, paramCounter, ignoreSort && !dependsOnOrder, declaredLinks)
                // todo: this optimization obviously brings some errors
                // .combine(if (isOrder && ignoreSort) GremlinBlock.All else _block)
                .combine(_block)

        override fun shortName(): String = _block.shortName
    }

    data class Labeled(val inner: GremlinQuery, val label: String) :
        Chained(inner, GremlinBlock.HasLabel(label)) {
        companion object {
            fun of(query: GremlinQuery, label: String): GremlinQuery =
                // Flatten nested Labeled with the same label: applying hasLabel("T") twice is idempotent.
                // Different labels (e.g. Labeled(X, "ChildIssue") inside Labeled(_, "Issue")) are kept
                // as-is since they represent two distinct hasLabel filters.
                Labeled(inner = if (query is Labeled && query.label == label) query.inner else query, label = label)
        }
    }

    data class AndThen(val inner: GremlinQuery, val block: GremlinBlock) :
        Chained(inner, block)

    data class Slice(
        val inner: GremlinQuery,
        val sliceBlock: GremlinBlock,
    ) : Chained(inner, sliceBlock, dependsOnOrder = true) {

        companion object {
            fun of(query: GremlinQuery, sliceBlock: GremlinBlock): GremlinQuery {
                require(sliceBlock.type == BlockType.SLICE)
                return Slice(
                    inner = (query as? Slice)?.inner ?: query,
                    sliceBlock = ((query as? Slice)?.sliceBlock ?: GremlinBlock.All).andThen(sliceBlock)
                )
            }
        }
    }

    enum class LinkDirection {
        IN, OUT
    }

    data class FollowLink(
        val inner: GremlinQuery,
        val direction: LinkDirection,
        val linkName: String
    ) : Chained(
        inner,
        when (direction) {
            LinkDirection.IN -> GremlinBlock.InLink(linkName)
            LinkDirection.OUT -> GremlinBlock.OutLink(linkName)
        },
    )

    data class UnionAll(val subqueries: List<GremlinQuery>) : GremlinQuery() {

        /**
         * Creates an anonymous child traversal (see [anonymousChild]) for each subquery, so that
         * query-level config such as `polymorphicQuery` reaches the branches.
         */
        private fun subtraversals(
            optionsStrategy: OptionsStrategy?,
            counter: Int,
            sortApplied: Boolean,
            declaredLinks: DeclaredLinkLabels,
        ): Pair<Array<YT>, Int> {
            val result = mutableListOf<YT>()
            var c = counter
            subqueries.forEach { sq ->
                val subRes = sq.continueTraversal(anonymousChild(optionsStrategy), c, sortApplied, declaredLinks)
                c = subRes.counter
                result.add(subRes.traversal)
            }

            return Pair(result.toTypedArray(), c)
        }

        override fun startTraversal(gs: GraphTraversalSource, declaredLinks: DeclaredLinkLabels): YTBuilder {
            val subi = subtraversals(
                extractOptionsStrategy(gs.strategies), 0, sortApplied = false, declaredLinks = declaredLinks
            )
            return YTBuilder.of(gs.union(*subi.first), declaredLinks, counter = subi.second)
        }

        override fun continueTraversal(
            t: YT, paramCounter: Int, ignoreSort: Boolean, declaredLinks: DeclaredLinkLabels
        ): YTBuilder {
            val subi = subtraversals(
                extractOptionsStrategy(t.asAdmin().strategies),
                paramCounter,
                ignoreSort,
                declaredLinks,
            )
            return YTBuilder.of(t.union(*subi.first), declaredLinks, counter = subi.second)
        }

        override fun shortName(): String = "unionAll"
    }

    /**
     * `left` filtered by membership in (or absence from) `right`.
     *
     * `right` runs first and its results are collected into the traversal side effect `aggr_N`
     * (`aggregate(...).fold()` leaves a single traverser). `left` is then built as an embedded
     * anonymous child of a `flatMap`, so its `V()` is the first step of its own traversal rather
     * than a bare `V()` in the middle of the outer one. Two things follow from that:
     *  - TinkerPop's `LazyBarrierStrategy` inserts a `NoOpBarrierStep` after every flat-map step
     *    but the first of a traversal. Mid-traversal it landed between `V()` and `hasLabel(...)`,
     *    which stopped YouTrackDB from folding the label into the graph step, so the step scanned
     *    every vertex in the database. As the first step of a child, `V()` never gets a barrier.
     *  - the child is a normal source of `hasLabel(...)`/`has(...)` steps, exactly like the
     *    branches of [UnionAll].
     *
     * The side effect is shared with the child, so `where(P.within/without("aggr_N"))` inside the
     * child sees it.
     */
    data class Aggregate(val left: GremlinQuery, val right: GremlinQuery, val fn: (String) -> P<String>) :
        GremlinQuery() {

        override fun startTraversal(gs: GraphTraversalSource, declaredLinks: DeclaredLinkLabels): YTBuilder =
            builder(right.startTraversal(gs, declaredLinks), ignoreSort = false)

        // we don't need sorting for the right part
        override fun continueTraversal(
            t: YT, paramCounter: Int, ignoreSort: Boolean, declaredLinks: DeclaredLinkLabels
        ): YTBuilder =
            builder(right.continueTraversal(t, paramCounter, ignoreSort = true, declaredLinks), ignoreSort)

        private fun builder(rightInner: YTBuilder, ignoreSort: Boolean): YTBuilder {
            val rightSetName = "aggr_" + rightInner.counter
            val collected = rightInner.traversal.aggregate(rightSetName).fold().asYT()

            val leftInner = left.continueTraversal(
                anonymousChild(extractOptionsStrategy(collected.asAdmin().strategies)),
                rightInner.counter + 1,
                ignoreSort = ignoreSort,
                declaredLinks = rightInner.declaredLinks,
            )
            return YTBuilder(
                collected.flatMap(leftInner.traversal.where(fn(rightSetName))).asYT(),
                leftInner.counter,
                rightInner.declaredLinks,
            )
        }

        override fun shortName(): String = "aggregate"
    }

    data class SortBy(val inner: GremlinQuery, val sortBlocks: List<GremlinBlock.Sort>) :
        Chained(inner, GremlinBlock.SortSequence(sortBlocks), isOrder = true) {

        // Keep the singleton constructor for callers that construct query-model leaves directly.
        constructor(inner: GremlinQuery, sortBlock: GremlinBlock.Sort) : this(inner, listOf(sortBlock))

        companion object {
            fun of(query: GremlinQuery, sortBlock: GremlinBlock.Sort): GremlinQuery {
                val wrappers = mutableListOf<SortBy>()
                var base = query
                while (base is SortBy) {
                    wrappers += base
                    base = base.inner
                }
                val existingBlocks = wrappers.flatMap { it.sortBlocks }
                return SortBy(base, listOf(sortBlock) + existingBlocks)
            }
        }
    }

    data class ReversedOrder(val inner: GremlinQuery) : Chained(inner, GremlinBlock.Reverse)

    /**
     * This query with the *outermost* sort/reverse wrappers removed, for operations whose result is
     * order-independent (emptiness, cardinality, membership). Sorting is a `CollectingBarrierStep`,
     * so leaving it in forces the whole result set to be materialized before the first traverser is
     * emitted — an `isEmpty()` behind an `order()` walks the entire link collection.
     *
     * Only [SortBy] and [ReversedOrder] are stripped, and only from the outside: [Order] may carry
     * [GremlinBlock.Dedup], which changes cardinality, and a sort *beneath* a [Slice] selects which
     * elements survive the slice, so neither may be dropped. Recursion stops at the first wrapper
     * that is neither of the two.
     */
    fun withoutResultOrder(): GremlinQuery = when (this) {
        is SortBy -> inner.withoutResultOrder()
        is ReversedOrder -> inner.withoutResultOrder()
        else -> this
    }

    data class Order(val inner: GremlinQuery, val orderBlock: GremlinBlock) :
        Chained(inner, orderBlock, isOrder = true) {

        companion object {
            fun of(query: GremlinQuery, orderBlock: GremlinBlock): GremlinQuery {
                require(orderBlock.type == BlockType.ORDER)
                return Order(
                    inner = (query as? Order)?.inner ?: query,
                    orderBlock = ((query as? Order)?.orderBlock ?: GremlinBlock.All).andThen(orderBlock)
                )
            }
        }
    }
}
