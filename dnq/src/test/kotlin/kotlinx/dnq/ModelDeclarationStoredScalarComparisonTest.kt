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
package kotlinx.dnq

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.query.metadata.ConstraintDeclaration
import jetbrains.exodus.query.metadata.ConstraintImplementation.BUILT_IN
import jetbrains.exodus.query.metadata.ConstraintKind.NUMERIC_RANGE
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.DeclarationRequirement.OPTIONAL
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.IndexDeclaration
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.IndexingIntent.DEFAULT
import jetbrains.exodus.query.metadata.ModelDeclarations
import jetbrains.exodus.query.metadata.PropertyType.PRIMITIVE
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.ScalarDeclaration
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class ModelDeclarationStoredScalarComparisonTest {
    @Rule @JvmField
    val temp = TemporaryFolder()

    @Test
    fun `binding reads pending bounds and keeps detached class and declaration evidence`() = withDatabase { s ->
        val seed = s.begin()
        try {
            val root = s.schema.createAbstractClass("Base")
            root.createProperty("score", INTEGER).setMin("11").setMandatory(true).setNotNull(true)
            val child = s.schema.createClass("Child", root)
            s.schema.createClass("Leaf", child)
            s.schema.createClass("ScalarFree")
            s.schema.createClass("Broken").createProperty("threshold", INTEGER)
            seed.commit()
        } finally {
            if (seed.isActive) seed.rollback()
        }

        val limit = ConstraintDeclaration(NUMERIC_RANGE, "jetbrains.exodus.entitystore.constraints.inRange",
            BUILT_IN, minValue = 11)
        val base = ScalarDeclaration(DeclarationPropertyId("Base", "baseScore"), "score", PRIMITIVE, "Int", null,
            DEFAULT, REQUIRED, listOf(limit))
        val child = base.copy(property = DeclarationPropertyId("Features", "childScore"), requirement = OPTIONAL,
            constraints = listOf(limit.copy(minValue = 17)))
        val missing = base.copy(property = DeclarationPropertyId("Child", "missingKey"), databaseName = "missingNative",
            requirement = OPTIONAL, constraints = emptyList())
        val threshold = missing.copy(property = DeclarationPropertyId("Broken", "thresholdKey"), databaseName = "threshold")
        val childIndex = IndexDeclaration("Child", listOf(IndexFieldDeclaration("score", true)))
        val indexOnly = IndexDeclaration("Broken", listOf(IndexFieldDeclaration("indexOnly", true)))
        val types = listOf(
            TypeDeclaration("Base", true, emptyList(), NATURAL, listOf(base)),
            TypeDeclaration("Child", false, listOf("Base"), NATURAL, listOf(child, missing), indexes = listOf(childIndex)),
            TypeDeclaration("Leaf", false, listOf("Base", "Child"), NATURAL),
            TypeDeclaration("ScalarFree", false, emptyList(), NATURAL),
            TypeDeclaration("Broken", false, listOf("Uncaptured"), NATURAL, listOf(threshold),
                indexes = listOf(indexOnly), conditionalRequiredCandidates = setOf("predicateOnly"))
        )
        val orphan = ScalarSlotId("ScalarFree", "unknownKey")
        val capture = CompleteDeclarationCapture(ModelDeclarations(types.associateBy { it.name }), emptyMap(),
            emptyList(), emptyList(), listOf(ScalarSlotId("Base", "baseScore"), ScalarSlotId("Child", "childScore"),
                ScalarSlotId("Child", "missingKey"), ScalarSlotId("Broken", "thresholdKey"), orphan).associateWith { null },
            inheritedScalarIndexes = types.filter { it.registrationCategory == NATURAL }
                .associate { it.name to emptyList() },
            indexKeys = mapOf(
                "Base" to emptyList(), "Child" to listOf(listOf("childScore")),
                "Leaf" to emptyList(), "ScalarFree" to emptyList(),
                // Broken's index key has no captured scalar declaration.
                "Broken" to listOf(listOf("indexOnly"))
            ))

        val tx = s.begin()
        try {
            val warmed = assertNotNull(s.metadata.immutableSchemaSnapshot)
            fun warmedMin() = warmed.getClass("Base").getProperty("score").min
            val property = s.schema.getClass("Base").getProperty("score")
            val sentinel = s.newEntity("ScalarFree") as EntityImpl
            sentinel.setProperty("note", "pending")

            fun state(): List<Any?> {
                assertSame(tx, s.activeTransaction)
                assertTrue(tx.isActive)
                assertTrue(sentinel.isDirty)
                assertEquals("pending", sentinel.getProperty<String>("note"))
                return listOf(tx.id, tx.status, s.activeTxCount(), tx.mutationVersion, property.min,
                    sentinel.dirtyCounter, s.localCache.size, s.stats.loadedRecords)
            }

            fun measured(minimum: String): DeclarationStoredScalarComparison {
                assertEquals(minimum, property.min)
                val before = state()
                val result = capture.compareStoredScalars(s)
                assertEquals(before, state())
                return result
            }

            assertEquals("11", warmedMin())
            val first = measured("11")
            property.setMin("17")
            val second = measured("17")
            assertEquals("11", warmedMin())

            val lowerOnly = setOf("LOWER")
            for (context in listOf("Base", "Child", "Leaf")) {
                val baseContext = context == "Base"
                val prior = first.finding(context, "score")
                assertEquals(if (baseContext) emptySet() else lowerOnly, prior.differences, "$context at 11")
                assertEquals(baseContext, prior.agrees, "$context at 11")
                assertEquals("Base", prior.storedOwner)
                assertEquals("11", prior.rawMinimum)
                assertEquals(11L, prior.parsedMinimum)
                assertEquals(true, prior.expectedMandatory)
                assertEquals(true, prior.expectedNotNull)
                assertEquals(prior.copy(rawMinimum = "17", parsedMinimum = 17L,
                    differences = if (baseContext) lowerOnly else emptySet(), agrees = !baseContext),
                    second.finding(context, "score"), "$context at 17")
            }

            assertEquals(types.map { it.name }.toSet(), second.ownership.keys)
            assertTrue(second.ownership.getValue("Base").type.isAbstract)
            val leaf = second.ownership.getValue("Leaf")
            assertEquals(listOf("Base", "Child"), leaf.type.ancestors)
            val score = leaf.lookups.getValue("score")
            val childRegistration = VisibleScalar(ScalarSlotId("Child", "childScore"), child)
            assertEquals(listOf(VisibleScalar(ScalarSlotId("Base", "baseScore"), base), childRegistration), score.candidates)
            assertEquals(childRegistration, score.selected)
            assertEquals(ExpectedScalarOwner("Base", "score", INTEGER, null), score.owner)
            assertTrue(second.ownership.getValue("Base").lookups.getValue("score").requirements.indexInputs.isEmpty())
            assertEquals(listOf(childIndex), score.requirements.indexInputs)
            assertEquals(first.ownership, second.ownership)

            val absent = second.finding("Child", "missingNative")
            assertTrue(absent.storedLookupAbsent, "The modeled stored name needs an explicit native lookup")
            assertEquals(setOf("INSTALLED_SLOT", "EFFECTIVE_LOOKUP"), absent.differences)
            val empty = second.ownership.getValue("ScalarFree")
            assertEquals(setOf(orphan), empty.unmatchedSlots)
            assertTrue(empty.lookups.isEmpty())
            assertEquals(setOf("ScalarFree", "Broken"), second.incompleteClasses)
            val broken = second.ownership.getValue("Broken")
            assertEquals(listOf("Uncaptured"), broken.type.ancestors)
            assertEquals(ScalarOwnershipGap.MISSING_ANCESTOR, broken.lineageGap)
            assertNull(second.finding("Broken", "threshold").expectedMandatory)
            assertNull(second.finding("Broken", "threshold").expectedNotNull)
            assertTrue(second.finding("Broken", "predicateOnly").storedLookupAbsent)
            assertNull(second.finding("Broken", "predicateOnly").expectedMandatory)
            val indexed = second.finding("Broken", "indexOnly")
            assertTrue(indexed.storedLookupAbsent)
            assertEquals(true, indexed.expectedMandatory)
            assertEquals(true, indexed.expectedNotNull)
        } finally {
            tx.rollback()
        }
    }

    private fun withDatabase(block: (DatabaseSessionEmbedded) -> Unit) {
        val params = YTDBDatabaseParams.builder().withDatabasePath(temp.root.absolutePath)
            .withDatabaseName("scalarBinding").withDatabaseType(DatabaseType.MEMORY)
            .withAppUser("admin", "password").build()
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { db ->
            db.create("scalarBinding", DatabaseType.MEMORY, params.youTrackDBConfig, "admin", "password", "admin")
            db.open("scalarBinding", "admin", "password").use(block)
        }
    }
}
