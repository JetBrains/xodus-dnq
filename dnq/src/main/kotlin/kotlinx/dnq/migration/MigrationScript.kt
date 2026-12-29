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

private const val DEFAULT_ORDINAL = 1000

/** The row API available to a migration during its execution. */
typealias MigrationContext = MigrationRows

/**
 * One application migration, typically a stateless Kotlin object. Keep execution state local
 * to [migrate]; never retain the context or its rows between attempts.
 */
interface Migration {
    /**
     * Stable history key. Defaults to the simple class name, without the package.
     * Preserve the old ID explicitly when renaming a shipped migration.
     */
    val id: String
        get() = requireNotNull(this::class.simpleName) { "Anonymous migrations must declare an explicit ID" }

    /** Lower values run first. Ties keep registration order. This value is not part of the ID. */
    val ordinal: Int get() = DEFAULT_ORDINAL

    /** Optional typed output for a later migration. */
    val produces: MigrationIntermediateScalar<*>? get() = null

    /** Optional typed input from an earlier migration in execution order. */
    val consumes: MigrationIntermediateScalar<*>? get() = null

    fun MigrationContext.migrate()
}

/** Lambda form of [Migration], with an explicit history key. */
class MigrationScript(
    override val id: String,
    override val ordinal: Int,
    override val produces: MigrationIntermediateScalar<*>? = null,
    override val consumes: MigrationIntermediateScalar<*>? = null,
    private val body: MigrationContext.() -> Unit,
) : Migration {
    constructor(
        id: String,
        produces: MigrationIntermediateScalar<*>? = null,
        consumes: MigrationIntermediateScalar<*>? = null,
        body: MigrationContext.() -> Unit,
    ) : this(id, DEFAULT_ORDINAL, produces, consumes, body)

    constructor(id: String, body: MigrationContext.() -> Unit) : this(id, DEFAULT_ORDINAL, body = body)

    override fun MigrationContext.migrate() = body()
}

interface MigrationRows {
    /** Reads by stored class name, independently of the current Kotlin model. */
    fun rows(type: String, includeDescendants: Boolean = true): Iterable<MigrationRow>

    /**
     * Create a row by stored class name. A class absent from storage and the final model
     * is temporary: its rows are shared across this script batch only. Disconnect them
     * from surviving rows before the batch ends. Never persist temporary identifiers.
     */
    fun create(type: String): MigrationRow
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

    /** Remove an obsolete ordinary field after reading it. Never removes a current or client-owned field. */
    fun removeObsoleteValue(name: String)

    /** Delete a current, obsolete, or temporary entity explicitly. Never cascades to other entities;
     * required links on surviving peers must be repaired before the batch completes.
     */
    fun delete()

    /** Read this script's declared input; missing or null input fails the attempt. */
    fun <T : Any> requireIntermediate(field: MigrationIntermediateScalar<T>): T

    /** Write this script's declared output to the approved stored scalar. */
    fun <T : Any> writeIntermediate(field: MigrationIntermediateScalar<T>, value: T)

    /** Reads the selected to-one end without creating storage. */
    fun linkedRow(link: MigrationLink<MigrationLink.Kind.One>): MigrationRow?

    /** Sets the selected to-one end and maintains its described inverse. Null clears an installed optional end. */
    fun setLink(link: MigrationLink<MigrationLink.Kind.One>, target: MigrationRow?)

    /** Reads the selected collection without creating storage. Order is unspecified. */
    fun linkedRows(link: MigrationLink<MigrationLink.Kind.Many>): List<MigrationRow>

    /** Adds a member to the selected collection and maintains its described inverse, if present. */
    fun addLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow)

    /** Removes a member from the selected collection and maintains its described inverse, if present. */
    fun removeLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRow)
}
