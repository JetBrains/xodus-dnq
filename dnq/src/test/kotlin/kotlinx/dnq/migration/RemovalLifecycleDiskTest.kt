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

import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.*

class RemovalLifecycleDiskTest : SchemaEvolutionTestBase() {
    private val purge = MigrationCleanupPolicy(purgeObsoleteData = true, isClientProperty = ::client)
    private val normal = MigrationCleanupPolicy(isClientProperty = ::client)
    private fun client(owner: String, field: String) = owner == "Article" && field == "tenant"

    @Test fun directRemovalIncludesDataCreatedBySkippedScripts() = upgrade(stepped = false)
    @Test fun laterPurgeFindsUndeclaredValuesAfterNormalRetirement() = upgrade(stepped = true)

    private fun upgrade(stepped: Boolean) = isolated {
        install(Original, Author, LegacyNote)
        val originalId = start(CREATE_ONLY) { store ->
            store.transactional {
                val ada = Author.new { name = "Ada" }
                Author.new { name = "Bea" }
                val article = Original.new { title = "item"; old = "archived"; tenant = "customer"; editor = ada }
                LegacyNote.new { text = "published"; articleRef = article }
                article.xdId
            }
        }
        val editor = directed(optionalOne("Article", "editor"), "Author")
        val noteArticle = directed(optionalOne("LegacyNote", "articleRef"), "Article")
        val (author, works) = bidirectional(optionalOne("Article", "author"), zeroOrMany("Author", "works"))
        val entered = mutableListOf<String>()
        val publish = MigrationScript("publish") {
            entered += "publish"
            val note = rows("LegacyNote").single()
            val article = assertNotNull(note.linkedRow(noteArticle))
            article.writeText("title", note.requireText("text"))
            note.delete()
            assertTrue(rows("LegacyNote").none())
            val ada = assertNotNull(article.linkedRow(editor))
            assertNull(article.linkedRow(author))
            article.setLink(author, ada)
            assertEquals(article.localId, ada.linkedRows(works).single().localId)
        }
        var abort = true
        val summarize = MigrationScript("summarize") {
            entered += "summarize"
            val article = rows("Article").single()
            val ada = assertNotNull(article.linkedRow(author))
            val bea = rows("Author").single { it.requireText("name") == "Bea" }
            article.setLink(editor, bea)
            val value = listOf(article.requireText("title"), article.requireText("old"), ada.requireText("name"),
                assertNotNull(article.linkedRow(editor)).requireText("name")).joinToString(":")
            article.writeText("summary", value)
            if (abort) error("abort cleanup upgrade")
        }
        val scripts = listOf(publish, summarize)
        if (stepped) {
            install(Middle, Author)
            start(MIGRATE_EXISTING, listOf(publish), normal) {}
            readDisk { db ->
                assertNull(db.schema.getClass("LegacyNote"))
                assertNull(db.schema.getClass("LegacyNote__articleRef_link"))
                assertNull(db.schema.getClass("Article").getProperty("out_Article__editor_link"))
                assertNull(db.schema.getClass("Article").getProperty("old"))
                assertEquals(1L, db.countClass("Article__editor_link", false))
                assertEquals(1L, db.countClass("Article__author_link", false))
                assertFalse(db.schema.indexExists("Article_old"))
            }
        }
        install(Final, Author)
        val failure = rejectStart(MIGRATE_EXISTING, scripts, purge)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == "abort cleanup upgrade" }, "$failure")
        readDisk { db ->
            assertEquals(if (stepped) listOf("summarize") else listOf("publish", "summarize"),
                ScalarMigrationScripts(scripts).pendingIds(db))
            if (!stepped) {
                assertEquals(1L, db.countClass("LegacyNote", false))
                assertEquals(1L, db.countClass("LegacyNote__articleRef_link", false))
                assertNull(db.schema.getClass("Article__author_link"))
                assertNull(db.schema.getClass("Article__editor_link").getCustom(RETIRED_BAG))
            }
        }
        abort = false
        for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING, MIGRATE_EXISTING)) {
            start(mode, scripts, if (mode == OPEN_EXISTING) normal else purge) { store ->
                store.transactional(readonly = true) {
                    val article = Final.all().toList().single()
                    assertEquals(originalId, article.xdId)
                    assertEquals("published:archived:Ada:Bea", article.summary)
                    assertEquals(setOf("Ada", "Bea"), Author.all().toList().map { it.name }.toSet())
                }
            }
        }
        assertEquals(if (stepped) listOf("publish", "summarize", "summarize")
            else listOf("publish", "summarize", "publish", "summarize"), entered)
        readDisk { db ->
            for (type in listOf("LegacyNote", "LegacyNote__articleRef_link", "Article__editor_link", "Article__author_link", "Author__works_link")) {
                assertNull(db.schema.getClass(type), type)
            }
            assertEquals(emptyList(), ScalarMigrationScripts(scripts).pendingIds(db))
            db.activeTransaction.query("select from Article").use { result ->
                val row = result.entityStream().iterator().asSequence().single() as EntityImpl
                assertFalse(row.hasProperty("old"))
                assertEquals("customer", row.getProperty<String>("tenant"))
            }
        }
    }

    @Test fun explicitValueRemovalIsScopedAtomicAndDoesNotRequirePurge() = isolated {
        install(Original, Author)
        start(CREATE_ONLY) { store -> store.transactional {
            Original.new { title = "only"; old = "legacy"; tenant = "customer" }
        } }
        install(Middle, Author)
        for (field in listOf("title", "tenant", "localEntityId")) {
            val blocked = MigrationScript("explicit") {
                val row = rows("Article").single()
                row.removeObsoleteValue("old")
                assertFalse(row.has("old"))
                row.removeObsoleteValue(field)
            }
            val failure = rejectStart(MIGRATE_EXISTING, listOf(blocked), normal)
            assertTrue(failure.message.orEmpty().contains("Not a removable"), "$failure")
        }
        val remove = MigrationScript("explicit") {
            val row = rows("Article").single()
            row.writeText("title", row.requireText("old"))
            row.removeObsoleteValue("old")
        }
        start(MIGRATE_EXISTING, listOf(remove), normal) {}
        start(OPEN_EXISTING, listOf(remove), normal) { store ->
            store.transactional { assertEquals("legacy", Middle.all().toList().single().title) }
        }
        readDisk { session ->
            session.activeTransaction.query("select from Article").use { result ->
                val row = result.entityStream().iterator().asSequence().single() as EntityImpl
                assertFalse(row.hasProperty("old"))
                assertEquals("customer", row.getProperty<String>("tenant"))
            }
        }
    }

    @Test fun purgingAnIndexedSubclassPreservesTheInheritedLinksOfLiveSiblings() = isolated {
        install(Manuscript, Draft, Published, Author)
        val saved = start(CREATE_ONLY) { store ->
            store.transactional {
                val editor = Author.new { name = "editor" }
                repeat(70) { Draft.new { this.editor = editor } }
                Published.new { this.editor = editor }.xdId
            }
        }
        install(Manuscript, Published, Author)
        rejectStart(MIGRATE_EXISTING)
        start(MIGRATE_EXISTING, cleanup = purge) {}
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val survivor = Manuscript.all().toList().single()
                assertEquals(saved, survivor.xdId)
                assertEquals("editor", survivor.editor?.name)
            }
        }
        readDisk { db ->
            assertNull(db.schema.getClass("Draft"))
            assertEquals(1L, db.countClass("Manuscript__editor_link", false))
            val editor = db.activeTransaction.query("select from Author").use { it.vertexStream().iterator().asSequence().single().identity }
            val survivor = db.activeTransaction.query("select from Published").use { it.vertexStream().iterator().asSequence().single().identity }
            val index = assertNotNull(db.sharedContext.indexManager.getIndex(db, "Manuscript_out_Manuscript__editor_link"))
            assertEquals(listOf(survivor), index.getRids(db, editor).use { it.toList() })
        }
    }

    @Test fun remainingRowsBlockCommitOfPartialScriptDeletesAndHistory() = isolated {
        install(Original, Author, LegacyNote)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val article = Original.new { title = "item"; old = "history"; tenant = "protected" }
                repeat(2) { LegacyNote.new { text = "note$it"; articleRef = article } }
            }
        }
        install(Middle, Author)
        val script = MigrationScript("incomplete-delete") {
            rows("LegacyNote").first().delete()
            rows("Article").single().removeObsoleteValue("old")
        }
        assertContains(rejectStart(MIGRATE_EXISTING, listOf(script), normal).message.orEmpty(), "LegacyNote")
        readDisk { db ->
            assertEquals(listOf(script.id), ScalarMigrationScripts(listOf(script)).pendingIds(db))
            assertEquals(2L, db.countClass("LegacyNote", false))
            assertEquals(2L, db.countClass("LegacyNote__articleRef_link", false))
            db.activeTransaction.query("select from Article").use {
                assertEquals("history", it.toList().single().getProperty<String>("old"))
            }
        }
    }

    @Test fun purgeRunsOnlyAfterTheLastIntermediateConsumerAndDoesNotReplay() = isolated {
        install(Middle)
        start(CREATE_ONLY) { store -> store.transactional { Middle.new { title = "original" } } }
        install(Final)
        val field = MigrationIntermediateScalar("Article", "temporaryNote", String::class)
        val ran = mutableListOf<String>()
        val scripts = listOf(
            MigrationScript("stage", produces = field) {
                ran += "stage"
                rows("Article").single().writeIntermediate(field, "transformed")
            },
            MigrationScript("publish", consumes = field) {
                ran += "publish"
                val article = rows("Article").single()
                article.writeText("summary", article.requireIntermediate(field))
            },
        )
        start(MIGRATE_EXISTING, scripts, purge) {}
        start(OPEN_EXISTING, scripts) { store ->
            store.transactional { assertEquals("transformed", Final.all().toList().single().summary) }
        }
        readDisk { db ->
            assertNull(db.schema.getClass("Article").getProperty(field.name))
            db.activeTransaction.query("select from Article").use {
                assertFalse((it.entityStream().iterator().asSequence().single() as EntityImpl).hasProperty(field.name))
            }
        }
        assertEquals(listOf("stage", "publish"), ran)
        // The entire owner can also retire without invalidating the completed catalog.
        install(Author)
        start(MIGRATE_EXISTING, scripts, purge) {}
        start(OPEN_EXISTING, scripts) {}
        readDisk { db -> assertNull(db.schema.getClass("Article")) }
        assertEquals(listOf("stage", "publish"), ran)
    }

    @Test fun cannotRunPurgeDuringFreshCreation() = isolated {
        install(Author)
        assertContains(rejectStart(CREATE_ONLY, cleanup = purge).message.orEmpty(), "MIGRATE_EXISTING")
        assertTrue(folder.root.list().orEmpty().isEmpty())
    }

    open class Manuscript(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Manuscript>() {
            override val nonUniqueCompositeIndices = listOf(listOf(Manuscript::editor))
        }
        var editor by xdLink0_1(Author)
    }
    class Draft(entity: Entity) : Manuscript(entity) {
        companion object : XdNaturalEntityType<Draft>()
    }
    class Published(entity: Entity) : Manuscript(entity) {
        companion object : XdNaturalEntityType<Published>()
    }

    class Original(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Original>("Article")
        var title by xdRequiredStringProp(indexed = false)
        var old by xdRequiredStringProp(indexed = true)
        var tenant by xdRequiredStringProp(indexed = false)
        var editor by xdLink0_1(Author)
    }
    class Middle(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Middle>("Article")
        var title by xdRequiredStringProp(indexed = false)
    }
    class Final(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Final>("Article")
        var title by xdRequiredStringProp(indexed = false)
        var summary by xdRequiredStringProp(indexed = false)
    }
    class Author(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Author>()
        var name by xdRequiredStringProp(indexed = false)
    }
    class LegacyNote(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LegacyNote>()
        var text by xdRequiredStringProp(indexed = false)
        var articleRef by xdLink0_1(Original)
    }
}
