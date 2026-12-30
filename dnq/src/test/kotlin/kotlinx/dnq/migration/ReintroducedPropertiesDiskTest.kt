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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdSetProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReintroducedPropertiesDiskTest : SchemaEvolutionTestBase() {
    class FullDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<FullDocument>("ReturningDocument")
        var name by xdStringProp(indexed = false)
        var alias by xdStringProp(dbName = "storedAlias", indexed = false)
        var tags by xdSetProp<FullDocument, String>()
        var obsoleteTags by xdSetProp<FullDocument, String>()
        var text by xdBlobStringProp()
        var blob by xdBlobProp()
    }

    class BareDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareDocument>("ReturningDocument")
        var name by xdStringProp(indexed = false)
    }

    class RestoredDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RestoredDocument>("ReturningDocument")
        var name by xdStringProp(indexed = false)
        var alias by xdStringProp(dbName = "storedAlias", indexed = false)
        var tags by xdSetProp<RestoredDocument, String>()
        var text by xdBlobStringProp()
        var blob by xdBlobProp()
    }

    @Test
    fun reintroducesRetainedValuesAndAllowsUpdatesAfterColdReopen() = isolated {
        install(FullDocument)
        start(CREATE_ONLY) { store ->
            store.transactional {
                FullDocument.new {
                    name = "first"
                    alias = "old alias"
                    tags = setOf("red", "blue")
                    obsoleteTags = setOf("never-return")
                    text = "old text"
                    blob = "old bytes".byteInputStream()
                }
            }
        }

        install(BareDocument)
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals("first", BareDocument.all().toList().single().name)
            }
        }
        readDisk { session ->
            val cls = session.schema.getClass("ReturningDocument")
            for (field in listOf("storedAlias", "tags", "obsoleteTags", "text", "blob")) {
                assertNull(cls.getProperty(field), field)
            }
            assertTrue("obsoleteTags" in session.rowFields(), "The excluded set was purged rather than retained")
        }

        install(RestoredDocument)
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) {
                RestoredDocument.all().toList().single().assertValues("old alias", setOf("red", "blue"), "old text", "old bytes")
            }
        }
        readDisk { session ->
            val cls = session.schema.getClass("ReturningDocument")
            assertEquals(PropertyType.STRING, assertNotNull(cls.getProperty("storedAlias")).type)
            assertEquals(PropertyType.EMBEDDEDSET, assertNotNull(cls.getProperty("tags")).type)
            assertEquals(PropertyType.STRING, cls.getProperty("tags").linkedType)
            for (field in listOf("text", "blob")) {
                assertEquals(PropertyType.LINK, assertNotNull(cls.getProperty(field)).type)
            }
            assertNull(cls.getProperty("obsoleteTags"))
            assertTrue("obsoleteTags" in session.rowFields(), "The retained obsolete set must not be reintroduced")
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val document = RestoredDocument.all().toList().single()
                document.assertValues("old alias", setOf("red", "blue"), "old text", "old bytes")
                document.alias = "new alias"
                document.tags = setOf("blue", "green")
                document.text = "new text"
                document.blob = "new bytes".byteInputStream()
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                RestoredDocument.all().toList().single().assertValues("new alias", setOf("blue", "green"), "new text", "new bytes")
            }
        }
    }

    private fun RestoredDocument.assertValues(alias: String, tags: Set<String>, text: String, blob: String) {
        assertEquals("first", name)
        assertEquals(alias, this.alias)
        assertEquals(tags, this.tags)
        assertEquals(this.tags, tags)
        assertEquals(tags.hashCode(), this.tags.hashCode())
        assertEquals(text, this.text)
        assertEquals(blob, this.blob?.use { it.readBytes().decodeToString() })
    }

    private fun com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.rowFields(): Set<String> =
        activeTransaction.query("select from ReturningDocument").use { result ->
            val row = result.entityStream().iterator().asSequence().single() as EntityImpl
            row.rawEntries.filter { it.value.exists() }.mapTo(mutableSetOf()) { it.key }
        }
}
