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
package kotlinx.dnq.migration

import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1_n

/** An oriented handle to a relationship description, checked against storage at use. */
class MigrationLink<K : MigrationLink.Kind> internal constructor(
    internal val definition: ScriptRelationship,
    private val end: ScriptRelationshipEnd,
    val target: String,
) {
    val owner: String get() = end.owner
    val name: String get() = end.name
    internal val cardinality get() = end.cardinality

    sealed interface Kind {
        sealed interface One : Kind
        sealed interface Many : Kind
    }

    /** One end whose target is supplied when constructing the relationship. */
    class End<K : Kind> internal constructor(internal val descriptor: ScriptRelationshipEnd)
}

/** Both directions of one immutable description. */
class MigrationRelationship<F : MigrationLink.Kind, R : MigrationLink.Kind> internal constructor(
    val forward: MigrationLink<F>,
    val reverse: MigrationLink<R>,
) {
    operator fun component1(): MigrationLink<F> = forward
    operator fun component2(): MigrationLink<R> = reverse
}

fun optionalOne(owner: String, name: String): MigrationLink.End<MigrationLink.Kind.One> =
    MigrationLink.End(ScriptRelationshipEnd(owner, name, _0_1))

fun requiredOne(owner: String, name: String): MigrationLink.End<MigrationLink.Kind.One> =
    MigrationLink.End(ScriptRelationshipEnd(owner, name, _1))

fun zeroOrMany(owner: String, name: String): MigrationLink.End<MigrationLink.Kind.Many> =
    MigrationLink.End(ScriptRelationshipEnd(owner, name, _0_n))

fun oneOrMany(owner: String, name: String): MigrationLink.End<MigrationLink.Kind.Many> =
    MigrationLink.End(ScriptRelationshipEnd(owner, name, _1_n))

fun <F : MigrationLink.Kind, R : MigrationLink.Kind> bidirectional(
    left: MigrationLink.End<F>,
    right: MigrationLink.End<R>,
): MigrationRelationship<F, R> = paired(left, right, aggregation = false)

/** The forward end points from the child to its parent. */
fun <R : MigrationLink.Kind> aggregation(
    child: MigrationLink.End<MigrationLink.Kind.One>,
    parent: MigrationLink.End<R>,
): MigrationRelationship<MigrationLink.Kind.One, R> = paired(child, parent, aggregation = true)

fun <K : MigrationLink.Kind> directed(end: MigrationLink.End<K>, target: String): MigrationLink<K> =
    MigrationLink(ScriptRelationship(end.descriptor, target), end.descriptor, target)

private fun <F : MigrationLink.Kind, R : MigrationLink.Kind> paired(
    left: MigrationLink.End<F>,
    right: MigrationLink.End<R>,
    aggregation: Boolean,
): MigrationRelationship<F, R> {
    val forward = left.descriptor
    val reverse = right.descriptor
    require(forward.owner != reverse.owner || !forward.name.equals(reverse.name, ignoreCase = true)) {
        "Reciprocal relationship ends on ${forward.owner} require distinct names"
    }
    // Keep handle order as written, but key the writer identically for either order of an ordinary pair.
    val definition = if (!aggregation && (forward.owner > reverse.owner ||
            forward.owner == reverse.owner && forward.name > reverse.name))
        ScriptRelationship(reverse, forward.owner, forward)
    else ScriptRelationship(forward, reverse.owner, reverse, aggregation)
    return MigrationRelationship(
        MigrationLink<F>(definition, forward, reverse.owner),
        MigrationLink<R>(definition, reverse, forward.owner),
    )
}
