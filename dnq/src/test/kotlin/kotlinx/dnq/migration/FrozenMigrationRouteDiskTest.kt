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

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrozenMigrationRouteDiskTest : SchemaEvolutionTestBase() {
    class RequiredEntry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredEntry>(ENTRY)
        var note by xdRequiredStringProp(indexed = false)
    }

    class OptionalEntry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalEntry>(ENTRY)
        var note by xdStringProp(indexed = false)
    }

    class Survivor(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Survivor>(SURVIVOR)
        var marker by xdRequiredStringProp(indexed = false)
    }

    class Contact(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Contact>(CONTACT)
        var memo by xdRequiredStringProp(indexed = false)
        var owner by xdLink0_1(Survivor)
    }

    @Test fun directRequiredOptionalRequiredWithRepair() = repairScalar(stepped = false)
    @Test fun steppedRequiredOptionalRequiredWithRepair() = repairScalar(stepped = true)

    private fun repairScalar(stepped: Boolean) = isolated {
        val id = seedEntry()
        val catalog = listOf(clearNote, repairNote)
        if (stepped) {
            install(OptionalEntry)
            start(MIGRATE_EXISTING, listOf(clearNote)) { store -> store.transactional(readonly = true) {
                val entry = OptionalEntry.all().toList().single()
                assertEquals(id, entry.xdId)
                assertNull(entry.note)
            } }
            assertScalarState(catalog, note = null, required = false, pending = listOf(repairNote.id))
        }
        install(RequiredEntry)
        for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
            start(mode, catalog) { store -> store.transactional(readonly = true) {
                val entry = RequiredEntry.all().toList().single()
                assertEquals(id, entry.xdId)
                assertEquals("repaired", entry.note)
            } }
        }
        assertScalarState(catalog, note = "repaired", required = true, pending = emptyList())
    }

    @Test
    fun directRequiredOptionalRequiredWithoutRepairRollsBack() = isolated {
        seedEntry()
        val catalog = listOf(clearNote, MigrationScript("observe-unrepaired-note") {
            assertNull(query(ENTRY).single().getString("note"))
        })
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertContains(failure.diagnostic(), "Required scalar $ENTRY.note missing or empty")
        assertScalarState(catalog, note = "original", required = true, pending = catalog.map { it.id })
    }

    @Test fun explicitDeleteWhileLinkedOnDirectUpgrade() = deleteContact(stepped = false)
    @Test fun explicitDeleteWhileLinkedOnSteppedUpgrade() = deleteContact(stepped = true)

    private fun deleteContact(stepped: Boolean) = isolated {
        val id = seedSurvivor()
        val catalog = listOf(createContact, removeContact)
        if (stepped) {
            install(Survivor, Contact)
            start(MIGRATE_EXISTING, listOf(createContact)) { store -> store.transactional(readonly = true) {
                val contact = Contact.all().toList().single()
                assertEquals(id, contact.owner?.xdId)
                assertEquals("created", contact.owner?.marker)
            } }
            install(Survivor)
        }
        for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
            start(mode, catalog) { store -> store.transactional(readonly = true) {
                val survivor = Survivor.all().toList().single()
                assertEquals(id, survivor.xdId)
                assertEquals("deleted", survivor.marker)
            } }
        }
        assertNoContact(catalog, marker = "deleted", pending = emptyList())
    }

    @Test
    fun automaticTemporaryCleanupStillRejectsALinkToTheSurvivor() = isolated {
        seedSurvivor()
        val catalog = listOf(createContact)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertContains(failure.diagnostic(), "Temporary $CONTACT still linked to surviving $SURVIVOR")
        assertNoContact(catalog, marker = "before", pending = catalog.map { it.id })
    }

    @Test
    fun explicitTemporaryDeletionProtectsBothEndpointBags() = isolated {
        seedSurvivor()
        val catalog = listOf(createContact, removeContact)
        for ((owner, bag) in listOf(CONTACT to "out_$OWNER_EDGE", SURVIVOR to "in_$OWNER_EDGE")) {
            val policy = MigrationCleanupPolicy(isClientProperty = { type, name -> type == owner && name == bag })
            val failure = rejectStart(MIGRATE_EXISTING, catalog, policy)
            assertContains(failure.diagnostic(), "Cannot delete client relationship: $OWNER_EDGE")
            assertNoContact(catalog, marker = "before", pending = catalog.map { it.id })
        }
    }

    @Test
    fun explicitTemporaryDeletionRollsBackWithTheBatch() = isolated {
        seedSurvivor()
        val abort = MigrationScript("abort-after-delete") {
            assertTrue(query(CONTACT).none())
            assertEquals("deleted", query(SURVIVOR).single().getStringNotNull("marker"))
            error("abort after linked temporary deletion")
        }
        val catalog = listOf(createContact, removeContact, abort)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertContains(failure.diagnostic(), "abort after linked temporary deletion")
        assertNoContact(catalog, marker = "before", pending = catalog.map { it.id })
    }

    private fun seedEntry() = run {
        install(RequiredEntry)
        start(CREATE_ONLY) { store -> store.transactional { RequiredEntry.new { note = "original" }.xdId } }
    }

    private fun seedSurvivor() = run {
        install(Survivor)
        start(CREATE_ONLY) { store -> store.transactional { Survivor.new { marker = "before" }.xdId } }
    }

    private fun assertScalarState(catalog: List<Migration>, note: String?, required: Boolean, pending: List<String>) =
        readDisk { db ->
            val field = db.schema.getClass(ENTRY).getProperty("note")
            assertEquals(required to required, field.isMandatory to field.isNotNull)
            db.activeTransaction.query("select from $ENTRY").use {
                assertEquals(note, it.toList().single().getProperty<String>("note"))
            }
            assertEquals(pending, ScalarMigrationScripts(catalog).pendingIds(db))
        }

    private fun assertNoContact(catalog: List<Migration>, marker: String, pending: List<String>) = readDisk { db ->
        assertNull(db.schema.getClass(CONTACT))
        assertNull(db.metadata.sequenceLibrary.getSequence(localEntityIdSequenceName(CONTACT)))
        assertNull(db.schema.getClass(OWNER_EDGE))
        assertNull(db.schema.getClass(SURVIVOR).getProperty("in_$OWNER_EDGE"))
        assertFalse(db.schema.indexExists("${OWNER_EDGE}_in_out_unique"))
        db.activeTransaction.query("select from $SURVIVOR").use { rows ->
            val survivor = rows.vertexStream().iterator().asSequence().single()
            assertEquals(marker, survivor.getProperty<String>("marker"))
            assertTrue(survivor.getVertices(Direction.IN, OWNER_EDGE).none())
        }
        assertEquals(pending, ScalarMigrationScripts(catalog).pendingIds(db))
    }

    private fun Throwable.diagnostic(): String = generateSequence(this) { it.cause }
        .joinToString(" | ") { "${it.javaClass.simpleName}: ${it.message}" }

    private companion object {
        const val ENTRY = "FrozenEntry"
        const val SURVIVOR = "FrozenSurvivor"
        const val CONTACT = "FrozenContact"
        const val OWNER_EDGE = "FrozenContact__owner_link"
        val ownerLink = link(CONTACT, "owner", SURVIVOR)

        val clearNote = MigrationScript("clear-note") {
            val row = query(ENTRY).single()
            assertEquals("original", row.getStringNotNull("note"))
            row.setString("note", null)
            assertNull(row.getString("note"))
        }
        val repairNote = MigrationScript("repair-note") {
            val row = query(ENTRY).single()
            assertNull(row.getString("note"))
            row.setString("note", "repaired")
        }
        val createContact = MigrationScript("create-linked-contact") {
            val survivor = query(SURVIVOR).single()
            val contact = create(CONTACT)
            contact.setString("memo", "contact")
            contact.setLink(ownerLink, survivor)
            assertEquals("before", contact.getLink(ownerLink)?.getStringNotNull("marker"))
            survivor.setString("marker", "created")
        }
        val removeContact = MigrationScript("delete-linked-contact") {
            val contact = query(CONTACT).single()
            val survivor = assertNotNull(contact.getLink(ownerLink))
            assertEquals("created", survivor.getStringNotNull("marker"))
            assertEquals("contact", contact.getStringNotNull("memo"))
            contact.delete()
            assertTrue(query(CONTACT).none())
            survivor.setString("marker", "deleted")
        }
    }
}
