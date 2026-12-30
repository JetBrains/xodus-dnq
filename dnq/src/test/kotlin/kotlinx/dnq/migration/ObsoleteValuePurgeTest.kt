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
import jetbrains.exodus.query.metadata.withTx
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObsoleteValuePurgeTest : SchemaEvolutionTestBase() {
    private val purge = MigrationCleanupPolicy(purgeObsoleteData = true, isClientProperty = { owner, name ->
        owner == "PurgeRoot" && (name == "tenant" || name == "tenantRaw" || name == "_optional_blob_size")
    })

    @Test
    fun removesDeclaredAndUndeclaredValuesButPreservesInheritedModelAndClientFields() = isolated {
        install(RootV1, LeafV1)
        start(CREATE_ONLY) { store ->
            store.transactional {
                RootV1.new { name = "parent"; retired = "root legacy"; optional = "old"; rating = "low" }
                LeafV1.new { name = "child"; retired = "child legacy"; optional = "old" }
            }
        }
        disk { session -> session.withTx {
            session.schema.getClass("PurgeRoot").createProperty("tenant", PropertyType.STRING)
            session.activeTransaction.query("select from PurgeRoot").use { result ->
                result.vertexStream().forEach { vertex ->
                    (vertex as EntityImpl).apply {
                        setProperty("tenant", "client-$schemaClassName")
                        setProperty("tenantRaw", "raw-$schemaClassName")
                        setProperty("_optional_blob_size", 45L)
                        setProperty("undeclared", 81)
                        newEmbeddedSet<Int>("legacySet", PropertyType.INTEGER).addAll(listOf(3, 5))
                    }
                }
            }
        } }
        install(RootV2, LeafV2)
        start(MIGRATE_EXISTING, cleanup = purge) { store ->
            store.transactional(readonly = true) {
                assertEquals(setOf("parent", "child"), RootV2.all().toList().map { it.name }.toSet())
            }
        }
        readDisk { session ->
            val cls = session.schema.getClass("PurgeRoot")
            assertNull(cls.getProperty("retired"))
            assertNull(cls.getProperty("optional"))
            session.activeTransaction.query("select from PurgeRoot").use { result ->
                val rows = result.vertexStream().map { it as EntityImpl }.toList()
                assertEquals(2, rows.size)
                for (row in rows) {
                    val occupied = row.rawEntries.filter { it.value.exists() }.map { it.key }.toSet()
                    assertTrue("name" in occupied && "tenant" in occupied && "tenantRaw" in occupied &&
                        "localEntityId" in occupied)
                    assertFalse(occupied.any { it in setOf("retired", "optional", "undeclared", "legacySet", "_rating") })
                    assertEquals("client-${row.schemaClassName}", row.getProperty<String>("tenant"))
                    assertEquals("raw-${row.schemaClassName}", row.getProperty<String>("tenantRaw"))
                    assertEquals(45L, row.getProperty<Long>("_optional_blob_size"))
                }
            }
        }
        // OPEN_EXISTING never starts a second purge, including for newly written raw fields.
        disk { session -> session.withTx {
            session.activeTransaction.query("select from PurgeLeaf").use { result ->
                (result.vertexStream().findFirst().orElseThrow() as EntityImpl).setProperty("afterMigration", "keep")
            }
        } }
        assertTrue(rejectStart(OPEN_EXISTING, cleanup = purge).message.orEmpty().contains("MIGRATE_EXISTING"))
        start(OPEN_EXISTING, cleanup = MigrationCleanupPolicy(isClientProperty = purge.isClientProperty)) {}
        readDisk { session ->
            session.activeTransaction.query("select from PurgeLeaf").use { result ->
                val child = result.vertexStream().findFirst().orElseThrow() as EntityImpl
                assertEquals("keep", child.getProperty<String>("afterMigration"))
            }
        }
    }

    @Test
    fun refusesToDeleteATypeWithClientOwnedRawValues() = isolated {
        install(RootV1, Doomed)
        start(CREATE_ONLY) { store ->
            store.transactional {
                RootV1.new { name = "survivor"; retired = "old" }
                Doomed.new { name = "owned" }
            }
        }
        disk { session -> session.withTx {
            session.activeTransaction.query("select from PurgeDoomed").use { result ->
                (result.vertexStream().findFirst().orElseThrow() as EntityImpl)
                    .setProperty("tenantRaw", "must survive failure")
            }
        } }
        install(RootV2)
        val policy = MigrationCleanupPolicy(purgeObsoleteData = true, isClientProperty = { owner, name ->
            owner == "PurgeDoomed" && name == "tenantRaw"
        })
        val failure = rejectStart(MIGRATE_EXISTING, cleanup = policy)
        assertTrue(failure.message.orEmpty().contains("PurgeDoomed.tenantRaw"), "$failure")
        readDisk { session ->
            session.activeTransaction.query("select from PurgeDoomed").use { result ->
                val row = result.vertexStream().findFirst().orElseThrow() as EntityImpl
                assertEquals("must survive failure", row.getProperty<String>("tenantRaw"))
            }
        }
    }

    @Test
    fun livePayloadOnAnEarlierRowProtectsTheLaterRetiredReference() = isolated {
        install(BlobV1)
        start(CREATE_ONLY) { store ->
            store.transactional {
                BlobV1.new { name = "live"; liveBlob = "shared".byteInputStream() }
                BlobV1.new { name = "obsolete" }
            }
        }
        disk { db -> db.withTx {
            val rows = db.activeTransaction.query("select from PurgeBlob").use { result ->
                result.vertexStream().iterator().asSequence().map { it as EntityImpl }.associateBy { it.getProperty<String>("name") }
            }
            val shared = assertNotNull(rows.getValue("live").getPropertyInternal<RID>("liveBlob", false))
            rows.getValue("obsolete").apply {
                setProperty("retiredPayload", shared)
                setProperty("_retiredPayload_blob_size", 6L)
            }
        } }
        install(BlobV2)
        start(MIGRATE_EXISTING, cleanup = purge) { }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val row = BlobV2.all().toList().single { it.name == "live" }
                assertEquals("shared", row.liveBlob?.use { it.readBytes().decodeToString() })
            }
        }
    }

    @Test
    fun removesOnlyExclusiveBlobRecordsAndKeepsSharedLiveBlobReference() = isolated {
        install(BlobV1)
        start(CREATE_ONLY) { store -> store.transactional { BlobV1.new { name = "blob row" } } }
        disk { session -> session.withTx {
            val row = session.activeTransaction.query("select from PurgeBlob").use {
                it.vertexStream().findFirst().orElseThrow() as EntityImpl
            }
            val old = session.newBlob(byteArrayOf(11, 12, 13))
            val reused = session.newBlob(byteArrayOf(21, 22, 23))
            row.setProperty("obsoletePayload", old)
            row.setProperty("_obsoletePayload_blob_size", 3L)
            row.setProperty("obsoleteShared", reused)
            row.setProperty("_obsoleteShared_blob_size", 3L)
            row.setProperty("liveBlob", reused)
            row.setProperty("_liveBlob_blob_size", 3L)
        } }
        val (exclusive, shared) = readDisk { session ->
            session.activeTransaction.query("select from PurgeBlob").use { result ->
                val row = result.vertexStream().findFirst().orElseThrow() as EntityImpl
                assertNotNull(row.getPropertyInternal<RID>("obsoletePayload", false)) to
                    assertNotNull(row.getPropertyInternal<RID>("liveBlob", false))
            }
        }
        install(BlobV2)
        start(MIGRATE_EXISTING, cleanup = purge) { store ->
            store.transactional(readonly = true) {
                assertNotNull(BlobV2.all().toList().single().liveBlob)
            }
        }
        readDisk { session ->
            session.activeTransaction.query("select from PurgeBlob").use { result ->
                val row = result.vertexStream().findFirst().orElseThrow() as EntityImpl
                val occupied = row.rawEntries.filter { it.value.exists() }.map { it.key }.toSet()
                assertFalse(occupied.any { it.startsWith("obsolete") || it.startsWith("_obsolete") })
                assertTrue("liveBlob" in occupied && "_liveBlob_blob_size" in occupied)
                assertEquals(shared, row.getPropertyInternal<RID>("liveBlob", false))
            }
            assertFalse(session.exists(exclusive))
            assertEquals(listOf<Byte>(21, 22, 23), session.loadBlob(shared).toStream().toList())
        }
    }

    open class RootV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RootV1>("PurgeRoot")
        var name by xdRequiredStringProp(indexed = false)
        var retired by xdRequiredStringProp(indexed = false)
        var optional by xdStringProp(indexed = false)
        var rating by xdStringProp(dbName = "_rating", indexed = false)
    }

    class LeafV1(entity: Entity) : RootV1(entity) {
        companion object : XdNaturalEntityType<LeafV1>("PurgeLeaf")
    }

    open class RootV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RootV2>("PurgeRoot")
        var name by xdRequiredStringProp(indexed = false)
    }

    class LeafV2(entity: Entity) : RootV2(entity) {
        companion object : XdNaturalEntityType<LeafV2>("PurgeLeaf")
    }

    class Doomed(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Doomed>("PurgeDoomed")
        var name by xdRequiredStringProp(indexed = false)
    }

    class BlobV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BlobV1>("PurgeBlob")
        var name by xdRequiredStringProp(indexed = false)
        var liveBlob by xdBlobProp()
    }

    class BlobV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BlobV2>("PurgeBlob")
        var name by xdRequiredStringProp(indexed = false)
        var liveBlob by xdBlobProp()
    }
}
