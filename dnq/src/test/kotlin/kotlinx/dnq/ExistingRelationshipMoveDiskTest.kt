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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.UndirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.migration.historicalDisk
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.YouTrackDbRelationshipSchemaPreparation
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class ExistingRelationshipMoveDiskTest {
    @Rule @JvmField val disk = historicalDisk()

    private val project = DeclarationPropertyId("Issue", "projectRef")
    private val issues = DeclarationPropertyId("Project", "issueList")
    private val capture = candidateCapture(listOf(
        TypeDeclaration("Issue", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(project, "project", "project", "Project", issues, "issues", _0_1,
                UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Project", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(issues, "issues", "issues", "Issue", project, "project", _0_n,
                UndirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
    ))
    private val selection = assertNotNull(ExistingRelationshipMove.select(capture))
    private val forward = "Issue__project_link"
    private val back = "Project__issues_link"

    @Test
    fun moveReadsOwnWritesAndPreservesBothRolesOnAbortAndReopen() {
        val params = params()
        val ids = open(params, create = true) {
            begin().also { tx ->
                schema.createVertexClass("Issue")
                schema.createVertexClass("Project")
                YouTrackDbRelationshipSchemaPreparation(capture, selection.selections).prepareNewStore(this)
                tx.commit()
            }
            val tx = begin()
            val vertices = listOf("Issue", "Issue", "Issue", "Issue", "Project", "Project").map {
                newVertex(it) as VertexEntityImpl
            }
            for ((from, to) in listOf(0 to 4, 1 to 4, 2 to 5)) {
                vertices[from].addEdge(vertices[to], forward)
                vertices[to].addEdge(vertices[from], back)
            }
            tx.commit()
            vertices.map { it.identity.key() }
        }
        val (before, witness) = open(params) {
            val (installed, original) = read {
                selection.acquireOriginal(this) to snapshot(ids)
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
                assertEquals(0, tx.recordOperationsCount)
                assertEquals(original, snapshot(ids))

                operations.moveExistingLink(issue, "project", newProject)
                assertSame(tx, activeTransaction)
                // A fresh consumer must see the pending edge overlay, not the pre-move snapshot.
                val later = installed.open(this)
                assertSame(newProject, later.linkedRow(issue, "project"))
                assertEquals(listOf(oldMember), later.linkedRows(oldProject, "issues"))
                assertEquals(setOf(newMember, issue), later.linkedRows(newProject, "issues").toSet())
                assertPreserved(ids, original, snapshot(ids))
                if (commit) {
                    witness = assertNotNull(operations.outcome).evidence
                    tx.commit()
                } else {
                    val abortedWitness = assertNotNull(operations.outcome).evidence
                    tx.rollback()
                    read {
                        assertEquals(original, snapshot(ids))
                        assertFailsWith<IllegalStateException> { installed.verifyPersistedOutcome(this, abortedWitness) }
                    }
                }
            }
            original to assertNotNull(witness)
        }
        open(params) {
            read {
                val installed = selection.acquireOriginal(this)
                installed.verifyPersistedOutcome(this, witness)
                val operations = installed.open(this)
                val (issue, oldMember, newMember, _, oldProject) = ids.map { load(it) }
                val newProject = load(ids[5])
                assertSame(newProject, operations.linkedRow(issue, "project"))
                assertEquals(listOf(oldMember), operations.linkedRows(oldProject, "issues"))
                assertEquals(setOf(newMember, issue), operations.linkedRows(newProject, "issues").toSet())
                assertPreserved(ids, before, snapshot(ids))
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

    private fun DatabaseSessionEmbedded.snapshot(ids: List<Physical>): List<Bags> = ids.mapIndexed { index, id ->
        val vertex = load(id)
        fun members(field: String) = vertex.bag(field)?.iterator()?.asSequence()?.associate {
            it.secondaryRid().key() to it.primaryRid().key()
        }.orEmpty()
        if (index < 4) Bags(members("out_$forward"), members("in_$back"))
        else Bags(members("out_$back"), members("in_$forward"))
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
