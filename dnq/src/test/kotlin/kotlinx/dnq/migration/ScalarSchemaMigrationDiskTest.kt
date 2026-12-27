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

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.exception.ValidationException
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.DeclarationRequirement
import kotlinx.dnq.PreparationNoStore
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.RelationshipFootprint
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.withPreparationHierarchy
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScalarSchemaMigrationDiskTest {
    @Rule @JvmField
    val temp = TemporaryFolder()

    open class Ledger(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Ledger>(storeContainer = PreparationNoStore)
        val label by xdRequiredStringProp(indexed = false)
        var reference by xdRequiredStringProp(indexed = false)
        var memo by xdStringProp(indexed = false)
    }

    class ChildLedger(entity: Entity) : Ledger(entity) {
        companion object : XdNaturalEntityType<ChildLedger>(storeContainer = PreparationNoStore)
    }

    @Test
    fun commitsCompatibleFieldsAndEnforcesRequiredFieldAfterReopen() = withPreparationHierarchy {
        val target = capture()
        val v1 = target.onlyLabel()
        val params = databaseParams()
        val plan = open(params, create = true) { session ->
            session.seed()
            session.read {
                val loaded = session.stats.loadedRecords
                val unchanged = ScalarSchemaMigration.preflight(v1, session)
                unchanged.verifyPersisted(session)
                assertFalse(unchanged.needsPreparation || unchanged.needsFinalization)
                assertEquals(loaded, session.stats.loadedRecords)
            }
            val pending = session.read { ScalarSchemaMigration.preflight(target, session) }
            assertTrue(pending.needsPreparation && pending.needsFinalization)
            session.withTx(pending::prepare)
            session.read {
                session.assertSchema(required = false)
                assertEquals(mapOf<String, String?>("parent" to null, "child" to null), session.references())
            }
            pending
        }
        open(params) { session ->
            val restart = session.read { ScalarSchemaMigration.preflight(target, session) }
            assertFalse(restart.needsPreparation)
            assertTrue(restart.needsFinalization)
            assertEquals(setOf("label", "reference", "memo"), restart.writableFields.getValue("ChildLedger"))
            session.withTx {
                for (row in session.rows()) row.setProperty("reference", row.label().uppercase())
                // A transaction-local insertion must participate in the final check too.
                session.newVertex("ChildLedger").apply {
                    setProperty("label", "new")
                    setProperty("reference", "NEW")
                }
                restart.finalizeSchema(session)
            }
        }
        open(params) { session ->
            session.read {
                plan.verifyPersisted(session)
                session.assertSchema(required = true)
                assertEquals(mapOf<String, String?>("parent" to "PARENT", "child" to "CHILD", "new" to "NEW"),
                    session.references())
            }
            assertFailsWith<ValidationException> {
                session.withTx { it.newVertex("ChildLedger").setProperty("label", "invalid") }
            }
        }
    }

    @Test
    fun relaxesOnlyTheModeledSlotAndRollsBackOnFailedStrengthening() = withPreparationHierarchy {
        val capture = capture()
        val target = capture.copy(declarations = capture.declarations.copy(types = capture.declarations.types.mapValues { (_, cls) ->
            cls.copy(scalars = cls.scalars.map {
                when (it.databaseName) {
                    "label" -> it.copy(requirement = DeclarationRequirement.OPTIONAL)
                    "memo" -> it.copy(requirement = DeclarationRequirement.REQUIRED)
                    else -> it
                }
            })
        }))
        val params = databaseParams()
        fun DatabaseSessionEmbedded.flags(field: String) = schema.getClass("ChildLedger").getProperty(field).let {
            it.isMandatory to it.isNotNull
        }
        val strict = true to true
        val optional = false to false
        open(params, create = true) { session ->
            session.seed()
            session.withTx {
                val memo = session.schema.getClass("Ledger").createProperty("memo", STRING)
                for (row in session.rows()) row.setProperty("memo", row.label())
                memo.setMandatory(true).setNotNull(true)
            }
            session.read {
                val before = session.stats.loadedRecords
                val onlyRelax = ScalarSchemaMigration.preflight(target.keepingScalars("label", "memo"), session)
                assertTrue(onlyRelax.needsRelaxation)
                assertFalse(onlyRelax.needsPreparation || onlyRelax.needsFinalization)
                assertEquals(before, session.stats.loadedRecords)
                assertEquals(strict, session.flags("label"))
            }
            val plan = session.read { ScalarSchemaMigration.preflight(target, session) }
            assertTrue(plan.needsPreparation && plan.needsRelaxation && plan.needsFinalization)
            assertEquals(setOf("label", "reference", "memo"), plan.writableFields.getValue("ChildLedger"))
            session.withTx(plan::prepare)

            val failure = assertFailsWith<IllegalStateException> {
                session.withTx {
                    assertEquals(strict, session.flags("label"))
                    assertEquals(optional, session.flags("reference"))
                    plan.relaxSchema(session)
                    assertEquals(optional, session.flags("label"))
                    assertEquals(strict, session.flags("memo"))
                    val parent = session.rows().single { it.label() == "parent" }
                    parent.removeProperty<String>("label")
                    parent.setProperty("reference", "PARENT")
                    try {
                        plan.finalizeSchema(session)
                    } catch (failure: IllegalStateException) {
                        assertEquals(optional, session.flags("reference"))
                        throw failure
                    }
                }
            }
            assertTrue(failure.message.orEmpty().startsWith("Required scalar Ledger.reference missing"), failure.toString())
        }
        val retry = open(params) { session ->
            val plan = session.read {
                assertEquals(strict, session.flags("label"))
                assertEquals(strict, session.flags("memo"))
                assertEquals(optional, session.flags("reference"))
                assertEquals(mapOf<String, String?>("parent" to null, "child" to null), session.references())
                ScalarSchemaMigration.preflight(target, session)
            }
            assertFalse(plan.needsPreparation)
            assertTrue(plan.needsRelaxation && plan.needsFinalization)
            val requiredFailure = assertFailsWith<ValidationException> {
                session.withTx {
                    plan.relaxSchema(session)
                    val child = session.rows().single { it.label() == "child" }
                    child.removeProperty<String>("label")
                    child.removeProperty<String>("memo")
                }
            }
            assertTrue(requiredFailure.message.orEmpty().contains(".memo"), requiredFailure.toString())
            session.withTx {
                plan.relaxSchema(session)
                for (row in session.rows()) {
                    val label = row.label()
                    row.removeProperty<String>("label")
                    row.setProperty("reference", label.uppercase())
                }
                plan.finalizeSchema(session)
            }
            plan
        }
        open(params) { session ->
            session.read {
                val before = session.stats.loadedRecords
                val unchanged = ScalarSchemaMigration.preflight(target, session)
                assertFalse(unchanged.needsPreparation || unchanged.needsRelaxation || unchanged.needsFinalization)
                unchanged.verifyPersisted(session)
                assertEquals(before, session.stats.loadedRecords)
                retry.verifyPersisted(session)
                assertEquals(optional, session.flags("label"))
                assertEquals(strict, session.flags("reference"))
                assertEquals(strict, session.flags("memo"))
                assertEquals(mapOf<String, String?>("parent" to "PARENT", "child" to "CHILD"),
                    session.rows().associate {
                        assertNull(it.getProperty<String>("label"))
                        checkNotNull(it.getProperty<String>("memo")) to it.getProperty<String>("reference")
                    })
            }
        }
    }

    @Test
    fun historicalRetentionCannotAuthorizeWeakeningAnInstalledRequirement() = withPreparationHierarchy {
        val target = capture().keepingScalars("memo")
        val historical = listOf(IntermediateScalarPlan(
            MigrationIntermediateScalar("Ledger", "label", String::class), IntermediateScalarNeed.RETAIN
        ))
        open(databaseParams(), create = true) { session ->
            session.seed()
            session.read {
                val failure = assertFailsWith<IllegalStateException> {
                    ScalarSchemaMigration.preflight(target, session, historical = historical)
                }
                assertTrue(failure.message.orEmpty().contains("Cannot weaken historical scalar requirement"), failure.toString())
                val label = session.schema.getClass("Ledger").getProperty("label")
                assertTrue(label.isMandatory && label.isNotNull)
                assertNull(session.schema.getClass("Ledger").getProperty("memo"))
            }
        }
    }

    @Test
    fun rejectsUntouchedInvalidDescendantBeforeTighteningOrCommittingEdits() = withPreparationHierarchy {
        val target = capture()
        val params = databaseParams()
        open(params, create = true) { session ->
            session.seed()
            val plan = session.read { ScalarSchemaMigration.preflight(target, session) }
            session.withTx(plan::prepare)
            val failure = assertFailsWith<IllegalStateException> {
                session.withTx {
                    session.rows().single { it.getProperty<String>("label") == "parent" }
                        .setProperty("reference", "PARENT")
                    try {
                        plan.finalizeSchema(session)
                    } catch (failure: IllegalStateException) {
                        session.assertSchema(required = false)
                        throw failure
                    }
                }
            }
            assertTrue(failure.message.orEmpty().startsWith("Required scalar Ledger.reference missing"), failure.toString())

            // An invalid insert must be found in finalizeSchema, not only by native commit.
            val pendingInvalid = assertFailsWith<IllegalStateException> {
                session.withTx {
                    for (row in session.rows()) row.setProperty("reference", "filled")
                    session.newVertex("ChildLedger").setProperty("label", "pending")
                    plan.finalizeSchema(session)
                }
            }
            assertTrue(pendingInvalid.message.orEmpty().startsWith("Required scalar Ledger.reference missing"),
                pendingInvalid.toString())
        }
        open(params) { session ->
            session.read {
                session.assertSchema(required = false)
                assertEquals(mapOf<String, String?>("parent" to null, "child" to null), session.references())
            }
        }
    }

    @Test
    fun rejectsTypeDriftAndUndeclaredValuesBeforePreparation() = withPreparationHierarchy {
        val target = capture()
        val params = databaseParams()
        open(params, create = true) { session ->
            session.seed()
            session.withTx {
                session.schema.getClass("Ledger").createProperty("reference", INTEGER)
            }
            val failure = assertFailsWith<IllegalStateException> {
                session.read { ScalarSchemaMigration.preflight(target, session) }
            }
            assertTrue(failure.message.orEmpty().contains("Unsupported scalar change: Ledger.reference"))
            session.read {
                val root = session.schema.getClass("Ledger")
                assertEquals(INTEGER, root.getProperty("reference").type)
                assertNull(root.getProperty("memo"))
            }
        }
        val rawParams = databaseParams()
        open(rawParams, create = true) { session ->
            session.seed()
            session.withTx {
                session.rows().single { it.getProperty<String>("label") == "child" }.setProperty("memo", "retained")
            }
            val failure = assertFailsWith<IllegalStateException> {
                session.read { ScalarSchemaMigration.preflight(target, session) }
            }
            assertTrue(failure.message.orEmpty().contains("Undeclared scalar Ledger.memo already has storage"))
            session.read {
                assertNull(session.schema.getClass("Ledger").getProperty("reference"))
                assertNull(session.schema.getClass("Ledger").getProperty("memo"))
                assertEquals("retained", session.rows().single { it.getProperty<String>("label") == "child" }
                    .getProperty<String>("memo"))
            }
        }
    }

    @Test
    fun directAndSteppedRoutesKeepTheIntermediateAndFinalizeTheSameRequiredField() = withPreparationHierarchy {
        val target = capture()
        val v2 = target.keepingScalars("label", "memo")
        val v3 = target.keepingScalars("label", "reference")
        val field = MigrationIntermediateScalar("Ledger", "memo", String::class)
        val produce = listOf(IntermediateScalarPlan(field, IntermediateScalarNeed.PRODUCE))
        val consume = listOf(IntermediateScalarPlan(field, IntermediateScalarNeed.CONSUME))
        val retain = listOf(IntermediateScalarPlan(field, IntermediateScalarNeed.RETAIN))
        for (stepped in listOf(false, true)) {
            val params = databaseParams()
            open(params, create = true) { session ->
                session.seed()
                if (stepped) {
                    val plan = session.read { ScalarSchemaMigration.preflight(v2, session, historical = produce) }
                    assertTrue(plan.needsPreparation)
                    assertFalse(plan.needsFinalization)
                    assertEquals(setOf("label", "memo"), plan.writableFields.getValue("ChildLedger"))
                    session.withTx(plan::prepare)
                    session.withTx {
                        for (row in session.rows()) row.setProperty("memo", row.label().uppercase())
                    }
                    session.read { plan.verifyPersisted(session) }
                }
            }
            val plan = open(params) { session ->
                val upgrade = session.read {
                    ScalarSchemaMigration.preflight(v3, session, historical = if (stepped) consume else produce)
                }
                assertTrue(upgrade.needsPreparation && upgrade.needsFinalization)
                val writes = upgrade.writableFields.getValue("ChildLedger")
                assertEquals(if (stepped) setOf("label", "reference") else setOf("label", "reference", "memo"), writes)
                session.withTx(upgrade::prepare)
                session.withTx {
                    session.assertSchema(required = false)
                    for (row in session.rows()) {
                        if (!stepped) row.setProperty("memo", row.label().uppercase())
                        row.setProperty("reference", checkNotNull(row.getProperty<String>("memo")))
                    }
                    upgrade.finalizeSchema(session)
                }
                upgrade
            }
            open(params) { session ->
                session.read {
                    val loaded = session.stats.loadedRecords
                    val unchanged = ScalarSchemaMigration.preflight(v3, session, historical = retain)
                    assertFalse(unchanged.needsPreparation || unchanged.needsFinalization)
                    assertEquals(setOf("label", "reference"), unchanged.writableFields.getValue("ChildLedger"))
                    unchanged.verifyPersisted(session)
                    assertEquals(loaded, session.stats.loadedRecords)
                    plan.verifyPersisted(session)
                    session.assertSchema(required = true)
                    val names = mapOf<String, String?>("parent" to "PARENT", "child" to "CHILD")
                    assertEquals(names, session.references())
                    assertEquals(names, session.rows().associate { it.label() to it.getProperty<String>("memo") })
                }
            }
        }
    }

    @Test
    fun retentionOnlyOnFreshTargetDoesNotPrepareAnIntermediateField() = withPreparationHierarchy {
        val v3 = capture().keepingScalars("label", "reference")
        val retain = listOf(IntermediateScalarPlan(
            MigrationIntermediateScalar("Ledger", "memo", String::class), IntermediateScalarNeed.RETAIN
        ))
        ScalarSchemaMigration.validateTarget(v3, historical = retain)
        val params = databaseParams()
        open(params, create = true) { session ->
            session.seed()
            // Install exactly the fresh target, without the intermediate field.
            session.withTx {
                val reference = session.schema.getClass("Ledger").createProperty("reference", STRING)
                for (row in session.rows()) row.setProperty("reference", row.label())
                reference.setMandatory(true).setNotNull(true)
            }
        }
        open(params) { session ->
            val plan = session.read {
                val loaded = session.stats.loadedRecords
                ScalarSchemaMigration.preflight(v3, session, historical = retain).also {
                    assertEquals(loaded, session.stats.loadedRecords)
                }
            }
            assertFalse(plan.needsPreparation || plan.needsFinalization)
            session.withTx(plan::prepare)
            session.read {
                plan.verifyPersisted(session)
                val root = session.schema.getClass("Ledger")
                assertTrue(root.getProperty("reference").isMandatory)
                assertNull(root.getProperty("memo"))
            }
        }
    }

    @Test
    fun childOwnedMemoCannotServeAsAnInheritedIntermediate() = withPreparationHierarchy {
        val target = capture().onlyLabel()
        val memo = MigrationIntermediateScalar("Ledger", "memo", String::class)
        open(databaseParams(), create = true) { session ->
            session.seed()
            session.withTx {
                session.schema.getClass("ChildLedger").createProperty("memo", STRING)
                session.rows().single { it.label() == "child" }.setProperty("memo", "child value")
            }
            session.read {
                assertFailsWith<IllegalStateException> {
                    ScalarSchemaMigration.preflight(target, session,
                        historical = listOf(IntermediateScalarPlan(memo, IntermediateScalarNeed.PRODUCE)))
                }
                assertNull(session.schema.getClass("Ledger").getProperty("memo"))
                assertEquals("ChildLedger", session.schema.getClass("ChildLedger").getProperty("memo").ownerClass.name)
                assertEquals("child value", session.rows().single { it.label() == "child" }.getProperty<String>("memo"))
            }
        }
    }

    @Test
    fun refusesMissingConsumerStorageAndUnapprovedOrIncompatibleIntermediateBeforePreparation() = withPreparationHierarchy {
        val target = capture()
        val v2 = target.keepingScalars("label", "memo")
        val v3 = target.keepingScalars("label", "reference")
        val field = MigrationIntermediateScalar("Ledger", "memo", String::class)
        fun plan(need: IntermediateScalarNeed) = listOf(IntermediateScalarPlan(field, need))
        fun incompatible(name: String) = listOf(IntermediateScalarPlan(
            MigrationIntermediateScalar("Ledger", name, Int::class), IntermediateScalarNeed.PRODUCE
        ))
        for (name in listOf("memo", "Memo")) {
            assertFailsWith<IllegalStateException> {
                ScalarSchemaMigration.validateTarget(v2, historical = incompatible(name))
            }
        }
        val params = databaseParams()
        open(params, create = true) { session ->
            session.seed()
            fun rejects(historical: List<IntermediateScalarPlan>, message: String) = session.read {
                val failure = assertFailsWith<IllegalStateException> {
                    ScalarSchemaMigration.preflight(v3, session, historical = historical)
                }
                assertTrue(failure.message.orEmpty().contains(message), failure.toString())
                assertNull(session.schema.getClass("Ledger").getProperty("reference"))
            }
            rejects(plan(IntermediateScalarNeed.CONSUME), "Missing required historical scalar")
            session.withTx {
                session.rows().single { it.label() == "child" }.setProperty("memo", 12)
            }
            rejects(plan(IntermediateScalarNeed.PRODUCE), "Undeclared scalar Ledger.memo already has storage")
            session.withTx { session.schema.getClass("Ledger").createProperty("memo", INTEGER) }
            rejects(plan(IntermediateScalarNeed.CONSUME), "Unsupported scalar change")
            rejects(emptyList(), "Unsupported stored fields")
            session.read {
                assertEquals(INTEGER, session.schema.getClass("Ledger").getProperty("memo").type)
                assertEquals(12, session.rows().single { it.label() == "child" }.getProperty<Int>("memo"))
            }
        }
    }

    class Observer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Observer>(storeContainer = PreparationNoStore)
    }

    @Test
    fun preservesOneOrBothRetainedTypedRelationshipsWithoutReadingRows() = withPreparationHierarchy {
        XdModel.registerNode(Observer)
        val target = capture().onlyLabel()
        val params = databaseParams()
        val project = RelationshipFootprint(setOf("project_link"),
            mapOf("ChildLedger" to setOf("out_project_link"), "Observer" to setOf("in_project_link")))
        val original = open(params, create = true) { session ->
            session.seed()
            session.withTx {
                session.schema.createVertexClass("Observer")
                session.prepareTypedLane("reviewer_link", "Ledger")
                // Optional to-many shares the same safe physical layout with no outgoing max.
                session.prepareTypedLane("project_link", "ChildLedger", maximum = null)
            }
            session.withTx {
                for (label in listOf("reviewer_link", "project_link")) session.stockEdgeIndex(label)
                val receiver = session.newVertex("Observer") as VertexEntityImpl
                val child = session.rows().single { it.label() == "child" } as VertexEntityImpl
                child.addEdge(receiver, "reviewer_link")
                child.addEdge(receiver, "project_link")
            }
            session.read { listOf(session.edgeRows("reviewer_link"), session.edgeRows("project_link")) }
        }
        open(params) { session ->
            session.read {
                val loaded = session.stats.loadedRecords
                // The caller-owned active footprint remains separate from the discovered one.
                for (active in listOf(project, null)) {
                    val plan = ScalarSchemaMigration.preflight(target, session, relationship = active)
                    assertFalse(plan.needsPreparation || plan.needsFinalization)
                    assertEquals(setOf("label"), plan.writableFields.getValue("ChildLedger"))
                    plan.verifyPersisted(session)
                }
                assertEquals(loaded, session.stats.loadedRecords)
                val failure = assertFailsWith<IllegalStateException> {
                    ScalarSchemaMigration.preflight(target, session, relationship = project, storedRelationship = null)
                }
                assertTrue(failure.message.orEmpty().contains("Unsupported class roster"), failure.toString())
                assertEquals(original, listOf(session.edgeRows("reviewer_link"), session.edgeRows("project_link")))
            }
            session.withTx { session.schema.getClass("Observer").createProperty("unexplained", STRING) }
            session.assertRefusal(target, "Unsupported stored fields on Observer")
        }
    }

    @Test
    fun refusesPartialAndMandatoryRetainedLayoutsBeforePreparingScalars() = withPreparationHierarchy {
        XdModel.registerNode(Observer)
        val desired = capture().keepingScalars("label", "reference")
        val params = databaseParams()
        open(params, create = true) { session ->
            session.seed()
            session.withTx {
                session.schema.createVertexClass("Observer")
                session.prepareTypedLane("reviewer_link", "Ledger", incoming = false)
            }
            session.assertRefusal(desired, "Missing retained relationship BAGs")
            session.withTx {
                session.schema.getClass("Observer").createProperty("in_reviewer_link", LINKBAG,
                    session.schema.getClass("reviewer_link"))
            }
            session.assertRefusal(desired, "Missing retained relationship index")
            session.withTx {
                session.stockEdgeIndex("reviewer_link")
                // Index setup is transactional only while the edge extent is empty.
                session.schema.getClass("reviewer_link").createIndex("another_edge_index", INDEX_TYPE.NOTUNIQUE, "out")
            }
            session.assertRefusal(desired, "interfering retained relationship index")
            session.withTx {
                session.schema.getClass("Ledger").getProperty("out_reviewer_link").setMandatory(true).setNotNull(true)
            }
            session.assertRefusal(desired, "Incompatible or competing retained relationship field")
            session.read { assertNull(session.schema.getClass("Ledger").getProperty("reference")) }
        }
    }

    private fun DatabaseSessionEmbedded.prepareTypedLane(
        label: String, source: String, maximum: String? = "1", incoming: Boolean = true,
    ) {
        val from = schema.getClass(source)
        val to = schema.getClass("Observer")
        val edge = schema.createClass(label, schema.getClass("E"))
        edge.createProperty("out", LINK, from)
        edge.createProperty("in", LINK, to)
        val out = from.createProperty("out_$label", LINKBAG, edge).setMin("0")
        maximum?.let { out.setMax(it) }
        if (incoming) to.createProperty("in_$label", LINKBAG, edge)
    }

    private fun DatabaseSessionEmbedded.stockEdgeIndex(label: String) {
        schema.getClass(label).createIndex("${label}_in_out_unique", INDEX_TYPE.UNIQUE, "in", "out")
    }

    private fun DatabaseSessionEmbedded.edgeRows(label: String): List<String> = buildList {
        activeTransaction.query("select from $label").use { rows ->
            while (rows.hasNext()) add(rows.next().asEntity().identity.toString())
        }
    }.also { assertEquals(1, it.size) }

    private fun DatabaseSessionEmbedded.assertRefusal(target: CompleteDeclarationCapture, message: String) = read {
        val failure = assertFailsWith<IllegalStateException> { ScalarSchemaMigration.preflight(target, this) }
        assertTrue(failure.message.orEmpty().contains(message), failure.toString())
    }

    private fun capture(): CompleteDeclarationCapture {
        XdModel.registerNode(ChildLedger)
        return XdModel.captureModelDeclarations()
    }

    private fun CompleteDeclarationCapture.onlyLabel() = keepingScalars("label")

    private fun CompleteDeclarationCapture.keepingScalars(vararg names: String) = copy(
        declarations = declarations.copy(types = declarations.types.mapValues { (_, cls) ->
            cls.copy(scalars = cls.scalars.filter { it.databaseName in names })
        }),
        scalarInstallers = scalarInstallers.filterKeys { it.key in names },
    )

    private fun DatabaseSessionEmbedded.seed() = withTx {
        val root = schema.createVertexClass("Ledger")
        schema.createVertexClass("ChildLedger").addSuperClass(root)
        schema.createClass("DnqMigrationHistory")
        root.createProperty("label", STRING).setMandatory(true).setNotNull(true)
        newVertex("Ledger").setProperty("label", "parent")
        newVertex("ChildLedger").setProperty("label", "child")
    }

    private fun DatabaseSessionEmbedded.assertSchema(required: Boolean) {
        val root = schema.getClass("Ledger")
        val label = root.getProperty("label")
        assertTrue(label.isMandatory && label.isNotNull)
        val reference = root.getProperty("reference")
        assertEquals(STRING, reference.type)
        assertEquals(required, reference.isMandatory)
        assertEquals(required, reference.isNotNull)
        val memo = root.getProperty("memo")
        assertEquals(STRING, memo.type)
        assertFalse(memo.isMandatory || memo.isNotNull)
    }

    private fun DatabaseSessionEmbedded.rows(): List<EntityImpl> = buildList {
        activeTransaction.query("select from Ledger").use { rows ->
            while (rows.hasNext()) add(rows.next().asEntity() as EntityImpl)
        }
    }

    private fun EntityImpl.label() = checkNotNull(getProperty<String>("label"))

    private fun DatabaseSessionEmbedded.references(): Map<String, String?> = rows().associate {
        it.label() to it.getProperty<String>("reference")
    }

    private inline fun <T> DatabaseSessionEmbedded.read(block: () -> T): T {
        beginReadOnly()
        try {
            return block()
        } finally {
            activeTransaction.rollback()
        }
    }

    private fun databaseParams() = YTDBDatabaseParams.builder().withDatabasePath(temp.newFolder().path)
        .withDatabaseName("scalars").withDatabaseType(DatabaseType.DISK).withAppUser("admin", "password")
        .withCallFsync(true).build()

    private fun <T> open(
        params: YTDBDatabaseParams, create: Boolean = false, action: (DatabaseSessionEmbedded) -> T,
    ): T = (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        if (create) manager.create("scalars", DatabaseType.DISK, params.youTrackDBConfig, "admin", "password", "admin")
        manager.open("scalars", "admin", "password").use(action)
    }
}
