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

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.migration.MigrationLink
import kotlinx.dnq.migration.aggregation
import kotlinx.dnq.migration.bidirectional
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.historicalDisk
import kotlinx.dnq.migration.oneOrMany
import kotlinx.dnq.migration.optionalOne
import kotlinx.dnq.migration.requiredOne
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.LinkProvenance
import kotlinx.dnq.util.LinkSlotId
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipFootprint
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.bag
import kotlinx.dnq.util.captureMigrationDeclarations
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class ExistingRelationshipMoveDiskTest {
    @Rule @JvmField val disk = historicalDisk()

    private val project = DeclarationPropertyId("Issue", "projectRef")
    private val issues = DeclarationPropertyId("Project", "issueList")
    private fun capture(
        projectName: String = "project", issuesName: String = "issues",
        extraType: String? = null, sameOwnerName: String? = null,
    ) =
        candidateCapture(buildList {
            add(TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(project, projectName, projectName, "Project", issues, issuesName, _0_1,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL)) + listOfNotNull(sameOwnerName?.let {
                EndpointDeclaration(DeclarationPropertyId("Issue", "otherRef"), it, it, "Project", null, null,
                    _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
            })))
            add(TypeDeclaration("Project", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(issues, issuesName, issuesName, "Issue", project, projectName, _0_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))))
            if (extraType != null) add(TypeDeclaration(extraType, false, emptyList(), NATURAL))
        })
    private val capture = capture()
    private val forward = "Issue__project_link"
    private val back = "Project__issues_link"
    private val projectLinks = bidirectional(optionalOne("Issue", "project"), zeroOrMany("Project", "issues"))

    @Test
    fun runtimeSelectionRejectsSameOwnerCaseAndEntityClassCollisions() {
        assertEquals(setOf(declaredEdgeClassName("Issue", "owner"), declaredEdgeClassName("Project", "OWNER")),
            RelationshipPlan.create(capture("owner", "OWNER")).footprint.edgeLabels)
        assertEquals(setOf(declaredEdgeClassName("Issue", "owner/group"), declaredEdgeClassName("Project", "owner_group")),
            RelationshipPlan.create(capture("owner/group", "owner_group")).footprint.edgeLabels)
        val collisions = listOf(
            capture(projectName = "owner", sameOwnerName = "OWNER"),
            capture(projectName = "owner", sameOwnerName = "owner"),
            capture(extraType = "ISSUE__PROJECT_LINK"),
        )
        for (declared in collisions) {
            assertFailsWith<IllegalArgumentException> { RelationshipPlan.create(declared) }
        }
    }

    @Test
    fun moveReadsOwnWritesAndPreservesBothRolesOnAbortAndReopen() {
        val outLabel = forward
        val inLabel = back
        val selected = RelationshipPlan.create(capture)
        assertEquals(setOf(outLabel, inLabel), selected.footprint.edgeLabels)
        val params = params()
        val ids = open(params, create = true) {
            begin().also { tx ->
                schema.createVertexClass("Issue")
                schema.createVertexClass("Project")
                selected.prepareNewStore(this)
                tx.commit()
            }
            val tx = begin()
            val vertices = listOf("Issue", "Issue", "Issue", "Issue", "Project", "Project").map {
                newVertex(it) as VertexEntityImpl
            }
            for ((from, to) in listOf(0 to 4, 1 to 4, 2 to 5)) {
                vertices[from].addEdge(vertices[to], outLabel)
                vertices[to].addEdge(vertices[from], inLabel)
            }
            tx.commit()
            vertices.map { it.identity.key() }
        }
        fun DatabaseSessionEmbedded.snapshot() = snapshot(ids, outLabel, inLabel)
        val before = open(params) {
            val (scope, original) = read { selected.acquireOriginal(this) to snapshot() }
            for (commit in listOf(false, true)) {
                val tx = begin()
                val (issue, oldMember, newMember, _, oldProject) = ids.map { load(it) }
                val newProject = load(ids[5])
                val operations = scope.open(this)
                assertSame(oldProject, operations.linkedRow(projectLinks.forward, issue))
                operations.setLink(projectLinks.forward, issue, oldProject)
                assertEquals(original, snapshot())

                operations.setLink(projectLinks.forward, issue, newProject)
                assertSame(tx, activeTransaction)
                assertSame(newProject, operations.linkedRow(projectLinks.forward, issue))
                assertEquals(listOf(oldMember), operations.linkedRows(projectLinks.reverse, oldProject))
                assertEquals(setOf(newMember, issue), operations.linkedRows(projectLinks.reverse, newProject).toSet())
                assertPreserved(ids, original, snapshot())
                operations.finish()
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(original, snapshot()) }
                }
            }
            original
        }
        open(params) {
            read { assertPreserved(ids, before, snapshot()) }
        }
    }

    @Test
    fun directedRuntimeMovePreservesBothPhysicalEndsButExposesOnlyForwardRead() =
        moveDirectedSingleton("reviewer", "Reviewer", _0_1)

    @Test
    fun directedRequiredRuntimeMovePreservesEnforcedCardinality() =
        moveDirectedSingleton("owner", "Owner", _1)

    @Test
    fun retainedHistoricalReviewerUsesTypedRuntimeLayoutOnDisk() =
        moveDirectedSingleton("reviewer", "Reviewer", _0_1, useHistoricalIntent = true)

    private fun moveDirectedSingleton(
        name: String, targetType: String, cardinality: AssociationEndCardinality, useHistoricalIntent: Boolean = false,
    ) {
        val required = cardinality == _1
        val link = directed(if (required) requiredOne("Issue", name) else optionalOne("Issue", name), targetType)
        val property = DeclarationPropertyId("Issue", name)
        fun capture(bounds: AssociationEndCardinality) = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(property, name, null, targetType, null, null, bounds,
                    DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration(targetType, false, emptyList(), NATURAL),
        ))
        val declared = capture(cardinality)
        val modeled = RelationshipPlan.create(declared)
        val groups = if (useHistoricalIntent) RelationshipPlan.create(captureWithoutReviewer()) else modeled
        val edgeLabel = "Issue__${name}_link"
        assertEquals(RelationshipFootprint(setOf(edgeLabel),
            mapOf("Issue" to setOf("out_$edgeLabel"), targetType to setOf("in_$edgeLabel"))), modeled.footprint)

        fun DatabaseSessionEmbedded.assertBounds() {
            val installed = schema.getClass("Issue").getProperty("out_$edgeLabel")
            assertEquals(if (required) "1" else "0", installed.min)
            assertEquals("1", installed.max)
            assertEquals(required, installed.isMandatory)
            assertEquals(required, installed.isNotNull)
        }
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            val issueClass = schema.createVertexClass("Issue")
            val targetClass = schema.createVertexClass(targetType)
            if (useHistoricalIntent) {
                val edge = schema.createClass(edgeLabel, schema.getClass("E"))
                edge.createProperty("out", LINK, issueClass)
                edge.createProperty("in", LINK, targetClass)
                issueClass.createProperty("out_$edgeLabel", LINKBAG, edge).apply {
                    setMin(if (required) "1" else "0")
                    setMax("1")
                    setMandatory(required)
                    setNotNull(required)
                }
                targetClass.createProperty("in_$edgeLabel", LINKBAG, edge)
            } else modeled.prepareNewStore(this)
            init.commit()

            val tx = begin()
            assertBounds()
            val rows = (0..4).map { index ->
                (newVertex(if (index < 3) "Issue" else targetType) as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            rows[0].addEdge(rows[3], edgeLabel)
            rows[1].addEdge(rows[3], edgeLabel)
            rows[2].addEdge(rows[4], edgeLabel)
            tx.commit()
            val ids = rows.map { it.identity.key() }
            if (useHistoricalIntent) read(writable = true) {
                val operations = groups.acquireOriginal(this).open(this)
                val issue = load(ids[0])
                assertContains(assertFailsWith<IllegalStateException> {
                    operations.linkedRow(link, issue)
                }.message.orEmpty(), "${edgeLabel}_in_out_unique")
            }
            // The edge class is populated: use the same nontransactional build as migration.
            schema.getClass(edgeLabel).createIndex("${edgeLabel}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            ids
        }

        fun DatabaseSessionEmbedded.snapshotDirected() = snapshotDirected(ids, edgeLabel)

        fun assertMoved(before: List<Map<Physical, Physical>>, after: List<Map<Physical, Physical>>) {
            val moved = ids[0]
            val destination = ids[4]
            val movedEdge = after[0].getValue(destination)
            assertEquals(before.subList(1, 3), after.subList(1, 3))
            assertEquals(before[3] - moved, after[3])
            assertEquals(before[4] + (moved to movedEdge), after[4])
            assertEquals(mapOf(destination to movedEdge), after[0])
            assertNotEquals(before[0].getValue(ids[3]), movedEdge)
        }

        val original = open(params) {
            val (scope, before) = read { groups.acquireOriginal(this) to snapshotDirected() }
            fun attempt(commit: Boolean) {
                val tx = begin()
                val issue = load(ids[0])
                val oldTarget = load(ids[3])
                val newTarget = load(ids[4])
                if (useHistoricalIntent) {
                    assertFails { scope.open(this).linkedRow(
                        directed(optionalOne("Issue", name.uppercase()), targetType), issue) }
                }
                val operations = scope.open(this)
                assertSame(oldTarget, operations.linkedRow(link, issue))
                assertFailsWith<IllegalArgumentException> { operations.linkedRow(link, oldTarget) }
                assertFailsWith<IllegalArgumentException> {
                    operations.linkedRows(directed(zeroOrMany("Issue", name), targetType), issue)
                }
                if (required) assertFailsWith<IllegalArgumentException> { operations.setLink(link, issue, null) }
                assertEquals(0, tx.recordOperationsCount)

                operations.setLink(link, issue, newTarget)
                assertSame(tx, activeTransaction)
                assertBounds()
                assertSame(newTarget, operations.linkedRow(link, issue))
                assertMoved(before, snapshotDirected())
                operations.finish()
                if (commit) tx.commit() else tx.rollback()
            }
            attempt(commit = false)
            read {
                assertBounds()
                assertEquals(before, snapshotDirected())
            }
            attempt(commit = true)
            before
        }

        open(params) {
            read {
                assertBounds()
                assertMoved(original, snapshotDirected())
            }
            if (useHistoricalIntent) {
                schema.getClass(edgeLabel).createIndex("competingReviewerOut", INDEX_TYPE.NOTUNIQUE, "out")
                read(writable = true) {
                    val operations = groups.acquireOriginal(this).open(this)
                    val issue = load(ids[0])
                    assertContains(assertFailsWith<IllegalStateException> {
                        operations.linkedRow(link, issue)
                    }.message.orEmpty(), "competingReviewerOut")
                }
            }
        }
    }

    private fun captureWithoutReviewer() = candidateCapture(listOf(
        TypeDeclaration("Issue", false, emptyList(), NATURAL),
        TypeDeclaration("Reviewer", false, emptyList(), NATURAL),
    ))

    @Test
    fun absentHistoricalReviewerReadsEmptyAndRefusesAPartialFootprint() {
        val plan = RelationshipPlan.create(captureWithoutReviewer())
        val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val params = params()
        val issueId = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Reviewer")
            val issue = newVertex("Issue")
            init.commit()
            issue.identity.key()
        }
        fun DatabaseSessionEmbedded.assertRefused() {
            val issue = load(issueId)
            val operations = plan.acquireOriginal(this).open(this)
            if (schema.getClass("Reviewer").getProperty("in_Issue__reviewer_link") == null)
                assertNull(operations.linkedRow(reviewer, issue))
            else
                assertContains(assertFails {
                    operations.linkedRow(reviewer, issue)
                }.message.orEmpty(), "reviewer", ignoreCase = true)
            assertNull(schema.getClass("Issue__reviewer_link"))
            assertNull(schema.getClass("Issue").getProperty("out_Issue__reviewer_link"))
        }
        open(params) {
            read(writable = true) { assertRefused() }
            val partial = begin()
            schema.getClass("Reviewer").createProperty("in_Issue__reviewer_link", LINKBAG)
            partial.commit()
        }
        open(params) {
            read(writable = true) {
                assertRefused()
                assertNotNull(schema.getClass("Reviewer").getProperty("in_Issue__reviewer_link"))
            }
        }
    }

    class Issue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Issue>(storeContainer = PreparationNoStore)
        var reviewer by xdLink0_1(Reviewer)
        var project by xdLink0_1(Project)
    }

    class Reviewer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Reviewer>(storeContainer = PreparationNoStore)
    }

    class Project(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Project>(storeContainer = PreparationNoStore)
    }

    @Test
    fun independentStockBindingsRejectWrongTargetsAndPreserveUneditedLinks() = withPreparationHierarchy {
        XdModel.registerNodes(Issue, Reviewer, Project)
        val modeled = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val wrongReviewer = directed(optionalOne("Issue", "reviewer"), "Project")
        val footprint = RelationshipFootprint(setOf("Issue__reviewer_link", "Issue__project_link"), mapOf(
            "Issue" to setOf("out_Issue__reviewer_link", "out_Issue__project_link"),
            "Reviewer" to setOf("in_Issue__reviewer_link"),
            "Project" to setOf("in_Issue__project_link"),
        ))
        assertEquals(footprint, modeled.footprint)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            for (name in footprint.vertexFields.keys) schema.createVertexClass(name)
            modeled.prepareNewStore(this)
            init.commit()

            val backing = begin()
            for (label in footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            backing.commit()

            val tx = begin()
            val rows = listOf("Issue", "Issue", "Reviewer", "Reviewer", "Project").map { newVertex(it) as VertexEntityImpl }
            rows[0].addEdge(rows[2], "Issue__reviewer_link")
            rows[1].addEdge(rows[3], "Issue__reviewer_link")
            rows[0].addEdge(rows[4], "Issue__project_link")
            rows[1].addEdge(rows[4], "Issue__project_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.projectMembers() = listOf(0, 1, 4).associate { index ->
            val field = if (index == 4) "in_Issue__project_link" else "out_Issue__project_link"
            ids[index] to load(ids[index]).bag(field)!!.iterator().asSequence().associate {
                it.secondaryRid().key() to it.primaryRid().key()
            }
        }

        val originalProjects = open(params) {
            val installed = read { modeled.acquireOriginal(this) }
            assertEquals(footprint, installed.installedFootprint)
            val tx = begin()
            val original = projectMembers()
            val operations = installed.open(this)
            val issue = load(ids[0])
            assertSame(load(ids[2]), operations.linkedRow(reviewer, issue))
            assertFailsWith<IllegalArgumentException> {
                operations.setLink(wrongReviewer, issue, load(ids[4]))
            }
            assertEquals(0, tx.recordOperationsCount)
            operations.setLink(reviewer, issue, load(ids[3]))
            assertSame(load(ids[3]), operations.linkedRow(reviewer, issue))
            assertEquals(original, projectMembers())
            operations.finish()
            tx.commit()
            original
        }
        open(params) {
            read {
                assertEquals(originalProjects, projectMembers())
                assertEquals(ids[3], load(ids[0]).bag("out_Issue__reviewer_link")!!.iterator().next().secondaryRid().key())
            }
            val malformed = begin()
            schema.getClass("Issue").getProperty("out_Issue__project_link").setMax("2")
            malformed.commit()
        }
        open(params) {
            read {
                val failure = assertFailsWith<IllegalStateException> { modeled.acquireOriginal(this) }
                assertContains(failure.message.orEmpty(), "out_Issue__project_link")
                assertEquals(0, activeTransaction.recordOperationsCount)
            }
        }
    }

    @Test
    fun directedCollectionAddsThenRemovesDifferentMembershipsInSeparateDiskAttempts() {
        val watchers = DeclarationPropertyId("Issue", "watchers")
        val declared = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(watchers, "watchers", null, "Watcher", null, null, _0_n,
                    DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration("Watcher", false, emptyList(), NATURAL),
        ))
        val directed = RelationshipPlan.create(declared)
        val link = kotlinx.dnq.migration.directed(zeroOrMany("Issue", "watchers"), "Watcher")
        val label = "Issue__watchers_link"
        assertEquals(setOf(label), directed.footprint.edgeLabels)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Watcher")
            directed.prepareNewStore(this)
            init.commit()

            val tx = begin()
            val rows = (0..5).map { index ->
                (newVertex(if (index < 3) "Issue" else "Watcher") as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            for ((from, to) in listOf(0 to 3, 0 to 4, 1 to 3, 2 to 5)) rows[from].addEdge(rows[to], label)
            tx.commit()
            rows.map { it.identity.key() }
        }

        val original = open(params) {
            val (scope, original) = read { directed.acquireOriginal(this) to snapshotDirected(ids, label) }
            // Without the stock unique index, a lookup can still encounter a duplicate pair.
            // Independent auditing of unrelated raw BAG contents is not a writer responsibility.
            val tx = begin()
            val issue = load(ids[0])
            val target = load(ids[4])
            issue.addEdge(target, label)
            val operations = scope.open(this)
            assertFailsWith<IllegalStateException> { operations.addLink(link, issue, target) }
            tx.rollback()
            original
        }

        fun launch(added: Boolean, before: List<Map<Physical, Physical>>): List<Map<Physical, Physical>> {
            val targetIndex = if (added) 5 else 3
            val sourceId = ids[0]
            val targetId = ids[targetIndex]
            fun assertEdited(after: List<Map<Physical, Physical>>) {
                val expected = before.toMutableList()
                if (added) {
                    val edge = after[0].getValue(targetId)
                    expected[0] = before[0] + (targetId to edge)
                    expected[targetIndex] = before[targetIndex] + (sourceId to edge)
                } else {
                    expected[0] = before[0] - targetId
                    expected[targetIndex] = before[targetIndex] - sourceId
                }
                assertEquals(expected, after)
            }

            open(params) {
                val scope = read {
                    assertEquals(before, snapshotDirected(ids, label))
                    directed.acquireOriginal(this)
                }
                for (commit in listOf(false, true)) {
                    val tx = begin()
                    val issue = load(sourceId)
                    val target = load(targetId)
                    val operations = scope.open(this)
                    operations.addLink(link, issue, load(ids[4]))
                    operations.removeLink(link, load(ids[1]), load(ids[4]))
                    assertFailsWith<IllegalArgumentException> { operations.linkedRows(link, target) }
                    assertEquals(before, snapshotDirected(ids, label))

                    if (added) operations.addLink(link, issue, target)
                    else operations.removeLink(link, issue, target)
                    assertSame(tx, activeTransaction)
                    val expected = if (added) before[0].keys + targetId else before[0].keys - targetId
                    assertEquals(expected, operations.linkedRows(link, issue)
                        .map { it.identity.key() }.toSet())
                    assertEdited(snapshotDirected(ids, label))
                    operations.finish()
                    if (commit) tx.commit() else {
                        tx.rollback()
                        read { assertEquals(before, snapshotDirected(ids, label)) }
                    }
                }
            }
            return open(params) { read { snapshotDirected(ids, label).also(::assertEdited) } }
        }

        launch(false, launch(true, original))
    }

    @Test
    fun removesThenAddsReciprocalMembershipsOnDiskWithRuntimeLabels() {
        val watchers = DeclarationPropertyId("Issue", "watchers")
        val watchedIssues = DeclarationPropertyId("Watcher", "watchedIssues")
        val types = listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(watchers, "watchers", null, "Watcher", watchedIssues, null, _0_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration("Watcher", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(watchedIssues, "watchedIssues", null, "Issue", watchers, null, _0_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        )
        val declared = candidateCapture(types)
        val removal = RelationshipPlan.create(declared)
        val links = bidirectional(zeroOrMany("Issue", "watchers"), zeroOrMany("Watcher", "watchedIssues"))
        val forwardLabel = "Issue__watchers_link"
        val backLabel = "Watcher__watchedIssues_link"
        assertEquals(setOf(forwardLabel, backLabel), removal.footprint.edgeLabels)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Watcher")
            removal.prepareNewStore(this)
            init.commit()

            val tx = begin()
            val rows = (0..3).map { index ->
                (newVertex(if (index < 2) "Issue" else "Watcher") as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            for ((issue, watcher) in listOf(0 to 2, 0 to 3, 1 to 2)) {
                rows[issue].addEdge(rows[watcher], forwardLabel)
                rows[watcher].addEdge(rows[issue], backLabel)
            }
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.memberships(): List<Bags> {
            for ((index, id) in ids.withIndex()) assertEquals(index, load(id).getProperty<Int>("marker"))
            return snapshot(ids, forwardLabel, backLabel, issueCount = 2)
        }

        val expected = open(params) {
            val (scope, original) = read { removal.acquireOriginal(this) to memberships() }
            val after = original.mapIndexed { index, bags ->
                when (index) {
                    0 -> Bags(bags.outgoing - ids[2], bags.incoming - ids[2])
                    2 -> Bags(bags.outgoing - ids[0], bags.incoming - ids[0])
                    else -> bags
                }
            }
            for (commit in listOf(false, true)) {
                val tx = begin()
                val (issue, otherIssue, watcher, otherWatcher) = ids.map { load(it) }
                val operations = scope.open(this)
                assertEquals(setOf(watcher, otherWatcher), operations.linkedRows(links.forward, issue).toSet())
                assertEquals(setOf(issue, otherIssue), operations.linkedRows(links.reverse, watcher).toSet())
                assertFailsWith<IllegalArgumentException> {
                    operations.setLink(directed(optionalOne("Issue", "watchers"), "Watcher"), issue, otherWatcher)
                }
                assertEquals(original, memberships())

                if (commit) operations.removeLink(links.reverse, watcher, issue)
                else operations.removeLink(links.forward, issue, watcher)
                assertSame(tx, activeTransaction)
                assertEquals(listOf(otherWatcher), operations.linkedRows(links.forward, issue))
                assertEquals(listOf(otherIssue), operations.linkedRows(links.reverse, watcher))
                assertEquals(after, memberships())
                operations.finish()
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(original, memberships()) }
                }
            }
            after
        }

        val rebound = RelationshipPlan.create(candidateCapture(types.reversed()))
        fun assertAdded(actual: List<Bags>) {
            val from = ids[1]
            val to = ids[3]
            val forward = actual[1].outgoing.getValue(to)
            val reverse = actual[1].incoming.getValue(to)
            assertNotEquals(forward, reverse)
            val wanted = expected.toMutableList()
            wanted[1] = Bags(expected[1].outgoing + (to to forward), expected[1].incoming + (to to reverse))
            wanted[3] = Bags(expected[3].outgoing + (from to reverse), expected[3].incoming + (from to forward))
            assertEquals(wanted, actual)
        }

        open(params) {
            val scope = read {
                assertEquals(expected, memberships())
                rebound.acquireOriginal(this)
            }

            val fault = begin()
            val reverse = expected[2].outgoing.getValue(ids[1])
            fault.loadEdge(RecordId(reverse.collection, reverse.position)).delete()
            assertFailsWith<IllegalArgumentException> {
                scope.open(this).addLink(links.forward, load(ids[1]), load(ids[2]))
            }
            fault.rollback()

            for (commit in listOf(false, true)) {
                val tx = begin()
                val (issue, otherIssue, watcher, otherWatcher) = ids.map { load(it) }
                val operations = scope.open(this)
                operations.addLink(links.forward, otherIssue, watcher)
                assertFailsWith<IllegalArgumentException> { operations.addLink(links.forward, issue, otherIssue) }
                assertEquals(expected, memberships())

                if (commit) operations.addLink(links.reverse, otherWatcher, otherIssue)
                else operations.addLink(links.forward, otherIssue, otherWatcher)
                assertSame(tx, activeTransaction)
                assertEquals(setOf(watcher, otherWatcher), operations.linkedRows(links.forward, otherIssue).toSet())
                assertEquals(setOf(issue, otherIssue), operations.linkedRows(links.reverse, otherWatcher).toSet())
                val after = memberships()
                assertAdded(after)
                operations.addLink(links.forward, otherIssue, otherWatcher)
                assertEquals(after, memberships())
                operations.finish()
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(expected, memberships()) }
                }
            }
        }
        open(params) {
            read { assertAdded(memberships()) }
        }
    }

    @Test
    fun replacesOccupiedReciprocalSingletonsAndClearsBothDisplacedPartnersOnDisk() {
        val approver = DeclarationPropertyId("Issue", "approver")
        val issue = DeclarationPropertyId("Approver", "issue")
        val types = listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(approver, "approver", null, "Approver", issue, null, _0_1,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration("Approver", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(issue, "issue", null, "Issue", approver, null, _0_1,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        )
        val selected = RelationshipPlan.create(candidateCapture(types))
        val links = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
        val forwardLabel = "Issue__approver_link"
        val backLabel = "Approver__issue_link"
        assertEquals(setOf(forwardLabel, backLabel), selected.footprint.edgeLabels)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Approver")
            selected.prepareNewStore(this)
            init.commit()

            val tx = begin()
            val rows = (0..7).map { index ->
                (newVertex(if (index < 4) "Issue" else "Approver") as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            for ((from, to) in listOf(0 to 4, 1 to 5, 2 to 6)) {
                rows[from].addEdge(rows[to], forwardLabel)
                rows[to].addEdge(rows[from], backLabel)
            }
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.memberships(): List<Bags> {
            for ((index, id) in ids.withIndex()) assertEquals(index, load(id).getProperty<Int>("marker"))
            return snapshot(ids, forwardLabel, backLabel)
        }

        fun assertReplaced(before: List<Bags>, after: List<Bags>) {
            val forward = after[0].outgoing.getValue(ids[5])
            val back = after[0].incoming.getValue(ids[5])
            assertNotEquals(forward, back)
            val wanted = before.toMutableList()
            wanted[0] = Bags(mapOf(ids[5] to forward), mapOf(ids[5] to back))
            wanted[5] = Bags(mapOf(ids[0] to back), mapOf(ids[0] to forward))
            wanted[1] = Bags(emptyMap(), emptyMap())
            wanted[4] = Bags(emptyMap(), emptyMap())
            assertEquals(wanted, after)
        }

        val original = open(params) {
            val (scope, before) = read { selected.acquireOriginal(this) to memberships() }
            for (commit in listOf(false, true)) {
                val tx = begin()
                val operations = scope.open(this)
                val moving = load(ids[0])
                val old = load(ids[4])
                val destination = load(ids[5])
                val displaced = load(ids[1])
                assertSame(old, operations.linkedRow(links.forward, moving))
                assertSame(displaced, operations.linkedRow(links.reverse, destination))
                operations.setLink(links.forward, moving, old)
                assertEquals(before, memberships())

                if (commit) operations.setLink(links.reverse, destination, moving)
                else operations.setLink(links.forward, moving, destination)
                assertSame(tx, activeTransaction)
                assertSame(destination, operations.linkedRow(links.forward, moving))
                assertSame(moving, operations.linkedRow(links.reverse, destination))
                assertNull(operations.linkedRow(links.forward, displaced))
                assertNull(operations.linkedRow(links.reverse, old))
                assertReplaced(before, memberships())
                operations.finish()
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(before, memberships()) }
                }
            }
            before
        }

        open(params) {
            read {
                val rebound = RelationshipPlan.create(candidateCapture(types.reversed()))
                assertReplaced(original, memberships())
                assertFalse(rebound.acquireOriginal(this).hasAbsent)
            }
        }
    }

    class Document(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Document>(storeContainer = PreparationNoStore)
        var folder: Folder by xdParent(Folder::documents)
    }

    class Folder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Folder>(storeContainer = PreparationNoStore)
        val documents: XdMutableQuery<Document> by xdChildren0_N(Document::folder)
    }

    @Test
    fun aggregationMovePreservesBothRolesAndChecksRawOwnershipAfterReopen() = withPreparationHierarchy {
        XdModel.registerNode(Document)
        XdModel.registerNode(Folder)
        val capture = XdModel.captureMigrationDeclarations()
        val local = RelationshipPlan.create(capture)
        val links = aggregation(requiredOne("Document", "folder"), zeroOrMany("Folder", "documents"))
        val forwardLabel = "Document__folder_link"
        val backLabel = "Folder__documents_link"
        assertEquals(setOf(forwardLabel, backLabel), local.footprint.edgeLabels)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Document")
            schema.createVertexClass("Folder")
            local.prepareNewStore(this)
            init.commit()

            val tx = begin()
            val rows = (0..4).map { index ->
                (newVertex(if (index < 3) "Document" else "Folder") as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            for ((child, parent) in listOf(0 to 3, 1 to 3, 2 to 4)) {
                rows[child].addEdge(rows[parent], forwardLabel)
                rows[parent].addEdge(rows[child], backLabel)
                rows[child].setProperty(PARENT_TO_CHILD_FIELD, "documents")
                rows[child].setProperty(CHILD_TO_PARENT_FIELD, "folder")
            }
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.bags() = snapshot(ids, forwardLabel, backLabel, issueCount = 3)

        fun DatabaseSessionEmbedded.memberships(): List<Bags> {
            val childBag = schema.getClass("Document").getProperty("out_$forwardLabel")
            assertEquals("1", childBag.min)
            assertEquals("1", childBag.max)
            assertTrue(childBag.isMandatory && childBag.isNotNull)
            for ((index, id) in ids.withIndex()) {
                val row = load(id)
                assertEquals(index, row.getProperty<Int>("marker"))
                val roles = row.rawEntries.filter {
                    it.value.exists() && (it.key == PARENT_TO_CHILD_FIELD || it.key == CHILD_TO_PARENT_FIELD)
                }.associate { it.key to it.value.value }
                if (index < 3) assertEquals(mapOf(PARENT_TO_CHILD_FIELD to "documents", CHILD_TO_PARENT_FIELD to "folder"), roles)
                else assertTrue(roles.isEmpty())
            }
            return bags()
        }

        fun assertMoved(before: List<Bags>, after: List<Bags>) {
            val moved = ids[0]
            val destination = ids[4]
            val forward = after[0].outgoing.getValue(destination)
            val reverse = after[0].incoming.getValue(destination)
            val wanted = before.toMutableList()
            wanted[0] = Bags(mapOf(destination to forward), mapOf(destination to reverse))
            wanted[3] = Bags(before[3].outgoing - moved, before[3].incoming - moved)
            wanted[4] = Bags(before[4].outgoing + (moved to reverse), before[4].incoming + (moved to forward))
            assertEquals(wanted, after)
        }

        val original = open(params) {
            val (scope, before) = read { local.acquireOriginal(this) to memberships() }

            val typed = begin()
            val document = load(ids[0])
            val oldFolder = load(ids[3])
            val newFolder = load(ids[4])
            val edits = scope.open(this)
            edits.setLink(links.forward, document, newFolder)
            assertMoved(before, memberships())
            assertSame(newFolder, edits.linkedRow(links.forward, document))
            edits.addLink(links.reverse, oldFolder, document)
            assertEquals(setOf(document, load(ids[1])), edits.linkedRows(links.reverse, oldFolder).toSet())
            assertSame(oldFolder, edits.linkedRow(links.forward, document))
            edits.finish()
            typed.rollback()

            val fault = begin()
            load(ids[0]).setProperty(PARENT_TO_CHILD_FIELD, "anotherRole")
            assertContains(assertFailsWith<IllegalStateException> {
                scope.open(this).linkedRow(links.forward, load(ids[0]))
            }.message.orEmpty(), PARENT_TO_CHILD_FIELD)
            val records = fault.recordOperationsCount
            val refused = assertFailsWith<IllegalArgumentException> {
                scope.open(this).setLink(links.forward, load(ids[0]), load(ids[4]))
            }
            assertContains(refused.message.orEmpty(), "Containment hints disagree")
            assertEquals(records, fault.recordOperationsCount)
            assertEquals(before, bags())
            fault.rollback()

            val tx = begin()
            val operations = scope.open(this)
            val child = load(ids[0])
            assertSame(load(ids[3]), operations.linkedRow(links.forward, child))
            assertFailsWith<IllegalArgumentException> { operations.setLink(links.forward, child, null) }
            operations.setLink(links.forward, child, load(ids[4]))
            assertSame(tx, activeTransaction)
            assertEquals(listOf(load(ids[1])), operations.linkedRows(links.reverse, load(ids[3])))
            assertEquals(setOf(child, load(ids[2])), operations.linkedRows(links.reverse, load(ids[4])).toSet())
            assertMoved(before, memberships())
            operations.finish()
            tx.commit()
            before
        }

        open(params) { read { assertMoved(original, memberships()) } }
    }

    class BackfillIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BackfillIssue>("Issue", storeContainer = PreparationNoStore)
        var project by xdLink0_1(Project)
    }

    class RequiredProjectIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredProjectIssue>("Issue", storeContainer = PreparationNoStore)
        var project by xdLink1(Project)
    }

    @Test
    fun tightensProjectBoundsWithoutRequiringCoverageOfUntouchedIssuesOnDisk() = withPreparationHierarchy {
        XdModel.registerNodes(BackfillIssue, Project)
        val optional = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        XdModel.hierarchy.remove("Issue")
        XdModel.registerNode(RequiredProjectIssue)
        val required = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        val projectLink = directed(requiredOne("Issue", "project"), "Project")
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            optional.prepareNewStore(this)
            schema.getClass("Issue__project_link").createIndex("Issue__project_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            init.commit()

            val tx = begin()
            val rows = List(5) { index ->
                (newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl).apply { setProperty("marker", index) }
            }
            for (index in 0..1) rows[index].addEdge(rows[3], "Issue__project_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        val repaired = open(params) {
            val scope = read {
                required.acquireOriginal(this).also {
                    assertTrue(it.needsFinalization)
                    assertFalse(it.hasAbsent)
                    assertEquals(optional.footprint, it.installedFootprint)
                }
            }
            val untouched = begin()
            scope.open(this).finish()
            assertEquals(0, untouched.recordOperationsCount)
            assertEquals(listOf("1", "1", true, true), projectBounds())
            assertTrue(snapshotDirected(ids, "Issue__project_link")[2].isEmpty())
            untouched.rollback()

            val attempt = begin()
            val operations = scope.open(this)
            assertNull(operations.linkedRow(projectLink, load(ids[2])))
            operations.setLink(projectLink, load(ids[2]), load(ids[4]))
            operations.finish()
            assertEquals(listOf("1", "1", true, true), projectBounds())
            attempt.rollback()
            read {
                assertEquals(listOf("0", "1", false, false), projectBounds())
                assertTrue(snapshotDirected(ids, "Issue__project_link")[2].isEmpty())
            }

            val fill = begin()
            load(ids[2]).addEdge(load(ids[4]), "Issue__project_link")
            fill.commit()
            read { snapshotDirected(ids, "Issue__project_link") }
        }

        open(params) {
            val scope = read { required.acquireOriginal(this) }
            val tightening = begin()
            scope.open(this).finish()
            assertEquals(0, tightening.recordOperationsCount)
            tightening.commit()
        }
        open(params) {
            read {
                assertFalse(required.acquireOriginal(this).needsFinalization)
                assertEquals(listOf("1", "1", true, true), projectBounds())
                assertEquals(repaired, snapshotDirected(ids, "Issue__project_link"))
            }
        }
    }

    @Test
    fun localWriterCreatesAndTightensMultipleRequiredLinksInOneDiskAttempt() {
        fun capture(vararg names: Pair<String, AssociationEndCardinality>) = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = names.map { (name, cardinality) ->
                EndpointDeclaration(DeclarationPropertyId("Issue", name), name, null,
                    "Project", null, null, cardinality, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
            }),
            TypeDeclaration("Project", false, emptyList(), NATURAL),
        ))
        val before = RelationshipPlan.create(capture("reviewer" to _0_1))
        val desired = RelationshipPlan.create(capture(
            "reviewer" to _0_1, "project" to _1, "alternate" to _1,
        ))
        val projectLink = directed(requiredOne("Issue", "project"), "Project")
        val alternateLink = directed(requiredOne("Issue", "alternate"), "Project")
        val reviewerLink = directed(optionalOne("Issue", "reviewer"), "Project")
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            before.prepareNewStore(this)
            schema.getClass("Issue__reviewer_link").createIndex("Issue__reviewer_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            init.commit()

            val tx = begin()
            val rows = List(5) { index ->
                (newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl).apply { setProperty("marker", index) }
            }
            rows[0].addEdge(rows[3], "Issue__reviewer_link")
            tx.commit()
            rows.map { it.identity.key() }
        }
        val projectTargets = listOf(3, 3, 4)
        val alternateTargets = listOf(4, 3, 3)

        fun attempt(commit: Boolean) = open(params) {
            val scope = read { desired.acquireOriginal(this) }
            assertTrue(scope.hasAbsent && scope.needsFinalization)
            assertEquals(before.footprint, scope.installedFootprint)
            val tx = begin()
            val op = scope.open(this)
            val optionalProject = directed(optionalOne("Issue", "project"), "Project")
            assertNull(op.linkedRow(optionalProject, load(ids[0])))
            assertNull(schema.getClass("Issue__project_link"))
            op.setLink(projectLink, load(ids[0]), load(ids[4]))
            op.setLink(reviewerLink, load(ids[0]), load(ids[4]))
            for ((source, target) in projectTargets.withIndex()) {
                op.setLink(projectLink, load(ids[source]), load(ids[target]))
            }
            for ((source, target) in alternateTargets.withIndex()) {
                if (commit || source == 0) op.setLink(alternateLink, load(ids[source]), load(ids[target]))
            }
            assertEquals(listOf("0", "1", false, false), projectBounds())
            assertSame(load(ids[3]), op.linkedRow(projectLink, load(ids[0])))
            op.finish()
            assertEquals(listOf("1", "1", true, true), projectBounds())
            assertEquals(listOf("1", "1", true, true), projectBounds("alternate"))
            if (commit) tx.commit() else tx.rollback()
        }

        attempt(commit = false)
        open(params) {
            read {
                assertNull(schema.getClass("Issue__project_link"))
                assertNull(schema.getClass("Issue__alternate_link"))
                assertEquals(setOf(ids[3]), snapshotDirected(ids, "Issue__reviewer_link")[0].keys)
            }
        }
        attempt(commit = true)
        open(params) {
            read {
                val complete = desired.acquireOriginal(this)
                assertFalse(complete.hasAbsent || complete.needsFinalization)
                assertEquals(desired.footprint, complete.installedFootprint)
                assertEquals(setOf(ids[4]), snapshotDirected(ids, "Issue__reviewer_link")[0].keys)
                for ((name, targets) in listOf("project" to projectTargets, "alternate" to alternateTargets)) {
                    val members = snapshotDirected(ids, "Issue__${name}_link")
                    for ((source, target) in targets.withIndex()) {
                        val edge = members[source].getValue(ids[target])
                        assertEquals(mapOf(ids[target] to edge), members[source])
                        assertEquals(edge, members[target][ids[source]])
                    }
                    assertEquals(listOf("1", "1", true, true), projectBounds(name))
                }
            }
        }
    }

    @Test
    fun emptyOwnersNeedNoDummyTypedWritesForMissingLayoutsOnDisk() {
        val capture = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf("optional" to _0_1, "required" to _1).map { (name, bounds) ->
                EndpointDeclaration(DeclarationPropertyId("Issue", name), name, null, "Project", null, null,
                    bounds, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
            }),
            TypeDeclaration("Project", false, emptyList(), NATURAL),
        ))
        val groups = RelationshipPlan.create(capture)
        val params = params()
        open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            init.commit()
            val seed = begin()
            newVertex("Project")
            seed.commit()

            val scope = read { groups.acquireOriginal(this) }
            assertTrue(scope.hasAbsent && scope.needsFinalization)
            val tx = begin()
            scope.open(this).finish()
            tx.commit()
        }
        open(params) {
            read {
                assertFalse(groups.acquireOriginal(this).let { it.hasAbsent || it.needsFinalization })
                assertEquals(listOf("0", "1", false, false), projectBounds("optional"))
                assertEquals(listOf("1", "1", true, true), projectBounds("required"))
            }
        }
    }

    private fun DatabaseSessionEmbedded.projectBounds(name: String = "project") =
        schema.getClass("Issue").getProperty("out_Issue__${name}_link").let {
            listOf(it.min, it.max, it.isMandatory, it.isNotNull)
        }

    @Test
    fun weakeningAndClearingUseOnlyThePreparedDiskWriter() {
        fun capture(bounds: AssociationEndCardinality) = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL,
                endpoints = listOf("project" to bounds, "locked" to _1).map { (name, cardinality) ->
                    EndpointDeclaration(DeclarationPropertyId("Issue", name), name, null, "Project", null, null,
                        cardinality, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
                }),
            TypeDeclaration("Project", false, emptyList(), NATURAL),
        ))
        val before = RelationshipPlan.create(capture(_1))
        val desired = RelationshipPlan.create(capture(_0_1))
        val projectLink = directed(optionalOne("Issue", "project"), "Project")
        val lockedLink = directed(requiredOne("Issue", "locked"), "Project")
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            val issue = schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            issue.createProperty("scope", INTEGER).apply {
                setMandatory(true)
                setNotNull(true)
            }
            before.prepareNewStore(this)
            for (label in before.footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            init.commit()

            val tx = begin()
            val source = newVertex("Issue") as VertexEntityImpl
            val target = newVertex("Project") as VertexEntityImpl
            source.setProperty("scope", 3)
            source.addEdge(target, "Issue__project_link")
            source.addEdge(target, "Issue__locked_link")
            tx.commit()
            listOf(source.identity.key(), target.identity.key())
        }

        val required = listOf("1", "1", true, true)
        val optional = listOf("0", "1", false, false)
        val lockedEdge = open(params) {
            read { load(ids[0]).bag("out_Issue__locked_link")!!.iterator().next().primaryRid().key() }
        }

        fun attempt(commit: Boolean) = open(params) {
            val scope = read { desired.acquireOriginal(this) }
            assertTrue(scope.needsRelaxation)
            assertFalse(scope.needsFinalization || scope.hasAbsent)

            val unauthenticated = begin()
            assertFailsWith<IllegalStateException> { scope.open(this) }
            schema.getClass("Issue").getProperty("scope").setMandatory(false)
            assertFailsWith<IllegalStateException> { scope.prepareWriter(this) }
            unauthenticated.rollback()

            val tx = begin()
            val source = load(ids[0])
            val target = load(ids[1])
            scope.prepareWriter(this) { owner ->
                assertSame(this, owner)
                assertEquals(required, projectBounds())
                owner.schema.getClass("Issue").getProperty("scope").apply {
                    setMandatory(false)
                    setNotNull(false)
                }
            }
            assertEquals(optional, projectBounds())
            assertEquals(required, projectBounds("locked"))
            assertFailsWith<IllegalStateException> { scope.prepareWriter(this) }
            val operations = scope.open(this)
            assertSame(target, operations.linkedRow(projectLink, source))
            assertFailsWith<IllegalArgumentException> { operations.setLink(lockedLink, source, null) }

            source.removeProperty<Int>("scope")
            operations.setLink(projectLink, source, null)
            assertNull(operations.linkedRow(projectLink, source))
            assertSame(target, operations.linkedRow(lockedLink, source))
            operations.finish()
            assertSame(tx, activeTransaction)
            if (commit) tx.commit() else tx.rollback()

            val later = begin()
            assertFailsWith<IllegalStateException> { scope.open(this) }
            later.rollback()
        }
        fun DatabaseSessionEmbedded.verify(relaxed: Boolean) {
            val source = load(ids[0])
            val target = load(ids[1])
            assertEquals(if (relaxed) optional else required, projectBounds())
            assertEquals(required, projectBounds("locked"))
            assertEquals(!relaxed, desired.acquireOriginal(this).needsRelaxation)
            val scalar = schema.getClass("Issue").getProperty("scope")
            assertEquals(!relaxed, scalar.isMandatory)
            assertEquals(!relaxed, scalar.isNotNull)
            assertEquals(if (relaxed) null else 3, source.getProperty<Int>("scope"))
            assertEquals(lockedEdge, source.bag("out_Issue__locked_link")!!.iterator().next().primaryRid().key())
            val fwd = source.bag("out_Issue__project_link")?.iterator()?.asSequence()?.singleOrNull()
            val back = target.bag("in_Issue__project_link")?.iterator()?.asSequence()?.singleOrNull()
            if (relaxed) {
                assertNull(fwd)
                assertNull(back)
            } else {
                assertEquals(target.identity, assertNotNull(fwd).secondaryRid())
                assertEquals(source.identity, assertNotNull(back).secondaryRid())
                assertEquals(fwd.primaryRid(), back.primaryRid())
            }
        }

        attempt(commit = false)
        open(params) { read { verify(relaxed = false) } }
        attempt(commit = true)
        open(params) { read { verify(relaxed = true) } }
    }

    @Test
    fun exactAdmittedByValueBackingTracksTypedDiskEdits() = withPreparationHierarchy {
        XdModel.registerNodes(BackfillIssue, Project)
        val capture = XdModel.captureMigrationDeclarations()
        val plain = RelationshipPlan.create(capture)
        val name = legacyIndexName("Issue", listOf("scope", "out_Issue__project_link by value"), true)
        val projectLink = directed(optionalOne("Issue", "project"), "Project")
        val requiredCapture = capture.copy(declarations = ModelDeclarations(capture.declarations.types.mapValues { (_, type) ->
            type.copy(endpoints = type.endpoints.map { it.copy(cardinality = _1) })
        }))
        val required = RelationshipPlan.create(requiredCapture)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue").createProperty("scope", INTEGER).apply {
                setMandatory(true)
                setNotNull(true)
            }
            schema.createVertexClass("Project").createProperty("scope", INTEGER)
            plain.prepareNewStore(this)
            schema.getClass("Issue__project_link").createIndex("Issue__project_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            schema.getClass("Issue").createIndex(name, INDEX_TYPE.UNIQUE, "scope", "out_Issue__project_link by value")
            init.commit()

            val tx = begin()
            val issue = newVertex("Issue") as VertexEntityImpl
            val first = newVertex("Project") as VertexEntityImpl
            val second = newVertex("Project") as VertexEntityImpl
            issue.setProperty("scope", 1)
            first.setProperty("scope", 1)
            second.setProperty("scope", 2)
            issue.addEdge(first, "Issue__project_link")
            tx.commit()
            listOf(issue, first, second).map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.lookup(target: Physical, value: Int): List<Physical> {
            val index = assertNotNull(sharedContext.indexManager.getIndex(this, name))
            assertEquals(listOf("scope", "out_Issue__project_link by value"), index.definition.fieldsToIndex)
            return index.getRids(this, CompositeKey(value, RecordId(target.collection, target.position)))
                .use { rids -> rids.map { it.key() }.toList() }
        }

        open(params) {
            val scope = read {
                for (names in listOf(emptySet(), setOf(name.lowercase()))) {
                    assertContains(assertFailsWith<IllegalStateException> {
                        plain.acquireOriginal(this, admittedIndexes = names)
                    }.message.orEmpty(), name)
                }
                assertEquals(listOf(ids[0]), lookup(ids[1], 1))
                plain.acquireOriginal(this, admittedIndexes = setOf(name))
            }
            val tx = begin()
            assertFalse(scope.needsRelaxation)
            scope.prepareWriter(this) { owner ->
                owner.schema.getClass("Issue").getProperty("scope").apply {
                    setMandatory(false)
                    setNotNull(false)
                }
            }
            val source = load(ids[0])
            val op = scope.open(this)
            source.setProperty("scope", 2)
            op.setLink(projectLink, source, load(ids[2]))
            op.finish()
            tx.commit()
        }
        open(params) {
            val transition = read {
                assertFalse(plain.acquireOriginal(this, admittedIndexes = setOf(name)).hasAbsent)
                assertTrue(lookup(ids[1], 1).isEmpty())
                assertTrue(lookup(ids[1], 2).isEmpty())
                assertEquals(listOf(ids[0]), lookup(ids[2], 2))
                required.acquireOriginal(this, admittedIndexes = setOf(name)).also { assertTrue(it.needsFinalization) }
            }
            val tx = begin()
            transition.open(this).finish()
            tx.commit()
        }
        open(params) {
            val transition = read {
                assertFalse(required.acquireOriginal(this, admittedIndexes = setOf(name)).needsFinalization)
                assertEquals(listOf(ids[0]), lookup(ids[2], 2))
                plain.acquireOriginal(this, admittedIndexes = setOf(name)).also { assertTrue(it.needsRelaxation) }
            }
            val tx = begin()
            transition.prepareWriter(this)
            val operation = transition.open(this)
            operation.setLink(projectLink, load(ids[0]), null)
            operation.finish()
            tx.commit()
        }
        open(params) {
            read {
                assertFalse(plain.acquireOriginal(this, admittedIndexes = setOf(name)).needsRelaxation)
                assertTrue(lookup(ids[2], 2).isEmpty())
            }
            val wrong = legacyIndexName("Project", listOf("scope", "in_Issue__project_link by value"), true)
            schema.getClass("Project").createIndex(wrong, INDEX_TYPE.UNIQUE, "scope", "in_Issue__project_link by value")
            read {
                assertContains(assertFailsWith<IllegalStateException> {
                    plain.acquireOriginal(this, admittedIndexes = setOf(name, wrong))
                }.message.orEmpty(), wrong)
            }
        }
    }

    @Test
    fun inheritedAssigneeTightensAndRelaxesWithoutChangingTheSeparatelyStoredOverride() {
        fun end(owner: String, name: String, bounds: AssociationEndCardinality) = EndpointDeclaration(
            DeclarationPropertyId(owner, "assignee"), name, name, "User", null, null,
            bounds, DirectedAssociationEnd, CLEAR, FAIL, NATURAL,
        )
        fun groups(bounds: AssociationEndCardinality) = RelationshipPlan.create(
            candidateCapture(listOf(
                TypeDeclaration("Task", true, emptyList(), NATURAL, endpoints = listOf(end("Task", "assignee", bounds))),
                TypeDeclaration("Feature", false, listOf("Task"), NATURAL),
                TypeDeclaration("Bug", false, listOf("Task"), NATURAL,
                    endpoints = listOf(end("Bug", "bug_assignee", _0_1))),
                TypeDeclaration("User", false, emptyList(), NATURAL),
            ))
        )
        val optional = groups(_0_1)
        val required = groups(_1)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            val task = schema.createAbstractClass("Task", schema.getClass("V"))
            schema.createVertexClass("Feature").addSuperClass(task)
            schema.createVertexClass("Bug").addSuperClass(task)
            schema.createVertexClass("User")
            optional.prepareNewStore(this)
            for (label in optional.footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            init.commit()

            val tx = begin()
            val user = newVertex("User") as VertexEntityImpl
            val feature = newVertex("Feature") as VertexEntityImpl
            val bug = newVertex("Bug") as VertexEntityImpl
            feature.addEdge(user, "Task__assignee_link")
            bug.addEdge(user, "Task__assignee_link")
            tx.commit()
            listOf(user, feature, bug).map { it.identity.key() }
        }

        fun assertStored(mandatory: Boolean) = open(params) {
            read {
                for (type in listOf("Task", "Feature", "Bug")) {
                    val field = schema.getClass(type).getProperty("out_Task__assignee_link")
                    assertEquals("Task", field.ownerClass.name)
                    assertEquals(if (mandatory) "1" else "0", field.min)
                    assertEquals("1", field.max)
                    assertEquals(mandatory, field.isMandatory)
                    assertEquals(mandatory, field.isNotNull)
                }
                val other = schema.getClass("Bug").getProperty("out_Bug__bug_assignee_link")
                assertEquals("Bug", other.ownerClass.name)
                assertEquals("0", other.min)
                assertFalse(other.isMandatory || other.isNotNull)
                for (id in ids.drop(1)) {
                    val pair = assertNotNull(load(id).bag("out_Task__assignee_link")).iterator().asSequence().single()
                    assertEquals(ids.first(), pair.secondaryRid().key())
                }
            }
        }
        open(params) {
            val scope = read { required.acquireOriginal(this) }
            val tx = begin()
            scope.open(this).finish()
            tx.commit()
        }
        assertStored(mandatory = true)
        open(params) {
            val scope = read { optional.acquireOriginal(this) }
            val tx = begin()
            scope.prepareWriter(this)
            scope.open(this).finish()
            tx.commit()
        }
        assertStored(mandatory = false)
    }

    @Test
    fun inheritedAliasedBagsAndMultipleNativeIndexPositionsFollowDiskEdits() {
        val issueOwner = "IssueBase"
        val child = "IssueChild"
        val sibling = "IssueOther"
        val targetType = "ProjectBase"
        val leaf = "ProjectLeaf"
        val observed = DeclarationPropertyId(issueOwner, "watchers")
        val inverse = DeclarationPropertyId(targetType, "watchedIssues")
        val pick = DeclarationPropertyId(issueOwner, "project")
        val capture = candidateCapture(listOf(
            TypeDeclaration(issueOwner, true, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(observed, "observed", "observed", targetType, inverse, "subscribed", _0_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL),
                EndpointDeclaration(pick, "picked", "picked", targetType, null, null, _0_1,
                    DirectedAssociationEnd, CLEAR, FAIL, NATURAL),
            )),
            TypeDeclaration(child, false, listOf(issueOwner), NATURAL, endpoints = listOf(
                EndpointDeclaration(DeclarationPropertyId(child, "project"), "child_pick", "child_pick", targetType,
                    null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL),
            )),
            TypeDeclaration(sibling, false, listOf(issueOwner), NATURAL),
            TypeDeclaration(targetType, true, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(inverse, "subscribed", "subscribed", issueOwner, observed, "observed", _0_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL),
            )),
            TypeDeclaration(leaf, false, listOf(targetType), NATURAL),
        ))
        val competing = capture.copy(
            declarations = ModelDeclarations(capture.declarations.types.mapValues { (name, type) ->
                if (name != issueOwner) type else type.copy(endpoints = type.endpoints + listOf(
                    EndpointDeclaration(DeclarationPropertyId(issueOwner, "conflict"), "OBSERVED", "OBSERVED", targetType,
                        null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL),
                ))
            }),
            links = capture.links + (LinkSlotId(issueOwner, "conflict") to LinkProvenance(NATURAL, emptyList(), issueOwner)),
        )
        assertFailsWith<IllegalArgumentException> { RelationshipPlan.create(competing) }
        val composite = legacyIndexName(child, listOf("scope", "out_IssueBase__observed_link by value",
            "out_IssueBase__picked_link by value"), false)
        val unique = legacyIndexName(child, listOf("out_IssueBase__picked_link by value"), true)
        val groups = RelationshipPlan.create(capture)
        val observedLink = bidirectional(
            zeroOrMany(issueOwner, "observed"), zeroOrMany(targetType, "subscribed"))
        val pickedLink = directed(optionalOne(issueOwner, "picked"), targetType)
        val childPickLink = directed(optionalOne(child, "child_pick"), targetType)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            val issueBase = schema.createAbstractClass(issueOwner, schema.getClass("V"))
            issueBase.createProperty("scope", INTEGER)
            schema.createVertexClass(child).addSuperClass(issueBase)
            schema.createVertexClass(sibling).addSuperClass(issueBase)
            val projectBase = schema.createAbstractClass(targetType, schema.getClass("V"))
            schema.createVertexClass(leaf).addSuperClass(projectBase)
            groups.prepareNewStore(this)
            for (label in groups.footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            init.commit()

            schema.getClass(child).createIndex(composite, INDEX_TYPE.NOTUNIQUE,
                "scope", "out_IssueBase__observed_link by value", "out_IssueBase__picked_link by value")
            schema.getClass(child).createIndex(unique, INDEX_TYPE.UNIQUE, "out_IssueBase__picked_link by value")
            val tx = begin()
            val source = newVertex(child) as VertexEntityImpl
            val other = newVertex(sibling) as VertexEntityImpl
            val old = newVertex(leaf) as VertexEntityImpl
            val destination = newVertex(leaf) as VertexEntityImpl
            source.setProperty("scope", 7)
            source.addEdge(old, "IssueBase__observed_link")
            old.addEdge(source, "ProjectBase__subscribed_link")
            other.addEdge(old, "IssueBase__observed_link")
            old.addEdge(other, "ProjectBase__subscribed_link")
            source.addEdge(old, "IssueBase__picked_link")
            tx.commit()
            listOf(source, other, old, destination).map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.lookup(name: String, key: Any) =
            assertNotNull(sharedContext.indexManager.getIndex(this, name)).getRids(this, key).use { rids ->
                rids.map { it.key() }.toList()
            }
        fun DatabaseSessionEmbedded.compositeKey(observedId: Int, pickedId: Int) =
            CompositeKey(7, load(ids[observedId]).identity, load(ids[pickedId]).identity)

        open(params) {
            val scope = read {
                assertContains(assertFailsWith<IllegalStateException> {
                    groups.acquireOriginal(this, admittedIndexes = setOf(unique))
                }.message.orEmpty(), composite)
                assertEquals(listOf(ids[0]), lookup(composite, compositeKey(2, 2)))
                groups.acquireOriginal(this, admittedIndexes = setOf(composite, unique))
            }
            val tx = begin()
            val (source, other, old, destination) = ids.map { load(it) }
            val operations = scope.open(this)
            assertFailsWith<IllegalArgumentException> { operations.linkedRows(observedLink.forward, old) }
            assertFailsWith<IllegalArgumentException> {
                operations.linkedRows(bidirectional(
                    zeroOrMany(child, "observed"), zeroOrMany(targetType, "subscribed")).forward, source)
            }
            assertEquals(listOf(old), operations.linkedRows(observedLink.forward, other))
            assertFailsWith<IllegalArgumentException> { operations.setLink(pickedLink, source, other) }
            source.setProperty("OBSERVED_targetEntityId", "application value")
            assertEquals(listOf(old), operations.linkedRows(observedLink.forward, source))
            assertEquals(setOf(source, other), operations.linkedRows(observedLink.reverse, old).toSet())
            operations.addLink(observedLink.forward, source, destination)
            operations.removeLink(observedLink.reverse, old, source)
            operations.setLink(pickedLink, source, destination)
            operations.setLink(childPickLink, source, old)
            assertSame(old, operations.linkedRow(childPickLink, source))
            assertEquals(listOf(destination), operations.linkedRows(observedLink.forward, source))
            assertEquals(listOf(other), operations.linkedRows(observedLink.reverse, old))
            assertEquals(listOf(source), operations.linkedRows(observedLink.reverse, destination))
            assertSame(destination, operations.linkedRow(pickedLink, source))
            operations.finish()
            tx.commit()
        }
        open(params) {
            read {
                assertFalse(groups.acquireOriginal(this, admittedIndexes = setOf(composite, unique)).hasAbsent)
                assertTrue(lookup(composite, compositeKey(2, 2)).isEmpty())
                assertEquals(listOf(ids[0]), lookup(composite, compositeKey(3, 3)))
                assertTrue(lookup(unique, load(ids[2]).identity).isEmpty())
                assertEquals(listOf(ids[0]), lookup(unique, load(ids[3]).identity))
                val (source, other, old, destination) = ids.map { load(it) }
                assertEquals("application value", source.getProperty<String>("OBSERVED_targetEntityId"))
                assertEquals(other.identity, old.bag("out_ProjectBase__subscribed_link")!!.iterator().asSequence().single().secondaryRid())
                assertEquals(old.identity, source.bag("out_IssueChild__child_pick_link")!!.iterator().asSequence().single().secondaryRid())
                val forward = source.bag("out_IssueBase__observed_link")!!.iterator().asSequence().single()
                val back = destination.bag("in_IssueBase__observed_link")!!.iterator().asSequence().single()
                assertEquals(forward.primaryRid(), back.primaryRid())
                assertEquals(destination.identity, forward.secondaryRid())
                assertEquals(source.identity, back.secondaryRid())
            }
        }
    }

    @Test
    fun whollyAbsentReciprocalGroupCreatesBothExtentsAtomicallyOnDisk() {
        val peers = DeclarationPropertyId("Issue", "peers")
        val issues = DeclarationPropertyId("Project", "issues")
        val capture = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(peers, "peers", null, "Project", issues, null, _1_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL),
            )),
            TypeDeclaration("Project", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(issues, "issues", null, "Issue", peers, null, _0_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL),
            )),
        ))
        val groups = RelationshipPlan.create(capture)
        val links = bidirectional(oneOrMany("Issue", "peers"), zeroOrMany("Project", "issues"))
        val params = params()
        val ids = open(params, create = true) {
            val graph = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            graph.commit()
            val seed = begin()
            val rows = listOf(newVertex("Issue"), newVertex("Project"), newVertex("Project"))
            seed.commit()
            rows.map { it.identity.key() }
        }
        fun attempt(commit: Boolean) = open(params) {
            val scope = read { groups.acquireOriginal(this).also { assertTrue(it.hasAbsent) } }
            val tx = begin()
            val (issue, former, project) = ids.map { load(it) }
            val operations = scope.open(this)
            assertEquals(emptyList(), operations.linkedRows(links.reverse, project))
            assertNull(schema.getClass("Project__issues_link"))
            assertNull(schema.getClass("Issue__peers_link"))
            operations.addLink(links.forward, issue, former)
            assertFailsWith<IllegalArgumentException> { operations.removeLink(links.forward, issue, former) }
            operations.addLink(links.reverse, project, issue)
            operations.removeLink(links.forward, issue, former)
            assertEquals(listOf(project), operations.linkedRows(links.forward, issue))
            assertEquals(listOf(issue), operations.linkedRows(links.reverse, project))
            operations.finish()
            if (commit) tx.commit() else tx.rollback()
        }
        attempt(commit = false)
        open(params) {
            read {
                assertTrue(groups.acquireOriginal(this).hasAbsent)
                assertNull(load(ids[0]).bag("out_Issue__peers_link"))
                assertNull(load(ids[1]).bag("out_Project__issues_link"))
            }
        }
        attempt(commit = true)
        open(params) {
            read {
                assertFalse(groups.acquireOriginal(this).hasAbsent)
                val issue = load(ids[0])
                val project = load(ids[2])
                assertTrue(load(ids[1]).bag("out_Project__issues_link")?.iterator()?.hasNext() != true)
                for ((label, from, to) in listOf(Triple("Issue__peers_link", issue, project),
                    Triple("Project__issues_link", project, issue))) {
                    val forward = from.bag("out_$label")!!.iterator().asSequence().single()
                    val reverse = to.bag("in_$label")!!.iterator().asSequence().single()
                    assertEquals(to.identity, forward.secondaryRid())
                    assertEquals(from.identity, reverse.secondaryRid())
                    assertEquals(forward.primaryRid(), reverse.primaryRid())
                }
            }
        }
    }

    @Test
    fun operationLocalFirstSetCreatesAndPopulatesOnlyItsOwnedDiskLayout() = withPreparationHierarchy {
        XdModel.registerNodes(BackfillIssue, Project)
        val selected = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        val projectLink = directed(optionalOne("Issue", "project"), "Project")
        val wrongAlias = directed(optionalOne("Issue", "Project"), "Project")
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            init.commit()
            val seed = begin()
            val rows = List(5) { index ->
                (newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            seed.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.assertLayoutAbsent() {
            assertNull(schema.getClass("Issue__project_link"))
            assertNull(schema.getClass("Issue").getProperty("out_Issue__project_link"))
            assertNull(schema.getClass("Project").getProperty("in_Issue__project_link"))
        }

        open(params) {
            val original = read { selected.acquireOriginal(this).also { assertTrue(it.hasAbsent) } }
            val tx = begin()
            val operations = original.open(this)
            assertNull(operations.linkedRow(projectLink, load(ids[0])))
            assertFailsWith<IllegalArgumentException> { operations.setLink(projectLink, load(ids[0]), null) }
            assertFailsWith<IllegalArgumentException> {
                operations.setLink(wrongAlias, load(ids[0]), load(ids[3]))
            }
            assertFailsWith<IllegalArgumentException> {
                operations.setLink(projectLink, load(ids[0]), load(ids[1]))
            }
            assertLayoutAbsent()
            tx.rollback()
        }

        fun attempt(commit: Boolean) = open(params) {
            val original = read {
                assertLayoutAbsent()
                selected.acquireOriginal(this).also { assertTrue(it.hasAbsent) }
            }
            val tx = begin()
            if (commit) load(ids[0]).setProperty("ordinary", "prior scalar edit")
            val operations = original.open(this)
            val first = load(ids[0])
            val second = load(ids[1])
            val project = load(ids[3])
            assertNull(operations.linkedRow(projectLink, first))
            operations.setLink(projectLink, first, project)
            operations.setLink(projectLink, second, project)
            assertFailsWith<IllegalArgumentException> { operations.setLink(projectLink, first, null) }
            assertSame(tx, activeTransaction)
            assertSame(project, operations.linkedRow(projectLink, first))
            assertSame(project, operations.linkedRow(projectLink, second))
            assertNull(operations.linkedRow(projectLink, load(ids[2])))
            operations.finish()
            if (commit) tx.commit() else tx.rollback()
        }
        attempt(commit = false)
        open(params) {
            read {
                assertLayoutAbsent()
                assertTrue(selected.acquireOriginal(this).hasAbsent)
                assertNull(load(ids[0]).getProperty<String>("ordinary"))
            }
        }
        attempt(commit = true)
        open(params) {
            read {
                assertFalse(selected.acquireOriginal(this).hasAbsent)
                val members = snapshotDirected(ids, "Issue__project_link")
                assertEquals(setOf(ids[3]), members[0].keys)
                assertEquals(setOf(ids[3]), members[1].keys)
                assertTrue(members[2].isEmpty())
                assertEquals("prior scalar edit", load(ids[0]).getProperty<String>("ordinary"))
            }
        }
    }

    @Test
    fun installedLocalUsesOnlyRequestedLinksAcrossRowsAndVersionsOnDisk() {
        val names = listOf("primaryProject", "backupProject", "unusedProject", "formerProject")
        val links = names.associateWith { directed(optionalOne("Issue", it), "Project") }
        val wrongTarget = directed(optionalOne("Issue", "primaryProject"), "Issue")
        val missingAlias = directed(optionalOne("Issue", "PrimaryProject"), "Project")
        fun capture(count: Int) = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = names.take(count).map { name ->
                EndpointDeclaration(DeclarationPropertyId("Issue", name), name, null,
                    "Project", null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
            }),
            TypeDeclaration("Project", false, emptyList(), NATURAL),
        ))
        val original = RelationshipPlan.create(capture(4))
        val current = capture(3)
        val modeled = RelationshipPlan.create(current)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            original.prepareNewStore(this)
            for (label in original.footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            init.commit()

            val tx = begin()
            val rows = listOf("Issue", "Issue", "Project", "Project", "Project").map { newVertex(it) as VertexEntityImpl }
            for (name in names) rows[0].addEdge(rows[2], "Issue__${name}_link")
            rows[1].addEdge(rows[3], "Issue__backupProject_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.members(name: String): List<Map<Physical, Physical>> = ids.mapIndexed { index, id ->
            val field = "${if (index < 2) "out" else "in"}_Issue__${name}_link"
            load(id).bag(field)?.iterator()?.asSequence()?.associate { it.secondaryRid().key() to it.primaryRid().key() }.orEmpty()
        }

        val baseline = open(params) { read { names.associateWith { members(it) } } }
        fun attempt(commit: Boolean) = open(params) {
            val scope = read { modeled.acquireOriginal(this).also { assertFalse(it.hasAbsent) } }
            val tx = begin()
            val op = scope.open(this)
            val first = load(ids[0])
            val second = load(ids[1])
            val initial = load(ids[2])
            val intermediate = load(ids[3])
            val destination = load(ids[4])
            first.setProperty("scalarMarker", "edited before the first local lookup")
            fun linked(name: String, row: VertexEntityImpl) = op.linkedRow(links.getValue(name), row)
            fun set(name: String, row: VertexEntityImpl, target: VertexEntityImpl) =
                op.setLink(links.getValue(name), row, target)

            assertSame(initial, linked("formerProject", first))
            assertNull(linked("primaryProject", second))
            assertFailsWith<IllegalArgumentException> { op.setLink(wrongTarget, first, second) }
            assertFailsWith<IllegalArgumentException> { op.setLink(missingAlias, first, intermediate) }
            assertEquals(baseline.getValue("primaryProject"), members("primaryProject"))
            set("primaryProject", first, intermediate)
            set("primaryProject", second, intermediate)
            assertSame(intermediate, linked("primaryProject", second))
            set("primaryProject", first, destination)
            set("primaryProject", first, destination) // Exact no-op, not another native edit.
            set("formerProject", first, destination)
            set("backupProject", second, initial)
            assertSame(destination, linked("formerProject", first))
            assertSame(destination, linked("primaryProject", first))
            assertSame(initial, linked("backupProject", second))
            assertSame(initial, linked("unusedProject", first))
            op.finish()
            assertSame(tx, activeTransaction)
            if (commit) tx.commit() else tx.rollback()
        }
        attempt(commit = false)
        open(params) {
            read {
                assertEquals(baseline, names.associateWith { members(it) })
                assertNull(load(ids[0]).getProperty<String>("scalarMarker"))
            }
        }
        attempt(commit = true)
        open(params) {
            val noCurrent = read {
                fun requireMembers(name: String, first: Int, second: Int?) {
                    val actual = members(name)
                    val pairs = listOfNotNull(0 to first, second?.let { 1 to it })
                    assertEquals(pairs.toMap().mapValues { ids[it.value] }, actual.take(2).mapIndexedNotNull { i, peers ->
                        peers.keys.singleOrNull()?.let { i to it }
                    }.toMap(), name)
                    for (project in 2..4) {
                        val sources = pairs.filter { (_, target) -> project == target }.map { (issue, _) ->
                            ids[issue] to actual[issue].getValue(ids[project])
                        }.toMap()
                        assertEquals(sources, actual[project], name)
                    }
                }
                requireMembers("primaryProject", 4, 3)
                requireMembers("backupProject", 2, 2)
                requireMembers("formerProject", 4, null)
                assertEquals(baseline.getValue("unusedProject"), members("unusedProject"))
                assertEquals("edited before the first local lookup", load(ids[0]).getProperty<String>("scalarMarker"))
                RelationshipPlan.create(capture(0)).acquireOriginal(this)
            }
            val tx = begin()
            val op = noCurrent.open(this)
            assertSame(load(ids[4]), op.linkedRow(links.getValue("formerProject"), load(ids[0])))
            op.setLink(links.getValue("formerProject"), load(ids[0]), load(ids[3]))
            op.finish()
            tx.rollback()
        }
    }

    @Test
    fun localWriterMixesInstalledDirectedAndReciprocalEditsWithNewLayoutsOnDisk() {
        val issue = "Issue"
        val targetType = "Target"
        val watched = DeclarationPropertyId(issue, "subscribers")
        val subscriptions = DeclarationPropertyId(targetType, "subscriptions")
        fun capture(upgrade: Boolean): CompleteDeclarationCapture {
            val singles = if (upgrade) listOf("reviewer", "project", "alternate") else listOf("reviewer")
            return candidateCapture(listOf(
                TypeDeclaration(issue, false, emptyList(), NATURAL, endpoints =
                    singles.map { name ->
                        EndpointDeclaration(DeclarationPropertyId(issue, name), name, null, targetType, null, null,
                            _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
                    } + listOf(
                        EndpointDeclaration(DeclarationPropertyId(issue, "watchers"), "watchers", null, targetType,
                            null, null, _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL),
                        EndpointDeclaration(watched, "subscribers", null, targetType, subscriptions, null,
                            _0_n, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL),
                    )),
                TypeDeclaration(targetType, false, emptyList(), NATURAL, endpoints = listOf(
                    EndpointDeclaration(subscriptions, "subscriptions", null, issue, watched, null,
                        _0_n, UndirectedAssociationEnd, CLEAR, FAIL, NATURAL),
                )),
            ))
        }

        val before = RelationshipPlan.create(capture(upgrade = false))
        val desired = RelationshipPlan.create(capture(upgrade = true))
        val singles = listOf("reviewer", "project", "alternate")
            .associateWith { directed(optionalOne(issue, it), targetType) }
        val watchersLink = directed(zeroOrMany(issue, "watchers"), targetType)
        val subscribersLink = bidirectional(
            zeroOrMany(issue, "subscribers"), zeroOrMany(targetType, "subscriptions"))
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass(issue)
            schema.createVertexClass(targetType)
            before.prepareNewStore(this)
            for (label in before.footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            init.commit()

            val tx = begin()
            val source = newVertex(issue) as VertexEntityImpl
            val old = newVertex(targetType) as VertexEntityImpl
            val destination = newVertex(targetType) as VertexEntityImpl
            for (name in listOf("reviewer", "watchers", "subscribers")) source.addEdge(old, "Issue__${name}_link")
            old.addEdge(source, "Target__subscriptions_link")
            tx.commit()
            listOf(source, old, destination).map { it.identity.key() }
        }

        fun attempt(commit: Boolean, createFirst: Boolean) = open(params) {
            val scope = read { desired.acquireOriginal(this) }
            assertTrue(scope.hasAbsent)
            assertEquals(before.footprint, scope.installedFootprint)
            val tx = begin()
            val op = scope.open(this)
            val (source, old, destination) = ids.map { load(it) }
            fun set(name: String, target: VertexEntityImpl) = op.setLink(singles.getValue(name), source, target)
            fun row(name: String) = op.linkedRow(singles.getValue(name), source)
            fun rows(link: MigrationLink<MigrationLink.Kind.Many>) = op.linkedRows(link, source).toSet()
            fun createNew() {
                set("project", old)
                set("alternate", destination)
                set("project", destination)
            }

            assertNull(row("project"))
            assertNull(schema.getClass("Issue__project_link"))
            assertFailsWith<IllegalArgumentException> {
                op.linkedRow(directed(optionalOne(issue, "watchers"), targetType), source)
            }
            assertFailsWith<IllegalArgumentException> {
                op.addLink(directed(zeroOrMany(issue, "project"), targetType), source, old)
            }
            if (createFirst) createNew()
            set("reviewer", destination)
            assertEquals(setOf(old), rows(watchersLink))
            op.addLink(watchersLink, source, destination)
            if (!createFirst) createNew()
            op.removeLink(watchersLink, source, old)
            op.removeLink(watchersLink, source, destination)
            op.addLink(watchersLink, source, destination)

            // Exercise writing through the inverse after creating the new directed layout.
            assertEquals(listOf(source), op.linkedRows(subscribersLink.reverse, old))
            op.removeLink(subscribersLink.reverse, old, source)
            op.addLink(subscribersLink.forward, source, destination)
            assertEquals(emptyList(), op.linkedRows(subscribersLink.reverse, old))
            assertEquals(listOf(source), op.linkedRows(subscribersLink.reverse, destination))
            assertSame(destination, row("reviewer"))
            assertSame(destination, row("project"))
            assertSame(destination, row("alternate"))
            assertEquals(setOf(destination), rows(watchersLink))
            assertEquals(setOf(destination), rows(subscribersLink.forward))
            op.finish()
            assertSame(tx, activeTransaction)
            if (commit) tx.commit() else tx.rollback()
        }

        attempt(commit = false, createFirst = true)
        open(params) {
            read {
                val (source, old, destination) = ids.map { load(it) }
                assertEquals(before.footprint, desired.acquireOriginal(this).installedFootprint)
                for (name in listOf("reviewer", "watchers", "subscribers")) {
                    assertEquals(old.identity, source.bag("out_Issue__${name}_link")!!.iterator().next().secondaryRid())
                    assertNull(destination.bag("in_Issue__${name}_link"))
                }
                assertEquals(source.identity, old.bag("out_Target__subscriptions_link")!!.iterator().next().secondaryRid())
                assertNull(source.bag("out_Issue__project_link"))
            }
        }
        attempt(commit = true, createFirst = false)
        open(params) {
            read {
                val (source, old, destination) = ids.map { load(it) }
                val installed = desired.acquireOriginal(this)
                assertFalse(installed.hasAbsent)
                assertEquals(desired.footprint, installed.installedFootprint)
                for (name in listOf("reviewer", "watchers", "subscribers", "project", "alternate", "subscriptions")) {
                    val (from, to) = if (name == "subscriptions") destination to source else source to destination
                    val label = "${if (name == "subscriptions") "Target" else "Issue"}__${name}_link"
                    val forward = from.bag("out_$label")!!.iterator().asSequence().single()
                    val reverse = to.bag("in_$label")!!.iterator().asSequence().single()
                    assertEquals(to.identity, forward.secondaryRid(), name)
                    assertEquals(from.identity, reverse.secondaryRid(), name)
                    assertEquals(forward.primaryRid(), reverse.primaryRid(), name)
                    assertTrue(old.bag("${if (name == "subscriptions") "out" else "in"}_$label")
                        ?.iterator()?.hasNext() != true, name)
                }
            }
        }
    }

    @Test
    fun untypedInstalledEndpointIsRefusedInOriginalCommittedRead() {
        val params = params()
        open(params, create = true) {
            val tx = begin()
            val issue = schema.createVertexClass("Issue")
            val project = schema.createVertexClass("Project")
            val edge = schema.createClass(forward, schema.getClass("E"))
            edge.createProperty("out", LINK, issue)
            edge.createProperty("in", LINK) // Owner, label, bag fields and bounds match, but target identity is unproved.
            issue.createProperty("out_$forward", LINKBAG, edge).setMin("0").setMax("1")
            project.createProperty("in_$forward", LINKBAG, edge)
            val reverse = schema.createClass(back, schema.getClass("E"))
            reverse.createProperty("out", LINK, project)
            reverse.createProperty("in", LINK, issue)
            project.createProperty("out_$back", LINKBAG, reverse).setMin("0")
            issue.createProperty("in_$back", LINKBAG, reverse)
            tx.commit()
        }
        open(params) {
            read {
                val failure = assertFailsWith<IllegalStateException> { RelationshipPlan.create(capture).acquireOriginal(this) }
                assertContains(failure.message.orEmpty(), "$forward.in")
                assertEquals(0, activeTransaction.recordOperationsCount)
                assertNull(schema.getClass(forward).getProperty("in").linkedClass)
            }
        }
    }

    private fun assertPreserved(ids: List<Physical>, before: List<Bags>, after: List<Bags>) {
        for (index in 1..3) assertEquals(before[index], after[index])
        val moved = ids.first()
        assertEquals(Bags(before[4].outgoing - moved, before[4].incoming - moved), after[4])
        assertEquals(before[5], Bags(after[5].outgoing - moved, after[5].incoming - moved))
        assertEquals(after[0].outgoing.getValue(ids[5]), after[5].incoming.getValue(moved))
        assertEquals(after[0].incoming.getValue(ids[5]), after[5].outgoing.getValue(moved))
        assertNotEquals(before[0].outgoing.getValue(ids[4]), after[0].outgoing.getValue(ids[5]))
        assertNotEquals(before[0].incoming.getValue(ids[4]), after[0].incoming.getValue(ids[5]))
    }

    private data class Physical(val collection: Int, val position: Long)
    private data class Bags(val outgoing: Map<Physical, Physical>, val incoming: Map<Physical, Physical>)

    private fun DatabaseSessionEmbedded.snapshot(
        ids: List<Physical>, outLabel: String, inLabel: String, issueCount: Int = 4,
    ): List<Bags> =
        ids.mapIndexed { index, id ->
            val vertex = load(id)
            fun members(field: String) = vertex.bag(field)?.iterator()?.asSequence()?.associate {
                it.secondaryRid().key() to it.primaryRid().key()
            }.orEmpty()
            if (index < issueCount) Bags(members("out_$outLabel"), members("in_$inLabel"))
            else Bags(members("out_$inLabel"), members("in_$outLabel"))
        }

    private fun DatabaseSessionEmbedded.snapshotDirected(ids: List<Physical>, edgeLabel: String): List<Map<Physical, Physical>> =
        ids.mapIndexed { index, id ->
            val owner = load(id)
            assertEquals(index, owner.getProperty<Int>("marker"))
            val outgoing = index < 3
            val field = if (outgoing) "out_$edgeLabel" else "in_$edgeLabel"
            owner.bag(field)?.iterator()?.asSequence()?.associate { pair ->
                val edge = activeTransaction.loadEdge(pair.primaryRid()) as EntityImpl
                fun endpoint(name: String) = (edge.rawEntries.single { it.key == name }.value.value as RID).key()
                val (source, target) = if (outgoing) id to pair.secondaryRid().key() else pair.secondaryRid().key() to id
                assertEquals(source, endpoint("out"))
                assertEquals(target, endpoint("in"))
                pair.secondaryRid().key() to pair.primaryRid().key()
            }.orEmpty()
        }

    private fun DatabaseSessionEmbedded.load(id: Physical) =
        activeTransaction.loadVertex(RecordId(id.collection, id.position)) as VertexEntityImpl

    private fun RID.key() = Physical(collectionId, collectionPosition)

    private inline fun <T> DatabaseSessionEmbedded.read(writable: Boolean = false, block: () -> T): T {
        if (writable) begin() else beginReadOnly()
        try {
            return block()
        } finally {
            activeTransaction.rollback()
        }
    }

    private fun params() = YTDBDatabaseParams.builder().withDatabasePath(disk.newFolder().path)
        .withDatabaseName("move").withDatabaseType(DISK).withAppUser("admin", "password").withCallFsync(true).build()

    private fun <T> open(
        params: YTDBDatabaseParams, create: Boolean = false, action: DatabaseSessionEmbedded.() -> T,
    ): T = (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        if (create) manager.create("move", DISK, params.youTrackDBConfig, "admin", "password", "admin")
        manager.open("move", "admin", "password").use(action)
    }
}
