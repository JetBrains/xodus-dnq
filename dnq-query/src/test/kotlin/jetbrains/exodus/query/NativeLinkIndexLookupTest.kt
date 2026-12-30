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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import io.mockk.every
import io.mockk.mockkObject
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
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntityId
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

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
    fun nonUniqueIterationDefaultsToTheSameTraversalAsPositionalReads() {
        // Leave the override absent during schema setup, lookup admission and the default read.
        System.clearProperty(directLink)
        withNonUniqueBucket { store, target, ids ->
            store.computeInReadonlyTransaction { tx ->
                val condition = nonUniqueQuery(tx, target)
                val query = filter(store, condition)
                assertRoutes(null) {
                    val before = GremlinQueryCollector.snapshot()
                    val iterated = query.idsWhere { true }
                    assertTrue(GremlinQueryCollector.countSince(before) { !it.startsWith("NativeLinkIndex(") } > 0,
                        "Default multi-hit iteration must execute Gremlin")
                    assertEquals(ids, iterated.toSet())
                    assertEquals(ids.size, iterated.size)
                    assertEquals(iterated.first(), query.first?.id)
                    assertEquals(iterated.last(), query.last?.id)
                    assertEquals(iterated.take(2), query.take(2).idsWhere { true })
                    assertEquals(iterated.drop(1).take(2), query.skip(1).take(2).idsWhere { true })
                }

                System.setProperty(directLink, "true")
                try {
                    assertRoutes(nonUnique.indexName) {
                        val native = filter(store, condition).idsWhere { true }
                        assertEquals(ids, native.toSet())
                        assertEquals(ids.size, native.size)
                    }
                } finally {
                    System.clearProperty(directLink)
                }
            }
        }
    }

    @Test
    fun nonUniqueFirstPullReadsOneRidAndDisposalDoesNotDrainTheBucket() = withNonUniqueBucket { store, target, ids ->
        store.computeInTransaction { tx ->
            val condition = nonUniqueQuery(tx, target)
            withObservedRids(tx, nonUnique.indexName) { work ->
                val unopened = filter(store, condition).iterator()
                unopened.dispose()
                assertEquals(0, work.opens)

                assertRoutes(nonUnique.indexName) {
                    val first = filter(store, condition).iterator()
                    try {
                        assertEquals(0, work.pulls)
                        assertTrue(first.hasNext())
                        assertTrue(first.nextId() in ids)
                        assertEquals(1, work.pulls)
                    } finally {
                        first.dispose()
                    }
                    assertEquals(1, work.pulls, "Early disposal must not drain the bucket")
                    assertEquals(1, work.closes)
                }

                val firstPull = work.pulls
                assertRoutes(nonUnique.indexName) {
                    assertEquals(ids, filter(store, condition).idsWhere { true }.toSet())
                }
                assertEquals(ids.size, work.pulls - firstPull)
                assertEquals(2, work.closes)

                val scopedPulls = work.pulls
                assertRoutes(null) {
                    assertEquals(emptyList(), filter(store, condition, "IssueChild").idsWhere { true })
                }
                assertTrue(work.pulls - scopedPulls in 1 until ids.size)
                assertEquals(3, work.closes)

                val pending = filter(store, condition).iterator()
                val changed = ids.first()
                tx.getEntity(changed).setProperty("scope", 8)
                assertRoutes(null) {
                    try {
                        assertEquals(ids - changed, pending.asSequence().map { it.id }.toSet())
                    } finally {
                        pending.dispose()
                    }
                }
                assertEquals(3, work.opens, "Dirty at first pull must decline before opening a native cursor")
            }
        }
    }

    @Test
    fun nonUniqueCursorClosesOnReadFailureOrTransactionTransition() = withNonUniqueBucket { store, target, ids ->
        store.computeInTransaction { tx ->
            val query = nonUniqueQuery(tx, target)
            withObservedRids(tx, nonUnique.indexName) { work ->
                val failure = IllegalStateException("native RID cursor failed")
                work.failAt = 1 to failure
                val atOpen = filter(store, query).iterator()
                try {
                    assertSame(failure, assertFailsWith<IllegalStateException> { atOpen.hasNext() })
                    assertEquals(1, work.closes)
                } finally {
                    atOpen.dispose()
                }

                work.failAt = 3 to failure
                assertRoutes(nonUnique.indexName) {
                    val afterFirst = filter(store, query).iterator()
                    try {
                        assertTrue(afterFirst.hasNext())
                        afterFirst.next()
                        assertSame(failure, assertFailsWith<IllegalStateException> { afterFirst.hasNext() })
                        assertFalse(afterFirst.hasNext(), "An opened stream must not restart with Gremlin")
                    } finally {
                        afterFirst.dispose()
                    }
                }
                assertEquals(2, work.closes)

                val beforeDirty = filter(store, query).iterator()
                try {
                    assertTrue(beforeDirty.hasNext())
                    val emitted = beforeDirty.next()
                    emitted.setProperty("scope", 8)
                    val remaining = beforeDirty.asSequence().map { it.id }.toList()
                    assertEquals(ids - emitted.id, remaining.toSet())
                    assertEquals(ids.size - 1, remaining.size)
                    assertEquals(3, work.closes)
                    assertEquals(3 + ids.size, work.pulls)
                } finally {
                    beforeDirty.dispose()
                }
                tx.revert()
            }
        }

        for (transition in listOf<(StoreTransaction) -> Unit>(
            { it.commit() }, { it.abort() }, { it.flush() }, { it.revert() },
        )) {
            val tx = store.beginTransaction()
            try {
                withObservedRids(tx, nonUnique.indexName) { work ->
                    val abandoned = filter(store, nonUniqueQuery(tx, target)).iterator()
                    assertTrue(abandoned.hasNext())
                    abandoned.next()
                    transition(tx)
                    assertEquals(1, work.closes)
                    assertFalse(abandoned.hasNext())
                    assertEquals(1, work.pulls)
                }
            } finally {
                if (!tx.isFinished) tx.abort()
            }
        }
    }

    @Test
    fun nonUniqueCaseInsensitiveLookupFallsBackBeforeEmittingAnything() {
        val lookup = lookup.copy(indexName = "reviewer_code", fields = listOf(reviewer, code), unique = false)
        open(params(), create = true, indexes = listOf(lookup)) { store ->
            val (target, last) = store.computeInTransaction { tx ->
                val reviewer = tx.newEntity("Reviewer")
                fun add(spelling: String) = tx.newEntity("Issue").apply {
                    setLink("reviewer", reviewer)
                    setProperty("code", spelling)
                }
                repeat(5) { add("Alpha") }
                val last = add("ALPHA")
                repeat(40) { add("Beta") }
                reviewer.id to last.id
            }
            store.computeInTransaction { tx ->
                val relation = NodeFactory.hasLinkTo("reviewer", tx.getEntity(target))
                fun query(spelling: String) = filter(store, NodeFactory.and(relation, NodeFactory.propEqual("code", spelling)))
                val exactBaseline = query("Alpha").idsWhere { true }
                val wideBaseline = query("Beta").idsWhere { true }
                store.admitNativeLinkIndexLookups(listOf(lookup))

                // Force the mismatched spelling to be the last RID without changing the engine bucket.
                withObservedRids(tx, lookup.indexName, (last as YTDBEntityId).asOId()) { work ->
                    assertRoutes(null) {
                        assertEquals(exactBaseline, query("Alpha").idsWhere { true })
                    }
                    assertEquals(6, work.pulls)
                    assertEquals(1, work.closes)
                }

                withObservedRids(tx, lookup.indexName) { work ->
                    assertRoutes(null) {
                        assertEquals(wideBaseline, query("Beta").idsWhere { true })
                    }
                    assertTrue(work.pulls in 1 until wideBaseline.size)
                    assertEquals(1, work.closes)
                }
            }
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

    private val nonUnique = lookup.copy(indexName = "reviewer_scope_nonunique", unique = false)

    private fun withNonUniqueBucket(work: (YTDBPersistentEntityStore, EntityId, Set<EntityId>) -> Unit) =
        open(params(), create = true, indexes = listOf(nonUnique), inherited = true) { store ->
            val (target, ids) = store.computeInTransaction { tx ->
                val reviewer = tx.newEntity("Reviewer")
                reviewer.id to List(40) { tx.newIssue(reviewer, 7).id }.toSet()
            }
            store.admitNativeLinkIndexLookups(listOf(nonUnique))
            work(store, target, ids)
        }

    private fun nonUniqueQuery(tx: StoreTransaction, target: EntityId) =
        NodeFactory.and(NodeFactory.hasLinkTo("reviewer", tx.getEntity(target)), NodeFactory.propEqual("scope", 7))

    private class RidWork {
        var opens = 0
        var pulls = 0
        var closes = 0
        var failAt: Pair<Int, RuntimeException>? = null
    }

    private fun withObservedRids(
        tx: StoreTransaction, name: String, last: RID? = null, block: (RidWork) -> Unit,
    ) {
        val transaction = tx as YTDBStoreTransactionImpl
        val session = transaction.activeYtdbSession()
        val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, name))
        val work = RidWork()
        var traversalStarted = false
        mockkObject(transaction, index) {
            every { transaction.g() } answers {
                traversalStarted = true
                callOriginal()
            }
            every { index.getRids(session, any()) } answers {
                // Gremlin may use this same index after fallback, but that is not DNQ probe work.
                val rows = callOriginal()
                if (traversalStarted) rows else {
                    work.opens++
                    val ordered = if (last == null) rows else rows.sorted(compareBy { it == last })
                    ordered.peek {
                        work.pulls++
                        work.failAt?.let { (at, failure) -> if (work.pulls == at) throw failure }
                    }.onClose { work.closes++ }
                }
            }
            block(work)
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
