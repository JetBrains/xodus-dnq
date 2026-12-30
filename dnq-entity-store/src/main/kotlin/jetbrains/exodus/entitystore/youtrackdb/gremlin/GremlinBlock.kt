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

import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertex
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import jetbrains.exodus.entitystore.youtrackdb.DeclaredLinkLabels
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import org.apache.tinkerpop.gremlin.process.traversal.Order
import org.apache.tinkerpop.gremlin.process.traversal.P
import org.apache.tinkerpop.gremlin.process.traversal.TextP
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__.values
import org.apache.tinkerpop.gremlin.structure.T

typealias YT = GraphTraversal<*, YTDBVertex>

enum class BlockType {
    SLICE,
    ORDER,
    LINK,
    CONDITION,
    COMBINE,
    COMPOSE
}

/**
 * @param isChainable True for pure vertex-property filter steps that can be chained directly
 *   (e.g. `.has("p","v").has("q","w")`) without a wrapping `.and(__.has(...), ...)`.
 *   Chainable types: [GremlinBlock.PropEqual], [GremlinBlock.PropWithin], [GremlinBlock.PropInRange],
 *   [GremlinBlock.PropNull], [GremlinBlock.PropNotNull], [GremlinBlock.HasLabel], [GremlinBlock.IdWithin].
 */
sealed class GremlinBlock(val shortName: String, val type: BlockType, val isChainable: Boolean = false) {

    abstract fun traverse(g: YT): YT

    open fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT = traverse(g)

    abstract fun describe(s: StringBuilder): StringBuilder

    /**
     * Recursively simplifies this block by propagating [All] and [None] identities through
     * compound blocks ([And], [Or], [Not], [AndThen], [Where]).
     *
     * Returns the simplified block if any simplification was possible, or `null` if the block
     * is already in its simplest form. Returning `null` (rather than `this`) is deliberate:
     * it lets callers use `block.simplify() ?: block` to avoid allocating a new object when
     * nothing changed, giving structural sharing for free.
     *
     * Implementations are recursive: each compound block first simplifies its children, then
     * applies its own identity rules (e.g. `And(All, x) → x`, `Or(None, x) → x`,
     * `Not(Not(x)) → x`). A new parent node is only allocated when a child actually changed,
     * so trees that need no simplification incur zero allocations beyond O(n) method calls.
     *
     * Leaf blocks (conditions, link steps, slice/order steps) always return `null`.
     */
    open fun simplify(): GremlinBlock? = null

    // TODO: not stack safe potentially?
    fun andThen(query: GremlinBlock) =
        if (this is All) query
        else if (query is All) this
        else AndThen(this, query)

    // todo: make this private, don't expose it to the outside. query parts should be composed using GremlinQuery.
    data class AndThen(val left: GremlinBlock, val right: GremlinBlock) : GremlinBlock("andThen", BlockType.COMPOSE) {
        override fun traverse(g: YT): YT {
            val h = left.traverse(g)
            val i = right.traverse(h)
            return i
        }

        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            right.traverse(left.traverse(g, declaredLinks), declaredLinks)

        override fun describe(s: StringBuilder) = right.describe(left.describe(s).append(", THEN "))
        override fun simplify(): GremlinBlock? {
            val sl = left.simplify()
            val sr = right.simplify()
            val l = sl ?: left
            val r = sr ?: right
            return when {
                l is All -> r
                r is All -> l
                l is None -> None
                r is None -> None
                sl != null || sr != null -> AndThen(l, r)
                else -> null
            }
        }
    }

    data class Or(val operands: List<GremlinBlock>) : GremlinBlock("or", BlockType.COMBINE) {
        constructor(left: GremlinBlock, right: GremlinBlock) : this(listOf(left, right))

        override fun traverse(g: YT): YT =
            g.or(*operands.map { it.traverse(`__`.start<Any>().asYT()) }.toTypedArray())

        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.or(*operands.map { it.traverse(`__`.start<Any>().asYT(), declaredLinks) }.toTypedArray())

        override fun describe(s: StringBuilder): StringBuilder {
            operands.forEachIndexed { i, op -> if (i > 0) s.append(" OR "); op.describe(s) }
            return s
        }

        override fun simplify(): GremlinBlock? {
            var changed = false
            val result = mutableListOf<GremlinBlock>()
            for (op in operands) {
                val s = op.simplify()
                val o = s ?: op
                if (s != null) changed = true
                when {
                    o is All -> return All
                    o is None -> changed = true       // drop — None is identity for Or
                    o is Or -> { result.addAll(o.operands); changed = true }  // flatten
                    else -> result.add(o)
                }
            }
            // Deduplication
            val deduped = LinkedHashSet(result)
            if (deduped.size < result.size) { result.clear(); result.addAll(deduped); changed = true }
            // Tautology checks
            if (result.size >= 2) {
                val linkNames = result.filterIsInstance<HasLink>().mapTo(HashSet()) { it.linkName }
                if (result.any { it is HasNoLink && it.linkName in linkNames }) return All
                val nullProps = result.filterIsInstance<PropNull>().mapTo(HashSet()) { it.property }
                if (result.any { it is PropNotNull && it.property in nullProps }) return All
            }
            // O9: coalesce same-property PropEqual / PropWithin operands into a single PropWithin
            if (result.size >= 2) {
                val propName = when (val first = result[0]) {
                    is PropEqual -> first.property
                    is PropWithin -> first.propName
                    else -> null
                }
                if (propName != null && result.all {
                    (it is PropEqual && it.property == propName) ||
                    (it is PropWithin && it.propName == propName)
                }) {
                    return PropWithin(propName, result.flatMap {
                        when (it) {
                            is PropEqual -> listOf(it.value)
                            is PropWithin -> it.within.toList()
                            else -> emptyList()
                        }
                    })
                }
            }
            return when {
                result.isEmpty() -> None
                result.size == 1 -> result[0]
                changed -> Or(result)
                else -> null
            }
        }
    }

    data class Where(val inner: GremlinBlock) : GremlinBlock("where", BlockType.CONDITION) {
        override fun traverse(g: YT): YT = g.where(inner.traverse(`__`.start<Any>().asYT()))
        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.where(inner.traverse(`__`.start<Any>().asYT(), declaredLinks))
        override fun describe(s: StringBuilder): StringBuilder = inner.describe(s.append("WHERE "))
        override fun simplify(): GremlinBlock? {
            val si = inner.simplify()
            val i = si ?: inner
            return when (i) {
                is All -> All
                is None -> None
                else -> if (si != null) Where(i) else null
            }
        }
    }

    data class And(val operands: List<GremlinBlock>) : GremlinBlock("and", BlockType.COMBINE) {
        constructor(left: GremlinBlock, right: GremlinBlock) : this(listOf(left, right))

        // O12: if every operand is a pure vertex-property filter, chain them directly
        // (.has().has()...) instead of wrapping in .and(__.has(), __.has(), ...).
        override fun traverse(g: YT): YT {
            if (operands.all { it.isChainable })
                return operands.fold(g) { t, op -> op.traverse(t) }

            // Native and residual evaluation agree for these scalar kinds. Type filters stay
            // outside this path because adjacent labels can merge with OR semantics (YTDB-1369).
            if (operands.any(::isEligibleMixedScalar) && operands.all {
                    isEligibleMixedScalar(it) || it is HasLinkTo || it is HasLink || it is HasNoLink
                }) {
                val (scalars, links) = operands.partition(::isEligibleMixedScalar)
                return (scalars + links).fold(g) { t, op -> op.traverse(t) }
            }
            return g.and(*operands.map { it.traverse(`__`.start<Any>().asYT()) }.toTypedArray())
        }

        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT {
            if (operands.all { it.isChainable })
                return operands.fold(g) { t, op -> op.traverse(t, declaredLinks) }
            if (operands.any(::isEligibleMixedScalar) && operands.all {
                    isEligibleMixedScalar(it) || it is HasLinkTo || it is HasLink || it is HasNoLink
                }) {
                val (scalars, links) = operands.partition(::isEligibleMixedScalar)
                return (scalars + links).fold(g) { t, op -> op.traverse(t, declaredLinks) }
            }
            return g.and(*operands.map {
                it.traverse(`__`.start<Any>().asYT(), declaredLinks)
            }.toTypedArray())
        }

        companion object {
            private val tokenKeys = T.values().map { it.accessor }.toSet()

            private fun isEligibleMixedScalar(block: GremlinBlock): Boolean = when (block) {
                is PropEqual -> block.property !in tokenKeys && block.value != null && block.value !is P<*>
                is PropWithin -> block.propName !in tokenKeys && block.within.none { it == null }
                else -> false
            }
        }

        override fun describe(s: StringBuilder): StringBuilder {
            operands.forEachIndexed { i, op -> if (i > 0) s.append(" AND "); op.describe(s) }
            return s
        }

        override fun simplify(): GremlinBlock? {
            var changed = false
            val result = mutableListOf<GremlinBlock>()
            for (op in operands) {
                val s = op.simplify()
                val o = s ?: op
                if (s != null) changed = true
                when {
                    o is None -> return None
                    o is All -> changed = true        // drop — All is identity for And
                    o is And -> { result.addAll(o.operands); changed = true }  // flatten
                    else -> result.add(o)
                }
            }
            // Deduplication
            val deduped = LinkedHashSet(result)
            if (deduped.size < result.size) { result.clear(); result.addAll(deduped); changed = true }
            // Contradiction checks
            if (result.size >= 2) {
                val linkNames = result.filterIsInstance<HasLink>().mapTo(HashSet()) { it.linkName }
                if (result.any { it is HasNoLink && it.linkName in linkNames }) return None
                val nullProps = result.filterIsInstance<PropNull>().mapTo(HashSet()) { it.property }
                if (result.any { it is PropNotNull && it.property in nullProps }) return None
            }
            return when {
                result.isEmpty() -> All
                result.size == 1 -> result[0]
                changed -> And(result)
                else -> null
            }
        }
    }

    data class Not(val query: GremlinBlock) : GremlinBlock("not", BlockType.COMBINE) {
        companion object {
            fun of(block: GremlinBlock): GremlinBlock = Not(block).let { it.simplify() ?: it }
        }

        override fun traverse(g: YT): YT = g.not(query.traverse(`__`.start<Any>().asYT()))
        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.not(query.traverse(`__`.start<Any>().asYT(), declaredLinks))

        override fun describe(s: StringBuilder): StringBuilder = query.describe(s.append("NOT "))
        override fun simplify(): GremlinBlock? {
            val sq = query.simplify()
            val q = sq ?: query
            return when (q) {
                is Not -> q.query
                is All -> None
                is None -> All
                is HasLink -> HasNoLink(q.linkName)
                is HasNoLink -> HasLink(q.linkName)
                is PropNull -> PropNotNull(q.property)
                is PropNotNull -> PropNull(q.property)
                else -> if (sq != null) Not(q) else null
            }
        }
    }

    data object All : GremlinBlock("all", BlockType.CONDITION) {
        override fun traverse(g: YT): YT = g
        override fun describe(s: StringBuilder): java.lang.StringBuilder = s.append("*")
    }

    data object None : GremlinBlock("none", BlockType.CONDITION) {
        override fun traverse(g: YT): YT = g.discard()

        override fun describe(s: StringBuilder): StringBuilder = s.append("none")

    }

    data object Dedup : GremlinBlock("dedup", BlockType.ORDER) {
        override fun traverse(g: YT): YT = g.dedup()
        override fun describe(s: StringBuilder): StringBuilder = s.append(".dedup()")
    }

    data class HasLabel(val entityType: String) : GremlinBlock("hl", BlockType.CONDITION, isChainable = true) {
        override fun traverse(g: YT): YT = g.hasLabel(entityType).asYT()
        override fun describe(s: StringBuilder): StringBuilder = s.append(".hasLabel(").append(entityType).append(")")
    }

    data class Limit(val limit: Long) : GremlinBlock("lim", BlockType.SLICE) {
        init {
            require(limit >= 0) { "Limit must be non-negative" }
        }

        override fun traverse(g: YT): YT = g.limit(limit)
        override fun describe(s: StringBuilder): StringBuilder = s.append(".limit(").append(limit).append(")")
    }

    data class Skip(val skip: Long) : GremlinBlock("skp", BlockType.SLICE) {
        init {
            require(skip >= 0) { "Skip must be non-negative" }
        }

        override fun traverse(g: YT): YT = g.skip(skip)
        override fun describe(s: StringBuilder): StringBuilder = s.append(".skip(").append(skip).append(")")
    }

    data class Tail(val tail: Long) : GremlinBlock("tail", BlockType.SLICE) {
        init {
            require(tail >= 0) { "Skip must be non-negative" }
        }

        override fun traverse(g: YT): YT = g.tail(tail)
        override fun describe(s: StringBuilder): StringBuilder = s.append(".tail(").append(tail).append(")")
    }

    data class PropEqual(val property: String, val value: Any?) : GremlinBlock("eq", BlockType.CONDITION, isChainable = true) {
        override fun traverse(g: YT): YT = g.has(property, value)
        override fun describe(s: StringBuilder): StringBuilder = s.append(property).append("=").append(value)
    }

    data class PropNull(val property: String) : GremlinBlock("nul", BlockType.CONDITION, isChainable = true) {
        override fun traverse(g: YT): YT = g.hasNot(property)
        override fun describe(s: StringBuilder): StringBuilder = s.append(property).append(" IS NULL")
    }

    data class PropNotNull(val property: String) : GremlinBlock("nn", BlockType.CONDITION, isChainable = true) {
        override fun traverse(g: YT): YT = g.has(property)
        override fun describe(s: StringBuilder): StringBuilder = s.append(property).append(" IS NOT NULL")
    }

    data class OutLink(val linkName: String) : GremlinBlock("olnk", BlockType.LINK) {
        override fun traverse(g: YT): YT = g.out(YTDBVertexEntity.edgeClassName(linkName)).asYT()
        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.out(*declaredLinks.labels(linkName)).asYT()
        override fun describe(s: StringBuilder): StringBuilder = s.append(".out(").append(linkName).append(")")
    }

    data class InLink(val linkName: String) : GremlinBlock("ilnk", BlockType.LINK) {
        override fun traverse(g: YT): YT = g.`in`(YTDBVertexEntity.edgeClassName(linkName)).asYT()
        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.`in`(*declaredLinks.labels(linkName)).asYT()
        override fun describe(s: StringBuilder): StringBuilder = s.append(".in(").append(linkName).append(")")
    }

    enum class StringCompare(
        val shortName: String,
        val predicate: (String?) -> P<String>
    ) {
        Equal("eq", { P.eq(it) }),
        Prefix("prefix", { TextP.startingWith(it) }),
        Suffix("suffix", { TextP.endingWith(it) }),
        Substring("substr", { TextP.containing(it) }),
    }

    data class MatchStringProp(
        val property: String,
        val op: StringCompare,
        val matchValue: String?,
        val isCollection: Boolean,
    ) : GremlinBlock("str$op", BlockType.CONDITION) {
        /** Builds the legacy traversal fallback for case-insensitive equality on a residual HasStep. */
        internal fun scalarFilterTraversal(): GraphTraversal<*, *> {
            val predicate = op.predicate(matchValue?.lowercase())
            return values<YTDBVertex, String>(property)
                .toLower()
                .`is`(predicate)
        }

        override fun traverse(g: YT): YT =
            if (isCollection) {
                val predicate = op.predicate(matchValue?.lowercase())
                g.where(
                    values<YTDBVertex, String>(property)
                        .unfold<String>()
                        .toLower()
                        .`is`(predicate)
                )
            } else {
                g.has(property, op.predicate(matchValue))
            }

        override fun describe(s: StringBuilder): StringBuilder =
            s.append(property).append(" ").append(op.shortName).append(" ").append(matchValue)
    }

    data class HasElement(val property: String, val value: Any) : GremlinBlock("he", BlockType.CONDITION) {
        override fun traverse(g: YT): YT {
            val elements = values<YTDBVertex, Any>(property).unfold<Any>()
            return g.where(
                if (value is String) elements.toLower().`is`(value.lowercase())
                else elements.`is`(value)
            )
        }

        override fun describe(s: StringBuilder): StringBuilder = s.append(property).append(" hasElement ").append(value)
    }

    data class HasLinkTo(val linkName: String, val rid: RID) : GremlinBlock("hlt", BlockType.CONDITION) {
        override fun traverse(g: YT): YT =
            g.where(
                `__`
                    .out(YTDBVertexEntity.edgeClassName(linkName))
                    .hasId(rid)
            )
                .asYT()

        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.where(`__`.out(*declaredLinks.labels(linkName)).hasId(rid)).asYT()

        override fun describe(s: StringBuilder): StringBuilder =
            s.append("hasLinkTo(").append(linkName).append(", ").append(rid).append(")")
    }

    data class HasLink(val linkName: String) : GremlinBlock("hl", BlockType.CONDITION) {
        override fun traverse(g: YT): YT =
            g.where(`__`.out(YTDBVertexEntity.edgeClassName(linkName)))

        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.where(`__`.out(*declaredLinks.labels(linkName)))

        override fun describe(s: StringBuilder): StringBuilder =
            s.append("hasLink(").append(linkName).append(")")
    }

    data class HasNoLink(val linkName: String) : GremlinBlock("hnl", BlockType.CONDITION) {
        override fun traverse(g: YT): YT =
            g.not(`__`.out(YTDBVertexEntity.edgeClassName(linkName)))

        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            g.not(`__`.out(*declaredLinks.labels(linkName)))

        override fun describe(s: StringBuilder): StringBuilder =
            s.append("hasNoLink(").append(linkName).append(")")
    }

    data class PropInRange(val propName: String, val min: Comparable<*>, val max: Comparable<*>) :
        GremlinBlock("pb", BlockType.CONDITION, isChainable = true) {
        override fun traverse(g: YT): YT =
            g.has(propName, P.gte(min).and(P.lte(max)))

        override fun describe(s: StringBuilder): StringBuilder =
            s.append(min).append(" <= ").append(propName).append(" <= ").append(max)

    }

    data class PropWithin(val propName: String, val within: Collection<*>) : GremlinBlock("pw", BlockType.CONDITION, isChainable = true) {
        override fun traverse(g: YT): YT =
            g.has(propName, P.within<Any>(within))

        override fun describe(s: StringBuilder): StringBuilder =
            s.append(propName).append(" within ").append(within)

    }

    data class IdWithin(val within: Collection<RID>) : GremlinBlock("idw", BlockType.CONDITION, isChainable = true) {
        override fun traverse(g: YT): YT = g.hasId(P.within(within))

        override fun describe(s: StringBuilder): StringBuilder = s.append("id within ").append(within)

    }

    enum class SortDirection {
        ASC, DESC
    }

    // GremlinQuery configures both sort directions to absolute NULLS LAST.
    data class Sort(val by: By, val direction: SortDirection) : GremlinBlock("sb", BlockType.ORDER) {
        sealed interface By
        class ByProp(val propName: String) : By
        class ByLinked(val linkName: String, val propName: String) : By

        private val order: Order
            get() = when (direction) {
                SortDirection.ASC -> Order.asc
                SortDirection.DESC -> Order.desc
            }

        /** Appends this logical sort key to an already-open Gremlin order step. */
        fun appendToOrder(g: YT): YT = when (val sortBy = by) {
            is ByProp -> g.by(sortBy.propName, order).asYT()
            is ByLinked -> {
                val edgeLabel = YTDBVertexEntity.edgeClassName(sortBy.linkName)
                g.by(`__`.out(edgeLabel).values<Any>(sortBy.propName), order).asYT()
            }
        }

        fun appendToOrder(g: YT, declaredLinks: DeclaredLinkLabels): YT = when (val sortBy = by) {
            is ByProp -> g.by(sortBy.propName, order).asYT()
            is ByLinked -> g.by(
                `__`.out(*declaredLinks.labels(sortBy.linkName)).values<Any>(sortBy.propName),
                order
            ).asYT()
        }

        override fun traverse(g: YT): YT = g.order().asYT().let(::appendToOrder)
        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            appendToOrder(g.order().asYT(), declaredLinks)

        override fun describe(s: StringBuilder): StringBuilder =
            s.append(".sortBy(").append(by).append(", ").append(direction).append(")")

    }

    /** A composite sort operation used by [GremlinQuery.SortBy] for adjacent sort keys. */
    internal class SortSequence(private val sorts: List<Sort>) : GremlinBlock("sb", BlockType.ORDER) {
        init {
            require(sorts.isNotEmpty()) { "SortBy must contain at least one sort block" }
        }

        override fun traverse(g: YT): YT =
            if (sorts.size == 1) {
                sorts.single().traverse(g)
            } else {
                sorts.fold(g.order().asYT()) { ordered, sort -> sort.appendToOrder(ordered) }
            }

        override fun traverse(g: YT, declaredLinks: DeclaredLinkLabels): YT =
            if (sorts.size == 1) {
                sorts.single().traverse(g, declaredLinks)
            } else {
                sorts.fold(g.order().asYT()) { ordered, sort -> sort.appendToOrder(ordered, declaredLinks) }
            }

        override fun describe(s: StringBuilder): StringBuilder =
            sorts.fold(s) { result, sort -> sort.describe(result) }
    }

    companion object {
        /**
         * The native fallback for a string equality that remains after provider optimizations.
         * This deliberately returns the existing [MatchStringProp] representation rather than
         * changing [PropEqual], because MATCH and YTDBGraphStep must retain their pushdown paths.
         */
        fun caseInsensitiveStringEqual(property: String, value: String): MatchStringProp =
            MatchStringProp(
                property = property,
                op = StringCompare.Equal,
                matchValue = value,
                isCollection = false,
            )

        /**
         * Ascending order by the local entity id — the order Xodus gives a link read for free.
         *
         * Xodus stores link targets as duplicates of the links table keyed by the order-preserving
         * serialized `LinkValue` (`linkId, typeId, localId`), so iterating a link yields targets in
         * ascending `(typeId, localId)`; for same-type targets that is creation order. YouTrackDB's
         * adjacency is a `LinkBag` keyed by *edge* RID with decreasing temporary positions for new
         * records, so a raw traversal returns an order that is neither creation order nor stable
         * across the flush boundary. Reads of a single entity's link declare this order so the
         * Gremlin path matches both the Xodus contract and `YTDBVertexEntity.getLinks`.
         *
         * Known limitation: this is a single sort key, `localEntityId`, which is a *per-type*
         * sequence, while `getLinks` orders by the full `(typeId, localId)`. Where the targets of one
         * link span several concrete types the two paths can therefore disagree on the relative order
         * of targets from different types (their local ids tie). Callers that append [HasLabel] — the
         * `Xd*Link` delegates do — are unaffected, since all their targets share a type. YouTrackDB
         * exposes no per-vertex type discriminator to sort on, so the second key cannot currently be
         * expressed here.
         */
        val LocalIdAsc =
            Sort(Sort.ByProp(YTDBVertexEntity.LOCAL_ENTITY_ID_PROPERTY_NAME), SortDirection.ASC)
    }

    data object Reverse : GremlinBlock("rev", BlockType.ORDER) {
        override fun traverse(g: YT): YT =
            g.fold().reverse<Any>().unfold<Any>().asYT()

        override fun describe(s: StringBuilder): StringBuilder = s.append(".reverse()")
    }
}

@Suppress("UNCHECKED_CAST")
fun GraphTraversal<*, *>.asYT(): YT = this as YT
