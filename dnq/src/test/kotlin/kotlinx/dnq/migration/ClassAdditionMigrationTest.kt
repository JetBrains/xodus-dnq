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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClassAdditionMigrationTest : SchemaEvolutionTestBase() {

    @Test
    fun addsStandaloneClassWithUniqueIndexWithoutScriptsAndAllocatesAfterReopen() = isolated {
        install(ExistingItem)
        val originalId = start(CREATE_ONLY) { store ->
            store.transactional { ExistingItem.new { code = "existing" }.xdId }
        }
        val (originalClass, originalRow) = readDisk { it.classId("ExistingItem") to it.rows("ExistingItem").getValue("existing") }
        install(ExistingItem, NewItem)

        var scriptsRan = false
        val pending = MigrationScript("requires-new-class") { scriptsRan = true }
        rejectStart(OPEN_EXISTING, listOf(pending))
        assertFalse(scriptsRan)
        readDisk { session ->
            assertNull(session.schema.getClass("NewItem"))
            assertFalse(session.schema.indexExists("NewItem_code_unique"))
            assertEquals(listOf(pending.id), ScalarMigrationScripts(listOf(pending)).pendingIds(session))
        }

        val first = start(MIGRATE_EXISTING) { store ->
            store.transactional {
                assertEquals(originalId, ExistingItem.all().toList().single().xdId)
                assertTrue(NewItem.all().toList().isEmpty())
                NewItem.new { code = "first" }.xdId
            }
        }
        val (addedClass, firstRow) = readDisk { session ->
            val code = session.schema.getClass("NewItem").getProperty("code")
            assertTrue(code.isMandatory && code.isNotNull)
            assertEquals(originalClass, session.classId("ExistingItem"))
            assertEquals(originalRow, session.rows("ExistingItem").getValue("existing"))
            session.classId("NewItem") to session.rows("NewItem").getValue("first")
        }
        assertTrue(originalClass != addedClass)

        val second = start(OPEN_EXISTING) { store ->
            val duplicate = assertFailsWith<ConstraintsValidationException> {
                store.transactional { NewItem.new { code = "first" } }
            }
            assertTrue(duplicate.causes.any { it is UniqueIndexViolationException }, "$duplicate")
            store.transactional {
                assertEquals(first, NewItem.filter { it.code eq "first" }.toList().single().xdId)
                ExistingItem.new { code = "next" }
                NewItem.new { code = "second" }.xdId
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(setOf(first, second), NewItem.all().toList().map { it.xdId }.toSet())
            }
        }
        readDisk { session ->
            val existing = session.rows("ExistingItem")
            val added = session.rows("NewItem")
            assertEquals(listOf(originalClass, addedClass), listOf(session.classId("ExistingItem"), session.classId("NewItem")))
            assertEquals(originalRow, existing.getValue("existing"))
            assertEquals(firstRow, added.getValue("first"))
            assertTrue(existing.getValue("next").localId > originalRow.localId)
            assertTrue(added.getValue("second").localId > firstRow.localId)
            val index = session.installed("NewItem_code_unique")
            assertEquals("UNIQUE", index.type)
            assertEquals(listOf("code"), index.definition.properties)
            for ((code, row) in added) index.getRids(session, code).use { assertEquals(listOf(row.rid), it.toList()) }
        }
    }

    @Test
    fun addsChildAndLeafToPopulatedIndexedParentAndRetriesAfterScriptAbort() = isolated {
        install(IndexedRoot)
        val parentId = start(CREATE_ONLY) { store -> store.transactional { IndexedRoot.new { code = "before" }.xdId } }
        val (parentClass, parentIndex, parentRow) = readDisk { session ->
            Triple(session.classId("IndexedRoot"), session.installed("IndexedRoot_code").indexId, session.rows("IndexedRoot").getValue("before"))
        }
        install(IndexedLeaf, IndexedRoot, IndexedChild)
        var fail = true
        var executions = 0
        val abort = IllegalStateException("after editing the existing parent")
        val script = MigrationScript("update-populated-parent") {
            assertTrue(rows("IndexedLeaf").none())
            rows("IndexedRoot", includeDescendants = false).single().writeText("code", "shared")
            executions++
            if (fail) throw abort
        }
        val catalog = listOf(script)
        val scripts = ScalarMigrationScripts(catalog)
        val failure = rejectStart(MIGRATE_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any { it === abort }, "$failure")
        val provisioned = readDisk { session ->
            assertEquals(listOf(script.id), scripts.pendingIds(session))
            assertEquals(mapOf("before" to parentRow), session.rows("IndexedRoot"))
            assertEquals(parentIndex, session.installed("IndexedRoot_code").indexId)
            listOf("IndexedChild", "IndexedLeaf").filter { session.schema.getClass(it) != null }.associateWith {
                assertTrue(session.rows(it).isEmpty())
                session.classId(it)
            }
        }

        fail = false
        val (childId, leafId) = start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional {
                assertEquals(parentId, IndexedRoot.filter { it.code eq "shared" }.toList().single().xdId)
                IndexedChild.new { code = "child" }.xdId to IndexedLeaf.new { code = "shared" }.xdId
            }
        }
        val (classes, originalLeaf) = readDisk { session ->
            val names = listOf("IndexedRoot", "IndexedChild", "IndexedLeaf")
            val ids = names.associateWith { session.classId(it) }
            assertEquals(3, ids.values.toSet().size)
            assertEquals(parentClass, ids.getValue("IndexedRoot"))
            for ((name, id) in provisioned) assertEquals(id, ids.getValue(name))
            ids to session.rows("IndexedLeaf").getValue("shared")
        }
        val laterLeaf = start(OPEN_EXISTING, catalog) { store ->
            store.transactional {
                assertEquals(setOf(parentId, leafId), IndexedRoot.filter { it.code eq "shared" }.toList().map { it.xdId }.toSet())
                IndexedLeaf.new { code = "later" }.xdId
            }
        }
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                assertEquals(setOf(parentId, childId, leafId, laterLeaf), IndexedRoot.all().toList().map { it.xdId }.toSet())
                assertEquals(childId, IndexedChild.filter { it.code eq "child" }.toList().single().xdId)
            }
        }
        readDisk { session ->
            val leaf = session.schema.getClass("IndexedLeaf")
            assertTrue("IndexedChild" in leaf.superClassesNames)
            assertEquals("IndexedRoot", leaf.getProperty("code").ownerClass.name)
            assertEquals(classes, classes.keys.associateWith { session.classId(it) })
            assertTrue(scripts.pendingIds(session).isEmpty())
            val leaves = session.rows("IndexedLeaf")
            assertEquals(originalLeaf, leaves.getValue("shared"))
            assertTrue(leaves.getValue("later").localId > originalLeaf.localId)
            val index = session.installed("IndexedRoot_code")
            assertEquals(parentIndex, index.indexId)
            index.getRids(session, "shared").use { assertEquals(setOf(parentRow.rid, originalLeaf.rid), it.toList().toSet()) }
            index.getRids(session, "later").use { assertEquals(listOf(leaves.getValue("later").rid), it.toList()) }
        }
        assertEquals(2, executions)
    }

    private data class RowId(val rid: RID, val localId: Long)

    private fun DatabaseSessionEmbedded.classId(name: String): Int =
        assertNotNull(schema.getClass(name).getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)).toInt()

    private fun DatabaseSessionEmbedded.rows(type: String): Map<String, RowId> = activeTransaction.query("select from $type").use { rows ->
        rows.entityStream().iterator().asSequence().map { it as EntityImpl }.associate {
            assertNotNull(it.getProperty<String>("code")) to RowId(it.identity, assertNotNull(it.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)))
        }
    }

    private fun DatabaseSessionEmbedded.installed(name: String) = assertNotNull(sharedContext.indexManager.getIndex(this, name))

    class ExistingItem(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ExistingItem>()
        var code by xdRequiredStringProp(indexed = false)
    }

    class NewItem(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NewItem>() {
            override val compositeIndices = listOf(listOf(NewItem::code))
        }
        var code by xdRequiredStringProp(indexed = false)
    }

    open class IndexedRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedRoot>()
        var code by xdRequiredStringProp(indexed = true)
    }

    open class IndexedChild(entity: Entity) : IndexedRoot(entity) {
        companion object : XdNaturalEntityType<IndexedChild>()
    }

    class IndexedLeaf(entity: Entity) : IndexedChild(entity) {
        companion object : XdNaturalEntityType<IndexedLeaf>()
    }
}
