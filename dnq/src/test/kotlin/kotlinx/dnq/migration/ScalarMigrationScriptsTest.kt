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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

class ScalarMigrationScriptsTest {
    @Rule @JvmField
    val disk = historicalDisk()

    @Test
    fun initialSkipsAndDataOnlyScriptsSurviveReopenAndCatalogOmission() {
        val db = Database()
        val initial = neverRun("old")
        db.create {
            seed(withDisplayName = true)
            ScalarMigrationScripts(listOf(initial)).initializeNewDatabase(this)
        }
        val entered = mutableListOf<String>()
        val write = MigrationScript("write") {
            entered += "write"
            query(PERSON).forEach { row -> row.setString(DISPLAY, row.getStringNotNull(FIRST)) }
        }
        val append = MigrationScript("append") {
            entered += "append"
            query(PERSON).forEach { row ->
                row.setString(DISPLAY, "${row.getStringNotNull(DISPLAY)} ${row.getStringNotNull(LAST)}")
            }
        }
        val scripts = ScalarMigrationScripts(listOf(write, append))
        db.read { assertEquals(listOf("write", "append"), scripts.pendingIds(this)) }
        db.write {
            val native = activeTransaction
            scripts.runPending(this, writes)
            assertSame(native, activeTransaction)
            assertNull(txSchemaState)
            assertEquals(emptyList(), scripts.pendingIds(this))
        }
        assertEquals(listOf("write", "append"), entered)

        val returned = ScalarMigrationScripts(listOf(neverRun("append"), initial, neverRun("write")))
        db.read {
            assertEquals(emptyList(), returned.pendingIds(this))
            assertEquals(setOf("Ada Lovelace", "Grace Hopper"), displayNames())
        }
        db.write { returned.runPending(this, writes) }
    }

    @Test
    fun missingHistoryRefusesButInitializedEmptyHistoryAcceptsLaterIds() {
        val db = Database()
        val empty = ScalarMigrationScripts(emptyList())
        val later = ScalarMigrationScripts(listOf(neverRun("later")))
        db.create {
            assertFailsWith<IllegalStateException> { empty.pendingIds(this) }
            assertFailsWith<IllegalStateException> { later.runPending(this, emptyMap()) }
            assertNull(schema.getClass(ScalarMigrationScripts.HISTORY_CLASS))
            empty.initializeNewDatabase(this)
            assertFailsWith<IllegalStateException> { later.initializeNewDatabase(this) }
        }
        db.read {
            assertEquals(emptyList(), empty.pendingIds(this))
            assertEquals(listOf("later"), later.pendingIds(this))
        }
    }

    @Test
    fun reservedClassCollisionIsNotAdoptedOrRepaired() {
        val scripts = ScalarMigrationScripts(listOf(neverRun("old")))
        val db = Database()
        db.create { schema.createClass(ScalarMigrationScripts.HISTORY_CLASS) }
        db.write {
            assertFailsWith<IllegalStateException> { scripts.initializeNewDatabase(this) }
            assertFailsWith<IllegalStateException> { scripts.runPending(this, emptyMap()) }
            assertTrue(schema.getClass(ScalarMigrationScripts.HISTORY_CLASS).declaredProperties.isEmpty())
        }
        db.read { assertFailsWith<IllegalStateException> { scripts.pendingIds(this) } }
    }

    @Test
    fun throwingScriptAndFailedFinalizationLeaveAllEditsAndIdsPending() {
        val db = Database()
        db.create {
            seed(withDisplayName = false)
            ScalarMigrationScripts(listOf(neverRun("old"))).initializeNewDatabase(this)
        }
        db.write { schema.getClass(PERSON).createProperty(DISPLAY, PropertyType.STRING) }
        val first = MigrationScript("first") {
            query(PERSON).single { it.localId == 1L }.setString(DISPLAY, "Ada Lovelace")
        }
        val scriptFailure = IllegalStateException("script failed")
        val throwing = MigrationScript("second") {
            query(PERSON).single { it.localId == 2L }.setString(DISPLAY, "Grace Hopper")
            throw scriptFailure
        }
        val reports = mutableListOf<String>()
        assertSame(scriptFailure, assertFailsWith<IllegalStateException> {
            db.write { ScalarMigrationScripts(listOf(first, throwing)).runPending(this, writes, reportFailure = reports::add) }
        })
        assertEquals(listOf("second"), reports)

        val good = MigrationScript("second") {
            query(PERSON).single { it.localId == 2L }.setString(DISPLAY, "Grace Hopper")
        }
        val retry = ScalarMigrationScripts(listOf(neverRun("old"), first, good))
        fun assertRolledBack() = db.read {
            assertEquals(listOf("first", "second"), retry.pendingIds(this))
            assertEquals(setOf(null), displayNames())
        }
        assertRolledBack()

        val invalid = ScalarMigrationScripts(listOf(first, MigrationScript("second") {}))
        val finalizationFailure = IllegalStateException("required displayName missing")
        assertSame(finalizationFailure, assertFailsWith<IllegalStateException> {
            db.write {
                invalid.runPending(this, writes)
                assertEquals(emptyList(), invalid.pendingIds(this))
                val names = displayNames()
                assertEquals(setOf(null, "Ada Lovelace"), names)
                // The caller must roll back staged history as well as data when finalization rejects a row.
                if (null in names) throw finalizationFailure
            }
        })
        assertRolledBack()

        db.write {
            retry.runPending(this, writes)
            check(null !in displayNames())
            schema.getClass(PERSON).getProperty(DISPLAY).setMandatory(true).setNotNull(true)
        }
        db.read {
            assertEquals(emptyList(), retry.pendingIds(this))
            assertEquals(setOf("Ada Lovelace", "Grace Hopper"), displayNames())
            val property = schema.getClass(PERSON).getProperty(DISPLAY)
            assertTrue(property.isMandatory && property.isNotNull)
        }
    }

    @Test
    fun interruptedBatchBlocksAnyRegisteredMemberButDoesNotReplayScriptsWhenAbsent() {
        val db = Database()
        val scripts = ScalarMigrationScripts(listOf(neverRun("committed")))
        val earlier = "HistoryPerson_firstName"
        val later = "HistoryPerson_lastName"
        db.create {
            schema.createVertexClass(PERSON).apply {
                createProperty(FIRST, PropertyType.STRING)
                createProperty(LAST, PropertyType.STRING)
            }
            scripts.initializeNewDatabase(this)
            scripts.markIndexBuild(this, setOf(earlier, later))
        }
        db.read {
            val state = scripts.readState(this)
            assertEquals(emptyList(), state.pendingIds)
            assertTrue(state.abandonedBuild)
            assertEquals(emptyList(), scripts.pendingIds(this))
        }
        db.write { scripts.runPending(this, emptyMap()) }
        db.write { schema.getClass(PERSON).createIndex(later, SchemaClass.INDEX_TYPE.NOTUNIQUE, LAST) }
        db.read {
            val failure = assertFailsWith<IllegalStateException> { scripts.readState(this) }
            assertTrue(later in failure.message.orEmpty())
        }
        db.write { scripts.markIndexBuild(this, emptySet()) }
        db.read {
            val state = scripts.readState(this)
            assertEquals(emptyList(), state.pendingIds)
            assertTrue(!state.abandonedBuild)
        }
    }

    @Test
    fun unsupportedAndMalformedBuildMarkersFailClosed() {
        val db = Database()
        val scripts = ScalarMigrationScripts(emptyList())
        db.create { scripts.initializeNewDatabase(this) }
        db.write { historyRow().setProperty("buildingIndex", "oldSingleName") }
        db.read {
            val failure = assertFailsWith<IllegalStateException> { scripts.readState(this) }
            assertTrue("Invalid index build marker" in failure.message.orEmpty())
        }
        db.write {
            historyRow().removeProperty<Any>("buildingIndex")
            historyRow().newEmbeddedSet<String>("buildingIndex", PropertyType.STRING).add(" ")
        }
        db.read {
            val failure = assertFailsWith<IllegalStateException> { scripts.readState(this) }
            assertTrue("Invalid index build marker" in failure.message.orEmpty())
        }
    }

    private fun DatabaseSessionEmbedded.historyRow(): EntityImpl =
        activeTransaction.query("select from ${ScalarMigrationScripts.HISTORY_CLASS}").use {
            it.entityStream().iterator().asSequence().single() as EntityImpl
        }

    @Test
    fun catalogRejectsDuplicateAndBlankIdsBeforeOpening() {
        assertFailsWith<IllegalArgumentException> { ScalarMigrationScripts(listOf(neverRun("a"), neverRun("a"))) }
        assertFailsWith<IllegalArgumentException> { ScalarMigrationScripts(listOf(neverRun(" "))) }
    }

    private fun DatabaseSessionEmbedded.seed(withDisplayName: Boolean) {
        val type = schema.createVertexClass(PERSON).setCustom("classId", "81")
        type.createProperty("localEntityId", PropertyType.LONG)
        type.createProperty(FIRST, PropertyType.STRING)
        type.createProperty(LAST, PropertyType.STRING)
        if (withDisplayName) type.createProperty(DISPLAY, PropertyType.STRING)
        for ((id, first, last) in listOf(Triple(1L, "Ada", "Lovelace"), Triple(2L, "Grace", "Hopper"))) {
            val row = newVertex(PERSON)
            row.setProperty("localEntityId", id)
            row.setProperty(FIRST, first)
            row.setProperty(LAST, last)
        }
    }

    private fun DatabaseSessionEmbedded.displayNames(): Set<String?> =
        activeTransaction.query("select from $PERSON").use { rows ->
            rows.vertexStream().map { it.getProperty<String>(DISPLAY) }.toList().toSet()
        }

    private inner class Database {
        private val params = YTDBDatabaseParams.builder().withDatabasePath(disk.newFolder().path)
            .withDatabaseName(DB).withDatabaseType(DatabaseType.DISK).withAppUser(USER, PASSWORD)
            .withCloseDatabaseInDbProvider(false).withCallFsync(true).build()

        fun create(block: DatabaseSessionEmbedded.() -> Unit) = access(create = true, readOnly = false, block)
        fun write(block: DatabaseSessionEmbedded.() -> Unit) = access(create = false, readOnly = false, block)
        fun read(block: DatabaseSessionEmbedded.() -> Unit) = access(create = false, readOnly = true, block)

        private fun access(create: Boolean, readOnly: Boolean, block: DatabaseSessionEmbedded.() -> Unit) {
            (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
                if (create) manager.create(DB, DatabaseType.DISK, params.youTrackDBConfig, USER, PASSWORD, "admin")
                manager.open(DB, USER, PASSWORD).use { session ->
                    if (readOnly) session.beginReadOnly() else session.begin()
                    val tx = session.activeTransaction
                    try {
                        session.block()
                        if (!readOnly) tx.commit()
                    } finally {
                        if (tx.isActive) tx.rollback()
                    }
                }
            }
        }
    }

    private companion object {
        const val DB = "scalarhistory"
        const val USER = "admin"
        const val PASSWORD = "scalar-history-test-only"
        const val PERSON = "HistoryPerson"
        const val DISPLAY = "displayName"
        const val FIRST = "firstName"
        const val LAST = "lastName"
        val writes = mapOf(PERSON to setOf(DISPLAY))

        fun neverRun(id: String) = MigrationScript(id) { fail("Script $id replayed") }
    }
}
