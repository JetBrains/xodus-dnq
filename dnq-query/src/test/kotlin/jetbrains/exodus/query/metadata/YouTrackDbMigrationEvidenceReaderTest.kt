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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.exception.DatabaseException
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.RecordAbstract
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader.*
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader.ClaimKind.*
import jetbrains.exodus.query.metadata.YouTrackDbMigrationEvidenceReader.Membership.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.test.*

class YouTrackDbMigrationEvidenceReaderTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    private val p = Request("A", "p")
    private val bP = Request("B", "p")
    private val hidden = Request("A", "$" + "secret")
    private val reader = YouTrackDbMigrationEvidenceReader()

    private fun seed() = seedMigrationFixture(db)
    companion object {
        private val ABSENT_ID = Any()

        private fun DatabaseSessionEmbedded.vertex(type: String, id: Long): EntityImpl =
            (newVertex(type) as EntityImpl).also { it.setProperty("localEntityId", id) }

        internal fun seedMigrationFixture(db: InMemoryYouTrackDB) = db.withTxSession { s ->
            val hidden = Request("A", "$" + "secret")
            val a = s.schema.createVertexClass("A").setCustom("classId", "0")
            a.createProperty("p", PropertyType.STRING)
            a.createProperty("flags", PropertyType.STRING).setNotNull(true)
            val child = s.schema.createClass("Child", a).setCustom("classId", "1")
            child.createProperty("p", PropertyType.STRING)
            s.schema.createClass("Inherited", a).setAbstract(true).setCustom("classId", "3")
            s.schema.createVertexClass("B").setCustom("classId", "2")
                .createProperty("p", PropertyType.STRING).setMandatory(true)
            s.schema.createVertexClass("Empty").setCustom("classId", "2")
            s.schema.createEdgeClass("TestEdge")
            s.vertex("A", 7).setProperty("p", "base")
            s.vertex("Child", 0).setPropertyInternal(hidden.name, "system")
            s.vertex("Child", 8).setProperty("p", "remove")
            s.vertex("Child", 9).setProperty("p", null)
            repeat(2) { s.vertex("B", 7).setProperty("p", "unrelated") }
        }
    }

    @Test
    fun literalSchemaAndExactPhysicalRosters() {
        seed()
        lateinit var observer: DatabaseSessionEmbedded
        val e = observe { s ->
            observer = s
            val evidence = reader.read(s, setOf(p, bP, hidden))
            for (name in listOf("A", "Child")) {
                val nativeRows = native(s, name)
                assertEquals(nativeRows.size, evidence.rows.count { it.concrete == name })
                for (row in nativeRows) {
                    val physical = Physical(row.identity.collectionId, row.identity.collectionPosition)
                    val localId = assertNotNull(row.getProperty<Long>("localEntityId"))
                    assertEquals(physical, evidence.row(name, localId).physical)
                }
            }
            assertEquals(native(s, "B").map { Physical(it.identity.collectionId, it.identity.collectionPosition) }.toSet(),
                evidence.rows.filter { it.concrete == "B" }.map { it.physical }.toSet())
            assertFalse(hidden.name in native(s, "Child").single { it.getProperty<Long>("localEntityId") == 0L }.propertyNames)
            evidence
        }
        assertTrue(observer.isClosed)
        run {
            assertEquals(setOf("A", "Child", "Inherited", "B", "Empty"), e.extents.keys)
            assertTrue(e.extents.values.all { it.complete }, e.extents.toString())
            assertFalse(e.classes.getValue("V").application)
            assertTrue(e.classes.getValue("TestEdge").edge)
            assertTrue(e.classes.getValue("Inherited").abstract)
            val child = e.classes.getValue("Child")
            assertEquals(listOf("A"), child.parents)
            assertEquals(listOf("A", "V"), child.ancestors)
            assertEquals(listOf("p"), child.declared.map { it.name })
            assertEquals("Child", child.effective.single { it.name == "p" }.owner)
            assertEquals("A", e.classes.getValue("Inherited").effective.single { it.name == "p" }.owner)
            assertEquals(Property("flags", "A", PropertyType.STRING, false, true),
                child.effective.single { it.name == "flags" })
            assertTrue(e.classes.getValue("B").declared.single().mandatory)
            assertFalse(e.classes.getValue("B").declared.single().notNull)
            assertEquals(mapOf("A" to 1, "Child" to 3, "B" to 2), e.rows.groupingBy { it.concrete }.eachCount())
            assertEquals(6, e.rows.map { it.physical }.distinct().size)
            assertEquals(setOf("B", "Empty"), e.classes.values.filter { it.classId?.number == 2L }.map { it.name }.toSet())
            assertEquals(0L, e.classes.getValue("A").classId?.number)
            assertEquals(ABSENT, e.member("Child", 0).state)
            assertEquals(PRESENT_NULL, e.member("Child", 9).state)
            assertEquals(PRESENT_VALUE, e.member("Child", 8).state)
            assertEquals(PRESENT_VALUE, e.row("Child", 0).members.getValue(hidden).state)
            for (row in e.rows) {
                val expected = when (row.concrete) {
                    "A" -> mapOf(p to PRESENT_VALUE, hidden to ABSENT)
                    "B" -> mapOf(bP to PRESENT_VALUE)
                    "Child" -> when (row.localId.number) {
                        0L -> mapOf(p to ABSENT, hidden to PRESENT_VALUE)
                        8L -> mapOf(p to PRESENT_VALUE, hidden to ABSENT)
                        9L -> mapOf(p to PRESENT_NULL, hidden to ABSENT)
                        else -> error("Unexpected child identity")
                    }
                    else -> error("Unexpected class")
                }
                assertEquals(expected, row.members.mapValues { it.value.state })
            }
            assertTrue(e.rows.filter { it.concrete == "B" }.all { p !in it.members && it.localId.number == 7L })
            assertEquals(7L, e.row("A", 7).localId.number)
            assertTrue(e.fields.values.all { it.complete })
            assertTrue(e.classIdentity.complete)
            assertTrue(e.rowIdentity.complete)
        }
    }

    @Test
    fun directParentOrderAndEffectiveLookup() {
        seed()
        db.withTxSession { s ->
            val schema = s.schema
            val z = schema.createClass("ZParent")
            val a = schema.createClass("AParent")
            z.createProperty("priority", PropertyType.STRING).setNotNull(true)
            a.createProperty("priority", PropertyType.STRING)
            schema.createClass("Multiple", z, a)
            val fact = reader.read(s, emptySet()).classes.getValue("Multiple")
            assertEquals(listOf("ZParent", "AParent"), fact.parents)
            assertEquals(listOf("ZParent", "AParent"), fact.ancestors)
            assertEquals(Property("priority", "ZParent", PropertyType.STRING, false, true), fact.effective.single())
        }
    }

    @Test
    fun unrestrictedMultipleInheritanceKeepsCompleteRows() {
        seed()
        db.withTxSession { s ->
            val schema = s.schema
            schema.createClass("MultipleVertex", schema.getClass("A"), schema.getClass("B")).setCustom("classId", "4")
            s.vertex("MultipleVertex", 12).setProperty("p", "multiple")
        }
        val e = observe { read(it) }
        assertEquals(listOf("A", "B"), e.classes.getValue("MultipleVertex").parents)
        assertTrue(e.fields.getValue(p).complete, e.fields.toString())
        assertTrue(e.extents.values.all { it.complete })
        assertTrue(e.rowIdentity.complete)
        assertEquals(PRESENT_VALUE, e.member("MultipleVertex", 12).state)
        assertEquals(7L, e.row("A", 7).localId.number)
    }

    @Test
    fun plainApplicationRowsHaveCompleteExtents() {
        db.withTxSession { s ->
            s.schema.createClass("Ordinary").setCustom("classId", "4")
            s.newEntity("Ordinary").apply {
                setProperty("localEntityId", 1L)
                setProperty("p", "plain")
            }
        }
        val request = Request("Ordinary", "p")
        val e = observe { reader.read(it, setOf(request)) }
        val fact = e.classes.getValue("Ordinary")
        assertTrue(fact.application)
        assertFalse(fact.vertex)
        assertTrue(e.extents.getValue("Ordinary").complete)
        assertTrue(e.fields.getValue(request).complete)
        assertTrue(e.rowIdentity.complete)
        assertEquals(PRESENT_VALUE, e.row("Ordinary", 1).members.getValue(request).state)
    }

    @Test
    fun cachedNameReuseDoesNotChangeLiveOwner() {
        db.withSession { s ->
            s.begin()
            try {
                s.schema.createVertexClass("Old").setCustom("classId", "4")
                val original = s.vertex("Old", 7)
                original.setProperty("p", "original")
                assertEquals("Old", original.schemaClassName)
                s.schema.getClass("Old").setName("Renamed")
                s.schema.createVertexClass("Old").setCustom("classId", "5")

                val request = Request("Renamed", "p")
                val e = reader.read(s, setOf(request))
                val row = e.rows.single()
                assertEquals("Renamed", row.concrete)
                assertEquals("Old", row.cachedClass)
                assertTrue(row.classNameDisagrees)
                assertTrue(e.fields.getValue(request).complete, e.fields.toString())
                assertEquals(PRESENT_VALUE, row.members.getValue(request).state)
                assertTrue(e.extents.getValue("Old").complete)
            } finally {
                s.activeTransactionOrNull?.rollback()
            }
        }
    }

    @Test
    fun invalidClaimsRemainDistinct() {
        db.withTxSession { s ->
            s.schema.createVertexClass("Missing")
            s.schema.createVertexClass("Malformed").setCustom("classId", "2147483648")
            s.schema.createVertexClass("Negative").setCustom("classId", "-1")
            listOf(ABSENT_ID, null, "7", -1L, 0L).forEachIndexed { i, value ->
                s.vertex("Missing", i.toLong()).also {
                    if (value == ABSENT_ID) it.removeProperty<Any?>("localEntityId")
                    else it.setProperty("localEntityId", value)
                }
            }
            val e = reader.read(s, emptySet())
            assertEquals(mapOf("Missing" to MISSING, "Malformed" to MALFORMED, "Negative" to NEGATIVE),
                e.extents.keys.associateWith { e.classes.getValue(it).classId?.kind })
            assertEquals(setOf(MISSING, NULL, MALFORMED, NEGATIVE, VALUE), e.rows.map { it.localId.kind }.toSet())
            assertEquals(0L, e.rows.single { it.localId.kind == VALUE }.localId.number)
            assertEquals(5, e.rows.size)
            assertFalse(e.classIdentity.complete)
            assertFalse(e.rowIdentity.complete)
        }
    }

    @Test
    fun offTargetDuplicatesSurviveIdentityFailureAndRepeatedSighting() {
        seed()
        observe { s ->
            val b = native(s, "B").first().identity.collectionId
            var replayed = false
            val e = read(s, object : Reads() {
                override fun value(row: EntityImpl, name: String): Any? {
                    if (name == "localEntityId" && row.schemaClassName == "Child") throw fail("identity")
                    return super.value(row, name)
                }

                override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
                    val cursor = super.open(session, collection)
                    if (collection != b) return cursor
                    return object : Cursor by cursor {
                        private var repeated: RecordAbstract? = null
                        private var first = true
                        override fun hasNext() = repeated != null || cursor.hasNext()
                        override fun next(): RecordAbstract {
                            repeated?.let {
                                repeated = null
                                replayed = true
                                return it
                            }
                            return cursor.next().also {
                                if (first) {
                                    first = false
                                    repeated = it
                                }
                            }
                        }
                    }
                }
            })
            assertTrue(replayed)
            val duplicates = e.rows.filter { it.concrete == "B" }
            assertEquals(listOf(7L, 7L), duplicates.map { it.localId.number })
            assertEquals(2, duplicates.map { it.physical }.distinct().size)
            assertEquals(7L, e.row("A", 7).localId.number)
            assertTrue(e.fields.getValue(p).complete)
            assertFalse(e.rowIdentity.complete)
            assertEquals(3, e.rows.count { it.localId.kind == UNREADABLE })
        }
    }

    @Test
    fun schemaInventoryFailureLeavesAllCoverageUnresolved() {
        seed()
        val failure = IllegalStateException("inventory")
        val e = observe { s ->
            read(s, object : NoCursor() {
                override fun classes(schema: Schema) = throw failure
            })
        }
        assertTrue(e.classes.isEmpty())
        assertTrue(e.rows.isEmpty())
        assertTrue(e.extents.isEmpty())
        assertEquals(setOf(p), e.fields.keys)
        for (coverage in listOf(e.fields.getValue(p), e.classIdentity, e.rowIdentity)) {
            assertFalse(coverage.complete)
            assertEquals(Failure("Schema inventory", failure.toString()), coverage.failures.single())
        }
    }

    @Test
    fun schemaFactFailureKeepsCompletedClassesAndLeavesCoverageUnresolved() {
        seed()
        val failure = IllegalStateException("declared properties unavailable for B")
        val e = observe { s ->
            val reads = object : NoCursor() {
                override fun classes(schema: Schema) = super.classes(schema).map { cls ->
                    if (cls.name != "B") cls else object : SchemaClass by cls {
                        override fun getDeclaredProperties() = throw failure
                    }
                }
            }
            val evidence = YouTrackDbMigrationEvidenceReader(reads).read(s, setOf(p, bP))
            assertEquals(s.schema.classes.map { it.name }.toSet() - "B", evidence.classes.keys)
            val properties = listOf(
                Property("flags", "A", PropertyType.STRING, false, true),
                Property("p", "A", PropertyType.STRING, false, false)
            )
            val collections = s.schema.getClass("A").collectionIds.toList()
            assertEquals(ClassFact("A", listOf("V"), listOf("V"), properties, properties, collections,
                true, false, false, true, Claim(VALUE, 0L, "0")), evidence.classes.getValue("A"))
            evidence
        }
        assertFalse("B" in e.classes)
        assertTrue(e.rows.isEmpty())
        assertEquals(setOf("A", "Child", "Empty", "Inherited"), e.extents.keys)
        assertEquals(setOf(p, bP), e.fields.keys)
        for (coverage in e.fields.values + e.extents.values + listOf(e.classIdentity, e.rowIdentity)) {
            assertFalse(coverage.complete)
            assertEquals(listOf(Failure("Schema inventory: B", failure.toString())), coverage.failures)
        }
    }

    @Test
    fun schemaClassNameFailureKeepsOtherClassesAndLeavesCoverageUnresolved() {
        seed()
        val failure = IllegalStateException("class name unavailable for B")
        val e = observe { s ->
            val reads = object : NoCursor() {
                override fun classes(schema: Schema) = super.classes(schema).map { cls ->
                    if (cls.name != "B") cls else object : SchemaClass by cls {
                        override fun getName() = throw failure
                    }
                }
            }
            val evidence = YouTrackDbMigrationEvidenceReader(reads).read(s, setOf(p, bP))
            assertEquals(s.schema.classes.map { it.name }.toSet() - "B", evidence.classes.keys)
            evidence
        }
        assertTrue(e.rows.isEmpty())
        assertEquals(setOf("A", "Child", "Empty", "Inherited"), e.extents.keys)
        assertEquals(setOf(p, bP), e.fields.keys)
        for (coverage in e.fields.values + e.extents.values + listOf(e.classIdentity, e.rowIdentity)) {
            assertFalse(coverage.complete)
            assertEquals(listOf(Failure("Schema inventory: class name", failure.toString())), coverage.failures)
        }
    }

    @Test
    fun readHookCannotRunInTheBorrowedTransaction() {
        seed()
        db.withSession { s ->
            val tx = s.begin()
            val a = native(s, "A").single()
            var calls = 0
            val hook = object : RecordHook {
                override fun onUnregister() = Unit
                override fun onTrigger(type: RecordHook.TYPE, record: DBRecord) {
                    if (type == RecordHook.TYPE.READ) {
                        calls++
                        (record as EntityImpl).setProperty("p", "from hook")
                    }
                }
            }
            s.registerHook(hook)
            try {
                val e = read(s, NoCursor())
                assertNoRowEvidence(e)
                assertTrue(e.rowIdentity.failures.any { it.operation.contains("hooks") })
                assertEquals(0, calls)
                assertEquals("base", a.getProperty<String>("p"))
            } finally {
                s.unregisterHook(hook)
                tx.rollback()
            }
        }
    }

    private open class NoCursor : Reads() {
        override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor =
            throw AssertionError("Unsafe evidence read opened collection $collection")
    }

    private fun assertNoRowEvidence(e: Evidence) {
        assertTrue(e.rows.isEmpty())
        assertTrue(e.extents.values.none { it.complete })
        assertFalse(e.fields.getValue(p).complete)
        assertFalse(e.rowIdentity.complete)
        assertTrue(e.classIdentity.complete)
        assertEquals("A", e.classes.getValue("A").declared.single { it.name == "p" }.owner)
    }

    @Test
    fun membershipAndValueFailuresRetainKnownPresence() {
        seed()
        observe { s ->
            val e = read(s, object : Reads() {
                override fun names(row: EntityImpl): List<String> {
                    if (row.getProperty<Long>("localEntityId") == 0L) throw fail("membership")
                    return super.names(row)
                }

                override fun value(row: EntityImpl, name: String): Any? {
                    if (name == "p" && row.getProperty<Long>("localEntityId") == 8L) throw fail("value")
                    return super.value(row, name)
                }
            })
            assertTrue(e.extents.values.all { it.complete })
            assertFalse(e.fields.getValue(p).complete)
            assertFalse(e.rowIdentity.complete)
            assertEquals(6, e.rows.size)
            val unknown = e.rows.single { it.localId.kind == UNREADABLE }.members.getValue(p)
            assertEquals(UNRESOLVED, unknown.state)
            assertFalse(unknown.witnessed)
            val known = e.member("Child", 8)
            assertEquals(UNRESOLVED, known.state)
            assertTrue(known.witnessed)
            assertEquals(PRESENT_NULL, e.member("Child", 9).state)
        }
    }

    @Test
    fun iterationAndOpenFailuresCloseWithPrimaryFailureIntact() {
        seed()
        observe { s ->
            val a = native(s, "A").single().identity.collectionId
            val b = native(s, "B").first().identity.collectionId
            for (breakIteration in listOf(false, true)) {
                val opened = mutableSetOf<Int>()
                val closed = mutableSetOf<Int>()
                val e = read(s, object : Reads() {
                    override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
                        if (collection == b) throw fail("open")
                        val cursor = super.open(session, collection)
                        opened += collection
                        return object : Cursor by cursor {
                            private var advanced = false
                            override fun next(): RecordAbstract = cursor.next().also { advanced = true }
                            override fun hasNext(): Boolean {
                                if (breakIteration && collection == a && advanced) throw fail("iterate")
                                return cursor.hasNext()
                            }
                            override fun close() {
                                cursor.close()
                                check(closed.add(collection))
                                if (collection == a) throw fail("close")
                            }
                        }
                    }
                })
                assertEquals(opened, closed)
                assertTrue(a in closed && b !in closed)
                val problem = e.extents.getValue("A").failures.single()
                assertContains(problem.cause.orEmpty(), if (breakIteration) "iterate" else "close")
                assertEquals(if (breakIteration) 1 else 0, problem.cleanup.size)
                if (breakIteration) assertContains(problem.cleanup.single(), "close")
                assertEquals(PRESENT_VALUE, e.member("A", 7).state)
                assertTrue(e.extents.getValue("B").failures.single().cause.orEmpty().contains("open"))
                assertFalse(e.fields.getValue(p).complete)
            }
        }
    }

    @Test
    fun runtimePagingFailureKeepsPositiveWitnessAndCleanup() {
        seed()
        observe { s ->
            val collectionWithA = native(s, "A").single().identity.collectionId
            var closed = false
            val e = read(s, object : Reads() {
                override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
                    val cursor = super.open(session, collection)
                    if (collection != collectionWithA) return cursor
                    return object : Cursor by cursor {
                        private var advanced = false
                        override fun next() = cursor.next().also { advanced = true }
                        override fun hasNext(): Boolean {
                            if (advanced) throw IllegalArgumentException("paging")
                            return cursor.hasNext()
                        }
                        override fun close() {
                            cursor.close()
                            closed = true
                            throw IllegalStateException("runtime close")
                        }
                    }
                }
            })
            assertTrue(closed)
            assertEquals(PRESENT_VALUE, e.member("A", 7).state)
            assertEquals(PRESENT_NULL, e.member("Child", 9).state)
            assertEquals(UNRESOLVED, e.member("Child", 0).state)
            assertFalse(e.rowIdentity.complete)
            val failure = e.extents.getValue("A").failures.single()
            assertContains(failure.cause.orEmpty(), "paging")
            assertContains(failure.cleanup.single(), "runtime close")
        }
    }

    @Test
    fun cancellationClosesCursorBeforeCallerTeardown() {
        seed()
        observe { s ->
            val tx = s.activeTransaction
            val status = tx.status
            val cancel = CancellationException("stop reading")
            var closed = false
            val reads = object : Reads() {
                override fun open(session: DatabaseSessionEmbedded, collection: Int): Cursor {
                    val cursor = super.open(session, collection)
                    return object : Cursor by cursor {
                        override fun hasNext(): Boolean = throw cancel
                        override fun close() {
                            cursor.close()
                            closed = true
                        }
                    }
                }
            }
            assertSame(cancel, assertFailsWith<CancellationException> { read(s, reads) })
            assertTrue(closed)
            assertSame(tx, s.activeTransaction)
            assertEquals(status, tx.status)
        }
    }

    @Test fun pendingViewThenFreshCommit() = mutation(commit = true)
    @Test fun pendingViewThenFreshRollback() = mutation(commit = false)

    private fun mutation(commit: Boolean) {
        seed()
        val versions = observe { s -> nativeState(s).mapValues { it.value.first } }
        db.withSession { s ->
            val tx = s.begin()
            try {
                val before = read(s)
                val pending = s.schema.createClass("Pending", s.schema.getClass("Child")).setCustom("classId", "5")
                pending.createProperty("newKey", PropertyType.BOOLEAN)
                val child = native(s, "Child").associateBy { it.getProperty<Long>("localEntityId") }
                child.getValue(0L).setProperty("p", null)
                child.getValue(8L).removeProperty<Any?>("p")
                child.getValue(9L).delete()
                s.vertex("Pending", 12).setProperty("p", "new")
                s.vertex("Pending", 13).delete()

                val after = read(s)
                assertTrue(after.fields.getValue(p).complete, after.fields.toString())
                assertTrue(after.rowIdentity.complete)
                assertEquals(listOf("Child", "A", "V"), after.classes.getValue("Pending").ancestors)
                assertEquals(Property("newKey", "Pending", PropertyType.BOOLEAN, false, false),
                    after.classes.getValue("Pending").declared.single())
                assertEquals(PRESENT_VALUE, after.member("Pending", 12).state)
                assertTrue(after.row("Pending", 12).physical.collection < -1)
                assertTrue(after.row("Pending", 12).physical.position < -1L)
                assertEquals(ABSENT, before.member("Child", 0).state)
                assertEquals(PRESENT_NULL, after.member("Child", 0).state)
                assertEquals(PRESENT_VALUE, before.member("Child", 8).state)
                assertEquals(ABSENT, after.member("Child", 8).state)
                assertEquals(PRESENT_NULL, before.member("Child", 9).state)
                assertEquals(before.row("Child", 0).physical, after.row("Child", 0).physical)
                assertEquals(setOf(0L, 8L), after.rows.filter { it.concrete == "Child" }.map { it.localId.number }.toSet())
                assertEquals(listOf(12L), after.rows.filter { it.concrete == "Pending" }.map { it.localId.number })
                assertFalse("Pending" in before.classes)
                if (commit) tx.commit() else tx.rollback()
            } finally {
                s.activeTransactionOrNull?.rollback()
            }
        }
        observe { s ->
            val fresh = read(s)
            assertTrue(fresh.fields.getValue(p).complete)
            assertTrue(fresh.rowIdentity.complete)
            assertEquals(commit, "Pending" in fresh.classes)
            assertEquals(
                mapOf("A" to 1, "Child" to (if (commit) 2 else 3), "B" to 2) +
                    (if (commit) mapOf("Pending" to 1) else emptyMap()),
                fresh.rows.groupingBy { it.concrete }.eachCount()
            )
            assertEquals(if (commit) PRESENT_NULL else ABSENT, fresh.member("Child", 0).state)
            assertEquals(if (commit) ABSENT else PRESENT_VALUE, fresh.member("Child", 8).state)
            val native = nativeState(s, commit)
            assertEquals(if (commit) setOf(0L, 7L, 8L, 12L) else setOf(0L, 7L, 8L, 9L), native.keys)
            assertEquals(if (commit) Pair(true, null) else Pair(false, null), native.getValue(0L).second)
            assertEquals(if (commit) Pair(false, null) else Pair(true, "remove"), native.getValue(8L).second)
            assertEquals(versions.getValue(7L), native.getValue(7L).first)
            if (commit) {
                assertEquals(5L, fresh.classes.getValue("Pending").classId?.number)
                assertTrue(fresh.row("Pending", 12).physical.collection >= 0)
                assertEquals(Pair(true, "new"), native.getValue(12L).second)
                assertNotEquals(versions.getValue(0L), native.getValue(0L).first)
            } else {
                assertEquals(versions, native.mapValues { it.value.first })
                assertEquals(Pair(true, null), native.getValue(9L).second)
            }
        }
    }

    @Test
    fun observerAcquisitionAndPostActivationBeginFailures() {
        val acquire = fail("acquire")
        assertSame(acquire, assertFailsWith<DatabaseException> {
            observe(acquire = { throw acquire }, begin = { error("Begin ran without a session") }) {
                error("Reader ran without a session")
            }
        })
        val begin = fail("begin after activation")
        var active = false
        var rolledBack = false
        lateinit var borrowed: DatabaseSessionEmbedded
        assertSame(begin, assertFailsWith<DatabaseException> {
            observe(acquire = { db.openSession().also { borrowed = it } }, begin = { s ->
                assertSame(borrowed, s)
                s.beginReadOnly()
                active = s.activeTransaction.isActive
                throw begin
            }, afterRollback = { s ->
                assertSame(borrowed, s)
                rolledBack = s.activeTransactionOrNull == null
            }) {
                error("Reader ran after failing begin")
            }
        })
        assertTrue(active)
        assertTrue(rolledBack)
        assertTrue(borrowed.isClosed)
        assertFalse(borrowed.isActiveOnCurrentThread)
        assertTrue(begin.suppressed.isEmpty(), begin.suppressed.contentToString())
        observe { s -> assertTrue(read(s).rows.isEmpty()) }
    }

    private fun read(s: DatabaseSessionEmbedded, reads: Reads = Reads()): Evidence {
        val tx = s.activeTransaction
        val id = tx.id
        val status = tx.status
        val version = tx.mutationVersion
        return YouTrackDbMigrationEvidenceReader(reads).read(s, setOf(p)).also {
            assertSame(tx, s.activeTransaction)
            assertEquals(id, tx.id)
            assertEquals(status, tx.status)
            assertEquals(version, tx.mutationVersion)
        }
    }

    private fun <T> observe(
        acquire: () -> DatabaseSessionEmbedded = db::openSession,
        begin: (DatabaseSessionEmbedded) -> Unit = { it.beginReadOnly() },
        afterRollback: (DatabaseSessionEmbedded) -> Unit = {},
        block: (DatabaseSessionEmbedded) -> T
    ): T = acquire().use { s ->
        AutoCloseable {
            s.activeTransactionOrNull?.rollback()
            afterRollback(s)
        }.use {
            begin(s)
            block(s)
        }
    }

    private fun native(s: DatabaseSessionEmbedded, name: String): List<EntityImpl> =
        s.schema.getClass(name).collectionIds.flatMap { id ->
            RecordIteratorCollection<EntityImpl>(s, id, true).use { it.asSequence().toList() }
        }

    private fun nativeState(s: DatabaseSessionEmbedded, pendingCommitted: Boolean = false) =
        (listOf("A", "Child") + (if (pendingCommitted) listOf("Pending") else emptyList()))
            .flatMap { native(s, it) }.associate { row ->
                row.getProperty<Long>("localEntityId") to
                    Pair(row.version, Pair("p" in row.getPropertyNamesInternal(true, false), row.getProperty<String?>("p")))
            }

    private fun Evidence.row(name: String, id: Long): Row = rows.single { it.concrete == name && it.localId.number == id }
    private fun Evidence.member(name: String, id: Long): Member = row(name, id).members.getValue(p)
    private fun fail(message: String) = DatabaseException(message)

}
