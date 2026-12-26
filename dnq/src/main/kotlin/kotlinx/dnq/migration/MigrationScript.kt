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

import kotlin.reflect.KClass

/** A migration with a stable identifier. Never reuse an identifier for a different transformation. */
class MigrationScript(
    val id: String,
    internal val produces: MigrationIntermediateScalar<*>? = null,
    internal val consumes: MigrationIntermediateScalar<*>? = null,
    internal val body: MigrationRows.() -> Unit,
) {
    constructor(id: String, body: MigrationRows.() -> Unit) : this(id, null, null, body)
}

interface MigrationRows {
    /** Reads by stored class name, independently of the current Kotlin model. */
    fun rows(type: String, includeDescendants: Boolean = true): Iterable<MigrationRow>
}

interface MigrationRow {
    val localId: Long
    fun has(name: String): Boolean
    fun text(name: String): String?

    /** Missing or null input fails the migration even if the script catches the error. */
    fun requireText(name: String): String
    fun writeText(name: String, value: String?)
    fun <T : Any> value(name: String, type: KClass<T>): T?
    fun writeValue(name: String, type: KClass<*>, value: Any?)

    /** Read this script's declared input; missing or null input fails the attempt. */
    fun <T : Any> requireIntermediate(field: MigrationIntermediateScalar<T>): T

    /** Write this script's declared output to the approved stored scalar. */
    fun <T : Any> writeIntermediate(field: MigrationIntermediateScalar<T>, value: T)

    /** Reads the bound optional-one end by its stored name in the current script attempt. */
    fun linkedRow(name: String): MigrationRow?

    /** Reads an exact to-one end; an operation-local read never creates storage. */
    fun linkedRow(link: MigrationHistoricalDirectedLink): MigrationRow?

    /** Reads the selected to-one end using its complete relationship description. */
    fun linkedRow(link: MigrationLink<MigrationLink.Kind.One>): MigrationRow?

    /** Set a to-one end and maintain its modeled inverse. Null clears an installed optional end. */
    fun setLink(link: MigrationHistoricalDirectedLink, target: MigrationRow?)

    /** Sets the selected to-one end and maintains its described inverse. Null clears an installed optional end. */
    fun setLink(link: MigrationLink<MigrationLink.Kind.One>, target: MigrationRow?)

    /** Reads the bound to-many end by its stored name; order is unspecified. */
    fun linkedRows(name: String): List<MigrationRow>

    /** Reads an exact installed collection declared in the current model; order is unspecified. */
    fun linkedRows(link: MigrationLinkCollection): List<MigrationRow>

    /** Reads the selected collection using its complete relationship description. */
    fun linkedRows(link: MigrationLink<MigrationLink.Kind.Many>): List<MigrationRow>

    /** Adds a member to the exact current collection through operation-local access. */
    fun addLink(link: MigrationLinkCollection, target: MigrationRow)

    /** Adds a member to the selected collection and maintains its described inverse, if present. */
    fun addLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow)

    /** Removes a member from the exact current collection through operation-local access. */
    fun removeLink(link: MigrationLinkCollection, target: MigrationRow)

    /** Removes a member from the selected collection and maintains its described inverse, if present. */
    fun removeLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow)

    /** Moves an already attached row; both row handles must come from this script attempt. */
    fun moveExistingLink(name: String, target: MigrationRow)

    /** Adds a member to a bound existing directed to-many end; both handles must come from this attempt. */
    fun addExistingLink(name: String, target: MigrationRow)

    /** Removes a member from a bound existing to-many end; both handles must come from this attempt. */
    fun removeExistingLink(name: String, target: MigrationRow)
}
