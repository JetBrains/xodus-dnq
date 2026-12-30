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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FreshDiskImportGateTest : SchemaEvolutionTestBase() {
    @Test
    fun refusesMissingGeneratedDeclarationBeforeFirstSourceRow() = bindingRefuses("Missing") {
        schema.getClass("GateRoot").dropProperty(blobSizeProperty("binary"))
    }

    @Test
    fun refusesInheritedShadowBeforeFirstSourceRow() = bindingRefuses("roster") {
        schema.getClass("GateLeaf").createProperty("title", PropertyType.STRING)
    }

    @Test
    fun refusesWrongBagReferentBeforeFirstSourceRow() = bindingRefuses("Incompatible field") {
        val owner = schema.getClass("GateLeaf")
        owner.dropProperty(FIRST_BAG)
        owner.createProperty(FIRST_BAG, PropertyType.LINKBAG, schema.getClass(SECOND_EDGE)).setMin("0").setMax("1")
    }

    @Test
    fun restoresBothRequiredGroupsOnlyAfterTheTypedLayoutCommits() = isolated {
        install(Root, Leaf, Target)
        val source = Rows()
        val report = importFreshDisk(source, request(), emptyList(), options) { boundary, target ->
            if (boundary == FreshImportBoundary.SCHEMA_COMMITTED) target.readTransaction { session ->
                assertFalse(source.visited)
                for ((name, bagName) in listOf("GateLeaf" to FIRST_BAG, "GateTarget" to SECOND_BAG)) {
                    val bag = assertNotNull(session.schema.getClass(name).getProperty(bagName))
                    assertEquals("0", bag.min)
                    assertEquals("1", bag.max)
                    assertFalse(bag.isMandatory || bag.isNotNull)
                    assertEquals(0L, session.countClass(name, false))
                }
                assertNull(session.schema.getClass(ScalarMigrationScripts.HISTORY_CLASS))
                val leaf = session.schema.getClass("GateLeaf")
                assertEquals("GateRoot", leaf.getProperty(blobSizeProperty("binary")).ownerClass.name)
                assertNotNull(leaf.getProperty("title").id)
            }
        }
        assertEquals(2L, report.rows)
        assertEquals(2L, report.edges)
        readDisk { session ->
            for ((type, name) in listOf("GateLeaf" to FIRST_BAG, "GateTarget" to SECOND_BAG)) {
                val bag = session.schema.getClass(type).getProperty(name)
                assertEquals("1", bag.min)
                assertEquals("1", bag.max)
                assertTrue(bag.isMandatory && bag.isNotNull)
            }
            assertNotNull(session.schema.getClass(ScalarMigrationScripts.HISTORY_CLASS))
        }
        start(DiskStartupMode.OPEN_EXISTING) { }
    }

    @Test
    fun uncertainBaselineBeforeCommitCannotOpenOrResume() = isolated {
        install(Root, Leaf, Target)
        val baseline = MigrationScript("import-baseline") { error("Baseline script ran") }
        val failure = failAt(FreshImportBoundary.BASELINE_PREPARED, listOf(baseline))
        assertFalse(failure.baselineCommitted)
        readDisk { session -> assertNull(session.schema.getClass(ScalarMigrationScripts.HISTORY_CLASS)) }
        rejectStart(DiskStartupMode.OPEN_EXISTING, listOf(baseline))
        val retry = assertFailsWith<FreshImportFailed> { importFreshDisk(Rows(), request(), listOf(baseline), options) }
        assertEquals("create", retry.phase)
    }

    @Test
    fun uncertainBaselineAfterCommitReopensWithSameCatalogThenOnlyRunsNewId() = isolated {
        install(Root, Leaf, Target)
        val baseline = MigrationScript("import-baseline") { error("Baseline script ran") }
        assertTrue(failAt(FreshImportBoundary.BASELINE_COMMITTED, listOf(baseline)).baselineCommitted)
        start(DiskStartupMode.OPEN_EXISTING, listOf(baseline)) { }
        var calls = 0
        val later = MigrationScript("later") { calls++; query("GateLeaf").single().setString("title", "upgraded") }
        repeat(2) { start(DiskStartupMode.OPEN_EXISTING, listOf(baseline, later)) { } }
        assertEquals(1, calls)
    }

    @Test
    fun blobOnlyVerificationRejectsDifferentBytesAtTheSameLengthAndClosesSource() = isolated {
        install(Root, Leaf, Target)
        val closed = mutableListOf<ImportRowPass>()
        val rows = Rows { pass ->
            ImportPayload(3) {
                val data = if (pass == ImportRowPass.COPY) byteArrayOf(1, 2, 3) else byteArrayOf(1, 9, 3)
                object : java.io.ByteArrayInputStream(data) {
                    override fun close() { closed += pass; super.close() }
                }
            }
        }
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(rows, request(), emptyList(), options.copy(validateDataAfterMigration = false, validateBlobs = true))
        }
        assertEquals(listOf(ImportRowPass.COPY, ImportRowPass.VERIFY_BLOBS), closed)
        assertEquals(ImportCheckStatus.SKIPPED, failure.comparison)
        assertEquals(ImportCheckStatus.FAILED, failure.blobComparison)
        assertEquals(1L, failure.copiedBlobs)
        assertEquals(0L, failure.verifiedBlobs)
        assertFalse(failure.baselineCommitted)
        readDisk { assertNull(it.schema.getClass(ScalarMigrationScripts.HISTORY_CLASS)) }
    }

    @Test
    fun aRecoveredSourceStreamStillRequiresTheCommittedTargetPayload() = isolated {
        install(Root, Leaf, Target)
        val rows = Rows { pass ->
            ImportPayload(0) { if (pass == ImportRowPass.COPY) null else byteArrayOf().inputStream() }
        }
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(rows, request(), emptyList(), options.copy(allowSourceBlobOpenFailure = true))
        }
        assertEquals(1L, failure.skippedSourceBlobs)
        assertEquals(0L, failure.skippedVerificationBlobs)
        assertEquals(ImportCheckStatus.FAILED, failure.blobComparison)
        assertTrue("Missing payload" in failure.cause?.message.orEmpty(), "$failure")
        readDisk { assertNull(it.schema.getClass(ScalarMigrationScripts.HISTORY_CLASS)) }
    }

    @Test
    fun nonBlobCheckDoesNotReopenPayloadAndOptInCannotHideAShortRead() = isolated {
        install(Root, Leaf, Target)
        val opens = mutableListOf<ImportRowPass>()
        val source = Rows { pass -> ImportPayload(1) { opens += pass; byteArrayOf(42).inputStream() } }
        val selected = options.copy(preflight = true, validateBlobs = false, allowSourceBlobOpenFailure = true)
        val report = importFreshDisk(source, request(), emptyList(), selected)
        assertEquals(listOf(ImportRowPass.COPY), opens)
        assertEquals(ImportCheckStatus.PASSED, report.comparison)
        assertEquals(ImportCheckStatus.SKIPPED, report.blobComparison)
        val short = Rows { ImportPayload(2) { byteArrayOf(42).inputStream() } }
        val failure = assertFailsWith<FreshImportFailed> {
            val other = FreshDiskTarget(folder.root.toPath(), "short", "admin", "password", request().assurances)
            importFreshDisk(short, other, emptyList(), selected.copy(validateDataAfterMigration = false))
        }
        assertEquals("vertices", failure.phase)
        assertEquals(0L, failure.rowsCommitted)
        assertEquals(0L, failure.copiedBlobs)
        assertTrue("Payload length mismatch" in failure.cause?.message.orEmpty())
    }

    @Test
    fun blobComparisonChecksCompanionsEvenWhenBytesMatch() = isolated {
        install(Root, Leaf, Target)
        val rows = Rows { ImportPayload(1) { byteArrayOf(7).inputStream() } }
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(rows, request(), emptyList(), options) { boundary, target ->
                if (boundary == FreshImportBoundary.COPY_COMMITTED) target.inTransaction { db ->
                    db.activeTransaction.query("select from GateLeaf").use {
                        it.vertexStream().findFirst().orElseThrow().setProperty(blobSizeProperty("binary"), 2L)
                    }
                }
            }
        }
        assertEquals(ImportCheckStatus.FAILED, failure.blobComparison)
        assertTrue("Payload mismatch" in failure.cause?.message.orEmpty())
        assertFalse(failure.baselineCommitted)
    }

    private fun bindingRefuses(message: String, alter: DatabaseSessionEmbedded.() -> Unit) = isolated {
        install(Root, Leaf, Target)
        val source = Rows()
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(source, request(), emptyList(), options) { boundary, target ->
                if (boundary == FreshImportBoundary.SCHEMA_COMMITTED) target.withSession { it.alter() }
            }
        }
        assertEquals("binding", failure.phase)
        assertTrue(failure.cause?.message.orEmpty().contains(message, ignoreCase = true), failure.toString())
        assertFalse(source.visited)
        readDisk { session ->
            assertEquals(0L, session.countClass("GateLeaf", false))
            assertNull(session.schema.getClass(ScalarMigrationScripts.HISTORY_CLASS))
        }
    }

    private fun failAt(stop: FreshImportBoundary, scripts: List<Migration>) = assertFailsWith<FreshImportFailed> {
        importFreshDisk(Rows(), request(), scripts, options) { boundary, _ ->
            if (boundary == stop) error("Interrupted at $stop")
        }
    }

    private fun request() = FreshDiskTarget(folder.root.toPath(), "schema-evolution", "admin", "password",
        DiskStartupAssurances(true, true, true))

    private class Rows(private val binary: (ImportRowPass) -> ImportPayload? = { null }) : FreshImportSource {
        private val leaf = ImportId("GateLeaf", 0, 0)
        private val target = ImportId("GateTarget", 3, 0)
        private val references = mutableMapOf<ImportId, ImportReference>()
        var visited = false
            private set
        override val identity = SourceIdentityMetadata(mapOf(leaf.type to leaf.typeId, target.type to target.typeId),
            4, mapOf(leaf.type to 0L, target.type to 0L), emptyMap())

        override fun visitRows(types: Set<String>, batchSize: Int, pass: ImportRowPass, visit: (List<ImportRow>) -> Unit) {
            visited = true
            val payloads = binary(pass)?.let { mapOf("binary" to it) }.orEmpty()
            visit(listOf(ImportRow(leaf, mapOf("title" to "first"), payloads, setOf("first"))))
            visit(listOf(ImportRow(target, emptyMap(), emptyMap(), setOf("second"))))
        }

        override fun recordCommitted(rows: List<ImportRow>, references: List<ImportReference>) {
            for (reference in references) this.references[reference.id] = reference
        }

        override fun reference(id: ImportId): ImportReference = references.getValue(id)

        override fun visitLinks(types: Set<String>, visit: (ImportLinkRow) -> Unit) {
            val hints = ImportRoleHints(null, null)
            visit(ImportLinkRow(reference(leaf), listOf(ImportLinks("first", listOf(reference(target)))), hints))
            visit(ImportLinkRow(reference(target), listOf(ImportLinks("second", listOf(reference(leaf)))), hints))
        }
    }

    open class Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Root>("GateRoot")
        var title by xdStringProp(indexed = false)
        var binary by xdBlobProp()
    }

    class Leaf(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<Leaf>("GateLeaf")
        var first: Target by xdLink1(Target)
    }

    class Target(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Target>("GateTarget")
        var second: Leaf by xdLink1(Leaf)
    }

    private companion object {
        val options = FreshImportOptions(entitiesPerTransaction = 1, autoIndexSimpleProperties = false)
        const val FIRST_BAG = "out_GateLeaf__first_link"
        const val SECOND_EDGE = "GateTarget__second_link"
        const val SECOND_BAG = "out_$SECOND_EDGE"
    }
}
