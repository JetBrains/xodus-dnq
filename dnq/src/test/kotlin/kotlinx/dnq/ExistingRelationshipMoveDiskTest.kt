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
import kotlinx.dnq.migration.historicalDisk
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.LinkProvenance
import kotlinx.dnq.util.LinkSlotId
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipLabelLayout
import kotlinx.dnq.util.RelationshipLabelLayout.DNQ_RUNTIME
import kotlinx.dnq.util.RelationshipLabelLayout.HISTORICAL_QUALIFIED
import kotlinx.dnq.util.RelationshipFootprint
import kotlinx.dnq.util.bag
import kotlinx.dnq.util.captureMigrationDeclarations
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class ExistingRelationshipMoveDiskTest {
    @Rule @JvmField val disk = historicalDisk()

    private val project = DeclarationPropertyId("Issue", "projectRef")
    private val issues = DeclarationPropertyId("Project", "issueList")
    private fun capture(projectName: String = "project", issuesName: String = "issues", extraType: String? = null) =
        candidateCapture(buildList {
            add(TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(project, projectName, projectName, "Project", issues, issuesName, _0_1,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))))
            add(TypeDeclaration("Project", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(issues, issuesName, issuesName, "Issue", project, projectName, _0_n,
                    UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))))
            if (extraType != null) add(TypeDeclaration(extraType, false, emptyList(), NATURAL))
        })
    private val capture = capture()
    private val selection = assertNotNull(ExistingRelationshipMove.select(capture))
    private val forward = "Issue__project_link"
    private val back = "Project__issues_link"

    @Test
    fun runtimeSelectionRejectsCaseSanitizerAndEntityClassCollisions() {
        val collisions = listOf(capture("owner", "OWNER"), capture("owner/group", "owner_group"),
            capture(extraType = "PROJECT_LINK"))
        for (declared in collisions) {
            assertFailsWith<IllegalArgumentException> { ExistingRelationshipMove.select(declared, DNQ_RUNTIME) }
        }
    }

    @Test
    fun moveReadsOwnWritesAndPreservesBothRolesOnAbortAndReopen() {
        val outLabel = "project_link"
        val inLabel = "issues_link"
        val selected = ExistingRelationshipMove.selectOperationLocalGroups(capture)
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
            val otherLayout = assertNotNull(ExistingRelationshipMove.select(capture, HISTORICAL_QUALIFIED))
            val (scope, original) = read {
                assertFailsWith<IllegalStateException> { otherLayout.acquireOriginal(this) }
                selected.acquireOriginal(this) to snapshot()
            }
            for (commit in listOf(false, true)) {
                val tx = begin()
                val (issue, oldMember, newMember, _, oldProject) = ids.map { load(it) }
                val newProject = load(ids[5])
                val operations = scope.open(this)
                assertSame(oldProject, operations.linkedRow("Issue", "project", "Project", issue))
                operations.setLink("Issue", "project", "Project", issue, oldProject)
                assertEquals(original, snapshot())

                operations.setLink("Issue", "project", "Project", issue, newProject)
                assertSame(tx, activeTransaction)
                assertSame(newProject, operations.linkedRow("Issue", "project", "Project", issue))
                assertEquals(listOf(oldMember), operations.linkedRows("Project", "issues", "Issue", oldProject))
                assertEquals(setOf(newMember, issue), operations.linkedRows("Project", "issues", "Issue", newProject).toSet())
                assertPreserved(ids, original, snapshot())
                assertNull(operations.finish())
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(original, snapshot()) }
                }
            }
            original
        }
        open(params) {
            read {
                val committed = snapshot()
                assertPreserved(ids, before, committed)
                val installed = assertNotNull(selected.acquireOriginal(this).receiptBinding)
                val receipt = oldEditReceipt("1", installed, listOf(ids[0], ids[4], ids[5]),
                    listOf(committed[0], committed[4], committed[5]), listOf(ids[5], null, ids[0]))
                installed.verifyPersistedOutcome(this, receipt)
            }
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
        val property = DeclarationPropertyId("Issue", name)
        fun capture(bounds: AssociationEndCardinality) = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(property, name, null, targetType, null, null, bounds,
                    DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration(targetType, false, emptyList(), NATURAL),
        ))
        val declared = capture(cardinality)
        val modeled = if (useHistoricalIntent) {
            assertFailsWith<IllegalArgumentException> {
                ExistingRelationshipMove.selectHistoricalDirected(declared, "Issue", name.uppercase(), targetType)
            }
            ExistingRelationshipMove.selectHistoricalDirected(declared, "Issue", name, targetType).also {
                assertFalse(it.historicalOnly)
            }
        } else assertNotNull(ExistingRelationshipMove.select(declared, DNQ_RUNTIME))
        val retained = if (useHistoricalIntent) {
            ExistingRelationshipMove.selectHistoricalDirected(captureWithoutReviewer(), "Issue", name, targetType).also {
                assertTrue(it.historicalOnly)
            }
        } else modeled
        val historical = assertNotNull(ExistingRelationshipMove.select(declared))
        val mismatched = assertNotNull(ExistingRelationshipMove.select(capture(if (required) _0_1 else _1), DNQ_RUNTIME))
        val edgeLabel = "${name}_link"
        assertEquals(setOf(edgeLabel), retained.edgeLabels)
        assertEquals(setOf("Issue__${name}_link"), historical.edgeLabels)
        assertEquals(mapOf("Issue" to setOf("out_$edgeLabel"), targetType to setOf("in_$edgeLabel")), retained.vertexFields)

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
            schema.createVertexClass("Issue")
            schema.createVertexClass(targetType)
            modeled.prepareNewStore(this)
            init.commit()

            if (useHistoricalIntent) {
                read {
                    assertContains(assertFailsWith<IllegalStateException> { retained.acquireOriginalOrAbsent(this) }
                        .message.orEmpty(), "Missing stock historical relationship index")
                }
            }
            val backing = begin()
            schema.getClass(edgeLabel).createIndex("${edgeLabel}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            backing.commit()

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
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.snapshotDirected() = snapshotDirected(ids, edgeLabel)
        val groups = ExistingRelationshipMove.selectOperationLocalGroups(if (useHistoricalIntent) captureWithoutReviewer() else declared)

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
            val (scope, before) = read {
                assertFailsWith<IllegalStateException> { historical.acquireOriginal(this) }
                assertContains(assertFailsWith<IllegalStateException> { mismatched.acquireOriginal(this) }
                    .message.orEmpty(), "Incompatible outgoing bounds")
                groups.acquireOriginal(this) to snapshotDirected()
            }
            fun attempt(commit: Boolean) {
                val tx = begin()
                val issue = load(ids[0])
                val oldTarget = load(ids[3])
                val newTarget = load(ids[4])
                val operations = scope.open(this)
                assertSame(oldTarget, operations.linkedRow("Issue", name, targetType, issue))
                assertFailsWith<IllegalArgumentException> { operations.linkedRow("Issue", name, targetType, oldTarget) }
                assertFailsWith<IllegalArgumentException> { operations.linkedRows("Issue", name, targetType, issue) }
                if (required) assertFailsWith<IllegalArgumentException> { operations.setLink("Issue", name, targetType, issue, null) }
                assertEquals(0, tx.recordOperationsCount)

                operations.setLink("Issue", name, targetType, issue, newTarget)
                assertSame(tx, activeTransaction)
                assertBounds()
                assertSame(newTarget, operations.linkedRow("Issue", name, targetType, issue))
                assertMoved(before, snapshotDirected())
                assertNull(operations.finish())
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
                val installed = retained.acquireOriginal(this)
                assertBounds()
                val committed = snapshotDirected()
                assertMoved(original, committed)
                val kind = if (required) "1-directed-required" else "1-directed"
                val witness = oldEditReceipt(kind, installed, listOf(ids[0], ids[3], ids[4]),
                    listOf(Bags(committed[0], emptyMap()), Bags(emptyMap(), committed[3]), Bags(emptyMap(), committed[4])),
                    listOf(ids[4], null, ids[0]))
                installed.verifyPersistedOutcome(this, witness)
                if (useHistoricalIntent) modeled.acquireOriginal(this).verifyPersistedOutcome(this, witness)
                val wrongKind = if (required) "1-directed" else "1-directed-required"
                assertFailsWith<IllegalArgumentException> {
                    installed.verifyPersistedOutcome(this, "$wrongKind:${witness.substringAfter(':')}")
                }
            }
            if (useHistoricalIntent) {
                schema.getClass(edgeLabel).createIndex("competingReviewerOut", INDEX_TYPE.NOTUNIQUE, "out")
                read {
                    assertContains(assertFailsWith<IllegalStateException> { retained.acquireOriginalOrAbsent(this) }
                        .message.orEmpty(), "Unexpected historical relationship index")
                }
            }
        }
    }

    private fun captureWithoutReviewer() = candidateCapture(listOf(
        TypeDeclaration("Issue", false, emptyList(), NATURAL),
        TypeDeclaration("Reviewer", false, emptyList(), NATURAL),
    ))

    @Test
    fun absentHistoricalReviewerGrantsNoAccessAndRefusesAPartialFootprint() {
        val retained = ExistingRelationshipMove.selectHistoricalDirected(captureWithoutReviewer(), "Issue", "reviewer", "Reviewer")
        val params = params()
        open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Reviewer")
            assertFailsWith<IllegalStateException> { retained.prepareNewStore(this) }
            init.commit()
        }
        open(params) {
            read {
                assertNull(retained.acquireOriginalOrAbsent(this))
                assertFailsWith<IllegalStateException> { retained.acquireOriginal(this) }
                assertNull(schema.getClass("reviewer_link"))
            }
            val partial = begin()
            schema.getClass("Reviewer").createProperty("in_reviewer_link", LINKBAG)
            partial.commit()
        }
        open(params) {
            read {
                assertContains(assertFailsWith<IllegalStateException> { retained.acquireOriginalOrAbsent(this) }
                    .message.orEmpty(), "Unexpected historical field [Reviewer.in_reviewer_link]")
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
        val modeled = ExistingRelationshipMove.selectOperationLocalGroups(XdModel.captureMigrationDeclarations())
        val footprint = RelationshipFootprint(setOf("reviewer_link", "project_link"), mapOf(
            "Issue" to setOf("out_reviewer_link", "out_project_link"),
            "Reviewer" to setOf("in_reviewer_link"),
            "Project" to setOf("in_project_link"),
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
            rows[0].addEdge(rows[2], "reviewer_link")
            rows[1].addEdge(rows[3], "reviewer_link")
            rows[0].addEdge(rows[4], "project_link")
            rows[1].addEdge(rows[4], "project_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.projectMembers() = listOf(0, 1, 4).associate { index ->
            val field = if (index == 4) "in_project_link" else "out_project_link"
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
            assertSame(load(ids[2]), operations.linkedRow("Issue", "reviewer", "Reviewer", issue))
            assertFailsWith<IllegalArgumentException> {
                operations.setLink("Issue", "reviewer", "Project", issue, load(ids[4]))
            }
            assertEquals(0, tx.recordOperationsCount)
            operations.setLink("Issue", "reviewer", "Reviewer", issue, load(ids[3]))
            assertSame(load(ids[3]), operations.linkedRow("Issue", "reviewer", "Reviewer", issue))
            assertEquals(original, projectMembers())
            assertNull(operations.finish())
            tx.commit()
            original
        }
        open(params) {
            read {
                assertEquals(originalProjects, projectMembers())
                assertEquals(ids[3], load(ids[0]).bag("out_reviewer_link")!!.iterator().next().secondaryRid().key())
            }
            val malformed = begin()
            schema.getClass("Issue").getProperty("out_project_link").setMax("2")
            malformed.commit()
        }
        open(params) {
            read {
                val failure = assertFailsWith<IllegalStateException> { modeled.acquireOriginal(this) }
                assertContains(failure.message.orEmpty(), "out_project_link")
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
        val directed = ExistingRelationshipMove.selectOperationLocalGroups(declared)
        val label = "watchers_link"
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
            for (fault in listOf("duplicate", "orphan", "wrong peer")) {
                val tx = begin()
                val issue = load(ids[0])
                val source = load(ids[2])
                val target = load(ids[if (fault == "duplicate") 4 else 5])
                val member = original[2].getValue(ids[5])
                val existing = RecordId(member.collection, member.position)
                when (fault) {
                    "duplicate" -> issue.addEdge(target, label)
                    "orphan" -> assertTrue(source.bag("out_$label")!!.remove(existing))
                    "wrong peer" -> {
                        val incoming = target.bag("in_$label")!!
                        assertTrue(incoming.remove(existing))
                        incoming.add(existing, issue.identity)
                    }
                }
                val operations = scope.open(this)
                assertFailsWith<IllegalStateException> { operations.addLink("Issue", "watchers", "Watcher", issue, target) }
                tx.rollback()
            }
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
                    operations.addLink("Issue", "watchers", "Watcher", issue, load(ids[4]))
                    operations.removeLink("Issue", "watchers", "Watcher", load(ids[1]), load(ids[4]))
                    assertFailsWith<IllegalArgumentException> { operations.linkedRows("Issue", "watchers", "Watcher", target) }
                    assertEquals(before, snapshotDirected(ids, label))

                    if (added) operations.addLink("Issue", "watchers", "Watcher", issue, target)
                    else operations.removeLink("Issue", "watchers", "Watcher", issue, target)
                    assertSame(tx, activeTransaction)
                    val expected = if (added) before[0].keys + targetId else before[0].keys - targetId
                    assertEquals(expected, operations.linkedRows("Issue", "watchers", "Watcher", issue)
                        .map { it.identity.key() }.toSet())
                    assertEdited(snapshotDirected(ids, label))
                    assertNull(operations.finish())
                    if (commit) tx.commit() else {
                        tx.rollback()
                        read { assertEquals(before, snapshotDirected(ids, label)) }
                    }
                }
            }
            return open(params) {
                read {
                    val after = snapshotDirected(ids, label).also(::assertEdited)
                    val installed = assertNotNull(directed.acquireOriginal(this).receiptBinding)
                    val kind = if (added) "1-directed-add" else "1-directed-removal"
                    val wrongKind = if (added) "1-directed-removal" else "1-directed-add"
                    val receipt = oldEditReceipt(kind, installed, listOf(sourceId, targetId),
                        listOf(Bags(after[0], emptyMap()), Bags(emptyMap(), after[targetIndex])),
                        if (added) listOf(targetId, sourceId) else listOf(null, null))
                    installed.verifyPersistedOutcome(this, receipt)
                    assertFailsWith<IllegalStateException> {
                        installed.verifyPersistedOutcome(this, "$wrongKind:${receipt.substringAfter(':')}")
                    }
                    after
                }
            }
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
        val removal = ExistingRelationshipMove.selectOperationLocalGroups(declared)
        val historical = assertNotNull(ExistingRelationshipMove.select(declared))
        val forwardLabel = "watchers_link"
        val backLabel = "watchedIssues_link"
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
            val (scope, original) = read {
                assertFailsWith<IllegalStateException> { historical.acquireOriginal(this) }
                removal.acquireOriginal(this) to memberships()
            }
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
                assertEquals(setOf(watcher, otherWatcher), operations.linkedRows("Issue", "watchers", "Watcher", issue).toSet())
                assertEquals(setOf(issue, otherIssue), operations.linkedRows("Watcher", "watchedIssues", "Issue", watcher).toSet())
                assertFailsWith<IllegalArgumentException> { operations.setLink("Issue", "watchers", "Watcher", issue, otherWatcher) }
                assertEquals(original, memberships())

                if (commit) operations.removeLink("Watcher", "watchedIssues", "Issue", watcher, issue)
                else operations.removeLink("Issue", "watchers", "Watcher", issue, watcher)
                assertSame(tx, activeTransaction)
                assertEquals(listOf(otherWatcher), operations.linkedRows("Issue", "watchers", "Watcher", issue))
                assertEquals(listOf(otherIssue), operations.linkedRows("Watcher", "watchedIssues", "Issue", watcher))
                assertEquals(after, memberships())
                assertNull(operations.finish())
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(original, memberships()) }
                }
            }
            after
        }

        val rebound = ExistingRelationshipMove.selectOperationLocalGroups(candidateCapture(types.reversed()))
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
                rebound.acquireOriginal(this).also {
                    val receipt = assertNotNull(it.receiptBinding)
                    receipt.verifyPersistedOutcome(this, oldEditReceipt("1-removal", receipt, listOf(ids[0], ids[2]),
                        listOf(expected[0], expected[2]), listOf(null, null)))
                }
            }

            val fault = begin()
            val reverse = expected[2].outgoing.getValue(ids[1])
            fault.loadEdge(RecordId(reverse.collection, reverse.position)).delete()
            assertFailsWith<IllegalArgumentException> {
                scope.open(this).addLink("Issue", "watchers", "Watcher", load(ids[1]), load(ids[2]))
            }
            fault.rollback()

            for (commit in listOf(false, true)) {
                val tx = begin()
                val (issue, otherIssue, watcher, otherWatcher) = ids.map { load(it) }
                val operations = scope.open(this)
                operations.addLink("Issue", "watchers", "Watcher", otherIssue, watcher)
                assertFailsWith<IllegalArgumentException> { operations.addLink("Issue", "watchers", "Watcher", issue, otherIssue) }
                assertEquals(expected, memberships())

                if (commit) operations.addLink("Watcher", "watchedIssues", "Issue", otherWatcher, otherIssue)
                else operations.addLink("Issue", "watchers", "Watcher", otherIssue, otherWatcher)
                assertSame(tx, activeTransaction)
                assertEquals(setOf(watcher, otherWatcher), operations.linkedRows("Issue", "watchers", "Watcher", otherIssue).toSet())
                assertEquals(setOf(issue, otherIssue), operations.linkedRows("Watcher", "watchedIssues", "Issue", otherWatcher).toSet())
                val after = memberships()
                assertAdded(after)
                operations.addLink("Issue", "watchers", "Watcher", otherIssue, otherWatcher)
                assertEquals(after, memberships())
                assertNull(operations.finish())
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(expected, memberships()) }
                }
            }
        }
        open(params) {
            read {
                val installed = assertNotNull(rebound.acquireOriginal(this).receiptBinding)
                val after = memberships()
                assertAdded(after)
                installed.verifyPersistedOutcome(this, oldEditReceipt("1-reciprocal-add", installed, listOf(ids[1], ids[3]),
                    listOf(after[1], after[3]), listOf(ids[3], ids[1])))
            }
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
        val selected = ExistingRelationshipMove.selectOperationLocalGroups(candidateCapture(types))
        val forwardLabel = "approver_link"
        val backLabel = "issue_link"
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
                assertSame(old, operations.linkedRow("Issue", "approver", "Approver", moving))
                assertSame(displaced, operations.linkedRow("Approver", "issue", "Issue", destination))
                operations.setLink("Issue", "approver", "Approver", moving, old)
                assertEquals(before, memberships())

                if (commit) operations.setLink("Approver", "issue", "Issue", destination, moving)
                else operations.setLink("Issue", "approver", "Approver", moving, destination)
                assertSame(tx, activeTransaction)
                assertSame(destination, operations.linkedRow("Issue", "approver", "Approver", moving))
                assertSame(moving, operations.linkedRow("Approver", "issue", "Issue", destination))
                assertNull(operations.linkedRow("Issue", "approver", "Approver", displaced))
                assertNull(operations.linkedRow("Approver", "issue", "Issue", old))
                assertReplaced(before, memberships())
                assertNull(operations.finish())
                if (commit) tx.commit() else {
                    tx.rollback()
                    read { assertEquals(before, memberships()) }
                }
            }
            before
        }

        open(params) {
            read {
                val rebound = ExistingRelationshipMove.selectOperationLocalGroups(candidateCapture(types.reversed()))
                val installed = assertNotNull(rebound.acquireOriginal(this).receiptBinding)
                val after = memberships()
                assertReplaced(original, after)
                val receipt = oldEditReceipt("1-replace", installed, listOf(ids[5], ids[0], ids[4], ids[1]),
                    listOf(after[5], after[0], after[4], after[1]), listOf(ids[0], ids[5], null, null), radix = 36)
                installed.verifyPersistedOutcome(this, receipt)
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
        val local = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val forwardLabel = "folder_link"
        val backLabel = "documents_link"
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
            edits.setLink("Document", "folder", "Folder", document, newFolder)
            assertMoved(before, memberships())
            assertSame(newFolder, edits.linkedRow("Document", "folder", "Folder", document))
            edits.addLink("Folder", "documents", "Document", oldFolder, document)
            assertEquals(setOf(document, load(ids[1])), edits.linkedRows("Folder", "documents", "Document", oldFolder).toSet())
            assertSame(oldFolder, edits.linkedRow("Document", "folder", "Folder", document))
            assertNull(edits.finish())
            typed.rollback()

            val fault = begin()
            load(ids[0]).setProperty(PARENT_TO_CHILD_FIELD, "anotherRole")
            assertContains(assertFailsWith<IllegalStateException> {
                scope.open(this).linkedRow("Document", "folder", "Folder", load(ids[0]))
            }.message.orEmpty(), PARENT_TO_CHILD_FIELD)
            val records = fault.recordOperationsCount
            val refused = assertFailsWith<IllegalStateException> {
                scope.open(this).setLink("Document", "folder", "Folder", load(ids[0]), load(ids[4]))
            }
            assertContains(refused.message.orEmpty(), PARENT_TO_CHILD_FIELD)
            assertEquals(records, fault.recordOperationsCount)
            assertEquals(before, bags())
            fault.rollback()

            val tx = begin()
            val operations = scope.open(this)
            val child = load(ids[0])
            assertSame(load(ids[3]), operations.linkedRow("Document", "folder", "Folder", child))
            assertFailsWith<IllegalArgumentException> { operations.setLink("Document", "folder", "Folder", child, null) }
            operations.setLink("Document", "folder", "Folder", child, load(ids[4]))
            assertSame(tx, activeTransaction)
            assertEquals(listOf(load(ids[1])), operations.linkedRows("Folder", "documents", "Document", load(ids[3])))
            assertEquals(setOf(child, load(ids[2])), operations.linkedRows("Folder", "documents", "Document", load(ids[4])).toSet())
            assertMoved(before, memberships())
            assertNull(operations.finish())
            tx.commit()
            before
        }

        val (persisted, witness) = open(params) {
            val persisted = read {
                val after = memberships().also { assertMoved(original, it) }
                val installed = assertNotNull(local.acquireOriginal(this).receiptBinding)
                val receipt = oldEditReceipt("1-aggregation", installed, listOf(ids[0], ids[3], ids[4]),
                    listOf(after[0], after[3], after[4]), listOf(ids[4], null, ids[0]),
                    parentRoles = listOf("documents", "folder"))
                installed.verifyPersistedOutcome(this, receipt)
                after to receipt
            }
            // Break a retained child's ownership marker without changing either physical membership bag.
            val tx = begin()
            load(ids[2]).removeProperty<String>(CHILD_TO_PARENT_FIELD)
            tx.commit()
            persisted
        }

        open(params) {
            read {
                assertEquals(persisted, bags())
                val installed = assertNotNull(local.acquireOriginal(this).receiptBinding)
                val refused = assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, witness) }
                assertContains(refused.message.orEmpty(), "Missing aggregation roles")
            }
        }
    }

    class BackfillIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BackfillIssue>("Issue", storeContainer = PreparationNoStore)
        var project by xdLink0_1(Project)
    }

    @Test
    fun oldPreparedReceiptVerifiesOnlyItsExactOptionalDiskLayout() = withPreparationHierarchy {
        XdModel.registerNodes(BackfillIssue, Project)
        val optional = ExistingRelationshipMove.selectOperationLocalGroups(XdModel.captureMigrationDeclarations())
        XdModel.hierarchy.remove("Issue")
        XdModel.registerNode(RequiredProjectIssue)
        val required = ExistingRelationshipMove.selectOperationLocalGroups(XdModel.captureMigrationDeclarations())
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            init.commit()

            val tx = begin()
            val rows = List(5) { index -> newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl }
            tx.commit()
            rows.map { it.identity.key() }
        }

        val witness = open(params) {
            val scope = read { optional.acquireOriginal(this) }
            val tx = begin()
            val op = scope.open(this)
            op.setLink("Issue", "project", "Project", load(ids[0]), load(ids[3]))
            op.setLink("Issue", "project", "Project", load(ids[1]), load(ids[3]))
            assertNotNull(op.finish())
            tx.commit()
            read {
                val installed = assertNotNull(optional.acquireOriginal(this).receiptBinding)
                oldAssignmentReceipt("1-prepared-assignments", installed, mapOf(ids[0] to ids[3], ids[1] to ids[3]))
            }
        }

        open(params) {
            read {
                assertTrue(optional.isOperationLocalReceipt(witness))
                optional.verifyOperationLocalReceipt(this, witness)
                assertTrue(required.isOperationLocalReceipt(witness))
                assertFailsWith<IllegalArgumentException> { required.verifyOperationLocalReceipt(this, witness) }
            }
            val extra = begin()
            load(ids[2]).addEdge(load(ids[4]), "project_link")
            extra.commit()
            read {
                assertContains(assertFailsWith<IllegalStateException> {
                    optional.verifyOperationLocalReceipt(this, witness)
                }.message.orEmpty(), "Persisted prepared membership differs")
            }
        }
    }

    class RequiredProjectIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredProjectIssue>("Issue", storeContainer = PreparationNoStore)
        var project by xdLink1(Project)
    }

    @Test
    fun tightensOnlyAfterEveryExistingProjectMembershipIsProvedOnDisk() = withPreparationHierarchy {
        XdModel.registerNodes(BackfillIssue, Project)
        val optional = ExistingRelationshipMove.selectOperationLocalGroups(XdModel.captureMigrationDeclarations())
        XdModel.hierarchy.remove("Issue")
        XdModel.registerNode(RequiredProjectIssue)
        val required = ExistingRelationshipMove.selectOperationLocalGroups(XdModel.captureMigrationDeclarations())
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            optional.prepareNewStore(this)
            schema.getClass("project_link").createIndex("project_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            init.commit()

            val tx = begin()
            val rows = List(5) { index ->
                (newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl).apply { setProperty("marker", index) }
            }
            for (index in 0..1) rows[index].addEdge(rows[3], "project_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        val repaired = open(params) {
            val scope = read {
                required.acquireOriginal(this).also {
                    assertTrue(it.needsFinalization)
                    assertFalse(it.hasAbsent)
                    assertNull(it.receiptBinding)
                    assertEquals(optional.footprint, it.installedFootprint)
                }
            }
            val refuse = begin()
            val missing = assertFailsWith<IllegalStateException> { scope.open(this).finish() }
            assertContains(missing.message.orEmpty(), "Missing required relationship on [Issue.out_project_link]")
            assertContains(missing.message.orEmpty(), RecordId(ids[2].collection, ids[2].position).toString())
            assertEquals(listOf("0", "1", false, false), projectBounds())
            refuse.rollback()

            val attempt = begin()
            val operations = scope.open(this)
            assertNull(operations.linkedRow("Issue", "project", "Project", load(ids[2])))
            operations.setLink("Issue", "project", "Project", load(ids[2]), load(ids[4]))
            assertNull(operations.finish())
            assertEquals(listOf("1", "1", true, true), projectBounds())
            attempt.rollback()
            read {
                assertEquals(listOf("0", "1", false, false), projectBounds())
                assertTrue(snapshotDirected(ids, "project_link")[2].isEmpty())
            }

            val fill = begin()
            load(ids[2]).addEdge(load(ids[4]), "project_link")
            fill.commit()
            read { snapshotDirected(ids, "project_link") }
        }

        open(params) {
            val scope = read { required.acquireOriginal(this) }
            val tightening = begin()
            assertNull(scope.open(this).finish())
            assertEquals(0, tightening.recordOperationsCount)
            tightening.commit()
        }
        open(params) {
            read {
                assertFalse(required.acquireOriginal(this).needsFinalization)
                assertEquals(listOf("1", "1", true, true), projectBounds())
                assertEquals(repaired, snapshotDirected(ids, "project_link"))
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
        val before = ExistingRelationshipMove.selectOperationLocalGroups(capture("reviewer" to _0_1))
        val desired = ExistingRelationshipMove.selectOperationLocalGroups(capture(
            "reviewer" to _0_1, "project" to _1, "alternate" to _1,
        ))
        val priorRequired = ExistingRelationshipMove.selectOperationLocalGroups(capture("project" to _1))
        val priorOptional = ExistingRelationshipMove.selectOperationLocalGroups(capture("project" to _0_1))
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            before.prepareNewStore(this)
            schema.getClass("reviewer_link").createIndex("reviewer_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            init.commit()

            val tx = begin()
            val rows = List(5) { index ->
                (newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl).apply { setProperty("marker", index) }
            }
            rows[0].addEdge(rows[3], "reviewer_link")
            tx.commit()
            rows.map { it.identity.key() }
        }
        val projectTargets = listOf(3, 3, 4)
        val alternateTargets = listOf(4, 3, 3)

        fun attempt(commit: Boolean) = open(params) {
            val scope = read { desired.acquireOriginal(this) }
            assertTrue(scope.hasAbsent && scope.needsFinalization)
            assertEquals(before.footprint, scope.installedFootprint)
            assertNull(scope.receiptBinding)
            if (!commit) {
                val readOnly = begin()
                val unused = scope.open(this)
                assertNull(unused.linkedRow("Issue", "project", "Project", load(ids[0])))
                assertContains(assertFailsWith<IllegalStateException> { unused.finish() }.message.orEmpty(),
                    "Scripts did not create missing relationship storage")
                assertNull(schema.getClass("project_link"))
                assertNull(schema.getClass("alternate_link"))
                readOnly.rollback()
            }
            val tx = begin()
            val op = scope.open(this)
            assertNull(op.linkedRow("Issue", "project", "Project", load(ids[0])))
            assertNull(schema.getClass("project_link"))
            op.setLink("Issue", "project", "Project", load(ids[0]), load(ids[4]))
            op.setLink("Issue", "reviewer", "Project", load(ids[0]), load(ids[4]))
            for ((source, target) in projectTargets.withIndex()) {
                op.setLink("Issue", "project", "Project", load(ids[source]), load(ids[target]))
            }
            for ((source, target) in alternateTargets.withIndex()) {
                if (commit || source == 0) op.setLink("Issue", "alternate", "Project", load(ids[source]), load(ids[target]))
            }
            assertEquals(listOf("0", "1", false, false), projectBounds())
            assertSame(load(ids[3]), op.linkedRow("Issue", "project", "Project", load(ids[0])))
            if (commit) {
                assertNull(op.finish())
                assertEquals(listOf("1", "1", true, true), projectBounds())
                assertEquals(listOf("1", "1", true, true), projectBounds("alternate"))
                tx.commit()
            } else {
                assertContains(assertFailsWith<IllegalStateException> { op.finish() }.message.orEmpty(), "Issue.out_alternate_link")
                assertEquals(listOf("0", "1", false, false), projectBounds())
                tx.rollback()
            }
        }

        attempt(commit = false)
        open(params) {
            read {
                assertNull(schema.getClass("project_link"))
                assertNull(schema.getClass("alternate_link"))
                assertEquals(setOf(ids[3]), snapshotDirected(ids, "reviewer_link")[0].keys)
            }
        }
        attempt(commit = true)
        open(params) {
            read {
                val complete = desired.acquireOriginal(this)
                assertFalse(complete.hasAbsent || complete.needsFinalization)
                assertEquals(desired.footprint, complete.installedFootprint)
                assertEquals(setOf(ids[4]), snapshotDirected(ids, "reviewer_link")[0].keys)
                for ((name, targets) in listOf("project" to projectTargets, "alternate" to alternateTargets)) {
                    val members = snapshotDirected(ids, "${name}_link")
                    for ((source, target) in targets.withIndex()) {
                        val edge = members[source].getValue(ids[target])
                        assertEquals(mapOf(ids[target] to edge), members[source])
                        assertEquals(edge, members[target][ids[source]])
                    }
                    assertEquals(listOf("1", "1", true, true), projectBounds(name))
                }
                val installed = assertNotNull(priorRequired.acquireOriginal(this).receiptBinding)
                val old = oldAssignmentReceipt("1-finalized-required-assignments", installed,
                    projectTargets.withIndex().associate { (index, target) -> ids[index] to ids[target] })
                assertTrue(priorRequired.isOperationLocalReceipt(old))
                priorRequired.verifyOperationLocalReceipt(this, old)
                assertFailsWith<IllegalArgumentException> { priorOptional.verifyOperationLocalReceipt(this, old) }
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
        val groups = ExistingRelationshipMove.selectOperationLocalGroups(capture)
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
            assertNull(scope.open(this).finish())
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
        schema.getClass("Issue").getProperty("out_${name}_link").let {
            listOf(it.min, it.max, it.isMandatory, it.isNotNull)
        }

    /** Old formats were the admitted stock schema and a vertex tuple digest, not a physical edge-ID digest. */
    private fun oldAssignmentReceipt(
        kind: String, installed: ExistingRelationshipMove.Installed, assignments: Map<Physical, Physical>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
            output.writeInt(assignments.size)
            for ((source, target) in assignments.entries.sortedWith(compareBy({ it.key.collection }, { it.key.position }))) {
                output.writeInt(source.collection)
                output.writeLong(source.position)
                output.writeInt(target.collection)
                output.writeLong(target.position)
            }
        }
        return "$kind:${installed.bindingWitness}:${HexFormat.of().formatHex(digest.digest())}"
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
        val before = ExistingRelationshipMove.selectOperationLocalGroups(capture(_1))
        val desired = ExistingRelationshipMove.selectOperationLocalGroups(capture(_0_1))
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
            source.addEdge(target, "project_link")
            source.addEdge(target, "locked_link")
            tx.commit()
            listOf(source.identity.key(), target.identity.key())
        }

        val required = listOf("1", "1", true, true)
        val optional = listOf("0", "1", false, false)
        val lockedEdge = open(params) {
            read { load(ids[0]).bag("out_locked_link")!!.iterator().next().primaryRid().key() }
        }

        fun attempt(commit: Boolean) = open(params) {
            val scope = read { desired.acquireOriginal(this) }
            assertTrue(scope.needsRelaxation)
            assertFalse(scope.needsFinalization || scope.hasAbsent)
            assertNull(scope.receiptBinding)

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
            assertSame(target, operations.linkedRow("Issue", "project", "Project", source))
            assertFailsWith<IllegalArgumentException> { operations.setLink("Issue", "locked", "Project", source, null) }

            source.removeProperty<Int>("scope")
            operations.setLink("Issue", "project", "Project", source, null)
            assertNull(operations.linkedRow("Issue", "project", "Project", source))
            assertSame(target, operations.linkedRow("Issue", "locked", "Project", source))
            assertNull(operations.finish())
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
            assertEquals(lockedEdge, source.bag("out_locked_link")!!.iterator().next().primaryRid().key())
            val fwd = source.bag("out_project_link")?.iterator()?.asSequence()?.singleOrNull()
            val back = target.bag("in_project_link")?.iterator()?.asSequence()?.singleOrNull()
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
        val plain = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val name = "Issue_projectScope"
        val admitted = ExistingRelationshipMove.selectOperationLocalGroups(capture, setOf(name))
        val requiredCapture = capture.copy(declarations = ModelDeclarations(capture.declarations.types.mapValues { (_, type) ->
            type.copy(endpoints = type.endpoints.map { it.copy(cardinality = _1) })
        }))
        val required = ExistingRelationshipMove.selectOperationLocalGroups(requiredCapture, setOf(name))
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue").createProperty("scope", INTEGER).apply {
                setMandatory(true)
                setNotNull(true)
            }
            schema.createVertexClass("Project").createProperty("scope", INTEGER)
            plain.prepareNewStore(this)
            schema.getClass("project_link").createIndex("project_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            schema.getClass("Issue").createIndex(name, INDEX_TYPE.UNIQUE, "out_project_link by value", "scope")
            init.commit()

            val tx = begin()
            val issue = newVertex("Issue") as VertexEntityImpl
            val first = newVertex("Project") as VertexEntityImpl
            val second = newVertex("Project") as VertexEntityImpl
            issue.setProperty("scope", 1)
            first.setProperty("scope", 1)
            second.setProperty("scope", 2)
            issue.addEdge(first, "project_link")
            tx.commit()
            listOf(issue, first, second).map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.lookup(target: Physical, value: Int): List<Physical> {
            val index = assertNotNull(sharedContext.indexManager.getIndex(this, name))
            assertEquals(listOf("out_project_link by value", "scope"), index.definition.fieldsToIndex)
            return index.getRids(this, CompositeKey(RecordId(target.collection, target.position), value))
                .use { rids -> rids.map { it.key() }.toList() }
        }

        open(params) {
            val scope = read {
                for (groups in listOf(plain, ExistingRelationshipMove.selectOperationLocalGroups(capture, setOf(name.lowercase())))) {
                    assertContains(assertFailsWith<IllegalStateException> { groups.acquireOriginal(this) }.message.orEmpty(), name)
                }
                assertEquals(listOf(ids[0]), lookup(ids[1], 1))
                admitted.acquireOriginal(this)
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
            op.setLink("Issue", "project", "Project", source, load(ids[2]))
            assertNull(op.finish())
            tx.commit()
        }
        open(params) {
            val transition = read {
                assertFalse(admitted.acquireOriginal(this).hasAbsent)
                assertTrue(lookup(ids[1], 1).isEmpty())
                assertTrue(lookup(ids[1], 2).isEmpty())
                assertEquals(listOf(ids[0]), lookup(ids[2], 2))
                required.acquireOriginal(this).also { assertTrue(it.needsFinalization) }
            }
            val tx = begin()
            assertNull(transition.open(this).finish())
            tx.commit()
        }
        open(params) {
            val transition = read {
                assertFalse(required.acquireOriginal(this).needsFinalization)
                assertEquals(listOf(ids[0]), lookup(ids[2], 2))
                admitted.acquireOriginal(this).also { assertTrue(it.needsRelaxation) }
            }
            val tx = begin()
            transition.prepareWriter(this)
            val operation = transition.open(this)
            operation.setLink("Issue", "project", "Project", load(ids[0]), null)
            assertNull(operation.finish())
            tx.commit()
        }
        open(params) {
            read {
                assertFalse(admitted.acquireOriginal(this).needsRelaxation)
                assertTrue(lookup(ids[2], 2).isEmpty())
            }
            val wrong = "Project_incomingScope"
            schema.getClass("Project").createIndex(wrong, INDEX_TYPE.UNIQUE, "in_project_link by value", "scope")
            read {
                val evenIfNamed = ExistingRelationshipMove.selectOperationLocalGroups(capture, setOf(name, wrong))
                assertContains(assertFailsWith<IllegalStateException> { evenIfNamed.acquireOriginal(this) }.message.orEmpty(), wrong)
            }
        }
    }

    @Test
    fun inheritedAssigneeTightensAndRelaxesWithoutChangingTheSeparatelyStoredOverride() {
        fun end(owner: String, name: String, bounds: AssociationEndCardinality) = EndpointDeclaration(
            DeclarationPropertyId(owner, "assignee"), name, name, "User", null, null,
            bounds, DirectedAssociationEnd, CLEAR, FAIL, NATURAL,
        )
        fun groups(bounds: AssociationEndCardinality) = ExistingRelationshipMove.selectOperationLocalGroups(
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
            feature.addEdge(user, "assignee_link")
            bug.addEdge(user, "assignee_link")
            tx.commit()
            listOf(user, feature, bug).map { it.identity.key() }
        }

        fun assertStored(mandatory: Boolean) = open(params) {
            read {
                for (type in listOf("Task", "Feature", "Bug")) {
                    val field = schema.getClass(type).getProperty("out_assignee_link")
                    assertEquals("Task", field.ownerClass.name)
                    assertEquals(if (mandatory) "1" else "0", field.min)
                    assertEquals("1", field.max)
                    assertEquals(mandatory, field.isMandatory)
                    assertEquals(mandatory, field.isNotNull)
                }
                val other = schema.getClass("Bug").getProperty("out_bug_assignee_link")
                assertEquals("Bug", other.ownerClass.name)
                assertEquals("0", other.min)
                assertFalse(other.isMandatory || other.isNotNull)
                for (id in ids.drop(1)) {
                    val pair = assertNotNull(load(id).bag("out_assignee_link")).iterator().asSequence().single()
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
                if (name != child) type else type.copy(endpoints = type.endpoints + listOf(
                    EndpointDeclaration(DeclarationPropertyId(child, "conflict"), "OBSERVED", "OBSERVED", targetType,
                        null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL),
                ))
            }),
            links = capture.links + (LinkSlotId(child, "conflict") to LinkProvenance(NATURAL, emptyList(), child)),
        )
        assertFailsWith<IllegalArgumentException> { ExistingRelationshipMove.selectOperationLocalGroups(competing) }
        val composite = "native_scope_observed_picked"
        val unique = "native_picked"
        val admitted = ExistingRelationshipMove.selectOperationLocalGroups(capture, setOf(composite, unique))
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            val issueBase = schema.createAbstractClass(issueOwner, schema.getClass("V"))
            issueBase.createProperty("scope", INTEGER)
            schema.createVertexClass(child).addSuperClass(issueBase)
            schema.createVertexClass(sibling).addSuperClass(issueBase)
            val projectBase = schema.createAbstractClass(targetType, schema.getClass("V"))
            schema.createVertexClass(leaf).addSuperClass(projectBase)
            admitted.prepareNewStore(this)
            for (label in admitted.footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            init.commit()

            schema.getClass(child).createIndex(composite, INDEX_TYPE.NOTUNIQUE,
                "scope", "out_observed_link by value", "out_picked_link by value")
            schema.getClass(child).createIndex(unique, INDEX_TYPE.UNIQUE, "out_picked_link by value")
            val tx = begin()
            val source = newVertex(child) as VertexEntityImpl
            val other = newVertex(sibling) as VertexEntityImpl
            val old = newVertex(leaf) as VertexEntityImpl
            val destination = newVertex(leaf) as VertexEntityImpl
            source.setProperty("scope", 7)
            source.addEdge(old, "observed_link")
            old.addEdge(source, "subscribed_link")
            other.addEdge(old, "observed_link")
            old.addEdge(other, "subscribed_link")
            source.addEdge(old, "picked_link")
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
                val partial = ExistingRelationshipMove.selectOperationLocalGroups(capture, setOf(unique))
                assertContains(assertFailsWith<IllegalStateException> { partial.acquireOriginal(this) }.message.orEmpty(), composite)
                assertEquals(listOf(ids[0]), lookup(composite, compositeKey(2, 2)))
                admitted.acquireOriginal(this)
            }
            assertNull(scope.receiptBinding)
            val tx = begin()
            val (source, other, old, destination) = ids.map { load(it) }
            val operations = scope.open(this)
            assertFailsWith<IllegalArgumentException> { operations.linkedRows(child, "watchers", targetType, source) }
            assertFailsWith<IllegalArgumentException> { operations.linkedRows(child, "observed", targetType, other) }
            assertFailsWith<IllegalArgumentException> { operations.setLink(child, "picked", targetType, source, other) }
            source.setProperty("OBSERVED_targetEntityId", "application value")
            assertEquals(listOf(old), operations.linkedRows(child, "observed", targetType, source))
            assertEquals(setOf(source, other), operations.linkedRows(leaf, "subscribed", issueOwner, old).toSet())
            operations.addLink(child, "observed", targetType, source, destination)
            operations.removeLink(leaf, "subscribed", issueOwner, old, source)
            operations.setLink(issueOwner, "picked", targetType, source, destination)
            operations.setLink(child, "child_pick", targetType, source, old)
            assertSame(old, operations.linkedRow(child, "child_pick", targetType, source))
            assertEquals(listOf(destination), operations.linkedRows(child, "observed", targetType, source))
            assertEquals(listOf(other), operations.linkedRows(leaf, "subscribed", issueOwner, old))
            assertEquals(listOf(source), operations.linkedRows(leaf, "subscribed", issueOwner, destination))
            assertSame(destination, operations.linkedRow(child, "picked", targetType, source))
            assertNull(operations.finish())
            tx.commit()
        }
        open(params) {
            read {
                assertFalse(admitted.acquireOriginal(this).hasAbsent)
                assertTrue(lookup(composite, compositeKey(2, 2)).isEmpty())
                assertEquals(listOf(ids[0]), lookup(composite, compositeKey(3, 3)))
                assertTrue(lookup(unique, load(ids[2]).identity).isEmpty())
                assertEquals(listOf(ids[0]), lookup(unique, load(ids[3]).identity))
                val (source, other, old, destination) = ids.map { load(it) }
                assertEquals("application value", source.getProperty<String>("OBSERVED_targetEntityId"))
                assertEquals(other.identity, old.bag("out_subscribed_link")!!.iterator().asSequence().single().secondaryRid())
                assertEquals(old.identity, source.bag("out_child_pick_link")!!.iterator().asSequence().single().secondaryRid())
                val forward = source.bag("out_observed_link")!!.iterator().asSequence().single()
                val back = destination.bag("in_observed_link")!!.iterator().asSequence().single()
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
        val groups = ExistingRelationshipMove.selectOperationLocalGroups(capture)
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
            assertEquals(emptyList(), operations.linkedRows("Project", "issues", "Issue", project))
            assertNull(schema.getClass("issues_link"))
            assertNull(schema.getClass("peers_link"))
            operations.addLink("Issue", "peers", "Project", issue, former)
            assertFailsWith<IllegalArgumentException> { operations.removeLink("Issue", "peers", "Project", issue, former) }
            operations.addLink("Project", "issues", "Issue", project, issue)
            operations.removeLink("Issue", "peers", "Project", issue, former)
            assertEquals(listOf(project), operations.linkedRows("Issue", "peers", "Project", issue))
            assertEquals(listOf(issue), operations.linkedRows("Project", "issues", "Issue", project))
            assertNull(operations.finish())
            if (commit) tx.commit() else tx.rollback()
        }
        attempt(commit = false)
        open(params) {
            read {
                assertTrue(groups.acquireOriginal(this).hasAbsent)
                assertNull(load(ids[0]).bag("out_peers_link"))
                assertNull(load(ids[1]).bag("out_issues_link"))
            }
        }
        attempt(commit = true)
        open(params) {
            read {
                assertFalse(groups.acquireOriginal(this).hasAbsent)
                val issue = load(ids[0])
                val project = load(ids[2])
                assertTrue(load(ids[1]).bag("out_issues_link")?.iterator()?.hasNext() != true)
                for ((name, from, to) in listOf(Triple("peers", issue, project), Triple("issues", project, issue))) {
                    val forward = from.bag("out_${name}_link")!!.iterator().asSequence().single()
                    val reverse = to.bag("in_${name}_link")!!.iterator().asSequence().single()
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
        val selected = ExistingRelationshipMove.selectOperationLocalGroups(XdModel.captureMigrationDeclarations())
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
            assertNull(schema.getClass("project_link"))
            assertNull(schema.getClass("Issue").getProperty("out_project_link"))
            assertNull(schema.getClass("Project").getProperty("in_project_link"))
        }

        open(params) {
            val original = read { selected.acquireOriginal(this).also { assertTrue(it.hasAbsent) } }
            val tx = begin()
            val operations = original.open(this)
            assertNull(operations.linkedRow("Issue", "project", "Project", load(ids[0])))
            assertFailsWith<IllegalArgumentException> { operations.setLink("Issue", "project", "Project", load(ids[0]), null) }
            assertFailsWith<IllegalArgumentException> {
                operations.setLink("Issue", "Project", "Project", load(ids[0]), load(ids[3]))
            }
            assertFailsWith<IllegalArgumentException> {
                operations.setLink("Issue", "project", "Project", load(ids[0]), load(ids[1]))
            }
            assertLayoutAbsent()
            assertFailsWith<IllegalStateException> { operations.finish() }
            tx.rollback()
        }

        // A native change outside the typed writer must not be certified by its own pending state.
        open(params) {
            val scope = read { selected.acquireOriginal(this) }
            val tx = begin()
            val operations = scope.open(this)
            val issue = load(ids[0])
            val project = load(ids[3])
            operations.setLink("Issue", "project", "Project", issue, project)
            val rid = assertNotNull(issue.bag("out_project_link")).iterator().next().primaryRid()
            tx.loadEdge(rid).delete()
            assertFailsWith<IllegalStateException> { operations.finish() }
            tx.rollback()
        }

        fun attempt(commit: Boolean): ExistingRelationshipMove.Outcome = open(params) {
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
            assertNull(operations.linkedRow("Issue", "project", "Project", first))
            operations.setLink("Issue", "project", "Project", first, project)
            operations.setLink("Issue", "project", "Project", second, project)
            assertFailsWith<IllegalArgumentException> { operations.setLink("Issue", "project", "Project", first, null) }
            assertSame(tx, activeTransaction)
            assertSame(project, operations.linkedRow("Issue", "project", "Project", first))
            assertSame(project, operations.linkedRow("Issue", "project", "Project", second))
            assertNull(operations.linkedRow("Issue", "project", "Project", load(ids[2])))
            val witness = assertNotNull(operations.finish())
            if (commit) tx.commit() else tx.rollback()
            witness
        }
        attempt(commit = false)
        open(params) {
            read {
                assertLayoutAbsent()
                assertTrue(selected.acquireOriginal(this).hasAbsent)
                assertNull(load(ids[0]).getProperty<String>("ordinary"))
            }
        }
        val committed = attempt(commit = true)
        open(params) {
            read {
                val proved = selected.acquireOriginal(this)
                assertFalse(proved.hasAbsent)
                assertTrue(selected.isOperationLocalReceipt(committed.evidence))
                selected.verifyOperationLocalReceipt(this, committed.evidence)
                val members = snapshotDirected(ids, "project_link")
                assertEquals(setOf(ids[3]), members[0].keys)
                assertEquals(setOf(ids[3]), members[1].keys)
                assertTrue(members[2].isEmpty())
                assertEquals("prior scalar edit", load(ids[0]).getProperty<String>("ordinary"))
            }
        }
    }

    @Test
    fun oldCompoundReceiptStillChecksBothInstalledLinksOnDisk() = withPreparationHierarchy {
        XdModel.registerNodes(Issue, Reviewer, Project)
        val capture = XdModel.captureMigrationDeclarations()
        val pair = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            for (name in pair.footprint.vertexFields.keys) schema.createVertexClass(name)
            pair.prepareNewStore(this)
            for (label in pair.footprint.edgeLabels) {
                schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            }
            init.commit()

            val tx = begin()
            val rows = listOf("Issue", "Issue", "Reviewer", "Reviewer", "Project", "Project").map {
                newVertex(it) as VertexEntityImpl
            }
            rows[0].addEdge(rows[2], "reviewer_link")
            rows[1].addEdge(rows[3], "reviewer_link")
            rows[0].addEdge(rows[4], "project_link")
            rows[1].addEdge(rows[5], "project_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.bags(label: String, former: Int): List<Map<Physical, Physical>> =
            listOf(0, 1, former, former + 1).map { index ->
                val field = if (index < 2) "out_$label" else "in_$label"
                load(ids[index]).bag(field)?.iterator()?.asSequence()?.associate {
                    it.secondaryRid().key() to it.primaryRid().key()
                }.orEmpty()
            }

        val baseline = open(params) { read { bags("reviewer_link", 2) to bags("project_link", 4) } }
        fun assertMoved(label: String, former: Int, before: List<Map<Physical, Physical>>, after: List<Map<Physical, Physical>>) {
            val source = ids[0]
            val destination = ids[former + 1]
            val edge = after[0].getValue(destination)
            assertNotEquals(before[0].getValue(ids[former]), edge, label)
            assertEquals(listOf(mapOf(destination to edge), before[1], before[2] - source, before[3] + (source to edge)), after, label)
        }

        // A pre-upgrade compound receipt was the label-ordered combination of these same checked native move facts.
        val labels = listOf("project", "reviewer")
        fun DatabaseSessionEmbedded.oldBinding(name: String, target: String): ExistingRelationshipMove.Installed {
            val vertices = candidateCapture(listOf(
                TypeDeclaration("Issue", false, emptyList(), NATURAL),
                TypeDeclaration(target, false, emptyList(), NATURAL),
            ))
            return ExistingRelationshipMove.selectHistoricalDirected(vertices, "Issue", name, target).acquireOriginal(this)
        }
        val (committed, singleReceipts) = open(params) {
            val scope = read { pair.acquireOriginal(this) }
            val tx = begin()
            val operations = scope.open(this)
            val moving = load(ids[0])
            operations.setLink("Issue", "project", "Project", moving, load(ids[5]))
            operations.setLink("Issue", "reviewer", "Reviewer", moving, load(ids[3]))
            assertNull(operations.finish())
            tx.commit()
            val facts = read {
                labels.zip(listOf("Project", "Reviewer")).mapIndexed { index, (name, target) ->
                    val former = if (index == 0) 4 else 2
                    val members = bags("${name}_link", former)
                    oldEditReceipt("1-directed", oldBinding(name, target), listOf(ids[0], ids[former], ids[former + 1]),
                        listOf(Bags(members[0], emptyMap()), Bags(emptyMap(), members[2]), Bags(emptyMap(), members[3])),
                        listOf(ids[former + 1], null, ids[0])).split(':')
                }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
                for ((name, parts) in labels.zip(facts)) {
                    output.writeUTF("${name}_link")
                    output.writeUTF(parts[7])
                    output.writeUTF(parts[8])
                }
            }
            (listOf("1-two-directed-moves") + facts.flatMap { parts ->
                parts.subList(1, 7).map { it.toLong().toString(36) }
            } + HexFormat.of().formatHex(digest.digest())).joinToString(":") to facts.map { it.joinToString(":") }
        }
        assertTrue(pair.isOperationLocalReceipt(committed))
        val unchangedReviewer = open(params) {
            val (scope, preserved) = read {
                pair.verifyOperationLocalReceipt(this, committed)
                for (receipt in singleReceipts) {
                    assertTrue(pair.isOperationLocalReceipt(receipt))
                    pair.verifyOperationLocalReceipt(this, receipt)
                }
                assertMoved("reviewer_link", 2, baseline.first, bags("reviewer_link", 2))
                assertMoved("project_link", 4, baseline.second, bags("project_link", 4))
                pair.acquireOriginal(this) to bags("reviewer_link", 2)
            }
            val tx = begin()
            val operations = scope.open(this)
            operations.setLink("Issue", "project", "Project", load(ids[0]), load(ids[4]))
            assertNull(operations.finish())
            tx.commit()
            preserved
        }
        open(params) {
            read {
                assertEquals(unchangedReviewer, bags("reviewer_link", 2))
                assertContains(assertFailsWith<IllegalStateException> {
                    pair.verifyOperationLocalReceipt(this, committed)
                }.message.orEmpty(), "does not match both installed moves")
                assertFailsWith<IllegalStateException> { pair.verifyOperationLocalReceipt(this, singleReceipts[0]) }
                pair.verifyOperationLocalReceipt(this, singleReceipts[1])
            }
        }
    }

    @Test
    fun installedLocalUsesOnlyRequestedLinksAcrossRowsAndVersionsOnDisk() {
        val names = listOf("primaryProject", "backupProject", "unusedProject", "formerProject")
        fun capture(count: Int) = candidateCapture(listOf(
            TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = names.take(count).map { name ->
                EndpointDeclaration(DeclarationPropertyId("Issue", name), name, null,
                    "Project", null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
            }),
            TypeDeclaration("Project", false, emptyList(), NATURAL),
        ))
        val original = ExistingRelationshipMove.selectOperationLocalGroups(capture(4))
        val current = capture(3)
        val modeled = ExistingRelationshipMove.selectOperationLocalGroups(current)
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
            for (name in names) rows[0].addEdge(rows[2], "${name}_link")
            rows[1].addEdge(rows[3], "backupProject_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.members(name: String): List<Map<Physical, Physical>> = ids.mapIndexed { index, id ->
            val field = "${if (index < 2) "out" else "in"}_${name}_link"
            load(id).bag(field)?.iterator()?.asSequence()?.associate { it.secondaryRid().key() to it.primaryRid().key() }.orEmpty()
        }

        val baseline = open(params) { read { names.associateWith { members(it) } } }
        fun attempt(commit: Boolean) = open(params) {
            val scope = read { modeled.acquireOriginal(this).also { assertFalse(it.hasAbsent) } }
            assertNull(scope.receiptBinding)
            val tx = begin()
            val op = scope.open(this)
            val first = load(ids[0])
            val second = load(ids[1])
            val initial = load(ids[2])
            val intermediate = load(ids[3])
            val destination = load(ids[4])
            first.setProperty("scalarMarker", "edited before the first local lookup")
            fun linked(name: String, row: VertexEntityImpl) = op.linkedRow("Issue", name, "Project", row)
            fun set(name: String, row: VertexEntityImpl, target: VertexEntityImpl) =
                op.setLink("Issue", name, "Project", row, target)

            assertSame(initial, linked("formerProject", first))
            assertNull(linked("primaryProject", second))
            assertFailsWith<IllegalArgumentException> { op.setLink("Issue", "primaryProject", "Issue", first, second) }
            assertFailsWith<IllegalArgumentException> { set("missingProject", first, intermediate) }
            assertNull(schema.getClass("missingProject_link"))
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
            assertNull(op.finish())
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
                ExistingRelationshipMove.selectOperationLocalGroups(capture(0)).acquireOriginal(this)
            }
            val tx = begin()
            val op = noCurrent.open(this)
            assertSame(load(ids[4]), op.linkedRow("Issue", "formerProject", "Project", load(ids[0])))
            op.setLink("Issue", "formerProject", "Project", load(ids[0]), load(ids[3]))
            assertNull(op.finish())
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

        val before = ExistingRelationshipMove.selectOperationLocalGroups(capture(upgrade = false))
        val desired = ExistingRelationshipMove.selectOperationLocalGroups(capture(upgrade = true))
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
            for (name in listOf("reviewer", "watchers", "subscribers")) source.addEdge(old, "${name}_link")
            old.addEdge(source, "subscriptions_link")
            tx.commit()
            listOf(source, old, destination).map { it.identity.key() }
        }

        fun attempt(commit: Boolean, createFirst: Boolean) = open(params) {
            val scope = read { desired.acquireOriginal(this) }
            assertTrue(scope.hasAbsent)
            assertEquals(before.footprint, scope.installedFootprint)
            assertNull(scope.receiptBinding)
            val tx = begin()
            val op = scope.open(this)
            val (source, old, destination) = ids.map { load(it) }
            fun set(name: String, target: VertexEntityImpl) = op.setLink(issue, name, targetType, source, target)
            fun row(name: String) = op.linkedRow(issue, name, targetType, source)
            fun rows(name: String) = op.linkedRows(issue, name, targetType, source).toSet()
            fun createNew() {
                set("project", old)
                set("alternate", destination)
                set("project", destination)
            }

            assertNull(row("project"))
            assertNull(schema.getClass("project_link"))
            assertFailsWith<IllegalArgumentException> { row("watchers") }
            assertFailsWith<IllegalArgumentException> { op.addLink(issue, "project", targetType, source, old) }
            if (createFirst) createNew()
            set("reviewer", destination)
            assertEquals(setOf(old), rows("watchers"))
            op.addLink(issue, "watchers", targetType, source, destination)
            if (!createFirst) createNew()
            op.removeLink(issue, "watchers", targetType, source, old)
            op.removeLink(issue, "watchers", targetType, source, destination)
            op.addLink(issue, "watchers", targetType, source, destination)

            // Exercise writing through the inverse after creating the new directed layout.
            assertEquals(listOf(source), op.linkedRows(targetType, "subscriptions", issue, old))
            op.removeLink(targetType, "subscriptions", issue, old, source)
            op.addLink(issue, "subscribers", targetType, source, destination)
            assertEquals(emptyList(), op.linkedRows(targetType, "subscriptions", issue, old))
            assertEquals(listOf(source), op.linkedRows(targetType, "subscriptions", issue, destination))
            assertSame(destination, row("reviewer"))
            assertSame(destination, row("project"))
            assertSame(destination, row("alternate"))
            assertEquals(setOf(destination), rows("watchers"))
            assertEquals(setOf(destination), rows("subscribers"))
            assertNull(op.finish())
            assertSame(tx, activeTransaction)
            if (commit) tx.commit() else tx.rollback()
        }

        attempt(commit = false, createFirst = true)
        open(params) {
            read {
                val (source, old, destination) = ids.map { load(it) }
                assertEquals(before.footprint, desired.acquireOriginal(this).installedFootprint)
                for (name in listOf("reviewer", "watchers", "subscribers")) {
                    assertEquals(old.identity, source.bag("out_${name}_link")!!.iterator().next().secondaryRid())
                    assertNull(destination.bag("in_${name}_link"))
                }
                assertEquals(source.identity, old.bag("out_subscriptions_link")!!.iterator().next().secondaryRid())
                assertNull(source.bag("out_project_link"))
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
                    val forward = from.bag("out_${name}_link")!!.iterator().asSequence().single()
                    val reverse = to.bag("in_${name}_link")!!.iterator().asSequence().single()
                    assertEquals(to.identity, forward.secondaryRid(), name)
                    assertEquals(from.identity, reverse.secondaryRid(), name)
                    assertEquals(forward.primaryRid(), reverse.primaryRid(), name)
                    assertTrue(old.bag("${if (name == "subscriptions") "out" else "in"}_${name}_link")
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
                val failure = assertFailsWith<IllegalStateException> { selection.acquireOriginal(this) }
                assertContains(failure.message.orEmpty(), "UNRESOLVED expected [Project]")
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

    /** Serialize the old format from independently observed fixture bags; no legacy writer is required. */
    private fun oldEditReceipt(
        kind: String,
        installed: ExistingRelationshipMove.Installed,
        operands: List<Physical>,
        roles: List<Bags>,
        newPeers: List<Physical?>,
        radix: Int = 10,
        parentRoles: List<String> = emptyList(),
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
            fun writeId(id: Physical) {
                output.writeInt(id.collection)
                output.writeLong(id.position)
            }
            operands.forEach(::writeId)
            for ((bags, newPeer) in roles.zip(newPeers)) {
                for (members in listOf(bags.outgoing, bags.incoming)) {
                    output.writeInt(members.size)
                    for ((peer, edge) in members.entries.sortedWith(compareBy({ it.key.collection }, { it.key.position }))) {
                        writeId(peer)
                        if (peer != newPeer) writeId(edge)
                    }
                }
            }
            parentRoles.forEach(output::writeUTF)
        }
        val fields = operands.flatMap { listOf(it.collection.toString(radix), it.position.toString(radix)) }
        return (listOf(kind) + fields + installed.bindingWitness + HexFormat.of().formatHex(digest.digest())).joinToString(":")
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

    private inline fun <T> DatabaseSessionEmbedded.read(block: () -> T): T {
        beginReadOnly()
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
