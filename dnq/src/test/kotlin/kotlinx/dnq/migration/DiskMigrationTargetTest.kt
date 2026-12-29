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
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.CREATE_OR_MIGRATE
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiskMigrationTargetTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun createsAndReopensOnlyTheExactTarget() {
        val base = folder.root.toPath()
        fun <T> start(name: String, mode: DiskStartupMode, action: (DiskMigrationTarget) -> T) =
            withDiskMigrationTarget(base, name, "admin", "password", mode, validAssurances, block = action)

        start("people", CREATE_ONLY) { target ->
            assertTrue(target.exclusivelyCreated)
            target.withSession { session ->
                val tx = session.begin()
                session.schema.createVertexClass("Person")
                tx.newVertex("Person").setProperty("firstName", "Dana")
                tx.commit()
            }
        }
        assertTrue(Files.isDirectory(base.resolve("people")))

        val redirected = assertFailsWith<IllegalArgumentException> {
            start("other/../people", OPEN_EXISTING) { error("Released a redirected target") }
        }
        assertTrue(redirected.message!!.contains("not a plain database name"))

        val existing = assertFailsWith<IllegalStateException> {
            start("people", CREATE_ONLY) { error("Released an existing target to create-only startup") }
        }
        assertTrue(existing.message!!.contains("target already exists"))
        val missing = assertFailsWith<IllegalStateException> {
            start("other", OPEN_EXISTING) { error("Released a missing target to open-existing startup") }
        }
        assertTrue(missing.message!!.contains("exact DISK target is absent"))
        assertFalse(Files.exists(base.resolve("other")))

        val params = YTDBDatabaseParams.builder().withDatabasePath(base.toString())
            .withDatabaseType(DatabaseType.DISK).withDatabaseName("other").build()
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
            assertFalse(manager.exists("other"))
        }

        val name = start("people", OPEN_EXISTING) { target ->
            assertFalse(target.exclusivelyCreated)
            target.withSession { session ->
                session.beginReadOnly()
                val read = session.activeTransaction
                try {
                    read.query("select firstName from Person").use { rows ->
                        rows.toList().single().getProperty<String>("firstName")
                    }
                } finally {
                    read.rollback()
                }
            }
        }
        assertEquals("Dana", name)
    }

    @Test
    fun combinedModeReportsTheEffectiveCreationOrMigrationMode() {
        val base = folder.root.toPath()
        fun <T> start(mode: DiskStartupMode, action: (DiskMigrationTarget) -> T) =
            withDiskMigrationTarget(base, "people", "admin", "password", mode, validAssurances, block = action)

        start(CREATE_OR_MIGRATE) { target ->
            assertEquals(CREATE_ONLY, target.mode)
            assertTrue(target.exclusivelyCreated)
        }
        start(CREATE_OR_MIGRATE) { target ->
            assertEquals(MIGRATE_EXISTING, target.mode)
            assertFalse(target.exclusivelyCreated)
        }
    }

    @Test
    fun combinedModeRejectsAliasesAndOccupiedInvalidTargets() {
        val base = folder.root.toPath()
        Files.createDirectory(base.resolve("real"))
        Files.createSymbolicLink(base.resolve("alias"), base.resolve("real"))
        Files.createSymbolicLink(base.resolve("dangling"), base.resolve("missing"))
        Files.createDirectory(base.resolve("directory"))
        Files.writeString(base.resolve("file"), "not a database")
        for (name in listOf("alias", "dangling", "directory", "file")) {
            var released = false
            assertFailsWith<IllegalStateException> {
                withDiskMigrationTarget(base, name, "admin", "password", CREATE_OR_MIGRATE, validAssurances) {
                    released = true
                }
            }
            assertFalse(released, "Released an invalid target: $name")
        }
        assertFalse(Files.exists(base.resolve("missing")))
    }

    @Test
    fun combinedModeDoesNotCreateAnAbsentTargetWithoutAssurances() {
        val base = folder.root.toPath()
        val failure = assertFailsWith<IllegalStateException> {
            withDiskMigrationTarget(
                base, "people", "admin", "password", CREATE_OR_MIGRATE,
                validAssurances.copy(exclusiveTarget = false),
            ) { error("Released target without exclusivity") }
        }
        assertTrue(failure.message!!.contains("requires launcher exclusivity"))
        assertFalse(Files.exists(base.resolve("people")))
    }

    @Test
    fun rejectsMissingAssurancesBeforeCreatingTarget() {
        val base = folder.root.toPath()
        for (assurances in listOf(
            validAssurances.copy(exclusiveTarget = false),
            validAssurances.copy(unfilteredAdminAccess = false),
            validAssurances.copy(safelyDecodableStorage = false),
        )) {
            val failure = assertFailsWith<IllegalStateException> {
                withDiskMigrationTarget(base, "people", "admin", "password", CREATE_ONLY, assurances) {
                    error("Released a target without launcher assurances")
                }
            }
            assertTrue(failure.message!!.contains("requires launcher exclusivity"))
            assertFalse(Files.exists(base.resolve("people")))
        }
    }

    private val validAssurances = DiskStartupAssurances(true, true, true)
}
