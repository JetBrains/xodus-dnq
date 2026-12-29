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

import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.simple.email
import kotlinx.dnq.simple.length
import kotlinx.dnq.simple.max
import kotlinx.dnq.simple.min
import kotlinx.dnq.simple.requireIf
import kotlinx.dnq.xdIntProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ConstrainedScalarMigrationTest : SchemaEvolutionTestBase() {
    @Test
    fun scriptsCanRepairKotlinInvalidIntermediateScalarsWithoutWeakeningOrdinaryValidation() = isolated {
        install(Original)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Original.new {
                    title = "original"
                    address = "first@example.org"
                    lowerBounded = 20
                    upperBounded = 80
                    condition = "enabled"
                    dependent = "original"
                }
            }
        }

        install(Constrained)
        var abort = true
        var stagingRuns = 0
        var repairRuns = 0
        val stage = MigrationScript("stage-constrained-scalars") {
            stagingRuns++
            rows(RECORD).single().apply {
                writeText("title", "x")
                writeText("address", "not an email")
                writeValue("lowerBounded", Int::class, 0)
                writeValue("upperBounded", Int::class, 1000)
                writeText("dependent", null)
            }
        }
        val repair = MigrationScript("repair-constrained-scalars") {
            repairRuns++
            rows(RECORD).single().apply {
                assertEquals("x", text("title"))
                assertEquals("not an email", text("address"))
                assertEquals(0, value("lowerBounded", Int::class))
                assertEquals(1000, value("upperBounded", Int::class))
                assertEquals("enabled", text("condition"))
                assertEquals(null, text("dependent"))
                writeText("title", "repaired")
                writeText("address", "fixed@example.org")
                writeValue("lowerBounded", Int::class, 25)
                writeValue("upperBounded", Int::class, 75)
                writeText("dependent", "repaired")
            }
            if (abort) error("abort after scalar repair")
        }
        val scripts = listOf(stage, repair)
        val failure = rejectStart(OPEN_EXISTING, scripts)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == "abort after scalar repair" }, "$failure")
        readDisk { session ->
            assertEquals(listOf(stage.id, repair.id), ScalarMigrationScripts(scripts).pendingIds(session))
            session.activeTransaction.query("select from $RECORD").use { rows ->
                val row = rows.toList().single()
                assertEquals("original", row.getProperty<String>("title"))
                assertEquals("first@example.org", row.getProperty<String>("address"))
                assertEquals(20, row.getProperty<Int>("lowerBounded"))
                assertEquals(80, row.getProperty<Int>("upperBounded"))
                assertEquals("enabled", row.getProperty<String>("condition"))
                assertEquals("original", row.getProperty<String>("dependent"))
            }
        }

        abort = false
        start(OPEN_EXISTING, scripts) { store ->
            store.transactional(readonly = true) { assertRepaired() }
            fun invalid(edit: Constrained.() -> Unit) {
                assertFailsWith<ConstraintsValidationException> {
                    store.transactional { Constrained.all().toList().single().edit() }
                }
                store.transactional(readonly = true) { assertRepaired() }
            }
            invalid { title = "x" }
            invalid { address = "not an email" }
            invalid { lowerBounded = 0 }
            invalid { upperBounded = 1000 }
            invalid { dependent = null }
        }
        start(OPEN_EXISTING, scripts) { store ->
            store.transactional(readonly = true) { assertRepaired() }
        }
        assertEquals(2, stagingRuns)
        assertEquals(2, repairRuns)
        readDisk { session -> assertEquals(emptyList(), ScalarMigrationScripts(scripts).pendingIds(session)) }
    }

    private fun assertRepaired() {
        val row = Constrained.all().toList().single()
        assertEquals("repaired", row.title)
        assertEquals("fixed@example.org", row.address)
        assertEquals(25, row.lowerBounded)
        assertEquals(75, row.upperBounded)
        assertEquals("enabled", row.condition)
        assertEquals("repaired", row.dependent)
    }

    class Original(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Original>(RECORD)
        var title by xdStringProp()
        var address by xdStringProp()
        var lowerBounded by xdIntProp()
        var upperBounded by xdIntProp()
        var condition by xdStringProp()
        var dependent by xdStringProp()
    }

    class Constrained(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Constrained>(RECORD)
        var title by xdStringProp { length(min = 5, max = 12) }
        var address by xdStringProp { email() }
        var lowerBounded by xdIntProp { min(10) }
        var upperBounded by xdIntProp { max(100) }
        var condition by xdStringProp()
        var dependent by xdStringProp { requireIf { condition != null } }
    }

    private companion object {
        const val RECORD = "ConstrainedScalarRecord"
    }
}
