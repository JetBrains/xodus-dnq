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

import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import jetbrains.exodus.query.metadata.PersistedScalarType
import jetbrains.exodus.query.metadata.PropertyType as ModelPropertyType
import jetbrains.exodus.query.metadata.ScalarDeclaration

/** Physical DNQ set and payload fields; these are not script-writable primitive scalars. */
internal object NativeNonPrimitiveScalarTarget {
    data class Layout(val type: PropertyType, val linkedType: PropertyType? = null) {
        val caseInsensitive: Boolean get() = type == PropertyType.EMBEDDEDSET && linkedType == PropertyType.STRING
    }

    /** Null denotes an ordinary primitive candidate, not an accepted declaration. */
    fun from(declaration: ScalarDeclaration): Layout? {
        val kind = declaration.kind
        if (kind == ModelPropertyType.PRIMITIVE && !declaration.primitiveTypeName.equals("set", true)) return null
        // Kotlin validates constraints on writes; native declarations have no corresponding bounds.
        // A custom binding for an opaque payload does not prove its physical storage layout.
        check(declaration.customType == null) {
            "Unsupported nonprimitive scalar binding: ${declaration.databaseName}"
        }
        return when (kind) {
            ModelPropertyType.PRIMITIVE -> {
                val parameter = checkNotNull(declaration.parameters?.singleOrNull()) {
                    "Unsupported set element declaration: ${declaration.databaseName}"
                }
                val element = try { PersistedScalarType.of(parameter) } catch (_: IllegalArgumentException) {
                    throw IllegalStateException("Unsupported set element declaration: ${declaration.databaseName}: $parameter")
                }
                Layout(PropertyType.EMBEDDEDSET, element)
            }
            ModelPropertyType.TEXT -> {
                check(declaration.primitiveTypeName == "String" && declaration.parameters.isNullOrEmpty()) {
                    "Unsupported text declaration: ${declaration.databaseName}"
                }
                Layout(PropertyType.LINK)
            }
            ModelPropertyType.BLOB -> {
                check(declaration.primitiveTypeName == "InputStream" && declaration.parameters.isNullOrEmpty()) {
                    "Unsupported blob declaration: ${declaration.databaseName}"
                }
                Layout(PropertyType.LINK)
            }
        }
    }

    /** Does not inspect rows. An unmodelled LINK may only be retired after the caller excludes graph fields. */
    fun matchesRetired(property: SchemaProperty): Boolean {
        val layout = when (property.type) {
            PropertyType.EMBEDDEDSET -> {
                val element = property.linkedType ?: return false
                if (element !in setElementTypes) return false
                Layout(property.type, element)
            }
            PropertyType.LINK -> Layout(property.type)
            else -> return false
        }
        return matches(property, layout)
    }

    private val setElementTypes = setOf(
        PropertyType.BOOLEAN, PropertyType.STRING, PropertyType.BYTE, PropertyType.SHORT,
        PropertyType.INTEGER, PropertyType.LONG, PropertyType.FLOAT, PropertyType.DOUBLE,
    )

    fun matches(property: SchemaProperty, layout: Layout): Boolean =
        property.type == layout.type && property.linkedType == layout.linkedType &&
            property.linkedClass == null && property.min == null && property.max == null &&
            !property.isReadonly && property.regexp == null && property.defaultValue == null &&
            property.collate.javaClass == (if (layout.caseInsensitive) CaseInsensitiveCollate::class.java else DefaultCollate::class.java)

    /** Like native checked DDL, createProperty refuses unsafe reuse of populated raw field names. */
    fun prepare(owner: SchemaClass, name: String, layout: Layout): SchemaProperty {
        val property = if (layout.linkedType == null) owner.createProperty(name, layout.type)
            else owner.createProperty(name, layout.type, layout.linkedType)
        if (layout.caseInsensitive) property.setCollate(CaseInsensitiveCollate.NAME)
        return property
    }
}
