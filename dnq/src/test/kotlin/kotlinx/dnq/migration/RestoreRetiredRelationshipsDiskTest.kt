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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RestoreRetiredRelationshipsDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun restoresPopulatedReciprocalBagsAndByValueIndexWithoutChangingIdentities() = isolated {
        install(LinkedBoard, LinkedCard)
        val ids = start(CREATE_ONLY) { store ->
            store.transactional {
                val left = LinkedBoard.new { name = "left" }
                LinkedBoard.new { name = "right" }
                val first = LinkedCard.new { name = "first"; board = left }
                val second = LinkedCard.new { name = "second"; board = left }
                mapOf("left" to left.xdId, "first" to first.xdId, "second" to second.xdId)
            }
        }
        val oldEdge = readDisk { session -> session.edgeId("RestoreBoard__cards_link") }
        install(BareBoard, BareCard)
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy()) { }
        readDisk { session ->
            val edge = session.schema.getClass("RestoreBoard__cards_link")
            assertEquals("many", edge.getCustom(RETIRED_BAG))
            assertNull(session.schema.getClass("RestoreBoard").getProperty("out_RestoreBoard__cards_link"))
            assertNull(session.schema.getClass("RestoreCard").getProperty("in_RestoreBoard__cards_link"))
            assertEquals(oldEdge, session.edgeId("RestoreBoard__cards_link"))
        }
        install(LinkedBoard, LinkedCard)
        val aborted = rejectStart(MIGRATE_EXISTING, listOf(MigrationScript("abort-restoration") {
            val (board, _) = bidirectional(optionalOne("RestoreCard", "board"), zeroOrMany("RestoreBoard", "cards"))
            rows("RestoreCard").single { it.requireText("name") == "first" }.setLink(board, null)
            error("abort restoration after schema preparation")
        }))
        assertTrue(generateSequence(aborted) { it.cause }.any { "abort restoration" in it.message.orEmpty() }, "$aborted")
        readDisk { session ->
            // Compatible DDL is prepared separately. The data change and ID must roll back together.
            assertNull(session.schema.getClass("RestoreBoard__cards_link").getCustom(RETIRED_BAG))
            assertNotNull(session.schema.getClass("RestoreBoard").getProperty("out_RestoreBoard__cards_link"))
            assertEquals(oldEdge, session.edgeId("RestoreBoard__cards_link"))
        }
        var retries = 0
        start(MIGRATE_EXISTING, listOf(MigrationScript("abort-restoration") { retries++ })) { store ->
            assertEquals(1, retries)
            store.transactional {
                val cards = LinkedCard.all().toList().associateBy { it.name }
                val boards = LinkedBoard.all().toList().associateBy { it.name }
                assertEquals(ids.getValue("first"), cards.getValue("first").xdId)
                assertEquals(ids.getValue("second"), cards.getValue("second").xdId)
                assertEquals(ids.getValue("left"), boards.getValue("left").xdId)
                assertEquals(setOf("first", "second"), boards.getValue("left").cards.toList().map { it.name }.toSet())
                assertTrue(cards.values.all { it.board?.xdId == boards.getValue("left").xdId })
                cards.getValue("first").board = boards.getValue("right")
                boards.getValue("left").cards.remove(cards.getValue("second"))
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val cards = LinkedCard.all().toList().associateBy { it.name }
                val boards = LinkedBoard.all().toList().associateBy { it.name }
                assertEquals(setOf("first"), boards.getValue("right").cards.toList().map { it.name }.toSet())
                assertTrue(boards.getValue("left").cards.toList().isEmpty())
                assertEquals("right", cards.getValue("first").board?.name)
                assertNull(cards.getValue("second").board)
            }
        }
        readDisk { session ->
            val edge = session.schema.getClass("RestoreBoard__cards_link")
            assertNull(edge.getCustom(RETIRED_BAG))
            assertEquals(1, session.edgeId("RestoreBoard__cards_link").size)
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "RestoreBoard_out_RestoreBoard__cards_link"))
            assertEquals("NOTUNIQUE", index.type)
            assertEquals(listOf("out_RestoreBoard__cards_link by value"), index.definition.fieldsToIndex)
            val right = session.row("RestoreBoard", "right")
            index.getRids(session, session.row("RestoreCard", "first").identity).use {
                assertEquals(listOf(right.identity), it.toList())
            }
            index.getRids(session, session.row("RestoreCard", "second").identity).use {
                assertFalse(it.iterator().hasNext())
            }
        }
    }

    @Test fun restoresPartialAuthorizedBagDeclarations() = existingDeclarations(1)
    @Test fun clearsMarkerWhenBothAuthorizedBagsAreAlreadyPresent() = existingDeclarations(2)

    private fun existingDeclarations(count: Int) = isolated {
        install(LinkedBoard, LinkedCard)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val board = LinkedBoard.new { name = "left" }
                LinkedCard.new { name = "first"; this.board = board }
            }
        }
        val original = readDisk { it.edgeId("RestoreBoard__cards_link") }
        install(BareBoard, BareCard)
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy()) { }
        disk { session ->
            val tx = session.begin()
            val edge = session.schema.getClass("RestoreBoard__cards_link")
            val incoming = session.schema.getClass("RestoreCard").createProperty("in_RestoreBoard__cards_link", PropertyType.LINKBAG)
            incoming.setLinkedClass(edge)
            if (count == 2) {
                val outgoing = session.schema.getClass("RestoreBoard")
                    .createProperty("out_RestoreBoard__cards_link", PropertyType.LINKBAG)
                outgoing.setLinkedClass(edge)
                outgoing.setMin("0")
            }
            tx.commit()
        }
        install(LinkedBoard, LinkedCard)
        start(MIGRATE_EXISTING) { store ->
            store.transactional(readonly = true) {
                val card = LinkedCard.all().toList().single()
                assertEquals("left", card.board?.name)
                assertEquals(listOf("first"), card.board?.cards?.toList()?.map { it.name })
            }
        }
        readDisk { session ->
            assertNull(session.schema.getClass("RestoreBoard__cards_link").getCustom(RETIRED_BAG))
            assertEquals(original, session.edgeId("RestoreBoard__cards_link"))
            assertNotNull(session.schema.getClass("RestoreBoard").getProperty("out_RestoreBoard__cards_link"))
            assertNotNull(session.schema.getClass("RestoreCard").getProperty("in_RestoreBoard__cards_link"))
        }
    }

    @Test
    fun restoresPopulatedDirectedSingletonWithItsOriginalWidth() = isolated {
        install(BareBoard, DirectedCard)
        val cardId = start(CREATE_ONLY) { store ->
            store.transactional {
                val board = BareBoard.new { name = "left" }
                DirectedCard.new { name = "first"; this.board = board }.xdId
            }
        }
        val original = readDisk { it.edgeId("RestoreCard__board_link") }
        install(BareBoard, BareCard)
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy()) { }
        readDisk { session ->
            assertEquals("one", session.schema.getClass("RestoreCard__board_link").getCustom(RETIRED_BAG))
            assertNull(session.schema.getClass("RestoreCard").getProperty("out_RestoreCard__board_link"))
        }
        install(BareBoard, DirectedCard)
        start(MIGRATE_EXISTING) { store ->
            store.transactional {
                val card = DirectedCard.all().toList().single()
                assertEquals(cardId, card.xdId)
                assertEquals("left", card.board?.name)
                card.board = null
            }
        }
        readDisk { session ->
            assertNull(session.schema.getClass("RestoreCard__board_link").getCustom(RETIRED_BAG))
            assertTrue(original.isNotEmpty())
            assertTrue(session.edgeId("RestoreCard__board_link").isEmpty())
            val outgoing = assertNotNull(session.schema.getClass("RestoreCard").getProperty("out_RestoreCard__board_link"))
            assertEquals("0", outgoing.min)
            assertEquals("1", outgoing.max)
        }
    }

    @Test
    fun refusesUnknownRetirementMarkerWithoutChangingStoredEdges() = isolated {
        install(LinkedBoard, LinkedCard)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val board = LinkedBoard.new { name = "left" }
                LinkedCard.new { name = "first"; this.board = board }
            }
        }
        val original = readDisk { it.edgeId("RestoreBoard__cards_link") }
        install(BareBoard, BareCard)
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy()) { }
        disk { session ->
            val tx = session.begin()
            session.schema.getClass("RestoreBoard__cards_link").setCustom(RETIRED_BAG, "unrecognized")
            tx.commit()
        }
        install(LinkedBoard, LinkedCard)
        val failure = rejectStart(MIGRATE_EXISTING)
        assertTrue(generateSequence(failure) { it.cause }.any {
            "Unknown retired relationship marker" in it.message.orEmpty()
        }, "$failure")
        readDisk { session ->
            assertEquals("unrecognized", session.schema.getClass("RestoreBoard__cards_link").getCustom(RETIRED_BAG))
            assertEquals(original, session.edgeId("RestoreBoard__cards_link"))
            assertNull(session.schema.getClass("RestoreBoard").getProperty("out_RestoreBoard__cards_link"))
        }
    }

    @Test
    fun incompatibleReusedBagNameCannotBeClaimedByRetiredEdge() = isolated {
        install(LinkedBoard, LinkedCard)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val board = LinkedBoard.new { name = "left" }
                LinkedCard.new { name = "first"; this.board = board }
            }
        }
        install(BareBoard, BareCard)
        start(MIGRATE_EXISTING, cleanup = MigrationCleanupPolicy()) { }
        disk { session ->
            val tx = session.begin()
            session.schema.getClass("RestoreBoard").createProperty("out_RestoreBoard__cards_link", PropertyType.LINKBAG)
                .setLinkedClass(session.schema.getClass("RestoreCard__board_link"))
            tx.commit()
        }
        install(LinkedBoard, LinkedCard)
        val failure = rejectStart(MIGRATE_EXISTING)
        assertTrue(generateSequence(failure) { it.cause }.any {
            "Competing retired relationship field" in it.message.orEmpty()
        }, "$failure")
        readDisk { session ->
            assertEquals("many", session.schema.getClass("RestoreBoard__cards_link").getCustom(RETIRED_BAG))
            assertEquals("RestoreCard__board_link", session.schema.getClass("RestoreBoard").getProperty("out_RestoreBoard__cards_link").linkedClass.name)
            assertEquals(1, session.edgeId("RestoreBoard__cards_link").size)
        }
    }

    private fun DatabaseSessionEmbedded.row(type: String, name: String) =
        activeTransaction.query("select from $type where name = ?", name).use {
            it.entityStream().iterator().asSequence().single() as EntityImpl
        }

    private fun DatabaseSessionEmbedded.edgeId(label: String) = activeTransaction.query("select from $label").use {
        it.entityStream().iterator().asSequence().map { row -> (row as EntityImpl).identity.toString() }.toList()
    }

    class LinkedBoard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LinkedBoard>("RestoreBoard") {
            override val nonUniqueCompositeIndices = listOf(listOf(LinkedBoard::cards))
        }
        var name by xdRequiredStringProp(indexed = false)
        val cards: XdMutableQuery<LinkedCard> by xdLink0_N(LinkedCard::board)
    }

    class LinkedCard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LinkedCard>("RestoreCard")
        var name by xdRequiredStringProp(indexed = false)
        var board: LinkedBoard? by xdLink0_1(LinkedBoard::cards)
    }

    class DirectedCard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedCard>("RestoreCard")
        var name by xdRequiredStringProp(indexed = false)
        var board: BareBoard? by xdLink0_1(BareBoard)
    }

    class BareBoard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareBoard>("RestoreBoard")
        var name by xdRequiredStringProp(indexed = false)
    }

    class BareCard(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareCard>("RestoreCard")
        var name by xdRequiredStringProp(indexed = false)
    }
}
