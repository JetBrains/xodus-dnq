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

    /**
     * Find a constant by its stored name, or create it and run [init] in the writer.
     * Ordinary enum initialization still refreshes the constant after migration.
     */
    fun ensureEnum(type: String, name: String, init: MigrationRecord.() -> Unit = {}): MigrationRecord

    /**
     * Return the sole record (including descendants), or create one and run [init].
     * Native DNQ singletons still run initSingleton at runtime. Application-defined
     * singletons must manage their own defaults. Multiple matches fail the migration.
     */
    fun ensureSingleton(type: String, init: MigrationRecord.() -> Unit = {}): MigrationRecord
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

    /** Detached snapshot of an ordinary scalar set. Missing or null values read as empty. */
    fun <T : Any> getSet(name: String, type: KClass<T>): Set<T>

    /** Replace a scalar set. Null and empty sets remove the stored value. */
    fun <T : Any> setSet(name: String, type: KClass<T>, values: Set<T>?)

    /** Return whether membership changed. Removing the last member clears the property. */
    fun <T : Any> addToSet(name: String, type: KClass<T>, value: T): Boolean
    fun <T : Any> removeFromSet(name: String, type: KClass<T>, value: T): Boolean

    fun getStringSet(name: String) = getSet(name, String::class)
    fun setStringSet(name: String, values: Set<String>?) = setSet(name, String::class, values)
    fun addString(name: String, value: String) = addToSet(name, String::class, value)
    fun removeString(name: String, value: String) = removeFromSet(name, String::class, value)

    fun getBooleanSet(name: String) = getSet(name, Boolean::class)
    fun setBooleanSet(name: String, values: Set<Boolean>?) = setSet(name, Boolean::class, values)
    fun addBoolean(name: String, value: Boolean) = addToSet(name, Boolean::class, value)
    fun removeBoolean(name: String, value: Boolean) = removeFromSet(name, Boolean::class, value)

    fun getByteSet(name: String) = getSet(name, Byte::class)
    fun setByteSet(name: String, values: Set<Byte>?) = setSet(name, Byte::class, values)
    fun addByte(name: String, value: Byte) = addToSet(name, Byte::class, value)
    fun removeByte(name: String, value: Byte) = removeFromSet(name, Byte::class, value)

    fun getShortSet(name: String) = getSet(name, Short::class)
    fun setShortSet(name: String, values: Set<Short>?) = setSet(name, Short::class, values)
    fun addShort(name: String, value: Short) = addToSet(name, Short::class, value)
    fun removeShort(name: String, value: Short) = removeFromSet(name, Short::class, value)

    fun getIntSet(name: String) = getSet(name, Int::class)
    fun setIntSet(name: String, values: Set<Int>?) = setSet(name, Int::class, values)
    fun addInt(name: String, value: Int) = addToSet(name, Int::class, value)
    fun removeInt(name: String, value: Int) = removeFromSet(name, Int::class, value)

    fun getLongSet(name: String) = getSet(name, Long::class)
    fun setLongSet(name: String, values: Set<Long>?) = setSet(name, Long::class, values)
    fun addLong(name: String, value: Long) = addToSet(name, Long::class, value)
    fun removeLong(name: String, value: Long) = removeFromSet(name, Long::class, value)

    fun getFloatSet(name: String) = getSet(name, Float::class)
    fun setFloatSet(name: String, values: Set<Float>?) = setSet(name, Float::class, values)
    fun addFloat(name: String, value: Float) = addToSet(name, Float::class, value)
    fun removeFloat(name: String, value: Float) = removeFromSet(name, Float::class, value)

    fun getDoubleSet(name: String) = getSet(name, Double::class)
    fun setDoubleSet(name: String, values: Set<Double>?) = setSet(name, Double::class, values)
    fun addDouble(name: String, value: Double) = addToSet(name, Double::class, value)
    fun removeDouble(name: String, value: Double) = removeFromSet(name, Double::class, value)

    /** Delete this record and its incident links, never its neighbors. Repair required peers before completion. */
    fun delete()

    fun getLink(link: MigrationLink<MigrationLink.Kind.One>): MigrationRecord?
    fun setLink(link: MigrationLink<MigrationLink.Kind.One>, target: MigrationRecord?)

    /** Collection order is unspecified. Mutations maintain the described opposite, if present. */
    fun getLinks(link: MigrationLink<MigrationLink.Kind.Many>): List<MigrationRecord>
    fun addLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRecord)
    fun removeLink(link: MigrationLink<MigrationLink.Kind.Many>, target: MigrationRecord)
}
