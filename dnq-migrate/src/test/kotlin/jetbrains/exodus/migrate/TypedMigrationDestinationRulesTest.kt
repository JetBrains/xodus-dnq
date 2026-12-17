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

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaProxy
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.raw
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.migrate.MigrationFieldKind.*
import jetbrains.shaded.exodus.entitystore.FileSystemBlobVault
import jetbrains.shaded.exodus.entitystore.PersistentEntityStoreConfig
import jetbrains.shaded.exodus.entitystore.PersistentEntityStores
import jetbrains.shaded.exodus.env.Environments
import jetbrains.shaded.exodus.env.Transaction
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class TypedMigrationDestinationRulesTest {
    @get:Rule val source = XodusTestDB()
    @get:Rule val temporary = TemporaryFolder()

    private fun rule(kind: MigrationFieldKind, from: String, to: String, type: String = "Item") =
        MigrationFieldKey(type, kind, from) to to

    private fun check(vararg names: Pair<MigrationFieldKey, String>) =
        preflightTypedDestinations(source.store, TypedMigrationMappings(mapOf(*names)))

    private fun refuse(vararg names: Pair<MigrationFieldKey, String>): String =
        assertFailsWith<IllegalArgumentException> { check(*names) }.message.orEmpty()

    @Test
    fun `shared fields and blob markers refuse rename collisions but allow vacated slots`() {
        source.withTx {
            val e = it.newEntity("Item")
            e.setProperty("first", 1)
            e.setProperty("held", 2)
            e.setProperty("_destination_blob_size", 3L)
            e.setProperty("_other_string_blob_hash", 4)
            e.setBlob("payload", byteArrayOf(7).inputStream())
            e.setBlob("held", byteArrayOf(8).inputStream())
            it.newEntity("Item").setProperty("separate", 4)
        }
        for (name in listOf("held", "payload", "destination", "other")) {
            assertContains(refuse(rule(PROPERTY, "first", name)), "collision")
        }
        for (name in listOf("destination", "other")) assertContains(refuse(rule(BLOB, "payload", name)), "collision")
        assertContains(refuse(rule(BLOB, "payload", "localEntityId")), "collision")
        assertContains(refuse(rule(PROPERTY, "first", "localEntityId")), "Invalid PROPERTY")
        assertContains(refuse(rule(PROPERTY, "first", "shared"), rule(BLOB, "payload", "shared")), "collision")
        assertContains(refuse(rule(PROPERTY, "first", "shared"), rule(PROPERTY, "held", "shared")), "collision")
        check(rule(PROPERTY, "first", "held"), rule(PROPERTY, "held", "moved"),
            rule(BLOB, "held", "away"), rule(PROPERTY, "separate", "held"))
        check(rule(PROPERTY, "first", "independent"))
    }

    @Test
    fun `link owners cover global class aliases and both endpoints`() {
        source.withTx {
            val first = it.newEntity("Item")
            val second = it.newEntity("Other")
            first.addLink("old", second)
            second.addLink("kept_label", first)
            second.addLink("slash/alias", first)
            second.addLink("old", first)
            first.setProperty("out_next_link", 1)
            second.setProperty("in_next_link", 2)
            first.setProperty("next_targetEntityId", 3)
            it.newEntity("VertexAlias_link")
        }
        assertContains(refuse(rule(LINK, "old", "kept/label")), "Invalid LINK")
        for (name in listOf("slash_alias", "VertexAlias")) {
            assertContains(refuse(rule(LINK, "old", name)), "target schema")
        }
        assertContains(refuse(rule(LINK, "old", "next")), "next_targetEntityId")
        assertContains(refuse(rule(LINK, "old", "next"), rule(PROPERTY, "next_targetEntityId", "free")), "out_next_link")
        assertContains(refuse(rule(LINK, "old", "next"), rule(PROPERTY, "next_targetEntityId", "free"),
            rule(PROPERTY, "out_next_link", "outValue")), "in_next_link")
        check(rule(LINK, "old", "safe"), rule(LINK, "old", "safe", "Other"))
        check(rule(LINK, "old", "kept_LABEL"), rule(LINK, "kept_label", "Kept_label", "Other"))
        check(rule(LINK, "old", "kept_label"), rule(LINK, "kept_label", "moved", "Other"))
    }

    @Test
    fun `later incoming target checks its kept fields`() {
        val (firstId, laterId) = source.withTx {
            val from = it.newEntity("Item")
            val first = it.newEntity("Other")
            val later = it.newEntity("Other")
            from.addLink("old", first)
            from.addLink("old", later)
            for (index in 0 until 12) {
                first.setProperty("p$index", index)
                later.setProperty("p$index", index)
            }
            later.setProperty("in_next_link", 1)
            first.id to later.id
        }
        source.store.withReadonlyTx { tx ->
            assertEquals(listOf(firstId, laterId), tx.getAll("Item").single().getLinks("old").map { it.id })
        }
        assertContains(refuse(rule(LINK, "old", "next")), "entity $laterId at in_next_link")
        check(rule(LINK, "old", "safe"))
    }

    @Test
    fun `a rename cannot take the enumerated name of a kept blob`() {
        source.withTx {
            val item = it.newEntity("Item")
            item.setBlob("old", byteArrayOf(1).inputStream())
            item.setBlob("invoice_blob_size_v2", byteArrayOf(2).inputStream())
        }
        check()
        check(rule(BLOB, "old", "receipt"))
        assertContains(refuse(rule(BLOB, "old", "invoice")), "collision")
    }

    @Test
    fun `a rename cannot take a blob label contributed by a kept property`() {
        val marker = "_invoice_blob_size_v2_blob_size"
        source.withTx {
            val item = it.newEntity("Item")
            item.setProperty(marker, 7L)
            item.setProperty("invoice_blob_size_v2", 8L)
            item.setBlob("old", byteArrayOf(1).inputStream())
        }
        check()
        check(rule(BLOB, "old", "receipt"))
        check(rule(BLOB, "old", "invoice"), rule(PROPERTY, marker, "preservedValue"))
        assertContains(refuse(rule(BLOB, "old", "invoice")), "at invoice: property $marker and blob old")
    }

    @Test
    fun `a rename cannot take a blob label contributed by a kept payload field`() {
        val payload = "xinvoice_blob_size"
        source.withTx {
            val item = it.newEntity("Item")
            item.setBlob(payload, byteArrayOf(2).inputStream())
            item.setBlob("old", byteArrayOf(1).inputStream())
        }
        check()
        check(rule(BLOB, "old", "receipt"))
        check(rule(BLOB, "old", "invoice"), rule(BLOB, payload, "preservedBlob"))
        val error = refuse(rule(BLOB, "old", "invoice"))
        assertContains(error, "at invoice:")
        assertContains(error, "blob $payload")
        assertContains(error, "blob old")
    }

    @Test
    fun `a rename cannot take the enumerated name of a kept link`() {
        source.withTx {
            val item = it.newEntity("Item")
            item.addLink("old", it.newEntity("Other"))
            item.addLink("invoice_link_v2", it.newEntity("Other"))
        }
        check()
        check(rule(LINK, "old", "receipt"))
        assertContains(refuse(rule(LINK, "old", "invoice")), "collision")
    }

    @Test
    fun `a rename cannot take the persisted outgoing label of a reopened Xodus link`() {
        val directory = temporary.newFolder()
        val kept = "invoice\uD800_link_v2"
        val (keptId, oldId) = PersistentEntityStores.newInstance(directory).let { store ->
            try {
                store.computeInTransaction { tx ->
                    val item = tx.newEntity("Item")
                    val keptTarget = tx.newEntity("Other")
                    val oldTarget = tx.newEntity("Other")
                    assertTrue(item.addLink(kept, keptTarget))
                    assertTrue(item.addLink("old", oldTarget))
                    keptTarget.id to oldTarget.id
                }
            } finally {
                store.close()
            }
        }
        val reopened = PersistentEntityStores.newInstance(directory)
        try {
            reopened.withReadonlyTx { tx ->
                val item = tx.getAll("Item").single()
                assertEquals(setOf("old", kept), item.linkNames.toSet())
                assertEquals(listOf(keptId), item.getLinks(kept).map { it.id })
                assertEquals(listOf(oldId), item.getLinks("old").map { it.id })
                assertTrue(item.getLinks("invoice?_link_v2").isEmpty)
            }
            fun preflight(vararg names: Pair<MigrationFieldKey, String>) =
                preflightTypedDestinations(reopened, TypedMigrationMappings(mapOf(*names)))

            preflight()
            preflight(rule(LINK, "old", "receipt"))
            preflight(rule(LINK, "old", "invoice?"), rule(LINK, kept, "receipt"))
            val failure = assertFailsWith<IllegalArgumentException> { preflight(rule(LINK, "old", "invoice?")) }
            assertContains(failure.message.orEmpty(), "at invoice?:")
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `a rename cannot take the persisted class of a kept edge or vertex`() {
        val kept = "kept\uD800"
        source.withTx {
            it.newEntity("Item").addLink("old", it.newEntity("Other"))
            it.newEntity("Another").addLink(kept, it.newEntity("Other"))
            it.newEntity("Vertex\uD800_link")
        }
        check()
        check(rule(LINK, "old", "free"))
        check(rule(LINK, "old", "kept?"), rule(LINK, kept, "free", "Another"))
        assertContains(refuse(rule(LINK, "old", "kept?")), "target schema at kept?_link")
        assertContains(refuse(rule(LINK, "old", "Vertex?")), "target schema at Vertex?_link")
    }

    @Test
    fun `blob claims never acquire a payload from the source vault`() {
        val directory = temporary.newFolder()
        val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(0)
        val nextHandle = AtomicLong()
        var opens = 0
        val vault = object : FileSystemBlobVault(config, directory.toPath(), "blobs", nextHandle::getAndIncrement) {
            override fun getContent(handle: Long, txn: Transaction, expectedSize: Long?): InputStream? {
                opens++
                return super.getContent(handle, txn, expectedSize)
            }
        }
        val store = PersistentEntityStores.newInstance(config, Environments.newInstance(directory), vault, "data")
        try {
            store.executeInTransaction { tx ->
                val item = tx.newEntity("Item")
                item.setBlob("old", byteArrayOf(1, 2).inputStream())
                item.setBlob("held", byteArrayOf(3).inputStream())
                item.addLink("link", tx.newEntity("Item"))
            }
            store.withReadonlyTx { tx ->
                val item = tx.getAll("Item").single { "old" in it.blobNames }
                assertEquals(1, assertNotNull(item.getBlob("old")).use { it.read() })
            }
            assertEquals(1, opens)
            preflightTypedDestinations(store, TypedMigrationMappings(mapOf(rule(BLOB, "old", "free"))))
            assertFailsWith<IllegalArgumentException> {
                preflightTypedDestinations(store, TypedMigrationMappings(mapOf(rule(BLOB, "old", "held"))))
            }
            assertEquals(1, opens)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a rename cannot take the serialized key of a kept property`() {
        val kept = "key\uD800"
        source.withTx {
            val item = it.newEntity("Item")
            item.setProperty("old", 1)
            item.setProperty(kept, 2)
        }
        source.store.withReadonlyTx { tx ->
            val item = tx.getAll("Item").single()
            assertEquals(setOf("old", kept), item.propertyNames.toSet())
            assertEquals(2, item.getProperty(kept))
        }
        check()
        check(rule(PROPERTY, "old", "free"))
        assertContains(refuse(rule(PROPERTY, "old", "key?")), "collision")
    }

    @Test
    fun `applied scalar cannot share a destination field with a kept blob`() {
        source.withTx {
            val item = it.newEntity("Item")
            item.setProperty("held", "before")
            item.setBlob("held", byteArrayOf(1).inputStream())
        }
        val key = MigrationStringKey("Item", "held", "before")
        check()
        preflightTypedDestinations(source.store, TypedMigrationMappings(strings = mapOf(key.copy(value = "miss") to "after")))
        for (replacement in listOf("after", "before")) {
            val error = assertFailsWith<IllegalArgumentException> {
                preflightTypedDestinations(source.store, TypedMigrationMappings(strings = mapOf(key to replacement)))
            }
            assertContains(error.message.orEmpty(), "collision")
            assertFalse(error.toString().contains(replacement))
        }
    }

    @Test
    fun `shared final link labels allow reuse across sources but not within a source`() {
        source.withTx {
            val target = it.newEntity("Other")
            it.newEntity("Item").addLink("firstOld", target)
            it.newEntity("Item").addLink("secondOld", target)
            it.newEntity("Item").addLink("parent", target)
        }
        val first = rule(LINK, "firstOld", "parent")
        val second = rule(LINK, "secondOld", "parent")
        check(first, second)
        source.withTx {
            val firstSource = it.getAll("Item").first
            assertNotNull(firstSource).addLink("secondOld", assertNotNull(it.getAll("Other").first))
        }
        assertContains(refuse(first, second), "at parent")
    }

    @Test
    fun `shared class claims reject different effective labels even after reuse`() {
        source.withTx {
            val target = it.newEntity("Other")
            for (label in listOf("early_name", "early/name", "earlyOld", "late_name", "lateOld", "late/name")) {
                it.newEntity("Item").addLink(label, target)
            }
        }
        check()
        assertContains(refuse(rule(LINK, "earlyOld", "early_name")), "target schema at early_name_link")
        assertContains(refuse(rule(LINK, "lateOld", "late_name")), "target schema at late_name_link")
    }

    @Test
    fun `incoming claims keep applied state when a kept label shares the same target`() {
        source.withTx {
            val target = it.newEntity("Other")
            it.newEntity("Item").addLink("parent", target)
            it.newEntity("Item").addLink("old", target)
            it.newEntity("Item").addLink("parent", target)
            target.setProperty("in_parent_link", 1)
        }
        check()
        assertContains(refuse(rule(LINK, "old", "parent")), "in_parent_link")
    }

    @Test
    fun `a matched replacement cannot write an incoming adjacency field`() {
        source.withTx {
            val from = it.newEntity("Other")
            val target = it.newEntity("Item")
            from.addLink("parent", target)
            target.setProperty("in_parent_link", "before")
        }
        check()
        val key = MigrationStringKey("Item", "in_parent_link", "before")
        val error = assertFailsWith<IllegalArgumentException> {
            preflightTypedDestinations(source.store, TypedMigrationMappings(strings = mapOf(key to "after")))
        }
        assertContains(error.message.orEmpty(), "Invalid PROPERTY")
        assertContains(error.message.orEmpty(), "in_parent_link")
    }

    @Test
    fun `mappings that lose literal names are refused before any target handle`() {
        source.withTx {
            val e = it.newEntity("Item")
            e.setProperty("old", "first")
            e.setBlob("old", byteArrayOf(1).inputStream())
            e.addLink("old", it.newEntity("Other"))
        }
        for ((kind, name) in listOf(
            PROPERTY to "out_booked", PROPERTY to "in_booked", PROPERTY to "bad_blob_size",
            PROPERTY to "new name", PROPERTY to "@name", PROPERTY to "",
            BLOB to "invoice_blob_size_v2", BLOB to "bad,blob", LINK to "invoice_link_v2",
            LINK to "x/y", LINK to "x:y"
        )) {
            assertContains(refuse(rule(kind, "old", name)), "Invalid $kind")
        }
        check(rule(PROPERTY, "old", "new_name"), rule(LINK, "old", "next"), rule(BLOB, "old", "new_payload"))
    }

    @Test
    fun `applied hidden link labels are refused`() {
        source.withTx { it.newEntity("Item").addLink("old", it.newEntity("Other")) }
        assertContains(refuse(rule(LINK, "old", "~private")), "Invalid LINK")
    }

    @Test
    fun `applied blob name must have a valid generated size field`() {
        source.withTx { it.newEntity("Item").setBlob("old", byteArrayOf(1).inputStream()) }
        assertContains(refuse(rule(BLOB, "old", "bill ")), "Invalid BLOB")
    }

    @Test
    fun `a matched replacement requires a writable and enumerable field without a rename`() {
        val original = "originalSecret"
        val replacement = "replacementSecret"
        val invalidFields = listOf("in_booked", "scalar_blob_size")
        source.withTx {
            val item = it.newEntity("Item")
            for (name in invalidFields + "title") item.setProperty(name, original)
        }
        fun replace(name: String, value: String = original) = preflightTypedDestinations(
            source.store, TypedMigrationMappings(strings = mapOf(MigrationStringKey("Item", name, value) to replacement))
        )

        check()
        replace("title")
        for (name in invalidFields) {
            replace(name, "OriginalSecret")
            val failure = assertFailsWith<IllegalArgumentException> { replace(name) }
            assertContains(failure.message.orEmpty(), "Invalid PROPERTY")
            assertContains(failure.message.orEmpty(), name)
            assertFalse(failure.toString().contains(original))
            assertFalse(failure.toString().contains(replacement))
        }
    }

    @Test
    fun `malformed explicit scalar is refused without exposing either scalar`() {
        source.withTx { it.newEntity("Item").setProperty("old", "originalSecret") }
        val key = MigrationStringKey("Item", "old", "originalSecret")
        val names = mapOf(rule(PROPERTY, "old", "title"))
        val replacements = mapOf(key to "replacementSecret\uD800")
        for (destinations in listOf(names, emptyMap())) {
            val failure = assertFailsWith<IllegalArgumentException> {
                preflightTypedDestinations(source.store, TypedMigrationMappings(destinations, replacements))
            }
            assertContains(failure.message.orEmpty(), "Unrepresentable explicit string replacement")
            assertFalse(failure.toString().contains("Secret"))
            assertNull(failure.cause)
        }
        preflightTypedDestinations(source.store, TypedMigrationMappings(names, mapOf(key to "Title 🐈")))
        preflightTypedDestinations(source.store, TypedMigrationMappings(names, mapOf(key.copy(value = "other") to "\uD800")))
    }
}

class TypedMigrationTargetRepresentationTest {
    @get:Rule val target = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    @Test
    fun `literal destinations and supplementary value survive commit and lookup`() {
        target.withTxSession {
            it.schema.createVertexClass("Item").setCustom("classId", "1")
            for (edge in listOf("next_link", "Next_link", "invoice_link_v2_link")) it.schema.createEdgeClass(edge)
        }
        target.withSession {
            assertEquals("next_link", it.schema.getClass("next_link").name)
            assertEquals("Next_link", it.schema.getClass("Next_link").name)
            assertNull(it.schema.getClass("NEXT_LINK"))
        }
        target.withStoreTx {
            val first = it.newEntity("Item", 1)
            val second = it.newEntity("Item", 2)
            first.setProperty("new_name", "Title 🐈")
            first.setBlob("new_payload", byteArrayOf(1, 2).inputStream())
            first.addLink("next", second)
            second.addLink("invoice_link_v2", first)
            second.setBlob("invoice_blob_size_v2", byteArrayOf(3).inputStream())
        }
        target.store.withReadonlyTx {
            val vertices = it.getAll("Item").associateBy { e -> e.id.localId }
            val first = vertices.getValue(1L)
            assertEquals(setOf("new_name"), first.propertyNames.toSet())
            assertEquals("Title 🐈", first.getProperty("new_name"))
            assertEquals(setOf("new_payload"), first.blobNames.toSet())
            assertContentEquals(byteArrayOf(1, 2), assertNotNull(first.getBlob("new_payload")).use { b -> b.readBytes() })
            assertEquals(setOf("next"), first.linkNames.toSet())
            assertEquals(2L, assertNotNull(first.getLink("next")).id.localId)
            val second = vertices.getValue(2L)
            assertEquals(setOf("invoice"), second.linkNames.toSet())
            assertEquals(1L, assertNotNull(second.getLink("invoice_link_v2")).id.localId)
            assertEquals(setOf("invoice"), second.blobNames.toSet())
            assertEquals(3, assertNotNull(second.getBlob("invoice_blob_size_v2")).use { b -> b.read() })
        }
    }

    @Test
    fun `engine truncates two distinct blob and link destinations to the same label`() {
        target.withTxSession {
            it.schema.createVertexClass("Item").setCustom("classId", "1")
            it.schema.createEdgeClass("invoice_link")
            it.schema.createEdgeClass("invoice_link_v2_link")
        }
        target.withStoreTx {
            val item = it.newEntity("Item", 1)
            item.setBlob("invoice", byteArrayOf(1).inputStream())
            item.setBlob("invoice_blob_size_v2", byteArrayOf(2).inputStream())
            item.addLink("invoice", it.newEntity("Item", 2))
            item.addLink("invoice_link_v2", it.newEntity("Item", 3))
        }
        target.store.withReadonlyTx {
            val item = it.getAll("Item").single { e -> e.id.localId == 1L }
            assertEquals(setOf("invoice"), item.blobNames.toSet())
            assertEquals(setOf("invoice"), item.linkNames.toSet())
            assertEquals(1, assertNotNull(item.getBlob("invoice")).use { b -> b.read() })
            assertEquals(2, assertNotNull(item.getBlob("invoice_blob_size_v2")).use { b -> b.read() })
            assertEquals(2L, assertNotNull(item.getLink("invoice")).id.localId)
            assertEquals(3L, assertNotNull(item.getLink("invoice_link_v2")).id.localId)
        }
    }

    @Test
    fun `engine enumerates ordinary fields and payload fields as blob size markers`() {
        val marker = "_invoice_blob_size_v2_blob_size"
        val payload = "xinvoice_blob_size"
        target.withTxSession { it.schema.createVertexClass("Item").setCustom("classId", "1") }
        target.withStoreTx {
            val withProperty = it.newEntity("Item", 1)
            assertTrue(withProperty.setProperty(marker, 7L))
            withProperty.setBlob("invoice", byteArrayOf(1).inputStream())
            val withPayload = it.newEntity("Item", 2)
            withPayload.setBlob(payload, byteArrayOf(2, 3).inputStream())
            withPayload.setBlob("invoice", byteArrayOf(1).inputStream())
        }
        target.store.withReadonlyTx {
            val items = it.getAll("Item").associateBy { e -> e.id.localId }
            val withProperty = items.getValue(1L)
            assertEquals(listOf("invoice", "invoice"), withProperty.blobNames)
            assertEquals(7L, withProperty.getProperty(marker))
            assertEquals(1L, withProperty.getBlobSize("invoice"))
            assertEquals(1, assertNotNull(withProperty.getBlob("invoice")).use { b -> b.read() })
            val withPayload = items.getValue(2L)
            assertEquals(listOf("invoice", "invoice", "xinvoice"), withPayload.blobNames.sorted())
            assertEquals(2L, withPayload.getBlobSize(payload))
            assertEquals(1L, withPayload.getBlobSize("invoice"))
            assertContentEquals(byteArrayOf(2, 3), assertNotNull(withPayload.getBlob(payload)).use { b -> b.readBytes() })
            assertEquals(1, assertNotNull(withPayload.getBlob("invoice")).use { b -> b.read() })
        }
    }

    @Test
    fun `engine persists a kept malformed key under the proposed destination`() {
        val kept = "key\uD800"
        target.withTxSession { it.schema.createVertexClass("Item").setCustom("classId", "1") }
        target.withStoreTx {
            val item = it.newEntity("Item", 1)
            assertTrue(item.setProperty("old", 1))
            assertTrue(item.setProperty(kept, 2))
            assertEquals(setOf("old", kept), item.propertyNames.toSet())

            val colliding = it.newEntity("Item", 2)
            assertTrue(colliding.setProperty("key?", 1))
            assertTrue(colliding.setProperty(kept, 2))
            assertEquals(setOf("key?", kept), colliding.propertyNames.toSet())
        }
        target.store.withReadonlyTx {
            val items = it.getAll("Item").associateBy { e -> e.id.localId }
            val item = items.getValue(1L)
            assertEquals(setOf("old", "key?"), item.propertyNames.toSet())
            assertEquals(2, item.getProperty("key?"))
            assertEquals(2, item.getProperty(kept))
            val colliding = items.getValue(2L)
            assertEquals(setOf("key?"), colliding.propertyNames.toSet())
            assertEquals(colliding.getProperty("key?"), colliding.getProperty(kept))
        }
    }

    @Test
    fun `engine blob write displaces an earlier scalar at the same field`() {
        target.withTxSession { it.schema.createVertexClass("Item").setCustom("classId", "1") }
        target.withStoreTx {
            val item = it.newEntity("Item", 1)
            item.setProperty("held", "after")
            item.setBlob("held", byteArrayOf(1).inputStream())
        }
        target.store.withReadonlyTx {
            val item = it.getAll("Item").single()
            assertFalse("held" in item.propertyNames)
            assertEquals(1, assertNotNull(item.getBlob("held")).use { b -> b.read() })
        }
    }

    @Test
    fun `engine resolves a shared link label independently on each source`() {
        target.withTxSession {
            it.schema.createVertexClass("Item").setCustom("classId", "1")
            it.schema.createEdgeClass("parent_link")
        }
        target.withStoreTx {
            val parent = it.newEntity("Item", 3)
            it.newEntity("Item", 1).addLink("parent", parent)
            it.newEntity("Item", 2).addLink("parent", parent)
        }
        target.store.withReadonlyTx {
            val items = it.getAll("Item").associateBy { e -> e.id.localId }
            for (id in listOf(1L, 2L)) {
                val child = items.getValue(id)
                assertEquals(setOf("parent"), child.linkNames.toSet())
                assertEquals(3L, assertNotNull(child.getLink("parent")).id.localId)
            }
        }
    }

    @Test
    fun `live schema and persisted schema and outgoing names differ for a malformed link`() {
        val malformed = "invoice\uD800_link_v2"
        val decoded = "invoice?_link_v2"
        target.withTxSession {
            it.schema.createVertexClass("Item").setCustom("classId", "1")
            it.schema.createEdgeClass("invoice?_link")
            assertEquals("${malformed}_link", it.schema.createEdgeClass("${malformed}_link").name)
        }
        target.withSession {
            assertEquals("${malformed}_link", it.schema.getClass("${malformed}_link").name)
            assertNull(it.schema.getClass("${decoded}_link"))
        }
        target.withStoreTx {
            for (id in 1L..5L) it.newEntity("Item", id)
        }
        fun writePair(id: Long, secondLabel: String) {
            target.withStoreTx {
                val items = it.getAll("Item").associateBy { e -> e.id.localId }
                val item = items.getValue(id)
                assertTrue(item.addLink("invoice?", items.getValue(2L)))
                assertTrue(item.addLink(secondLabel, items.getValue(3L)))
            }
        }
        writePair(1L, malformed)
        target.withSession {
            (it.schema as SchemaProxy).reload()
            assertNull(it.schema.getClass("${malformed}_link"))
            assertEquals("${decoded}_link", it.schema.getClass("${decoded}_link").name)
        }
        writePair(4L, decoded)
        // The writer can recreate the raw class when it is absent from the live schema.
        writePair(5L, malformed)
        target.store.withReadonlyTx {
            val items = it.getAll("Item").associateBy { e -> e.id.localId }
            for (id in listOf(1L, 4L, 5L)) {
                val item = items.getValue(id) as YTDBVertexEntity
                assertEquals(
                    setOf("out_invoice?_link", "out_invoice?_link_v2_link"),
                    item.vertex.raw().getEdgeNames(Direction.OUT)
                )
                assertEquals(listOf("invoice?", "invoice?"), item.linkNames)
                assertEquals(2L, assertNotNull(item.getLink("invoice?")).id.localId)
            }
            assertEquals(3L, assertNotNull(items.getValue(4L).getLink(decoded)).id.localId)
        }
    }

    @Test
    fun `engine refuses hidden labels after schema creation`() {
        target.withTxSession {
            it.schema.createVertexClass("Item").setCustom("classId", "1")
            it.schema.createEdgeClass("~private_link")
        }
        target.withStoreTx {
            val first = it.newEntity("Item", 1)
            val second = it.newEntity("Item", 2)
            val failure = assertFailsWith<IllegalArgumentException> { first.addLink("~private", second) }
            assertContains(failure.message.orEmpty(), "~private_link")
        }
    }

    @Test
    fun `engine accepts bare blob field but refuses its generated size field`() {
        target.withTxSession { it.schema.createVertexClass("Item").setCustom("classId", "1") }
        target.withStoreTx {
            assertTrue(it.newEntity("Item", 1).setProperty("bill ", 1))
            val item = it.newEntity("Item", 2)
            val failure = assertFailsWith<IllegalArgumentException> {
                item.setBlob("bill ", byteArrayOf(1).inputStream())
            }
            assertContains(failure.message.orEmpty(), "_bill _blob_size")
        }
    }

    @Test
    fun `engine books incoming and outgoing adjacency fields`() {
        target.withTxSession { it.schema.createVertexClass("Item").setCustom("classId", "1") }
        target.withStoreTx {
            val entity = it.newEntity("Item", 1)
            for (name in listOf("in_booked", "out_booked")) {
                val error = assertFailsWith<IllegalArgumentException> { entity.setProperty(name, "replacementSecret") }
                assertContains(error.message.orEmpty(), "booked")
            }
            assertTrue(entity.setProperty("IN_allowed", 1))
        }
    }
}
