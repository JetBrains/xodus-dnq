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

import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdBooleanProp
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScalarIndexEvolutionDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun automaticIntentIndexesBuildFromPopulatedRowsAndRetireWithExplicitAutoIndexSwitch() = isolated {
        install(IntentRow)
        start(CREATE_ONLY, autoIndexSimpleProperties = false) { store ->
            store.transactional {
                IntentRow.new { marker = "first"; defaultText = "shared"; forcedNumber = 7; ignoredText = "ignored"; active = true }
                IntentRow.new { marker = "second"; defaultText = "shared"; forcedNumber = 8; ignoredText = "ignored"; active = false }
            }
        }
        assertIntentIndexes(false)
        start(MIGRATE_EXISTING, autoIndexSimpleProperties = true) { store ->
            assertEquals(setOf("first", "second"), store.transactional(readonly = true) {
                IntentRow.all().toList().map { it.marker }.toSet()
            })
        }
        assertIntentIndexes(true)
        start(OPEN_EXISTING, autoIndexSimpleProperties = true) { }
        assertIntentIndexes(true)
        start(MIGRATE_EXISTING, autoIndexSimpleProperties = false) { }
        assertIntentIndexes(false)
        start(OPEN_EXISTING, autoIndexSimpleProperties = false) { store ->
            assertEquals(setOf(true, false), store.transactional(readonly = true) {
                IntentRow.all().toList().map { it.active }.toSet()
            })
        }
    }

    @Test
    fun populatedScalarAndTwoFieldUniqueIndexesRejectDuplicatesAfterColdOpen() = isolated {
        install(UnindexedRow)
        seedRows()
        install(IndexedRow)
        start(MIGRATE_EXISTING, autoIndexSimpleProperties = false) { store ->
            assertEquals(setOf("alpha", "beta"), store.transactional(readonly = true) {
                IndexedRow.all().toList().map { it.code }.toSet()
            })
        }
        assertUniqueIndexes("alpha", "beta", "A", "B")
        start(OPEN_EXISTING, autoIndexSimpleProperties = false) { store ->
            val duplicateCode = assertFailsWith<ConstraintsValidationException> {
                store.transactional { IndexedRow.new { marker = "duplicate-code"; code = "alpha"; region = "other"; tag = "C" } }
            }
            assertTrue(duplicateCode.causes.any { it is UniqueIndexViolationException }, "$duplicateCode")
            val duplicatePair = assertFailsWith<ConstraintsValidationException> {
                store.transactional { IndexedRow.new { marker = "duplicate-pair"; code = "gamma"; region = "north"; tag = "A" } }
            }
            assertTrue(duplicatePair.causes.any { it is UniqueIndexViolationException }, "$duplicatePair")
            store.transactional { IndexedRow.new { marker = "gamma"; code = "gamma"; region = "south"; tag = "A" } }
        }
        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, PAIR_INDEX))
            assertEquals(setOf("gamma"), session.indexLabels(index.name, CompositeKey("south", "A")))
        }
    }

    @Test
    fun retiredScalarIndexesPermitDuplicatesUntilRepairScriptRestoresBothBackings() = isolated {
        install(IndexedRow)
        start(CREATE_ONLY, autoIndexSimpleProperties = false) { store ->
            store.transactional {
                IndexedRow.new { marker = "alpha"; code = "alpha"; region = "north"; tag = "A" }
                IndexedRow.new { marker = "beta"; code = "beta"; region = "north"; tag = "B" }
            }
        }
        assertUniqueIndexes("alpha", "beta", "A", "B")
        install(UnindexedRow)
        start(MIGRATE_EXISTING, autoIndexSimpleProperties = false) { store ->
            store.transactional {
                UnindexedRow.all().toList().single { it.marker == "beta" }.apply { code = "alpha"; tag = "A" }
            }
        }
        readDisk { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, CODE_INDEX))
            assertNull(session.sharedContext.indexManager.getIndex(session, PAIR_INDEX))
            assertEquals(listOf("alpha" to "A", "alpha" to "A"), session.activeTransaction.query("select from $ROW").use {
                it.toList().map { row -> row.getProperty<String>("code") to row.getProperty<String>("tag") }
            })
        }
        install(IndexedRow)
        val failure = rejectStart(MIGRATE_EXISTING, autoIndexSimpleProperties = false)
        assertTrue(generateSequence(failure) { it.cause }.any { it is UniqueIndexViolationException }, "$failure")
        readDisk { session ->
            assertEquals(listOf("alpha" to "A", "alpha" to "A"), session.activeTransaction.query("select from $ROW").use {
                it.toList().map { row -> row.getProperty<String>("code") to row.getProperty<String>("tag") }
            })
        }
        val repair = MigrationScript("repair-retired-scalar-index-duplicates") {
            query(ROW).single { it.getStringNotNull("marker") == "beta" }.apply {
                setString("code", "repaired")
                setString("tag", "repaired")
            }
        }
        start(MIGRATE_EXISTING, listOf(repair), autoIndexSimpleProperties = false) { store ->
            assertEquals(setOf("alpha" to "A", "repaired" to "repaired"), store.transactional(readonly = true) {
                IndexedRow.all().toList().map { it.code to it.tag }.toSet()
            })
        }
        assertUniqueIndexes("alpha", "repaired", "A", "repaired")
        start(OPEN_EXISTING, listOf(repair), autoIndexSimpleProperties = false) { }
        assertUniqueIndexes("alpha", "repaired", "A", "repaired")
    }

    private fun seedRows() = start(CREATE_ONLY, autoIndexSimpleProperties = false) { store ->
        store.transactional {
            UnindexedRow.new { marker = "alpha"; code = "alpha"; region = "north"; tag = "A" }
            UnindexedRow.new { marker = "beta"; code = "beta"; region = "north"; tag = "B" }
        }
    }

    private fun assertIntentIndexes(enabled: Boolean) = readDisk { session ->
        val manager = session.sharedContext.indexManager
        for ((field, key, expected) in listOf(
            Triple("defaultText", "shared", setOf("first", "second")),
            Triple("forcedNumber", 7, setOf("first")),
            Triple("active", true, setOf("first")),
        )) {
            val name = "IntentIndexRow_$field"
            if (enabled || field != "defaultText") {
                val index = assertNotNull(manager.getIndex(session, name))
                assertEquals("NOTUNIQUE", index.type)
                assertEquals(listOf(field), index.definition.properties)
                assertEquals(expected, session.indexLabels(name, key))
            } else assertNull(manager.getIndex(session, name))
        }
        assertNull(manager.getIndex(session, "IntentIndexRow_ignoredText"))
    }

    private fun assertUniqueIndexes(firstCode: String, secondCode: String, firstTag: String, secondTag: String) = readDisk { session ->
        for ((name, fields, entries) in listOf(
            Triple(CODE_INDEX, listOf("code"), listOf(firstCode to firstCode, secondCode to secondCode)),
            Triple(PAIR_INDEX, listOf("region", "tag"), listOf(
                CompositeKey("north", firstTag) to firstCode, CompositeKey("north", secondTag) to secondCode,
            )),
        )) {
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, name))
            assertEquals("UNIQUE", index.type)
            assertEquals(fields, index.definition.properties)
            for ((key, code) in entries) assertEquals(setOf(code), session.indexLabels(name, key))
        }
    }

    private fun com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.indexLabels(name: String, key: Any): Set<String> {
        val index = assertNotNull(sharedContext.indexManager.getIndex(this, name))
        return index.getRids(this, key).use { rids ->
            rids.map { activeTransaction.loadVertex(it).getProperty<String>(
                if (name.startsWith("IntentIndexRow_")) "marker" else "code"
            )!! }.toList().toSet()
        }
    }

    class IntentRow(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IntentRow>("IntentIndexRow")
        var marker by xdRequiredStringProp(indexed = false)
        var defaultText by xdRequiredStringProp()
        var forcedNumber by xdRequiredIntProp(indexed = true)
        var ignoredText by xdRequiredStringProp(indexed = false)
        var active by xdBooleanProp(indexed = true)
    }

    class UnindexedRow(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UnindexedRow>(ROW)
        var marker by xdRequiredStringProp(indexed = false)
        var code by xdRequiredStringProp(indexed = false)
        var region by xdRequiredStringProp(indexed = false)
        var tag by xdRequiredStringProp(indexed = false)
    }

    class IndexedRow(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedRow>(ROW) {
            override val compositeIndices = listOf(listOf(IndexedRow::region, IndexedRow::tag))
        }
        var marker by xdRequiredStringProp(indexed = false)
        var code by xdRequiredStringProp(unique = true, indexed = false)
        var region by xdRequiredStringProp(indexed = false)
        var tag by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val ROW = "ScalarIndexRecord"
        const val CODE_INDEX = "ScalarIndexRecord_code_unique"
        const val PAIR_INDEX = "ScalarIndexRecord_region_tag_unique"
    }
}
