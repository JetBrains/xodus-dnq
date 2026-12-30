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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.query.metadata.MigrationSlot
import java.util.TreeMap

/** Physical values live on the record. Only names and types are shared across pending scripts. */
internal class HistoricalScalarAccess(
    private val schema: MigrationSchemaPlan,
    private val policy: MigrationCleanupPolicy,
    private val protectedSlots: Set<MigrationSlot>,
) {
    private class Field(val name: String, val type: PropertyType, val elementType: PropertyType?)
    private val fields = mutableMapOf<String, MutableMap<String, Field>>()

    fun bind(cls: SchemaClass, row: EntityImpl, name: String, type: PropertyType, elementType: PropertyType?) {
        val owner = cls.name
        val bindings = fields.getOrPut(owner) { TreeMap(String.CASE_INSENSITIVE_ORDER) }
        val previous = bindings[name]
        if (previous == null) {
            require(name !in schema.scalars[owner]?.lookups.orEmpty() &&
                !policy.protects(cls, name, protectedSlots)) { "Protected historical field: $owner.$name" }
            val declarations = HistoricalScriptEngine.declarations(cls, name).iterator()
            if (declarations.hasNext()) {
                val property = declarations.next()
                require(!declarations.hasNext() && property.name == name && property.type == type &&
                    property.linkedType == elementType && property.linkedClass == null && !property.isReadonly) {
                    "No compatible storage type: $owner.$name"
                }
            } else {
                require(!cls.isStrictMode) { "Cannot write undeclared field on strict class: $owner.$name" }
            }
            bindings[name] = Field(name, type, elementType)
        } else {
            require(previous.name == name && previous.type == type && previous.elementType == elementType) {
                "Conflicting historical field: $owner.$name"
            }
        }
        // Undeclared names are case-sensitive in storage, unlike schema lookups. Do not silently
        // create a second spelling or overwrite a payload whose declaration was already retired.
        for ((key, entry) in row.rawEntries) {
            if (!entry.exists()) continue
            if (key.equals(name, ignoreCase = true)) {
                require(key == name && (entry.value == null ||
                    row.getPropertyTypeInternal(key)?.publicPropertyType == type)) {
                    "Incompatible historical value: $owner.$name"
                }
            }
        }
    }
}

internal fun MigrationCleanupPolicy.protects(cls: SchemaClass, name: String, slots: Set<MigrationSlot>): Boolean {
    fun protectedAt(owner: String) = isClientProperty(owner, name) ||
        (slots.isNotEmpty() && MigrationSlot(owner, name) in slots)
    val property = cls.getProperty(name)
    if (property != null) return property.name != name || protectedAt(property.ownerClass.name)
    return protectedAt(cls.name) || cls.allSuperClasses.any { protectedAt(it.name) }
}
