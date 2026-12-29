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

import jetbrains.shaded.exodus.bindings.ComparableSet
import jetbrains.shaded.exodus.bindings.StringBinding
import jetbrains.shaded.exodus.util.ByteArraySizedInputStream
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

    @Test fun `arbitrary binary and unusual valid modified UTF chunks retain exact bytes then text updates`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                val bytes = ByteArray(4096) { (it * 31).toByte() }
                val textBytes = ByteArrayOutputStream().also { out ->
                    DataOutputStream(out).use { data ->
                        data.writeUTF("first\u0000Ω")
                        data.writeUTF("")
                        data.writeUTF("last")
                    }
                }.toByteArray()
                f.write { tx -> tx.newEntity("Item").apply {
                    setBlob("binary", bytes.inputStream())
                    setBlob("text", textBytes.inputStream())
                } }
                f.import(XodusImportOptions(entitiesPerTransaction = 1, autoIndexSimpleProperties = false))
                f.withRuntime { store -> store.transactional(readonly = true) {
                    val item = ImportedItem.all().toList().single()
                    assertContentEquals(bytes, item.binary!!.readBytes())
                    assertEquals("first\u0000Ωlast", item.text)
                } }
                f.withRuntime { store ->
                    store.transactional { ImportedItem.all().toList().single().text = "updated" }
                    store.transactional(readonly = true) {
                        assertEquals("updated", ImportedItem.all().toList().single().text)
                    }
                }
            }
        }

    @Test fun `truncated second modified UTF chunk blocks publication independently of comparison`() =
        withImportModel(ImportedItem) {
            for (compare in listOf(false, true)) {
                ApplicationImportFixture(temporary).use { f ->
                    val bytes = ByteArrayOutputStream().also { out ->
                        DataOutputStream(out).use { data ->
                            data.writeUTF("first")
                            data.writeShort(6)
                            data.writeBytes("cut")
                        }
                    }.toByteArray()
                    f.write { it.newEntity("Item").setBlob("text", bytes.inputStream()) }
                    assertFails { f.import(XodusImportOptions(validateDataAfterMigration = compare)) }
                    assertTrue(Files.exists(f.targetPath))
                    assertFails { f.withRuntime { } }
                    f.assertSourceRemains()
                }
            }
        }
}
