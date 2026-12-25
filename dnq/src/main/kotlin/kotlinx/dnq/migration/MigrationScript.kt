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
class MigrationScript(val id: String, internal val body: MigrationRows.() -> Unit)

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
}
