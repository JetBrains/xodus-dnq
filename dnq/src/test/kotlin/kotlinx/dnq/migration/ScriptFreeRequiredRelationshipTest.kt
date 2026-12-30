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

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import jetbrains.exodus.database.exceptions.CardinalityViolationException
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ScriptFreeRequiredRelationshipTest : SchemaEvolutionTestBase() {
    @Test
    fun migratesPopulatedDirectedRelationshipWithoutAssigningUntouchedRows() = isolated {
        install(DirectedTaskV1, Owner)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Owner.new { code = "north" }
                Owner.new { code = "south" }
                DirectedTaskV1.new { code = "old-a" }
                DirectedTaskV1.new { code = "old-b" }
            }
        }

        install(DirectedTaskV2, Owner)
        start(MIGRATE_EXISTING) { store ->
            assertRequired("owner") {
                store.transactional { DirectedTaskV2.new { code = "invalid" } }
            }
            store.transactional {
                val south = Owner.all().toList().single { it.code == "south" }
                DirectedTaskV2.new { code = "assigned"; owner = south }
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val assigned = DirectedTaskV2.all().toList().single { it.code == "assigned" }
                assertEquals("south", assigned.owner.code)
            }
        }
        // Observe what is actually stored without calling a required getter on the old rows.
        readDisk { session ->
            val assignments = session.activeTransaction.query("select from DirectedTask").use { rows ->
                rows.vertexStream().iterator().asSequence().associate { source ->
                    checkNotNull(source.getProperty<String>("code")) to source.getVertices(Direction.OUT, "DirectedTask__owner_link")
                        .map { checkNotNull(it.getProperty<String>("code")) }
                }
            }
            assertEquals(
                mapOf("old-a" to emptyList(), "old-b" to emptyList(), "assigned" to listOf("south")),
                assignments,
            )
        }
    }

    @Test
    fun opensRequiredReciprocalRelationshipOnEmptySourceAndEnforcesBothEnds() = isolated {
        install(ReciprocalTaskV1, TeamV1)
        start(CREATE_ONLY) { store ->
            store.transactional {
                TeamV1.new { code = "left" }
                TeamV1.new { code = "right" }
            }
        }

        install(ReciprocalTaskV2, TeamV2)
        start(OPEN_EXISTING) { store ->
            assertRequired("team") {
                store.transactional { ReciprocalTaskV2.new { code = "invalid" } }
            }
            store.transactional {
                val left = TeamV2.all().toList().single { it.code == "left" }
                ReciprocalTaskV2.new { code = "assigned"; team = left }
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertReciprocal("left") }
            assertRequired("team") {
                store.transactional {
                    val task = ReciprocalTaskV2.all().toList().single()
                    task.team.tasks.remove(task)
                }
            }
            store.transactional {
                assertReciprocal("left")
                val right = TeamV2.all().toList().single { it.code == "right" }
                right.tasks.add(ReciprocalTaskV2.all().toList().single())
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertReciprocal("right") }
        }
    }

    private fun assertRequired(link: String, write: () -> Unit) {
        val failure = assertFailsWith<ConstraintsValidationException> { write() }
        assertEquals(link, assertIs<CardinalityViolationException>(failure.causes.single()).entityFieldHandler.fieldName)
    }

    private fun assertReciprocal(owner: String) {
        val task = ReciprocalTaskV2.all().toList().single()
        assertEquals("assigned", task.code)
        assertEquals(owner, task.team.code)
        val memberships = TeamV2.all().toList().associate { team -> team.code to team.tasks.toList().map { it.code } }
        val expected = mapOf("left" to emptyList<String>(), "right" to emptyList()) + (owner to listOf("assigned"))
        assertEquals(expected, memberships)
    }

    class DirectedTaskV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedTaskV1>("DirectedTask")
        var code by xdRequiredStringProp(indexed = false)
    }

    class DirectedTaskV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedTaskV2>("DirectedTask")
        var code by xdRequiredStringProp(indexed = false)
        var owner: Owner by xdLink1(Owner)
    }

    class Owner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Owner>("DirectedOwner")
        var code by xdRequiredStringProp(indexed = false)
    }

    class ReciprocalTaskV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ReciprocalTaskV1>("ReciprocalTask")
        var code by xdRequiredStringProp(indexed = false)
    }

    class ReciprocalTaskV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ReciprocalTaskV2>("ReciprocalTask")
        var code by xdRequiredStringProp(indexed = false)
        var team: TeamV2 by xdLink1(TeamV2::tasks)
    }

    class TeamV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TeamV1>("ReciprocalTeam")
        var code by xdRequiredStringProp(indexed = false)
    }

    class TeamV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TeamV2>("ReciprocalTeam")
        var code by xdRequiredStringProp(indexed = false)
        val tasks: XdMutableQuery<ReciprocalTaskV2> by xdLink0_N(ReciprocalTaskV2::team)
    }
}
