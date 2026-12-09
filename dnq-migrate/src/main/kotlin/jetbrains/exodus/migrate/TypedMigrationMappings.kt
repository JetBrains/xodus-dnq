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
package jetbrains.exodus.migrate

internal enum class MigrationFieldKind { PROPERTY, LINK, BLOB }

internal data class MigrationFieldKey(val type: String, val kind: MigrationFieldKind, val name: String)
internal data class MigrationStringKey(val type: String, val property: String, val value: String)

/**
 * Immutable snapshot of the name and string replacement rules.
 * Name rules match the exact original entity type, field kind, and field name.
 * Value rules apply only to string properties and match the exact original type, name, and value.
 * Results are not looked up again, so rules never chain.
 */
internal class TypedMigrationMappings(
    names: Map<MigrationFieldKey, String> = emptyMap(),
    strings: Map<MigrationStringKey, String> = emptyMap()
) {
    private val names = names.toMap()
    private val strings = strings.toMap()
    private val stringFields = this.strings.keys.mapTo(HashSet()) { it.type to it.property }

    /** Returns the original name when no name rule matches. */
    fun destination(type: String, kind: MigrationFieldKind, original: String): String =
        names[MigrationFieldKey(type, kind, original)] ?: original

    fun hasStringMappings(type: String, original: String): Boolean = type to original in stringFields

    /** A null result means keep the original value. An explicit replacement can equal the input. */
    fun explicitReplacement(type: String, original: String, value: Any?): String? =
        if (value is String) strings[MigrationStringKey(type, original, value)] else null
}
