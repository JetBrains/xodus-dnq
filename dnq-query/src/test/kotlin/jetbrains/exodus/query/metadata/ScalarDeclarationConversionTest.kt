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
import jetbrains.exodus.query.metadata.IndexingIntent.*
import kotlin.test.*

object ScalarDeclarationConversionScenarios {
    private fun declaration(kind: PropertyType, primitive: String?, parameters: List<String>?, auto: Boolean) =
        ScalarDeclaration(DeclarationPropertyId("P", "kotlinValue"), "db_value", kind, primitive, parameters,
            auto, DeclarationRequirement.REQUIRED)

    fun verifyRawFields(convert: (ScalarDeclaration) -> SimplePropertyMetaDataImpl) {
        for (kind in listOf(PropertyType.PRIMITIVE, PropertyType.TEXT, PropertyType.BLOB)) {
            for (primitive in listOf("Set", "UnknownCase", null)) {
                for (parameters in listOf(null, emptyList(), listOf("String", "Long"))) {
                    for ((intent, auto) in listOf(DEFAULT to true, FORCE_ON to true, FORCE_OFF to false)) {
                        val d = ScalarDeclaration(DeclarationPropertyId("P", "kotlinValue"), "db_value", kind,
                            primitive, parameters, intent, DeclarationRequirement.REQUIRED).copy()
                        assertEquals(intent, d.indexingIntent)
                        val first = convert(d)
                        val second = convert(d)
                        assertNotSame(first, second)
                        for (m in listOf(first, second)) {
                            assertEquals("db_value", m.name)
                            assertEquals(kind, m.type)
                            assertEquals(primitive, m.primitiveTypeName)
                            assertEquals(parameters, m.typeParameterNames)
                            assertEquals(intent, m.indexingIntent)
                            assertEquals(auto, m.isAutoIndexed)
                        }
                        if (parameters != null) {
                            assertNotSame(first.typeParameterNames, second.typeParameterNames)
                            assertNotSame(d.parameters, first.typeParameterNames)
                            assertNotSame(d.parameters, second.typeParameterNames)
                            first.typeParameterNames!!.add("first")
                            assertEquals(parameters, second.typeParameterNames)
                            second.typeParameterNames!!.add("second")
                            assertEquals(parameters + "first", first.typeParameterNames)
                            assertEquals(parameters + "second", second.typeParameterNames)
                        } else {
                            assertNull(first.typeParameterNames)
                            assertNull(second.typeParameterNames)
                        }
                        first.name = "first"; first.type = PropertyType.TEXT
                        first.primitiveTypeName = "first"; first.isAutoIndexed = !auto
                        assertEquals("db_value", second.name)
                        assertEquals(kind, second.type)
                        assertEquals(primitive, second.primitiveTypeName)
                        assertEquals(intent, second.indexingIntent)
                        assertEquals(auto, second.isAutoIndexed)
                        second.name = "second"; second.type = PropertyType.BLOB
                        second.primitiveTypeName = "second"; second.isAutoIndexed = auto
                        assertEquals("first", first.name)
                        assertEquals(PropertyType.TEXT, first.type)
                        assertEquals("first", first.primitiveTypeName)
                        assertEquals(!auto, first.isAutoIndexed)
                        assertEquals("db_value", d.databaseName)
                        assertEquals(kind, d.kind)
                        assertEquals(primitive, d.primitiveTypeName)
                        assertEquals(parameters, d.parameters)
                        assertEquals(intent, d.indexingIntent)
                        assertEquals(auto, d.autoIndexed)
                    }
                }
            }
        }
    }

    fun verifyMapper(convert: (ScalarDeclaration) -> SimplePropertyMetaDataImpl) {
        val cases = mapOf("boolean" to EngineType.BOOLEAN, "string" to EngineType.STRING,
            "byte" to EngineType.BYTE, "short" to EngineType.SHORT, "int" to EngineType.INTEGER,
            "Integer" to EngineType.INTEGER, "long" to EngineType.LONG, "datetime" to EngineType.LONG,
            "float" to EngineType.FLOAT, "double" to EngineType.DOUBLE)
        for ((name, expected) in cases) {
            val scalar = convert(declaration(PropertyType.PRIMITIVE, name, null, false))
                .toYouTrackDbProperty()
            assertEquals("db_value", scalar.name)
            assertEquals(PropertyType.PRIMITIVE, scalar.kind)
            assertEquals(expected, scalar.type)
            assertNull(scalar.linkedType)
            val set = convert(declaration(PropertyType.PRIMITIVE, "Set", listOf(name), true))
                .toYouTrackDbProperty()
            assertEquals("db_value", set.name)
            assertEquals(PropertyType.PRIMITIVE, set.kind)
            assertEquals(EngineType.EMBEDDEDSET, set.type)
            assertEquals(expected, set.linkedType)
        }
        for (kind in listOf(PropertyType.TEXT, PropertyType.BLOB)) {
            val mapped = convert(declaration(kind, "unsupported", null, false)).toYouTrackDbProperty()
            assertEquals("db_value", mapped.name)
            assertEquals(kind, mapped.kind)
            assertEquals(EngineType.LINK, mapped.type)
            assertNull(mapped.linkedType)
        }
        for ((primitive, parameters) in listOf("unsupported" to null, "Set" to listOf("unsupported"))) {
            assertFailsWith<IllegalArgumentException> {
                convert(declaration(PropertyType.PRIMITIVE, primitive, parameters, true)).toYouTrackDbProperty()
            }
        }
        for (parameters in listOf<List<String>?>(null, emptyList())) {
            assertFailsWith<IllegalStateException> {
                convert(declaration(PropertyType.PRIMITIVE, "Set", parameters, true)).toYouTrackDbProperty()
            }
        }
    }
}
