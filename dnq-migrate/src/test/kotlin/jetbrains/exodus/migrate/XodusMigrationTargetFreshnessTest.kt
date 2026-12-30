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
package jetbrains.exodus.migrate

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.shaded.exodus.env.EnvironmentUtil.Companion.newEnvironmentConfig
import jetbrains.shaded.exodus.env.Environments
import kotlinx.dnq.query.toList
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XodusMigrationTargetFreshnessTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `absent DISK target is created once and initialized empty target refuses second import`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { f ->
                f.write { it.newEntity("Item").setProperty("title", "original") }
                f.import()
                f.withRuntime { store ->
                    store.transactional(readonly = true) {
                        assertEquals("original", ImportedItem.all().toList().single().title)
                    }
                }
                assertFails { f.import() }
                f.withRuntime { store ->
                    store.transactional(readonly = true) {
                        assertEquals("original", ImportedItem.all().toList().single().title)
                    }
                }
                f.assertSourceRemains()
            }
        }

    @Test fun `existing empty directory is never interpreted as an absent target`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item") }
            Files.createDirectory(f.targetPath)
            assertFails { f.import() }
            assertTrue(Files.list(f.targetPath).use { it.findAny().isEmpty })
            f.assertSourceRemains()
        }
    }

    @Test fun `target path symlink is never treated as fresh creation`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item") }
            Files.createSymbolicLink(f.targetPath, f.targetDirectory)
            assertFails { f.import() }
            assertTrue(Files.isSymbolicLink(f.targetPath))
            f.assertSourceRemains()
        }
    }

    @Test fun `preprovisioned empty native database is never accepted`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item") }
            val params = YTDBDatabaseParams.builder().withDatabasePath(f.targetDirectory.toString())
                .withDatabaseName(f.databaseName).withDatabaseType(DatabaseType.DISK)
                .withAppUser("admin", "password").build()
            YouTrackDBFactory.createEmbedded(params).use {
                it.create(f.databaseName, DatabaseType.DISK, "admin", "password", "admin")
            }
            assertFails { f.import() }
            assertTrue(Files.exists(f.targetPath))
            f.assertSourceRemains()
        }
    }

    @Test fun `missing source and wrong store name refuse before target creation`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item") }
            f.closeSource()
            assertFails { importXodus(f.source.copyStore("misspelled"), f.target) }
            assertFalse(Files.exists(f.targetPath))
            Environments.newInstance(f.sourceDirectory.toString(), newEnvironmentConfig {
                isGcEnabled = false
            }).use { environment ->
                val transaction = environment.beginReadonlyTransaction()
                try {
                    assertTrue(environment.storeExists("${f.storeName}.entity.types", transaction))
                    assertFalse(environment.storeExists("misspelled.entity.types", transaction),
                        "Rejected store name must not create a source store")
                } finally {
                    transaction.abort()
                }
            }
            assertFails { importXodus(XodusSource(temporary.newFolder("missing").toPath(), f.storeName), f.target) }
            assertFalse(Files.exists(f.targetPath))
        }
    }

    @Test fun `zero source types refuse both preflight and import without creating target`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            assertFails { f.preflight() }
            assertFails { f.import() }
            assertFalse(Files.exists(f.targetPath))
        }
    }

    @Test fun `missing launcher assurances refuse before target creation`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item") }
            f.closeSource()
            val refused = kotlinx.dnq.migration.FreshDiskTarget(f.targetDirectory, f.databaseName, "admin", "password",
                kotlinx.dnq.migration.DiskStartupAssurances(false, true, true))
            assertFails { importXodus(f.source, refused) }
            assertFalse(Files.exists(f.targetPath))
        }
    }

    @Test fun `external schema skip switch cannot bypass import readiness`() = withImportModel(ImportedItem) {
        ApplicationImportFixture(temporary).use { f ->
            f.write { it.newEntity("Item") }
            f.closeSource()
            val old = System.getProperty("dnq.skipSchemaApplication")
            try {
                System.setProperty("dnq.skipSchemaApplication", "true")
                assertFails { importXodus(f.source, f.target) }
            } finally {
                if (old == null) System.clearProperty("dnq.skipSchemaApplication")
                else System.setProperty("dnq.skipSchemaApplication", old)
            }
            assertFalse(Files.exists(f.targetPath))
            f.assertSourceRemains()
        }
    }

    private fun XodusSource.copyStore(name: String) = XodusSource(directory, name, proceedDataRestoreAtAnyCost)
}
