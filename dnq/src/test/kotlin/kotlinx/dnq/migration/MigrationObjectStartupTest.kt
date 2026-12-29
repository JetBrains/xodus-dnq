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
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MigrationObjectStartupTest : SchemaEvolutionTestBase() {
    @Test
    fun mixesObjectsAndLambdasInStableOrdinalOrderAndReopensById() = isolated {
        install(MigrationObjectJournal)
        start(CREATE_ONLY, listOf(AlreadyInstalled)) { store ->
            store.transactional { MigrationObjectJournal.new { trace = "baseline" } }
        }

        val anonymous = object : Migration {
            override val id = "explicit-anonymous"
            override val ordinal = 999
            override fun MigrationContext.migrate() = appendStep("anonymous")
        }
        val catalog = listOf(
            MigrationScript("after-default", ordinal = 1001) { appendStep("1001") },
            DefaultOrder,
            MigrationScript("explicit-default", ordinal = 1000) { appendStep("1000-lambda") },
            BeforeRename,
            BeforeDefault,
            NegativeOrdinal,
            anonymous,
            MigrationScript("implicit-default") { appendStep("default-lambda") },
            AlreadyInstalled,
        )
        val expected = "baseline|negative|999|anonymous|default-object|1000-lambda|stable|default-lambda|1001"
        start(MIGRATE_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                assertEquals(expected, MigrationObjectJournal.all().toList().single().trace)
            }
        }

        val reopened = catalog.reversed().map { if (it === BeforeRename) AfterRename else it }
        start(OPEN_EXISTING, reopened) { store ->
            store.transactional(readonly = true) {
                assertEquals(expected, MigrationObjectJournal.all().toList().single().trace)
            }
        }
    }

    @Test
    fun duplicateDefaultIdsAcrossScopesFailBeforeDiskCreation() = isolated {
        install(MigrationObjectJournal)
        val failure = rejectStart(CREATE_ONLY, listOf(FirstScope.DuplicateName, SecondScope.DuplicateName))
        assertContains(assertIs<IllegalArgumentException>(failure).message.orEmpty(), "DuplicateName")
        assertTrue(folder.root.list().orEmpty().isEmpty())
    }

    @Test
    fun anonymousMigrationWithoutAnIdFailsBeforeDiskCreation() = isolated {
        install(MigrationObjectJournal)
        val unnamed = object : Migration {
            override fun MigrationContext.migrate() = error("An anonymous migration without an ID must not run")
        }
        assertIs<IllegalArgumentException>(rejectStart(CREATE_ONLY, listOf(unnamed)))
        assertTrue(folder.root.list().orEmpty().isEmpty())
    }

    class MigrationObjectJournal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MigrationObjectJournal>()
        var trace by xdRequiredStringProp(indexed = false)
    }

    private object AlreadyInstalled : Migration {
        override fun MigrationContext.migrate() = error("The fresh baseline must record this object without running it")
    }

    private object NegativeOrdinal : Migration {
        override val ordinal = -7
        override fun MigrationContext.migrate() = appendStep("negative")
    }

    private object BeforeDefault : Migration {
        override val ordinal = 999
        override fun MigrationContext.migrate() = appendStep("999")
    }

    private object DefaultOrder : Migration {
        override fun MigrationContext.migrate() = appendStep("default-object")
    }

    private object BeforeRename : Migration {
        override val ordinal = 1000
        override fun MigrationContext.migrate() = appendStep("stable")
    }

    private object AfterRename : Migration {
        override val id = "BeforeRename"
        override val ordinal = 999
        override fun MigrationContext.migrate() = error("A completed ID must not replay after renaming or reordering")
    }

    private object FirstScope {
        object DuplicateName : Migration {
            override fun MigrationContext.migrate() = error("A duplicate ID must not run")
        }
    }

    private object SecondScope {
        object DuplicateName : Migration {
            override fun MigrationContext.migrate() = error("A duplicate ID must not run")
        }
    }
}

private fun MigrationContext.appendStep(step: String) {
    val journal = query("MigrationObjectJournal").single()
    journal.setString("trace", journal.getStringNotNull("trace") + "|" + step)
}
