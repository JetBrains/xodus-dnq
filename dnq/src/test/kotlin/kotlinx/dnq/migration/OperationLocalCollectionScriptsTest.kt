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
package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.UNIQUE
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.PreparationNoStore
import kotlinx.dnq.RelationshipCandidateStore
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.candidateClass
import kotlinx.dnq.candidateRead
import kotlinx.dnq.candidateRow
import kotlinx.dnq.candidateVertex
import kotlinx.dnq.candidateWrite
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.bag
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.withPreparationHierarchy
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class OperationLocalCollectionScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    class Issue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Issue>(storeContainer = PreparationNoStore)
        val watchers by xdLink0_N(Watcher)
        val project by xdLink0_1(Project)
    }

    class Watcher(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Watcher>(storeContainer = PreparationNoStore)
    }

    class Project(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Project>(storeContainer = PreparationNoStore)
    }

    @Test
    fun typedCollectionAndSingletonSharePendingReadsAndCaughtRefusal() = withPreparationHierarchy {
        XdModel.registerNode(Issue)
        XdModel.registerNode(Watcher)
        XdModel.registerNode(Project)
        val groups = assertNotNull(ExistingRelationshipMove.selectOperationLocalGroups(XdModel.captureModelDeclarations()))
        val watchers = MigrationLinkCollection("Issue", "watchers", "Watcher")
        val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass(watchers.owner, 1)
                candidateClass(watchers.target, 2)
                candidateClass(project.target, 3)
                groups.prepareNewStore(this)
                for (label in listOf(WATCHERS, PROJECT)) {
                    schema.getClass(label).createIndex("${label}_in_out_unique", UNIQUE, "in", "out")
                }
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
            candidateWrite {
                val source = candidateVertex(watchers.owner, 1, "issue")
                val old = candidateVertex(watchers.target, 1, "old")
                candidateVertex(watchers.target, 2, "new")
                val p = candidateVertex(project.target, 1, "p")
                candidateVertex(project.target, 2, "q")
                source.addEdge(old, WATCHERS)
                source.addEdge(p, PROJECT)
            }
        }
        val add = MigrationScript(ADD) {
            val source = rows(watchers.owner).single()
            assertEquals(listOf(1L), source.linkedRows(watchers).map { it.localId })
            source.addLink(watchers, rows(watchers.target).single { it.localId == 2L })
            source.setLink(project, rows(project.target).single { it.localId == 2L })
        }
        var caught: Throwable? = null
        fun remove(reject: Boolean) = MigrationScript(REMOVE) {
            val source = rows(watchers.owner).single()
            val pending = source.linkedRows(watchers)
            assertEquals(listOf(1L, 2L), pending.map { it.localId }.sorted())
            assertEquals(2L, assertNotNull(source.linkedRow(project)).localId)
            source.removeLink(watchers, pending.single { it.localId == 1L })
            assertEquals(listOf(2L), source.linkedRows(watchers).map { it.localId })
            if (reject) caught = assertNotNull(runCatching { source.linkedRows(watchers.copy(name = "different")) }.exceptionOrNull())
        }
        val success = ScalarMigrationScripts(listOf(add, remove(false)))
        val failure = assertFails {
            store.open(create = false) {
                val scope = candidateRead { groups.acquireOriginal(this) }
                candidateWrite {
                    ScalarMigrationScripts(listOf(add, remove(true))).runPending(this, emptyMap(), operationLocalLink = scope)
                }
            }
        }
        assertSame(caught ?: throw failure, failure)

        store.open(create = false) {
            val scope = candidateRead {
                assertMember(WATCHERS, "old")
                assertMember(PROJECT, "p")
                val history = success.readState(this)
                assertEquals(listOf(ADD, REMOVE), history.pendingIds)
                assertNull(history.relationshipReceipt)
                groups.acquireOriginal(this)
            }
            candidateWrite {
                val tx = activeTransaction
                assertNull(success.runPending(this, emptyMap(), operationLocalLink = scope))
                assertSame(tx, activeTransaction)
            }
        }
        store.open(create = false) {
            candidateRead {
                assertMember(WATCHERS, "new")
                assertMember(PROJECT, "q")
                val history = success.readState(this)
                assertEquals(emptyList(), history.pendingIds)
                assertNull(history.relationshipReceipt)
            }
        }
    }

    private fun DatabaseSessionEmbedded.assertMember(label: String, marker: String) {
        val source = candidateRow("Issue", "issue")
        val peer = assertNotNull(source.bag("out_$label")).iterator().asSequence().single().secondaryRid()
        assertEquals(marker, activeTransaction.loadVertex(peer).getProperty<String>("marker"))
    }

    private companion object {
        const val WATCHERS = "watchers_link"
        const val PROJECT = "project_link"
        const val ADD = "add-watcher"
        const val REMOVE = "remove-watcher"
    }
}
