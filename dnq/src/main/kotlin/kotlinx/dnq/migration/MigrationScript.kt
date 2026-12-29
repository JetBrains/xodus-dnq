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

/** Keep execution state local to [migrate]; never retain the context or records between attempts. */
interface Migration {
    /** Stable history key. Preserve the old ID explicitly when renaming a shipped migration. */
    val id: String
        get() = requireNotNull(this::class.simpleName) { "Anonymous migrations must declare an explicit ID" }

    /** Lower values run first. Ties keep registration order. This value is not part of the ID. */
    val ordinal: Int get() = DEFAULT_ORDINAL

    fun MigrationContext.migrate()
}

/** Lambda form of [Migration], with an explicit history key. */
class MigrationScript(
    override val id: String,
    override val ordinal: Int = DEFAULT_ORDINAL,
    private val body: MigrationContext.() -> Unit,
) : Migration {
    override fun MigrationContext.migrate() = body()
}

interface MigrationContext {
    /** Scan by stored class name. Include descendants in the current storage hierarchy by default. */
    fun query(type: String, polymorphic: Boolean = true): Iterable<MigrationRecord>

    /**
     * Create by stored class name. A class absent from storage and the final model is temporary
     * and standalone. Disconnect temporary records from survivors or explicitly delete them
     * before the batch ends. Never persist temporary identifiers.
     */
    fun create(type: String): MigrationRecord
}

/** Stored names and exact scalar types, independent of the application model at any one release. */
interface MigrationRecord {
    val localId: Long
    fun has(name: String): Boolean
    fun <T : Any> get(name: String, type: KClass<T>): T?

    /** Missing or null input fails the migration even if the script catches the error. */
    fun <T : Any> getNotNull(name: String, type: KClass<T>): T

    /** Write without implicit conversion. Null removes the value, not the declaration. */
    fun set(name: String, type: KClass<*>, value: Any?)

    fun getString(name: String) = get(name, String::class)
    fun getStringNotNull(name: String) = getNotNull(name, String::class)
    fun setString(name: String, value: String?) = set(name, String::class, value)

    fun getBoolean(name: String) = get(name, Boolean::class)
    fun getBooleanNotNull(name: String) = getNotNull(name, Boolean::class)
    fun setBoolean(name: String, value: Boolean?) = set(name, Boolean::class, value)

    fun getByte(name: String) = get(name, Byte::class)
    fun getByteNotNull(name: String) = getNotNull(name, Byte::class)
    fun setByte(name: String, value: Byte?) = set(name, Byte::class, value)

    fun getShort(name: String) = get(name, Short::class)
    fun getShortNotNull(name: String) = getNotNull(name, Short::class)
    fun setShort(name: String, value: Short?) = set(name, Short::class, value)

    fun getInt(name: String) = get(name, Int::class)
    fun getIntNotNull(name: String) = getNotNull(name, Int::class)
    fun setInt(name: String, value: Int?) = set(name, Int::class, value)

    fun getLong(name: String) = get(name, Long::class)
    fun getLongNotNull(name: String) = getNotNull(name, Long::class)
    fun setLong(name: String, value: Long?) = set(name, Long::class, value)

    fun getFloat(name: String) = get(name, Float::class)
    fun getFloatNotNull(name: String) = getNotNull(name, Float::class)
    fun setFloat(name: String, value: Float?) = set(name, Float::class, value)

    fun getDouble(name: String) = get(name, Double::class)
    fun getDoubleNotNull(name: String) = getNotNull(name, Double::class)
    fun setDouble(name: String, value: Double?) = set(name, Double::class, value)

    /** Delete this record and its incident links, never its neighbors. Repair required peers before completion. */
    fun delete()

    fun getLink(link: MigrationLink<MigrationLink.Kind.One>): MigrationRecord?
    fun setLink(link: MigrationLink<MigrationLink.Kind.One>, target: MigrationRecord?)

    /** Collection order is unspecified. Mutations maintain the described opposite, if present. */
    fun getLinks(link: MigrationLink<MigrationLink.Kind.Many>): List<MigrationRecord>
    fun addLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRecord)
    fun removeLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRecord)
}
