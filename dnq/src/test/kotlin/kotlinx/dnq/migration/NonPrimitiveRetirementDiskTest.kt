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

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.contains
import kotlinx.dnq.query.query
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdSetProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NonPrimitiveRetirementDiskTest : SchemaEvolutionTestBase() {
    class DocumentV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DocumentV1>("PayloadDocument")
        var name by xdStringProp(indexed = false)
        var retiredTags by xdSetProp<DocumentV1, String>()
        var liveTags by xdSetProp<DocumentV1, String>()
        var retiredText by xdBlobStringProp()
        var liveText by xdBlobStringProp()
        var retiredBlob by xdBlobProp()
        var liveBlob by xdBlobProp()
    }

    class DocumentV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DocumentV2>("PayloadDocument")
        var name by xdStringProp(indexed = false)
        var liveTags by xdSetProp<DocumentV2, String>()
        var liveText by xdBlobStringProp()
        var liveBlob by xdBlobProp()
    }

    @Test
    fun retiresOnlyRemovedCollectionsAndBlobsThenPurgesTheirStoredValues() = isolated {
        install(DocumentV1)
        start(CREATE_ONLY) { store ->
            store.transactional {
                DocumentV1.new {
                    name = "first"
                    retiredTags = setOf("red", "old")
                    liveTags = setOf("green", "keep")
                    retiredText = "obsolete text"
                    liveText = "preserved text"
                    retiredBlob = "obsolete bytes".byteInputStream()
                    liveBlob = "preserved bytes".byteInputStream()
                }
            }
        }
        val blobRids = readDisk { session ->
            val cls = session.schema.getClass("PayloadDocument")
            assertEquals(PropertyType.EMBEDDEDSET, cls.getProperty("retiredTags").type)
            assertEquals(PropertyType.STRING, cls.getProperty("retiredTags").linkedType)
            assertEquals(PropertyType.LINK, cls.getProperty("retiredText").type)
            assertEquals(PropertyType.LINK, cls.getProperty("retiredBlob").type)
            val fields = session.rowFields()
            listOf("retiredText", "retiredBlob", "liveText", "liveBlob")
                .associateWith { fields.getValue(it) as RID }
        }

        install(DocumentV2)
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) { DocumentV2.all().toList().single().assertPreserved() }
        }
        readDisk { session ->
            val cls = session.schema.getClass("PayloadDocument")
            for (name in listOf("retiredTags", "retiredText", "retiredBlob")) {
                assertNull(cls.getProperty(name), name)
            }
            for (name in listOf("liveTags", "liveText", "liveBlob")) {
                assertNotNull(cls.getProperty(name), name)
            }
            assertEquals(setOf("retiredTags", "retiredText", "retiredBlob"),
                session.rowFields().keys.intersect(setOf("retiredTags", "retiredText", "retiredBlob")))
            assertEquals("obsolete bytes", session.loadBlob(blobRids.getValue("retiredBlob")).toStream().decodeToString())
            assertTrue(session.loadBlob(blobRids.getValue("retiredText")).toStream().isNotEmpty())
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { DocumentV2.all().toList().single().assertPreserved() }
        }

        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy(purgeObsoleteData = true)) { store ->
            store.transactional(readonly = true) { DocumentV2.all().toList().single().assertPreserved() }
        }
        readDisk { session ->
            val fields = session.rowFields()
            assertTrue(fields.keys.containsAll(listOf("name", "liveTags", "liveText", "liveBlob")))
            for (retired in listOf("retiredTags", "retiredText", "retiredBlob")) assertFalse(retired in fields, retired)
            for (name in listOf("retiredText", "retiredBlob")) {
                assertFalse(session.exists(blobRids.getValue(name)), name)
            }
            assertTrue(session.loadBlob(blobRids.getValue("liveText")).toStream().isNotEmpty())
            assertEquals("preserved bytes", session.loadBlob(blobRids.getValue("liveBlob")).toStream().decodeToString())
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { DocumentV2.all().toList().single().assertPreserved() }
        }
    }

    @Test
    fun scalarNullCannotEraseRetainedSetsOrPayloadsAfterDeclarationCleanup() = isolated {
        install(DocumentV1)
        start(CREATE_ONLY) { store -> store.transactional {
            DocumentV1.new {
                name = "original"
                retiredTags = setOf("blue", "green")
                retiredText = "retained text"
                retiredBlob = "retained bytes".byteInputStream()
            }
        } }
        install(DocumentV2)
        start(MIGRATE_EXISTING) {}
        val retired = listOf("retiredTags", "retiredText", "retiredBlob")
        for (field in retired) {
            val clear = MigrationScript("wrong-clear-$field") {
                val row = query("PayloadDocument").single()
                assertTrue(row.has(field))
                row.setString("name", "partial")
                row.setString(field, null)
            }
            val failure = rejectStart(MIGRATE_EXISTING, listOf(clear))
            assertTrue("PayloadDocument.$field" in failure.message.orEmpty(), "$failure")
            readDisk { db ->
                assertNull(db.schema.getClass("PayloadDocument").getProperty(field))
                assertEquals(listOf(clear.id), ScalarMigrationScripts(listOf(clear)).pendingIds(db))
            }
        }
        install(DocumentV1)
        start(MIGRATE_EXISTING) { store -> store.transactional(readonly = true) {
            val row = DocumentV1.all().toList().single()
            assertEquals("original", row.name)
            assertEquals(setOf("blue", "green"), row.retiredTags)
            assertEquals("retained text", row.retiredText)
            assertEquals("retained bytes", row.retiredBlob?.use { it.readBytes().decodeToString() })
        } }
    }

    private fun DocumentV2.assertPreserved() {
        assertEquals("first", name)
        assertEquals(setOf("green", "keep"), liveTags)
        assertEquals("preserved text", liveText)
        assertEquals("preserved bytes", liveBlob?.use { it.readBytes().decodeToString() })
        assertEquals(listOf(this), DocumentV2.query(DocumentV2::liveTags contains "green").toList())
    }

    private fun com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.rowFields(): Map<String, Any?> =
        activeTransaction.query("select from PayloadDocument").use { result ->
            val row = result.entityStream().iterator().asSequence().single() as EntityImpl
            row.rawEntries.filter { it.value.exists() }.associate { it.key to it.value.value }
        }
}
