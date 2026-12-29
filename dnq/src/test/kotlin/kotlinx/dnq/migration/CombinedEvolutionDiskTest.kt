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

import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CombinedEvolutionDiskTest : SchemaEvolutionTestBase() {
    @Test fun directReleaseRetainsAssignmentsAndOwnershipAfterFailedCombinedUpgrade() = upgrade(false)
    @Test fun steppedReleaseRetainsAssignmentsAndOwnershipAfterFailedCombinedUpgrade() = upgrade(true)

    private fun upgrade(stepped: Boolean) = isolated {
        install(JobOld, PriorityJobOld, Agent, RouteOld, ParcelOld, LegacyReceipt)
        val originalIds = start(CREATE_ONLY) { store ->
            store.transactional {
                val ada = Agent.new { name = "Ada" }
                val ben = Agent.new { name = "Ben" }
                val north = RouteOld.new { code = "north" }
                RouteOld.new { code = "south" }
                JobOld.new { code = "dispatch"; agent = ada }
                PriorityJobOld.new { code = "expedite"; agent = ben }
                PriorityJobOld.new { code = "unassigned" }
                ParcelOld.new { code = "express"; route = north }
                ParcelOld.new { code = "standard"; route = north }
                ParcelOld.new { code = "cancelled"; route = north }
                LegacyReceipt.new { code = "express" }
                JobOld.all().toList().associate { it.code to it.xdId } +
                    ParcelOld.all().toList().filter { it.code != "cancelled" }.associate { it.code to it.xdId }
            }
        }
        val requiredAgent = link(JOB, "agent", AGENT)
        val (route, parcels) = parent(PARCEL, "route") opposite children(ROUTE, "parcels")
        val normalize = MigrationScript("combined-normalize-service-level") {
            query(JOB).forEach { job ->
                job.setString("serviceLevel", if (job.getStringNotNull("code") == "expedite") "priority" else "regular")
            }
        }
        val consolidate = MigrationScript("combined-consolidate-dispatch") {
            val jobs = query(JOB).associateBy { it.getStringNotNull("code") }
            jobs.getValue("unassigned").setLink(requiredAgent, query(AGENT).single { it.getStringNotNull("name") == "Ada" })
            jobs.values.forEach { job ->
                job.set("weight", Int::class, if (job.getStringNotNull("code") == "expedite") 20 else 10)
            }
            val receipt = query(RECEIPT).single()
            val fresh = create(PARCEL)
            fresh.setString("code", "replacement-${receipt.getStringNotNull("code")}")
            // Deliberately leave this new current row without its required parent until the next script.
            assertNull(fresh.getLink(route))
            val scratch = create("CombinedScratch")
            scratch.delete()
            query(PARCEL).single { it.getStringNotNull("code") == "cancelled" }.delete()
            receipt.delete()
        }
        var fail = true
        val publish = MigrationScript("combined-publish-manifest") {
            val routes = query(ROUTE).associateBy { it.getStringNotNull("code") }
            val north = routes.getValue("north")
            val south = routes.getValue("south")
            val parcelRows = query(PARCEL).associateBy { it.getStringNotNull("code") }
            parcelRows.getValue("replacement-express").setLink(route, south)
            parcelRows.getValue("express").setLink(route, south)
            assertEquals(setOf("standard"), north.getLinks(parcels).map { it.getStringNotNull("code") }.toSet())
            assertEquals(setOf("express", "replacement-express"),
                south.getLinks(parcels).map { it.getStringNotNull("code") }.toSet())
            if (fail) error("manifest publication interrupted")
        }
        val scripts = listOf(normalize, consolidate, publish)
        if (stepped) {
            install(JobMiddle, PriorityJobMiddle, Agent, RouteMiddle, ParcelMiddle, LegacyReceipt)
            start(MIGRATE_EXISTING, listOf(normalize)) { store ->
                store.transactional(readonly = true) {
                    assertEquals(setOf("priority", "regular"), JobMiddle.all().toList().mapNotNull { it.serviceLevel }.toSet())
                }
            }
        }
        install(JobFinal, PriorityJobFinal, Agent, RouteFinal, ParcelFinal)
        val failure = rejectStart(MIGRATE_EXISTING, scripts)
        assertTrue(generateSequence(failure) { it.cause }.any { it.message == "manifest publication interrupted" }, "$failure")
        readDisk { db ->
            assertEquals(scripts.drop(if (stepped) 1 else 0).map { it.id }, ScalarMigrationScripts(scripts).pendingIds(db))
            assertEquals(3L, db.countClass(PARCEL, false))
            assertEquals(1L, db.countClass(RECEIPT, false))
            assertNull(db.schema.getClass("CombinedScratch"))
            assertNull(db.sharedContext.indexManager.getIndex(db, "${JOB}_weight"))
            db.activeTransaction.query("select from $JOB").use { result ->
                val jobs = result.vertexStream().iterator().asSequence().associateBy { it.getProperty<String>("code") }
                assertEquals(setOf("dispatch", "expedite", "unassigned"), jobs.keys)
                for ((code, job) in jobs) {
                    assertNull(job.getProperty<Int>("weight"))
                    val committed = if (code == "expedite") "priority" else "regular"
                    assertEquals(if (stepped) committed else null, job.getProperty<String>("serviceLevel"))
                }
                assertTrue(jobs.getValue("unassigned").getVertices(Direction.OUT, "${JOB}__agent_link").none())
            }
            assertEquals(mapOf("express" to "north", "standard" to "north", "cancelled" to "north"),
                db.activeTransaction.query("select from $PARCEL").use { result ->
                    result.vertexStream().iterator().asSequence().associate { row ->
                        val parcel = row as VertexEntityImpl
                        parcel.getProperty<String>("code")!! to parcel
                            .getVertices(Direction.OUT, "${PARCEL}__route_link").single().getProperty<String>("code")
                    }
                })
        }
        fail = false
        start(MIGRATE_EXISTING, scripts) { store -> assertPublished(store) }
        readDisk { db ->
            assertEquals(emptyList(), ScalarMigrationScripts(scripts).pendingIds(db))
            assertNull(db.schema.getClass(RECEIPT))
            assertNull(db.schema.getClass("CombinedScratch"))
            assertEquals(3L, db.countClass(PARCEL, false))
            val scalar = assertNotNull(db.sharedContext.indexManager.getIndex(db, "${JOB}_weight"))
            assertEquals("NOTUNIQUE", scalar.type)
            assertEquals(listOf("weight"), scalar.definition.properties)
            val byValue = assertNotNull(db.sharedContext.indexManager.getIndex(db, "${JOB}_out_${JOB}__agent_link"))
            assertEquals("NOTUNIQUE", byValue.type)
            assertEquals(JOB, byValue.definition.className)
            assertEquals(listOf("out_${JOB}__agent_link by value"), byValue.definition.fieldsToIndex)
            val ada = db.activeTransaction.query("select from $AGENT where name = ?", "Ada").use {
                it.vertexStream().iterator().asSequence().single().identity
            }
            val selected = byValue.getRids(db, ada).use { it.toList().toSet() }
            val expected = db.activeTransaction.query("select from $JOB").use {
                it.vertexStream().iterator().asSequence()
                    .filter { row -> row.getProperty<String>("code") in setOf("dispatch", "unassigned") }
                    .map { row -> row.identity }.toSet()
            }
            assertEquals(expected, selected)
        }
        start(OPEN_EXISTING, scripts) { store ->
            assertPublished(store)
            store.transactional(readonly = true) {
                assertEquals(originalIds, JobFinal.all().toList().associate { it.code to it.xdId } +
                    ParcelFinal.all().toList().filter { it.code != "replacement-express" }.associate { it.code to it.xdId })
            }
        }
    }

    private fun assertPublished(store: com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl) = store.transactional(readonly = true) {
        assertEquals(mapOf("dispatch" to "Ada", "expedite" to "Ben", "unassigned" to "Ada"),
            JobFinal.all().toList().associate { it.code to it.agent.name })
        assertEquals(setOf("expedite", "unassigned"), PriorityJobFinal.all().toList().map { it.code }.toSet())
        assertEquals(mapOf("dispatch" to 10, "expedite" to 20, "unassigned" to 10),
            JobFinal.all().toList().associate { it.code to it.weight })
        assertEquals(mapOf("dispatch" to "regular", "expedite" to "priority", "unassigned" to "regular"),
            JobFinal.all().toList().associate { it.code to it.serviceLevel })
        assertEquals(mapOf("express" to "south", "standard" to "north", "replacement-express" to "south"),
            ParcelFinal.all().toList().associate { it.code to it.route.code })
        assertEquals(mapOf("north" to setOf("standard"), "south" to setOf("express", "replacement-express")),
            RouteFinal.all().toList().associate { it.code to it.parcels.toList().map { parcel -> parcel.code }.toSet() })
    }

    class Agent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Agent>(AGENT)
        var name by xdRequiredStringProp(indexed = false)
    }
    open class JobOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<JobOld>(JOB)
        var code by xdRequiredStringProp(indexed = false)
        var agent: Agent? by xdLink0_1(Agent)
    }
    class PriorityJobOld(entity: Entity) : JobOld(entity) {
        companion object : XdNaturalEntityType<PriorityJobOld>(PRIORITY)
    }
    open class JobMiddle(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<JobMiddle>(JOB)
        var code by xdRequiredStringProp(indexed = false)
        var agent: Agent? by xdLink0_1(Agent)
        var serviceLevel by xdStringProp(indexed = false)
    }
    class PriorityJobMiddle(entity: Entity) : JobMiddle(entity) {
        companion object : XdNaturalEntityType<PriorityJobMiddle>(PRIORITY)
    }
    open class JobFinal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<JobFinal>(JOB) {
            override val nonUniqueCompositeIndices = listOf(listOf(JobFinal::agent))
        }
        var code by xdRequiredStringProp(indexed = false)
        var agent: Agent by xdLink1(Agent)
        var serviceLevel by xdRequiredStringProp(indexed = false)
        var weight by xdRequiredIntProp(indexed = true)
    }
    class PriorityJobFinal(entity: Entity) : JobFinal(entity) {
        companion object : XdNaturalEntityType<PriorityJobFinal>(PRIORITY)
    }
    class RouteOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RouteOld>(ROUTE)
        var code by xdRequiredStringProp(indexed = false)
        val parcels: XdMutableQuery<ParcelOld> by xdChildren0_N(ParcelOld::route)
    }
    class ParcelOld(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ParcelOld>(PARCEL)
        var code by xdRequiredStringProp(indexed = false)
        var route: RouteOld by xdParent(RouteOld::parcels)
    }
    class RouteMiddle(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RouteMiddle>(ROUTE)
        var code by xdRequiredStringProp(indexed = false)
        val parcels: XdMutableQuery<ParcelMiddle> by xdChildren0_N(ParcelMiddle::route)
    }
    class ParcelMiddle(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ParcelMiddle>(PARCEL)
        var code by xdRequiredStringProp(indexed = false)
        var route: RouteMiddle by xdParent(RouteMiddle::parcels)
    }
    class RouteFinal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<RouteFinal>(ROUTE)
        var code by xdRequiredStringProp(indexed = false)
        val parcels: XdMutableQuery<ParcelFinal> by xdChildren0_N(ParcelFinal::route)
    }
    class ParcelFinal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ParcelFinal>(PARCEL)
        var code by xdRequiredStringProp(indexed = false)
        var route: RouteFinal by xdParent(RouteFinal::parcels)
    }
    class LegacyReceipt(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LegacyReceipt>(RECEIPT)
        var code by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val JOB = "CombinedDispatchJob"
        const val PRIORITY = "CombinedPriorityJob"
        const val AGENT = "CombinedAgent"
        const val ROUTE = "CombinedRoute"
        const val PARCEL = "CombinedParcel"
        const val RECEIPT = "CombinedLegacyReceipt"
    }
}
