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

/** The source field kind. Properties, links, and blobs have distinct rule keys. */
enum class MigrationFieldKind { PROPERTY, LINK, BLOB }

/** The original entity [type], field [kind], and field [name] for a rename. */
data class MigrationFieldKey(val type: String, val kind: MigrationFieldKind, val name: String)

/** The original entity [type], [property] name, and exact string [value] for a replacement. */
data class MigrationStringKey(val type: String, val property: String, val value: String)

/**
 * Immutable snapshot of the name and string replacement rules.
 * Name rules match the exact original entity type, field kind, and field name.
 * Value rules apply only to string properties and match the exact original type, name, and value.
 * Results are not looked up again, so rules never chain. Rules do not replace unmatched names or values.
 * In the target, a blob takes precedence over a scalar when both keep the same name.
 *
 * @param names Original field keys to exact destination names.
 * @param strings Original scalar string keys to literal replacement values.
 */
class TypedMigrationMappings(
    names: Map<MigrationFieldKey, String> = emptyMap(),
    strings: Map<MigrationStringKey, String> = emptyMap()
) {
    private val names = names.toMap()
    private val strings = strings.toMap()
    private val stringFields = this.strings.keys.mapTo(HashSet()) { it.type to it.property }

    @JvmSynthetic
    internal fun destination(type: String, kind: MigrationFieldKind, original: String): String =
        names[MigrationFieldKey(type, kind, original)] ?: original

    @JvmSynthetic
    internal fun hasStringMappings(type: String, original: String): Boolean = type to original in stringFields

    @JvmSynthetic
    internal fun explicitReplacement(type: String, original: String, value: Any?): String? =
        if (value is String) strings[MigrationStringKey(type, original, value)] else null
}
