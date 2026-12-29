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
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrozenReciprocalDeletionDiskTest : SchemaEvolutionTestBase() {
    class TeamV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TeamV1>(TEAM)
        var name by xdRequiredStringProp(indexed = false)
        val members: XdMutableQuery<SurvivorV1> by xdLink0_N(SurvivorV1::team)
    }

    class SurvivorV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<SurvivorV1>(SURVIVOR)
        var name by xdRequiredStringProp(indexed = false)
        var team: TeamV1? by xdLink0_1(TeamV1::members)
    }

    class TeamV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TeamV2>(TEAM)
        var name by xdRequiredStringProp(indexed = false)
        val members: XdMutableQuery<SurvivorV2> by xdLink0_N(SurvivorV2::team)
    }

    class SurvivorV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<SurvivorV2>(SURVIVOR)
        var name by xdRequiredStringProp(indexed = false)
        var team: TeamV2? by xdLink0_1(TeamV2::members)
        val contacts: XdMutableQuery<Contact> by xdLink0_N(Contact::owner)
    }

    class Contact(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Contact>(CONTACT)
        var name by xdRequiredStringProp(indexed = false)
        var owner: SurvivorV2? by xdLink0_1(SurvivorV2::contacts)
    }

    class TeamV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TeamV3>(TEAM)
        var name by xdRequiredStringProp(indexed = false)
        val members: XdMutableQuery<SurvivorV3> by xdLink0_N(SurvivorV3::team)
    }

    class SurvivorV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<SurvivorV3>(SURVIVOR)
        var name by xdRequiredStringProp(indexed = false)
        var team: TeamV3? by xdLink0_1(TeamV3::members)
        var home: TeamV3 by xdLink1(TeamV3)
    }

    @Test fun directTemporaryReciprocalDeletionAndRetry() = scenario(stepped = false)
    @Test fun steppedDurableReciprocalDeletionAndRetry() = scenario(stepped = true)

    private fun scenario(stepped: Boolean) = isolated {
        install(TeamV1, SurvivorV1)
        val ids = start(CREATE_ONLY) { store -> store.transactional {
            val alpha = TeamV1.new { name = "alpha" }
            val beta = TeamV1.new { name = "beta" }
            mapOf(
                "alice" to SurvivorV1.new { name = "alice"; team = alpha }.xdId,
                "bob" to SurvivorV1.new { name = "bob"; team = beta }.xdId,
            )
        } }
        val catalog = listOf(createContact, deleteAndAssignHome)
        if (stepped) {
            install(TeamV2, SurvivorV2, Contact)
            start(MIGRATE_EXISTING, listOf(createContact)) { store -> store.transactional(readonly = true) {
                val alice = SurvivorV2.all().toList().single { it.name == "alice" }
                assertEquals(ids.getValue("alice"), alice.xdId)
                assertEquals("alpha", alice.team?.name)
                assertEquals(listOf("temporary"), alice.contacts.toList().map { it.name })
                assertEquals(alice.xdId, Contact.all().toList().single().owner?.xdId)
                assertEquals("bob", TeamV2.all().toList().single { it.name == "beta" }.members.toList().single().name)
            } }
            assertCold(catalog, ids.keys, listOf(deleteAndAssignHome.id), hasContact = true, hasHome = false)
        }
        install(TeamV3, SurvivorV3)
        val abort = MigrationScript("abort-after-reciprocal-contact-deletion") {
            assertTrue(query(CONTACT).none())
            val alice = query(SURVIVOR).single { it.getStringNotNull("name") == "alice" }
            assertEquals(emptyList(), alice.getLinks(contactEnds.right))
            assertNotNull(alice.getLink(home))
            error("abort after reciprocal contact deletion")
        }
        val failedCatalog = catalog + abort
        val failure = rejectStart(MIGRATE_EXISTING, failedCatalog)
        assertContains(failure.description(), "abort after reciprocal contact deletion")
        assertCold(failedCatalog, ids.keys,
            if (stepped) listOf(deleteAndAssignHome.id, abort.id) else failedCatalog.map { it.id },
            hasContact = stepped, hasHome = false)

        for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
            start(mode, catalog) { store -> store.transactional(readonly = true) {
                val survivors = SurvivorV3.all().toList().associateBy { it.name }
                assertEquals(ids, survivors.mapValues { it.value.xdId })
                assertEquals(mapOf("alice" to "alpha", "bob" to "beta"),
                    survivors.mapValues { it.value.team?.name })
                assertEquals(mapOf("alice" to "alpha", "bob" to "beta"),
                    survivors.mapValues { it.value.home.name })
                assertEquals(mapOf("alpha" to listOf("alice"), "beta" to listOf("bob")),
                    TeamV3.all().toList().associate { it.name to it.members.toList().map { member -> member.name } })
            } }
        }
        assertCold(catalog, ids.keys, emptyList(), hasContact = false, hasHome = true)
    }

    private fun assertCold(
        catalog: List<Migration>, names: Set<String>, pending: List<String>, hasContact: Boolean, hasHome: Boolean,
    ) = readDisk { db ->
        assertEquals(pending, ScalarMigrationScripts(catalog).pendingIds(db))
        assertEquals(hasContact, db.schema.getClass(CONTACT) != null)
        assertEquals(hasContact, db.metadata.sequenceLibrary.getSequence(localEntityIdSequenceName(CONTACT)) != null)
        assertEquals(hasContact, db.schema.getClass(CONTACT_EDGE) != null)
        assertEquals(hasContact, db.schema.getClass(SURVIVOR_CONTACT_EDGE) != null)
        if (!hasContact) {
            assertNull(db.schema.getClass(SURVIVOR).getProperty("in_$CONTACT_EDGE"))
            assertNull(db.schema.getClass(SURVIVOR).getProperty("out_$SURVIVOR_CONTACT_EDGE"))
            for (edge in listOf(CONTACT_EDGE, SURVIVOR_CONTACT_EDGE)) {
                assertNull(db.sharedContext.indexManager.getIndex(db, "${edge}_in_out_unique"))
            }
        }
        db.activeTransaction.query("select from $SURVIVOR").use { rows ->
            val survivors = rows.vertexStream().iterator().asSequence().associateBy { it.getProperty<String>("name") }
            assertEquals(names, survivors.keys)
            for ((name, survivor) in survivors) {
                val team = survivor.getVertices(Direction.OUT, TEAM_EDGE).single()
                assertEquals(if (name == "alice") "alpha" else "beta", team.getProperty<String>("name"))
                assertEquals(listOf(name), team.getVertices(Direction.OUT, TEAM_MEMBERS_EDGE)
                    .map { it.getProperty<String>("name") })
                assertEquals(if (hasHome) 1 else 0, survivor.getVertices(Direction.OUT, HOME_EDGE).count())
                if (hasHome) assertEquals(team.identity, survivor.getVertices(Direction.OUT, HOME_EDGE).single().identity)
                assertEquals(if (hasContact && name == "alice") 1 else 0,
                    survivor.getVertices(Direction.IN, CONTACT_EDGE).count())
                assertEquals(if (hasContact && name == "alice") 1 else 0,
                    survivor.getVertices(Direction.OUT, SURVIVOR_CONTACT_EDGE).count())
            }
        }
        if (hasContact) {
            db.activeTransaction.query("select from $CONTACT").use { rows ->
                val contact = rows.vertexStream().iterator().asSequence().single()
                assertEquals("temporary", contact.getProperty<String>("name"))
                assertEquals("alice", contact.getVertices(Direction.OUT, CONTACT_EDGE).single().getProperty<String>("name"))
                assertEquals("alice", contact.getVertices(Direction.IN, SURVIVOR_CONTACT_EDGE).single()
                    .getProperty<String>("name"))
            }
        }
    }

    private fun Throwable.description(): String = generateSequence(this) { it.cause }
        .joinToString(" | ") { "${it.javaClass.simpleName}: ${it.message}" }

    private companion object {
        const val TEAM = "ReciprocalTeam"
        const val SURVIVOR = "ReciprocalSurvivor"
        const val CONTACT = "ReciprocalContact"
        const val TEAM_EDGE = "ReciprocalSurvivor__team_link"
        const val TEAM_MEMBERS_EDGE = "ReciprocalTeam__members_link"
        const val HOME_EDGE = "ReciprocalSurvivor__home_link"
        const val CONTACT_EDGE = "ReciprocalContact__owner_link"
        const val SURVIVOR_CONTACT_EDGE = "ReciprocalSurvivor__contacts_link"
        val team = link(SURVIVOR, "team") opposite links(TEAM, "members")
        val contactEnds = link(CONTACT, "owner") opposite links(SURVIVOR, "contacts")
        val home = link(SURVIVOR, "home", TEAM)

        val createContact = MigrationScript("create-reciprocal-contact") {
            val alice = query(SURVIVOR).single { it.getStringNotNull("name") == "alice" }
            val contact = create(CONTACT).apply { setString("name", "temporary") }
            contact.setLink(contactEnds.left, alice)
            assertEquals(listOf(contact.localId), alice.getLinks(contactEnds.right).map { it.localId })
            assertEquals(listOf("alice"), query(TEAM).single { it.getStringNotNull("name") == "alpha" }
                .getLinks(team.right).map { it.getStringNotNull("name") })
        }
        val deleteAndAssignHome = MigrationScript("delete-reciprocal-contact-and-assign-home") {
            val contact = query(CONTACT).single()
            val alice = assertNotNull(contact.getLink(contactEnds.left))
            assertEquals("alice", alice.getStringNotNull("name"))
            contact.delete()
            assertTrue(query(CONTACT).none())
            assertEquals(emptyList(), alice.getLinks(contactEnds.right))
            for (survivor in query(SURVIVOR)) {
                val existingTeam = assertNotNull(survivor.getLink(team.left))
                survivor.setLink(home, existingTeam)
                assertEquals(existingTeam.localId, survivor.getLink(home)?.localId)
            }
        }
    }
}
