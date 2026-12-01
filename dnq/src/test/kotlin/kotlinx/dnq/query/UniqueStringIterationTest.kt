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
package kotlinx.dnq.query

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import kotlinx.dnq.DBTest
import kotlinx.dnq.store.container.StaticStoreContainer
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UniqueStringIterationTest : DBTest() {
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE") // Test toggle lives in the adapter module.
    @Test
    fun `singleton and page iteration skip a session removal before the stored record is deleted`() {
        val userId = transactional { User.new {
            login = "member"
            skill = 1
        }.entity.id }
        val property = "dnq.query.directReads.enabled"
        val previous = System.getProperty(property)
        val previousScan = FullScanDetection.testMode
        val previousCollector = GremlinQueryCollector.setEnabledForTests(false)
        FullScanDetection.disable()
        try {
            val results = listOf(false, true).map { enabled ->
                System.setProperty(property, enabled.toString())
                transactional { session ->
                    val tx = store.persistentStore.requireActiveTransaction() as YTDBStoreTransactionImpl
                    val graph = StaticStoreContainer.dbProvider!!.graph as YTDBGraphInternal
                    var traversals = 0
                    graph.tx().withQueryListener { _, _, _ -> traversals++ }
                    val equality = BaseUser.all().query(BaseUser::login eq "member")
                    fun <T> checkForm(read: () -> T): T {
                        val translates = tx.activeYtdbSession().configuration!!
                            .getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED)
                        val direct = enabled && translates && !GremlinQueryCollector.enabled && !FullScanDetection.enabled
                        val expectedTraversals = if (direct) 0 else 1
                        val before = traversals
                        return read().also { assertEquals(expectedTraversals, traversals - before) }
                    }
                    fun read() = listOf(
                        checkForm { listOfNotNull(equality.singleOrNull()?.entity?.id) },
                        checkForm { equality.take(2).toList().map { it.entity.id } },
                    )
                    val before = read()
                    assertEquals(listOf(listOf(userId), listOf(userId)), before)
                    equality.singleOrNull()!!.delete()
                    assertTrue(tx.entityExists(userId))
                    val engine = tx.activeYtdbSession().activeTransaction
                    assertEquals(0, engine.recordOperationsCount)
                    assertTrue(engine.indexOperations.isEmpty())
                    val after = read()
                    assertEquals(listOf(emptyList(), emptyList()), after)
                    session.abort()
                    before to after
                }
            }
            assertEquals(results.first(), results.last())
        } finally {
            GremlinQueryCollector.setEnabledForTests(previousCollector)
            if (previousScan) FullScanDetection.enableForTests()
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }
}
