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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class YouTrackDbSchemaInitializerLinkIndicesTest {
    @Rule
    @JvmField
    val youTrackDb = InMemoryYouTrackDB(initializeIssueSchema = false)

    @Test
    fun `startup creates and reuses an inherited scalar-first index across two real links`() {
        fun start() = preparedYTDBModel(youTrackDb.provider) {
            entity("Base") {
                property("code", "int")
                index(IndexedField("code", true), IndexedField("right", false), IndexedField("left", false))
            }
            entity("Leaf", "Base")
            entity("Target")
            association("Base", "left", "Target", AssociationEndCardinality._0_n)
            association("Base", "right", "Target", AssociationEndCardinality._0_n)
        }

        start()
        val (sourceId, rightId, leftId) = youTrackDb.withStoreTx { tx ->
            val owner = createVertexAndSetLocalEntityId(tx, "Leaf")
            val right = createVertexAndSetLocalEntityId(tx, "Target")
            val left = createVertexAndSetLocalEntityId(tx, "Target")
            owner.property("code", 7)
            owner.addSimpleEdge("right", right)
            owner.addSimpleEdge("left", left)
            Triple(owner.id(), right.id(), left.id())
        }
        // Reopening against a populated class must reuse its compatible committed index.
        start()

        youTrackDb.withTxSession { session ->
            val manager = session.sharedContext.indexManager
            val left = Vertex.getEdgeLinkFieldName(Direction.OUT, edgeClassName("left"))
            val right = Vertex.getEdgeLinkFieldName(Direction.OUT, edgeClassName("right"))
            val name = "Base_code_${left}_${right}_unique"
            val index = assertNotNull(manager.getIndex(session, name))
            assertEquals("Base", index.definition.className)
            assertEquals(listOf("code", "$right by value", "$left by value"), index.definition.fieldsToIndex)
            assertFalse(index.definition.isNullValuesIgnored)
            assertEquals(listOf(sourceId), index.getRids(session, CompositeKey(7, rightId, leftId)).use { it.toList() })
            assertTrue(index.getRids(session, CompositeKey(7, leftId, rightId)).use { it.toList().isEmpty() })
            assertFalse(session.schema.indexExists("Leaf_code_${left}_${right}_unique"))
        }
    }

    @Test
    fun `startup leaves a user link bag alone when creating a native association index`() {
        val userField = "owner_targetEntityId"
        youTrackDb.withTxSession { session ->
            val target = session.schema.createVertexClass("Target")
            session.schema.createVertexClass("Source").createProperty(userField, PropertyType.LINKBAG, target)
        }
        preparedYTDBModel(youTrackDb.provider) {
            entity("Target")
            entity("Source") { index(IndexedField("owner", false)) }
            association("Source", "owner", "Target", AssociationEndCardinality._0_n)
        }
        val (sourceId, targetId) = youTrackDb.withStoreTx { tx ->
            val source = createVertexAndSetLocalEntityId(tx, "Source")
            val target = createVertexAndSetLocalEntityId(tx, "Target")
            source.addSimpleEdge("owner", target)
            source.id() to target.id()
        }
        val bag = Vertex.getEdgeLinkFieldName(Direction.OUT, edgeClassName("owner"))
        youTrackDb.withTxSession { session ->
            val property = session.schema.getClass("Source").getProperty(userField)
            assertEquals(PropertyType.LINKBAG, property.type)
            assertEquals("Target", property.linkedClass?.name)
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "Source_${bag}_unique"))
            assertEquals(listOf("$bag by value"), index.definition.fieldsToIndex)
            assertEquals(listOf(sourceId), index.getRids(session, targetId).use { it.toList() })
        }
    }

    @Test
    fun `startup rejects a bare link bag definition under the native name`() {
        val link = Vertex.getEdgeLinkFieldName(Direction.OUT, edgeClassName("owner"))
        preparedYTDBModel(youTrackDb.provider) {
            entity("Source")
            entity("Target")
            association("Source", "owner", "Target", AssociationEndCardinality._0_n)
        }
        youTrackDb.withTxSession { session ->
            session.schema.getClass("Source").createIndex("Source_${link}_unique", "UNIQUE", link)
        }
        val error = assertFailsWith<IllegalStateException> {
            preparedYTDBModel(youTrackDb.provider) {
                entity("Source") { index(IndexedField("owner", false)) }
                entity("Target")
                association("Source", "owner", "Target", AssociationEndCardinality._0_n)
            }
        }
        assertTrue(error.message.orEmpty().contains("Native index 'Source_${link}_unique' conflicts"))
    }

    @Test
    fun `native uniqueness tracks real edge adds and deletes`() {
        preparedYTDBModel(youTrackDb.provider) {
            entity("Source") {
                property("code", "int")
                index(IndexedField("code", true), IndexedField("owner", false))
            }
            entity("Target")
            association("Source", "owner", "Target", AssociationEndCardinality._0_n)
        }

        // The equal scalar values are allowed while the target values differ.
        val (firstId, secondId, targetIds) = youTrackDb.withStoreTx { tx ->
            val first = tx.newEntity("Source")
            val second = tx.newEntity("Source")
            val a = tx.newEntity("Target")
            val b = tx.newEntity("Target")
            first.setProperty("code", 7)
            second.setProperty("code", 7)
            first.addLink("owner", a)
            second.addLink("owner", b)
            Triple(first.id, second.id, a.id to b.id)
        }

        assertFailsWith<RecordDuplicatedException> {
            youTrackDb.withStoreTx { tx ->
                tx.getEntity(secondId).addLink("owner", tx.getEntity(targetIds.first))
            }
        }
        youTrackDb.withStoreTx { tx ->
            val target = tx.getEntity(targetIds.first)
            tx.getEntity(firstId).deleteLink("owner", target)
            tx.getEntity(secondId).addLink("owner", target)
        }
        youTrackDb.withStoreTx { tx ->
            assertEquals(setOf(targetIds.first, targetIds.second), tx.getEntity(secondId).getLinks("owner").map { it.id }.toSet())
        }
    }

    @Test
    fun `nonunique native index allows duplicate targets and optional scalar values`() {
        preparedYTDBModel(youTrackDb.provider) {
            entity("Source") {
                property("code", "int")
                index(false, IndexedField("code", true), IndexedField("owner", false))
            }
            entity("Target")
            association("Source", "owner", "Target", AssociationEndCardinality._0_n)
        }

        val (sourceIds, targetId) = youTrackDb.withStoreTx { tx ->
            val target = createVertexAndSetLocalEntityId(tx, "Target")
            val sources = List(2) {
                createVertexAndSetLocalEntityId(tx, "Source").apply { addSimpleEdge("owner", target) }.id()
            }
            sources.toSet() to target.id()
        }

        youTrackDb.withTxSession { session ->
            val bag = Vertex.getEdgeLinkFieldName(Direction.OUT, edgeClassName("owner"))
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "Source_code_$bag"))
            assertFalse(index.isUnique)
            assertFalse(index.definition.isNullValuesIgnored)
            val indexedIds = index.getRids(session, CompositeKey(null, targetId)).use { it.map { rid -> rid.toString() }.toList() }
            assertEquals(sourceIds.map { it.toString() }.sorted(), indexedIds.sorted())
            assertTrue(session.schema.indexExists("Source_code"))
        }
    }

    @Test
    fun `link duplicates are allowed if there is no indices`() {
        val model = model {
            entity("type1") {
                property("prop1", "int")
            }
            association("type1", "ass1", "type1", AssociationEndCardinality._0_n)
        }

        youTrackDb.withSession { oSession ->
            oSession.applySchemaInTx(model, indexForEverySimpleProperty = false)
        }

        val edgeClassName = edgeClassName("ass1")
        youTrackDb.withStoreTx { tx ->
            val e1 = tx.newEntity("type1")
            e1.setProperty("prop1", 1)
            val e2 = tx.newEntity("type1")
            e2.setProperty("prop1", 2)

            e1.addLink("ass1", e2)
            e1.addLink("ass1", e2)
        }

        youTrackDb.withTxSession { oSession ->
            val v1 =
                oSession.activeTransaction.query("select from type1").vertexStream().toList()
                    .first { it.getProperty<Int>("prop1") == 1 }
            val links: MutableIterable<Vertex> = v1.getVertices(Direction.OUT, edgeClassName)
            assertEquals(2, links.count())
        }
    }

    @Test
    fun `link duplicates are forbidden if indices are created`() {
        val model = model {
            entity("type1") {
                property("prop1", "int")
            }
            association("type1", "ass1", "type1", AssociationEndCardinality._0_n)
        }

        youTrackDb.withSession { oSession ->
            val (indices) = oSession.applySchemaInTx(model, indexForEverySimpleProperty = false)
            oSession.applyIndicesInTx(indices)
        }

        val edgeClassName = edgeClassName("ass1")
        // trying to add the same edge in a single transaction
        val (id1, id2) = youTrackDb.withStoreTx { tx ->
            val e1 = tx.newEntity("type1")
            val e2 = tx.newEntity("type1")
            e1.setProperty("prop1", 1)
            e2.setProperty("prop1", 2)

            e1.addLink("ass1", e2)
            e1.addLink("ass1", e2)
            Pair(e1.id, e2.id)
        }

        // trying to add the same edge in another transaction
        youTrackDb.withStoreTx { tx ->
            val e1 = tx.getEntity(id1)
            val e2 = tx.getEntity(id2)
            e1.addLink("ass1", e2)
        }

        youTrackDb.withTxSession { oSession ->
            val v1 =
                oSession.activeTransaction.query("select from type1").vertexStream().toList()
                    .first { it.getProperty<Int>("prop1") == 1 }
            val links: MutableIterable<Vertex> = v1.getVertices(Direction.OUT, edgeClassName)
            assertEquals(1, links.count())
        }
    }
}