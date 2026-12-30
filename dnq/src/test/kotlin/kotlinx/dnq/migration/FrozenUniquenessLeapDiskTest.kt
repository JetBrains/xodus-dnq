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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.TransactionalByValueDropDiskTest.Issue
import kotlinx.dnq.migration.TransactionalByValueDropDiskTest.NonuniqueIssue
import kotlinx.dnq.migration.TransactionalByValueDropDiskTest.Project
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.*

/** A skipped release may need to repair a duplicate before committing to a still-unique index. */
@RunWith(Parameterized::class)
class FrozenUniquenessLeapDiskTest(private val composite: Boolean) : SchemaEvolutionTestBase() {
    private val type = if (composite) "Issue" else SCALAR
    private val index = if (composite) "Issue_out_Issue__project_link_scope" else "${SCALAR}_scope"
    private val unique = "${index}_unique"
    private val events = mutableListOf<String>()

    private val produce = MigrationScript(PRODUCE) {
        events += "producer entered"
        val current = query(type).associateBy { it.getStringNotNull("name") }
        assertEquals(2, current.getValue("second").getInt("scope"))
        current.getValue("second").setInt("scope", 1)
        events += "producer setter returned"
        assertEquals(listOf(1, 1), names.map { current.getValue(it).getInt("scope") })
        events += "producer read duplicate"
    }
    private val repair = MigrationScript(REPAIR) {
        events += "repair entered"
        val current = query(type).associateBy { it.getStringNotNull("name") }
        assertEquals(listOf(1, 1), names.map { current.getValue(it).getInt("scope") })
        current.getValue("second").setInt("scope", 3)
        events += "repair setter returned"
        assertEquals(3, current.getValue("second").getInt("scope"))
    }
    private val catalog = listOf(produce, repair)

    @Test fun directLeap() = isolated {
        val ids = seed()
        val priorId = readDisk { it.sharedContext.indexManager.getIndex(it, unique)?.indexId }
        start(MIGRATE_EXISTING, catalog) { }
        readDisk { session ->
            val backing = session.sharedContext.indexManager.getIndex(session, unique)
            assertEquals(priorId, backing?.indexId, "Direct leap must retain the existing unique index")
        }
        verifyRepaired(ids)
    }

    @Test fun survivingUniqueRefusesAnUnrepairedDirectLeap() = isolated {
        val ids = seed()
        val failure = rejectStart(MIGRATE_EXISTING, listOf(produce))
        assertTrue(generateSequence(failure) { it.cause }.any {
            it is UniqueIndexViolationException || it is RecordDuplicatedException
        }, failure.chain())
        readDisk { session ->
            val pending = ScalarMigrationScripts(catalog).pendingIds(session)
            val state = session.state()

            assertEquals(listOf("producer entered", "producer setter returned", "producer read duplicate"), events)
            assertEquals(listOf(PRODUCE, REPAIR), pending)
            assertEquals(ids, state.mapValues { it.value.first })
            assertEquals(listOf(1, 2), names.map { state.getValue(it).second })
        }
    }

    @Test fun steppedLeap() = isolated {
        val ids = seed()
        stepToNonunique(ids)
        installUnique()
        start(MIGRATE_EXISTING, catalog) { }
        verifyRepaired(ids)

    }

    @Test fun finalUniqueRefusesAnUnrepairedDuplicate() = isolated {
        val ids = seed()
        stepToNonunique(ids)
        installUnique()
        val failure = rejectStart(MIGRATE_EXISTING, listOf(produce))
        assertTrue(generateSequence(failure) { it.cause }.any { it is UniqueIndexViolationException }, failure.chain())
        readDisk { session ->
            val pending = ScalarMigrationScripts(catalog).pendingIds(session)
            val state = session.state()

            assertEquals(listOf(REPAIR), pending)
            assertEquals(ids, state.mapValues { it.value.first })
            assertEquals(listOf(1, 1), names.map { state.getValue(it).second })
        }
    }

    private fun seed(): Map<String, RID> {
        installUnique()
        start(CREATE_ONLY) { store ->
            store.transactional {
                if (composite) {
                    val left = Project.new { name = "left" }
                    Issue.new { name = "first"; scope = 1; project = left }
                    Issue.new { name = "second"; scope = 2; project = left }
                } else {
                    UniqueScalar.new { name = "first"; scope = 1 }
                    UniqueScalar.new { name = "second"; scope = 2 }
                }
            }
        }
        return readDisk { session ->
            assertEquals("UNIQUE", session.sharedContext.indexManager.getIndex(session, unique)?.type)
            session.state().mapValues { it.value.first }
        }
    }

    private fun stepToNonunique(ids: Map<String, RID>) {
        if (composite) install(NonuniqueIssue, Project) else install(NonuniqueScalar)
        start(MIGRATE_EXISTING, listOf(produce)) { }
        readDisk { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, unique))
            val backing = assertNotNull(session.sharedContext.indexManager.getIndex(session, index))
            assertEquals("NOTUNIQUE", backing.type)
            assertEquals(ids.values.toSet(), backing.getRids(session, session.key(1)).use { it.toList().toSet() })
            assertEquals(listOf(REPAIR), ScalarMigrationScripts(catalog).pendingIds(session))

        }
    }

    private fun verifyRepaired(ids: Map<String, RID>) {
        val executed = events.toList()
        assertEquals(listOf("producer entered", "producer setter returned", "producer read duplicate", "repair entered", "repair setter returned"), executed)
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                if (composite) {
                    val project = Project.all().toList().single()
                    assertEquals(listOf("first"), Issue.filter { (it.project eq project) and (it.scope eq 1) }.toList().map { it.name })
                    assertEquals(listOf("second"), Issue.filter { (it.project eq project) and (it.scope eq 3) }.toList().map { it.name })
                } else {
                    assertEquals(listOf("first"), UniqueScalar.filter { it.scope eq 1 }.toList().map { it.name })
                    assertEquals(listOf("second"), UniqueScalar.filter { it.scope eq 3 }.toList().map { it.name })
                }
            }
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional {
                    if (composite) Issue.filter { it.name eq "second" }.toList().single().scope = 1
                    else UniqueScalar.filter { it.name eq "second" }.toList().single().scope = 1
                }
            }
            assertTrue(failure.causes.any { it is UniqueIndexViolationException }, failure.toString())
        }
        assertEquals(executed, events, "Cold open must not replay either body")
        readDisk { session ->
            val state = session.state()
            assertEquals(ids, state.mapValues { it.value.first })
            assertEquals(listOf(1, 3), names.map { state.getValue(it).second })
            assertTrue(ScalarMigrationScripts(catalog).pendingIds(session).isEmpty())
            assertNull(session.sharedContext.indexManager.getIndex(session, index))
            val backing = assertNotNull(session.sharedContext.indexManager.getIndex(session, unique))
            assertEquals(if (composite) listOf("scope", "out_Issue__project_link by value") else listOf("scope"),
                backing.definition.fieldsToIndex)
            for ((scope, expected) in listOf(1 to listOf(ids.getValue("first")), 2 to emptyList(), 3 to listOf(ids.getValue("second")))) {
                assertEquals(expected, backing.getRids(session, session.key(scope)).use { it.toList() })
            }

        }
    }

    private fun installUnique() { if (composite) install(Issue, Project) else install(UniqueScalar) }

    private fun DatabaseSessionEmbedded.state(): Map<String, Pair<RID, Int>> = activeTransaction.query("select from $type").use { rows ->
        rows.vertexStream().iterator().asSequence().associate {
            checkNotNull(it.getProperty<String>("name")) to (it.identity to checkNotNull(it.getProperty<Int>("scope")))
        }
    }

    private fun DatabaseSessionEmbedded.key(scope: Int): Any = if (composite) {
        val target = activeTransaction.query("select from Project").use { it.vertexStream().iterator().next().identity }
        CompositeKey(scope, target)
    } else scope

    private fun Throwable.chain() = generateSequence(this) { it.cause }.joinToString(" -> ") { "${it.javaClass.simpleName}: ${it.message}" }

    class UniqueScalar(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UniqueScalar>(SCALAR) {
            override val compositeIndices = listOf(listOf(UniqueScalar::scope))
        }
        var name by xdRequiredStringProp(indexed = false)
        var scope by xdRequiredIntProp(indexed = false)
    }

    class NonuniqueScalar(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NonuniqueScalar>(SCALAR)
        var name by xdRequiredStringProp(indexed = false)
        var scope by xdRequiredIntProp(indexed = true)
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "byValue={0}")
        fun shapes() = listOf(arrayOf(false), arrayOf(true))
        private val names = listOf("first", "second")
        private const val SCALAR = "LeapScalar"
        private const val PRODUCE = "v2-allow-duplicate"
        private const val REPAIR = "v3-repair-duplicate"
    }
}
