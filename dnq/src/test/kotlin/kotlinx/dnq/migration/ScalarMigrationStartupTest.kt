/*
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
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScalarMigrationStartupTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun upgradesAndReopensWithoutReplayingCommittedScripts() = isolated {
        install(PersonV1)
        val initial = MigrationScript("initial") { error("Ran an initial catalog script") }
        start(CREATE_ONLY, listOf(initial)) { store ->
            assertSame(store, StaticStoreContainer.store)
            store.transactional {
                PersonV1.new { firstName = "Dana"; lastName = "Lee" }
                PersonV1.new { firstName = "Morgan"; lastName = "Day" }
            }
        }
        assertUnpublished()
        rejectStart(CREATE_ONLY)
        var dataOnlyRuns = 0
        val dataOnly = MigrationScript("same-schema") {
            dataOnlyRuns++
            rows("Person").single { it.requireText("firstName") == "Dana" }.writeText("lastName", "Liu")
        }
        start(OPEN_EXISTING, listOf(initial, dataOnly)) { store ->
            assertEquals(setOf("Dana Liu", "Morgan Day"), store.transactional {
                PersonV1.all().toList().map { "${it.firstName} ${it.lastName}" }.toSet()
            })
        }

        install(PersonV2)
        var failedRuns = 0
        val throwing = MigrationScript("display") {
            failedRuns++
            rows("Person").first().writeText("displayName", "must roll back")
            error("failed after editing a row")
        }
        rejectStart(OPEN_EXISTING, listOf(throwing))
        assertEquals(1, failedRuns)
        verifyRolledBack(listOf(throwing))

        val incomplete = MigrationScript("display") {
            failedRuns++
            rows("Person").first().writeText("displayName", "must also roll back")
        }
        rejectStart(OPEN_EXISTING, listOf(incomplete))
        assertEquals(2, failedRuns)
        verifyRolledBack(listOf(incomplete))

        var runs = 0
        val fill = MigrationScript("display") {
            runs++
            rows("Person").forEach { row ->
                row.writeText("displayName", "${row.requireText("firstName")} ${row.requireText("lastName")}")
            }
        }
        val catalog = listOf(initial, dataOnly, fill)
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                assertEquals(setOf("Dana Liu", "Morgan Day"), store.transactional {
                    PersonV2.all().toList().map { it.displayName }.toSet()
                })
            }
            assertUnpublished()
            assertEquals(1, runs)
            assertEquals(1, dataOnlyRuns)
        }
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(session))
            val display = session.schema.getClass("Person").getProperty("displayName")
            assertTrue(display.isMandatory && display.isNotNull)
        }
    }

    @Test
    fun refusesUnsupportedTargetsAndMissingOriginBeforeReleasingServices() = isolated {
        install(PersonV1)
        rejectStart(OPEN_EXISTING)
        assertFalse(Files.exists(base.resolve(NAME)))

        install(IndexedPerson)
        rejectStart(CREATE_ONLY)
        assertFalse(Files.exists(base.resolve(NAME)))

        install(PersonV1)
        // A crash before durable origin looks like physical creation without any history.
        withDiskMigrationTarget(base, NAME, USER, PASSWORD, CREATE_ONLY, assurances) { }
        var ran = false
        val script = MigrationScript("pending") { ran = true }
        val refusal = rejectStart(OPEN_EXISTING, listOf(script))
        assertTrue(refusal.message.orEmpty().contains("OPEN_EXISTING ${base.toRealPath().resolve(NAME)}"))
        assertTrue(refusal.message.orEmpty().contains("history", ignoreCase = true))
        assertFalse(ran)
        readDisk { session -> assertNull(session.schema.getClass("DnqMigrationHistory")) }
    }

    @Test
    fun runtimeInitializationFailureDoesNotPublishAndAllowsFreshReopen() = isolated {
        install(PersonV1)
        val failure = IllegalStateException("entity-type initialization failed")
        PersonV1.onInitialize = {
            assertTrue(StaticStoreContainer.store.isOpen) // private startup thread view
            assertNull(StaticStoreContainer.dbProvider)
            throw failure
        }
        assertSame(failure, assertFailsWith<IllegalStateException> {
            start(CREATE_ONLY) { error("Released services after failed runtime initialization") }
        })
        assertUnpublished()

        PersonV1.onInitialize = {}
        lateinit var runtime: TransientEntityStoreImpl
        val servicesFailure = IllegalStateException("service failed after startup")
        assertSame(servicesFailure, assertFailsWith<IllegalStateException> {
            start(OPEN_EXISTING) { store ->
                runtime = store
                throw servicesFailure
            }
        })
        assertFalse(runtime.isOpen)
        assertUnpublished()
    }

    private fun verifyRolledBack(catalog: List<MigrationScript>) = readDisk { session ->
        val display = session.schema.getClass("Person").getProperty("displayName")
        assertFalse(display.isMandatory || display.isNotNull)
        assertEquals(listOf("display"), ScalarMigrationScripts(catalog).pendingIds(session))
        session.activeTransaction.query("select firstName, displayName from Person order by firstName").use { rows ->
            assertEquals(listOf("Dana" to null, "Morgan" to null), rows.toList().map {
                it.getProperty<String>("firstName") to it.getProperty<String>("displayName")
            })
        }
    }

    private val base get() = folder.root.toPath()
    private val assurances = DiskStartupAssurances(true, true, true)

    private fun <T> start(
        mode: DiskStartupMode,
        scripts: List<MigrationScript> = emptyList(),
        services: (TransientEntityStoreImpl) -> T,
    ): T = StaticStoreContainer.withMigratedDiskStore(base, NAME, USER, PASSWORD, mode, assurances, scripts, services)

    private fun rejectStart(mode: DiskStartupMode, scripts: List<MigrationScript> = emptyList()): Throwable {
        var released = false
        val failure = assertFails { start(mode, scripts) { released = true } }
        assertFalse(released, "Released services on a failed startup")
        assertUnpublished()
        return failure
    }

    private fun readDisk(block: (DatabaseSessionEmbedded) -> Unit) =
        withDiskMigrationTarget(base, NAME, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            target.withSession { session ->
                session.beginReadOnly()
                val tx = session.activeTransaction
                try { block(session) } finally { tx.rollback() }
            }
        }

    private fun install(type: XdNaturalEntityType<*>) {
        XdModel.hierarchy.clear()
        XdModel.registerNode(type)
    }

    private fun assertUnpublished() {
        assertNull(StaticStoreContainer.db)
        assertNull(StaticStoreContainer.dbProvider)
        assertFailsWith<IllegalStateException> { StaticStoreContainer.store }
    }

    private fun isolated(body: () -> Unit) {
        val container = StaticStoreContainer
        val backing = StaticStoreContainer::class.java.getDeclaredField("_store").apply { isAccessible = true }
        val previousStore = backing.get(container)
        val previousProvider = container.dbProvider
        val previousDatabase = container.db
        val hierarchy = XdModel.hierarchy.toMap()
        val plugins = XdModel.plugins.toList()
        backing.set(container, null)
        container.dbProvider = null
        container.db = null
        XdModel.plugins.clear()
        try {
            body()
        } finally {
            PersonV1.onInitialize = {}
            XdModel.hierarchy.clear()
            XdModel.hierarchy.putAll(hierarchy)
            XdModel.plugins.clear()
            XdModel.plugins.addAll(plugins)
            backing.set(container, previousStore)
            container.dbProvider = previousProvider
            container.db = previousDatabase
        }
    }

    class PersonV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PersonV1>("Person") {
            var onInitialize: () -> Unit = {}
            override fun initEntityType() = onInitialize()
        }
        var firstName by xdRequiredStringProp()
        var lastName by xdRequiredStringProp()
    }

    class PersonV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PersonV2>("Person")
        var firstName by xdRequiredStringProp()
        var lastName by xdRequiredStringProp()
        var displayName by xdRequiredStringProp()
    }

    class IndexedPerson(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedPerson>("Person")
        var firstName by xdRequiredStringProp(indexed = true)
    }

    private companion object {
        const val NAME = "people"
        const val USER = "admin"
        const val PASSWORD = "password"
    }
}
