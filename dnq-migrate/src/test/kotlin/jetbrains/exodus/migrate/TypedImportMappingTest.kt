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
package jetbrains.exodus.migrate

import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.FreshImportFailed
import kotlinx.dnq.migration.ImportCheckStatus
import kotlinx.dnq.migration.ImportPreflightRejected
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TypedImportMappingTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun field(kind: MigrationFieldKind, name: String, type: String = "Item") =
        MigrationFieldKey(type, kind, name)

    private fun import(f: ApplicationImportFixture, mappings: TypedMigrationMappings,
                       options: XodusImportOptions = XodusImportOptions(autoIndexSimpleProperties = false)) =
        run { f.closeSource(); importXodus(f.source, f.target, mappings, options = options) }

    @Test fun `mixed typed rules preserve literal strings payloads links and source on cold reopen`() =
        withImportModel(ImportedItem, ImportedExtra) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    val first = tx.newEntity("Item").apply {
                        setProperty("oldTitle", "exact")
                        setProperty("count", 17)
                        setBlob("oldBinary", byteArrayOf(0, -1, 42).inputStream())
                    }
                    val second = tx.newEntity("Item").apply { setProperty("oldTitle", "exact ") }
                    first.addLink("oldNext", second)
                    tx.newEntity("Extra").setProperty("note", "exact")
                }
                val names = mutableMapOf(
                    field(MigrationFieldKind.PROPERTY, "oldTitle") to "title",
                    field(MigrationFieldKind.BLOB, "oldBinary") to "binary",
                    field(MigrationFieldKind.LINK, "oldNext") to "next")
                val strings = mutableMapOf(
                    MigrationStringKey("Item", "oldTitle", "exact") to "replacement",
                    MigrationStringKey("Item", "title", "replacement") to "must not chain",
                    MigrationStringKey("Extra", "note", "exact") to "separate type")
                val mappings = TypedMigrationMappings(names, strings)
                names[field(MigrationFieldKind.PROPERTY, "oldTitle")] = "count"
                strings[MigrationStringKey("Item", "oldTitle", "exact")] = "mutated"
                val historical = MigrationScript("typed-import-baseline") {
                    error("Historical migration must not replay during typed import or startup")
                }
                f.closeSource()
                val report = importXodus(f.source, f.target, mappings, scripts = listOf(historical),
                    options = XodusImportOptions(autoIndexSimpleProperties = false))
                assertEquals(3L, report.rows)
                assertEquals(1L, report.edges)
                assertEquals(4L, report.copiedProperties)
                assertEquals(1L, report.copiedBlobs)
                assertEquals(ImportCheckStatus.PASSED, report.comparison)
                assertEquals(ImportCheckStatus.PASSED, report.blobComparison)
                assertEquals(1L, report.verifiedBlobs)
                assertTrue(report.baselineCommitted)
                f.assertSourceRemains()
                repeat(2) {
                    f.withRuntime(listOf(historical)) { store -> store.transactional(readonly = true) {
                        val items = ImportedItem.all().toList().associateBy { it.entity.id.localId }
                        assertEquals(setOf(0L, 1L), items.keys)
                        val first = items.getValue(0L)
                        assertEquals("replacement", first.title)
                        assertEquals(17, first.count)
                        assertContentEquals(byteArrayOf(0, -1, 42), first.binary!!.readBytes())
                        assertEquals("exact ", first.next?.title)
                        assertEquals("separate type", ImportedExtra.all().toList().single().note)
                    } }
                }
            }
        }

    @Test fun `vacated string and blob slots can swap without chaining`() = withImportModel(TypedMappedRecord) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("TypedMappedRecord").apply {
                setProperty("first", "one")
                setProperty("second", "two")
                setBlob("primary", byteArrayOf(1, 2).inputStream())
                setBlob("backup", byteArrayOf(3, 4).inputStream())
            } }
            val mappings = TypedMigrationMappings(mapOf(
                MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.PROPERTY, "first") to "second",
                MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.PROPERTY, "second") to "first",
                MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.BLOB, "primary") to "backup",
                MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.BLOB, "backup") to "primary"))
            val report = import(f, mappings)
            assertEquals(2L, report.copiedProperties)
            assertEquals(2L, report.copiedBlobs)
            f.withRuntime { store -> store.transactional(readonly = true) {
                val row = TypedMappedRecord.all().toList().single()
                assertEquals("two", row.first)
                assertEquals("one", row.second)
                assertContentEquals(byteArrayOf(3, 4), row.primary!!.readBytes())
                assertContentEquals(byteArrayOf(1, 2), row.backup!!.readBytes())
            } }
        }
    }

    @Test fun `one source name can map scalar and payload apart without scalar resurrection`() =
        withImportModel(TypedMappedRecord) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("TypedMappedRecord").apply {
                    setProperty("text", "older scalar")
                    setBlobString("text", "payload wins")
                } }
                val mappings = TypedMigrationMappings(mapOf(
                    MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.PROPERTY, "text") to "first",
                    MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.BLOB, "text") to "otherText"))
                import(f, mappings)
                f.withRuntime { store -> store.transactional(readonly = true) {
                    val item = TypedMappedRecord.all().toList().single()
                    assertEquals("older scalar", item.first)
                    assertEquals("payload wins", item.otherText)
                    assertEquals(null, item.text)
                } }
            }
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("TypedMappedRecord").apply {
                    setProperty("text", "must not return")
                    setBlobString("text", "payload wins")
                } }
                import(f, TypedMigrationMappings())
                f.withRuntime { store -> store.transactional(readonly = true) {
                    val item = TypedMappedRecord.all().toList().single()
                    assertEquals(null, item.first)
                    assertEquals("payload wins", item.text)
                } }
            }
        }

    @Test fun `explicit invalid destinations are not obsolete data even with checks disabled`() =
        withImportModel(ImportedItem) {
            val rules = listOf(
                TypedMigrationMappings(mapOf(field(MigrationFieldKind.PROPERTY, "oldTitle") to "notDeclared")),
                TypedMigrationMappings(mapOf(field(MigrationFieldKind.PROPERTY, "oldTitle") to "binary")),
                TypedMigrationMappings(mapOf(field(MigrationFieldKind.PROPERTY, "oldTitle") to "localEntityId")),
                TypedMigrationMappings(mapOf(field(MigrationFieldKind.PROPERTY, "oldTitle") to "title"),
                    mapOf(MigrationStringKey("Item", "oldTitle", "secret") to "invalid\uD800")))
            for (mapping in rules) ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("oldTitle", "secret") }
                f.closeSource()
                val advisory = runCatching { preflightXodus(f.source, mapping,
                    XodusImportOptions(skipObsoleteData = true)) }
                assertTrue(advisory.isFailure || advisory.getOrThrow().blockers.isNotEmpty())
                assertFalse(Files.exists(f.targetPath))
                assertFails { importXodus(f.source, f.target, mapping, options = XodusImportOptions(
                    skipObsoleteData = true, validateDataAfterMigration = false, validateBlobs = false,
                    autoIndexSimpleProperties = false)) }
                f.assertSourceRemains()
            }
        }

    @Test fun `explicit collision and typo reject at copy after earlier committed batch`() =
        withImportModel(ImportedItem) {
            for (badField in listOf("title", "typo")) ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Item").setProperty("title", "first")
                    tx.newEntity("Item").apply {
                        setProperty("title", "second")
                        setProperty("oldTitle", "late")
                    }
                }
                val mapping = TypedMigrationMappings(mapOf(field(MigrationFieldKind.PROPERTY, "oldTitle") to badField))
                val failure = assertFailsWith<FreshImportFailed> { import(f, mapping, XodusImportOptions(
                    entitiesPerTransaction = 1, skipObsoleteData = true,
                    validateDataAfterMigration = false, validateBlobs = false, autoIndexSimpleProperties = false)) }
                assertEquals(1L, failure.rowsCommitted)
                assertEquals(1L, failure.vertexBatches)
                assertFalse(failure.baselineCommitted)
                assertTrue(Files.exists(f.targetPath))
                assertFails { f.withRuntime { } }
                f.assertSourceRemains()
            }
        }

    @Test fun `two applied scalar aliases cannot claim one declared slot`() =
        withImportModel(TypedMappedRecord) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("TypedMappedRecord").apply {
                    setProperty("oldFirst", "first source")
                    setProperty("oldSecond", "second source")
                } }
                val mapping = TypedMigrationMappings(mapOf(
                    MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.PROPERTY, "oldFirst") to "first",
                    MigrationFieldKey("TypedMappedRecord", MigrationFieldKind.PROPERTY, "oldSecond") to "first"))
                f.closeSource()
                val advisory = preflightXodus(f.source, mapping, XodusImportOptions(skipObsoleteData = true))
                assertTrue(advisory.blockers.any { it.storedName == "first" }, advisory.blockers.toString())
                assertFalse(Files.exists(f.targetPath))
                val failure = assertFailsWith<FreshImportFailed> {
                    importXodus(f.source, f.target, mapping, options = XodusImportOptions(
                        skipObsoleteData = true, validateDataAfterMigration = false,
                        validateBlobs = false, autoIndexSimpleProperties = false))
                }
                assertFalse(failure.baselineCommitted)
                assertTrue(Files.exists(f.targetPath))
                f.assertSourceRemains()
            }
        }

    @Test fun `two link names cannot collapse even when their target is identical`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx ->
                val row = tx.newEntity("Item")
                val next = tx.newEntity("Item")
                row.addLink("oldNext", next)
                row.addLink("next", next)
            }
            f.closeSource()
            val mapping = TypedMigrationMappings(mapOf(field(MigrationFieldKind.LINK, "oldNext") to "next"))
            val options = XodusImportOptions(skipObsoleteData = true, validateDataAfterMigration = false,
                autoIndexSimpleProperties = false)
            assertTrue(preflightXodus(f.source, mapping, options).blockers.any { it.storedName == "next" })
            assertFalse(Files.exists(f.targetPath))
            val failure = assertFailsWith<FreshImportFailed> { import(f, mapping, options) }
            assertEquals("links", failure.phase)
            assertEquals(2L, failure.rowsCommitted)
            assertFalse(failure.baselineCommitted)
        }
    }

    @Test fun `an applied value rule cannot disappear behind a same-name payload`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx -> tx.newEntity("Item").apply {
                setProperty("text", "kept")
                setBlobString("text", "payload")
            } }
            val rules = TypedMigrationMappings(strings = mapOf(MigrationStringKey("Item", "text", "kept") to "kept"))
            val failure = assertFailsWith<FreshImportFailed> { import(f, rules) }
            assertEquals(0L, failure.rowsCommitted)
            assertFalse(failure.baselineCommitted)
        }
    }

    @Test fun `replacement producing duplicate unique keys cannot publish a baseline`() = withImportModel(ImportedUnique) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx ->
                tx.newEntity("UniqueItem").setProperty("key", "legacy")
                tx.newEntity("UniqueItem").setProperty("key", "existing")
            }
            val rules = TypedMigrationMappings(strings = mapOf(
                MigrationStringKey("UniqueItem", "key", "legacy") to "existing"))
            val failure = assertFailsWith<FreshImportFailed> { import(f, rules) }
            assertEquals("application indexes", failure.phase)
            assertEquals(2L, failure.rowsCommitted)
            assertFalse(failure.baselineCommitted)
        }
    }

    @Test fun `optional typed preflight blocks the same late collision before target creation`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx -> tx.newEntity("Item").apply {
                    setProperty("title", "kept")
                    setProperty("oldTitle", "colliding")
                } }
                val mapping = TypedMigrationMappings(mapOf(field(MigrationFieldKind.PROPERTY, "oldTitle") to "title"))
                f.closeSource()
                val advisory = preflightXodus(f.source, mapping)
                assertTrue(advisory.blockers.any { it.storedName == "title" }, advisory.blockers.toString())
                assertFalse(Files.exists(f.targetPath))
                val rejected = assertFailsWith<ImportPreflightRejected> {
                    importXodus(f.source, f.target, mapping, options = XodusImportOptions(
                        preflight = true, validateDataAfterMigration = false, validateBlobs = false))
                }
                assertTrue(rejected.report.blockers.any { it.storedName == "title" })
                assertFalse(Files.exists(f.targetPath))
                f.assertSourceRemains()
            }
        }
}

internal class TypedMappedRecord(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<TypedMappedRecord>("TypedMappedRecord")
    var first by xdStringProp(indexed = false)
    var second by xdStringProp(indexed = false)
    var primary by xdBlobProp()
    var backup by xdBlobProp()
    var text by xdBlobStringProp()
    var otherText by xdBlobStringProp()
}
