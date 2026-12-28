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

class ScriptFreeRelationshipTest : SchemaEvolutionTestBase() {
    @Test
    fun opensExistingAndAddsOptionalDirectedLinkWithoutScripts() = isolated {
        install(IssueV1, Label)
        val (issueIds, labelId) = start(CREATE_ONLY) { store ->
            store.transactional {
                val label = Label.new { name = "ready" }
                listOf("assigned", "untouched").associateWith { key -> IssueV1.new { name = key }.xdId } to label.xdId
            }
        }
        readDisk { session -> assertNull(session.schema.getClass("Issue").getProperty("out_Issue__label_link")) }

        install(IssueV2, Label)
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val issues = IssueV2.all().toList().associateBy { it.name }
                val label = Label.all().toList().single()
                assertEquals(issueIds, issues.mapValues { it.value.xdId })
                assertEquals(labelId, label.xdId)
                assertTrue(issues.values.all { it.label == null })
                issues.getValue("assigned").label = label
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val issues = IssueV2.all().toList().associateBy { it.name }
                assertEquals(issueIds, issues.mapValues { it.value.xdId })
                assertEquals(labelId, issues.getValue("assigned").label?.xdId)
                assertNull(issues.getValue("untouched").label)
            }
        }
        readDisk { session ->
            val bag = assertNotNull(session.schema.getClass("Issue").getProperty("out_Issue__label_link"))
            assertEquals("Issue__label_link", bag.linkedClass?.name)
            assertFalse(bag.isMandatory || bag.isNotNull)
            session.assertEmptyHistory()
        }
    }

    @Test
    fun doesNotAdoptPartialRelationshipStorageAsANewDeclaration() = isolated {
        install(IssueV1, Label)
        start(CREATE_ONLY) { }
        disk { session ->
            val tx = session.begin()
            session.schema.createEdgeClass("Issue__label_link")
            tx.commit()
        }
        install(IssueV2, Label)
        for (mode in listOf(OPEN_EXISTING, MIGRATE_EXISTING)) {
            val failure = rejectStart(mode)
            assertTrue(generateSequence(failure) { it.cause }.any { "Issue__label_link" in it.message.orEmpty() }, "$failure")
        }
        readDisk { session ->
            assertNull(session.schema.getClass("Issue").getProperty("out_Issue__label_link"))
            assertNull(session.schema.getClass("Label").getProperty("in_Issue__label_link"))
            session.assertEmptyHistory()
        }
    }

    @Test
    fun addsNewClassReciprocalLinkAndNonuniqueNativeIndexWithoutScripts() = isolated {
        install(BoardV1)
        val boardIds = start(CREATE_ONLY) { store ->
            store.transactional { listOf("left", "right").associateWith { key -> BoardV1.new { name = key }.xdId } }
        }
        val indexName = "Board_out_Board__cards_link"
        install(BoardV2, Card)
        val cardIds = start(MIGRATE_EXISTING) { store ->
            store.transactional {
                val boards = BoardV2.all().toList().associateBy { it.name }
                assertEquals(boardIds, boards.mapValues { it.value.xdId })
                assertTrue(boards.values.all { it.cards.toList().isEmpty() })
                assertTrue(Card.all().toList().isEmpty())
                val left = boards.getValue("left")
                val first = Card.new { name = "first" }
                left.cards.add(first)
                val second = Card.new { name = "second"; board = left }
                assertEquals(left.xdId, first.board?.xdId)
                mapOf("first" to first.xdId, "second" to second.xdId)
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val boards = BoardV2.all().toList().associateBy { it.name }
                val cards = Card.all().toList().associateBy { it.name }
                val left = boards.getValue("left")
                assertEquals(cardIds.values.toSet(), left.cards.toList().map { it.xdId }.toSet())
                assertTrue(cards.values.all { it.board?.xdId == left.xdId })
                cards.getValue("first").board = boards.getValue("right")
                left.cards.remove(cards.getValue("second"))
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val boards = BoardV2.all().toList().associateBy { it.name }
                val cards = Card.all().toList().associateBy { it.name }
                assertEquals(boardIds, boards.mapValues { it.value.xdId })
                assertEquals(cardIds, cards.mapValues { it.value.xdId })
                assertEquals(mapOf("left" to emptySet(), "right" to setOf("first")), boards.mapValues { (_, board) ->
                    board.cards.toList().map { it.name }.toSet()
                })
                assertEquals(mapOf("first" to "right", "second" to null), cards.mapValues { it.value.board?.name })
            }
        }
        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName))
            assertEquals("NOTUNIQUE", index.type)
            assertEquals("Board", index.definition.className)
            assertEquals(listOf("out_Board__cards_link by value"), index.definition.fieldsToIndex)
            val right = session.namedRow("Board", "right")
            index.getRids(session, session.namedRow("Card", "first").identity).use { assertEquals(listOf(right.identity), it.toList()) }
            index.getRids(session, session.namedRow("Card", "second").identity).use { assertFalse(it.iterator().hasNext()) }
            session.assertEmptyHistory()
        }
    }

    private fun DatabaseSessionEmbedded.namedRow(type: String, name: String) =
        activeTransaction.query("select from $type where name = ?", name).use {
            it.entityStream().iterator().asSequence().single() as EntityImpl
        }

    private fun DatabaseSessionEmbedded.assertEmptyHistory() {
        activeTransaction.query("select from DnqMigrationHistory").use {
            val record = it.entityStream().iterator().asSequence().single() as EntityImpl
            assertTrue(assertNotNull(record.getEmbeddedSet<String>("completedIds")).isEmpty())
        }
    }

    class IssueV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IssueV1>("Issue")
        var name by xdRequiredStringProp(indexed = false)
    }

    class IssueV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IssueV2>("Issue")
        var name by xdRequiredStringProp(indexed = false)
        var label: Label? by xdLink0_1(Label)
    }

    class Label(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Label>()
        var name by xdRequiredStringProp(indexed = false)
    }

    class BoardV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BoardV1>("Board")
        var name by xdRequiredStringProp(indexed = false)
    }

    class BoardV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BoardV2>("Board") {
            override val nonUniqueCompositeIndices = listOf(listOf(BoardV2::cards))
        }
        var name by xdRequiredStringProp(indexed = false)
        val cards: XdMutableQuery<Card> by xdLink0_N(Card::board)
    }

    class Card(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Card>()
        var name by xdRequiredStringProp(indexed = false)
        var board: BoardV2? by xdLink0_1(BoardV2::cards)
    }
}
