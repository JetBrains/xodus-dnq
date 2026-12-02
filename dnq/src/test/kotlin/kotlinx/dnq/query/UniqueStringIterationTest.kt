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
import org.apache.tinkerpop.gremlin.process.traversal.Traversal
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies.GlobalCache
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class UniqueStringIterationTest : DBTest() {
    private enum class Boundary { NONE, CLEAN_FLUSH, DIRTY_FLUSH, RENAME_FLUSH, DIRTY_REVERT, COMMIT }

    @Test fun `first pull without a boundary reads the match`() = checkBoundary(Boundary.NONE)
    @Test fun `first pull after clean flush reads the match`() = checkBoundary(Boundary.CLEAN_FLUSH)
    @Test fun `first pull after dirty flush reads the match`() = checkBoundary(Boundary.DIRTY_FLUSH)
    @Test fun `first pull after flushing a renamed login sees no match`() = checkBoundary(Boundary.RENAME_FLUSH)
    @Test fun `first pull after dirty revert reads the match`() = checkBoundary(Boundary.DIRTY_REVERT)
    @Test fun `first pull after commit fails at hasNext`() = checkBoundary(Boundary.COMMIT)

    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE") // Test toggle lives in the adapter module.
    private fun checkBoundary(boundary: Boundary) {
        val property = "dnq.query.directReads.enabled"
        val previous = System.getProperty(property)
        val previousScan = FullScanDetection.testMode
        val previousCollector = GremlinQueryCollector.setEnabledForTests(false)
        FullScanDetection.disable()
        try {
            for (enabled in listOf(false, true)) {
                System.setProperty(property, enabled.toString())
                val login = "member-$enabled"
                val member = transactional { User.new { this.login = login; skill = 1 } }
                val id = member.entity.id
                val iterator = transactional { session ->
                    val before = store.persistentStore.requireActiveTransaction()
                    val iterator = BaseUser.all().query(BaseUser::login eq login).iterator()
                    when (boundary) {
                        Boundary.NONE, Boundary.COMMIT -> Unit
                        Boundary.CLEAN_FLUSH -> session.flush()
                        Boundary.DIRTY_FLUSH -> {
                            User.new { this.login = "unrelated-$enabled"; skill = 1 }
                            session.flush()
                            assertNotSame(before, store.persistentStore.requireActiveTransaction())
                        }
                        Boundary.RENAME_FLUSH -> {
                            member.login = "renamed-$enabled"
                            session.flush()
                            assertNotSame(before, store.persistentStore.requireActiveTransaction())
                        }
                        Boundary.DIRTY_REVERT -> {
                            User.new { this.login = "unrelated-$enabled"; skill = 1 }
                            session.revert()
                            assertNotSame(before, store.persistentStore.requireActiveTransaction())
                        }
                    }
                    if (boundary != Boundary.COMMIT) {
                        val expected = if (boundary == Boundary.RENAME_FLUSH) emptyList() else listOf(id)
                        val tx = store.persistentStore.requireActiveTransaction() as YTDBStoreTransactionImpl
                        val translates = tx.activeYtdbSession().configuration!!
                            .getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED)
                        val direct = enabled && translates && !GremlinQueryCollector.enabled && !FullScanDetection.enabled
                        observeTraversals { count ->
                            assertEquals(expected.isNotEmpty(), iterator.hasNext(), "enabled=$enabled")
                            assertEquals(if (direct) 0 else 1, count(), "first pull at $boundary, enabled=$enabled")
                            assertEquals(expected, iterator.asSequence().map { it.entity.id }.toList(), "enabled=$enabled")
                        }
                    }
                    iterator
                }
                if (boundary == Boundary.COMMIT) {
                    assertEquals(null, store.persistentStore.getCurrentTransaction())
                    observeTraversals { count ->
                        assertEquals("No active transactions on the current thread",
                            assertFailsWith<IllegalStateException> { iterator.hasNext() }.message)
                        assertEquals(0, count(), "No transaction means neither form can run")
                    }
                }
            }
        } finally {
            GremlinQueryCollector.setEnabledForTests(previousCollector)
            if (previousScan) FullScanDetection.enableForTests() else FullScanDetection.disable()
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }

    // Native traversals do not necessarily notify the engine's query listener.
    private fun observeTraversals(run: (() -> Int) -> Unit) {
        val graph = StaticStoreContainer.dbProvider!!.graph as YTDBGraphInternal
        val original = GlobalCache.getStrategies(graph.javaClass)
        var count = 0
        val observer = object : AbstractTraversalStrategy<TraversalStrategy.VerificationStrategy>(),
            TraversalStrategy.VerificationStrategy {
            override fun apply(traversal: Traversal.Admin<*, *>) {
                if (traversal.isRoot) count++
            }
        }
        GlobalCache.registerStrategies(graph.javaClass, original.clone().addStrategies(observer))
        try {
            run { count }
        } finally {
            GlobalCache.registerStrategies(graph.javaClass, original)
        }
    }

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
