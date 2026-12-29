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
import kotlinx.dnq.migration.MigrationLink.Kind.Many
import kotlinx.dnq.migration.MigrationLink.Kind.One

/** A stored direction. Scripts specify width; the active model supplies requiredness. */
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

    /** Ordinary paired association. Both named directions are maintained together. */
    class End<K : Kind> internal constructor(internal val descriptor: ScriptRelationshipEnd) {
        infix fun <R : Kind> opposite(other: End<R>): MigrationRelationship<K, R> =
            paired(descriptor, other.descriptor, aggregation = false)
    }

    /** A single parent role, including one of several possible roles on the same child. */
    class Parent internal constructor(private val descriptor: ScriptRelationshipEnd) {
        infix fun <R : Kind> opposite(other: Children<R>): MigrationRelationship<One, R> =
            paired(descriptor, other.descriptor, aggregation = true)
    }

    class Children<K : Kind> internal constructor(internal val descriptor: ScriptRelationshipEnd)
}

/** Directions in declaration order. Both are outgoing links on their own owners. */
class MigrationRelationship<L : MigrationLink.Kind, R : MigrationLink.Kind> internal constructor(
    val left: MigrationLink<L>,
    val right: MigrationLink<R>,
) {
    operator fun component1(): MigrationLink<L> = left
    operator fun component2(): MigrationLink<R> = right
}

fun link(owner: String, name: String, target: String): MigrationLink<One> =
    directed(ScriptRelationshipEnd(owner, name, _0_1), target)

fun links(owner: String, name: String, target: String): MigrationLink<Many> =
    directed(ScriptRelationshipEnd(owner, name, _0_n), target)

fun link(owner: String, name: String): MigrationLink.End<One> =
    MigrationLink.End(ScriptRelationshipEnd(owner, name, _0_1))

fun links(owner: String, name: String): MigrationLink.End<Many> =
    MigrationLink.End(ScriptRelationshipEnd(owner, name, _0_n))

fun parent(owner: String, name: String): MigrationLink.Parent =
    MigrationLink.Parent(ScriptRelationshipEnd(owner, name, _0_1))

fun child(owner: String, name: String): MigrationLink.Children<One> =
    MigrationLink.Children(ScriptRelationshipEnd(owner, name, _0_1))

fun children(owner: String, name: String): MigrationLink.Children<Many> =
    MigrationLink.Children(ScriptRelationshipEnd(owner, name, _0_n))

private fun <K : MigrationLink.Kind> directed(end: ScriptRelationshipEnd, target: String): MigrationLink<K> =
    MigrationLink(ScriptRelationship(end, target), end, target)

private fun <L : MigrationLink.Kind, R : MigrationLink.Kind> paired(
    left: ScriptRelationshipEnd, right: ScriptRelationshipEnd, aggregation: Boolean,
): MigrationRelationship<L, R> {
    require(left.owner != right.owner || !left.name.equals(right.name, ignoreCase = true)) {
        "Reciprocal relationship ends on ${left.owner} require distinct names"
    }
    // Ordinary pairs share a writer even when another script declares them in reverse order.
    val definition = if (!aggregation && (left.owner > right.owner ||
            left.owner == right.owner && left.name > right.name))
        ScriptRelationship(right, left.owner, left)
    else ScriptRelationship(left, right.owner, right, aggregation)
    return MigrationRelationship(
        MigrationLink<L>(definition, left, right.owner),
        MigrationLink<R>(definition, right, left.owner),
    )
}
