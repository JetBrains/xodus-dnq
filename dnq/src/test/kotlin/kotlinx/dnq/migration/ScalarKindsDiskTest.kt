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
import kotlinx.dnq.xdStringProp
import org.joda.time.DateTime
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
            val row = query(RECORD).single { it.getStringNotNull("label") == "camera" }
            assertEquals(true, row.get("active_flag", Boolean::class))
            assertEquals(101.toByte(), row.get("quality_byte", Byte::class))
            assertEquals(12_345.toShort(), row.get("unit_count", Short::class))
            assertEquals(7_000_000_123L, row.get("serial_number", Long::class))
            assertEquals(1.25f, row.get("weight_kg", Float::class))
            assertEquals(349.75, row.get("price_usd", Double::class))
            assertEquals(initial, row.get("observed_at", Long::class))
            row.set("active_flag", Boolean::class, false)
            row.set("unit_count", Short::class, 12_346.toShort())
            row.set("serial_number", Long::class, 7_000_000_124L)
            row.set("weight_kg", Float::class, 1.5f)
            row.set("price_usd", Double::class, 329.5)
            row.set("observed_at", Long::class, epoch)
            row.set("_rating", Float::class, 4.5f)
            row.set("discount_short", Short::class, 25.toShort())
            if (wrongWidth) row.set("quality_byte", Int::class, 300)
            else row.set("quality_byte", Byte::class, 102.toByte())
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

    @Test fun skippedFieldsDistinguishZeroAndFalseFromAbsentValues() = presence(stepped = false)
    @Test fun installedFieldsDistinguishZeroAndFalseFromAbsentValues() = presence(stepped = true)

    private fun presence(stepped: Boolean) = isolated {
        install(Report)
        start(CREATE_ONLY) { store -> store.transactional {
            for (key in listOf("zero", "cleared", "untouched")) Report.new { label = key }
        } }
        val write = MigrationScript("store-explicit-defaults") {
            val rows = query("Measurements").associateBy { it.getStringNotNull("label") }
            rows.getValue("zero").apply {
                setBoolean("active", false)
                setLong("distance", 0L)
                setShort("rating", 0)
            }
            rows.getValue("cleared").apply {
                setBoolean("active", true)
                setLong("distance", 5L)
                setShort("rating", 1)
                setBoolean("active", null)
                setLong("distance", null)
                setShort("rating", null)
            }
        }
        val summarize = MigrationScript("report-stored-values") {
            for (row in query("Measurements")) {
                val active = row.getBoolean("active")
                val distance = row.getLong("distance")
                val rating = row.getShort("rating")
                assertEquals(active != null, row.has("active"))
                assertEquals(distance != null, row.has("distance"))
                assertEquals(rating != null, row.has("rating"))
                row.setString("summary", "$active/$distance/$rating")
            }
        }
        val catalog = listOf(write, summarize)
        if (stepped) {
            install(Measurements)
            start(MIGRATE_EXISTING, listOf(write)) { store -> store.transactional {
                val rows = Measurements.all().toList().associateBy { it.label }
                // The ordinary application getters deliberately collapse two of these distinctions.
                for (row in rows.values) {
                    assertFalse(row.active)
                    assertEquals(0L, row.distance)
                    assertEquals(if (row.label == "zero") 0.toShort() else null, row.rating)
                }
                Measurements.new { label = "application"; active = true; distance = 9L }
            } }
            install(Report)
        }
        val requireMissing = MigrationScript("require-missing-rating") {
            val row = query("Measurements").single { it.getString("label") == "cleared" }
            assertFailsWith<IllegalStateException> { row.getShortNotNull("rating") }
        }
        val attempt = catalog + requireMissing
        val failure = rejectStart(MIGRATE_EXISTING, attempt)
        assertTrue("Missing required Short: Measurements.rating" in failure.message.orEmpty(), "$failure")
        readDisk { db ->
            assertEquals(attempt.drop(if (stepped) 1 else 0).map { it.id }, ScalarMigrationScripts(attempt).pendingIds(db))
            db.activeTransaction.query("select from Measurements").use { rows ->
                assertTrue(rows.toList().all { it.getProperty<String>("summary") == null })
            }
        }

        start(MIGRATE_EXISTING, catalog) {}
        val expected = mutableMapOf<String, String?>(
            "zero" to "false/0/0", "cleared" to "null/null/null", "untouched" to "null/null/null",
        )
        if (stepped) expected["application"] = "true/9/null"
        start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals(expected, Report.all().toList().associate { it.label to it.summary })
        } }
    }

    class Report(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Report>("Measurements")
        var label by xdRequiredStringProp(indexed = false)
        var summary by xdStringProp(indexed = false)
    }

    class Measurements(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Measurements>()
        var label by xdRequiredStringProp(indexed = false)
        var summary by xdStringProp(indexed = false)
        var active by xdBooleanProp(indexed = false)
        var distance by xdLongProp(indexed = false)
        var rating by xdNullableShortProp(indexed = false)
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
