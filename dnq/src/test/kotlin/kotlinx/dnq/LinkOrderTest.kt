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
package kotlinx.dnq

import com.google.common.truth.Truth.assertThat
import com.jetbrains.teamsys.dnq.database.TransientEntityImpl
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertex
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal
import jetbrains.exodus.database.TransientEntity
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.EntityIterable
import jetbrains.exodus.entitystore.EntityRemovedInDatabaseException
import jetbrains.exodus.entitystore.youtrackdb.RIDEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntity
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.query.QueryEngine
import jetbrains.exodus.query.metadata.EntityMetaData
import jetbrains.exodus.query.metadata.ModelMetaDataImpl
import kotlinx.dnq.query.*
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.reattach
import org.apache.tinkerpop.gremlin.process.traversal.Traversal
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategies.GlobalCache
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy
import org.apache.tinkerpop.gremlin.structure.Direction
import org.apache.tinkerpop.gremlin.structure.Vertex
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Xodus iterates a link in ascending target `(typeId, localId)` order, which for same-type targets
 * is creation order. YouTrackDB's adjacency is a `LinkBag` keyed by *edge* RID, so a raw traversal
 * returns neither creation order nor a flush-stable one. These tests pin the Xodus contract for
 * every read path a to-many link delegate can take.
 *
 * Every case creates the targets in name order (so `A < B < ... < E` by `localEntityId`) and only
 * *then* attaches them to the link in the scrambled order [attachOrder], so neither the insertion
 * order nor its reverse coincides with the expected result. Five targets are used rather than the
 * minimum three: an arbitrary permutation of five coincides with the sorted one only 1 time in 120.
 *
 * See `GremlinBlock.LocalIdAsc` and `YTDBVertexEntity.getLinks`.
 */
class LinkOrderTest : DBTest() {

    /** Target of a *directed* to-many link — the one delegate kind [DBTest] does not model. */
    class Note(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Note>()

        var text by xdRequiredStringProp()
    }

    class Board(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Board>()

        var title by xdRequiredStringProp()

        /** `XdToManyLink` — directed, no opposite field. */
        val notes by xdLink0_N(Note)
    }

    class PolyTeam(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PolyTeam>()
        val members by xdChildren0_N(PolyMember::polyTeam)
    }

    abstract class PolyMember(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PolyMember>()
        var polyTeam: PolyTeam by xdParent(PolyTeam::members)
    }

    class ConcreteMember(entity: Entity) : PolyMember(entity) {
        companion object : XdNaturalEntityType<ConcreteMember>()
    }

    override fun registerEntityTypes() {
        super.registerEntityTypes()
        XdModel.registerNodes(Board, Note, PolyTeam, PolyMember, ConcreteMember)
    }

    private val names = listOf("A", "B", "C", "D", "E")
    private val attachOrder = listOf("E", "C", "A", "D", "B")

    /**
     * Creates one target per name in [names] order — so ids ascend with the name — and attaches them
     * to this link in [attachOrder].
     */
    private fun <T : XdEntity> XdMutableQuery<T>.addScrambled(
        keys: List<String> = names,
        create: (String) -> T
    ) {
        val created = keys.associateWith(create)
        attachOrder.filter { it in created }.forEach { add(created.getValue(it)) }
    }

    private fun createUser(login: String) = User.new { this.login = login; skill = 1 }

    private fun email(name: String) = "${name.lowercase()}@example.com"

    // region one-to-many (XdOneToManyLink, Gremlin path) — Group.nestedGroups

    /** Case 1: created and read in the *same* transaction. */
    @Test
    fun `one to many link is ordered by id within the creating transaction`() {
        store.transactional {
            val owner = createUser("owner")
            val root = RootGroup.new { name = "Root" }
            root.nestedGroups.addScrambled { NestedGroup.new { name = it; this.owner = owner } }

            assertThat(root.nestedGroups.toList().map { it.name })
                .containsExactlyElementsIn(names).inOrder()
        }
    }

    /** Case 2: created in one transaction, read in another. */
    @Test
    fun `one to many link is ordered by id after commit`() {
        store.transactional {
            val owner = createUser("owner")
            val root = RootGroup.new { name = "Root" }
            root.nestedGroups.addScrambled { NestedGroup.new { name = it; this.owner = owner } }
        }

        store.transactional {
            val root = RootGroup.query(RootGroup::name eq "Root").first()
            assertThat(root.nestedGroups.toList().map { it.name })
                .containsExactlyElementsIn(names).inOrder()
        }
    }

    /**
     * Case 3: committed targets and targets created in the reading transaction are ordered together
     * — the case where a persistent RID is compared with a temporary one.
     */
    @Test
    fun `one to many link orders committed and freshly created targets together`() {
        val (root, owner) = store.transactional {
            val owner = createUser("owner")
            val root = RootGroup.new { name = "Root" }
            root.nestedGroups.addScrambled(names.take(3)) {
                NestedGroup.new { name = it; this.owner = owner }
            }
            root to owner
        }

        store.transactional {
            root.nestedGroups.addScrambled(names.drop(3)) {
                NestedGroup.new { name = it; this.owner = owner }
            }

            assertThat(root.nestedGroups.toList().map { it.name })
                .containsExactlyElementsIn(names).inOrder()
        }
    }

    // endregion

    /** Case 4: many-to-many (`XdManyToManyLink`, Gremlin path) — target type has no subtypes. */
    @Test
    fun `many to many link is ordered by id`() {
        val group = store.transactional {
            val group = RootGroup.new { name = "Root" }
            group.users.addScrambled { createUser(it) }

            assertThat(group.users.toList().map { it.login })
                .containsExactlyElementsIn(names).inOrder()
            group
        }

        store.transactional {
            assertThat(group.users.toList().map { it.login })
                .containsExactlyElementsIn(names).inOrder()
        }
    }

    @Test
    fun `children iterator sees the current transaction after a flush or revert`() = withBothLinkModes { direct ->
        for (boundary in listOf("none", "clean", "dirty", "add", "revert")) {
            val (team, childId) = transactional {
                val team = Team.new { name = "$boundary-${Team.all().size()}" }
                val child = Fellow.new { name = "first"; this.team = team }
                team to child.entity.id
            }
            transactional { session ->
                val before = store.persistentStore.requireActiveTransaction()
                val iterator = team.fellows.iterator()
                val expected = mutableListOf(childId)
                when (boundary) {
                    "clean" -> session.flush()
                    "dirty", "revert" -> {
                        Team.new { name = "unrelated-$boundary-${Team.all().size()}" }
                        if (boundary == "dirty") session.flush() else session.revert()
                        assertNotSame(before, store.persistentStore.requireActiveTransaction())
                    }
                    "add" -> {
                        val added = Fellow.new { name = "second"; this.team = team }
                        expected.add(added.entity.id)
                        session.flush()
                        assertNotSame(before, store.persistentStore.requireActiveTransaction())
                    }
                }
                observeTraversals { count ->
                    assertEquals(expected, iterator.asSequence().map { it.entity.id }.toList(), boundary)
                    assertEquals(if (direct) 0 else 1, count(), boundary)
                }
            }
        }
    }

    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    private fun withBothLinkModes(run: (Boolean) -> Unit) {
        val property = "dnq.query.directReads.enabled"
        val previous = System.getProperty(property)
        val scan = FullScanDetection.testMode
        val collector = GremlinQueryCollector.setEnabledForTests(false)
        FullScanDetection.disable()
        try {
            for (enabled in listOf(false, true)) {
                System.setProperty(property, enabled.toString())
                run(enabled && !FullScanDetection.enabled && !GremlinQueryCollector.enabled)
            }
        } finally {
            if (scan) FullScanDetection.enableForTests() else FullScanDetection.disable()
            GremlinQueryCollector.setEnabledForTests(collector)
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }

    // The engine query listener does not see untranslatable vertex traversals. Observe the root
    // strategy instead. The adapter tests intercept g() and forbid query registration directly.
    private fun observeTraversals(run: (() -> Int) -> Unit) {
        val graph = StaticStoreContainer.dbProvider!!.graph as YTDBGraphInternal
        val original = GlobalCache.getStrategies(graph.javaClass)
        var count = 0
        val observer = object : AbstractTraversalStrategy<TraversalStrategy.VerificationStrategy>(),
            TraversalStrategy.VerificationStrategy {
            override fun apply(traversal: Traversal.Admin<*, *>) {
                if (traversal.isRoot) count++
            }
        }
        GlobalCache.registerStrategies(graph.javaClass, original.clone().addStrategies(observer))
        try {
            run { count }
        } finally {
            GlobalCache.registerStrategies(graph.javaClass, original)
        }
    }

    @Test
    fun `direct children keep session removal filtering and iterator backed terminals`() = withBothLinkModes { direct ->
        val (team, child) = transactional {
            val team = Team.new { name = "team-$direct-${Team.all().size()}" }
            team to Fellow.new { name = "child"; this.team = team }
        }
        transactional { session ->
            observeTraversals { count ->
                fun <T> checkForm(traversals: Int, read: () -> T): T {
                    val before = count()
                    return read().also { assertEquals(traversals, count() - before) }
                }
                val expected = if (direct) 0 else 1
                val link = team.fellows
                val wrapped = link.entityIterable as YTDBEntityIterable
                val id = child.entity.id
                assertEquals(id, checkForm(expected) { link.single().entity.id })
                assertEquals(id, checkForm(expected) { link.singleOrNull()?.entity?.id })
                assertTrue(checkForm(expected) { wrapped.idSet().contains(id) })
                assertEquals(id, checkForm(1) { link.firstOrNull()?.entity?.id })
                assertEquals(emptyList(), checkForm(1) { link.query(Fellow::name eq "excluded").toIdList() })
                val raw = wrapped.unwrap()
                val empty = YTDBEntityIterable.EMPTY
                val engine = QueryEngine(null, store.persistentStore)
                val identities = listOf(engine.intersect(raw, raw), engine.union(raw, raw),
                    engine.union(empty, raw), engine.union(raw, empty), engine.concat(empty, raw),
                    engine.concat(raw, empty), engine.exclude(raw, empty))
                for (identity in identities) {
                    assertSame(raw, identity)
                    assertEquals(listOf(id), checkForm(expected) { identity.map { it.id } })
                }

                // Mark the entity removed without applying the high-level delete's link constraints.
                child.reattach(session).delete()
                val tx = session.transactionInternal as YTDBStoreTransactionImpl
                assertTrue(tx.entityExists(id))
                assertEquals(listOf(id), checkForm(expected) { raw.map { it.id } })
                assertEquals(emptyList(), checkForm(expected) { link.toIdList() })
                assertEquals(1L, checkForm(1) { wrapped.size() })
                assertEquals(false, checkForm(1) { wrapped.isEmpty })
                assertEquals(id, checkForm(1) { wrapped.first?.id })
            }
            session.abort()
        }
    }

    @Test
    fun `children idSet includes every child in either iteration form`() = withBothLinkModes { direct ->
        transactional {
            observeTraversals { count ->
                val suffix = Team.all().size()
                val team = Team.new { name = "id-set-team-$suffix" }
                val first = Fellow.new { name = "first-$suffix"; this.team = team }
                val second = Fellow.new { name = "second-$suffix"; this.team = team }
                val wrapped = team.fellows.entityIterable as YTDBEntityIterable
                val before = count()
                val ids = wrapped.idSet()
                assertEquals(if (direct) 0 else 1, count() - before)
                assertEquals(2, ids.count())
                assertEquals(setOf(first.entity.id, second.entity.id), ids.toSet())
            }
        }
    }

    @Test
    fun `children first pull without a current transaction fails at hasNext`() = withBothLinkModes {
        val iterator = transactional {
            val team = Team.new { name = "team-${Team.all().size()}" }
            Fellow.new { name = "child"; this.team = team }
            team.fellows.iterator()
        }
        assertEquals(null, store.persistentStore.getCurrentTransaction())
        assertEquals("No active transactions on the current thread", assertFailsWith<IllegalStateException> {
            iterator.hasNext()
        }.message)
    }

    @Test
    fun `snapshot children retain the old rows after moving a child away`() = withBothLinkModes {
        val (source, target, child) = transactional {
            val serial = Team.all().size()
            val source = Team.new { name = "source-$serial" }
            val target = Team.new { name = "target-$serial" }
            Triple(source, target, Fellow.new { name = "child"; team = source })
        }
        transactional { session ->
            child.team = target
            val snapshot = session.transientChangesTracker.getSnapshotEntity(source.reattach() as TransientEntity)
            assertEquals(emptyList(), source.fellows.toIdList())
            assertEquals(listOf(child.entityId), Team.wrap(snapshot).fellows.toIdList())
            session.abort()
        }
    }

    @Test
    fun `live children without subtype metadata retain the traversal`() = withBothLinkModes {
        val (team, child) = transactional {
            val team = Team.new { name = "team-${Team.all().size()}" }
            team to Fellow.new { name = "child"; this.team = team }
        }
        transactional {
            val metadata = Fellow.entityStore.queryEngine.modelMetaData as ModelMetaDataImpl
            // Hide only the DNQ type entry. Keep the schema and associations used by the stored link.
            val field = ModelMetaDataImpl::class.java.getDeclaredField("typeToEntityMetaDatas")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val original = field.get(metadata) as Map<String, EntityMetaData>
            field.set(metadata, original - Fellow.entityType)
            try {
                assertEquals(null, metadata.getEntityMetaData(Fellow.entityType))
                observeTraversals { count ->
                    val before = count()
                    assertEquals(listOf(child.entityId), team.fellows.toIdList())
                    assertEquals(1, count() - before)
                }
            } finally {
                field.set(metadata, original)
            }
        }
    }

    @Test
    fun `polymorphic children and other two ended links keep their query forms`() = withBothLinkModes {
        val (team, root, expected) = transactional {
            val serial = Group.all().size()
            val team = PolyTeam.new()
            val member = ConcreteMember.new { polyTeam = team }
            val user = createUser("user-$serial")
            val root = RootGroup.new { name = "root-$serial" }
            val nested = NestedGroup.new { name = "nested-$serial"; owner = user; parentGroup = root }
            root.users.add(user)
            Triple(team, root, listOf(member.entityId, nested.entityId, user.entityId))
        }
        transactional {
            observeTraversals { count ->
                val reads = listOf<() -> List<*>>({ team.members.toIdList() },
                    { root.nestedGroups.toIdList() }, { root.users.toIdList() })
                reads.forEachIndexed { i, read ->
                    val before = count()
                    assertEquals(listOf(expected[i]), read())
                    assertEquals(1, count() - before)
                }
            }
        }
    }

    /** Case 5: parent-to-many-children (`XdParentToManyChildrenLink`, Gremlin path). */
    @Test
    fun `parent to children link is ordered by id`() {
        val team = store.transactional {
            val team = Team.new { name = "Team" }
            team.fellows.addScrambled { Fellow.new { name = it } }
            team
        }

        store.transactional {
            assertThat(team.fellows.toList().map { it.name })
                .containsExactlyElementsIn(names).inOrder()
        }
    }

    /**
     * Case 6: the target type has subtypes, so the live delegate uses the outgoing-link query
     * that `PersistentEntityIterableWrapper` previously obtained by unwrapping `getLinks`.
     *
     * Only a *single* concrete subtype is linked on purpose: `localEntityId` is a per-type sequence
     * and the fallback query is not scoped to one label, so order across concrete types is not part
     * of the contract.
     */
    @Test
    fun `many to many link with polymorphic target is ordered by id`() {
        val user = store.transactional {
            val user = createUser("user")
            val root = RootGroup.new { name = "Root" }
            user.groups.addScrambled {
                NestedGroup.new { name = it; owner = user; parentGroup = root }
            }

            assertThat(user.groups.toList().map { it.name })
                .containsExactlyElementsIn(names).inOrder()
            user
        }

        store.transactional {
            assertThat(user.groups.toList().map { it.name })
                .containsExactlyElementsIn(names).inOrder()
        }
    }

    @Test
    fun `polymorphic link union skips the discarded eager walk and preserves the old results`() {
        val (user, registered, nested) = store.transactional {
            val user = createUser("user")
            val registered = RootGroup.new { name = "registered" }
            val nested = NestedGroup.new { name = "nested"; owner = user; parentGroup = registered }
            user.groups.add(nested)
            user.groups.add(registered)
            Triple(user, registered, nested)
        }

        store.transactional {
            val source = user.entity as TransientEntityImpl
            assertUnionSkipsEagerWalk(user, registered, nested, registered)
            user.groups.remove(nested)
            val newGroup = NestedGroup.new { name = "new"; owner = user; parentGroup = registered }
            user.groups.add(newGroup)
            val legacy = source.getLinks("groups").asQuery(Group) union registered
            val expectedRows = legacy.toList().map { it.entityId }
            assertThat(expectedRows).containsExactly(registered.entityId, newGroup.entityId)
            assertThat((user.groups union registered).toList().map { it.entityId })
                .containsExactlyElementsIn(expectedRows)
        }
    }

    @Test
    fun `polymorphic link union skips the eager walk for an unflushed source`() {
        store.transactional {
            val user = createUser("new-user")
            val linked = RootGroup.new { name = "linked" }
            val operand = RootGroup.new { name = "operand" }
            user.groups.add(linked)
            assertFalse((user.entityId as RIDEntityId).asOId().isPersistent)

            assertUnionSkipsEagerWalk(user, operand, linked)
        }
    }

    private fun assertUnionSkipsEagerWalk(user: User, operand: Group, vararg linked: Group) {
        val source = user.entity as TransientEntityImpl
        val original = source.entity as YTDBVertexEntity
        var eagerVisits = 0
        val countingVertex = object : YTDBVertex by original.vertex {
            override fun vertices(direction: Direction, vararg edgeLabels: String): Iterator<Vertex> =
                original.vertex.vertices(direction, *edgeLabels).asSequence()
                    .map { eagerVisits++; it }.iterator()
        }
        source.entity = YTDBVertexEntity(original.id as RIDEntityId, countingVertex, original.store)
        try {
            val actual = user.groups union operand
            assertThat(eagerVisits).isEqualTo(0)
            val actualRows = actual.toList().map { it.entityId }
            assertThat(eagerVisits).isEqualTo(0)
            val legacy = source.getLinks("groups").asQuery(Group) union operand
            assertThat(eagerVisits).isEqualTo(linked.size)
            val expectedRows = legacy.toList().map { it.entityId }
            assertThat(expectedRows).containsExactlyElementsIn((linked.toList() + operand).map { it.entityId }.distinct())
            // Set union preserves membership and deduplication, not the traversal's incidental order.
            assertThat(actualRows).containsExactlyElementsIn(expectedRows)
        } finally {
            source.entity = original
        }
    }

    @Test
    fun `polymorphic link union reports a physically deleted attached source when composed`() {
        val (userId, survivingGroup) = store.transactional {
            val user = createUser("user")
            val group = RootGroup.new { name = "survivor" }
            user.groups.add(group)
            user.entityId to group
        }
        store.transactional { session ->
            val source = session.getEntity(userId) as TransientEntityImpl
            val user = User(source)
            store.persistentStore.requireActiveTransaction().deleteEntity(userId)
            assertFalse(source.isRemoved)
            assertSame(source, user.reattach())
            val legacy = assertFailsWith<EntityRemovedInDatabaseException> { source.getLinks("groups") }
            val actual = assertFailsWith<EntityRemovedInDatabaseException> { user.groups union survivingGroup }
            assertEquals(legacy.message, actual.message)
        }
    }

    @Test
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    fun `polymorphic link read dispatches to a specialized source without reading its backing entity`() {
        store.transactional {
            val user = createUser("user")
            val group = RootGroup.new { name = "linked" }
            user.groups.add(group)
            val source = user.reattach() as TransientEntityImpl
            val links = source.getLinks("groups")
            var backingReads = 0
            val specialized = object : TransientEntityImpl(source.entity, source.store) {
                override var entity: YTDBEntity
                    get() {
                        backingReads++
                        error("Specialized link read must not access the backing entity")
                    }
                    set(value) {
                        super.entity = value
                    }

                override fun getLinks(linkName: String): EntityIterable {
                    assertEquals("groups", linkName)
                    return links
                }
            }
            assertSame(links, User(specialized).groups.entityIterable)
            assertEquals(0, backingReads)
        }
    }

    @Test
    fun `direct outgoing singleton union agrees with Gremlin membership and keeps composition in Gremlin`() {
        val (user, registered, first, second) = transactional {
            val user = createUser("direct-union")
            val first = RootGroup.new { name = "first" }
            val second = RootGroup.new { name = "second" }
            val registered = RootGroup.new { name = "registered" }
            user.groups.add(second)
            user.groups.add(first)
            UnionFixture(user, registered, first, second)
        }
        withDirectSingletonUnion { direct ->
            transactional {
                fun check(extra: RootGroup, expected: List<RootGroup>) {
                    val query = user.groups union extra
                    observeTraversals { traversals ->
                        val ids = query.useSequence { rows -> rows.map { it.entityId }.toList() }
                        assertThat(ids).containsExactlyElementsIn(expected.map { it.entityId })
                        assertEquals(if (direct) 0 else 1, traversals())
                    }
                    observeTraversals { traversals ->
                        val limited = query.take(1).useSequence { rows -> rows.map { it.entityId }.toList() }
                        assertEquals(listOf(expected.first().entityId), limited)
                        assertEquals(1, traversals())
                    }
                }
                check(registered, listOf(first, second, registered))
                check(first, listOf(first, second))
                user.groups.remove(first)
                check(registered, listOf(second, registered))
                user.groups.remove(second)
                check(registered, listOf(registered))
                user.groups.add(second)
                user.groups.add(first)
            }
        }
    }

    @Test
    fun `direct singleton union resolves the transaction on first pull`() = withDirectSingletonUnion { direct ->
        val (user, registered) = transactional {
            createUser("first-pull-union-$direct") to RootGroup.new { name = "registered-$direct" }
        }
        transactional { session ->
            val pending = (user.groups union registered).iterator()
            val before = store.persistentStore.requireActiveTransaction()
            val added = RootGroup.new { name = "added-$direct" }
            user.groups.add(added)
            session.flush()
            assertNotSame(before, store.persistentStore.requireActiveTransaction())
            observeTraversals { traversals ->
                assertEquals(listOf(added.entityId, registered.entityId), pending.asSequence().map { it.entityId }.toList())
                assertEquals(if (direct) 0 else 1, traversals())
            }
        }
    }

    @Test
    fun `direct singleton union keeps both distinct targets that tie on local ID`() = withDirectSingletonUnion { direct ->
        transactional {
            val user = createUser("tied-union-$direct")
            val roots = List(5) { i -> RootGroup.new { name = "root-$direct-$i" } }
            val nested = List(5) { i ->
                NestedGroup.new { name = "nested-$direct-$i"; owner = user; parentGroup = roots.first() }
            }
            val rootsById = roots.associateBy { it.entityId.localId }
            val tied = nested.first { it.entityId.localId in rootsById }
            val first = rootsById.getValue(tied.entityId.localId)
            val registered = RootGroup.new { name = "registered-$direct" }
            user.groups.add(tied)
            user.groups.add(first)
            observeTraversals { traversals ->
                val ids = (user.groups union registered).useSequence { rows -> rows.map { it.entityId }.toList() }
                assertThat(ids).containsExactly(first.entityId, tied.entityId, registered.entityId)
                assertEquals(if (direct) 0 else 1, traversals())
            }
        }
    }

    @Test
    fun `direct singleton union can stop early and fully read more than 128 stored links`() {
        val (user, groups, registered) = transactional {
            val user = createUser("large-union")
            val groups = List(256) { i -> RootGroup.new { name = "large-union-$i" } }
            groups.asReversed().forEach(user.groups::add)
            Triple(user, groups, RootGroup.new { name = "large-union-registered" })
        }
        withDirectSingletonUnion { direct ->
            transactional {
                val query = user.groups union registered
                val ids = groups.map { it.entityId }
                observeTraversals { traversals ->
                    val first = query.useSequence { it.first().entityId }
                    assertTrue(first in ids)
                    assertEquals(if (direct) 0 else 1, traversals())
                }
                observeTraversals { traversals ->
                    val all = query.useSequence { rows -> rows.map { it.entityId }.toList() }
                    assertThat(all).containsExactlyElementsIn(ids + registered.entityId)
                    assertEquals(if (direct) 0 else 1, traversals())
                }
            }
        }
    }

    private fun withDirectSingletonUnion(run: (Boolean) -> Unit) {
        val property = "dnq.query.directLinkSingletonUnion.enabled"
        val previous = System.getProperty(property)
        try {
            withBothLinkModes { direct ->
                System.setProperty(property, direct.toString())
                run(direct)
            }
        } finally {
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }

    private data class UnionFixture(val user: User, val registered: RootGroup, val first: RootGroup, val second: RootGroup)

    /**
     * Case 7: derived operations keep the link order. `skip`/`take`/`intersect` are served by a
     * query, so they only agree with a plain read if that query declares the same sort.
     */
    @Test
    fun `slicing and intersecting a link read keep the link order`() {
        val user = store.transactional {
            val user = createUser("user")
            user.contacts.addScrambled { Contact.new { email = email(it) } }
            user
        }

        store.transactional {
            assertThat(user.contacts.toList().map { it.email })
                .containsExactlyElementsIn(names.map(::email)).inOrder()
            assertThat(user.contacts.take(2).toList().map { it.email })
                .containsExactlyElementsIn(names.take(2).map(::email)).inOrder()
            assertThat(user.contacts.drop(3).toList().map { it.email })
                .containsExactlyElementsIn(names.drop(3).map(::email)).inOrder()
            assertThat((user.contacts intersect Contact.all()).toList().map { it.email })
                .containsExactlyElementsIn(names.map(::email)).inOrder()
        }
    }

    /** Case 8: the raw transient-layer `getLinks` read, as callers outside the DSL use it. */
    @Test
    fun `transient entity getLinks is ordered by id`() {
        val user = store.transactional {
            val user = createUser("user")
            user.contacts.addScrambled { Contact.new { email = email(it) } }
            user
        }

        store.transactional {
            assertThat(user.entity.getLinks("contacts").map { it.getProperty("email") })
                .containsExactlyElementsIn(names.map(::email)).inOrder()
        }
    }

    /** Case 10: directed to-many link (`XdToManyLink`), which reads through `getLinks` too. */
    @Test
    fun `directed to many link is ordered by id`() {
        val board = store.transactional {
            val board = Board.new { title = "Board" }
            board.notes.addScrambled { Note.new { text = it } }

            assertThat(board.notes.toList().map { it.text })
                .containsExactlyElementsIn(names).inOrder()
            board
        }

        store.transactional {
            assertThat(board.notes.toList().map { it.text })
                .containsExactlyElementsIn(names).inOrder()
        }
    }
}
