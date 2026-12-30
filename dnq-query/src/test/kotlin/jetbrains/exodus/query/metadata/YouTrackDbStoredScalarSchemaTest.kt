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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl
import io.mockk.*
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Property
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class YouTrackDbStoredScalarSchemaTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    private val keys = setOf("score", "missing")
    private val parent = Property("Parent", "score", INTEGER, "11", null, true, false)
    private val shadow = Property("Shadow", "score", INTEGER, "11", null, true, false)
    private val namesake = Property("Namesake", "score", STRING, null, "8", false, true)

    @Test
    fun `guards reject before acquiring schema`() {
        val s = mockk<DatabaseSessionEmbedded>()
        val tx = mockk<FrontendTransactionImpl>()
        fun rejects(message: String) {
            assertEquals(message, assertFailsWith<IllegalStateException> {
                s.youTrackDbStoredScalarSchema(keys)
            }.message)
            verify(exactly = 0) { s.schema }
        }

        every { s.isClosed } returns true
        rejects("Session is closed")
        every { s.isClosed } returns false
        every { s.isActiveOnCurrentThread } returns false
        rejects("Session is not active on the current thread")
        every { s.isActiveOnCurrentThread } returns true
        every { s.activeTransactionOrNull } returns null
        rejects("Session has no active transaction")
        every { s.activeTransactionOrNull } returns tx
        every { tx.atomicOperation } returns mockk()
        every { s.effectiveReadAtomicOperation } returns mockk()
        rejects("Session reads use a different atomic operation")
        every { s.effectiveReadAtomicOperation } returns tx.atomicOperation
        every { s.hooks } returns listOf(mockk<RecordHook>())
        rejects("Session has record hooks")
    }

    @Test
    fun `scoped snapshots skip unrelated lookups but include inherited declarations`() {
        seed()
        freshSession().use { s ->
            val tx = s.begin()
            val schema = s.schema
            schema.getClass("Namesake").createProperty("otherStored", INTEGER)
            val classes = schema.classes
            val child = classes.single { it.name == "Inherited" }
            mockkObject(schema, child) {
                every { schema.classes } returns classes
                val scoped = s.youTrackDbStoredScalarSchema(
                    mapOf("Inherited" to setOf("childExpected"), "Namesake" to setOf("otherExpected")),
                )
                assertEquals(mapOf("score" to Lookup.Found(parent), "childExpected" to Lookup.Absent),
                    scoped.fact("Inherited").effective)
                assertEquals(setOf("score", "otherStored", "otherExpected"), scoped.fact("Namesake").effective.keys)
                verify(exactly = 0) { child.getProperty("otherExpected") }
                verify(exactly = 0) { child.getProperty("otherStored") }
                val allKeys = s.youTrackDbStoredScalarSchema(setOf("childExpected", "otherExpected"))
                assertEquals(Lookup.Absent, allKeys.fact("Inherited").effective["otherExpected"])
            }
            tx.rollback()
        }
    }

    @Test
    fun `unrelated non-null lookup stays unresolved even when a declaration has the same key`() {
        seed()
        freshSession().use { s ->
            val tx = s.begin()
            val unrelated = s.schema.getClass("Namesake").getProperty("score")
            withInheritedLookup(s, unrelated) {
                val child = s.youTrackDbStoredScalarSchema(keys).fact("Inherited")
                assertEquals(Lookup.Unresolved(namesake), child.effective["score"])
                assertEquals(Lookup.Absent, child.effective["missing"])
            }
            tx.rollback()
        }
    }

    @Test
    fun `partial transitive ancestry cannot prove absence or an omitted owner`() {
        db.withTxSession { s ->
            val schema = s.schema
            val root = schema.createAbstractClass("Root")
            root.createProperty("score", INTEGER).setMin("3")
            val middle = schema.createAbstractClass("Middle", root)
            middle.createProperty("rank", STRING).setMax("8")
            schema.createClass("Leaf", middle)

            val classes = schema.classes
            val leaf = classes.single { it.name == "Leaf" }
            val middleEntry = classes.single { it.name == "Middle" }
            assertEquals(listOf("Middle"), leaf.superClassesNames)
            assertEquals(listOf("Root"), middleEntry.superClassesNames)
            assertEquals(setOf("Middle", "Root"), leaf.allSuperClasses.map { it.name }.toSet())
            mockkObject(schema, leaf) {
                every { schema.classes } returns classes
                every { leaf.allSuperClasses } returns listOf(middleEntry)
                val evidence = s.youTrackDbStoredScalarSchema(setOf("missing"))
                val fact = evidence.fact("Leaf")
                assertEquals(Lookup.Unresolved(null), fact.effective["missing"], "incomplete Leaf ancestry")
                assertEquals(
                    Lookup.Unresolved(Property("Root", "score", INTEGER, "3", null, false, false)),
                    fact.effective["score"]
                )
                assertEquals(
                    Lookup.Found(Property("Middle", "rank", STRING, null, "8", false, false)),
                    fact.effective["rank"]
                )
                assertEquals(Lookup.Absent, evidence.fact("Middle").effective["missing"])

                val rootEntry = classes.single { it.name == "Root" }
                every { leaf.allSuperClasses } returns listOf(rootEntry)
                val brokenPath = s.youTrackDbStoredScalarSchema(setOf("missing")).fact("Leaf")
                assertEquals(Lookup.Unresolved(null), brokenPath.effective["missing"])
                assertEquals(
                    Lookup.Unresolved(Property("Root", "score", INTEGER, "3", null, false, false)),
                    brokenPath.effective["score"],
                    "the reported owner needs a corroborated path through Middle"
                )
            }
        }
    }

    @Test
    fun `matching Leaf ancestry cannot hide a contradictory ancestor`() {
        db.withTxSession { s ->
            val schema = s.schema
            val root = schema.createAbstractClass("Root")
            root.createProperty("score", INTEGER).setMin("3")
            val middle = schema.createAbstractClass("Middle", root)
            middle.createProperty("rank", STRING).setMax("8")
            schema.createClass("Leaf", middle)
            schema.createClass("Independent")

            val classes = schema.classes
            val leaf = classes.single { it.name == "Leaf" }
            val middleEntry = classes.single { it.name == "Middle" }
            assertEquals(listOf("Middle"), leaf.superClassesNames)
            assertEquals(listOf("Root"), middleEntry.superClassesNames)
            assertEquals(listOf("Root"), middleEntry.allSuperClasses.map { it.name })
            mockkObject(schema, leaf, middleEntry) {
                every { schema.classes } returns classes
                every { leaf.allSuperClasses } returns listOf(middleEntry)
                every { middleEntry.superClassesNames } returns emptyList()

                val evidence = s.youTrackDbStoredScalarSchema(setOf("missing"))
                val fact = evidence.fact("Leaf")
                assertEquals(Lookup.Unresolved(null), fact.effective["missing"], "Middle has contradictory ancestry")
                assertEquals(
                    Lookup.Unresolved(Property("Root", "score", INTEGER, "3", null, false, false)),
                    fact.effective["score"],
                    "retain the unrequested key from Middle's report without proving its owner"
                )
                assertEquals(
                    Lookup.Found(Property("Middle", "rank", STRING, null, "8", false, false)),
                    fact.effective["rank"]
                )
                assertEquals(Lookup.Absent, evidence.fact("Independent").effective["missing"])
            }
        }
    }

    @Test
    fun `discovers unrequested properties on own and inherited lookups`() {
        seed()
        freshSession().use { s ->
            val tx = s.begin()
            val evidence = s.youTrackDbStoredScalarSchema(setOf("missing"))
            assertEquals(Lookup.Found(parent), evidence.fact("Parent").effective["score"])
            assertEquals(Lookup.Found(parent), evidence.fact("Inherited").effective["score"])
            assertEquals(Lookup.Found(shadow), evidence.fact("Shadow").effective["score"])
            assertEquals(Lookup.Absent, evidence.fact("Inherited").effective["missing"])
            tx.rollback()
        }
    }

    @Test
    fun `matching owner key and facts cannot corroborate a different native ID`() {
        seed()
        freshSession().use { s ->
            val tx = s.begin()
            val native = s.schema.getClass("Parent").getProperty("score")
            val differentId = assertNotNull(native.id) xor 1
            val lookup = mockk<SchemaProperty>()
            every { lookup.id } returns differentId
            every { lookup.ownerClass } returns native.ownerClass
            every { lookup.name } returns "score"
            every { lookup.type } returns INTEGER
            every { lookup.min } returns "11"
            every { lookup.max } returns null
            every { lookup.isMandatory } returns true
            every { lookup.isNotNull } returns false
            withInheritedLookup(s, lookup) {
                val child = s.youTrackDbStoredScalarSchema(keys).fact("Inherited")
                assertEquals(Lookup.Unresolved(parent), child.effective["score"])
                assertEquals(Lookup.Absent, child.effective["missing"])
            }
            tx.rollback()
        }
    }

    @Test
    fun `null lookup with a known declaration is unresolved`() {
        seed()
        freshSession().use { s ->
            val tx = s.begin()
            withInheritedLookup(s, null) {
                val evidence = s.youTrackDbStoredScalarSchema(keys)
                assertEquals(listOf(parent), evidence.fact("Parent").declared)
                assertEquals(Lookup.Unresolved(null), evidence.fact("Inherited").effective["score"])
                assertEquals(Lookup.Absent, evidence.fact("Inherited").effective["missing"])
            }
            tx.rollback()
        }
    }

    @Test
    fun `missing or cyclic roster entries cannot prove an inherited owner`() {
        seed()
        freshSession().use { s ->
            val tx = s.begin()
            val schema = s.schema
            val classes = schema.classes
            val base = classes.single { it.name == "Parent" }
            mockkObject(schema, base) {
                every { schema.classes } returns classes.filterNot { it.name == "Parent" }

                fun checkInherited() {
                    val evidence = s.youTrackDbStoredScalarSchema(keys)
                    val child = evidence.fact("Inherited")
                    assertEquals(Lookup.Unresolved(null), child.effective["missing"])
                    assertEquals(Lookup.Unresolved(parent), child.effective["score"])
                    assertEquals(Lookup.Absent, evidence.fact("Empty").effective["missing"])
                }

                checkInherited()
                every { schema.classes } returns classes
                every { base.superClassesNames } returns listOf("Parent")
                every { base.allSuperClasses } returns listOf(base)
                checkInherited()
                assertEquals(Lookup.Found(parent), s.youTrackDbStoredScalarSchema(keys).fact("Parent").effective["score"])
            }
            tx.rollback()
        }
    }

    @Test
    fun `live detached reads leave the caller free to commit`() = observeCallerOutcome(commit = true)

    @Test
    fun `live detached reads leave the caller free to roll back`() = observeCallerOutcome(commit = false)

    private fun freshSession() = db.database.open(db.dbName, db.username, db.password)

    private fun seed() = db.withTxSession { s ->
        val schema = s.schema
        val base = schema.createAbstractClass("Parent")
        base.createProperty("score", INTEGER).setMin("11").setMandatory(true)
        schema.createClass("Inherited", base)
        schema.createClass("Shadow", base).createProperty("score", INTEGER).setMin("11").setMandatory(true)
        schema.createClass("Namesake").createProperty("score", STRING).setMax("8").setNotNull(true)
        schema.createClass("Empty")
        s.newEntity("Empty").setProperty("note", "baseline")
    }

    private fun observeCallerOutcome(commit: Boolean) {
        seed()
        val (collection, rid) = freshSession().use { s ->
            val tx = s.begin()
            val id = s.schema.getClass("Empty").collectionIds.single()
            val identity = RecordIteratorCollection<EntityImpl>(s, id, true).use {
                assertTrue(it.hasNext(), "committed sentinel")
                it.next().identity
            }
            tx.rollback()
            id to identity
        }
        freshSession().use { s ->
            val tx = s.begin()
            val warmed = assertNotNull(s.metadata.immutableSchemaSnapshot)
            assertEquals("11", warmed.getClass("Parent").getProperty("score").min)
            watchRecords(s, tx, rid, collection) { row, calls ->
                row.setProperty("note", "pending")
                val native = s.schema.getClass("Parent").getProperty("score")
                fun state(): List<Any?> {
                    assertSame(tx, s.activeTransaction)
                    assertTrue(tx.isActive)
                    return listOf(tx.id, tx.status, s.activeTxCount(), tx.mutationVersion,
                        native.min, row.getProperty<String>("note"), row.dirtyCounter,
                        s.localCache.size, s.stats.loadedRecords)
                }
                fun <T> measured(block: () -> T): T {
                    val before = state()
                    assertEquals("pending", row.getProperty<String>("note"))
                    assertTrue(row.isDirty)
                    calls.fill(0)
                    val result = block()
                    assertEquals(before, state())
                    assertEquals(listOf(0, 0, 0, 0), calls.toList(), "session load, tx load, hasNext, next")
                    return result
                }

                val first = measured { s.youTrackDbStoredScalarSchema(keys) }
                assertFacts(first, parent)
                native.setMin("17")
                assertEquals("17", native.min)
                assertEquals("11", warmed.getClass("Parent").getProperty("score").min)
                val repeat = measured { s.youTrackDbStoredScalarSchema(keys) }
                assertFacts(repeat, parent.copy(min = "17"))
                assertFacts(first, parent)

                val property = s.schema.getClass("Inherited").getProperty("score")
                val failure = IllegalArgumentException("bound getter")
                withInheritedLookup(s, property) {
                    mockkObject(property) {
                        var typeRead = false
                        every { property.type } answers { callOriginal().also { typeRead = true } }
                        every { property.min } answers {
                            assertTrue(typeRead)
                            throw failure
                        }
                        measured {
                            assertSame(failure, assertFailsWith<IllegalArgumentException> {
                                s.youTrackDbStoredScalarSchema(keys)
                            })
                        }
                    }
                }
            }
            if (commit) tx.commit() else tx.rollback()
        }
        freshSession().use { s ->
            val tx = s.begin()
            val expectedMin = if (commit) "17" else "11"
            assertEquals(expectedMin, s.schema.getClass("Parent").getProperty("score").min)
            assertEquals(expectedMin, s.schema.getClass("Inherited").getProperty("score").min)
            assertEquals("11", s.schema.getClass("Shadow").getProperty("score").min)
            assertEquals(if (commit) "pending" else "baseline", s.load<EntityImpl>(rid).getProperty<String>("note"))
            tx.rollback()
        }
    }

    private fun assertFacts(evidence: YouTrackDbStoredScalarSchema, base: Property) {
        val declared = mapOf("Parent" to base, "Shadow" to shadow, "Namesake" to namesake)
        val effective = declared + ("Inherited" to base)
        for (name in listOf("Parent", "Inherited", "Shadow", "Namesake", "Empty")) {
            val fact = evidence.fact(name)
            val parents = if (name in listOf("Inherited", "Shadow")) listOf("Parent") else emptyList()
            assertEquals(parents, fact.parents, name)
            assertEquals(parents, fact.ancestors, name)
            assertEquals(name == "Parent", fact.abstract, name)
            assertEquals(listOfNotNull(declared[name]), fact.declared, name)
            assertEquals(effective[name]?.let { Lookup.Found(it) } ?: Lookup.Absent, fact.effective["score"], name)
            assertEquals(Lookup.Absent, fact.effective["missing"], name)
        }
    }

    private fun YouTrackDbStoredScalarSchema.fact(name: String) = classes.single { it.name == name }

    private fun withInheritedLookup(s: DatabaseSessionEmbedded, property: SchemaProperty?, block: () -> Unit) {
        val schema = s.schema
        val classes = schema.classes
        val child = classes.single { it.name == "Inherited" }
        mockkObject(schema, child) {
            every { schema.classes } returns classes
            every { child.getProperty("score") } returns property
            block()
        }
    }

    private fun watchRecords(s: DatabaseSessionEmbedded, tx: FrontendTransactionImpl, rid: RID, collection: Int,
                             block: (EntityImpl, IntArray) -> Unit) {
        mockkObject(s, tx) {
            mockkConstructor(RecordIteratorCollection::class)
            try {
                val calls = IntArray(4)
                every { s.load<EntityImpl>(any()) } answers {
                    calls[0]++
                    callOriginal()
                }
                every { tx.loadRecord(any()) } answers {
                    calls[1]++
                    callOriginal()
                }
                every { anyConstructed<RecordIteratorCollection<EntityImpl>>().hasNext() } answers {
                    calls[2]++
                    callOriginal()
                }
                every { anyConstructed<RecordIteratorCollection<EntityImpl>>().next() } answers {
                    calls[3]++
                    callOriginal()
                }
                val row = s.load<EntityImpl>(rid)
                assertEquals("baseline", row.getProperty<String>("note"))
                assertTrue(calls[0] > 0 && calls[1] > 0, "direct load observers: ${calls.toList()}")
                RecordIteratorCollection<EntityImpl>(s, collection, true).use {
                    assertTrue(it.hasNext())
                    assertEquals(rid, it.next().identity)
                }
                assertTrue(calls[2] > 0 && calls[3] > 0, "iterator observers: ${calls.toList()}")
                calls.fill(0)
                block(row, calls)
            } finally {
                unmockkConstructor(RecordIteratorCollection::class)
            }
        }
    }
}
