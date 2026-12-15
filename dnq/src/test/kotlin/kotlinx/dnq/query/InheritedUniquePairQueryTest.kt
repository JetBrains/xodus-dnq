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
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package kotlinx.dnq.query

import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMetricsListener
import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal

import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.EntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import kotlinx.dnq.DBTest
import kotlinx.dnq.InheritedIndexSchemaTest
import kotlinx.dnq.InheritedIndexSchemaTest.DeepLeft
import kotlinx.dnq.InheritedIndexSchemaTest.DeepRight
import kotlinx.dnq.InheritedIndexSchemaTest.DeepRoot
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class InheritedUniquePairQueryTest : DBTest() {
    open class Namespace(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Namespace>()
    }

    abstract class KeyOwner(entity: Entity) : Namespace(entity) {
        companion object : XdNaturalEntityType<KeyOwner>()
        var key by xdRequiredStringProp(unique = true)
    }

    class EntryLeft(entity: Entity) : KeyOwner(entity) {
        companion object : XdNaturalEntityType<EntryLeft>()
    }

    class EntryRight(entity: Entity) : KeyOwner(entity) {
        companion object : XdNaturalEntityType<EntryRight>()
    }

    override fun registerEntityTypes() {
        XdModel.registerNodes(EntryLeft, EntryRight)
    }

    private val backing = "KeyOwner_key_unique"

    private fun assertPairAbsent() = StaticStoreContainer.dbProvider!!.withSession { session ->
        assertEquals(setOf("OFunction.name", "ORole.name", "OSecurityPolicy.name", "OUser.name", "nameIndex",
            "Namespace_localEntityId", "KeyOwner_localEntityId", "EntryLeft_localEntityId", "EntryRight_localEntityId",
            backing), session.schema.indexes)
    }

    private fun ids(query: XdQuery<out KeyOwner>): List<EntityId> = query.toList().map { it.entityId }

    private fun assertEquality(value: String, left: EntityId?, right: EntityId?) {
        val predicate = KeyOwner::key eq value
        assertEquals(listOfNotNull(left), ids(EntryLeft.query(predicate)), "left equality for $value")
        assertEquals(listOfNotNull(right), ids(EntryRight.query(predicate)), "right equality for $value")
        assertEquals(listOfNotNull(left, right), ids(KeyOwner.query(predicate)), "parent equality for $value")
    }

    @Test
    fun depthIndependentFirstSetupQueryVisibilityAndConstraints() {
        for (legacy in listOf(false, true)) {
            InheritedIndexSchemaTest().withDeepVerification(databaseHome.resolve("depth-$legacy"), legacy) { active ->
                fun equality(key: Int, left: EntityId?, right: EntityId?) {
                    val predicate = DeepRoot::key eq key
                    assertEquals(listOfNotNull(left), DeepLeft.query(predicate).toList().map { it.entityId })
                    assertEquals(listOfNotNull(right), DeepRight.query(predicate).toList().map { it.entityId })
                    assertEquals(listOfNotNull(left, right).sorted(), DeepRoot.query(predicate).toList().map { it.entityId }.sorted())
                }
                val (left, right) = active.transactional {
                    val leftRow = DeepLeft.new {
                        key = 12
                        bucket = 7
                    }
                    val rightRow = DeepRight.new {
                        key = 15
                        bucket = 7
                    }
                    leftRow to rightRow
                }
                active.transactional(readonly = true) {
                    val transaction = active.persistentStore.currentTransaction as YTDBStoreTransactionImpl
                    val graphTx = (transaction.g().graph as YTDBGraphInternal).tx()
                    fun <T : XdEntity> observed(query: XdQuery<T>, expected: List<EntityId>, index: String) {
                        val plans = mutableListOf<String>()
                        graphTx.withQueryMonitoringMode(QueryMonitoringMode.LIGHTWEIGHT).withQueryListener(
                            QueryMetricsListener { details, _, _ ->
                                details.executionPlan?.let { plans.add(it.prettyPrint(0, 2)) }
                            }
                        )
                        val actual = try {
                            query.toList().map { it.entityId }.sortedBy { it.toString() }
                        } finally {
                            graphTx.withQueryListener(QueryMetricsListener.NO_OP)
                        }
                        assertEquals(expected, actual, "DNQ executed plans for $index: $plans")
                        assertTrue(plans.any { index in it }, "Expected $index in executed plans: $plans")
                    }
                    val session = transaction.activeYtdbSession()
                    val recordKeys = session.activeTransaction.query("select key from DeepLeft").use { rows ->
                        rows.stream().map { it.getProperty<Int>("key") }.toList()
                    }
                    val backing = checkNotNull(session.sharedContext.indexManager.getIndex(session, "DeepRoot_key_unique"))
                    val rids = backing.getRids(session, 12).use { it.toList() }
                    assertEquals(listOf(12), recordKeys)
                    assertEquals(1, rids.size)
                    observed(DeepLeft.query(DeepRoot::key eq 12), listOf(left.entityId), "DeepRoot_key_unique")
                    observed(DeepRight.query(DeepRoot::bucket eq 7), listOf(right.entityId), "DeepRoot_bucket")
                    observed(DeepRoot.query(DeepRoot::bucket eq 7), listOf(left.entityId, right.entityId).sortedBy { it.toString() },
                        "DeepRoot_bucket")
                }

                active.transactional { writer ->
                    left.key = 21
                    left.bucket = 8
                    equality(12, null, null)
                    equality(21, left.entityId, null)
                    assertEquals(listOf(right.entityId), DeepRoot.query(DeepRoot::bucket eq 7).toList().map { it.entityId })
                    active.transactional(readonly = true, isNew = true) { equality(12, left.entityId, null) }
                    writer.abort()
                }
                active.transactional(readonly = true) {
                    equality(12, left.entityId, null)
                    equality(21, null, null)
                }

                val added = active.transactional {
                    val row = DeepRight.new {
                        key = 24
                        bucket = 7
                    }
                    equality(24, null, row.entityId)
                    active.transactional(readonly = true, isNew = true) { equality(24, null, null) }
                    row
                }
                for (write in listOf<() -> Unit>(
                    { DeepLeft.new { key = 12 } },
                    { DeepRight.new { key = 12 } },
                    { added.key = 15 },
                    { right.key = 12 }
                )) {
                    val failure = assertFailsWith<ConstraintsValidationException> { active.transactional { write() } }
                    assertTrue(failure.causes.single() is UniqueIndexViolationException)
                    active.transactional(readonly = true) {
                        equality(12, left.entityId, null)
                        equality(15, null, right.entityId)
                        equality(24, null, added.entityId)
                    }
                }
                active.transactional {
                    right.key = 27
                    equality(15, null, null)
                    equality(27, null, right.entityId)
                    active.transactional(readonly = true, isNew = true) {
                        equality(15, null, right.entityId)
                        equality(27, null, null)
                    }
                }
                active.transactional(readonly = true) {
                    equality(15, null, null)
                    equality(27, null, right.entityId)
                }
            }
        }
    }

    private val common = "x".repeat(10_000)
    private val leftValue = common + "a"
    private val rightValue = common + "b"
    private val absentValue = common + "c"
    private val unrelatedValue = "Unrelated"

    private fun assertShortenedCollision() = StaticStoreContainer.dbProvider!!.withSession { session ->
        val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, backing))
        assertEquals("UNIQUE", index.type)
        val collate = index.definition.collate
        val collated = listOf(leftValue, rightValue, absentValue).map { collate.transform(it) as String }
        assertEquals(3, collated.toSet().size)
        val prefix = index.keyPrefixLength()
        assertTrue(prefix in 1 until common.length)
        // The pinned shortener keeps this many UTF-8 bytes for these ASCII values.
        assertEquals(setOf(common.take(prefix)), collated.map { it.take(prefix) }.toSet())
    }

    private fun assertCommittedCollisionRows(left: EntryLeft) {
        assertEquality(leftValue, left.entityId, null)
        assertEquality(rightValue, null, null)
        assertEquality(absentValue, null, null)
        assertEquals(leftValue, left.key)
        assertEquals(listOf(left.entityId), ids(EntryLeft.all()))
        assertEquals(emptyList(), ids(EntryRight.all()))
        assertEquals(listOf(left.entityId), ids(KeyOwner.all()))
    }

    @Test
    fun shortenedDistinctFullKeysMatchBaselineCommitRejection() {
        assertPairAbsent()
        assertShortenedCollision()
        val left = transactional { EntryLeft.new { key = leftValue } }
        // The exact baseline rejects the second insert with both child indexes present.
        var reachedCommit = false
        val failure = assertFailsWith<ConstraintsValidationException> {
            transactional {
                val pending = EntryRight.new { key = rightValue }
                assertEquals(rightValue, pending.key)
                reachedCommit = true
            }
        }
        assertTrue(reachedCommit)
        assertTrue(failure.causes.single() is UniqueIndexViolationException)
        transactional(readonly = true) { assertCommittedCollisionRows(left) }
    }

    @Test
    fun shortenedKeyPendingSiblingEquality() {
        assertPairAbsent()
        assertShortenedCollision()
        val left = transactional { EntryLeft.new { key = leftValue } }
        val unrelated = transactional { EntryLeft.new { key = unrelatedValue } }
        fun verifyCommitted() {
            assertEquality(leftValue, left.entityId, null)
            assertEquality(rightValue, null, null)
            assertEquality(absentValue, null, null)
            assertEquality(unrelatedValue, unrelated.entityId, null)
            assertEquals(leftValue, left.key)
            assertEquals(unrelatedValue, unrelated.key)
            val committed = mapOf(left.entityId to 1, unrelated.entityId to 1)
            assertEquals(committed, ids(EntryLeft.all()).groupingBy { it }.eachCount())
            assertEquals(committed, ids(KeyOwner.all()).groupingBy { it }.eachCount())
            assertEquals(emptyList(), ids(EntryRight.all()))
        }
        transactional {
            verifyCommitted()
            val pending = EntryRight.new { key = rightValue }
            assertEquals(leftValue, left.key)
            assertEquals(rightValue, pending.key)
            assertEquals(unrelatedValue, unrelated.key)
            val predicate = KeyOwner::key eq leftValue
            // YTDB-1823 item 20: only these writer-local reads may lose the committed
            // row when a distinct full String shares its shortened UNIQUE key.
            for (scope in listOf(KeyOwner.query(predicate), EntryLeft.query(predicate))) {
                val actual = ids(scope)
                if (actual.isNotEmpty()) assertEquals(listOf(left.entityId), actual)
            }
            assertEquals(emptyList(), ids(EntryRight.query(predicate)))
            assertEquality(rightValue, null, pending.entityId)
            assertEquality(absentValue, null, null)
            assertEquality(unrelatedValue, unrelated.entityId, null)
            store.transactional(readonly = true, isNew = true) { verifyCommitted() }
            it.abort()
        }
        transactional(readonly = true) { verifyCommitted() }
    }

    @Test
    fun collationConflictsDoNotChangeRows() {
        assertPairAbsent()
        StaticStoreContainer.dbProvider!!.withSession { session ->
            val collate = checkNotNull(session.sharedContext.indexManager.getIndex(session, backing)).definition.collate
            assertEquals(collate.transform("Alpha"), collate.transform("aLPHA"))
        }
        val (left, right, alpha) = transactional {
            Triple(EntryLeft.new { key = "Beta" }, EntryRight.new { key = "Gamma" }, EntryLeft.new { key = "Alpha" })
        }
        fun verify() {
            assertEquality("beta", left.entityId, null)
            assertEquality("gamma", null, right.entityId)
            assertEquality("aLPHA", alpha.entityId, null)
            assertEquals(listOf("Beta", "Gamma", "Alpha"), listOf(left.key, right.key, alpha.key))
        }
        transactional { verify() }
        for ((label, write) in listOf<Pair<String, () -> Unit>>(
            "same subtype insert" to { EntryLeft.new { key = "aLPHA" } },
            "cross sibling insert" to { EntryRight.new { key = "aLPHA" } },
            "same subtype rename" to { left.key = "aLPHA" },
            "cross sibling rename" to { right.key = "aLPHA" }
        )) {
            val failure = assertFailsWith<ConstraintsValidationException>(label) { transactional { write() } }
            assertTrue(failure.causes.single() is UniqueIndexViolationException, label)
            transactional(readonly = true) { verify() }
        }
    }

    @Test
    fun scopedVisibilityAroundInsertRenameAndRollback() {
        assertPairAbsent()
        val sibling = transactional { EntryRight.new { key = "Alpine" } }
        val left = transactional {
            val added = EntryLeft.new { key = "Alpha" }
            assertEquality("alpha", added.entityId, null)
            store.transactional(readonly = true, isNew = true) { assertEquality("alpha", null, null) }
            added
        }
        transactional {
            assertEquality("alpha", left.entityId, null)
            assertEquality("alpine", null, sibling.entityId)
            assertEquals(listOf(left.entityId, sibling.entityId),
                ids(KeyOwner.query(KeyOwner::key startsWith "Al").sortedBy(KeyOwner::key)))
            assertEquals(listOf(left.entityId),
                ids(KeyOwner.query(("Al".."Az") contains KeyOwner::key).sortedBy(KeyOwner::key).take(1)))
            left.key = "Delta"
            assertEquality("Alpha", null, null)
            assertEquality("Delta", left.entityId, null)
            store.transactional(readonly = true, isNew = true) {
                assertEquality("Alpha", left.entityId, null)
                assertEquality("Delta", null, null)
            }
            it.abort()
        }
        transactional(readonly = true) {
            assertEquality("Alpha", left.entityId, null)
            assertEquality("Delta", null, null)
        }
    }
}
