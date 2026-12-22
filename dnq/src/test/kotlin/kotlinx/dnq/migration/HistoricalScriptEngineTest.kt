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
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.*
import kotlinx.dnq.XdModel
import kotlinx.dnq.migration.HistoricalScriptEngine.Row
import kotlinx.dnq.migration.HistoricalScriptEngine.Scan
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class HistoricalScriptEngineTest {
    @Rule @JvmField
    val disk = TemporaryFolder.builder().parentFolder(fixtureRoot().toFile()).assureDeletion().build()

    @Test
    fun orderedScriptsCommitExactText() = trial { store, tx, session, baseline ->
        val native = session.activeTransaction
        val operations = native.recordOperations.count()
        val engine = HistoricalScriptEngine()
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
            assertEquals(0, rows("HistoricalProofMissing").count())
            assertFailsWith<IllegalStateException> { rows("HistoricalProofEdge").count() }
            val scan = rows(BASE)
            assertEquals(2, scan.count())
            fromFirst = rows(BASE, includeDescendants = false).single()
            handles = Handles(scan, scan.iterator(), fromFirst)
            assertEquals("", fromFirst.text(DISPLAY))
            assertFailsWith<IllegalArgumentException> { fromFirst.text(WRONG) }
            for (name in listOf(HELPER, "unapproved")) {
                assertFailsWith<IllegalArgumentException> { fromFirst.writeText(name, "unsafe") }
                assertFailsWith<IllegalArgumentException> { fromFirst.writeText(name, null) }
            }
            assertFailsWith<IllegalArgumentException> { fromFirst.writeText(WRONG, "8") }
            scan.forEach { it.writeText(NAME, it.text(NAME)!!.trim()) }
            fromFirst.writeText(NOTE, null)
            assertFalse(fromFirst.has(NOTE))
        }, {
            entries += 2
            assertEquals("Ada", fromFirst.text(NAME))
            val scan = rows(BASE)
            val matches = scan.toList()
            assertEquals(listOf(1L, 2L), matches.map { it.localId }.sorted())
            assertEquals(matches.size, scan.count())
            val current = matches.associateBy { it.localId }
            assertEquals(setOf(1L, 2L), current.keys)
            assertEquals("Ada", current.getValue(1L).text(NAME))
            val child = current.getValue(2L)
            assertEquals("", child.text(NAME))
            assertTrue(child.has(NOTE))
            assertNull(child.text(NOTE))
            assertFalse(current.getValue(1L).has(NOTE))
            fromFirst.writeText(DISPLAY, current.getValue(1L).text(NAME))
            assertEquals("Ada", current.getValue(1L).text(DISPLAY))
            child.writeText(DISPLAY, child.text(NAME))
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
            HistoricalScriptEngine { nativeWrites++ }.run(tx, writes, listOf({
                val row = rows(BASE, includeDescendants = false).single()
                for ((field, value) in listOf(NAME to high, DISPLAY to low)) {
                    failures += runCatching { row.writeText(field, value) }.exceptionOrNull()
                    val raw = session.snapshot()
                    unchanged += raw == baseline
                    stagedUnits += assertIs<String>(raw.getValue(1L).fields[field]).map { it.code }
                }
            }, {
                rows(BASE).single { it.localId == 2L }.writeText(DISPLAY, valid)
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
    fun finishedRunRowCannotWriteDuringAnotherRun() = trial { _, tx, session, baseline ->
        val native = session.activeTransaction
        val original = IllegalArgumentException("planned failure after a native edit")
        var nativeWrites = 0
        val engine = HistoricalScriptEngine {
            nativeWrites++
            throw original
        }
        lateinit var retained: Row
        engine.run(tx, writes, listOf({ retained = rows(BASE, includeDescendants = false).single() }),
            ::unexpectedFailure)
        assertEquals("  Ada  ", retained.text(NAME))
        val entries = mutableListOf<Int>()
        var caught: Throwable? = null
        var identityFailure: Throwable? = null
        try {
            engine.run(tx, writes, listOf({
                entries += 1
                assertEquals("  Ada  ", retained.text(NAME))
                caught = runCatching { retained.writeText(NAME, "foreign edit") }.exceptionOrNull()
                identityFailure = runCatching { retained.writeText(LOCAL, null) }.exceptionOrNull()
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
            assertEquals("  Ada  ", retained.text(NAME))
            assertFailsWith<IllegalStateException> { retained.writeText(NAME, "edit after return") }
            assertEquals(0, nativeWrites)
            assertEquals(baseline, session.snapshot())
        } finally {
            tx.abort()
        }
        baseline
    }

    @Test
    fun nestedInvocationCannotRunScriptsThroughEitherEngine() = trial { _, tx, session, baseline ->
        val engine = HistoricalScriptEngine()
        val anotherEngine = HistoricalScriptEngine()
        val entries = mutableListOf<Int>()
        engine.run(tx, writes, listOf({
            entries += 1
            val row = rows(BASE, includeDescendants = false).single()
            for (nested in listOf(engine, anotherEngine)) {
                assertFailsWith<IllegalStateException> {
                    nested.run(tx, writes, listOf({ fail("A nested script started") }), ::unexpectedFailure)
                }
                assertEquals(baseline, session.snapshot())
            }
            row.writeText(NAME, "outer edit")
        }, {
            entries += 2
            assertEquals("outer edit", rows(BASE, includeDescendants = false).single().text(NAME))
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
                    HistoricalScriptEngine { nativeWrites++ }.run(tx, approved, listOf({
                        val scan = rows(BASE, includeDescendants = false)
                        val row = scan.single()
                        handles = Handles(scan, scan.iterator(), row)
                        row.writeText(NAME, stagedName)
                    }, {
                        caught = runCatching { handles.row.writeText(name, value) }.exceptionOrNull()
                        caughtStack = caught?.stackTrace?.toList()
                        accessFailures = mapOf<String, () -> Any?>(
                            "row text" to { handles.row.text(NAME) },
                            "row field presence" to { handles.row.has(NAME) },
                            "row local identity" to { handles.row.localId },
                            "scan count" to { handles.scan.count() },
                            "scan iterator" to { handles.scan.iterator() },
                            "saved iterator hasNext" to { handles.iterator.hasNext() },
                            "saved iterator next" to { handles.iterator.next() },
                            // A valid write of the same value preserves the expected raw data.
                            "row write" to { handles.row.writeText(NAME, stagedName) },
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
            HistoricalScriptEngine().run(tx, writes, listOf({
                entries += 1
                row = rows(BASE, includeDescendants = false).single()
                row.writeText(NAME, "Ada")
            }, {
                entries += 2
                assertEquals("Ada", row.text(NAME))
                row.writeText(DISPLAY, "Ada")
                throw original
            }), { failedPositions += it })
        }
        assertSame(original, failure)
        assertEquals(stack, failure.stackTrace.toList())
        assertEquals(listOf(1, 2), entries)
        assertEquals(listOf(2), failedPositions)
        assertSame(native, session.activeTransaction)
        assertEquals(baseline.edit(1L) { putAll(mapOf(NAME to "Ada", DISPLAY to "Ada")) }, session.snapshot())
        assertFailsWith<IllegalStateException> { row.text(NAME) }
        tx.abort()
        store.inReplacement { assertFailsWith<IllegalStateException> { row.text(NAME) } }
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
                    HistoricalScriptEngine().run(tx, writes, listOf({
                        val scan = rows(BASE, includeDescendants = false)
                        val row = scan.single()
                        handles = Handles(scan, scan.iterator(), row)
                        row.writeText(NAME, stagedName)
                        assertEquals(expected, session.snapshot(), "Staged state after the first edit")
                    }, {
                        session.computeWithFreshCommittedReads {
                            assertOriginalTransaction()
                            assertNotSame(operation, assertNotNull(session.effectiveReadAtomicOperation))
                            val rejection = assertFailsWith<IllegalStateException> { handles.row.text(NAME) }
                            assertEquals("Historical script transaction is no longer active", rejection.message)
                            mismatch = rejection
                            mismatchStack = rejection.stackTrace.toList()
                        }
                        assertSame(operation, session.effectiveReadAtomicOperation)
                        accessFailures = mapOf<String, () -> Any?>(
                            "row text" to { handles.row.text(NAME) },
                            "row field presence" to { handles.row.has(NAME) },
                            "row local identity" to { handles.row.localId },
                            "scan count" to { handles.scan.count() },
                            "scan iterator" to { handles.scan.iterator() },
                            "saved iterator hasNext" to { handles.iterator.hasNext() },
                            "saved iterator next" to { handles.iterator.next() },
                            // A valid write of the same value does not change the expected raw data.
                            "row write" to { handles.row.writeText(NAME, stagedName) },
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
                    HistoricalScriptEngine().run(tx, writes, listOf({
                        val scan = rows(BASE, includeDescendants = false)
                        val row = scan.single()
                        handles = Handles(scan, scan.iterator(), row)
                        row.writeText(NAME, stagedName)
                        assertEquals(expected, session.snapshot(), "Staged state after the first edit")
                    }, {
                        graph.withSuspendedTransaction<Unit, RuntimeException> {
                            assertTrue(tx.isFinished)
                            assertFalse(session.isClosed)
                            assertOriginalStorageOperation()
                            val rejection = assertFailsWith<IllegalStateException> { handles.row.text(NAME) }
                            assertEquals("The transaction is finished", rejection.message)
                            caught = rejection
                            caughtStack = rejection.stackTrace.toList()
                        }
                        assertFalse(tx.isFinished)
                        assertSame(session, tx.activeYtdbSession())
                        accessFailures = mapOf<String, () -> Any?>(
                            "row text" to { handles.row.text(NAME) },
                            "row field presence" to { handles.row.has(NAME) },
                            "row local identity" to { handles.row.localId },
                            "scan count" to { handles.scan.count() },
                            "scan iterator" to { handles.scan.iterator() },
                            "saved iterator hasNext" to { handles.iterator.hasNext() },
                            "saved iterator next" to { handles.iterator.next() },
                            // A valid write of the same value does not change the expected raw data.
                            "row write" to { handles.row.writeText(NAME, stagedName) },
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
        val engine = HistoricalScriptEngine { if (caughtWrite) throw original }
        val entries = mutableListOf<Int>()
        val failedPositions = mutableListOf<Int>()
        var checkedWhilePoisoned = false
        lateinit var handles: Handles
        val failure = assertFailsWith<IllegalArgumentException> {
            engine.run(tx, writes, listOf({
                entries += 1
                val scan = rows(BASE)
                val row = scan.single { it.localId == 1L }
                handles = Handles(scan, scan.iterator(), row)
                if (caughtWrite) {
                    assertSame(original, assertFailsWith<IllegalArgumentException> { row.writeText(NAME, "Ada") })
                    handles.assertInvalid()
                    assertFailsWith<IllegalStateException> { rows(BASE) }
                    checkedWhilePoisoned = true
                } else {
                    row.writeText(NAME, "Ada")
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
        assertEquals(caughtWrite, checkedWhilePoisoned)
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
        HistoricalScriptEngine().run(tx, writes, listOf({
            val scan = rows(BASE)
            handles = Handles(scan, scan.iterator(), scan.first())
            val before = scan.map { it.localId }.sorted()
            assertEquals(listOf(1L, 2L), before)
            assertEquals(2, scan.count())
            assertEquals(before.size, scan.count())
            // The fixture changes membership through the native transaction, outside the engine.
            session.seedRow(CHILD, 4L, "new", "")
            val after = scan.map { it.localId }.sorted()
            assertEquals(listOf(1L, 2L, 4L), after)
            assertEquals(3, scan.count())
            assertEquals(after.size, scan.count())
            val exact = rows(BASE, includeDescendants = false)
            assertEquals(1, exact.count())
            assertEquals(listOf(1L), exact.map { it.localId })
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
        HistoricalScriptEngine().run(tx, writes, listOf({
            val scan = rows(BASE)
            val row = scan.single { it.localId == 1L }
            handles = Handles(scan, scan.iterator(), row)
            assertTrue(handles.iterator.hasNext())
            row.writeText(NAME, "staged before rollback")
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
            assertFailsWith<IllegalStateException> { handles.row.writeText(LOCAL, "expired edit") }
            val use = runCatching { handles.iterator.hasNext() }
            assertIs<IllegalStateException>(use.exceptionOrNull(), "Expired iterator returned $use")
            handles.assertInvalid()
        } finally {
            tx.abort()
        }
        baseline
    }

    private class Handles(val scan: Scan, val iterator: Iterator<Row>, val row: Row) {
        fun assertInvalid() {
            assertFailsWith<IllegalStateException> { scan.count() }
            assertFailsWith<IllegalStateException> { scan.iterator() }
            assertFailsWith<IllegalStateException> { iterator.hasNext() }
            assertFailsWith<IllegalStateException> { iterator.next() }
            assertFailsWith<IllegalStateException> { row.localId }
            assertFailsWith<IllegalStateException> { row.has(NAME) }
            assertFailsWith<IllegalStateException> { row.text(NAME) }
            assertFailsWith<IllegalStateException> { row.writeText(NAME, "stale") }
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
        work: (YTDBPersistentEntityStore, YTDBStoreTransactionImpl, DatabaseSessionEmbedded, Map<Long, Stored>) ->
            Map<Long, Stored>,
    ) {
        val params = YTDBDatabaseParams.builder().withDatabasePath(disk.newFolder().path)
            .withDatabaseName(DB).withDatabaseType(DatabaseType.DISK).withAppUser(USER, PASSWORD)
            .withCloseDatabaseInDbProvider(false).withCallFsync(true).build()
        val writer = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
        val expected = writer.use { manager ->
            manager.create(DB, DatabaseType.DISK, params.youTrackDBConfig, USER, PASSWORD, "admin")
            manager.open(DB, USER, PASSWORD).use { it.seed() }
            val provider = YTDBDatabaseProviderImpl(params, manager)
            try {
                YTDBPersistentEntityStore(provider, DB, YTDBSchemaBuddyImpl(provider, autoInitialize = false)).use { store ->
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
                    ), baseline.mapValues { it.value.fields })
                    work(store, tx, session, baseline)
                }
            } finally {
                provider.close()
            }
        }
        assertFalse(writer.isOpen())
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { fresh ->
            assertNotSame(writer, fresh)
            fresh.open(DB, USER, PASSWORD).use { session ->
                session.beginReadOnly()
                try {
                    assertEquals(expected, session.snapshot(), reopenMessage())
                } finally {
                    session.activeTransaction.rollback()
                }
            }
        }
    }

    private fun DatabaseSessionEmbedded.seed() = withTx { s ->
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
        s.seedRow(CHILD, 2L, "  ", "child").setProperty(NOTE, null)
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
                        row.rawEntries.single { it.key == name && it.value.exists() }.value.value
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

    private fun Map<Long, Stored>.edit(id: Long, change: MutableMap<String, Any?>.() -> Unit): Map<Long, Stored> {
        val old = getValue(id)
        return this + (id to old.copy(fields = old.fields.toMutableMap().apply(change)))
    }

    companion object {
        private const val DB = "historical"
        private const val USER = "admin"
        private const val PASSWORD = "historical-proof-test-only"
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

        private fun unexpectedFailure(position: Int): Nothing = fail("Unexpected failed script: $position")

        private fun fixtureRoot(): Path {
            val checkout = generateSequence(Path.of("").toRealPath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("settings.gradle")) }
            val root = Path.of(System.getProperty("dnq.preparation.fixtureRoot") ?: System.getProperty("java.io.tmpdir"))
                .toRealPath()
            require(Files.isDirectory(root) && !root.startsWith(checkout)) { "Disk fixture root must be outside the checkout" }
            return root
        }
    }
}
