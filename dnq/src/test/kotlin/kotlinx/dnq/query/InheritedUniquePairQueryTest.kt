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

import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.EntityId
import kotlinx.dnq.DBTest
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
