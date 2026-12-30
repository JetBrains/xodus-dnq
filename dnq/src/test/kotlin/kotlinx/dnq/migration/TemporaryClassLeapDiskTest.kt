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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdIntProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TemporaryClassLeapDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun directLeapPurgesCreatedContactsAndFailedConsumerCanRetryWithoutReplay() = isolated {
        seedPeople()
        install(Person, Customer)
        val produced = mutableListOf<Long>()
        val consumed = mutableListOf<Long>()
        var producerRuns = 0
        var consumerRuns = 0
        val failureScripts = scripts(produced, consumed, afterProduce = { producerRuns++ },
            afterConsume = { consumerRuns++ }, failConsumer = true)
        rejectStart(MIGRATE_EXISTING, failureScripts)
        assertEquals(1, producerRuns)
        assertEquals(1, consumerRuns)
        assertEquals(2, produced.distinct().size)
        assertEquals(produced.toSet(), consumed.toSet())
        readDisk { session ->
            session.assertNoContactStorage()
            assertEquals(0L, session.countClass("Customer", false))
            assertEquals(people, session.people())
            assertEquals(listOf("make-contacts", "consume-contacts"),
                ScalarMigrationScripts(failureScripts).pendingIds(session))
        }

        val committedScripts = scripts(produced, consumed, afterProduce = { producerRuns++ },
            afterConsume = { consumerRuns++ })
        start(MIGRATE_EXISTING, committedScripts) { store ->
            assertEquals(expectedCustomers, store.transactional(readonly = true) {
                Customer.all().toList().associate { assertNotNull(it.name) to it.score }
            })
        }
        assertEquals(2, producerRuns)
        assertEquals(2, consumerRuns)
        assertEquals(produced.toSet(), consumed.toSet())
        readDisk { session ->
            session.assertNoContactStorage()
            assertEquals(people, session.people())
            assertEquals(emptyList(), ScalarMigrationScripts(committedScripts).pendingIds(session))
        }
        start(OPEN_EXISTING, committedScripts) { store ->
            assertEquals(expectedCustomers, store.transactional(readonly = true) {
                Customer.all().toList().associate { assertNotNull(it.name) to it.score }
            })
        }
        assertEquals(2, producerRuns)
        assertEquals(2, consumerRuns)
        readDisk { it.assertNoContactStorage() }
    }

    @Test
    fun steppedUpgradeRetainsHistoricalContactsOnRejectionUntilScriptsDeleteThem() = isolated {
        seedPeople()
        install(Person, Contact)
        val produced = mutableListOf<Long>()
        val consumed = mutableListOf<Long>()
        var producerRuns = 0
        var consumerRuns = 0
        val scripts = scripts(produced, consumed, afterProduce = { producerRuns++ },
            afterConsume = { consumerRuns++ })
        start(MIGRATE_EXISTING, scripts.take(1)) { store ->
            assertEquals(expectedCustomers, store.transactional(readonly = true) {
                Contact.all().toList().associate { assertNotNull(it.name) to it.score }
            })
        }
        assertEquals(1, producerRuns)
        val historical = readDisk { session -> session.contacts() }
        assertEquals(produced.toSet(), historical.map { it.id }.toSet())

        install(Person, Customer)
        val refusal = rejectStart(MIGRATE_EXISTING, scripts)
        assertTrue(generateSequence(refusal) { it.cause }.any { it.message.orEmpty().contains("Contact") }, "$refusal")
        assertEquals(1, producerRuns)
        assertEquals(1, consumerRuns)
        assertEquals(historical.map { it.id }.toSet(), consumed.toSet())
        readDisk { session ->
            assertEquals(historical, session.contacts())
            assertNotNull(session.schema.getClass("Contact"))
            assertEquals(0L, session.countClass("Customer", false))
            assertEquals(people, session.people())
            assertEquals(listOf("consume-contacts"), ScalarMigrationScripts(scripts).pendingIds(session))
        }

        val deletingScripts = scripts(produced, consumed, afterProduce = { producerRuns++ },
            afterConsume = { consumerRuns++ }, deleteContacts = true)
        start(MIGRATE_EXISTING, deletingScripts) { store ->
            assertEquals(expectedCustomers, store.transactional(readonly = true) {
                Customer.all().toList().associate { assertNotNull(it.name) to it.score }
            })
        }
        assertEquals(1, producerRuns)
        assertEquals(2, consumerRuns)
        readDisk { session ->
            session.assertNoContactStorage()
            assertEquals(people, session.people())
            assertEquals(emptyList(), ScalarMigrationScripts(deletingScripts).pendingIds(session))
        }
        start(OPEN_EXISTING, deletingScripts) { store ->
            assertEquals(expectedCustomers, store.transactional(readonly = true) {
                Customer.all().toList().associate { assertNotNull(it.name) to it.score }
            })
        }
        assertEquals(1, producerRuns)
        assertEquals(2, consumerRuns)
        readDisk { it.assertNoContactStorage() }
    }

    @Test
    fun directUpgradeCanUseTheSameExplicitDeletionAsASteppedUpgrade() = isolated {
        seedPeople()
        install(Person, Customer)
        val catalog = scripts(mutableListOf(), mutableListOf(), {}, {}, deleteContacts = true)
        start(MIGRATE_EXISTING, catalog) { store ->
            assertEquals(expectedCustomers, store.transactional(readonly = true) {
                Customer.all().toList().associate { assertNotNull(it.name) to it.score }
            })
        }
        readDisk { it.assertNoContactStorage() }
    }

    @Test
    fun aTemporaryFieldCannotChangeTypeAcrossRowsOrScripts() = isolated {
        seedPeople()
        val populate = MigrationScript("stage") {
            assertTrue(query("Contact").none())
            create("Contact").set("rank", Int::class, 1)
        }
        val mismatch = MigrationScript("mismatch") { create("Contact").setString("rank", "one") }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(populate, mismatch))
        assertTrue("Contact.rank" in failure.message.orEmpty(), "$failure")
        readDisk { session ->
            session.assertNoContactStorage()
            assertEquals(listOf("stage", "mismatch"), ScalarMigrationScripts(listOf(populate, mismatch)).pendingIds(session))
        }
    }

    @Test
    fun intermediateSetsKeepTheirElementTypeAcrossScriptsEvenAfterClear() = isolated {
        seedPeople()
        val producer = MigrationScript("stage-sets") {
            create("Contact").apply {
                setIntSet("ranks", setOf(1))
                removeInt("ranks", 1)
                setBooleanSet("flags", setOf(false, true))
                addByte("grades", Byte.MIN_VALUE)
                setShortSet("levels", setOf(Short.MAX_VALUE))
                addLong("times", Long.MAX_VALUE)
                setFloatSet("ratios", setOf(0.25f))
                addDouble("weights", 1.5)
            }
        }
        val invalid = MigrationScript("consume-sets") { create("Contact").addLong("ranks", 2L) }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(producer, invalid))
        assertTrue("Contact.ranks" in failure.message.orEmpty(), "$failure")
        readDisk { it.assertNoContactStorage() }

        val consumer = MigrationScript(invalid.id) {
            val contact = query("Contact").single()
            assertFalse(contact.has("ranks"))
            assertTrue(contact.addToSet("ranks", Int::class, 2))
            assertEquals(setOf(2), contact.getIntSet("ranks"))
            assertEquals(setOf(false, true), contact.getBooleanSet("flags"))
            assertEquals(setOf(Byte.MIN_VALUE), contact.getByteSet("grades"))
            assertEquals(setOf(Short.MAX_VALUE), contact.getShortSet("levels"))
            assertEquals(setOf(Long.MAX_VALUE), contact.getLongSet("times"))
            assertEquals(setOf(0.25f), contact.getFloatSet("ratios"))
            assertEquals(setOf(1.5), contact.getDoubleSet("weights"))
        }
        start(MIGRATE_EXISTING, listOf(producer, consumer)) { }
        readDisk { it.assertNoContactStorage() }
    }

    private fun seedPeople() {
        install(Person)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Person.new { name = "Ada" }
                Person.new { name = "Grace" }
            }
        }
    }

    private fun scripts(
        produced: MutableList<Long>,
        consumed: MutableList<Long>,
        afterProduce: () -> Unit,
        afterConsume: () -> Unit,
        failConsumer: Boolean = false,
        deleteContacts: Boolean = false,
    ): List<Migration> = listOf(
        MigrationScript("make-contacts") {
            produced.clear()
            query("Person", polymorphic = false).forEach { person ->
                val contact = create("Contact")
                produced += contact.localId
                contact.setString("name", person.getStringNotNull("name"))
                contact.set("score", Int::class, scores.getValue(person.getStringNotNull("name")))
            }
            assertEquals(2, produced.distinct().size)
            afterProduce()
        },
        MigrationScript("consume-contacts") {
            consumed.clear()
            val sourceNames = query("Person", polymorphic = false).map { it.getStringNotNull("name") }.toSet()
            val contacts = query("Contact", polymorphic = false).toList()
            assertEquals(sourceNames, contacts.map { it.getStringNotNull("name") }.toSet())
            assertEquals(2, contacts.size)
            contacts.forEach { contact ->
                consumed += contact.localId
                assertTrue(contact.localId >= 0)
                val name = contact.getStringNotNull("name")
                val score = assertNotNull(contact.get("score", Int::class))
                assertEquals(scores.getValue(name), score)
                create("Customer").also { customer ->
                    customer.setString("name", name)
                    customer.set("score", Int::class, score)
                }
                if (deleteContacts) contact.delete()
            }
            assertEquals(2, consumed.distinct().size)
            afterConsume()
            if (failConsumer) error("Consumer failed after creating customers")
        },
    )

    private data class ContactSnapshot(val id: Long, val name: String, val score: Int)

    private fun DatabaseSessionEmbedded.contacts(): List<ContactSnapshot> =
        activeTransaction.query("select from Contact").use { result ->
            result.vertexStream().iterator().asSequence().map { row ->
                ContactSnapshot(assertNotNull(row.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
                    assertNotNull(row.getProperty<String>("name")), assertNotNull(row.getProperty<Int>("score")))
            }.sortedBy { it.id }.toList()
        }

    private fun DatabaseSessionEmbedded.people(): Set<String> =
        activeTransaction.query("select from Person").use { result ->
            result.vertexStream().iterator().asSequence().map { assertNotNull(it.getProperty<String>("name")) }.toSet()
        }

    private fun DatabaseSessionEmbedded.assertNoContactStorage() {
        assertNull(schema.getClass("Contact"))
        assertNull(metadata.sequenceLibrary.getSequence(localEntityIdSequenceName("Contact")))
        assertFalse(schema.indexExists(legacyIndexName("Contact", setOf(LOCAL_ENTITY_ID_PROPERTY_NAME), false)))
        assertFalse(sharedContext.indexManager.getIndexes(this).any { it.definition?.className == "Contact" })
        activeTransaction.query("select from V").use { result ->
            assertFalse(result.vertexStream().iterator().asSequence().any { it.schemaClassName == "Contact" })
        }
    }

    class Person(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Person>()
        var name by xdStringProp()
    }

    class Contact(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Contact>()
        var name by xdStringProp()
        var score by xdIntProp()
    }

    class Customer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Customer>()
        var name by xdStringProp()
        var score by xdIntProp()
    }

    private companion object {
        val scores = mapOf("Ada" to 17, "Grace" to 23)
        val people = scores.keys
        val expectedCustomers = scores
    }
}
