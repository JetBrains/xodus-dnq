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

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.ne
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val ENGINE_EDGE = "Engine__car_link"
private const val WHEEL_EDGE = "Wheel__car_link"
private const val ENGINE_INDEX = "Engine_out_Engine__car_link_unique"
private const val WHEEL_INDEX = "Wheel_out_Wheel__car_link"

class DeclaredOwnerLinkCollisionDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun freshAndColdStoresKeepIndependentSameNamedLinksAcrossRetirementAndRestoration() = isolated {
        install(Car, Engine, SportEngine, Wheel)
        val ids = start(CREATE_ONLY) { store ->
            store.transactional {
                val left = Car.new { name = "left" }
                val right = Car.new { name = "right" }
                Engine.new { name = "base"; car = left }
                SportEngine.new { name = "sport"; car = right }
                Wheel.new { name = "front"; car = left }
                Wheel.new { name = "rear"; car = left }
                Wheel.new { name = "spare"; car = right }
                identitySnapshot()
            }.also { assertAssignments(store, spareCar = "right") }
        }
        // Both independently indexed assignments must be usable immediately on a fresh startup.
        val wheelIndexId = readDisk { session ->
            session.assertPhysicalLinks(spareCar = "right")
            assertNotNull(session.sharedContext.indexManager.getIndex(session, WHEEL_INDEX)).indexId
        }
        start(OPEN_EXISTING) { assertAssignments(it, spareCar = "right") }
        readDisk { session ->
            session.assertPhysicalLinks(spareCar = "right")
            assertNotNull(session.sharedContext.indexManager.getIndex(session, WHEEL_INDEX)).indexId
        }

        install(Car, BareEngine, BareSportEngine, Wheel)
        start(MIGRATE_EXISTING) { store ->
            store.transactional {
                val left = Car.all().toList().single { it.name == "left" }
                Wheel.all().toList().single { it.name == "spare" }.car = left
            }
        }
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(setOf("base", "sport"), BareEngine.all().toList().map { it.name }.toSet())
                val left = Car.all().toList().single { it.name == "left" }
                assertEquals(setOf("front", "rear", "spare"),
                    Wheel.filter { it.car eq left }.toList().map { it.name }.toSet())
            }
        }
        readDisk { session ->
            assertNull(session.schema.getClass("Engine").getProperty("out_$ENGINE_EDGE"))
            assertNotNull(session.schema.getClass("Wheel").getProperty("out_$WHEEL_EDGE"))
            assertEquals(wheelIndexId, assertNotNull(session.sharedContext.indexManager.getIndex(session, WHEEL_INDEX)).indexId)
            assertNull(session.sharedContext.indexManager.getIndex(session, ENGINE_INDEX))
            session.assertWheelEdges(setOf("front", "rear", "spare"), emptySet())
        }

        install(Car, Engine, SportEngine, Wheel)
        start(MIGRATE_EXISTING) { assertAssignments(it, spareCar = "left") }
        start(OPEN_EXISTING) { assertAssignments(it, spareCar = "left") }
        readDisk { session ->
            session.assertPhysicalLinks(spareCar = "left")
            assertEquals(wheelIndexId, assertNotNull(session.sharedContext.indexManager.getIndex(session, WHEEL_INDEX)).indexId)
        }
        // Identity survival rules out a silently recreated vertex or a cross-owner assignment.
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                assertEquals(ids, identitySnapshot())
            }
        }
    }

    private fun identitySnapshot(): Map<String, String> =
        Car.all().toList().associate { "Car:${it.name}" to it.xdId } +
            Engine.all().toList().associate { "Engine:${it.name}" to it.xdId } +
            Wheel.all().toList().associate { "Wheel:${it.name}" to it.xdId }

    private fun assertAssignments(store: TransientEntityStoreImpl, spareCar: String) = store.transactional(readonly = true) {
        val cars = Car.all().toList().associateBy { it.name }
        val left = cars.getValue("left")
        val right = cars.getValue("right")
        assertEquals(setOf("base"), Engine.filter { it.car eq left }.toList().map { it.name }.toSet())
        assertEquals(setOf("sport"), Engine.filter { it.car eq right }.toList().map { it.name }.toSet())
        assertEquals(setOf("sport"), SportEngine.filter { it.car eq right }.toList().map { it.name }.toSet())
        assertEquals(setOf("base", "sport"), Engine.filter { it.car ne null }.toList().map { it.name }.toSet())
        assertEquals(emptyList(), Engine.filter { it.car eq null }.toList())
        assertEquals(if (spareCar == "left") setOf("front", "rear", "spare") else setOf("front", "rear"),
            Wheel.filter { it.car eq left }.toList().map { it.name }.toSet())
        assertEquals(if (spareCar == "right") setOf("spare") else emptySet(),
            Wheel.filter { it.car eq right }.toList().map { it.name }.toSet())
        assertEquals(setOf("front", "rear", "spare"), Wheel.filter { it.car ne null }.toList().map { it.name }.toSet())
    }

    private fun DatabaseSessionEmbedded.assertPhysicalLinks(spareCar: String) {
        val schema = this.schema
        assertNotNull(schema.getClass(ENGINE_EDGE))
        assertNotNull(schema.getClass(WHEEL_EDGE))
        assertNull(schema.getClass("car_link"))
        assertEquals(ENGINE_EDGE, schema.getClass("Engine").getProperty("out_$ENGINE_EDGE")?.linkedClass?.name)
        assertEquals(ENGINE_EDGE, schema.getClass("Car").getProperty("in_$ENGINE_EDGE")?.linkedClass?.name)
        assertEquals(WHEEL_EDGE, schema.getClass("Wheel").getProperty("out_$WHEEL_EDGE")?.linkedClass?.name)
        assertEquals(WHEEL_EDGE, schema.getClass("Car").getProperty("in_$WHEEL_EDGE")?.linkedClass?.name)
        assertNull(schema.getClass("SportEngine").declaredProperties.singleOrNull { it.name == "out_SportEngine__car_link" })
        val manager = sharedContext.indexManager
        val unique = assertNotNull(manager.getIndex(this, ENGINE_INDEX))
        assertEquals("UNIQUE", unique.type)
        assertEquals("Engine", unique.definition.className)
        assertEquals(listOf("out_$ENGINE_EDGE by value"), unique.definition.fieldsToIndex)
        val nonUnique = assertNotNull(manager.getIndex(this, WHEEL_INDEX))
        assertEquals("NOTUNIQUE", nonUnique.type)
        assertEquals("Wheel", nonUnique.definition.className)
        assertEquals(listOf("out_$WHEEL_EDGE by value"), nonUnique.definition.fieldsToIndex)
        val left = row("Car", "left")
        val right = row("Car", "right")
        val base = row("Engine", "base")
        val sport = row("SportEngine", "sport")
        unique.getRids(this, left.identity).use { assertEquals(listOf(base.identity), it.toList()) }
        unique.getRids(this, right.identity).use { assertEquals(listOf(sport.identity), it.toList()) }
        for ((target, expected) in listOf(left to (if (spareCar == "left") setOf("front", "rear", "spare") else setOf("front", "rear")),
            right to (if (spareCar == "right") setOf("spare") else emptySet()))) {
            nonUnique.getRids(this, target.identity).use { hits ->
                assertEquals(expected.map { row("Wheel", it).identity }.toSet(), hits.toList().toSet())
            }
        }
        assertEquals(listOf("base"), left.getVertices(Direction.IN, ENGINE_EDGE).map { it.getProperty<String>("name") })
        assertEquals(listOf("sport"), right.getVertices(Direction.IN, ENGINE_EDGE).map { it.getProperty<String>("name") })
        assertEquals(listOf("left"), base.getVertices(Direction.OUT, ENGINE_EDGE).map { it.getProperty<String>("name") })
        assertEquals(listOf("right"), sport.getVertices(Direction.OUT, ENGINE_EDGE).map { it.getProperty<String>("name") })
        assertWheelEdges(if (spareCar == "left") setOf("front", "rear", "spare") else setOf("front", "rear"),
            if (spareCar == "right") setOf("spare") else emptySet())
    }

    private fun DatabaseSessionEmbedded.assertWheelEdges(leftNames: Set<String>, rightNames: Set<String>) {
        for ((car, expected) in listOf("left" to leftNames, "right" to rightNames)) {
            assertEquals(expected, row("Car", car).getVertices(Direction.IN, WHEEL_EDGE)
                .map { it.getProperty<String>("name") }.toSet())
        }
        for (name in leftNames) {
            assertEquals(listOf("left"), row("Wheel", name).getVertices(Direction.OUT, WHEEL_EDGE)
                .map { it.getProperty<String>("name") })
        }
        for (name in rightNames) {
            assertEquals(listOf("right"), row("Wheel", name).getVertices(Direction.OUT, WHEEL_EDGE)
                .map { it.getProperty<String>("name") })
        }
    }

    private fun DatabaseSessionEmbedded.row(type: String, name: String): VertexEntityImpl =
        activeTransaction.query("select from $type where name = ?", name).use {
            it.vertexStream().iterator().asSequence().single() as VertexEntityImpl
        }

    class Car(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Car>()
        var name by xdRequiredStringProp(indexed = false)
    }

    open class Engine(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Engine>() {
            override val compositeIndices = listOf(listOf(Engine::car))
        }
        var name by xdRequiredStringProp(indexed = false)
        var car: Car? by xdLink0_1(Car)
    }

    class SportEngine(entity: Entity) : Engine(entity) {
        companion object : XdNaturalEntityType<SportEngine>()
    }

    class Wheel(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Wheel>() {
            override val nonUniqueCompositeIndices = listOf(listOf(Wheel::car))
        }
        var name by xdRequiredStringProp(indexed = false)
        var car: Car? by xdLink0_1(Car)
    }

    open class BareEngine(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareEngine>("Engine")
        var name by xdRequiredStringProp(indexed = false)
    }

    class BareSportEngine(entity: Entity) : BareEngine(entity) {
        companion object : XdNaturalEntityType<BareSportEngine>("SportEngine")
    }
}
