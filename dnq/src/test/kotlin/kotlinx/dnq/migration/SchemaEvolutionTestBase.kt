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
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.store.container.StaticStoreContainer
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Each launch gets a fresh manager. Only the database directory survives across versions. */
abstract class SchemaEvolutionTestBase {
    @get:Rule val folder = TemporaryFolder()
    private val assurances = DiskStartupAssurances(true, true, true)

    protected fun <T> start(
        mode: DiskStartupMode,
        scripts: List<Migration> = emptyList(),
        cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
        autoIndexSimpleProperties: Boolean = false,
        services: (TransientEntityStoreImpl) -> T,
    ): T = StaticStoreContainer.withMigratedDiskStore(
        folder.root.toPath(), DATABASE, USER, PASSWORD, mode, assurances, scripts, cleanup,
        autoIndexSimpleProperties = autoIndexSimpleProperties, services = services,
    )

    protected fun rejectStart(
        mode: DiskStartupMode, scripts: List<Migration> = emptyList(),
        cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(),
        autoIndexSimpleProperties: Boolean = false,
    ): Throwable {
        var released = false
        val failure = assertFails { start(mode, scripts, cleanup, autoIndexSimpleProperties) { released = true } }
        assertFalse(released, "Released services on failed startup")
        assertNull(StaticStoreContainer.dbProvider)
        assertFailsWith<IllegalStateException> { StaticStoreContainer.store }
        return failure
    }

    protected fun <T> disk(block: (DatabaseSessionEmbedded) -> T): T = withDiskMigrationTarget(
        folder.root.toPath(), DATABASE, USER, PASSWORD, DiskStartupMode.OPEN_EXISTING, assurances,
    ) { target -> target.withSession(block) }

    protected fun <T> readDisk(block: (DatabaseSessionEmbedded) -> T): T = disk { session ->
        session.beginReadOnly()
        try { block(session) } finally { session.activeTransaction.rollback() }
    }

    protected fun install(vararg types: XdNaturalEntityType<*>) {
        XdModel.hierarchy.clear()
        XdModel.registerNodes(*types)
    }

    protected fun isolated(block: () -> Unit) {
        val container = StaticStoreContainer
        val field = StaticStoreContainer::class.java.getDeclaredField("_store").apply { isAccessible = true }
        val store = field.get(container)
        val provider = container.dbProvider
        val database = container.db
        val hierarchy = XdModel.hierarchy.toMap()
        val plugins = XdModel.plugins.toList()
        field.set(container, null)
        container.dbProvider = null
        container.db = null
        XdModel.plugins.clear()
        try {
            block()
        } finally {
            XdModel.hierarchy.clear()
            XdModel.hierarchy.putAll(hierarchy)
            XdModel.plugins.clear()
            XdModel.plugins.addAll(plugins)
            field.set(container, store)
            container.dbProvider = provider
            container.db = database
        }
    }

    private companion object {
        const val DATABASE = "schema-evolution"
        const val USER = "admin"
        const val PASSWORD = "password"
    }
}
