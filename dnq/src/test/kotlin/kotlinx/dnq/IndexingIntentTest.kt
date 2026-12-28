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
package kotlinx.dnq

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as StoredType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.DeclarationRequirement
import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import jetbrains.exodus.query.metadata.ExpectedStoredScalarLookup
import jetbrains.exodus.query.metadata.IndexingIntent
import jetbrains.exodus.query.metadata.IndexingIntent.*
import jetbrains.exodus.query.metadata.MigrationSlot
import jetbrains.exodus.query.metadata.ModelMetaDataImpl
import jetbrains.exodus.query.metadata.PropertyType
import jetbrains.exodus.query.metadata.ScalarDeclaration
import jetbrains.exodus.query.metadata.ScalarRegistration
import jetbrains.exodus.query.metadata.SimplePropertyMetaDataImpl
import jetbrains.exodus.query.metadata.expectedYouTrackDbScalarLimits
import kotlinx.dnq.simple.*
import kotlinx.dnq.util.DeclarationFactKind.Companion.INDEXING_INTENT
import kotlinx.dnq.util.DeclarationFact
import kotlinx.dnq.util.MissingDeclarationFact
import kotlinx.dnq.util.XdPropertyCachedProvider
import kotlinx.dnq.util.addEntityMetaData
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.util.captureTypeDeclaration
import kotlinx.dnq.util.prepareMigrationBootstrap
import kotlinx.dnq.util.prepareRuntimeModel
import org.junit.Test
import kotlin.reflect.KProperty
import kotlin.test.*

class IndexingIntentTest {
    @Test
    fun migrationBootstrapUsesPhysicalRequirementsWithoutApplicationIndexIntent() {
        val declaration = ScalarDeclaration(
            DeclarationPropertyId("Root", "logicalCode"), "storedCode", PropertyType.PRIMITIVE, "String",
            null, FORCE_ON, DeclarationRequirement.OPTIONAL,
        )
        val selected = ScalarRegistration("Root", "logicalCode", declaration.expectedYouTrackDbScalarLimits())
        val lookup = ExpectedStoredScalarLookup(
            MigrationSlot("Root", "storedCode"), StoredType.STRING, selected, listOf(selected),
            mandatory = true, notNull = true,
        )
        val fields = mapOf("storedCode" to lookup)
        val bootstrap = mapOf(
            "Root" to ExpectedStoredScalarClass(emptyList(), emptyList(), fields, abstract = true),
            "Leaf" to ExpectedStoredScalarClass(listOf("Root"), listOf("Root"), fields),
        ).prepareMigrationBootstrap().prepare()

        assertTrue(bootstrap.getValue("Root").isAbstract)
        val leaf = bootstrap.getValue("Leaf")
        assertEquals("Root", leaf.superType)
        assertEquals(setOf("storedCode"), leaf.requiredProperties)
        assertNull(leaf.getPropertyMetaData("logicalCode"))
        val property = leaf.getPropertyMetaData("storedCode") as SimplePropertyMetaDataImpl
        assertEquals("String", property.primitiveTypeName)
        assertFalse(property.isAutoIndexed)
        assertEquals(FORCE_ON, declaration.indexingIntent)
    }

    @Suppress("DEPRECATION_ERROR")
    class Factories(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Factories>("IndexingIntentFactories")

        val byte by xdByteProp(indexed = true)
        val requiredByte by xdRequiredByteProp(indexed = false)
        val nullableByte by xdNullableByteProp(indexed = null)
        val nullableByteOff by xdNullableByteProp(indexed = false)
        val short by xdShortProp(indexed = false)
        val requiredShort by xdRequiredShortProp(indexed = null)
        val requiredShortOn by xdRequiredShortProp(indexed = true)
        val nullableShort by xdNullableShortProp(indexed = true)
        val int by xdIntProp(indexed = false)
        val requiredInt by xdRequiredIntProp(indexed = true) { min(0) }
        val nullableInt by xdNullableIntProp(indexed = true)
        val legacyInt by xdIntProp("int_db", null)
        val legacyNullableInt by xdNullableIntProp("nullable_int", { min(0) })
        val long by xdLongProp(indexed = null)
        val longOff by xdLongProp(indexed = false)
        val requiredLong by xdRequiredLongProp(indexed = true)
        val nullableLong by xdNullableLongProp(indexed = false)
        val float by xdFloatProp(indexed = true)
        val requiredFloat by xdRequiredFloatProp(indexed = false)
        val nullableFloat by xdNullableFloatProp(indexed = null)
        val nullableFloatOn by xdNullableFloatProp(indexed = true)
        val double by xdDoubleProp(indexed = false)
        val requiredDouble by xdRequiredDoubleProp(indexed = null)
        val requiredDoubleOff by xdRequiredDoubleProp(indexed = false)
        val nullableDouble by xdNullableDoubleProp(indexed = true)
        val boolean by xdBooleanProp(indexed = true)
        val nullableBoolean by xdNullableBooleanProp(indexed = false)
        val string by xdStringProp(trimmed = true, indexed = false)
        val requiredString by xdRequiredStringProp(false, true, null, "literal", true) { length(min = 1) }
        val requiredStringNamed by xdRequiredStringProp(default = "named", indexed = false)
        val requiredStringLambda by xdRequiredStringProp(false, true, null, { _, _ -> "lambda" }, null)
        val date by xdDateTimeProp(indexed = true)
        val requiredDate by xdRequiredDateTimeProp(indexed = false)
        val generic by xdProp<Factories, Boolean>(default = { _, _ -> false }, indexed = null)
        val nullableGeneric by xdNullableProp<Factories, Int>(indexed = true)
        val cached by xdCachedProp<Factories, String>(indexed = false) { _, _ -> "cached" }
        val nullableCached by xdNullableCachedProp<Factories, Long>(indexed = null)
        val legacyCached by xdCachedProp<Factories, String>(null, null, false, false, null, { _, _ -> "legacy" })
        val legacyNullableCached by xdNullableCachedProp<Factories, String>("cached_db", null, null)
        val direct by XdProperty<Factories, Int>(Int::class.java, null, emptyList(),
            XdPropertyRequirement.OPTIONAL, { _, _ -> 0 }, isAutoIndexed = false)
        val nullableDirect by XdNullableProperty<Factories, Int>(Int::class.java, null, emptyList(), null, true)
    }

    @Test
    fun `factory and constructor requests survive registration and capture`() = withPreparationHierarchy {
        val node = XdModel.registerNode(Factories)
        val scalars = node.captureTypeDeclaration().scalars.associateBy { it.property.kotlinName }
        val expected = mapOf(
            FORCE_ON to "byte requiredShortOn nullableShort requiredInt nullableInt requiredLong float nullableFloatOn nullableDouble boolean requiredString date nullableGeneric nullableDirect",
            FORCE_OFF to "requiredByte nullableByteOff short int longOff nullableLong requiredFloat double requiredDoubleOff nullableBoolean string requiredStringNamed requiredDate cached direct",
            DEFAULT to "nullableByte requiredShort legacyInt legacyNullableInt long nullableFloat requiredDouble requiredStringLambda generic nullableCached legacyCached legacyNullableCached"
        ).flatMap { (intent, names) -> names.split(' ').map { it to intent } }.toMap()
        assertEquals(expected.keys, scalars.keys)
        for ((name, intent) in expected) {
            val delegate = node.simpleProperties.getValue(name).delegate
            assertEquals(intent, delegate.indexingIntent, name)
            assertEquals(intent != FORCE_OFF, delegate.isAutoIndexed, name)
            assertEquals(intent, scalars.getValue(name).indexingIntent, name)
        }
        assertEquals("int_db", scalars.getValue("legacyInt").databaseName)
        assertEquals("nullable_int", scalars.getValue("legacyNullableInt").databaseName)
        assertEquals(1, scalars.getValue("legacyNullableInt").constraints.size)
        assertEquals("cached_db", scalars.getValue("legacyNullableCached").databaseName)
    }

    @Test
    fun `cached factories reuse only the same indexing request for the same slot`() {
        fun <D : XdConstrainedProperty<*, *>> verify(
            slot: KProperty<*>, provider: (Boolean?) -> XdPropertyCachedProvider<D>
        ) {
            val offProvider = provider(false)
            val off = offProvider.provideDelegate(null, slot)
            assertEquals(FORCE_OFF, off.indexingIntent)
            assertSame(off, offProvider.provideDelegate(null, slot))
            assertSame(off, provider(false).provideDelegate(null, slot))

            val on = provider(true).provideDelegate(null, slot)
            assertEquals(FORCE_ON, on.indexingIntent)
            assertNotSame(off, on)
            assertSame(on, provider(true).provideDelegate(null, slot))

            val default = provider(null).provideDelegate(null, slot)
            assertEquals(DEFAULT, default.indexingIntent)
            assertNotSame(on, default)
            assertSame(default, provider(null).provideDelegate(null, slot))
        }

        verify(Factories::cached) { xdCachedProp<Factories, String>(indexed = it) { _, _ -> "cached" } }
        verify(Factories::nullableCached) { xdNullableCachedProp<Factories, Long>(indexed = it) }
        verify(Factories::string) { xdStringProp<Factories>(trimmed = true, indexed = it) }
        verify(Factories::requiredString) {
            xdRequiredStringProp<Factories>(trimmed = true, default = "literal", indexed = it)
        }
        verify(Factories::date) { xdDateTimeProp<Factories>(indexed = it) }
        verify(Factories::requiredDate) { xdRequiredDateTimeProp<Factories>(indexed = it) }
    }

    class Custom(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Custom>("IndexingIntentCustom", storeContainer = PreparationNoStore)

        val on by LegacyBoolean(true)
        val off by LegacyBoolean(false)
    }

    class LegacyBoolean(private val legacy: Boolean) : XdMutableConstrainedProperty<Custom, String?>(
        null, emptyList(), XdPropertyRequirement.OPTIONAL, PropertyType.PRIMITIVE
    ) {
        var legacyReads = 0
            private set
        override val isAutoIndexed: Boolean
            get() {
                legacyReads++
                return legacy
            }
        override val indexingIntent: IndexingIntent get() = error("Custom intent getter must not run")
        override fun isDefined(thisRef: Custom, property: KProperty<*>) = error("Storage")
        override fun getValue(thisRef: Custom, property: KProperty<*>): String? = error("Storage")
        override fun setValue(thisRef: Custom, property: KProperty<*>, value: String?): Unit = error("Storage")
    }

    @Test
    fun `live metadata keeps exact evidence separate from legacy eligibility`() = withPreparationHierarchy {
        val node = XdModel.registerNode(Custom)
        val owner = Custom.entityType
        val on = node.simpleProperties.getValue("on")
        val off = node.simpleProperties.getValue("off")
        fun live(vararg facts: DeclarationFact<IndexingIntent>) = ModelMetaDataImpl().apply {
            buildModel {
                addEntityMetaData(owner, node, null, null, emptyList(), null, null, null, null, null, *facts)
            }
        }
        fun check(model: ModelMetaDataImpl, onIntent: IndexingIntent?, offIntent: IndexingIntent?) {
            val metadata = model.prepare().getValue(owner)
            val liveOn = metadata.getPropertyMetaData("on") as SimplePropertyMetaDataImpl
            val liveOff = metadata.getPropertyMetaData("off") as SimplePropertyMetaDataImpl
            assertEquals(onIntent, liveOn.indexingIntent)
            assertTrue(liveOn.isAutoIndexed)
            assertEquals(offIntent, liveOff.indexingIntent)
            assertFalse(liveOff.isAutoIndexed)
        }
        fun reads() = node.simpleProperties.values.map { (it.delegate as LegacyBoolean).legacyReads }

        check(live(), null, null)
        val beforeCapture = reads()
        assertFailsWith<MissingDeclarationFact> { XdModel.captureModelDeclarations() }
        val onFact = INDEXING_INTENT.at(node, FORCE_ON, on)
        val offFact = INDEXING_INTENT.at(node, FORCE_OFF, off)
        val capture = XdModel.captureModelDeclarations(null, onFact, offFact)
        assertEquals(beforeCapture, reads(), "Capture must not read legacy eligibility")
        assertFailsWith<IllegalArgumentException> { live(INDEXING_INTENT.at(node, FORCE_ON, on.copy())) }

        check(live(onFact, offFact), FORCE_ON, FORCE_OFF)
        check(capture.prepareRuntimeModel(), FORCE_ON, FORCE_OFF)
        check(live(onFact, INDEXING_INTENT.at(node, DEFAULT, off)), FORCE_ON, DEFAULT)
        check(live(), null, null)
    }

    class Unsafe(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Unsafe>("IndexingIntentUnsafe")

        val indirect by object : XdMutableConstrainedProperty<Unsafe, String?>(
            null, emptyList(), XdPropertyRequirement.OPTIONAL, PropertyType.PRIMITIVE
        ) {
            override val indexingIntent get() = readLegacyIntent()
            private fun readLegacyIntent(): IndexingIntent =
                if (isAutoIndexed) error("Custom intent getter must not run") else FORCE_OFF
            override fun isDefined(thisRef: Unsafe, property: KProperty<*>) = error("Storage")
            override fun getValue(thisRef: Unsafe, property: KProperty<*>): String? = error("Storage")
            override fun setValue(thisRef: Unsafe, property: KProperty<*>, value: String?): Unit = error("Storage")
        }.wrap({ it }, { it }).wrap({ it }, { it })
    }

    @Test
    fun `indirect dispatch through a new getter requires exact slot evidence`() = withPreparationHierarchy {
        val node = XdModel.registerNode(Unsafe)
        val slot = node.simpleProperties.getValue("indirect")
        val missing = assertFailsWith<MissingDeclarationFact> { node.captureTypeDeclaration() }
        assertEquals("Missing declaration fact auto-indexing for ${Unsafe.javaClass.name}::indirect", missing.message)
        assertFailsWith<MissingDeclarationFact> {
            node.captureTypeDeclaration(INDEXING_INTENT.at(node, DEFAULT, slot.copy()))
        }
        for (intent in listOf(DEFAULT, FORCE_ON, FORCE_OFF)) {
            val captured = node.captureTypeDeclaration(INDEXING_INTENT.at(node, intent, slot))
            assertEquals(intent, captured.scalars.single().indexingIntent)
        }
    }
}
