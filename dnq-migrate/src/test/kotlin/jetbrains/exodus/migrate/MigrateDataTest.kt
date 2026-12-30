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
@file:OptIn(ExperimentalStdlibApi::class)

package jetbrains.exodus.migrate

import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.shaded.exodus.bindings.ComparableSet
import jetbrains.shaded.exodus.bindings.StringBinding
import jetbrains.shaded.exodus.util.ByteArraySizedInputStream
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdDoubleProp
import kotlinx.dnq.xdSetProp
import kotlinx.dnq.query.toList
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrateDataTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `compatible numeric widths and precision follow native typed storage`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("count", 42.toByte())
                setProperty("ratio", 16_777_217)
                setProperty("measurement", 0.1f)
            } }
            val report = f.import(XodusImportOptions(preflight = true, autoIndexSimpleProperties = false))
            assertEquals(1L, report.rows)
            assertTrue(report.preflight!!.warnings.any { it.reason == "lossy native scalar conversion" && it.storedName == "ratio" })
            f.withRuntime { store -> store.transactional(readonly = true) {
                val item = ImportedItem.all().toList().single()
                assertEquals(42, item.count)
                assertEquals(16_777_216f, item.ratio)
                assertEquals(0.1, item.measurement)
            } }
        }
    }

    @Test fun `long to double warns only when its integer precision is lost`(): Unit = withImportModel(ImportedPrecision) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx ->
                tx.newEntity("PrecisionItem").setProperty("precision", 9_007_199_254_740_993L)
            }
            val report = f.import(XodusImportOptions(preflight = true, autoIndexSimpleProperties = false))
            assertTrue(report.preflight!!.warnings.any {
                it.reason == "lossy native scalar conversion" && it.storedName == "precision"
            })
            f.withRuntime { store -> store.transactional(readonly = true) {
                assertEquals(9_007_199_254_740_992.0, ImportedPrecision.all().toList().single().precision)
            } }
        }
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("PrecisionItem").setProperty("precision", 9_007_199_254_740_992L) }
            val report = f.import(XodusImportOptions(preflight = true, autoIndexSimpleProperties = false))
            assertFalse(report.preflight!!.warnings.any { it.storedName == "precision" })
            f.withRuntime { store -> store.transactional(readonly = true) {
                assertEquals(9_007_199_254_740_992.0, ImportedPrecision.all().toList().single().precision)
            } }
        }
    }

    @Test fun `boolean does not convert to integer even without comparison`(): Unit = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item").setProperty("count", true) }
            val report = f.preflight()
            assertTrue(report.blockers.any { it.storedName == "count" && it.reason == "incompatible scalar value" })
            assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
            assertFails { f.withRuntime { } }
            f.assertSourceRemains()
        }
    }

    @Test fun `narrowing parsing and fractional numeric conversion refuse without baseline`() = withImportModel(ImportedItem) {
        for (value in listOf<Comparable<*>>("42", 42L, 42.5)) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("count", value) }
                assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
                var published = false
                assertFails { f.withRuntime { published = true } }
                assertFalse(published)
                f.assertSourceRemains()
            }
        }
    }

    @Test fun `typed sets retain members and reject mixed incompatible members`(): Unit = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("tags", ComparableSet(setOf("red", "blue")))
            } }
            f.import()
            f.withRuntime { store -> store.transactional(readonly = true) {
                assertEquals(setOf("red", "blue"), ImportedItem.all().toList().single().tags.toSet())
            } }
        }
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item").setProperty("tags", ComparableSet(setOf(1, 2))) }
            assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
            assertFails { f.withRuntime { } }
        }
    }

    @Test fun `numeric typed sets widen and reject parsing or precision collisions without comparison`(): Unit =
        withImportModel(ImportedNumericSet) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("NumericItem").setProperty("numbers", ComparableSet(setOf(1, 2))) }
                f.import()
                f.withRuntime { store -> store.transactional(readonly = true) {
                    assertEquals(setOf(1f, 2f), ImportedNumericSet.all().toList().single().numbers.toSet())
                } }
            }
            for ((members, reason) in listOf(
                ComparableSet(setOf("12")) to "incompatible scalar value",
                ComparableSet(setOf(16_777_216, 16_777_217)) to "converted set member collision",
            )) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { it.newEntity("NumericItem").setProperty("numbers", members) }
                    val report = f.preflight()
                    assertTrue(report.blockers.any { it.storedName == "numbers" && it.reason == reason },
                        report.blockers.toString())
                    assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
                    assertFails { f.withRuntime { } }
                    f.assertSourceRemains()
                }
            }
        }

    @Test fun `malformed string member is tolerated alone but replacement collisions block without comparison`(): Unit =
        withImportModel(ImportedItem) {
            val broken = StringBinding.BINDING.readObject(ByteArraySizedInputStream(
                "e197b0cf83c4a7e2b1a2ceb1c59fc4a7ceb96d20e1b9a8c4a7ceb1e1b8adeda080c4a700".hexToByteArray()
            )) as String
            val replacement = broken.encodeToByteArray().decodeToString()
            assertTrue(broken != replacement)
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("tags", ComparableSet(setOf(broken))) }
                f.import()
                f.withRuntime { store -> store.transactional(readonly = true) {
                    assertEquals(setOf(replacement), ImportedItem.all().toList().single().tags.toSet())
                } }
            }
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("tags", ComparableSet(setOf(broken, replacement))) }
                assertFails { f.import(XodusImportOptions(validateDataAfterMigration = false)) }
                assertFails { f.withRuntime { } }
            }
        }

    @Test fun `arbitrary binary and unusual valid modified UTF chunks retain exact bytes then text updates`(): Unit =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                val bytes = ByteArray(131_072) { (it * 31).toByte() }
                val textBytes = ByteArrayOutputStream().also { out ->
                    DataOutputStream(out).use { data ->
                        data.writeUTF("first\u0000Ω")
                        data.writeUTF("")
                        data.writeUTF("last")
                    }
                }.toByteArray()
                f.write { tx ->
                    tx.newEntity("Item").apply {
                        setProperty("title", "populated")
                        setBlob("binary", bytes.inputStream())
                        setBlob("text", textBytes.inputStream())
                    }
                    tx.newEntity("Item").apply {
                        setProperty("title", "empty")
                        setBlob("binary", byteArrayOf().inputStream())
                        setBlobString("text", "")
                    }
                }
                f.write { tx ->
                    val empty = tx.getAll("Item").single { it.getProperty("title") == "empty" }
                    assertContentEquals(byteArrayOf(), empty.getBlob("text")!!.use { it.readBytes() })
                }
                f.import(XodusImportOptions(entitiesPerTransaction = 1, autoIndexSimpleProperties = false))
                f.withRuntime { store ->
                    StaticStoreContainer.dbProvider!!.withSession { session ->
                        session.beginReadOnly()
                        try {
                            session.query("select from Item").use { result ->
                                val rows = result.vertexStream().toList().associateBy { it.getProperty<String>("title") }
                                for ((title, raw, expectedText, expectedBinary) in listOf(
                                    PayloadExpectation("populated", textBytes, "first\u0000Ωlast", bytes),
                                    PayloadExpectation("empty", byteArrayOf(), "", byteArrayOf()),
                                )) {
                                    val row = rows.getValue(title)
                                    assertContentEquals(raw, row.getProperty<RecordBytes>("text")?.toStream())
                                    assertEquals(raw.size.toLong(), row.getProperty<Long>(YTDBVertexEntity.blobSizeProperty("text")))
                                    assertEquals(expectedText.hashCode(), row.getProperty<Int>(YTDBVertexEntity.blobHashProperty("text")))
                                    assertContentEquals(expectedBinary, row.getProperty<RecordBytes>("binary")?.toStream())
                                    assertEquals(expectedBinary.size.toLong(),
                                        row.getProperty<Long>(YTDBVertexEntity.blobSizeProperty("binary")))
                                }
                            }
                        } finally { session.activeTransaction.rollback() }
                    }
                    store.transactional(readonly = true) {
                        val rows = ImportedItem.all().toList().associateBy { it.title }
                        assertContentEquals(bytes, rows.getValue("populated").binary!!.readBytes())
                        assertEquals("first\u0000Ωlast", rows.getValue("populated").text)
                        assertContentEquals(byteArrayOf(), rows.getValue("empty").binary!!.readBytes())
                        assertEquals("", rows.getValue("empty").text)
                    }
                }
                f.withRuntime { store ->
                    store.transactional {
                        val rows = ImportedItem.all().toList().associateBy { it.title }
                        rows.getValue("populated").text = "updated"
                        rows.getValue("empty").text = "rewritten"
                    }
                }
                f.withRuntime { store ->
                    store.transactional(readonly = true) {
                        val rows = ImportedItem.all().toList().associateBy { it.title }
                        assertEquals("updated", rows.getValue("populated").text)
                        assertEquals("rewritten", rows.getValue("empty").text)
                    }
                    StaticStoreContainer.dbProvider!!.withSession { session ->
                        session.beginReadOnly()
                        try {
                            session.query("select from Item where title = 'populated'").use { result ->
                                val row = result.vertexStream().findFirst().orElseThrow()
                                assertEquals("updated".hashCode(), row.getProperty<Int>(YTDBVertexEntity.blobHashProperty("text")))
                                assertEquals(9L, row.getProperty<Long>(YTDBVertexEntity.blobSizeProperty("text")))
                            }
                        } finally { session.activeTransaction.rollback() }
                    }
                }
            }
        }

    private data class PayloadExpectation(
        val title: String, val raw: ByteArray, val expectedText: String, val expectedBinary: ByteArray,
    )

    @Test fun `partial first header and truncated later chunk block publication regardless of comparison`() =
        withImportModel(ImportedItem) {
            val truncatedBody = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { data ->
                    data.writeUTF("first")
                    data.writeShort(6)
                    data.writeBytes("cut")
                }
            }.toByteArray()
            for (bytes in listOf(byteArrayOf(0), truncatedBody)) for (compare in listOf(false, true)) {
                ApplicationImportFixture(temporary).use { f ->
                    f.write { it.newEntity("Item").setBlob("text", bytes.inputStream()) }
                    assertFails { f.import(XodusImportOptions(validateDataAfterMigration = compare)) }
                    assertTrue(Files.exists(f.targetPath))
                    assertFails { f.withRuntime { } }
                    f.assertSourceRemains()
                }
            }
        }
}

internal class ImportedPrecision(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedPrecision>("PrecisionItem")
    var precision by xdDoubleProp(indexed = false)
}

internal class ImportedNumericSet(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedNumericSet>("NumericItem")
    var numbers by xdSetProp<ImportedNumericSet, Float>()
}
