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

import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdByteProp
import kotlinx.dnq.xdDateTimeProp
import kotlinx.dnq.xdDoubleProp
import kotlinx.dnq.xdFloatProp
import kotlinx.dnq.xdIntProp
import kotlinx.dnq.xdLongProp
import kotlinx.dnq.xdNullableByteProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdShortProp
import org.joda.time.DateTime
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NumericLifecycleDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun retiredNumericValuesAndEpochsReturnWithPopulatedIndexes() = isolated {
        install(Measurements)
        val ids = start(CREATE_ONLY) { store ->
            store.transactional {
                val upper = Measurements.new {
                    marker = "upper"
                    byte = Byte.MAX_VALUE
                    short = Short.MAX_VALUE
                    int = Int.MAX_VALUE
                    long = Long.MAX_VALUE
                    float = 0.125f
                    double = 1.0E100
                    observedAt = DateTime(EPOCH)
                    nullableByte = 120
                }
                val lower = Measurements.new {
                    marker = "lower"
                    byte = Byte.MIN_VALUE
                    short = Short.MIN_VALUE
                    int = Int.MIN_VALUE
                    long = Long.MIN_VALUE
                    float = -1.5f
                    double = -1.0E-100
                    observedAt = DateTime(EPOCH + 1_000L)
                }
                val empty = Measurements.new { marker = "empty" }
                mapOf("upper" to upper.xdId, "lower" to lower.xdId, "empty" to empty.xdId)
            }
        }
        install(BareMeasurements)
        start(MIGRATE_EXISTING) { store ->
            assertEquals(ids.keys, store.transactional(readonly = true) {
                BareMeasurements.all().toList().map { it.marker }.toSet()
            })
        }
        readDisk { session ->
            val cls = session.schema.getClass(RECORD)
            for (field in FIELDS) {
                assertNull(cls.getProperty(field), field)
                assertNull(session.sharedContext.indexManager.getIndex(session, "${RECORD}_$field"), field)
            }
            session.activeTransaction.query("select from $RECORD").use { result ->
                val rows = result.entityStream().iterator().asSequence()
                    .map { it as EntityImpl }.associateBy { it.getProperty<String>("marker") }
                for (marker in listOf("upper", "lower")) {
                    val occupied = rows.getValue(marker).rawEntries
                        .filter { it.value.exists() }.mapTo(mutableSetOf()) { it.key }
                    val expected = if (marker == "upper") FIELDS.toSet() else FIELDS.toSet() - "nullableByte"
                    assertEquals(expected, occupied.intersect(FIELDS.toSet()), marker)
                }
                assertFalse(rows.getValue("empty").rawEntries.any { it.value.exists() && it.key in FIELDS })
            }
        }
        install(Measurements)
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) { assertMeasurements(ids) }
        }
        assertPopulatedIndexes()
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertMeasurements(ids) }
        }
        assertPopulatedIndexes()
    }

    private fun assertMeasurements(ids: Map<String, String>) {
        val rows = Measurements.all().toList().associateBy { it.marker }
        assertEquals(ids, rows.mapValues { it.value.xdId })
        val upper = rows.getValue("upper")
        assertEquals(Byte.MAX_VALUE, upper.byte)
        assertEquals(Short.MAX_VALUE, upper.short)
        assertEquals(Int.MAX_VALUE, upper.int)
        assertEquals(Long.MAX_VALUE, upper.long)
        assertEquals(0.125f, upper.float)
        assertEquals(1.0E100, upper.double)
        assertEquals(EPOCH, upper.observedAt?.millis)
        assertEquals(120.toByte(), upper.nullableByte)
        val lower = rows.getValue("lower")
        assertEquals(Byte.MIN_VALUE, lower.byte)
        assertEquals(Short.MIN_VALUE, lower.short)
        assertEquals(Int.MIN_VALUE, lower.int)
        assertEquals(Long.MIN_VALUE, lower.long)
        assertEquals(-1.5f, lower.float)
        assertEquals(-1.0E-100, lower.double)
        assertEquals(EPOCH + 1_000L, lower.observedAt?.millis)
        assertNull(lower.nullableByte)
        val empty = rows.getValue("empty")
        assertEquals(0.toByte(), empty.byte)
        assertEquals(0.toShort(), empty.short)
        assertEquals(0, empty.int)
        assertEquals(0L, empty.long)
        assertEquals(0f, empty.float)
        assertEquals(0.0, empty.double)
        assertNull(empty.observedAt)
        assertNull(empty.nullableByte)
    }

    private fun assertPopulatedIndexes() = readDisk { session ->
        for ((field, key, marker) in listOf(
            Triple("byte", Byte.MAX_VALUE, "upper"),
            Triple("byte", Byte.MIN_VALUE, "lower"),
            Triple("short", Short.MAX_VALUE, "upper"),
            Triple("short", Short.MIN_VALUE, "lower"),
            Triple("int", Int.MAX_VALUE, "upper"),
            Triple("int", Int.MIN_VALUE, "lower"),
            Triple("long", Long.MAX_VALUE, "upper"),
            Triple("long", Long.MIN_VALUE, "lower"),
            Triple("float", 0.125f, "upper"),
            Triple("float", -1.5f, "lower"),
            Triple("double", 1.0E100, "upper"),
            Triple("double", -1.0E-100, "lower"),
            Triple("observedAt", EPOCH, "upper"),
            Triple("observedAt", EPOCH + 1_000L, "lower"),
            Triple("nullableByte", 120.toByte(), "upper"),
        )) {
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "${RECORD}_$field"))
            assertEquals(listOf(field), index.definition.properties)
            assertEquals(listOf(marker), index.getRids(session, key).use { rids ->
                rids.map { session.activeTransaction.loadVertex(it).getProperty<String>("marker") }.toList()
            }, field)
        }
    }

    class Measurements(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Measurements>(RECORD)
        var marker by xdRequiredStringProp(indexed = false)
        var byte by xdByteProp(indexed = true)
        var short by xdShortProp(indexed = true)
        var int by xdIntProp(indexed = true)
        var long by xdLongProp(indexed = true)
        var float by xdFloatProp(indexed = true)
        var double by xdDoubleProp(indexed = true)
        var observedAt by xdDateTimeProp(indexed = true)
        var nullableByte by xdNullableByteProp(indexed = true)
    }

    class BareMeasurements(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareMeasurements>(RECORD)
        var marker by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val RECORD = "NumericLifecycleRecord"
        const val EPOCH = 1_731_927_600_327L
        val FIELDS = listOf("byte", "short", "int", "long", "float", "double", "observedAt", "nullableByte")
    }
}
