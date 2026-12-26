/*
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
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.migration.MigrationHistoricalDirectedLink
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.ScalarMigrationScripts
import kotlinx.dnq.migration.historicalDisk
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.ExistingRelationshipMove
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
    fun moveReadsOwnWritesAndPreservesBothRolesOnAbortAndReopen() = move(HISTORICAL_QUALIFIED)

    @Test
    fun runtimeNamesAreUsedForTypedPreparationBindingAndMove() = move(DNQ_RUNTIME)

    @Test
    fun runtimeSelectionRejectsCaseSanitizerAndEntityClassCollisions() {
        val collisions = listOf(capture("owner", "OWNER"), capture("owner/group", "owner_group"),
            capture(extraType = "PROJECT_LINK"))
        for (declared in collisions) {
            assertFailsWith<IllegalArgumentException> { ExistingRelationshipMove.select(declared, DNQ_RUNTIME) }
        }
    }

    private fun move(layout: RelationshipLabelLayout) {
        val runtime = layout == DNQ_RUNTIME
        val outLabel = if (runtime) "project_link" else forward
        val inLabel = if (runtime) "issues_link" else back
        val selected = assertNotNull(ExistingRelationshipMove.select(capture, layout))
        assertEquals(setOf(outLabel, inLabel), selected.edgeLabels)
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
        val (before, witness) = open(params) {
            val otherLayout = assertNotNull(ExistingRelationshipMove.select(capture,
                if (runtime) HISTORICAL_QUALIFIED else DNQ_RUNTIME))
            val (installed, original) = read {
                assertFailsWith<IllegalStateException> { otherLayout.acquireOriginal(this) }
                selected.acquireOriginal(this) to snapshot()
            }
            var witness: String? = null
            for (commit in listOf(false, true)) {
                val tx = begin()
                val (issue, oldMember, newMember, unassigned, oldProject) = ids.map { load(it) }
                val newProject = load(ids[5])
                val operations = installed.open(this)
                assertSame(oldProject, operations.linkedRow(issue, "project"))
                assertFailsWith<IllegalArgumentException> { operations.moveExistingLink(unassigned, "project", newProject) }
                assertFailsWith<IllegalArgumentException> { operations.moveExistingLink(issue, "project", oldProject) }
                assertFailsWith<IllegalArgumentException> { operations.addExistingLink(newProject, "issues", issue) }
                assertFailsWith<IllegalArgumentException> { operations.removeExistingLink(oldProject, "issues", issue) }
                assertEquals(0, tx.recordOperationsCount)
                assertEquals(original, snapshot())

                operations.moveExistingLink(issue, "project", newProject)
                assertSame(tx, activeTransaction)
                // A fresh consumer must see the pending edge overlay, not the pre-move snapshot.
                val later = installed.open(this)
                assertSame(newProject, later.linkedRow(issue, "project"))
                assertEquals(listOf(oldMember), later.linkedRows(oldProject, "issues"))
                assertEquals(setOf(newMember, issue), later.linkedRows(newProject, "issues").toSet())
                assertPreserved(ids, original, snapshot())
                if (commit) {
                    witness = assertNotNull(operations.outcome).evidence
                    tx.commit()
                } else {
                    val abortedWitness = assertNotNull(operations.outcome).evidence
                    tx.rollback()
                    read {
                        assertEquals(original, snapshot())
                        assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, abortedWitness) }
                    }
                }
            }
            original to assertNotNull(witness)
        }
        open(params) {
            read {
                val installed = selected.acquireOriginal(this)
                installed.verifyPersistedOutcome(this, witness)
                val operations = installed.open(this)
                val (issue, oldMember, newMember, _, oldProject) = ids.map { load(it) }
                val newProject = load(ids[5])
                assertSame(newProject, operations.linkedRow(issue, "project"))
                assertEquals(listOf(oldMember), operations.linkedRows(oldProject, "issues"))
                assertEquals(setOf(newMember, issue), operations.linkedRows(newProject, "issues").toSet())
                assertPreserved(ids, before, snapshot())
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
                val backing = begin()
                schema.getClass(edgeLabel).createIndex("${edgeLabel}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
                backing.commit()
            }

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

        val (original, witness) = open(params) {
            val (installed, before) = read {
                assertFailsWith<IllegalStateException> { historical.acquireOriginal(this) }
                assertContains(assertFailsWith<IllegalStateException> { mismatched.acquireOriginal(this) }
                    .message.orEmpty(), "Incompatible outgoing bounds")
                retained.acquireOriginal(this).also {
                    if (useHistoricalIntent) {
                        assertTrue(it.matchesHistoricalLink("Issue", name, targetType))
                        assertFalse(it.matchesHistoricalLink(targetType, name, "Issue"))
                        assertFalse(it.matchesHistoricalLink("Issue", name.uppercase(), targetType))
                    }
                } to snapshotDirected()
            }
            fun attempt(commit: Boolean): String {
                val tx = begin()
                val issue = load(ids[0])
                val oldTarget = load(ids[3])
                val newTarget = load(ids[4])
                val operations = installed.open(this)
                assertSame(oldTarget, operations.linkedRow(issue, name))
                assertFailsWith<IllegalArgumentException> { operations.linkedRow(oldTarget, name) }
                assertFailsWith<IllegalArgumentException> { operations.linkedRows(oldTarget, name) }
                assertFailsWith<IllegalArgumentException> { operations.removeExistingLink(issue, name, oldTarget) }
                assertEquals(0, tx.recordOperationsCount)

                operations.moveExistingLink(issue, name, newTarget)
                assertSame(tx, activeTransaction)
                assertBounds()
                assertSame(newTarget, installed.open(this).linkedRow(issue, name))
                assertMoved(before, snapshotDirected())
                val evidence = assertNotNull(operations.outcome).evidence
                if (commit) tx.commit() else tx.rollback()
                return evidence
            }
            val aborted = attempt(commit = false)
            read {
                assertBounds()
                assertEquals(before, snapshotDirected())
                assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, aborted) }
            }
            before to attempt(commit = true)
        }

        open(params) {
            read {
                val installed = retained.acquireOriginal(this)
                installed.verifyPersistedOutcome(this, witness)
                if (useHistoricalIntent) modeled.acquireOriginal(this).verifyPersistedOutcome(this, witness)
                assertBounds()
                val wrongKind = if (required) "1-directed" else "1-directed-required"
                assertFailsWith<IllegalArgumentException> {
                    installed.verifyPersistedOutcome(this, "$wrongKind:${witness.substringAfter(':')}")
                }
                assertSame(load(ids[4]), installed.open(this).linkedRow(load(ids[0]), name))
                assertMoved(original, snapshotDirected())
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
    fun independentDirectedStockBindingsProveBothButGrantOnlyOne() = withPreparationHierarchy {
        XdModel.registerNodes(Issue, Reviewer, Project)
        val declared = XdModel.captureMigrationDeclarations()
        val grant = MigrationHistoricalDirectedLink("Issue", "reviewer", "Reviewer")
        val modeled = assertNotNull(ExistingRelationshipMove.selectIndependentDirected(declared, grant = null))
        val selected = assertNotNull(ExistingRelationshipMove.selectIndependentDirected(declared, grant))
        assertFailsWith<IllegalArgumentException> {
            ExistingRelationshipMove.selectIndependentDirected(declared, grant.copy(target = "Project"))
        }
        val footprint = RelationshipFootprint(setOf("reviewer_link", "project_link"), mapOf(
            "Issue" to setOf("out_reviewer_link", "out_project_link"),
            "Reviewer" to setOf("in_reviewer_link"),
            "Project" to setOf("in_project_link"),
        ))
        assertEquals(footprint, selected.footprint)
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

        val (originalProjects, witness) = open(params) {
            val (installed, originalProjects) = read {
                val schemaOnly = modeled.acquireOriginal(this)
                assertEquals(footprint, schemaOnly.footprint)
                assertNull(schemaOnly.operation)
                val proved = selected.acquireOriginal(this)
                assertEquals(footprint, proved.footprint)
                checkNotNull(proved.operation) to projectMembers()
            }
            val tx = begin()
            val operations = installed.open(this)
            val issue = load(ids[0])
            assertSame(load(ids[2]), operations.linkedRow(issue, "reviewer"))
            assertFailsWith<IllegalArgumentException> { operations.linkedRow(issue, "project") }
            assertFailsWith<IllegalArgumentException> { operations.moveExistingLink(issue, "project", load(ids[4])) }
            assertEquals(0, tx.recordOperationsCount)

            operations.moveExistingLink(issue, "reviewer", load(ids[3]))
            assertSame(load(ids[3]), operations.linkedRow(issue, "reviewer"))
            assertEquals(originalProjects, projectMembers())
            val witness = assertNotNull(operations.outcome).evidence
            tx.commit()
            originalProjects to witness
        }
        open(params) {
            read {
                val proved = selected.acquireOriginal(this)
                proved.verifyPersisted(this)
                val operation = assertNotNull(proved.operation)
                operation.verifyPersistedOutcome(this, witness)
                assertEquals(originalProjects, projectMembers())
            }
            val malformed = begin()
            schema.getClass("Issue").getProperty("out_project_link").setMax("2")
            malformed.commit()
        }
        open(params) {
            read {
                val failure = assertFailsWith<IllegalStateException> { selected.acquireOriginal(this) }
                assertContains(failure.message.orEmpty(), "out_project_link")
                assertFailsWith<IllegalStateException> { modeled.acquireOriginal(this) }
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
        val directed = assertNotNull(ExistingRelationshipMove.select(declared, DNQ_RUNTIME))
        val label = "watchers_link"
        assertEquals(setOf(label), directed.edgeLabels)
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
            val (installed, original) = read { directed.acquireOriginal(this) to snapshotDirected(ids, label) }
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
                val operations = installed.open(this)
                assertFailsWith<IllegalStateException> { operations.addExistingLink(issue, "watchers", target) }
                assertNull(operations.outcome)
                tx.rollback()
            }
            original
        }

        fun launch(
            added: Boolean, before: List<Map<Physical, Physical>>, priorReceipt: String? = null,
        ): Pair<List<Map<Physical, Physical>>, String> {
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
            fun DatabaseSessionEmbedded.assertRead(operations: ExistingRelationshipMove.Operations) {
                val expected = if (added) before[0].keys + targetId else before[0].keys - targetId
                assertEquals(expected, operations.linkedRows(load(sourceId), "watchers").map { it.identity.key() }.toSet())
            }

            val witness = open(params) {
                val installed = read {
                    assertEquals(before, snapshotDirected(ids, label))
                    directed.acquireOriginal(this).also {
                        if (priorReceipt != null) it.verifyPersistedOutcome(this, priorReceipt)
                    }
                }
                fun attempt(commit: Boolean): String {
                    val tx = begin()
                    val issue = load(sourceId)
                    val target = load(targetId)
                    val operations = installed.open(this)
                    operations.addExistingLink(issue, "watchers", load(ids[4]))
                    assertNull(operations.outcome)
                    assertFailsWith<IllegalArgumentException> { operations.linkedRows(target, "watchers") }
                    assertFailsWith<IllegalArgumentException> {
                        operations.removeExistingLink(load(ids[1]), "watchers", load(ids[4]))
                    }
                    assertEquals(0, tx.recordOperationsCount)

                    if (added) operations.addExistingLink(issue, "watchers", target)
                    else operations.removeExistingLink(issue, "watchers", target)
                    assertSame(tx, activeTransaction)
                    assertRead(installed.open(this))
                    assertEdited(snapshotDirected(ids, label))
                    assertFailsWith<IllegalStateException> {
                        if (added) operations.removeExistingLink(issue, "watchers", load(ids[3]))
                        else operations.addExistingLink(issue, "watchers", target)
                    }
                    val evidence = assertNotNull(operations.outcome).evidence
                    if (commit) tx.commit() else tx.rollback()
                    return evidence
                }
                val aborted = attempt(commit = false)
                read {
                    assertEquals(before, snapshotDirected(ids, label))
                    assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, aborted) }
                }
                attempt(commit = true)
            }

            return open(params) {
                read {
                    val installed = directed.acquireOriginal(this)
                    installed.verifyPersistedOutcome(this, witness)
                    val wrongKind = if (added) "1-directed-removal" else "1-directed-add"
                    assertFailsWith<IllegalStateException> {
                        installed.verifyPersistedOutcome(this, "$wrongKind:${witness.substringAfter(':')}")
                    }
                    assertRead(installed.open(this))
                    snapshotDirected(ids, label).also(::assertEdited) to witness
                }
            }
        }

        val (afterAdd, addedReceipt) = launch(true, original)
        launch(false, afterAdd, addedReceipt)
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
        val removal = assertNotNull(ExistingRelationshipMove.select(declared, DNQ_RUNTIME))
        val historical = assertNotNull(ExistingRelationshipMove.select(declared))
        val forwardLabel = "watchers_link"
        val backLabel = "watchedIssues_link"
        assertEquals(setOf(forwardLabel, backLabel), removal.edgeLabels)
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

        val (expected, witness) = open(params) {
            val (installed, original) = read {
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
            fun attempt(commit: Boolean): String {
                val tx = begin()
                val (issue, otherIssue, watcher, otherWatcher) = ids.map { load(it) }
                val operations = installed.open(this)
                assertEquals(setOf(watcher, otherWatcher), operations.linkedRows(issue, "watchers").toSet())
                assertEquals(setOf(issue, otherIssue), operations.linkedRows(watcher, "watchedIssues").toSet())
                assertFailsWith<IllegalArgumentException> { operations.removeExistingLink(otherIssue, "watchers", otherWatcher) }
                assertFailsWith<IllegalArgumentException> { operations.moveExistingLink(issue, "watchers", otherWatcher) }
                assertEquals(0, tx.recordOperationsCount)

                if (commit) operations.removeExistingLink(watcher, "watchedIssues", issue)
                else operations.removeExistingLink(issue, "watchers", watcher)
                assertSame(tx, activeTransaction)
                val later = installed.open(this)
                assertEquals(listOf(otherWatcher), later.linkedRows(issue, "watchers"))
                assertEquals(listOf(otherIssue), later.linkedRows(watcher, "watchedIssues"))
                assertEquals(after, memberships())
                val evidence = assertNotNull(operations.outcome).evidence
                if (commit) tx.commit() else tx.rollback()
                return evidence
            }
            val rolledBack = attempt(commit = false)
            read {
                assertEquals(original, memberships())
                assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, rolledBack) }
            }
            val committed = attempt(commit = true)
            assertEquals(rolledBack, committed)
            after to committed
        }

        val rebound = assertNotNull(ExistingRelationshipMove.select(candidateCapture(types.reversed()), DNQ_RUNTIME))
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

        val additionWitness = open(params) {
            val installed = read {
                rebound.acquireOriginal(this).also {
                    it.verifyPersistedOutcome(this, witness)
                    assertEquals(expected, memberships())
                    val operations = it.open(this)
                    assertEquals(listOf(load(ids[3])), operations.linkedRows(load(ids[0]), "watchers"))
                    assertEquals(listOf(load(ids[1])), operations.linkedRows(load(ids[2]), "watchedIssues"))
                }
            }

            val fault = begin()
            val reverse = expected[2].outgoing.getValue(ids[1])
            fault.loadEdge(RecordId(reverse.collection, reverse.position)).delete()
            val asymmetric = installed.open(this)
            assertFailsWith<IllegalArgumentException> {
                asymmetric.addExistingLink(load(ids[1]), "watchers", load(ids[2]))
            }
            assertNull(asymmetric.outcome)
            fault.rollback()

            fun attempt(commit: Boolean): String {
                val tx = begin()
                val (issue, otherIssue, watcher, otherWatcher) = ids.map { load(it) }
                val operations = installed.open(this)
                operations.addExistingLink(otherIssue, "watchers", watcher)
                assertNull(operations.outcome)
                assertFailsWith<IllegalArgumentException> { operations.addExistingLink(issue, "watchers", otherIssue) }
                assertEquals(0, tx.recordOperationsCount)
                assertEquals(expected, memberships())

                if (commit) operations.addExistingLink(otherWatcher, "watchedIssues", otherIssue)
                else operations.addExistingLink(otherIssue, "watchers", otherWatcher)
                assertSame(tx, activeTransaction)
                val later = installed.open(this)
                assertEquals(setOf(watcher, otherWatcher), later.linkedRows(otherIssue, "watchers").toSet())
                assertEquals(setOf(issue, otherIssue), later.linkedRows(otherWatcher, "watchedIssues").toSet())
                assertAdded(memberships())
                val outcome = assertNotNull(operations.outcome)
                operations.addExistingLink(otherIssue, "watchers", otherWatcher)
                assertSame(outcome, operations.outcome)
                assertFailsWith<IllegalStateException> { operations.addExistingLink(issue, "watchers", watcher) }
                if (commit) tx.commit() else tx.rollback()
                return outcome.evidence
            }
            val aborted = attempt(commit = false)
            read {
                assertEquals(expected, memberships())
                assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, aborted) }
            }
            attempt(commit = true).also { assertEquals(aborted, it) }
        }

        open(params) {
            read {
                val installed = rebound.acquireOriginal(this)
                installed.verifyPersistedOutcome(this, additionWitness)
                val operations = installed.open(this)
                assertEquals(setOf(load(ids[2]), load(ids[3])), operations.linkedRows(load(ids[1]), "watchers").toSet())
                assertEquals(setOf(load(ids[0]), load(ids[1])), operations.linkedRows(load(ids[3]), "watchedIssues").toSet())
                assertAdded(memberships())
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
        val selected = assertNotNull(ExistingRelationshipMove.select(candidateCapture(types), DNQ_RUNTIME))
        val forwardLabel = "approver_link"
        val backLabel = "issue_link"
        assertEquals(setOf(forwardLabel, backLabel), selected.edgeLabels)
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

        fun DatabaseSessionEmbedded.assertRead(operations: ExistingRelationshipMove.Operations) {
            assertSame(load(ids[5]), operations.linkedRow(load(ids[0]), "approver"))
            assertSame(load(ids[0]), operations.linkedRow(load(ids[5]), "issue"))
            assertNull(operations.linkedRow(load(ids[1]), "approver"))
            assertNull(operations.linkedRow(load(ids[4]), "issue"))
            assertSame(load(ids[6]), operations.linkedRow(load(ids[2]), "approver"))
            assertSame(load(ids[2]), operations.linkedRow(load(ids[6]), "issue"))
        }

        val (original, witness) = open(params) {
            val (installed, original) = read { selected.acquireOriginal(this) to memberships() }
            assertMaximumReplacementReceiptFits(installed)
            fun attempt(commit: Boolean): String {
                val tx = begin()
                val operations = installed.open(this)
                val moving = load(ids[0])
                val old = load(ids[4])
                val destination = load(ids[5])
                val displaced = load(ids[1])
                assertSame(old, operations.linkedRow(moving, "approver"))
                assertSame(displaced, operations.linkedRow(destination, "issue"))
                assertFailsWith<IllegalArgumentException> { operations.moveExistingLink(moving, "approver", old) }
                assertFailsWith<IllegalArgumentException> { operations.moveExistingLink(moving, "approver", load(ids[7])) }
                assertFailsWith<IllegalArgumentException> { operations.moveExistingLink(load(ids[3]), "approver", destination) }
                assertEquals(0, tx.recordOperationsCount)

                if (commit) operations.moveExistingLink(destination, "issue", moving)
                else operations.moveExistingLink(moving, "approver", destination)
                assertSame(tx, activeTransaction)
                assertRead(installed.open(this))
                assertReplaced(original, memberships())
                assertFailsWith<IllegalStateException> {
                    operations.moveExistingLink(load(ids[2]), "approver", destination)
                }
                val evidence = assertNotNull(operations.outcome).evidence
                if (commit) tx.commit() else tx.rollback()
                return evidence
            }
            val aborted = attempt(commit = false)
            read {
                assertEquals(original, memberships())
                assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, aborted) }
            }
            original to attempt(commit = true).also { assertEquals(aborted, it) }
        }

        open(params) {
            read {
                val rebound = assertNotNull(ExistingRelationshipMove.select(candidateCapture(types.reversed()), DNQ_RUNTIME))
                val installed = rebound.acquireOriginal(this)
                installed.verifyPersistedOutcome(this, witness)
                assertRead(installed.open(this))
                assertReplaced(original, memberships())
            }
        }
    }

    @Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
    private fun assertMaximumReplacementReceiptFits(installed: ExistingRelationshipMove.Installed) {
        val ids = Array(4) {
            jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical(Int.MAX_VALUE - it, Long.MAX_VALUE - it)
        }
        val receipt = installed.evidence("f".repeat(64), *ids)
        assertTrue(receipt.length <= ExistingRelationshipMove.MAX_RECEIPT_LENGTH)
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
        val selected = assertNotNull(ExistingRelationshipMove.select(capture, DNQ_RUNTIME))
        val local = ExistingRelationshipMove.selectOperationLocalGroups(capture)
        val forwardLabel = "folder_link"
        val backLabel = "documents_link"
        assertEquals(setOf(forwardLabel, backLabel), selected.edgeLabels)
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Document")
            schema.createVertexClass("Folder")
            selected.prepareNewStore(this)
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

        fun DatabaseSessionEmbedded.assertRead(operations: ExistingRelationshipMove.Operations) {
            assertSame(load(ids[4]), operations.linkedRow(load(ids[0]), "folder"))
            assertEquals(listOf(load(ids[1])), operations.linkedRows(load(ids[3]), "documents"))
            assertEquals(setOf(load(ids[0]), load(ids[2])), operations.linkedRows(load(ids[4]), "documents").toSet())
        }

        val (original, witness) = open(params) {
            val (scope, before) = read { local.acquireOriginal(this) to memberships() }
            val installed = assertNotNull(scope.legacyInstalled)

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
            val operations = installed.open(this)
            val records = fault.recordOperationsCount
            val refused = assertFailsWith<IllegalStateException> {
                operations.moveExistingLink(load(ids[0]), "folder", load(ids[4]))
            }
            assertContains(refused.message.orEmpty(), PARENT_TO_CHILD_FIELD)
            assertNull(operations.outcome)
            assertEquals(records, fault.recordOperationsCount)
            assertEquals(before, bags())
            fault.rollback()

            fun attempt(commit: Boolean): String {
                val tx = begin()
                val current = installed.open(this)
                assertSame(load(ids[3]), current.linkedRow(load(ids[0]), "folder"))
                assertFailsWith<IllegalArgumentException> { current.removeExistingLink(load(ids[0]), "folder", load(ids[3])) }
                current.moveExistingLink(load(ids[0]), "folder", load(ids[4]))
                assertSame(tx, activeTransaction)
                assertRead(installed.open(this))
                assertMoved(before, memberships())
                val outcome = assertNotNull(current.outcome)
                if (commit) tx.commit() else tx.rollback()
                return outcome.evidence
            }
            val aborted = attempt(commit = false)
            read {
                assertEquals(before, memberships())
                assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, aborted) }
            }
            before to attempt(commit = true)
        }

        val persisted = open(params) {
            val persisted = read {
                val installed = selected.acquireOriginal(this)
                installed.verifyPersistedOutcome(this, witness)
                assertRead(installed.open(this))
                memberships().also { assertMoved(original, it) }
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
                val installed = selected.acquireOriginal(this)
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
    fun newlyPreparedDirectedProjectBackfillsAtomicallyOnDisk() = withPreparationHierarchy {
        XdModel.registerNodes(BackfillIssue, Project)
        val declared = XdModel.captureMigrationDeclarations()
        val selected = ExistingRelationshipMove.selectPreparedDirected(declared, "Issue", "project", "Project")
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            init.commit()

            val tx = begin()
            val rows = List(5) { index ->
                (newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.memberships(): List<Map<Physical, Physical>> = ids.mapIndexed { index, id ->
            val vertex = load(id)
            assertEquals(index, vertex.getProperty<Int>("marker"))
            val field = if (index < 3) "out_project_link" else "in_project_link"
            vertex.bag(field)?.iterator()?.asSequence()?.associate {
                it.secondaryRid().key() to it.primaryRid().key()
            }.orEmpty()
        }

        fun assertAssigned(members: List<Map<Physical, Physical>>) {
            val project = ids[3]
            val first = members[0].getValue(project)
            val second = members[1].getValue(project)
            assertNotEquals(first, second)
            assertEquals(listOf(mapOf(project to first), mapOf(project to second), emptyMap(),
                mapOf(ids[0] to first, ids[1] to second), emptyMap()), members)
        }

        open(params) {
            read { assertNull(selected.acquirePreparedOrAbsent(this)) }
            val occupied = begin()
            load(ids[2]).setProperty("project_targetEntityId", "old undeclared helper")
            occupied.commit()
            read { assertFailsWith<IllegalStateException> { selected.acquirePreparedOrAbsent(this) } }
            val cleanup = begin()
            load(ids[2]).removeProperty<String>("project_targetEntityId")
            cleanup.commit()

            val preparation = begin()
            selected.prepareAbsentLink(this)
            schema.getClass("project_link").createIndex("project_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            preparation.commit()
        }

        val witness = open(params) {
            val installed = read {
                assertNotNull(selected.acquirePreparedOrAbsent(this)).also {
                    assertTrue(it.matchesPreparedLink("Issue", "project", "Project"))
                    assertFalse(it.matchesHistoricalLink("Issue", "project", "Project"))
                }
            }
            val empty = begin()
            val noop = installed.open(this)
            noop.assignPreparedLink("project", emptyList())
            assertNull(noop.outcome)
            assertFailsWith<IllegalStateException> { noop.assignPreparedLink("project", emptyList()) }
            assertEquals(0, empty.recordOperationsCount)
            empty.rollback()

            val dirty = begin()
            load(ids[2]).setProperty("marker", -1)
            assertFailsWith<IllegalStateException> { installed.open(this).assignPreparedLink("project", emptyList()) }
            dirty.rollback()

            fun attempt(commit: Boolean): String {
                val tx = begin()
                val operations = installed.open(this)
                val first = load(ids[0])
                val second = load(ids[1])
                val project = load(ids[3])
                assertFailsWith<IllegalArgumentException> {
                    operations.assignPreparedLink("project", listOf(first to project, first to load(ids[4])))
                }
                assertEquals(0, tx.recordOperationsCount)
                operations.assignPreparedLink("project", listOf(first to project, second to project))
                assertSame(tx, activeTransaction)
                val observer = installed.open(this)
                assertSame(project, observer.linkedRow(first, "project"))
                assertSame(project, observer.linkedRow(second, "project"))
                assertNull(observer.linkedRow(load(ids[2]), "project"))
                assertAssigned(memberships())
                val outcome = assertNotNull(operations.outcome)
                if (commit) tx.commit() else tx.rollback()
                return outcome.evidence
            }

            val aborted = attempt(commit = false)
            read {
                assertTrue(memberships().all { it.isEmpty() })
                assertNotNull(selected.acquirePreparedOrAbsent(this))
                assertFailsWith<IllegalStateException> { selected.acquireOriginal(this).verifyPersistedOutcome(this, aborted) }
            }
            attempt(commit = true).also { assertEquals(aborted, it) }
        }

        open(params) {
            read {
                val committed = selected.acquireOriginal(this)
                committed.verifyPersistedOutcome(this, witness)
                assertAssigned(memberships())
                assertFailsWith<IllegalStateException> { selected.acquirePreparedOrAbsent(this) }
            }
            val extra = begin()
            load(ids[2]).addEdge(load(ids[4]), "project_link")
            extra.commit()
        }

        open(params) {
            read {
                val committed = selected.acquireOriginal(this)
                val failure = assertFailsWith<IllegalStateException> { committed.verifyPersistedOutcome(this, witness) }
                assertContains(failure.message.orEmpty(), "Persisted prepared membership differs")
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
        val v2 = XdModel.captureMigrationDeclarations()
        val optional = ExistingRelationshipMove.selectPreparedDirected(v2, "Issue", "project", "Project")
        assertNull(ExistingRelationshipMove.selectRequiredDirectedTightening(v2, "Issue", "project", "Project"))
        XdModel.hierarchy.remove("Issue")
        XdModel.registerNode(RequiredProjectIssue)
        val v3 = XdModel.captureMigrationDeclarations()
        val transition = assertNotNull(ExistingRelationshipMove.selectRequiredDirectedTightening(v3, "Issue", "project", "Project"))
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
                (newVertex(if (index < 3) "Issue" else "Project") as VertexEntityImpl).apply {
                    setProperty("marker", index)
                }
            }
            rows[0].addEdge(rows[3], "project_link")
            rows[1].addEdge(rows[3], "project_link")
            tx.commit()
            rows.map { it.identity.key() }
        }

        fun DatabaseSessionEmbedded.memberships(): List<Map<Physical, Physical>> = snapshotDirected(ids, "project_link")
        fun DatabaseSessionEmbedded.outgoingBag() = schema.getClass("Issue").getProperty("out_project_link")
        val repaired = open(params) {
            read {
                val failure = assertFailsWith<IllegalStateException> { transition.acquireOriginal(this) }
                assertContains(failure.message.orEmpty(), "Missing required relationship on [Issue.out_project_link]")
                val missing = ids[2]
                assertContains(failure.message.orEmpty(), RecordId(missing.collection, missing.position).toString())
                assertEquals(0, activeTransaction.recordOperationsCount)
                val property = outgoingBag()
                assertEquals("0", property.min)
                assertFalse(property.isMandatory)
                assertFalse(property.isNotNull)
                assertTrue(memberships()[2].isEmpty())
            }
            val tx = begin()
            load(ids[2]).addEdge(load(ids[4]), "project_link")
            tx.commit()
            read { memberships() }
        }

        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
            fun <T> session(block: DatabaseSessionEmbedded.() -> T): T = manager.open("move", "admin", "password").use(block)
            fun coverage() = session { read { assertNotNull(transition.acquireOriginal(this)) } }

            val stale = coverage()
            session {
                val drift = begin()
                outgoingBag().setMax("2")
                drift.commit()

                val refuse = begin()
                assertContains(assertFailsWith<IllegalStateException> { stale.tighten(this) }
                    .message.orEmpty(), "Incompatible outgoing bounds")
                assertEquals("0", outgoingBag().min)
                assertFalse(outgoingBag().isMandatory)
                assertFalse(outgoingBag().isNotNull)
                refuse.rollback()

                val restore = begin()
                outgoingBag().setMax("1")
                restore.commit()
            }

            val proved = coverage()
            session {
                val tightening = begin()
                proved.tighten(this)
                assertEquals(0, tightening.recordOperationsCount)
                tightening.commit()
            }
        }

        open(params) {
            read {
                assertNull(transition.acquireOriginal(this))
                val required = transition.verifyRequired(this)
                val property = outgoingBag()
                assertEquals("1", property.min)
                assertEquals("1", property.max)
                assertTrue(property.isMandatory && property.isNotNull)
                assertEquals(repaired, memberships())
                val operations = required.open(this)
                assertSame(load(ids[3]), operations.linkedRow(load(ids[0]), "project"))
                assertSame(load(ids[4]), operations.linkedRow(load(ids[2]), "project"))
            }
        }
    }

    @Test
    fun directPreparedBackfillFinalizesRequiredLayoutAndReceiptInTheSameDiskWriter() = withPreparationHierarchy {
        XdModel.registerNodes(RequiredProjectIssue, Project)
        val transition = assertNotNull(ExistingRelationshipMove.selectRequiredDirectedTightening(
            XdModel.captureMigrationDeclarations(), "Issue", "project", "Project",
        ))
        val scripts = ScalarMigrationScripts(listOf(MigrationScript("batch") { error("Native control does not run scripts") }))
        val params = params()
        val ids = open(params, create = true) {
            val init = begin()
            schema.createVertexClass("Issue")
            schema.createVertexClass("Project")
            ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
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

        fun DatabaseSessionEmbedded.memberships() = snapshotDirected(ids, "project_link")
        fun DatabaseSessionEmbedded.bounds() = schema.getClass("Issue").getProperty("out_project_link").let {
            listOf(it.min, it.max, it.isMandatory, it.isNotNull)
        }
        val optionalBounds = listOf("0", "1", false, false)
        val requiredBounds = listOf("1", "1", true, true)
        val targets = listOf(3, 3, 4)
        fun assertAssigned(bags: List<Map<Physical, Physical>>) {
            val edges = targets.mapIndexed { source, target -> bags[source].getValue(ids[target]) }
            assertEquals(3, edges.toSet().size)
            assertEquals(listOf(mapOf(ids[3] to edges[0]), mapOf(ids[3] to edges[1]), mapOf(ids[4] to edges[2]),
                mapOf(ids[0] to edges[0], ids[1] to edges[1]), mapOf(ids[2] to edges[2])), bags)
        }

        open(params) {
            read { assertNull(transition.acquirePreparedOrAbsent(this)) }
            val prep = begin()
            transition.prepareAbsentLink(this)
            schema.getClass("project_link").createIndex("project_link_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
            prep.commit()
        }

        fun DatabaseSessionEmbedded.assertOptionalAndPending() {
            assertEquals(optionalBounds, bounds())
            assertTrue(memberships().all { it.isEmpty() })
            val history = scripts.readState(this)
            assertEquals(listOf("batch"), history.pendingIds)
            assertNull(history.relationshipReceipt)
            assertNotNull(transition.acquirePreparedOrAbsent(this))
        }

        open(params) {
            val installed = read { assertNotNull(transition.acquirePreparedOrAbsent(this)) }
            val incomplete = begin()
            val operations = installed.open(this)
            assertContains(assertFailsWith<IllegalStateException> {
                operations.assignPreparedLink("project", listOf(load(ids[0]) to load(ids[3])))
            }.message.orEmpty(), "Missing required relationship on [Issue.out_project_link]")
            assertNull(operations.outcome)
            assertEquals(optionalBounds, bounds())
            incomplete.rollback()
            read { assertOptionalAndPending() }
        }

        fun attempt(commit: Boolean): Pair<ExistingRelationshipMove.Outcome, String> = open(params) {
            val installed = read { assertNotNull(transition.acquirePreparedOrAbsent(this)) }
            val tx = begin()
            val history = tx.query("select from ${ScalarMigrationScripts.HISTORY_CLASS}").use {
                it.next().asEntity() as EntityImpl
            }
            val operations = installed.open(this)
            operations.assignPreparedLink("project", targets.mapIndexed { source, target ->
                load(ids[source]) to load(ids[target])
            })
            assertEquals(optionalBounds, bounds())
            val observer = installed.open(this)
            assertSame(load(ids[4]), observer.linkedRow(load(ids[2]), "project"))
            val pending = assertNotNull(operations.outcome)
            val finalized = transition.finalizePrepared(this, pending)
            assertSame(tx, activeTransaction)
            assertEquals(requiredBounds, bounds())
            assertAssigned(memberships())

            // Exercise the same native receipt and completion writes the runner does after finalization.
            history.setProperty("pendingRelationshipReceipt", finalized.evidence)
            checkNotNull(history.getEmbeddedSet<Any?>("completedIds")).add("batch")
            if (commit) tx.commit() else tx.rollback()
            finalized to pending.evidence
        }

        val (aborted, _) = attempt(commit = false)
        open(params) {
            read {
                assertOptionalAndPending()
                assertFailsWith<IllegalStateException> { transition.verifyFinalizedReceipt(this, aborted.evidence) }
            }
        }

        val (committed, oldReceipt) = attempt(commit = true)
        open(params) {
            read {
                assertNull(transition.acquireOriginal(this))
                assertEquals(requiredBounds, bounds())
                assertAssigned(memberships())
                val history = scripts.readState(this)
                assertEquals(emptyList(), history.pendingIds)
                assertEquals(committed.evidence, history.relationshipReceipt)
                transition.verifyFinalizedReceipt(this, assertNotNull(history.relationshipReceipt))
                committed.verifyPersisted(this)
                assertFailsWith<IllegalArgumentException> { transition.verifyFinalizedReceipt(this, oldReceipt) }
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
                val view = assertNotNull(proved.legacyInstalled).open(this)
                assertSame(load(ids[3]), view.linkedRow(load(ids[0]), "project"))
                assertSame(load(ids[3]), view.linkedRow(load(ids[1]), "project"))
                assertNull(view.linkedRow(load(ids[2]), "project"))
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
        val committed = open(params) {
            val proofs = read {
                labels.zip(listOf("Project", "Reviewer")).map { (name, type) ->
                    val intent = MigrationHistoricalDirectedLink("Issue", name, type)
                    val plan = assertNotNull(ExistingRelationshipMove.selectIndependentDirected(capture, intent))
                    assertNotNull(plan.acquireOriginal(this).operation)
                }
            }
            val tx = begin()
            val moving = load(ids[0])
            val facts = proofs.mapIndexed { index, proof ->
                proof.open(this).let { op ->
                    op.moveExistingLink(moving, labels[index], load(ids[if (index == 0) 5 else 3]))
                    assertNotNull(op.outcome).evidence.split(':')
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
            tx.commit()
            (listOf("1-two-directed-moves") + facts.flatMap { parts ->
                parts.subList(1, 7).map { it.toLong().toString(36) }
            } + HexFormat.of().formatHex(digest.digest())).joinToString(":")
        }
        assertTrue(pair.isOperationLocalReceipt(committed))
        val unchangedReviewer = open(params) {
            val (installed, preserved) = read {
                pair.verifyOperationLocalReceipt(this, committed)
                assertMoved("reviewer_link", 2, baseline.first, bags("reviewer_link", 2))
                assertMoved("project_link", 4, baseline.second, bags("project_link", 4))
                val project = assertNotNull(ExistingRelationshipMove.selectIndependentDirected(capture,
                    MigrationHistoricalDirectedLink("Issue", "project", "Project")))
                assertNotNull(project.acquireOriginal(this).operation) to bags("reviewer_link", 2)
            }
            val tx = begin()
            installed.open(this).moveExistingLink(load(ids[0]), "project", load(ids[4]))
            tx.commit()
            preserved
        }
        open(params) {
            read {
                assertEquals(unchangedReviewer, bags("reviewer_link", 2))
                assertContains(assertFailsWith<IllegalStateException> {
                    pair.verifyOperationLocalReceipt(this, committed)
                }.message.orEmpty(), "does not match both installed moves")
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
        val original = assertNotNull(ExistingRelationshipMove.selectIndependentDirected(capture(4), null))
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
            assertNull(scope.legacyInstalled)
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
            assertNull(scope.legacyInstalled)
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
