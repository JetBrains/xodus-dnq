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

import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.NOTUNIQUE
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.UNIQUE
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndType.ChildEnd
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndType.ParentEnd
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CASCADE
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.migration.aggregation
import kotlinx.dnq.migration.bidirectional
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.optionalOne
import kotlinx.dnq.migration.requiredOne
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.RelationshipWork
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelationshipBackfillScalingTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private enum class Shape(val label: String, val shared: Boolean, val reciprocal: Boolean = false, val aggregate: Boolean = false) {
        DirectedDistinct("directed-distinct", shared = false),
        DirectedShared("directed-shared", shared = true),
        ReciprocalShared("reciprocal-shared", shared = true, reciprocal = true),
        AggregationShared("aggregation-shared", shared = true, reciprocal = true, aggregate = true),
    }

    @Test
    fun measuresFirstUseBackfillWork() {
        val sizes = System.getenv("DNQ_BACKFILL_SIZES")?.split(',')?.map { it.trim().toInt() } ?: listOf(100, 200, 400)
        require(sizes.all { it > 0 }) { "DNQ_BACKFILL_SIZES must contain positive integers" }
        for (shape in Shape.entries) for (size in sizes) measure(shape, size)
    }

    private fun measure(shape: Shape, size: Int) {
        val groups = RelationshipPlan.create(capture(shape))
        val parent = when {
            shape.aggregate -> aggregation(requiredOne("Source", "parent"), zeroOrMany("Target", "children")).forward
            shape.reciprocal -> bidirectional(optionalOne("Source", "parent"), zeroOrMany("Target", "children")).forward
            else -> directed(optionalOne("Source", "parent"), target = "Target")
        }
        RelationshipCandidateStore(folder.newFolder()).open {
            candidateWrite {
                candidateClass("Source", 1)
                candidateClass("Target", 2)
            }
            val (seedSources, seedTargets) = candidateWrite {
                List(size) { candidateVertex("Source", it + 1L) } to
                    List(if (shape.shared) 1 else size) { candidateVertex("Target", it + 1L) }
            }
            val sourceIds = seedSources.map { it.identity }
            val targetIds = seedTargets.map { it.identity }
            assertTrue(sourceIds.all { it.isPersistent } && targetIds.all { it.isPersistent })
            val scope = candidateRead { groups.acquireOriginal(this).also { assertTrue(it.hasAbsent) } }
            candidateWrite(commit = false) {
                val tx = activeTransaction
                val sources = sourceIds.map { tx.loadVertex(it) as VertexEntityImpl }
                val targets = targetIds.map { tx.loadVertex(it) as VertexEntityImpl }
                val work = RelationshipWork()
                val started = System.nanoTime()
                val operations = scope.open(this, work)
                for ((i, source) in sources.withIndex()) {
                    operations.setLink(parent.owner, parent.name, parent.target, source,
                        targets[if (shape.shared) 0 else i], parent.definition)
                }
                operations.finish()
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                verifyMemberships(shape, sources, targets, sourceIds, targetIds)
                println("R14 scenario=${shape.label} N=$size operations=${work.operations} " +
                    "bagPairs=${work.bagPairs} peerVisits=${work.peerVisits} elapsedMs=$elapsedMs")
                assertTrue(work.bagPairs <= 12L * size, "Repeated membership scans")
                assertTrue(work.peerVisits <= 8L * size, "Repeated planning over existing peers")
            }
            candidateRead {
                for (edge in groups.footprint.edgeLabels) assertNull(schema.getClass(edge))
            }
        }
    }

    @Test
    fun installedReciprocalMoveDoesNotEnumerateHighFanoutOrUnrelatedEdges() {
        for (size in listOf(8, 256)) {
            val groups = RelationshipPlan.create(capture(Shape.ReciprocalShared))
            val parent = bidirectional(optionalOne("Source", "parent"), zeroOrMany("Target", "children")).forward
            RelationshipCandidateStore(folder.newFolder()).open {
                candidateWrite {
                    candidateClass("Source", 1)
                    candidateClass("Target", 2)
                    groups.prepareNewStore(this)
                    for (label in groups.footprint.edgeLabels) {
                        schema.getClass(label).createIndex("${label}_in_out_unique", UNIQUE, "in", "out")
                    }
                }
                candidateWrite {
                    val former = candidateVertex("Target", 1, "former")
                    val destination = candidateVertex("Target", 2, "destination")
                    val unrelated = candidateVertex("Target", 3, "unrelated")
                    fun connect(source: VertexEntityImpl, target: VertexEntityImpl) {
                        source.addEdge(target, "parent_link")
                        target.addEdge(source, "children_link")
                    }
                    connect(candidateVertex("Source", 1, "moving"), former)
                    for ((i, target) in listOf(former, destination, unrelated).withIndex()) {
                        repeat(size) { offset -> connect(candidateVertex("Source", 2L + i * size + offset), target) }
                    }
                }
                val scope = candidateRead { groups.acquireOriginal(this) }
                candidateWrite {
                    val source = candidateRow("Source", "moving")
                    val target = candidateRow("Target", "destination")
                    repeat(size) { candidateVertex("Source", 3L * size + 2 + it).setProperty("ordinary", it) }
                    val work = RelationshipWork()
                    val op = scope.open(this, work)
                    op.setLink(parent.owner, parent.name, parent.target, source, target, parent.definition)
                    op.finish()
                    assertEquals(4L, work.operations, "One removal and addition in each direction")
                    assertTrue(work.bagPairs in 1L..16L, "Move consumed ${work.bagPairs} BAG pairs at fanout $size")
                    assertTrue(work.peerVisits <= 16L, "Move visited ${work.peerVisits} peers at fanout $size")
                }
                candidateRead {
                    val moving = candidateRow("Source", "moving")
                    val destination = candidateRow("Target", "destination")
                    val forward = moving.bag("out_parent_link")!!.iterator().asSequence().single()
                    val reverse = moving.bag("in_children_link")!!.iterator().asSequence().single()
                    assertEquals(destination.identity, forward.secondaryRid())
                    assertEquals(destination.identity, reverse.secondaryRid())
                    for ((marker, expectedSize) in listOf("former" to size, "destination" to size + 1, "unrelated" to size)) {
                        val target = candidateRow("Target", marker)
                        for ((field, edge) in listOf("in_parent_link" to forward, "out_children_link" to reverse)) {
                            val members = target.bag(field)!!.iterator().asSequence().toList()
                            assertEquals(expectedSize, members.size)
                            assertEquals(if (marker == "destination") listOf(edge.primaryRid()) else emptyList(),
                                members.filter { it.secondaryRid() == moving.identity }.map { it.primaryRid() })
                        }
                    }
                }
            }
        }
    }

    @Test
    fun catalogVisitsEveryClassAndIndexOnceAcrossManyGroups() {
        val linkCount = 24
        val unrelatedCount = 32
        val links = List(linkCount) { index ->
            val name = "project$index"
            EndpointDeclaration(DeclarationPropertyId("Issue", name), name, null, "Project", null, null,
                _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
        }
        val plan = RelationshipPlan.create(candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = links),
            TypeDeclaration("Project", false, emptyList(), NATURAL),
        )))
        RelationshipCandidateStore(folder.newFolder()).open {
            candidateWrite {
                candidateClass("Issue", 1)
                candidateClass("Project", 2)
                plan.prepareNewStore(this)
                repeat(unrelatedCount) { index ->
                    schema.createVertexClass("Unrelated$index").createProperty("number", INTEGER)
                }
            }
            candidateWrite {
                for (label in plan.footprint.edgeLabels) {
                    schema.getClass(label).createIndex("${label}_in_out_unique", UNIQUE, "in", "out")
                }
                repeat(unrelatedCount) { index ->
                    schema.getClass("Unrelated$index").createIndex("unrelated_$index", NOTUNIQUE, "number")
                }
            }
            candidateRead {
                val classes = schema.classes.size
                val indexes = sharedContext.indexManager.getIndexes(this).size
                val work = RelationshipWork()
                val scope = plan.acquireOriginal(this, work)
                assertFalse(scope.hasAbsent)
                assertEquals(plan.footprint, scope.installedFootprint)
                assertEquals(classes, work.catalogClasses)
                assertEquals(indexes, work.catalogIndexes)
            }
        }
    }

    @Test
    fun currentReciprocalCollectionReadsRequestedBagWithoutInverseProbes() {
        val size = 192
        val plan = RelationshipPlan.create(capture(Shape.ReciprocalShared))
        val children = bidirectional(optionalOne("Source", "parent"), zeroOrMany("Target", "children")).reverse
        RelationshipCandidateStore(folder.newFolder()).open {
            candidateWrite {
                candidateClass("Source", 1)
                candidateClass("Target", 2)
                plan.prepareNewStore(this)
            }
            candidateWrite {
                val parent = candidateVertex("Target", 1, "parent")
                val other = candidateVertex("Target", 2)
                for ((i, target) in listOf(parent, other).withIndex()) {
                    repeat(size) { offset ->
                        val source = candidateVertex("Source", 1L + i * size + offset)
                        source.addEdge(target, "parent_link")
                        target.addEdge(source, "children_link")
                    }
                }
            }
            candidateWrite(commit = false) {
                val work = RelationshipWork()
                val operations = plan.acquireOriginal(this).open(this, work)
                val result = operations.linkedRows(children.owner, children.name, children.target,
                    candidateRow("Target", "parent"), children.definition)
                assertEquals((1L..size.toLong()).toList(),
                    result.map { requireNotNull(it.getProperty<Long>("localEntityId")) }.sorted())
                assertEquals(size.toLong(), work.bagPairs)
                assertEquals(0L, work.peerVisits)
            }
        }
    }

    private fun verifyMemberships(
        shape: Shape, sources: List<VertexEntityImpl>, targets: List<VertexEntityImpl>,
        sourceIds: List<RID>, targetIds: List<RID>,
    ) {
        fun VertexEntityImpl.members(field: String) = bag(field)?.iterator()?.asSequence()
            ?.map { it.primaryRid() to it.secondaryRid() }?.toList().orEmpty()
        fun assertMembers(expected: Set<Pair<RID, RID>>, actual: List<Pair<RID, RID>>) {
            assertEquals(expected.size, actual.size)
            assertEquals(expected, actual.toSet())
        }

        val incoming = List(targets.size) { HashSet<Pair<RID, RID>>() }
        val reciprocal = if (shape.reciprocal) List(targets.size) { HashSet<Pair<RID, RID>>() } else emptyList()
        for ((i, source) in sources.withIndex()) {
            assertEquals(sourceIds[i], source.identity)
            val target = if (shape.shared) 0 else i
            val (edge, peer) = source.members("out_parent_link").single()
            assertEquals(targetIds[target], peer)
            incoming[target].add(edge to sourceIds[i])
            if (shape.reciprocal) {
                val (backEdge, backPeer) = source.members("in_children_link").single()
                assertEquals(targetIds[target], backPeer)
                reciprocal[target].add(backEdge to sourceIds[i])
            }
            if (shape.aggregate) {
                assertEquals("children", source.getProperty<String>(PARENT_TO_CHILD_FIELD))
                assertEquals("parent", source.getProperty<String>(CHILD_TO_PARENT_FIELD))
            }
        }
        for ((i, target) in targets.withIndex()) {
            assertEquals(targetIds[i], target.identity)
            assertMembers(incoming[i], target.members("in_parent_link"))
            if (shape.reciprocal) assertMembers(reciprocal[i], target.members("out_children_link"))
        }
    }

    private fun capture(shape: Shape): CompleteDeclarationCapture {
        val parent = DeclarationPropertyId("Source", "parent")
        val children = DeclarationPropertyId("Target", "children")
        val forward = EndpointDeclaration(parent, "parent", null, "Target", children.takeIf { shape.reciprocal }, null,
            if (shape.aggregate) _1 else _0_1, when {
                shape.aggregate -> ChildEnd
                shape.reciprocal -> UndirectedAssociationEnd
                else -> DirectedAssociationEnd
            }, CLEAR, if (shape.aggregate) CASCADE else FAIL, NATURAL)
        val reverse = if (shape.reciprocal) listOf(EndpointDeclaration(children, "children", null, "Source", parent, null,
            _0_n, if (shape.aggregate) ParentEnd else UndirectedAssociationEnd,
            if (shape.aggregate) CASCADE else CLEAR, if (shape.aggregate) CLEAR else FAIL, NATURAL)) else emptyList()
        return candidateCapture(listOf(
            TypeDeclaration("Source", false, emptyList(), NATURAL, endpoints = listOf(forward)),
            TypeDeclaration("Target", false, emptyList(), NATURAL, endpoints = reverse),
        ))
    }
}
