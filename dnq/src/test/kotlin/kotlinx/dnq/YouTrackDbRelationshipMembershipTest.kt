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

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.DatabaseType.*
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.BagMember
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import kotlinx.dnq.util.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipMembershipTest {
    @Rule @JvmField val folder = TemporaryFolder()

    @Before
    fun reportEngine() {
        println("Relationship member fixture engine archive: " +
            checkNotNull(YouTrackDBImpl::class.java.protectionDomain.codeSource?.location).toURI())
    }

    @Test
    fun verifiesBothDirectionsAndHelperAfterCommitAndReopenWithoutRepairingAnIncompleteHelper() {
        val fixture = fixture(helper = true)
        val params = parameters(DISK)
        withStore(params, create = true) { write { fixture.seed(this) } }
        withStore(params, create = false) {
            observe {
                val source = row("Child", "source").identity.physical()
                val idle = row("Child", "idle").identity.physical()
                val target = row("Target", "target").identity.physical()
                val edge = row(EDGE, "edge").identity.physical()
                val verified = fixture.check.verify(this, setOf(KnownEmptyRelationship(idle, slot)))
                assertEquals(mapOf(
                    source to mapOf(OUT to listOf(BagMember(edge, target)), HELPER to listOf(BagMember(target, target))),
                    target to mapOf(IN to listOf(BagMember(edge, source)))
                ), verified.members)
            }
            write { row("Child", "source").setPropertyInternal(HELPER, LinkBag(this)) }
            observe { assertFailure(fixture, "Missing stored members", HELPER) }
        }
        withStore(params, create = false) {
            observe {
                assertFailure(fixture, "Missing stored members", HELPER)
                val source = row("Child", "source")
                val helper = source.rawEntries.single { it.key == HELPER }.value.value
                assertFalse(assertIs<LinkBag>(helper).iterator().hasNext())
            }
        }
    }

    @Test
    fun rejectsWrongIdsAndUnexpectedNativeMembersAfterFreshCommit() {
        val cases = listOf(
            Triple("target", "Wrong stored opposite ID", OUT),
            Triple("wrong class", "wrong class [Child]", OUT),
            Triple("dangling", "dangling vertex", OUT),
            Triple("edge", "Unexpected stored ID", OUT),
            Triple("incoming", "Wrong stored opposite ID", IN),
            Triple("duplicate", "Duplicate stored ID", OUT),
            Triple("missing", "Missing stored members", OUT),
            Triple("unexpected", "Unexpected stored ID", OUT)
        )
        for ((fault, message, field) in cases) withStore(parameters(MEMORY), create = true) {
            val fixture = fixture()
            write { fixture.seed(this) }
            write {
                val source = vertex("Child", "source")
                val target = vertex("Target", "target")
                val edge = row(EDGE, "edge")
                val idle = row("Child", "idle")
                when (fault) {
                    "target" -> replace(source, OUT, edge.identity to row("Target", "other").identity)
                    "wrong class" -> replace(source, OUT, edge.identity to idle.identity)
                    "dangling" -> replace(source, OUT, edge.identity to
                        RecordId(target.identity.collectionId, target.identity.collectionPosition + 10_000))
                    "edge" -> {
                        val other = newVertex("Child").addEdge(target, EDGE)
                        replace(source, OUT, other.identity to target.identity)
                    }
                    "incoming" -> replace(target, IN, edge.identity to idle.identity)
                    "duplicate" -> {
                        source.addEdge(vertex("Target", "other"), EDGE)
                        val first = edge.identity to target.identity
                        replace(source, OUT, first, first)
                    }
                    "missing" -> replace(source, OUT)
                    "unexpected" -> replace(idle, OUT, edge.identity to target.identity)
                }
            }
            observe { assertFailure(fixture, message, field) }
        }
    }

    @Test
    fun aKnownEmptySourceCannotPassWithAStrayEdgeAndConsistentPairs() = withStore(parameters(MEMORY), create = true) {
        val fixture = fixture()
        write { fixture.seed(this) }
        val idle = observe { row("Child", "idle").identity.physical() }
        val noLinks = setOf(KnownEmptyRelationship(idle, slot))
        observe { assertNull(fixture.check.verify(this, noLinks).members[idle]) }
        write { vertex("Child", "idle").addEdge(vertex("Target", "target"), EDGE) }
        observe {
            val consistent = fixture.check.verify(this)
            assertEquals(1, consistent.members.getValue(idle).getValue(OUT).size)
            assertContains(assertFailsWith<IllegalStateException> { fixture.check.verify(this, noLinks) }.message.orEmpty(),
                "Known-empty source $idle has edges")
        }
    }

    @Test
    fun verifiesHelperTargetsRatherThanPopulationOrMatchingCounts() {
        for (extra in listOf(false, true)) withStore(parameters(MEMORY), create = true) {
            val fixture = fixture(helper = true)
            write { fixture.seed(this) }
            write {
                val other = row("Target", "other").identity
                val target = row("Target", "target").identity
                val source = row("Child", "source")
                if (extra) replace(source, HELPER, target to target, other to other)
                else replace(source, HELPER, other to other)
            }
            observe { assertFailure(fixture, "Unexpected stored ID", HELPER) }
        }
    }

    @Test
    fun helperCountsRepeatedTargetsForDistinctEdges() = withStore(parameters(MEMORY), create = true) {
        val fixture = fixture(helper = true)
        write { fixture.seed(this) }
        write {
            val source = vertex("Child", "source")
            val target = vertex("Target", "target")
            source.addEdge(target, EDGE).setProperty("marker", "second")
            source.setProperty(HELPER, LinkBag(this).apply { repeat(2) { add(target.identity) } })
        }
        observe {
            val source = row("Child", "source").identity.physical()
            val target = row("Target", "target").identity.physical()
            val first = row(EDGE, "edge").identity.physical()
            val second = row(EDGE, "second").identity.physical()
            assertNotEquals(first, second)
            val actual = fixture.check.verify(this).members.getValue(source)
            assertEquals(setOf(BagMember(first, target), BagMember(second, target)), actual.getValue(OUT).toSet())
            assertEquals(listOf(BagMember(target, target), BagMember(target, target)), actual.getValue(HELPER))
        }
        write {
            val target = row("Target", "target").identity
            replace(row("Child", "source"), HELPER, target to target)
        }
        observe { assertFailure(fixture, "Missing stored members", HELPER) }
    }

    private fun DatabaseSessionEmbedded.assertFailure(fixture: Fixture, reason: String, field: String) {
        val message = assertFailsWith<IllegalStateException> { fixture.check.verify(this) }.message.orEmpty()
        assertContains(message, reason)
        assertContains(message, field)
    }

    private fun DatabaseSessionEmbedded.row(type: String, marker: String): EntityImpl =
        query("select from `$type` where marker = ?", marker).use { rows ->
            assertIs<EntityImpl>(rows.entityStream().iterator().asSequence().single())
        }

    private fun DatabaseSessionEmbedded.vertex(type: String, marker: String) = assertIs<VertexEntityImpl>(row(type, marker))

    private fun DatabaseSessionEmbedded.seedVertex(type: String, marker: String) =
        assertIs<VertexEntityImpl>(newVertex(type)).also { it.setProperty("marker", marker) }

    private fun DatabaseSessionEmbedded.replace(row: EntityImpl, field: String, vararg pairs: Pair<RID, RID>) {
        row.setPropertyInternal(field, LinkBag(this).apply { for ((primary, secondary) in pairs) add(primary, secondary) })
    }

    private fun fixture(helper: Boolean = false): Fixture {
        val types = listOf(
            TypeDeclaration("Source", false, emptyList(), NATURAL, endpoints = listOf(
                EndpointDeclaration(property, "db_link", null, "Target", null, null, _0_n,
                    DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration("Child", false, listOf("Source"), NATURAL, indexes = listOf(
                IndexDeclaration("Child", listOf(IndexFieldDeclaration("code", true), IndexFieldDeclaration("db_link", false))))),
            TypeDeclaration("Target", false, emptyList(), NATURAL)
        )
        val capture = CompleteDeclarationCapture(ModelDeclarations(types.associateBy { it.name }),
            mapOf(slot to LinkProvenance(NATURAL, emptyList(), "Source")), emptyList(), emptyList(), emptyMap(),
            inheritedScalarIndexes = emptyMap(), indexKeys = emptyMap(), indexLinkSlots = mapOf(helperAddress to slot))
        val selections = listOf(RelationshipSchemaSelection(property, slot, if (helper) setOf(helperAddress) else emptySet()))
        val setup = YouTrackDbRelationshipSchemaPreparation(capture, selections)
        return Fixture(YouTrackDbRelationshipMembership(capture, selections)) { session ->
            with(session) {
                schema.createVertexClass("Source")
                schema.createVertexClass("Child").addSuperClass(schema.getClass("Source"))
                schema.createVertexClass("Target")
                if (helper) schema.getClass("Child").createProperty(HELPER, LINKBAG, schema.getClass("Target"))
                setup.prepareNewStore(this)
                val source = seedVertex("Child", "source")
                seedVertex("Child", "idle")
                val target = seedVertex("Target", "target")
                seedVertex("Target", "other")
                source.addEdge(target, EDGE).setProperty("marker", "edge")
                if (helper) source.setProperty(HELPER, LinkBag(this).apply { add(target.identity) })
            }
        }
    }

    private data class Fixture(val check: YouTrackDbRelationshipMembership, val seed: (DatabaseSessionEmbedded) -> Unit)

    private fun parameters(type: DatabaseType) = YTDBDatabaseParams.builder().withDatabasePath(folder.newFolder().path)
        .withDatabaseType(type).withDatabaseName("membership").withAppUser("admin", "password").build()

    private fun withStore(params: YTDBDatabaseParams, create: Boolean, block: YouTrackDBImpl.() -> Unit) {
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { db ->
            if (create) db.create("membership", params.databaseType, params.youTrackDBConfig, "admin", "password", "admin")
            db.block()
        }
    }

    private fun YouTrackDBImpl.write(block: DatabaseSessionEmbedded.() -> Unit) = open("membership", "admin", "password").use {
        val tx = it.begin()
        try {
            it.block()
            tx.commit()
        } finally {
            it.activeTransactionOrNull?.rollback()
        }
    }

    private fun <T> YouTrackDBImpl.observe(block: DatabaseSessionEmbedded.() -> T) = open("membership", "admin", "password").use {
        it.beginReadOnly()
        try { it.block() } finally { it.activeTransaction.rollback() }
    }

    private fun RID.physical() = Physical(collectionId, collectionPosition)

    private val property = DeclarationPropertyId("Source", "link")
    private val slot = LinkSlotId("Source", "link")
    private val helperAddress = IndexFieldAddress("Child", 0, 1)

    private companion object {
        const val EDGE = "Source__db_link_link"
        const val OUT = "out_Source__db_link_link"
        const val IN = "in_Source__db_link_link"
        const val HELPER = "db_link_targetEntityId"
    }
}
