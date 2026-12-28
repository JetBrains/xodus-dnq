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
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchemaEvolutionSelfLinkTest : SchemaEvolutionTestBase() {
    @Test
    fun installsDirectedSelfLinkOnPopulatedClassAndReopensCold() = isolated {
        install(PersonV1)
        val ids = start(CREATE_ONLY) { store ->
            store.transactional { listOf("Ada", "Bea").associateWith { PersonV1.new { code = it }.xdId } }
        }
        install(DirectedPerson)
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val people = DirectedPerson.all().toList().associateBy { it.code }
                assertEquals(ids, people.mapValues { it.value.xdId })
                assertTrue(people.values.all { it.peer == null })
                people.getValue("Ada").peer = people.getValue("Bea")
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val people = DirectedPerson.all().toList().associateBy { it.code }
                assertEquals(ids, people.mapValues { it.value.xdId })
                assertEquals(ids.getValue("Bea"), people.getValue("Ada").peer?.xdId)
                assertNull(people.getValue("Bea").peer)
            }
        }
        readDisk { session ->
            assertEquals("SelfPerson__peer_link", session.schema.getClass("SelfPerson").getProperty("out_SelfPerson__peer_link")?.linkedClass?.name)
            val rows = session.activeTransaction.query("select from SelfPerson").use { results ->
                results.vertexStream().iterator().asSequence().associate { vertex ->
                    checkNotNull(vertex.getProperty<String>("code")) to vertex.getVertices(Direction.OUT, "SelfPerson__peer_link")
                        .map { checkNotNull(it.getProperty<String>("code")) }
                }
            }
            assertEquals(mapOf("Ada" to listOf("Bea"), "Bea" to emptyList()), rows)
        }
    }

    @Test
    fun reciprocalSelfLinkSupportsReverseScriptAccessRepeatedDescriptorsAndColdReopen() = isolated {
        install(PersonV1)
        start(CREATE_ONLY) { store ->
            store.transactional { listOf("Ada", "Bea", "Cyd").forEach { PersonV1.new { code = it } } }
        }
        install(PairedPerson)
        val (next, previous) = bidirectional(optionalOne("SelfPerson", "next"), optionalOne("SelfPerson", "previous"))
        val (previousAgain, nextAgain) = bidirectional(optionalOne("SelfPerson", "previous"), optionalOne("SelfPerson", "next"))
        val script = MigrationScript("link-self-pair") {
            val people = rows("SelfPerson").associateBy { it.requireText("code") }
            people.getValue("Bea").setLink(previous, people.getValue("Ada"))
            assertEquals("Bea", people.getValue("Ada").linkedRow(next)?.requireText("code"))
            assertEquals("Ada", people.getValue("Bea").linkedRow(previousAgain)?.requireText("code"))
            people.getValue("Cyd").setLink(previousAgain, people.getValue("Bea"))
            assertEquals("Cyd", people.getValue("Bea").linkedRow(nextAgain)?.requireText("code"))
        }
        fun assertPairs() = start(OPEN_EXISTING, listOf(script)) { store ->
            store.transactional(readonly = true) {
                val people = PairedPerson.all().toList().associateBy { it.code }
                assertEquals(mapOf("Ada" to "Bea", "Bea" to "Cyd", "Cyd" to null),
                    people.mapValues { it.value.next?.code })
                assertEquals(mapOf("Ada" to null, "Bea" to "Ada", "Cyd" to "Bea"),
                    people.mapValues { it.value.previous?.code })
            }
        }
        assertPairs()
        assertPairs()
        readDisk { session ->
            assertEquals("SelfPerson__next_link", session.schema.getClass("SelfPerson").getProperty("out_SelfPerson__next_link")?.linkedClass?.name)
            assertEquals("SelfPerson__previous_link", session.schema.getClass("SelfPerson").getProperty("out_SelfPerson__previous_link")?.linkedClass?.name)
            assertEquals(emptyList(), ScalarMigrationScripts(listOf(script)).pendingIds(session))
        }
    }

    @Test
    fun refusesAmbiguousReciprocalSlotsOnTheSameClass() {
        assertFailsWith<IllegalArgumentException> {
            bidirectional(optionalOne("SelfPerson", "peer"), optionalOne("SelfPerson", "peer"))
        }
        assertFailsWith<IllegalArgumentException> {
            bidirectional(optionalOne("SelfPerson", "Peer"), optionalOne("SelfPerson", "peer"))
        }
    }

    class PersonV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PersonV1>("SelfPerson")
        var code by xdRequiredStringProp(indexed = false)
    }

    class DirectedPerson(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedPerson>("SelfPerson")
        var code by xdRequiredStringProp(indexed = false)
        var peer: DirectedPerson? by xdLink0_1(DirectedPerson)
    }

    class PairedPerson(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedPerson>("SelfPerson")
        var code by xdRequiredStringProp(indexed = false)
        var next: PairedPerson? by xdLink0_1(PairedPerson::previous)
        var previous: PairedPerson? by xdLink0_1(PairedPerson::next)
    }
}
