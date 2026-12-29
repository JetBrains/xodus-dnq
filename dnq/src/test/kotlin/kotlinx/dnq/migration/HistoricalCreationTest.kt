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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.*
import kotlinx.dnq.XdModel
import kotlinx.dnq.migration.HistoricalCreation.Counter
import kotlinx.dnq.migration.HistoricalCreation.Type
import kotlinx.dnq.migration.HistoricalScriptFixture.Row
import kotlinx.dnq.migration.HistoricalScriptFixture.Scan
import kotlinx.dnq.migration.HistoricalScriptFixture.ValueType
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class HistoricalCreationTest {
    @Rule @JvmField
    val disk = historicalDisk()

    @Test
    fun callerRollbackKeepsOnlyCounterSetupAndGaps() = allocation(retry = false)

    @Test
    fun sameManagerRetryUsesOriginalCountersAndCommitsOnlySecondAttempt() = allocation(retry = true)

    private fun allocation(retry: Boolean) = disk.withHistoricalStore(seed = { seed() }, work = { store ->
        val first = attempt(store, null)
        if (retry) attempt(store, first) else first
    }) { expected -> assertEquals(expected, snapshot()) }

    private fun attempt(store: YTDBPersistentEntityStore, previous: Snapshot?): Snapshot {
        val tx = store.beginTransaction() as YTDBStoreTransactionImpl
        val session = tx.activeYtdbSession()
        val native = session.activeTransaction
        val operation = native.atomicOperation
        val before = session.snapshot()
        val retry = previous != null
        if (retry) assertEquals(previous, before)
        assertEquals(original, before.data)
        assertEquals(initialTypes, before.classes)
        val firstClass = if (retry) 44 else 42
        val firstLocal = if (retry) 2L else 0L
        val otherLocal = if (retry) 1L else 0L
        val sourceLocal = if (retry) 9L else 8L
        val expectedClasses = initialTypes + mapOf(DRAFT to firstClass, OTHER to firstClass + 1)
        val expected = mapOf(
            row(SOURCE, 0, "pending"), row(CONTROL, 0, "control"), row(SOURCE, sourceLocal, "new source"),
            row(DRAFT, firstLocal, "copied"), row(DRAFT, firstLocal + 1, "second"), row(OTHER, otherLocal, "other"),
        )
        val expectedCounters = mapOf(GLOBAL to firstClass + 1L, local(DRAFT) to firstLocal + 1,
            local(OTHER) to otherLocal, local(SOURCE) to sourceLocal)
        val setup = mutableListOf<Map<String, Long>>()
        val creation = HistoricalCreation(mapOf(
            SOURCE to Type(40, before.counter(local(SOURCE), sourceLocal - 1)),
            DRAFT to Type(null, before.counter(local(DRAFT), firstLocal - 1)),
            OTHER to Type(null, before.counter(local(OTHER), otherLocal - 1)),
        ), before.counter(GLOBAL, firstClass - 1L)) { s, names ->
            setup += names
            s.createSequencesIfAbsent(names)
        }
        val engine = HistoricalScriptFixture(mapOf(DRAFT to text, OTHER to text), creation = creation)
        val entered = mutableListOf<Int>()
        lateinit var delayed: Scan
        lateinit var copy: List<Row>
        lateinit var iterator: Iterator<Row>
        lateinit var first: Row
        lateinit var scope: HistoricalScriptFixture.Scope
        engine.run(tx, writes, listOf({
            entered += 1
            scope = this
            val source = query(SOURCE, false).single()
            val type = source.getStringNotNull(NAME)
            assertEquals(DRAFT, type)
            assertNull(XdModel[type])
            source.setString(NAME, "pending")
            delayed = query(type)
            assertEquals(0, delayed.count())
            first = create(type)
            assertEquals(firstLocal, first.localId)
            assertFalse(first.has(NAME))
            assertEquals(mapOf(LOCAL to firstLocal), session.snapshot().data.getValue(type to firstLocal))
            first.setString(NAME, "initial")
            copy = delayed.toList()
            assertEquals(listOf(firstLocal), copy.map { it.localId })
            assertEquals(1, delayed.count())
            create(type).setString(NAME, "second")
            // A second new type needs its first counter after the caller has already made schema changes.
            create(OTHER).setString(NAME, "other")
            create(SOURCE).setString(NAME, "new source")
        }, {
            entered += 2
            val matches = query(DRAFT, false).filter { it.localId == firstLocal }
            assertEquals("initial", matches.single().getStringNotNull(NAME))
            matches.single().setString(NAME, "copied")
            assertEquals("copied", first.getStringNotNull(NAME))
            assertEquals("copied", copy.single().getStringNotNull(NAME))
            assertTrue(query(DRAFT, false).none { it.localId == firstLocal + 2 })
            assertEquals("other", query(OTHER, false).single { it.localId == otherLocal }.getStringNotNull(NAME))
            assertEquals("new source", query(SOURCE, false).single { it.localId == sourceLocal }.getStringNotNull(NAME))
            assertEquals(2, delayed.count())
            assertEquals(setOf(firstLocal, firstLocal + 1), delayed.map { it.localId }.toSet())
            iterator = delayed.iterator()
        }), { error("Unexpected failure at $it") })
        assertEquals(listOf(1, 2), entered)
        assertEquals(if (retry) emptyList() else listOf(mapOf(local(DRAFT) to -1L, GLOBAL to 41L),
            mapOf(local(OTHER) to -1L)), setup)
        assertSame(tx, store.getCurrentTransaction())
        assertSame(native, session.activeTransaction)
        assertSame(operation, session.effectiveReadAtomicOperation)
        val pending = session.snapshot()
        assertEquals(expectedClasses, pending.classes)
        assertEquals(expected, pending.data)
        for (type in listOf(DRAFT, OTHER)) {
            val cls = session.schema.getClass(type)
            assertEquals(listOf("V"), cls.superClassesNames)
            assertEquals(PropertyType.LONG, cls.getProperty(LOCAL).type)
        }
        val independent = session.committed()
        assertEquals(before.copy(counters = independent.counters), independent)
        assertEquals(expectedCounters, independent.counters.mapValues { it.value.high })
        for ((key, old) in before.counters) assertEquals(old.rid, independent.counters.getValue(key).rid)
        if (retry) tx.commit() else tx.abort()
        val replacement = store.beginTransaction() as YTDBStoreTransactionImpl
        try {
            assertFailsWith<IllegalStateException> { delayed.count() }
            assertFailsWith<IllegalStateException> { iterator.hasNext() }
            assertFailsWith<IllegalStateException> { iterator.next() }
            assertFailsWith<IllegalStateException> { copy.single().localId }
            assertFailsWith<IllegalStateException> { first.setString(NAME, "expired") }
            assertFailsWith<IllegalStateException> { scope.create(DRAFT) }
            val committed = replacement.activeYtdbSession().snapshot()
            assertEquals(if (retry) expected else original, committed.data)
            assertEquals(if (retry) expectedClasses else initialTypes, committed.classes)
            assertEquals(independent.counters, committed.counters)
            for ((key, rid) in before.rids) assertEquals(rid, committed.rids[key])
            return committed
        } finally {
            replacement.abort()
        }
    }

    @Test
    fun caughtFailureBeforeIdentityAssignmentLeavesPartialVertexForCallerRollback() =
        disk.withHistoricalStore(seed = { seed() }, work = { store ->
            val tx = store.beginTransaction() as YTDBStoreTransactionImpl
            val session = tx.activeYtdbSession()
            val baseline = session.snapshot()
            val operation = session.activeTransaction.atomicOperation
            val originalError = IllegalStateException("after vertex, before identity")
            val stack = originalError.stackTrace.toList()
            val entered = mutableListOf<Int>()
            val reports = mutableListOf<Int>()
            var caught: Throwable? = null
            var rejected: Throwable? = null
            val facts = HistoricalCreation(mapOf(DRAFT to Type(null, Counter(-1, null))), Counter(41, null),
                DatabaseSessionEmbedded::createSequencesIfAbsent)
            val engine = HistoricalScriptFixture(creation = facts) { throw originalError }
            val failure = assertFailsWith<IllegalStateException> {
                engine.run(tx, writes, listOf({
                    entered += 1
                    caught = runCatching { create(DRAFT) }.exceptionOrNull()
                    rejected = runCatching { query(SOURCE).count() }.exceptionOrNull()
                }, { entered += 2 }), { reports += it; error("reporter error") })
            }
            assertSame(originalError, caught)
            assertSame(caught, failure)
            assertEquals(stack, failure.stackTrace.toList())
            assertIs<IllegalStateException>(rejected)
            assertEquals(listOf(1), reports)
            assertEquals(listOf(1), entered)
            assertSame(tx, store.getCurrentTransaction())
            assertSame(operation, session.effectiveReadAtomicOperation)
            val partial = session.snapshot()
            assertEquals(initialTypes + (DRAFT to 42), partial.classes)
            assertEquals(original + ((DRAFT to null) to emptyMap()), partial.data)
            val committed = session.committed()
            assertEquals(baseline.copy(counters = committed.counters), committed)
            assertEquals(mapOf(local(SOURCE) to 7L, GLOBAL to 42L, local(DRAFT) to 0L),
                committed.counters.mapValues { it.value.high })
            tx.abort()
            committed
        }) { expected -> assertEquals(expected, snapshot()) }

    @Test
    fun createdIdentityCannotBeReboundToAnotherRow() = disk.withHistoricalStore(seed = { seed() }, work = { store ->
        val tx = store.beginTransaction() as YTDBStoreTransactionImpl
        val session = tx.activeYtdbSession()
        val baseline = session.snapshot()
        val creation = HistoricalCreation(mapOf(SOURCE to Type(40, baseline.counter(local(SOURCE), 7))))
        val entries = mutableListOf<Int>()
        val reports = mutableListOf<Int>()
        var refusal: Throwable? = null
        val failure = assertFailsWith<IllegalArgumentException> {
            HistoricalScriptFixture(creation = creation).run(tx, mapOf(SOURCE to setOf(LOCAL)), listOf({
                entries += 1
                val row = create(SOURCE)
                assertEquals(8L, row.localId)
                refusal = runCatching { row.set(LOCAL, Long::class, 0L) }.exceptionOrNull()
            }, { entries += 2 }), { reports += it })
        }
        assertSame(refusal, failure)
        assertEquals(listOf(1), entries)
        assertEquals(listOf(1), reports)
        assertEquals(original + ((SOURCE to 8L) to mapOf(LOCAL to 8L)), session.snapshot().data)
        tx.abort()
        baseline.copy(counters = mapOf(local(SOURCE) to baseline.counter(local(SOURCE), 8)))
    }) { expected -> assertEquals(expected, snapshot()) }

    @Test
    fun unsafeIdentityInputsNeverAdvanceOrSetUpCounters() = disk.withHistoricalStore(seed = { seed(-1) }, work = { store ->
        val first = store.beginTransaction() as YTDBStoreTransactionImpl
        val baseline = first.activeYtdbSession().snapshot()
        first.abort()
        val low = baseline.counter(local(SOURCE), -1)
        val cases = listOf(
            Triple(SOURCE, emptyMap(), "Unknown creation history"),
            Triple(SOURCE, mapOf(SOURCE to Type(null, low)), "Occupied standalone class"),
            Triple(SOURCE, mapOf(SOURCE to Type(40, low)), "unsafe counter"),
            Triple(SOURCE, mapOf(SOURCE to Type(40, low.copy(high = 7))), "Unsafe committed counter"),
            Triple(SOURCE, mapOf(SOURCE to Type(40, Counter(7, null))), "Unsafe committed counter"),
            Triple(DRAFT, mapOf(DRAFT to Type(null, Counter(-1, null))), "Class counter behind"),
        )
        var edits = 0
        for ((type, types, reason) in cases) {
            val tx = store.beginTransaction() as YTDBStoreTransactionImpl
            val session = tx.activeYtdbSession()
            val config = HistoricalCreation(types, Counter(40, null)) { s, names ->
                edits++
                s.createSequencesIfAbsent(names)
            }
            val reports = mutableListOf<Int>()
            val error = assertFailsWith<IllegalStateException> {
                HistoricalScriptFixture(creation = config) { edits++ }.run(tx, writes, listOf({ create(type) }), { reports += it })
            }
            assertContains(error.message.orEmpty(), reason)
            assertEquals(listOf(1), reports)
            assertEquals(0, edits)
            assertEquals(baseline, session.snapshot())
            assertEquals(baseline, session.committed())
            tx.abort()
        }
        baseline
    }) { expected -> assertEquals(expected, snapshot()) }

    private fun DatabaseSessionEmbedded.seed(reserved: Long = 7) {
        // Independent, known first bootstrap: only these explicit class and entity IDs have ever existed.
        createSequencesIfAbsent(mapOf(local(SOURCE) to reserved))
        withTx {
            initialTypes.forEach { (name, id) ->
                val cls = schema.createVertexClass(name).setCustom("classId", id.toString())
                cls.createProperty(LOCAL, PropertyType.LONG)
                cls.createProperty(NAME, PropertyType.STRING)
                val row = newVertex(name)
                row.setProperty(LOCAL, 0L)
                row.setProperty(NAME, if (name == SOURCE) DRAFT else "control")
            }
        }
    }

    private data class Snapshot(
        val classes: Map<String, Int>,
        val data: Map<Pair<String, Long?>, Map<String, Any?>>,
        val rids: Map<Pair<String, Long?>, String>,
        val counters: Map<String, Counter>,
    ) {
        fun counter(name: String, high: Long) = Counter(high, counters[name]?.rid)
    }

    private fun DatabaseSessionEmbedded.committed() = copy().use { fresh -> fresh.withTx { it.snapshot() } }

    private fun DatabaseSessionEmbedded.snapshot(): Snapshot {
        val classes = schema.classes.filter { it.isVertexType && it.name != "V" }
            .associate { it.name to checkNotNull(it.getCustom("classId")).toInt() }
        val data = mutableMapOf<Pair<String, Long?>, Map<String, Any?>>()
        val rids = mutableMapOf<Pair<String, Long?>, String>()
        // A polymorphic query on V can omit a class created in the caller's open transaction.
        for (type in classes.keys) {
            activeTransaction.query("select from $type").use { rows ->
                while (rows.hasNext()) {
                    val vertex = rows.next().asEntity() as EntityImpl
                    assertEquals(type, vertex.schemaClassName)
                    val fields = vertex.rawEntries.filter { it.value.exists() }.associate { it.key to it.value.value }
                    val key = type to (fields[LOCAL] as Long?)
                    assertNull(data.put(key, fields), "Duplicate stored identity $key")
                    rids[key] = vertex.identity.toString()
                }
            }
        }
        assertEquals(data.size, rids.values.toSet().size)
        val counters = mutableMapOf<String, Counter>()
        activeTransaction.query("select from OSequence").use { rows ->
            while (rows.hasNext()) {
                val record = rows.next().asEntity() as EntityImpl
                val name = assertIs<String>(record.getProperty<Any>("name"))
                val current = assertIs<Long>(record.getProperty<Any>("value"))
                assertTrue(record.identity.isPersistent)
                assertNull(counters.put(name, Counter(current, record.identity.toString())))
            }
        }
        return Snapshot(classes, data, rids, counters)
    }

    companion object {
        private const val SOURCE = "CreationSource"
        private const val CONTROL = "CreationControl"
        private const val DRAFT = "CreationDraft"
        private const val OTHER = "CreationOther"
        private const val LOCAL = "localEntityId"
        private const val GLOBAL = "sequence_classId"
        private const val NAME = "name"
        private val initialTypes = mapOf(SOURCE to 40, CONTROL to 41)
        private val text = mapOf(NAME to ValueType(String::class))
        private val writes = listOf(SOURCE, DRAFT, OTHER).associateWith { setOf(NAME) }
        private fun local(type: String) = "${type}_sequence_localEntityId"
        private fun row(type: String, id: Long, name: String): Pair<Pair<String, Long?>, Map<String, Any?>> =
            (type to id) to mapOf(LOCAL to id, NAME to name)
        private val original = mapOf(row(SOURCE, 0, DRAFT), row(CONTROL, 0, "control"))
    }
}
