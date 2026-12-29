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

import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdBooleanProp
import kotlinx.dnq.xdByteProp
import kotlinx.dnq.xdDateTimeProp
import kotlinx.dnq.xdDoubleProp
import kotlinx.dnq.xdFloatProp
import kotlinx.dnq.xdLongProp
import kotlinx.dnq.xdNullableShortProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdShortProp
import org.joda.time.DateTime
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScalarKindsDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun upgradesPopulatedScalarAliasesWithExactTypesAndRetriesAWrongWidthWrite() = isolated {
        install(RecordV1)
        val initial = 1_731_927_599_987L
        start(CREATE_ONLY) { store ->
            store.transactional {
                RecordV1.new {
                    label = "camera"
                    enabled = true
                    grade = 101
                    units = 12_345
                    serial = 7_000_000_123L
                    weight = 1.25f
                    price = 349.75
                    observedAt = DateTime(initial)
                }
                RecordV1.new { label = "unrated" }
            }
        }
        install(RecordV2)
        val epoch = 1_731_927_600_000L
        fun script(wrongWidth: Boolean) = MigrationScript("backfill-scalar-kinds") {
            val row = rows(RECORD).single { it.requireText("label") == "camera" }
            assertEquals(true, row.value("active_flag", Boolean::class))
            assertEquals(101.toByte(), row.value("quality_byte", Byte::class))
            assertEquals(12_345.toShort(), row.value("unit_count", Short::class))
            assertEquals(7_000_000_123L, row.value("serial_number", Long::class))
            assertEquals(1.25f, row.value("weight_kg", Float::class))
            assertEquals(349.75, row.value("price_usd", Double::class))
            assertEquals(initial, row.value("observed_at", Long::class))
            row.writeValue("active_flag", Boolean::class, false)
            row.writeValue("unit_count", Short::class, 12_346.toShort())
            row.writeValue("serial_number", Long::class, 7_000_000_124L)
            row.writeValue("weight_kg", Float::class, 1.5f)
            row.writeValue("price_usd", Double::class, 329.5)
            row.writeValue("observed_at", Long::class, epoch)
            row.writeValue("_rating", Float::class, 4.5f)
            row.writeValue("discount_short", Short::class, 25.toShort())
            if (wrongWidth) row.writeValue("quality_byte", Int::class, 300)
            else row.writeValue("quality_byte", Byte::class, 102.toByte())
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(script(true)))
        assertTrue(generateSequence(failure) { it.cause }
            .any { "No compatible storage type: $RECORD.quality_byte" in it.message.orEmpty() }, "$failure")
        readDisk { session ->
            session.activeTransaction.query("select from $RECORD").use { results ->
                val camera = results.toList().single { it.getProperty<String>("label") == "camera" }
                assertEquals(101.toByte(), camera.getProperty<Byte>("quality_byte"))
                assertEquals(true, camera.getProperty<Boolean>("active_flag"))
                assertEquals(initial, camera.getProperty<Long>("observed_at"))
                assertNull(camera.getProperty<Float>("_rating"))
            }
            assertEquals(listOf("backfill-scalar-kinds"), ScalarMigrationScripts(listOf(script(false))).pendingIds(session))
        }
        val repaired = listOf(script(false))
        start(MIGRATE_EXISTING, repaired) { store ->
            store.transactional {
                assertCamera(RecordV2.all().toList().single { it.label == "camera" }, epoch)
                val unrated = RecordV2.all().toList().single { it.label == "unrated" }
                assertFalse(unrated.enabled)
                assertEquals(0.toByte(), unrated.grade)
                assertEquals(0.toShort(), unrated.units)
                assertEquals(0L, unrated.serial)
                assertEquals(0f, unrated.weight)
                assertEquals(0.0, unrated.price)
                assertNull(unrated.observedAt)
                assertNull(unrated.discount)
                unrated.enabled = true
                unrated.grade = (-12).toByte()
                unrated.units = 2048.toShort()
                unrated.serial = 9_000_000_000L
                unrated.weight = 2.75f
                unrated.price = 79.95
                unrated.observedAt = DateTime(epoch + 86_400_000L)
                unrated.rating = 3.25f
                unrated.discount = (-10).toShort()
            }
        }
        start(OPEN_EXISTING, repaired) { store ->
            store.transactional(readonly = true) {
                val records = RecordV2.all().toList().associateBy { it.label }
                assertCamera(records.getValue("camera"), epoch)
                val unrated = records.getValue("unrated")
                assertTrue(unrated.enabled)
                assertEquals((-12).toByte(), unrated.grade)
                assertEquals(2048.toShort(), unrated.units)
                assertEquals(9_000_000_000L, unrated.serial)
                assertEquals(2.75f, unrated.weight)
                assertEquals(79.95, unrated.price)
                assertEquals(epoch + 86_400_000L, unrated.observedAt?.millis)
                assertEquals(3.25f, unrated.rating)
                assertEquals((-10).toShort(), unrated.discount)
            }
        }
    }

    private fun assertCamera(camera: RecordV2, epoch: Long) {
        assertEquals(false, camera.enabled)
        assertEquals(102.toByte(), camera.grade)
        assertEquals(12_346.toShort(), camera.units)
        assertEquals(7_000_000_124L, camera.serial)
        assertEquals(1.5f, camera.weight)
        assertEquals(329.5, camera.price)
        assertEquals(epoch, camera.observedAt?.millis)
        assertEquals(4.5f, camera.rating)
        assertEquals(25.toShort(), camera.discount)
    }

    class RecordV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RecordV1>(RECORD)
        var label by xdRequiredStringProp()
        var enabled by xdBooleanProp("active_flag")
        var grade by xdByteProp("quality_byte")
        var units by xdShortProp("unit_count")
        var serial by xdLongProp("serial_number")
        var weight by xdFloatProp("weight_kg")
        var price by xdDoubleProp("price_usd")
        var observedAt by xdDateTimeProp("observed_at")
    }

    class RecordV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RecordV2>(RECORD)
        var label by xdRequiredStringProp()
        var enabled by xdBooleanProp("active_flag")
        var grade by xdByteProp("quality_byte")
        var units by xdShortProp("unit_count")
        var serial by xdLongProp("serial_number")
        var weight by xdFloatProp("weight_kg")
        var price by xdDoubleProp("price_usd")
        var observedAt by xdDateTimeProp("observed_at")
        var rating by xdFloatProp("_rating")
        var discount by xdNullableShortProp("discount_short")
    }

    private companion object {
        const val RECORD = "ScalarKindsRecord"
    }
}
