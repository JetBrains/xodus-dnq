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

import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.util.bag
import kotlinx.dnq.xdLink0_N
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ImportedLinkComparisonDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun duplicateActualEndpointCannotStandInForMissingExpectedEndpoint() = isolated {
        install(Owner, Peer)
        val source = Rows()
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(source, request(), emptyList(), options) { boundary, target ->
                if (boundary == FreshImportBoundary.COPY_COMMITTED) {
                    // Simulate damage that a healthy pair index would reject before comparison.
                    target.inTransaction { session ->
                        session.sharedContext.indexManager.dropIndex(session, "${LABEL}_in_out_unique")
                    }
                    target.inTransaction { session ->
                        val tx = session.activeTransaction
                        val owner = tx.loadVertex(source.record(OWNER).rid) as VertexEntityImpl
                        val first = tx.loadVertex(source.record(FIRST).rid) as VertexEntityImpl
                        val second = source.record(SECOND).rid
                        val edgeToSecond = owner.bag("out_$LABEL")!!.iterator().asSequence()
                            .single { it.secondaryRid() == second }
                        tx.loadEdge(edgeToSecond.primaryRid()).delete()
                        owner.addEdge(first, LABEL)
                    }
                    target.readTransaction { session ->
                        val owner = session.activeTransaction.loadVertex(source.record(OWNER).rid) as VertexEntityImpl
                        val actual = owner.bag("out_$LABEL")!!.iterator().asSequence().map { it.secondaryRid() }.toList()
                        assertEquals(listOf(source.record(FIRST).rid, source.record(FIRST).rid), actual)
                    }
                }
            }
        }
        assertEquals("comparison", failure.phase)
        assertTrue(failure.cause?.message.orEmpty().contains("duplicate copied edge"), failure.toString())
    }

    @Test
    fun appliedUnknownLinkIsNeverAnObsoleteOmission() = isolated {
        install(Owner, Peer)
        val source = Rows(appliedUnknown = true)
        val preflight = preflightFreshImport(source, options.copy(preflight = true, skipObsoleteData = true))
        assertTrue(preflight.blockers.any { it.storedName == "mistyped" })
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(source, request(), emptyList(), options.copy(skipObsoleteData = true,
                validateDataAfterMigration = false))
        }
        assertEquals("links", failure.phase)
        assertTrue(failure.cause?.message.orEmpty().contains("mistyped"), failure.toString())
    }

    @Test
    fun comparisonRefusesNewlyAppliedUnknownLinkEvenWhenSkippingObsoleteData() = isolated {
        install(Owner, Peer)
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(Rows(lateAppliedUnknown = true), request(), emptyList(),
                options.copy(skipObsoleteData = true))
        }
        assertEquals("comparison", failure.phase)
        assertTrue(failure.cause?.message.orEmpty().contains("mistyped"), failure.toString())
    }

    @Test
    fun appliedKnownLinkStillRefusesWrongEndpointWithObsoleteSkipping() = isolated {
        install(Owner, Peer)
        val failure = assertFailsWith<FreshImportFailed> {
            importFreshDisk(Rows(wrongEndpoint = true), request(), emptyList(),
                options.copy(skipObsoleteData = true, validateDataAfterMigration = false))
        }
        assertEquals("links", failure.phase)
        assertTrue(failure.cause?.message.orEmpty().contains("Invalid target"), failure.toString())
    }

    private fun request() = FreshDiskTarget(folder.root.toPath(), "schema-evolution", "admin", "password",
        DiskStartupAssurances(true, true, true))

    private class Rows(
        private val appliedUnknown: Boolean = false,
        private val wrongEndpoint: Boolean = false,
        private val lateAppliedUnknown: Boolean = false,
    ) : FreshImportSource {
        private val records = mutableMapOf<ImportId, ImportReference>()
        private var linkVisits = 0
        override val identity = SourceIdentityMetadata(mapOf("LinkOwner" to 0, "LinkPeer" to 1), 2,
            mapOf("LinkOwner" to 0L, "LinkPeer" to 1L), emptyMap())

        fun record(id: ImportId) = records.getValue(id) as ImportRecord

        override fun visitRows(types: Set<String>, batchSize: Int, pass: ImportRowPass, visit: (List<ImportRow>) -> Unit) {
            visit(listOf(ImportRow(OWNER, emptyMap(), emptyMap(), setOf("peers", "mistyped").takeIf { appliedUnknown }
                ?: setOf("peers"), appliedLinks = if (appliedUnknown) setOf("mistyped") else emptySet())))
            visit(listOf(ImportRow(FIRST, emptyMap(), emptyMap())))
            visit(listOf(ImportRow(SECOND, emptyMap(), emptyMap())))
        }

        override fun recordCommitted(rows: List<ImportRow>, references: List<ImportReference>) {
            for (reference in references) records[reference.id] = reference
        }

        override fun reference(id: ImportId): ImportReference = records.getValue(id)

        override fun visitLinks(types: Set<String>, visit: (ImportLinkRow) -> Unit) {
            linkVisits++
            val hints = ImportRoleHints(null, null)
            val unknown = appliedUnknown || lateAppliedUnknown && linkVisits > 1
            visit(ImportLinkRow(reference(OWNER), listOf(ImportLinks("peers",
                if (wrongEndpoint) listOf(reference(OWNER)) else listOf(reference(FIRST), reference(SECOND)),
                applied = wrongEndpoint)) + if (unknown) listOf(ImportLinks("mistyped", emptyList(), applied = true))
                else emptyList(), hints))
            visit(ImportLinkRow(reference(FIRST), emptyList(), hints))
            visit(ImportLinkRow(reference(SECOND), emptyList(), hints))
        }
    }

    class Owner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Owner>("LinkOwner")
        val peers by xdLink0_N(Peer)
    }

    class Peer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Peer>("LinkPeer")
    }

    private companion object {
        val OWNER = ImportId("LinkOwner", 0, 0)
        val FIRST = ImportId("LinkPeer", 1, 0)
        val SECOND = ImportId("LinkPeer", 1, 1)
        const val LABEL = "LinkOwner__peers_link"
        val options = FreshImportOptions(entitiesPerTransaction = 2, autoIndexSimpleProperties = false,
            validateDataAfterMigration = true)
    }
}
