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
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.database.exceptions.CardinalityViolationException
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.NullPropertyException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdInheritedScalarIndexes
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.and
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.xdBooleanProp
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredLongProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.reflect.KProperty1
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScalarMigrationStartupTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun upgradesAndReopensWithoutReplayingCommittedScripts() = isolated {
        install(PersonV1)
        val initial = MigrationScript("initial") { error("Ran an initial catalog script") }
        start(CREATE_ONLY, listOf(initial)) { store ->
            assertSame(store, StaticStoreContainer.store)
            store.transactional {
                PersonV1.new { firstName = "Dana"; lastName = "Lee" }
                PersonV1.new { firstName = "Morgan"; lastName = "Day" }
            }
        }
        assertUnpublished()
        rejectStart(CREATE_ONLY)
        var dataOnlyRuns = 0
        val dataOnly = MigrationScript("same-schema") {
            dataOnlyRuns++
            rows("Person").single { it.requireText("firstName") == "Dana" }.writeText("lastName", "Liu")
        }
        start(OPEN_EXISTING, listOf(initial, dataOnly)) { store ->
            assertEquals(setOf("Dana Liu", "Morgan Day"), store.transactional {
                PersonV1.all().toList().map { "${it.firstName} ${it.lastName}" }.toSet()
            })
        }

        install(PersonV2)
        var failedRuns = 0
        val throwing = MigrationScript("display") {
            failedRuns++
            rows("Person").first().writeText("displayName", "must roll back")
            error("failed after editing a row")
        }
        rejectStart(OPEN_EXISTING, listOf(throwing))
        assertEquals(1, failedRuns)
        verifyRolledBack(listOf(throwing))

        var runs = 0
        val fill = MigrationScript("display") {
            runs++
            rows("Person").forEach { row ->
                row.writeText("displayName", "${row.requireText("firstName")} ${row.requireText("lastName")}")
            }
        }
        val catalog = listOf(initial, dataOnly, fill)
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                assertEquals(setOf("Dana Liu", "Morgan Day"), store.transactional {
                    PersonV2.all().toList().map { it.displayName }.toSet()
                })
            }
            assertUnpublished()
            assertEquals(1, runs)
            assertEquals(1, dataOnlyRuns)
        }
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(session))
            val display = session.schema.getClass("Person").getProperty("displayName")
            assertTrue(display.isMandatory && display.isNotNull)
        }
    }

    @Test
    fun rejectsEmptyNewRequiredStringButAllowsRepairWithinTheSameAttempt() = isolated {
        install(PersonV1)
        start(CREATE_ONLY) { store ->
            store.transactional {
                PersonV1.new { firstName = "Dana"; lastName = "Lee" }
                PersonV1.new { firstName = "Morgan"; lastName = "Day" }
            }
        }

        install(PersonV2)
        var fills = 0
        val fill = MigrationScript("display") {
            for (row in rows("Person")) {
                row.writeText("displayName", if (row.requireText("firstName") == "Dana") "" else "Morgan Day")
            }
            fills++
        }
        rejectStart(OPEN_EXISTING, listOf(fill))
        assertEquals(1, fills)
        verifyRolledBack(listOf(fill))

        val repair = MigrationScript("repair-display") {
            val dana = rows("Person").single { it.requireText("firstName") == "Dana" }
            assertEquals("", dana.text("displayName"))
            dana.writeText("displayName", "Dana Lee")
        }
        val catalog = listOf(fill, repair)
        start(OPEN_EXISTING, catalog) { store ->
            assertEquals(mapOf("Dana" to "Dana Lee", "Morgan" to "Morgan Day"), store.transactional {
                PersonV2.all().toList().associate { it.firstName to it.displayName }
            })
        }
        assertEquals(2, fills)
        readDisk { session ->
            assertTrue(ScalarMigrationScripts(catalog).pendingIds(session).isEmpty())
            val display = session.schema.getClass("Person").getProperty("displayName")
            assertTrue(display.isMandatory && display.isNotNull)
        }
    }

    @Test
    fun rejectsEmptyUnchangedRequiredStringButAcceptsSpaceAndOptionalEmptyString() = isolated {
        install(PersonWithNormalizedName)
        start(CREATE_ONLY) { store ->
            store.transactional {
                PersonWithNormalizedName.new { firstName = "Dana"; lastName = "Lee"; normalizedName = "before" }
            }
        }
        var edits = 0
        val edit = MigrationScript("edit-person-names") {
            val row = rows("Person").single()
            row.writeText("normalizedName", "")
            row.writeValue("firstName", String::class, "")
            row.writeText("lastName", "")
            row.writeText("lastName", "Liu")
            edits++
        }
        fun names(scripts: List<MigrationScript>) = start(OPEN_EXISTING, scripts) { store ->
            store.transactional {
                PersonWithNormalizedName.all().toList().single().let { Triple(it.firstName, it.lastName, it.normalizedName) }
            }
        }

        rejectStart(OPEN_EXISTING, listOf(edit))
        assertEquals(1, edits)
        assertEquals(Triple("Dana", "Lee", "before"), names(emptyList()))
        readDisk { session ->
            assertEquals(listOf(edit.id), ScalarMigrationScripts(listOf(edit)).pendingIds(session))
        }

        val repair = MigrationScript("repair-first-name") {
            val row = rows("Person").single()
            assertEquals("", row.text("firstName"))
            row.writeText("firstName", " ")
        }
        val catalog = listOf(edit, repair)
        assertEquals(Triple(" ", "Liu", ""), names(catalog))
        assertEquals(2, edits)
        readDisk { session -> assertTrue(ScalarMigrationScripts(catalog).pendingIds(session).isEmpty()) }
    }

    @Test
    fun skippedAndSteppedUpgradesPreserveIdentityAndRetryOnlyPendingWork() = isolated {
        install(PersonV1)
        val people = mapOf("Dana" to "Lee", "Morgan" to "Day")
        val normalized = people.mapValues { (first, last) -> "${first.lowercase()} ${last.lowercase()}" }
        val display = normalized.mapValues { (_, name) -> "Display: $name" }
        val identities = listOf("direct", "stepped").associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    people.mapValues { (first, last) ->
                        PersonV1.new { firstName = first; lastName = last }.xdId
                    }
                }
            }
        }
        val direct = SkippedCatalog()
        val stepped = SkippedCatalog()

        install(PersonWithNormalizedName)
        start(OPEN_EXISTING, listOf(stepped.producer), "stepped") { store ->
            assertEquals(normalized, store.transactional {
                PersonWithNormalizedName.all().toList().associate { it.firstName to it.normalizedName }
            })
            assertEquals(identities.getValue("stepped"), store.transactional {
                PersonWithNormalizedName.all().toList().associate { it.firstName to it.xdId }
            })
        }
        assertEquals(listOf("normalize"), stepped.executions)

        // The existing display-name model is the final V3 shape for this catalog.
        install(PersonV2)
        val actual = mapOf("direct" to direct, "stepped" to stepped).mapValues { (database, catalog) ->
            val failure = rejectStart(OPEN_EXISTING, catalog.scripts, database)
            assertTrue(generateSequence(failure) { it.cause }.any { it === catalog.injected },
                "$database must fail after the consumer writes displayName")
            assertEquals(listOf("normalize", "display"), catalog.executions)
            val committedIntermediate = if (database == "stepped") normalized else people.mapValues { null }
            checkSkippedState(database, catalog,
                pending = if (database == "stepped") listOf("display") else listOf("normalize", "display"),
                normalized = committedIntermediate, display = people.mapValues { null }, required = false)

            catalog.failConsumer = false
            fun startFinal() = start(OPEN_EXISTING, catalog.scripts, database) { store ->
                store.transactional {
                    val rows = PersonV2.all().toList()
                    assertEquals(identities.getValue(database), rows.associate { it.firstName to it.xdId })
                    assertEquals(people, rows.associate { it.firstName to it.lastName })
                    rows.associate { it.firstName to it.displayName }
                }
            }
            val result = startFinal()
            checkSkippedState(database, catalog, pending = emptyList(),
                normalized = normalized, display = display, required = true)
            val expectedExecutions = if (database == "stepped") listOf("normalize", "display", "display")
                else listOf("normalize", "display", "normalize", "display")
            assertEquals(expectedExecutions, catalog.executions)
            assertEquals(result, startFinal())
            assertEquals(expectedExecutions, catalog.executions, "$database replayed a completed script")
            result
        }
        assertEquals(mapOf("direct" to display, "stepped" to display), actual)
    }

    @Test
    fun protectsInheritedIntermediateWritesAcrossDirectAndSteppedUpgrades() = isolated {
        val memo = MigrationIntermediateScalar("Ledger", "memo", String::class)
        val memos = mapOf("base" to "memo:base", "child" to "memo:child")
        val summaries = memos.mapValues { "final:${it.value}" }
        val direct = "ledger-direct"
        val stepped = "ledger-stepped"
        val produce = "produce-ledger-memos"
        val unrelated = "unrelated-ledger-edit"
        val consume = "consume-ledger-memos"
        val attempt = listOf(produce, unrelated, consume)
        install(LedgerV1, ChildLedgerV1)
        val ids = listOf(direct, stepped).associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    mapOf("base" to LedgerV1.new { name = "base" }.xdId, "child" to ChildLedgerV1.new { name = "child" }.xdId)
                }
            }
        }

        var tryOrdinaryWrite = true
        var memoAttempts = 0
        var returnedFromOrdinaryWrite = false
        fun catalog(executions: MutableList<String>) = listOf(
            MigrationScript(produce, produces = memo) {
                for (row in rows("Ledger")) row.writeIntermediate(memo, "memo:${row.requireText("name")}")
                executions += produce
            },
            MigrationScript(unrelated) {
                executions += unrelated
                if (tryOrdinaryWrite) {
                    val child = rows("ChildLedger").single()
                    child.writeText("summary", "must roll back")
                    memoAttempts++
                    child.writeText("memo", "not the producer")
                    returnedFromOrdinaryWrite = true
                }
            },
            MigrationScript(consume, consumes = memo) {
                for (row in rows("Ledger")) row.writeText("summary", "final:${row.requireIntermediate(memo)}")
                executions += consume
            },
        )
        val directRuns = mutableListOf<String>()
        val steppedRuns = mutableListOf<String>()
        val directCatalog = catalog(directRuns)
        val steppedCatalog = catalog(steppedRuns)
        install(LedgerV2, ChildLedgerV2)
        start(OPEN_EXISTING, steppedCatalog.take(1), stepped) { store ->
            assertEquals(memos, store.transactional {
                LedgerV2.all().toList().associate { it.name to it.memo }
            })
        }

        fun assertPersisted(
            database: String, catalog: List<MigrationScript>, pending: List<String>,
            expectedMemos: Map<String, String?>, expectedSummaries: Map<String, String?>,
        ) = readDisk(database) { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertEquals(pending, state.pendingIds)
            session.activeTransaction.query("select name, memo, summary from Ledger").use { rows ->
                val data = rows.toList()
                assertEquals(expectedMemos, data.associate {
                    assertNotNull(it.getProperty<String>("name")) to it.getProperty<String>("memo")
                })
                assertEquals(expectedSummaries, data.associate {
                    assertNotNull(it.getProperty<String>("name")) to it.getProperty<String>("summary")
                })
            }
        }

        install(LedgerV3, ChildLedgerV3)
        val absent = memos.mapValues { null }
        rejectStart(OPEN_EXISTING, directCatalog, direct)
        assertEquals(1, memoAttempts)
        assertFalse(returnedFromOrdinaryWrite)
        assertPersisted(direct, directCatalog, attempt, absent, absent)
        rejectStart(OPEN_EXISTING, steppedCatalog, stepped)
        assertEquals(2, memoAttempts)
        assertFalse(returnedFromOrdinaryWrite)
        assertPersisted(stepped, steppedCatalog, listOf(unrelated, consume), memos, absent)
        assertEquals(listOf(produce, unrelated), directRuns)
        assertEquals(listOf(produce, unrelated), steppedRuns)

        tryOrdinaryWrite = false
        for ((database, scripts) in mapOf(direct to directCatalog, stepped to steppedCatalog)) {
            repeat(2) {
                start(OPEN_EXISTING, scripts, database) { store ->
                    store.transactional {
                        val entries = LedgerV3.all().toList()
                        assertEquals(summaries, entries.associate { it.name to it.summary })
                        assertEquals(ids.getValue(database), entries.associate { it.name to it.xdId })
                    }
                }
            }
            assertPersisted(database, scripts, emptyList(), memos, summaries)
        }
        assertEquals(listOf(produce, unrelated) + attempt, directRuns)
        assertEquals(listOf(produce, unrelated, unrelated, consume), steppedRuns)
        assertUnpublished()
    }

    @Test
    fun freshFinalVersionSkipsScriptsWithoutCreatingTheirIntermediateField() = isolated {
        install(PersonV2)
        val catalog = SkippedCatalog()
        start(CREATE_ONLY, catalog.scripts) { store ->
            store.transactional {
                PersonV2.new { firstName = "Dana"; lastName = "Lee"; displayName = "Ready at V3" }
            }
        }
        fun assertNoIntermediate() = readDisk { session ->
            assertNull(session.schema.getClass("Person").getProperty("normalizedName"))
            assertEquals(emptyList(), ScalarMigrationScripts(catalog.scripts).pendingIds(session))
        }
        assertNoIntermediate()
        start(OPEN_EXISTING, catalog.scripts) { store ->
            assertEquals("Ready at V3", store.transactional { PersonV2.all().toList().single().displayName })
        }
        assertNoIntermediate()
        assertTrue(catalog.executions.isEmpty())
    }

    private fun checkSkippedState(
        database: String,
        catalog: SkippedCatalog,
        pending: List<String>,
        normalized: Map<String, String?>,
        display: Map<String, String?>,
        required: Boolean,
    ) = readDisk(database) { session ->
        assertEquals(pending, ScalarMigrationScripts(catalog.scripts).pendingIds(session))
        val person = session.schema.getClass("Person")
        val intermediate = person.getProperty("normalizedName")
        if (normalized.values.any { it != null }) assertNotNull(intermediate)
        if (intermediate != null) assertFalse(intermediate.isMandatory || intermediate.isNotNull)
        val output = person.getProperty("displayName")
        if (required) assertNotNull(output)
        assertEquals(required, output?.isMandatory == true)
        assertEquals(required, output?.isNotNull == true)
        session.activeTransaction.query("select firstName, normalizedName, displayName from Person").use { rows ->
            val people = rows.toList()
            assertEquals(normalized, people.associate {
                assertNotNull(it.getProperty<String>("firstName")) to it.getProperty<String>("normalizedName")
            })
            assertEquals(display, people.associate {
                assertNotNull(it.getProperty<String>("firstName")) to it.getProperty<String>("displayName")
            })
        }
    }

    private class SkippedCatalog {
        val executions = mutableListOf<String>()
        val injected = IllegalStateException("consumer failed after a real displayName write")
        var failConsumer = true
        private val field = MigrationIntermediateScalar("Person", "normalizedName", String::class)

        val producer = MigrationScript("normalize", produces = field) {
            executions += "normalize"
            rows("Person").forEach { person ->
                val first = person.requireText("firstName").lowercase()
                val last = person.requireText("lastName").lowercase()
                person.writeIntermediate(field, "$first $last")
            }
        }
        val consumer = MigrationScript("display", consumes = field) {
            executions += "display"
            rows("Person").forEach { person ->
                person.writeText("displayName", "Display: ${person.requireIntermediate(field)}")
                if (failConsumer) throw injected
            }
        }
        val scripts = listOf(producer, consumer)
    }

    @Test
    fun refusesMissingTargetAndOriginBeforeReleasingServices() = isolated {
        install(PersonV1)
        rejectStart(OPEN_EXISTING)
        assertFalse(Files.exists(base.resolve(NAME)))

        // A crash before durable origin looks like physical creation without any history.
        withDiskMigrationTarget(base, NAME, USER, PASSWORD, CREATE_ONLY, assurances) { }
        var ran = false
        val script = MigrationScript("pending") { ran = true }
        val refusal = rejectStart(OPEN_EXISTING, listOf(script))
        assertTrue(refusal.message.orEmpty().contains("OPEN_EXISTING ${base.toRealPath().resolve(NAME)}"))
        assertTrue(refusal.message.orEmpty().contains("history", ignoreCase = true))
        assertFalse(ran)
        readDisk { session -> assertNull(session.schema.getClass("DnqMigrationHistory")) }
    }

    @Test
    fun createsScalarOnlyIndexAndOpensItsBackingCold() = isolated {
        install(IndexedPerson)
        val id = start(CREATE_ONLY) { store ->
            store.transactional { IndexedPerson.new { firstName = "Dana" }.xdId }
        }
        fun readBacking() = readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "Person_firstName"))
            assertEquals(listOf("firstName"), index.definition.properties)
            assertEquals("NOTUNIQUE", index.type)
            index.indexId
        }
        val indexId = readBacking()
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val person = IndexedPerson.filter { it.firstName eq "Dana" }.toList().single()
                assertEquals(id, person.xdId)
            }
        }
        assertEquals(indexId, readBacking())
    }

    @Test
    fun runtimeInitializationFailureDoesNotPublishAndAllowsFreshReopen() = isolated {
        install(PersonV1)
        val failure = IllegalStateException("entity-type initialization failed")
        PersonV1.onInitialize = {
            assertTrue(StaticStoreContainer.store.isOpen) // private startup thread view
            assertNull(StaticStoreContainer.dbProvider)
            throw failure
        }
        assertSame(failure, assertFailsWith<IllegalStateException> {
            start(CREATE_ONLY) { error("Released services after failed runtime initialization") }
        })
        assertUnpublished()

        PersonV1.onInitialize = {}
        lateinit var runtime: TransientEntityStoreImpl
        val servicesFailure = IllegalStateException("service failed after startup")
        assertSame(servicesFailure, assertFailsWith<IllegalStateException> {
            start(OPEN_EXISTING) { store ->
                runtime = store
                throw servicesFailure
            }
        })
        assertFalse(runtime.isOpen)
        assertUnpublished()
    }

    @Test
    fun movesAnExistingRelationshipThenRollsBackRecoversAndRestarts() = isolated {
        seedRelationship()
        readDisk { session ->
            for (edge in listOf("Issue__project_link", "Project__issues_link")) {
                assertTrue(session.schema.getClass(edge)?.isEdgeType == true, "Missing ordinary DNQ edge $edge")
                session.activeTransaction.query("select count(*) as total from `$edge`").use { rows ->
                    assertEquals(3L, rows.toList().single().getProperty<Number>("total")?.toLong(), edge)
                }
            }
        }
        start(OPEN_EXISTING) { assertNormalLinks(it, moved = false) }

        var moveRuns = 0
        var observeRuns = 0
        var failAfterObserving = true
        val injected = IllegalStateException("fail after observing the new relationship")
        val (projectLink, issuesLink) = bidirectional(optionalOne("Issue", "project"), zeroOrMany("Project", "issues"))
        val move = MigrationScript("move-issue") {
            moveRuns++
            val issue = rows("Issue").single { it.requireText("name") == "move" }
            val destination = rows("Project").single { it.requireText("name") == "right" }
            issue.setLink(projectLink, destination)
        }
        val observe = MigrationScript("observe-move") {
            observeRuns++
            val issue = rows("Issue").single { it.requireText("name") == "move" }
            assertEquals("right", issue.linkedRow(projectLink)?.requireText("name"))
            val memberships = rows("Project").associate { project ->
                project.requireText("name") to project.linkedRows(issuesLink).map { it.requireText("name") }.toSet()
            }
            assertEquals(mapOf("left" to setOf("stay-left"), "right" to setOf("move", "stay-right")), memberships)
            if (failAfterObserving) throw injected
        }
        val catalog = listOf(move, observe)
        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failed) { it.cause }.any { it === injected }, "Failure must follow the actual move and read")
        assertEquals(1, moveRuns)
        assertEquals(1, observeRuns)
        readDisk { session ->
            assertEquals(listOf("move-issue", "observe-move"), ScalarMigrationScripts(catalog).pendingIds(session))
        }
        start(OPEN_EXISTING) { assertNormalLinks(it, moved = false) }

        failAfterObserving = false
        start(OPEN_EXISTING, catalog) { assertNormalLinks(it, moved = true) }
        readDisk { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }
        assertEquals(2, moveRuns)
        assertEquals(2, observeRuns)
        start(OPEN_EXISTING, catalog) { assertNormalLinks(it, moved = true) }
        assertUnpublished()
        assertEquals(2, moveRuns, "Reopen must not run a successful move again")
        assertEquals(2, observeRuns, "Reopen must not run a successful observer again")
    }

    @Test
    fun movesAnExistingDirectedReviewerThenRollsBackRecoversAndRestarts() = isolated {
        install(ReviewIssue, Reviewer)
        val before = mapOf("move" to "left", "untouched" to "right", "unassigned" to null)
        val after = before + ("move" to "right")

        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Reviewer.new { name = "left" }
                val right = Reviewer.new { name = "right" }
                val moving = ReviewIssue.new { name = "move"; reviewer = left }
                val untouched = ReviewIssue.new { name = "untouched"; reviewer = right }
                val unassigned = ReviewIssue.new { name = "unassigned" }
                assertEquals(before, listOf(moving, untouched, unassigned).associate { it.name to it.reviewer?.name })
            }
        }

        fun assertReviewers(store: TransientEntityStoreImpl, expected: Map<String, String?>) = store.transactional {
            assertEquals(expected, ReviewIssue.all().toList().associate { it.name to it.reviewer?.name })
        }
        start(OPEN_EXISTING) { assertReviewers(it, before) }

        var moveRuns = 0
        var observeRuns = 0
        var failAfterObserving = true
        val injected = IllegalStateException("fail after observing the new reviewer")
        val reviewer = directed(optionalOne("ReviewIssue", "reviewer"), target = "Reviewer")
        val move = MigrationScript("move-reviewer") {
            moveRuns++
            val moving = rows("ReviewIssue").single { it.requireText("name") == "move" }
            val right = rows("Reviewer").single { it.requireText("name") == "right" }
            moving.setLink(reviewer, right)
        }
        val observe = MigrationScript("observe-reviewer") {
            observeRuns++
            assertEquals(after, rows("ReviewIssue").associate { issue ->
                issue.requireText("name") to issue.linkedRow(reviewer)?.requireText("name")
            })
            if (failAfterObserving) throw injected
        }
        val catalog = listOf(move, observe)
        val scripts = ScalarMigrationScripts(catalog)
        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failed) { it.cause }.any { it === injected }, "The observer must read the real pending move")
        assertEquals(1, moveRuns)
        assertEquals(1, observeRuns)
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(listOf("move-reviewer", "observe-reviewer"), state.pendingIds)
        }
        start(OPEN_EXISTING) { assertReviewers(it, before) }

        failAfterObserving = false
        start(OPEN_EXISTING, catalog) { assertReviewers(it, after) }
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }
        assertEquals(2, moveRuns)
        assertEquals(2, observeRuns)
        start(OPEN_EXISTING, catalog) { assertReviewers(it, after) }
        assertUnpublished()
        assertEquals(2, moveRuns, "Reopen must not run a successful reviewer move again")
        assertEquals(2, observeRuns, "Reopen must not run a successful observer again")
    }

    @Test
    fun removesAnExistingWatcherThenRollsBackRecoversAndRestarts() = isolated {
        install(WatchedIssue, Watcher)
        val before = mapOf("target" to setOf("remove", "keep"), "other" to setOf("remove", "keep")) to
            mapOf("remove" to setOf("target", "other"), "keep" to setOf("target", "other"))
        val after = mapOf("target" to setOf("keep"), "other" to setOf("remove", "keep")) to
            mapOf("remove" to setOf("other"), "keep" to setOf("target", "other"))

        start(CREATE_ONLY) { store ->
            store.transactional {
                val remove = Watcher.new { name = "remove" }
                val keep = Watcher.new { name = "keep" }
                val issues = listOf("target", "other").map { id ->
                    WatchedIssue.new {
                        name = id
                        watchers.add(remove)
                        watchers.add(keep)
                    }
                }
                assertEquals(before.first, issues.associate { it.name to it.watchers.toList().map { row -> row.name }.toSet() })
                assertEquals(before.second, listOf(remove, keep).associate {
                    it.name to it.watchedIssues.toList().map { row -> row.name }.toSet()
                })
            }
        }

        fun assertMembership(store: TransientEntityStoreImpl, removed: Boolean) = store.transactional {
            val watchers = WatchedIssue.all().toList().associate {
                it.name to it.watchers.toList().map { watcher -> watcher.name }.toSet()
            }
            val watchedIssues = Watcher.all().toList().associate {
                it.name to it.watchedIssues.toList().map { issue -> issue.name }.toSet()
            }
            assertEquals(if (removed) after else before, watchers to watchedIssues)
        }
        start(OPEN_EXISTING) { assertMembership(it, removed = false) }

        var removeRuns = 0
        var observeRuns = 0
        var failAfterObserving = true
        val injected = IllegalStateException("fail after observing the removed watch")
        val (watch, watched) = bidirectional(zeroOrMany("Issue", "watchers"), zeroOrMany("Watcher", "watchedIssues"))
        val remove = MigrationScript("remove-watch") {
            removeRuns++
            val issue = rows("Issue").single { it.requireText("name") == "target" }
            val watcher = rows("Watcher").single { it.requireText("name") == "remove" }
            issue.removeLink(watch, watcher)
        }
        val observe = MigrationScript("observe-watch-removal") {
            observeRuns++
            val watchers = rows("Issue").associate { issue ->
                issue.requireText("name") to issue.linkedRows(watch).map { it.requireText("name") }.toSet()
            }
            val watchedIssues = rows("Watcher").associate { watcher ->
                watcher.requireText("name") to watcher.linkedRows(watched).map { it.requireText("name") }.toSet()
            }
            assertEquals(after, watchers to watchedIssues)
            if (failAfterObserving) throw injected
        }
        val catalog = listOf(remove, observe)
        val scripts = ScalarMigrationScripts(catalog)
        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failed) { it.cause }.any { it === injected }, "The observer must read the real pending removal")
        assertEquals(1, removeRuns)
        assertEquals(1, observeRuns)
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(listOf("remove-watch", "observe-watch-removal"), state.pendingIds)
        }
        start(OPEN_EXISTING) { assertMembership(it, removed = false) }

        failAfterObserving = false
        start(OPEN_EXISTING, catalog) { assertMembership(it, removed = true) }
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }
        assertEquals(2, removeRuns)
        assertEquals(2, observeRuns)
        start(OPEN_EXISTING, catalog) { assertMembership(it, removed = true) }
        assertUnpublished()
        assertEquals(2, removeRuns, "Reopen must not repeat a successful watch removal")
        assertEquals(2, observeRuns, "Reopen must not repeat a successful removal observer")
    }

    @Test
    fun addsAReciprocalWatcherAfterACommittedRemovalThenRollsBackAndRetries() = isolated {
        install(WatchedIssue, Watcher)
        val before = setOf("target" to "remove", "target" to "keep", "other" to "remove",
            "other" to "add", "other" to "untouched")
        val afterRemoval = before - ("target" to "remove")
        val afterAddition = afterRemoval + ("target" to "add")
        start(CREATE_ONLY) { store ->
            store.transactional {
                val issues = before.map { it.first }.distinct().associateWith { id -> WatchedIssue.new { name = id } }
                val watchers = before.map { it.second }.distinct().associateWith { id -> Watcher.new { name = id } }
                for ((issue, watcher) in before) issues.getValue(issue).watchers.add(watchers.getValue(watcher))
            }
        }

        fun assertMembership(store: TransientEntityStoreImpl, expected: Set<Pair<String, String>>) = store.transactional {
            val watchers = WatchedIssue.all().toList().flatMap { issue ->
                issue.watchers.toList().map { issue.name to it.name }
            }.toSet()
            val watchedIssues = Watcher.all().toList().flatMap { watcher ->
                watcher.watchedIssues.toList().map { it.name to watcher.name }
            }.toSet()
            assertEquals(expected, watchers)
            assertEquals(expected, watchedIssues)
        }
        start(OPEN_EXISTING) { assertMembership(it, before) }

        val executions = mutableListOf<String>()
        val (watch, watched) = bidirectional(zeroOrMany("Issue", "watchers"), zeroOrMany("Watcher", "watchedIssues"))
        val remove = MigrationScript("remove-watch") {
            executions += "remove-watch"
            val issue = rows("Issue").single { it.requireText("name") == "target" }
            val watcher = rows("Watcher").single { it.requireText("name") == "remove" }
            issue.removeLink(watch, watcher)
        }
        val v2 = listOf(remove)
        start(OPEN_EXISTING, v2) { assertMembership(it, afterRemoval) }
        assertEquals(listOf("remove-watch"), executions)

        val add = MigrationScript("add-watch") {
            executions += "add-watch"
            val issue = rows("Issue").single { it.requireText("name") == "target" }
            val watcher = rows("Watcher").single { it.requireText("name") == "add" }
            issue.addLink(watch, watcher)
        }
        val injected = IllegalStateException("fail after observing the added reciprocal watch")
        var failAfterObserving = true
        val observe = MigrationScript("observe-watch-add") {
            executions += "observe-watch-add"
            val watchers = rows("Issue").flatMap { issue ->
                issue.linkedRows(watch).map { issue.requireText("name") to it.requireText("name") }
            }.toSet()
            val watchedIssues = rows("Watcher").flatMap { watcher ->
                watcher.linkedRows(watched).map { it.requireText("name") to watcher.requireText("name") }
            }.toSet()
            assertEquals(afterAddition, watchers)
            assertEquals(afterAddition, watchedIssues)
            if (failAfterObserving) throw injected
        }
        val v3 = v2 + listOf(add, observe)
        val scripts = ScalarMigrationScripts(v3)
        val failed = rejectStart(OPEN_EXISTING, v3)
        assertTrue(generateSequence(failed) { it.cause }.any { it === injected }, "The observer must see both pending ends")
        val failedRuns = listOf("remove-watch", "add-watch", "observe-watch-add")
        assertEquals(failedRuns, executions)
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(listOf("add-watch", "observe-watch-add"), state.pendingIds)
        }
        start(OPEN_EXISTING, v2) { assertMembership(it, afterRemoval) }

        failAfterObserving = false
        start(OPEN_EXISTING, v3) { assertMembership(it, afterAddition) }
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }
        val completedRuns = failedRuns + listOf("add-watch", "observe-watch-add")
        assertEquals(completedRuns, executions)
        start(OPEN_EXISTING, v3) { assertMembership(it, afterAddition) }
        assertUnpublished()
        assertEquals(completedRuns, executions, "Reopen must not replay the removal, addition or observer")
    }

    @Test
    fun addsThenRemovesDifferentMembersOfADirectedCollectionAcrossReopens() = isolated {
        install(DirectedWatchIssue, DirectedWatcher)
        val before = mapOf("target" to setOf("remove", "keep"), "other" to setOf("untouched"))
        val afterAdd = before + ("target" to setOf("remove", "keep", "add"))
        val afterRemoval = before + ("target" to setOf("keep", "add"))
        val endpoints = setOf("remove", "keep", "add", "untouched")

        start(CREATE_ONLY) { store ->
            store.transactional {
                val watchersByName = endpoints.associateWith { id -> DirectedWatcher.new { name = id } }
                val issues = before.map { (id, members) ->
                    DirectedWatchIssue.new {
                        name = id
                        for (member in members) watchers.add(watchersByName.getValue(member))
                    }
                }
                assertEquals(before, issues.associate { it.name to it.watchers.toList().map { row -> row.name }.toSet() })
            }
        }

        fun assertMembership(store: TransientEntityStoreImpl, expected: Map<String, Set<String>>) = store.transactional {
            assertEquals(expected, DirectedWatchIssue.all().toList().associate {
                it.name to it.watchers.toList().map { watcher -> watcher.name }.toSet()
            })
            assertEquals(endpoints, DirectedWatcher.all().toList().map { it.name }.toSet())
        }
        start(OPEN_EXISTING) { assertMembership(it, before) }

        val executions = mutableListOf<String>()
        val injected = IllegalStateException("fail after observing the actual directed collection edit")
        val watch = directed(zeroOrMany("Issue", "watchers"), target = "Watcher")
        var failAfterObserving: String? = "observe-add"
        fun observe(id: String, expected: Map<String, Set<String>>) = MigrationScript(id) {
            executions += id
            assertEquals(expected, rows("Issue").associate { issue ->
                issue.requireText("name") to issue.linkedRows(watch).map { it.requireText("name") }.toSet()
            })
            if (id == failAfterObserving) throw injected
        }
        fun checkHistory(catalog: List<MigrationScript>, pending: List<String>) = readDisk { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertEquals(pending, state.pendingIds)
        }

        val add = MigrationScript("add-watcher") {
            executions += "add-watcher"
            val issue = rows("Issue").single { it.requireText("name") == "target" }
            val watcher = rows("Watcher").single { it.requireText("name") == "add" }
            issue.addLink(watch, watcher)
        }
        val v2 = listOf(add, observe("observe-add", afterAdd))
        val failedAdd = rejectStart(OPEN_EXISTING, v2)
        assertTrue(generateSequence(failedAdd) { it.cause }.any { it === injected }, "The addition observer must see the pending edge")
        checkHistory(v2, listOf("add-watcher", "observe-add"))
        start(OPEN_EXISTING) { assertMembership(it, before) }

        failAfterObserving = null
        start(OPEN_EXISTING, v2) { assertMembership(it, afterAdd) }
        checkHistory(v2, emptyList())
        val additionRuns = listOf("add-watcher", "observe-add", "add-watcher", "observe-add")
        assertEquals(additionRuns, executions)

        // Start V3 after V2 committed to check restart between the two changes.
        val remove = MigrationScript("remove-watcher") {
            executions += "remove-watcher"
            val issue = rows("Issue").single { it.requireText("name") == "target" }
            val watcher = rows("Watcher").single { it.requireText("name") == "remove" }
            issue.removeLink(watch, watcher)
        }
        val v3 = v2 + listOf(remove, observe("observe-remove", afterRemoval))
        failAfterObserving = "observe-remove"
        val failedRemoval = rejectStart(OPEN_EXISTING, v3)
        assertTrue(generateSequence(failedRemoval) { it.cause }.any { it === injected }, "The removal observer must see the pending edit")
        val removalRun = listOf("remove-watcher", "observe-remove")
        assertEquals(additionRuns + removalRun, executions)
        checkHistory(v3, removalRun)
        start(OPEN_EXISTING, v2) { assertMembership(it, afterAdd) }

        failAfterObserving = null
        start(OPEN_EXISTING, v3) { assertMembership(it, afterRemoval) }
        checkHistory(v3, emptyList())
        val completedRuns = additionRuns + removalRun + removalRun
        assertEquals(completedRuns, executions)
        start(OPEN_EXISTING, v3) { assertMembership(it, afterRemoval) }
        assertUnpublished()
        assertEquals(completedRuns, executions, "Reopen must not replay either committed edit or observer")
    }

    @Test
    fun replacesTwoOccupiedOptionalPairsThenRollsBackAndRetries() = isolated {
        install(ApprovalIssue, Approver)
        val before = mapOf("moving" to "former", "displaced" to "destination", "untouched" to "stays") to
            mapOf("former" to "moving", "destination" to "displaced", "stays" to "untouched")
        val after = mapOf("moving" to "destination", "displaced" to null, "untouched" to "stays") to
            mapOf("former" to null, "destination" to "moving", "stays" to "untouched")

        start(CREATE_ONLY) { store ->
            store.transactional {
                for ((issueName, approverName) in before.first) {
                    val assigned = Approver.new { name = approverName }
                    ApprovalIssue.new { name = issueName; approver = assigned }
                }
            }
        }

        fun assertPairs(store: TransientEntityStoreImpl, replaced: Boolean) = store.transactional {
            val issues = ApprovalIssue.all().toList().associate { it.name to it.approver?.name }
            val approvers = Approver.all().toList().associate { it.name to it.issue?.name }
            assertEquals(if (replaced) after else before, issues to approvers)
        }
        start(OPEN_EXISTING) { assertPairs(it, replaced = false) }

        var moveRuns = 0
        var observeRuns = 0
        var failAfterObserving = true
        val injected = IllegalStateException("fail after observing the new pair and both cleared former partners")
        val (approverLink, issueLink) = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
        val replace = MigrationScript("replace-approver") {
            moveRuns++
            val issue = rows("Issue").single { it.requireText("name") == "moving" }
            val approver = rows("Approver").single { it.requireText("name") == "destination" }
            issue.setLink(approverLink, approver)
        }
        val observe = MigrationScript("observe-replacement") {
            observeRuns++
            val issues = rows("Issue").associate {
                it.requireText("name") to it.linkedRow(approverLink)?.requireText("name")
            }
            val approvers = rows("Approver").associate {
                it.requireText("name") to it.linkedRow(issueLink)?.requireText("name")
            }
            assertEquals(after, issues to approvers)
            if (failAfterObserving) throw injected
        }
        val catalog = listOf(replace, observe)
        val scripts = ScalarMigrationScripts(catalog)
        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failed) { it.cause }.any { it === injected }, "The later script must see the real replacement")
        assertEquals(1, moveRuns)
        assertEquals(1, observeRuns)
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(listOf("replace-approver", "observe-replacement"), state.pendingIds)
        }
        start(OPEN_EXISTING) { assertPairs(it, replaced = false) }

        failAfterObserving = false
        start(OPEN_EXISTING, catalog) { assertPairs(it, replaced = true) }
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }
        assertEquals(2, moveRuns)
        assertEquals(2, observeRuns)
        start(OPEN_EXISTING, catalog) { assertPairs(it, replaced = true) }
        assertUnpublished()
        assertEquals(2, moveRuns, "Reopen must not repeat a successful replacement")
        assertEquals(2, observeRuns, "Reopen must not repeat a successful observer")
    }

    @Test
    fun composesLocalMovesAndReadsWithAnUnrelatedLinkAndScalarRelaxation() = isolated {
        val project = directed(optionalOne("Issue", "project"), target = "Project")
        val reviewer = directed(optionalOne("Issue", "reviewer"), target = "Reviewer")
        val direct = "composed-direct"
        val stepped = "composed-stepped"
        val databases = listOf(direct, stepped)
        val before = mapOf("moving" to "left", "other" to "right")
        val after = before + ("moving" to "right")
        val reviews = mapOf("moving" to null, "other" to "Kai")

        install(ComposedIssueV1, IssueProject, Reviewer)
        val ids = databases.associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val left = IssueProject.new { name = "left" }
                    val right = IssueProject.new { name = "right" }
                    val kai = Reviewer.new { name = "Kai" }
                    val move = ComposedIssueV1.new { name = "moving"; this.project = left; memo = "keep until V3" }
                    val other = ComposedIssueV1.new { name = "other"; this.project = right; this.reviewer = kai; memo = "untouched" }
                    mapOf(move.name to move.xdId, other.name to other.xdId)
                }
            }
        }

        var moves = 0
        val move = MigrationScript("move-only-project") {
            val issue = rows("Issue").single { it.requireText("name") == "moving" }
            val right = rows("Project").single { it.requireText("name") == "right" }
            issue.setLink(project, right)
            moves++
        }
        install(ComposedIssueV2, IssueProject, Reviewer)
        start(OPEN_EXISTING, listOf(move), stepped) { store ->
            assertEquals(after, store.transactional {
                ComposedIssueV2.all().toList().associate { it.name to it.project?.name }
            })
        }

        val abort = IllegalStateException("R07 abort after the pending link read and scalar write")
        var fail = true
        var observations = 0
        fun MigrationRows.assertAssignments() {
            val issues = rows("Issue").toList()
            assertEquals(after, issues.associate { it.requireText("name") to it.linkedRow(project)?.requireText("name") })
            assertEquals(reviews, issues.associate { it.requireText("name") to it.linkedRow(reviewer)?.requireText("name") })
        }
        val observe = MigrationScript("observe-move-and-clear-memo") {
            assertAssignments()
            val issue = rows("Issue").single { it.requireText("name") == "moving" }
            issue.writeText("memo", null)
            assertNull(issue.text("memo"))
            observations++
            if (fail) throw abort
        }
        val catalog = listOf(move, observe)
        val scripts = ScalarMigrationScripts(catalog)
        install(ComposedIssueV3, IssueProject, Reviewer)
        for (database in databases) {
            val failure = rejectStart(OPEN_EXISTING, catalog, database)
            assertTrue(generateSequence(failure) { it.cause }.any { it === abort }, "$database: $failure")
            readDisk(database) { session ->
                val state = scripts.readState(session)
                assertEquals(if (database == direct) catalog.map { it.id } else listOf(observe.id), state.pendingIds)
                val memo = session.schema.getClass("Issue").getProperty("memo")
                assertTrue(memo.isMandatory && memo.isNotNull)
                session.activeTransaction.query("select name, memo from Issue").use { rows ->
                    assertEquals(mapOf("moving" to "keep until V3", "other" to "untouched"), rows.toList().associate {
                        assertNotNull(it.getProperty<String>("name")) to assertNotNull(it.getProperty<String>("memo"))
                    })
                }
            }
        }
        assertEquals(2, moves)
        assertEquals(2, observations)
        install(ComposedIssueV1, IssueProject, Reviewer)
        for (database in databases) start(OPEN_EXISTING, databaseName = database) { store ->
            store.transactional {
                val issues = ComposedIssueV1.all().toList()
                assertEquals(if (database == direct) before else after, issues.associate { it.name to it.project?.name })
                assertEquals(reviews, issues.associate { it.name to it.reviewer?.name })
                assertEquals(ids.getValue(database), issues.associate { it.name to it.xdId })
            }
        }

        fail = false
        install(ComposedIssueV3, IssueProject, Reviewer)
        for (database in databases) {
            start(OPEN_EXISTING, catalog, database) { store ->
                store.transactional {
                    val issues = ComposedIssueV3.all().toList()
                    assertEquals(after, issues.associate { it.name to it.project?.name })
                    assertEquals(reviews, issues.associate { it.name to it.reviewer?.name })
                    assertEquals(mapOf("moving" to null, "other" to "untouched"), issues.associate { it.name to it.memo })
                    assertEquals(ids.getValue(database), issues.associate { it.name to it.xdId })
                }
            }
            readDisk(database) { session ->
                val state = scripts.readState(session)
                assertTrue(state.pendingIds.isEmpty())
                val memo = session.schema.getClass("Issue").getProperty("memo")
                assertFalse(memo.isMandatory || memo.isNotNull)
            }
        }
        assertEquals(3, moves)
        assertEquals(4, observations)
        assertUnpublished()
    }

    private fun seedApprovals(database: String) {
        install(ApprovalIssue, Approver)
        start(CREATE_ONLY, databaseName = database) { store ->
            store.transactional {
                val alice = Approver.new { name = "Alice" }
                val bob = Approver.new { name = "Bob" }
                ApprovalIssue.new { name = "42"; approver = alice }
                ApprovalIssue.new { name = "43"; approver = bob }
            }
        }
    }

    @Test
    fun r05DirectAndSteppedOneToOneReplacementDisplaceTheSameIssue() = isolated {
        var executions = 0
        val catalog = listOf(MigrationScript("assign-bob-to-42") {
            executions++
            val (approver, issue) = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
            val issues = rows("Issue").associateBy { it.requireText("name") }
            val bob = rows("Approver").single { it.requireText("name") == "Bob" }
            issues.getValue("42").setLink(approver, bob)
            assertEquals("42", bob.linkedRow(issue)?.requireText("name"))
            assertNull(issues.getValue("43").linkedRow(approver))
        })

        // V1 and V2 both enforce an optional one-to-one relationship.
        seedApprovals("stepped")
        seedApprovals("direct")
        start(OPEN_EXISTING, catalog, "stepped") { store ->
            store.transactional(readonly = true) {
                assertEquals(mapOf("Alice" to null, "Bob" to "42"),
                    Approver.all().toList().associate { it.name to it.issue?.name })
            }
        }
        assertEquals(1, executions)

        // V3 omits the inverse from the current model, not from the script's relationship.
        install(DirectedApprovalIssue, DirectedApprover)
        fun openV3(database: String) = start(OPEN_EXISTING, catalog, database) { store ->
            store.transactional(readonly = true) {
                DirectedApprovalIssue.all().toList().associate { it.name to it.approver?.name }
            }
        }
        val stepped = openV3("stepped")
        assertEquals(1, executions)
        val direct = openV3("direct")
        assertEquals(2, executions)
        assertEquals(stepped, openV3("stepped"))
        assertEquals(direct, openV3("direct"))
        assertEquals(2, executions, "Neither V3 reopen should replay the V2 script")

        assertEquals(mapOf("42" to "Bob", "43" to null), stepped)
        assertEquals(stepped, direct)
    }

    @Test
    fun r29PairedWriteThenDirectedReadAgreesAcrossDirectAndSteppedUpgrades() = isolated {
        seedApprovals("direct")
        seedApprovals("stepped")
        val entered = mutableListOf<String>()
        val abort = IllegalStateException("R29 abort after copying the pending paired assignment")
        var fail = true
        val assign = MigrationScript("assign-bob") {
            entered += "assign"
            val (approver, issue) = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
            val bob = rows("Approver").single { it.requireText("name") == "Bob" }
            val issues = rows("Issue").associateBy { it.requireText("name") }
            issues.getValue("42").setLink(approver, bob)
            assertEquals("42", bob.linkedRow(issue)?.requireText("name"))
            assertNull(issues.getValue("43").linkedRow(approver))
        }
        val copy = MigrationScript("populate-approver-name") {
            entered += "copy"
            val approver = directed(optionalOne("Issue", "approver"), "Approver")
            val observed = rows("Issue").associate { issue ->
                val name = issue.linkedRow(approver)?.requireText("name")
                issue.writeText("approverName", name)
                issue.requireText("name") to name
            }
            assertEquals(mapOf("42" to "Bob", "43" to null), observed)
            if (fail) throw abort
        }
        val catalog = listOf(assign, copy)
        start(OPEN_EXISTING, listOf(assign), "stepped") {}
        install(ApprovalSummaryIssue, DirectedApprover)
        val expected = mapOf("42" to "Bob", "43" to null)
        val reverse = mapOf("Alice" to null, "Bob" to "42")
        for (database in listOf("direct", "stepped")) {
            assertSame(abort, rejectStart(OPEN_EXISTING, catalog, database))
            val direct = database == "direct"
            assertR29Stored(database, catalog, if (direct) listOf(assign.id, copy.id) else listOf(copy.id),
                if (direct) mapOf("42" to "Alice", "43" to "Bob") else expected,
                if (direct) mapOf("Alice" to "42", "Bob" to "43") else reverse)
            readDisk(database) { session ->
                session.activeTransaction.query("select approverName from Issue").use { rows ->
                    assertTrue(rows.toList().all { it.getProperty<String>("approverName") == null })
                }
            }
        }
        assertEquals(listOf("assign", "assign", "copy", "copy"), entered)
        fail = false
        for (database in listOf("direct", "stepped")) repeat(2) {
            start(OPEN_EXISTING, catalog, database) { store ->
                store.transactional(readonly = true) {
                    val issues = ApprovalSummaryIssue.all().toList()
                    assertEquals(expected, issues.associate { it.name to it.approver?.name })
                    assertEquals(expected, issues.associate { it.name to it.approverName })
                }
            }
            assertR29Stored(database, catalog, emptyList(), expected, reverse)
        }
        assertEquals(listOf("assign", "assign", "copy", "copy", "assign", "copy", "copy"), entered)
    }

    @Test
    fun r29DirectedReadBeforePairedWriteAgreesAcrossDirectAndSteppedUpgrades() = isolated {
        for (database in listOf("direct", "stepped")) seedApprovals(database)
        val abort = IllegalStateException("R29 abort after a paired write following a directed read")
        var fail = true
        val observations = mutableListOf<String>()
        var assignments = 0
        val read = MigrationScript("read-current-approver") {
            val approver = directed(optionalOne("Issue", "approver"), "Approver")
            val issue = rows("Issue").single { it.requireText("name") == "42" }
            observations += checkNotNull(issue.linkedRow(approver)).requireText("name")
        }
        val assign = MigrationScript("assign-through-retained-pair") {
            val (approver, issue) = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
            val bob = rows("Approver").single { it.requireText("name") == "Bob" }
            rows("Issue").single { it.requireText("name") == "42" }.setLink(approver, bob)
            assertEquals("42", bob.linkedRow(issue)?.requireText("name"))
            assignments++
            if (fail) throw abort
        }
        val catalog = listOf(read, assign)
        install(DirectedApprovalIssue, DirectedApprover)
        start(OPEN_EXISTING, listOf(read), "stepped") {}
        install(ApprovalSummaryIssue, DirectedApprover)
        for (database in listOf("direct", "stepped")) {
            assertSame(abort, rejectStart(OPEN_EXISTING, catalog, database))
            assertR29Stored(database, catalog, if (database == "direct") listOf(read.id, assign.id) else listOf(assign.id),
                mapOf("42" to "Alice", "43" to "Bob"), mapOf("Alice" to "42", "Bob" to "43"))
        }
        fail = false
        val expected = mapOf("42" to "Bob", "43" to null)
        for (database in listOf("direct", "stepped")) repeat(2) {
            start(OPEN_EXISTING, catalog, database) { store ->
                store.transactional(readonly = true) {
                    assertEquals(expected, ApprovalSummaryIssue.all().toList().associate { it.name to it.approver?.name })
                }
            }
            assertR29Stored(database, catalog, emptyList(), expected, mapOf("Alice" to null, "Bob" to "42"))
        }
        assertEquals(listOf("Alice", "Alice", "Alice"), observations)
        assertEquals(4, assignments)
    }

    @Test
    fun r29CurrentDirectedWriteKeepsTheOldInverseAndLaterPairedWriteRefusesConflict() = isolated {
        for (database in listOf("direct", "stepped")) seedApprovals(database)
        var pairedWrites = 0
        var directedWrites = 0
        val pair = MigrationScript("assign-bob-through-retained-pair") {
            val relation = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
            val first = rows("Issue").single { it.requireText("name") == "42" }
            val bob = rows("Approver").single { it.requireText("name") == "Bob" }
            first.setLink(relation.forward, bob)
            assertEquals("42", bob.linkedRow(relation.reverse)?.requireText("name"))
            pairedWrites++
        }
        val directWrite = MigrationScript("assign-alice-through-current-link") {
            val approver = directed(optionalOne("Issue", "approver"), "Approver")
            val first = rows("Issue").single { it.requireText("name") == "42" }
            val alice = rows("Approver").single { it.requireText("name") == "Alice" }
            assertEquals("Bob", first.linkedRow(approver)?.requireText("name"))
            first.setLink(approver, alice)
            assertEquals("Alice", first.linkedRow(approver)?.requireText("name"))
            directedWrites++
        }
        val catalog = listOf(pair, directWrite)
        start(OPEN_EXISTING, listOf(pair), "stepped") {}
        install(ApprovalSummaryIssue, DirectedApprover)
        val expected = mapOf("42" to "Alice", "43" to null)
        val retained = mapOf("Alice" to null, "Bob" to "42")
        var attempted = 0
        var returned = false
        val conflicting = MigrationScript("reject-conflicting-retained-pair") {
            val (approver, _) = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
            val first = rows("Issue").single { it.requireText("name") == "42" }
            first.writeText("approverName", "must roll back")
            val bob = rows("Approver").single { it.requireText("name") == "Bob" }
            attempted++
            first.setLink(approver, bob)
            returned = true
        }
        for (database in listOf("direct", "stepped")) {
            start(OPEN_EXISTING, catalog, database) {}
            assertR29Stored(database, catalog, emptyList(), expected, retained)
            val later = catalog + conflicting
            rejectStart(OPEN_EXISTING, later, database)
            assertFalse(returned)
            assertR29Stored(database, later, listOf(conflicting.id), expected, retained)
            start(OPEN_EXISTING, catalog, database) { store ->
                store.transactional(readonly = true) {
                    val issues = ApprovalSummaryIssue.all().toList()
                    assertEquals(expected, issues.associate { it.name to it.approver?.name })
                    assertTrue(issues.all { it.approverName == null })
                }
            }
            assertR29Stored(database, later, listOf(conflicting.id), expected, retained)
        }
        assertEquals(2, pairedWrites)
        assertEquals(2, directedWrites)
        assertEquals(2, attempted)
    }

    @Test
    fun restoringAPairRejectsAStaleInverseBeforeScriptsAndAcceptsAReconciledPair() = isolated {
        seedApprovals("stale")
        install(DirectedApprovalIssue, DirectedApprover)
        fun assign(name: String) = start(OPEN_EXISTING, databaseName = "stale") { store ->
            store.transactional {
                val issue = DirectedApprovalIssue.all().toList().single { it.name == "42" }
                issue.approver = DirectedApprover.all().toList().single { it.name == name }
            }
        }
        // No migration script made this edit. The ordinary directed runtime only owns the forward end.
        assign("Bob")
        install(ApprovalIssue, Approver)
        var ran = false
        val catalog = listOf(MigrationScript("after-reactivation") { ran = true })
        val noScript = rejectStart(OPEN_EXISTING, emptyList(), "stale")
        assertTrue(noScript.message.orEmpty().contains("missing reciprocal edge"), noScript.toString())
        for (mode in listOf(OPEN_EXISTING, MIGRATE_EXISTING)) {
            if (mode == MIGRATE_EXISTING) install(ApprovalIssue, Approver, Reviewer)
            val failure = rejectStart(mode, catalog, "stale")
            assertTrue(failure.message.orEmpty().contains("missing reciprocal edge"), failure.toString())
            assertFalse(ran)
            readDisk("stale") { session -> assertNull(session.schema.getClass("Reviewer")) }
            assertR29Stored("stale", catalog, listOf("after-reactivation"),
                mapOf("42" to "Bob", "43" to "Bob"), mapOf("Alice" to "42", "Bob" to "43"))
        }
        install(DirectedApprovalIssue, DirectedApprover)
        assign("Alice")
        install(ApprovalIssue, Approver)
        repeat(2) {
            start(OPEN_EXISTING, catalog, "stale") { store ->
                store.transactional(readonly = true) {
                    val issue = ApprovalIssue.all().toList().single { it.name == "42" }
                    assertEquals("Alice", issue.approver?.name)
                    assertEquals(issue, issue.approver?.issue)
                }
            }
        }
        assertTrue(ran)
    }

    @Test
    fun pairedMigrationCanKeepBothDirectionsConsistentWhileOneDelegateIsAbsent() = isolated {
        seedApprovals("direct")
        seedApprovals("stepped")
        var executions = 0
        val catalog = listOf(MigrationScript("move-while-paired") {
            val (forward, _) = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
            val bob = rows("Approver").single { it.requireText("name") == "Bob" }
            rows("Issue").single { it.requireText("name") == "42" }.setLink(forward, bob)
            executions++
        })
        install(DirectedApprovalIssue, DirectedApprover)
        start(OPEN_EXISTING, catalog, "stepped") {}
        install(ApprovalIssue, Approver)
        for (database in listOf("direct", "stepped")) repeat(2) {
            start(OPEN_EXISTING, catalog, database) { store ->
                store.transactional(readonly = true) {
                    val issues = ApprovalIssue.all().toList().associateBy { it.name }
                    val bob = Approver.all().toList().single { it.name == "Bob" }
                    assertEquals(bob, issues.getValue("42").approver)
                    assertEquals(issues.getValue("42"), bob.issue)
                    assertNull(issues.getValue("43").approver)
                }
            }
        }
        assertEquals(2, executions)
    }

    private fun assertR29Stored(
        database: String, catalog: List<MigrationScript>, pending: List<String>,
        forward: Map<String, String?>, reverse: Map<String, String?>,
    ) = readDisk(database) { session ->
        assertEquals(pending, ScalarMigrationScripts(catalog).pendingIds(session))
        session.activeTransaction.query("select from DnqMigrationHistory").use { rows ->
            val history = rows.entityStream().iterator().asSequence().single() as EntityImpl
            assertEquals(catalog.map { it.id }.toSet() - pending.toSet(),
                assertNotNull(history.getEmbeddedSet<String>("completedIds")).toSet())
        }
        fun assignments(type: String, edge: String) = session.activeTransaction.query("select from $type").use { rows ->
            rows.vertexStream().iterator().asSequence().associate { source ->
                val targets = source.getVertices(Direction.OUT, edge).toList()
                assertTrue(targets.size <= 1, "Multiple targets for $type.$edge")
                assertNotNull(source.getProperty<String>("name")) to targets.singleOrNull()?.getProperty<String>("name")
            }
        }
        assertEquals(forward, assignments("Issue", "Issue__approver_link"))
        assertEquals(reverse, assignments("Approver", "Approver__issue_link"))
    }

    @Test
    fun r05MovesThroughTheOmittedProjectInverseAndRestoresBothDelegates() = isolated {
        val direct = "project-direct"
        val stepped = "project-stepped"
        val original = mapOf("moving" to "left", "stay-left" to "left", "stay-right" to "right")
        val changed = original + ("moving" to "right")
        fun members(assignments: Map<String, String?>) = listOf("left", "right").associateWith { project ->
            assignments.filterValues { it == project }.keys
        }

        install(Issue, Project)
        val identities = listOf(direct, stepped).associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val projects = listOf("left", "right").associateWith { name -> Project.new { this.name = name } }
                    val issues = original.map { (name, project) -> Issue.new { this.name = name; this.project = projects.getValue(project) } }
                    issues.associate { it.name to it.xdId } to projects.mapValues { it.value.xdId }
                }
            }
        }
        fun assertStock(database: String, store: TransientEntityStoreImpl, assignments: Map<String, String?>) =
            store.transactional(readonly = true) {
                val issues = Issue.all().toList()
                val projects = Project.all().toList()
                assertEquals(assignments, issues.associate { it.name to it.project?.name })
                assertEquals(members(assignments), projects.associate { it.name to it.issues.toList().map { row -> row.name }.toSet() })
                assertEquals(identities.getValue(database), issues.associate { it.name to it.xdId } to
                    projects.associate { it.name to it.xdId })
            }

        val move = "move-through-project-issues"
        val observe = "observe-both-project-ends"
        val abort = IllegalStateException("R05 observer abort after reciprocal edit")
        var failObserver = true
        fun catalog(executions: MutableList<String>) = listOf(
            MigrationScript(move) {
                executions += move
                val relation = bidirectional(optionalOne("Issue", "project"), zeroOrMany("Project", "issues"))
                val issue = rows("Issue").single { it.requireText("name") == "moving" }
                val projects = rows("Project").associateBy { it.requireText("name") }
                val left = projects.getValue("left")
                val right = projects.getValue("right")
                assertEquals("left", issue.linkedRow(relation.forward)?.requireText("name"))
                left.removeLink(relation.reverse, issue)
                assertNull(issue.linkedRow(relation.forward))
                right.addLink(relation.reverse, issue)
                assertEquals("right", issue.linkedRow(relation.forward)?.requireText("name"))
            },
            MigrationScript(observe) {
                executions += observe
                // A later script may describe the same pair starting at the other end.
                val (issues, project) = bidirectional(zeroOrMany("Project", "issues"), optionalOne("Issue", "project"))
                assertEquals(changed, rows("Issue").associate {
                    it.requireText("name") to it.linkedRow(project)?.requireText("name")
                })
                assertEquals(members(changed), rows("Project").associate {
                    it.requireText("name") to it.linkedRows(issues).map { row -> row.requireText("name") }.toSet()
                })
                if (failObserver) throw abort
            },
        )

        val directRuns = mutableListOf<String>()
        val steppedRuns = mutableListOf<String>()
        val directCatalog = catalog(directRuns)
        val steppedCatalog = catalog(steppedRuns)
        start(OPEN_EXISTING, steppedCatalog.take(1), stepped) { assertStock(stepped, it, changed) }

        install(IssueWithoutReviewer, IssueProject)
        for ((database, scripts) in mapOf(direct to directCatalog, stepped to steppedCatalog)) {
            val failure = rejectStart(OPEN_EXISTING, scripts, database)
            assertTrue(generateSequence(failure) { it.cause }.any { it === abort }, "$database: $failure")
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(scripts).readState(session)
                assertEquals(if (database == direct) listOf(move, observe) else listOf(observe), state.pendingIds)
            }
        }
        assertEquals(listOf(move, observe), directRuns)
        assertEquals(listOf(move, observe), steppedRuns)

        var triedWrong = false
        var returnedFromWrong = false
        val invalid = listOf(MigrationScript("wrong-project-inverse") {
            val relation = bidirectional(optionalOne("Issue", "project"), zeroOrMany("Project", "missingIssues"))
            val issue = rows("Issue").single { it.requireText("name") == "moving" }
            val right = rows("Project").single { it.requireText("name") == "right" }
            triedWrong = true
            issue.setLink(relation.forward, right)
            returnedFromWrong = true
        })
        rejectStart(OPEN_EXISTING, invalid, direct)
        assertTrue(triedWrong)
        assertFalse(returnedFromWrong)
        readDisk(direct) { session ->
            val scripts = ScalarMigrationScripts(directCatalog + invalid)
            val state = scripts.readState(session)
            assertEquals(listOf(move, observe, "wrong-project-inverse"), state.pendingIds)
        }

        install(Issue, Project)
        start(OPEN_EXISTING, databaseName = direct) { assertStock(direct, it, original) }
        start(OPEN_EXISTING, databaseName = stepped) { assertStock(stepped, it, changed) }

        failObserver = false
        install(IssueWithoutReviewer, IssueProject)
        for ((database, scripts) in mapOf(direct to directCatalog, stepped to steppedCatalog)) {
            start(OPEN_EXISTING, scripts, database) { store ->
                val model = assertNotNull(store.modelMetaData)
                assertNull(model.getEntityMetaData("Issue")?.getAssociationEndMetaData("project"))
                assertNull(model.getEntityMetaData("Project")?.getAssociationEndMetaData("issues"))
            }
        }

        install(Issue, Project)
        for ((database, scripts) in mapOf(direct to directCatalog, stepped to steppedCatalog)) {
            start(OPEN_EXISTING, scripts, database) { assertStock(database, it, changed) }
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(scripts).readState(session)
                assertTrue(state.pendingIds.isEmpty())
            }
        }
        assertEquals(listOf(move, observe, move, observe), directRuns)
        assertEquals(listOf(move, observe, observe), steppedRuns)
        assertUnpublished()
    }

    @Test
    fun r05DoesNotInferPairingForIndependentExplicitlyDirectedEnds() = isolated {
        install(IndependentApprovalIssue, IndependentApprover)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val alice = IndependentApprover.new { name = "Alice" }
                val bob = IndependentApprover.new { name = "Bob" }
                val first = IndependentApprovalIssue.new { name = "42"; approver = alice }
                val second = IndependentApprovalIssue.new { name = "43"; approver = bob }
                alice.issue = first
                bob.issue = second
            }
        }
        val conflict = MigrationScript("pair-independent-links") {
            val (approver, _) = bidirectional(optionalOne("Issue", "approver"), optionalOne("Approver", "issue"))
            val first = rows("Issue").single { it.requireText("name") == "42" }
            first.setLink(approver, rows("Approver").single { it.requireText("name") == "Bob" })
        }
        val refusal = rejectStart(OPEN_EXISTING, listOf(conflict))
        assertTrue(generateSequence(refusal) { it.cause }.any { it.message?.contains("conflicts with current ownership") == true },
            refusal.toString())

        var executions = 0
        val scripts = listOf(MigrationScript("move-only-independent-approver") {
            executions++
            val approver = directed(optionalOne("Issue", "approver"), target = "Approver")
            val issue = directed(optionalOne("Approver", "issue"), target = "Issue")
            val first = rows("Issue").single { it.requireText("name") == "42" }
            val bob = rows("Approver").single { it.requireText("name") == "Bob" }
            assertEquals("Alice", first.linkedRow(approver)?.requireText("name"))
            first.setLink(approver, bob)
            assertEquals("43", bob.linkedRow(issue)?.requireText("name"))
        })
        repeat(2) {
            start(OPEN_EXISTING, scripts) { store ->
                store.transactional(readonly = true) {
                    assertEquals(mapOf("42" to "Bob", "43" to "Bob"),
                        IndependentApprovalIssue.all().toList().associate { it.name to it.approver?.name })
                    assertEquals(mapOf("Alice" to "42", "Bob" to "43"),
                        IndependentApprover.all().toList().associate { it.name to it.issue?.name })
                }
            }
        }
        assertEquals(1, executions)
    }

    @Test
    fun reassignsAnExistingRequiredOwnerWithoutWeakeningStoredConstraints() = isolated {
        install(OwnedIssue, Owner)
        val before = mapOf("moving" to "left", "untouched" to "right")
        val after = before + ("moving" to "right")
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Owner.new { name = "left" }
                val right = Owner.new { name = "right" }
                val moving = OwnedIssue.new { name = "moving"; owner = left }
                val untouched = OwnedIssue.new { name = "untouched"; owner = right }
                assertEquals(before, listOf(moving, untouched).associate { it.name to it.owner.name })
            }
        }

        fun assertOwners(store: TransientEntityStoreImpl, expected: Map<String, String>) = store.transactional {
            assertEquals(expected, OwnedIssue.all().toList().associate { it.name to it.owner.name })
        }
        start(OPEN_EXISTING) { assertOwners(it, before) }

        val executions = mutableListOf<String>()
        val injected = IllegalStateException("fail after observing the new required owner")
        val ownerLink = directed(requiredOne("Issue", "owner"), target = "Owner")
        var failAfterObserving = true
        val move = MigrationScript("move-owner") {
            executions += "move-owner"
            val issue = rows("Issue").single { it.requireText("name") == "moving" }
            val owner = rows("Owner").single { it.requireText("name") == "right" }
            issue.setLink(ownerLink, owner)
        }
        val observe = MigrationScript("observe-owner") {
            executions += "observe-owner"
            assertEquals(after, rows("Issue").associate {
                it.requireText("name") to it.linkedRow(ownerLink)?.requireText("name")
            })
            if (failAfterObserving) throw injected
        }
        val catalog = listOf(move, observe)
        val scripts = ScalarMigrationScripts(catalog)
        fun checkPersisted(pending: List<String>) = readDisk { session ->
            val ownerBag = assertNotNull(session.schema.getClass("Issue").getProperty("out_Issue__owner_link"))
            assertEquals("1", ownerBag.min)
            assertEquals("1", ownerBag.max)
            assertTrue(ownerBag.isMandatory)
            assertTrue(ownerBag.isNotNull)
            val state = scripts.readState(session)
            assertEquals(pending, state.pendingIds)
        }

        val attempt = listOf("move-owner", "observe-owner")
        checkPersisted(attempt)
        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failed) { it.cause }.any { it === injected }, "The later script must see the real move")
        assertEquals(attempt, executions)
        checkPersisted(attempt)
        start(OPEN_EXISTING) { assertOwners(it, before) }

        failAfterObserving = false
        start(OPEN_EXISTING, catalog) { assertOwners(it, after) }
        assertEquals(attempt + attempt, executions)
        start(OPEN_EXISTING, catalog) { assertOwners(it, after) }
        assertUnpublished()
        checkPersisted(emptyList())
        assertEquals(attempt + attempt, executions, "Reopen must not replay the committed move or observer")
    }

    @Test
    fun introducesRequiredAggregationFromEitherEndAndRollsBackOwnershipOnAbort() = isolated {
        val owners = mapOf("alpha" to "left", "beta" to "right")
        val children = mapOf("left" to setOf("alpha"), "right" to setOf("beta"))
        install(IndependentDocument, IndependentFolder)
        val identities = start(CREATE_ONLY) { store ->
            store.transactional {
                val documents = owners.keys.associateWith { key -> IndependentDocument.new { name = key }.xdId }
                val folders = children.keys.associateWith { key -> IndependentFolder.new { name = key }.xdId }
                documents to folders
            }
        }

        install(Document, Folder)
        val injected = IllegalStateException("R10 abort after reading both aggregation ends")
        var fail = true
        val executions = mutableListOf<String>()
        val (folder, documents) = aggregation(requiredOne("Document", "folder"), zeroOrMany("Folder", "documents"))
        val catalog = listOf(
            MigrationScript("assign-required-folders") {
                val childrenByName = rows("Document").associateBy { it.requireText("name") }
                val parents = rows("Folder").associateBy { it.requireText("name") }
                childrenByName.getValue("alpha").setLink(folder, parents.getValue("left"))
                parents.getValue("right").addLink(documents, childrenByName.getValue("beta"))
                executions += "assign-required-folders"
            },
            MigrationScript("observe-required-folders") {
                assertEquals(owners, rows("Document").associate {
                    it.requireText("name") to it.linkedRow(folder)?.requireText("name")
                })
                assertEquals(children, rows("Folder").associate {
                    it.requireText("name") to it.linkedRows(documents).map { child -> child.requireText("name") }.toSet()
                })
                executions += "observe-required-folders"
                if (fail) throw injected
            },
        )
        val attempt = catalog.map { it.id }
        val scripts = ScalarMigrationScripts(catalog)
        fun assertPersisted(installed: Boolean) = readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(if (installed) emptyList() else attempt, state.pendingIds)
            val field = session.schema.getClass("Document").getProperty("out_Document__folder_link")
            if (installed) {
                val required = assertNotNull(field)
                assertTrue(required.isMandatory && required.isNotNull && required.min == "1")
            } else {
                assertNull(field)
                assertNull(session.schema.getClass("Folder").getProperty("out_Folder__documents_link"))
                for (edge in listOf("Document__folder_link", "Folder__documents_link")) assertNull(session.schema.getClass(edge))
            }
            session.activeTransaction.query("select from Document").use { rows ->
                val documents = rows.entityStream().iterator().asSequence().map { it as EntityImpl }.toList()
                assertEquals(owners.keys, documents.map { it.getProperty<String>("name") }.toSet())
                for (document in documents) {
                    val roles = document.rawEntries.filter { it.key in AGGREGATION_ROLES && it.value.exists() }
                        .associate { it.key to it.value.value }
                    assertEquals(if (installed) AGGREGATION_ROLES else emptyMap(), roles)
                }
            }
        }

        val failure = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any { it === injected }, "$failure")
        assertEquals(attempt, executions)
        assertPersisted(installed = false)

        fail = false
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                store.transactional(readonly = true) {
                    val documents = Document.all().toList()
                    val folders = Folder.all().toList()
                    assertEquals(owners, documents.associate { it.name to it.folder.name })
                    assertEquals(children, folders.associate { it.name to it.documents.toList().map { doc -> doc.name }.toSet() })
                    assertEquals(identities, documents.associate { it.name to it.xdId } to folders.associate { it.name to it.xdId })
                }
            }
        }
        assertEquals(attempt + attempt, executions)
        assertPersisted(installed = true)
        assertUnpublished()
    }

    @Test
    fun movesDocumentBetweenNestedFoldersWithoutChangingEitherWorkspace() = isolated {
        val workspaces = mapOf("left" to "personal", "right" to "team")
        val foldersByWorkspace = mapOf("personal" to setOf("left"), "team" to setOf("right"))
        val before = mapOf("moving" to "left", "stay-left" to "left", "stay-right" to "right")
        val after = before + ("moving" to "right")
        fun childrenByFolder(owners: Map<String, String>) =
            owners.entries.groupBy({ it.value }, { it.key }).mapValues { it.value.toSet() }

        install(NestedWorkspace, NestedFolder, NestedDocument)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val owners = workspaces.values.associateWith { key -> NestedWorkspace.new { name = key } }
                val folders = workspaces.mapValues { (key, owner) ->
                    NestedFolder.new { name = key; workspace = owners.getValue(owner) }
                }
                for ((key, parent) in before) NestedDocument.new { name = key; folder = folders.getValue(parent) }
            }
        }
        fun checkRoles(session: DatabaseSessionEmbedded): Map<String, Map<String, RID>> {
            val folderRoles = mapOf(PARENT_TO_CHILD_FIELD to "folders", CHILD_TO_PARENT_FIELD to "workspace")
            return mapOf("Folder" to folderRoles, "Document" to AGGREGATION_ROLES).mapValues { (type, expected) ->
                session.activeTransaction.query("select from $type").use { rows ->
                    rows.entityStream().iterator().asSequence().map { it as EntityImpl }.associate { row ->
                        val roles = row.rawEntries.filter { it.key in expected && it.value.exists() }.associate { it.key to it.value.value }
                        assertEquals(expected, roles)
                        assertNotNull(row.getProperty<String>("name")) to row.identity
                    }
                }
            }
        }
        val originalRids = readDisk(block = ::checkRoles)

        val folderTree = aggregation(requiredOne("Folder", "workspace"), zeroOrMany("Workspace", "folders"))
        val documentTree = aggregation(requiredOne("Document", "folder"), zeroOrMany("Folder", "documents"))
        val abort = IllegalStateException("R11 abort after observing nested ownership")
        var fail = true
        val executions = mutableListOf<String>()
        val catalog = listOf(
            MigrationScript("move-nested-document") {
                val moving = rows("Document").single { it.requireText("name") == "moving" }
                moving.setLink(documentTree.forward, rows("Folder").single { it.requireText("name") == "right" })
                executions += "move-nested-document"
            },
            MigrationScript("observe-nested-ownership") {
                val folders = rows("Folder").toList()
                assertEquals(after, rows("Document").associate {
                    it.requireText("name") to it.linkedRow(documentTree.forward)?.requireText("name")
                })
                assertEquals(childrenByFolder(after), folders.associate {
                    it.requireText("name") to it.linkedRows(documentTree.reverse).map { doc -> doc.requireText("name") }.toSet()
                })
                assertEquals(workspaces, folders.associate {
                    it.requireText("name") to it.linkedRow(folderTree.forward)?.requireText("name")
                })
                assertEquals(foldersByWorkspace, rows("Workspace").associate {
                    it.requireText("name") to it.linkedRows(folderTree.reverse).map { folder -> folder.requireText("name") }.toSet()
                })
                executions += "observe-nested-ownership"
                if (fail) throw abort
            },
        )
        val attempt = catalog.map { it.id }
        val scripts = ScalarMigrationScripts(catalog)
        fun checkPersisted(pending: List<String>) = readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(pending, state.pendingIds)
            assertEquals(originalRids, checkRoles(session))
        }
        fun assertOwnership(store: TransientEntityStoreImpl, owners: Map<String, String>) = store.transactional(readonly = true) {
            val folders = NestedFolder.all().toList()
            assertEquals(owners, NestedDocument.all().toList().associate { it.name to it.folder.name })
            assertEquals(childrenByFolder(owners), folders.associate { it.name to it.documents.toList().map { doc -> doc.name }.toSet() })
            assertEquals(workspaces, folders.associate { it.name to it.workspace.name })
            assertEquals(foldersByWorkspace, NestedWorkspace.all().toList().associate {
                it.name to it.folders.toList().map { folder -> folder.name }.toSet()
            })
        }

        val failure = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failure) { it.cause }.any { it === abort }, "$failure")
        assertEquals(attempt, executions)
        checkPersisted(attempt)
        start(OPEN_EXISTING) { assertOwnership(it, before) }

        fail = false
        repeat(2) { start(OPEN_EXISTING, catalog) { assertOwnership(it, after) } }
        assertEquals(attempt + attempt, executions)
        checkPersisted(emptyList())
        assertUnpublished()
    }

    @Test
    fun movesAnExistingDocumentBetweenFoldersAndPreservesParentRoles() = isolated {
        install(Folder, Document)
        val before = mapOf("moving" to "left", "stay-left" to "left", "stay-right" to "right", "independent" to "separate")
        val after = before + ("moving" to "right")
        fun childrenByFolder(owners: Map<String, String>) =
            owners.entries.groupBy({ it.value }, { it.key }).mapValues { it.value.toSet() }

        val initialIds = start(CREATE_ONLY) { store ->
            store.transactional {
                val folders = before.values.distinct().associateWith { id -> Folder.new { name = id } }
                val documents = before.mapValues { (id, parent) ->
                    Document.new { name = id; folder = folders.getValue(parent) }
                }
                assertEquals(before, documents.mapValues { it.value.folder.name })
                documents.mapValues { it.value.xdId } to folders.mapValues { it.value.xdId }
            }
        }

        fun assertOwnership(store: TransientEntityStoreImpl, expected: Map<String, String>) = store.transactional {
            val documents = Document.all().toList()
            val folders = Folder.all().toList()
            assertEquals(expected, documents.associate { it.name to it.folder.name })
            assertEquals(childrenByFolder(expected), folders.associate { it.name to it.documents.toList().map { doc -> doc.name }.toSet() })
            assertEquals(initialIds, documents.associate { it.name to it.xdId } to folders.associate { it.name to it.xdId })
        }
        fun checkRawRoles(session: DatabaseSessionEmbedded): Map<String, String> =
            session.activeTransaction.query("select from Document").use { rows ->
                rows.entityStream().iterator().asSequence().associate { entity ->
                    val document = entity as EntityImpl
                    val roles = document.rawEntries.filter { it.key in AGGREGATION_ROLES && it.value.exists() }
                        .associate { it.key to it.value.value }
                    assertEquals(AGGREGATION_ROLES, roles)
                    assertNotNull(document.getProperty<String>("name")) to document.identity.toString()
                }
            }

        start(OPEN_EXISTING) { assertOwnership(it, before) }
        val originalRecords = readDisk(block = ::checkRawRoles)
        assertEquals(before.keys, originalRecords.keys)

        val executions = mutableListOf<String>()
        val injected = IllegalStateException("fail after observing the new folder and both child lists")
        val (folderLink, childrenLink) = aggregation(requiredOne("Document", "folder"), zeroOrMany("Folder", "documents"))
        var failAfterObserving = true
        val move = MigrationScript("move-document") {
            executions += "move-document"
            val document = rows("Document").single { it.requireText("name") == "moving" }
            val folder = rows("Folder").single { it.requireText("name") == "right" }
            document.setLink(folderLink, folder)
        }
        val observe = MigrationScript("observe-folder-move") {
            executions += "observe-folder-move"
            assertEquals(after, rows("Document").associate {
                it.requireText("name") to it.linkedRow(folderLink)?.requireText("name")
            })
            assertEquals(childrenByFolder(after), rows("Folder").associate { folder ->
                folder.requireText("name") to folder.linkedRows(childrenLink).map { it.requireText("name") }.toSet()
            })
            if (failAfterObserving) throw injected
        }
        val catalog = listOf(move, observe)
        val scripts = ScalarMigrationScripts(catalog)
        val attempt = listOf("move-document", "observe-folder-move")
        fun checkPersisted(pending: List<String>) = readDisk { session ->
            assertEquals(originalRecords, checkRawRoles(session))
            val state = scripts.readState(session)
            assertEquals(pending, state.pendingIds)
        }

        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(generateSequence(failed) { it.cause }.any { it === injected }, "The observer must see the real pending folder move")
        assertEquals(attempt, executions)
        checkPersisted(attempt)
        start(OPEN_EXISTING) { assertOwnership(it, before) }

        failAfterObserving = false
        start(OPEN_EXISTING, catalog) { assertOwnership(it, after) }
        assertEquals(attempt + attempt, executions)
        start(OPEN_EXISTING, catalog) { assertOwnership(it, after) }
        assertUnpublished()
        checkPersisted(emptyList())
        assertEquals(attempt + attempt, executions, "Reopen must not replay the committed folder move or observer")
    }

    @Test
    fun bindsOverriddenLinkToItsOwnBagWithInheritedAndBooleanScalars() = isolated(directIndex = true) {
        install(BaseTask, SpecialTask, Reviewer)
        val indexName = "SpecialTask_active_counter_out_SpecialTask__approver_link"
        val id = start(CREATE_ONLY) { store ->
            store.transactional {
                val person = Reviewer.new { name = "Sam" }
                BaseTask.new { counter = 9; owner = person }
                SpecialTask.new { counter = 9; active = true; owner = person }.xdId
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val person = Reviewer.all().toList().single()
                GremlinQueryCollector.withCollection {
                    val before = GremlinQueryCollector.snapshot()
                    val matches = SpecialTask.filter {
                        (it.owner eq person) and (it.counter eq 9L) and (it.active eq true)
                    }.toList()
                    assertEquals(listOf(id), matches.map { it.xdId })
                    assertEquals(1, GremlinQueryCollector.countSince(before) { it == "NativeLinkIndex($indexName)" })
                }
            }
        }
        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName))
            assertEquals(listOf("counter", "active", "out_SpecialTask__approver_link by value"), index.definition.fieldsToIndex)
            assertNotNull(session.schema.getClass("BaseTask__owner_link"))
            assertNotNull(session.schema.getClass("SpecialTask__approver_link"))
            assertEquals("BaseTask", session.schema.getClass("BaseTask").getProperty("out_BaseTask__owner_link").ownerClass.name)
            assertEquals("SpecialTask", session.schema.getClass("SpecialTask").getProperty("out_SpecialTask__approver_link").ownerClass.name)
        }
    }

    @Test
    fun buildsBothAggregationIndexesOnPopulatedDataThenMovesAChildWithoutRebuilding() = isolated(directIndex = true) {
        install(Folder, Document)
        val id = start(CREATE_ONLY) { store ->
            store.transactional {
                val source = Folder.new { name = "left" }
                Folder.new { name = "right" }
                Document.new { name = "plan"; folder = source }.xdId
            }
        }
        install(IndexedFolder, IndexedDocument)
        val childIndex = "Document_name_out_Document__folder_link_unique"
        val parentIndex = "Folder_out_Folder__documents_link"
        fun assertOwnership(store: TransientEntityStoreImpl, expected: String) = store.transactional(readonly = true) {
            val folders = IndexedFolder.all().toList()
            val document = IndexedDocument.all().toList().single()
            assertEquals(id, document.xdId)
            assertEquals(expected, document.folder.name)
            GremlinQueryCollector.withCollection {
                val before = GremlinQueryCollector.snapshot()
                for (owner in folders) {
                    val matching = IndexedDocument.filter { (it.folder eq owner) and (it.name eq "plan") }.toList()
                    assertEquals(if (owner.name == expected) listOf(document) else emptyList(), matching)
                    assertEquals(matching, owner.documents.toList())
                }
                assertEquals(2, GremlinQueryCollector.countSince(before) { it == "NativeLinkIndex($childIndex)" })
            }
        }
        fun backingIds() = readDisk { session ->
            listOf(childIndex, parentIndex).map {
                assertNotNull(session.sharedContext.indexManager.getIndex(session, it)).indexId
            }
        }
        start(MIGRATE_EXISTING) { assertOwnership(it, "left") }
        val installed = backingIds()
        val move = MigrationScript("move-indexed-child") {
            val (folder, documents) = aggregation(requiredOne("Document", "folder"), zeroOrMany("Folder", "documents"))
            val destination = rows("Folder").single { it.requireText("name") == "right" }
            val document = rows("Document").single()
            document.setLink(folder, destination)
            assertEquals(document.localId, destination.linkedRows(documents).single().localId)
        }
        start(OPEN_EXISTING, listOf(move)) { assertOwnership(it, "right") }
        start(OPEN_EXISTING, listOf(move)) { assertOwnership(it, "right") }
        assertEquals(installed, backingIds())
    }

    @Test
    fun buildsNativeIndexAfterOperationLocalLinksAndRecoversWithoutReplay() = isolated(directIndex = true) {
        val link = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val nativeName = "Issue_out_Issue__reviewer_link_scope_unique"
        val retry = "local-retry"
        val cold = "local-cold"
        val seeds = mapOf(retry to listOf(1, 1, 2), cold to listOf(5, 6))
        val attempt = listOf("locally-set-reviewers", "observe-local-reviewers")
        fun catalog(executions: MutableList<String>) = listOf(
            MigrationScript(attempt[0]) {
                executions += attempt[0]
                val reviewer = rows("Reviewer").single()
                for (issue in rows("Issue")) {
                    assertNull(issue.linkedRow(link))
                    issue.setLink(link, reviewer)
                }
            },
            MigrationScript(attempt[1]) {
                executions += attempt[1]
                for (issue in rows("Issue")) assertEquals("left", issue.linkedRow(link)?.requireText("name"))
            },
        )
        install(ScopeOnlyIssue, Reviewer)
        val identities = seeds.mapValues { (database, scopes) ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val reviewer = Reviewer.new { name = "left" }
                    scopes.map { scope -> ScopeOnlyIssue.new { this.scope = scope }.xdId } to reviewer.xdId
                }
            }
        }

        install(NativeIndexedIssue, Reviewer)
        val coldRuns = mutableListOf<String>()
        val coldCatalog = catalog(coldRuns)
        fun occupyIndex(occupied: Boolean) {
            withDiskMigrationTarget(base, cold, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
                target.withSession { session ->
                    if (occupied) session.schema.getClass("Issue").createIndex(
                        nativeName, "NOTUNIQUE", null, mapOf("ignoreNullValues" to false), *arrayOf("scope"),
                    )
                    else session.sharedContext.indexManager.dropIndex(session, nativeName)
                }
            }
        }
        occupyIndex(true)
        val conflict = rejectStart(MIGRATE_EXISTING, coldCatalog, cold)
        assertTrue(conflict.message.orEmpty().contains("Planned index catalog name is occupied"), "$conflict")
        assertTrue(coldRuns.isEmpty())
        val coldScripts = ScalarMigrationScripts(coldCatalog)
        readDisk(cold) { session ->
            val state = coldScripts.readState(session)
            assertEquals(attempt, state.pendingIds)
            assertNull(session.schema.getClass("Issue__reviewer_link"))
            assertNull(session.schema.getClass("Issue").getProperty("out_Issue__reviewer_link"))
        }
        occupyIndex(false)
        val runner = ScalarMigrationRunner(XdModel.captureMigrationDeclarations(), coldScripts, MIGRATE_EXISTING)
        withDiskMigrationTarget(base, cold, USER, PASSWORD, MIGRATE_EXISTING, assurances) {
            runner.commitMigration(it)
        }
        rejectStart(OPEN_EXISTING, coldCatalog, cold)
        occupyIndex(true)
        rejectStart(MIGRATE_EXISTING, coldCatalog, cold)
        readDisk(cold) { session ->
            val state = coldScripts.readState(session)
            assertTrue(state.pendingIds.isEmpty())
            assertTrue(session.schema.indexExists("Issue__reviewer_link_in_out_unique"))
        }
        occupyIndex(false)

        val retryRuns = mutableListOf<String>()
        val retryCatalog = catalog(retryRuns)
        val duplicate = assertIs<UniqueIndexViolationException>(
            rejectStart(MIGRATE_EXISTING, retryCatalog, retry),
        )
        assertEquals("reviewer", duplicate.propertyName)
        assertEquals(nativeName, assertIs<RecordDuplicatedException>(duplicate.cause).indexName)
        assertEquals(attempt, retryRuns)
        readDisk(retry) { session ->
            val state = ScalarMigrationScripts(retryCatalog).readState(session)
            assertTrue(state.pendingIds.isEmpty())
            assertNull(session.sharedContext.indexManager.getIndex(session, nativeName))
        }
        rejectStart(OPEN_EXISTING, retryCatalog, retry)

        install(UnindexedNativeIssue, Reviewer)
        val (retryIssues, retryReviewer) = identities.getValue(retry)
        start(OPEN_EXISTING, retryCatalog, retry) { store ->
            store.transactional {
                val issues = UnindexedNativeIssue.all().toList().associateBy { it.xdId }
                assertEquals(retryIssues.toSet(), issues.keys)
                assertEquals(listOf(1, 1, 2), retryIssues.map { issues.getValue(it).scope })
                assertTrue(issues.values.all { it.reviewer?.xdId == retryReviewer })
                issues.getValue(retryIssues[1]).scope = 3
            }
        }

        install(NativeIndexedIssue, Reviewer)
        for ((database, scripts) in mapOf(retry to retryCatalog, cold to coldCatalog)) {
            val (issues, reviewer) = identities.getValue(database)
            val scopes = if (database == retry) listOf(1, 3, 2) else seeds.getValue(cold)
            for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
                start(mode, scripts, database) { store ->
                    for ((scope, id) in scopes.zip(issues)) assertNativeHits(store, nativeName, "left", scope, setOf(id))
                    store.transactional { assertEquals(reviewer, Reviewer.all().toList().single().xdId) }
                }
            }
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(scripts).readState(session)
                assertTrue(state.pendingIds.isEmpty())
                val tx = session.activeTransaction
                val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, nativeName))
                val target = tx.query("select from Reviewer").use { rows ->
                    (rows.entityStream().iterator().asSequence().single() as EntityImpl).identity
                }
                for (scope in scopes) {
                    val issue = tx.query("select from Issue where scope = ?", scope).use { rows ->
                        (rows.entityStream().iterator().asSequence().single() as EntityImpl).identity
                    }
                    index.getRids(session, CompositeKey(scope, target)).use { assertEquals(listOf(issue), it.toList()) }
                }
            }
        }
        assertEquals(attempt, retryRuns)
        assertEquals(attempt, coldRuns)
        assertUnpublished()
    }

    @Test
    fun backfillsReviewersBeforeBuildingNativeIndexAndRecoversWithoutReplay() = isolated(directIndex = true) {
        val link = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val nativeName = "Issue_out_Issue__reviewer_link_scope_unique"
        val retry = "retry"
        val cold = "cold"
        val collision = "collision"
        val seeds = mapOf(retry to listOf(1, 1, 2), cold to listOf(5, 6), collision to listOf(7))
        val attempt = listOf("backfill-indexed-reviewer", "observe-indexed-reviewer", "check-index-scopes")
        fun catalog(executions: MutableList<String>) = listOf(
            MigrationScript(attempt[0]) {
                executions += attempt[0]
                val reviewer = rows("Reviewer").single()
                for (issue in rows("Issue")) issue.setLink(link, reviewer)
            },
            MigrationScript(attempt[1]) {
                executions += attempt[1]
                for (issue in rows("Issue")) assertEquals("left", issue.linkedRow(link)?.requireText("name"))
            },
            MigrationScript(attempt[2]) {
                executions += attempt[2]
                for (issue in rows("Issue")) assertTrue(assertNotNull(issue.value("scope", Int::class)) > 0)
            },
        )

        install(ScopeOnlyIssue, Reviewer)
        val identities = seeds.mapValues { (database, scopes) ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val reviewer = Reviewer.new { name = "left" }
                    scopes.map { scope -> ScopeOnlyIssue.new { this.scope = scope }.xdId } to reviewer.xdId
                }
            }
        }
        withDiskMigrationTarget(base, collision, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            target.withSession { session ->
                session.schema.getClass("Issue").createIndex(
                    nativeName, "NOTUNIQUE", null, mapOf("ignoreNullValues" to false), *arrayOf("scope"),
                )
            }
        }

        install(NativeIndexedIssue, Reviewer)
        val collisionRuns = mutableListOf<String>()
        val collisionCatalog = catalog(collisionRuns)
        val occupied = rejectStart(MIGRATE_EXISTING, collisionCatalog, collision)
        assertTrue(occupied.message.orEmpty().contains("Planned index catalog name is occupied"), "$occupied")
        assertTrue(collisionRuns.isEmpty())
        readDisk(collision) { session ->
            val state = ScalarMigrationScripts(collisionCatalog).readState(session)
            assertEquals(attempt, state.pendingIds)
            assertNull(session.schema.getClass("Issue__reviewer_link"))
            assertNull(session.schema.getClass("Issue").getProperty("out_Issue__reviewer_link"))
            val existing = assertNotNull(session.sharedContext.indexManager.getIndex(session, nativeName))
            assertEquals(listOf("scope"), existing.definition.fieldsToIndex)
        }

        val retryRuns = mutableListOf<String>()
        val retryCatalog = catalog(retryRuns)
        val duplicate = assertIs<UniqueIndexViolationException>(
            rejectStart(MIGRATE_EXISTING, retryCatalog, retry),
        )
        assertEquals("reviewer", duplicate.propertyName)
        assertEquals(nativeName, assertIs<RecordDuplicatedException>(duplicate.cause).indexName)
        assertEquals(attempt, retryRuns)
        readDisk(retry) { session ->
            val state = ScalarMigrationScripts(retryCatalog).readState(session)
            assertTrue(state.pendingIds.isEmpty())
            assertNull(session.sharedContext.indexManager.getIndex(session, nativeName))
        }
        rejectStart(OPEN_EXISTING, retryCatalog, retry)

        install(UnindexedNativeIssue, Reviewer)
        val (retryIssues, retryReviewer) = identities.getValue(retry)
        start(OPEN_EXISTING, retryCatalog, retry) { store ->
            store.transactional {
                val issues = UnindexedNativeIssue.all().toList().associateBy { it.xdId }
                assertEquals(retryIssues.toSet(), issues.keys)
                assertEquals(listOf(1, 1, 2), retryIssues.map { issues.getValue(it).scope })
                assertTrue(issues.values.all { it.reviewer?.xdId == retryReviewer })
                issues.getValue(retryIssues[1]).scope = 3
            }
        }

        install(NativeIndexedIssue, Reviewer)
        val coldRuns = mutableListOf<String>()
        val coldCatalog = catalog(coldRuns)
        val coldScripts = ScalarMigrationScripts(coldCatalog)
        val runner = ScalarMigrationRunner(XdModel.captureMigrationDeclarations(), coldScripts, MIGRATE_EXISTING)
        withDiskMigrationTarget(base, cold, USER, PASSWORD, MIGRATE_EXISTING, assurances) {
            runner.commitMigration(it)
        }
        rejectStart(OPEN_EXISTING, coldCatalog, cold)
        readDisk(cold) { session ->
            val state = coldScripts.readState(session)
            assertTrue(state.pendingIds.isEmpty())
            assertNull(session.sharedContext.indexManager.getIndex(session, nativeName))
        }
        for ((database, scripts) in mapOf(retry to retryCatalog, cold to coldCatalog)) {
            val (issues, reviewer) = identities.getValue(database)
            val scopes = if (database == retry) listOf(1, 3, 2) else seeds.getValue(cold)
            for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
                start(mode, scripts, database) { store ->
                    for ((scope, id) in scopes.zip(issues)) assertNativeHits(store, nativeName, "left", scope, setOf(id))
                    store.transactional { assertEquals(reviewer, Reviewer.all().toList().single().xdId) }
                }
            }
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(scripts).readState(session)
                assertTrue(state.pendingIds.isEmpty())
            }
        }
        assertEquals(attempt, retryRuns)
        assertEquals(attempt, coldRuns)
        assertUnpublished()
    }

    @Test
    fun indexesInstalledLinkAndScopeEditsTogetherAfterCommit() = isolated(directIndex = true) {
        install(UnindexedNativeIssue, Reviewer)
        val id = start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                Reviewer.new { name = "Sam" }
                UnindexedNativeIssue.new { reviewer = kai; scope = 1 }
                UnindexedNativeIssue.new { reviewer = kai; scope = 1 }.xdId
            }
        }
        install(NativeIndexedIssue, Reviewer)
        val scripts = listOf(MigrationScript("fix-both-components") {
            val issue = rows("Issue").maxBy { it.localId }
            val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
            assertEquals("Kai", issue.linkedRow(reviewer)?.requireText("name"))
            issue.writeValue("scope", Int::class, 2)
            issue.setLink(reviewer, rows("Reviewer").single { it.requireText("name") == "Sam" })
        })
        val index = "Issue_out_Issue__reviewer_link_scope_unique"
        for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
            start(mode, scripts) { store ->
                assertNativeHits(store, index, "Sam", 2, setOf(id))
                assertNativeHits(store, index, "Kai", 2, emptySet())
                assertNativeHits(store, index, "Sam", 1, emptySet())
            }
        }
    }

    @Test
    fun commitsScopeCleanupBeforeNativeBuildAndDoesNotReplayOnRetry() = isolated(directIndex = true) {
        val nativeName = "Issue_out_Issue__reviewer_link_scope_unique"
        install(UnindexedNativeIssue, Reviewer)
        val (issueIds, reviewerId) = start(CREATE_ONLY) { store ->
            store.transactional {
                val reviewer = Reviewer.new { name = "left" }
                List(3) { UnindexedNativeIssue.new { this.reviewer = reviewer; scope = 1 }.xdId } to reviewer.xdId
            }
        }
        var executions = 0
        val cleanup = MigrationScript("deduplicate-issue-scope") {
            executions++
            val issues = rows("Issue").sortedBy { it.localId }
            assertEquals(listOf(1, 1, 1), issues.map { it.value("scope", Int::class) })
            issues.first().writeValue("scope", Int::class, 2)
        }
        val catalog = listOf(cleanup)
        install(NativeIndexedIssue, Reviewer)

        val ordinary = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(nativeName in ordinary.message.orEmpty(), "$ordinary")
        assertEquals(0, executions)

        val wrongField = MigrationScript("write-undeclared-reviewer-field") {
            rows("Issue").first().writeValue("scope", Int::class, 99)
            rows("Reviewer").single().writeText("notDeclared", "unexpected")
        }
        val wrongFieldFailure = rejectStart(MIGRATE_EXISTING, listOf(wrongField))
        assertTrue(wrongFieldFailure.message.orEmpty().contains("Not an approved application field: Reviewer.notDeclared"),
            "$wrongFieldFailure")

        val buildFailed = assertIs<UniqueIndexViolationException>(
            rejectStart(MIGRATE_EXISTING, catalog),
        )
        assertEquals("Issue", buildFailed.type)
        assertEquals("reviewer", buildFailed.propertyName)
        assertEquals(nativeName, assertIs<RecordDuplicatedException>(buildFailed.cause).indexName)
        assertEquals(1, executions)
        readDisk { session ->
            val state = ScalarMigrationScripts(catalog + wrongField).readState(session)
            assertEquals(listOf("write-undeclared-reviewer-field"), state.pendingIds)
            assertNull(session.sharedContext.indexManager.getIndex(session, nativeName))
        }
        val unavailable = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(nativeName in unavailable.message.orEmpty(), "$unavailable")

        install(UnindexedNativeIssue, Reviewer)
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val byId = UnindexedNativeIssue.all().toList().associateBy { it.xdId }
                assertEquals(issueIds.toSet(), byId.keys)
                assertEquals(listOf(2, 1, 1), issueIds.map { byId.getValue(it).scope })
                assertTrue(byId.values.all { it.reviewer?.xdId == reviewerId && it.reviewer?.name == "left" })
                byId.getValue(issueIds[1]).scope = 3
            }
        }

        install(NativeIndexedIssue, Reviewer)
        fun assertInstalled(store: TransientEntityStoreImpl, scopes: List<Int>) {
            for ((scope, id) in scopes.zip(issueIds)) {
                assertNativeHits(store, nativeName, "left", scope, setOf(id))
            }
            store.transactional {
                assertEquals(issueIds.toSet(), NativeIndexedIssue.all().toList().mapTo(hashSetOf()) { it.xdId })
                assertEquals(reviewerId, Reviewer.all().toList().single().xdId)
            }
        }
        start(MIGRATE_EXISTING, catalog) { assertInstalled(it, listOf(2, 3, 1)) }
        var indexedWrites = 0
        val editInstalled = MigrationScript("edit-scope-with-installed-index") {
            indexedWrites++
            rows("Issue").single { it.value("scope", Int::class) == 2 }.writeValue("scope", Int::class, 4)
        }
        repeat(2) {
            start(OPEN_EXISTING, catalog + editInstalled) {
                assertInstalled(it, listOf(4, 3, 1))
                assertNativeHits(it, nativeName, "left", 2, emptySet())
            }
        }
        assertEquals(1, indexedWrites)
        assertEquals(1, executions)
        assertUnpublished()
    }

    @Test
    fun buildsTwoNativeIndexesAfterRequiredDataAndResumesAfterTheSecondFails() = isolated(directIndex = true) {
        val projectLink = directed(requiredOne("Issue", "project"), "Project")
        val reviewerIndex = "Issue_out_Issue__reviewer_link_scope_unique"
        val projectIndex = "Issue_out_Issue__project_link_scope_unique"
        install(ScheduledIndexIssueV1, Reviewer, IssueProject)
        val (originalIssues, originalReviewers, originalProject) = start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Reviewer.new { name = "left" }
                val right = Reviewer.new { name = "right" }
                val launch = IssueProject.new { name = "launch" }
                val alpha = ScheduledIndexIssueV1.new { name = "alpha"; reviewer = left }
                val beta = ScheduledIndexIssueV1.new { name = "beta"; reviewer = right }
                Triple(
                    mapOf("alpha" to alpha.xdId, "beta" to beta.xdId),
                    mapOf("left" to left.xdId, "right" to right.xdId),
                    launch.xdId,
                )
            }
        }

        install(ScheduledIndexIssueV2, Reviewer, IssueProject)
        var cleared = false
        val invalid = MigrationScript("clear-modified-required-scope") {
            val target = rows("Project").single()
            for (issue in rows("Issue")) {
                issue.setLink(projectLink, target)
                issue.writeValue("scope", Int::class, 11)
            }
            rows("Issue").single { it.requireText("name") == "alpha" }.writeValue("scope", Int::class, null)
            cleared = true
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(invalid))
        assertTrue(cleared, "The modified scope must fail after the script ran: $failure")
        assertTrue(generateSequence(failure) { it.cause }.any { it.message.orEmpty().contains("scope") }, "$failure")
        readDisk { session ->
            assertEquals(listOf(invalid.id), ScalarMigrationScripts(listOf(invalid)).pendingIds(session))
            assertNull(session.schema.getClass("Issue__project_link"))
            assertNull(session.schema.getClass("Issue").getProperty("out_Issue__project_link"))
            assertNull(session.schema.getClass("Project").getProperty("in_Issue__project_link"))
            assertFalse(session.schema.indexExists("Issue__project_link_in_out_unique"))
            assertFalse(session.schema.indexExists(reviewerIndex))
            assertFalse(session.schema.indexExists(projectIndex))
            session.schema.getClass("Issue").getProperty("scope")?.let { assertFalse(it.isMandatory || it.isNotNull) }
            session.activeTransaction.query("select from Issue").use { rows ->
                assertTrue(rows.toList().all { it.getProperty<Int>("scope") == null })
            }
        }

        var backfillRuns = 0
        val backfill = MigrationScript("fill-project-and-scope") {
            backfillRuns++
            val target = rows("Project").single()
            for (issue in rows("Issue")) {
                issue.setLink(projectLink, target)
                issue.writeValue("scope", Int::class, 11)
            }
        }
        val catalog = listOf(backfill)
        val duplicate = assertIs<UniqueIndexViolationException>(rejectStart(MIGRATE_EXISTING, catalog))
        assertEquals("project", duplicate.propertyName)
        assertEquals(projectIndex, assertIs<RecordDuplicatedException>(duplicate.cause).indexName)
        assertEquals(1, backfillRuns)
        val firstPhysicalId = readDisk { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertTrue(state.pendingIds.isEmpty())
            val schema = session.schema
            val projectBag = schema.getClass("Issue").getProperty("out_Issue__project_link")
            assertEquals("1", projectBag.min)
            assertEquals("1", projectBag.max)
            assertTrue(projectBag.isMandatory && projectBag.isNotNull)
            val scope = schema.getClass("Issue").getProperty("scope")
            assertTrue(scope.isMandatory && scope.isNotNull)
            val tx = session.activeTransaction
            tx.query("select from Issue").use { rows ->
                val all = rows.entityStream().iterator().asSequence().map { it as EntityImpl }.toList()
                assertEquals(listOf(11, 11), all.map { it.getProperty<Int>("scope") })
                for (issue in all) {
                    val bag = issue.rawEntries.single { it.key == "out_Issue__project_link" && it.value.exists() }.value.value as LinkBag
                    assertEquals(1, bag.iterator().asSequence().count())
                }
            }
            assertNull(session.sharedContext.indexManager.getIndex(session, projectIndex))
            val earlier = assertNotNull(session.sharedContext.indexManager.getIndex(session, reviewerIndex))
            assertEquals(listOf("scope", "out_Issue__reviewer_link by value"), earlier.definition.fieldsToIndex)
            earlier.indexId
        }

        var repairRuns = 0
        val repair = MigrationScript("repair-duplicate-project-key") {
            repairRuns++
            val beta = rows("Issue").single { it.requireText("name") == "beta" }
            assertEquals(11, beta.value("scope", Int::class))
            assertEquals("launch", beta.linkedRow(projectLink)?.requireText("name"))
            beta.writeValue("scope", Int::class, 22)
        }
        val retryCatalog = catalog + repair
        val missingBacking = rejectStart(OPEN_EXISTING, retryCatalog)
        assertTrue(projectIndex in missingBacking.message.orEmpty(), "$missingBacking")
        assertEquals(0, repairRuns)
        readDisk { session ->
            assertEquals(listOf("repair-duplicate-project-key"), ScalarMigrationScripts(retryCatalog).pendingIds(session))
            assertFalse(session.schema.indexExists(projectIndex))
        }

        fun assertInstalled(store: TransientEntityStoreImpl, alphaScope: Int) = store.transactional(readonly = true) {
            val issues = ScheduledIndexIssueV2.all().toList()
            val reviewers = Reviewer.all().toList().associateBy { it.name }
            val project = IssueProject.all().toList().single()
            assertEquals(originalIssues, issues.associate { it.name to it.xdId })
            assertEquals(originalReviewers, reviewers.mapValues { it.value.xdId })
            assertEquals(originalProject, project.xdId)
            val scopes = mapOf("alpha" to alphaScope, "beta" to 22)
            val reviewerNames = mapOf("alpha" to "left", "beta" to "right")
            assertEquals(scopes, issues.associate { it.name to it.scope })
            assertEquals(reviewerNames, issues.associate { it.name to it.reviewer?.name })
            assertTrue(issues.all { it.project.xdId == originalProject })
            GremlinQueryCollector.withCollection {
                for ((name, scope) in scopes) {
                    val reviewer = reviewers.getValue(reviewerNames.getValue(name))
                    val id = originalIssues.getValue(name)
                    val reviewerStart = GremlinQueryCollector.snapshot()
                    assertEquals(listOf(id), ScheduledIndexIssueV2.filter { (it.reviewer eq reviewer) and (it.scope eq scope) }
                        .toList().map { it.xdId })
                    assertEquals(1, GremlinQueryCollector.countSince(reviewerStart) { it == "NativeLinkIndex($reviewerIndex)" })
                    val projectStart = GremlinQueryCollector.snapshot()
                    assertEquals(listOf(id), ScheduledIndexIssueV2.filter { (it.project eq project) and (it.scope eq scope) }
                        .toList().map { it.xdId })
                    assertEquals(1, GremlinQueryCollector.countSince(projectStart) { it == "NativeLinkIndex($projectIndex)" })
                }
            }
        }
        start(MIGRATE_EXISTING, retryCatalog) { assertInstalled(it, alphaScope = 11) }
        var ordinaryRuns = 0
        val ordinary = MigrationScript("edit-scope-with-both-indexes") {
            ordinaryRuns++
            rows("Issue").single { it.requireText("name") == "alpha" }.writeValue("scope", Int::class, 33)
        }
        val completed = retryCatalog + ordinary
        repeat(2) { start(OPEN_EXISTING, completed) { assertInstalled(it, alphaScope = 33) } }
        readDisk { session ->
            val state = ScalarMigrationScripts(completed).readState(session)
            assertTrue(state.pendingIds.isEmpty())
            val manager = session.sharedContext.indexManager
            assertEquals(firstPhysicalId, assertNotNull(manager.getIndex(session, reviewerIndex)).indexId)
            val installed = assertNotNull(manager.getIndex(session, projectIndex))
            assertEquals(listOf("scope", "out_Issue__project_link by value"), installed.definition.fieldsToIndex)
        }
        assertEquals(1, backfillRuns)
        assertEquals(1, repairRuns)
        assertEquals(1, ordinaryRuns)
        assertUnpublished()
    }

    @Test
    fun retainsInstalledIndexAcrossRequirednessChangesAndTracksBothEdits() = isolated(directIndex = true) {
        val link = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val indexName = "Issue_out_Issue__reviewer_link_scope_unique"
        fun physicalId() = readDisk { session ->
            assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName)).indexId
        }
        install(NativeIndexedIssue, Reviewer)
        val issueId = start(CREATE_ONLY) { store ->
            store.transactional {
                Reviewer.new { name = "Kai" }
                NativeIndexedIssue.new { scope = 9 }.xdId
            }
        }
        val originalId = physicalId()
        val fill = MigrationScript("fill-before-tightening") {
            val issue = rows("Issue").single()
            assertNull(issue.linkedRow(link))
            issue.setLink(link, rows("Reviewer").single())
        }
        install(RequiredIndexedIssue, Reviewer)
        start(OPEN_EXISTING, listOf(fill)) { store ->
            store.transactional(readonly = true) {
                val kai = Reviewer.all().toList().single()
                val byKey = RequiredIndexedIssue.filter { (it.reviewer eq kai) and (it.scope eq 9) }.toList().single()
                assertEquals(issueId, byKey.xdId)
                assertEquals(kai.xdId, byKey.reviewer.xdId)
            }
        }
        assertEquals(originalId, physicalId())
        readDisk { session ->
            val field = session.schema.getClass("Issue").getProperty("out_Issue__reviewer_link")
            assertTrue(field.isMandatory && field.isNotNull && field.min == "1")
        }

        install(NativeIndexedIssue, Reviewer)
        val clear = MigrationScript("release-reviewer") {
            val issue = rows("Issue").single()
            assertEquals("Kai", issue.linkedRow(link)?.requireText("name"))
            issue.setLink(link, null)
        }
        repeat(2) {
            start(OPEN_EXISTING, listOf(fill, clear)) { store ->
                assertNativeHits(store, indexName, "Kai", 9, emptySet())
                store.transactional { assertNull(NativeIndexedIssue.all().toList().single().reviewer) }
            }
        }
        assertEquals(originalId, physicalId())
        readDisk { session ->
            val field = session.schema.getClass("Issue").getProperty("out_Issue__reviewer_link")
            assertTrue(!field.isMandatory && !field.isNotNull && field.min == "0")
        }
    }

    @Test
    fun retainsNonuniqueNativeIndexWhileClearingAndRequiringItsScalarComponent() = isolated(directIndex = true) {
        val indexName = "Issue_out_Issue__reviewer_link_projectCode"
        install(RequiredIndexedProjectCodeIssue, Reviewer)
        val issueIds = start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                val moving = RequiredIndexedProjectCodeIssue.new { name = "moving"; reviewer = kai; projectCode = "old" }
                val untouched = RequiredIndexedProjectCodeIssue.new { name = "untouched"; reviewer = kai; projectCode = "keep" }
                listOf(moving.xdId, untouched.xdId)
            }
        }
        val (originalIndex, originalRids) = readDisk { session ->
            assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName)).indexId to namedNativeRids(session, "Issue")
        }

        fun assertPersisted(code: String?, required: Boolean, catalog: List<MigrationScript>, pending: List<String>) =
            readDisk { session ->
                val state = ScalarMigrationScripts(catalog).readState(session)
                assertEquals(pending, state.pendingIds)
                val property = session.schema.getClass("Issue").getProperty("projectCode")
                assertEquals(required, property.isMandatory)
                assertEquals(required, property.isNotNull)
                val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName))
                assertEquals(originalIndex, index.indexId)
                assertEquals("NOTUNIQUE", index.type)
                assertEquals(originalRids, namedNativeRids(session, "Issue"))
                session.activeTransaction.query("select name, projectCode from Issue").use { rows ->
                    assertEquals(mapOf("moving" to code, "untouched" to "keep"), rows.toList().associate {
                        assertNotNull(it.getProperty<String>("name")) to it.getProperty<String>("projectCode")
                    })
                }
                val reviewer = namedNativeRids(session, "Reviewer").getValue("Kai")
                for (key in listOf(null, "old", "filled", "keep")) {
                    val expected = when (key) {
                        code -> listOf(originalRids.getValue("moving"))
                        "keep" -> listOf(originalRids.getValue("untouched"))
                        else -> emptyList()
                    }
                    index.getRids(session, CompositeKey(key, reviewer)).use { assertEquals(expected, it.toList(), "$key") }
                }
            }

        val abort = IllegalStateException("R09 abort after editing the indexed scalar")
        var fail = true
        var clears = 0
        val clear = MigrationScript("clear-indexed-project-code") {
            val row = rows("Issue").single { it.requireText("name") == "moving" }
            assertEquals("old", row.requireText("projectCode"))
            row.writeText("projectCode", null)
            assertNull(row.text("projectCode"))
            clears++
            if (fail) throw abort
        }
        val optionalCatalog = listOf(clear)
        install(OptionalIndexedProjectCodeIssue, Reviewer)
        assertSame(abort, rejectStart(OPEN_EXISTING, optionalCatalog))
        assertPersisted("old", required = true, optionalCatalog, listOf(clear.id))

        fail = false
        repeat(2) {
            start(OPEN_EXISTING, optionalCatalog) { store ->
                store.transactional {
                    val issues = OptionalIndexedProjectCodeIssue.all().toList().associateBy { it.name }
                    assertEquals(issueIds, listOf(issues.getValue("moving").xdId, issues.getValue("untouched").xdId))
                    assertNull(issues.getValue("moving").projectCode)
                    assertEquals("keep", issues.getValue("untouched").projectCode)
                }
            }
        }
        assertPersisted(null, required = false, optionalCatalog, emptyList())

        var fills = 0
        val fill = MigrationScript("fill-indexed-project-code") {
            val row = rows("Issue").single { it.requireText("name") == "moving" }
            assertNull(row.text("projectCode"))
            row.writeText("projectCode", "filled")
            assertEquals("filled", row.requireText("projectCode"))
            fills++
            if (fail) throw abort
        }
        val requiredCatalog = optionalCatalog + fill
        install(RequiredIndexedProjectCodeIssue, Reviewer)
        fail = true
        assertSame(abort, rejectStart(OPEN_EXISTING, requiredCatalog))
        assertPersisted(null, required = false, requiredCatalog, listOf(fill.id))

        fail = false
        repeat(2) {
            start(OPEN_EXISTING, requiredCatalog) { store ->
                store.transactional(readonly = true) {
                    val kai = Reviewer.all().toList().single()
                    assertExactNativeRoute(indexName, setOf(issueIds[0])) {
                        RequiredIndexedProjectCodeIssue.filter { (it.reviewer eq kai) and (it.projectCode eq "filled") }
                            .toList().map { it.xdId }
                    }
                    assertEquals(mapOf("moving" to "filled", "untouched" to "keep"),
                        RequiredIndexedProjectCodeIssue.all().toList().associate { it.name to it.projectCode })
                }
            }
        }
        assertPersisted("filled", required = true, requiredCatalog, emptyList())
        assertEquals(2, clears)
        assertEquals(2, fills)
        assertUnpublished()
    }

    @Test
    fun validatesModifiedInheritedNativeUniqueComponentsBeforeCommit() = isolated {
        val indexName = "Bug_code_out_Task__reviewer_link_unique"
        val original = mapOf("base" to null, "feature" to null, "bug" to "present", "critical" to null)
        val corrected = original + mapOf("bug" to "updated", "critical" to "urgent")
        install(IndexedCodeTask, IndexedCodeFeature, UnindexedCodeBug, UnindexedCodeCriticalBug, Reviewer)
        val ids = start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                val sam = Reviewer.new { name = "Sam" }
                IndexedCodeTask.new { name = "base" }
                IndexedCodeFeature.new { name = "feature" }
                UnindexedCodeBug.new { name = "bug"; code = "present"; reviewer = kai }
                UnindexedCodeCriticalBug.new { name = "critical"; reviewer = sam }
                IndexedCodeTask.all().toList().associate { it.name to it.xdId }
            }
        }
        fun checkCodes(session: DatabaseSessionEmbedded, expected: Map<String, String?>) {
            val code = session.schema.getClass("Task").getProperty("code")
            assertFalse(code.isMandatory || code.isNotNull)
            session.activeTransaction.query("select name, code from Task").use { rows ->
                assertEquals(expected, rows.toList().associate {
                    assertNotNull(it.getProperty<String>("name")) to it.getProperty<String>("code")
                })
            }
        }
        install(IndexedCodeTask, IndexedCodeFeature, IndexedCodeBug, IndexedCodeCriticalBug, Reviewer)
        var writes = 0
        val backfill = MigrationScript("fill-inherited-bug-code") {
            val bugs = rows("Bug").associateBy { it.requireText("name") }
            assertEquals(setOf("bug", "critical"), bugs.keys)
            bugs.getValue("bug").writeText("code", "updated")
            bugs.getValue("critical").writeText("code", "")
            writes++
        }
        rejectStart(MIGRATE_EXISTING, listOf(backfill))
        assertEquals(1, writes)
        readDisk { session ->
            assertFalse(session.schema.indexExists(indexName))
            checkCodes(session, original)
            assertEquals(listOf(backfill.id), ScalarMigrationScripts(listOf(backfill)).pendingIds(session))
        }
        val repair = MigrationScript("repair-empty-critical-code") {
            val critical = rows("CriticalBug").single()
            assertEquals("", critical.text("code"))
            critical.writeText("code", "urgent")
        }
        val catalog = listOf(backfill, repair)
        fun assertReopens(mode: DiskStartupMode) = start(mode, catalog) { store ->
            store.transactional(readonly = true) {
                val tasks = IndexedCodeTask.all().toList()
                assertEquals(corrected, tasks.associate { it.name to it.code })
                assertEquals(ids, tasks.associate { it.name to it.xdId })
            }
        }
        fun checkIndex(session: DatabaseSessionEmbedded) = run {
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName))
            val tasks = namedNativeRids(session, "Task")
            val reviewers = namedNativeRids(session, "Reviewer")
            for ((task, reviewer) in mapOf("bug" to "Kai", "critical" to "Sam")) {
                val target = reviewers.getValue(reviewer)
                index.getRids(session, CompositeKey(corrected.getValue(task), target)).use {
                    assertEquals(listOf(tasks.getValue(task)), it.toList())
                }
                for (stale in listOf(null, "", "present")) index.getRids(session, CompositeKey(stale, target)).use {
                    assertFalse(it.iterator().hasNext())
                }
            }
            index.indexId
        }
        assertReopens(MIGRATE_EXISTING)
        val indexId = readDisk { session ->
            assertTrue(ScalarMigrationScripts(catalog).pendingIds(session).isEmpty())
            checkIndex(session)
        }
        assertReopens(OPEN_EXISTING)

        for ((type, invalid) in listOf("Bug" to null, "CriticalBug" to "")) {
            var ran = false
            val erase = MigrationScript("erase-$type-code") {
                val row = rows(type, includeDescendants = false).single()
                ran = true
                row.writeText("code", invalid)
            }
            val edits = catalog + erase
            rejectStart(OPEN_EXISTING, edits)
            assertTrue(ran)
            readDisk { session ->
                checkCodes(session, corrected)
                assertEquals(listOf(erase.id), ScalarMigrationScripts(edits).pendingIds(session))
                assertEquals(indexId, checkIndex(session))
            }
        }
        val code = MigrationIntermediateScalar("Task", "code", String::class)
        val invalidProducer = MigrationScript("produce-empty-code", produces = code) {
            rows("CriticalBug").single().writeIntermediate(code, "")
        }
        val invalid = rejectStart(OPEN_EXISTING, catalog + invalidProducer)
        assertTrue(invalid.message.orEmpty().contains("CriticalBug.code"), invalid.toString())
        assertReopens(OPEN_EXISTING)
        assertEquals(2, writes)
    }

    @Test
    fun nativeUniqueInheritedComponentsAreRequiredForBugDescendantsOnlyAtRuntime() = isolated {
        install(IndexedCodeTask, IndexedCodeFeature, IndexedCodeBug, IndexedCodeCriticalBug, Reviewer)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                val sam = Reviewer.new { name = "Sam" }
                IndexedCodeTask.new { name = "base" }
                IndexedCodeFeature.new { name = "feature" }
                IndexedCodeBug.new { name = "bug"; code = "present"; reviewer = kai }
                IndexedCodeCriticalBug.new { name = "critical"; code = "urgent"; reviewer = sam }
            }
            fun assertMissingCode(create: () -> Unit) {
                val failure = assertFailsWith<ConstraintsValidationException> { store.transactional { create() } }
                assertTrue(failure.causes.filterIsInstance<NullPropertyException>().any { it.propertyName == "code" }, "$failure")
            }
            fun reviewer(name: String) = Reviewer.all().toList().single { it.name == name }
            assertMissingCode { IndexedCodeBug.new { name = "invalid-bug"; reviewer = reviewer("Kai") } }
            assertMissingCode { IndexedCodeCriticalBug.new { name = "invalid-critical"; reviewer = reviewer("Sam") } }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(mapOf("base" to null, "feature" to null, "bug" to "present", "critical" to "urgent"),
                    IndexedCodeTask.all().toList().associate { it.name to it.code })
            }
        }
    }

    @Test
    fun inheritedScalarIndexAndLinkFirstUniqueConstraintKeepTheirOwnScopesOnReopen() = isolated {
        install(IndexedCodeTask, PinnedCodeBug, Reviewer)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                val sam = Reviewer.new { name = "Sam" }
                IndexedCodeTask.new { name = "base"; code = "one"; reviewer = kai }
                PinnedCodeBug.new { name = "first"; code = "one"; reviewer = kai }
                PinnedCodeBug.new { name = "second"; code = "one"; reviewer = sam }
            }
        }
        start(OPEN_EXISTING) { store ->
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional {
                    val kai = Reviewer.all().toList().single { it.name == "Kai" }
                    PinnedCodeBug.new { name = "duplicate"; code = "one"; reviewer = kai }
                }
            }
            val duplicate = assertIs<UniqueIndexViolationException>(failure.causes.single())
            assertEquals("Priority_Bug", duplicate.type)
            assertEquals("reviewer", duplicate.propertyName)
        }
        readDisk { session ->
            val tasks = namedNativeRids(session, "Task")
            assertEquals(setOf("base", "first", "second"), tasks.keys)
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, "Priority_Bug_code"))
            index.getRids(session, "one").use {
                assertEquals(setOf(tasks.getValue("first"), tasks.getValue("second")), it.toList().toSet())
            }
        }
    }

    @Test
    fun explicitlyPreparesAPopulatedNativeCompositeWithoutProvisioningOnNormalOpen() = isolated(directIndex = true) {
        val nativeName = "Issue_out_Issue__reviewer_link_scope_unique"
        install(UnindexedNativeIssue, Reviewer)
        val (original, reviewers, unlinked) = start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Reviewer.new { name = "left" }
                val right = Reviewer.new { name = "right" }
                val linked = listOf(left to 1, left to 2, right to 1).associate { (target, key) ->
                    (target.name to key) to UnindexedNativeIssue.new { reviewer = target; scope = key }.xdId
                }
                Triple(linked, mapOf("left" to left.xdId, "right" to right.xdId), UnindexedNativeIssue.new { scope = 3 }.xdId)
            }
        }

        install(NativeIndexedIssue, Reviewer)
        val absent = rejectStart(MIGRATE_EXISTING, databaseName = "notcreated")
        assertTrue(absent.message.orEmpty().contains("exact DISK target is absent"), "$absent")
        assertFalse(Files.exists(base.resolve("notcreated")))
        val ordinary = rejectStart(OPEN_EXISTING)
        assertTrue(nativeName in ordinary.message.orEmpty(), "$ordinary")
        val pending = MigrationScript("must-not-run-with-missing-backing") { error("Unexpected pending script execution") }
        val refusal = rejectStart(OPEN_EXISTING, listOf(pending))
        assertTrue(nativeName in refusal.message.orEmpty(), "$refusal")
        readDisk { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, nativeName))
            assertEquals(listOf("must-not-run-with-missing-backing"), ScalarMigrationScripts(listOf(pending)).readState(session).pendingIds)
        }

        val inserted = start(MIGRATE_EXISTING) { store ->
            for ((key, id) in original) assertNativeHits(store, nativeName, key.first, key.second, setOf(id))
            store.transactional {
                val issues = NativeIndexedIssue.all().toList().associateBy { it.xdId }
                assertEquals(original.values.toSet() + unlinked, issues.keys)
                assertNull(issues.getValue(unlinked).reviewer)
                val right = Reviewer.all().toList().single { it.name == "right" }
                val inserted = NativeIndexedIssue.new { reviewer = right; scope = 2 }
                issues.getValue(original.getValue("left" to 1)).reviewer = null
                inserted.xdId
            }
        }
        val expected = original - ("left" to 1) + (("right" to 2) to inserted)
        val cleared = original.getValue("left" to 1)
        for (mode in listOf(MIGRATE_EXISTING, OPEN_EXISTING)) {
            start(mode) { store ->
                assertNativeHits(store, nativeName, "left", 1, emptySet())
                for ((key, id) in expected) assertNativeHits(store, nativeName, key.first, key.second, setOf(id))
                store.transactional {
                    val issues = NativeIndexedIssue.all().toList().associateBy { it.xdId }
                    assertEquals(original.values.toSet() + unlinked + inserted, issues.keys)
                    assertNull(issues.getValue(cleared).reviewer)
                    assertNull(issues.getValue(unlinked).reviewer)
                    assertEquals(reviewers, Reviewer.all().toList().associate { it.name to it.xdId })
                }
            }
        }
        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, nativeName))
            assertEquals("UNIQUE", index.type)
            assertEquals(listOf("scope", "out_Issue__reviewer_link by value"), index.definition.fieldsToIndex)
            assertFalse(index.definition.isNullValuesIgnored)
        }
        assertUnpublished()
    }

    @Test
    fun usesNativeSingleAndTwoLinkKeysAcrossWritesRollbackAndReopen() = isolated(directIndex = true) {
        install(NativePeopleSkillIssue, Reviewer, IssueProject)
        val pairIndex = "Issue_out_Issue__person_link_out_Issue__skill_link_unique"
        val tagIndex = "Issue_out_Issue__tag_link_unique"
        val (alpha, beta) = start(CREATE_ONLY) { store ->
            store.transactional {
                val person = Reviewer.new { name = "person" }
                Reviewer.new { name = "alternate" }
                val red = IssueProject.new { name = "red" }
                val blue = IssueProject.new { name = "blue" }
                IssueProject.new { name = "green" }
                val firstTag = Reviewer.new { name = "first-tag" }
                val secondTag = Reviewer.new { name = "second-tag" }
                Reviewer.new { name = "spare-tag" }
                NativePeopleSkillIssue.new { name = "alpha"; this.person = person; skill = red; tag = firstTag }.xdId to
                    NativePeopleSkillIssue.new { name = "beta"; this.person = person; skill = blue; tag = secondTag }.xdId
            }
        }
        fun assertDuplicate(index: String, field: String, edit: () -> Unit) {
            val failure = assertFailsWith<ConstraintsValidationException>(block = edit)
            val duplicate = assertIs<UniqueIndexViolationException>(failure.causes.single())
            assertEquals("Issue", duplicate.type)
            assertEquals(field, duplicate.propertyName)
            assertTrue(index in duplicate.displayMessage, "$duplicate")
        }
        start(OPEN_EXISTING) { store ->
            fun findPerson(name: String) = Reviewer.all().toList().single { it.name == name }
            fun findSkill(name: String) = IssueProject.all().toList().single { it.name == name }
            fun findIssue(name: String) = NativePeopleSkillIssue.all().toList().single { it.name == name }
            store.transactional {
                val person = findPerson("person")
                val red = findSkill("red")
                val tag = findPerson("first-tag")
                assertExactNativeRoute(pairIndex, setOf(alpha)) {
                    NativePeopleSkillIssue.filter { (it.skill eq red) and (it.person eq person) }.toList().map { it.xdId }
                }
                assertExactNativeRoute(tagIndex, setOf(alpha)) {
                    NativePeopleSkillIssue.filter { it.tag eq tag }.toList().map { it.xdId }
                }
            }
            assertDuplicate(pairIndex, "person") {
                store.transactional {
                    val person = findPerson("person")
                    val red = findSkill("red")
                    val spare = findPerson("spare-tag")
                    NativePeopleSkillIssue.new { name = "duplicate"; this.person = person; skill = red; tag = spare }
                }
            }
            assertDuplicate(tagIndex, "tag") {
                store.transactional { findIssue("beta").tag = findPerson("first-tag") }
            }
            val rollback = IllegalStateException("rollback two-link key and cleared singleton")
            assertSame(rollback, assertFailsWith<IllegalStateException> {
                store.transactional {
                    findIssue("alpha").apply {
                        person = findPerson("alternate")
                        skill = findSkill("green")
                        tag = null
                    }
                    throw rollback
                }
            })
            store.transactional {
                val person = findPerson("person")
                val red = findSkill("red")
                val tag = findPerson("first-tag")
                assertExactNativeRoute(pairIndex, setOf(alpha)) {
                    NativePeopleSkillIssue.filter { (it.person eq person) and (it.skill eq red) }.toList().map { it.xdId }
                }
                assertExactNativeRoute(tagIndex, setOf(alpha)) {
                    NativePeopleSkillIssue.filter { it.tag eq tag }.toList().map { it.xdId }
                }
                findIssue("alpha").apply {
                    this.person = findPerson("alternate")
                    this.person = person
                    this.person = findPerson("alternate")
                    skill = findSkill("blue")
                    skill = findSkill("green")
                    this.tag = null
                }
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val people = Reviewer.all().toList().associateBy { it.name }
                val skills = IssueProject.all().toList().associateBy { it.name }
                val alternate = people.getValue("alternate")
                val green = skills.getValue("green")
                val formerTag = people.getValue("first-tag")
                assertExactNativeRoute(pairIndex, setOf(alpha)) {
                    NativePeopleSkillIssue.filter { (it.skill eq green) and (it.person eq alternate) }.toList().map { it.xdId }
                }
                assertExactNativeRoute(tagIndex, emptySet()) {
                    NativePeopleSkillIssue.filter { it.tag eq formerTag }.toList().map { it.xdId }
                }
                val issues = NativePeopleSkillIssue.all().toList().associateBy { it.xdId }
                assertEquals(setOf(alpha, beta), issues.keys)
                assertNull(issues.getValue(alpha).tag)
                assertEquals("second-tag", issues.getValue(beta).tag?.name)
            }
        }
        readDisk { session ->
            val tx = session.activeTransaction
            val issues = namedNativeRids(session, "Issue")
            val people = namedNativeRids(session, "Reviewer")
            val skills = namedNativeRids(session, "Project")
            val manager = session.sharedContext.indexManager
            val pair = assertNotNull(manager.getIndex(session, pairIndex))
            val tag = assertNotNull(manager.getIndex(session, tagIndex))
            assertEquals(listOf("out_Issue__person_link by value", "out_Issue__skill_link by value"), pair.definition.fieldsToIndex)
            assertEquals(listOf("out_Issue__tag_link by value"), tag.definition.fieldsToIndex)
            pair.getRids(session, CompositeKey(people.getValue("alternate"), skills.getValue("green"))).use {
                assertEquals(listOf(issues.getValue("alpha")), it.toList())
            }
            tag.getRids(session, people.getValue("second-tag")).use { assertEquals(listOf(issues.getValue("beta")), it.toList()) }
            val declared = session.schema.getClass("Issue").declaredProperties.map { it.name }.toSet()
            assertEquals(setOf("localEntityId", "name", "out_Issue__person_link", "out_Issue__skill_link", "out_Issue__tag_link"), declared)
            tx.query("select from Issue").use { rows ->
                rows.entityStream().iterator().asSequence().forEach { row ->
                    assertTrue((row as EntityImpl).rawEntries.all { !it.value.exists() || it.key in declared })
                }
            }
        }
    }

    @Test
    fun usesScalarFirstCaseInsensitiveAndNonuniqueManyLinkNativeKeys() = isolated(directIndex = true) {
        install(NativeWatchedIssue, DirectedWatcher)
        val unique = "Issue_channel_out_Issue__audience_link_unique"
        val shared = "Issue_out_Issue__audience_link"
        val (alpha, beta) = start(CREATE_ONLY) { store ->
            store.transactional {
                val sam = DirectedWatcher.new { name = "sam" }
                val pat = DirectedWatcher.new { name = "pat" }
                NativeWatchedIssue.new { name = "alpha"; channel = "Ops"; watchers.add(sam); watchers.add(pat) }.xdId to
                    NativeWatchedIssue.new { name = "beta"; channel = "Dev"; watchers.add(sam) }.xdId
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val sam = DirectedWatcher.all().toList().single { it.name == "sam" }
                assertExactNativeRoute(shared, setOf(alpha, beta)) {
                    NativeWatchedIssue.filter { it.watchers contains sam }.toList().map { it.xdId }
                }
                assertExactNativeRoute(unique, setOf(alpha)) {
                    NativeWatchedIssue.filter { (it.watchers contains sam) and (it.channel eq "Ops") }.toList().map { it.xdId }
                }
                val unindexedPredicate = NativeWatchedIssue.filter {
                    ((it.watchers contains sam) and (it.channel eq "oPS")) and (it.name eq "alpha")
                }.toList().map { it.xdId }
                assertEquals(unindexedPredicate, NativeWatchedIssue.filter {
                    (it.watchers contains sam) and (it.channel eq "oPS")
                }.toList().map { it.xdId })
            }
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional {
                    val sam = DirectedWatcher.all().toList().single { it.name == "sam" }
                    NativeWatchedIssue.new { name = "duplicate"; channel = "oPS"; watchers.add(sam) }
                }
            }
            assertTrue(unique in assertIs<UniqueIndexViolationException>(failure.causes.single()).displayMessage)
            store.transactional {
                val sam = DirectedWatcher.all().toList().single { it.name == "sam" }
                val issue = NativeWatchedIssue.all().toList().single { it.name == "alpha" }
                issue.watchers.remove(sam)
                issue.watchers.add(sam)
                issue.watchers.remove(sam)
                issue.channel = "OPS"
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val watchers = DirectedWatcher.all().toList().associateBy { it.name }
                val sam = watchers.getValue("sam")
                val pat = watchers.getValue("pat")
                assertExactNativeRoute(shared, setOf(beta)) {
                    NativeWatchedIssue.filter { it.watchers contains sam }.toList().map { it.xdId }
                }
                assertExactNativeRoute(unique, emptySet()) {
                    NativeWatchedIssue.filter { (it.channel eq "OPS") and (it.watchers contains sam) }.toList().map { it.xdId }
                }
                assertExactNativeRoute(unique, setOf(alpha)) {
                    NativeWatchedIssue.filter { (it.watchers contains pat) and (it.channel eq "OPS") }.toList().map { it.xdId }
                }
                assertEquals(setOf(alpha, beta), NativeWatchedIssue.all().toList().map { it.xdId }.toSet())
            }
        }
        readDisk { session ->
            val issues = namedNativeRids(session, "Issue")
            val watchers = namedNativeRids(session, "Watcher")
            val manager = session.sharedContext.indexManager
            val ci = assertNotNull(manager.getIndex(session, unique))
            val many = assertNotNull(manager.getIndex(session, shared))
            assertEquals("UNIQUE", ci.type)
            assertEquals("NOTUNIQUE", many.type)
            assertEquals(listOf("channel", "out_Issue__audience_link"), ci.definition.properties)
            assertEquals("out_Issue__audience_link by value", ci.definition.fieldsToIndex.last())
            assertEquals(listOf("out_Issue__audience_link by value"), many.definition.fieldsToIndex)
            ci.getRids(session, CompositeKey("ops", watchers.getValue("pat"))).use {
                assertEquals(listOf(issues.getValue("alpha")), it.toList())
            }
            many.getRids(session, watchers.getValue("sam")).use {
                assertEquals(listOf(issues.getValue("beta")), it.toList())
            }
        }
    }

    @Test
    fun rejectsMisspelledOppositeBeforeRunningPendingScripts() = isolated {
        install(Issue, Project)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val group = Project.new { name = "Core" }
                Issue.new { name = "before"; project = group }
            }
        }
        var executions = 0
        val rename = MigrationScript("rename-issue") {
            executions++
            rows("Issue").single().writeText("name", "after")
        }
        val catalog = listOf(rename)

        // The registered Kotlin references still point at each other. Only the stored name is wrong.
        install(MisspelledIssue, MisspelledProject)
        for (mode in listOf(OPEN_EXISTING, MIGRATE_EXISTING)) {
            val failure = rejectStart(mode, catalog)
            assertTrue(generateSequence(failure) { it.cause }.any { it.message?.contains("Project.issuse") == true },
                failure.toString())
            assertEquals(0, executions)
        }
        readDisk { session ->
            assertEquals(listOf(rename.id), ScalarMigrationScripts(catalog).pendingIds(session))
            session.activeTransaction.query("select name from Issue").use {
                assertEquals("before", it.toList().single().getProperty<String>("name"))
            }
        }

        install(Issue, Project)
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional(readonly = true) {
                val issue = Project.all().toList().single().issues.toList().single()
                assertEquals("after", issue.name)
                assertEquals("Core", issue.project?.name)
            }
        }
        assertEquals(1, executions)
        readDisk { session -> assertTrue(ScalarMigrationScripts(catalog).pendingIds(session).isEmpty()) }
    }

    @Test
    fun clearsAnInheritedRenamedReciprocalLinkThroughItsNativeIndex() = isolated(directIndex = true) {
        install(NativeMemberBase, NativeMember, NativeGroup)
        val id = start(CREATE_ONLY) { store ->
            store.transactional {
                val group = NativeGroup.new { name = "group" }
                NativeMember.new { name = "member"; owner = group }.xdId
            }
        }
        val indexName = readDisk { session ->
            val index = session.sharedContext.indexManager.getIndexes(session).single {
                it.definition?.className == "Member" && it.definition.fieldsToIndex.singleOrNull()?.endsWith(" by value") == true
            }
            val field = index.definition.properties.single()
            assertEquals("Member_out_MemberBase__owner_db_link_unique", index.name)
            assertEquals("out_MemberBase__owner_db_link", field)
            assertEquals("MemberBase", session.schema.getClass("Member").getProperty(field).ownerClass.name)
            index.getRids(session, namedNativeRids(session, "Group").getValue("group")).use {
                assertEquals(listOf(namedNativeRids(session, "Member").getValue("member")), it.toList())
            }
            index.name
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val group = NativeGroup.all().toList().single()
                assertEquals(listOf(id), group.members.toList().map { it.xdId })
                assertExactNativeRoute(indexName, setOf(id)) {
                    NativeMember.filter { it.owner eq group }.toList().map { it.xdId }
                }
                NativeMember.all().toList().single().owner = null
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val group = NativeGroup.all().toList().single()
                assertTrue(group.members.toList().isEmpty())
                assertExactNativeRoute(indexName, emptySet()) {
                    NativeMember.filter { it.owner eq group }.toList().map { it.xdId }
                }
                val member = NativeMember.all().toList().single()
                assertEquals(id, member.xdId)
                assertNull(member.owner)
            }
        }
        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, indexName))
            index.getRids(session, namedNativeRids(session, "Group").getValue("group")).use { assertFalse(it.iterator().hasNext()) }
        }
    }

    private fun assertExactNativeRoute(index: String, expected: Set<String>, query: () -> List<String>) =
        GremlinQueryCollector.withCollection {
            val before = GremlinQueryCollector.snapshot()
            assertEquals(expected.sorted(), query().sorted())
            assertEquals(1, GremlinQueryCollector.countSince(before) { it == "NativeLinkIndex($index)" },
                "Expected exact BY VALUE lookup on $index")
        }

    private fun namedNativeRids(session: DatabaseSessionEmbedded, type: String): Map<String, RID> =
        session.activeTransaction.query("select from $type").use { rows ->
            rows.entityStream().iterator().asSequence().map { it as EntityImpl }.associate {
                assertNotNull(it.getProperty<String>("name")) to it.identity
            }
        }

    @Test
    fun freshNativeCompositeUsesByValueAndDoesNotRebuildOnReopen() = isolated(directIndex = true) {
        install(NativeIndexedIssue, Reviewer)
        val readsBefore = NativeIndexedIssue.indexReads
        val nativeName = "Issue_out_Issue__reviewer_link_scope_unique"
        fun assertNativeDuplicate(write: () -> Unit) {
            val failure = assertFailsWith<ConstraintsValidationException>(block = write)
            val duplicate = assertIs<UniqueIndexViolationException>(failure.causes.single())
            assertEquals("Issue", duplicate.type)
            assertEquals("reviewer", duplicate.propertyName)
            assertTrue(nativeName in duplicate.displayMessage, "Expected the admitted native index, got ${duplicate.displayMessage}")
        }

        val (identities, absentIdentity) = start(CREATE_ONLY) { store ->
            assertEquals(readsBefore + 1, NativeIndexedIssue.indexReads, "Use the captured declaration for runtime setup")
            assertNotNull(StaticStoreContainer.dbProvider).withSession { session ->
                session.read {
                    val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, nativeName))
                    assertEquals("Issue", index.definition.className)
                    assertEquals(listOf("scope", "out_Issue__reviewer_link by value"), index.definition.fieldsToIndex)
                    assertEquals("UNIQUE", index.type)
                    assertFalse(index.definition.isNullValuesIgnored)
                    assertEquals(setOf("localEntityId", "scope", "out_Issue__reviewer_link"),
                        session.schema.getClass("Issue").declaredProperties.map { it.name }.toSet())
                }
            }
            val identities = store.transactional {
                val left = Reviewer.new { name = "left" }
                val right = Reviewer.new { name = "right" }
                listOf(left to 1, left to 2, right to 1).associate { (target, key) ->
                    (target.name to key) to NativeIndexedIssue.new { reviewer = target; scope = key }.xdId
                }
            }

            assertNativeDuplicate {
                store.transactional {
                    val left = Reviewer.all().toList().single { it.name == "left" }
                    NativeIndexedIssue.new { reviewer = left; scope = 1 }
                }
            }

            for ((key, identity) in identities) assertNativeHits(store, nativeName, key.first, key.second, setOf(identity))
            store.transactional {
                NativeIndexedIssue.all().toList().single { it.xdId == identities.getValue("left" to 1) }.reviewer = null
            }
            assertNativeHits(store, nativeName, "left", 1, emptySet())
            // A cleared link still owns the unique partial-null key at its original scope.
            assertNativeDuplicate { store.transactional { NativeIndexedIssue.new { scope = 1 } } }
            val absent = store.transactional { NativeIndexedIssue.new { scope = 3 }.xdId }
            identities to absent
        }
        start(OPEN_EXISTING) { store ->
            assertEquals(readsBefore + 2, NativeIndexedIssue.indexReads)
            assertNativeHits(store, nativeName, "left", 1, emptySet())
            for (key in listOf("left" to 2, "right" to 1)) {
                assertNativeHits(store, nativeName, key.first, key.second, setOf(identities.getValue(key)))
            }
            store.transactional {
                val issues = NativeIndexedIssue.all().toList().associateBy { it.xdId }
                assertEquals(identities.values.toSet() + absentIdentity, issues.keys)
                assertNull(issues.getValue(identities.getValue("left" to 1)).reviewer)
                assertNull(issues.getValue(absentIdentity).reviewer)
            }
        }
        readDisk { session ->
            val left = session.activeTransaction.query("select from Reviewer where name = ?", "left").use { rows ->
                (rows.entityStream().iterator().asSequence().single() as EntityImpl).identity
            }
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, nativeName))
            index.getRids(session, CompositeKey(1, left)).use { assertEquals(0L, it.count()) }
            fun EntityImpl.reviewerBag() =
                rawEntries.singleOrNull { it.key == "out_Issue__reviewer_link" && it.value.exists() }?.value
            session.activeTransaction.query("select from Issue where scope = 1").use { rows ->
                val cleared = rows.entityStream().iterator().asSequence().map { it as EntityImpl }.single { issue ->
                    val bag = issue.reviewerBag()
                    bag == null || !(bag.value as LinkBag).iterator().hasNext()
                }
                index.getRids(session, CompositeKey(1, null)).use {
                    assertEquals(listOf(cleared.identity), it.toList())
                }
            }
            session.activeTransaction.query("select from Issue where scope = 3").use { rows ->
                val absent = rows.entityStream().iterator().asSequence().single() as EntityImpl
                assertNull(absent.reviewerBag())
                index.getRids(session, CompositeKey(3, null)).use {
                    assertEquals(listOf(absent.identity), it.toList())
                }
            }
        }

        // Deliberately damage this owned test database: open must not recreate a missing index on populated data.
        withDiskMigrationTarget(base, NAME, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            target.withSession { session ->
                val tx = session.begin()
                session.sharedContext.indexManager.dropIndex(session, nativeName)
                tx.commit()
            }
        }
        val refusal = rejectStart(OPEN_EXISTING)
        assertTrue(nativeName in refusal.message.orEmpty(), "Expected missing native backing refusal, got $refusal")
        readDisk { session -> assertNull(session.sharedContext.indexManager.getIndex(session, nativeName)) }
    }

    private fun assertNativeHits(
        store: TransientEntityStoreImpl, index: String, reviewerName: String, scope: Int, expected: Set<String>,
    ) = store.transactional(readonly = true) {
        val target = Reviewer.all().toList().single { it.name == reviewerName }
        GremlinQueryCollector.withCollection {
            val before = GremlinQueryCollector.snapshot()
            val found = NativeIndexedIssue.filter { (it.reviewer eq target) and (it.scope eq scope) }
                .toList().map { it.xdId }
            assertEquals(expected.sorted(), found.sorted())
            assertEquals(1, GremlinQueryCollector.countSince(before) { it == "NativeLinkIndex($index)" },
                "Expected the admitted native BY VALUE lookup for $reviewerName/$scope")
        }
    }

    @Test
    fun preservesOmittedReviewerAcrossUpgradeAndRestartWithoutAnyScripts() = isolated {
        install(HistoricalIssueV1, Reviewer)
        val originalId = start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                HistoricalIssueV1.new { name = "linked"; reviewer = kai }.xdId
            }
        }
        fun retainedEdge() = readDisk { session ->
            val schema = session.schema
            assertTrue(schema.indexExists("Issue__reviewer_link_in_out_unique"))
            assertNotNull(schema.getClass("Issue").getProperty("out_Issue__reviewer_link"))
            assertNotNull(schema.getClass("Reviewer").getProperty("in_Issue__reviewer_link"))
            session.activeTransaction.query("select from Issue__reviewer_link").use { rows ->
                val edge = rows.entityStream().iterator().asSequence().single() as EntityImpl
                edge.identity.toString() to listOf("out", "in").map { key ->
                    (edge.rawEntries.single { it.key == key }.value.value as RID).toString()
                }
            }
        }
        val originalEdge = retainedEdge()
        install(IssueWithoutReviewer, Reviewer)
        repeat(2) { launch ->
            start(OPEN_EXISTING) { store ->
                assertNull(assertNotNull(store.modelMetaData).getEntityMetaData("Issue")?.getAssociationEndMetaData("reviewer"))
                store.transactional {
                    val issue = IssueWithoutReviewer.all().toList().single { it.name == "linked" }
                    assertEquals(originalId, issue.xdId)
                    if (launch == 0) IssueWithoutReviewer.new { name = "new" }
                }
            }
            assertEquals(originalEdge, retainedEdge())
            assertHistoricalReviewers(NAME, mapOf("linked" to "Kai", "new" to null))
        }
        install(HistoricalIssueV1, Reviewer)
        start(OPEN_EXISTING) { store ->
            assertEquals(mapOf("linked" to "Kai", "new" to null), store.transactional {
                HistoricalIssueV1.all().toList().associate { it.name to it.reviewer?.name }
            })
        }
    }

    @Test
    fun preservesOmittedLinkIndependentlyOfTheRemainingModel() = isolated {
        install(DualLinkIssue, Reviewer, IssueProject)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                val core = IssueProject.new { name = "Core" }
                DualLinkIssue.new { name = "linked"; reviewer = kai; project = core }
            }
        }
        install(HistoricalIssueV1, Reviewer, IssueProject)
        start(OPEN_EXISTING) { store ->
            store.transactional {
                assertEquals("Kai", HistoricalIssueV1.all().toList().single().reviewer?.name)
            }
        }
        install(IssueWithoutReviewer, Reviewer, IssueProject)
        start(OPEN_EXISTING) { store ->
            store.transactional { assertEquals("linked", IssueWithoutReviewer.all().toList().single().name) }
        }
        install(DualLinkIssue, Reviewer, IssueProject)
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val issue = DualLinkIssue.all().toList().single()
                assertEquals("Kai", issue.reviewer?.name)
                assertEquals("Core", issue.project?.name)
            }
        }
    }

    @Test
    fun preservesBothDirectionsWhenAnAssociationDisappearsFromTheModel() = isolated {
        seedRelationship()
        install(IssueWithoutReviewer, IssueProject)
        start(OPEN_EXISTING) { store ->
            store.transactional {
                assertEquals(setOf("move", "stay-left", "stay-right"), IssueWithoutReviewer.all().toList().map { it.name }.toSet())
            }
        }
        install(Project, Issue)
        start(OPEN_EXISTING) { assertNormalLinks(it, moved = false) }
    }

    @Test
    fun refusesAnOmittedRelationshipThatStillEnforcesApplicationUniqueness() = isolated {
        install(NativeIndexedIssue, Reviewer)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                NativeIndexedIssue.new { reviewer = kai; scope = 1 }
            }
        }
        install(ScopeOnlyIssue, Reviewer)
        var ran = false
        val attempt = MigrationScript("change-scope") {
            ran = true
            rows("Issue").single().writeValue("scope", Int::class, 2)
        }
        rejectStart(OPEN_EXISTING, listOf(attempt))
        assertFalse(ran)
        install(NativeIndexedIssue, Reviewer)
        start(OPEN_EXISTING) { store ->
            store.transactional {
                val issue = NativeIndexedIssue.all().toList().single()
                assertEquals("Kai", issue.reviewer?.name)
                assertEquals(1, issue.scope)
            }
        }
    }

    @Test
    fun skipsHistoricalReviewerVersionAndRecoversLikeASteppedUpgrade() = isolated {
        install(HistoricalIssueV1, Reviewer)
        val before = mapOf("moving" to "left", "stay-left" to "left", "stay-right" to "right")
        val after = before + ("moving" to "right")
        val identities = listOf("direct", "stepped").associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val reviewers = before.values.distinct().associateWith { name -> Reviewer.new { this.name = name } }
                    val issues = before.mapValues { (name, reviewerName) ->
                        HistoricalIssueV1.new { this.name = name; reviewer = reviewers.getValue(reviewerName) }
                    }
                    assertEquals(before, issues.mapValues { it.value.reviewer?.name })
                    issues.mapValues { it.value.xdId } to reviewers.mapValues { it.value.xdId }
                }
            }
        }
        val direct = HistoricalReviewerCatalog()
        val stepped = HistoricalReviewerCatalog()
        start(OPEN_EXISTING, listOf(stepped.move), "stepped") { store ->
            assertEquals(after, store.transactional {
                HistoricalIssueV1.all().toList().associate { it.name to it.reviewer?.name }
            })
        }
        assertEquals(listOf("move-reviewer"), stepped.executions)
        assertHistoricalReviewers("stepped", after)

        install(HistoricalIssueV3, Reviewer)
        val finalValues = mapOf("direct" to direct, "stepped" to stepped).mapValues { (database, catalog) ->
            val failure = rejectStart(OPEN_EXISTING, catalog.scripts, database)
            assertTrue(generateSequence(failure) { it.cause }.any { it === catalog.injected },
                "$database must fail after reading the real retained link and writing reviewerName")
            assertEquals(listOf("move-reviewer", "record-reviewer"), catalog.executions)
            assertHistoricalReviewers(database, if (database == "stepped") after else before)
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(catalog.scripts).readState(session)
                val pending = if (database == "stepped") listOf("record-reviewer") else listOf("move-reviewer", "record-reviewer")
                assertEquals(pending, state.pendingIds)
                session.activeTransaction.query("select reviewerName from Issue").use { rows ->
                    assertEquals(List(before.size) { null }, rows.toList().map { it.getProperty<String>("reviewerName") })
                }
            }

            catalog.failConsumer = false
            fun startFinal() = start(OPEN_EXISTING, catalog.scripts, database) { store ->
                assertNull(assertNotNull(store.modelMetaData).getEntityMetaData("Issue")?.getAssociationEndMetaData("reviewer"))
                store.transactional {
                    val issues = HistoricalIssueV3.all().toList()
                    val reviewers = Reviewer.all().toList()
                    assertEquals(identities.getValue(database),
                        issues.associate { it.name to it.xdId } to reviewers.associate { it.name to it.xdId })
                    issues.associate { it.name to it.reviewerName }
                }
            }
            val result = startFinal()
            assertHistoricalReviewers(database, after)
            readDisk(database) { session ->
                val reviewerName = assertNotNull(session.schema.getClass("Issue").getProperty("reviewerName"))
                assertTrue(reviewerName.isMandatory && reviewerName.isNotNull)
                val state = ScalarMigrationScripts(catalog.scripts).readState(session)
                assertEquals(emptyList(), state.pendingIds)
            }
            val runs = if (database == "stepped") listOf("move-reviewer", "record-reviewer", "record-reviewer")
                else listOf("move-reviewer", "record-reviewer", "move-reviewer", "record-reviewer")
            assertEquals(runs, catalog.executions)
            assertEquals(result, startFinal())
            assertHistoricalReviewers(database, after)
            assertEquals(runs, catalog.executions, "$database replayed a completed script")
            result
        }
        assertEquals(mapOf("direct" to after, "stepped" to after), finalValues)
    }

    @Test
    fun combinesHistoricalReviewerAndQueueAcrossSkippedVersion() = isolated {
        val link = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val queue = MigrationIntermediateScalar("Issue", "normalizedQueue", String::class)
        val before = mapOf("moving" to "left", "stay-left" to "left", "stay-right" to "right")
        val after = before + ("moving" to "right")
        val queues = mapOf("moving" to "urgent", "stay-left" to "triage", "stay-right" to "backlog")
        val labels = mapOf("moving" to "urgent / right", "stay-left" to "triage / left", "stay-right" to "backlog / right")
        val injected = IllegalStateException("fail after writing a label from both historical inputs")

        class Catalog {
            val executions = mutableListOf<String>()
            var fail = true
            val v2 = MigrationScript("route-v2", produces = queue) {
                executions += "route-v2"
                val right = rows("Reviewer").single { it.requireText("name") == "right" }
                for (issue in rows("Issue")) {
                    val key = issue.requireText("name")
                    if (key == "moving") issue.setLink(link, right)
                    issue.writeIntermediate(queue, queues.getValue(key))
                }
            }
            val v3 = MigrationScript("route-v3", consumes = queue) {
                executions += "route-v3"
                for (issue in rows("Issue")) {
                    val reviewer = checkNotNull(issue.linkedRow(link)).requireText("name")
                    issue.writeText("routingLabel", "${issue.requireIntermediate(queue)} / $reviewer")
                    if (fail) throw injected
                }
            }
            val all = listOf(v2, v3)
        }

        install(HistoricalIssueV1, Reviewer)
        val routes = listOf("direct", "stepped")
        val identities = routes.associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val reviewers = listOf("left", "right").associateWith { key -> Reviewer.new { name = key } }
                    before.mapValues { (key, reviewerName) ->
                        HistoricalIssueV1.new { name = key; reviewer = reviewers.getValue(reviewerName) }.xdId
                    }
                }
            }
        }

        val stepped = Catalog()
        install(QueuedHistoricalIssueV2, Reviewer)
        start(OPEN_EXISTING, listOf(stepped.v2), "stepped") { store ->
            assertEquals(queues, store.transactional {
                QueuedHistoricalIssueV2.all().toList().associate { it.name to it.normalizedQueue }
            })
        }
        assertEquals(listOf("route-v2"), stepped.executions)
        stepped.executions.clear()

        install(RoutedHistoricalIssueV3, Reviewer)
        for (database in routes) {
            val catalog = if (database == "stepped") stepped else Catalog()
            val expectedPending = if (database == "stepped") listOf("route-v3") else listOf("route-v2", "route-v3")
            val failure = rejectStart(OPEN_EXISTING, catalog.all, database)
            assertTrue(generateSequence(failure) { it.cause }.any { it === injected }, "$database: $failure")
            assertEquals(expectedPending, catalog.executions)
            assertHistoricalReviewers(database, if (database == "stepped") after else before)
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(catalog.all).readState(session)
                assertEquals(expectedPending, state.pendingIds)
                session.activeTransaction.query("select name, normalizedQueue, routingLabel from Issue").use { rows ->
                    val issues = rows.toList()
                    assertEquals(if (database == "stepped") queues else before.mapValues { null }, issues.associate {
                        assertNotNull(it.getProperty<String>("name")) to it.getProperty<String>("normalizedQueue")
                    })
                    assertTrue(issues.all { it.getProperty<String>("routingLabel") == null })
                }
            }

            catalog.fail = false
            repeat(2) {
                start(OPEN_EXISTING, catalog.all, database) { store ->
                    store.transactional {
                        val issues = RoutedHistoricalIssueV3.all().toList()
                        assertEquals(labels, issues.associate { it.name to it.routingLabel })
                        assertEquals(identities.getValue(database), issues.associate { it.name to it.xdId })
                    }
                }
            }
            assertEquals(expectedPending + expectedPending, catalog.executions, "$database replayed a completed script")
            assertHistoricalReviewers(database, after)
            readDisk(database) { session ->
                val label = assertNotNull(session.schema.getClass("Issue").getProperty("routingLabel"))
                assertTrue(label.isMandatory && label.isNotNull)
                assertEquals(emptyList(), ScalarMigrationScripts(catalog.all).pendingIds(session))
            }
        }

        val fresh = Catalog()
        start(CREATE_ONLY, fresh.all, "fresh") { store ->
            store.transactional { RoutedHistoricalIssueV3.new { name = "fresh"; routingLabel = "manual" } }
        }
        start(OPEN_EXISTING, fresh.all, "fresh") { store ->
            assertEquals("manual", store.transactional { RoutedHistoricalIssueV3.all().toList().single().routingLabel })
        }
        assertNoHistoricalReviewerLayout("fresh")
        readDisk("fresh") { session ->
            assertNull(session.schema.getClass("Issue").getProperty("normalizedQueue"))
            assertEquals(emptyList(), ScalarMigrationScripts(fresh.all).pendingIds(session))
        }
        assertTrue(fresh.executions.isEmpty())
    }

    @Test
    fun freshFinalVersionNeverCreatesItsCatalogsHistoricalReviewer() = isolated {
        install(HistoricalIssueV3, Reviewer)
        val catalog = HistoricalReviewerCatalog()
        start(CREATE_ONLY, catalog.scripts) { store ->
            store.transactional {
                HistoricalIssueV3.new { name = "fresh"; reviewerName = "Imported" }
            }
        }
        assertNoHistoricalReviewerLayout()
        start(OPEN_EXISTING, catalog.scripts) { store ->
            assertNull(assertNotNull(store.modelMetaData).getEntityMetaData("Issue")?.getAssociationEndMetaData("reviewer"))
            assertEquals("Imported", store.transactional { HistoricalIssueV3.all().toList().single().reviewerName })
        }
        assertNoHistoricalReviewerLayout()
        readDisk { session -> assertEquals(emptyList(), ScalarMigrationScripts(catalog.scripts).pendingIds(session)) }
        assertTrue(catalog.executions.isEmpty())
    }

    @Test
    fun installsHistoricalReviewerOnFirstUseAndRollsBackWhenItsConsumerFails() = isolated {
        install(IssueWithoutReviewer, Reviewer)
        val (issueId, reviewerId) = start(CREATE_ONLY) { store ->
            store.transactional {
                val issue = IssueWithoutReviewer.new { name = "moving" }
                val reviewer = Reviewer.new { name = "right" }
                issue.xdId to reviewer.xdId
            }
        }
        assertNoHistoricalReviewerLayout()
        install(HistoricalIssueV3, Reviewer)
        val catalog = HistoricalReviewerCatalog()
        val failure = rejectStart(OPEN_EXISTING, catalog.scripts)
        assertTrue(generateSequence(failure) { it.cause }.any { it === catalog.injected }, "$failure")
        assertEquals(listOf("move-reviewer", "record-reviewer"), catalog.executions)
        assertNoHistoricalReviewerLayout()
        readDisk { session ->
            session.schema.getClass("Issue").getProperty("reviewerName")?.let { assertFalse(it.isMandatory || it.isNotNull) }
            session.activeTransaction.query("select from Issue").use { rows ->
                val issue = rows.entityStream().iterator().asSequence().single() as EntityImpl
                assertNull(issue.getProperty<String>("reviewerName"))
            }
            assertEquals(listOf("move-reviewer", "record-reviewer"), ScalarMigrationScripts(catalog.scripts).pendingIds(session))
        }

        catalog.failConsumer = false
        fun assertReopened() = start(OPEN_EXISTING, catalog.scripts) { store ->
            assertNull(assertNotNull(store.modelMetaData).getEntityMetaData("Issue")?.getAssociationEndMetaData("reviewer"))
            store.transactional {
                assertEquals(issueId, HistoricalIssueV3.all().toList().single().xdId)
                assertEquals("right", HistoricalIssueV3.all().toList().single().reviewerName)
                assertEquals(reviewerId, Reviewer.all().toList().single().xdId)
            }
        }
        assertReopened()
        assertEquals(listOf("move-reviewer", "record-reviewer", "move-reviewer", "record-reviewer"), catalog.executions)
        assertHistoricalReviewers(NAME, mapOf("moving" to "right"))
        readDisk { session ->
            val edge = assertNotNull(session.schema.getClass("Issue__reviewer_link"))
            assertEquals("one", edge.getCustom(RETIRED_BAG))
            assertEquals("Issue", edge.getProperty("out").linkedClass.name)
            assertEquals("Reviewer", edge.getProperty("in").linkedClass.name)
            assertTrue(session.schema.indexExists("Issue__reviewer_link_in_out_unique"))
            assertNull(session.schema.getClass("Issue").getProperty("out_Issue__reviewer_link"))
            assertNull(session.schema.getClass("Reviewer").getProperty("in_Issue__reviewer_link"))
            assertTrue(ScalarMigrationScripts(catalog.scripts).pendingIds(session).isEmpty())
        }
        assertReopened()
        assertEquals(listOf("move-reviewer", "record-reviewer", "move-reviewer", "record-reviewer"), catalog.executions)
        assertHistoricalReviewers(NAME, mapOf("moving" to "right"))
    }

    private fun assertHistoricalReviewers(database: String, expected: Map<String, String?>) = readDisk(database) { session ->
        val tx = session.activeTransaction
        val reviewers: Map<RID, String> = tx.query("select from Reviewer").use { rows ->
            rows.entityStream().iterator().asSequence().map { it as EntityImpl }.associate {
                it.identity to assertNotNull(it.getProperty<String>("name"))
            }
        }
        val issues = tx.query("select from Issue").use { rows ->
            rows.entityStream().iterator().asSequence().map { it as EntityImpl }.associate { issue ->
                val bag = issue.rawEntries.singleOrNull { it.key == "out_Issue__reviewer_link" && it.value.exists() }?.value?.value as? LinkBag
                val linked = bag?.iterator()?.asSequence()?.singleOrNull()?.secondaryRid()
                assertNotNull(issue.getProperty<String>("name")) to linked?.let { reviewers.getValue(it) }
            }
        }
        assertEquals(expected, issues)
    }

    private fun assertNoHistoricalReviewerLayout(database: String = NAME) = readDisk(database) { session ->
        for (edge in listOf("Issue__reviewer_link", "reviewer_link")) {
            assertNull(session.schema.getClass(edge))
            assertNull(session.schema.getClass("Issue").getProperty("out_$edge"))
            assertNull(session.schema.getClass("Reviewer").getProperty("in_$edge"))
            assertFalse(session.schema.indexExists("${edge}_in_out_unique"))
        }
    }

    private class HistoricalReviewerCatalog {
        val executions = mutableListOf<String>()
        val injected = IllegalStateException("fail after a real historical reviewerName write")
        var failConsumer = true
        val move = MigrationScript("move-reviewer") {
            executions += "move-reviewer"
            val link = directed(optionalOne("Issue", "reviewer"), "Reviewer")
            val issue = rows("Issue").single { it.requireText("name") == "moving" }
            val right = rows("Reviewer").single { it.requireText("name") == "right" }
            issue.setLink(link, right)
        }
        private val consume = MigrationScript("record-reviewer") {
            executions += "record-reviewer"
            val link = directed(optionalOne("Issue", "reviewer"), target = "Reviewer")
            rows("Issue").forEach { issue ->
                val reviewer = checkNotNull(issue.linkedRow(link)).requireText("name")
                issue.writeText("reviewerName", reviewer)
                if (failConsumer) throw injected
            }
        }
        val scripts = listOf(move, consume)
    }

    @Test
    fun directlyBackfillsRequiredProjectsAndRecoversCommittedReadinessWithoutReplay() = isolated {
        val expected = mapOf("alpha" to "a", "beta" to "b", "gamma" to "a")
        val backfillId = "direct-backfill-project"
        val observerId = "direct-observe-project"
        val attempt = listOf(backfillId, observerId)
        val abort = IllegalStateException("after required-project assignments")
        fun catalog(executions: MutableList<String>, required: Boolean = false, fail: () -> Boolean = { false }): List<MigrationScript> {
            val link = if (required) directed(requiredOne("Issue", "project"), "Project")
                else directed(optionalOne("Issue", "project"), "Project")
            return listOf(
                MigrationScript(backfillId) {
                    executions += backfillId
                    val projects = rows("Project").groupBy { it.requireText("code") }
                    val assignments = rows("Issue").mapNotNull { issue ->
                        val code = issue.requireText("projectCode")
                        val matches = projects[code].orEmpty()
                        check(matches.size <= 1) { "Ambiguous project code: $code" }
                        matches.singleOrNull()?.let { issue to it }
                    }
                    for ((issue, target) in assignments) issue.setLink(link, target)
                },
                MigrationScript(observerId) {
                    executions += observerId
                    assertEquals(expected, rows("Issue").associate {
                        it.requireText("name") to it.linkedRow(link)?.requireText("code")
                    })
                    if (fail()) throw abort
                },
            )
        }

        val direct = "direct"
        val stepped = "stepped"
        val interrupted = "interrupted"
        install(ProjectCodeIssueV1, CodedProject)
        val ids = listOf(direct, stepped, interrupted).associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val projects = listOf("a", "b").associateWith { code -> CodedProject.new { this.code = code }.xdId }
                    val issues = expected.mapValues { (label, code) ->
                        ProjectCodeIssueV1.new { name = label; projectCode = code }.xdId
                    }
                    issues to projects
                }
            }
        }

        val steppedRuns = mutableListOf<String>()
        var failStepped = true
        val steppedCatalog = catalog(steppedRuns) { failStepped }
        val steppedScripts = ScalarMigrationScripts(steppedCatalog)
        install(ProjectCodeIssueV2, CodedProject)
        assertSame(abort, rejectStart(OPEN_EXISTING, steppedCatalog, stepped))
        failStepped = false
        val optional = ScalarMigrationRunner(XdModel.captureMigrationDeclarations(), steppedScripts, OPEN_EXISTING)
        withDiskMigrationTarget(base, stepped, USER, PASSWORD, OPEN_EXISTING, assurances) {
            optional.commitMigration(it)
        }
        readDisk(stepped) { session ->
            assertTrue(steppedScripts.pendingIds(session).isEmpty())
            assertEquals("0", session.schema.getClass("Issue").getProperty("out_Issue__project_link").min)
        }
        start(OPEN_EXISTING, steppedCatalog, stepped) { store ->
            store.transactional {
                assertEquals(expected, ProjectCodeIssueV2.all().toList().associate { it.name to it.project?.code })
            }
        }

        val directRuns = mutableListOf<String>()
        var fail = true
        val directCatalog = catalog(directRuns, required = true) { fail }
        install(ProjectCodeIssueV3, CodedProject)
        assertSame(abort, rejectStart(OPEN_EXISTING, directCatalog, direct))
        assertEquals(attempt, directRuns)
        readDisk(direct) { session ->
            val state = ScalarMigrationScripts(directCatalog).readState(session)
            assertEquals(attempt, state.pendingIds)
            assertNull(session.schema.getClass("Issue__project_link"))
            assertNull(session.schema.getClass("Issue").getProperty("out_Issue__project_link"))
            assertNull(session.schema.getClass("Project").getProperty("in_Issue__project_link"))
            assertFalse(session.schema.indexExists("Issue__project_link_in_out_unique"))
        }
        fail = false

        val interruptedRuns = mutableListOf<String>()
        val interruptedCatalog = catalog(interruptedRuns, required = true)
        val scripts = ScalarMigrationScripts(interruptedCatalog)
        val runner = ScalarMigrationRunner(XdModel.captureMigrationDeclarations(), scripts, OPEN_EXISTING)
        // Commit using the production write path, deliberately omit readiness.
        withDiskMigrationTarget(base, interrupted, USER, PASSWORD, OPEN_EXISTING, assurances) {
            runner.commitMigration(it)
        }
        readDisk(interrupted) { session ->
            val state = scripts.readState(session)
            assertTrue(state.pendingIds.isEmpty())
            val bag = session.schema.getClass("Issue").getProperty("out_Issue__project_link")
            assertEquals("1", bag.min)
            assertTrue(bag.isMandatory && bag.isNotNull)
        }

        val catalogs = mapOf(direct to directCatalog, stepped to steppedCatalog, interrupted to interruptedCatalog)
        for ((database, scriptsForDatabase) in catalogs) {
            repeat(2) {
                start(OPEN_EXISTING, scriptsForDatabase, database) { store ->
                    store.transactional {
                        val issues = ProjectCodeIssueV3.all().toList()
                        assertEquals(expected, issues.associate { it.name to it.project.code })
                        val (issuesByName, projectsByCode) = ids.getValue(database)
                        assertEquals(issuesByName, issues.associate { it.name to it.xdId })
                        assertEquals(projectsByCode, CodedProject.all().toList().associate { it.code to it.xdId })
                    }
                }
            }
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(scriptsForDatabase).readState(session)
                assertTrue(state.pendingIds.isEmpty())
                val bag = session.schema.getClass("Issue").getProperty("out_Issue__project_link")
                assertEquals("1", bag.min)
                assertEquals("1", bag.max)
                assertTrue(bag.isMandatory && bag.isNotNull)
                for (vertex in listOf("Issue", "Project")) {
                    session.activeTransaction.query("select from $vertex").use { rows ->
                        rows.entityStream().iterator().asSequence().forEach { row ->
                            assertTrue((row as EntityImpl).rawEntries.none { it.value.exists() &&
                                (it.key == PARENT_TO_CHILD_FIELD || it.key == CHILD_TO_PARENT_FIELD) })
                        }
                    }
                }
            }
        }
        assertEquals(attempt + attempt, directRuns)
        assertEquals(attempt + attempt, steppedRuns)
        assertEquals(attempt, interruptedRuns)
        assertUnpublished()
    }

    @Test
    fun fillsMissingProjectInPendingScriptBeforeMakingLinkRequired() = isolated {
        val link = directed(optionalOne("Issue", "project"), "Project")
        val backfilled = mapOf("alpha" to "a", "beta" to "b", "unmatched" to null)
        val required = backfilled + ("unmatched" to "repair")
        val executions = mutableListOf<String>()
        val catalog = listOf(
            MigrationScript("backfill-project") {
                executions += "backfill"
                val projects = rows("Project").groupBy { it.requireText("code") }
                val edits = rows("Issue").mapNotNull { issue ->
                    val code = issue.requireText("projectCode")
                    val matches = projects[code].orEmpty()
                    check(matches.size <= 1) { "Ambiguous project code: $code" }
                    matches.singleOrNull()?.let { issue to it }
                }
                for ((issue, target) in edits) issue.setLink(link, target)
            },
            MigrationScript("observe-project") {
                executions += "observe"
                val assignments = rows("Issue").associate {
                    it.requireText("name") to it.linkedRow(link)?.requireText("code")
                }
                assertEquals(backfilled, assignments)
            },
        )

        install(ProjectCodeIssueV1, CodedProject)
        val originalIds = start(CREATE_ONLY) { store ->
            store.transactional {
                val projects = listOf("a", "b", "repair").associateWith { code -> CodedProject.new { this.code = code }.xdId }
                val issues = mapOf("alpha" to "a", "beta" to "b", "unmatched" to "missing").mapValues { (label, code) ->
                    ProjectCodeIssueV1.new { name = label; projectCode = code }.xdId
                }
                issues to projects
            }
        }

        fun assertOptionalRows() = start(OPEN_EXISTING, catalog) { store ->
            store.transactional {
                val issues = ProjectCodeIssueV2.all().toList()
                assertEquals(backfilled, issues.associate { it.name to it.project?.code })
                assertEquals(originalIds.first, issues.associate { it.name to it.xdId })
                assertEquals(originalIds.second, CodedProject.all().toList().associate { it.code to it.xdId })
            }
        }
        fun assertBounds(required: Boolean, scripts: List<MigrationScript> = catalog) = readDisk { session ->
            val state = ScalarMigrationScripts(scripts).readState(session)
            assertTrue(state.pendingIds.isEmpty())
            val bag = session.schema.getClass("Issue").getProperty("out_Issue__project_link")
            assertEquals(if (required) "1" else "0", bag.min)
            assertEquals("1", bag.max)
            assertEquals(required, bag.isMandatory)
            assertEquals(required, bag.isNotNull)
        }

        install(ProjectCodeIssueV2, CodedProject)
        assertOptionalRows()
        val completedStaged = listOf("backfill", "observe")
        assertEquals(completedStaged, executions)
        assertBounds(required = false)
        val fill = MigrationScript("fill-before-requiring-project") {
            executions += "fill"
            val issue = rows("Issue").single { it.requireText("name") == "unmatched" }
            assertNull(issue.linkedRow(link))
            issue.setLink(link, rows("Project").single { it.requireText("code") == "repair" })
            assertEquals("repair", issue.linkedRow(link)?.requireText("code"))
        }
        val finalCatalog = catalog + fill
        install(ProjectCodeIssueV3, CodedProject)
        repeat(2) {
            start(OPEN_EXISTING, finalCatalog) { store ->
                store.transactional {
                    val issues = ProjectCodeIssueV3.all().toList()
                    assertEquals(required, issues.associate { it.name to it.project.code })
                    assertEquals(originalIds.first, issues.associate { it.name to it.xdId })
                    assertEquals(originalIds.second, CodedProject.all().toList().associate { it.code to it.xdId })
                }
            }
            assertBounds(required = true, scripts = finalCatalog)
            assertEquals(completedStaged + "fill", executions)
        }
        assertUnpublished()
    }

    @Test
    fun relaxesOnlyChangedRequirementsAndRollsThemBackOnScriptFailure() = isolated {
        install(ProjectCodeIssueV3, CodedProject)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val core = CodedProject.new { code = "core" }
                for (key in listOf("release", "keep")) ProjectCodeIssueV3.new {
                    name = key; projectCode = "core"; project = core
                }
            }
        }
        install(RelaxedProjectIssue, CodedProject)
        val link = directed(optionalOne("Issue", "project"), "Project")
        var runs = 0
        var fail = true
        val abort = IllegalStateException("abort after releasing project and code")
        val release = MigrationScript("release-project") {
            runs++
            val issue = rows("Issue").single { it.requireText("name") == "release" }
            assertEquals("core", issue.requireText("projectCode"))
            assertEquals("core", issue.linkedRow(link)?.requireText("code"))
            issue.writeText("projectCode", null)
            issue.setLink(link, null)
            assertNull(issue.linkedRow(link))
            issue.writeText("routingLabel", "unassigned")
            if (fail) throw abort
        }
        fun checkConstraints(required: Boolean) = readDisk { session ->
            val issue = session.schema.getClass("Issue")
            val project = issue.getProperty("out_Issue__project_link")
            assertEquals(if (required) "1" else "0", project.min)
            assertEquals("1", project.max)
            for (field in listOf(project, issue.getProperty("projectCode"))) {
                assertEquals(required, field.isMandatory)
                assertEquals(required, field.isNotNull)
            }
            assertTrue(issue.getProperty("name").isMandatory && issue.getProperty("name").isNotNull)
            assertEquals(!required, issue.getProperty("routingLabel").isMandatory)
            assertEquals(!required, issue.getProperty("routingLabel").isNotNull)
        }
        assertSame(abort, rejectStart(OPEN_EXISTING, listOf(release)))
        checkConstraints(required = true)
        readDisk { session ->
            assertEquals(listOf(release.id), ScalarMigrationScripts(listOf(release)).pendingIds(session))
            session.activeTransaction.query("select projectCode, routingLabel from Issue where name = 'release'").use {
                val row = it.toList().single()
                assertEquals("core", row.getProperty<String>("projectCode"))
                assertNull(row.getProperty<String>("routingLabel"))
            }
        }
        fail = false
        val complete = listOf(release, MigrationScript("summarize-retained-project") {
            val keep = rows("Issue").single { it.requireText("name") == "keep" }
            keep.writeText("routingLabel", keep.linkedRow(link)?.requireText("code"))
        })
        repeat(2) {
            start(OPEN_EXISTING, complete) { store ->
                store.transactional {
                    val issues = RelaxedProjectIssue.all().toList().associateBy { it.name }
                    val released = issues.getValue("release")
                    assertNull(released.projectCode)
                    assertNull(released.project)
                    assertEquals("unassigned", released.routingLabel)
                    assertEquals("core", issues.getValue("keep").project?.code)
                    assertEquals("core", issues.getValue("keep").routingLabel)
                }
            }
            checkConstraints(required = false)
        }
        assertEquals(2, runs)
    }

    @Test
    fun installsRequiredProjectOnAnEmptySourceWithoutADummyAssignment() = isolated {
        install(ProjectCodeIssueV1, CodedProject)
        start(CREATE_ONLY) { store -> store.transactional { CodedProject.new { code = "core" } } }
        install(ProjectCodeIssueV3, CodedProject)
        var runs = 0
        val catalog = listOf(MigrationScript("set-project") {
            runs++
            for (issue in rows("Issue")) {
                issue.setLink(directed(requiredOne("Issue", "project"), "Project"), rows("Project").single())
            }
        })
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional {
                ProjectCodeIssueV3.new {
                    name = "first"; projectCode = "core"; project = CodedProject.all().toList().single()
                }
            }
        }
        start(OPEN_EXISTING, catalog) { store ->
            store.transactional { assertEquals("core", ProjectCodeIssueV3.all().toList().single().project.code) }
        }
        assertEquals(1, runs)
        readDisk { session ->
            val field = session.schema.getClass("Issue").getProperty("out_Issue__project_link")
            assertEquals("1", field.min)
            assertTrue(field.isMandatory && field.isNotNull)
        }
    }

    @Test
    fun finalizesRequiredLinksOnlyAfterAllScriptsAndRollsBackMixedChangesOnScriptFailure() = isolated {
        install(MixedRoutingIssueV1, Reviewer, IssueProject, DirectedWatcher)
        start(CREATE_ONLY) { store ->
            store.transactional {
                IssueProject.new { name = "Core" }
                DirectedWatcher.new { name = "Ada" }
                MixedRoutingIssueV1.new { name = "first" }
                MixedRoutingIssueV1.new { name = "second" }
            }
        }
        install(RequiredRoutingIssue, Reviewer, IssueProject, DirectedWatcher)
        val link = directed(requiredOne("Issue", "project"), "Project")
        val watchers = directed(zeroOrMany("Issue", "watchers"), "Watcher")
        val assign = MigrationScript("assign-first") {
            val issue = rows("Issue").single { it.requireText("name") == "first" }
            issue.addLink(watchers, rows("Watcher").single())
            issue.setLink(link, rows("Project").single())
        }
        val finish = MigrationScript("assign-rest") {
            for (issue in rows("Issue")) {
                if (issue.linkedRow(link) == null) issue.setLink(link, rows("Project").single())
            }
        }
        val abort = IllegalStateException("abort after editing mixed relationships and their summary")
        var fail = true
        val summarize = MigrationScript("record-project") {
            for (issue in rows("Issue")) issue.writeText("routingSummary", checkNotNull(issue.linkedRow(link)).requireText("name"))
            if (fail) throw abort
        }
        val complete = listOf(assign, finish, summarize)
        assertSame(abort, rejectStart(OPEN_EXISTING, complete))
        readDisk { session ->
            assertNull(session.schema.getClass("Issue__project_link"))
            assertEquals(complete.map { it.id }, ScalarMigrationScripts(complete).pendingIds(session))
            session.activeTransaction.query("select from Issue__watchers_link").use { assertFalse(it.entityStream().iterator().hasNext()) }
            session.activeTransaction.query("select from Issue").use { rows ->
                rows.toList().forEach { assertNull(it.getProperty<String>("routingSummary")) }
            }
        }
        fail = false
        repeat(2) {
            start(OPEN_EXISTING, complete) { store ->
                store.transactional {
                    val issues = RequiredRoutingIssue.all().toList().associateBy { it.name }
                    assertEquals(setOf("first", "second"), issues.keys)
                    for (issue in issues.values) {
                        assertEquals("Core", issue.project.name)
                        assertEquals("Core", issue.routingSummary)
                    }
                    assertEquals("Ada", issues.getValue("first").watchers.toList().single().name)
                    assertTrue(issues.getValue("second").watchers.toList().isEmpty())
                }
            }
        }
    }

    @Test
    fun mixesInstalledAndFirstUseLinksAcrossDirectAndSteppedUpgrades() = isolated {
        data class Links(val reviewer: String?, val project: String?, val watchers: Set<String>) {
            fun summary() = "${reviewer ?: "-"}|${project ?: "-"}|${watchers.sorted().joinToString(",")}"
        }
        val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val project = directed(optionalOne("Issue", "project"), "Project")
        val watchers = directed(zeroOrMany("Issue", "watchers"), "Watcher")
        val original = mapOf(
            "moving" to Links("left", null, setOf("keep")),
            "untouched" to Links("right", null, setOf("add", "stay")),
        )
        val changed = original + ("moving" to Links("right", "launch", setOf("keep", "add")))
        val direct = "mixed-direct"
        val stepped = "mixed-stepped"
        val reversed = "mixed-reversed"
        val writes = "move-reviewer-create-project-add-watcher"
        val summarize = "summarize-routing"
        val allIds = listOf(writes, summarize)
        install(MixedRoutingIssueV1, Reviewer, IssueProject, DirectedWatcher)
        val identities = listOf(direct, stepped, reversed).associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val left = Reviewer.new { name = "left" }
                    val right = Reviewer.new { name = "right" }
                    val launch = IssueProject.new { name = "launch" }
                    val keep = DirectedWatcher.new { name = "keep" }
                    val add = DirectedWatcher.new { name = "add" }
                    val stay = DirectedWatcher.new { name = "stay" }
                    val moving = MixedRoutingIssueV1.new { name = "moving"; this.reviewer = left; this.watchers.add(keep) }
                    val untouched = MixedRoutingIssueV1.new {
                        name = "untouched"
                        this.reviewer = right
                        this.watchers.add(add)
                        this.watchers.add(stay)
                    }
                    mapOf(
                        "Issue" to mapOf("moving" to moving.xdId, "untouched" to untouched.xdId),
                        "Reviewer" to mapOf("left" to left.xdId, "right" to right.xdId),
                        "Project" to mapOf("launch" to launch.xdId),
                        "Watcher" to mapOf("keep" to keep.xdId, "add" to add.xdId, "stay" to stay.xdId),
                    )
                }
            }
        }

        val injected = IllegalStateException("after observing and writing all mixed routing state")
        var abort = true
        fun catalog(executions: MutableList<String>, createFirst: Boolean = false) = listOf(
            MigrationScript(writes) {
                executions += writes
                val issue = rows("Issue").single { it.requireText("name") == "moving" }
                fun setProject() {
                    assertNull(issue.linkedRow(project))
                    issue.setLink(project, rows("Project").single { it.requireText("name") == "launch" })
                }
                if (createFirst) setProject()
                val next = rows("Reviewer").single { it.requireText("name") == "right" }
                issue.setLink(reviewer, next)
                if (!createFirst) setProject()
                issue.addLink(watchers, rows("Watcher").single { it.requireText("name") == "add" })
            },
            MigrationScript(summarize) {
                executions += summarize
                val actual = rows("Issue").associate { issue ->
                    val links = Links(
                        issue.linkedRow(reviewer)?.requireText("name"),
                        issue.linkedRow(project)?.requireText("name"),
                        issue.linkedRows(watchers).map { it.requireText("name") }.toSet(),
                    )
                    issue.writeText("routingSummary", links.summary())
                    issue.requireText("name") to links
                }
                assertEquals(changed, actual)
                if (abort) throw injected
            },
        )

        val directRuns = mutableListOf<String>()
        val steppedRuns = mutableListOf<String>()
        val reversedRuns = mutableListOf<String>()
        val directCatalog = catalog(directRuns)
        val steppedCatalog = catalog(steppedRuns)
        val reversedCatalog = catalog(reversedRuns, createFirst = true)
        install(MixedRoutingIssueV2, Reviewer, IssueProject, DirectedWatcher)
        start(OPEN_EXISTING, steppedCatalog.take(1), stepped) { store ->
            store.transactional {
                assertEquals(changed, MixedRoutingIssueV2.all().toList().associate {
                    it.name to Links(it.reviewer?.name, it.project?.name, it.watchers.toList().map { row -> row.name }.toSet())
                })
            }
        }
        assertEquals(listOf(writes), steppedRuns)

        fun assertFailed(database: String, catalog: List<MigrationScript>, pending: List<String>, links: Map<String, Links>) =
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(catalog).readState(session)
                assertEquals(pending, state.pendingIds)
                val hasProject = links == changed
                val edge = "Issue__project_link"
                assertEquals(hasProject, session.schema.getClass(edge) != null)
                assertEquals(hasProject, session.schema.getClass("Issue").getProperty("out_$edge") != null)
                assertEquals(hasProject, session.schema.getClass("Project").getProperty("in_$edge") != null)
                assertEquals(hasProject, session.schema.indexExists("${edge}_in_out_unique"))
                val tx = session.activeTransaction
                fun vertices(type: String) = tx.query("select from $type").use { rows ->
                    rows.entityStream().iterator().asSequence().map { it as EntityImpl }.toList()
                }
                fun names(type: String): Map<RID, String> = vertices(type).associate {
                    it.identity to assertNotNull(it.getProperty<String>("name"))
                }
                val reviewers = names("Reviewer")
                val projects = names("Project")
                val members = names("Watcher")
                fun targets(issue: EntityImpl, field: String, names: Map<RID, String>): Set<String> {
                    val bag = issue.rawEntries.singleOrNull { it.key == field && it.value.exists() }?.value?.value as? LinkBag
                    return bag?.iterator()?.asSequence()?.map { names.getValue(it.secondaryRid()) }?.toSet().orEmpty()
                }
                assertEquals(links, vertices("Issue").associate { issue ->
                    assertNull(issue.getProperty<String>("routingSummary"))
                    assertNotNull(issue.getProperty<String>("name")) to Links(
                        targets(issue, "out_Issue__reviewer_link", reviewers).singleOrNull(),
                        targets(issue, "out_Issue__project_link", projects).singleOrNull(),
                        targets(issue, "out_Issue__watchers_link", members),
                    )
                })
            }

        install(MixedRoutingIssueV3, Reviewer, IssueProject, DirectedWatcher)
        for ((database, scripts) in listOf(direct to directCatalog, stepped to steppedCatalog)) {
            val failure = rejectStart(OPEN_EXISTING, scripts, database)
            assertTrue(generateSequence(failure) { it.cause }.any { it === injected }, "$failure")
        }
        assertFailed(direct, directCatalog, allIds, original)
        assertFailed(stepped, steppedCatalog, listOf(summarize), changed)
        assertEquals(allIds, directRuns)
        assertEquals(allIds, steppedRuns)

        abort = false
        for ((database, scripts) in listOf(direct to directCatalog, stepped to steppedCatalog, reversed to reversedCatalog)) {
            repeat(2) {
                start(OPEN_EXISTING, scripts, database) { store ->
                    store.transactional {
                        val issues = MixedRoutingIssueV3.all().toList()
                        assertEquals(changed, issues.associate {
                            it.name to Links(it.reviewer?.name, it.project?.name, it.watchers.toList().map { row -> row.name }.toSet())
                        })
                        assertEquals(changed.mapValues { it.value.summary() }, issues.associate { it.name to it.routingSummary })
                        val originalIds = identities.getValue(database)
                        assertEquals(originalIds.getValue("Issue"), issues.associate { it.name to it.xdId })
                        assertEquals(originalIds.getValue("Reviewer"), Reviewer.all().toList().associate { it.name to it.xdId })
                        assertEquals(originalIds.getValue("Project"), IssueProject.all().toList().associate { it.name to it.xdId })
                        assertEquals(originalIds.getValue("Watcher"), DirectedWatcher.all().toList().associate { it.name to it.xdId })
                    }
                }
            }
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(scripts).readState(session)
                assertTrue(state.pendingIds.isEmpty())
                val summary = session.schema.getClass("Issue").getProperty("routingSummary")
                assertTrue(summary.isMandatory && summary.isNotNull)
            }
        }
        assertEquals(allIds + allIds, directRuns)
        assertEquals(allIds + summarize, steppedRuns)
        assertEquals(allIds, reversedRuns)
        assertUnpublished()
    }

    @Test
    fun updatesRequiredAndReciprocalRelationshipsInOneScript() = isolated {
        install(TeamIssue, TeamWatcher, Owner)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Owner.new { name = "Kai" }
                Owner.new { name = "Sam" }
                val ada = TeamWatcher.new { name = "Ada" }
                TeamWatcher.new { name = "Cam" }
                TeamIssue.new { name = "move"; owner = kai; watchers.add(ada) }
                TeamIssue.new { name = "keep"; owner = kai; watchers.add(ada) }
            }
        }
        val catalog = listOf(MigrationScript("change-team") {
            val owner = directed(requiredOne("Issue", "owner"), target = "Owner")
            val (watchers, watched) = bidirectional(
                zeroOrMany("Issue", "watchers"), zeroOrMany("Watcher", "watchedIssues")
            )
            val moving = rows("Issue").single { it.requireText("name") == "move" }
            val ada = rows("Watcher").single { it.requireText("name") == "Ada" }
            val cam = rows("Watcher").single { it.requireText("name") == "Cam" }
            moving.addLink(watchers, cam)
            moving.setLink(owner, rows("Owner").single { it.requireText("name") == "Sam" })
            ada.removeLink(watched, moving)
            assertEquals("move", cam.linkedRows(watched).single().requireText("name"))
            assertEquals("keep", ada.linkedRows(watched).single().requireText("name"))
            assertEquals("Cam", moving.linkedRows(watchers).single().requireText("name"))
            assertEquals("Sam", moving.linkedRow(owner)?.requireText("name"))
        })
        repeat(2) {
            start(OPEN_EXISTING, catalog) { store ->
                store.transactional {
                    val issues = TeamIssue.all().toList()
                    assertEquals(mapOf("move" to "Sam", "keep" to "Kai"), issues.associate { it.name to it.owner.name })
                    assertEquals(mapOf("move" to "Cam", "keep" to "Ada"),
                        issues.associate { it.name to it.watchers.toList().single().name })
                    assertEquals(mapOf("Cam" to "move", "Ada" to "keep"),
                        TeamWatcher.all().toList().associate { it.name to it.watchedIssues.toList().single().name })
                }
            }
        }
    }

    @Test
    fun createsOperationLocalProjectLayoutWithOrWithoutAssignmentsAndRollsBackOnFailure() = isolated {
        val link = directed(optionalOne("Issue", "project"), "Project")
        val expected = mapOf("alpha" to "a", "beta" to "b", "unmatched" to null)
        val trial = "first-use"
        val unassigned = "unassigned"
        val collision = "occupied"
        val attempt = listOf("set-projects", "observe-projects")
        install(ProjectCodeIssueV1, CodedProject)
        val originalIds = listOf(trial, unassigned, collision).associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val projects = listOf("a", "b").associateWith { code -> CodedProject.new { this.code = code }.xdId }
                    val issues = expected.mapValues { (label, code) ->
                        ProjectCodeIssueV1.new { name = label; projectCode = code ?: "missing" }.xdId
                    }
                    issues to projects
                }
            }
        }
        withDiskMigrationTarget(base, collision, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            target.withSession { session ->
                val tx = session.begin()
                session.schema.getClass("Issue").createProperty("out_Issue__project_link", PropertyType.STRING)
                tx.commit()
            }
        }

        install(ProjectCodeIssueV2, CodedProject)
        val executions = mutableListOf<String>()
        val injected = IllegalStateException("after first-use project assignments")
        var abort = true
        val catalog = listOf(
            MigrationScript(attempt[0]) {
                executions += attempt[0]
                val issues = rows("Issue").toList()
                issues.single { it.requireText("name") == "unmatched" }.writeText("projectCode", "still-missing")
                val projects = rows("Project").associateBy { it.requireText("code") }
                for (issue in issues) {
                    assertNull(issue.linkedRow(link))
                    projects[issue.requireText("projectCode")]?.let { issue.setLink(link, it) }
                }
            },
            MigrationScript(attempt[1]) {
                executions += attempt[1]
                val issues = rows("Issue").toList()
                assertEquals(expected, issues.associate { it.requireText("name") to it.linkedRow(link)?.requireText("code") })
                assertEquals("still-missing", issues.single { it.requireText("name") == "unmatched" }.requireText("projectCode"))
                if (abort) throw injected
            },
        )

        rejectStart(OPEN_EXISTING, catalog, collision)
        assertTrue(executions.isEmpty())
        readDisk(collision) { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertEquals(attempt, state.pendingIds)
            assertEquals(PropertyType.STRING, session.schema.getClass("Issue").getProperty("out_Issue__project_link").type)
            assertNull(session.schema.getClass("Issue__project_link"))
            assertNull(session.schema.getClass("Project").getProperty("in_Issue__project_link"))
        }

        fun assertAbsent(database: String, scripts: List<MigrationScript>) = readDisk(database) { session ->
            val state = ScalarMigrationScripts(scripts).readState(session)
            assertEquals(scripts.map { it.id }, state.pendingIds)
            assertNull(session.schema.getClass("Issue__project_link"))
            assertFalse(session.schema.indexExists("Issue__project_link_in_out_unique"))
            assertNull(session.schema.getClass("Issue").getProperty("out_Issue__project_link"))
            assertNull(session.schema.getClass("Project").getProperty("in_Issue__project_link"))
        }
        var looked = false
        val noMatch = listOf(MigrationScript("no-project-match") {
            val project = rows("Project").first()
            for (issue in rows("Issue").filter { it.requireText("name") == "nonexistent" }) issue.setLink(link, project)
            assertNull(rows("Issue").first().linkedRow(link))
            looked = true
        })
        start(OPEN_EXISTING, noMatch, unassigned) { store ->
            store.transactional {
                assertTrue(ProjectCodeIssueV2.all().toList().all { it.project == null })
            }
        }
        assertTrue(looked)
        readDisk(unassigned) { session ->
            assertTrue(ScalarMigrationScripts(noMatch).pendingIds(session).isEmpty())
            assertTrue(session.schema.indexExists("Issue__project_link_in_out_unique"))
        }
        assertSame(injected, rejectStart(OPEN_EXISTING, catalog, trial))
        assertEquals(attempt, executions)
        assertAbsent(trial, catalog)
        install(ProjectCodeIssueV1, CodedProject)
        start(OPEN_EXISTING, databaseName = trial) { store ->
            store.transactional {
                assertEquals("missing", ProjectCodeIssueV1.all().toList().single { it.name == "unmatched" }.projectCode)
            }
        }

        install(ProjectCodeIssueV2, CodedProject)
        abort = false
        fun assertReopens(database: String) = start(OPEN_EXISTING, catalog, database) { store ->
            store.transactional {
                val issues = ProjectCodeIssueV2.all().toList()
                assertEquals(expected, issues.associate { it.name to it.project?.code })
                assertEquals("still-missing", issues.single { it.name == "unmatched" }.projectCode)
                val (issueIds, projectIds) = originalIds.getValue(database)
                assertEquals(issueIds, issues.associate { it.name to it.xdId })
                assertEquals(projectIds, CodedProject.all().toList().associate { it.code to it.xdId })
            }
        }
        repeat(2) { assertReopens(trial) }
        readDisk(trial) { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertTrue(state.pendingIds.isEmpty())
            assertTrue(session.schema.indexExists("Issue__project_link_in_out_unique"))
            val tx = session.activeTransaction
            fun vertices(name: String) = tx.query("select from $name").use { rows ->
                rows.entityStream().iterator().asSequence().map { it as EntityImpl }.toList()
            }
            fun EntityImpl.roles(name: String): Map<RID, RID> {
                val bag = rawEntries.singleOrNull { it.key == name && it.value.exists() }?.value?.value as? LinkBag
                return bag?.iterator()?.asSequence()?.associate { it.primaryRid() to it.secondaryRid() }.orEmpty()
            }
            val issues = vertices("Issue").associateBy { it.getProperty<String>("name") }
            val projects = vertices("Project").associateBy { it.getProperty<String>("code") }
            for ((label, code) in expected) {
                val issue = issues.getValue(label)
                val outgoing = issue.roles("out_Issue__project_link")
                if (code == null) assertTrue(outgoing.isEmpty())
                else {
                    val project = projects.getValue(code)
                    val edge = outgoing.keys.single()
                    assertEquals(project.identity, outgoing.getValue(edge))
                    assertEquals(mapOf(edge to issue.identity), project.roles("in_Issue__project_link"))
                }
            }
        }
        assertEquals(attempt + attempt, executions)

        assertUnpublished()
    }

    @Test
    fun addsAProjectLinkWithAtomicRetryAndNoReplay() = isolated {
        val link = directed(optionalOne("Issue", "project"), "Project")
        val preparedEdge = "Issue__project_link"
        val retry = "retry"
        val ambiguous = "ambiguous"
        val assignments = mapOf("alpha" to "a", "beta" to "b", "unmatched" to null)
        install(ProjectCodeIssueV1, CodedProject)
        val ids = listOf(retry, ambiguous).associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    CodedProject.new { code = "a" }
                    CodedProject.new { code = "b" }
                    if (database == ambiguous) CodedProject.new { code = "b" }
                    ProjectCodeIssueV1.new { name = "alpha"; projectCode = "a" }
                    ProjectCodeIssueV1.new { name = "beta"; projectCode = "b" }
                    ProjectCodeIssueV1.new { name = "unmatched"; projectCode = "missing" }
                    ProjectCodeIssueV1.all().toList().associate { it.name to it.xdId } to
                        CodedProject.all().toList().groupBy({ it.code }, { it.xdId }).mapValues { it.value.toSet() }
                }
            }
        }
        install(ProjectCodeIssueV2, CodedProject)
        var wrongDescriptorRan = false
        val wrongDescriptor = MigrationScript("wrong-project-description") {
            wrongDescriptorRan = true
            val issue = rows("Issue").single { it.requireText("name") == "alpha" }
            issue.setLink(directed(requiredOne("Issue", "project"), "Project"), rows("Project").first())
        }
        rejectStart(OPEN_EXISTING, listOf(wrongDescriptor), retry)
        assertTrue(wrongDescriptorRan)
        readDisk(retry) { session ->
            assertNull(session.schema.getClass(preparedEdge))
            assertNull(session.schema.getClass("Issue").getProperty("out_$preparedEdge"))
            assertNull(session.schema.getClass("Project").getProperty("in_$preparedEdge"))
        }

        val aborted = IllegalStateException("injected abort after project assignments")
        var abortAfterAssignments = false
        var attemptedAssignments = 0
        var executions = 0
        val script = MigrationScript("populate-project") {
            executions++
            val projects = rows("Project").groupBy { it.requireText("code") }
            val edits = rows("Issue").sortedBy { it.requireText("name") }.mapNotNull { issue ->
                val code = issue.requireText("projectCode")
                val matches = projects[code].orEmpty()
                check(matches.size <= 1) { "Ambiguous project code: $code" }
                matches.singleOrNull()?.let { issue to it }
            }
            attemptedAssignments++
            for ((issue, target) in edits) issue.setLink(link, target)
            if (abortAfterAssignments) throw aborted
        }
        val catalog = listOf(script)

        fun assertUninstalled(database: String) = readDisk(database) { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertEquals(listOf("populate-project"), state.pendingIds)
            assertNull(session.schema.getClass(preparedEdge))
            assertNull(session.schema.getClass("Issue").getProperty("out_$preparedEdge"))
            assertNull(session.schema.getClass("Project").getProperty("in_$preparedEdge"))
            assertFalse(session.schema.indexExists("${preparedEdge}_in_out_unique"))
        }
        val duplicate = rejectStart(OPEN_EXISTING, catalog, ambiguous)
        assertEquals("Ambiguous project code: b", duplicate.message)
        assertEquals(1, executions)
        assertEquals(0, attemptedAssignments)
        assertUninstalled(ambiguous)

        abortAfterAssignments = true
        assertSame(aborted, rejectStart(OPEN_EXISTING, catalog, retry))
        assertEquals(2, executions)
        assertEquals(1, attemptedAssignments)
        assertUninstalled(retry)

        fun assertLinked() = start(OPEN_EXISTING, catalog, retry) { store ->
            store.transactional {
                val issues = ProjectCodeIssueV2.all().toList()
                assertEquals(assignments, issues.associate { it.name to it.project?.code })
                val (issueIds, projectIds) = ids.getValue(retry)
                assertEquals(issueIds, issues.associate { it.name to it.xdId })
                assertEquals(projectIds, CodedProject.all().toList().groupBy({ it.code }, { it.xdId }).mapValues { it.value.toSet() })
            }
        }
        abortAfterAssignments = false
        assertLinked()
        assertEquals(3, executions)
        assertEquals(2, attemptedAssignments)
        readDisk(retry) { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertTrue(state.pendingIds.isEmpty())
            assertEquals(preparedEdge, session.schema.getClass("Issue").getProperty("out_$preparedEdge").linkedClass?.name)
            assertEquals(preparedEdge, session.schema.getClass("Project").getProperty("in_$preparedEdge").linkedClass?.name)
            assertTrue(session.schema.indexExists("${preparedEdge}_in_out_unique"))
        }
        assertLinked()
        assertEquals(3, executions)
        assertEquals(2, attemptedAssignments)
        assertUnpublished()
    }

    @Test
    fun readOnlyReviewerScriptsComposeAcrossDirectAndSteppedUpgrades() = isolated {
        install(ReviewIssue, Reviewer)
        val observations = mutableListOf<String>()
        val v2 = MigrationScript("read-reviewer") {
            val reviewer = directed(optionalOne("ReviewIssue", "reviewer"), "Reviewer")
            observations += "V2:" + assertNotNull(rows(reviewer.owner).single().linkedRow(reviewer)).requireText("name")
        }
        val v3 = MigrationScript("check-reviewer") {
            val reviewer = directed(optionalOne("ReviewIssue", "reviewer"), target = "Reviewer")
            observations += "V3:" + assertNotNull(rows(reviewer.owner).single().linkedRow(reviewer)).requireText("name")
        }
        val catalog = listOf(v2, v3)
        for (database in listOf("direct", "stepped")) {
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val ada = Reviewer.new { name = "Ada" }
                    ReviewIssue.new { name = "42"; reviewer = ada }
                }
            }
            observations.clear()
            if (database == "stepped") {
                start(OPEN_EXISTING, listOf(v2), database) {}
                assertEquals(listOf("V2:Ada"), observations)
            }
            start(OPEN_EXISTING, catalog, database) {}
            assertEquals(listOf("V2:Ada", "V3:Ada"), observations)
            readDisk(database) { session ->
                val state = ScalarMigrationScripts(catalog).readState(session)
                assertTrue(state.pendingIds.isEmpty())
            }
        }
    }

    @Test
    fun commitsInstalledLinkEditsAndHistoryBeforeRuntimeOpens() = isolated {
        val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val project = directed(optionalOne("Issue", "project"), "Project")
        val before = mapOf("moving" to ("left" to "current"), "untouched" to ("right" to "other"))
        val after = before + ("moving" to ("right" to "other"))
        val trial = "pair"
        val cold = "pair-cold"
        val attempt = listOf("locally-move-reviewer", "locally-move-project", "observe-both-moves")
        install(DualLinkIssue, Reviewer, IssueProject)
        fun identities() = Triple(
            DualLinkIssue.all().toList().associate { it.name to it.xdId },
            Reviewer.all().toList().associate { it.name to it.xdId },
            IssueProject.all().toList().associate { it.name to it.xdId },
        )
        val originalIds = listOf(trial, cold).associateWith { database ->
            start(CREATE_ONLY, databaseName = database) { store ->
                store.transactional {
                    val left = Reviewer.new { name = "left" }
                    val right = Reviewer.new { name = "right" }
                    val current = IssueProject.new { name = "current" }
                    val other = IssueProject.new { name = "other" }
                    DualLinkIssue.new { name = "moving"; this.reviewer = left; this.project = current }
                    DualLinkIssue.new { name = "untouched"; this.reviewer = right; this.project = other }
                    identities()
                }
            }
        }

        val abort = IllegalStateException("after observing both operation-local moves")
        var fail = true
        val executions = mutableListOf<String>()
        val catalog = listOf(
            MigrationScript(attempt[0]) {
                executions += attempt[0]
                val issue = rows("Issue").single { it.requireText("name") == "moving" }
                val next = rows("Reviewer").single { it.requireText("name") == "right" }
                issue.setLink(reviewer, next)
            },
            MigrationScript(attempt[1]) {
                executions += attempt[1]
                val issue = rows("Issue").single { it.requireText("name") == "moving" }
                val next = rows("Project").single { it.requireText("name") == "other" }
                issue.setLink(project, next)
            },
            MigrationScript(attempt[2]) {
                executions += attempt[2]
                val actual = rows("Issue").associate {
                    it.requireText("name") to (it.linkedRow(reviewer)?.requireText("name") to
                        it.linkedRow(project)?.requireText("name"))
                }
                assertEquals(after, actual)
                if (fail) throw abort
            },
        )
        val scripts = ScalarMigrationScripts(catalog)
        fun assertOrdinary(database: String, store: TransientEntityStoreImpl, moved: Boolean) = store.transactional {
            val actual = DualLinkIssue.all().toList().associate { it.name to (it.reviewer?.name to it.project?.name) }
            assertEquals(if (moved) after else before, actual)
            assertEquals(originalIds.getValue(database), identities())
        }

        assertSame(abort, rejectStart(OPEN_EXISTING, catalog, trial))
        assertEquals(attempt, executions)
        readDisk(trial) { session ->
            val state = scripts.readState(session)
            assertEquals(attempt, state.pendingIds)
        }
        start(OPEN_EXISTING, databaseName = trial) { assertOrdinary(trial, it, moved = false) }

        fail = false
        start(OPEN_EXISTING, catalog, trial) { assertOrdinary(trial, it, moved = true) }
        // Stop immediately after the script transaction, without any readiness callback.
        val capture = XdModel.captureMigrationDeclarations()
        withDiskMigrationTarget(base, cold, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            val scope = target.withSession { session ->
                session.read { RelationshipPlan.create(capture).acquireOriginal(session) }
            }
            target.withSession { session ->
                val tx = session.begin()
                scripts.runPending(session, emptyMap(), operationLocalLink = scope)
                tx.commit()
            }
        }
        readDisk(cold) { session ->
            val state = scripts.readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }
        assertEquals(attempt + attempt + attempt, executions)
        for (database in listOf(trial, cold)) {
            repeat(2) { start(OPEN_EXISTING, catalog, database) { assertOrdinary(database, it, moved = true) } }
            readDisk(database) { session ->
                val state = scripts.readState(session)
                assertEquals(emptyList(), state.pendingIds)
            }
        }
        assertEquals(attempt + attempt + attempt, executions)
        assertUnpublished()
    }

    @Test
    fun editsOnlySelectedCurrentAndOmittedLinksAcrossRowsAndScripts() = isolated {
        install(ThreeLinkIssue, Reviewer, IssueProject)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val kai = Reviewer.new { name = "Kai" }
                val sam = Reviewer.new { name = "Sam" }
                val core = IssueProject.new { name = "Core" }
                ThreeLinkIssue.new { name = "first"; reviewer = kai; author = sam; project = core }
                ThreeLinkIssue.new { name = "second"; author = kai }
            }
        }
        install(DualLinkIssue, Reviewer, IssueProject)
        val changes = listOf(
            MigrationScript("move-author-and-reviewers") {
                val author = directed(optionalOne("Issue", "author"), "Reviewer")
                val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
                val sam = rows("Reviewer").single { it.requireText("name") == "Sam" }
                for (issue in rows("Issue")) {
                    if (issue.requireText("name") == "second") issue.setLink(author, sam)
                    issue.setLink(reviewer, sam)
                }
            },
            MigrationScript("resolve-reviewer-conflict") {
                val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
                val first = rows("Issue").single { it.requireText("name") == "first" }
                assertEquals("Sam", first.linkedRow(reviewer)?.requireText("name"))
                first.setLink(reviewer, rows("Reviewer").single { it.requireText("name") == "Kai" })
            },
        )
        start(OPEN_EXISTING, changes) { store ->
            store.transactional {
                val issues = DualLinkIssue.all().toList().associateBy { it.name }
                assertEquals("Kai", issues.getValue("first").reviewer?.name)
                assertEquals("Sam", issues.getValue("second").reviewer?.name)
            }
        }
        val completed = changes.map { script -> MigrationScript(script.id) { error("Replayed ${script.id}") } }
        start(OPEN_EXISTING, completed) { store ->
            store.transactional { assertEquals(2, DualLinkIssue.all().toList().size) }
        }
        install(ThreeLinkIssue, Reviewer, IssueProject)
        start(OPEN_EXISTING, completed) { store ->
            store.transactional {
                val issues = ThreeLinkIssue.all().toList().associateBy { it.name }
                assertEquals("Sam", issues.getValue("second").author?.name)
                assertEquals("Core", issues.getValue("first").project?.name)
                assertNull(issues.getValue("second").project)
            }
        }
    }

    @Test
    fun refusesWrongProjectDescriptorAfterMovingReviewerAndRollsBack() = isolated {
        install(DualLinkIssue, Reviewer, IssueProject)
        val before = mapOf("moving" to ("left" to "current"), "untouched" to ("right" to "other"))
        val after = before + ("moving" to ("right" to "current"))
        fun identities() = Triple(
            DualLinkIssue.all().toList().associate { it.name to it.xdId },
            Reviewer.all().toList().associate { it.name to it.xdId },
            IssueProject.all().toList().associate { it.name to it.xdId },
        )
        val originalIds = start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Reviewer.new { name = "left" }
                val right = Reviewer.new { name = "right" }
                val current = IssueProject.new { name = "current" }
                val other = IssueProject.new { name = "other" }
                DualLinkIssue.new { name = "moving"; reviewer = left; project = current }
                DualLinkIssue.new { name = "untouched"; reviewer = right; project = other }
                identities()
            }
        }

        fun assertOrdinary(store: TransientEntityStoreImpl, moved: Boolean) = store.transactional {
            val actual = DualLinkIssue.all().toList().associate { it.name to (it.reviewer?.name to it.project?.name) }
            assertEquals(if (moved) after else before, actual)
            assertEquals(originalIds, identities())
        }
        start(OPEN_EXISTING) { assertOrdinary(it, moved = false) }

        val reviewer = directed(optionalOne("Issue", "reviewer"), "Reviewer")
        val wrongProject = directed(requiredOne("Issue", "project"), "Project")
        val executions = mutableListOf<String>()
        val attempt = listOf("move-reviewer-only", "observe-and-check-description")
        var attemptWrongProject = true
        val move = MigrationScript(attempt[0]) {
            executions += "move-reviewer-only"
            val issue = rows("Issue").single { it.requireText("name") == "moving" }
            val right = rows("Reviewer").single { it.requireText("name") == "right" }
            issue.setLink(reviewer, right)
        }
        val observe = MigrationScript(attempt[1]) {
            executions += attempt[1]
            val actual = rows("Issue").associate { it.requireText("name") to it.linkedRow(reviewer)?.requireText("name") }
            assertEquals(mapOf("moving" to "right", "untouched" to "right"), actual)
            if (attemptWrongProject) {
                val issue = rows("Issue").single { it.requireText("name") == "moving" }
                val other = rows("Project").single { it.requireText("name") == "other" }
                issue.setLink(wrongProject, other)
            }
        }
        val catalog = listOf(move, observe)
        val failed = rejectStart(OPEN_EXISTING, catalog)
        assertTrue(failed.message.orEmpty().contains("project"), "The post-move wrong-width descriptor must be refused: $failed")
        assertEquals(attempt, executions)
        readDisk { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertEquals(attempt, state.pendingIds)
        }
        start(OPEN_EXISTING) { assertOrdinary(it, moved = false) }

        attemptWrongProject = false
        start(OPEN_EXISTING, catalog) { assertOrdinary(it, moved = true) }
        readDisk { session ->
            val state = ScalarMigrationScripts(catalog).readState(session)
            assertEquals(emptyList(), state.pendingIds)
            for (link in listOf("reviewer", "project")) {
                val edge = "Issue__${link}_link"
                assertEquals(edge, session.schema.getClass("Issue").getProperty("out_$edge").linkedClass?.name)
                assertTrue(session.schema.indexExists("${edge}_in_out_unique"))
            }
        }
        assertEquals(attempt + attempt, executions)
        start(OPEN_EXISTING, catalog) { assertOrdinary(it, moved = true) }
        assertUnpublished()
        assertEquals(attempt + attempt, executions)
    }

    @Test
    fun reopensACommittedInstalledMoveBeforeReadinessWithoutReplayingIt() = isolated {
        seedRelationship()
        var executions = 0
        val catalog = listOf(MigrationScript("interrupted-move") {
            executions++
            val relation = bidirectional(optionalOne("Issue", "project"), zeroOrMany("Project", "issues"))
            val issue = rows("Issue").single { it.requireText("name") == "move" }
            val right = rows("Project").single { it.requireText("name") == "right" }
            issue.setLink(relation.forward, right)
        })
        val scripts = ScalarMigrationScripts(catalog)
        val groups = RelationshipPlan.create(XdModel.captureMigrationDeclarations())

        // Commit without opening services, as an interruption before readiness would leave it.
        withDiskMigrationTarget(base, NAME, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            val scope = target.withSession { session -> session.read { groups.acquireOriginal(session) } }
            target.withSession { session ->
                val tx = session.begin()
                scripts.runPending(session, emptyMap(), operationLocalLink = scope)
                tx.commit()
            }
        }
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }

        start(OPEN_EXISTING, catalog) { assertNormalLinks(it, moved = true) }
        assertEquals(1, executions)
        readDisk { session ->
            val state = scripts.readState(session)
            assertEquals(emptyList(), state.pendingIds)
        }
    }

    private fun seedRelationship() {
        install(Project, Issue)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Project.new { name = "left" }
                val right = Project.new { name = "right" }
                val moving = Issue.new { name = "move"; project = left }
                val stayLeft = Issue.new { name = "stay-left"; project = left }
                val stayRight = Issue.new { name = "stay-right"; project = right }
                assertEquals(listOf("left", "left", "right"), listOf(moving, stayLeft, stayRight).map { it.project?.name })
                assertEquals(setOf("move", "stay-left"), left.issues.toList().map { it.name }.toSet())
                assertEquals(setOf("stay-right"), right.issues.toList().map { it.name }.toSet())
            }
        }
    }

    private fun assertNormalLinks(store: TransientEntityStoreImpl, moved: Boolean) = store.transactional {
        val destination = if (moved) "right" else "left"
        assertEquals(
            mapOf("move" to destination, "stay-left" to "left", "stay-right" to "right"),
            Issue.all().toList().associate { it.name to it.project?.name },
        )
        assertEquals(
            if (moved) mapOf("left" to setOf("stay-left"), "right" to setOf("move", "stay-right"))
            else mapOf("left" to setOf("move", "stay-left"), "right" to setOf("stay-right")),
            Project.all().toList().associate { project -> project.name to project.issues.toList().map { it.name }.toSet() },
        )
    }

    @Test
    fun enforcesRequiredReciprocalLinkOnCreationAndPreservesBothEndsOnReopen() = isolated {
        install(RequiredProject, RequiredIssue)
        start(CREATE_ONLY) { store ->
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional { RequiredIssue.new() }
            }
            assertIs<CardinalityViolationException>(failure.causes.single())
            store.transactional {
                val owner = RequiredProject.new()
                RequiredIssue.new { project = owner }
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val issue = RequiredIssue.all().toList().single()
                val project = RequiredProject.all().toList().single()
                assertEquals(project, issue.project)
                assertEquals(listOf(issue), project.issues.toList())
            }
        }
    }

    private fun verifyRolledBack(catalog: List<MigrationScript>) = readDisk { session ->
        val display = session.schema.getClass("Person").getProperty("displayName")
        assertFalse(display.isMandatory || display.isNotNull)
        assertEquals(listOf("display"), ScalarMigrationScripts(catalog).pendingIds(session))
        session.activeTransaction.query("select firstName, displayName from Person order by firstName").use { rows ->
            assertEquals(listOf("Dana" to null, "Morgan" to null), rows.toList().map {
                it.getProperty<String>("firstName") to it.getProperty<String>("displayName")
            })
        }
    }

    private val base get() = folder.root.toPath()
    private val assurances = DiskStartupAssurances(true, true, true)

    private fun <T> start(
        mode: DiskStartupMode,
        scripts: List<MigrationScript> = emptyList(),
        databaseName: String = NAME,
        services: (TransientEntityStoreImpl) -> T,
    ): T = StaticStoreContainer.withMigratedDiskStore(
        base, databaseName, USER, PASSWORD, mode, assurances, scripts, autoIndexSimpleProperties = false, services = services,
    )

    private fun rejectStart(
        mode: DiskStartupMode, scripts: List<MigrationScript> = emptyList(), databaseName: String = NAME,
    ): Throwable {
        var released = false
        val failure = assertFails { start(mode, scripts, databaseName) { released = true } }
        assertFalse(released, "Released services on a failed startup")
        assertUnpublished()
        return failure
    }

    private fun <T> readDisk(databaseName: String = NAME, block: (DatabaseSessionEmbedded) -> T): T =
        withDiskMigrationTarget(base, databaseName, USER, PASSWORD, OPEN_EXISTING, assurances) { target ->
            target.withSession { session -> session.read { block(session) } }
        }

    private fun <T> DatabaseSessionEmbedded.read(block: () -> T): T {
        beginReadOnly()
        val tx = activeTransaction
        return try { block() } finally { tx.rollback() }
    }

    private fun install(vararg types: XdNaturalEntityType<*>) {
        XdModel.hierarchy.clear()
        XdModel.registerNodes(*types)
    }

    private fun assertUnpublished() {
        assertNull(StaticStoreContainer.db)
        assertNull(StaticStoreContainer.dbProvider)
        assertFailsWith<IllegalStateException> { StaticStoreContainer.store }
    }

    private fun isolated(directIndex: Boolean = false, body: () -> Unit) {
        val directIndexFlag = "dnq.query.directLinkIndex.enabled"
        val previousDirectIndex = System.getProperty(directIndexFlag)
        val container = StaticStoreContainer
        val backing = StaticStoreContainer::class.java.getDeclaredField("_store").apply { isAccessible = true }
        val previousStore = backing.get(container)
        val previousProvider = container.dbProvider
        val previousDatabase = container.db
        val hierarchy = XdModel.hierarchy.toMap()
        val plugins = XdModel.plugins.toList()
        backing.set(container, null)
        container.dbProvider = null
        container.db = null
        XdModel.plugins.clear()
        try {
            if (directIndex) System.setProperty(directIndexFlag, "true")
            body()
        } finally {
            if (directIndex) {
                if (previousDirectIndex == null) System.clearProperty(directIndexFlag)
                else System.setProperty(directIndexFlag, previousDirectIndex)
            }
            PersonV1.onInitialize = {}
            XdModel.hierarchy.clear()
            XdModel.hierarchy.putAll(hierarchy)
            XdModel.plugins.clear()
            XdModel.plugins.addAll(plugins)
            backing.set(container, previousStore)
            container.dbProvider = previousProvider
            container.db = previousDatabase
        }
    }

    class PersonV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PersonV1>("Person") {
            var onInitialize: () -> Unit = {}
            override fun initEntityType() = onInitialize()
        }
        var firstName by xdRequiredStringProp()
        var lastName by xdRequiredStringProp()
    }

    open class LedgerV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LedgerV1>("Ledger")
        var name by xdRequiredStringProp()
    }

    class ChildLedgerV1(entity: Entity) : LedgerV1(entity) {
        companion object : XdNaturalEntityType<ChildLedgerV1>("ChildLedger")
    }

    open class LedgerV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LedgerV2>("Ledger")
        var name by xdRequiredStringProp()
        var memo by xdStringProp()
    }

    class ChildLedgerV2(entity: Entity) : LedgerV2(entity) {
        companion object : XdNaturalEntityType<ChildLedgerV2>("ChildLedger")
    }

    open class LedgerV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LedgerV3>("Ledger")
        var name by xdRequiredStringProp()
        var summary by xdRequiredStringProp()
    }

    class ChildLedgerV3(entity: Entity) : LedgerV3(entity) {
        companion object : XdNaturalEntityType<ChildLedgerV3>("ChildLedger")
    }

    class PersonWithNormalizedName(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PersonWithNormalizedName>("Person")
        var firstName by xdRequiredStringProp()
        var lastName by xdRequiredStringProp()
        var normalizedName by xdStringProp()
    }

    class PersonV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PersonV2>("Person")
        var firstName by xdRequiredStringProp()
        var lastName by xdRequiredStringProp()
        var displayName by xdRequiredStringProp()
    }

    class IndexedPerson(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedPerson>("Person")
        var firstName by xdRequiredStringProp(indexed = true)
    }

    class Project(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Project>()
        var name by xdRequiredStringProp()
        val issues: XdMutableQuery<Issue> by xdLink0_N(Issue::project)
    }

    class Issue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Issue>()
        var name by xdRequiredStringProp()
        var project: Project? by xdLink0_1(Project::issues)
    }

    class MisspelledProject(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MisspelledProject>("Project")
        var name by xdRequiredStringProp()
        val issues: XdMutableQuery<MisspelledIssue> by xdLink0_N(MisspelledIssue::project)
    }

    class MisspelledIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MisspelledIssue>("Issue")
        var name by xdRequiredStringProp()
        var project: MisspelledProject? by xdLink0_1(MisspelledProject::issues, dbOppositePropertyName = "issuse")
    }

    class Reviewer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Reviewer>()
        var name by xdRequiredStringProp()
    }

    class ReviewIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ReviewIssue>()
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class WatchedIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<WatchedIssue>("Issue")
        var name by xdRequiredStringProp()
        val watchers: XdMutableQuery<Watcher> by xdLink0_N(Watcher::watchedIssues)
    }

    class Watcher(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Watcher>()
        var name by xdRequiredStringProp()
        val watchedIssues: XdMutableQuery<WatchedIssue> by xdLink0_N(WatchedIssue::watchers)
    }

    class TeamIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TeamIssue>("Issue")
        var name by xdRequiredStringProp()
        var owner: Owner by xdLink1(Owner)
        val watchers: XdMutableQuery<TeamWatcher> by xdLink0_N(TeamWatcher::watchedIssues)
    }

    class TeamWatcher(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<TeamWatcher>("Watcher")
        var name by xdRequiredStringProp()
        val watchedIssues: XdMutableQuery<TeamIssue> by xdLink0_N(TeamIssue::watchers)
    }

    class DirectedWatchIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedWatchIssue>("Issue")
        var name by xdRequiredStringProp()
        val watchers by xdLink0_N(DirectedWatcher)
    }

    class DirectedWatcher(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedWatcher>("Watcher")
        var name by xdRequiredStringProp()
    }

    class ApprovalIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ApprovalIssue>("Issue")
        var name by xdRequiredStringProp()
        var approver: Approver? by xdLink0_1(Approver::issue)
    }

    class Approver(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Approver>()
        var name by xdRequiredStringProp()
        var issue: ApprovalIssue? by xdLink0_1(ApprovalIssue::approver)
    }

    class DirectedApprovalIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedApprovalIssue>("Issue")
        var name by xdRequiredStringProp()
        var approver: DirectedApprover? by xdLink0_1(DirectedApprover)
    }

    class ApprovalSummaryIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ApprovalSummaryIssue>("Issue")
        var name by xdRequiredStringProp()
        var approver: DirectedApprover? by xdLink0_1(DirectedApprover)
        var approverName by xdStringProp()
    }

    class DirectedApprover(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DirectedApprover>("Approver")
        var name by xdRequiredStringProp()
    }

    class IndependentApprovalIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndependentApprovalIssue>("Issue")
        var name by xdRequiredStringProp()
        var approver: IndependentApprover? by xdLink0_1(IndependentApprover)
    }

    class IndependentApprover(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndependentApprover>("Approver")
        var name by xdRequiredStringProp()
        var issue: IndependentApprovalIssue? by xdLink0_1(IndependentApprovalIssue)
    }

    class OwnedIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OwnedIssue>("Issue")
        var name by xdRequiredStringProp()
        var owner: Owner by xdLink1(Owner)
    }

    class Owner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Owner>()
        var name by xdRequiredStringProp()
    }

    class NestedWorkspace(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NestedWorkspace>("Workspace")
        var name by xdRequiredStringProp()
        val folders: XdMutableQuery<NestedFolder> by xdChildren0_N(NestedFolder::workspace)
    }

    class NestedFolder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NestedFolder>("Folder")
        var name by xdRequiredStringProp()
        var workspace: NestedWorkspace by xdParent(NestedWorkspace::folders)
        val documents: XdMutableQuery<NestedDocument> by xdChildren0_N(NestedDocument::folder)
    }

    class NestedDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NestedDocument>("Document")
        var name by xdRequiredStringProp()
        var folder: NestedFolder by xdParent(NestedFolder::documents)
    }

    class IndependentDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndependentDocument>("Document")
        var name by xdRequiredStringProp()
    }

    class IndependentFolder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndependentFolder>("Folder")
        var name by xdRequiredStringProp()
    }

    class Folder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Folder>()
        var name by xdRequiredStringProp()
        val documents: XdMutableQuery<Document> by xdChildren0_N(Document::folder)
    }

    class Document(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Document>()
        var name by xdRequiredStringProp()
        var folder: Folder by xdParent(Folder::documents)
    }

    open class BaseTask(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BaseTask>()
        open var owner: Reviewer? by xdLink0_1(Reviewer)
        var counter by xdRequiredLongProp()
    }

    class SpecialTask(entity: Entity) : BaseTask(entity) {
        companion object : XdNaturalEntityType<SpecialTask>() {
            override val nonUniqueCompositeIndices =
                listOf(listOf(SpecialTask::counter, SpecialTask::owner, SpecialTask::active))
        }
        override var owner: Reviewer? by xdLink0_1(Reviewer, dbPropertyName = "approver")
        var active by xdBooleanProp()
    }

    class IndexedFolder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedFolder>("Folder") {
            override val nonUniqueCompositeIndices = listOf(listOf(IndexedFolder::documents))
        }
        var name by xdRequiredStringProp()
        val documents: XdMutableQuery<IndexedDocument> by xdChildren0_N(IndexedDocument::folder)
    }

    class IndexedDocument(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedDocument>("Document") {
            override val compositeIndices = listOf(listOf(IndexedDocument::name, IndexedDocument::folder))
        }
        var name by xdRequiredStringProp()
        var folder: IndexedFolder by xdParent(IndexedFolder::documents)
    }

    class ScopeOnlyIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ScopeOnlyIssue>("Issue")
        var scope by xdRequiredIntProp()
    }

    class UnindexedNativeIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UnindexedNativeIssue>("Issue")
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var scope by xdRequiredIntProp()
    }

    class ScheduledIndexIssueV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ScheduledIndexIssueV1>("Issue")
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class ScheduledIndexIssueV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ScheduledIndexIssueV2>("Issue") {
            override val compositeIndices: List<List<KProperty1<ScheduledIndexIssueV2, *>>> = listOf(
                listOf(ScheduledIndexIssueV2::reviewer, ScheduledIndexIssueV2::scope),
                listOf(ScheduledIndexIssueV2::project, ScheduledIndexIssueV2::scope),
            )
        }
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var project: IssueProject by xdLink1(IssueProject)
        var scope by xdRequiredIntProp()
    }

    open class IndexedCodeTask(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedCodeTask>("Task")
        var name by xdRequiredStringProp()
        var code by xdStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class IndexedCodeFeature(entity: Entity) : IndexedCodeTask(entity) {
        companion object : XdNaturalEntityType<IndexedCodeFeature>("Feature")
    }

    open class UnindexedCodeBug(entity: Entity) : IndexedCodeTask(entity) {
        companion object : XdNaturalEntityType<UnindexedCodeBug>("Bug")
    }

    class UnindexedCodeCriticalBug(entity: Entity) : UnindexedCodeBug(entity) {
        companion object : XdNaturalEntityType<UnindexedCodeCriticalBug>("CriticalBug")
    }

    open class IndexedCodeBug(entity: Entity) : IndexedCodeTask(entity) {
        companion object : XdNaturalEntityType<IndexedCodeBug>("Bug") {
            override val compositeIndices = listOf(listOf(IndexedCodeBug::code, IndexedCodeBug::reviewer))
        }
    }

    class PinnedCodeBug(entity: Entity) : IndexedCodeTask(entity) {
        companion object : XdNaturalEntityType<PinnedCodeBug>("Priority_Bug"), XdInheritedScalarIndexes<PinnedCodeBug> {
            override val nonUniqueIndexedProperties = listOf(PinnedCodeBug::code)
            override val compositeIndices = listOf(listOf(PinnedCodeBug::reviewer, PinnedCodeBug::code))
        }
    }

    class IndexedCodeCriticalBug(entity: Entity) : IndexedCodeBug(entity) {
        companion object : XdNaturalEntityType<IndexedCodeCriticalBug>("CriticalBug")
    }

    class RequiredIndexedProjectCodeIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredIndexedProjectCodeIssue>("Issue") {
            override val nonUniqueCompositeIndices =
                listOf(listOf(RequiredIndexedProjectCodeIssue::reviewer, RequiredIndexedProjectCodeIssue::projectCode))
        }
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var projectCode by xdRequiredStringProp()
    }

    class OptionalIndexedProjectCodeIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OptionalIndexedProjectCodeIssue>("Issue") {
            override val nonUniqueCompositeIndices =
                listOf(listOf(OptionalIndexedProjectCodeIssue::reviewer, OptionalIndexedProjectCodeIssue::projectCode))
        }
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var projectCode by xdStringProp()
    }

    class RequiredIndexedIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredIndexedIssue>("Issue") {
            override val compositeIndices = listOf(listOf(RequiredIndexedIssue::reviewer, RequiredIndexedIssue::scope))
        }
        var reviewer: Reviewer by xdLink1(Reviewer)
        var scope by xdRequiredIntProp()
    }

    abstract class NativeMemberBase(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NativeMemberBase>("MemberBase")
        var name by xdRequiredStringProp()
        var owner: NativeGroup? by xdLink0_1(
            NativeGroup::members, dbPropertyName = "owner_db", dbOppositePropertyName = "members_db",
        )
    }

    class NativeMember(entity: Entity) : NativeMemberBase(entity) {
        companion object : XdNaturalEntityType<NativeMember>("Member") {
            override val compositeIndices: List<List<KProperty1<NativeMember, *>>> = listOf(listOf(NativeMember::owner))
        }
    }

    class NativeGroup(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NativeGroup>("Group")
        var name by xdRequiredStringProp()
        val members: XdMutableQuery<NativeMemberBase> by xdLink0_N(
            NativeMemberBase::owner, dbPropertyName = "members_db", dbOppositePropertyName = "owner_db",
        )
    }

    class NativePeopleSkillIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NativePeopleSkillIssue>("Issue") {
            override val compositeIndices: List<List<KProperty1<NativePeopleSkillIssue, *>>> = listOf(
                listOf(NativePeopleSkillIssue::person, NativePeopleSkillIssue::skill),
                listOf(NativePeopleSkillIssue::tag),
            )
        }
        var name by xdRequiredStringProp()
        var person: Reviewer? by xdLink0_1(Reviewer)
        var skill: IssueProject? by xdLink0_1(IssueProject)
        var tag: Reviewer? by xdLink0_1(Reviewer)
    }

    class NativeWatchedIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NativeWatchedIssue>("Issue") {
            override val compositeIndices: List<List<KProperty1<NativeWatchedIssue, *>>> =
                listOf(listOf(NativeWatchedIssue::channel, NativeWatchedIssue::watchers))
            override val nonUniqueCompositeIndices: List<List<KProperty1<NativeWatchedIssue, *>>> =
                listOf(listOf(NativeWatchedIssue::watchers))
        }
        var name by xdRequiredStringProp()
        var channel by xdRequiredStringProp()
        val watchers by xdLink0_N(DirectedWatcher, dbPropertyName = "audience")
    }

    class NativeIndexedIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<NativeIndexedIssue>("Issue") {
            var indexReads = 0
                private set

            override val compositeIndices: List<List<KProperty1<NativeIndexedIssue, *>>>
                get() {
                    indexReads++
                    return listOf(listOf(NativeIndexedIssue::reviewer, NativeIndexedIssue::scope))
                }
        }
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var scope by xdRequiredIntProp()
    }

    class HistoricalIssueV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HistoricalIssueV1>("Issue")
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class IssueWithoutReviewer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IssueWithoutReviewer>("Issue")
        var name by xdRequiredStringProp()
    }

    class HistoricalIssueV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<HistoricalIssueV3>("Issue")
        var name by xdRequiredStringProp()
        var reviewerName by xdRequiredStringProp()
    }

    class QueuedHistoricalIssueV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<QueuedHistoricalIssueV2>("Issue")
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var normalizedQueue by xdStringProp()
    }

    class RoutedHistoricalIssueV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RoutedHistoricalIssueV3>("Issue")
        var name by xdRequiredStringProp()
        var routingLabel by xdRequiredStringProp()
    }

    class MixedRoutingIssueV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MixedRoutingIssueV1>("Issue")
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        val watchers by xdLink0_N(DirectedWatcher)
    }

    class MixedRoutingIssueV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MixedRoutingIssueV2>("Issue")
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var project: IssueProject? by xdLink0_1(IssueProject)
        val watchers by xdLink0_N(DirectedWatcher)
    }

    class MixedRoutingIssueV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<MixedRoutingIssueV3>("Issue")
        var name by xdRequiredStringProp()
        var routingSummary by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var project: IssueProject? by xdLink0_1(IssueProject)
        val watchers by xdLink0_N(DirectedWatcher)
    }

    class RequiredRoutingIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredRoutingIssue>("Issue")
        var name by xdRequiredStringProp()
        var routingSummary by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var project: IssueProject by xdLink1(IssueProject)
        val watchers by xdLink0_N(DirectedWatcher)
    }

    class ProjectCodeIssueV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ProjectCodeIssueV1>("Issue")
        var name by xdRequiredStringProp()
        var projectCode by xdRequiredStringProp()
    }

    class ProjectCodeIssueV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ProjectCodeIssueV2>("Issue")
        var name by xdRequiredStringProp()
        var projectCode by xdRequiredStringProp()
        var project: CodedProject? by xdLink0_1(CodedProject)
    }

    class ProjectCodeIssueV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ProjectCodeIssueV3>("Issue")
        var name by xdRequiredStringProp()
        var projectCode by xdRequiredStringProp()
        var project: CodedProject by xdLink1(CodedProject)
    }

    class ComposedIssueV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ComposedIssueV1>("Issue")
        var name by xdRequiredStringProp()
        var memo by xdRequiredStringProp()
        var project: IssueProject? by xdLink0_1(IssueProject)
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class ComposedIssueV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ComposedIssueV2>("Issue")
        var name by xdRequiredStringProp()
        var memo by xdRequiredStringProp()
        var project: IssueProject? by xdLink0_1(IssueProject)
    }

    class ComposedIssueV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ComposedIssueV3>("Issue")
        var name by xdRequiredStringProp()
        var memo by xdStringProp()
        var project: IssueProject? by xdLink0_1(IssueProject)
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
    }

    class RelaxedProjectIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RelaxedProjectIssue>("Issue")
        var name by xdRequiredStringProp()
        var projectCode by xdStringProp()
        var project: CodedProject? by xdLink0_1(CodedProject)
        var routingLabel by xdRequiredStringProp()
    }

    class CodedProject(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CodedProject>("Project")
        var code by xdRequiredStringProp()
    }

    class ThreeLinkIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ThreeLinkIssue>("Issue")
        var name by xdRequiredStringProp()
        var author: Reviewer? by xdLink0_1(Reviewer)
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var project: IssueProject? by xdLink0_1(IssueProject)
    }

    class DualLinkIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DualLinkIssue>("Issue")
        var name by xdRequiredStringProp()
        var reviewer: Reviewer? by xdLink0_1(Reviewer)
        var project: IssueProject? by xdLink0_1(IssueProject)
    }

    class IssueProject(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IssueProject>("Project")
        var name by xdRequiredStringProp()
    }

    class RequiredProject(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredProject>("Project")
        val issues: XdMutableQuery<RequiredIssue> by xdLink0_N(RequiredIssue::project)
    }

    class RequiredIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RequiredIssue>("Issue")
        var project: RequiredProject by xdLink1(RequiredProject::issues)
    }

    private companion object {
        const val NAME = "people"
        const val USER = "admin"
        const val PASSWORD = "password"
        val AGGREGATION_ROLES = mapOf(
            "__PARENT_TO_CHILD_LINK_NAME__" to "documents",
            "__CHILD_TO_PARENT_LINK_NAME__" to "folder",
        )
    }
}
