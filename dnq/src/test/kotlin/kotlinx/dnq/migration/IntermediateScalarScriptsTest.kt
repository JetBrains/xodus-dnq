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
import kotlinx.dnq.candidateRow
import kotlinx.dnq.candidateVertex
import kotlinx.dnq.candidateWrite
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

class IntermediateScalarScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    private val normalized = MigrationIntermediateScalar(PERSON, NORMALIZED, String::class)
    private val incompatible = MigrationIntermediateScalar(PERSON, NORMALIZED, Int::class)

    @Test
    fun directUpgradeRetriesBothScriptsAfterConsumerFailure() = upgrade(stepped = false)

    @Test
    fun steppedUpgradeKeepsCommittedProducerAfterConsumerFailure() = upgrade(stepped = true)

    @Test
    fun ordinalsSortBeforeValidationAndPreserveTypedReportingAndRetry() = upgrade(stepped = false, ordered = true)

    private fun upgrade(stepped: Boolean, ordered: Boolean = false) {
        val store = newStore()
        val entered = mutableListOf<String>()
        val reports = mutableListOf<String>()

        fun makeProducer(body: MigrationContext.() -> Unit): Migration =
            if (ordered) object : Migration {
                override val id = PRODUCER
                override val ordinal = Int.MIN_VALUE
                override val produces = normalized

                override fun MigrationContext.migrate() = body(this)
            } else MigrationScript(PRODUCER, produces = normalized, body = body)

        fun makeConsumer(body: MigrationContext.() -> Unit): MigrationScript =
            if (ordered) MigrationScript(CONSUMER, ordinal = Int.MAX_VALUE, consumes = normalized, body = body)
            else MigrationScript(CONSUMER, consumes = normalized, body = body)

        fun catalog(producer: Migration, consumer: Migration): ScalarMigrationScripts =
            ScalarMigrationScripts(if (ordered) listOf(consumer, producer) else listOf(producer, consumer))

        val producer = makeProducer {
            entered += PRODUCER
            rows(PERSON).forEach { row ->
                row.writeIntermediate(normalized, "${row.requireText(FIRST).trim()} ${row.requireText(LAST).trim()}")
            }
        }
        val failure = IllegalStateException("consumer rejected a row")
        fun consuming(failAfterWrite: Boolean) = makeConsumer {
            entered += CONSUMER
            rows(PERSON).forEach { row ->
                row.writeText(DISPLAY, row.requireIntermediate(normalized))
                if (failAfterWrite) throw failure
            }
        }
        val scripts = catalog(producer, consuming(false))
        store.open(create = false) {
            candidateRead { assertState(scripts, listOf(PRODUCER, CONSUMER), IntermediateScalarNeed.PRODUCE) }
            // Supply the compatible optional declaration that the runner's schema phase owns.
            candidateWrite { schema.getClass(PERSON).createProperty(NORMALIZED, PropertyType.STRING) }
            if (stepped) {
                candidateWrite { ScalarMigrationScripts(listOf(producer)).runPending(this, producerWrites) }
            }
            candidateWrite { schema.getClass(PERSON).createProperty(DISPLAY, PropertyType.STRING) }
        }
        val pending = if (stepped) listOf(CONSUMER) else listOf(PRODUCER, CONSUMER)
        val need = if (stepped) IntermediateScalarNeed.CONSUME else IntermediateScalarNeed.PRODUCE
        val writes = if (stepped) mapOf(PERSON to setOf(DISPLAY)) else mapOf(PERSON to setOf(NORMALIZED, DISPLAY))
        assertSame(failure, assertFailsWith<IllegalStateException> {
            store.open(create = false) {
                candidateRead { assertState(scripts, pending, need) }
                candidateWrite {
                    catalog(producer, consuming(true)).runPending(this, writes, reportFailure = reports::add)
                }
            }
        })
        assertEquals(listOf(PRODUCER, CONSUMER), entered)
        assertEquals(listOf(CONSUMER), reports)
        store.open(create = false) {
            candidateRead {
                assertState(scripts, pending, need)
                assertEquals(if (stepped) expected else absent, nameValues(NORMALIZED))
                assertEquals(absent, nameValues(DISPLAY))
            }
            candidateWrite {
                val tx = activeTransaction
                scripts.runPending(this, writes, reportFailure = reports::add)
                assertSame(tx, activeTransaction)
                assertState(scripts, emptyList(), IntermediateScalarNeed.RETAIN)
            }
        }
        assertEquals(listOf(PRODUCER, CONSUMER) + pending, entered)
        assertEquals(listOf(CONSUMER), reports)
        val replay = catalog(makeProducer { fail("producer replayed") }, makeConsumer { fail("consumer replayed") })
        store.open(create = false) {
            candidateRead {
                assertEquals(expected, nameValues(NORMALIZED))
                assertEquals(expected, nameValues(DISPLAY))
                assertState(replay, emptyList(), IntermediateScalarNeed.RETAIN)
            }
            candidateWrite { replay.runPending(this, emptyMap()) }
        }
    }

    @Test
    fun initialSkipsMakeOnlyARetentionClaimEvenWithoutAnInstalledField() {
        val scripts = ScalarMigrationScripts(listOf(
            MigrationScript(PRODUCER, produces = normalized) { fail("producer entered") },
            MigrationScript(CONSUMER, consumes = normalized) { fail("consumer entered") },
        ))
        assertEquals(listOf(IntermediateScalarPlan(normalized, IntermediateScalarNeed.RETAIN)), scripts.retainedIntermediates())
        val store = newStore(scripts)
        store.open(create = false) {
            candidateRead { assertState(scripts, emptyList(), IntermediateScalarNeed.RETAIN) }
            candidateWrite { scripts.runPending(this, emptyMap()) }
            candidateRead { assertNull(schema.getClass(PERSON).getProperty(NORMALIZED)) }
        }
    }

    @Test
    fun catalogRejectsConflictingTypesOrOwnersAndConsumerBeforeProducer() {
        val producer = MigrationScript(PRODUCER, produces = normalized) {}
        val consumer = MigrationScript(CONSUMER, consumes = normalized) {}
        assertFailsWith<IllegalArgumentException> { ScalarMigrationScripts(listOf(consumer, producer)) }
        assertFailsWith<IllegalArgumentException> {
            ScalarMigrationScripts(listOf(producer, MigrationScript(CONSUMER, consumes = incompatible) {}))
        }
        assertFailsWith<IllegalArgumentException> {
            ScalarMigrationScripts(listOf(producer, MigrationScript(CONSUMER, produces = normalized.copy(owner = PERSON.lowercase())) {}))
        }
    }

    @Test
    fun catalogRejectsConsumerOrderedBeforeItsProducerDespiteInputOrder() {
        val producer = MigrationScript(PRODUCER, ordinal = Int.MAX_VALUE, produces = normalized) { fail("producer entered") }
        val consumer = MigrationScript(CONSUMER, ordinal = Int.MIN_VALUE, consumes = normalized) { fail("consumer entered") }
        val failure = assertFailsWith<IllegalArgumentException> { ScalarMigrationScripts(listOf(producer, consumer)) }
        assertTrue(failure.message.orEmpty().contains("earlier producer"), failure.toString())
    }

    @Test
    fun caughtWrongRoleOwnerTypeOrOrdinaryNameAccessStillFailsTheRun() {
        val store = newStore()
        store.open(create = false) {
            candidateWrite {
                schema.getClass(PERSON).createProperty(NORMALIZED, PropertyType.STRING)
                candidateClass("Control", 2)
                candidateVertex("Control", 1)
            }
        }
        val invalid: List<MigrationRows.() -> Unit> = listOf(
            { rows(PERSON).first().requireIntermediate(normalized) },
            { rows("Control").single().writeIntermediate(normalized, "wrong row") },
            { rows(PERSON).first().writeIntermediate(incompatible, 42) },
            { rows(PERSON).first().writeText(NORMALIZED.uppercase(), "ordinary write") },
            { rows(PERSON).first().text(NORMALIZED) },
        )
        for (operation in invalid) {
            var caught: Throwable? = null
            val scripts = ScalarMigrationScripts(listOf(MigrationScript(PRODUCER, produces = normalized) {
                caught = assertFailsWith<IllegalArgumentException> { operation(this) }
            }))
            val failure = assertFailsWith<IllegalArgumentException> {
                store.open(create = false) { candidateWrite { scripts.runPending(this, producerWrites) } }
            }
            assertSame(assertNotNull(caught), failure)
        }
        val unapproved = ScalarMigrationScripts(listOf(MigrationScript(PRODUCER, produces = normalized) {
            rows(PERSON).first().writeIntermediate(normalized, "missing writable grant")
        }))
        store.open(create = false) {
            candidateWrite { assertFailsWith<IllegalArgumentException> { unapproved.runPending(this, emptyMap()) } }
            candidateRead {
                assertState(unapproved, listOf(PRODUCER), IntermediateScalarNeed.PRODUCE)
                assertEquals(absent, nameValues(NORMALIZED))
            }
        }
    }

    @Test
    fun inheritedIntermediateGuardsAreScopedToTheDeclaringHierarchy() = newStore().open(create = false) {
        val child = "IntermediateChild"
        val control = "IntermediateControl"
        candidateWrite {
            schema.getClass(PERSON).createProperty(NORMALIZED, PropertyType.STRING)
            candidateClass(child, 2, parent = PERSON)
            candidateClass(control, 3)
            schema.getClass(control).createProperty(NORMALIZED, PropertyType.STRING)
            candidateVertex(child, 3, "child").setProperty(NORMALIZED, "managed")
            candidateVertex(control, 1, "control").setProperty(NORMALIZED, "ordinary")
        }

        val writes = listOf(PERSON, child, control).associateWith { setOf(NORMALIZED) }
        fun rejects(case: String, consumer: Boolean = false, operation: (MigrationRow, MigrationRow) -> Unit) {
            var caught: IllegalArgumentException? = null
            val body: MigrationRows.() -> Unit = {
                val unrelated = rows(control).single()
                assertTrue(unrelated.has(NORMALIZED), case)
                assertEquals("ordinary", unrelated.requireText(NORMALIZED), case)
                unrelated.writeText(NORMALIZED, "must roll back")
                val inherited = rows(child).single()
                caught = assertFailsWith<IllegalArgumentException>(case) { operation(inherited, unrelated) }
            }
            val catalog = if (consumer) listOf(
                MigrationScript(PRODUCER, produces = normalized) {},
                MigrationScript(CONSUMER, consumes = normalized, body = body),
            ) else listOf(MigrationScript(PRODUCER, produces = normalized, body = body))
            val scripts = ScalarMigrationScripts(catalog)
            val failure = assertFailsWith<IllegalArgumentException>(case) {
                candidateWrite { scripts.runPending(this, writes) }
            }
            assertSame(assertNotNull(caught, case), failure, case)
            candidateRead {
                assertState(scripts, catalog.map { it.id }, IntermediateScalarNeed.PRODUCE)
                assertEquals("managed", candidateRow(child, "child").getProperty<String>(NORMALIZED), case)
                assertEquals("ordinary", candidateRow(control, "control").getProperty<String>(NORMALIZED), case)
            }
        }

        for (name in listOf(NORMALIZED, NORMALIZED.uppercase())) {
            rejects("ordinary has($name)") { inherited, _ -> inherited.has(name) }
            rejects("ordinary text($name)") { inherited, _ -> inherited.text(name) }
            rejects("ordinary write($name)") { inherited, _ -> inherited.writeText(name, "bypass") }
        }
        rejects("producer reads managed value") { inherited, _ -> inherited.requireIntermediate(normalized) }
        rejects("consumer writes managed value", consumer = true) { inherited, _ ->
            inherited.writeIntermediate(normalized, "wrong role")
        }
        rejects("typed write on unrelated row") { _, unrelated -> unrelated.writeIntermediate(normalized, "wrong owner") }
        rejects("typed read on unrelated row", consumer = true) { _, unrelated -> unrelated.requireIntermediate(normalized) }
    }

    @Test
    fun typedProducerRefusesIncompatibleInstalledStorageEvenWhenSlotIsGranted() {
        val store = newStore()
        store.open(create = false) {
            candidateWrite { schema.getClass(PERSON).createProperty(NORMALIZED, PropertyType.INTEGER) }
            val scripts = ScalarMigrationScripts(listOf(MigrationScript(PRODUCER, produces = normalized) {
                rows(PERSON).first().writeIntermediate(normalized, "not an integer")
            }))
            assertFailsWith<IllegalArgumentException> {
                candidateWrite { scripts.runPending(this, producerWrites) }
            }
            candidateRead {
                assertState(scripts, listOf(PRODUCER), IntermediateScalarNeed.PRODUCE)
                assertEquals(PropertyType.INTEGER, schema.getClass(PERSON).getProperty(NORMALIZED).type)
                assertEquals(absent, nameValues(NORMALIZED))
            }
        }
    }

    private fun newStore(initial: ScalarMigrationScripts = ScalarMigrationScripts(emptyList())) =
        RelationshipCandidateStore(disk.newFolder(), DISK).also { store ->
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
                    initial.initializeNewDatabase(this)
                }
            }
        }

    private fun DatabaseSessionEmbedded.nameValues(field: String): Map<Long, String?> =
        activeTransaction.query("select from $PERSON").use { rows ->
            rows.vertexStream().iterator().asSequence().associate {
                assertNotNull(it.getProperty<Long>("localEntityId")) to it.getProperty<String>(field)
            }
        }

    private fun DatabaseSessionEmbedded.assertState(
        scripts: ScalarMigrationScripts,
        pending: List<String>,
        need: IntermediateScalarNeed,
    ) {
        val state = scripts.readState(this)
        assertEquals(pending, state.pendingIds)
        assertEquals(listOf(IntermediateScalarPlan(normalized, need)), state.intermediates)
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
