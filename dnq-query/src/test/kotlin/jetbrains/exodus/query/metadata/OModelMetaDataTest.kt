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

import YTDBDatabaseProviderFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.PersistentEntityId

import jetbrains.exodus.entitystore.youtrackdb.*
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.entitystore.youtrackdb.testutil.OTestMixin
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OModelMetaDataTest : OTestMixin {
    @Rule
    @JvmField
    val orientDbRule = InMemoryYouTrackDB(initializeIssueSchema = false)

    override val youTrackDb = orientDbRule

    @Test
    fun `prepare() applies the schema to OrientDB`() {
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
        }

        youTrackDb.withSession { session ->
            Assert.assertNull(session.schema.getClass("type1"))
            Assert.assertNull(session.schema.getClass("type2"))
        }

        model.prepare()

        youTrackDb.withSession { session ->
            session.assertVertexClassExists("type1")
            session.assertVertexClassExists("type2")
        }
    }

    @Test
    fun `prepare() works end-to-end on a fresh empty database`() {
        // XD-1283 / AD1: the classId and per-class localEntityId sequences are created on
        // independent, immediately-committed side sessions and must be usable (sequence.next()
        // self-hoists to a pooled session) while the big schema transaction is still open
        val model = oModel(youTrackDb.provider) {
            entity("type1") {
                property("prop1", "int")
                property("prop2", "string")
                index("prop1")
            }
            entity("type2", "type1")
            association("type2", "ass1", "type1", AssociationEndCardinality._0_n)
        }

        model.prepare()

        youTrackDb.withSession { session ->
            session.assertVertexClassExists("type1")
            session.assertHasSuperClass("type2", "type1")
            session.assertAssociationExists("type2", "type1", "ass1", AssociationEndCardinality._0_n)
            session.checkIndex("type1", true, "prop1")
        }

        // data operations work on top of the prepared schema:
        // classIds are assigned, localEntityId sequences are committed and usable
        val store = YTDBPersistentEntityStore(youTrackDb.provider, youTrackDb.dbName, model)
        val id = store.computeInTransaction { tx ->
            val e = tx.newEntity("type2")
            e.setProperty("prop1", 42)
            e.id
        }
        assertTrue(id.typeId >= 0)
        store.executeInTransaction { tx ->
            assertEquals(42, tx.getEntity(id).getProperty("prop1"))
        }
    }

    @Test
    fun `addAssociation() implicitly call prepare() and applies the schema to OrientDB`() {
        oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
            association("type2", "ass1", "type1", AssociationEndCardinality._1)
        }

        youTrackDb.withSession { session ->
            session.assertVertexClassExists("type1")
            session.assertVertexClassExists("type2")
            session.assertAssociationExists("type2", "type1", "ass1", AssociationEndCardinality._1)
        }
    }

    @Test
    fun addAssociation() {
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
        }

        model.prepare()

        model.addAssociation(
            "type2", "type1", AssociationType.Directed, "ass1", AssociationEndCardinality._1,
            false, false, false, false, null,
            null, false, false, false, false
        )

        youTrackDb.withSession { session ->
            session.assertAssociationExists("type2", "type1", "ass1", AssociationEndCardinality._1)
        }
    }

    @Test
    fun `if there is an active session on the current thread, the model uses it`() {
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
        }

        youTrackDb.provider.withSession {
            model.prepare()
            model.addAssociation(
                "type2", "type1", AssociationType.Directed, "ass1", AssociationEndCardinality._1,
                false, false, false, false, null,
                null, false, false, false, false
            )
            model.removeAssociation("type2", "ass1")
        }
    }

    @Test
    fun `if there is an active transaction, model is created in separate session`() {
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
        }

        youTrackDb.withSession { session ->
            val tx = session.begin()
            model.prepare()
            model.addAssociation(
                "type2", "type1", AssociationType.Directed, "ass1", AssociationEndCardinality._1,
                false, false, false, false, null,
                null, false, false, false, false
            )
            model.removeAssociation("type2", "ass1")
            tx.commit()
        }
    }

    @Test
    fun removeAssociation() {
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
            association("type2", "ass1", "type1", AssociationEndCardinality._1)
        }

        model.prepare()
        youTrackDb.withSession { session ->
            session.assertAssociationExists("type2", "type1", "ass1", AssociationEndCardinality._1)
        }
        model.removeAssociation("type2", "ass1")
        assertNull(model.getEntityMetaData("type2")!!.getAssociationEndMetaData("ass1"))
        youTrackDb.withSession { session ->
            session.assertAssociationNotExist("type2", "type1", "ass1", requireEdgeClass = true)
        }
    }

    @Test
    fun `prepare() creates indices`() {
        val model = oModel(youTrackDb.provider) {
            entity("type1") {
                property("prop1", "int")
                property("prop2", "long")

                index("prop1", "prop2")
            }
        }

        model.prepare()

        youTrackDb.withSession { session ->
            session.checkIndex("type1", true, "prop1", "prop2")
        }
    }

    @Test
    fun `prepare() initializes the classId map`() {
        val model =
            oModel(youTrackDb.provider, YTDBSchemaBuddyImpl(youTrackDb.provider, autoInitialize = false)) {
                entity("type1")
            }

        // We have not yet called prepare() for the model, autoInitialize is disabled
        youTrackDb.provider.withSession {
            it.createVertexClassWithClassId("type1")
        }
        // Bootstrap the type1 schema (localEntityId property, sequences, index) with a
        // throwaway model - not the model under test, which must stay unprepared here.
        // This prepare() runs transactionally while the class is empty: it succeeds
        // because the schema, including the index, is applied here BEFORE the row below is
        // created, and the later prepare() of the model under test re-applies the same schema,
        // adding no new index over the now-populated class.
        oModel(youTrackDb.provider, YTDBSchemaBuddyImpl(youTrackDb.provider, autoInitialize = false)) {
            entity("type1")
        }.prepare()
        val entityId = youTrackDb.withStoreTx { tx ->
            tx.newEntity("type1").id
        }

        val oldSchoolEntityId = PersistentEntityId(entityId.typeId, entityId.localId)

        // model does not find the id because internal data structures are not initialized yet
        youTrackDb.withTxSession {
            assertNull(model.resolveEntityIdOrNull(it, oldSchoolEntityId.typeId, oldSchoolEntityId.localId))
        }

        // prepare() must initialize internal data structures in the end
        model.prepare()

        youTrackDb.withTxSession { session ->
            assertEquals(entityId, model.resolveEntityIdOrNull(session, oldSchoolEntityId.typeId, oldSchoolEntityId.localId))
        }
    }

    @Test
    fun `startup builds native link index over previously committed edges`() {
        preparedYTDBModel(youTrackDb.provider) {
            entity("Source")
            entity("Target")
            association("Source", "owner", "Target", AssociationEndCardinality._0_n)
        }
        val (sourceId, targetId) = youTrackDb.withStoreTx { tx ->
            val source = createVertexAndSetLocalEntityId(tx, "Source")
            val target = createVertexAndSetLocalEntityId(tx, "Target")
            source.addSimpleEdge("owner", target)
            source.id() to target.id()
        }

        preparedYTDBModel(youTrackDb.provider) {
            entity("Source") { index(IndexedField("owner", false)) }
            entity("Target")
            association("Source", "owner", "Target", AssociationEndCardinality._0_n)
        }

        val bag = Vertex.getEdgeLinkFieldName(Direction.OUT, YTDBVertexEntity.edgeClassName("owner"))
        youTrackDb.withTxSession { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "Source_${bag}_unique"))
            assertEquals(listOf("$bag by value"), index.definition.fieldsToIndex)
            assertEquals(listOf(sourceId), index.getRids(session, targetId).use { it.toList() })
        }
    }

    @Test
    fun `late association publishes the full model after native index build on a populated owner`() {
        val link = "owner"
        val bag = Vertex.getEdgeLinkFieldName(Direction.OUT, YTDBVertexEntity.edgeClassName(link))
        val name = "Source_${bag}_unique"
        val model = YTDBModelMetaData(youTrackDb.provider)

        val published = mutableListOf<Pair<Set<String>, Boolean>>()
        model.nativeIndexesChanged = { entities ->
            youTrackDb.withSession { session ->
                published.add(entities.map { it.type }.toSet() to session.schema.indexExists(name))
            }
        }
        model.buildModel {
            model.entity("Source") { index(IndexedField(link, false)) }
            model.entity("Target")
        }
        assertEquals(listOf(setOf("Source", "Target") to false), published)

        youTrackDb.withTxSession { session -> session.schema.createEdgeClass(YTDBVertexEntity.edgeClassName(link)) }
        val (sourceId, targetId) = youTrackDb.withStoreTx { tx ->
            val source = createVertexAndSetLocalEntityId(tx, "Source")
            val target = createVertexAndSetLocalEntityId(tx, "Target")
            source.addSimpleEdge(link, target)
            source.id() to target.id()
        }

        model.association("Source", link, "Target", AssociationEndCardinality._0_n)

        assertEquals(listOf(setOf("Source", "Target") to false, setOf("Source", "Target") to true), published)
        youTrackDb.withTxSession { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, name))
            assertEquals(listOf(sourceId), index.getRids(session, targetId).use { it.toList() })
        }

        model.removeAssociation("Source", link)
        assertEquals(listOf(false, true, false), published.map { it.second })
    }

    @Test
    fun `re-registering a base association restores descendant uniqueness without constraining siblings`() {
        val model = preparedYTDBModel(youTrackDb.provider) {
            entity("Base") { property("code", "int", required = true) }
            entity("Middle", "Base")
            entity("Child", "Middle") {
                index(IndexedField("owner", false), IndexedField("code", true))
            }
            entity("Sibling", "Base")
            entity("Target")
            association("Base", "owner", "Target", AssociationEndCardinality._0_1)
        }
        val name = "Child_code_out_owner_link_unique"
        youTrackDb.withSession { assertTrue(it.schema.indexExists(name)) }
        model.removeAssociation("Base", "owner")
        youTrackDb.withSession { assertFalse(it.schema.indexExists(name)) }
        model.association("Base", "owner", "Target", AssociationEndCardinality._0_1)

        youTrackDb.withTxSession { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, name))
            assertEquals("Child", index.definition.className)
            assertEquals(listOf("code", "out_owner_link by value"), index.definition.fieldsToIndex)
        }
        val targetId = youTrackDb.withStoreTx { tx ->
            val target = tx.newEntity("Target")
            for (type in listOf("Child", "Sibling")) {
                val row = tx.newEntity(type)
                row.setProperty("code", 7)
                row.addLink("owner", target)
            }
            target.id
        }
        val duplicate = assertFailsWith<RecordDuplicatedException> {
            youTrackDb.withStoreTx { tx ->
                val row = tx.newEntity("Child")
                row.setProperty("code", 7)
                row.addLink("owner", tx.getEntity(targetId))
            }
        }
        assertEquals(name, duplicate.indexName)
    }

    @Test
    fun `skip schema application does not publish native indexes`() {
        preparedYTDBModel(youTrackDb.provider) {
            entity("Source")
            entity("Target")
        }
        val model = YTDBModelMetaData(object : YTDBDatabaseProvider by youTrackDb.provider {
            override val skipSchemaApplication: Boolean get() = true
        })
        model.nativeIndexesChanged = { error("Skipped schema application published native indexes") }

        model.buildModel {
            model.entity("Source") { index(IndexedField("owner", false)) }
            model.entity("Target")
        }
        model.association("Source", "owner", "Target", AssociationEndCardinality._0_n)
        assertNotNull(model.getEntityMetaData("Source")?.getAssociationEndMetaData("owner"))
        youTrackDb.withSession { session ->
            session.assertAssociationNotExist("Source", "Target", "owner")
        }
    }

    @Test
    fun `getOrCreateEdgeClass joins the caller transaction if it already carries schema state`() {
        // XD-1283 AD3 guard, YTDBModelMetaData override: once the caller's transaction has
        // tx-local schema state (a prior schema write), a same-thread side-session DDL would
        // fail on the metadata write mutex - so the edge class AND its indices must be
        // created in the caller's transaction instead (one atomic unit, AD10).
        // Proof that they joined the caller's transaction: the rollback discards them; a
        // side-session creation would have been committed immediately and would survive.
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
        }
        model.prepare()

        val edgeClassName = YTDBVertexEntity.edgeClassName("ass1")
        val linkUniqueIndexName = "${edgeClassName}_in_out_unique"

        youTrackDb.withSession { session ->
            session.begin()
            // first schema write: the transaction now carries tx-local schema state
            session.schema.createVertexClass("guardDummy")
            assertNotNull(session.txSchemaState)

            val edgeClass = model.getOrCreateEdgeClass(session, "ass1", "type1", "type2")
            assertTrue(edgeClass.isEdgeType)
            // the DDL and the link unique index both joined the caller's transaction
            // (schema.indexExists consults only the committed index manager, so the tx-local
            // index creation is asserted via the transaction's index overlay)
            assertNotNull(session.schema.getClass(edgeClassName))
            assertTrue(session.txSchemaState!!.indexOverlay!!.isTxCreated(linkUniqueIndexName))
            assertFalse(session.schema.indexExists(linkUniqueIndexName))

            session.rollback()

            // the rollback discarded the edge class, its index and the seed class
            assertNull(session.schema.getClass(edgeClassName))
            assertFalse(session.schema.indexExists(linkUniqueIndexName))
        }

        youTrackDb.withSession { session ->
            assertNull(session.schema.getClass(edgeClassName))
            assertNull(session.schema.getClass("guardDummy"))
        }
    }

    @Test
    fun `oModel creates the schema for links if it is absent`() {
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
        }
        // initialize the entity types
        model.prepare()
        val store = YTDBPersistentEntityStore(youTrackDb.provider, youTrackDb.dbName, model)

        // check that the links do not exist
        withSession { session ->
            session.assertAssociationNotExist("type1", "type2", "link1")
            session.assertAssociationNotExist("type2", "type1", "link2")
        }

        // add the links, the necessary schema parts should be initialized on the way
        store.executeInTransaction { tx ->
            val e1 = tx.newEntity("type1")
            val e2 = tx.newEntity("type2")
            e1.addLink("link1", e2)
            e2.addLink("link2", e1)
        }

        withSession { session ->
            // check that the necessary schema parts have been initialized
            session.assertAssociationExists("type1", "type2", "link1", cardinality = null)
            session.assertAssociationExists("type2", "type1", "link2", cardinality = null)

            /**
             * It is a tricky one.
             * We have type2 -link2-> type1 link.
             * But we do not have type2 -link1-> type1 link yet.
             * So, the necessary schema parts must not be initialized for type2 -link1-> type1,
             * except for the link1 edge class itself. It must be initialized already. We
             * share edge classes between all the links with the same name.
             */
            session.assertAssociationNotExist("type2", "type1", "link1", requireEdgeClass = true)
        }

        // add a type2 -link1-> type1 link
        store.executeInTransaction { tx ->
            val e1 = tx.newEntity("type1")
            val e2 = tx.newEntity("type2")
            e2.addLink("link1", e1)
        }

        // check that the necessary schema parts have been initialized
        withSession { session ->
            session.assertAssociationExists("type2", "type1", "link1", cardinality = null)
        }
    }

    @Test
    fun `adding new link type does not cause OConcurrentModificationException`() {
        val model = oModel(youTrackDb.provider) {
            entity("type1")
            entity("type2")
        }
        // initialize the entity types
        model.prepare()
        val store = YTDBPersistentEntityStore(youTrackDb.provider, youTrackDb.dbName, model)

        // entity1 has already existed for a while
        val id1 = store.computeInTransaction { tx ->
            val e1 = tx.newEntity("type1")
            e1.setProperty("trista", "opca")
            e1.id
        }

        /**
         * Initializing new links must not affect vertices.
         * 1. All the business logic happens in session1.
         * 1. Initializing new links happens in a separate session, session2.
         * 2. Everything that happens in session2 is concurrent changes from the session1 point of view.
         * 3. So, if the initialization of new links affects vertices, session1 will fail with OConcurrentModificationException.
         */
        store.executeInTransaction { tx ->
            val e1 = tx.getEntity(id1)
            val e2 = tx.newEntity("type2")
            e1.addLink("link1", e2)
            e2.addLink("link2", e1)
            e1.setProperty("trista", "drista")
        }
    }

    @Test
    fun `adding an indexed property to a populated class succeeds with the index-mode preflight`() {
        // The initial schema and its indices are created transactionally while the class is empty,
        // then the populated owner is routed through the supported non-transactional fill path.
        oModel(youTrackDb.provider) {
            entity("type1")
        }.prepare()

        youTrackDb.withStoreTx { tx ->
            createVertexAndSetLocalEntityId(tx, "type1").property("newProperty", "indexed")
        }
        val rowRid = youTrackDb.withTxSession { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, "type1_newProperty"))
            session.query("select @rid as rid from type1 where newProperty = 'indexed'").use {
                assertNotNull(it.toList().single().getProperty<Any>("rid")).toString()
            }
        }

        oModel(youTrackDb.provider) {
            entity("type1") {
                property("newProperty", "string")
            }
        }.prepare()

        youTrackDb.withTxSession { session ->
            session.checkIndex("type1", unique = false, "newProperty")
            val index = requireNotNull(
                session.sharedContext.indexManager.getIndex(session, "type1_newProperty")
            )
            val indexedRids = index.getRids(session, "indexed").use { rids -> rids.map { it.toString() }.toList() }
            assertEquals(listOf(rowRid), indexedRids)
        }
    }

    @Test
    fun `disabling non-transactional index fallback attempts a transactional index build`() {
        oModel(youTrackDb.provider) {
            entity("type1")
        }.prepare()
        youTrackDb.withStoreTx { tx ->
            createVertexAndSetLocalEntityId(tx, "type1")
        }

        youTrackDb.withSession { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, "type1_newProperty"))
        }
        val strictParams = YTDBDatabaseParams.builder()
            .withDatabaseType(DatabaseType.MEMORY)
            .withDatabasePath(youTrackDb.params.databasePath)
            .withAppUser(youTrackDb.username, youTrackDb.password)
            .withDatabaseName(youTrackDb.dbName)
            .withCloseDatabaseInDbProvider(false)
            .withAllowNonTransactionalIndexFallback(false)
            .build()
        val strictProvider = YTDBDatabaseProviderFactory.createProvider(strictParams, youTrackDb.database)

        val error = assertFailsWith<RuntimeException> {
            oModel(strictProvider) {
                entity("type1") {
                    property("newProperty", "string")
                }
            }.prepare()
        }
        assertTrue(error.message!!.contains("YTDB-1064"))
    }

    @Test
    fun `strict startup checks installed composite order`() = checkInstalledCompositeOrder(
        object : YTDBDatabaseProvider by youTrackDb.provider {
            override val allowNonTransactionalIndexFallback = false
        }
    )

    @Test
    fun `fallback startup checks installed composite order`() = checkInstalledCompositeOrder(youTrackDb.provider)

    private fun checkInstalledCompositeOrder(provider: YTDBDatabaseProvider) {
        val name = "type1_left_right_unique"
        val matching = arrayOf("left", "right")
        val reversed = arrayOf("right", "left")
        fun model(vararg orders: Array<String>, addMissing: Boolean = false, owner: String = "type1") = oModel(provider) {
            entity(owner) {
                property("left", "int")
                property("right", "int")
                orders.forEach { index(*it) }
            }
            entity("empty") { if (addMissing) property("extra", "int") }
        }
        model(matching).prepare()
        youTrackDb.withStoreTx { tx ->
            val vertex = createVertexAndSetLocalEntityId(tx, "type1")
            vertex.property("left", 42)
            vertex.property("right", 43)
        }
        fun snapshot() = youTrackDb.withTxSession { session ->
            val index = requireNotNull(session.sharedContext.indexManager.getIndex(session, name))
            assertEquals(listOf("left", "right"), index.definition.properties)
            val rows = session.activeTransaction.query("select from type1").use { result ->
                result.vertexStream().map { Triple(it.identity, it.getProperty<Int>("left"), it.getProperty<Int>("right")) }.toList()
            }
            Triple(index.indexId, index.definition.toString(), rows)
        }

        val installed = snapshot()
        assertEquals(42 to 43, installed.third.single().let { it.second to it.third })
        for (orders in listOf(arrayOf(reversed), arrayOf(matching, reversed), arrayOf(reversed, matching))) {
            val error = assertFailsWith<IllegalStateException> { model(*orders, addMissing = true).prepare() }
            assertEquals("Installed index '$name' conflicts with startup request: " +
                "fields requested [right, left], installed [left, right]", error.message)
            assertEquals(installed, snapshot())
            youTrackDb.withSession { assertFalse(it.schema.indexExists("empty_extra")) }
        }

        model(matching, addMissing = true).prepare()
        assertEquals(installed, snapshot())
        youTrackDb.withSession { assertTrue(it.schema.indexExists("empty_extra")) }

        for ((i, orders) in listOf(matching to reversed, reversed to matching).withIndex()) {
            val owner = "fresh$i"
            val indexName = "${owner}_left_right_unique"
            youTrackDb.withSession { assertFalse(it.schema.indexExists(indexName)) }
            model(orders.first, orders.second, owner = owner).prepare()
            youTrackDb.withTxSession { session ->
                val index = requireNotNull(session.sharedContext.indexManager.getIndex(session, indexName))
                assertEquals(orders.first.toList(), index.definition.properties)
            }
        }
    }

    @Test
    fun `startup definition uses pinned parent order and local redeclaration`() {
        youTrackDb.withTxSession { session ->
            val first = session.schema.createClass("first")
            first.createProperty("value", PropertyType.STRING).setCollate("ci")
            val second = session.schema.createClass("second")
            second.createProperty("value", PropertyType.STRING)
            val inherited = session.schema.createClass("inherited", first, second)
            val reversed = session.schema.createClass("reversed", second, first)
            val shadowed = session.schema.createClass("shadowed", first, second)
            shadowed.createProperty("value", PropertyType.STRING)
            for ((owner, collation) in listOf(inherited to "ci", reversed to "default", shadowed to "default")) {
                val name = "${owner.name}_value"
                owner.createIndex(name, SchemaClass.INDEX_TYPE.NOTUNIQUE, "`value`")
                val actual = requireNotNull(session.sharedContext.indexManager.getIndex(session, name))
                assertEquals(listOf("value"), actual.definition.properties)
                assertEquals(collation, actual.definition.collate.name)
                val matching = DeferredIndex(owner.name, name, setOf("`value`"), unique = false)
                val unknown = matching.copy(properties = setOf("unknown"))
                session.validateInstalledStartupIndexes(mapOf(owner.name to setOf(matching, unknown)), listOf(unknown))
            }
        }
    }

    @Test
    fun `an absent unique index still fails on duplicate rows during fallback startup`() {
        fun model(unique: Boolean) = oModel(youTrackDb.provider) {
            entity("type1") {
                property("value", "int")
                if (unique) index("value")
            }
        }
        model(false).prepare()
        youTrackDb.withStoreTx { tx ->
            repeat(2) { createVertexAndSetLocalEntityId(tx, "type1").property("value", 42) }
        }
        repeat(2) {
            assertFailsWith<RecordDuplicatedException> { model(true).prepare() }
            youTrackDb.withSession { assertFalse(it.schema.indexExists("type1_value_unique")) }
        }
    }

    @Test
    fun `an indexed property on an empty supertype with a populated subtype is filled`() {
        oModel(youTrackDb.provider) {
            entity("base")
            entity("sub", "base")
        }.prepare()
        youTrackDb.withStoreTx { tx ->
            createVertexAndSetLocalEntityId(tx, "sub").property("indexedProperty", "indexed")
        }

        oModel(youTrackDb.provider) {
            entity("base") {
                property("indexedProperty", "string")
            }
            entity("sub", "base")
        }.prepare()

        youTrackDb.withTxSession { session ->
            session.checkIndex("base", unique = false, "indexedProperty")
            val index = requireNotNull(
                session.sharedContext.indexManager.getIndex(session, "base_indexedProperty")
            )
            assertEquals(1, index.getRids(session, "indexed").toList().size)
        }
    }

    @Test
    fun `a new supertype over a populated existing subtype is not treated as empty`() {
        oModel(youTrackDb.provider) {
            entity("sub")
        }.prepare()
        youTrackDb.withStoreTx { tx ->
            createVertexAndSetLocalEntityId(tx, "sub").property("indexedProperty", "indexed")
        }

        oModel(youTrackDb.provider) {
            entity("base") {
                property("indexedProperty", "string")
            }
            entity("sub", "base")
        }.prepare()

        youTrackDb.withTxSession { session ->
            session.assertHasSuperClass("sub", "base")
            session.checkIndex("base", unique = false, "indexedProperty")
            val index = requireNotNull(
                session.sharedContext.indexManager.getIndex(session, "base_indexedProperty")
            )
            assertEquals(1, index.getRids(session, "indexed").toList().size)
        }
    }

    @Test
    fun `prepare() over a populated class succeeds with the index-mode preflight`() {
        // The populated owner is routed through the supported non-transactional fill path.
        oModel(youTrackDb.provider) {
            entity("type1") {
                property("prop1", "int")
            }
        }.prepare()
        youTrackDb.withStoreTx { tx ->
            createVertexAndSetLocalEntityId(tx, "type1").property("prop1", 1)
        }

        val upgraded = oModel(youTrackDb.provider) {
            entity("type1") {
                property("prop1", "int")
                property("prop2", "string")
            }
        }

        upgraded.prepare()

        youTrackDb.withSession { session ->
            session.checkIndex("type1", unique = false, "prop2")
        }
    }

}
