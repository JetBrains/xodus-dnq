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

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import kotlinx.dnq.RelationshipCandidateStore
import kotlinx.dnq.candidateClass
import kotlinx.dnq.candidateRead
import kotlinx.dnq.candidateVertex
import kotlinx.dnq.candidateWrite
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame

class IntermediateScalarScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    @Test fun directUpgradeRetriesBothScriptsAfterConsumerFailure() = upgrade(stepped = false)
    @Test fun steppedUpgradeKeepsCommittedProducerAfterConsumerFailure() = upgrade(stepped = true)
    @Test fun ordinalOrderAppliesBeforeExecutionAndSurvivesRetry() = upgrade(stepped = false, ordered = true)

    private fun upgrade(stepped: Boolean, ordered: Boolean = false) {
        val store = newStore()
        val entered = mutableListOf<String>()
        val reports = mutableListOf<String>()
        val producer = MigrationScript(PRODUCER, ordinal = if (ordered) 1 else 1000) {
            entered += PRODUCER
            query(PERSON).forEach { row ->
                row.setString(NORMALIZED, "${row.getStringNotNull(FIRST).trim()} ${row.getStringNotNull(LAST).trim()}")
            }
        }
        val failure = IllegalStateException("consumer rejected a row")
        fun consumer(reject: Boolean) = MigrationScript(CONSUMER, ordinal = if (ordered) 2 else 1000) {
            entered += CONSUMER
            query(PERSON).forEach { row ->
                row.setString(DISPLAY, row.getStringNotNull(NORMALIZED))
                if (reject) throw failure
            }
        }
        val scripts = ScalarMigrationScripts(if (ordered) listOf(consumer(false), producer) else listOf(producer, consumer(false)))
        store.open(create = false) {
            candidateWrite { schema.getClass(PERSON).createProperty(NORMALIZED, PropertyType.STRING) }
            if (stepped) candidateWrite { ScalarMigrationScripts(listOf(producer)).runPending(this, producerWrites) }
            candidateWrite { schema.getClass(PERSON).createProperty(DISPLAY, PropertyType.STRING) }
        }
        val pending = if (stepped) listOf(CONSUMER) else listOf(PRODUCER, CONSUMER)
        val writes = mapOf(PERSON to if (stepped) setOf(DISPLAY) else setOf(NORMALIZED, DISPLAY))
        assertSame(failure, assertFailsWith<IllegalStateException> {
            store.open(create = false) {
                candidateRead { assertEquals(pending, scripts.pendingIds(this)) }
                candidateWrite { ScalarMigrationScripts(listOf(producer, consumer(true))).runPending(this, writes, reportFailure = reports::add) }
            }
        })
        assertEquals(listOf(PRODUCER, CONSUMER), entered)
        assertEquals(listOf(CONSUMER), reports)
        store.open(create = false) {
            candidateRead {
                assertEquals(pending, scripts.pendingIds(this))
                assertEquals(if (stepped) expected else absent, nameValues(NORMALIZED))
                assertEquals(absent, nameValues(DISPLAY))
            }
            candidateWrite {
                val tx = activeTransaction
                scripts.runPending(this, writes, reportFailure = reports::add)
                assertSame(tx, activeTransaction)
                assertEquals(emptyList(), scripts.pendingIds(this))
            }
        }
        assertEquals(listOf(PRODUCER, CONSUMER) + pending, entered)
        assertEquals(listOf(CONSUMER), reports)
        store.open(create = false) {
            candidateRead {
                assertEquals(expected, nameValues(NORMALIZED))
                assertEquals(expected, nameValues(DISPLAY))
            }
            candidateWrite {
                ScalarMigrationScripts(listOf(
                    MigrationScript(PRODUCER, ordinal = if (ordered) 1 else 1000) { error("producer replayed") },
                    MigrationScript(CONSUMER, ordinal = if (ordered) 2 else 1000) { error("consumer replayed") },
                )).runPending(this, emptyMap())
            }
        }
    }

    @Test
    fun multipleWritersCanReplaceAndClearAnOrdinaryTemporaryValue() {
        val store = newStore()
        val scripts = ScalarMigrationScripts(listOf(
            MigrationScript("first writer") {
                query(PERSON).forEach { it.setString(NORMALIZED, it.getStringNotNull(FIRST).trim()) }
            },
            MigrationScript("second writer") {
                query(PERSON).forEach { it.setString(NORMALIZED, it.getStringNotNull(NORMALIZED).uppercase()) }
            },
            MigrationScript("consume and clear") {
                query(PERSON).forEach { row ->
                    row.setString(DISPLAY, row.getStringNotNull(NORMALIZED))
                    row.setString(NORMALIZED, null)
                    assertEquals(false, row.has(NORMALIZED))
                }
            },
        ))
        store.open(create = false) {
            candidateWrite {
                schema.getClass(PERSON).createProperty(NORMALIZED, PropertyType.STRING)
                schema.getClass(PERSON).createProperty(DISPLAY, PropertyType.STRING)
                scripts.runPending(this, mapOf(PERSON to setOf(NORMALIZED, DISPLAY)))
            }
        }
        store.open(create = false) {
            candidateRead {
                assertEquals(mapOf(1L to "ADA", 2L to "GRACE"), nameValues(DISPLAY))
                assertEquals(absent, nameValues(NORMALIZED))
                assertEquals(emptyList(), scripts.pendingIds(this))
            }
        }
    }

    private fun newStore() = RelationshipCandidateStore(disk.newFolder(), DISK).also { store ->
        store.open {
            candidateWrite {
                candidateClass(PERSON, 1)
                schema.getClass(PERSON).createProperty(FIRST, PropertyType.STRING)
                schema.getClass(PERSON).createProperty(LAST, PropertyType.STRING)
                listOf(Triple(1L, " Ada ", "Lovelace"), Triple(2L, "Grace", " Hopper ")).forEach { (id, first, last) ->
                    candidateVertex(PERSON, id).also { row ->
                        row.setProperty(FIRST, first)
                        row.setProperty(LAST, last)
                    }
                }
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
        }
    }

    private fun DatabaseSessionEmbedded.nameValues(field: String): Map<Long, String?> =
        activeTransaction.query("select from $PERSON").use { rows ->
            rows.vertexStream().iterator().asSequence().associate {
                assertNotNull(it.getProperty<Long>("localEntityId")) to it.getProperty<String>(field)
            }
        }

    private companion object {
        const val PERSON = "IntermediatePerson"
        const val FIRST = "firstName"
        const val LAST = "lastName"
        const val NORMALIZED = "normalizedName"
        const val DISPLAY = "displayName"
        const val PRODUCER = "normalize-names"
        const val CONSUMER = "populate-display-names"
        val expected = mapOf(1L to "Ada Lovelace", 2L to "Grace Hopper")
        val absent = mapOf(1L to null, 2L to null)
        val producerWrites = mapOf(PERSON to setOf(NORMALIZED))
    }
}
