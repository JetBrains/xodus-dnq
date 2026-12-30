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

import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.ObsoleteSchemaMigrationTest.ClientLeafV1
import kotlinx.dnq.migration.ObsoleteSchemaMigrationTest.ClientLeafV2
import kotlinx.dnq.migration.ObsoleteSchemaMigrationTest.ClientRecordV1
import kotlinx.dnq.migration.ObsoleteSchemaMigrationTest.ClientRecordV2
import kotlinx.dnq.migration.ObsoleteSchemaMigrationTest.RecordV1
import kotlinx.dnq.migration.ObsoleteSchemaMigrationTest.RecordV2
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdNullableIntProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoricalFieldAdmissionDiskTest : SchemaEvolutionTestBase() {
    @Test fun retiredIntRejectsWrongSetterBeforeAnyWrite() = retiredIntRejects("wrong-setter", "Incompatible historical value") {
        setString("oldCount", "replacement")
    }

    @Test fun retiredIntRejectsDifferentCaseBeforeAnyWrite() = retiredIntRejects("wrong-case", "Incompatible historical value") {
        setInt("OldCount", 29)
    }

    @Test fun retiredIntRejectsWrongTypedNullBeforeAnyWrite() = retiredIntRejects("wrong-null", "Incompatible historical value") {
        setString("oldCount", null)
    }

    private fun retiredIntRejects(id: String, guard: String, invalid: MigrationRecord.() -> Unit) = isolated {
        install(CountV1)
        val originalId = start(CREATE_ONLY) { store ->
            store.transactional { CountV1.new { label = "original"; oldCount = 17 }.xdId }
        }
        install(CountV2)
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) { assertEquals("original", CountV2.all().toList().single().label) }
        }
        inspectCount(null, 17)

        install(CountV3)
        val failureScript = MigrationScript(id) {
            query(COUNT).single().apply {
                setString("note", "partial")
                invalid()
            }
        }
        val catalog = listOf(failureScript)
        assertGuard(guard, rejectStart(MIGRATE_EXISTING, catalog))
        readDisk { session ->
            assertEquals(listOf(id), ScalarMigrationScripts(catalog).pendingIds(session))
        }
        inspectCount(null, 17)
        val retry = listOf(MigrationScript(id) {
            query(COUNT).single().apply {
                assertEquals(17, getIntNotNull("oldCount"))
                setInt("oldCount", 29)
                setString("note", "committed")
            }
        })
        start(MIGRATE_EXISTING, retry) { store ->
            store.transactional(readonly = true) {
                val row = CountV3.all().toList().single()
                assertEquals(originalId, row.xdId)
                assertEquals("committed", row.note)
                assertEquals("original", row.label)
            }
        }
        start(OPEN_EXISTING, retry) { store ->
            store.transactional(readonly = true) { assertEquals("committed", CountV3.all().toList().single().note) }
        }
        inspectCount("committed", 29)
        readDisk { session -> assertTrue(ScalarMigrationScripts(retry).pendingIds(session).isEmpty()) }
    }

    private fun inspectCount(note: String?, oldCount: Int) = readDisk { session ->
        val cls = session.schema.getClass(COUNT)
        assertNull(cls.getProperty("oldCount"))
        session.activeTransaction.query("select from $COUNT").use { rows ->
            val row = rows.entityStream().iterator().asSequence().single() as EntityImpl
            assertEquals("original", row.getProperty<String>("label"))
            if (note == null) assertFalse(row.hasProperty("note"))
            else assertEquals(note, row.getProperty<String>("note"))
            assertEquals(oldCount, row.getPropertyInternal<Int>("oldCount", false))
            assertEquals(PropertyType.INTEGER, row.getPropertyTypeInternal("oldCount")?.publicPropertyType)
        }
    }

    @Test fun clientOwnedScalarCannotBeOverwrittenOrClearedByHistoricalSetter() = isolated {
        install(RecordV1)
        val originalId = start(CREATE_ONLY) { store ->
            store.transactional { RecordV1.new { retired = "legacy"; client = "tenant-1" }.xdId }
        }
        install(RecordV2)
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, name ->
            owner == "ArchivedItem" && name == "tenantCode"
        })
        val id = "client-owned-retirement"
        fun script(edit: MigrationRecord.() -> Unit) = listOf(MigrationScript(id) {
            query("ArchivedItem").single().apply {
                setString("summary", "partial")
                edit()
            }
        })
        fun unchanged(catalog: List<Migration>) = readDisk { session ->
            assertEquals(listOf(id), ScalarMigrationScripts(catalog).pendingIds(session))
            session.activeTransaction.query("select from ArchivedItem").use { rows ->
                val row = rows.entityStream().iterator().asSequence().single() as EntityImpl
                assertEquals("tenant-1", row.getProperty<String>("tenantCode"))
                assertEquals("legacy", row.getProperty<String>("retired"))
                assertFalse(row.hasProperty("summary"))
            }
        }
        for (invalid in listOf<MigrationRecord.() -> Unit>(
            { setString("tenantCode", "intruder") }, { setString("tenantCode", null) },
            { addString("tenantCode", "intruder") }, { setStringSet("tenantCode", null) },
        )) {
            val catalog = script(invalid)
            assertGuard("Protected historical field", rejectStart(MIGRATE_EXISTING, catalog, policy))
            unchanged(catalog)
        }
        val retry = script { setString("summary", "legacy") }
        start(MIGRATE_EXISTING, retry, policy) { store ->
            store.transactional(readonly = true) {
                val row = RecordV2.all().toList().single()
                assertEquals(originalId, row.xdId)
                assertEquals("legacy", row.summary)
            }
        }
        readDisk { session ->
            assertTrue(ScalarMigrationScripts(retry).pendingIds(session).isEmpty())
            assertNotNull(session.schema.getClass("ArchivedItem").getProperty("tenantCode"))
            session.activeTransaction.query("select from ArchivedItem").use { rows ->
                assertEquals("tenant-1", (rows.entityStream().iterator().asSequence().single() as EntityImpl)
                    .getProperty<String>("tenantCode"))
            }
        }
    }

    @Test fun inheritedClientCompositeBackingAndReservedHelperRejectHistoricalWrites() = isolated {
        install(ClientRecordV1, ClientLeafV1)
        val originalId = start(CREATE_ONLY) { store -> store.transactional {
            ClientLeafV1.new { name = "before"; legacy = "archive"; tenant = "tenant-1"; unused = "obsolete" }.xdId
        } }
        disk { session -> session.schema.getClass("ClientLeaf").createIndex(INDEX, "NOTUNIQUE", "legacy", "tenant") }
        install(ClientRecordV2, ClientLeafV2)
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, name ->
            owner == "ClientRecord" && name == "tenant"
        })
        val id = "protected-composite-backing"
        fun script(edit: MigrationRecord.() -> Unit) = listOf(MigrationScript(id) {
            query("ClientLeaf", polymorphic = false).single().apply {
                setString("name", "partial")
                edit()
            }
        })
        fun unchanged(catalog: List<Migration>) = readDisk { session ->
            assertEquals(listOf(id), ScalarMigrationScripts(catalog).pendingIds(session))
            session.activeTransaction.query("select from ClientLeaf").use { rows ->
                val row = rows.entityStream().iterator().asSequence().single() as EntityImpl
                assertEquals("before", row.getProperty<String>("name"))
                assertEquals("archive", row.getProperty<String>("legacy"))
                assertEquals("tenant-1", row.getProperty<String>("tenant"))
            }
            assertTrue(session.schema.indexExists(INDEX))
        }
        fun rejected(guard: String, edit: MigrationRecord.() -> Unit) {
            val catalog = script(edit)
            assertGuard(guard, rejectStart(MIGRATE_EXISTING, catalog, policy))
            unchanged(catalog)
        }
        rejected("Protected historical field") { setString("legacy", "intruder") }
        rejected("Protected historical field") { setString("legacy", null) }
        rejected("Protected historical field") { setString("tenant", null) }
        rejected("Not an approved application field") { setString("_dnqTemp_legacy", "intruder") }
        val retry = script { setString("name", "after") }
        start(MIGRATE_EXISTING, retry, policy) { store ->
            store.transactional(readonly = true) {
                val row = ClientLeafV2.all().toList().single()
                assertEquals(originalId, row.xdId)
                assertEquals("after", row.name)
            }
        }
        readDisk { session ->
            assertTrue(ScalarMigrationScripts(retry).pendingIds(session).isEmpty())
            val root = session.schema.getClass("ClientRecord")
            assertEquals(root.name, assertNotNull(session.schema.getClass("ClientLeaf").getProperty("legacy")).ownerClass.name)
            assertNotNull(root.getProperty("tenant"))
            assertTrue(session.schema.indexExists(INDEX))
            val rowId = session.activeTransaction.query("select from ClientLeaf").use { rows ->
                val row = rows.entityStream().iterator().asSequence().single() as EntityImpl
                assertEquals("archive", row.getProperty<String>("legacy"))
                assertEquals("tenant-1", row.getProperty<String>("tenant"))
                row.identity
            }
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, INDEX))
            index.getRids(session, CompositeKey("archive", "tenant-1")).use { assertEquals(listOf(rowId), it.toList()) }
        }
    }

    private fun assertGuard(guard: String, failure: Throwable) {
        assertTrue(generateSequence(failure) { it.cause }.any { guard in it.message.orEmpty() }, "$failure")
    }

    class CountV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CountV1>(COUNT)
        var label by xdRequiredStringProp(indexed = false)
        var oldCount by xdNullableIntProp(indexed = false)
    }
    class CountV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CountV2>(COUNT)
        var label by xdRequiredStringProp(indexed = false)
    }
    class CountV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CountV3>(COUNT)
        var label by xdRequiredStringProp(indexed = false)
        var note by xdStringProp(indexed = false)
    }

    private companion object {
        const val COUNT = "HistoricalAdmissionCount"
        const val INDEX = "ClientLeaf_legacy_tenant"
    }
}
