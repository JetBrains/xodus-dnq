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

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObsoleteSchemaMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun removesObsoleteDeclarationAfterScriptsWithoutErasingRawOrClientData() = isolated {
        install(RecordV1)
        start(CREATE_ONLY) { store ->
            store.transactional { RecordV1.new { retired = "legacy"; client = "tenant-1" } }
        }

        install(RecordV2)
        val ownership = MigrationCleanupPolicy(isClientProperty = { owner, name ->
            owner == "ArchivedItem" && name == "tenantCode"
        })
        val scriptId = "copy-retired-into-summary"
        val interrupted = MigrationScript(scriptId) {
            val row = query("ArchivedItem").single()
            row.setString("summary", row.getStringNotNull("retired"))
            error("interrupt before declaration cleanup")
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(interrupted), ownership)
        assertTrue(failure.mentions("interrupt before declaration cleanup"), "$failure")
        readDisk { session ->
            assertNotNull(session.schema.getClass("ArchivedItem").getProperty("retired"))
        }
        val catalog = listOf(MigrationScript(scriptId) {
            val row = query("ArchivedItem").single()
            row.setString("summary", row.getStringNotNull("retired"))
        })
        start(MIGRATE_EXISTING, catalog, ownership) { store ->
            assertEquals("legacy", store.transactional(readonly = true) { RecordV2.all().toList().single().summary })
        }
        readDisk { session ->
            val cls = session.schema.getClass("ArchivedItem")
            assertNull(cls.getProperty("retired"))
            val client = assertNotNull(cls.getProperty("tenantCode"))
            assertEquals(PropertyType.STRING, client.type)
            assertTrue(client.isMandatory && client.isNotNull)
            session.activeTransaction.query("select from ArchivedItem").use { rows ->
                val row = rows.entityStream().iterator().asSequence().single() as EntityImpl
                assertEquals("legacy", row.rawEntries.single { it.key == "retired" && it.value.exists() }.value.value)
                assertEquals("tenant-1", row.getProperty<String>("tenantCode"))
            }
        }
    }

    @Test
    fun keepsInheritedScalarNeededByClientIndexWhenRemovingObsoleteDeclarations() =
        preservesInheritedClientIndex(removeObsolete = true)

    @Test
    fun keepsInheritedScalarAndClientIndexWhenDeclarationCleanupIsDisabled() =
        preservesInheritedClientIndex(removeObsolete = false)

    private fun preservesInheritedClientIndex(removeObsolete: Boolean) = isolated {
        val retained = "ClientLeaf_legacy_tenant"
        val removed = "ClientRecord_unused"
        install(ClientRecordV1, ClientLeafV1)
        val originalId = start(CREATE_ONLY) { store ->
            store.transactional {
                ClientLeafV1.new { name = "before"; legacy = "archive"; tenant = "tenant-1"; unused = "retired" }.xdId
            }
        }
        // This is the client's own composite, not a DNQ non-unique link index. Both
        // properties are inherited by the indexed child, but only one is client-owned.
        withDiskMigrationTarget(folder.root.toPath(), DATABASE, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            target.withSession { session ->
                session.schema.getClass("ClientLeaf").createIndex(retained, "NOTUNIQUE", "legacy", "tenant")
            }
        }
        val (indexId, rowId) = readDisk { session ->
            val index = session.installed(retained)
            assertTrue(session.schema.indexExists(removed))
            index.getRids(session, CompositeKey("archive", "tenant-1")).use { index.indexId to it.toList().single() }
        }

        install(ClientRecordV2, ClientLeafV2)
        val policy = MigrationCleanupPolicy(removeObsoleteScalarDeclarations = removeObsolete, isClientProperty = { owner, name ->
            owner == "ClientRecord" && name == "tenant"
        })
        var executions = 0
        val edit = MigrationScript("rename-client-record") {
            val row = query("ClientLeaf").single()
            assertEquals("archive", row.getStringNotNull("legacy"))
            row.setString("name", "after")
            executions++
        }
        val catalog = listOf(edit)
        start(MIGRATE_EXISTING, catalog, policy) {}
        start(OPEN_EXISTING, catalog, policy) { store ->
            store.transactional(readonly = true) {
                val row = ClientLeafV2.all().toList().single()
                assertEquals(originalId, row.xdId)
                assertEquals("after", row.name)
            }
        }
        assertEquals(1, executions)
        readDisk { session ->
            assertTrue(ScalarMigrationScripts(catalog).pendingIds(session).isEmpty())
            val root = session.schema.getClass("ClientRecord")
            val inherited = assertNotNull(session.schema.getClass("ClientLeaf").getProperty("legacy"))
            assertEquals(root.name, inherited.ownerClass.name)
            assertFalse(inherited.isMandatory || inherited.isNotNull)
            val client = root.getProperty("tenant")
            assertTrue(client.isMandatory && client.isNotNull)
            assertEquals(!removeObsolete, root.getProperty("unused") != null)
            assertFalse(session.schema.indexExists(removed))
            val index = session.installed(retained)
            assertEquals(indexId, index.indexId)
            index.getRids(session, CompositeKey("archive", "tenant-1")).use { assertEquals(listOf(rowId), it.toList()) }
        }
    }

    @Test
    fun openRejectsObsoleteIndexesAndMigrationDropsThemEvenWhenKeepingScalarDeclarations() = isolated {
        install(IndexedEntryV1, Reviewer)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val reviewer = Reviewer.new()
                IndexedEntryV1.new { name = "alpha"; retired = "retain-me"; rank = 1; this.reviewer = reviewer }
                IndexedEntryV1.new { name = "beta"; retired = "legacy"; rank = 2; this.reviewer = reviewer }
            }
        }
        val retainedId = readDisk { session ->
            assertTrue(session.installed("Entry_name_unique").isUnique)
            assertFalse(session.installed("Entry_out_Entry__reviewer_link_retired").isUnique)
            session.installed("Entry_out_Entry__reviewer_link_rank").indexId
        }

        install(IndexedEntryV2, Reviewer)
        val keep = MigrationCleanupPolicy(removeObsoleteScalarDeclarations = false)
        var runs = 0
        val catalog = listOf(MigrationScript("reuse-name") {
            runs++
            val beta = query("Entry").single { it.getStringNotNull("name") == "beta" }
            assertEquals("legacy", beta.getStringNotNull("retired"))
            // Cleanup must remove V1's unique constraint before the first script.
            beta.setString("name", "alpha")
        })
        val rejection = rejectStart(OPEN_EXISTING, catalog, keep)
        assertTrue(rejection.mentions("Entry_name_unique") || rejection.mentions("Entry_out_Entry__reviewer_link_retired"), "$rejection")
        assertEquals(0, runs)
        readDisk { session ->
            assertTrue(session.schema.indexExists("Entry_name_unique"))
            assertTrue(session.schema.indexExists("Entry_out_Entry__reviewer_link_retired"))
            val retired = session.schema.getClass("Entry").getProperty("retired")
            assertTrue(retired.isMandatory && retired.isNotNull)
        }

        start(MIGRATE_EXISTING, catalog, keep) { store ->
            assertEquals(1, runs)
            store.transactional {
                val old = IndexedEntryV2.all().toList()
                assertEquals(mapOf(1 to "alpha", 2 to "alpha"), old.associate { it.rank to it.name })
                val reviewer = Reviewer.all().toList().single()
                assertTrue(old.all { it.reviewer == reviewer })
                IndexedEntryV2.new { name = "alpha"; rank = 3; this.reviewer = reviewer }
            }
        }
        readDisk { session ->
            val retired = assertNotNull(session.schema.getClass("Entry").getProperty("retired"))
            assertEquals(PropertyType.STRING, retired.type)
            assertFalse(retired.isMandatory || retired.isNotNull)
            assertFalse(session.schema.indexExists("Entry_name_unique"))
            assertFalse(session.schema.indexExists("Entry_out_Entry__reviewer_link_retired"))
            assertEquals(retainedId, session.installed("Entry_out_Entry__reviewer_link_rank").indexId)
            session.activeTransaction.query("select rank, retired from Entry order by rank").use { rows ->
                assertEquals(listOf(1 to "retain-me", 2 to "legacy", 3 to null), rows.toList().map {
                    it.getProperty<Int>("rank") to it.getProperty<String>("retired")
                })
            }
        }
    }

    @Test
    fun supersedingReleaseWithoutLinkIndexesRemovesSuccessfulBackingFromPartialBuild() = isolated {
        val (catalog, firstId) = interruptTicketIndexBuild()
        install(Ticket, Reviewer)

        val rejection = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(rejection.mentions(TICKET_NAME_UNIQUE), "$rejection")
        readDisk { session -> assertEquals(firstId, session.installed(TICKET_NAME_UNIQUE).indexId) }

        start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional {
                val existing = Ticket.all().toList().associateBy { it.name }
                assertEquals(mapOf("alpha" to 11, "beta" to 11), existing.mapValues { it.value.scope })
                val reviewer = Reviewer.all().toList().single()
                assertTrue(existing.values.all { it.reviewer == reviewer })
                Ticket.new { name = "alpha"; scope = 11; this.reviewer = reviewer }
            }
        }
        start(OPEN_EXISTING, catalog) { store ->
            assertEquals(listOf("alpha", "alpha", "beta"), store.transactional(readonly = true) {
                Ticket.all().toList().map { it.name }.sorted()
            })
        }
        readDisk { session ->
            assertFalse(session.schema.indexExists(TICKET_NAME_UNIQUE))
            assertFalse(session.schema.indexExists(TICKET_REVIEWER_SCOPE_UNIQUE))
            assertTrue(session.schema.indexExists("Ticket_localEntityId"))
            assertTrue(session.schema.indexExists("Ticket__reviewer_link_in_out_unique"))
        }
    }

    @Test
    fun retryOfSameReleaseKeepsSuccessfulBackingFromPartialBuild() = isolated {
        val (catalog, firstId) = interruptTicketIndexBuild()
        val repair = MigrationScript("repair-reviewer-scope") {
            val beta = query("Ticket").single { it.getStringNotNull("name") == "beta" }
            assertEquals(11, beta.get("scope", Int::class))
            beta.set("scope", Int::class, 22)
        }
        start(MIGRATE_EXISTING, catalog + repair) { store ->
            assertEquals(mapOf("alpha" to 11, "beta" to 22), store.transactional(readonly = true) {
                IndexedTicket.all().toList().associate { it.name to it.scope }
            })
        }
        readDisk { session ->
            assertEquals(firstId, session.installed(TICKET_NAME_UNIQUE).indexId)
            assertTrue(session.installed(TICKET_REVIEWER_SCOPE_UNIQUE).isUnique)
        }
    }

    private fun interruptTicketIndexBuild() = run {
        install(Ticket, Reviewer)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val reviewer = Reviewer.new()
                Ticket.new { name = "alpha"; scope = 11; this.reviewer = reviewer }
                Ticket.new { name = "beta"; scope = 22; this.reviewer = reviewer }
            }
        }
        install(IndexedTicket, Reviewer)
        var runs = 0
        val catalog = listOf(MigrationScript("merge-reviewer-scopes") {
            assertEquals(1, ++runs, "A committed script must not replay during recovery")
            query("Ticket").single { it.getStringNotNull("name") == "beta" }.set("scope", Int::class, 11)
        })
        val failure = assertIs<UniqueIndexViolationException>(rejectStart(MIGRATE_EXISTING, catalog))
        assertEquals(TICKET_REVIEWER_SCOPE_UNIQUE, assertIs<RecordDuplicatedException>(failure.cause).indexName)
        assertEquals(1, runs)
        val firstId = readDisk { session ->
            val first = session.installed(TICKET_NAME_UNIQUE)
            assertTrue(first.isUnique)
            assertFalse(session.schema.indexExists(TICKET_REVIEWER_SCOPE_UNIQUE))
            val identity = session.activeTransaction.query("select from Ticket where name = 'alpha'").use { rows ->
                rows.entityStream().iterator().asSequence().single().identity
            }
            assertEquals(listOf(identity), first.getRids(session, "alpha").use { it.toList() })
            first.indexId
        }
        catalog to firstId
    }

    private val assurances = DiskStartupAssurances(true, true, true)

    private fun <T> start(
        mode: DiskStartupMode,
        scripts: List<MigrationScript> = emptyList(),
        cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
        services: (TransientEntityStoreImpl) -> T,
    ): T = StaticStoreContainer.withMigratedDiskStore(
        folder.root.toPath(), DATABASE, USER, PASSWORD, mode, assurances,
        scripts = scripts, cleanup = cleanup, autoIndexSimpleProperties = false, services = services,
    )

    private fun rejectStart(
        mode: DiskStartupMode,
        scripts: List<MigrationScript>,
        cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
    ): Throwable {
        var published = false
        val failure = assertFails { start(mode, scripts, cleanup) { published = true } }
        assertFalse(published)
        assertNull(StaticStoreContainer.dbProvider)
        assertFailsWith<IllegalStateException> { StaticStoreContainer.store }
        return failure
    }

    private fun <T> readDisk(block: (DatabaseSessionEmbedded) -> T): T = withDiskMigrationTarget(
        folder.root.toPath(), DATABASE, USER, PASSWORD, OPEN_EXISTING, assurances,
    ) { target ->
        target.withSession { session ->
            session.beginReadOnly()
            val tx = session.activeTransaction
            try { block(session) } finally { tx.rollback() }
        }
    }

    private fun DatabaseSessionEmbedded.installed(name: String) =
        assertNotNull(sharedContext.indexManager.getIndex(this, name), "Missing physical backing $name")

    private fun Throwable.mentions(name: String) = generateSequence(this) { it.cause }.any { name in it.message.orEmpty() }

    private fun install(vararg types: XdNaturalEntityType<*>) {
        XdModel.hierarchy.clear()
        XdModel.registerNodes(*types)
    }

    private fun isolated(body: () -> Unit) {
        val container = StaticStoreContainer
        val storeField = StaticStoreContainer::class.java.getDeclaredField("_store").apply { isAccessible = true }
        val store = storeField.get(container)
        val provider = container.dbProvider
        val database = container.db
        val hierarchy = XdModel.hierarchy.toMap()
        val plugins = XdModel.plugins.toList()
        storeField.set(container, null)
        container.dbProvider = null
        container.db = null
        XdModel.plugins.clear()
        try {
            body()
        } finally {
            XdModel.hierarchy.clear()
            XdModel.hierarchy.putAll(hierarchy)
            XdModel.plugins.clear()
            XdModel.plugins.addAll(plugins)
            storeField.set(container, store)
            container.dbProvider = provider
            container.db = database
        }
    }

    class RecordV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RecordV1>("ArchivedItem")
        var retired by xdRequiredStringProp(indexed = false)
        var client by xdRequiredStringProp(indexed = false, dbName = "tenantCode")
    }

    class RecordV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RecordV2>("ArchivedItem")
        var summary by xdRequiredStringProp(indexed = false)
    }

    open class ClientRecordV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ClientRecordV1>("ClientRecord")
        var name by xdRequiredStringProp(indexed = false)
        var legacy by xdRequiredStringProp(indexed = false)
        var tenant by xdRequiredStringProp(indexed = false)
        var unused by xdRequiredStringProp(indexed = true)
    }

    class ClientLeafV1(entity: Entity) : ClientRecordV1(entity) {
        companion object : XdNaturalEntityType<ClientLeafV1>("ClientLeaf")
    }

    open class ClientRecordV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ClientRecordV2>("ClientRecord")
        var name by xdRequiredStringProp(indexed = false)
    }

    class ClientLeafV2(entity: Entity) : ClientRecordV2(entity) {
        companion object : XdNaturalEntityType<ClientLeafV2>("ClientLeaf")
    }

    class Reviewer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Reviewer>("Reviewer")
    }

    class IndexedEntryV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedEntryV1>("Entry") {
            override val compositeIndices = listOf(listOf(IndexedEntryV1::name))
            override val nonUniqueCompositeIndices = listOf(
                listOf(IndexedEntryV1::reviewer, IndexedEntryV1::retired),
                listOf(IndexedEntryV1::reviewer, IndexedEntryV1::rank),
            )
        }
        var name by xdRequiredStringProp(indexed = false)
        var retired by xdRequiredStringProp(indexed = false)
        var rank by xdRequiredIntProp(indexed = false)
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class IndexedEntryV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedEntryV2>("Entry") {
            override val nonUniqueCompositeIndices = listOf(listOf(IndexedEntryV2::reviewer, IndexedEntryV2::rank))
        }
        var name by xdRequiredStringProp(indexed = false)
        var rank by xdRequiredIntProp(indexed = false)
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class Ticket(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Ticket>("Ticket")
        var name by xdRequiredStringProp(indexed = false)
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var scope by xdRequiredIntProp(indexed = false)
    }

    class IndexedTicket(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedTicket>("Ticket") {
            override val compositeIndices = listOf(
                listOf(IndexedTicket::name),
                listOf(IndexedTicket::reviewer, IndexedTicket::scope),
            )
        }
        var name by xdRequiredStringProp(indexed = false)
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var scope by xdRequiredIntProp(indexed = false)
    }

    private companion object {
        const val DATABASE = "obsolete-schema"
        const val USER = "admin"
        const val PASSWORD = "password"
        const val TICKET_NAME_UNIQUE = "Ticket_name_unique"
        const val TICKET_REVIEWER_SCOPE_UNIQUE = "Ticket_out_Ticket__reviewer_link_scope_unique"
    }
}
