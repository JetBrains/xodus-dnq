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

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransactionalByValueDropDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun obsoleteUniqueDropRollsBackWithScriptAndCommitsDuplicateOnRetry() = isolated {
        val old = seed()
        val originalId = readDisk {
            assertNotNull(it.sharedContext.indexManager.getIndex(it, UNIQUE)).indexId
        }
        val stockId = readDisk { it.stockIndexId() }
        install(PlainIssue, Project)
        val link = directed(optionalOne("Issue", "project"), "Project")
        val failure = IllegalStateException("abort after duplicate assignment")
        var abort = true
        var runs = 0
        val catalog = listOf(MigrationScript("move-to-duplicate-project") {
            runs++
            val second = rows("Issue").single { it.requireText("name") == "second" }
            val left = rows("Project").single { it.requireText("name") == "left" }
            second.setLink(link, left)
            assertEquals("left", second.linkedRow(link)?.requireText("name"))
            if (abort) throw failure
        })
        val rejected = rejectStart(MIGRATE_EXISTING, catalog)
        assertTrue(generateSequence(rejected) { it.cause }.any { it === failure }, "$rejected")
        assertEquals(1, runs)
        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, UNIQUE))
            assertEquals(originalId, index.indexId)
            assertEquals("UNIQUE", index.type)
            assertEquals(listOf("scope", "out_Issue__project_link by value"), index.definition.fieldsToIndex)
            for ((target, owner) in old) {
                val key = CompositeKey(1, session.row("Project", target).identity)
                index.getRids(session, key).use { assertEquals(listOf(owner), it.toList()) }
            }
            assertEquals(listOf("left", "right"), session.targets())
            assertEquals(old.getValue("left"), session.row("Issue", "first").identity)
            assertEquals(old.getValue("right"), session.row("Issue", "second").identity)
            assertEquals(listOf("move-to-duplicate-project"), ScalarMigrationScripts(catalog).pendingIds(session))
            assertEquals(stockId, session.stockIndexId())
            session.assertStockEdges()
        }
        for (target in old.keys) {
            disk { session ->
                val tx = session.begin()
                val duplicate = kotlin.test.assertFailsWith<RecordDuplicatedException> {
                    session.move(if (target == "left") "second" else "first", target)
                    tx.commit()
                }
                assertEquals(UNIQUE, duplicate.indexName)
                if (tx.isActive) tx.rollback()
            }
        }

        abort = false
        start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                val issues = PlainIssue.all().toList().associateBy { it.name }
                assertEquals(setOf("first", "second"), issues.keys)
                assertEquals(listOf("left", "left"), listOf("first", "second").map { issues.getValue(it).project?.name })
            }
        }
        assertEquals(2, runs)
        readDisk { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, UNIQUE))
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(session))
            assertEquals(listOf("left", "left"), session.targets())
            assertEquals(old.getValue("left"), session.row("Issue", "first").identity)
            assertEquals(old.getValue("right"), session.row("Issue", "second").identity)
            assertEquals(stockId, session.stockIndexId())
            session.assertStockEdges()
        }
        start(OPEN_EXISTING, catalog) { }
        assertEquals(2, runs)
    }

    @Test
    fun populatedNonuniqueDropRollsBackThenCommitsAcrossColdReopens() = isolated {
        install(NonuniqueIssue, Project)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Project.new { name = "left" }
                NonuniqueIssue.new { name = "first"; scope = 1; project = left }
                NonuniqueIssue.new { name = "second"; scope = 1; project = left }
            }
        }
        val original = readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, NONUNIQUE))
            assertEquals("NOTUNIQUE", index.type)
            assertEquals(listOf("scope", "out_Issue__project_link by value"), index.definition.fieldsToIndex)
            index.getRids(session, CompositeKey(1, session.row("Project", "left").identity)).use {
                it.toList().toSet().also { ids ->
                    assertEquals(setOf(session.row("Issue", "first").identity, session.row("Issue", "second").identity), ids)
                }
            }
        }
        val stockId = readDisk { it.stockIndexId() }
        disk { session ->
            val tx = session.begin()
            session.sharedContext.indexManager.dropIndex(session, NONUNIQUE)
            assertNull(session.sharedContext.indexManager.getIndex(session, NONUNIQUE))
            tx.rollback()
        }
        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, NONUNIQUE))
            index.getRids(session, CompositeKey(1, session.row("Project", "left").identity)).use {
                assertEquals(original, it.toList().toSet())
            }
            assertEquals(stockId, session.stockIndexId())
            session.assertStockEdges()
        }
        disk { session ->
            val tx = session.begin()
            session.sharedContext.indexManager.dropIndex(session, NONUNIQUE)
            tx.commit()
        }
        readDisk { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, NONUNIQUE))
            assertEquals(listOf("left", "left"), session.targets())
            assertEquals(stockId, session.stockIndexId())
            session.assertStockEdges()
        }
    }

    private fun seed(): Map<String, RID> {
        install(Issue, Project)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Project.new { name = "left" }
                val right = Project.new { name = "right" }
                Issue.new { name = "first"; scope = 1; project = left }
                Issue.new { name = "second"; scope = 1; project = right }
            }
        }
        return readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, UNIQUE))
            assertEquals("UNIQUE", index.type)
            assertEquals(listOf("scope", "out_Issue__project_link by value"), index.definition.fieldsToIndex)
            mapOf("left" to session.row("Issue", "first").identity,
                "right" to session.row("Issue", "second").identity).also { owners ->
                for ((target, owner) in owners) {
                    index.getRids(session, CompositeKey(1, session.row("Project", target).identity)).use {
                        assertEquals(listOf(owner), it.toList())
                    }
                }
                session.assertStockEdges()
            }
        }
    }

    private fun DatabaseSessionEmbedded.row(type: String, name: String): VertexEntityImpl =
        activeTransaction.query("select from $type where name = ?", name).use {
            it.vertexStream().iterator().asSequence().single() as VertexEntityImpl
        }

    private fun DatabaseSessionEmbedded.move(issue: String, project: String) {
        val source = row("Issue", issue)
        source.getEdges(Direction.OUT, EDGE).single().delete()
        source.addEdge(row("Project", project), EDGE)
    }

    private fun DatabaseSessionEmbedded.targets(): List<String> = listOf("first", "second").map { issue ->
        row("Issue", issue).getVertices(Direction.OUT, EDGE).single().getProperty<String>("name")!!
    }

    private fun DatabaseSessionEmbedded.stockIndexId(): Int {
        val index = assertNotNull(sharedContext.indexManager.getIndex(this, STOCK))
        assertEquals("UNIQUE", index.type)
        assertEquals(EDGE, index.definition.className)
        assertEquals(listOf("in", "out"), index.definition.properties)
        return index.indexId
    }

    private fun DatabaseSessionEmbedded.assertStockEdges() {
        val stock = assertNotNull(sharedContext.indexManager.getIndex(this, STOCK))
        for (name in listOf("first", "second")) {
            val source = row("Issue", name)
            val destination = source.getVertices(Direction.OUT, EDGE).single()
            stock.getRids(this, CompositeKey(destination.identity, source.identity)).use {
                assertEquals(1L, it.count())
            }
        }
    }

    class Issue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Issue>("Issue") {
            override val compositeIndices: List<List<KProperty1<Issue, *>>> =
                listOf(listOf(Issue::project, Issue::scope))
        }
        var name by xdRequiredStringProp(indexed = false)
        var scope by xdRequiredIntProp(indexed = false)
        var project: Project? by xdLink0_1(Project)
    }

    class PlainIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PlainIssue>("Issue")
        var name by xdRequiredStringProp(indexed = false)
        var scope by xdRequiredIntProp(indexed = false)
        var project: Project? by xdLink0_1(Project)
    }

    class NonuniqueIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NonuniqueIssue>("Issue") {
            override val nonUniqueCompositeIndices: List<List<KProperty1<NonuniqueIssue, *>>> =
                listOf(listOf(NonuniqueIssue::project, NonuniqueIssue::scope))
        }
        var name by xdRequiredStringProp(indexed = false)
        var scope by xdRequiredIntProp(indexed = false)
        var project: Project? by xdLink0_1(Project)
    }

    class Project(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Project>("Project")
        var name by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val EDGE = "Issue__project_link"
        const val UNIQUE = "Issue_out_Issue__project_link_scope_unique"
        const val NONUNIQUE = "Issue_out_Issue__project_link_scope"
        const val STOCK = "Issue__project_link_in_out_unique"
    }
}
