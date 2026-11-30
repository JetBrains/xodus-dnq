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
package jetbrains.exodus.entitystore.youtrackdb

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.sql.executor.InternalExecutionPlan
import com.jetbrains.youtrackdb.internal.core.sql.executor.resultset.ExecutionStream
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class YTDBUniqueStringQueryTest {
    companion object {
        private const val BASE = "UniqueStringBase"
        private const val CHILD = "UniqueStringChild"
        private const val SIBLING = "UniqueStringSibling"
        private const val PLAIN = "UniqueStringPlain"
        private const val INDEX = "UniqueStringBase_lookupKey"
        private const val KEY = "lookupKey"
        private const val NAME = "name"
    }

    @Rule
    @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false)

    private fun createSchema() {
        db.withTxSession { session ->
            val base = session.createVertexClassWithClassId(BASE)
            base.createProperty(KEY, PropertyType.STRING).setCollate("ci")
            base.createIndex(INDEX, SchemaClass.INDEX_TYPE.UNIQUE, KEY)
            session.createVertexClassWithClassId(CHILD).addSuperClass(base)
            session.createVertexClassWithClassId(SIBLING).addSuperClass(base)
            session.createVertexClassWithClassId(PLAIN).createProperty(KEY, PropertyType.STRING)
        }
    }

    private fun create(tx: YTDBStoreTransactionImpl, type: String, key: String, name: String) =
        tx.newEntity(type).apply {
            setProperty(KEY, key)
            setProperty(NAME, name)
        }

    private fun query(tx: YTDBStoreTransactionImpl, type: String, key: String, polymorphic: Boolean = true) =
        YTDBEntityIterable.where(type, tx.getStore(), GremlinBlock.PropEqual(KEY, key), polymorphic)

    private fun assertFirst(
        tx: YTDBStoreTransactionImpl,
        type: String,
        key: String,
        expectedName: String?,
        direct: Boolean = true,
        polymorphic: Boolean = true,
        checkIndex: Boolean = false,
    ) {
        val session = tx.activeYtdbSession()
        val activeBefore = session.activeQueries.size
        val query = query(tx, type, key, polymorphic)
        val sql = "SELECT FROM `$type` WHERE `$KEY` = :key LIMIT 1"
        mockkObject(tx, session) {
            var directCalls = 0
            every { session.queryStarted(any(), any()) } answers {
                val rows = secondArg<Any>() as? LocalResultSet
                val plan = rows?.internalExecutionPlan
                if (plan?.statement == sql) {
                    directCalls++
                    assertEquals(key, plan.context.inputParameters["key"])
                    if (checkIndex) {
                        val text = plan.prettyPrint(0, 2)
                        assertTrue(text.contains("FETCH FROM INDEX $INDEX"), text)
                    }
                }
                callOriginal()
            }
            val first = query.first
            assertEquals(if (direct) 1 else 0, directCalls)
            verify(exactly = if (direct) 0 else 1) { tx.g() }
            val result = first?.let { (it.id as YTDBEntityId).asOId() to it.getProperty(NAME) }
            assertEquals(activeBefore, session.activeQueries.size)
            assertEquals(expectedName, result?.second)

            // Run the reference last so it cannot process pending writes before the direct query.
            val reference = query.traversal().limit(1).use { it.tryNext().orElse(null) }
            assertEquals(reference?.let { it.id() to it.value<String>(NAME) }, result)
        }
    }

    @Test
    fun `first uses a parameterized index query and keeps class and string semantics`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, CHILD, "O'Reilly É", "child") }
        for (translate in listOf(true, false)) {
            db.withStoreTx { tx ->
                val config = tx.activeYtdbSession().configuration!!
                val flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED
                val original = config.getValueAsBoolean(flag)
                try {
                    config.setValue(flag, translate)
                    assertFirst(tx, BASE, "O'REILLY é", "child", direct = translate, checkIndex = translate)
                    assertFirst(tx, CHILD, "O'Reilly É", "child", direct = translate)
                    assertFirst(tx, BASE, "not present", null, direct = translate)
                    assertFirst(tx, BASE, "O'Reilly É", null, direct = false, polymorphic = false)
                    assertFirst(tx, PLAIN, "not present", null, direct = false)
                } finally {
                    config.setValue(flag, original)
                }
            }
        }
    }

    @Test
    fun `first keeps the full equality predicate for a shortened index key`() {
        createSchema()
        val prefix = db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val index = (session.schema.getClass(BASE) as SchemaClassInternal).getClassIndex(session, INDEX)!!
            "x".repeat(index.keyPrefixLength().also { check(it > 0) })
        }
        db.withStoreTx { tx -> create(tx, CHILD, "${prefix}a", "child") }
        db.withStoreTx { tx ->
            assertFirst(tx, BASE, "${prefix}A", "child")
            assertFirst(tx, BASE, "${prefix}b", null)
            assertFirst(tx, BASE, prefix, null)
        }
    }

    @Test
    fun `first processes pending inserts renames and deletes`() {
        createSchema()
        val committed = db.withStoreTx { tx -> create(tx, CHILD, "old", "child").id }
        db.withStoreTx { tx ->
            create(tx, CHILD, "inserted", "new")
            assertFirst(tx, CHILD, "inserted", "new")
            tx.getEntity(committed).setProperty(KEY, "renamed")
            assertFirst(tx, BASE, "old", null)
            assertFirst(tx, BASE, "renamed", "child")
            tx.deleteEntity(committed)
            assertFirst(tx, BASE, "renamed", null)
        }
    }

    @Test
    fun `first sees a pending insert under a key previously indexed for a sibling`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, SIBLING, "shared", "sibling") }
        db.withStoreTx(failOnRollback = false) { tx ->
            create(tx, CHILD, "shared", "child")
            assertFirst(tx, CHILD, "shared", "child")
            tx.abort()
        }
    }

    @Test
    fun `first keeps Gremlin for an exact session default and pending schema edits`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, CHILD, "child", "child") }
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val config = session.configuration!!
            val flag = GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT
            val original = config.getValueAsBoolean(flag)
            try {
                config.setValue(flag, false)
                assertFirst(tx, BASE, "child", null, direct = false)
            } finally {
                config.setValue(flag, original)
            }
            session.schema.getClass(BASE)!!.createProperty("extra", PropertyType.STRING)
            assertFirst(tx, BASE, "child", "child", direct = false)
        }
    }

    @Test
    fun `startup failure propagates without rolling back the transaction`() {
        createSchema()
        db.withStoreTx(failOnRollback = false) { tx ->
            val session = tx.activeYtdbSession()
            val failure = IllegalStateException("pending callback failed")
            val hook = object : RecordHook {
                override fun onTrigger(type: RecordHook.TYPE, record: DBRecord) {
                    if (type == RecordHook.TYPE.BEFORE_CREATE) throw failure
                }
            }
            session.registerHook(hook)
            try {
                create(tx, CHILD, "pending", "child")
                mockkObject(tx) {
                    assertSame(failure, assertFailsWith<IllegalStateException> { query(tx, BASE, "pending").first })
                    verify(exactly = 0) { tx.g() }
                }
                assertTrue(session.isTxActive)
                assertTrue(session.activeQueries.isEmpty())
            } finally {
                session.unregisterHook(hook)
                tx.abort()
            }
        }
    }

    @Test
    fun `failure after startup closes the real stream and plan without retrying`() {
        createSchema()
        db.withStoreTx { tx -> create(tx, CHILD, "key", "child") }
        db.withStoreTx { tx ->
            val session = tx.activeYtdbSession()
            val failure = IllegalStateException("result failed")
            var stream: ExecutionStream? = null
            var plan: InternalExecutionPlan? = null
            try {
                mockkObject(tx, session) {
                    every { session.queryStarted(any(), any()) } answers {
                        val rows = secondArg<LocalResultSet>()
                        plan = rows.internalExecutionPlan.also { mockkObject(it) }
                        stream = (LocalResultSet::class.java.getDeclaredField("stream").apply { isAccessible = true }
                            .get(rows) as ExecutionStream).also { mockkObject(it) }
                        every { stream!!.hasNext(any()) } throws failure
                        callOriginal()
                    }
                    assertSame(failure, assertFailsWith<IllegalStateException> { query(tx, BASE, "key").first })
                    verify(exactly = 1) { stream!!.close(any()) }
                    verify(exactly = 1) { plan!!.close() }
                    verify(exactly = 0) { tx.g() }
                    assertTrue(session.activeQueries.isEmpty())
                }
            } finally {
                stream?.let { unmockkObject(it) }
                plan?.let { unmockkObject(it) }
            }
        }
    }
}
