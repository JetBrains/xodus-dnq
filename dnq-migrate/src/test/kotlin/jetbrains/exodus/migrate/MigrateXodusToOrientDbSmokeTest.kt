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

import kotlinx.dnq.migration.DiskStartupMode
import kotlinx.dnq.migration.ImportCheckStatus
import kotlinx.dnq.migration.MigrationScript
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.shaded.exodus.bindings.ComparableSet
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrateXodusToOrientDbSmokeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `shaded Xodus rows links payloads and sets survive DISK import and cold reopen`() =
        withImportModel(ImportedItem, ImportedExtra) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    val first = tx.newEntity("Item")
                    val second = tx.newEntity("Item")
                    first.setProperty("title", "original")
                    first.setProperty("count", 42)
                    first.setProperty("enabled", false)
                    first.setProperty("tags", ComparableSet(setOf("red", "blue")))
                    first.setBlobString("text", "a\u0000Ω and some more text")
                    first.setBlob("binary", byteArrayOf(0, 1, -1, 42).inputStream())
                    first.addLink("next", second)
                    second.setProperty("title", "destination")
                }
                val report = f.import(XodusImportOptions(entitiesPerTransaction = 1, autoIndexSimpleProperties = false))
                assertEquals(2L, report.rows)
                assertEquals(1L, report.edges)
                assertEquals(2L, report.vertexBatches)
                assertEquals(ImportCheckStatus.PASSED, report.comparison)
                assertTrue(report.baselineCommitted)
                f.assertSourceRemains()
                f.withRuntime { store ->
                    StaticStoreContainer.dbProvider!!.withSession { session ->
                        session.beginReadOnly()
                        try {
                            val item = session.schema.getClass("Item")!!
                            assertTrue(item.getProperty(YTDBVertexEntity.blobSizeProperty("binary")) != null)
                            assertTrue(item.getProperty(YTDBVertexEntity.blobSizeProperty("text")) != null)
                            assertTrue(item.getProperty(YTDBVertexEntity.blobHashProperty("text")) != null)
                            assertTrue(item.getProperty("out_Item__next_link") != null)
                            assertFalse(item.getProperty("out_Item__next_link")!!.isMandatory)
                            val id = session.query("select @rid as rid from Item where title = 'original'").use {
                                it.next().getProperty<RID>("rid")!!
                            }
                            val row = session.activeTransaction.loadVertex(id) as EntityImpl
                            val bytes = session.storage.readRecord(row.identity as RecordIdInternal,
                                session.activeTransaction.atomicOperation).toRawBuffer().buffer()
                            val names = session.serializer.getFieldNames(session, row, bytes).toSet()
                            val expected = setOf("localEntityId", "title", "count", "enabled", "tags",
                                "binary", "text", YTDBVertexEntity.blobSizeProperty("binary"),
                                YTDBVertexEntity.blobSizeProperty("text"),
                                YTDBVertexEntity.blobHashProperty("text"), "out_Item__next_link")
                            assertTrue(names.containsAll(expected), "Physical row lacks declared fields: ${expected - names}")
                            val raw = bytes.toString(Charsets.ISO_8859_1)
                            for (name in expected - "text") {
                                assertFalse(name in raw, "Physical row contains literal field key $name")
                            }
                        } finally { session.activeTransaction.rollback() }
                    }
                    store.transactional(readonly = true) {
                        val rows = ImportedItem.all().toList()
                        assertEquals(2, rows.size)
                        val first = rows.single { it.title == "original" }
                        assertEquals(42, first.count)
                        assertEquals(false, first.enabled)
                        assertEquals(setOf("red", "blue"), first.tags.toSet())
                        assertTrue(first.binary!!.readBytes().contentEquals(byteArrayOf(0, 1, -1, 42)))
                        assertEquals("a\u0000Ω and some more text", first.text)
                        assertEquals("destination", first.next?.title)
                        assertEquals(first, ImportedItem.filter { it.title eq "original" }.toList().single())
                    }
                }
                f.withRuntime { store ->
                    store.transactional { ImportedItem.all().toList().single { it.title == "original" }.text = "updated" }
                    store.transactional(readonly = true) {
                        assertEquals("updated", ImportedItem.all().toList().single { it.title == "original" }.text)
                    }
                    StaticStoreContainer.dbProvider!!.withSession { session ->
                        val tx = session.begin()
                        val control = tx.newVertex("V")
                        control.setProperty("controlLiteralKey", "unrelated value")
                        tx.commit()
                        session.beginReadOnly()
                        try {
                            val row = session.activeTransaction.loadVertex(control.identity) as EntityImpl
                            val bytes = session.storage.readRecord(row.identity as RecordIdInternal,
                                session.activeTransaction.atomicOperation).toRawBuffer().buffer()
                            assertTrue("controlLiteralKey" in bytes.toString(Charsets.ISO_8859_1),
                                "Unbound control must contain its literal key in the pinned encoder")
                        } finally { session.activeTransaction.rollback() }
                    }
                }
            }
        }

    @Test fun `empty source entity is retained with exact ID and no inferred properties`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    tx.newEntity("Item")
                    tx.newEntity("Item").setProperty("title", "populated")
                }
                val report = f.import(XodusImportOptions(entitiesPerTransaction = 1,
                    validateDataAfterMigration = false, autoIndexSimpleProperties = false))
                assertEquals(2L, report.rows)
                assertEquals(2L, report.vertexBatches)
                assertEquals(ImportCheckStatus.SKIPPED, report.comparison)
                f.withRuntime { store -> store.transactional(readonly = true) {
                    val rows = ImportedItem.all().toList()
                    assertEquals(2, rows.size)
                    assertEquals(setOf(0L, 1L), rows.map { it.entity.id.localId }.toSet())
                    assertEquals(null, rows.single { it.entity.id.localId == 0L }.title)
                    assertEquals("populated", rows.single { it.entity.id.localId == 1L }.title)
                } }
            }
        }

    @Test fun `baseline records supplied scripts without running them and later script runs once`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("title", "before") }
                val baseline = MigrationScript("historical") { error("Historical script must not execute during import") }
                assertTrue(f.import(scripts = listOf(baseline)).baselineCommitted)
                f.withRuntime(listOf(baseline)) { store ->
                    store.transactional(readonly = true) {
                        assertEquals("before", ImportedItem.all().toList().single().title)
                    }
                }
                val upgrade = MigrationScript("later") {
                    query("Item").single().setString("title", "after")
                }
                repeat(2) {
                    f.withRuntime(listOf(baseline, upgrade)) { store ->
                        store.transactional(readonly = true) {
                            assertEquals("after", ImportedItem.all().toList().single().title)
                        }
                    }
                }
            }
        }

    @Test fun `import builds populated BY VALUE and endpoint backings and enforces the mixed key after reopen`() =
        withImportModel(ImportedIndexedLink, ImportedIndexedPeer) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { tx ->
                    repeat(2) {
                        val peer = tx.newEntity("IndexedPeer")
                        tx.newEntity("IndexedLink").apply {
                            setProperty("label", "shared")
                            addLink("target", peer)
                        }
                    }
                }
                val report = f.import(XodusImportOptions(entitiesPerTransaction = 1, autoIndexSimpleProperties = false))
                assertEquals(2L, report.edges)
                f.withRuntime { store ->
                    StaticStoreContainer.dbProvider!!.withSession { session ->
                        session.beginReadOnly()
                        try {
                            fun records(type: String) = session.query("select from $type order by localEntityId").use {
                                it.vertexStream().map { row -> row.identity }.toList()
                            }
                            val label = "IndexedLink__target_link"
                            val field = "out_$label"
                            val indexes = session.sharedContext.indexManager.getIndexes(session)
                            val mixed = indexes.single {
                                val definition = it.definition
                                definition?.className == "IndexedLink" && definition.properties == listOf("label", field)
                            }
                            val endpoints = indexes.single {
                                val definition = it.definition
                                definition?.className == label && definition.properties == listOf("in", "out")
                            }
                            assertEquals(listOf("label collate ci", "$field by value"), mixed.definition.fieldsToIndex)
                            assertTrue(mixed.isUnique && endpoints.isUnique)
                            val rows = records("IndexedLink")
                            val peers = records("IndexedPeer")
                            assertEquals(2, rows.size)
                            assertEquals(2, peers.size)
                            for ((row, peer) in rows.zip(peers)) {
                                mixed.getRids(session, CompositeKey("shared", peer)).use {
                                    assertEquals(listOf(row), it.toList(), "A BY VALUE hit owns the source vertex, not the edge")
                                }
                                val edgeRid = endpoints.getRids(session, CompositeKey(peer, row)).use { it.toList().single() }
                                assertEquals(label, session.activeTransaction.loadEdge(edgeRid).schemaClassName)
                            }
                        } finally { session.activeTransaction.rollback() }
                    }
                    val failure = assertFails {
                        store.transactional {
                            val peer = ImportedIndexedPeer.all().toList().first()
                            ImportedIndexedLink.new { label = "shared"; target = peer }
                        }
                    }
                    assertTrue(generateSequence(failure) { it.cause }.any {
                        it.message.orEmpty().contains("unique", ignoreCase = true) ||
                            it.message.orEmpty().contains("duplicate", ignoreCase = true)
                    }, failure.toString())
                }
                f.withRuntime { store ->
                    store.transactional(readonly = true) {
                        val rows = ImportedIndexedLink.all().toList()
                        assertEquals(mapOf(0L to 0L, 1L to 1L), rows.associate {
                            it.entity.id.localId to it.target.entity.id.localId
                        })
                    }
                }
            }
        }

    @Test fun `failed late copy cannot publish history or open as initialized`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { tx ->
                tx.newEntity("Item").setProperty("title", "committed first")
                tx.newEntity("Item").setProperty("unknown", "never declare from Xodus")
            }
            assertFails {
                f.import(XodusImportOptions(entitiesPerTransaction = 1, autoIndexSimpleProperties = false))
            }
            f.assertSourceRemains()
            assertTrue(java.nio.file.Files.exists(f.targetPath), "Earlier committed batches must remain for diagnosis")
            var services = false
            assertFails { f.withRuntime { services = true } }
            assertFalse(services)
            assertFails {
                StaticStoreContainer.withMigratedDiskStore(f.targetDirectory, f.databaseName, "admin", "password",
                    DiskStartupMode.CREATE_ONLY, ApplicationImportFixture.assurances) { services = true }
            }
            assertFalse(services)
        }
    }
}

internal class ImportedIndexedLink(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedIndexedLink>("IndexedLink") {
        override val compositeIndices = listOf(listOf(ImportedIndexedLink::label, ImportedIndexedLink::target))
    }
    var label by xdRequiredStringProp(indexed = false)
    var target: ImportedIndexedPeer by xdLink1(ImportedIndexedPeer)
}

internal class ImportedIndexedPeer(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedIndexedPeer>("IndexedPeer")
}
