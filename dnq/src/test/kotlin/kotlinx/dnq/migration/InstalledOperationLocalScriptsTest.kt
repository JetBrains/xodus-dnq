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
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.PreparationNoStore
import kotlinx.dnq.RelationshipCandidateStore
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.candidateCapture
import kotlinx.dnq.candidateClass
import kotlinx.dnq.candidateRead
import kotlinx.dnq.candidateVertex
import kotlinx.dnq.candidateWrite
import kotlinx.dnq.util.ExistingRelationshipMove
import kotlinx.dnq.util.RelationshipLabelLayout.DNQ_RUNTIME
import kotlinx.dnq.util.bag
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.withPreparationHierarchy
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

class InstalledOperationLocalScriptsTest {
    @Rule @JvmField val disk = historicalDisk()

    private val project = MigrationHistoricalDirectedLink("Issue", "project", "Project")
    private val intermediate = MigrationIntermediateScalar(project.owner, TOKEN, String::class)
    private val projectType = TypeDeclaration(project.target, false, emptyList(), NATURAL)
    private val installed = candidateCapture(listOf(
        TypeDeclaration(project.owner, false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId(project.owner, project.name), project.name, null, project.target,
                null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        projectType,
    ))
    class Issue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Issue>(storeContainer = PreparationNoStore)
        var projectDisplay by xdRequiredStringProp(indexed = false)
    }

    class Project(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Project>(storeContainer = PreparationNoStore)
    }

    @Test
    fun omittedInstalledLinkAndIntermediateScalarShareTheWriterWithoutAReceipt() = withPreparationHierarchy {
        XdModel.registerNode(Issue)
        XdModel.registerNode(Project)
        val desired = XdModel.captureModelDeclarations()
        val seedLink = assertNotNull(ExistingRelationshipMove.select(installed, DNQ_RUNTIME))
        val store = RelationshipCandidateStore(disk.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateClass(project.owner, 1)
                candidateClass(project.target, 2)
                seedLink.prepareNewStore(this)
                schema.getClass(LABEL).createIndex("${LABEL}_in_out_unique", UNIQUE, "in", "out")
                ScalarMigrationScripts(emptyList()).initializeNewDatabase(this)
            }
            candidateWrite {
                val source = candidateVertex(project.owner, 1)
                val before = candidateVertex(project.target, 1)
                candidateVertex(project.target, 2)
                candidateVertex(project.target, 3)
                source.addEdge(before, LABEL)
            }
        }

        val produce = MigrationScript(PRODUCE, produces = intermediate) {
            val source = rows(project.owner).single()
            source.writeIntermediate(intermediate, "project-2")
            source.setLink(project, rows(project.target).single { it.localId == 2L })
        }
        var caught: Throwable? = null
        fun consume(reject: Boolean) = MigrationScript(CONSUME, consumes = intermediate) {
            val source = rows(project.owner).single()
            assertEquals(2L, assertNotNull(source.linkedRow(project)).localId)
            source.writeText(DISPLAY, source.requireIntermediate(intermediate))
            source.setLink(project, rows(project.target).single { it.localId == 3L })
            assertEquals(3L, assertNotNull(source.linkedRow(project)).localId)
            if (reject) caught = assertNotNull(runCatching { source.linkedRow(project.copy(name = "different")) }.exceptionOrNull())
        }
        val scripts = ScalarMigrationScripts(listOf(produce, consume(false)))
        val ids = listOf(PRODUCE, CONSUME)
        val aborted = assertFails {
            store.open(create = false) {
                val (scope, plan) = candidateRead {
                    ExistingRelationshipMove.acquireInstalledOperationLocal(desired, this) to
                        ScalarSchemaMigration.preflight(desired, this, historical = scripts.readState(this).intermediates)
                }
                candidateWrite { plan.prepare(this) }
                candidateWrite {
                    ScalarMigrationScripts(listOf(produce, consume(true))).runPending(this, plan.writableFields, operationLocalLink = scope)
                }
            }
        }
        assertSame(caught ?: throw aborted, aborted)

        store.open(create = false) {
            val (scope, plan) = candidateRead {
                assertStored(1L, expectedScalar = null)
                val state = scripts.readState(this)
                assertEquals(ids, state.pendingIds)
                assertNull(state.relationshipReceipt)
                ExistingRelationshipMove.acquireInstalledOperationLocal(desired, this) to
                    ScalarSchemaMigration.preflight(desired, this, historical = state.intermediates)
            }
            candidateWrite {
                val tx = activeTransaction
                assertNull(scripts.runPending(this, plan.writableFields, operationLocalLink = scope))
                assertSame(tx, activeTransaction)
                assertEquals(emptyList(), scripts.pendingIds(this))
                plan.finalizeSchema(this)
            }
        }
        store.open(create = false) {
            candidateRead {
                assertStored(3L, "project-2")
                val state = scripts.readState(this)
                assertEquals(emptyList(), state.pendingIds)
                assertNull(state.relationshipReceipt)
                val property = schema.getClass(project.owner).getProperty(DISPLAY)
                assertTrue(property.isMandatory && property.isNotNull)
            }
            val replay = ScalarMigrationScripts(listOf(
                MigrationScript(PRODUCE, produces = intermediate) { fail("producer replayed") },
                MigrationScript(CONSUME, consumes = intermediate) { fail("consumer replayed") },
            ))
            candidateWrite { assertNull(replay.runPending(this, emptyMap())) }
        }
    }

    private fun DatabaseSessionEmbedded.assertStored(expectedTarget: Long, expectedScalar: String?) {
        val source = activeTransaction.query("select from ${project.owner}").use {
            it.entityStream().iterator().asSequence().single() as VertexEntityImpl
        }
        val peer = assertNotNull(source.bag("out_$LABEL")).iterator().asSequence().single().secondaryRid()
        assertEquals(expectedTarget, activeTransaction.loadVertex(peer).getProperty<Long>("localEntityId"))
        assertEquals(expectedScalar, source.getProperty<String>(TOKEN))
        assertEquals(expectedScalar, source.getProperty<String>(DISPLAY))
    }

    private companion object {
        const val LABEL = "project_link"
        const val TOKEN = "projectToken"
        const val DISPLAY = "projectDisplay"
        const val PRODUCE = "produce-project-token"
        const val CONSUME = "consume-project-token"
    }
}
