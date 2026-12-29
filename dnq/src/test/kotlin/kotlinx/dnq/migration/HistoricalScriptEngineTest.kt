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

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.query.collection.embedded.EmbeddedSet
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.*
import kotlinx.dnq.XdModel
import kotlinx.dnq.migration.HistoricalScriptFixture.Row
import kotlinx.dnq.migration.HistoricalScriptFixture.Scan
import kotlinx.dnq.migration.HistoricalScriptFixture.ValueType
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class HistoricalScriptEngineTest {
    @Rule @JvmField
    val disk = historicalDisk()

    @Test
    fun orderedScriptsCommitExactText() = trial { store, tx, session, baseline ->
        val native = session.activeTransaction
        val operations = native.recordOperations.count()
        val engine = HistoricalScriptFixture()
        assertNull(XdModel[BASE])
        assertNull(XdModel[CHILD])
        engine.run(tx, writes, emptyList(), ::unexpectedFailure)
        assertSame(native, session.activeTransaction)
        assertEquals(operations, native.recordOperations.count())
        assertEquals(baseline, session.snapshot())
        lateinit var fromFirst: Row
        lateinit var handles: Handles
        val entries = mutableListOf<Int>()

        engine.run(tx, writes, listOf({
            entries += 1
            assertEquals(0, query("HistoricalProofMissing").count())
            assertFailsWith<IllegalStateException> { query("HistoricalProofEdge").count() }
            val scan = query(BASE)
            assertEquals(2, scan.count())
            fromFirst = query(BASE, polymorphic = false).single()
            handles = Handles(scan, scan.iterator(), fromFirst)
            assertEquals("", fromFirst.getString(DISPLAY))
            assertFailsWith<IllegalArgumentException> { fromFirst.getString(WRONG) }
            for (name in listOf(HELPER, "unapproved")) {
                assertFailsWith<IllegalArgumentException> { fromFirst.setString(name, "unsafe") }
                assertFailsWith<IllegalArgumentException> { fromFirst.setString(name, null) }
            }
            assertFailsWith<IllegalArgumentException> { fromFirst.setString(WRONG, "8") }
            scan.forEach { it.setString(NAME, it.getString(NAME)!!.trim()) }
            fromFirst.setString(NOTE, null)
            assertFalse(fromFirst.has(NOTE))
        }, {
            entries += 2
            assertEquals("Ada", fromFirst.getStringNotNull(NAME))
            val scan = query(BASE)
            val matches = scan.toList()
            assertEquals(listOf(1L, 2L), matches.map { it.localId }.sorted())
            assertEquals(matches.size, scan.count())
            val current = matches.associateBy { it.localId }
            assertEquals(setOf(1L, 2L), current.keys)
            val baseName = current.getValue(1L).getStringNotNull(NAME)
            assertEquals("Ada", baseName)
            val child = current.getValue(2L)
            val childName = child.getStringNotNull(NAME)
            assertEquals("", childName)
            assertTrue(child.has(NOTE))
            assertNull(child.getString(NOTE))
            assertFalse(current.getValue(1L).has(NOTE))
            fromFirst.setString(DISPLAY, baseName)
            assertEquals("Ada", current.getValue(1L).getString(DISPLAY))
            child.setString(DISPLAY, childName)
        }), ::unexpectedFailure)

        val expected = baseline.edit(1L) {
            putAll(mapOf(NAME to "Ada", DISPLAY to "Ada"))
            remove(NOTE)
        }.edit(2L) { putAll(mapOf(NAME to "", DISPLAY to "")) }
        assertEquals(listOf(1, 2), entries)
        assertSame(native, session.activeTransaction)
        assertEquals(expected, session.snapshot())
        tx.commit()
        handles.assertInvalid()
        store.inReplacement {
            handles.assertInvalid()
            assertFailsWith<IllegalStateException> {
                engine.run(tx, writes, listOf({ fail("A replaced transaction ran a script") }), ::unexpectedFailure)
            }
        }
        expected
    }

    @Test
    fun caughtMissingRequiredTextStopsRunWithoutSetter() = requiredTextFailure(explicitNull = false)

    @Test
    fun caughtNullRequiredTextStopsDependentCopy() = requiredTextFailure(explicitNull = true)

    private fun requiredTextFailure(explicitNull: Boolean) = trial { store, tx, session, baseline ->
        val native = session.activeTransaction
        val operation = native.atomicOperation
        if (explicitNull) session.child().setProperty(NAME, null) else session.child().removeProperty<Any?>(NAME)
        val input = baseline.edit(2L) { if (explicitNull) put(NAME, null) else remove(NAME) }
        assertEquals(input, session.snapshot())
        val pending = input.edit(1L) { put(DISPLAY, "pending") }
        val reports = mutableListOf<Int>()
        val entered = mutableListOf<Int>()
        var caught: Throwable? = null
        var stack: List<StackTraceElement>? = null
        var rejected: Map<String, Throwable?>? = null
        var edits = 0
        val failure = assertFailsWith<IllegalStateException> {
            HistoricalScriptFixture { edits++ }.run(tx, writes, listOf({
                entered += 1
                val child = query(CHILD).single()
                assertEquals(explicitNull, child.has(NAME))
                assertNull(child.getString(NAME))
                query(BASE, false).single().setString(DISPLAY, "pending")
            }, {
                entered += 2
                val scan = query(CHILD)
                val child = scan.single()
                val handles = Handles(scan, scan.iterator(), child)
                caught = runCatching {
                    val source = child.getStringNotNull(NAME)
                    if (explicitNull) child.setString(DISPLAY, source)
                }.exceptionOrNull()
                stack = caught?.stackTrace?.toList()
                val probes = handles.accesses() + ("fallback" to { child.setString(DISPLAY, "fallback") })
                rejected = probes.mapValues { (_, probe) -> runCatching(probe).exceptionOrNull() }
            }, { entered += 3 }), { reports += it; error("reporter failed") })
        }
        assertSame(caught, failure)
        assertContains(failure.message.orEmpty(), "Missing required String: $CHILD.$NAME")
        assertEquals(stack, failure.stackTrace.toList())
        assertNotNull(rejected).forEach { (name, error) -> assertIs<IllegalStateException>(error, name) }
        assertEquals(listOf(1, 2), entered)
        assertEquals(listOf(2), reports)
        assertEquals(1, edits)
        tx.requireActiveWritableTransaction()
        assertSame(tx, store.getCurrentTransaction())
        assertSame(native, session.activeTransaction)
        assertSame(operation, native.atomicOperation)
        assertSame(operation, session.effectiveReadAtomicOperation)
        assertEquals(pending, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun requiredTextUsesLatestLogicalValueOnlyInOwningRun() = trial(ordinary = true) { _, tx, session, baseline ->
        val engine = HistoricalScriptFixture(targets = mapOf(CHILD to mapOf("number" to ValueType(Int::class))))
        val fields = mapOf(CHILD to setOf("number", DISPLAY))
        lateinit var foreign: Row
        lateinit var current: Row
        engine.run(tx, fields, listOf({ foreign = query(CHILD).single() }), ::unexpectedFailure)
        assertFailsWith<IllegalStateException> { foreign.getStringNotNull(NAME) }
        engine.run(tx, fields, listOf({
            assertFailsWith<IllegalStateException> { foreign.getStringNotNull(NOTE) }
            current = query(CHILD).single()
            assertFailsWith<IllegalArgumentException> { current.getStringNotNull("number") }
            current.setString("number", "007")
        }, {
            val row = query(CHILD).single()
            row.setString(DISPLAY, current.getStringNotNull("number"))
            row.set("number", Int::class, 7)
        }), ::unexpectedFailure)
        assertFailsWith<IllegalStateException> { current.getStringNotNull(NAME) }
        val expected = baseline.edit(2L) { put(DISPLAY, "007") }
        assertExact(expected, session.snapshot())
        tx.commit()
        expected
    }

    @Test
    fun malformedTextIsRejectedAndSupplementaryTextSurvivesCommit() {
        val valid = "A😀Z"
        val high = valid.substring(1, 2)
        val low = valid.substring(2, 3)
        assertTrue(high.single().isHighSurrogate())
        assertTrue(low.single().isLowSurrogate())
        val failures = mutableListOf<Throwable?>()
        val unchanged = mutableListOf<Boolean>()
        val stagedUnits = mutableListOf<List<Int>>()
        var nativeWrites = 0
        lateinit var staged: Map<Long, Stored>
        lateinit var expected: Map<Long, Stored>
        trial(reopenMessage = {
            "Malformed write errors: $failures. Staged text code units: $stagedUnits. Native writes: $nativeWrites."
        }) { _, tx, session, baseline ->
            val native = session.activeTransaction
            HistoricalScriptFixture { nativeWrites++ }.run(tx, writes, listOf({
                val row = query(BASE, polymorphic = false).single()
                for ((field, value) in listOf(NAME to high, DISPLAY to low)) {
                    failures += runCatching { row.setString(field, value) }.exceptionOrNull()
                    val raw = session.snapshot()
                    unchanged += raw == baseline
                    stagedUnits += assertIs<String>(raw.getValue(1L).fields[field]).map { it.code }
                }
            }, {
                query(BASE).single { it.localId == 2L }.setString(DISPLAY, valid)
            }), ::unexpectedFailure)
            expected = baseline.edit(2L) { put(DISPLAY, valid) }
            staged = session.snapshot()
            assertSame(native, session.activeTransaction)
            tx.commit()
            expected
        }
        assertEquals(2, failures.size)
        failures.forEach { assertIs<IllegalArgumentException>(it) }
        assertEquals(listOf(true, true), unchanged)
        assertEquals(1, nativeWrites)
        assertEquals(expected, staged)
    }

    @Test
    fun textWritesToInitiallyAbsentFields() = trial(ordinary = true) { _, tx, session, baseline ->
        val results = mutableListOf<Throwable?>()
        HistoricalScriptFixture(ordinaryUndeclared).run(tx, mapOf(CHILD to setOf("newText", "freeText")), listOf({
            val row = query(CHILD).single()
            for (name in listOf("newText", "freeText")) {
                assertFalse(row.has(name))
                results += runCatching { row.setString(name, "new 😀") }.exceptionOrNull()
            }
        }), ::unexpectedFailure)
        assertEquals(listOf<Throwable?>(null, null), results)
        val expected = baseline.edit(2L) { putAll(mapOf("newText" to "new 😀", "freeText" to "new 😀")) }
        assertEquals(expected, session.snapshot())
        tx.commit()
        expected
    }

    @Test
    fun nativeOrdinaryValuesRoundTrip() = trial(ordinary = true) { _, tx, session, baseline ->
        assertNotNull(session.schema.getClass(CHILD).getProperty("newText"))
        assertNull(session.schema.getClass(CHILD).getProperty("freeText"))
        val row = session.activeTransaction.query("select from $CHILD").use {
            it.vertexStream().findFirst().orElseThrow() as EntityImpl
        }
        row.setProperty("newText", "new 😀")
        row.setProperty("freeText", "new 😀")
        row.newEmbeddedSet<Short>("freeSet", PropertyType.SHORT).add(7.toShort())
        val expected = baseline.edit(2L) {
            putAll(mapOf("newText" to "new 😀", "freeText" to "new 😀", "freeSet" to setOf(7.toShort())))
        }
        assertExact(expected, session.snapshot())
        tx.commit()
        expected
    }

    @Test
    fun readsAndWritesBothEndsOfAWideHistoricalRowWithoutResolvingLinks() = trial(ordinary = true) { _, tx, session, baseline ->
        val nativeRow = session.activeTransaction.query("select from $CHILD").use {
            it.vertexStream().findFirst().orElseThrow() as EntityImpl
        }
        val fields = setOf("wide0", "wide95")
        val cls = session.schema.getClass(CHILD)
        for (field in fields) cls.createProperty(field, PropertyType.STRING)
        repeat(96) { nativeRow.setProperty("wide$it", "value $it") }
        val script = MigrationScript("wide-row") {
            val row = query(CHILD).single()
            assertEquals("value 0", row.getString("wide0"))
            assertEquals("value 95", row.getString("wide95"))
            assertFalse(row.has("Wide95"))
            assertFalse(row.has("@rid"))
            assertNull(row.getString("@rid"))
            val loads = session.stats.loadedRecords
            assertTrue(row.has("largeText"))
            assertFailsWith<IllegalArgumentException> { row.getString("largeText") }
            assertEquals(loads, session.stats.loadedRecords)
            row.setString("wide0", "first")
            row.setString("wide95", null)
            assertFalse(row.has("wide95"))
            row.setString("wide95", "last")
            assertEquals("first", row.getString("wide0"))
            assertEquals("last", row.getString("wide95"))
        }
        HistoricalScriptEngine().run(
            session, mapOf(CHILD to fields), listOf(script), null, emptyMap(), reportFailure = ::unexpectedFailure,
        )
        assertEquals("first", nativeRow.getProperty<String>("wide0"))
        assertEquals("last", nativeRow.getProperty<String>("wide95"))
        tx.abort()
        baseline
    }

    @Test
    fun repeatedClearsPreserveNativeRemovalEvidence() = trial(ordinary = true) { _, tx, session, baseline ->
        val nativeRow = session.activeTransaction.query("select from $CHILD").use {
            it.vertexStream().findFirst().orElseThrow() as EntityImpl
        }
        val fields = mapOf(CHILD to setOf("number", "numbers", NOTE))
        HistoricalScriptFixture().run(tx, fields, listOf({
            val row = query(CHILD).single()
            row.set("number", Int::class, null)
            row.clearValues("numbers", Int::class)
            val first = nativeRow.dirtyProperties.toSet() to nativeRow.propertiesCount
            assertEquals(setOf("number", "numbers"), first.first)

            row.set("number", Int::class, null)
            row.writeValues("numbers", Int::class, emptySet<Int>())
            assertEquals(first, nativeRow.dirtyProperties.toSet() to nativeRow.propertiesCount,
                "Repeated clears must preserve the native changed names and property count")
            assertFalse(row.has("number"))
            assertFalse(row.has("numbers"))
            assertFailsWith<IllegalArgumentException> { row.clearValues("numbers", Long::class) }
            assertFailsWith<IllegalArgumentException> { row.setString("newText", null) }

            assertTrue(row.has(NOTE))
            assertNull(row.getString(NOTE))
            row.setString(NOTE, null)
            assertFalse(row.has(NOTE))
            assertTrue(NOTE in nativeRow.dirtyProperties)
        }), ::unexpectedFailure)
        val expected = baseline.edit(2L) { keys.removeAll(listOf("number", "numbers", NOTE)) }
        assertExact(expected, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun presentEmptyDeclaredSetRequiresExactTypeWithoutWritePermission() = trial(ordinary = true) { _, tx, session, baseline ->
        val nativeRow = session.activeTransaction.query("select from $CHILD").use {
            it.vertexStream().findFirst().orElseThrow() as EntityImpl
        }
        val entry = nativeRow.rawEntries.single { it.key == "emptySet" && it.value.exists() }.value
        assertTrue(assertIs<EmbeddedSet<*>>(entry.value).isEmpty())
        HistoricalScriptFixture().run(tx, emptyMap(), listOf({
            val row = query(CHILD).single()
            assertTrue(row.has("emptySet"))
            assertEquals(emptySet(), row.values("emptySet", Int::class))
            assertFailsWith<IllegalArgumentException>("A present empty integer set must reject Long") {
                row.values("emptySet", Long::class)
            }
            assertFalse(row.has("absentSet"))
            assertEquals(emptySet(), row.values("absentSet", Long::class))
            assertTrue(row.has("nullSet"))
            assertEquals(emptySet(), row.values("nullSet", Long::class))
        }), ::unexpectedFailure)
        assertExact(baseline, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun presentEmptyUndeclaredSetRequiresKnownExactTypeWithoutWritePermission() = trial(ordinary = true) { _, tx, session, baseline ->
        val nativeRow = session.activeTransaction.query("select from $CHILD").use {
            it.vertexStream().findFirst().orElseThrow() as EntityImpl
        }
        val storedClass = checkNotNull(session.schema.getClass(checkNotNull(nativeRow.schemaClassName)))
        assertEquals(CHILD, storedClass.name)
        assertTrue((listOf(storedClass) + storedClass.allSuperClasses).none { cls ->
            cls.declaredProperties.any { it.name.equals("freeSet", ignoreCase = true) }
        })
        nativeRow.newEmbeddedSet<Short>("freeSet", PropertyType.SHORT)
        val entry = nativeRow.rawEntries.single { it.key == "freeSet" && it.value.exists() }.value
        assertTrue(assertIs<EmbeddedSet<*>>(entry.value).isEmpty())

        HistoricalScriptFixture(undeclaredFields = ordinaryUndeclared).run(tx, emptyMap(), listOf({
            val row = query(CHILD).single()
            assertTrue(row.has("freeSet"))
            assertEquals(emptySet(), row.values("freeSet", Short::class))
            assertFailsWith<IllegalArgumentException>("A present empty undeclared Short set must reject Long") {
                row.values("freeSet", Long::class)
            }
        }), ::unexpectedFailure)

        HistoricalScriptFixture().run(tx, emptyMap(), listOf({
            val row = query(CHILD).single()
            assertEquals(emptySet(), row.values("freeSet", Long::class))
        }), ::unexpectedFailure)
        assertExact(baseline.edit(2L) { put("freeSet", emptySet<Short>()) }, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun callerCommitsExactOrdinaryValues() = exactOrdinaryValues(commit = true)

    @Test
    fun callerRollsBackExactOrdinaryValues() = exactOrdinaryValues(commit = false)

    private fun exactOrdinaryValues(commit: Boolean) = trial(ordinary = true) { store, tx, session, baseline ->
        val native = session.activeTransaction
        val operation = native.atomicOperation
        var edits = 0
        val entries = mutableListOf<Int>()
        val supplied = mutableSetOf(8, 9)
        lateinit var retained: Row
        lateinit var original: Set<Int>
        val expected = baseline.edit(2L) {
            putAll(scalarEnd)
            putAll(mapOf("numbers" to setOf(8, 9), "freeSet" to setOf(7.toShort()), "freeText" to "Stored 😀"))
            put("link_targetEntityId", "application value")
            remove(NOTE)
        }
        val fields = scalarTypes.keys + setOf(
            NOTE, "numbers", "absentSet", "nullSet", "freeSet", "freeText", "unknown", "newText", "shadow",
            "largeText", "_largeText_string_blob_hash", "_largeText_blob_size", "_shadow_string_blob_hash",
            "binaryData", "_binaryData_blob_size", "binaryInline", "out_reserved", "link_targetEntityId",
        )
        HistoricalScriptFixture(ordinaryUndeclared) { edits++ }.run(tx, mapOf(CHILD to fields), listOf({
            val row = query(CHILD).single()
            retained = row
            entries += 1
            original = row.values("numbers", Int::class)
            assertEquals(setOf(1, 2), original)
            assertTrue(row.has("nullSet"))
            assertFalse(row.has("absentSet"))
            assertEquals(emptySet(), row.values("nullSet", Int::class))
            assertEquals(emptySet(), row.values("absentSet", Int::class))
            assertTrue(row.has(NOTE))
            assertNull(row.getString(NOTE))
            assertFailsWith<IllegalArgumentException> { row.get("number", Long::class) }
            assertFailsWith<IllegalArgumentException> { row.values("numbers", Long::class) }
            assertFailsWith<IllegalArgumentException> { row.get("numbers", Int::class) }
            assertFailsWith<IllegalArgumentException> { row.values("number", Int::class) }
            assertFailsWith<IllegalArgumentException> { row.set("number", Int::class, 7L) }
            assertFailsWith<IllegalArgumentException> { row.set("number", Long::class, 7L) }
            assertFailsWith<IllegalArgumentException> { row.set("newText", Int::class, 7) }
            assertFailsWith<IllegalArgumentException> { row.set("number", Number::class, 7) }
            assertFailsWith<IllegalArgumentException> { row.setString("unknown", "unknown type") }
            assertFailsWith<IllegalArgumentException> { row.writeValues("numbers", Int::class, setOf(1, 2L)) }
            assertFailsWith<IllegalArgumentException> { row.writeValues("numbers", Int::class, setOf(null)) }
            assertFailsWith<IllegalArgumentException> { row.addMember("numbers", Int::class, 1L) }
            assertFailsWith<IllegalArgumentException> { row.removeMember("numbers", Int::class, 1L) }
            assertFailsWith<IllegalArgumentException> { row.addMember("numbers", Long::class, 1L) }
            for (name in fields - scalarTypes.keys - ordinaryEditNames) {
                assertFailsWith<IllegalArgumentException>(name) { row.setString(name, "unsafe") }
                assertFailsWith<IllegalArgumentException>(name) { row.setString(name, null) }
            }
            assertFalse(row.removeMember("nullSet", Int::class, 1))
            assertTrue(row.has("nullSet"))
            assertEquals(0, edits)
            assertExact(baseline, session.snapshot())
            for ((name, value) in scalarStart) {
                val read = assertNotNull(row.get(name, value::class))
                assertEquals(value.javaClass, read.javaClass, name)
                assertEquals(value, read, name)
                row.set(name, value::class, scalarEnd.getValue(name))
            }
            assertTrue(row.addMember("numbers", Int::class, 3))
            val inserted = row.values("numbers", Int::class)
            assertEquals(setOf(1, 2, 3), inserted)
            val actualEdits = edits
            assertFalse(row.addMember("numbers", Int::class, 3))
            assertFalse(row.removeMember("numbers", Int::class, 99))
            assertEquals(actualEdits, edits)
            assertTrue(row.removeMember("numbers", Int::class, 1))
            assertEquals(setOf(2, 3), row.values("numbers", Int::class))
            row.writeValues("numbers", Int::class, supplied)
            supplied.clear()
            assertEquals(setOf(1, 2), original)
            assertEquals(setOf(1, 2, 3), inserted)
            assertTrue(row.addMember("absentSet", Int::class, 1))
            assertTrue(row.removeMember("absentSet", Int::class, 1))
            assertEquals(emptySet(), row.values("absentSet", Int::class))
            assertTrue(row.addMember("absentSet", Int::class, 2))
            row.clearValues("absentSet", Int::class)
            assertFalse(row.has("absentSet"))
            row.writeValues("absentSet", Int::class, setOf(2))
            row.writeValues("absentSet", Int::class, emptySet<Int>())
            assertFalse(row.has("absentSet"))
            row.writeValues("absentSet", Int::class, setOf(3))
            row.writeValues("absentSet", Int::class, null)
            assertFalse(row.has("absentSet"))
            row.writeValues("freeSet", Short::class, setOf(7.toShort()))
            row.setString("freeText", "First")
            row.setString("freeText", "Second")
            assertEquals("Second", row.getString("freeText"))
            row.setString("freeText", null)
            assertFalse(row.has("freeText"))
            row.setString("freeText", "Stored 😀")
            row.setString("link_targetEntityId", "application value")
            row.setString(NOTE, null)
            assertExact(expected, session.snapshot())
        }, {
            entries += 2
            val row = query(CHILD).single()
            for ((name, value) in scalarEnd) {
                val read = assertNotNull(row.get(name, value::class))
                assertEquals(value.javaClass, read.javaClass, name)
                assertEquals(value, read, name)
            }
            assertEquals(setOf(8, 9), row.values("numbers", Int::class))
            assertEquals(setOf(7.toShort()), row.values("freeSet", Short::class))
            assertEquals("Stored 😀", row.getString("freeText"))
            assertEquals("application value", row.getString("link_targetEntityId"))
            assertFalse(row.has(NOTE))
            assertFalse(row.has("absentSet"))
            assertTrue(row.has("nullSet"))
            assertEquals(emptySet(), row.values("nullSet", Int::class))
        }), ::unexpectedFailure)
        assertSame(tx, store.getCurrentTransaction())
        assertSame(native, session.activeTransaction)
        assertTrue(native.isActive)
        assertSame(operation, native.atomicOperation)
        assertEquals(listOf(1, 2), entries)
        assertExact(expected, session.snapshot())
        if (commit) tx.commit() else tx.abort()
        store.inReplacement {
            assertFailsWith<IllegalStateException> { retained.values("numbers", Int::class) }
            assertFailsWith<IllegalStateException> { retained.addMember("numbers", Int::class, 10) }
            assertEquals(setOf(1, 2), original)
        }
        if (commit) expected else baseline
    }

    @Test
    fun callerCommitsResolvedTemporaryValues() = temporaryValues(commit = true)

    @Test
    fun callerRollsBackResolvedTemporaryValues() = temporaryValues(commit = false)

    private fun temporaryValues(commit: Boolean) = trial(ordinary = true) { store, tx, session, baseline ->
        val native = session.activeTransaction
        val operation = native.atomicOperation
        val entries = mutableListOf<Int>()
        val fields = mutableMapOf(
            NAME to ValueType(String::class), NOTE to ValueType(String::class), "newText" to ValueType(String::class),
            "number" to ValueType(Int::class), "numbers" to ValueType(Int::class, set = true),
            "freeText" to ValueType(String::class),
        )
        val targets = mutableMapOf(BASE to fields)
        val writable = mapOf(BASE to setOf(NAME), CHILD to (fields.keys + "_dnqTemp_name"))
        val staged = baseline.edit(1L) { put("_dnqTemp_name", 17) }.edit(2L) {
            putAll(mapOf("_dnqTemp_name" to 18L, "_dnqTemp_note" to false, "_dnqTemp_number" to "007",
                "_dnqTemp_numbers" to setOf("a", "b"), "_dnqTemp_newText" to setOf(7), "freeText" to 12L))
        }
        val changed = staged.edit(2L) {
            put("_dnqTemp_numbers", setOf("b", "c"))
            put("_dnqTemp_number", setOf(4L))
            put("_dnqTemp_newText", 8)
        }
        val expected = baseline.edit(1L) { put(NAME, "17") }.edit(2L) {
            putAll(mapOf(NAME to "18", "numbers" to setOf(9), "freeText" to "12"))
            remove(NOTE)
            remove("number")
        }
        lateinit var retained: Row
        lateinit var prior: Row
        lateinit var snapshot: Set<String>
        HistoricalScriptFixture().run(tx, emptyMap(), listOf({ prior = query(CHILD).single() }), ::unexpectedFailure)
        HistoricalScriptFixture(targets = targets).run(tx, writable, listOf({
            entries += 1
            targets.clear()
            fields.clear()
            query(BASE, false).single().set(NAME, Int::class, 17)
            retained = query(CHILD).single()
            retained.set(NAME, Int::class, 18)
            retained.set(NAME, Long::class, 18L)
            retained.set(NOTE, Boolean::class, false)
            retained.setString("number", "007")
            val input = mutableSetOf("a", "b")
            retained.writeValues("numbers", String::class, input)
            input.clear()
            retained.writeValues("newText", Int::class, setOf(7))
            retained.set("freeText", Long::class, 12L)
            assertExact(staged, session.snapshot())
        }, {
            entries += 2
            val row = query(CHILD).single()
            assertEquals(17, query(BASE, false).single().get(NAME, Int::class))
            for (handle in listOf(row, retained, prior)) {
                assertEquals(18L, handle.get(NAME, Long::class))
                assertFailsWith<IllegalArgumentException> { handle.getString(NAME) }
                assertEquals("007", handle.getString("number"))
                assertEquals(false, handle.get(NOTE, Boolean::class))
                assertTrue(handle.has("newText"))
                assertEquals(setOf(7), handle.values("newText", Int::class))
                assertFalse(handle.has("_dnqTemp_name"))
                assertNull(handle.get("_dnqTemp_name", Long::class))
                assertEquals(emptySet(), handle.values("_dnqTemp_numbers", String::class))
            }
            assertFailsWith<IllegalArgumentException> { row.set("_dnqTemp_name", Long::class, null) }
            assertFailsWith<IllegalArgumentException> { row.values("numbers", Int::class) }
            assertFailsWith<IllegalArgumentException> { row.addMember("numbers", Int::class, 7) }
            assertFailsWith<IllegalArgumentException> { row.set(NAME, Int::class, 18L) }
            snapshot = row.values("numbers", String::class)
            assertFalse(row.addMember("numbers", String::class, "b"))
            assertTrue(row.addMember("numbers", String::class, "c"))
            assertTrue(retained.removeMember("numbers", String::class, "a"))
            assertFalse(row.removeMember("numbers", String::class, "a"))
            row.writeValues("number", Long::class, setOf(4L))
            row.set("newText", Int::class, 8)
            assertExact(changed, session.snapshot())
        }, {
            entries += 3
            val row = query(CHILD).single()
            assertEquals(setOf("a", "b"), snapshot)
            assertEquals(setOf("b", "c"), retained.values("numbers", String::class))
            assertEquals(setOf(4L), row.values("number", Long::class))
            assertEquals(8, row.get("newText", Int::class))
            assertEquals(12L, row.get("freeText", Long::class))
            query(BASE, false).single().setString(NAME, "17")
            row.setString(NAME, "18")
            row.setString(NOTE, null)
            row.writeValues("numbers", Int::class, setOf(9))
            row.writeValues("number", Long::class, emptySet<Long>())
            row.setString("newText", null)
            row.setString("freeText", "12")
            assertExact(expected, session.snapshot())
        }, {
            entries += 4
            assertEquals("18", retained.getString(NAME))
            assertEquals(setOf(9), retained.values("numbers", Int::class))
            for (field in listOf("number", NOTE, "newText")) {
                assertFalse(retained.has(field))
                assertNull(retained.getString(field))
            }
        }), ::unexpectedFailure)
        assertEquals(listOf(1, 2, 3, 4), entries)
        assertSame(tx, store.getCurrentTransaction())
        assertSame(native, session.activeTransaction)
        assertSame(operation, native.atomicOperation)
        assertExact(expected, session.snapshot())
        if (commit) tx.commit() else tx.abort()
        store.inReplacement {
            assertFailsWith<IllegalStateException> { retained.getString(NAME) }
            assertEquals(setOf("a", "b"), snapshot)
        }
        if (commit) expected else baseline
    }

    @Test
    fun unresolvedTemporaryValueCannotFallBackToValidOrdinaryText() = trial { store, tx, session, baseline ->
        val native = session.activeTransaction
        val reports = mutableListOf<Int>()
        lateinit var row: Row
        val failure = assertFailsWith<IllegalStateException> {
            HistoricalScriptFixture(targets = textTargets).run(tx, writes, listOf({
                row = query(CHILD).single()
                row.set(NAME, Int::class, 15)
            }, {
                assertEquals(15, query(CHILD).single().get(NAME, Int::class))
            }), { reports += it })
        }
        assertContains(failure.message.orEmpty(), "Unresolved temporary value")
        assertTrue(reports.isEmpty())
        assertFailsWith<IllegalStateException> { row.getString(NAME) }
        assertSame(tx, store.getCurrentTransaction())
        assertSame(native, session.activeTransaction)
        assertEquals(baseline.edit(2L) { put("_dnqTemp_name", 15) }, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun caughtFailureBetweenReplacementAndRetirementInvalidatesRun() = trial { store, tx, session, baseline ->
        val original = IllegalStateException("before temporary field removal")
        val stack = original.stackTrace.toList()
        val native = session.activeTransaction
        val operation = native.atomicOperation
        val reports = mutableListOf<Int>()
        val entries = mutableListOf<Int>()
        val rejections = mutableListOf<Throwable?>()
        var edits = 0
        val engine = HistoricalScriptFixture(targets = textTargets) { if (++edits == 2) throw original }
        val propagated = assertFailsWith<IllegalStateException> {
            engine.run(tx, writes, listOf({
                entries += 1
                query(CHILD).single().set(NAME, Int::class, 15)
            }, {
                entries += 2
                val row = query(CHILD).single()
                rejections += runCatching { row.setString(NAME, "15") }.exceptionOrNull()
                rejections += runCatching { row.getString(NAME) }.exceptionOrNull()
                rejections += runCatching { row.setString(DISPLAY, "fallback") }.exceptionOrNull()
            }, { entries += 3 }), { reports += it; error("reporter failed") })
        }
        assertSame(original, propagated)
        assertEquals(stack, propagated.stackTrace.toList())
        assertSame(original, rejections[0])
        assertIs<IllegalStateException>(rejections[1])
        assertIs<IllegalStateException>(rejections[2])
        assertEquals(listOf(1, 2), entries)
        assertEquals(listOf(2), reports)
        assertEquals(2, edits)
        assertSame(tx, store.getCurrentTransaction())
        assertSame(native, session.activeTransaction)
        assertSame(operation, native.atomicOperation)
        assertEquals(baseline.edit(2L) { putAll(mapOf(NAME to "15", "_dnqTemp_name" to 15)) }, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun inheritedPermanentChangeFailsBeforeScriptsAndOccupiedSlotsAreNotOurs() = trial { _, tx, session, baseline ->
        var entered = false
        var edits = 0
        val script: HistoricalScriptFixture.Scope.() -> Unit = {
            entered = true
            query(CHILD).single().setString(DISPLAY, "unexpected")
        }
        val targets = mapOf(CHILD to mapOf(WRONG to ValueType(String::class)))
        val failure = assertFailsWith<IllegalArgumentException> {
            HistoricalScriptFixture(targets = targets) { edits++ }.run(tx, writes, listOf(script), ::unexpectedFailure)
        }
        for (detail in listOf("$CHILD.$WRONG", "INTEGER", "STRING", "Unsupported permanent type change")) {
            assertContains(failure.message.orEmpty(), detail)
        }
        assertEquals(baseline, session.snapshot())
        session.child().setProperty("_DNQTEMP_NAME", null)
        val occupied = baseline.edit(2L) { put("_DNQTEMP_NAME", null) }
        assertFailsWith<IllegalStateException> {
            HistoricalScriptFixture(targets = textTargets) { edits++ }.run(tx, writes, listOf(script), ::unexpectedFailure)
        }
        assertFalse(entered)
        assertEquals(0, edits)
        assertEquals(occupied, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun unknownScopeCannotStageAndUndeclaredUntouchedValuesBlockCompletion() = trial { _, tx, session, baseline ->
        val native = session.child()
        native.setProperty("freeText", 42)
        val expected = baseline.edit(2L) { put("freeText", 42) }
        val fields = mutableMapOf("freeText" to ValueType(String::class))
        val engine = HistoricalScriptFixture(targets = mapOf(BASE to fields))
        var entered = false
        val failure = assertFailsWith<IllegalStateException> {
            engine.run(tx, writes, listOf({
                entered = true
                fields.clear()
                val row = query(BASE, false).single()
                assertFailsWith<IllegalArgumentException> { row.set(NAME, Long::class, 5L) }
            }), ::unexpectedFailure)
        }
        assertTrue(entered)
        assertContains(failure.message.orEmpty(), "$CHILD.freeText")
        assertFailsWith<IllegalStateException> { engine.run(tx, writes, emptyList(), ::unexpectedFailure) }
        assertEquals(expected, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun emptyUndeclaredSetNeedsIndependentTypeEvidenceAtCompletion() = trial(ordinary = true) { _, tx, session, baseline ->
        session.child().newEmbeddedSet<Short>("freeSet", PropertyType.SHORT)
        val matching = mapOf(CHILD to mapOf("freeSet" to ValueType(Short::class, set = true)))
        val other = mapOf(CHILD to mapOf("freeSet" to ValueType(String::class, set = true)))
        for (fields in listOf(emptyMap(), ordinaryUndeclared)) {
            val failure = assertFailsWith<IllegalStateException> {
                HistoricalScriptFixture(fields, other).run(tx, emptyMap(), emptyList(), ::unexpectedFailure)
            }
            assertContains(failure.message.orEmpty(), "Unproven empty set type: $CHILD.freeSet")
        }
        HistoricalScriptFixture(ordinaryUndeclared, matching).run(tx, emptyMap(), emptyList(), ::unexpectedFailure)
        assertExact(baseline.edit(2L) { put("freeSet", emptySet<Short>()) }, session.snapshot())
        HistoricalScriptFixture(ordinaryUndeclared, other).run(tx, mapOf(CHILD to setOf("freeSet")), listOf({
            query(CHILD).single().writeValues("freeSet", String::class, setOf("a"))
        }), ::unexpectedFailure)
        assertExact(baseline.edit(2L) { put("freeSet", setOf("a")) }, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun unownedPhysicalResidueBlocksCompletion() = trial { _, tx, session, baseline ->
        val failure = assertFailsWith<IllegalStateException> {
            HistoricalScriptFixture(targets = textTargets).run(tx, writes, listOf({
                session.child().setProperty("_dnqTemp_name", "unowned")
            }), ::unexpectedFailure)
        }
        assertContains(failure.message.orEmpty(), "Occupied temporary storage")
        assertEquals(baseline.edit(2L) { put("_dnqTemp_name", "unowned") }, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun declaredSlotAndUnsupportedConstraintsRejectBeforeAnyEdit() = trial(prepare = {
        val base = schema.getClass(BASE)
        base.createProperty("_dnqTemp_name", PropertyType.STRING)
        schema.getClass(CONTROL).getProperty(NAME).setReadonly(true)
    }) { _, tx, session, baseline ->
        var entered = false
        for (type in listOf(CHILD, CONTROL)) {
            val engine = HistoricalScriptFixture(targets = mapOf(type to mapOf(NAME to ValueType(String::class))))
            val failure = assertFailsWith<IllegalArgumentException> {
                engine.run(tx, writes, listOf({ entered = true }), ::unexpectedFailure)
            }
            assertContains(failure.message.orEmpty(), if (type == CHILD) "Declared temporary" else "Unsupported constraints")
        }
        assertFalse(entered)
        assertEquals(baseline, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun clearingTemporariesCannotConcealMissingMandatoryData() = trial(prepare = {
        schema.getClass(BASE).getProperty(NAME).setMandatory(true).setNotNull(true)
        schema.getClass(BASE).getProperty(NOTE).setMandatory(true)
    }) { _, tx, session, baseline ->
        val extra = session.seedRow(CHILD, 4L, "second", "unchanged").apply { setProperty(NOTE, "present") }
        val both = baseline + (4L to Stored(extra.identity.toString(), CHILD, 82, mapOf(
            LOCAL to 4L, NAME to "second", DISPLAY to "unchanged", NOTE to "present"
        )))
        assertEquals(both, session.snapshot())
        val engine = HistoricalScriptFixture(targets = mapOf(BASE to mapOf(
            NAME to ValueType(String::class), NOTE to ValueType(String::class)
        )))
        engine.run(tx, writes, emptyList(), ::unexpectedFailure)
        var removed = -1L
        val failure = assertFailsWith<IllegalStateException> {
            engine.run(tx, writes, listOf({
                // The first complete child must not satisfy the next child's mandatory fields.
                val children = query(CHILD, false).toList()
                assertEquals(setOf(2L, 4L), children.map { it.localId }.toSet())
                val row = children.last()
                removed = row.localId
                row.writeValues(NAME, Int::class, setOf(1))
                assertTrue(row.removeMember(NAME, Int::class, 1))
                assertFalse(row.has(NAME))
            }), ::unexpectedFailure)
        }
        assertContains(failure.message.orEmpty(), "Missing mandatory target: $CHILD.$NAME")
        assertEquals(both.edit(removed) { remove(NAME) }, session.snapshot())
        tx.abort()
        baseline
    }

    private fun DatabaseSessionEmbedded.child(): EntityImpl = activeTransaction.query("select from $CHILD").use {
        it.vertexStream().findFirst().orElseThrow() as EntityImpl
    }

    @Test
    fun callerCommitsDirectMembershipEdits() = directMembershipEdits(commit = true)

    @Test
    fun callerRollsBackDirectMembershipEdits() = directMembershipEdits(commit = false)

    private fun directMembershipEdits(commit: Boolean) = trial(ordinary = true) { _, tx, session, baseline ->
        val members = setOf(2, 3)
        val expected = baseline.edit(2L) { put("numbers", members) }
        val laterReads = mutableListOf<Set<Int>>()
        HistoricalScriptFixture().run(tx, mapOf(CHILD to setOf("numbers")), listOf({
            val row = query(CHILD).single()
            assertTrue(row.addMember("numbers", Int::class, 3))
            assertTrue(row.removeMember("numbers", Int::class, 1))
            assertExact(expected, session.snapshot())
        }, {
            laterReads += query(CHILD).single().values("numbers", Int::class)
        }), ::unexpectedFailure)
        assertEquals(listOf(members), laterReads)
        assertExact(expected, session.snapshot())
        if (commit) tx.commit() else tx.abort()
        if (commit) expected else baseline
    }

    @Test
    fun caughtSetMutationFailureKeepsEarlierEditsUntilCallerRollback() = trial(ordinary = true) { store, tx, session, baseline ->
        val native = session.activeTransaction
        val original = IllegalStateException("planned set mutation failure")
        val stack = original.stackTrace.toList()
        val entries = mutableListOf<Int>()
        val reports = mutableListOf<Int>()
        var edits = 0
        var mutationFailure: Throwable? = null
        var readFailure: Throwable? = null
        var clearFailure: Throwable? = null
        lateinit var retained: Row
        val failure = assertFailsWith<IllegalStateException> {
            HistoricalScriptFixture { if (++edits == 2) throw original }.run(
                tx, mapOf(CHILD to setOf("number", "numbers")), listOf({
                    entries += 1
                    retained = query(CHILD).single()
                    retained.set("number", Int::class, 12)
                }, {
                    entries += 2
                    mutationFailure = runCatching { retained.removeMember("numbers", Int::class, 1) }.exceptionOrNull()
                    readFailure = runCatching { retained.values("numbers", Int::class) }.exceptionOrNull()
                    clearFailure = runCatching { retained.clearValues("numbers", Int::class) }.exceptionOrNull()
                }, {
                    entries += 3
                }), { reports += it },
            )
        }
        assertSame(original, failure)
        assertEquals(stack, failure.stackTrace.toList())
        assertEquals(listOf(1, 2), entries)
        assertEquals(listOf(2), reports)
        assertSame(original, mutationFailure)
        assertIs<IllegalStateException>(readFailure, "Set read after failure")
        assertIs<IllegalStateException>(clearFailure, "Set clear after failure")
        assertSame(tx, store.getCurrentTransaction())
        assertSame(native, session.activeTransaction)
        assertTrue(native.isActive)
        assertExact(baseline.edit(2L) { putAll(mapOf("number" to 12, "numbers" to setOf(2))) }, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun caughtIdentityRefusalDuringSetInputStopsBeforeNativeWrite() =
        identityRefusalDuringSetInput("numbers", listOf(9))

    @Test
    fun caughtIdentityRefusalDuringEmptySetInputRejectsAbsentClear() =
        identityRefusalDuringSetInput("absentSet", emptyList())

    private fun identityRefusalDuringSetInput(
        field: String,
        input: List<Int>,
    ) = trial(ordinary = true) { _, tx, session, baseline ->
        val reports = mutableListOf<Int>()
        var nativeWrites = 0
        var laterEntered = false
        lateinit var refusal: IllegalArgumentException
        var writeFailure: Throwable? = null
        val propagated = assertFailsWith<IllegalArgumentException> {
            HistoricalScriptFixture { nativeWrites++ }.run(tx, mapOf(CHILD to setOf(field, LOCAL)), listOf({
                val row = query(CHILD).single()
                val values = object : AbstractSet<Int>() {
                    override val size = input.size
                    override fun iterator(): Iterator<Int> {
                        refusal = assertFailsWith { row.set(LOCAL, Long::class, 3L) }
                        return input.iterator()
                    }
                }
                writeFailure = runCatching { row.writeValues(field, Int::class, values) }.exceptionOrNull()
            }, {
                laterEntered = true
            }), { reports += it })
        }
        assertSame(refusal, propagated)
        assertIs<IllegalStateException>(writeFailure)
        assertEquals(0, nativeWrites)
        assertEquals(listOf(1), reports)
        assertFalse(laterEntered)
        assertExact(baseline, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun finishedRunRowCannotWriteDuringAnotherRun() = trial { _, tx, session, baseline ->
        val native = session.activeTransaction
        val original = IllegalArgumentException("planned failure after a native edit")
        var nativeWrites = 0
        val engine = HistoricalScriptFixture {
            nativeWrites++
            throw original
        }
        lateinit var retained: Row
        engine.run(tx, writes, listOf({ retained = query(BASE, polymorphic = false).single() }),
            ::unexpectedFailure)
        assertEquals("  Ada  ", retained.getString(NAME))
        val entries = mutableListOf<Int>()
        var caught: Throwable? = null
        var identityFailure: Throwable? = null
        try {
            engine.run(tx, writes, listOf({
                entries += 1
                assertEquals("  Ada  ", retained.getString(NAME))
                caught = runCatching { retained.setString(NAME, "foreign edit") }.exceptionOrNull()
                identityFailure = runCatching { retained.setString(LOCAL, null) }.exceptionOrNull()
            }, {
                entries += 2
            }), ::unexpectedFailure)
            assertSame(native, session.activeTransaction)
            assertEquals(baseline, session.snapshot(),
                "Caught: $caught. Native writes: $nativeWrites. Script entries: $entries.")
            assertIs<IllegalStateException>(caught)
            assertIs<IllegalStateException>(identityFailure)
            assertEquals(0, nativeWrites)
            assertEquals(listOf(1, 2), entries)
            assertEquals("  Ada  ", retained.getString(NAME))
            assertFailsWith<IllegalStateException> { retained.setString(NAME, "edit after return") }
            assertEquals(0, nativeWrites)
            assertEquals(baseline, session.snapshot())
        } finally {
            tx.abort()
        }
        baseline
    }

    @Test
    fun nestedInvocationCannotRunScriptsThroughEitherEngine() = trial { _, tx, session, baseline ->
        val engine = HistoricalScriptFixture()
        val anotherEngine = HistoricalScriptFixture()
        val entries = mutableListOf<Int>()
        engine.run(tx, writes, listOf({
            entries += 1
            val row = query(BASE, polymorphic = false).single()
            for (nested in listOf(engine, anotherEngine)) {
                assertFailsWith<IllegalStateException> {
                    nested.run(tx, writes, listOf({ fail("A nested script started") }), ::unexpectedFailure)
                }
                assertEquals(baseline, session.snapshot())
            }
            row.setString(NAME, "outer edit")
        }, {
            entries += 2
            assertEquals("outer edit", query(BASE, polymorphic = false).single().getString(NAME))
        }), ::unexpectedFailure)
        assertEquals(listOf(1, 2), entries)
        assertEquals(baseline.edit(1L) { put(NAME, "outer edit") }, session.snapshot())
        tx.abort()
        baseline
    }

    @Test
    fun caughtLocalIdentitySetStopsRun() = rejectedIdentity(LOCAL, "unsafe")

    @Test
    fun caughtLocalIdentityRemovalStopsRun() = rejectedIdentity(LOCAL, null)

    @Test
    fun caughtLocalIdentityCaseVariantSetStopsRun() = rejectedIdentity(LOCAL.uppercase(), "unsafe")

    @Test
    fun caughtLocalIdentityCaseVariantRemovalStopsRun() = rejectedIdentity(LOCAL.uppercase(), null)

    private fun rejectedIdentity(name: String, value: String?) {
        var caught: Throwable? = null
        var caughtStack: List<StackTraceElement>? = null
        var accessFailures: Map<String, Throwable?>? = null
        var laterScriptEntered = false
        var failure: Throwable? = null
        var nativeWrites = 0
        val reports = mutableListOf<Int>()
        val stagedName = " Ada "
        trial { store, tx, session, baseline ->
            val native = session.activeTransaction
            val operation = checkNotNull(native.atomicOperation)
            lateinit var handles: Handles
            try {
                val approved = writes + (BASE to (writes.getValue(BASE) + name))
                failure = runCatching {
                    HistoricalScriptFixture { nativeWrites++ }.run(tx, approved, listOf({
                        val scan = query(BASE, polymorphic = false)
                        val row = scan.single()
                        handles = Handles(scan, scan.iterator(), row)
                        row.setString(NAME, stagedName)
                    }, {
                        caught = runCatching { handles.row.setString(name, value) }.exceptionOrNull()
                        caughtStack = caught?.stackTrace?.toList()
                        accessFailures = mapOf<String, () -> Any?>(
                            "row text" to { handles.row.getString(NAME) },
                            "row field presence" to { handles.row.has(NAME) },
                            "row local identity" to { handles.row.localId },
                            "scan count" to { handles.scan.count() },
                            "scan iterator" to { handles.scan.iterator() },
                            "saved iterator hasNext" to { handles.iterator.hasNext() },
                            "saved iterator next" to { handles.iterator.next() },
                            // A valid write of the same value preserves the expected raw data.
                            "row write" to { handles.row.setString(NAME, stagedName) },
                        ).mapValues { (_, access) -> runCatching(access).exceptionOrNull() }
                    }, {
                        laterScriptEntered = true
                    }), { reports += it })
                }.exceptionOrNull()
                assertSame(tx, store.getCurrentTransaction())
                assertSame(session, tx.activeYtdbSession())
                assertSame(native, session.activeTransaction)
                assertTrue(native.isActive)
                assertSame(operation, native.atomicOperation)
                assertSame(operation, session.effectiveReadAtomicOperation)
                assertTrue(operation.isActive)
                assertEquals(baseline.edit(1L) { put(NAME, stagedName) }, session.snapshot())
            } finally {
                tx.abort()
            }
            baseline
        }
        val original = assertIs<IllegalArgumentException>(caught)
        assertSame(original, failure,
            "Access failures: $accessFailures. Later script entered: $laterScriptEntered. " +
                "Returned normally: ${failure == null}. Reports: $reports. Native writes: $nativeWrites. " +
                "Both raw comparisons passed.")
        assertEquals(caughtStack, original.stackTrace.toList())
        assertEquals(listOf(2), reports)
        assertFalse(laterScriptEntered)
        assertEquals(1, nativeWrites)
        assertNotNull(accessFailures).forEach { (access, rejection) ->
            assertEquals("Historical script run failed", assertIs<IllegalStateException>(rejection, access).message)
        }
    }

    @Test
    fun escapedFailureLeavesTheActualEditForCallerRollback() = failedRun(caughtWrite = false)

    @Test
    fun caughtWriteFailureStillStopsTheRunAndReachesCaller() = failedRun(caughtWrite = true)

    @Test
    fun secondScriptReportsItsOwnPositionAndOriginalFailure() = trial { store, tx, session, baseline ->
        val native = session.activeTransaction
        val original = IllegalArgumentException("planned second script failure")
        val stack = original.stackTrace.toList()
        val entries = mutableListOf<Int>()
        val failedPositions = mutableListOf<Int>()
        lateinit var row: Row
        val failure = assertFailsWith<IllegalArgumentException> {
            HistoricalScriptFixture().run(tx, writes, listOf({
                entries += 1
                row = query(BASE, polymorphic = false).single()
                row.setString(NAME, "Ada")
            }, {
                entries += 2
                assertEquals("Ada", row.getString(NAME))
                row.setString(DISPLAY, "Ada")
                throw original
            }), { failedPositions += it })
        }
        assertSame(original, failure)
        assertEquals(stack, failure.stackTrace.toList())
        assertEquals(listOf(1, 2), entries)
        assertEquals(listOf(2), failedPositions)
        assertSame(native, session.activeTransaction)
        assertEquals(baseline.edit(1L) { putAll(mapOf(NAME to "Ada", DISPLAY to "Ada")) }, session.snapshot())
        assertFailsWith<IllegalStateException> { row.getString(NAME) }
        tx.abort()
        store.inReplacement { assertFailsWith<IllegalStateException> { row.getString(NAME) } }
        baseline
    }

    @Test
    fun caughtReadViewMismatchStopsTheSameRun() {
        var mismatch: IllegalStateException? = null
        lateinit var mismatchStack: List<StackTraceElement>
        var accessFailures: Map<String, Throwable?>? = null
        val reports = mutableListOf<Int>()
        var laterScriptEntered = false
        var failure: Throwable? = null
        trial { store, tx, session, baseline ->
            val native = session.activeTransaction
            val operation = checkNotNull(native.atomicOperation)
            val stagedName = "Ada"
            val expected = baseline.edit(1L) { put(NAME, stagedName) }
            fun assertOriginalTransaction() {
                assertSame(tx, store.getCurrentTransaction())
                assertSame(session, tx.activeYtdbSession())
                assertSame(native, session.activeTransaction)
                assertTrue(native.isActive)
                assertSame(operation, native.atomicOperation)
                assertTrue(operation.isActive)
            }
            lateinit var handles: Handles
            try {
                failure = runCatching {
                    HistoricalScriptFixture().run(tx, writes, listOf({
                        val scan = query(BASE, polymorphic = false)
                        val row = scan.single()
                        handles = Handles(scan, scan.iterator(), row)
                        row.setString(NAME, stagedName)
                        assertEquals(expected, session.snapshot(), "Staged state after the first edit")
                    }, {
                        session.computeWithFreshCommittedReads {
                            assertOriginalTransaction()
                            assertNotSame(operation, assertNotNull(session.effectiveReadAtomicOperation))
                            val rejection = assertFailsWith<IllegalStateException> { handles.row.getString(NAME) }
                            assertEquals("Historical script transaction is no longer active", rejection.message)
                            mismatch = rejection
                            mismatchStack = rejection.stackTrace.toList()
                        }
                        assertSame(operation, session.effectiveReadAtomicOperation)
                        accessFailures = mapOf<String, () -> Any?>(
                            "row text" to { handles.row.getString(NAME) },
                            "row field presence" to { handles.row.has(NAME) },
                            "row local identity" to { handles.row.localId },
                            "scan count" to { handles.scan.count() },
                            "scan iterator" to { handles.scan.iterator() },
                            "saved iterator hasNext" to { handles.iterator.hasNext() },
                            "saved iterator next" to { handles.iterator.next() },
                            // A valid write of the same value does not change the expected raw data.
                            "row write" to { handles.row.setString(NAME, stagedName) },
                        ).mapValues { (_, access) -> runCatching(access).exceptionOrNull() }
                    }, {
                        laterScriptEntered = true
                    }), { reports += it })
                }.exceptionOrNull()
                assertOriginalTransaction()
                assertSame(operation, session.effectiveReadAtomicOperation)
                assertEquals(expected, session.snapshot(), "Staged state before caller rollback")
            } finally {
                tx.abort()
            }
            baseline
        }
        // Check the run outcome after both raw comparisons, even if the run continued.
        val original = assertNotNull(mismatch, "No read view mismatch was captured. Run failure: $failure")
        assertSame(original, failure,
            "The caught mismatch must stop the run and reach the caller. " +
                "Access failures: $accessFailures. Later script entered: $laterScriptEntered. " +
                "Returned normally: ${failure == null}. Reports: $reports. Raw comparisons passed.")
        assertEquals(mismatchStack, original.stackTrace.toList())
        assertEquals(listOf(2), reports)
        assertFalse(laterScriptEntered)
        assertNotNull(accessFailures).forEach { (access, rejection) ->
            assertIs<IllegalStateException>(rejection, "$access must reject after restoring the read view")
        }
    }

    @Test
    fun caughtFinishedTransactionStopsTheSameRun() {
        var caught: IllegalStateException? = null
        lateinit var caughtStack: List<StackTraceElement>
        var accessFailures: Map<String, Throwable?>? = null
        val reports = mutableListOf<Int>()
        var laterScriptEntered = false
        var failure: Throwable? = null
        trial { store, tx, session, baseline ->
            val graph = tx.g().graph as YTDBGraph
            val native = session.activeTransaction
            val operation = checkNotNull(native.atomicOperation)
            val stagedName = "Ada"
            val expected = baseline.edit(1L) { put(NAME, stagedName) }
            fun assertOriginalStorageOperation() {
                assertSame(tx, store.getCurrentTransaction())
                assertSame(native, session.activeTransaction)
                assertTrue(native.isActive)
                assertSame(operation, native.atomicOperation)
                assertSame(operation, session.effectiveReadAtomicOperation)
                assertTrue(operation.isActive)
            }
            lateinit var handles: Handles
            try {
                failure = runCatching {
                    HistoricalScriptFixture().run(tx, writes, listOf({
                        val scan = query(BASE, polymorphic = false)
                        val row = scan.single()
                        handles = Handles(scan, scan.iterator(), row)
                        row.setString(NAME, stagedName)
                        assertEquals(expected, session.snapshot(), "Staged state after the first edit")
                    }, {
                        graph.withSuspendedTransaction<Unit, RuntimeException> {
                            assertTrue(tx.isFinished)
                            assertFalse(session.isClosed)
                            assertOriginalStorageOperation()
                            val rejection = assertFailsWith<IllegalStateException> { handles.row.getString(NAME) }
                            assertEquals("The transaction is finished", rejection.message)
                            caught = rejection
                            caughtStack = rejection.stackTrace.toList()
                        }
                        assertFalse(tx.isFinished)
                        assertSame(session, tx.activeYtdbSession())
                        accessFailures = mapOf<String, () -> Any?>(
                            "row text" to { handles.row.getString(NAME) },
                            "row field presence" to { handles.row.has(NAME) },
                            "row local identity" to { handles.row.localId },
                            "scan count" to { handles.scan.count() },
                            "scan iterator" to { handles.scan.iterator() },
                            "saved iterator hasNext" to { handles.iterator.hasNext() },
                            "saved iterator next" to { handles.iterator.next() },
                            // A valid write of the same value does not change the expected raw data.
                            "row write" to { handles.row.setString(NAME, stagedName) },
                        ).mapValues { (_, access) -> runCatching(access).exceptionOrNull() }
                    }, {
                        laterScriptEntered = true
                    }), { reports += it })
                }.exceptionOrNull()
                assertFalse(tx.isFinished)
                assertSame(session, tx.activeYtdbSession())
                assertOriginalStorageOperation()
                assertEquals(expected, session.snapshot(), "Staged state before caller rollback")
            } finally {
                tx.abort()
            }
            baseline
        }
        // Check the run outcome after both raw comparisons, even if the run continued.
        val original = assertNotNull(caught, "No finished transaction rejection was captured. Run failure: $failure")
        assertSame(original, failure,
            "The caught finished transaction rejection must stop the run and reach the caller. " +
                "Access failures: $accessFailures. Later script entered: $laterScriptEntered. " +
                "Returned normally: ${failure == null}. Reports: $reports. Raw comparisons passed.")
        assertEquals(caughtStack, original.stackTrace.toList())
        assertEquals(listOf(2), reports)
        assertFalse(laterScriptEntered)
        assertNotNull(accessFailures).forEach { (access, rejection) ->
            assertIs<IllegalStateException>(rejection, "$access must reject after restoring the graph transaction")
        }
    }

    private fun failedRun(caughtWrite: Boolean) = trial { store, tx, session, baseline ->
        val native = session.activeTransaction
        val original = IllegalArgumentException("planned failure")
        val stack = original.stackTrace.toList()
        val engine = HistoricalScriptFixture { if (caughtWrite) throw original }
        val entries = mutableListOf<Int>()
        val failedPositions = mutableListOf<Int>()
        var writeFailure: Throwable? = null
        var accessFailures: Map<String, Throwable?>? = null
        lateinit var handles: Handles
        val failure = assertFailsWith<IllegalArgumentException> {
            engine.run(tx, writes, listOf({
                entries += 1
                val scan = query(BASE)
                val row = scan.single { it.localId == 1L }
                handles = Handles(scan, scan.iterator(), row)
                if (caughtWrite) {
                    writeFailure = runCatching { row.setString(NAME, "Ada") }.exceptionOrNull()
                    val accesses = handles.accesses() + ("scope.rows" to { query(BASE) })
                    accessFailures = accesses.mapValues { (_, access) -> runCatching(access).exceptionOrNull() }
                } else {
                    row.setString(NAME, "Ada")
                    throw original
                }
            }, {
                entries += 2
            }), { failedPositions += it })
        }
        assertSame(original, failure)
        assertEquals(stack, failure.stackTrace.toList())
        assertEquals(listOf(1), entries)
        assertEquals(listOf(1), failedPositions)
        if (caughtWrite) {
            assertSame(original, writeFailure)
            assertNotNull(accessFailures).forEach { (name, rejection) ->
                assertIs<IllegalStateException>(rejection, name)
            }
        } else {
            assertNull(accessFailures)
        }
        assertSame(native, session.activeTransaction)
        assertEquals(baseline.edit(1L) { put(NAME, "Ada") }, session.snapshot())
        handles.assertInvalid()
        tx.abort()
        handles.assertInvalid()
        store.inReplacement { handles.assertInvalid() }
        baseline
    }

    @Test
    fun newPassesSeeMembershipInTheOriginatingTransaction() = trial { _, tx, session, baseline ->
        val native = session.activeTransaction
        val nativeId = native.id
        lateinit var handles: Handles
        HistoricalScriptFixture().run(tx, writes, listOf({
            val scan = query(BASE)
            handles = Handles(scan, scan.iterator(), scan.first())
            val before = scan.map { it.localId }.sorted()
            assertEquals(listOf(1L, 2L), before)
            assertEquals(2, scan.count())
            assertEquals(before.size, scan.count())
            // The fixture changes membership through the native transaction, outside the engine.
            session.seedRow(CHILD, 4L, "new", "")
            assertEquals(before, handles.iterator.asSequence().map { it.localId }.sorted().toList())
            val after = scan.map { it.localId }.sorted()
            assertEquals(listOf(1L, 2L, 4L), after)
            assertEquals(3, scan.count())
            assertEquals(after.size, scan.count())
            val exact = query(BASE, polymorphic = false)
            assertEquals(1, exact.count())
            assertEquals(listOf(1L), exact.map { it.localId })

            val child = query(CHILD, polymorphic = false)
            session.seedRow(CHILD, 5L, "second", "")
            fun nativeOrder() = session.schema.getClass(CHILD).collectionIds.flatMap { id ->
                RecordIteratorCollection<EntityImpl>(session, id, true).use { cursor ->
                    cursor.asSequence().map { it.getProperty<Long>(LOCAL) }.toList()
                }
            }
            val initial = nativeOrder()
            val saved = child.iterator()
            session.seedRow(CHILD, 6L, "later", "")
            assertEquals(initial, saved.asSequence().map { it.localId }.toList())
            assertEquals(nativeOrder(), child.map { it.localId })
        }), ::unexpectedFailure)
        tx.revert()
        assertSame(session, tx.activeYtdbSession())
        val replacement = session.activeTransaction
        assertTrue(replacement !== native || replacement.id != nativeId)
        handles.assertInvalid()
        tx.abort()
        baseline
    }

    @Test
    fun sameNativeObjectCannotReviveHandlesAfterRollback() = trial { _, tx, session, baseline ->
        val native = session.activeTransaction
        val nativeId = native.id
        val operation = checkNotNull(native.atomicOperation)
        lateinit var handles: Handles
        HistoricalScriptFixture().run(tx, writes, listOf({
            val scan = query(BASE)
            val row = scan.single { it.localId == 1L }
            handles = Handles(scan, scan.iterator(), row)
            assertTrue(handles.iterator.hasNext())
            row.setString(NAME, "staged before rollback")
        }), ::unexpectedFailure)
        assertEquals(baseline.edit(1L) { put(NAME, "staged before rollback") }, session.snapshot())
        session.rollback()
        session.begin(native)
        try {
            assertSame(session, tx.activeYtdbSession())
            assertSame(native, session.activeTransaction)
            assertEquals(nativeId, native.id)
            val replacement = checkNotNull(native.atomicOperation)
            assertNotSame(operation, replacement)
            assertSame(replacement, session.effectiveReadAtomicOperation)
            assertEquals(baseline, session.snapshot())
            assertFailsWith<IllegalStateException> { handles.row.setString(LOCAL, "expired edit") }
            val use = runCatching { handles.iterator.hasNext() }
            assertIs<IllegalStateException>(use.exceptionOrNull(), "Expired iterator returned $use")
            handles.assertInvalid()
        } finally {
            tx.abort()
        }
        baseline
    }

    private class Handles(val scan: Scan, val iterator: Iterator<Row>, val row: Row) {
        fun accesses(): Map<String, () -> Any?> = mapOf(
            "scan.count" to { scan.count() },
            "scan.iterator" to { scan.iterator() },
            "iterator.hasNext" to { iterator.hasNext() },
            "iterator.next" to { iterator.next() },
            "row.localId" to { row.localId },
            "row.has" to { row.has(NAME) },
            "row.text" to { row.getString(NAME) },
            "row.requireText" to { row.getStringNotNull(NAME) },
            "row.writeText" to { row.setString(NAME, "stale") },
        )

        fun assertInvalid() {
            accesses().forEach { (name, access) -> assertFailsWith<IllegalStateException>(name) { access() } }
        }
    }

    private fun YTDBPersistentEntityStore.inReplacement(checks: () -> Unit) {
        val replacement = beginTransaction()
        try {
            checks()
        } finally {
            replacement.abort()
        }
    }

    private fun trial(
        reopenMessage: () -> String? = { null },
        ordinary: Boolean = false,
        prepare: (DatabaseSessionEmbedded.() -> Unit)? = null,
        work: (YTDBPersistentEntityStore, YTDBStoreTransactionImpl, DatabaseSessionEmbedded, Map<Long, Stored>) ->
            Map<Long, Stored>,
    ) = disk.withHistoricalStore(seed = {
        seed(ordinary)
        if (prepare != null) withTx { it.prepare() }
    }, work = { store ->
        val tx = store.beginTransaction() as YTDBStoreTransactionImpl
        val session = tx.activeYtdbSession()
        val baseline = session.snapshot()
        assertEquals(mapOf(1L to (BASE to 81), 2L to (CHILD to 82), 3L to (CONTROL to 83)),
            baseline.mapValues { (_, row) -> row.type to row.classId })
        assertEquals(mapOf(
            1L to mapOf(LOCAL to 1L, NAME to "  Ada  ", DISPLAY to "", NOTE to "old",
                WRONG to 8, HELPER to "protected", "unapproved" to "preserved"),
            2L to mapOf(LOCAL to 2L, NAME to "  ", DISPLAY to "child", NOTE to null),
            3L to mapOf(LOCAL to 3L, NAME to "  Control  ", DISPLAY to "control"),
        ).mapValues { (id, fields) ->
            if (ordinary && id == 2L) fields + ordinaryStart + nativeBlobs(baseline.getValue(id).fields) else fields
        }, baseline.mapValues { it.value.fields })
        if (ordinary) assertFieldTypes(ordinaryStart, baseline.getValue(2L).fields)
        work(store, tx, session, baseline)
    }) { expected ->
        val stored = snapshot()
        assertEquals(expected, stored, reopenMessage())
        if (ordinary) assertExact(expected, stored)
    }

    private fun DatabaseSessionEmbedded.seed(ordinary: Boolean) = withTx { s ->
        // Write the disk fixture without the script engine or application model.
        val base = s.schema.createVertexClass(BASE).setCustom("classId", "81")
        for (field in listOf(NAME, DISPLAY, NOTE, HELPER, "unapproved")) base.createProperty(field, PropertyType.STRING)
        base.createProperty(WRONG, PropertyType.INTEGER)
        base.createProperty(LOCAL, PropertyType.LONG)
        s.schema.createClass(CHILD, base).setCustom("classId", "82")
        val control = s.schema.createVertexClass(CONTROL).setCustom("classId", "83")
        control.createProperty(LOCAL, PropertyType.LONG)
        for (field in listOf(NAME, DISPLAY)) control.createProperty(field, PropertyType.STRING)
        s.createEdgeClass("HistoricalProofEdge")
        s.seedRow(BASE, 1L, "  Ada  ", "").apply {
            setProperty(NOTE, "old")
            setProperty(WRONG, 8)
            setProperty(HELPER, "protected")
            setProperty("unapproved", "preserved")
        }
        s.seedRow(CHILD, 2L, "  ", "child").apply {
            setProperty(NOTE, null)
            if (ordinary) {
                for ((name, fieldType) in scalarTypes) base.createProperty(name, fieldType)
                base.createProperty("newText", PropertyType.STRING)
                base.createProperty("shadow", PropertyType.STRING)
                for (name in listOf("numbers", "nullSet", "absentSet", "emptySet")) {
                    base.createProperty(name, PropertyType.EMBEDDEDSET, PropertyType.INTEGER)
                }
                scalarStart.forEach { (name, value) -> setProperty(name, value) }
                newEmbeddedSet<Int>("numbers", PropertyType.INTEGER).addAll(listOf(1, 2))
                newEmbeddedSet<Int>("emptySet", PropertyType.INTEGER)
                setProperty("nullSet", null)
                setProperty("shadow", "ordinary text with a storage companion")
                setProperty("_shadow_string_blob_hash", null)
                val textBytes = ByteArrayOutputStream().also { out ->
                    DataOutputStream(out).use { it.writeUTF(protectedText) }
                }.toByteArray()
                setProperty("largeText", s.newBlob(textBytes))
                setProperty("_largeText_string_blob_hash", protectedText.hashCode())
                setProperty("_largeText_blob_size", textBytes.size.toLong())
                setProperty("binaryData", s.newBlob(byteArrayOf(3, 4, 5)))
                setProperty("_binaryData_blob_size", 3L)
                setProperty("binaryInline", byteArrayOf(6))
            }
        }
        s.seedRow(CONTROL, 3L, "  Control  ", "control")
    }

    private fun DatabaseSessionEmbedded.seedRow(type: String, id: Long, name: String, display: String) =
        (newVertex(type) as EntityImpl).apply {
            setProperty(LOCAL, id)
            setProperty(NAME, name)
            setProperty(DISPLAY, display)
        }

    private data class Stored(val rid: String, val type: String, val classId: Int, val fields: Map<String, Any?>)

    private fun DatabaseSessionEmbedded.snapshot(): Map<Long, Stored> {
        val records = listOf(BASE, CONTROL).flatMap { type ->
            activeTransaction.query("select from $type").use { result ->
                result.vertexStream().map { vertex ->
                    val row = vertex as EntityImpl
                    val fields = row.getPropertyNamesInternal(true, false).associateWith { name ->
                        when (val value = row.rawEntries.single { it.key == name && it.value.exists() }.value.value) {
                            is EmbeddedSet<*> -> value.toSet()
                            is RID -> BlobState(value.toString(), loadBlob(value).toStream().toList())
                            is ByteArray -> value.toList()
                            else -> value
                        }
                    }
                    val concreteType = assertNotNull(row.schemaClassName)
                    val classId = assertNotNull(schema.getClass(concreteType)?.getCustom("classId")).toInt()
                    Stored(row.identity.toString(), concreteType, classId, fields)
                }.toList()
            }
        }
        return records.associateBy { assertIs<Long>(it.fields[LOCAL]) }.also {
            assertEquals(records.size, it.size, "Distinct stored local identities")
        }
    }

    private data class BlobState(val identity: String, val bytes: List<Byte>)

    private fun nativeBlobs(fields: Map<String, Any?>): Map<String, BlobState> {
        val text = assertIs<BlobState>(fields["largeText"])
        DataInputStream(ByteArrayInputStream(text.bytes.toByteArray())).use {
            assertEquals(protectedText, it.readUTF())
            assertEquals(-1, it.read())
        }
        val binary = assertIs<BlobState>(fields["binaryData"])
        assertEquals(listOf<Byte>(3, 4, 5), binary.bytes)
        return mapOf("largeText" to text, "binaryData" to binary)
    }

    private fun assertExact(expected: Map<Long, Stored>, actual: Map<Long, Stored>) {
        assertEquals(expected, actual)
        expected.forEach { (id, row) -> assertFieldTypes(row.fields, actual.getValue(id).fields) }
    }

    private fun assertFieldTypes(expected: Map<String, Any?>, actual: Map<String, Any?>) {
        expected.forEach { (name, value) ->
            val stored = actual[name]
            if (value !is Set<*>) assertEquals(value?.javaClass, stored?.javaClass, name)
            if (value is Set<*> && stored is Set<*>) {
                assertEquals(value.map { it?.javaClass }.toSet(), stored.map { it?.javaClass }.toSet(), name)
            }
        }
    }

    private fun Map<Long, Stored>.edit(id: Long, change: MutableMap<String, Any?>.() -> Unit): Map<Long, Stored> {
        val old = getValue(id)
        return this + (id to old.copy(fields = old.fields.toMutableMap().apply(change)))
    }

    companion object {
        private const val BASE = "HistoricalProofBase"
        private const val CHILD = "HistoricalProofChild"
        private const val CONTROL = "HistoricalProofControl"
        private const val LOCAL = "localEntityId"
        private const val NAME = "name"
        private const val DISPLAY = "displayName"
        private const val NOTE = "note"
        private const val WRONG = "wrong"
        private const val HELPER = "_protected_string_blob_hash"
        private val writes = mapOf(BASE to setOf(NAME, DISPLAY, NOTE, LOCAL, WRONG, HELPER), CHILD to setOf(NAME, DISPLAY))
        private val textTargets = mapOf(BASE to mapOf(NAME to ValueType(String::class)))

        private val scalarTypes = mapOf(
            "flag" to PropertyType.BOOLEAN, "word" to PropertyType.STRING,
            "small" to PropertyType.BYTE, "shortValue" to PropertyType.SHORT, "number" to PropertyType.INTEGER,
            "longValue" to PropertyType.LONG, "fraction" to PropertyType.FLOAT, "ratio" to PropertyType.DOUBLE,
        )
        private val scalarStart = mapOf<String, Any>(
            "flag" to true, "word" to "Start 😀", "small" to 7.toByte(), "shortValue" to 7.toShort(),
            "number" to 7, "longValue" to 7L, "fraction" to 7.25f, "ratio" to 7.25,
        )
        private val scalarEnd = mapOf<String, Any>(
            "flag" to false, "word" to "End 😀", "small" to 9.toByte(), "shortValue" to 9.toShort(),
            "number" to 9, "longValue" to 9L, "fraction" to -9.5f, "ratio" to -9.5,
        )
        private val ordinaryEditNames = setOf(
            NOTE, "numbers", "absentSet", "nullSet", "freeSet", "freeText", "newText", "link_targetEntityId"
        )
        private val ordinaryUndeclared = mapOf(CHILD to mapOf(
            "freeText" to ValueType(String::class), "freeSet" to ValueType(Short::class, set = true),
            "newText" to ValueType(Int::class), "largeText" to ValueType(String::class),
            "binaryData" to ValueType(String::class), "binaryInline" to ValueType(String::class),
            "out_reserved" to ValueType(String::class), "link_targetEntityId" to ValueType(String::class),
        ))
        private val protectedText = "Text 😀".repeat(2500)
        private val ordinaryStart = scalarStart + mapOf(
            "numbers" to setOf(1, 2), "emptySet" to emptySet<Int>(), "nullSet" to null,
            "shadow" to "ordinary text with a storage companion",
            "_shadow_string_blob_hash" to null, "_largeText_string_blob_hash" to protectedText.hashCode(),
            "_largeText_blob_size" to 27_502L, "_binaryData_blob_size" to 3L, "binaryInline" to listOf(6.toByte()),
        )

        private fun unexpectedFailure(position: Int): Nothing = fail("Unexpected failed script: $position")

    }
}

internal fun historicalDisk(): TemporaryFolder {
    val checkout = generateSequence(Path.of("").toRealPath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("settings.gradle")) }
    val root = Path.of(System.getProperty("dnq.preparation.fixtureRoot") ?: System.getProperty("java.io.tmpdir"))
        .toRealPath()
    require(Files.isDirectory(root) && !root.startsWith(checkout)) { "Disk fixture root must be outside the checkout" }
    return TemporaryFolder.builder().parentFolder(root.toFile()).assureDeletion().build()
}

internal fun <R> TemporaryFolder.withHistoricalStore(
    seed: DatabaseSessionEmbedded.() -> Unit,
    work: (YTDBPersistentEntityStore) -> R,
    reopen: DatabaseSessionEmbedded.(R) -> Unit,
) {
    val db = "historical"
    val user = "admin"
    val password = "historical-proof-test-only"
    val params = YTDBDatabaseParams.builder().withDatabasePath(newFolder().path)
        .withDatabaseName(db).withDatabaseType(DatabaseType.DISK).withAppUser(user, password)
        .withCloseDatabaseInDbProvider(false).withCallFsync(true).build()
    val writer = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
    val expected = writer.use { manager ->
        manager.create(db, DatabaseType.DISK, params.youTrackDBConfig, user, password, "admin")
        manager.open(db, user, password).use(seed)
        val provider = YTDBDatabaseProviderImpl(params, manager)
        try {
            YTDBPersistentEntityStore(provider, db, YTDBSchemaBuddyImpl(provider, autoInitialize = false)).use(work)
        } finally {
            provider.close()
        }
    }
    assertFalse(writer.isOpen())
    (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { fresh ->
        assertNotSame(writer, fresh)
        fresh.open(db, user, password).use { session ->
            session.beginReadOnly()
            try {
                session.reopen(expected)
            } finally {
                session.activeTransaction.rollback()
            }
        }
    }
}
