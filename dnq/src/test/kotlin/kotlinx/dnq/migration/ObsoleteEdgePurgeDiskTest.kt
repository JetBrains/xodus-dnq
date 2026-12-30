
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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObsoleteEdgePurgeDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun purgesSelfCollectionAndPairedInverseButKeepsActiveForwardAndIds() = isolated {
        install(NodeOld, BoardOld, CardOld)
        val ids = start(CREATE_ONLY) { store ->
            store.transactional {
                val board = BoardOld.new { code = "board" }
                val card = CardOld.new { code = "card"; this.board = board }
                val first = NodeOld.new { code = "first" }
                val second = NodeOld.new { code = "second"; previous = first }
                first.previous = first
                first.friends.add(second)
                mapOf("board" to board.xdId, "card" to card.xdId, "first" to first.xdId, "second" to second.xdId)
            }
        }
        install(NodeNew, BoardNew, CardNew)
        val active = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        disk { session ->
            val tx = session.begin()
            val first = session.row("PurgeNode", "first")
            val second = session.row("PurgeNode", "second")
            second.addEdge(first, "PurgeNode__friends_link")
            session.purgeRetiredEdges(setOf("PurgeNode__friends_link", "PurgeNode__previous_link", "PurgeBoard__cards_link"), active)
            assertEquals(mapOf("first" to emptyList(), "second" to emptyList()),
                session.outgoing("PurgeNode", "PurgeNode__friends_link"))
            assertEquals(mapOf("board" to emptyList()), session.outgoing("PurgeBoard", "PurgeBoard__cards_link"))
            session.deleteObsoleteVertex(session.row("PurgeBoard", "board"), active)
            assertEquals(mapOf("card" to emptyList()), session.outgoing("PurgeCard", "PurgeCard__board_link"))
            assertEquals("card", session.row("PurgeCard", "card").getProperty<String>("code"))
            tx.rollback()
        }
        readDisk { session ->
            assertEquals(mapOf("first" to listOf("second"), "second" to emptyList()),
                session.outgoing("PurgeNode", "PurgeNode__friends_link"))
            assertEquals(mapOf("board" to listOf("card")), session.outgoing("PurgeBoard", "PurgeBoard__cards_link"))
        }
        val cleanup = MigrationCleanupPolicy(purgeObsoleteData = true)
        start(MIGRATE_EXISTING, cleanup = cleanup) { store ->
            store.transactional(readonly = true) {
                assertEquals(ids.getValue("card"), CardNew.all().toList().single().xdId)
                assertEquals(ids.getValue("board"), CardNew.all().toList().single().board?.xdId)
                assertEquals(ids.values.toSet(), (NodeNew.all().toList() + BoardNew.all().toList() +
                    CardNew.all().toList()).map { it.xdId }.toSet())
            }
        }
        readDisk { session ->
            assertEquals(mapOf("first" to emptyList(), "second" to emptyList()),
                session.outgoing("PurgeNode", "PurgeNode__previous_link"))
            assertEquals(mapOf("first" to emptyList(), "second" to emptyList()),
                session.outgoing("PurgeNode", "PurgeNode__friends_link"))
            assertEquals(mapOf("card" to listOf("board")), session.outgoing("PurgeCard", "PurgeCard__board_link"))
            assertEquals(mapOf("board" to emptyList()), session.outgoing("PurgeBoard", "PurgeBoard__cards_link"))
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val nodes = NodeNew.all().toList().associateBy { it.code }
                assertEquals(ids.getValue("first"), nodes.getValue("first").xdId)
                assertEquals(ids.getValue("second"), nodes.getValue("second").xdId)
                val board = BoardNew.all().toList().single()
                assertEquals(ids.getValue("board"), CardNew.all().toList().single().board?.xdId)
                CardNew.new { code = "reused"; this.board = board }
            }
        }
        readDisk { session ->
            assertEquals(mapOf("card" to listOf("board"), "reused" to listOf("board")),
                session.outgoing("PurgeCard", "PurgeCard__board_link"))
            assertEquals(mapOf("board" to emptyList()), session.outgoing("PurgeBoard", "PurgeBoard__cards_link"))
            val index = session.sharedContext.indexManager.getIndex(session,
                legacyIndexName("PurgeCard__board_link", listOf("in", "out"), unique = true))
            assertEquals("UNIQUE", index?.type)
        }
    }

    @Test
    fun deletingAnOwnerLeavesItsChildForAnotherScriptAndRejectsAnUnrepairedOrphan() = isolated {
        install(FolderKept, DocumentKept)
        val childId = start(CREATE_ONLY) { store ->
            store.transactional {
                val old = FolderKept.new { code = "old" }
                FolderKept.new { code = "new" }
                DocumentKept.new { code = "child"; folder = old }.xdId
            }
        }
        val (folder, documents) = parent("PurgeDocument", "folder") opposite children("PurgeFolder", "documents")
        var detached = false
        val remove = MigrationScript("retire-owner") {
            query("PurgeFolder").single { it.getStringNotNull("code") == "old" }.delete()
            assertNull(query("PurgeDocument").single().getLink(folder))
            detached = true
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(remove))
        assertTrue(detached && "Missing required link" in failure.message.orEmpty(), "$failure")
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals("old", DocumentKept.all().toList().single().folder.code)
            }
        }
        val repair = MigrationScript("relocate-child") {
            val parent = query("PurgeFolder").single()
            parent.addLink(documents, query("PurgeDocument").single())
            assertEquals("new", query("PurgeDocument").single().getLink(folder)?.getStringNotNull("code"))
        }
        val catalog = listOf(remove, repair)
        start(MIGRATE_EXISTING, catalog) { }
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                val child = DocumentKept.all().toList().single()
                assertEquals(childId, child.xdId)
                assertEquals("new", child.folder.code)
                assertEquals(child, FolderKept.all().toList().single().documents.toList().single())
            }
        }
    }

    @Test
    fun restoredOwnershipCascadesOnlyToTheDeletedFoldersChildren() = isolated {
        install(FolderKept, DocumentKept)
        start(CREATE_ONLY) { store ->
            store.transactional {
                for (key in listOf("discard", "keep")) {
                    val parent = FolderKept.new { code = key }
                    DocumentKept.new { code = "$key-child"; folder = parent }
                }
            }
        }
        install(FolderNew, DocumentNew)
        // Keep the generated role pair if this release plans to restore the association later.
        // Dropping it would leave populated historical hints without a current declaration.
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy(removeObsoleteScalarDeclarations = false)) { }
        install(FolderKept, DocumentKept)
        start(MIGRATE_EXISTING) { }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val discard = FolderKept.all().toList().single { it.code == "discard" }
                assertEquals("discard-child", discard.documents.toList().single().code)
                discard.delete()
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val remaining = DocumentKept.all().toList().single()
                assertEquals("keep-child", remaining.code)
                assertEquals("keep", remaining.folder.code)
                assertEquals(listOf(remaining), FolderKept.all().toList().single().documents.toList())
            }
        }
    }

    @Test
    fun clearsOnlyRetiredAggregateOwnershipAndRollsBackScriptFailure() = isolated {
        install(FolderOld, DocumentOld)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val folder = FolderOld.new { code = "folder" }
                DocumentOld.new { code = "document"; this.folder = folder }
            }
        }
        install(FolderNew, DocumentNew)
        val cleanup = MigrationCleanupPolicy(purgeObsoleteData = true)
        val interrupted = MigrationScript("provisional-retired-edge") {
            error("abort before obsolete edge purge")
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(interrupted), cleanup)
        assertTrue(generateSequence(failure) { it.cause }.any { "abort before obsolete edge purge" in it.message.orEmpty() })
        readDisk { session ->
            assertEquals(mapOf("folder" to listOf("document")), session.outgoing("PurgeFolder", "PurgeFolder__documents_link"))
            assertEquals(mapOf("document" to listOf("folder")), session.outgoing("PurgeDocument", "PurgeDocument__folder_link"))
            val document = session.row("PurgeDocument", "document")
            assertEquals("folder", document.getProperty<String>(CHILD_TO_PARENT_FIELD))
            assertEquals("documents", document.getProperty<String>(PARENT_TO_CHILD_FIELD))
        }
        start(MIGRATE_EXISTING, listOf(MigrationScript(interrupted.id) {}), cleanup) {}
        readDisk { session ->
            assertEquals(mapOf("folder" to emptyList()), session.outgoing("PurgeFolder", "PurgeFolder__documents_link"))
            assertEquals(mapOf("document" to emptyList()), session.outgoing("PurgeDocument", "PurgeDocument__folder_link"))
            val document = session.row("PurgeDocument", "document")
            assertNull(document.getProperty<String>(CHILD_TO_PARENT_FIELD))
            assertNull(document.getProperty<String>(PARENT_TO_CHILD_FIELD))
        }
    }

    @Test
    fun purgingAnUnrelatedDirectionKeepsActiveAggregateRoles() = isolated {
        install(FolderOld, DocumentOld)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val folder = FolderOld.new { code = "folder" }
                val document = DocumentOld.new { code = "document"; this.folder = folder }
                document.previous = document
            }
        }
        install(FolderKept, DocumentKept)
        val active = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        disk { session ->
            val tx = session.begin()
            session.purgeRetiredEdges(setOf("PurgeDocument__previous_link"), active)
            val document = session.row("PurgeDocument", "document")
            assertEquals("folder", document.getProperty<String>(CHILD_TO_PARENT_FIELD))
            assertEquals("documents", document.getProperty<String>(PARENT_TO_CHILD_FIELD))
            tx.commit()
        }
        readDisk { session ->
            assertEquals(mapOf("document" to emptyList()), session.outgoing("PurgeDocument", "PurgeDocument__previous_link"))
            assertEquals(mapOf("document" to listOf("folder")), session.outgoing("PurgeDocument", "PurgeDocument__folder_link"))
            val document = session.row("PurgeDocument", "document")
            assertEquals("folder", document.getProperty<String>(CHILD_TO_PARENT_FIELD))
            assertEquals("documents", document.getProperty<String>(PARENT_TO_CHILD_FIELD))
        }
    }

    @Test
    fun deletingObsoleteVertexPreservesRequiredPeersAndRemovesAllIncidentDirections() = isolated {
        install(RequiredOwner, Target)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val target = Target.new { code = "target" }
                RequiredOwner.new { code = "owner"; this.target = target }
                RequiredOwner.new { code = "other"; this.target = target }
            }
        }
        val active = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        disk { session ->
            val tx = session.begin()
            val target = session.row("PurgeTarget", "target")
            assertFailsWith<IllegalStateException> { session.deleteObsoleteVertex(target, active) }
            tx.rollback()
        }
        readDisk { session ->
            assertEquals(mapOf("owner" to listOf("target"), "other" to listOf("target")),
                session.outgoing("PurgeOwner", "PurgeOwner__target_link"))
        }
        // Explicit deletion of an owner has no application cascades; the other owner and target survive.
        disk { session ->
            val tx = session.begin()
            session.deleteObsoleteVertex(session.row("PurgeOwner", "owner"), active)
            tx.commit()
        }
        readDisk { session ->
            assertEquals(mapOf("other" to listOf("target")), session.outgoing("PurgeOwner", "PurgeOwner__target_link"))
            assertEquals(mapOf("target" to emptyList()), session.outgoing("PurgeTarget", "PurgeOwner__target_link"))
        }
    }

    @Test
    fun deletesEveryExactObsoleteRowWithoutDeletingItsRetainedTargets() = isolated {
        install(RequiredOwner, Target)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val target = Target.new { code = "target" }
                repeat(4) { number ->
                    RequiredOwner.new { code = "owner-$number"; this.target = target }
                }
            }
        }
        install(Target)
        val active = RelationshipPlan.create(XdModel.captureMigrationDeclarations())
        disk { session ->
            val tx = session.begin()
            session.deleteObsoleteRows(setOf("PurgeOwner"), active)
            assertEquals(emptyMap(), session.outgoing("PurgeOwner", "PurgeOwner__target_link"))
            assertEquals("target", session.row("PurgeTarget", "target").getProperty<String>("code"))
            tx.commit()
        }
        readDisk { session ->
            assertEquals(emptyMap(), session.outgoing("PurgeOwner", "PurgeOwner__target_link"))
            assertEquals(mapOf("target" to emptyList()), session.outgoing("PurgeTarget", "PurgeOwner__target_link"))
        }
    }

    private fun DatabaseSessionEmbedded.row(type: String, code: String): VertexEntityImpl =
        activeTransaction.query("select from $type where code = ?", code).use {
            it.vertexStream().iterator().asSequence().single() as VertexEntityImpl
        }

    private fun DatabaseSessionEmbedded.outgoing(type: String, label: String): Map<String, List<String>> =
        activeTransaction.query("select from $type").use { rows ->
            rows.vertexStream().iterator().asSequence().associate { source ->
                source.getProperty<String>("code")!! to source.getVertices(Direction.OUT, label)
                    .map { it.getProperty<String>("code")!! }.sorted()
            }
        }

    class NodeOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NodeOld>("PurgeNode")
        var code by xdRequiredStringProp(indexed = false)
        var previous: NodeOld? by xdLink0_1(NodeOld)
        val friends: XdMutableQuery<NodeOld> by xdLink0_N(NodeOld)
    }
    class NodeNew(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NodeNew>("PurgeNode")
        var code by xdRequiredStringProp(indexed = false)
    }
    class BoardOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BoardOld>("PurgeBoard")
        var code by xdRequiredStringProp(indexed = false)
        val cards: XdMutableQuery<CardOld> by xdLink0_N(CardOld::board)
    }
    class CardOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CardOld>("PurgeCard")
        var code by xdRequiredStringProp(indexed = false)
        var board: BoardOld? by xdLink0_1(BoardOld::cards)
    }
    class BoardNew(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BoardNew>("PurgeBoard")
        var code by xdRequiredStringProp(indexed = false)
    }
    class CardNew(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CardNew>("PurgeCard")
        var code by xdRequiredStringProp(indexed = false)
        var board: BoardNew? by xdLink0_1(BoardNew)
    }
    class FolderOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<FolderOld>("PurgeFolder")
        var code by xdRequiredStringProp(indexed = false)
        val documents: XdMutableQuery<DocumentOld> by xdChildren0_N(DocumentOld::folder)
    }
    class DocumentOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DocumentOld>("PurgeDocument")
        var code by xdRequiredStringProp(indexed = false)
        var folder: FolderOld by xdParent(FolderOld::documents)
        var previous: DocumentOld? by xdLink0_1(DocumentOld)
    }
    class FolderKept(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<FolderKept>("PurgeFolder")
        var code by xdRequiredStringProp(indexed = false)
        val documents: XdMutableQuery<DocumentKept> by xdChildren0_N(DocumentKept::folder)
    }
    class DocumentKept(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DocumentKept>("PurgeDocument")
        var code by xdRequiredStringProp(indexed = false)
        var folder: FolderKept by xdParent(FolderKept::documents)
    }
    class FolderNew(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<FolderNew>("PurgeFolder")
        var code by xdRequiredStringProp(indexed = false)
    }
    class DocumentNew(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DocumentNew>("PurgeDocument")
        var code by xdRequiredStringProp(indexed = false)
    }
    class RequiredOwner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredOwner>("PurgeOwner")
        var code by xdRequiredStringProp(indexed = false)
        var target: Target by kotlinx.dnq.xdLink1(Target)
    }
    class Target(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Target>("PurgeTarget")
        var code by xdRequiredStringProp(indexed = false)
    }
}
