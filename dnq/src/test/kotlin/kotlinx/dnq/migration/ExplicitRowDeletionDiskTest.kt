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
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExplicitRowDeletionDiskTest : SchemaEvolutionTestBase() {
    class EntryV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<EntryV1>("DeletionEntry")
        var key by xdRequiredStringProp(indexed = false)
        var tenant by xdRequiredStringProp(indexed = false)
        var binary by xdBlobProp()
        var text by xdBlobStringProp()
    }

    class EntryV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<EntryV2>("DeletionEntry")
        var key by xdRequiredStringProp(unique = true, indexed = false)
        var binary by xdBlobProp()
        var text by xdBlobStringProp()
    }

    class RetiredPayload(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RetiredPayload>("RetiredDeletionPayload")
        var name by xdRequiredStringProp(indexed = false)
        var binary by xdBlobProp()
        var text by xdBlobStringProp()
    }

    class PeerV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PeerV1>("DeletionPeer")
        var name by xdRequiredStringProp(indexed = false)
        var entry: EntryV1? by xdLink0_1(EntryV1)
    }

    class PeerV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PeerV2>("DeletionPeer")
        var name by xdRequiredStringProp(indexed = false)
        var entry: EntryV2? by xdLink0_1(EntryV2)
    }

    @Test
    fun deduplicatesBeforeUniqueIndexAndUnlinksSurvivingPeerAcrossColdOpen() = isolated {
        install(EntryV1, PeerV1)
        start(CREATE_ONLY) { store -> store.transactional {
            val duplicate = EntryV1.new { key = "alpha"; tenant = "unprotected" }
            EntryV1.new { key = "alpha"; tenant = "unprotected" }
            PeerV1.new { name = "witness"; entry = duplicate }
        } }
        install(EntryV2, PeerV2)
        val peerEntry = link("DeletionPeer", "entry", "DeletionEntry")
        var abort = true
        val catalog = listOf(MigrationScript("deduplicate-entry") {
            val duplicate = assertNotNull(query("DeletionPeer").single().getLink(peerEntry))
            val removedId = duplicate.localId
            duplicate.delete()
            assertEquals(1, query("DeletionEntry").count())
            assertTrue(query("DeletionEntry").none { it.localId == removedId })
            if (abort) error("abort explicit deletion")
        })
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == "abort explicit deletion" }, "$failure")
        readDisk { session ->
            assertEquals(2L, session.countClass("DeletionEntry", false))
            assertEquals(listOf(catalog.single().id), ScalarMigrationScripts(catalog).pendingIds(session))
        }
        abort = false
        // Use the unprotected policy: an obsolete ordinary value cannot authorize an implicit sweep,
        // but explicitly deleting its row is permitted.
        start(MIGRATE_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals(listOf("alpha"), EntryV2.all().toList().map { it.key })
            assertNull(PeerV2.all().toList().single().entry)
        } }
        start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals(1, EntryV2.all().toList().size)
            assertNull(PeerV2.all().toList().single().entry)
        } }
    }

    @Test
    fun aCaughtReadThroughAnotherHandleOfADeletedRowStillAbortsTheBatch() = isolated {
        install(EntryV1)
        start(CREATE_ONLY) { store -> store.transactional {
            EntryV1.new { key = "retained"; tenant = "test" }
        } }
        var returned = false
        val script = MigrationScript("read-deleted") {
            val handle = query("DeletionEntry").single()
            query("DeletionEntry").single().delete()
            runCatching { handle.getStringNotNull("key") }
            returned = true
        }
        val error = rejectStart(MIGRATE_EXISTING, listOf(script))
        assertTrue(returned && "Stale or deleted migration row" in error.message.orEmpty(), "$error")
        start(OPEN_EXISTING) { store -> store.transactional(readonly = true) {
            assertEquals("retained", EntryV1.all().toList().single().key)
        } }
    }

    @Test
    fun splitsOneCurrentRowIntoTwoWithoutLeavingDeletedScalarValidation() = isolated {
        install(EntryV1)
        start(CREATE_ONLY) { store -> store.transactional {
            EntryV1.new { key = "source"; tenant = "unprotected" }
        } }
        install(EntryV2)
        val catalog = listOf(MigrationScript("split-entry") {
            val original = query("DeletionEntry").single()
            original.setString("key", null)
            original.delete()
            create("DeletionEntry").setString("key", "left")
            create("DeletionEntry").setString("key", "right")
        })
        start(MIGRATE_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals(setOf("left", "right"), EntryV2.all().toList().map { it.key }.toSet())
        } }
        start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals(setOf("left", "right"), EntryV2.all().toList().map { it.key }.toSet())
        } }
    }

    @Test
    fun deletingEitherEndpointMustRespectProtectionOfTheOppositeBag() = isolated {
        install(EntryV1, PeerV1)
        start(CREATE_ONLY) { store -> store.transactional {
            val item = EntryV1.new { key = "retained"; tenant = "test" }
            PeerV1.new { name = "witness"; entry = item }
        } }
        val label = "DeletionPeer__entry_link"
        for ((type, owner, bag) in listOf(
            Triple("DeletionEntry", "DeletionPeer", "out_$label"),
            Triple("DeletionPeer", "DeletionEntry", "in_$label"),
        )) {
            val script = MigrationScript("delete-$type") { query(type).single().delete() }
            val policy = MigrationCleanupPolicy(isClientProperty = { cls, key -> cls == owner && key == bag })
            val failure = rejectStart(MIGRATE_EXISTING, listOf(script), policy)
            assertTrue("Cannot delete client relationship: $label" in failure.message.orEmpty(), "$failure")
            readDisk { db -> assertEquals(listOf(script.id), ScalarMigrationScripts(listOf(script)).pendingIds(db)) }
        }
        start(OPEN_EXISTING) { store -> store.transactional(readonly = true) {
            assertEquals("retained", PeerV1.all().toList().single().entry?.key)
        } }
    }

    @Test
    fun deletionOfProtectedClientValueRollsBackWithoutCommittingHistory() = isolated {
        install(EntryV1)
        start(CREATE_ONLY) { store -> store.transactional {
            EntryV1.new { key = "protected"; tenant = "customer" }
        } }
        install(EntryV2)
        val script = MigrationScript("delete-protected-entry") { query("DeletionEntry").single().delete() }
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, name ->
            owner == "DeletionEntry" && name == "tenant"
        })
        val failure = rejectStart(MIGRATE_EXISTING, listOf(script), policy)
        assertTrue(generateSequence(failure) { it.cause }.any { "Cannot delete client data" in it.message.orEmpty() }, "$failure")
        readDisk { session ->
            assertEquals(1L, session.countClass("DeletionEntry", false))
            assertEquals(listOf(script.id), ScalarMigrationScripts(listOf(script)).pendingIds(session))
            session.activeTransaction.query("select from DeletionEntry").use {
                assertEquals("customer", it.entityStream().iterator().asSequence().single().getProperty<String>("tenant"))
            }
        }
    }

    @Test
    fun explicitlyDeletesObsoleteRowAndItsBlobAndTextWithoutAutoPurge() = isolated {
        install(EntryV1, RetiredPayload)
        start(CREATE_ONLY) { store -> store.transactional {
            EntryV1.new { key = "survivor"; tenant = "unprotected" }
            RetiredPayload.new {
                name = "retired"
                binary = "obsolete binary".byteInputStream()
                text = "obsolete text"
            }
        } }
        val payloads = readDisk { session ->
            session.activeTransaction.query("select from RetiredDeletionPayload").use { result ->
                val row = result.vertexStream().iterator().asSequence().single() as EntityImpl
                listOf("binary", "text").map { assertNotNull(row.getPropertyInternal<RID>(it, false)) }
            }
        }
        install(EntryV2)
        val catalog = listOf(MigrationScript("delete-retired-payload") {
            query("RetiredDeletionPayload").single().delete()
        })
        start(MIGRATE_EXISTING, catalog) {}
        start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals("survivor", EntryV2.all().toList().single().key)
        } }
        readDisk { session ->
            assertNull(session.schema.getClass("RetiredDeletionPayload"))
            for (rid in payloads) assertFalse(session.exists(rid))
        }
    }

    @Test
    fun deletesExclusiveBlobAndTextButPreservesSharedPayloadOfSurvivingRow() = isolated {
        install(EntryV1)
        start(CREATE_ONLY) { store -> store.transactional {
            EntryV1.new {
                key = "remove"; tenant = "old"
                binary = "exclusive binary".byteInputStream()
                text = "exclusive text"
            }
            EntryV1.new { key = "keep"; tenant = "old"; binary = "shared binary".byteInputStream() }
        } }
        disk { session -> session.withTx {
            val rows = session.activeTransaction.query("select from DeletionEntry").use { result ->
                result.vertexStream().iterator().asSequence().map { it as EntityImpl }
                    .associateBy { it.getProperty<String>("key") }
            }
            val shared = assertNotNull(rows.getValue("keep").getPropertyInternal<RID>("binary", false))
            rows.getValue("remove").apply {
                setProperty("sharedBinary", shared)
                setProperty("_sharedBinary_blob_size", 13L)
            }
        } }
        val (exclusiveBinary, exclusiveText, shared) = readDisk { session ->
            session.activeTransaction.query("select from DeletionEntry where key = 'remove'").use { result ->
                val removed = result.vertexStream().iterator().asSequence().single() as EntityImpl
                Triple(assertNotNull(removed.getPropertyInternal<RID>("binary", false)),
                    assertNotNull(removed.getPropertyInternal<RID>("text", false)),
                    assertNotNull(removed.getPropertyInternal<RID>("sharedBinary", false)))
            }
        }
        install(EntryV2)
        val scripts = listOf(MigrationScript("remove-payload-row") {
            query("DeletionEntry").single { it.getStringNotNull("key") == "remove" }.delete()
        })
        start(MIGRATE_EXISTING, scripts) {}
        start(OPEN_EXISTING, scripts) { store -> store.transactional(readonly = true) {
            val row = EntryV2.all().toList().single()
            assertEquals("keep", row.key)
            assertEquals("shared binary", row.binary?.use { it.readBytes().decodeToString() })
        } }
        readDisk { session ->
            assertFalse(session.exists(exclusiveBinary))
            assertFalse(session.exists(exclusiveText))
            assertEquals("shared binary", session.loadBlob(shared).toStream().decodeToString())
        }
    }
}
