/**
 * Copyright 2006 - 2026 JetBrains s.r.o.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package jetbrains.exodus.query

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.EntityId
import jetbrains.exodus.entitystore.EntityIterable
import jetbrains.exodus.entitystore.StoreTransaction
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexLookup
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProviderImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddyImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.setClassIdIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.LinkMetadata
import jetbrains.exodus.query.metadata.addAssociation
import jetbrains.exodus.query.metadata.initializeIndicesInTx
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

class NativeLinkIndexLookupTest {
    @Rule @JvmField val disk = TemporaryFolder()

    private val lookup = NativeLinkIndexLookup(
        "application_unique", "Issue", "reviewer", "out_reviewer_link", "reviewer_link", "Reviewer", "scope"
    )

    @Test
    fun ordinaryConjunctionUsesIndexForHitsAndMissesAcrossReopen() {
        val params = params()
        val (target, hit) = open(params, create = true) { store ->
            val ids = store.computeInTransaction { tx ->
                val reviewer = tx.newEntity("Reviewer")
                val other = tx.newEntity("Reviewer")
                val hit = tx.newIssue(reviewer, 9)
                tx.newIssue(reviewer, 10)
                tx.newIssue(other, 9)
                reviewer.id to hit.id
            }
            store.computeInTransaction { tx ->
                assertLookup(store, tx, ids.first, 9, listOf(ids.second), indexed = false)
            }
            store.admitNativeLinkIndexLookup(lookup)
            store.computeInTransaction { tx ->
                assertLookup(store, tx, ids.first, 9, listOf(ids.second), indexed = true)
                assertLookup(store, tx, ids.first, 8, emptyList(), indexed = true)
                tx.getEntity(ids.second).setProperty("scope", 8)
                assertLookup(store, tx, ids.first, 9, emptyList(), indexed = false)
                assertLookup(store, tx, ids.first, 8, listOf(ids.second), indexed = false)
            }
            ids
        }
        open(params) { store ->
            store.admitNativeLinkIndexLookup(lookup)
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 8, listOf(hit), indexed = true, reverse = true)
                assertLookup(store, tx, target, 9, emptyList(), indexed = true)
                tx.getEntity(hit).setLink("reviewer", null)
                assertLookup(store, tx, target, 8, emptyList(), indexed = false)
            }
        }
        open(params) { store ->
            store.admitNativeLinkIndexLookup(lookup)
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 8, emptyList(), indexed = true)
            }
        }
    }

    @Test
    fun sameNamedIndexWithReversedPhysicalFieldsDoesNotSupplyResults() {
        open(params(), create = true, reversedIndex = true) { store ->
            val (target, hit) = store.computeInTransaction { tx ->
                val reviewer = tx.newEntity("Reviewer")
                reviewer.id to tx.newIssue(reviewer, 9).id
            }
            store.admitNativeLinkIndexLookup(lookup)
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 9, listOf(hit), indexed = false)
            }
        }
    }

    private fun assertLookup(
        store: YTDBPersistentEntityStore, tx: StoreTransaction, targetId: EntityId, scope: Int,
        expected: List<EntityId>, indexed: Boolean, reverse: Boolean = false,
    ) {
        val reviewer = tx.getEntity(targetId)
        val enumerated = tx.getAll("Issue").idsWhere {
            it.getProperty("scope") == scope && it.getLink("reviewer")?.id == reviewer.id
        }
        assertEquals(expected, enumerated)
        val engine = QueryEngine(null, store)
        val link = NodeFactory.hasLinkTo("reviewer", reviewer)
        val scalar = NodeFactory.propEqual("scope", scope)
        val node = if (reverse) NodeFactory.and(scalar, link) else NodeFactory.and(link, scalar)
        val filtered = engine.query(engine.queryGetAll("Issue"), "Issue", node)
        GremlinQueryCollector.withCollection {
            val before = GremlinQueryCollector.snapshot()
            assertEquals(enumerated, filtered.idsWhere { true })
            val uses = GremlinQueryCollector.countSince(before) { it == "NativeLinkIndex(${lookup.indexName})" }
            val observed = GremlinQueryCollector.snapshot().filter { (shape, count) -> count != before[shape] }
            assertEquals(if (indexed) 1 else 0, uses, "Query routes for scope=$scope: $observed")
        }
    }

    private fun EntityIterable.idsWhere(predicate: (Entity) -> Boolean): List<EntityId> {
        val iterator = iterator()
        try {
            return iterator.asSequence().filter(predicate).map { it.id }.toList()
        } finally {
            iterator.dispose()
        }
    }

    private fun StoreTransaction.newIssue(reviewer: Entity, scope: Int) = newEntity("Issue").apply {
        setProperty("scope", scope)
        setLink("reviewer", reviewer)
    }

    private fun params() = YTDBDatabaseParams.builder().withDatabasePath(disk.newFolder().path)
        .withDatabaseName("native_link_lookup").withDatabaseType(DISK).withAppUser("admin", "password")
        .withCloseDatabaseInDbProvider(false).withCallFsync(true).build()

    private fun <R> open(
        params: YTDBDatabaseParams, create: Boolean = false, reversedIndex: Boolean = false,
        work: (YTDBPersistentEntityStore) -> R,
    ): R = (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        if (create) manager.create(params.databaseName, DISK, params.youTrackDBConfig, "admin", "password", "admin")
        val provider = YTDBDatabaseProviderImpl(params, manager)
        try {
            if (create) provider.withSession { session ->
                val types = listOf("Issue", "Reviewer")
                session.createSequencesIfAbsent(listOf(YTDBVertexEntity.CLASS_ID_SEQUENCE_NAME) +
                    types.map(YTDBVertexEntity::localEntityIdSequenceName))
                val schema = session.withTx {
                    val source = session.schema.createVertexClass("Issue")
                    session.schema.createVertexClass("Reviewer")
                    types.forEach { session.setClassIdIfAbsent(session.schema.getClass(it)) }
                    source.createProperty("scope", PropertyType.INTEGER).setMandatory(true).setNotNull(true)
                    // The opt-in startup prepares a typed outgoing bag before the stock edge indexes.
                    val edge = session.schema.createEdgeClass(lookup.edgeClass)
                    source.createProperty(lookup.outgoingBag, PropertyType.LINKBAG, edge)
                    session.addAssociation(LinkMetadata("reviewer", "Issue", "Reviewer", AssociationEndCardinality._0_1), emptyList())
                }
                session.initializeIndicesInTx(schema)
                val fields = listOf("${lookup.outgoingBag} by value", "scope")
                session.schema.getClass("Issue").createIndex(lookup.indexName, "UNIQUE", null,
                    mapOf("ignoreNullValues" to false), *(if (reversedIndex) fields.reversed() else fields).toTypedArray())
            }
            YTDBPersistentEntityStore(provider, params.databaseName, YTDBSchemaBuddyImpl(provider, autoInitialize = false)).use(work)
        } finally {
            provider.close()
        }
    }
}
