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
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.EntityMetaDataImpl
import jetbrains.exodus.query.metadata.assertRuntimeTargets
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.util.prepareRuntimeModel
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class ModelRuntimePreparationDiskTest {
    @Test
    fun preservesCommittedStateAcrossLifecycleAndReopen() = withPreparationHierarchy {
        XdModel.registerNode(DiskChild)
        XdModel.registerNode(DiskMissing)
        val root = Path.of(requireNotNull(System.getProperty("dnq.preparation.fixtureRoot")))
        val checkout = generateSequence(Path.of("").toRealPath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("settings.gradle")) }
        require(root.isAbsolute && root == root.toRealPath() && !root.startsWith(checkout))
        val owned = Files.createTempDirectory(root, "preparation-")
        val params = YTDBDatabaseParams.builder().withDatabasePath(owned.toString())
            .withDatabaseName("preparation").withDatabaseType(DatabaseType.DISK)
            .withAppUser("admin", "password").withCallFsync(true).build()
        var open = false
        var failure: Throwable? = null
        fun <T> manage(block: (YouTrackDBImpl) -> T): T {
            open = true
            val manager = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
            var primary: Throwable? = null
            try {
                return block(manager)
            } catch (t: Throwable) {
                primary = t
                throw t
            } finally {
                try {
                    manager.close()
                    open = false
                } catch (t: Throwable) {
                    primary?.addSuppressed(t) ?: throw t
                }
            }
        }

        try {
            val baseline = manage { manager ->
                manager.create("preparation", DatabaseType.DISK, params.youTrackDBConfig, "admin", "password", "admin")
                manager.open("preparation", "admin", "password").use { it.seed() }
                val before = manager.snapshot()
                before.assertSeed()
                fun checkState(phase: String) = assertEquals(before, manager.snapshot(), phase)

                val firstCapture = XdModel.captureModelDeclarations()
                checkState("first capture")
                val first = firstCapture.prepareRuntimeModel()
                val parent = mapOf("value" to "INTEGER true true", "expected" to "STRING true true",
                    "localEntityId" to "LONG true true")
                assertRuntimeTargets(first, mapOf("DiskParent" to parent, "DiskChild" to parent,
                    "DiskMissing" to mapOf("localEntityId" to "LONG true true")))
                val prepared = first.prepare()
                fun checkEnd(present: Boolean) {
                    for (name in listOf("DiskParent", "DiskChild")) {
                        val end = first.getEntityMetaData(name)!!.getAssociationEndMetaData("historical")
                        assertEquals(present, end != null, name)
                        if (end != null) assertEquals("DiskParent", end.oppositeEntityMetaData.type)
                    }
                }
                checkEnd(true)
                checkState("prepared")
                first.init()
                val initialized = first.prepare()
                assertNotSame(prepared, initialized)
                checkEnd(true)
                checkState("init")
                first.addEntityMetaData(EntityMetaDataImpl().apply { type = "DiskProbe" })
                assertNotSame(initialized, first.prepare())
                assertTrue(first.prepare().containsKey("DiskProbe"))
                checkEnd(true)
                checkState("invalidate and reprepare")
                first.removeAssociation("DiskParent", "historical")
                checkEnd(false)
                checkState("canonical removal")
                first.init()
                checkEnd(false)
                checkState("rebuild after removal")
                val secondCapture = XdModel.captureModelDeclarations()
                checkState("second capture")
                val second = secondCapture.prepareRuntimeModel()
                assertNotSame(first, second)
                assertNotNull(second.getEntityMetaData("DiskChild")!!.getAssociationEndMetaData("historical"))
                assertFalse(second.prepare().containsKey("DiskProbe"))
                checkState("second preparation")
                before
            }
            manage { manager ->
                assertEquals(baseline, manager.snapshot(), "fresh manager, existing database")
            }
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            try {
                check(!open) { "Cannot confirm manager closure for $owned" }
                Files.walk(owned).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
            } catch (t: Throwable) {
                val residue = IllegalStateException("Fixture may remain at $owned", t)
                failure?.addSuppressed(residue) ?: throw residue
            }
        }
    }

    private fun DatabaseSessionEmbedded.seed() {
        withTx { s ->
            val parent = s.schema.createVertexClass("DiskParent")
            parent.setCustom("classId", "17")
            parent.createProperty("value", EngineType.STRING)
            parent.createProperty("extra", EngineType.STRING)
            parent.createProperty("out_historical_link", EngineType.LINKBAG)
            parent.createProperty("in_historical_link", EngineType.LINKBAG)
            s.createEdgeClass("historical_link").createProperty("payload", EngineType.STRING)
            parent.createIndex("retainedIndex", "NOTUNIQUE", "extra")
        }
        withTx { s ->
            s.newVertex("DiskParent").apply {
                setProperty("value", "retained")
                setProperty("extra", "indexed")
            }
        }
        val sequence = metadata.sequenceLibrary.createSequence("HISTORICAL", DBSequence.SEQUENCE_TYPE.ORDERED,
            DBSequence.CreateParams().setStart(41).setIncrement(7))
        assertEquals(48L, sequence.next(this))
    }

    private fun YouTrackDBImpl.snapshot(): Evidence = open("preparation", "admin", "password").use { s ->
        assertNull(s.activeTransactionOrNull)
        s.beginReadOnly()
        try {
            val definitions = buildList {
                for (c in s.schema.classes.sortedBy { it.name }) {
                    add("class:${c.name}:${c.superClassesNames}:${c.isAbstract}:${c.getCustom("classId")}")
                    for (p in c.declaredProperties.sortedBy { it.name }) {
                        add("property:${c.name}:${p.name}:${p.type}:${p.linkedType}:${p.linkedClass?.name}:${p.isMandatory}:${p.isNotNull}:${p.min}:${p.max}")
                    }
                    for (i in (c as SchemaClassInternal).indexesInternal.sortedBy { it.name }) {
                        add("index:${i.name}:${i.type}:${i.definition?.properties}:${i.definition?.types?.toList()}")
                    }
                }
            }
            val index = requireNotNull(s.sharedContext.indexManager.getIndex(s, "retainedIndex"))
            Evidence(definitions, s.metadata.sequenceLibrary.sequenceNames.sorted(),
                s.raw("DiskParent", listOf("value", "extra")),
                s.raw("OSequence", listOf("name", "type", "start", "incr", "value", "lvalue", "otype", "recycle")),
                index.getRids(s, "indexed").use { it.map { rid -> rid.toString() }.sorted().toList() })
        } finally {
            s.activeTransactionOrNull?.rollback()
        }
    }

    private fun DatabaseSessionEmbedded.raw(className: String, fields: List<String>): List<List<String?>> =
        query("select @rid as rid, @version as version, ${fields.joinToString { "`$it`" }} from $className order by @rid").use {
            it.toList().map { row -> (listOf("rid", "version") + fields).map { field ->
                row.getProperty<Any>(field)?.toString()
            } }
        }

    private data class Evidence(
        val definitions: List<String>, val roster: List<String>, val rows: List<List<String?>>,
        val sequences: List<List<String?>>, val indexedRids: List<String>
    ) {
        fun assertSeed() {
            assertTrue("class:DiskParent:[V]:false:17" in definitions)
            assertTrue("class:historical_link:[E]:false:null" in definitions)
            assertTrue("property:historical_link:payload:STRING:null:null:false:false:null:null" in definitions)
            assertTrue("property:DiskParent:value:STRING:null:null:false:false:null:null" in definitions)
            assertTrue("property:DiskParent:extra:STRING:null:null:false:false:null:null" in definitions)
            for (name in listOf("out_historical_link", "in_historical_link")) {
                assertTrue("property:DiskParent:$name:LINKBAG:null:null:false:false:null:null" in definitions)
            }
            assertTrue("index:retainedIndex:NOTUNIQUE:[extra]:[STRING]" in definitions)
            assertFalse(definitions.any { it.startsWith("class:DiskMissing:") || it.startsWith("class:DiskChild:") ||
                it.startsWith("property:DiskParent:expected:") || it.startsWith("property:DiskParent:localEntityId:") ||
                it.startsWith("index:DiskParent_") })
            val row = rows.single()
            val sequence = sequences.single()
            assertEquals(listOf("retained", "indexed"), row.drop(2))
            assertEquals(listOf("HISTORICAL"), roster)
            assertEquals(listOf("HISTORICAL", "ORDERED", "41", "7", "48"), sequence.subList(2, 7))
            assertNotNull(row[0])
            assertNotNull(sequence[0])
            assertTrue(assertNotNull(row[1]).toInt() >= 0)
            assertTrue(assertNotNull(sequence[1]).toInt() >= 0)
            assertEquals(listOf(row[0]), indexedRids)
        }
    }

    abstract class DiskParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DiskParent>(storeContainer = PreparationNoStore) {
            override fun initEntityType(): Unit = error("Bootstrap")
        }
        val value by xdRequiredIntProp()
        val expected by xdRequiredStringProp()
        val historical by xdLink0_1(DiskParent)
    }

    class DiskChild(entity: Entity) : DiskParent(entity) {
        companion object : XdNaturalEntityType<DiskChild>(storeContainer = PreparationNoStore)
    }

    class DiskMissing(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DiskMissing>(storeContainer = PreparationNoStore)
    }
}
