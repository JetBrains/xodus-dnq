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
            for (name in listOf(LOCAL, HELPER, "unapproved")) {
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
            val current = rows(BASE).associateBy { it.localId }
            assertEquals(setOf(1L, 2L), current.keys)
            assertEquals("Ada", current.getValue(1L).text(NAME))
            val child = current.getValue(2L)
            assertEquals("", child.text(NAME))
            assertTrue(child.has(NOTE))
            assertNull(child.text(NOTE))
            assertFalse(current.getValue(1L).has(NOTE))
            current.values.forEach { it.writeText(DISPLAY, it.text(NAME)) }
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
    fun escapedFailureLeavesTheActualEditForCallerRollback() = failedRun(caughtWrite = false)

    @Test
    fun caughtWriteFailureStillStopsTheRunAndReachesCaller() = failedRun(caughtWrite = true)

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
            assertEquals(2, scan.count())
            // The fixture changes membership through the native transaction, outside the engine.
            session.seedRow(CHILD, 4L, "new", "")
            assertEquals(3, scan.count())
            assertEquals(setOf(1L, 2L, 4L), scan.map { it.localId }.toSet())
            assertEquals(1, rows(BASE, includeDescendants = false).count())
        }), ::unexpectedFailure)
        tx.revert()
        assertSame(session, tx.activeYtdbSession())
        val replacement = session.activeTransaction
        assertTrue(replacement !== native || replacement.id != nativeId)
        handles.assertInvalid()
        tx.abort()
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
                    assertEquals(expected, session.snapshot())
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

    private data class Stored(val rid: String, val type: String?, val fields: Map<String, Any?>)

    private fun DatabaseSessionEmbedded.snapshot(): Map<Long, Stored> {
        val records = listOf(BASE, CONTROL).flatMap { type ->
            activeTransaction.query("select from $type").use { result ->
                result.vertexStream().map { vertex ->
                    val row = vertex as EntityImpl
                    val fields = row.getPropertyNamesInternal(true, false).associateWith { name ->
                        row.rawEntries.single { it.key == name && it.value.exists() }.value.value
                    }
                    Stored(row.identity.toString(), row.schemaClassName, fields)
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
