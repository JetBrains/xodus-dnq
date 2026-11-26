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
import org.junit.Test
import kotlin.test.*

private fun YouTrackDbClassTarget.facts() = properties.mapValues { (_, property) ->
    val mapping = property.mapping
    val linked = mapping.linkedType?.let { "/$it" }.orEmpty()
    "${mapping.type}$linked ${property.mandatory} ${property.notNull}"
}

fun assertDeclarationTargets(
    actual: Map<String, YouTrackDbDeclarationTarget>, expected: Map<String, Map<String, String>>
) {
    val field = YouTrackDbDeclarationTarget::class.java.getDeclaredField("target").apply { isAccessible = true }
    assertEquals(expected, actual.mapValues { (name, carrier) ->
        val target = assertIs<YouTrackDbClassTarget>(field.get(carrier))
        assertEquals(name, target.name)
        target.facts()
    })
}

fun assertRuntimeTargets(model: ModelMetaDataImpl, expected: Map<String, Map<String, String>>) {
    assertEquals(expected, model.youTrackDbSchemaTarget().mapValues { (name, target) ->
        assertEquals(name, target.name)
        target.facts()
    })
}

class YouTrackDbRawSchemaTargetTest {
    @Test
    fun rawChildUsesSuppliedPropertiesAndScalarIndexFieldsOnly() {
        val trace = mutableListOf<String>()
        val text = object : SimplePropertyMetaDataImpl("text", "bad") {
            override fun getPrimitiveTypeName(): String = error("Primitive name")
            override fun getType() = PropertyType.TEXT.also { trace.add("kind") }
            override fun getName() = "text".also { trace.add("name") }
        }
        val ignored = object : PropertyMetaData {
            override fun getType(): PropertyType = error("Ignored kind")
            override fun getName(): String = error("Ignored name")
        }
        val child = object : EntityMetaDataImpl() {
            override fun getPropertiesMetaData() = listOf(text, ignored, SimplePropertyMetaDataImpl("shared", "String"),
                SimplePropertyMetaDataImpl("indexed", "Set", listOf("datetime")), SimplePropertyMetaDataImpl("own", "Long"))
            override fun getIndexes(): Set<Index> = error("Effective indexes")
        }.apply {
            type = "C"
            superType = "P"
            requiredProperties = setOf("own")
        }
        val raw = object : ModelMetaDataImpl() {
            override fun prepare(): MutableMap<String, EntityMetaData> = error("Prepare")
            override fun buildModel(build: Runnable): Unit = error("Build")
        }
        raw.entity("P") {
            property("shared", "String", required = true)
            property("absent", "Integer", required = true)
            index(IndexedField("indexed", true), IndexedField("shared", false))
        }
        raw.addEntityMetaData(child)
        assertEquals(mapOf("text" to "LINK false false", "shared" to "STRING false false",
            "indexed" to "EMBEDDEDSET/LONG true true", "own" to "LONG true true", "localEntityId" to "LONG true true"),
            raw.youTrackDbSchemaTarget().getValue("C").facts())
        assertEquals(listOf("kind", "name", "kind", "name", "name"), trace)
        val traps = mapOf<String, () -> Any?>("Primitive name" to { text.primitiveTypeName },
            "Ignored kind" to { ignored.type }, "Ignored name" to { ignored.name }, "Effective indexes" to { child.indexes },
            "Prepare" to { raw.prepare() }, "Build" to { raw.buildModel {} })
        for ((message, trap) in traps) assertEquals(message, assertFailsWith<IllegalStateException> { trap() }.message)
    }

    @Test
    fun registrationValidationWinsBeforeAnyScalarMapping() {
        val trace = mutableListOf<String>()
        val raw = model {
            addEntityMetaData(object : EntityMetaDataImpl() {
                override fun hashCode() = 0
                override fun getPropertiesMetaData() = listOf(object : SimplePropertyMetaDataImpl("bad", "unsupported") {
                    override fun getName(): String = error("Name read before primitive mapping")
                }).also { trace.add("read properties") }
            }.apply { type = "First" })
            addEntityMetaData(object : EntityMetaDataImpl() {
                override fun hashCode() = 1
            }.apply {
                type = "Later"
                index("key")
                (ownIndexes.single() as IndexImpl).ownerEntityType = "Other"
            })
        }
        assertEquals(listOf("First", "Later"), raw.registeredEntityMetaDatas.map { it.type })
        assertEquals("Own index in entity [Later] must have declaring owner [Later], got [Other]",
            assertFailsWith<IllegalArgumentException> { raw.youTrackDbSchemaTarget() }.message)
        assertTrue(trace.isEmpty())
        (raw.registeredEntityMetaDatas.last().ownIndexes.single() as IndexImpl).ownerEntityType = "Later"
        assertEquals("unsupported is not supported. Feel free to support it.",
            assertFailsWith<IllegalArgumentException> { raw.youTrackDbSchemaTarget() }.message)
        assertEquals(listOf("read properties"), trace)
        val duplicate = model { entity("X"); entity("X") }
        assertEquals("Duplicate entity [X]", assertFailsWith<IllegalArgumentException> { duplicate.youTrackDbSchemaTarget() }.message)
        val interfaces = model {
            addEntityMetaData(object : EntityMetaDataImpl() {
                override fun getInterfaceTypes() = listOf("I")
            }.apply { type = "X" })
        }
        assertEquals("Entity [X] does not support interfaces: [I]",
            assertFailsWith<IllegalArgumentException> { interfaces.youTrackDbSchemaTarget() }.message)
    }

    @Test
    fun readsFinalClassNameAfterScalarAcquisitionAndMapping() {
        val trace = mutableListOf<String>()
        var reachedAncestry = false
        var failAcquisition = true
        val scalar = object : SimplePropertyMetaDataImpl("value", "String") {
            override fun getPrimitiveTypeName() = "String".also { trace.add("primitive") }
        }
        val unsupported = object : SimplePropertyMetaDataImpl("later", "unsupported") {
            override fun getPrimitiveTypeName() = "unsupported".also { trace.add("later primitive") }
        }
        var scalars: List<PropertyMetaData> = listOf(scalar)
        val entity = object : EntityMetaDataImpl() {
            override fun getSuperType(): String? {
                reachedAncestry = true
                return null
            }

            override fun getType(): String {
                if (!reachedAncestry) return super.getType()
                trace.add("late name")
                error("Final class name")
            }

            override fun getPropertiesMetaData(): Iterable<PropertyMetaData> {
                trace.add("properties")
                if (failAcquisition) error("Scalar acquisition")
                return scalars
            }
        }.apply { type = "Raw" }
        val raw = model { addEntityMetaData(entity) }
        assertEquals("Scalar acquisition", assertFailsWith<IllegalStateException> { raw.youTrackDbSchemaTarget() }.message)
        assertEquals(listOf("properties"), trace)

        trace.clear()
        reachedAncestry = false
        failAcquisition = false
        assertEquals("Final class name", assertFailsWith<IllegalStateException> { raw.youTrackDbSchemaTarget() }.message)
        assertEquals(listOf("properties", "primitive", "late name"), trace)

        trace.clear()
        reachedAncestry = false
        scalars = listOf(scalar, unsupported)
        assertEquals("unsupported is not supported. Feel free to support it.",
            assertFailsWith<IllegalArgumentException> { raw.youTrackDbSchemaTarget() }.message)
        assertEquals(listOf("properties", "primitive", "later primitive"), trace)
    }

    @Test
    fun unnamedSetReportsMissingParameterButStillRequiresAResultName() {
        val missing = SimplePropertyMetaDataImpl().apply {
            type = PropertyType.PRIMITIVE
            setPrimitiveTypeName("Set")
        }
        assertEquals("null is Set but does not contain information about the type parameter",
            assertFailsWith<IllegalStateException> { missing.toYouTrackDbProperty() }.message)

        val populated = object : SimplePropertyMetaDataImpl() {
            override fun getTypeParameterNames() = listOf("unsupported")
        }.apply {
            type = PropertyType.PRIMITIVE
            setPrimitiveTypeName("Set")
        }
        assertFailsWith<NullPointerException> { populated.toYouTrackDbProperty() }
    }

    @Test
    fun writerMappingPreservesFailuresAndSetElementReadOrder() {
        val trace = mutableListOf<String>()
        val parameters = mutableListOf<String>()
        val set = object : SimplePropertyMetaDataImpl("dates", "Set", parameters) {
            override fun getType() = PropertyType.PRIMITIVE.also { trace.add("kind") }
            override fun getName() = "dates".also { trace.add("name") }
            override fun getPrimitiveTypeName() = "Set".also { trace.add("primitive") }
            override fun getTypeParameterNames() = super.getTypeParameterNames().also { trace.add("parameters") }
        }
        assertEquals("dates is Set but does not contain information about the type parameter",
            assertFailsWith<IllegalStateException> { set.toYouTrackDbProperty() }.message)
        assertEquals(listOf("kind", "primitive", "parameters", "name"), trace)
        trace.clear()
        parameters.add("unsupported")
        assertEquals("unsupported is not supported. Feel free to support it.",
            assertFailsWith<IllegalArgumentException> { set.toYouTrackDbProperty() }.message)
        val expectedReads = listOf("kind", "primitive", "parameters", "name", "kind")
        assertEquals(expectedReads, trace)
        trace.clear()
        parameters[0] = "datetime"
        parameters.add("ignored")
        assertEquals(YouTrackDbPropertyMapping("dates", PropertyType.PRIMITIVE, EngineType.EMBEDDEDSET, EngineType.LONG),
            set.toYouTrackDbProperty())
        assertEquals(expectedReads, trace)
        val wrongImpl = PropertyMetaDataImpl("raw", PropertyType.PRIMITIVE)
        assertEquals("raw is a primitive property but it is not an instance of SimplePropertyMetaDataImpl. Happy fixing!",
            assertFailsWith<IllegalArgumentException> { wrongImpl.toYouTrackDbProperty() }.message)
        assertEquals("unsupported is not supported. Feel free to support it.", assertFailsWith<IllegalArgumentException> {
            SimplePropertyMetaDataImpl("bad", "unsupported").toYouTrackDbProperty()
        }.message)
    }
}
