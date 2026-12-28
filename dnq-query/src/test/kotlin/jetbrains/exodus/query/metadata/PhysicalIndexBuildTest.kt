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

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import io.mockk.every
import io.mockk.mockkObject
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.UNVERIFIABLE
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PhysicalIndexBuildTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    private fun scalar(owner: String, key: String) = ModelIndexField(
        IndexFieldDeclaration(key, true), DeclarationPropertyId(owner, key), INTEGER,
        DefaultCollate::class.java.name, optional = true, options = emptyMap()
    )

    @Test fun nonTransactionalPhaseWithIncludeNullsDefault() = phase(ignoreNulls = false)
    @Test fun nonTransactionalPhaseWithIgnoreNullsDefault() = phase(ignoreNulls = true)

    private fun phase(ignoreNulls: Boolean) = db.withSession { s ->
        val single = "Parent_left"
        val pair = "Parent_left_right"
        val deferred = "Parent_later"
        val preparation = setOf(single, pair)
        val full = preparation + deferred
        val left = scalar("Parent", "left")
        val plan = lowerPhysicalIndexPlan(planModelIndexes(
            listOf(ModelIndexType("Parent", explicit = listOf(
                ExplicitModelIndex(listOf(left), false),
                ExplicitModelIndex(listOf(scalar("Parent", "right"), left), false),
                ExplicitModelIndex(listOf(scalar("Parent", "later")), false)
            ))), autoIndex = false
        )).sortedBy { it.name == deferred }.map { definition ->
            if (definition.name != single) definition else definition.copy(coverage = definition.coverage +
                ModelIndexCoverage(ModelIndexOrigin.EXPLICIT, definition.backing.copy(owner = "Child"), definition.backing))
        }
        assertEquals(full, plan.map { it.name }.toSet())
        assertEquals(deferred, plan.last().name)
        val manager = s.sharedContext.indexManager
        s.storage.contextConfiguration.setValue(INDEX_IGNORE_NULL_VALUES_DEFAULT, ignoreNulls)
        assertEquals(ignoreNulls, s.storage.contextConfiguration.getValueAsBoolean(INDEX_IGNORE_NULL_VALUES_DEFAULT))
        s.withTx {
            val parent = s.schema.createVertexClass("Parent")
            s.schema.createClass("Child", parent)
            for (key in listOf("left", "right", "later")) parent.createProperty(key, INTEGER)
            parent.createIndex(deferred, "NOTUNIQUE", "left")
        }
        s.withTx { s.activeTransaction.newVertex("Child").setProperty("right", 17) }
        val nullRid = s.withTx {
            s.activeTransaction.query("select from Child").use { it.vertexStream().toList().single().identity }
        }
        val conflictId = s.withTx { assertNotNull(manager.getIndex(s, deferred)).indexId }
        val conflict = assertFailsWith<IllegalStateException> {
            s.buildPhysicalIndexPhase(plan, preparation, requiredInstalled = emptySet())
        }
        assertTrue(conflict.message.orEmpty().contains("'$deferred'") &&
            conflict.message.orEmpty().contains("INCOMPATIBLE"), conflict.message)
        s.withTx {
            assertNull(manager.getIndex(s, single))
            assertNull(manager.getIndex(s, pair))
            assertEquals(conflictId, assertNotNull(manager.getIndex(s, deferred)).indexId)
            manager.dropIndex(s, deferred)
        }
        assertFailsWith<IllegalArgumentException> {
            s.buildPhysicalIndexPhase(plan + plan.last(), preparation, requiredInstalled = emptySet())
        }
        assertFailsWith<IllegalArgumentException> {
            s.buildPhysicalIndexPhase(plan, setOf("not_planned"), requiredInstalled = emptySet())
        }
        val unresolved = plan.dropLast(1) + plan.last().copy(name = null, keys = listOf(null))
        val unknown = assertFailsWith<IllegalStateException> {
            s.buildPhysicalIndexPhase(unresolved, preparation, requiredInstalled = emptySet())
        }
        assertTrue(unknown.message.orEmpty().contains("UNVERIFIABLE"), unknown.message)
        val missing = assertFailsWith<IllegalStateException> {
            s.buildPhysicalIndexPhase(plan, preparation, requiredInstalled = setOf(deferred))
        }
        assertTrue(missing.message.orEmpty().contains("'$deferred'") && missing.message.orEmpty().contains("missing"))
        s.withTx {
            val tx = s.activeTransaction
            tx.newVertex("Child").setProperty("right", 23)
            assertFailsWith<IllegalStateException> { s.buildPhysicalIndexPhase(plan, preparation, emptySet()) }
            assertFailsWith<IllegalStateException> { s.verifyPhysicalIndexPhase(plan, preparation) }
            assertSame(tx, s.activeTransaction)
            assertNull(manager.getIndex(s, single))
            assertNull(manager.getIndex(s, pair))
            tx.rollback()
        }
        assertFalse(s.isTxActive)

        s.buildPhysicalIndexPhase(plan, preparation, requiredInstalled = emptySet())

        fun snapshot() = s.withTx {
            val indexes = manager.getIndexes(s).associate { index ->
                index.name to Triple(index.indexId, index.type, index.definition.fieldsToIndex.toList())
            }
            val rows = s.activeTransaction.query("select from Parent").use { result ->
                result.vertexStream().toList().associate { row ->
                    row.identity to listOf("left", "right", "later").map { row.getProperty<Int>(it) }
                }
            }
            indexes to rows
        }

        val beforeAbsent = snapshot()
        assertEquals(
            mapOf(single to ("NOTUNIQUE" to listOf("left")), pair to ("NOTUNIQUE" to listOf("right", "left"))),
            beforeAbsent.first.filterKeys { it in full }.mapValues { (_, index) -> index.second to index.third }
        )
        assertEquals(mapOf(nullRid to listOf(null, 17, null)), beforeAbsent.second)
        s.verifyPhysicalIndexPhase(plan, preparation)
        assertFalse(s.isTxActive)
        assertEquals(beforeAbsent, snapshot())
        assertFailsWith<IllegalStateException> { s.verifyPhysicalIndexPhase(plan, full) }

        val options: Map<String, Any> = mapOf("ignoreNullValues" to false)
        s.schema.getClass("Parent").createIndex(deferred, "NOTUNIQUE", null, options, *arrayOf("right"))
        s.withTx { assertFalse(assertNotNull(manager.getIndex(s, deferred)).definition.isNullValuesIgnored) }
        val beforeConflict = snapshot()
        assertEquals(listOf("later"), plan.last().keys)
        val wrong = assertNotNull(beforeConflict.first[deferred])
        assertEquals("NOTUNIQUE" to listOf("right"), wrong.second to wrong.third)
        assertEquals(beforeAbsent, (beforeConflict.first - deferred) to beforeConflict.second)
        val wrongDefinition = assertFailsWith<IllegalStateException> { s.verifyPhysicalIndexPhase(plan, preparation) }
        assertTrue(
            wrongDefinition.message.orEmpty().startsWith("Index '$deferred' on Parent: INCOMPATIBLE."),
            wrongDefinition.message
        )
        assertFalse(s.isTxActive)
        assertEquals(beforeConflict, snapshot())
        s.withTx { manager.dropIndex(s, deferred) }
        val survivor = s.withTx {
            assertNull(manager.getIndex(s, deferred))
            val index = assertNotNull(manager.getIndex(s, single))
            assertEquals(mapOf("ignoreNullValues" to false), index.metadata)
            assertFalse(index.definition.isNullValuesIgnored)
            assertEquals(listOf(nullRid), index.getRids(s, null).use { it.toList() })
            assertEquals(listOf("right", "left"), assertNotNull(manager.getIndex(s, pair)).definition.fieldsToIndex)
            index.indexId
        }
        s.buildPhysicalIndexPhase(plan, selected = setOf(deferred), requiredInstalled = preparation)
        s.verifyPhysicalIndexPhase(plan, full)
        s.withTx {
            assertEquals(survivor, assertNotNull(manager.getIndex(s, single)).indexId)
            assertEquals(listOf(nullRid), assertNotNull(manager.getIndex(s, deferred)).getRids(s, null).use { it.toList() })
        }

        val beforeUnverifiable = snapshot()
        val unresolvedDeferred = plan.dropLast(1) + plan.last().copy(keys = listOf(null))
        val unverifiable = assertFailsWith<IllegalStateException> {
            s.verifyPhysicalIndexPhase(unresolvedDeferred, preparation)
        }
        assertEquals("Index '$deferred' on Parent: UNVERIFIABLE. Unresolved or unsupported index keys", unverifiable.message)
        assertFalse(s.isTxActive)
        assertEquals(beforeUnverifiable, snapshot())
    }

    @Test
    fun unresolvedLinksStopSelectedScalarBuildsInBothPaths() = db.withSession { s ->
        val key = scalar("Item", "key")
        val link = ModelIndexField(IndexFieldDeclaration("peer", false), null, LINK, null, null, null)
        val modeled = planModelIndexes(listOf(ModelIndexType("Item", explicit = listOf(
            ExplicitModelIndex(listOf(key), false, 0), ExplicitModelIndex(listOf(key, link), false, 1)
        ))), autoIndex = false)
        val selected = setOf("Item_key")
        val manager = s.sharedContext.indexManager
        s.withTx {
            val item = s.schema.createVertexClass("Item")
            item.createProperty("key", INTEGER)
            item.createIndex("retained", "NOTUNIQUE", "key")
        }
        s.withTx { s.activeTransaction.newVertex("Item").setProperty("key", 7) }

        fun snapshot() = s.schema.indexes.toSet() to
            s.activeTransaction.query("select from Item").use { result ->
                result.stream().map { it.identity to it.getProperty<Int>("key") }.toList()
            }
        val before = s.withTx { snapshot() }
        val retainedId = s.withTx { assertNotNull(manager.getIndex(s, "retained")).indexId }
        fun assertUnchanged() {
            assertEquals(before, snapshot())
            assertEquals(retainedId, assertNotNull(manager.getIndex(s, "retained")).indexId)
            assertNull(manager.getIndex(s, "Item_key"))
            assertNull(manager.getIndex(s, "Item_key_out_owner_link"))
        }

        for (names in listOf(null, mapOf(1 to "out_owner_link"))) {
            val plan = lowerPhysicalIndexPlan(modeled) { names }
            assertEquals(listOf("Item_key", names?.let { "Item_key_out_owner_link" }), plan.map { it.name })
            s.withTx {
                assertEquals(listOf(CONFIRMED_MISSING, UNVERIFIABLE), s.comparePhysicalIndexes(plan).map { it.status })
            }
            val phase = assertFailsWith<IllegalStateException> {
                s.buildPhysicalIndexPhase(plan, selected, requiredInstalled = emptySet())
            }
            assertTrue(phase.message.orEmpty().contains("UNVERIFIABLE"), phase.message)
            assertFalse(s.isTxActive)
            s.withTx { assertUnchanged() }
            for (allowFallback in listOf(false, true)) {
                s.withTx {
                    val tx = s.activeTransaction
                    val status = tx.status
                    val version = tx.mutationVersion
                    val startup = assertFailsWith<IllegalStateException> {
                        s.buildStartupPhysicalIndexesInTransaction(plan, selected, allowFallback, emptySet())
                    }
                    assertTrue(startup.message.orEmpty().contains("UNVERIFIABLE"), startup.message)
                    assertSame(tx, s.activeTransaction)
                    assertEquals(status, tx.status)
                    assertEquals(version, tx.mutationVersion)
                    assertUnchanged()
                }
                s.withTx { assertUnchanged() }
            }
        }
    }

    private val preparationIndexes = setOf("Item_bucket")
    private val deferredIndexes = setOf("Item_key_unique")

    @Test
    fun phaseDoesNotEnumerateExistingOrNewIndexesAndNotifiesOnlyBeforeMissingCreates() = db.withSession { s ->
        val plan = s.preparePhaseSchema()
        s.withTx {
            s.activeTransaction.newVertex("Item").apply {
                setProperty("bucket", 1)
                setProperty("key", 7)
            }
        }
        s.buildPhysicalIndexPhase(plan, preparationIndexes, emptySet())
        val manager = s.sharedContext.indexManager
        val kept = s.withTx { assertNotNull(manager.getIndex(s, preparationIndexes.single())).indexId }
        val creates = mutableListOf<String>()
        var resolutions = 0
        fun resolve(): List<BoundPhaseIndex> {
            resolutions++
            return plan.map { BoundPhaseIndex(it, null) }
        }
        mockkObject(YouTrackDbRelationshipEvidenceReader.Companion) {
            every { YouTrackDbRelationshipEvidenceReader.openNativeExtent(s, any()) } throws
                AssertionError("Normal phase opened a DNQ source audit for Item")
            s.buildVerifiedIndexPhase(deferredIndexes, preparationIndexes, { resolve() },
                beforeCreate = { name ->
                    assertFalse(s.isTxActive)
                    assertFalse(s.schema.indexExists(name))
                    creates.add(name)
                }) { _, failure -> failure }
            s.buildVerifiedIndexPhase(deferredIndexes, preparationIndexes, { resolve() },
                beforeCreate = { error("Already installed: $it") }) { _, failure -> failure }
        }
        assertEquals(deferredIndexes.toList(), creates)
        assertEquals(2, resolutions) // One metadata resolution per invocation, never during post-DDL checks.
        s.withTx {
            assertEquals(kept, assertNotNull(manager.getIndex(s, preparationIndexes.single())).indexId)
            val built = assertNotNull(manager.getIndex(s, deferredIndexes.single()))
            assertEquals(1L, built.getRids(s, 7).use { it.count() })
        }
    }

    private fun DatabaseSessionEmbedded.preparePhaseSchema(): List<PhysicalIndexDefinition> {
        withTx {
            val item = schema.createVertexClass("Item")
            item.createProperty("bucket", INTEGER)
            item.createProperty("key", INTEGER)
        }
        return lowerPhysicalIndexPlan(planModelIndexes(
            listOf(ModelIndexType("Item", explicit = listOf(
                ExplicitModelIndex(listOf(scalar("Item", "bucket")), false),
                ExplicitModelIndex(listOf(scalar("Item", "key")), true)
            ))), autoIndex = false
        ))
    }

    @Test
    fun failedCleanupReadPreservesDuplicateAndLeavesThePartialRegistrationForRecovery(): Unit = db.withSession { s ->
        val plan = s.preparePhaseSchema()
        s.withTx {
            repeat(2) { s.activeTransaction.newVertex("Item").setProperty("key", 7) }
        }
        val name = deferredIndexes.single()
        val manager = s.sharedContext.indexManager
        fun build() = s.buildVerifiedIndexPhase(deferredIndexes, emptySet(), {
            plan.map { BoundPhaseIndex(it, null) }
        }) { _, failure -> failure }

        // Fail the pre-drop read of the failed registration, not preflight or the populated fill.
        val cleanup = IllegalStateException("cleanup catalog unavailable")
        val schema = s.schema
        mockkObject(schema) {
            every { schema.indexExists(name) } answers {
                val exists = callOriginal()
                if (exists && !s.isTxActive) throw cleanup
                exists
            }
            val primary = assertFailsWith<RecordDuplicatedException> { build() }
            assertEquals(name, primary.indexName)
            assertEquals(7, primary.key)
            assertSame(cleanup, primary.suppressed.single())
        }
        s.withTx { assertNotNull(manager.getIndex(s, name)) }
    }

    @Test
    fun preparationSurvivesFailedDeferredUniqueBuildAndCorrectedRetry() = db.withSession { s ->
        val plan = s.preparePhaseSchema()
        val manager = s.sharedContext.indexManager
        val prep = preparationIndexes.single()
        val unique = deferredIndexes.single()
        fun rows() = s.withTx {
            s.activeTransaction.query("select from Item").use { result ->
                result.vertexStream().toList().associate { row ->
                    assertNotNull(row.getProperty<Int>("bucket")) to
                        (assertNotNull(row.getProperty<Int>("key")) to row.identity)
                }
            }
        }

        s.buildPhysicalIndexPhase(plan, preparationIndexes, requiredInstalled = emptySet())
        s.verifyPhysicalIndexPhase(plan, preparationIndexes)
        val survivor = s.withTx {
            assertNull(manager.getIndex(s, unique))
            assertNotNull(manager.getIndex(s, prep)).indexId
        }
        s.withTx {
            for (bucket in 1..2) s.activeTransaction.newVertex("Item").apply {
                setProperty("bucket", bucket)
                setProperty("key", 7)
            }
        }
        val committed = rows()
        assertEquals(mapOf(1 to 7, 2 to 7), committed.mapValues { it.value.first })

        val failure = assertFailsWith<RecordDuplicatedException> {
            s.buildPhysicalIndexPhase(plan, deferredIndexes, requiredInstalled = preparationIndexes)
        }
        assertEquals(unique, failure.indexName)
        assertEquals(7, failure.key)
        assertFalse(s.isTxActive)
        assertEquals(committed, rows())
        s.verifyPhysicalIndexPhase(plan, preparationIndexes)
        s.withTx {
            assertNull(manager.getIndex(s, unique))
            val index = assertNotNull(manager.getIndex(s, prep))
            assertEquals(survivor, index.indexId)
            for ((bucket, row) in committed) {
                assertEquals(listOf(row.second), index.getRids(s, bucket).use { it.toList() })
            }
        }

        s.withTx {
            s.activeTransaction.query("select from Item where bucket = 2").use {
                it.vertexStream().toList().single().setProperty("key", 8)
            }
        }
        s.buildPhysicalIndexPhase(plan, deferredIndexes, requiredInstalled = preparationIndexes)
        s.verifyPhysicalIndexPhase(plan, preparationIndexes + deferredIndexes)
        s.withTx {
            val prepIndex = assertNotNull(manager.getIndex(s, prep))
            val uniqueIndex = assertNotNull(manager.getIndex(s, unique))
            assertEquals(survivor, prepIndex.indexId)
            for ((bucket, row) in committed) {
                assertEquals(listOf(row.second), prepIndex.getRids(s, bucket).use { it.toList() })
            }
            assertEquals(listOf(committed.getValue(1).second), uniqueIndex.getRids(s, 7).use { it.toList() })
            assertEquals(listOf(committed.getValue(2).second), uniqueIndex.getRids(s, 8).use { it.toList() })
        }
    }

    @Test
    fun installedFinalIndexDoesNotExcuseMissingPreparation() = db.withSession { s ->
        val plan = s.preparePhaseSchema()
        val manager = s.sharedContext.indexManager
        val prep = preparationIndexes.single()
        val unique = deferredIndexes.single()
        s.buildPhysicalIndexPhase(plan, preparationIndexes, requiredInstalled = emptySet())
        s.buildPhysicalIndexPhase(plan, deferredIndexes, requiredInstalled = preparationIndexes)
        s.verifyPhysicalIndexPhase(plan, preparationIndexes + deferredIndexes)
        val finalId = s.withTx {
            assertNotNull(manager.getIndex(s, unique)).indexId.also { manager.dropIndex(s, prep) }
        }

        s.verifyPhysicalIndexPhase(plan, deferredIndexes)
        val verification = assertFailsWith<IllegalStateException> {
            s.verifyPhysicalIndexPhase(plan, preparationIndexes + deferredIndexes)
        }
        val build = assertFailsWith<IllegalStateException> {
            s.buildPhysicalIndexPhase(plan, deferredIndexes, requiredInstalled = preparationIndexes)
        }
        for (error in listOf(verification, build)) {
            assertTrue(error.message.orEmpty().contains("'$prep'") &&
                error.message.orEmpty().contains("missing"), error.message)
        }
        s.withTx {
            assertNull(manager.getIndex(s, prep))
            assertEquals(finalId, assertNotNull(manager.getIndex(s, unique)).indexId)
        }
    }

    @Test
    fun startupCommitsEmptyOwnersFirstAndRechecksTail() = db.withSession { s ->
        val empty = "Empty_key"
        val populated = "Populated_key"
        val plan = lowerPhysicalIndexPlan(planModelIndexes(
            listOf("Empty", "Populated").map { owner ->
                ModelIndexType(owner, explicit = listOf(ExplicitModelIndex(listOf(scalar(owner, "key")), false)))
            }, autoIndex = false
        ))
        s.withTx {
            s.schema.createVertexClass("Empty").createProperty("key", INTEGER)
            s.schema.createVertexClass("Populated").createProperty("key", INTEGER)
        }
        s.withTx { s.activeTransaction.newVertex("Populated").setProperty("key", 17) }
        val tail = s.withTx {
            val tx = s.activeTransaction
            s.buildStartupPhysicalIndexesInTransaction(plan, setOf(empty, populated), true, emptySet()).also {
                assertSame(tx, s.activeTransaction)
            }
        }
        assertEquals(setOf(populated), tail)
        s.verifyPhysicalIndexPhase(plan, setOf(empty))

        // Simulate catalog changes between the transactions to test the fresh preflight.
        s.schema.getClass("Populated").createIndex(populated, "UNIQUE", "key")
        val conflict = assertFailsWith<IllegalStateException> {
            s.buildPhysicalIndexPhase(plan, tail, requiredInstalled = setOf(empty))
        }
        assertTrue(conflict.message.orEmpty().contains("'$populated'") &&
            conflict.message.orEmpty().contains("INCOMPATIBLE"), conflict.message)
        s.withTx {
            val manager = s.sharedContext.indexManager
            assertEquals("UNIQUE", assertNotNull(manager.getIndex(s, populated)).type)
            assertEquals("NOTUNIQUE", assertNotNull(manager.getIndex(s, empty)).type)
        }
    }
}
