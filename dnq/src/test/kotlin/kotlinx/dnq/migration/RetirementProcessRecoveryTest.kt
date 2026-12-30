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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.record.impl.RecordBytes
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobHashProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.blobSizeProperty
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.legacyIndexName
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.util.CHILD_TO_PARENT_FIELD
import kotlinx.dnq.util.PARENT_TO_CHILD_FIELD
import kotlinx.dnq.util.bag
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetirementProcessRecoveryTest : SchemaEvolutionTestBase() {
    class Before(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Before>(KEEPER)
        var name by xdRequiredStringProp(indexed = false)
        var legacy by xdRequiredStringProp(indexed = false)
        var body by xdBlobStringProp()
        var active by xdLink1(AnchorBefore)
        var retired by xdLink1(AnchorBefore)
        var parent: AnchorBefore by xdParent(AnchorBefore::children)
    }

    class After(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<After>(KEEPER)
        var name by xdRequiredStringProp(indexed = true)
        var active by xdLink1(Anchor)
    }

    class AnchorBefore(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<AnchorBefore>(ANCHOR)
        var name by xdRequiredStringProp(indexed = true)
        val children: XdMutableQuery<Before> by xdChildren0_N(Before::parent)
    }

    class Anchor(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Anchor>(ANCHOR)
        var name by xdRequiredStringProp(indexed = true)
    }

    class Retired(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Retired>(RETIRED_TYPE)
        var name by xdRequiredStringProp(indexed = true)
    }

    class Added(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Added>(ADDED)
    }

    private enum class Stop(val exit: Int) {
        SEQUENCES(81), SCALAR(82), GENERATED_SIZE(83), GENERATED_ROLE(84), OUTGOING_BAG(85),
        BEFORE_CLASS(86), AFTER_CLASS(87), AFTER_PURGE(88),
    }

    @Test
    fun reusesCommittedSequencePreparationWithoutAllocatingAClassOrReplayingOnOpen() = isolated {
        val before = seed()
        crash(Stop.SEQUENCES)
        readDisk { db ->
            assertEquals(before.classes, db.schema.classes.map { it.name }.toSet())
            assertEquals(before.indexes, db.indexes())
            assertEquals(before.counters + (localEntityIdSequenceName(ADDED) to -1L), db.counters())
            assertEquals("before", db.vertex(KEEPER).getProperty<String>("name"))
            db.assertHistory(pending = true, awaitingIndex = false)
        }
        install(After, Anchor, Added)
        start(MIGRATE_EXISTING, listOf(update())) {}
        verifyRecovered(before, purged = false)
    }

    @Test
    fun resumesEveryRetirementBoundaryWithTheSameReleaseAndNoReplay() = isolated {
        val before = seed()

        crash(Stop.SCALAR)
        readDisk { db ->
            val cls = db.schema.getClass(KEEPER)
            assertNull(cls.getProperty("legacy"))
            assertNotNull(cls.getProperty(BODY_SIZE))
            assertNotNull(cls.getProperty(BODY_HASH))
            db.assertCheckpoint(before, purged = false)
        }
        crash(Stop.GENERATED_SIZE)
        readDisk { db ->
            val cls = db.schema.getClass(KEEPER)
            assertNull(cls.getProperty(BODY_SIZE))
            assertNotNull(cls.getProperty(BODY_HASH))
            assertNotNull(cls.getProperty("body"))
            db.assertCheckpoint(before, purged = false)
        }
        crash(Stop.GENERATED_ROLE)
        readDisk { db ->
            val cls = db.schema.getClass(KEEPER)
            assertNull(cls.getProperty(PARENT_TO_CHILD_FIELD))
            assertNotNull(cls.getProperty(CHILD_TO_PARENT_FIELD))
            db.assertCheckpoint(before, purged = false)
        }
        crash(Stop.OUTGOING_BAG)
        readDisk { db ->
            assertNull(db.schema.getClass(KEEPER).getProperty("out_$RETIRED_EDGE"))
            assertNotNull(db.schema.getClass(ANCHOR).getProperty("in_$RETIRED_EDGE"))
            val edge = db.schema.getClass(RETIRED_EDGE)
            assertEquals("one", edge.getCustom(RETIRED_BAG))
            assertEquals(before.indexes.getValue(edgeIndex(RETIRED_EDGE)), db.indexes().getValue(edgeIndex(RETIRED_EDGE)))
            db.assertCheckpoint(before, purged = false)
        }
        crash(Stop.BEFORE_CLASS)
        readDisk { db ->
            assertEquals(0L, db.countClass(RETIRED_TYPE, false))
            assertEquals(before.indexes.getValue(localIndex(RETIRED_TYPE)), db.indexes().getValue(localIndex(RETIRED_TYPE)))
            assertEquals(before.counters.getValue(localEntityIdSequenceName(RETIRED_TYPE)),
                db.counters().getValue(localEntityIdSequenceName(RETIRED_TYPE)))
            assertNull(db.schema.getClass(ANCHOR).getProperty("in_$RETIRED_EDGE"))
            db.assertCheckpoint(before, purged = false)
        }
        crash(Stop.AFTER_CLASS)
        readDisk { db ->
            assertNull(db.schema.getClass(RETIRED_TYPE))
            assertFalse(localIndex(RETIRED_TYPE) in db.indexes())
            assertFalse(localEntityIdSequenceName(RETIRED_TYPE) in db.counters())
            db.assertCheckpoint(before, purged = false)
        }

        install(After, Anchor, Added)
        start(MIGRATE_EXISTING, listOf(noReplay())) {}
        verifyRecovered(before, purged = false)
    }

    @Test
    fun resumesAfterDestructivePurgeBeforeTheFirstIndexWithoutReplayingScripts() = isolated {
        val before = seed(populateRetired = true)
        crash(Stop.AFTER_PURGE)
        readDisk { db ->
            db.assertCheckpoint(before, purged = true)
            assertNull(db.schema.getClass(RETIRED_TYPE))
            assertNull(db.schema.getClass(RETIRED_EDGE))
            assertEquals(before.indexes.keys - retiredIndexes + localIndex(ADDED), db.indexes().keys)
        }
        install(After, Anchor, Added)
        start(MIGRATE_EXISTING, listOf(noReplay()), policy(purge = true)) {}
        verifyRecovered(before, purged = true)
    }

    private fun seed(populateRetired: Boolean = false): Evidence {
        install(Before, AnchorBefore, Retired)
        start(CREATE_ONLY) { store ->
            store.transactional {
                val anchor = AnchorBefore.new { name = "anchor" }
                Before.new {
                    name = "before"
                    legacy = "retained scalar"
                    body = PAYLOAD
                    active = anchor
                    retired = anchor
                    parent = anchor
                }
                if (populateRetired) Retired.new { name = "purged row" }
            }
        }
        return readDisk { db ->
            val keeper = db.vertex(KEEPER)
            val anchor = db.vertex(ANCHOR)
            Evidence(db.schema.classes.map { it.name }.toSet(), db.indexes(), db.counters(),
                keeper.identity, anchor.identity, assertNotNull(keeper.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
                assertNotNull(anchor.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
                db.edge(keeper, anchor, ACTIVE_EDGE),
                mapOf(RETIRED_EDGE to db.edge(keeper, anchor, RETIRED_EDGE),
                    PARENT_EDGE to db.edge(keeper, anchor, PARENT_EDGE), CHILDREN_EDGE to db.edge(anchor, keeper, CHILDREN_EDGE)),
                assertNotNull(keeper.getProperty<RecordBytes>("body")).toStream())
        }
    }

    private fun verifyRecovered(before: Evidence, purged: Boolean) {
        start(OPEN_EXISTING, listOf(noReplay())) { store ->
            store.transactional(readonly = true) {
                val keeper = After.all().toList().single()
                assertEquals("after", keeper.name)
                assertEquals("anchor", keeper.active.name)
                assertTrue(Added.all().toList().isEmpty())
            }
        }
        readDisk { db ->
            db.assertHistory(pending = false, awaitingIndex = false)
            db.assertData(before, purged)
            val removedClasses = setOf(RETIRED_TYPE) + if (purged) retiredLabels else emptySet()
            assertEquals(before.classes - removedClasses + ADDED, db.schema.classes.map { it.name }.toSet())
            val removedIndexes = if (purged) retiredIndexes else retiredEntityIndexes
            val indexes = db.indexes()
            assertEquals(before.indexes.keys - removedIndexes + setOf(localIndex(ADDED), NAME_INDEX), indexes.keys)
            assertEquals(before.indexes - removedIndexes, indexes - setOf(localIndex(ADDED), NAME_INDEX))
            val nextClassId = before.counters.getValue(CLASS_ID_SEQUENCE_NAME) + 1L
            assertEquals(nextClassId.toInt(), db.schema.getClass(ADDED).requireClassId())
            assertEquals(before.counters - localEntityIdSequenceName(RETIRED_TYPE) +
                (localEntityIdSequenceName(ADDED) to -1L) + (CLASS_ID_SEQUENCE_NAME to nextClassId), db.counters())
            val keeper = db.schema.getClass(KEEPER)
            val anchor = db.schema.getClass(ANCHOR)
            for (field in listOf("legacy", "body", BODY_SIZE, BODY_HASH, PARENT_TO_CHILD_FIELD, CHILD_TO_PARENT_FIELD)) {
                assertNull(keeper.getProperty(field), field)
            }
            for (label in retiredLabels) for (vertex in listOf(keeper, anchor)) {
                assertNull(vertex.getProperty("out_$label"))
                assertNull(vertex.getProperty("in_$label"))
            }
            val index = assertNotNull(db.sharedContext.indexManager.getIndex(db, NAME_INDEX))
            assertEquals(listOf("name"), index.definition.properties)
            index.getRids(db, "after").use { assertEquals(listOf(before.keeper), it.toList()) }
            index.getRids(db, "before").use { assertTrue(it.toList().isEmpty()) }
        }
    }

    private fun DatabaseSessionEmbedded.assertCheckpoint(before: Evidence, purged: Boolean) {
        assertFalse(schema.indexExists(NAME_INDEX))
        assertHistory(pending = false, awaitingIndex = true)
        assertData(before, purged)
    }

    private fun DatabaseSessionEmbedded.assertData(before: Evidence, purged: Boolean) {
        val keeper = vertex(KEEPER)
        val anchor = vertex(ANCHOR)
        assertEquals(before.keeper, keeper.identity)
        assertEquals(before.anchor, anchor.identity)
        assertEquals(before.localKeeper, keeper.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME))
        assertEquals(before.localAnchor, anchor.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME))
        assertEquals("after", keeper.getProperty<String>("name"))
        assertEquals("anchor", anchor.getProperty<String>("name"))
        assertEquals(before.active, edge(keeper, anchor, ACTIVE_EDGE))
        val cls = schema.getClass(KEEPER)
        assertTrue(cls.getProperty("name").let { it.isMandatory && it.isNotNull })
        assertEquals(listOf("1", "1", true, true), cls.getProperty("out_$ACTIVE_EDGE").let {
            listOf(it.min, it.max, it.isMandatory, it.isNotNull)
        })
        if (purged) {
            val purgedFields = setOf("legacy", "body", BODY_SIZE, BODY_HASH, PARENT_TO_CHILD_FIELD, CHILD_TO_PARENT_FIELD)
            assertTrue(keeper.rawEntries.none { it.value.exists() && it.key in purgedFields })
            for (label in retiredLabels) for (vertex in listOf(keeper, anchor)) {
                assertTrue(vertex.bag("out_$label")?.iterator()?.hasNext() != true)
                assertTrue(vertex.bag("in_$label")?.iterator()?.hasNext() != true)
            }
        } else {
            assertEquals("retained scalar", keeper.getProperty<String>("legacy"))
            assertContentEquals(before.body, assertNotNull(keeper.getProperty<RecordBytes>("body")).toStream())
            assertEquals(PAYLOAD.hashCode(), keeper.getProperty<Int>(BODY_HASH))
            assertEquals("children", keeper.getProperty<String>(PARENT_TO_CHILD_FIELD))
            assertEquals("parent", keeper.getProperty<String>(CHILD_TO_PARENT_FIELD))
            for ((label, rid) in before.retired) {
                val (source, target) = if (label == CHILDREN_EDGE) anchor to keeper else keeper to anchor
                assertEquals(rid, edge(source, target, label))
            }
            cls.getProperty("out_$RETIRED_EDGE")?.let {
                assertEquals(listOf("0", "1", false, false), listOf(it.min, it.max, it.isMandatory, it.isNotNull))
            }
        }
    }

    private fun DatabaseSessionEmbedded.vertex(type: String) = activeTransaction.query("select from `$type`").use {
        it.vertexStream().iterator().asSequence().single() as VertexEntityImpl
    }

    private fun DatabaseSessionEmbedded.edge(source: VertexEntityImpl, target: VertexEntityImpl, label: String): RID {
        val out = assertNotNull(source.bag("out_$label")).iterator().asSequence().single()
        val incoming = assertNotNull(target.bag("in_$label")).iterator().asSequence().single()
        assertEquals(target.identity, out.secondaryRid())
        assertEquals(source.identity, incoming.secondaryRid())
        assertEquals(out.primaryRid(), incoming.primaryRid())
        val physical = activeTransaction.loadEdge(out.primaryRid())
        assertEquals(source.identity, physical.fromLink?.identity)
        assertEquals(target.identity, physical.toLink?.identity)
        return out.primaryRid()
    }

    private fun DatabaseSessionEmbedded.assertHistory(pending: Boolean, awaitingIndex: Boolean) {
        val state = ScalarMigrationScripts(listOf(noReplay())).readState(this)
        assertEquals(if (pending) listOf(UPDATE) else emptyList(), state.pendingIds)
        assertEquals(awaitingIndex, state.abandonedBuild)
        activeTransaction.query("select from ${ScalarMigrationScripts.HISTORY_CLASS}").use { rows ->
            val history = rows.entityStream().iterator().asSequence().single()
            assertEquals(if (pending) emptySet() else setOf(UPDATE), assertNotNull(history.getProperty<Set<String>>("completedIds")).toSet())
            val build = history.getProperty<Set<String>>("buildingIndex")
            assertEquals(if (awaitingIndex) setOf(NAME_INDEX) else null, build?.toSet())
        }
    }

    private fun DatabaseSessionEmbedded.counters(): Map<String, Long> = activeTransaction.query("select from OSequence").use { rows ->
        rows.toList().associate { assertNotNull(it.getProperty<String>("name")) to assertNotNull(it.getProperty<Long>("value")) }
    }

    private fun DatabaseSessionEmbedded.indexes(): Map<String, Number> =
        sharedContext.indexManager.getIndexes(this).associate { it.name to it.indexId }

    private data class Evidence(
        val classes: Set<String>, val indexes: Map<String, Number>, val counters: Map<String, Long>,
        val keeper: RID, val anchor: RID, val localKeeper: Long, val localAnchor: Long,
        val active: RID, val retired: Map<String, RID>, val body: ByteArray,
    )

    private fun crash(stop: Stop) {
        val classpath = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).path }
            .plus(System.getProperty("java.class.path").split(File.pathSeparator)).distinct().joinToString(File.pathSeparator)
        val log = folder.newFile("child-$stop.log")
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-Xmx768m", "-cp", classpath,
            RetirementProcessRecoveryTest::class.java.name, folder.root.absolutePath, stop.name,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Child stalled: ${log.readText()}")
            assertEquals(stop.exit, process.exitValue(), log.readText())
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    companion object {
        private const val KEEPER = "RecoveryKeeper"
        private const val ANCHOR = "RecoveryAnchor"
        private const val RETIRED_TYPE = "RecoveryRetired"
        private const val ADDED = "RecoveryAdded"
        private const val ACTIVE_EDGE = "RecoveryKeeper__active_link"
        private const val RETIRED_EDGE = "RecoveryKeeper__retired_link"
        private const val PARENT_EDGE = "RecoveryKeeper__parent_link"
        private const val CHILDREN_EDGE = "RecoveryAnchor__children_link"
        private const val NAME_INDEX = "RecoveryKeeper_name"
        private const val UPDATE = "retirement-update"
        private const val PAYLOAD = "persisted body"
        private val BODY_SIZE = blobSizeProperty("body")
        private val BODY_HASH = blobHashProperty("body")
        private val retiredLabels = setOf(RETIRED_EDGE, PARENT_EDGE, CHILDREN_EDGE)
        private val retiredEntityIndexes = setOf(localIndex(RETIRED_TYPE), "${RETIRED_TYPE}_name")
        private val retiredIndexes = retiredEntityIndexes + retiredLabels.map(::edgeIndex)

        private fun localIndex(type: String) = legacyIndexName(type, setOf(LOCAL_ENTITY_ID_PROPERTY_NAME), unique = false)
        private fun edgeIndex(label: String) = legacyIndexName(label, listOf("in", "out"), unique = true)
        private fun policy(purge: Boolean) = MigrationCleanupPolicy(purgeObsoleteData = purge)
        private fun update() = MigrationScript(UPDATE) {
            val row = query(KEEPER).single()
            check(row.getStringNotNull("name") == "before" && row.getStringNotNull("legacy") == "retained scalar")
            row.setString("name", "after")
        }
        private fun noReplay() = MigrationScript(UPDATE) { error("Replayed committed retirement script") }

        @JvmStatic fun main(args: Array<String>) {
            val stop = Stop.valueOf(args[1])
            val purge = stop == Stop.AFTER_PURGE
            XdModel.registerNodes(After, Anchor, Added)
            withDiskMigrationTarget(Path.of(args[0]), "schema-evolution", "admin", "password", MIGRATE_EXISTING,
                DiskStartupAssurances(true, true, true)) { target ->
                val storage = target.withSession { it.storage }
                fun halt(): Nothing {
                    storage.synch()
                    Runtime.getRuntime().halt(stop.exit)
                    error("Process halt returned")
                }
                if (stop == Stop.SEQUENCES) {
                    target.withSession { it.createSequencesIfAbsent(listOf(localEntityIdSequenceName(ADDED))) }
                    halt()
                }
                val cleanup = policy(purge)
                val runner = ScalarMigrationRunner(XdModel.captureMigrationDeclarations(), ScalarMigrationScripts(listOf(update())),
                    MIGRATE_EXISTING, cleanup, observe = { boundary, name ->
                        if (purge && boundary == MigrationBoundary.BEFORE_INDEX && name == NAME_INDEX) halt()
                    })
                if (purge) runner.prepareForRuntime(target)
                else {
                    runner.commitMigration(target)
                    when (stop) {
                        Stop.SCALAR -> target.withSession { it.schema.getClass(KEEPER).dropProperty("legacy") }
                        Stop.GENERATED_SIZE -> target.withSession { it.schema.getClass(KEEPER).dropProperty(BODY_SIZE) }
                        Stop.GENERATED_ROLE -> target.withSession { it.schema.getClass(KEEPER).dropProperty(PARENT_TO_CHILD_FIELD) }
                        Stop.OUTGOING_BAG -> target.withSession { it.schema.getClass(KEEPER).dropProperty("out_$RETIRED_EDGE") }
                        Stop.BEFORE_CLASS, Stop.AFTER_CLASS -> {
                            target.withSession { it.dropRetiredBags(retiredLabels) }
                            if (stop == Stop.AFTER_CLASS) target.inTransaction { session ->
                                session.dropEmptyEntityClasses(session.obsoleteEntityTypes(setOf(KEEPER, ANCHOR, ADDED), cleanup))
                            }
                        }
                        else -> error("Unexpected boundary $stop")
                    }
                    halt()
                }
            }
            error("Unexpected readiness before $stop")
        }
    }
}
