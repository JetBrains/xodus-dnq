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
package kotlinx.dnq

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.migration.RETIRED_BAG
import kotlinx.dnq.migration.directed
import kotlinx.dnq.migration.optionalOne
import kotlinx.dnq.migration.requiredOne
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.migration.historicalDisk
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.bag
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

class HistoricalEdgeOnlyOperationsDiskTest {
    @Rule @JvmField val disk = historicalDisk()
    private val capture = candidateCapture(listOf(
        TypeDeclaration("Issue", false, emptyList(), NATURAL),
        TypeDeclaration("Owner", false, emptyList(), NATURAL),
    ))
    private val reviewer = directed(optionalOne("Issue", "reviewer"), "Owner")
    private val label = "Issue__reviewer_link"

    @Test fun absentTypedDirectionIsLazyAndRollbackCanRetry() {
        val params = params()
        val ids = open(params, create = true) {
            begin().also { tx ->
                schema.createVertexClass("Issue")
                schema.createVertexClass("Owner")
                tx.commit()
            }
            begin().let { tx ->
                val rows = listOf(newVertex("Issue"), newVertex("Owner")).map { it as VertexEntityImpl }
                tx.commit()
                rows.map { it.identity.key() }
            }
        }
        open(params) {
            val scope = committed { RelationshipPlan.create(capture).acquireOriginal(this) }
            repeat(2) { attempt ->
                val tx = begin()
                val source = load(ids[0]); val target = load(ids[1])
                val operations = scope.open(this)
                assertNull(operations.linkedRow(reviewer, source))
                operations.setLink(reviewer, source, null)
                assertNull(schema.getClass(label))
                assertTrue(scope.createdHistoricalEdges.isEmpty())
                operations.setLink(reviewer, source, target)
                assertEquals(setOf(label), scope.createdHistoricalEdges)
                assertSame(target, operations.linkedRow(reviewer, source))
                assertNull(schema.getClass("Issue").getProperty("out_$label"))
                assertNull(schema.getClass("Owner").getProperty("in_$label"))
                assertEquals("one", schema.getClass(label).getCustom(RETIRED_BAG))
                operations.finish()
                if (attempt == 0) tx.rollback() else tx.commit()
            }
        }
        open(params) {
            committed {
                val scope = RelationshipPlan.create(capture).acquireOriginal(this)
                val operations = scope.open(this)
                val source = load(ids[0]); val target = load(ids[1])
                assertSame(target, operations.linkedRow(reviewer, source))
                assertNotNull(source.bag("out_$label"))
                assertNull(schema.getClass("Issue").getProperty("out_$label"))
            }
        }
    }

    @Test fun absentManyRemoveIsLazyAndFirstAddInstallsManyWidth() {
        val params = params()
        open(params, create = true) {
            begin().also { tx ->
                schema.createVertexClass("Issue")
                schema.createVertexClass("Owner")
                tx.commit()
            }
            val ids = begin().let { tx ->
                val rows = listOf(newVertex("Issue"), newVertex("Owner")).map { it as VertexEntityImpl }
                tx.commit()
                rows.map { it.identity.key() }
            }
            val many = directed(zeroOrMany("Issue", "watchers"), "Owner")
            val scope = committed { RelationshipPlan.create(capture).acquireOriginal(this) }
            begin().let { tx ->
                val source = load(ids[0]); val target = load(ids[1])
                val operations = scope.open(this)
                assertEquals(emptyList(), operations.linkedRows(many, source))
                operations.removeLink(many, source, target)
                assertNull(schema.getClass("Issue__watchers_link"))
                operations.addLink(many, source, target)
                assertEquals(listOf(target), operations.linkedRows(many, source))
                assertEquals("many", schema.getClass("Issue__watchers_link").getCustom(RETIRED_BAG))
                operations.removeLink(many, source, target)
                assertEquals(emptyList(), operations.linkedRows(many, source))
                operations.finish()
                tx.commit()
            }
        }
    }

    @Test fun requiredAbsentReadFailsWithoutInstallingAnything() {
        val params = params()
        open(params, create = true) {
            begin().also { tx ->
                schema.createVertexClass("Issue")
                schema.createVertexClass("Owner")
                tx.commit()
            }
            val id = begin().let { tx ->
                val row = newVertex("Issue") as VertexEntityImpl
                tx.commit()
                row.identity.key()
            }
            val scope = committed { RelationshipPlan.create(capture).acquireOriginal(this) }
            begin().let { tx ->
                val operations = scope.open(this)
                val required = directed(requiredOne("Issue", "reviewer"), "Owner")
                assertFailsWith<IllegalStateException> {
                    operations.linkedRow(required, load(id))
                }
                assertNull(schema.getClass(label))
                tx.rollback()
            }
        }
    }

    @Test fun retainedUndeclaredBagReadsAndMovesButWrongShapeRefuses() {
        val params = params()
        val ids = open(params, create = true) {
            begin().also { tx ->
                schema.createVertexClass("Issue")
                schema.createVertexClass("Owner")
                val edge = schema.createClass(label, schema.getClass("E"))
                edge.createProperty("out", LINK,
                    schema.getClass("Issue"))
                edge.createProperty("in", LINK,
                    schema.getClass("Owner"))
                edge.createIndex(jetbrains.exodus.query.metadata.legacyIndexName(label, listOf("in", "out"), true),
                    com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.UNIQUE, "in", "out")
                edge.setCustom(RETIRED_BAG, "one")
                tx.commit()
            }
            begin().let { tx ->
                val rows = listOf(newVertex("Issue"), newVertex("Owner"), newVertex("Owner"))
                    .map { it as VertexEntityImpl }
                rows[0].addEdge(rows[1], label)
                tx.commit()
                rows.map { it.identity.key() }
            }
        }
        open(params) {
            val scope = committed { RelationshipPlan.create(capture).acquireOriginal(this) }
            begin().let { tx ->
                val operations = scope.open(this)
                val source = load(ids[0]); val old = load(ids[1]); val replacement = load(ids[2])
                assertSame(old, operations.linkedRow(reviewer, source))
                operations.setLink(reviewer, source, replacement)
                assertSame(replacement, operations.linkedRow(reviewer, source))
                assertTrue(scope.createdHistoricalEdges.isEmpty())
                operations.finish()
                tx.commit()
            }
            committed {
                val operations = RelationshipPlan.create(capture).acquireOriginal(this).open(this)
                assertSame(load(ids[2]), operations.linkedRow(reviewer, load(ids[0])))
            }
            begin().let { tx ->
                val bag = schema.getClass("Issue").createProperty("out_$label",
                    com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG)
                bag.setLinkedClass(schema.getClass(label))
                bag.setMin("0")
                bag.setMax("1")
                tx.commit()
            }
            committed {
                val operations = RelationshipPlan.create(capture).acquireOriginal(this).open(this)
                assertSame(load(ids[2]), operations.linkedRow(reviewer, load(ids[0])))
                assertNull(schema.getClass("Owner").getProperty("in_$label"))
            }
            begin().let { tx ->
                schema.getClass(label).setCustom(RETIRED_BAG, "many")
                tx.commit()
            }
            committed {
                val operations = RelationshipPlan.create(capture).acquireOriginal(this).open(this)
                assertFailsWith<IllegalStateException> {
                    operations.linkedRow(reviewer, load(ids[0]))
                }
            }
        }
    }

    @Test fun caseVariantAndPartialLayoutsDoNotAutoInstall() {
        for (partial in listOf(false, true)) {
            val params = params()
            open(params, create = true) {
                begin().also { tx ->
                    schema.createVertexClass("Issue")
                    schema.createVertexClass("Owner")
                    if (partial) schema.getClass("Issue").createProperty("out_$label",
                        com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG,
                        schema.getClass(label) ?: schema.getClass("Owner"))
                    else schema.createClass("Issue__Reviewer_link", schema.getClass("E"))
                    tx.commit()
                }
                val id = begin().let { tx ->
                    val row = newVertex("Issue") as VertexEntityImpl
                    tx.commit()
                    row.identity.key()
                }
                val scope = committed { RelationshipPlan.create(capture).acquireOriginal(this) }
                begin().let { tx ->
                    val operations = scope.open(this)
                    assertFails { operations.linkedRow(reviewer, load(id)) }
                    assertTrue(scope.createdHistoricalEdges.isEmpty())
                    tx.rollback()
                }
            }
        }
    }

    @Test fun incorrectTypedEndpointCannotMasqueradeAsRetiredEdge() {
        val params = params()
        open(params, create = true) {
            begin().also { tx ->
                schema.createVertexClass("Issue")
                schema.createVertexClass("Owner")
                val edge = schema.createClass(label, schema.getClass("E"))
                edge.createProperty("out", LINK, schema.getClass("Owner"))
                edge.createProperty("in", LINK, schema.getClass("Issue"))
                edge.createIndex(jetbrains.exodus.query.metadata.legacyIndexName(label, listOf("in", "out"), true),
                    com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE.UNIQUE, "in", "out")
                edge.setCustom(RETIRED_BAG, "one")
                tx.commit()
            }
            val id = begin().let { tx ->
                val row = newVertex("Issue") as VertexEntityImpl
                tx.commit()
                row.identity.key()
            }
            val scope = committed { RelationshipPlan.create(capture).acquireOriginal(this) }
            begin().let { tx ->
                val operations = scope.open(this)
                assertFails { operations.linkedRow(reviewer, load(id)) }
                tx.rollback()
            }
        }
    }

    private data class Id(val collection: Int, val position: Long)
    private fun RID.key() = Id(collectionId, collectionPosition)
    private fun DatabaseSessionEmbedded.load(id: Id) = activeTransaction.loadVertex(
        RecordId(id.collection, id.position)) as VertexEntityImpl
    private inline fun <T> DatabaseSessionEmbedded.committed(action: DatabaseSessionEmbedded.() -> T): T {
        begin()
        try { return action() } finally { activeTransaction.rollback() }
    }
    private fun params() = YTDBDatabaseParams.builder().withDatabasePath(disk.newFolder().path)
        .withDatabaseName("historicalEdges").withDatabaseType(DISK).withAppUser("admin", "password")
        .withCallFsync(true).build()
    private fun <T> open(params: YTDBDatabaseParams, create: Boolean = false,
        action: DatabaseSessionEmbedded.() -> T): T = (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { manager ->
        if (create) manager.create("historicalEdges", DISK, params.youTrackDBConfig, "admin", "password", "admin")
        manager.open("historicalEdges", "admin", "password").use(action)
    }
}
