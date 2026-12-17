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
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LONG
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl
import io.mockk.*
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class YouTrackDbStoredScalarComparisonLiveTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(false, false)

    @Test
    fun `live scalar comparison finds bound-only drift without record calls`() {
        db.withTxSession { s ->
            val bounded = s.createVertexClass("Bounded")
            bounded.createProperty("localEntityId", LONG).setMandatory(true).setNotNull(true)
            bounded.createProperty("score", INTEGER).setMin("11")
            s.newVertex("Bounded").also {
                it.setProperty("localEntityId", 1L)
                it.setProperty("score", 31)
            }
        }

        val scalar = ScalarDeclaration(DeclarationPropertyId("Bounded", "expectedScore"), "score",
            PropertyType.PRIMITIVE, "Int", null, IndexingIntent.DEFAULT, DeclarationRequirement.OPTIONAL,
            listOf(ConstraintDeclaration(ConstraintKind.NUMERIC_RANGE, "jetbrains.exodus.entitystore.constraints.inRange",
                ConstraintImplementation.BUILT_IN, minValue = 11)))
        val registration = ScalarRegistration("Bounded", "expectedScore", scalar.expectedYouTrackDbScalarLimits())
        val expected = mapOf("Bounded" to ExpectedStoredScalarClass(emptyList(), emptyList(), mapOf(
            "score" to ExpectedStoredScalarLookup(MigrationSlot("Bounded", "score"), INTEGER, registration,
                listOf(registration), mandatory = false, notNull = false)
        )))
        val limitedModel = model { entity("Bounded") { property("score", "integer") } }

        fun checkLimited(s: DatabaseSessionEmbedded) {
            val limited = limitedModel.compareYouTrackDbSchema(s)
            assertEquals(emptyList(), limited.differences)
            assertEquals(emptyList(), limited.flagConflicts)
            assertEquals(emptyList(), limited.unresolved)
        }

        val (collection, rid) = freshSession().use { s ->
            val tx = s.begin()
            try {
                checkLimited(s)
                val initial = compareYouTrackDbStoredScalars(expected, s.youTrackDbStoredScalarSchema(setOf("score")))
                assertTrue(initial.agrees, initial.toString())
                assertEquals(ScalarEndpointObservation("11", 11, false), initial.findings.single().lower)
                val id = s.schema.getClass("Bounded").collectionIds.single()
                RecordIteratorCollection<EntityImpl>(s, id, true).use {
                    assertTrue(it.hasNext())
                    id to it.next().identity
                }
            } finally {
                tx.rollback()
            }
        }

        db.withTxSession { s -> s.schema.getClass("Bounded").getProperty("score").setMin("17") }
        freshSession().use { s ->
            val tx = s.begin()
            try {
                checkLimited(s)
                withoutRecordCalls(s, tx, collection, rid) {
                    val result = compareYouTrackDbStoredScalars(expected, s.youTrackDbStoredScalarSchema(setOf("score")))
                    val finding = result.findings.single()
                    assertEquals(ScalarEndpointObservation("17", 17, false), finding.lower)
                    assertEquals(setOf(ScalarFacet.LOWER), finding.differences)
                    assertTrue(finding.unresolved.isEmpty(), finding.toString())
                    assertTrue(finding.coverage.isEmpty(), finding.toString())
                    assertTrue(result.classGaps.isEmpty())
                    assertTrue(result.expectedSlotConflicts.isEmpty())
                    assertTrue(result.collapsedSlots.isEmpty())
                }
            } finally {
                tx.rollback()
            }
        }
    }

    private fun freshSession() = db.database.open(db.dbName, db.username, db.password)

    private fun withoutRecordCalls(
        session: DatabaseSessionEmbedded, tx: FrontendTransactionImpl, collection: Int, rid: RID, block: () -> Unit
    ) {
        mockkObject(session, tx) {
            mockkConstructor(RecordIteratorCollection::class)
            try {
                val calls = IntArray(4)
                every { session.load<EntityImpl>(any()) } answers {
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

                assertEquals(31, session.load<EntityImpl>(rid).getProperty<Int>("score"))
                assertTrue(calls[0] > 0 && calls[1] > 0, "load controls: ${calls.toList()}")
                RecordIteratorCollection<EntityImpl>(session, collection, true).use {
                    assertTrue(it.hasNext())
                    assertEquals(rid, it.next().identity)
                }
                assertTrue(calls[2] > 0 && calls[3] > 0, "iterator controls: ${calls.toList()}")
                calls.fill(0)

                block()
                assertEquals(listOf(0, 0, 0, 0), calls.toList(), "session load, tx load, hasNext, next")
            } finally {
                unmockkConstructor(RecordIteratorCollection::class)
            }
        }
    }
}
