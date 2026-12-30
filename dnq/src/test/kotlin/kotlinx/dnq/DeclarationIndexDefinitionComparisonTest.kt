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
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package kotlinx.dnq

import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.DeclarationPropertyId
import jetbrains.exodus.query.metadata.IndexFieldDeclaration
import jetbrains.exodus.query.metadata.ModelIndexCoverage
import jetbrains.exodus.query.metadata.ModelIndexDefinition
import jetbrains.exodus.query.metadata.ModelIndexField
import jetbrains.exodus.query.metadata.ModelIndexOrigin.EXPLICIT
import jetbrains.exodus.query.metadata.ModelIndexPlan
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.INCOMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.UNVERIFIABLE
import kotlinx.dnq.util.DeclarationIndexPlan
import kotlinx.dnq.util.ExpectedNativeLinkField
import kotlinx.dnq.util.IndexFieldAddress
import kotlinx.dnq.util.LinkSlotId
import kotlinx.dnq.util.NativeLinkBindingEvidence
import kotlinx.dnq.util.NativeLinkBindingReader
import kotlinx.dnq.util.NativeLinkIndexAdapter
import kotlinx.dnq.util.NativeLinkIndexResult
import kotlinx.dnq.util.VerifiedNativeLinkBinding
import kotlinx.dnq.util.compareDeclarationIndexDefinitions
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertSame

class DeclarationIndexDefinitionComparisonTest {
    @Rule @JvmField
    val temporaryFolder = TemporaryFolder(File(System.getProperty("exodus.tests.buildDirectory")))

    private val code = scalar("code")
    private val rank = scalar("rank")
    private val local = ModelIndexField(IndexFieldDeclaration("local", false), null, LINK, null, null, null)
    private val mixed = ModelIndexDefinition("Sub", listOf(code, local), unique = true)
    private val scalar = ModelIndexDefinition("Sub", listOf(rank), unique = false)
    private val later = ModelIndexDefinition("Sibling", listOf(local.copy(field = IndexFieldDeclaration("other", false)), code), unique = false)
    private val mixedField = IndexFieldAddress("Sub", 0, 1)
    private val sharedField = IndexFieldAddress("Leaf", 2, 1)
    private val laterField = IndexFieldAddress("Sibling", 4, 0)
    private val slot = LinkSlotId("S", "back")
    private val laterSlot = LinkSlotId("Sibling", "other")

    private val plan = DeclarationIndexPlan(ModelIndexPlan(listOf(mixed, scalar, later), listOf(
        ModelIndexCoverage(EXPLICIT, mixed, mixed, declaredIndexPosition = 0),
        ModelIndexCoverage(EXPLICIT, mixed.copy(owner = "Leaf"), mixed, declaredIndexPosition = 2),
        ModelIndexCoverage(EXPLICIT, scalar, scalar, declaredIndexPosition = 1),
        ModelIndexCoverage(EXPLICIT, later, later, declaredIndexPosition = 4)
    )), mapOf(mixedField to slot, sharedField to slot, laterField to laterSlot,
        IndexFieldAddress("Sub", 0, 0) to LinkSlotId("S", "scalarDecoy")), emptyMap())

    private val expectedField = ExpectedNativeLinkField("S", "out_S__local_link", "S__local_link", "Z")
    private val expected = NativeLinkIndexAdapter {
        val other = ExpectedNativeLinkField("Sibling", "out_Sibling__other_link", "Sibling__other_link", "Z")
        NativeLinkIndexResult.Complete(mapOf(laterField to other, sharedField to expectedField, mixedField to expectedField))
    }

    // Controlled proof input, not a relationship writer or a production verifier.
    private val installed = VerifiedNativeLinkBinding(
        LinkSlotId("S", "back"), setOf("Sub", "Leaf"), "S", "out_S__local_link", "S__local_link", "Z"
    )
    private val laterInstalled = VerifiedNativeLinkBinding(
        LinkSlotId("Sibling", "other"), setOf("Sibling"), "Sibling", "out_Sibling__other_link", "Sibling__other_link", "Z"
    )
    private val bindings = mapOf(sharedField to installed, mixedField to installed, laterField to laterInstalled)

    // The fixture can supply evidence only for the slots and class scopes it independently describes.
    private fun reader(reply: NativeLinkBindingEvidence = NativeLinkBindingEvidence.Complete(bindings)) =
        NativeLinkBindingReader { _, requests ->
            val mismatch = (bindings.keys + requests.keys).firstOrNull { address ->
                val request = requests[address]
                val known = bindings[address]
                request == null || known == null ||
                    request.slot != known.slot || request.sourceClasses != known.checkedSourceClasses
            }
            if (mismatch == null) reply else NativeLinkBindingEvidence.Rejected(
                mismatch, null, NativeLinkBindingEvidence.Rejected.Kind.UNVERIFIABLE, "Fixture scope or slot differs"
            )
        }

    @Test
    fun comparesFullOrderedPlanWithDistinctNativeSlotsAndScopes() = withCatalog(installLater = true) {
        val tx = activeTransaction
        val before = schema.indexes.toSet()
        val checks = compareDeclarationIndexDefinitions(plan, expected, reader(), emptySet())

        assertEquals(listOf("Sub_code_out_S__local_link_unique", "Sub_rank", "Sibling_code_out_Sibling__other_link"),
            checks.map { it.name })
        assertEquals(listOf(COMPATIBLE, COMPATIBLE, COMPATIBLE), checks.map { it.check.status }, checks.toString())
        for (i in plan.model.required.indices) assertSame(plan.model.required[i], checks[i].backing)
        assertEquals(before, schema.indexes)
        assertSame(tx, activeTransaction)
    }

    @Test
    fun rejectsIncompleteOrConflictingEvidenceWithoutDroppingAnyBacking() = withCatalog {
        val before = schema.indexes.toSet()
        val excess = IndexFieldAddress("Sub", 5, 0)
        val incomplete = listOf(
            bindings - laterField to laterField,
            bindings + (excess to installed) to excess,
            bindings + (sharedField to installed.copy(checkedSourceClasses = setOf("Sub"))) to sharedField,
            bindings + (sharedField to installed.copy(checkedSourceClasses = setOf("Sub", "Leaf", "Sibling"))) to sharedField,
            bindings + (sharedField to installed.copy(slot = LinkSlotId("S", "different"))) to sharedField
        )
        for ((reply, location) in incomplete) {
            val checks = compareDeclarationIndexDefinitions(plan, expected,
                reader(NativeLinkBindingEvidence.Complete(reply)), emptySet())
            assertEquals(plan.model.required, checks.map { it.backing })
            assertEquals(listOf(UNVERIFIABLE, COMPATIBLE, UNVERIFIABLE), checks.map { it.check.status }, checks.toString())
            assertContains(checks.last().check.detail.orEmpty(), location.toString())
        }

        val wrongTarget = compareDeclarationIndexDefinitions(plan, expected,
            reader(NativeLinkBindingEvidence.Complete(bindings + (sharedField to installed.copy(targetVertexClass = "Other")))),
            emptySet())
        assertEquals(listOf(INCOMPATIBLE, COMPATIBLE, CONFIRMED_MISSING), wrongTarget.map { it.check.status }, wrongTarget.toString())
        assertContains(wrongTarget.first().check.detail.orEmpty(), sharedField.toString())

        val rejected = compareDeclarationIndexDefinitions(plan, expected, reader(
            NativeLinkBindingEvidence.Rejected(laterField, "Sibling", NativeLinkBindingEvidence.Rejected.Kind.CONFLICT,
                "Writer field differs from installed field")
        ), emptySet())
        assertEquals(listOf(UNVERIFIABLE, COMPATIBLE, INCOMPATIBLE), rejected.map { it.check.status }, rejected.toString())
        assertContains(rejected.last().check.detail.orEmpty(), "$laterField for Sibling")

        val reserved = compareDeclarationIndexDefinitions(plan, expected, reader(), setOf("Sub_code_out_S__local_link_unique"))
        assertEquals(listOf(INCOMPATIBLE, COMPATIBLE, CONFIRMED_MISSING), reserved.map { it.check.status }, reserved.toString())
        assertContains(reserved.first().check.detail.orEmpty(), "separately managed")

        val edgeIndex = ModelIndexDefinition("S__local_link", listOf(local), unique = false)
        val edgeAddress = IndexFieldAddress("S__local_link", 0, 0)
        val invalidOwner = DeclarationIndexPlan(ModelIndexPlan(listOf(edgeIndex), listOf(
            ModelIndexCoverage(EXPLICIT, edgeIndex, edgeIndex, declaredIndexPosition = 0)
        )), mapOf(edgeAddress to slot), emptyMap())
        val incompatibleOwner = compareDeclarationIndexDefinitions(invalidOwner, NativeLinkIndexAdapter {
            NativeLinkIndexResult.Complete(mapOf(edgeAddress to expectedField))
        }, reader(), emptySet()).single()
        assertEquals(INCOMPATIBLE, incompatibleOwner.check.status, incompatibleOwner.check.detail)

        val collisionBackings = listOf(scalar, scalar.copy(), ModelIndexDefinition("Sub", listOf(code), unique = false))
        val collision = DeclarationIndexPlan(ModelIndexPlan(collisionBackings, collisionBackings.mapIndexed { i, backing ->
            ModelIndexCoverage(EXPLICIT, backing, backing, declaredIndexPosition = i)
        }), emptyMap(), emptyMap())
        val collisionChecks = compareDeclarationIndexDefinitions(collision, expected, reader(), emptySet())
        assertEquals(listOf("Sub_rank", "Sub_rank", "Sub_code"), collisionChecks.map { it.name })
        assertEquals(listOf(INCOMPATIBLE, INCOMPATIBLE, CONFIRMED_MISSING), collisionChecks.map { it.check.status })
        assertEquals(before, schema.indexes)
    }

    private fun withCatalog(installLater: Boolean = false, action: DatabaseSessionEmbedded.() -> Unit) {
        val factory = YouTrackDBInternal.embedded(temporaryFolder.root.absolutePath, YouTrackDBConfig.defaultConfig(), false)
        factory.newYouTrackDb().use { db ->
            db.create("native_bindings", DatabaseType.DISK, "admin", "password", "admin")
            db.open("native_bindings", "admin", "password").use { session ->
                session.withTx {
                    val schema = session.schema
                    val declaring = schema.createVertexClass("S")
                    val owner = schema.createClass("Sub", declaring)
                    schema.createClass("Leaf", owner)
                    val sibling = schema.createClass("Sibling", declaring)
                    val target = schema.createVertexClass("Z")
                    val edge = schema.createClass("S__local_link", schema.getClass("E"))
                    edge.createProperty("in", LINK, target)
                    val otherEdge = schema.createClass("Sibling__other_link", schema.getClass("E"))
                    otherEdge.createProperty("in", LINK, target)
                    sibling.createProperty("out_Sibling__other_link", LINKBAG, otherEdge)
                    declaring.createProperty("code", INTEGER)
                    declaring.createProperty("rank", INTEGER)
                    declaring.createProperty("out_S__local_link", LINKBAG, edge)
                    session.activeTransaction.newVertex("Sub").setProperty("code", 7)
                }
                val owner = session.schema.getClass("Sub")
                val options: Map<String, Any> = mapOf("ignoreNullValues" to false)
                owner.createIndex("Sub_code_out_S__local_link_unique", "UNIQUE", null, options,
                    *arrayOf("code", "out_S__local_link by value"))
                owner.createIndex("Sub_rank", "NOTUNIQUE", null, options, *arrayOf("rank"))
                if (installLater) session.schema.getClass("Sibling").createIndex(
                    "Sibling_code_out_Sibling__other_link", "NOTUNIQUE", null, options, *arrayOf("code", "out_Sibling__other_link by value")
                )
                session.beginReadOnly()
                try {
                    session.action()
                } finally {
                    session.activeTransaction.rollback()
                }
            }
        }
    }

    private fun scalar(key: String) = ModelIndexField(IndexFieldDeclaration(key, true), DeclarationPropertyId("S", key),
        INTEGER, DefaultCollate::class.java.name, optional = true, options = emptyMap())
}
