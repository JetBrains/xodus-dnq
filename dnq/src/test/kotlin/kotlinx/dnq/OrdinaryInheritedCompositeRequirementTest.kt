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
package kotlinx.dnq

import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.NullPropertyException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@RunWith(Parameterized::class)
class OrdinaryInheritedCompositeRequirementTest(private val featureFirst: Boolean) : DBTest() {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "feature registered first={0}")
        fun orders() = listOf(arrayOf(false), arrayOf(true))
    }

    open class Task(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Task>()
        var code by xdStringProp()
    }

    open class Bug(entity: Entity) : Task(entity) {
        companion object : XdNaturalEntityType<Bug>() {
            override val compositeIndices = listOf(listOf(Bug::code, Bug::reviewer))
        }
        var reviewer by xdLink1(Reviewer)
    }

    class CriticalBug(entity: Entity) : Bug(entity) {
        companion object : XdNaturalEntityType<CriticalBug>()
    }

    class Feature(entity: Entity) : Task(entity) {
        companion object : XdNaturalEntityType<Feature>()
    }

    class Reviewer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Reviewer>()
    }

    override fun registerEntityTypes() {
        if (featureFirst) XdModel.registerNodes(Reviewer, Task, Feature, Bug, CriticalBug)
        else XdModel.registerNodes(Reviewer, Task, Bug, CriticalBug, Feature)
    }

    @Test
    fun storedTaskCodeRemainsOptional() = transactional(readonly = true) {
        val tx = store.persistentStore.currentTransaction as YTDBStoreTransactionImpl
        val code = tx.activeYtdbSession().schema.getClass(Task.entityType).getProperty("code")
        assertEquals(Task.entityType, code.ownerClass.name)
        assertEquals(false to false, code.isMandatory to code.isNotNull, "Task.code mandatory/notNull")
    }

    @Test
    fun baseAndSiblingCanOmitAndClearCodeBeforeAndAfterIndexedRows() {
        val (task, feature) = transactional {
            if (featureFirst) {
                val sibling = Feature.new()
                Task.new() to sibling
            } else {
                Task.new() to Feature.new()
            }
        }
        transactional {
            val target = Reviewer.new()
            Bug.new { code = "bug"; reviewer = target }
            CriticalBug.new { code = "critical"; reviewer = target }
        }
        val (laterFeature, laterTask) = transactional {
            // Reusing a Bug's key field on another branch must not engage its index or constraints.
            Feature.new { code = "bug" } to Task.new { code = "bug" }
        }
        transactional { laterFeature.code = null; laterTask.code = null }
        transactional(readonly = true) {
            assertEquals(listOf(null, null, null, null), listOf(task.code, feature.code, laterTask.code, laterFeature.code))
        }
    }

    @Test
    fun indexedTypesRejectMissingCodeOnBothCreationAndClear() {
        val target = transactional { Reviewer.new() }
        assertMissingCode { transactional { Bug.new { reviewer = target } } }
        assertMissingCode { transactional { CriticalBug.new { reviewer = target } } }

        val (bug, critical) = transactional {
            Bug.new { code = "bug"; reviewer = target } to CriticalBug.new { code = "critical"; reviewer = target }
        }
        assertMissingCode { transactional { bug.code = null } }
        assertMissingCode { transactional { critical.code = null } }
        val duplicate = assertFailsWith<ConstraintsValidationException> {
            transactional { CriticalBug.new { code = "bug"; reviewer = target } }
        }
        assertIs<UniqueIndexViolationException>(duplicate.causes.single())
        transactional(readonly = true) { assertEquals(listOf("bug", "critical"), listOf(bug.code, critical.code)) }
    }

    private fun assertMissingCode(action: () -> Unit) {
        val failure = assertFailsWith<ConstraintsValidationException>(block = action)
        assertEquals("code", assertIs<NullPropertyException>(failure.causes.single()).propertyName)
    }
}
