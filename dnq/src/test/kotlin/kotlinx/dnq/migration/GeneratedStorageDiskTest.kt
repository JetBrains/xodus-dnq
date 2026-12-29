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
import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdParent
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeneratedStorageDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun freshAndReopenedUseInheritedDeclaredFieldsAndAliasedRoles() = isolated {
        install(Folder, Record, Leaf)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val parent = Folder.new()
                Leaf.new {
                    parent.children.add(this)
                    binary = byteArrayOf(1, 2).inputStream()
                    text = "before"
                }
                assertEquals(parent, Leaf.all().toList().single().folder)
            }
        }
        readDisk { session ->
            val leaf = session.schema.getClass("GeneratedLeaf")
            val expected = mapOf(blobSizeProperty("bytes") to PropertyType.LONG,
                blobSizeProperty("body") to PropertyType.LONG, blobHashProperty("body") to PropertyType.INTEGER,
                PARENT_TO_CHILD_FIELD to PropertyType.STRING, CHILD_TO_PARENT_FIELD to PropertyType.STRING)
            for ((name, type) in expected) {
                val property = assertNotNull(leaf.getProperty(name))
                assertEquals("GeneratedRecord", property.ownerClass.name)
                assertEquals(type, property.type)
            }
            session.activeTransaction.query("select from GeneratedLeaf").use { result ->
                val row = result.vertexStream().findFirst().orElseThrow()
                assertEquals("storedChildren", row.getProperty<String>(PARENT_TO_CHILD_FIELD))
                assertEquals("storedOwner", row.getProperty<String>(CHILD_TO_PARENT_FIELD))
                assertEquals(2L, row.getProperty<Long>(blobSizeProperty("bytes")))
                assertEquals("before".hashCode(), row.getProperty<Int>(blobHashProperty("body")))
            }
        }
        // Earlier DNQ persisted the backing array, including unused zero padding, with the exact logical size.
        disk { session ->
            val tx = session.begin()
            try {
                tx.query("select from GeneratedLeaf").use { result ->
                    val row = result.vertexStream().findFirst().orElseThrow()
                    val encoded = assertNotNull(row.getProperty<RecordBytes>("body")).toStream()
                    assertEquals(encoded.size.toLong(), row.getProperty<Long>(blobSizeProperty("body")))
                    row.setProperty("body", session.newBlob(encoded.copyOf(encoded.size + 5)))
                }
                tx.commit()
            } finally {
                if (tx.isActive) tx.rollback()
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val leaf = Leaf.all().toList().single()
                assertContentEquals(byteArrayOf(1, 2), leaf.binary?.use { it.readBytes() })
                assertEquals("before", leaf.text)
                assertEquals(leaf, leaf.folder.children.toList().single())
                val old = leaf.folder
                leaf.folder = Folder.new()
                old.delete()
                leaf.binary = null
                leaf.text = "after"
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val leaf = Leaf.all().toList().single()
                assertNull(leaf.binary)
                assertEquals("after", leaf.text)
                assertEquals(leaf, leaf.folder.children.toList().single())
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional { Leaf.all().toList().single().folder.delete() }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertTrue(Leaf.all().toList().isEmpty()) }
        }
    }

    @Test
    fun evolvesPayloadsThenRetiresDeclarationsWithoutPurgingValues() = isolated {
        install(Plain)
        start(CREATE_ONLY) { it.transactional { Plain.new() } }
        install(Payload)
        start(MIGRATE_EXISTING) { store ->
            store.transactional {
                val row = Payload.all().toList().single()
                row.text = "old"
            }
        }
        install(Plain)
        start(MIGRATE_EXISTING) {}
        readDisk { session ->
            val cls = session.schema.getClass("GeneratedEvolution")
            for (name in listOf("text", blobSizeProperty("text"), blobHashProperty("text"))) {
                assertNull(cls.getProperty(name))
            }
            session.activeTransaction.query("select from GeneratedEvolution").use { result ->
                val row = result.vertexStream().findFirst().orElseThrow()
                assertEquals("old".hashCode(), row.getProperty<Int>(blobHashProperty("text")))
            }
        }
        start(OPEN_EXISTING) {}
    }

    @Test
    fun partialTextLayoutRefusesStartupWithoutRepair() = isolated {
        install(Payload)
        start(CREATE_ONLY) {}
        disk { session ->
            session.schema.getClass("GeneratedEvolution").dropProperty(blobHashProperty("text"))
        }
        assertTrue(rejectStart(MIGRATE_EXISTING).message.orEmpty().contains("Partial generated declarations"))
        readDisk { session -> assertNull(session.schema.getClass("GeneratedEvolution").getProperty(blobHashProperty("text"))) }
    }

    @Test
    fun wrongTypedRoleRefusesReopenWithoutChangingItsSibling() = isolated {
        install(Folder, Record, Leaf)
        start(CREATE_ONLY) {}
        disk { session ->
            val owner = session.schema.getClass("GeneratedRecord")
            owner.dropProperty(CHILD_TO_PARENT_FIELD)
            owner.createProperty(CHILD_TO_PARENT_FIELD, PropertyType.LONG)
        }
        assertTrue(rejectStart(MIGRATE_EXISTING).message.orEmpty().contains("Unexpected declared aggregation roles"))
        readDisk { session ->
            val child = session.schema.getClass("GeneratedLeaf")
            assertEquals(PropertyType.STRING, child.getProperty(PARENT_TO_CHILD_FIELD).type)
            assertEquals(PropertyType.LONG, child.getProperty(CHILD_TO_PARENT_FIELD).type)
        }
    }

    @Test
    fun occupiedDynamicHelpersRefusePopulatedLayoutConversion() = isolated {
        install(Payload)
        start(CREATE_ONLY) { store -> store.transactional { Payload.new { text = "legacy" } } }
        disk { session ->
            val cls = session.schema.getClass("GeneratedEvolution")
            cls.dropProperty(blobSizeProperty("text"))
            cls.dropProperty(blobHashProperty("text"))
        }
        assertTrue(rejectStart(MIGRATE_EXISTING).message.orEmpty().contains("over existing values"))
        readDisk { session -> assertNull(session.schema.getClass("GeneratedEvolution").getProperty(blobSizeProperty("text"))) }
    }

    @Test
    fun retainedBinaryAndTextCannotBeReinterpretedAsEachOther() = isolated {
        install(Binary)
        start(CREATE_ONLY) { store -> store.transactional {
            Binary.new { text = byteArrayOf(1, 2).inputStream() }
        } }
        install(Plain)
        start(MIGRATE_EXISTING) {}
        install(Payload)
        assertTrue("over existing values" in rejectStart(MIGRATE_EXISTING).message.orEmpty())
        install(Binary)
        start(MIGRATE_EXISTING) { store -> store.transactional {
            val row = Binary.all().toList().single()
            assertContentEquals(byteArrayOf(1, 2), row.text?.use { it.readBytes() })
            row.delete()
        } }

        install(Plain)
        start(MIGRATE_EXISTING) {}
        install(Payload)
        start(MIGRATE_EXISTING) { store -> store.transactional { Payload.new { text = "retained" } } }
        install(Plain)
        start(MIGRATE_EXISTING) {}
        install(Binary)
        assertTrue("over existing values" in rejectStart(MIGRATE_EXISTING).message.orEmpty())
        install(Payload)
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, field ->
            owner == "GeneratedEvolution" && field == blobSizeProperty("text")
        })
        assertTrue("over existing values" in rejectStart(MIGRATE_EXISTING, cleanup = policy).message.orEmpty())
        start(MIGRATE_EXISTING) { store -> store.transactional(readonly = true) {
            assertEquals("retained", Payload.all().toList().single().text)
        } }
    }

    class Binary(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Binary>("GeneratedEvolution")
        var text by xdBlobProp()
    }

    class Folder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Folder>("GeneratedFolder")
        val children by xdChildren0_N(Record::folder, dbPropertyName = "storedChildren")
    }
    open class Record(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Record>("GeneratedRecord")
        var folder: Folder by xdParent(Folder::children, dbPropertyName = "storedOwner")
        var binary by xdBlobProp(dbName = "bytes")
        var text by xdBlobStringProp(dbName = "body")
    }
    class Leaf(entity: Entity) : Record(entity) {
        companion object : XdNaturalEntityType<Leaf>("GeneratedLeaf")
    }
    class Plain(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Plain>("GeneratedEvolution")
    }
    class Payload(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Payload>("GeneratedEvolution")
        var text by xdBlobStringProp()
    }
}
