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

import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.simple.regex
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class InheritedConstrainedWriteTest : SchemaEvolutionTestBase() {
    @Test
    fun dataOnlyScriptWritesInheritedAliasedFieldWithoutKotlinValidationButRetainsNativeGuards() = isolated {
        install(Root, Leaf)
        val ids = start(CREATE_ONLY) { store ->
            store.transactional {
                val parent = Root.new { code = "old-parent" }
                val child = Leaf.new { code = "old-child" }
                parent.xdId to child.xdId
            }
        }

        fun state(scripts: List<MigrationScript>, values: Set<String>) = readDisk { session ->
            assertEquals(scripts.map { it.id }, ScalarMigrationScripts(scripts).pendingIds(session))
            session.activeTransaction.query("select from $ROOT").use { rows ->
                assertEquals(values, rows.toList().map { it.getProperty<String>(STORED) }.toSet())
            }
        }

        val wrongType = MigrationScript("rewrite-code") {
            rows(ROOT, includeDescendants = false).single().writeText(STORED, "new-parent")
            rows(LEAF).single().writeValue(STORED, Int::class, 7)
        }
        assertContains(rejectStart(OPEN_EXISTING, listOf(wrongType)).message.orEmpty(), "No compatible storage type")
        state(listOf(wrongType), setOf("old-parent", "old-child"))

        val empty = MigrationScript("rewrite-code") {
            rows(ROOT, includeDescendants = false).single().writeText(STORED, "new-parent")
            rows(LEAF).single().writeText(STORED, "")
        }
        assertContains(rejectStart(OPEN_EXISTING, listOf(empty)).message.orEmpty(), "Required scalar $LEAF.$STORED missing or empty")
        state(listOf(empty), setOf("old-parent", "old-child"))

        var runs = 0
        val repair = MigrationScript("rewrite-code") {
            runs++
            rows(ROOT, includeDescendants = false).single().writeText(STORED, "new-parent")
            rows(LEAF).single().writeText(STORED, "new-child")
        }
        repeat(2) {
            start(OPEN_EXISTING, listOf(repair)) { store ->
                store.transactional {
                    assertEquals(ids.first to "new-parent", Root.all().toList().single { it.xdId == ids.first }.let { it.xdId to it.code })
                    assertEquals(ids.second to "new-child", Leaf.all().toList().single().let { it.xdId to it.code })
                }
            }
        }
        assertEquals(1, runs)
        state(emptyList(), setOf("new-parent", "new-child"))
    }

    open class Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Root>(ROOT)
        var code by xdRequiredStringProp(dbName = STORED, constraints = {
            regex(Regex("old-.*"), "Kotlin-only validator must not run in scripts")
        })
    }

    class Leaf(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<Leaf>(LEAF)
    }

    private companion object {
        const val ROOT = "ConstrainedRoot"
        const val LEAF = "ConstrainedLeaf"
        const val STORED = "storedCode"
    }
}
