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
import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.SessionListener
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.tx.Transaction
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.legacyIndexName
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportedIdentityDiskTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun retainsDeletedHolesEmptyTypesAndReservationsAcrossColdAllocation() {
        val home = folder.newFolder()
        val source = SourceIdentityMetadata(
            typeIds = mapOf("Parent" to 0, "Child" to 3, "Empty" to 7, "Omitted" to 8),
            classCurrent = 12L,
            localCurrents = mapOf("Parent" to 5L, "Child" to 20L, "Empty" to 11L, "Omitted" to 93L),
            applicationCurrents = mapOf("ApplicationTicket" to 45L, "ApplicationNegative" to -7L),
        )
        // Both the input class order and the physical installation order differ from allocation order.
        val classes = listOf(type("Zebra"), type("Child", "Parent"), type("Empty"), type("Able"), type("Parent", abstract = true))
        val plan = planImportedIdentity(source, classes.map { it.name })
        assertEquals(mapOf("Parent" to 0, "Child" to 3, "Empty" to 7, "Able" to 13, "Zebra" to 14), plan.classIds)
        assertEquals(14L, plan.classCurrent)
        assertEquals(plan.classIds, planImportedIdentity(source, classes.asReversed().map { it.name }).classIds)

        open(home, create = true) { session ->
            session.withTx { it.prepareNewEntityClasses(classes, plan) }
            session.withTx { writer ->
                for (id in listOf(0L, 4L)) {
                    plan.requireImportedId("Child", 3, id)
                    writer.newVertex("Child").setProperty(LOCAL_ENTITY_ID_PROPERTY_NAME, id)
                }
            }
        }
        open(home) { session ->
            session.read {
                verifyImportedCounters(this, plan)
                assertEquals(plan.classIds, plan.classIds.keys.associateWith { schema.getClass(it).requireClassId() })
                assertNull(schema.getClass("Omitted"))
                val child = schema.getClass("Child")
                assertEquals("Parent", child.getProperty(LOCAL_ENTITY_ID_PROPERTY_NAME).ownerClass.name)
                val index = legacyIndexName(child.name, setOf(LOCAL_ENTITY_ID_PROPERTY_NAME), unique = false)
                assertFalse(assertNotNull(sharedContext.indexManager.getIndex(this, index)).isUnique)
                activeTransaction.query("select from Child order by localEntityId").use { rows ->
                    assertEquals(listOf(0L, 4L), rows.vertexStream().iterator().asSequence().map {
                        it.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)
                    }.toList())
                }
                assertEquals(0L, countClass("Empty", false))
            }
            assertEquals(21L, session.next(localEntityIdSequenceName("Child")))
            assertEquals(12L, session.next(localEntityIdSequenceName("Empty")))
            assertEquals(0L, session.next(localEntityIdSequenceName("Able")))
            assertEquals(46L, session.next("ApplicationTicket"))
            assertEquals(-6L, session.next("ApplicationNegative"))
            session.withTx { it.prepareNewEntityClasses(listOf(type("Later"))) }
            session.read { assertEquals(15, schema.getClass("Later").requireClassId()) }
        }
    }

    @Test
    fun emptyRosterAndNeverAllocatedLocalsPreserveSentinelAndStartAtZero() {
        val home = folder.newFolder()
        val plan = planImportedIdentity(SourceIdentityMetadata(emptyMap(), null, emptyMap(), emptyMap()), listOf("First"))
        assertEquals(mapOf("First" to 0), plan.classIds)
        assertEquals(-1L, plan.localCurrents.getValue("First"))
        assertFailsWith<IllegalArgumentException> { plan.requireImportedId("First", 0, 0) }
        open(home, create = true) { session -> session.withTx { it.prepareNewEntityClasses(listOf(type("First")), plan) } }
        open(home) { session ->
            session.read { verifyImportedCounters(this, plan) }
            assertEquals(0L, session.next(localEntityIdSequenceName("First")))
        }
        val noClasses = planImportedIdentity(SourceIdentityMetadata(emptyMap(), null, emptyMap(), emptyMap()), emptyList())
        assertEquals(mapOf(CLASS_ID_SEQUENCE_NAME to -1L), noClasses.sequenceStarts)
    }

    @Test
    fun validatesWholeSourceHighWaterAndLocalRecordRangesBeforeCopy() {
        val source = SourceIdentityMetadata(mapOf("Kept" to 0, "Omitted" to 1), 0L, mapOf("Kept" to 20L), emptyMap())
        assertContains(assertFailsWith<IllegalArgumentException> {
            planImportedIdentity(source, listOf("Kept", "New"))
        }.message.orEmpty(), "behind [Omitted] (1)")
        val plan = planImportedIdentity(source.copy(classCurrent = 3L), listOf("Kept", "New"))
        plan.requireImportedId("Kept", 0, 20L)
        for ((name, type, local) in listOf(Triple("kept", 0, 0L), Triple("Kept", 1, 0L), Triple("Kept", 0, -1L),
            Triple("Kept", 0, 21L), Triple("Omitted", 1, 0L), Triple("New", 4, 0L))) {
            assertFailsWith<IllegalArgumentException> { plan.requireImportedId(name, type, local) }
        }
        for (invalid in listOf(source.copy(classCurrent = null), source.copy(typeIds = mapOf("Kept" to 0, "Omitted" to 0)),
            source.copy(classCurrent = Int.MAX_VALUE.toLong()), source.copy(classCurrent = Long.MAX_VALUE),
            source.copy(classCurrent = Int.MAX_VALUE - 1L), source.copy(classCurrent = 3L, localCurrents = mapOf("Omitted" to Long.MAX_VALUE)),
            source.copy(classCurrent = 3L, localCurrents = mapOf("Kept" to -2L)))) {
            assertFailsWith<IllegalArgumentException> { planImportedIdentity(invalid, listOf("Kept", "New")) }
        }
    }

    @Test
    fun unicodeExpansionsAndEvenEqualValuesCannotAliasReservedOrApplicationCounters() {
        val source = SourceIdentityMetadata(emptyMap(), null, emptyMap(), emptyMap())
        for ((types, app) in listOf(
            listOf("Straße", "STRASSE") to emptyMap(),
            listOf("Straße") to mapOf(localEntityIdSequenceName("STRASSE").uppercase() to -1L),
            emptyList<String>() to mapOf("straße-app" to 8L, "STRASSE-APP" to 8L),
            emptyList<String>() to mapOf("SEQUENCE_CLASSID" to -1L),
        )) {
            assertContains(assertFailsWith<IllegalArgumentException> {
                planImportedIdentity(source.copy(applicationCurrents = app), types)
            }.message.orEmpty(), "Sequence destination collision")
        }
    }

    @Test
    fun refusesPreexistingNamespaceAndVerifiesPersistedValuesNotCachedHandles() {
        val plan = planImportedIdentity(
            SourceIdentityMetadata(emptyMap(), null, emptyMap(), mapOf("ImportedApp" to 31L)), listOf("Planned"),
        )
        open(folder.newFolder(), create = true) { session ->
            session.createSequencesIfAbsent(mapOf("Independent" to 7L))
            assertFailsWith<IllegalStateException> {
                session.withTx { it.prepareNewEntityClasses(listOf(type("Planned")), plan) }
            }
            session.read {
                assertNull(schema.getClass("Planned"))
                assertEquals(setOf("INDEPENDENT"), metadata.sequenceLibrary.sequenceNames.map { it.uppercase() }.toSet())
            }
        }
        val home = folder.newFolder()
        open(home, create = true) { session ->
            session.withTx { it.prepareNewEntityClasses(listOf(type("Planned")), plan) }
            assertEquals(32L, session.next("ImportedApp"))
        }
        open(home) { session ->
            session.read {
                assertContains(assertFailsWith<IllegalStateException> { verifyImportedCounters(this, plan) }.message.orEmpty(), "ImportedApp")
            }
        }
    }

    @Test
    fun sequenceSetupAndCommittedBindingUseTheSameStartsAtOneAndOneHundredTypes() {
        val measured = listOf(1, 100).associateWith { count ->
            val classes = List(count) { type("ImportedType$it") }
            val plan = planImportedIdentity(SourceIdentityMetadata(emptyMap(), null, emptyMap(),
                List(count) { "ImportedApp$it" to it.toLong() }.toMap()), classes.map { it.name })
            val probe = Starts()
            open(folder.newFolder(), create = true, listener = probe) { session ->
                probe.measuring = true
                session.withTx { it.prepareNewEntityClasses(classes, plan) }
                session.read { verifyImportedCounters(this, plan) }
                probe.measuring = false
            }
            println("Import identities: types=$count counters=${plan.sequenceStarts.size} explicitStarts=${probe.explicit} " +
                "engineBeginEvents=${probe.events} sessionsWithBegin=${probe.sessions.size}")
            probe.explicit to probe.sessions.size
        }
        assertEquals(3 to 2, measured.getValue(1), "Expected schema writer, sequence side writer, and committed bind")
        assertEquals(measured.getValue(1), measured.getValue(100), "Allocation must not open per-type transactions or sessions")
    }

    private class Starts : SessionListener {
        var measuring = false
        var explicit = 0
        var events = 0
        val sessions = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        override fun onBeforeTxBegin(transaction: Transaction) {
            if (!measuring) return
            events++
            sessions.add(transaction.databaseSession)
            val frames = Throwable().stackTrace
            val begin = frames.indexOfLast { frame ->
                frame.className.startsWith("com.jetbrains.youtrackdb.") &&
                    (frame.methodName == "begin" || frame.methodName == "beginReadOnly")
            }
            if (begin < 0) return
            val caller = frames.getOrNull(begin + 1)?.className ?: return
            if (caller.startsWith(ImportedIdentityDiskTest::class.java.name) ||
                caller == "jetbrains.exodus.entitystore.youtrackdb.TxUtilsKt") explicit++
        }
    }

    private fun type(name: String, vararg ancestors: String, abstract: Boolean = false) =
        TypeDeclaration(name, abstract, ancestors.toList(), NATURAL)

    private fun DatabaseSessionEmbedded.next(name: String) = assertNotNull(metadata.sequenceLibrary.getSequence(name)).next(this)

    private fun <T> DatabaseSessionEmbedded.read(block: DatabaseSessionEmbedded.() -> T): T {
        beginReadOnly()
        try { return block() } finally { activeTransaction.rollback() }
    }

    private fun <T> open(
        home: File, create: Boolean = false, listener: SessionListener? = null, block: (DatabaseSessionEmbedded) -> T,
    ): T {
        val params = YTDBDatabaseParams.builder().withDatabasePath(home.path).withDatabaseName("import-identities")
            .withDatabaseType(DISK).withAppUser("admin", "password").withCallFsync(true)
            .withConfigBuilder { if (listener != null) addSessionListener(listener) }.build()
        return (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
            if (create) manager.create("import-identities", DISK, params.youTrackDBConfig, "admin", "password", "admin")
            manager.open("import-identities", "admin", "password", params.youTrackDBConfig).use(block)
        }
    }
}
