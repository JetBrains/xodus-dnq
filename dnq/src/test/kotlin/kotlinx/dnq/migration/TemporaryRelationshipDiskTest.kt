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
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TemporaryRelationshipDiskTest : SchemaEvolutionTestBase() {
    @Test fun temporaryToPermanentMustBeClearedWithoutPurge() = boundary(outbound = true, purge = false)
    @Test fun permanentToTemporaryMustBeClearedWithoutPurge() = boundary(outbound = false, purge = false)
    @Test fun temporaryToPermanentMustBeClearedEvenWithPurge() = boundary(outbound = true, purge = true)
    @Test fun permanentToTemporaryMustBeClearedEvenWithPurge() = boundary(outbound = false, purge = true)

    private fun boundary(outbound: Boolean, purge: Boolean) = isolated {
        install(Permanent)
        val id = start(CREATE_ONLY) { store ->
            store.transactional { Permanent.new { name = "retained"; state = "original" }.xdId }
        }
        val policy = MigrationCleanupPolicy(purgeObsoleteData = purge)
        val scriptId = "temporary-${if (outbound) "outbound" else "inbound"}"
        fun script(clear: Boolean) = MigrationScript(scriptId) {
            val permanent = rows(PERMANENT).single()
            val left = create(TEMPORARY).apply { writeText("name", "left") }
            val right = create(TEMPORARY).apply { writeText("name", "right") }
            left.setLink(peers.forward, right)
            assertEquals(left.localId, right.linkedRow(peers.reverse)?.localId)
            if (outbound) {
                left.setLink(toPermanent, permanent)
                assertEquals(permanent.localId, left.linkedRow(toPermanent)?.localId)
                if (clear) left.setLink(toPermanent, null)
            } else {
                permanent.setLink(toTemporary, left)
                assertEquals(left.localId, permanent.linkedRow(toTemporary)?.localId)
                if (clear) permanent.setLink(toTemporary, null)
            }
            permanent.writeText("state", "changed")
        }
        val unclean = script(clear = false)
        val failure = rejectStart(MIGRATE_EXISTING, listOf(unclean), policy)
        val diagnostic = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString("\n")
        assertTrue("Temporary $TEMPORARY still linked to surviving $PERMANENT" in diagnostic, diagnostic)
        readDisk { session ->
            assertEquals(listOf(scriptId), ScalarMigrationScripts(listOf(unclean)).pendingIds(session))
            session.assertNoTemporaryStorage()
            assertEquals(1L, session.countClass(PERMANENT, false))
            val retained = session.activeTransaction.query("select from $PERMANENT").use {
                it.vertexStream().iterator().asSequence().single()
            }
            assertEquals("original", retained.getProperty<String>("state"))
            assertTrue(retained.getVertices(Direction.OUT, INBOUND_EDGE).none())
        }

        val cleared = script(clear = true)
        start(MIGRATE_EXISTING, listOf(cleared), policy) { store ->
            store.transactional(readonly = true) {
                val retained = Permanent.all().toList().single()
                assertEquals(id, retained.xdId)
                assertEquals("changed", retained.state)
            }
        }
        start(OPEN_EXISTING, listOf(cleared)) { store ->
            store.transactional(readonly = true) {
                val retained = Permanent.all().toList().single()
                assertEquals(id, retained.xdId)
                assertEquals("changed", retained.state)
            }
        }
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(listOf(cleared)).pendingIds(session))
            session.assertNoTemporaryStorage()
            assertEquals(1L, session.countClass(PERMANENT, false))
            val retained = session.activeTransaction.query("select from $PERMANENT").use {
                it.vertexStream().iterator().asSequence().single()
            }
            assertEquals("changed", retained.getProperty<String>("state"))
            assertEquals(emptyList(), retained.getVertices(Direction.OUT, INBOUND_EDGE).toList())
            assertEquals(emptyList(), retained.getVertices(Direction.IN, OUTBOUND_EDGE).toList())
        }
    }

    private fun com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded.assertNoTemporaryStorage() {
        assertNull(schema.getClass(TEMPORARY))
        for (edge in listOf(OUTBOUND_EDGE, INBOUND_EDGE, PEER_EDGE, PEER_BACK_EDGE)) {
            assertNull(schema.getClass(edge), edge)
            assertNull(sharedContext.indexManager.getIndex(this, "${edge}_in_out_unique"), edge)
        }
        assertNull(schema.getClass(PERMANENT).getProperty("out_$INBOUND_EDGE"))
    }

    class Permanent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Permanent>(PERMANENT)
        var name by xdRequiredStringProp(indexed = false)
        var state by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val PERMANENT = "BoundaryPermanent"
        const val TEMPORARY = "BoundaryTemporary"
        const val OUTBOUND_EDGE = "BoundaryTemporary__outbound_link"
        const val INBOUND_EDGE = "BoundaryPermanent__inbound_link"
        const val PEER_EDGE = "BoundaryTemporary__peer_link"
        const val PEER_BACK_EDGE = "BoundaryTemporary__peerBack_link"
        val toPermanent = directed(optionalOne(TEMPORARY, "outbound"), PERMANENT)
        val toTemporary = directed(optionalOne(PERMANENT, "inbound"), TEMPORARY)
        val peers = bidirectional(optionalOne(TEMPORARY, "peer"), optionalOne(TEMPORARY, "peerBack"))
    }
}
