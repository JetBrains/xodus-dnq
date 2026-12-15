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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType

internal data class YouTrackDbPropertyMapping(
    val name: String,
    val kind: PropertyType,
    val type: EngineType,
    val linkedType: EngineType? = null
)

/** Kind takes precedence over the Java metadata implementation and primitive type name. */
internal fun PropertyMetaData.toYouTrackDbProperty(): YouTrackDbPropertyMapping =
    mapProperty(type, { name }, { type }, {
        require(this is SimplePropertyMetaDataImpl) {
            "$name is a primitive property but it is not an instance of SimplePropertyMetaDataImpl. Happy fixing!"
        }
        primitiveTypeName
    }, {
        // Use the raw name in the diagnostic. An unnamed Set with no element type parameter
        // still reports the missing parameter. A mapping result needs a non-null name.
        (this as SimplePropertyMetaDataImpl).typeParameterNames?.firstOrNull()
            ?: throw IllegalStateException("$name $missingSetParameter")
    })

internal fun ScalarDeclaration.toYouTrackDbProperty(): YouTrackDbPropertyMapping =
    mapProperty(kind, { databaseName }, { kind }, { primitiveTypeName }, {
        parameters?.firstOrNull() ?: throw IllegalStateException("$databaseName $missingSetParameter")
    })

private const val missingSetParameter = "is Set but does not contain information about the type parameter"

// Read raw getters only when the chosen mapping needs them. A getter can throw,
// so moving a read can change which failure reaches the caller first.
private inline fun mapProperty(
    kind: PropertyType, name: () -> String, resultKind: () -> PropertyType,
    primitiveName: () -> String?, setElement: () -> String
): YouTrackDbPropertyMapping {
    val type = when (kind) {
        PropertyType.TEXT, PropertyType.BLOB -> EngineType.LINK
        PropertyType.PRIMITIVE -> {
            val primitive = primitiveName() ?: throw IllegalArgumentException("primitiveTypeName is null")
            if (primitive.lowercase() == "set") {
                val element = setElement()
                return YouTrackDbPropertyMapping(name(), resultKind(), EngineType.EMBEDDEDSET, PersistedScalarType.of(element))
            }
            PersistedScalarType.of(primitive)
        }
    }
    return YouTrackDbPropertyMapping(name(), resultKind(), type)
}

internal object PersistedScalarType {
    fun of(jvmTypeName: String): EngineType = when (jvmTypeName.lowercase()) {
        "boolean" -> EngineType.BOOLEAN
        "string" -> EngineType.STRING
        "byte" -> EngineType.BYTE
        "short" -> EngineType.SHORT
        "int", "integer" -> EngineType.INTEGER
        "long", "datetime" -> EngineType.LONG
        "float" -> EngineType.FLOAT
        "double" -> EngineType.DOUBLE
        else -> throw IllegalArgumentException("$jvmTypeName is not supported. Feel free to support it.")
    }
}
