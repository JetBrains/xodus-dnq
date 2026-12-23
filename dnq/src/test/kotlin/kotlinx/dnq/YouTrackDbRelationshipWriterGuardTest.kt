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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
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
    private val indexed = listOf(RelationshipSchemaSelection(property, slot, setOf(address)))

    @Test fun incompatibleInstalledHelperCannotDiscardTheOldEdgeOrRewriteItsHelper() {
        for (fault in listOf("owner", "TYPE", "REFERENT")) RelationshipCandidateStore(folder.newFolder(), DISK).open {
            candidateWrite {
                candidateSetup(capture, relationships)
                val owner = schema.getClass(if (fault == "owner") "Base" else "Derived")
                if (fault == "TYPE") owner.createProperty(HELPER, STRING)
                else owner.createProperty(HELPER, LINKBAG, schema.getClass(if (fault == "REFERENT") "V" else "Target"))
                val source = candidateVertex("Derived", 1, "source")
                val target = candidateVertex("Target", 2, "target")
                source.addEdge(target, EDGE).setProperty("marker", "original")
                if (fault == "TYPE") source.setProperty(HELPER, "existing")
                else source.setProperty(HELPER, LinkBag(this).apply { add(target.identity) })
            }
            val original = candidateWrite {
                val source = candidateRow("Derived", "source")
                val id = candidateRecord(EDGE, "original").identity
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, indexed)
                val before = activeTransaction.mutationVersion
                val rejection = assertFailsWith<IllegalStateException> {
                    YouTrackDbRelationshipWriter(this).apply(YouTrackDbRelationshipEditPlan.clear(view, source, slot))
                }
                assertContains(rejection.message.orEmpty(), fault)
                assertContains(rejection.message.orEmpty(), HELPER)
                assertEquals(before, activeTransaction.mutationVersion)
                id
            }
            candidateRead {
                val source = candidateRow("Derived", "source")
                val target = candidateRow("Target", "target")
                assertEquals(original, candidateRecord(EDGE, "original").identity)
                assertCandidateGraph(capture, relationships, CandidateEdge(EDGE, source.identity, target.identity))
                val value = source.rawEntries.single { it.key == HELPER }.value.value
                if (fault == "TYPE") assertEquals("existing", value)
                else {
                    val pair = assertIs<LinkBag>(value).iterator().asSequence().single()
                    assertEquals(target.identity to target.identity, pair.primaryRid() to pair.secondaryRid())
                }
            }
        }
    }

    @Test fun repeatedTargetsRemoveExactlyTheirOwnOccurrencesAndNativeFailureEscapesToCaller() {
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            candidateWrite {
                candidateSetup(capture, relationships)
                schema.getClass("Derived").createProperty(HELPER, LINKBAG, schema.getClass("Target"))
                val source = candidateVertex("Derived", 1, "source")
                val first = candidateVertex("Target", 1, "first")
                val keep = candidateVertex("Target", 2, "keep")
                val bag = LinkBag(this)
                for ((i, target) in listOf(first, keep, first).withIndex()) {
                    source.addEdge(target, EDGE).setProperty("marker", "e$i")
                    bag.add(target.identity)
                }
                source.setProperty(HELPER, bag)
            }
            candidateWrite {
                val source = candidateRow("Derived", "source")
                val first = candidateRow("Target", "first")
                val removed = setOf(candidateRecord(EDGE, "e0").identity, candidateRecord(EDGE, "e2").identity)
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, indexed)
                val changes = YouTrackDbRelationshipWriter(this).apply(YouTrackDbRelationshipEditPlan.remove(view, source, slot, first))
                assertEquals(removed, changes.removals.map { it.rid }.toSet())
                assertEquals(listOf(2L), view.targets(source, slot).map { it.localId })
            }
            candidateRead {
                val source = candidateRow("Derived", "source")
                val first = candidateRow("Target", "first")
                val view = YouTrackDbBoundRelationshipView.prepare(this, capture, indexed)
                val plan = YouTrackDbRelationshipEditPlan.add(view, source, slot, first)
                val failure = assertFailsWith<DatabaseException> { YouTrackDbRelationshipWriter(this).apply(plan) }
                assertContains(failure.message.orEmpty(), "read-only")
            }
        }
        store.open(create = false) {
            candidateRead {
                val source = candidateRow("Derived", "source")
                val keep = candidateRow("Target", "keep")
                assertCandidateGraph(capture, indexed, CandidateEdge(EDGE, source.identity, keep.identity, HELPER))
            }
        }
    }

    private companion object {
        const val EDGE = "Base__peer_link"
        const val HELPER = "peer_targetEntityId"
    }
}
