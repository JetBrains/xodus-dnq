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
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ScriptCreationDiskTest : SchemaEvolutionTestBase() {
    private val ownership = link("CreationChild", "owner") opposite links("CreationPeer", "children")
    private val owner = ownership.left
    private val children = ownership.right

    @Test
    fun createsPopulatedRootAndNewChildAcrossScriptsAndContinuesOrdinaryAllocation() = isolated {
        install(Root, PeerV1)
        start(CREATE_ONLY) { store ->
            store.transactional {
                Root.new { code = "seed-a" }
                Root.new { code = "seed-b" }
                PeerV1.new { code = "existing" }
            }
        }
        val original = readDisk { it.ids("CreationRoot") }
        assertEquals(setOf("seed-a", "seed-b"), original.keys)
        install(Root, Child, PeerV2)

        val first = MigrationScript("create-roots-and-child") {
            val visited = mutableSetOf<Long>()
            for (row in query("CreationRoot", polymorphic = false)) {
                assertTrue(visited.add(row.localId), "Repeated row while inserting into the scanned class")
                assertTrue(visited.size <= original.size + 2, "Creation must not produce an unbounded scan")
                if (row.getStringNotNull("code").startsWith("seed-")) {
                    create("CreationRoot").setString("code", "script-${row.getStringNotNull("code")}")
                }
            }
            assertEquals(original.values.toSet(), visited)
            val child = create("CreationChild")
            child.setString("code", "direct")
            child.setLink(owner, query("CreationPeer").single())
            val peer = create("CreationPeer")
            peer.setString("code", "pending")
        }
        val second = MigrationScript("observe-and-create-inverse") {
            assertEquals(setOf("seed-a", "seed-b", "script-seed-a", "script-seed-b"),
                query("CreationRoot", polymorphic = false).map { it.getStringNotNull("code") }.toSet())
            val direct = query("CreationChild").single()
            assertEquals("existing", assertNotNull(direct.getLink(owner)).getStringNotNull("code"))
            val existing = query("CreationPeer").single { it.getStringNotNull("code") == "existing" }
            assertEquals(listOf("direct"), existing.getLinks(children).map { it.getStringNotNull("code") })
            val pending = query("CreationPeer").single { it.getStringNotNull("code") == "pending" }
            val inverse = create("CreationChild")
            inverse.setString("code", "inverse")
            pending.addLink(children, inverse)
            assertEquals("pending", assertNotNull(inverse.getLink(owner)).getStringNotNull("code"))
        }
        var ordinaryId = -1L
        repeat(2) { opening ->
            start(if (opening == 0) MIGRATE_EXISTING else OPEN_EXISTING, listOf(first, second)) { store ->
                store.transactional {
                    assertEquals(setOf("direct", "inverse"), Child.all().toList().map { it.code }.toSet())
                    assertEquals(mapOf("direct" to "existing", "inverse" to "pending"),
                        Child.all().toList().associate { it.code to it.owner.code })
                    assertEquals(mapOf("existing" to listOf("direct"), "pending" to listOf("inverse")),
                        PeerV2.all().toList().associate { it.code to it.children.toList().map { child -> child.code } })
                    if (opening == 0) Root.new { code = "ordinary" }
                }
            }
            if (opening == 0) {
                val scripted = readDisk { it.ids("CreationRoot") }
                ordinaryId = scripted.getValue("ordinary")
                assertTrue(ordinaryId > scripted.getValue("script-seed-a"))
                assertTrue(ordinaryId > scripted.getValue("script-seed-b"))
                assertTrue(scripted.getValue("script-seed-a") > original.values.max())
                assertTrue(scripted.getValue("script-seed-b") > original.values.max())
                assertEquals(original, scripted.filterKeys { it.startsWith("seed-") })
            }
        }
        start(OPEN_EXISTING, listOf(first, second)) { store ->
            store.transactional {
                Child.new {
                    code = "ordinary-child"
                    owner = PeerV2.all().toList().single { it.code == "existing" }
                }
            }
        }
        start(OPEN_EXISTING, listOf(first, second)) { store ->
            store.transactional(readonly = true) {
                assertEquals(setOf("direct", "inverse", "ordinary-child"),
                    Child.all().toList().map { it.code }.toSet())
            }
        }
        readDisk { session ->
            val roots = session.ids("CreationRoot")
            assertEquals(ordinaryId, roots.getValue("ordinary"))
            assertEquals(roots.values.size, roots.values.toSet().size)
            val childrenIds = session.ids("CreationChild")
            assertEquals(setOf("direct", "inverse", "ordinary-child"), childrenIds.keys)
            assertTrue(childrenIds.getValue("ordinary-child") > childrenIds.getValue("direct"))
            assertTrue(childrenIds.getValue("ordinary-child") > childrenIds.getValue("inverse"))
            assertEquals(childrenIds.values.size, childrenIds.values.toSet().size)
            assertEquals(emptyList(), ScalarMigrationScripts(listOf(first, second)).pendingIds(session))
        }
    }

    @Test
    fun failedCreationRollsBackAndRetryPersistsMandatoryScalarAndRelationship() = isolated {
        install(Root, PeerV1)
        start(CREATE_ONLY) { store -> store.transactional { PeerV1.new { code = "existing" } } }
        install(Root, Child, PeerV2)
        val incomplete = MigrationScript("create-required") {
            create("CreationRoot").setString("code", "uncommitted")
            create("CreationChild").setLink(owner, query("CreationPeer").single())
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(incomplete))
        assertTrue("CreationChild.code" in failure.message.orEmpty(), "$failure")
        readDisk { session ->
            assertTrue(session.ids("CreationRoot").isEmpty())
            assertTrue(session.ids("CreationChild").isEmpty())
            assertEquals(listOf("create-required"), ScalarMigrationScripts(listOf(incomplete)).pendingIds(session))
        }
        val missingOwner = MigrationScript("create-required") {
            create("CreationChild").setString("code", "orphan")
        }
        val missing = rejectStart(OPEN_EXISTING, listOf(missingOwner))
        assertTrue("owner" in missing.message.orEmpty(), "$missing")
        readDisk { assertTrue(it.ids("CreationChild").isEmpty()) }
        val repaired = MigrationScript("create-required") {
            create("CreationRoot").setString("code", "committed")
            val child = create("CreationChild")
            child.setString("code", "complete")
            child.setLink(owner, query("CreationPeer").single())
        }
        repeat(2) {
            start(OPEN_EXISTING, listOf(repaired)) { store ->
                store.transactional(readonly = true) {
                    assertEquals(setOf("committed", "complete"), Root.all().toList().map { it.code }.toSet())
                    assertEquals("existing", Child.all().toList().single().owner.code)
                }
            }
        }
        readDisk { session ->
            assertEquals(setOf("committed"), session.ids("CreationRoot").keys)
            assertEquals(setOf("complete"), session.ids("CreationChild").keys)
            assertTrue(ScalarMigrationScripts(listOf(repaired)).pendingIds(session).isEmpty())
        }
    }

    @Test
    fun rejectsAbstractInvalidAndReservedCreationTypesWithoutPersistingRows() = isolated {
        install(Root, AbstractRoot, PeerV1)
        start(CREATE_ONLY) { }
        for (type in listOf("CreationAbstractRoot", "bad/type", "creationroot", "V", ScalarMigrationScripts.HISTORY_CLASS)) {
            val script = MigrationScript("invalid-$type") { create(type) }
            rejectStart(OPEN_EXISTING, listOf(script))
            readDisk { session ->
                assertTrue(session.ids("CreationRoot").isEmpty())
                assertEquals(listOf(script.id), ScalarMigrationScripts(listOf(script)).pendingIds(session))
            }
        }
    }

    private fun DatabaseSessionEmbedded.ids(type: String): Map<String, Long> {
        if (schema.getClass(type) == null) return emptyMap()
        return activeTransaction.query("select from $type").use { result ->
            result.toList().filter { it.asEntity().schemaClassName == type }.associate { row ->
                assertNotNull(row.getProperty<String>("code")) to
                    assertNotNull(row.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME))
            }
        }
    }

    open class Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Root>("CreationRoot")
        var code by xdRequiredStringProp(indexed = false)
    }

    class Child(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<Child>("CreationChild")
        var owner: PeerV2 by xdLink1(PeerV2::children)
    }

    abstract class AbstractRoot(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<AbstractRoot>("CreationAbstractRoot")
    }

    class PeerV1(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PeerV1>("CreationPeer")
        var code by xdRequiredStringProp(indexed = false)
    }

    class PeerV2(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PeerV2>("CreationPeer")
        var code by xdRequiredStringProp(indexed = false)
        val children: XdMutableQuery<Child> by xdLink0_N(Child::owner)
    }
}
