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
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import jetbrains.exodus.database.exceptions.CardinalityViolationException
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.declaredEdgeClassName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1_N
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RequiredManyLifecycleDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun upgradesRepairsAndRestoresDirectedRequiredBagWithoutConfusingStoredNames() = isolated {
        install(OptionalSource, Member)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val members = listOf("alpha", "beta", "gamma").associateWith { label -> Member.new { code = label } }
                OptionalSource.new {
                    code = "assigned"
                    supportTeam.add(members.getValue("alpha"))
                    support_team.add(members.getValue("beta"))
                }
                OptionalSource.new {
                    code = "empty"
                    support_team.add(members.getValue("alpha"))
                }
            }
        }
        val required = links(SOURCE, STORED, MEMBER)
        val fill = MigrationScript("assign-empty-support-team") {
            val source = query(SOURCE).single { it.getStringNotNull("code") == "empty" }
            val gamma = query(MEMBER).single { it.getStringNotNull("code") == "gamma" }
            source.addLink(required, gamma)
            assertEquals(listOf("gamma"), source.getLinks(required).map { it.getStringNotNull("code") })
        }
        install(RequiredSource, Member)
        val unassign = MigrationScript("assign-empty-support-team") {
            val assigned = query(SOURCE).single { it.getStringNotNull("code") == "assigned" }
            assigned.removeLink(required, query(MEMBER).single { it.getStringNotNull("code") == "alpha" })
        }
        assertContains(rejectStart(OPEN_EXISTING, listOf(unassign)).message.orEmpty(), "Missing required link")
        readDisk { session ->
            assertEquals(mapOf("assigned" to setOf("alpha"), "empty" to emptySet()), session.memberships(STORED))
            session.assertBounds(required = false)
        }
        start(OPEN_EXISTING, listOf(fill)) { store ->
            store.transactional(readonly = true) { assertMembers("gamma") }
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional {
                    val source = RequiredSource.all().toList().single { it.code == "empty" }
                    source.supportTeam.remove(Member.all().toList().single { it.code == "gamma" })
                }
            }
            assertEquals(STORED, assertIs<CardinalityViolationException>(failure.causes.single()).entityFieldHandler.fieldName)
            store.transactional(readonly = true) { assertMembers("gamma") }
        }
        readDisk { session ->
            session.assertBounds(required = true)
            assertEquals(mapOf("assigned" to setOf("alpha"), "empty" to setOf("gamma")), session.memberships(STORED))
        }

        val repair = MigrationScript("replace-last-support-member") {
            val source = query(SOURCE).single { it.getStringNotNull("code") == "empty" }
            val members = query(MEMBER).associateBy { it.getStringNotNull("code") }
            source.addLink(required, members.getValue("beta"))
            source.removeLink(required, members.getValue("gamma"))
            assertEquals(listOf("beta"), source.getLinks(required).map { it.getStringNotNull("code") })
        }
        val scripts = listOf(fill, repair)
        start(OPEN_EXISTING, scripts) { store ->
            store.transactional(readonly = true) { assertMembers("beta") }
        }
        install(RetiredSource, Member)
        start(MIGRATE_EXISTING, scripts) { store ->
            store.transactional(readonly = true) {
                assertEquals(mapOf("assigned" to setOf("beta"), "empty" to setOf("alpha")),
                    RetiredSource.all().toList().associate { it.code to it.support_team.toList().map(Member::code).toSet() })
            }
        }
        readDisk { session ->
            assertEquals("many", assertNotNull(session.schema.getClass(LABEL)).getCustom(RETIRED_BAG))
            assertNull(session.schema.getClass(SOURCE).getProperty("out_$LABEL"))
            assertNotNull(session.schema.getClass(SOURCE).getProperty("out_$REGULAR_LABEL"))
            assertEquals(2L, session.countClass(LABEL, false))
        }
        install(RequiredSource, Member)
        start(MIGRATE_EXISTING, scripts) { store ->
            store.transactional(readonly = true) { assertMembers("beta") }
        }
        start(OPEN_EXISTING, scripts) { store ->
            store.transactional(readonly = true) { assertMembers("beta") }
        }
        readDisk { session ->
            session.assertBounds(required = true)
            assertNull(session.schema.getClass(LABEL).getCustom(RETIRED_BAG))
            assertEquals(mapOf("assigned" to setOf("alpha"), "empty" to setOf("beta")), session.memberships(STORED))
            assertEquals(mapOf("assigned" to setOf("beta"), "empty" to setOf("alpha")), session.memberships(REGULAR))
        }
    }

    private fun assertMembers(emptyMember: String) {
        val sources = RequiredSource.all().toList().associateBy { it.code }
        assertEquals(setOf("alpha"), sources.getValue("assigned").supportTeam.toList().map(Member::code).toSet())
        assertEquals(setOf(emptyMember), sources.getValue("empty").supportTeam.toList().map(Member::code).toSet())
        assertEquals(setOf("beta"), sources.getValue("assigned").support_team.toList().map(Member::code).toSet())
        assertEquals(setOf("alpha"), sources.getValue("empty").support_team.toList().map(Member::code).toSet())
    }

    private fun DatabaseSessionEmbedded.memberships(name: String): Map<String, Set<String>> =
        activeTransaction.query("select from $SOURCE").use { result ->
            result.vertexStream().iterator().asSequence().associate { source ->
                assertNotNull(source.getProperty<String>("code")) to
                    source.getVertices(Direction.OUT, declaredEdgeClassName(SOURCE, name))
                        .map { assertNotNull(it.getProperty<String>("code")) }.toSet()
            }
        }

    private fun DatabaseSessionEmbedded.assertBounds(required: Boolean) {
        val property = assertNotNull(schema.getClass(SOURCE).getProperty("out_$LABEL"))
        assertEquals(if (required) "1" else "0", property.min)
        assertNull(property.max)
        assertEquals(required, property.isMandatory)
        assertEquals(required, property.isNotNull)
    }

    class OptionalSource(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalSource>(SOURCE)
        var code by xdRequiredStringProp(indexed = false)
        val supportTeam: XdMutableQuery<Member> by xdLink0_N(Member, dbPropertyName = STORED)
        val support_team: XdMutableQuery<Member> by xdLink0_N(Member)
    }

    class RequiredSource(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredSource>(SOURCE)
        var code by xdRequiredStringProp(indexed = false)
        val supportTeam: XdMutableQuery<Member> by xdLink1_N(Member, dbPropertyName = STORED)
        val support_team: XdMutableQuery<Member> by xdLink0_N(Member)
    }

    class RetiredSource(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RetiredSource>(SOURCE)
        var code by xdRequiredStringProp(indexed = false)
        val support_team: XdMutableQuery<Member> by xdLink0_N(Member)
    }

    class Member(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Member>(MEMBER)
        var code by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val SOURCE = "ManyLifecycleSource"
        const val MEMBER = "ManyLifecycleMember"
        const val STORED = "support/team"
        const val REGULAR = "support_team"
        val LABEL = declaredEdgeClassName(SOURCE, STORED)
        const val REGULAR_LABEL = "ManyLifecycleSource__support_team_link"
    }
}
