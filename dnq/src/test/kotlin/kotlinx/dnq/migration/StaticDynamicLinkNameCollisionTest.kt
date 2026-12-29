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

import com.jetbrains.youtrackdb.api.DatabaseType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntityStore
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationType
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.initMetaData
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StaticDynamicLinkNameCollisionTest : SchemaEvolutionTestBase() {
    @Test
    fun dynamicCollisionIsRejectedBeforeRegistrationWhileDistinctRawLinksRemainQueryable() = isolated {
        install(Car, Engine, Wheel)
        val store = StaticStoreContainer.init(folder.root, "collision", DatabaseType.MEMORY)
        try {
            initMetaData(kotlinx.dnq.XdModel.hierarchy, store)
            val model = store.modelMetaData as YTDBModelMetaData
            val car = store.transactional {
                val car = Car.new { name = "car" }
                Engine.new { name = "engine"; this.car = car }
                Wheel.new { name = "wheel" }
                car
            }
            val before = StaticStoreContainer.dbProvider!!.withSession { session ->
                session.schema.classes.map { it.name }.toSet()
            }

            val forward = assertFailsWith<IllegalArgumentException> {
                model.dynamic("Wheel", "Car", "car", null, AssociationType.Directed)
            }
            assertTrue(forward.message.orEmpty().contains("Wheel.car"))
            val reverse = assertFailsWith<IllegalArgumentException> {
                model.dynamic("Wheel", "Car", "spare", "car", AssociationType.Undirected)
            }
            assertTrue(reverse.message.orEmpty().contains("Car.car"))
            assertFailsWith<IllegalArgumentException> {
                model.dynamic("Wheel", "Car", "Engine__car", null, AssociationType.Directed)
            }
            assertTrue(!model.hasAssociation("Wheel", "Car", "Engine__car"))
            assertTrue(!model.hasAssociation("Wheel", "Car", "car"))
            assertTrue(!model.hasAssociation("Wheel", "Car", "spare"))
            val metadata = checkNotNull(model.getEntityMetaData("Wheel"))
            assertNull(metadata.getAssociationEndMetaData("car"))
            assertNull(metadata.getAssociationEndMetaData("spare"))
            assertEquals(before, StaticStoreContainer.dbProvider!!.withSession { session ->
                session.schema.classes.map { it.name }.toSet()
            })

            model.dynamic("Wheel", "Car", "spare", "wheels", AssociationType.Undirected)
            store.transactional {
                val wheel = Wheel.all().toList().single()
                wheel.entity.addLink("spare", car.entity)
                car.entity.addLink("wheels", wheel.entity)
            }
            store.transactional(readonly = true) {
                val wheel = Wheel.all().toList().single()
                assertEquals(listOf(car.entity), wheel.entity.getLinks("spare").toList())
                assertEquals(listOf(wheel.entity), car.entity.getLinks("wheels").toList())
                assertEquals(listOf("engine"), Engine.filter { it.car eq car }.toList().map { it.name })
                assertEquals(listOf("spare"), wheel.entity.getLinkNames())
                val persistent = store.persistentStore as YTDBEntityStore
                fun targets(from: Entity, block: GremlinBlock) =
                    YTDBEntityIterable.query(persistent, GremlinQuery.ByIds(listOf((from.id as YTDBEntityId).asOId()))
                        .then(block)).map { it.id }
                val engine = Engine.all().toList().single()
                assertEquals(listOf(car.entity.id), targets(engine.entity, GremlinBlock.OutLink("car")))
                assertEquals(listOf(engine.entity.id), targets(car.entity, GremlinBlock.InLink("car")))
                assertEquals(listOf(car.entity.id), targets(wheel.entity, GremlinBlock.OutLink("spare")))
                assertEquals(listOf(wheel.entity.id), targets(car.entity, GremlinBlock.InLink("spare")))
            }
        } finally {
            store.close()
            StaticStoreContainer.dbProvider?.close()
            StaticStoreContainer.db?.close()
        }
    }

    private fun YTDBModelMetaData.dynamic(
        source: String, target: String, name: String, opposite: String?, type: AssociationType
    ) = addAssociation(
        source, target, type, name, AssociationEndCardinality._0_n,
        false, false, false, false, opposite, AssociationEndCardinality._0_n,
        false, false, false, false
    )

    class Car(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Car>()
        var name by xdRequiredStringProp(indexed = false)
    }

    class Engine(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Engine>()
        var name by xdRequiredStringProp(indexed = false)
        var car: Car? by xdLink0_1(Car)
    }

    class Wheel(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Wheel>()
        var name by xdRequiredStringProp(indexed = false)
    }
}
