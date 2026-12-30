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

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.common.listener.ProgressListener
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.SessionListener
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.tx.Transaction
import jetbrains.exodus.entitystore.youtrackdb.withTx
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InterruptedIndexFillDiskTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun scalarNotUnique() = exercise(Shape.SCALAR_NONUNIQUE)
    @Test fun scalarUnique() = exercise(Shape.SCALAR_UNIQUE)
    @Test fun byValueNotUnique() = exercise(Shape.BY_VALUE_NONUNIQUE)
    @Test fun byValueUnique() = exercise(Shape.BY_VALUE_UNIQUE)
    @Test fun scalarNotUniqueWithBeginSync() = exercise(Shape.SCALAR_NONUNIQUE, Checkpoint.REGISTRATION)
    @Test fun scalarUniqueWithBeginSync() = exercise(Shape.SCALAR_UNIQUE, Checkpoint.REGISTRATION)
    @Test fun byValueNotUniqueWithBeginSync() = exercise(Shape.BY_VALUE_NONUNIQUE, Checkpoint.REGISTRATION)
    @Test fun byValueUniqueWithBeginSync() = exercise(Shape.BY_VALUE_UNIQUE, Checkpoint.REGISTRATION)
    @Test fun scalarNotUniquePartial() = exercise(Shape.SCALAR_NONUNIQUE, Checkpoint.FIRST_BATCH)
    @Test fun scalarUniquePartial() = exercise(Shape.SCALAR_UNIQUE, Checkpoint.FIRST_BATCH)
    @Test fun byValueNotUniquePartial() = exercise(Shape.BY_VALUE_NONUNIQUE, Checkpoint.FIRST_BATCH)
    @Test fun byValueUniquePartial() = exercise(Shape.BY_VALUE_UNIQUE, Checkpoint.FIRST_BATCH)

    private enum class Checkpoint { NONE, REGISTRATION, FIRST_BATCH }

    private fun exercise(shape: Shape, checkpoint: Checkpoint = Checkpoint.NONE) {
        val base = folder.root.toPath()
        disk(base, DiskStartupMode.CREATE_ONLY) { db -> db.seed(shape) }
        val before = disk(base) { db -> db.withTx { it.snapshot(shape) } }
        val trial = "${shape.name} $checkpoint"
        crash(base, shape, checkpoint, trial)

        val interrupted = disk(base) { db ->
            db.withTx {
                assertEquals(before, it.snapshot(shape), "Interrupted fill corrupted unrelated data or backings")
                it.inspectInterrupted(shape, before)
            }
        }
        println("$trial after halt: ${interrupted.hitRows.size}/${before.rows.size} hits; $interrupted")
        if (checkpoint == Checkpoint.FIRST_BATCH) {
            assertNotNull(interrupted.id, "Registration must be durable before the second fill batch")
            assertTrue(interrupted.hitRows.size in 1 until ROWS, "Expected a partially filled index, observed $interrupted")
        }
        if (interrupted.id != null) {
            disk(base) { db ->
                db.withTx {
                    val manager = it.sharedContext.indexManager
                    manager.dropIndex(it, shape.index)
                    assertNull(manager.getIndex(it, shape.index))
                }
            }
            disk(base) { db -> db.withTx {
                assertFalse(it.schema.indexExists(shape.index), "Interrupted backing survived a committed drop")
                assertNull(it.sharedContext.indexManager.getIndex(it, shape.index))
                assertEquals(before, it.snapshot(shape), "Drop changed other data or backings")
            } }
        }
        disk(base) { db -> db.build(shape) }
        disk(base) { db ->
            db.withTx {
                assertEquals(before, it.snapshot(shape))
                it.assertHits(shape, before)
            }
            db.withTx { it.insert(ROWS, shape.value(ROWS)) }
            if (shape.unique) {
                val failure = assertFailsWith<RecordDuplicatedException> {
                    db.withTx { it.insert(ROWS + 1, shape.value(0)) }
                }
                assertEquals(shape.index, failure.indexName)
            }
        }
        disk(base) { db -> db.withTx {
            val after = it.snapshot(shape)
            assertEquals(before.controls, after.controls)
            assertEquals(before.rows, after.rows.filterKeys { id -> id < ROWS })
            assertEquals((0..ROWS).toSet(), after.rows.keys)
            it.assertHits(shape, after)
        } }
        val recovery = if (interrupted.id == null) "recreate absent" else "drop + rebuild registered"
        println("$trial verified: $recovery; controls and fresh writes${if (shape.unique) ", duplicate refusal" else ""}")
    }

    private fun DatabaseSessionEmbedded.seed(shape: Shape) {
        withTx { db ->
            val source = db.schema.createVertexClass(SOURCE)
            val target = db.schema.createVertexClass(TARGET)
            val edge = db.schema.createEdgeClass(EDGE)
            source.createProperty(ROW, PropertyType.INTEGER)
            source.createProperty(KEY, PropertyType.INTEGER)
            source.createProperty(BAG, PropertyType.LINKBAG, edge)
            target.createProperty("in_$EDGE", PropertyType.LINKBAG, edge)
            val peer = db.newVertex(TARGET)
            repeat(ROWS) { db.insert(it, shape.value(it), peer) }
        }
        schema.getClass(SOURCE).createIndex(CONTROL, "UNIQUE", ROW)
        schema.getClass(EDGE).createIndex(STOCK, "UNIQUE", "in", "out")
    }

    private fun DatabaseSessionEmbedded.insert(row: Int, key: Int, peer: Vertex = peer()) {
        newVertex(SOURCE).apply {
            setProperty(ROW, row)
            setProperty(KEY, key)
            addEdge(peer, EDGE)
        }
    }

    private fun DatabaseSessionEmbedded.peer(): Vertex = activeTransaction.query("select from $TARGET").use {
        it.vertexStream().iterator().asSequence().single()
    }

    private data class Stored(val rid: RID, val key: Int, val peer: RID, val edge: RID)
    private data class Snapshot(val controls: Pair<Int, Int>, val rows: Map<Int, Stored>)

    private fun DatabaseSessionEmbedded.snapshot(shape: Shape): Snapshot {
        // Scan only this small owned fixture, without consulting the index under investigation.
        val stored = activeTransaction.query("select from $SOURCE").use { result ->
            result.vertexStream().iterator().asSequence().associate { source ->
                val edge = source.getEdges(Direction.OUT, EDGE).single()
                val id = assertNotNull(source.getProperty<Int>(ROW))
                val key = assertNotNull(source.getProperty<Int>(KEY))
                assertEquals(shape.value(id), key)
                id to Stored(source.identity, key, assertNotNull(edge.to).identity, edge.identity)
            }
        }
        val manager = sharedContext.indexManager
        val control = assertNotNull(manager.getIndex(this, CONTROL))
        val stock = assertNotNull(manager.getIndex(this, STOCK))
        for ((id, row) in stored) {
            control.getRids(this, id).use { assertEquals(listOf(row.rid.toString()), it.map { rid -> rid.toString() }.toList()) }
            stock.getRids(this, CompositeKey(row.peer, row.rid)).use {
                assertEquals(listOf(row.edge.toString()), it.map { rid -> rid.toString() }.toList())
            }
        }
        assertEquals(stored.size, activeTransaction.query("select from $EDGE").use { it.toList().size })
        return Snapshot(control.indexId to stock.indexId, stored)
    }

    private data class Observation(val id: Int?, val hitRows: List<Int>)

    private fun DatabaseSessionEmbedded.inspectInterrupted(shape: Shape, before: Snapshot): Observation {
        val index = sharedContext.indexManager.getIndex(this, shape.index)
        assertEquals(index != null, schema.indexExists(shape.index), "Lookup and schema disagree about the interrupted index")
        if (index == null) return Observation(null, emptyList())
        assertEquals(shape.kind, index.type)
        assertEquals(shape.fields, index.definition.fieldsToIndex)
        val matches = before.rows.entries.groupBy { shape.key(it.value) }.flatMap { (key, rows) ->
            val expected = rows.associate { (rowCode, row) -> row.rid.toString() to rowCode }
            index.getRids(this, key).use { hits ->
                val found = hits.map { it.toString() }.toList()
                assertEquals(found.size, found.toSet().size, "Duplicate hit during recovery observation")
                assertTrue(expected.keys.containsAll(found), "Wrong key hits during recovery observation: $found")
                found.map(expected::getValue)
            }
        }
        return Observation(index.indexId, matches.sorted())
    }

    private fun DatabaseSessionEmbedded.assertHits(shape: Shape, expected: Snapshot) {
        val index = assertNotNull(sharedContext.indexManager.getIndex(this, shape.index))
        assertEquals(shape.kind, index.type)
        assertEquals(shape.fields, index.definition.fieldsToIndex)
        for ((key, rows) in expected.rows.values.groupBy(shape::key)) {
            index.getRids(this, key).use {
                assertEquals(rows.map { row -> row.rid.toString() }.sorted(), it.map { rid -> rid.toString() }.sorted().toList())
            }
        }
        val missing = expected.rows.values.first().copy(key = -1)
        index.getRids(this, shape.key(missing)).use { assertEquals(0L, it.count()) }
    }

    private fun crash(base: Path, shape: Shape, checkpoint: Checkpoint, trial: String) {
        val classpath = generateSequence(javaClass.classLoader) { it.parent }.filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }.filter { it.protocol == "file" }.map { File(it.toURI()).path }
            .plus(System.getProperty("java.class.path").split(File.pathSeparator)).distinct().joinToString(File.pathSeparator)
        val log = folder.newFile("fill-child.log")
        Files.createFile(base.resolve(CHILD_MARKER))
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx512m", "-Dyoutrackdb.tx.batchSize=$BATCH", "-cp", classpath,
            InterruptedIndexFillDiskTest::class.java.name, base.toString(), shape.name, checkpoint.name,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            assertTrue(process.waitFor(35, TimeUnit.SECONDS), "Child stalled: ${log.readText()}")
            val output = log.readText()
            assertEquals(HALTED_IN_FILL, process.exitValue(), output)
            val begin = output.lineSequence().single { it.startsWith("begin populated fill:") }
            val progress = output.lineSequence().single { it.startsWith("halting inside populated fill:") }
            assertTrue("calls=$HALT_AT/$ROWS" in progress, output)
            assertEquals(checkpoint == Checkpoint.REGISTRATION, "synced at begin" in output, output)
            assertEquals(checkpoint == Checkpoint.FIRST_BATCH, "synced after first batch" in output, output)
            println("$trial child: $begin; $progress")
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    private enum class Shape(val byValue: Boolean, val unique: Boolean) {
        SCALAR_NONUNIQUE(false, false), SCALAR_UNIQUE(false, true),
        BY_VALUE_NONUNIQUE(true, false), BY_VALUE_UNIQUE(true, true);

        val index get() = "${SOURCE}_$KEY${if (byValue) "_$BAG" else ""}${if (unique) "_unique" else ""}"
        val kind get() = if (unique) "UNIQUE" else "NOTUNIQUE"
        val fields get() = if (byValue) listOf(KEY, "$BAG by value") else listOf(KEY)
        fun value(row: Int) = if (unique) row else row % 4
        fun key(row: Stored): Any = if (byValue) CompositeKey(row.key, row.peer) else row.key
    }

    companion object {
        private const val SOURCE = "FillSource"
        private const val TARGET = "FillTarget"
        private const val EDGE = "fillRel"
        private const val BAG = "out_fillRel"
        private const val ROW = "rowCode"
        private const val KEY = "keyCode"
        private const val CONTROL = "FillSource_rowCode_unique"
        private const val STOCK = "fillRel_in_out_unique"
        private const val ROWS = 32
        private const val BATCH = 4
        private const val HALT_AT = BATCH + 2
        private const val HALTED_IN_FILL = 81
        private const val CHILD_MARKER = "owned-fill-crash-fixture"

        private fun <T> disk(
            base: Path, mode: DiskStartupMode = DiskStartupMode.OPEN_EXISTING, listener: SessionListener? = null,
            action: (DatabaseSessionEmbedded) -> T,
        ): T = withDiskMigrationTarget(
            base, "interrupted-fill", "admin", "fill-fixture-password", mode, DiskStartupAssurances(true, true, true),
            configure = { if (listener != null) addSessionListener(listener) },
        ) { target -> target.withSession(action) }

        private fun DatabaseSessionEmbedded.build(shape: Shape, listener: ProgressListener? = null) {
            assertFalse(isTxActive, "Populated creation must use the external fill path")
            schema.getClass(SOURCE).createIndex(shape.index, shape.kind, listener, mapOf("ignoreNullValues" to false),
                *shape.fields.toTypedArray())
        }

        @JvmStatic fun main(args: Array<String>) {
            val base = Path.of(args[0])
            check(Files.isRegularFile(base.resolve(CHILD_MARKER))) { "Not an owned disposable fixture" }
            val shape = Shape.valueOf(args[1])
            val checkpoint = Checkpoint.valueOf(args[2])
            var observedRows = 0
            var sync: (() -> Unit)? = null
            val listener = object : SessionListener {
                override fun onBeforeTxBegin(transaction: Transaction) {
                    // The preceding batch has committed. Do not freeze writes inside an active batch.
                    val checkpointNow = sync ?: return
                    if (observedRows == BATCH) {
                        sync = null
                        checkpointNow()
                        println("synced after first batch")
                        System.out.flush()
                    }
                }
            }
            disk(base, listener = listener) { db ->
                val batch = db.configuration!!.getValueAsInteger(GlobalConfiguration.TX_BATCH_SIZE)
                check(batch == BATCH) { "Unexpected child batch size: $batch" }
                if (checkpoint == Checkpoint.FIRST_BATCH) sync = db.storage::synch
                db.build(shape, object : ProgressListener {
                    private var began = false

                    override fun onBegin(task: Any?, total: Long, metadata: Any?) {
                        check(!began && observedRows == 0) { "Unexpected fill begin" }
                        began = true
                        val callback = task as? Index
                        val visible = db.sharedContext.indexManager.getIndex(db, shape.index)
                        if (callback != null) check(callback.name == shape.index)
                        if (visible != null) check(visible.name == shape.index)
                        println("begin populated fill: total=$total batch=$batch callbackId=${callback?.indexId} " +
                            "visibleId=${visible?.indexId} schemaVisible=${db.schema.indexExists(shape.index)} txActive=${db.isTxActive}")
                        System.out.flush()
                        if (checkpoint == Checkpoint.REGISTRATION) {
                            db.storage.synch()
                            println("synced at begin")
                            System.out.flush()
                        }
                    }

                    override fun onProgress(task: Any?, counter: Long, percent: Float): Boolean {
                        // This pin can report the same collection offset for every row. Count
                        // actual post-row invocations, not the reported offset. With a batch of
                        // four and FSYNC enabled, call six follows at least one batch commit.
                        check(began) { "Progress before begin" }
                        if (++observedRows == HALT_AT) {
                            println("halting inside populated fill: calls=$observedRows/$ROWS reported=$counter " +
                                "callbackId=${(task as? Index)?.indexId}")
                            System.out.flush()
                            Runtime.getRuntime().halt(HALTED_IN_FILL)
                        }
                        return true
                    }

                    override fun onCompletition(session: DatabaseSessionEmbedded, task: Any?, success: Boolean) = Unit
                })
            }
            error("Populated fill returned without the interior progress callback")
        }
    }
}
