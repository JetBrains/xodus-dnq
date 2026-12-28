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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.NullPropertyException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScalarRequirementEvolutionTest : SchemaEvolutionTestBase() {
    @Test
    fun freshRequiredIntermediateUsesTheModelNotTheSkippedProducer() = isolated {
        val catalog = PromotionCatalog()
        install(RecordV3)
        start(CREATE_ONLY, catalog.scripts) { store ->
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional { RecordV3.new { name = "missing code" } }
            }
            assertTrue(failure.causes.filterIsInstance<NullPropertyException>().any { it.propertyName == "code" }, "$failure")
            store.transactional { RecordV3.new { name = "Dana"; code = "final" } }
        }
        start(OPEN_EXISTING, catalog.scripts) { store ->
            assertEquals("final", store.transactional { RecordV3.all().toList().single().code })
        }
        assertPromotionState(catalog, true, emptyList(), "final", null)
        assertTrue(catalog.ran.isEmpty())
    }

    @Test
    fun promotesTheTypedIntermediateOnADirectUpgrade() = isolated { promote(stepped = false) }

    @Test
    fun promotesTheSameTypedIntermediateOnASteppedUpgrade() = isolated { promote(stepped = true) }

    private fun promote(stepped: Boolean) {
        val catalog = PromotionCatalog()
        install(RecordV1)
        val id = start(CREATE_ONLY) { store -> store.transactional { RecordV1.new { name = "Dana" }.xdId } }
        if (stepped) {
            install(RecordV2)
            start(OPEN_EXISTING, listOf(catalog.producer)) { store ->
                assertEquals("DANA", store.transactional { RecordV2.all().toList().single().code })
            }
            assertPromotionState(catalog, false, listOf("consume"), "DANA", null)
        }
        install(RecordV3)
        if (!stepped) {
            catalog.useOrdinaryWrite = true
            assertContains(rejectStart(OPEN_EXISTING, catalog.scripts).message.orEmpty(), "Use declared intermediate scalar access")
            assertPromotionState(catalog, false, listOf("produce", "consume"), null, null)
            catalog.useOrdinaryWrite = false
        }
        repeat(2) {
            start(OPEN_EXISTING, catalog.scripts) { store ->
                store.transactional {
                    val entry = RecordV3.all().toList().single()
                    assertEquals(id, entry.xdId)
                    assertEquals("DANA" to "used:DANA", entry.code to entry.summary)
                }
            }
        }
        assertPromotionState(catalog, true, emptyList(), "DANA", "used:DANA")
        assertEquals(if (stepped) listOf("produce", "consume") else listOf("produce", "produce", "consume"), catalog.ran)
    }

    @Test
    fun promotionDoesNotSynthesizeACompletedProducersMissingInput() = isolated {
        val catalog = PromotionCatalog()
        install(RecordV1)
        start(CREATE_ONLY, listOf(catalog.producer)) { store ->
            store.transactional { RecordV1.new { name = "Dana" } }
        }
        install(RecordV3)
        assertContains(rejectStart(OPEN_EXISTING, catalog.scripts).message.orEmpty(), "Missing required historical scalar")
        readDisk { session ->
            assertNull(session.schema.getClass(RECORD).getProperty("code"))
            assertEquals(listOf("consume"), ScalarMigrationScripts(catalog.scripts).pendingIds(session))
        }
        assertTrue(catalog.ran.isEmpty())
    }

    @Test
    fun rejectsAnIncompatibleTypedIntermediateBeforeCreatingAStore() = isolated {
        install(RecordV3)
        val wrongType = MigrationIntermediateScalar(RECORD, "code", Int::class)
        val scripts = listOf(MigrationScript("wrong type", produces = wrongType) { error("Not reached") })
        assertContains(rejectStart(CREATE_ONLY, scripts).message.orEmpty(), "Historical scalar collision")
        assertTrue(folder.root.list().orEmpty().isEmpty())
    }

    private fun assertPromotionState(
        catalog: PromotionCatalog, required: Boolean, pending: List<String>, code: String?, summary: String?,
    ) = readDisk { session ->
        val record = session.schema.getClass(RECORD)
        if (code == null) {
            assertNull(record.getProperty("code"))
            assertNull(record.getProperty("summary"))
        } else {
            val property = assertNotNull(record.getProperty("code"))
            assertEquals(STRING, property.type)
            assertEquals(required to required, property.isMandatory to property.isNotNull)
        }
        assertEquals(pending, ScalarMigrationScripts(catalog.scripts).pendingIds(session))
        session.activeTransaction.query("select from $RECORD").use { rows ->
            val row = rows.toList().single()
            assertEquals(code to summary, row.getProperty<String>("code") to row.getProperty<String>("summary"))
        }
    }

    private class PromotionCatalog {
        var useOrdinaryWrite = false
        val ran = mutableListOf<String>()
        private val code = MigrationIntermediateScalar(RECORD, "code", String::class)
        val producer = MigrationScript("produce", produces = code) {
            ran += "produce"
            val row = rows(RECORD).single()
            val value = row.requireText("name").uppercase()
            if (useOrdinaryWrite) row.writeText("code", value) else row.writeIntermediate(code, value)
        }
        val scripts = listOf(producer, MigrationScript("consume", consumes = code) {
            ran += "consume"
            val row = rows(RECORD).single()
            row.writeText("summary", "used:${row.requireIntermediate(code)}")
        })
    }

    @Test
    fun aRequiredChildAliasDoesNotRequireTheFieldOnItsParentOrSibling() = isolated {
        install(AliasRoot, RequiredAlias, AliasSibling)
        start(CREATE_ONLY) { store ->
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional { RequiredAlias.new { name = "missing" } }
            }
            assertTrue(failure.causes.filterIsInstance<NullPropertyException>().any { it.propertyName == "shared" }, "$failure")
            store.transactional {
                AliasRoot.new { name = "parent" }
                AliasSibling.new { name = "sibling" }
                RequiredAlias.new { name = "child"; childValue = "present" }
            }
        }
        assertAliasFlags()
        start(OPEN_EXISTING) { store ->
            assertEquals(aliasValues("present"), store.transactional { aliasRows() })
        }
    }

    @Test
    fun migrationRejectsAnInvalidChildAliasWriteButAllowsTheSameWriteOnOtherClasses() = isolated {
        install(AliasRoot, OptionalAlias, AliasSibling)
        start(CREATE_ONLY) { store ->
            store.transactional {
                AliasRoot.new { name = "parent"; shared = "old parent" }
                AliasSibling.new { name = "sibling"; shared = "old sibling" }
                OptionalAlias.new { name = "child"; shared = "old child" }
            }
        }
        install(AliasRoot, RequiredAlias, AliasSibling)
        var invalid = true
        var runs = 0
        val scripts = listOf(MigrationScript("set alias") {
            runs++
            rows(ALIAS_ROOT, includeDescendants = false).single().writeText("shared", null)
            rows(ALIAS_SIBLING).single().writeText("shared", null)
            rows(ALIAS_CHILD).single().writeText("shared", if (invalid) null else "present")
        })
        assertContains(rejectStart(OPEN_EXISTING, scripts).message.orEmpty(), "Required scalar $ALIAS_CHILD.shared missing or empty")
        readDisk { session ->
            assertEquals(listOf("set alias"), ScalarMigrationScripts(scripts).pendingIds(session))
            session.activeTransaction.query("select from $ALIAS_ROOT").use { rows ->
                assertEquals(mapOf<String, String?>("parent" to "old parent", "sibling" to "old sibling", "child" to "old child"),
                    rows.toList().associate { checkNotNull(it.getProperty<String>("name")) to it.getProperty<String>("shared") })
            }
        }
        assertAliasFlags()
        invalid = false
        repeat(2) {
            start(OPEN_EXISTING, scripts) { store ->
                store.transactional {
                    assertEquals(aliasValues("present"), aliasRows())
                    assertEquals("present", RequiredAlias.all().toList().single().childValue)
                }
            }
        }
        assertEquals(2, runs)
        assertAliasFlags()
    }

    @Test
    fun rejectsAmbiguousAndIncompatibleAliasesBeforeCreatingAStore() = isolated {
        for ((type, reason) in listOf(AmbiguousAlias to "COMPETING_DECLARATIONS", IncompatibleAlias to "INCOMPATIBLE_STORAGE")) {
            install(AliasRoot, type, AliasSibling)
            assertContains(rejectStart(CREATE_ONLY).message.orEmpty(), reason)
            assertTrue(folder.root.list().orEmpty().isEmpty())
        }
    }

    private fun assertAliasFlags() = readDisk { session ->
        for (type in listOf(ALIAS_ROOT, ALIAS_CHILD, ALIAS_SIBLING)) {
            val property = assertNotNull(session.schema.getClass(type).getProperty("shared"))
            assertEquals(ALIAS_ROOT, property.ownerClass.name)
            assertFalse(property.isMandatory || property.isNotNull)
        }
    }

    private fun aliasRows() = AliasRoot.all().toList().associate { it.name to it.shared }
    private fun aliasValues(child: String) = mapOf<String, String?>("parent" to null, "sibling" to null, "child" to child)

    class RecordV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RecordV1>(RECORD)
        var name by xdRequiredStringProp()
    }

    class RecordV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RecordV2>(RECORD)
        var name by xdRequiredStringProp()
        var code by xdStringProp()
    }

    class RecordV3(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RecordV3>(RECORD)
        var name by xdRequiredStringProp()
        var code by xdRequiredStringProp()
        var summary by xdStringProp()
    }

    open class AliasRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<AliasRoot>(ALIAS_ROOT)
        var name by xdRequiredStringProp()
        var shared by xdStringProp()
    }

    class OptionalAlias(entity: Entity) : AliasRoot(entity) {
        companion object : XdNaturalEntityType<OptionalAlias>(ALIAS_CHILD)
    }

    class RequiredAlias(entity: Entity) : AliasRoot(entity) {
        companion object : XdNaturalEntityType<RequiredAlias>(ALIAS_CHILD)
        var childValue by xdRequiredStringProp(dbName = "shared")
    }

    class AliasSibling(entity: Entity) : AliasRoot(entity) {
        companion object : XdNaturalEntityType<AliasSibling>(ALIAS_SIBLING)
    }

    class AmbiguousAlias(entity: Entity) : AliasRoot(entity) {
        companion object : XdNaturalEntityType<AmbiguousAlias>(ALIAS_CHILD)
        var first by xdRequiredStringProp(dbName = "shared")
        var second by xdRequiredStringProp(dbName = "shared")
    }

    class IncompatibleAlias(entity: Entity) : AliasRoot(entity) {
        companion object : XdNaturalEntityType<IncompatibleAlias>(ALIAS_CHILD)
        var childValue by xdRequiredIntProp(dbName = "shared")
    }

    private companion object {
        const val RECORD = "PromotionRecord"
        const val ALIAS_ROOT = "AliasRoot"
        const val ALIAS_CHILD = "AliasChild"
        const val ALIAS_SIBLING = "AliasSibling"
    }
}
