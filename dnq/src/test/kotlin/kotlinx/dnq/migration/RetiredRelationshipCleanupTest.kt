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
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetiredRelationshipCleanupTest : SchemaEvolutionTestBase() {
    @Test
    fun keepsPopulatedEdgesButRetiresBagsAndSurvivesColdOpen() = isolated {
        install(SourceV1, Destination)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val destination = Destination.new { name = "destination" }
                SourceV1.new { name = "linked"; single = destination; multiple.add(destination) }
            }
        }
        install(SourceV2, Destination)
        start(MIGRATE_EXISTING) { }
        readDisk { session ->
            for ((label, width) in listOf("Source__single_link" to "one", "Source__multiple_link" to "many")) {
                val edge = assertNotNull(session.schema.getClass(label))
                assertEquals(width, edge.getCustom(RETIRED_BAG))
                assertNull(session.schema.getClass("Source").getProperty("out_$label"))
                assertNull(session.schema.getClass("Destination").getProperty("in_$label"))
                assertEquals(1L, session.countClass(label, false))
                assertNotNull(session.sharedContext.indexManager.getIndex(session, "${label}_in_out_unique"))
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(listOf("linked"), SourceV2.all().toList().map { it.name })
                assertEquals(listOf("destination"), Destination.all().toList().map { it.name })
            }
        }
        readDisk { session ->
            assertEquals("one", session.schema.getClass("Source__single_link").getCustom(RETIRED_BAG))
            assertEquals("many", session.schema.getClass("Source__multiple_link").getCustom(RETIRED_BAG))
        }
    }

    @Test
    fun relaxesRequiredObsoleteOutgoingInWriterBeforeRetiringIt() = isolated {
        install(SourceV1, Destination)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val destination = Destination.new { name = "destination" }
                SourceV1.new { name = "linked"; single = destination }
            }
        }
        disk { session ->
            val tx = session.begin()
            val bag = session.schema.getClass("Source").getProperty("out_Source__single_link")
            bag.setMin("1")
            bag.setMandatory(true)
            bag.setNotNull(true)
            tx.commit()
        }
        install(SourceV2, Destination)
        start(MIGRATE_EXISTING) { }
        readDisk { session ->
            assertEquals("one", session.schema.getClass("Source__single_link").getCustom(RETIRED_BAG))
            assertNull(session.schema.getClass("Source").getProperty("out_Source__single_link"))
            assertEquals(1L, session.countClass("Source__single_link", false))
        }
    }

    @Test
    fun removesEmptyRetiredEdgeClassAndStockIndex() = isolated {
        install(SourceV1, Destination)
        start(CREATE_ONLY) { store ->
            store.transactional {
                SourceV1.new { name = "unlinked" }
                Destination.new { name = "unused" }
            }
        }
        install(SourceV2, Destination)
        start(MIGRATE_EXISTING) { }
        readDisk { session ->
            for (label in listOf("Source__single_link", "Source__multiple_link")) {
                assertNull(session.schema.getClass(label))
                assertNull(session.schema.getClass("Source").getProperty("out_$label"))
                assertNull(session.schema.getClass("Destination").getProperty("in_$label"))
                assertNull(session.sharedContext.indexManager.getIndex(session, "${label}_in_out_unique"))
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals("unlinked", SourceV2.all().toList().single().name)
            }
        }
    }

    @Test
    fun protectsBothBagsWhenEitherSideBelongsToTheClient() = isolated {
        install(SourceV1, Destination)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val destination = Destination.new { name = "destination" }
                SourceV1.new { name = "linked"; single = destination }
            }
        }
        install(SourceV2, Destination)
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, name ->
            owner == "Destination" && name == "in_Source__single_link"
        })
        start(MIGRATE_EXISTING, cleanup = policy) { }
        readDisk { session ->
            val edge = assertNotNull(session.schema.getClass("Source__single_link"))
            assertNull(edge.getCustom(RETIRED_BAG))
            assertNotNull(session.schema.getClass("Source").getProperty("out_Source__single_link"))
            assertNotNull(session.schema.getClass("Destination").getProperty("in_Source__single_link"))
            assertEquals(1L, session.countClass("Source__single_link", false))
        }
        start(OPEN_EXISTING, cleanup = policy) { }
    }

    @Test
    fun purgePreservesAClientCompositeAndBothPhysicalEndsOfItsLink() = isolated {
        install(IndexedSource, Destination)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val destination = Destination.new { name = "destination" }
                IndexedSource.new { name = "source"; tenant = "client"; single = destination }
            }
        }
        val indexName = "Source_out_Source__single_link_tenant"
        val original = readDisk { db -> assertNotNull(db.sharedContext.indexManager.getIndex(db, indexName)).indexId }
        install(SourceV2, Destination)
        val client: (String, String) -> Boolean = { owner, name -> owner == "Source" && name == "tenant" }
        val policy = MigrationCleanupPolicy(isClientProperty = client)
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy(purgeObsoleteData = true, isClientProperty = client)) {}
        val clear = MigrationScript("clear-client-index-member") {
            val source = query("Source").single()
            val old = link("Source", "single", "Destination")
            assertEquals("destination", source.getLink(old)?.getStringNotNull("name"))
            source.setLink(old, null)
        }
        val refusal = rejectStart(OPEN_EXISTING, listOf(clear), policy)
        assertTrue("client-owned historical relationship: Source__single_link" in refusal.message.orEmpty(), "$refusal")
        start(OPEN_EXISTING, cleanup = policy) {}
        readDisk { db ->
            val source = db.activeTransaction.query("select from Source").use {
                it.vertexStream().iterator().asSequence().single()
            }
            assertEquals("client", source.getProperty<String>("tenant"))
            assertNotNull(db.schema.getClass("Source").getProperty("out_Source__single_link"))
            assertNotNull(db.schema.getClass("Destination").getProperty("in_Source__single_link"))
            val target = source.getVertices(com.jetbrains.youtrackdb.internal.core.db.record.record.Direction.OUT,
                "Source__single_link").single()
            assertEquals(listOf(clear.id), ScalarMigrationScripts(listOf(clear)).pendingIds(db))
            val index = assertNotNull(db.sharedContext.indexManager.getIndex(db, indexName))
            assertEquals(original, index.indexId)
            val key = com.jetbrains.youtrackdb.internal.core.index.CompositeKey("client", target.identity)
            index.getRids(db, key).use { assertEquals(listOf(source.identity), it.toList()) }
        }
    }

    class IndexedSource(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedSource>("Source") {
            override val nonUniqueCompositeIndices = listOf(listOf(IndexedSource::single, IndexedSource::tenant))
        }
        var name by xdRequiredStringProp(indexed = false)
        var tenant by xdRequiredStringProp(indexed = false)
        var single by xdLink0_1(Destination)
    }

    @Test
    fun resumesAnAuthorizedOneSidedDropWithoutTouchingRowsOnColdOpen() = isolated {
        install(SourceV1, Destination)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val destination = Destination.new { name = "destination" }
                SourceV1.new { name = "linked"; single = destination }
            }
        }
        disk { session ->
            session.begin().let { tx ->
                session.markRetiredRelationships(setOf("Source__single_link"))
                tx.commit()
            }
            session.schema.getClass("Source").dropProperty("out_Source__single_link")
        }
        install(SourceV2, Destination)
        start(OPEN_EXISTING) { }
        readDisk { session ->
            assertNull(session.schema.getClass("Source").getProperty("out_Source__single_link"))
            assertNotNull(session.schema.getClass("Destination").getProperty("in_Source__single_link"))
            assertEquals("one", session.schema.getClass("Source__single_link").getCustom(RETIRED_BAG))
            assertEquals(1L, session.countClass("Source__single_link", false))
        }
        start(MIGRATE_EXISTING) { }
        readDisk { session ->
            assertNotNull(session.schema.getClass("Source__single_link"))
            assertNull(session.schema.getClass("Destination").getProperty("in_Source__single_link"))
            assertEquals("one", session.schema.getClass("Source__single_link").getCustom(RETIRED_BAG))
            assertEquals(1L, session.countClass("Source__single_link", false))
        }
    }

    class SourceV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<SourceV1>("Source")
        var name by xdRequiredStringProp(indexed = false)
        var single: Destination? by xdLink0_1(Destination)
        val multiple by xdLink0_N(Destination)
    }

    class SourceV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<SourceV2>("Source")
        var name by xdRequiredStringProp(indexed = false)
    }

    class Destination(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Destination>()
        var name by xdRequiredStringProp(indexed = false)
    }
}
