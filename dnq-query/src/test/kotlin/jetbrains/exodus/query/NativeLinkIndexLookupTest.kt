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
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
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
import jetbrains.exodus.query.metadata.merged
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class NativeLinkIndexLookupTest {
    @Rule @JvmField val disk = TemporaryFolder()

    private val lookup = NativeLinkIndexLookup(
        "application_unique", "Issue", "reviewer", "out_reviewer_link", "reviewer_link", "Reviewer", "scope"
    )
    private val byPriority = lookup.copy(indexName = "reviewer_priority", scopeProperty = "priority")
    private val byApprover = lookup.copy(
        indexName = "approver_scope", linkName = "approver", outgoingBag = "out_approver_link", edgeClass = "approver_link"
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
            store.admitNativeLinkIndexLookups(listOf(lookup))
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
            store.admitNativeLinkIndexLookups(listOf(lookup))
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 8, listOf(hit), indexed = true, reverse = true)
                assertLookup(store, tx, target, 9, emptyList(), indexed = true)
                tx.getEntity(hit).setLink("reviewer", null)
                assertLookup(store, tx, target, 8, emptyList(), indexed = false)
            }
        }
        open(params) { store ->
            store.admitNativeLinkIndexLookups(listOf(lookup))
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
            store.admitNativeLinkIndexLookups(listOf(lookup))
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 9, listOf(hit), indexed = false)
            }
        }
    }

    @Test
    fun distinctLinksAndScopesSelectTheirOwnIndexAfterReopen() {
        val params = params()
        val indexes = listOf(byApprover, lookup, byPriority)
        val (target, hit, otherHit) = open(params, create = true, indexes = indexes) { store ->
            store.computeInTransaction { tx ->
                val reviewer = tx.newEntity("Reviewer")
                val other = tx.newEntity("Reviewer")
                val hit = tx.newIssue(reviewer, 9).apply {
                    setProperty("priority", 4)
                    setLink("approver", other)
                }
                val otherHit = tx.newIssue(other, 9).apply {
                    setProperty("priority", 4)
                    setLink("approver", reviewer)
                }
                Triple(reviewer.id, hit.id, otherHit.id)
            }
        }
        open(params) { store ->
            store.admitNativeLinkIndexLookups(indexes)
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 9, listOf(hit), indexed = true)
                assertLookup(store, tx, target, 4, listOf(hit), indexed = true, binding = byPriority, reverse = true)
                assertLookup(store, tx, target, 9, listOf(otherHit), indexed = true, binding = byApprover)
                assertLookup(store, tx, target, 5, emptyList(), indexed = true, binding = byPriority)
                assertLookup(store, tx, target, 4, listOf(otherHit), indexed = false,
                    binding = byApprover.copy(scopeProperty = "priority"))
            }
            val duplicate = assertFailsWith<RecordDuplicatedException> {
                store.computeInTransaction { tx ->
                    val reviewer = tx.getEntity(target)
                    tx.newIssue(reviewer, 10).apply {
                        setProperty("priority", 4)
                        setLink("approver", reviewer)
                    }
                }
            }
            assertEquals(byPriority.indexName, duplicate.indexName)
            assertEquals(byPriority, store.admittedNativeLinkIndex(duplicate.indexName))
            assertNull(store.admittedNativeLinkIndex(duplicate.indexName.uppercase()))
        }
    }

    @Test
    fun rejectedAdmissionPublishesNothingAndSuccessfulAdmissionSnapshotsInput() {
        open(params(), create = true) { store ->
            assertFailsWith<IllegalArgumentException> {
                store.admitNativeLinkIndexLookups(listOf(lookup, byPriority.copy(indexName = lookup.indexName)))
            }
            assertNull(store.admittedNativeLinkIndex(lookup.indexName))
            assertFailsWith<IllegalArgumentException> {
                store.admitNativeLinkIndexLookups(listOf(lookup, lookup.copy(indexName = "ambiguous")))
            }
            assertNull(store.admittedNativeLinkIndex(lookup.indexName))

            val supplied = mutableListOf(lookup)
            store.admitNativeLinkIndexLookups(supplied)
            supplied[0] = byPriority
            assertFailsWith<IllegalStateException> {
                store.admitNativeLinkIndexLookups(supplied)
            }

            val (target, hit) = store.computeInTransaction { tx ->
                val reviewer = tx.newEntity("Reviewer")
                reviewer.id to tx.newIssue(reviewer, 9).id
            }
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 9, listOf(hit), indexed = true)
            }
            assertNull(store.admittedNativeLinkIndex(byPriority.indexName))
        }
    }

    private fun assertLookup(
        store: YTDBPersistentEntityStore, tx: StoreTransaction, targetId: EntityId, scope: Int,
        expected: List<EntityId>, indexed: Boolean, reverse: Boolean = false, binding: NativeLinkIndexLookup = lookup,
    ) {
        val target = tx.getEntity(targetId)
        val enumerated = tx.getAll(binding.sourceClass).idsWhere {
            it.getProperty(binding.scopeProperty) == scope && it.getLink(binding.linkName)?.id == target.id
        }
        assertEquals(expected, enumerated)
        val engine = QueryEngine(null, store)
        val link = NodeFactory.hasLinkTo(binding.linkName, target)
        val scalar = NodeFactory.propEqual(binding.scopeProperty, scope)
        val node = if (reverse) NodeFactory.and(scalar, link) else NodeFactory.and(link, scalar)
        val filtered = engine.query(engine.queryGetAll(binding.sourceClass), binding.sourceClass, node)
        GremlinQueryCollector.withCollection {
            val before = GremlinQueryCollector.snapshot()
            assertEquals(enumerated, filtered.idsWhere { true })
            val observed = GremlinQueryCollector.snapshot().filter { (shape, count) ->
                shape.startsWith("NativeLinkIndex(") && count != before[shape]
            }.mapValues { (shape, count) -> count - (before[shape] ?: 0) }
            val wanted = if (indexed) mapOf("NativeLinkIndex(${binding.indexName})" to 1) else emptyMap()
            assertEquals(wanted, observed, "Native query routes for ${binding.linkName}, ${binding.scopeProperty}=$scope")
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
        indexes: List<NativeLinkIndexLookup> = listOf(lookup),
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
                    for (scope in indexes.map { it.scopeProperty }.distinct()) {
                        source.createProperty(scope, PropertyType.INTEGER).setMandatory(true).setNotNull(true)
                    }
                    // The opt-in startup prepares typed outgoing bags before the stock edge indexes.
                    indexes.distinctBy { it.linkName }.map { binding ->
                        val edge = session.schema.createEdgeClass(binding.edgeClass)
                        source.createProperty(binding.outgoingBag, PropertyType.LINKBAG, edge)
                        val cardinality = if (binding.linkName == byApprover.linkName) {
                            AssociationEndCardinality._1
                        } else {
                            AssociationEndCardinality._0_1
                        }
                        session.addAssociation(LinkMetadata(binding.linkName, "Issue", "Reviewer", cardinality), emptyList())
                    }.merged()
                }
                session.initializeIndicesInTx(schema)
                for (binding in indexes) {
                    val fields = listOf("${binding.outgoingBag} by value", binding.scopeProperty)
                    session.schema.getClass("Issue").createIndex(binding.indexName, "UNIQUE", null,
                        mapOf("ignoreNullValues" to false), *(if (reversedIndex) fields.reversed() else fields).toTypedArray())
                }
            }
            YTDBPersistentEntityStore(provider, params.databaseName, YTDBSchemaBuddyImpl(provider, autoInitialize = false)).use(work)
        } finally {
            provider.close()
        }
    }
}
