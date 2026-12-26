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

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipWriterGuardTest {
    @Rule @JvmField val folder = TemporaryFolder()
    private val property = DeclarationPropertyId("Base", "links")
    private val slot = LinkSlotId("Base", "links")
    private val address = IndexFieldAddress("Derived", 0, 0)
    private val capture = candidateCapture(listOf(
        TypeDeclaration("Base", false, emptyList(), NATURAL, endpoints = listOf(
            EndpointDeclaration(property, "peer", null, "Target", null, null, _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
        TypeDeclaration("Derived", false, listOf("Base"), NATURAL, indexes = listOf(
            IndexDeclaration("Derived", listOf(IndexFieldDeclaration("peer", false))))),
        TypeDeclaration("Target", false, emptyList(), NATURAL)
    ), mapOf(address to slot))
    private val relationships = listOf(RelationshipSchemaSelection(property, slot))

    @Test fun inheritedOrLocalScalarDoesNotCompeteWithTheIndexedEdge() {
        for (owner in listOf("Base", "Derived")) RelationshipCandidateStore(folder.newFolder(), DISK).open {
            candidateWrite {
                candidateSetup(capture, relationships)
                schema.getClass(owner).createProperty(SCALAR, STRING)
                val source = candidateVertex("Derived", 1, "source")
                source.setProperty(SCALAR, "independent")
                val target = candidateVertex("Target", 2, "target")
                source.addEdge(target, EDGE).setProperty("marker", "original")
            }
            val original = candidateWrite {
                val id = candidateRecord(EDGE, "original").identity
                val before = activeTransaction.mutationVersion
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, relationships, setOf(address))
                assertEquals(listOf(2L), view.targets(candidateRow("Derived", "source"), slot).map { it.localId })
                assertEquals(before, activeTransaction.mutationVersion)
                id
            }
            candidateRead {
                val source = candidateRow("Derived", "source")
                val target = candidateRow("Target", "target")
                assertEquals(original, candidateRecord(EDGE, "original").identity)
                assertEquals("independent", source.getProperty<String>(SCALAR))
                val adjacency = assertNotNull(schema.getClass("Derived").getProperty("out_$EDGE"))
                assertEquals("Base", adjacency.ownerClass.name)
                assertEquals(EDGE, adjacency.linkedClass.name)
                assertCandidateGraph(capture, relationships, CandidateEdge(EDGE, source.identity, target.identity))
            }
        }
    }

    @Test fun repeatedTargetsRemoveExactlyTheirOwnOccurrencesAndNativeFailureEscapesToCaller() {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateSetup(capture, relationships)
                val source = candidateVertex("Derived", 1, "source")
                val first = candidateVertex("Target", 1, "first")
                val keep = candidateVertex("Target", 2, "keep")
                for ((i, target) in listOf(first, keep, first).withIndex()) {
                    source.addEdge(target, EDGE).setProperty("marker", "e$i")
                }
            }
            candidateWrite {
                val source = candidateRow("Derived", "source")
                val first = candidateRow("Target", "first")
                val removed = setOf(candidateRecord(EDGE, "e0").identity, candidateRecord(EDGE, "e2").identity)
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, relationships, setOf(address))
                val changes = YouTrackDbRelationshipWriter(this).apply(YouTrackDbRelationshipEditPlan.remove(view, source, slot, first))
                assertEquals(removed, changes.removals.map { it.rid }.toSet())
                assertEquals(listOf(2L), view.targets(source, slot).map { it.localId })
            }
            candidateRead {
                val source = candidateRow("Derived", "source")
                val first = candidateRow("Target", "first")
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, relationships, setOf(address))
                val plan = YouTrackDbRelationshipEditPlan.add(view, source, slot, first)
                val failure = assertFailsWith<DatabaseException> { YouTrackDbRelationshipWriter(this).apply(plan) }
                assertContains(failure.message.orEmpty(), "read-only")
            }
        }
        store.open(create = false) {
            candidateRead {
                val source = candidateRow("Derived", "source")
                val keep = candidateRow("Target", "keep")
                assertCandidateGraph(capture, relationships, CandidateEdge(EDGE, source.identity, keep.identity))
            }
        }
    }

    private companion object {
        const val EDGE = "Base__peer_link"
        const val SCALAR = "peer_targetEntityId"
    }
}
