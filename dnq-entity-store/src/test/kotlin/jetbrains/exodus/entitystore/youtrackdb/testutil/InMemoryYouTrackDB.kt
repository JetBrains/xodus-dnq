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
package jetbrains.exodus.entitystore.youtrackdb.testutil

import YTDBDatabaseProviderFactory
import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphEmbedded
import jetbrains.exodus.entitystore.youtrackdb.*
import jetbrains.exodus.entitystore.youtrackdb.testutil.Issues.Links.IN_PROJECT
import jetbrains.exodus.entitystore.youtrackdb.testutil.Issues.Links.ON_BOARD
import jetbrains.exodus.entitystore.youtrackdb.testutil.Projects.Links.HAS_ISSUE
import org.junit.rules.ExternalResource
import java.io.File
import java.nio.file.Files
import kotlin.io.path.absolutePathString

class InMemoryYouTrackDB(
    private val initializeIssueSchema: Boolean = true,
    private val autoInitializeSchemaBuddy: Boolean = true,
    private val databaseType: DatabaseType = DatabaseType.MEMORY,
) : ExternalResource() {

    private lateinit var db: YouTrackDBImpl
    lateinit var store: YTDBPersistentEntityStore
        private set

    lateinit var provider: YTDBDatabaseProvider
    lateinit var schemaBuddy: YTDBSchemaBuddyImpl
    lateinit var params: YTDBDatabaseParams
        private set

    val username = "admin"
    val password = "password"
    val dbName = "testDB"

    override fun before() {
        params = YTDBDatabaseParams.builder()
            .withDatabaseType(databaseType)
            .withDatabasePath(Files.createTempDirectory("youTrackDB_test").absolutePathString())
            .withAppUser(username, password)
            .withDatabaseName(dbName)
            .build()

        db = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
        provider = YTDBDatabaseProviderFactory.createProvider(params, db) as YTDBDatabaseProviderImpl

        if (initializeIssueSchema) {
            provider.withSession { session ->
                session.getOrCreateVertexClass(Issues.CLASS)
                session.getOrCreateVertexClass(Boards.CLASS)
                session.getOrCreateVertexClass(Projects.CLASS)
                session.addAssociation(Issues.CLASS, Boards.CLASS, ON_BOARD, HAS_ISSUE)
                session.addAssociation(Boards.CLASS, Issues.CLASS, HAS_ISSUE, ON_BOARD)
                session.addAssociation(Issues.CLASS, Projects.CLASS, IN_PROJECT, HAS_ISSUE)
                session.addAssociation(Projects.CLASS, Issues.CLASS, HAS_ISSUE, IN_PROJECT)
            }
        }

        schemaBuddy = YTDBSchemaBuddyImpl(provider, autoInitialize = autoInitializeSchemaBuddy)
        store = YTDBPersistentEntityStore(provider, dbName,
            schemaBuddy = schemaBuddy
        )
    }

    override fun after() {
        try {
            db.close()
        } finally {
            if (databaseType == DatabaseType.DISK) File(params.databasePath).deleteRecursively()
        }
    }

    val database get() = db

    fun <R> withStoreTx(failOnRollback: Boolean = true, block: (YTDBStoreTransactionImpl) -> R): R {
        return store.computeInTransaction(failOnRollback) { tx ->
            block(tx as YTDBStoreTransactionImpl)
        }
    }

    fun <R> withTxSession(block: (DatabaseSessionEmbedded) -> R): R {
        return provider.withSession { session ->
            val tx = session.begin()
            val result = block(session)
            if (session.hasActiveTransaction()) {
                tx.commit()
            }
            result
        }
    }

    fun <R> withSession(block: (DatabaseSessionEmbedded) -> R): R {
        return provider.withSession(block)
    }

    fun openSession(): DatabaseSessionEmbedded {
        return (db.cachedPool(dbName, username, password).asGraph() as YTDBGraphEmbedded).acquireSession()
    }
}

internal fun DatabaseSessionEmbedded.hasActiveTransaction(): Boolean {
    return this.isActiveOnCurrentThread && activeTxCount() > 0
}
