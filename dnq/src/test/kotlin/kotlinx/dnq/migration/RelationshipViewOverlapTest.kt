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
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.xdChild0_1
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdMultiParent
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelationshipViewOverlapTest : SchemaEvolutionTestBase() {
    @Test
    fun migratesPairedOptionalSingleChildAndPreservesBothTypedDirections() = isolated {
        install(IndependentOptionalParent, IndependentOptionalChild)
        start(CREATE_ONLY) { store ->
            store.transactional {
                IndependentOptionalParent.new { code = "first" }
                IndependentOptionalParent.new { code = "second" }
                IndependentOptionalChild.new { code = "child" }
            }
        }

        install(OptionalParent, OptionalChild)
        start(MIGRATE_EXISTING) { store ->
            store.transactional {
                val parents = OptionalParent.all().toList().associateBy { it.code }
                val child = OptionalChild.all().toList().single()
                assertNull(child.parent)
                assertNull(parents.getValue("first").child)
                parents.getValue("first").child = child
                assertEquals(parents.getValue("first"), child.parent)
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val parents = OptionalParent.all().toList().associateBy { it.code }
                val child = OptionalChild.all().toList().single()
                assertEquals(child, parents.getValue("first").child)
                assertEquals(parents.getValue("first"), child.parent)
                parents.getValue("second").child = child
                assertNull(parents.getValue("first").child)
                assertEquals(parents.getValue("second"), child.parent)
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val parents = OptionalParent.all().toList().associateBy { it.code }
                val child = OptionalChild.all().toList().single()
                assertNull(parents.getValue("first").child)
                assertEquals(child, parents.getValue("second").child)
                assertEquals(parents.getValue("second"), child.parent)
            }
        }
        readDisk { session ->
            val parentBag = assertNotNull(session.schema.getClass("OptionalParent").getProperty("out_OptionalParent__child_link"))
            val childBag = assertNotNull(session.schema.getClass("OptionalChild").getProperty("out_OptionalChild__parent_link"))
            assertEquals("OptionalParent__child_link", parentBag.linkedClass?.name)
            assertEquals("OptionalChild__parent_link", childBag.linkedClass?.name)
            for (bag in listOf(parentBag, childBag)) {
                assertEquals("0", bag.min)
                assertEquals("1", bag.max)
                assertTrue(!bag.isMandatory && !bag.isNotNull)
            }
        }
    }
    @Test
    fun sharesPendingMembershipsAcrossPairedAndCurrentDirectedViews() = isolated {
        install(PairedBoard, PairedCard)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val owner = PairedBoard.new { code = "board" }
                PairedCard.new { code = "seeded"; board = owner }
                PairedCard.new { code = "floating" }
            }
        }
        install(DirectedBoard, UnpairedCard)
        val current = links("OverlapBoard", "cards", "OverlapCard")
        val (paired, inverse) = links("OverlapBoard", "cards") opposite link("OverlapCard", "board")
        val runs = mutableListOf<String>()
        val add = MigrationScript("paired-add") {
            runs += "paired-add"
            val board = row("OverlapBoard", "board")
            val floating = row("OverlapCard", "floating")
            board.addLink(paired, floating)
            assertEquals("board", floating.getLink(inverse)?.getStringNotNull("code"))
        }
        val mix = MigrationScript("mix-membership-views") {
            runs += "mix-membership-views"
            val board = row("OverlapBoard", "board")
            val seeded = row("OverlapCard", "seeded")
            val floating = row("OverlapCard", "floating")
            fun assertBoth(vararg names: String) {
                assertEquals(names.sorted(), board.codes(current))
                assertEquals(names.sorted(), board.codes(paired))
            }

            assertBoth("floating", "seeded") // Includes the prior script's pending creation.
            board.addLink(current, floating)
            assertBoth("floating", "seeded") // The same membership is not duplicated.
            board.removeLink(current, seeded)
            assertEquals(listOf("floating"), board.codes(current))
            // The retained inverse is intentionally stale until the current direction is restored.
            board.addLink(current, seeded)
            assertBoth("floating", "seeded")

            board.removeLink(paired, floating)
            assertBoth("seeded")
            assertNull(floating.getLink(inverse))
            board.addLink(current, floating)
            assertEquals(listOf("floating", "seeded"), board.codes(current))
        }
        val catalog = listOf(add, mix)
        fun reopen() = start(OPEN_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                assertEquals(listOf("floating", "seeded"), DirectedBoard.all().toList().single().cards.toList().map { it.code }.sorted())
            }
        }
        reopen()
        val before = readDisk { session ->
            session.memberships("OverlapBoard", "OverlapBoard__cards_link") to session.memberships("OverlapCard", "OverlapCard__board_link")
        }
        assertEquals(mapOf("board" to listOf("floating", "seeded")) to
            mapOf("floating" to emptyList(), "seeded" to listOf("board")), before)

        var attempted = false
        var returned = false
        val bad = MigrationScript("inconsistent-historical-pair") {
            runs += "inconsistent-historical-pair"
            val board = row("OverlapBoard", "board")
            val seeded = row("OverlapCard", "seeded")
            board.removeLink(current, seeded)
            assertEquals(listOf("floating"), board.codes(current))
            attempted = true
            board.codes(paired)
            returned = true
        }
        val failedCatalog = catalog + bad
        rejectStart(OPEN_EXISTING, failedCatalog)
        assertTrue(attempted && !returned, "The later inconsistent pair must be rejected at use")
        readDisk { session ->
            assertEquals(listOf(bad.id), ScalarMigrationScripts(failedCatalog).pendingIds(session))
            assertEquals(before, session.memberships("OverlapBoard", "OverlapBoard__cards_link") to session.memberships("OverlapCard", "OverlapCard__board_link"))
        }
        var readingEmptyInverse = false
        val orphan = MigrationScript("reject-orphan-on-empty-inverse") {
            val floating = row("OverlapCard", "floating")
            readingEmptyInverse = true
            floating.getLink(inverse)
            returned = true
        }
        rejectStart(OPEN_EXISTING, catalog + orphan)
        assertTrue(readingEmptyInverse && !returned)
        reopen()
        assertEquals(listOf(add.id, mix.id, bad.id), runs)
    }

    @Test
    fun rejectsCollectionAddToAnOrphanedSingletonInTheSameAttemptAndOnColdOpen() = isolated {
        seedBoardPair()
        val current = links("OverlapBoard", "cards", "OverlapCard")
        val paired = (links("OverlapBoard", "cards") opposite link("OverlapCard", "board")).left
        var forwardRuns = 0
        var addAttempts = 0
        val orphan = MigrationScript("create-forward-only-membership") {
            forwardRuns++
            val left = row("OverlapBoard", "left")
            left.addLink(current, row("OverlapCard", "floating"))
            assertEquals(listOf("floating", "seeded"), left.codes(current))
        }
        val invalid = MigrationScript("reject-paired-collection-add") {
            val right = row("OverlapBoard", "right")
            right.addLink(current, row("OverlapCard", "seeded"))
            assertEquals(listOf("seeded"), right.codes(current))
            addAttempts++
            right.addLink(paired, row("OverlapCard", "floating"))
        }
        val catalog = listOf(orphan, invalid)
        rejectInconsistentSingleton(catalog)
        assertSeededBoards(catalog, pending = listOf(orphan.id, invalid.id), forwardOnly = false)

        start(OPEN_EXISTING, listOf(orphan)) { }
        rejectInconsistentSingleton(catalog)
        assertSeededBoards(catalog, pending = listOf(invalid.id), forwardOnly = true)
        assertEquals(2, forwardRuns, "Cold refusal must not replay the committed preparatory script")
        assertEquals(2, addAttempts)
    }

    @Test
    fun rejectsSingletonSetSourceWhenTheReciprocalCountMatchesButThePeerDiffers() = isolated {
        seedBoardPair()
        val current = links("OverlapBoard", "cards", "OverlapCard")
        val inverse = (links("OverlapBoard", "cards") opposite link("OverlapCard", "board")).right
        val invalid = MigrationScript("reject-wrong-singleton-source-peer") {
            val left = row("OverlapBoard", "left")
            val right = row("OverlapBoard", "right")
            val seeded = row("OverlapCard", "seeded")
            left.removeLink(current, seeded)
            right.addLink(current, seeded)
            assertEquals(emptyList(), left.codes(current))
            assertEquals(listOf("seeded"), right.codes(current))
            // The retained singleton still points to left; its one actual incoming peer is right.
            seeded.setLink(inverse, left)
        }
        rejectInconsistentSingleton(listOf(invalid))
        assertSeededBoards(listOf(invalid), pending = listOf(invalid.id), forwardOnly = false)
    }

    @Test
    fun rejectsSingletonSetToADestinationWithAnUnpairedIncomingPeer() = isolated {
        install(PairedRequest, PairedApprover)
        start(CREATE_ONLY) { store ->
            store.transactional {
                PairedRequest.new { code = "first" }
                PairedRequest.new { code = "second" }
                PairedApprover.new { code = "approver" }
            }
        }
        install(DirectedRequest, UnpairedApprover)
        val current = link("OverlapRequest", "approver", "OverlapApprover")
        val paired = (link("OverlapRequest", "approver") opposite link("OverlapApprover", "request")).left
        val invalid = MigrationScript("reject-paired-singleton-destination") {
            val first = row("OverlapRequest", "first")
            val approver = row("OverlapApprover", "approver")
            first.setLink(current, approver)
            assertEquals("approver", first.getLink(current)?.getStringNotNull("code"))
            row("OverlapRequest", "second").setLink(paired, approver)
        }
        rejectInconsistentSingleton(listOf(invalid))
        readDisk { session ->
            assertEquals(listOf(invalid.id), ScalarMigrationScripts(listOf(invalid)).pendingIds(session))
            assertEquals(mapOf("first" to emptyList(), "second" to emptyList<String>()),
                session.memberships("OverlapRequest", "OverlapRequest__approver_link"))
            assertEquals(mapOf("approver" to emptyList<String>()), session.memberships("OverlapApprover", "OverlapApprover__request_link"))
        }
    }

    @Test
    fun protectedRetainedInverseBlocksEditsFromEitherEndButAllowsReads() = isolated {
        seedBoardPair()
        val inverse = "OverlapCard__board_link"
        val policy = MigrationCleanupPolicy(isClientProperty = { owner, field ->
            owner == "OverlapBoard" && field == "in_$inverse"
        })
        val (cards, board) = links("OverlapBoard", "cards") opposite link("OverlapCard", "board")
        val read = MigrationScript("read-client-inverse") {
            val card = row("OverlapCard", "seeded")
            assertEquals("left", card.getLink(board)?.getStringNotNull("code"))
            assertEquals(listOf("seeded"), row("OverlapBoard", "left").codes(cards))
        }
        start(MIGRATE_EXISTING, listOf(read), policy) {}
        val edits = listOf(
            MigrationScript("set-client-inverse") {
                row("OverlapCard", "seeded").setLink(board, row("OverlapBoard", "right"))
            },
            MigrationScript("remove-through-current-end") {
                row("OverlapBoard", "left").removeLink(cards, row("OverlapCard", "seeded"))
            },
            MigrationScript("add-through-current-end") {
                row("OverlapBoard", "right").addLink(cards, row("OverlapCard", "floating"))
            },
        )
        val rename = MigrationScript("rename-before-protected-edit") {
            row("OverlapBoard", "left").setString("marker", "should roll back")
        }
        for (edit in edits) {
            val scripts = listOf(read, rename, edit)
            val failure = rejectStart(MIGRATE_EXISTING, scripts, policy)
            assertTrue("client-owned historical relationship: $inverse" in failure.message.orEmpty(), "$failure")
            assertSeededBoards(scripts, pending = listOf(rename.id, edit.id), forwardOnly = false)
            readDisk { db ->
                db.activeTransaction.query("select from OverlapBoard").use {
                    assertTrue(it.vertexStream().noneMatch { row -> row.hasProperty("marker") })
                }
            }
        }
    }

    private fun seedBoardPair() {
        install(PairedBoard, PairedCard)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = PairedBoard.new { code = "left" }
                PairedBoard.new { code = "right" }
                PairedCard.new { code = "seeded"; board = left }
                PairedCard.new { code = "floating" }
            }
        }
        install(DirectedBoard, UnpairedCard)
    }

    private fun rejectInconsistentSingleton(catalog: List<MigrationScript>) {
        val failure = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any {
            it.message.orEmpty().contains("Inconsistent reciprocal membership")
        }, "$failure")
    }

    private fun assertSeededBoards(catalog: List<MigrationScript>, pending: List<String>, forwardOnly: Boolean) =
        readDisk { session ->
            assertEquals(pending, ScalarMigrationScripts(catalog).pendingIds(session))
            val left = if (forwardOnly) listOf("floating", "seeded") else listOf("seeded")
            assertEquals(mapOf("left" to left, "right" to emptyList()), session.memberships("OverlapBoard", "OverlapBoard__cards_link"))
            assertEquals(mapOf("floating" to emptyList(), "seeded" to listOf("left")),
                session.memberships("OverlapCard", "OverlapCard__board_link"))
        }

    @Test
    fun movesRetainedAggregationThroughPairWhileReadingCurrentDirectedEnd() = isolated {
        install(PairedFolder, PairedDocument)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = PairedFolder.new { code = "left" }
                PairedFolder.new { code = "right" }
                PairedDocument.new { code = "document"; folder = left }
            }
        }
        install(CurrentFolder, DirectedDocument)
        start(MIGRATE_EXISTING) {}
        readDisk { session ->
            val child = session.schema.getClass("OverlapDocument")
            assertNull(child.getProperty(PARENT_TO_CHILD_FIELD))
            assertNull(child.getProperty(CHILD_TO_PARENT_FIELD))
        }
        val current = link("OverlapDocument", "folder", "OverlapFolder")
        val (parent, children) = parent("OverlapDocument", "folder") opposite children("OverlapFolder", "documents")
        var moves = 0
        val move = MigrationScript("move-retained-document") {
            moves++
            val document = row("OverlapDocument", "document")
            val left = row("OverlapFolder", "left")
            val right = row("OverlapFolder", "right")
            assertEquals("left", document.getLink(current)?.getStringNotNull("code"))
            assertEquals(listOf("document"), left.codes(children))
            document.setLink(parent, right)
            assertEquals("right", document.getLink(current)?.getStringNotNull("code"))
            assertEquals("right", document.getLink(parent)?.getStringNotNull("code"))
            assertEquals(emptyList(), left.codes(children))
            assertEquals(listOf("document"), right.codes(children))
        }
        fun reopen() = start(OPEN_EXISTING, listOf(move)) { store ->
            store.transactional(readonly = true) {
                assertEquals("right", DirectedDocument.all().toList().single().folder.code)
            }
        }
        reopen()
        assertAggregationOnDisk()

        var attempted = false
        var returned = false
        val bad = MigrationScript("wrong-aggregation-roles") {
            val document = row("OverlapDocument", "document")
            document.setLink(parent, row("OverlapFolder", "left"))
            assertEquals("left", document.getLink(current)?.getStringNotNull("code"))
            // Same endpoint names and cardinalities do not make an ordinary pair an aggregation.
            val (wrong, _) = link("OverlapDocument", "folder") opposite links("OverlapFolder", "documents")
            attempted = true
            document.setLink(wrong, row("OverlapFolder", "right"))
            returned = true
        }
        val failedCatalog = listOf(move, bad)
        rejectStart(OPEN_EXISTING, failedCatalog)
        assertTrue(attempted && !returned, "The conflicting aggregation roles must be rejected at use")
        readDisk { session ->
            assertEquals(listOf(bad.id), ScalarMigrationScripts(failedCatalog).pendingIds(session))
        }
        assertAggregationOnDisk()
        reopen()
        assertEquals(1, moves)
    }

    private fun assertAggregationOnDisk() = readDisk { session ->
        assertEquals(mapOf("document" to listOf("right")), session.memberships("OverlapDocument", "OverlapDocument__folder_link"))
        assertEquals(mapOf("left" to emptyList(), "right" to listOf("document")), session.memberships("OverlapFolder", "OverlapFolder__documents_link"))
        val roles = session.activeTransaction.query("select from OverlapDocument").use { rows ->
            val document = rows.entityStream().iterator().asSequence().single() as EntityImpl
            document.rawEntries.filter {
                (it.key == CHILD_TO_PARENT_FIELD || it.key == PARENT_TO_CHILD_FIELD) && it.value.exists()
            }.associate { it.key to it.value.value }
        }
        assertEquals(mapOf(CHILD_TO_PARENT_FIELD to "folder", PARENT_TO_CHILD_FIELD to "documents"), roles)
    }

    private fun MigrationContext.row(type: String, code: String) = query(type).single { it.getStringNotNull("code") == code }

    private fun MigrationRecord.codes(link: MigrationLink<MigrationLink.Kind.Many>): List<String> =
        getLinks(link).map { it.getStringNotNull("code") }.sorted()

    private fun DatabaseSessionEmbedded.memberships(type: String, edge: String): Map<String, List<String>> =
        activeTransaction.query("select from $type").use { rows ->
            rows.vertexStream().iterator().asSequence().associate { source ->
                assertNotNull(source.getProperty<String>("code")) to source.getVertices(Direction.OUT, edge).map {
                    assertNotNull(it.getProperty<String>("code"))
                }.sorted()
            }
        }

    class IndependentOptionalParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndependentOptionalParent>("OptionalParent")
        var code by xdRequiredStringProp(indexed = false)
    }

    class IndependentOptionalChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndependentOptionalChild>("OptionalChild")
        var code by xdRequiredStringProp(indexed = false)
    }

    class OptionalParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalParent>("OptionalParent")
        var code by xdRequiredStringProp(indexed = false)
        var child by xdChild0_1(OptionalChild::parent)
    }

    class OptionalChild(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalChild>("OptionalChild")
        var code by xdRequiredStringProp(indexed = false)
        var parent: OptionalParent? by xdMultiParent(OptionalParent::child)
    }

    class PairedBoard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedBoard>("OverlapBoard")
        var code by xdRequiredStringProp(indexed = false)
        val cards: XdMutableQuery<PairedCard> by xdLink0_N(PairedCard::board)
    }

    class PairedCard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedCard>("OverlapCard")
        var code by xdRequiredStringProp(indexed = false)
        var board: PairedBoard? by xdLink0_1(PairedBoard::cards)
    }

    class DirectedBoard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedBoard>("OverlapBoard")
        var code by xdRequiredStringProp(indexed = false)
        val cards: XdMutableQuery<UnpairedCard> by xdLink0_N(UnpairedCard)
    }

    class UnpairedCard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UnpairedCard>("OverlapCard")
        var code by xdRequiredStringProp(indexed = false)
    }

    class PairedRequest(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedRequest>("OverlapRequest")
        var code by xdRequiredStringProp(indexed = false)
        var approver: PairedApprover? by xdLink0_1(PairedApprover::request)
    }

    class PairedApprover(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedApprover>("OverlapApprover")
        var code by xdRequiredStringProp(indexed = false)
        var request: PairedRequest? by xdLink0_1(PairedRequest::approver)
    }

    class DirectedRequest(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedRequest>("OverlapRequest")
        var code by xdRequiredStringProp(indexed = false)
        var approver: UnpairedApprover? by xdLink0_1(UnpairedApprover)
    }

    class UnpairedApprover(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UnpairedApprover>("OverlapApprover")
        var code by xdRequiredStringProp(indexed = false)
    }

    class PairedFolder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedFolder>("OverlapFolder")
        var code by xdRequiredStringProp(indexed = false)
        val documents: XdMutableQuery<PairedDocument> by xdChildren0_N(PairedDocument::folder)
    }

    class PairedDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PairedDocument>("OverlapDocument")
        var code by xdRequiredStringProp(indexed = false)
        var folder: PairedFolder by xdParent(PairedFolder::documents)
    }

    class CurrentFolder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CurrentFolder>("OverlapFolder")
        var code by xdRequiredStringProp(indexed = false)
    }

    class DirectedDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedDocument>("OverlapDocument")
        var code by xdRequiredStringProp(indexed = false)
        var folder: CurrentFolder by xdLink1(CurrentFolder)
    }
}
