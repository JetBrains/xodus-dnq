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
package jetbrains.exodus.query

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.EntityId
import jetbrains.exodus.entitystore.EntityIterable
import jetbrains.exodus.entitystore.StoreTransaction
import jetbrains.exodus.entitystore.youtrackdb.NativeIndexKey
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexAttribution
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexLookup
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexRegistration
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProviderImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddyImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.scalarFirstNativeIndexKeys
import jetbrains.exodus.entitystore.youtrackdb.setClassIdIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.LinkMetadata
import jetbrains.exodus.query.metadata.addAssociation
import jetbrains.exodus.query.metadata.initializeIndicesInTx
import jetbrains.exodus.query.metadata.merged
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class NativeLinkIndexLookupTest {
    @Rule @JvmField val disk = TemporaryFolder()

    private val directLink = "dnq.query.directLinkIndex.enabled"
    private val directReads = "dnq.query.directReads.enabled"
    private var previousLink: String? = null
    private var previousReads: String? = null

    @Before
    fun enableDirectLinkReads() {
        previousLink = System.setProperty(directLink, "true")
        previousReads = System.setProperty(directReads, "true")
    }

    @After
    fun restoreReadSwitches() {
        restoreProperty(directLink, previousLink)
        restoreProperty(directReads, previousReads)
    }

    private fun restoreProperty(key: String, previous: String?) {
        if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
    }

    private val reviewer = link("reviewer")
    private val approver = link("approver")
    private val observers = link("observers")
    private val scopeKey = NativeIndexKey.Scalar("scope", PropertyType.INTEGER, false)
    private val priority = scopeKey.copy(name = "priority")
    private val code = NativeIndexKey.Scalar("code", PropertyType.STRING, true)
    private val lookup = NativeLinkIndexLookup("application_unique", "Issue", listOf(reviewer, scopeKey), unique = true)
    private val byPriority = lookup.copy(indexName = "reviewer_priority", fields = listOf(priority, reviewer))
    private val byApprover = lookup.copy(indexName = "approver_scope", fields = listOf(approver, scopeKey))

    private fun link(name: String) = NativeIndexKey.Link(name, "out_${name}_link", "${name}_link", "Reviewer")

    @Test
    fun directLinkSwitchIsOptInAndLeavesAttributionAvailable() {
        open(params(), create = true) { store ->
            val (target, hit) = store.computeInTransaction { tx ->
                val reviewer = tx.newEntity("Reviewer")
                reviewer.id to tx.newIssue(reviewer, 9).id
            }
            val attribution = NativeLinkIndexAttribution(lookup.indexName, "Issue", "reviewer")
            var descriptions = 0
            store.replaceNativeLinkIndexRegistrations(listOf(NativeLinkIndexRegistration(attribution) {
                descriptions++
                lookup
            }))
            System.clearProperty(directLink)
            assertEquals(attribution, store.admittedNativeLinkIndex(lookup.indexName))
            store.computeInTransaction { tx ->
                assertLookup(store, tx, target, 9, listOf(hit), indexed = false)
                assertEquals(0, descriptions)

                System.setProperty(directLink, "true")
                System.setProperty(directReads, "false")
                assertLookup(store, tx, target, 9, listOf(hit), indexed = false)
                assertEquals(0, descriptions)

                System.setProperty(directReads, "true")
                repeat(2) { assertLookup(store, tx, target, 9, listOf(hit), indexed = true) }
                assertEquals(1, descriptions)

                val node = NodeFactory.and(NodeFactory.hasLinkTo("reviewer", tx.getEntity(target)), NodeFactory.propEqual("scope", 9))
                val pending = filter(store, node).iterator()
                System.setProperty(directLink, "false")
                assertRoutes(null) {
                    try {
                        assertEquals(listOf(hit), pending.asSequence().map { it.id }.toList())
                    } finally {
                        pending.dispose()
                    }
                }
            }
        }
    }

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
                    binding = byApprover.copy(fields = listOf(approver, priority)))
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
            assertEquals(NativeLinkIndexAttribution(byPriority.indexName, "Issue", "priority"),
                store.admittedNativeLinkIndex(duplicate.indexName))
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
            val keys = lookup.fields.toMutableList()
            val supplied = mutableListOf(lookup.copy(fields = keys))
            store.admitNativeLinkIndexLookups(supplied)
            keys.reverse()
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
                val node = NodeFactory.and(NodeFactory.hasLinkTo("reviewer", tx.getEntity(target)), NodeFactory.propEqual("scope", 9))
                val pending = filter(store, node).iterator()
                store.replaceNativeLinkIndexLookups(emptyList())
                assertRoutes(null) {
                    try {
                        assertEquals(listOf(hit), pending.asSequence().map { it.id }.toList())
                    } finally {
                        pending.dispose()
                    }
                }
                assertLookup(store, tx, target, 9, listOf(hit), indexed = false)
            }
            assertNull(store.admittedNativeLinkIndex(lookup.indexName))
            assertNull(store.admittedNativeLinkIndex(byPriority.indexName))
        }
    }

    @Test
    fun fullKeysCoverCollectionsAndInheritedUntypedStorageWithoutChangingFilterSemantics() {
        val single = lookup.copy(indexName = "observer_members", fields = listOf(observers), unique = false)
        val mixed = lookup.copy(
            indexName = "ordered_mixed", fields = listOf(code, approver, observers, scopeKey), unique = false,
        )
        val duplicateShape = lookup.copy(indexName = "mixed_permutation", fields = mixed.fields.reversed(), unique = false)
        val alternate = lookup.copy(indexName = "reviewer_scope_nonunique", fields = lookup.fields.reversed(), unique = false)
        val indexes = listOf(alternate, mixed, single, duplicateShape, lookup)
        val params = params()
        val (target, base, child) = open(params, create = true, indexes = indexes, inherited = true, typed = false) { store ->
            store.computeInTransaction { tx ->
                val person = tx.newEntity("ReviewerChild")
                val other = tx.newEntity("Reviewer")
                fun seed(type: String, rank: Int, reviewerTarget: Entity, approverTarget: Entity, text: String) =
                    tx.newEntity(type).apply {
                        setProperty("scope", rank)
                        setProperty("code", text)
                        setLink("reviewer", reviewerTarget)
                        setLink("approver", approverTarget)
                        addLink("observers", person)
                        addLink("observers", other)
                    }
                val base = seed("Issue", 7, person, person, "Alpha")
                val child = seed("IssueChild", 7, other, person, "Alpha")
                seed("IssueChild", 8, person, other, "Beta")
                Triple(person.id, base.id, child.id)
            }
        }
        open(params) { store ->
            store.computeInTransaction { tx ->
                val config = checkNotNull((tx as YTDBStoreTransactionImpl).activeYtdbSession().configuration)
                val person = tx.getEntity(target)
                val membership = NodeFactory.hasLinkTo("observers", person)
                val approval = NodeFactory.hasLinkTo("approver", person)
                val scope = NodeFactory.propEqual("scope", 7)
                fun mixedQuery(spelling: String, rank: NodeBase = scope) = NodeFactory.and(
                    NodeFactory.and(membership, rank),
                    NodeFactory.and(approval, NodeFactory.propEqual("code", spelling)),
                )
                val baselinePage = filter(store, membership).take(1).idsWhere { true }
                val candidateModes = listOf(true, false)
                val variants = candidateModes.associateWith { match ->
                    config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, match)
                    filter(store, mixedQuery("ALPHA")).idsWhere { true }.toSet()
                }
                config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true)

                store.replaceNativeLinkIndexLookups(indexes)
                assertRoutes(null) {
                    assertEquals(setOf(base, child), filter(store, mixedQuery("Alpha")).idsWhere { true }.toSet())
                }

                store.replaceNativeLinkIndexLookups(indexes - duplicateShape)
                assertRoutes(lookup.indexName) {
                    val node = NodeFactory.and(scope, NodeFactory.hasLinkTo("reviewer", person))
                    assertEquals(listOf(base), filter(store, node).idsWhere { true })
                }
                assertRoutes(single.indexName) {
                    val independent = tx.getAll("IssueChild").idsWhere { issue ->
                        issue.getLinks("observers").idsWhere { it.id == person.id }.isNotEmpty()
                    }
                    assertEquals(independent.toSet(), filter(store, membership, "IssueChild").idsWhere { true }.toSet())
                }
                assertRoutes(mixed.indexName) {
                    assertEquals(setOf(base, child), filter(store, mixedQuery("Alpha")).idsWhere { true }.toSet())
                }
                assertRoutes(mixed.indexName) {
                    assertEquals(listOf(base), filter(store, mixedQuery("Alpha"), polymorphic = false).idsWhere { true })
                }
                assertRoutes(null) {
                    val wrongType = NodeFactory.propEqual("scope", 7L)
                    assertEquals(setOf(base, child), filter(store, mixedQuery("Alpha", wrongType)).idsWhere { true }.toSet())
                }
                assertRoutes(null) {
                    config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, true)
                    assertEquals(baselinePage, filter(store, membership).take(1).idsWhere { true })
                }
                for (match in candidateModes) {
                    config.setValue(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED, match)
                    assertRoutes(null) {
                        assertEquals(variants.getValue(match), filter(store, mixedQuery("ALPHA")).idsWhere { true }.toSet())
                    }
                }
            }
        }
    }

    @Test
    fun trueBooleanAndLongUseTheFullKeyButFalseRetainsGremlinSemantics() {
        val rank = NativeIndexKey.Scalar("rank", PropertyType.LONG, false)
        val active = NativeIndexKey.Scalar("active", PropertyType.BOOLEAN, false)
        val alternateReviewer = link("reviewed_by")
        val binding = lookup.copy(
            indexName = "rank_reviewer_active", fields = listOf(rank, alternateReviewer, active), unique = false,
        )
        val distinctLong = Int.MAX_VALUE.toLong() + 1
        open(params(), create = true, indexes = listOf(binding), optionalScalars = setOf(active)) { store ->
            val (target, hit) = store.computeInTransaction { tx ->
                val person = tx.newEntity("Reviewer")
                fun seed(flag: Boolean?, at: Long = distinctLong) = tx.newEntity("Issue").apply {
                    setProperty(rank.name, at)
                    if (flag != null) setProperty(active.name, flag)
                    setLink(alternateReviewer.name, person)
                }
                val hit = seed(true)
                seed(true, distinctLong + 1)
                seed(false)
                seed(null)
                person.id to hit.id
            }
            store.computeInTransaction { tx ->
                val targetFilter = NodeFactory.hasLinkTo(alternateReviewer.name, tx.getEntity(target))
                val rankFilter = NodeFactory.propEqual(rank.name, distinctLong)
                fun conjunction(flag: Boolean) = NodeFactory.and(
                    targetFilter, NodeFactory.and(NodeFactory.propEqual(active.name, flag), rankFilter)
                )
                val baselineFalse = filter(store, conjunction(false)).idsWhere { true }
                store.admitNativeLinkIndexLookups(listOf(binding))
                assertRoutes(binding.indexName) {
                    assertEquals(listOf(hit), filter(store, conjunction(true)).idsWhere { true })
                }
                assertRoutes(null) {
                    assertEquals(baselineFalse, filter(store, conjunction(false)).idsWhere { true })
                }
            }
        }
    }

    private fun filter(
        store: YTDBPersistentEntityStore, node: NodeBase, source: String = "Issue", polymorphic: Boolean = true,
    ): EntityIterable {
        val engine = QueryEngine(null, store)
        return engine.query(engine.queryGetAll(source, polymorphic), source, node)
    }

    private fun assertRoutes(indexName: String?, action: () -> Unit) {
        GremlinQueryCollector.withCollection {
            val before = GremlinQueryCollector.snapshot()
            action()
            val observed = GremlinQueryCollector.snapshot().filter { (shape, count) ->
                shape.startsWith("NativeLinkIndex(") && count != before[shape]
            }.mapValues { (shape, count) -> count - (before[shape] ?: 0) }
            val wanted = if (indexName == null) emptyMap() else mapOf("NativeLinkIndex($indexName)" to 1)
            assertEquals(wanted, observed)
        }
    }

    private fun assertLookup(
        store: YTDBPersistentEntityStore, tx: StoreTransaction, targetId: EntityId, scope: Int,
        expected: List<EntityId>, indexed: Boolean, reverse: Boolean = false, binding: NativeLinkIndexLookup = lookup,
    ) {
        val target = tx.getEntity(targetId)
        val linkKey = binding.fields.filterIsInstance<NativeIndexKey.Link>().single()
        val scalarKey = binding.fields.filterIsInstance<NativeIndexKey.Scalar>().single()
        val enumerated = tx.getAll(binding.sourceClass).idsWhere {
            it.getProperty(scalarKey.name) == scope && it.getLink(linkKey.name)?.id == target.id
        }
        assertEquals(expected, enumerated)
        val link = NodeFactory.hasLinkTo(linkKey.name, target)
        val scalar = NodeFactory.propEqual(scalarKey.name, scope)
        val node = if (reverse) NodeFactory.and(scalar, link) else NodeFactory.and(link, scalar)
        assertRoutes(binding.indexName.takeIf { indexed }) {
            assertEquals(enumerated, filter(store, node, binding.sourceClass).idsWhere { true })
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
        inherited: Boolean = false, typed: Boolean = true,
        optionalScalars: Set<NativeIndexKey.Scalar> = emptySet(),
        work: (YTDBPersistentEntityStore) -> R,
    ): R = (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        if (create) manager.create(params.databaseName, DISK, params.youTrackDBConfig, "admin", "password", "admin")
        val provider = YTDBDatabaseProviderImpl(params, manager)
        try {
            if (create) provider.withSession { session ->
                val types = if (inherited) listOf("Issue", "Reviewer", "IssueChild", "ReviewerChild") else listOf("Issue", "Reviewer")
                session.createSequencesIfAbsent(listOf(YTDBVertexEntity.CLASS_ID_SEQUENCE_NAME) +
                    types.map(YTDBVertexEntity::localEntityIdSequenceName))
                val schema = session.withTx {
                    val source = session.schema.createVertexClass("Issue")
                    val target = session.schema.createVertexClass("Reviewer")
                    if (inherited) {
                        session.schema.createClass("IssueChild", source)
                        session.schema.createClass("ReviewerChild", target)
                    }
                    types.forEach { session.setClassIdIfAbsent(session.schema.getClass(it)) }
                    val keys = indexes.flatMap { it.fields }.distinct()
                    for (scalar in keys.filterIsInstance<NativeIndexKey.Scalar>()) {
                        val property = source.createProperty(scalar.name, scalar.type)
                        if (scalar !in optionalScalars) property.setMandatory(true).setNotNull(true)
                        if (scalar.caseInsensitive) property.setCollate(CaseInsensitiveCollate.NAME)
                    }
                    // Opt-in prepares typed BAGs; ordinary association setup leaves them untyped.
                    keys.filterIsInstance<NativeIndexKey.Link>().map { binding ->
                        if (typed) {
                            val edge = session.schema.createEdgeClass(binding.edgeClass)
                            source.createProperty(binding.outgoingBag, PropertyType.LINKBAG, edge)
                        }
                        val cardinality = when (binding) {
                            approver -> AssociationEndCardinality._1
                            observers -> AssociationEndCardinality._0_n
                            else -> AssociationEndCardinality._0_1
                        }
                        session.addAssociation(LinkMetadata(binding.name, "Issue", binding.targetClass, cardinality), emptyList())
                    }.merged()
                }
                session.initializeIndicesInTx(schema)
                for (binding in indexes) {
                    val fields = binding.fields.scalarFirstNativeIndexKeys { it is NativeIndexKey.Scalar }
                        .map { if (it is NativeIndexKey.Link) "${it.outgoingBag} by value" else it.name }
                    session.schema.getClass(binding.sourceClass).createIndex(binding.indexName, if (binding.unique) "UNIQUE" else "NOTUNIQUE", null,
                        mapOf("ignoreNullValues" to false), *(if (reversedIndex) fields.reversed() else fields).toTypedArray())
                }
            }
            YTDBPersistentEntityStore(provider, params.databaseName, YTDBSchemaBuddyImpl(provider, autoInitialize = false)).use(work)
        } finally {
            provider.close()
        }
    }
}
