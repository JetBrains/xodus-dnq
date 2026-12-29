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

import com.jetbrains.youtrackdb.api.DatabaseType.MEMORY
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.EndpointDeclaration
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.migration.MigrationCreation
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.optionalOne
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.RelationshipWork
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AbsentRelationshipScalingTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val projectLink = directed(optionalOne(ISSUE, NAME), PROJECT)
    private val groups = RelationshipPlan.create(candidateCapture(listOf(
        TypeDeclaration(ISSUE, false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(DeclarationPropertyId(ISSUE, NAME), NAME, null, PROJECT, null, null,
                _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration(PROJECT, false, emptyList(), NATURAL),
    )))

    @Test
    fun newTemporaryFanoutUsesPendingPairsInsteadOfScanningTheGrowingBag() {
        RelationshipCandidateStore(folder.newFolder(), MEMORY).open {
            candidateWrite { seed(1) }
            candidateWrite(commit = false) {
                val work = RelationshipWork()
                val scope = groups.acquireOriginal(this)
                val ops = scope.open(this, work)
                val rows = MigrationCreation(this, scope, ops, null)
                val links = directed(zeroOrMany("Staging", "peers"), "Staging")
                val source = rows.create("Staging")
                val targets = List(64) { rows.create("Staging") }
                for (target in targets) ops.addLink(links, source, target)
                ops.addLink(links, source, targets.first())
                ops.removeLink(links, source, targets.last())
                ops.removeLink(links, source, targets.last())
                assertEquals(0L, work.bagPairs, "Point edits scanned the temporary collection")
                assertEquals(targets.dropLast(1).toSet(), ops.linkedRows(links, source).toSet())
                ops.finish()
                rows.finish()
            }
        }
    }

    @Test
    fun absentReadsAndLayoutCreationStayLocalWithOrWithoutAnAssignment() {
        val sizes = System.getenv("DNQ_BACKFILL_SIZES")?.split(',')?.map { it.trim().toInt() } ?: listOf(100, 200, 400)
        for (size in sizes) {
            require(size > 0) { "DNQ_BACKFILL_SIZES must contain positive row counts" }
            RelationshipCandidateStore(folder.newFolder(), MEMORY).open {
                candidateWrite { seed(size) }
                fun attempt(lastMatch: Boolean) {
                    candidateWrite(commit = lastMatch) {
                        val work = RelationshipWork()
                        val ops = groups.acquireOriginal(this).open(this, work)
                        var reads = 0
                        var last: VertexEntityImpl? = null
                        query("select from $ISSUE order by localEntityId").use { rows ->
                            rows.vertexStream().iterator().forEachRemaining {
                                val issue = it as VertexEntityImpl
                                assertNull(ops.linkedRow(projectLink, issue))
                                reads++
                                last = issue
                            }
                        }
                        assertEquals(size, reads)
                        assertEquals(0L, work.bagPairs, "Absent reads opened existing BAGs")
                        assertEquals(0L, work.peerVisits, "Absent reads inspected peer memberships")
                        assertAbsent()
                        val source = assertNotNull(last)
                        if (lastMatch) {
                            ops.setLink(projectLink, source, candidateRow(PROJECT, "p$size"))
                        }
                        ops.finish()
                        assertEquals(if (lastMatch) 1L else 0L, work.operations)
                        assertNotNull(schema.getClass(LABEL))
                        val scenario = if (lastMatch) "last-match" else "no-match"
                        println("R15 scenario=$scenario N=$size bagPairs=${work.bagPairs} peerVisits=${work.peerVisits}")
                        if (lastMatch) {
                            assertTrue(work.bagPairs <= 8 && work.peerVisits <= 8, "Unexpected work for one assignment")
                        } else {
                            assertEquals(0L, work.bagPairs)
                            assertEquals(0L, work.peerVisits)
                            assertNull(source.bag("out_$LABEL"))
                        }
                    }
                }

                attempt(lastMatch = false)
                candidateRead { assertAbsent() }
                attempt(lastMatch = true)
                candidateRead {
                    val source = candidateRow(ISSUE, "i$size")
                    val target = candidateRow(PROJECT, "p$size")
                    val out = assertNotNull(source.bag("out_$LABEL")).iterator().asSequence().single()
                    val incoming = assertNotNull(target.bag("in_$LABEL")).iterator().asSequence().single()
                    assertEquals(target.identity, out.secondaryRid())
                    assertEquals(source.identity, incoming.secondaryRid())
                    assertEquals(out.primaryRid(), incoming.primaryRid())
                }
            }
        }
    }

    private fun DatabaseSessionEmbedded.seed(size: Int) {
        candidateClass(ISSUE, 1)
        candidateClass(PROJECT, 2)
        for (id in 1..size) {
            candidateVertex(ISSUE, id.toLong(), "i$id")
            candidateVertex(PROJECT, id.toLong(), "p$id")
        }
    }

    private fun DatabaseSessionEmbedded.assertAbsent() {
        assertNull(schema.getClass(LABEL))
        assertNull(schema.getClass(ISSUE).getProperty("out_$LABEL"))
        assertNull(schema.getClass(PROJECT).getProperty("in_$LABEL"))
    }

    private companion object {
        const val ISSUE = "Issue"
        const val PROJECT = "Project"
        const val NAME = "project"
        const val LABEL = "Issue__project_link"
    }
}
