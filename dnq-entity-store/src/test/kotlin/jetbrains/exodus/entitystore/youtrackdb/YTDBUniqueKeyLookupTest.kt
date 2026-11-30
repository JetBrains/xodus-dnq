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
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertex
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import io.mockk.mockkObject
import io.mockk.verify
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals

/**
 * `first` tries the unique index for one equality. Each case checks the result against
 * the original Gremlin query in the same transaction.
 */
class YTDBUniqueKeyLookupTest {
    companion object {
        private const val BASE = "UniqueKeyBase"
        private const val CHILD = "UniqueKeyChild"
        private const val SIBLING = "UniqueKeySibling"
        private const val PLAIN = "UniqueKeyPlain"
        private const val NON_UNIQUE = "UniqueKeyNonUnique"
        private const val COMPOSITE = "UniqueKeyComposite"
        private const val KEY = "key"
        private const val NAME = "name"
    }

    @Rule
    @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false)

    private fun createSchema() {
        db.withTxSession { session ->
            val base = session.createVertexClassWithClassId(BASE)
            base.createProperty(KEY, PropertyType.STRING).setCollate("ci")
            base.createIndex("${BASE}_key_unique", SchemaClass.INDEX_TYPE.UNIQUE, KEY)
            session.createVertexClassWithClassId(CHILD).addSuperClass(base)
            session.createVertexClassWithClassId(SIBLING).addSuperClass(base)

            session.createVertexClassWithClassId(PLAIN).createProperty(KEY, PropertyType.STRING).setCollate("ci")
            session.createVertexClassWithClassId(NON_UNIQUE).apply {
                createProperty(KEY, PropertyType.STRING).setCollate("ci")
                createIndex("${NON_UNIQUE}_key", SchemaClass.INDEX_TYPE.NOTUNIQUE, KEY)
            }
            session.createVertexClassWithClassId(COMPOSITE).apply {
                createProperty(KEY, PropertyType.STRING).setCollate("ci")
                createProperty(NAME, PropertyType.STRING)
                createIndex("${COMPOSITE}_key_name", SchemaClass.INDEX_TYPE.UNIQUE, KEY, NAME)
            }
        }
    }

    /** MATCH translation on, as in production: its string comparison follows the property collation. */
    private fun <R> inTx(action: (YTDBStoreTransactionImpl) -> R): R = db.withStoreTx { tx ->
        val configuration = tx.activeYtdbSession().configuration!!
        val flag = GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED
        val previous = configuration.getValueAsBoolean(flag)
        try {
            configuration.setValue(flag, true)
            action(tx)
        } finally {
            configuration.setValue(flag, previous)
        }
    }

    private fun create(tx: YTDBStoreTransactionImpl, label: String, key: String, name: String) =
        tx.newEntity(label).apply {
            setProperty(KEY, key)
            setProperty(NAME, name)
        }

    private fun query(tx: YTDBStoreTransactionImpl, label: String, key: String, polymorphic: Boolean) =
        YTDBEntityIterable.where(label, tx.getStore(), GremlinBlock.PropEqual(KEY, key), polymorphic)

    /** Asserts the index-path answer, its equality with the Gremlin query, and the access path used. */
    private fun assertFirst(
        tx: YTDBStoreTransactionImpl,
        label: String,
        key: String,
        expectedName: String?,
        polymorphic: Boolean = true,
        indexed: Boolean? = true,
    ) {
        mockkObject(tx) {
            val first = query(tx, label, key, polymorphic).first
            when (indexed) {
                true -> verify(exactly = 0) { tx.g() }
                false -> verify(atLeast = 1) { tx.g() }
                null -> Unit
            }

            // Check the access path before running the reference query.
            val reference = query(tx, label, key, polymorphic).traversal().limit(1)
                .use { it.tryNext().orElse(null) as YTDBVertex? }
            val referenceShape = reference?.let { it.id() to it.value<String>(NAME) }
            assertEquals(expectedName, referenceShape?.second, "Gremlin reference for $label.$KEY=$key")
            assertEquals(referenceShape, first?.let { (it.id as YTDBEntityId).asOId() to it.getProperty(NAME) },
                "first for $label.$KEY=$key, polymorphic=$polymorphic")
        }
    }

    @Test
    fun `committed records are found through the unique index with class checks`() {
        createSchema()
        inTx { tx ->
            create(tx, BASE, "Base-1", "base")
            create(tx, CHILD, "Child-1", "child")
            create(tx, SIBLING, "Sibling-1", "sibling")
        }
        inTx { tx ->
            assertFirst(tx, BASE, "Base-1", "base")
            assertFirst(tx, BASE, "base-1", "base") // case-insensitive collation
            assertFirst(tx, BASE, "Child-1", "child")
            assertFirst(tx, CHILD, "Child-1", "child")
            assertFirst(tx, SIBLING, "Child-1", null)
            assertFirst(tx, CHILD, "Base-1", null)
            assertFirst(tx, BASE, "Child-1", null, polymorphic = false)
            assertFirst(tx, BASE, "Base-1", "base", polymorphic = false)
            assertFirst(tx, BASE, "missing", null, indexed = false)
        }
    }

    @Test
    fun `changes made earlier in the transaction are visible`() {
        createSchema()
        inTx { tx ->
            create(tx, CHILD, "Child-1", "child")
            create(tx, SIBLING, "Sibling-1", "sibling")
        }
        inTx { tx ->
            create(tx, CHILD, "New-1", "new")
            // The original query finds the new record even when the index has no entry yet.
            assertFirst(tx, BASE, "New-1", "new", indexed = false)

            query(tx, CHILD, "Child-1", true).first!!.setProperty(KEY, "Renamed-1")
            // A pending rename does not prevent the shortcut for a different record.
            mockkObject(tx) {
                assertEquals("sibling", query(tx, BASE, "Sibling-1", true).first?.getProperty(NAME))
                verify(exactly = 0) { tx.g() }
            }
            assertFirst(tx, BASE, "Child-1", null, indexed = false)
            assertFirst(tx, BASE, "Renamed-1", "child", indexed = null)

            tx.deleteEntity(query(tx, SIBLING, "Sibling-1", true).first!!.id)
            assertFirst(tx, BASE, "Sibling-1", null, indexed = null)
        }
    }

    @Test
    fun `queries without a single-property unique index keep the traversal`() {
        createSchema()
        inTx { tx ->
            create(tx, PLAIN, "Plain-1", "plain")
            create(tx, NON_UNIQUE, "NonUnique-1", "non-unique")
            create(tx, COMPOSITE, "Composite-1", "composite")
        }
        inTx { tx ->
            assertFirst(tx, PLAIN, "Plain-1", "plain", indexed = false)
            assertFirst(tx, NON_UNIQUE, "NonUnique-1", "non-unique", indexed = false)
            assertFirst(tx, COMPOSITE, "Composite-1", "composite", indexed = false)
        }
    }

    @Test
    fun `a transaction with schema changes keeps the traversal`() {
        createSchema()
        inTx { tx -> create(tx, BASE, "Base-1", "base") }
        inTx { tx ->
            tx.activeYtdbSession().schema.getClass(BASE)!!.createProperty("added", PropertyType.STRING)
            assertFirst(tx, BASE, "Base-1", "base", indexed = false)
        }
    }
}
