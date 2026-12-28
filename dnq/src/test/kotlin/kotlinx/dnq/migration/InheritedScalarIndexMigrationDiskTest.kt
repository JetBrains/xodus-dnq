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

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.query.metadata.EntityMetaDataImpl
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdInheritedScalarIndexes
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdNullableIntProp
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val PRIORITY = "priority_rank"
private const val BACKING = "PriorityTask_$PRIORITY"

class InheritedScalarIndexMigrationDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun freshPriorityPinUsesOneDeclarationSnapshotAndReusesItsBackingOnOpen() = isolated {
        install(Task, PriorityTask, UrgentTask, OtherTask)
        launch(CREATE_ONLY, pinned = true, use = ::seedTasks)
        val indexId = assertBacking()
        launch(OPEN_EXISTING, pinned = true, use = ::assertNormalReads)
        assertEquals(indexId, assertBacking())
    }

    @Test
    fun emptyPinSnapshotOpensWithoutAnIndexThenPopulatedMigrationBuildsOnlyTheChildBacking() = isolated {
        install(Task, PriorityTask, UrgentTask, OtherTask)
        launch(CREATE_ONLY, pinned = false, use = ::seedTasks)
        launch(OPEN_EXISTING, pinned = false, use = ::assertNormalReads)
        assertNoPin()

        val failure = once(pinned = true) { rejectStart(OPEN_EXISTING) }
        assertIs<IllegalStateException>(failure)
        assertContains(failure.message.orEmpty(), BACKING)
        assertNoPin()

        launch(MIGRATE_EXISTING, pinned = true, use = ::assertNormalReads)
        val indexId = assertBacking()
        launch(OPEN_EXISTING, pinned = true, use = ::assertNormalReads)
        assertEquals(indexId, assertBacking())
    }

    @Test
    fun rejectsShadowedAndAmbiguousReferencesBeforeStartingServices() = isolated {
        for (invalid in listOf(OverriddenTask, AmbiguousTask)) {
            install(Task, invalid)
            val failure = assertIs<IllegalArgumentException>(rejectStart(CREATE_ONLY))
            assertContains(failure.message.orEmpty(), "${invalid.entityType}::priority")
            assertContains(failure.message.orEmpty(), "expected an unambiguous inherited scalar")
        }
    }

    private fun launch(mode: DiskStartupMode, pinned: Boolean, use: (TransientEntityStoreImpl) -> Unit) = once(pinned) {
        start(mode) { store ->
            val metadata = assertIs<EntityMetaDataImpl>(assertNotNull(store.modelMetaData).getEntityMetaData("PriorityTask"))
            val pins = metadata.inheritedScalarIndexes.map { it.owner to it.key }
            assertEquals(if (pinned) listOf("Task" to PRIORITY) else emptyList(), pins)
            use(store)
        }
    }

    private fun <T> once(pinned: Boolean, launch: () -> T): T {
        PriorityTask.pinned = pinned
        PriorityTask.reads = 0
        return launch().also { assertEquals(1, PriorityTask.reads) }
    }

    private fun seedTasks(store: TransientEntityStoreImpl) {
        store.transactional {
            Task.new { caption = "root"; priority = 7 }
            OtherTask.new { caption = "sibling"; priority = 7 }
            PriorityTask.new { caption = "child"; priority = 7 }
            UrgentTask.new { caption = "descendant"; priority = 7 }
            PriorityTask.new { caption = "no priority" }
        }
    }

    private fun assertNormalReads(store: TransientEntityStoreImpl) {
        store.transactional(readonly = true) {
            val tasks = PriorityTask.filter { it.priority eq 7 }.toList().mapTo(hashSetOf()) { it.caption }
            assertEquals(setOf("child", "descendant"), tasks)
        }
    }

    private fun assertNoPin() = readDisk { session ->
        assertNull(session.sharedContext.indexManager.getIndex(session, BACKING))
    }

    private fun assertBacking() = readDisk { session ->
        val manager = session.sharedContext.indexManager
        val index = assertNotNull(manager.getIndex(session, BACKING))
        assertEquals("PriorityTask", index.definition.className)
        assertEquals(listOf(PRIORITY), index.definition.properties)
        assertEquals("NOTUNIQUE", index.type)
        assertFalse(index.definition.isNullValuesIgnored)
        for (owner in listOf("Task", "UrgentTask", "OtherTask")) {
            assertNull(manager.getIndex(session, "${owner}_$PRIORITY"))
        }
        val tx = session.activeTransaction
        assertEquals(setOf("child", "descendant"), index.getRids(session, 7).use { rids ->
            rids.map { tx.loadVertex(it).getProperty<String>("caption") }.toList().toSet()
        })
        assertEquals(listOf("no priority"), index.getNullKeyRids(session, true).use { rids ->
            rids.map { tx.loadVertex(it).getProperty<String>("caption") }.toList()
        })
        index.indexId
    }

    open class Task(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Task>()
        var caption by xdRequiredStringProp(indexed = false)
        open var priority by xdNullableIntProp(dbName = PRIORITY, indexed = false)
    }

    open class PriorityTask(entity: Entity) : Task(entity) {
        companion object : XdNaturalEntityType<PriorityTask>(), XdInheritedScalarIndexes<PriorityTask> {
            var pinned = false
            var reads = 0
            override val nonUniqueIndexedProperties: List<KProperty1<in PriorityTask, *>>
                get() {
                    reads++
                    return if (pinned) listOf(PriorityTask::priority) else emptyList()
                }
        }
    }

    class UrgentTask(entity: Entity) : PriorityTask(entity) {
        companion object : XdNaturalEntityType<UrgentTask>()
    }

    class OtherTask(entity: Entity) : Task(entity) {
        companion object : XdNaturalEntityType<OtherTask>()
    }

    class OverriddenTask(entity: Entity) : Task(entity) {
        companion object : XdNaturalEntityType<OverriddenTask>(), XdInheritedScalarIndexes<OverriddenTask> {
            override val nonUniqueIndexedProperties = listOf(Task::priority)
        }
        override var priority: Int?
            get() = null
            set(value) { super.priority = value }
    }

    class AmbiguousTask(entity: Entity) : Task(entity) {
        companion object : XdNaturalEntityType<AmbiguousTask>(), XdInheritedScalarIndexes<AmbiguousTask> {
            override val nonUniqueIndexedProperties = listOf(Task::priority)
        }
        var alias by xdNullableIntProp(dbName = PRIORITY, indexed = false)
    }
}
