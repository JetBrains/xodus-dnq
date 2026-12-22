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
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package kotlinx.dnq

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipQueryCoverageTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val name = "Case/Shared"
    private val base = selection("Base")
    private val other = selection("Other")
    private val child = selection("Child")
    private val baseEdge = "Base__Case/Shared_link"
    private val otherEdge = "Other__Case/Shared_link"

    @Test fun unknownAndUnselectedNamesNeverTurnIntoEmptyResults() = store {
        val capture = model()
        candidateWrite {
            candidateSetup(capture, listOf(base))
            candidateVertex("Base", 1, "base")
            candidateVertex("Child", 2, "child")
            candidateVertex("Target", 4, "target")
        }
        candidateRead {
            assertCandidateGraph(capture, listOf(base))
            val query = queries(capture, listOf(base))
            val selected = candidateRow("Base", "base")
            val target = candidateRow("Target", "target")
            assertEquals(emptyList(), query.forward(selected, name))
            assertEquals(emptyList(), query.reverse(target, name, "Base"))
            assertFailsWith<IllegalStateException> { query.forward(selected, "case/Shared") }
            assertFailsWith<IllegalStateException> { query.forward(selected, "Case\\Shared") }
            // No Other records exist. A query still has to verify that contributor.
            assertFailsWith<IllegalStateException> { query.reverse(target, name) }
            assertFailsWith<IllegalStateException> { query.reverse(target, "case/Shared") }
            assertFailsWith<IllegalStateException> { query.reverse(target, name, "Absent") }
            assertFailsWith<IllegalStateException> { query.reverse(target, name, "Other") }
            assertFailsWith<IllegalStateException> { query.reverse(target, "case/Shared", "Base") }
            assertEquals(emptyList(), query.reverse(emptyList(), name, "Base"))
            assertFailsWith<IllegalStateException> { query.reverse(emptyList(), name, "Absent") }
            assertFailsWith<IllegalStateException> { query.reverse(emptyList(), "unknown") }
            assertFailsWith<IllegalStateException> { query.reverse(emptyList(), name, "Other") }
            assertFailsWith<IllegalStateException> { query.reverse(emptyList(), name) }
        }
    }

    @Test fun aKnownUnrelatedNonVertexCannotMaskAnUnknownTargetOrRejectValidEdges() = store {
        val selected = listOf(base)
        candidateWrite {
            candidateSetup(model(), selected)
            candidateVertex("Base", 1, "source").addEdge(candidateVertex("Target", 4, "target"), baseEdge)
        }
        candidateRead {
            val source = candidateRow("Base", "source")
            val target = candidateRow("Target", "target")
            val unrelated = model(otherTarget = "Foreign", foreignCategory = RegistrationCategory.NON_NATURAL)
            assertCandidateGraph(unrelated, selected, CandidateEdge(baseEdge, source.identity, target.identity))
            assertEquals(listOf(source.identity), queries(unrelated, selected).reverse(target, name).map { it.asOId() })
            val unknown = queries(model(otherTarget = "Missing"), selected)
            assertFailsWith<IllegalStateException> { unknown.reverse(target, name) }
        }
    }

    @Test fun oneTraversalKeepsEachEdgeWhileAUnionReturnsDistinctSources() = store {
        val capture = model()
        val selected = listOf(base, other)
        candidateWrite {
            candidateSetup(capture, selected)
            val source = candidateVertex("Child", 1, "source")
            val target = candidateVertex("Target", 4, "target")
            repeat(2) { source.addEdge(target, baseEdge) }
        }
        candidateRead {
            val source = candidateRow("Child", "source")
            val target = candidateRow("Target", "target")
            val edge = CandidateEdge(baseEdge, source.identity, target.identity)
            assertCandidateGraph(capture, selected, edge, edge)
            val query = queries(capture, selected)
            val twice = listOf(source.identity, source.identity)
            assertEquals(twice, query.reverse(target, base.slot).map { it.asOId() })
            assertEquals(twice, query.reverse(target, name, "Base").map { it.asOId() })
            assertEquals(twice, query.reverse(target, base.slot, "Child", false).map { it.asOId() })
            assertEquals(listOf(target.identity, target.identity), query.forward(source, listOf(name)).map { it.asOId() })
            assertEquals(listOf(source.identity), query.reverse(target, name).map { it.asOId() })
            assertEquals(listOf(source.identity), query.reverse(listOf(target, target), name, "Base").map { it.asOId() })
        }
    }

    @Test fun ambiguousInheritedNameAndUnresolvedSameNameProvenanceCannotSelectOneLabel() = store {
        val capture = model(childLink = true)
        val selected = listOf(base, child, other)
        candidateWrite {
            candidateSetup(capture, selected)
            candidateVertex("Child", 2, "child")
            candidateVertex("Target", 4, "target")
        }
        candidateRead {
            assertCandidateGraph(capture, selected)
            val query = queries(capture, selected)
            val source = candidateRow("Child", "child")
            val target = candidateRow("Target", "target")
            assertFailsWith<IllegalStateException> { query.forward(source, name) }
            assertFailsWith<IllegalStateException> { query.hasLink(source, name) }
            assertFailsWith<IllegalStateException> { query.reverse(target, name, "Child") }
            assertFailsWith<IllegalStateException> { query.reverse(emptyList(), name, "Base") }
            assertEquals(emptyList(), query.forward(source, base.slot))
            assertEquals(emptyList(), query.forward(source, child.slot))
        }
        val unresolved = capture.copy(links = capture.links +
            (child.slot to LinkProvenance(NATURAL, emptyList())))
        candidateRead {
            val query = queries(unresolved, listOf(base, other))
            val source = candidateRow("Child", "child")
            val target = candidateRow("Target", "target")
            assertFailsWith<IllegalStateException> { query.forward(source, name) }
            assertFailsWith<IllegalStateException> { query.reverse(target, name) }
        }
    }

    @Test fun wrongInstalledAncestryDoesNotCertifyAnEmptyDerivedClass() = store {
        val capture = model()
        candidateWrite {
            candidateClass("Base", 1)
            candidateClass("Child", 2) // Deliberately not a subclass of Base.
            candidateClass("Other", 3)
            candidateClass("Target", 4)
            candidateClass("Foreign", 5)
            val edge = schema.createClass(baseEdge, schema.getClass("E"))
            edge.createProperty("out", LINK, schema.getClass("Base"))
            edge.createProperty("in", LINK, schema.getClass("Target"))
            schema.getClass("Base").createProperty("out_$baseEdge", LINKBAG, edge).setMin("0")
            schema.getClass("Target").createProperty("in_$baseEdge", LINKBAG, edge)
            candidateVertex("Target", 4, "target")
        }
        candidateRead {
            val query = queries(capture, listOf(base))
            val target = candidateRow("Target", "target")
            assertEquals(emptyList(), query.reverse(target, name, "Base", polymorphic = false))
            assertFailsWith<IllegalStateException> { query.reverse(target, name, "Base") }
            assertFailsWith<IllegalStateException> { query.reverse(target, base.slot) }
        }
    }

    @Test fun missingOrIncompatibleTargetProofRejectsEvenAnEmptyResult() {
        for (fault in listOf("missing", "wrong")) store {
            val capture = model()
            candidateWrite {
                candidateClass("Base", 1)
                candidateClass("Child", 2, "Base")
                candidateClass("Other", 3)
                candidateClass("Target", 4)
                candidateClass("Foreign", 5)
                val edge = schema.createClass(baseEdge, schema.getClass("E"))
                edge.createProperty("out", LINK, schema.getClass("Base"))
                if (fault == "wrong") edge.createProperty("in", LINK, schema.getClass("Foreign"))
                schema.getClass("Base").createProperty("out_$baseEdge", LINKBAG, edge).setMin("0")
                schema.getClass("Target").createProperty("in_$baseEdge", LINKBAG, edge)
                candidateVertex("Base", 1, "empty")
                candidateVertex("Target", 4, "target")
            }
            candidateRead {
                val query = queries(capture, listOf(base))
                val source = candidateRow("Base", "empty")
                val target = candidateRow("Target", "target")
                val forward = assertFailsWith<IllegalStateException> { query.forward(source, name) }
                val reverse = assertFailsWith<IllegalStateException> { query.reverse(target, name, "Base") }
                for (failure in listOf(forward, reverse)) assertContains(failure.message.orEmpty(), "$baseEdge.in")
            }
        }
    }

    @Test fun aDuplicateLogicalSourceDoesNotHideAnotherRecordInTheUnion() = store {
        val capture = model()
        val selected = listOf(base, other)
        candidateWrite {
            candidateSetup(capture, selected)
            val target = candidateVertex("Target", 4, "target")
            candidateVertex("Base", 1, "first").addEdge(target, baseEdge)
            candidateVertex("Base", 1, "collision").addEdge(target, baseEdge)
        }
        candidateRead {
            val target = candidateRow("Target", "target")
            val view = YouTrackDbBoundRelationshipView.prepare(this, capture, selected)
            assertEquals(2, view.sources(target, base.slot, "Base").map { it.asOId() }.distinct().size)
            assertFailsWith<IllegalStateException> { YouTrackDbRelationshipQueries(view).reverse(target, name) }
        }
    }

    @Test fun unlistedAndWrongPairsDoNotReturnTheGoodLabelsPartialUnion() = store {
        val capture = model()
        val selected = listOf(base, other)
        candidateWrite {
            candidateSetup(capture, selected)
            val first = candidateVertex("Base", 1, "base")
            val second = candidateVertex("Other", 2, "other")
            val target = candidateVertex("Target", 3, "target")
            first.addEdge(target, baseEdge)
            second.addEdge(target, otherEdge)
        }
        candidateRead {
            val first = candidateRow("Base", "base")
            val second = candidateRow("Other", "other")
            val target = candidateRow("Target", "target")
            assertCandidateGraph(capture, selected, CandidateEdge(baseEdge, first.identity, target.identity),
                CandidateEdge(otherEdge, second.identity, target.identity))
            val query = queries(capture, selected)
            assertEquals(listOf(first.identity, second.identity), query.reverse(target, name).map { it.asOId() })
            assertFailsWith<IllegalStateException> { queries(capture, listOf(base)).reverse(target, name) }
        }
        candidateWrite(false) {
            val first = candidateRow("Base", "base")
            val second = candidateRow("Other", "other")
            val target = candidateRow("Target", "target")
            val query = queries(capture, selected)
            val pair = target.raw("in_$otherEdge").iterator().asSequence().single()
            target.setPropertyInternal("in_$otherEdge", LinkBag(this).apply { add(pair.primaryRid(), first.identity) })
            assertFailsWith<IllegalStateException> { query.reverse(target, name) }
            assertFailsWith<IllegalStateException> { query.reverse(listOf(target), name) }
            assertFailsWith<IllegalStateException> { query.forward(second, name) }
        }
        candidateWrite(false) {
            val target = candidateRow("Target", "target")
            target.setPropertyInternal("in_$otherEdge", LinkBag(this))
            assertFailsWith<IllegalStateException> { queries(capture, selected).reverse(target, name) }
        }
    }

    private fun store(block: com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl.() -> Unit) =
        RelationshipCandidateStore(folder.newFolder()).open(block = block)

    private fun DatabaseSessionEmbedded.queries(capture: CompleteDeclarationCapture, selected: List<RelationshipSchemaSelection>) =
        YouTrackDbRelationshipQueries(YouTrackDbBoundRelationshipView.prepare(this, capture, selected))

    private fun VertexEntityImpl.raw(field: String) = assertIs<LinkBag>(rawEntries.single { it.key == field }.value.value)

    private fun selection(owner: String) = RelationshipSchemaSelection(
        DeclarationPropertyId(owner, name), LinkSlotId(owner, name))

    private fun model(
        childLink: Boolean = false, otherTarget: String = "Target", foreignCategory: RegistrationCategory = NATURAL
    ): CompleteDeclarationCapture = candidateCapture(listOf(
        TypeDeclaration("Base", false, emptyList(), NATURAL, endpoints = listOf(endpoint("Base"))),
        TypeDeclaration("Child", false, listOf("Base"), NATURAL,
            endpoints = if (childLink) listOf(endpoint("Child")) else emptyList()),
        TypeDeclaration("Other", false, emptyList(), NATURAL,
            endpoints = listOf(endpoint("Other").copy(oppositeType = otherTarget))),
        TypeDeclaration("Target", false, emptyList(), NATURAL),
        TypeDeclaration("Foreign", false, emptyList(), foreignCategory)
    ))

    private fun endpoint(owner: String) = EndpointDeclaration(DeclarationPropertyId(owner, name), name,
        null, "Target", null, null, _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
}
