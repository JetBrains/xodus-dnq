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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransactionImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.withTx
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class HistoricalRowScanTest {
    @Rule @JvmField
    val disk = historicalDisk()

    @Test
    fun coldFirstPullDoesNotLoadTheRestOfTheExtent() {
        for (size in listOf(16, 256)) {
            disk.withHistoricalStore(seed = { seed(size) }, work = { store ->
                val tx = store.beginTransaction() as YTDBStoreTransactionImpl
                val session = tx.activeYtdbSession()
                try {
                    HistoricalScriptFixture().run(tx, emptyMap(), listOf({
                        // No baseline query in this session: it would warm the rows under measurement.
                        val before = session.stats.loadedRecords.toLong()
                        val cursor = query(BASE, polymorphic = false).iterator()
                        assertTrue(cursor.hasNext())
                        assertTrue(cursor.hasNext(), "Repeated hasNext must not skip the first row")
                        val first = cursor.next().localId
                        val firstLoads = session.stats.loadedRecords.toLong() - before
                        assertTrue(firstLoads in 1L..4L, "$size rows: loaded $firstLoads before yielding one")

                        val visited = buildSet {
                            add(first)
                            while (cursor.hasNext()) {
                                assertTrue(add(cursor.next().localId), "Repeated row in one scan")
                            }
                        }
                        val fullLoads = session.stats.loadedRecords.toLong() - before
                        println("R17 migration rows=$size firstLoads=$firstLoads fullLoads=$fullLoads")
                        assertEquals((0L until size.toLong()).toSet(), visited)
                        assertTrue(fullLoads >= size, "$size rows: full scan loaded $fullLoads; fixture must be cold")
                    }), ::unexpectedFailure)
                } finally {
                    tx.abort()
                }
            }) { }
        }
    }

    @Test
    fun scanSkipsCommittedHolesAndPendingDeletesAcrossPages() = disk.withHistoricalStore(
        seed = {
            seed(160)
            withTx { it.activeTransaction.command("delete vertex $BASE where $LOCAL_ENTITY_ID_PROPERTY_NAME between 32 and 99") }
        },
        work = { store ->
            val tx = store.beginTransaction() as YTDBStoreTransactionImpl
            try {
                val native = tx.activeYtdbSession().activeTransaction
                val removed = native.query("select from $BASE where $LOCAL_ENTITY_ID_PROPERTY_NAME = 150").use {
                    it.vertexStream().iterator().asSequence().single()
                }
                native.delete(removed)
                HistoricalScriptFixture().run(tx, emptyMap(), listOf({
                    val scan = query(BASE)
                    val expected = (0L..159L).filterNot { it in 32L..99L || it == 150L }
                    assertEquals(expected, scan.map { it.localId }.sorted())
                    assertEquals(expected.size, scan.count())
                }), ::unexpectedFailure)
            } finally {
                tx.abort()
            }
        },
    ) { }

    @Test
    fun interleavedAndShortCircuitedScansKeepOrderIdentityAndStagedValues() = disk.withHistoricalStore(
        seed = { seed(baseCount = 4, childCount = 3) },
        work = { store ->
            val tx = store.beginTransaction() as YTDBStoreTransactionImpl
            try {
                lateinit var expected: Map<String, ObservedRow>
                HistoricalScriptFixture().run(tx, mapOf(BASE to setOf(TEXT), CHILD to setOf(TEXT)), listOf({
                    val base = query(BASE, polymorphic = false)
                    val all = query(BASE)
                    val baseCursor = base.iterator()
                    val allCursor = all.iterator()
                    val firstBase = baseCursor.next()
                    val firstAll = allCursor.next()

                    // Abandon an independent iterator while both outer cursors remain live.
                    assertEquals(firstAll.observed(), all.first().observed())
                    val nestedChild = query(CHILD, polymorphic = false).first()
                    firstBase.setString(TEXT, "staged base")
                    nestedChild.setString(TEXT, "staged child")
                    assertEquals(firstBase.observed(), base.first().observed())
                    assertEquals(nestedChild.observed(), query(CHILD).first().observed())

                    val baseOrder = mutableListOf(firstBase.observed())
                    val allOrder = mutableListOf(firstAll.observed())
                    while (baseCursor.hasNext() || allCursor.hasNext()) {
                        if (baseCursor.hasNext()) baseOrder += baseCursor.next().observed()
                        if (allCursor.hasNext()) allOrder += allCursor.next().observed()
                    }
                    val childOrder = query(CHILD, polymorphic = false).map { it.observed() }
                    assertEquals(baseOrder, base.map { it.observed() })
                    assertEquals(allOrder, all.map { it.observed() })
                    assertEquals(baseOrder, allOrder.filter { it.key.startsWith("base-") })
                    assertEquals(childOrder, allOrder.filter { it.key.startsWith("child-") })
                    // Local IDs overlap across the two classes, but each row is visited once.
                    val seedRows = ((0L..3L).map { ObservedRow("base-$it", it, "original") } +
                        (0L..2L).map { ObservedRow("child-$it", it, "original") }).associateBy { it.key }
                    val baseKey = firstBase.getStringNotNull(KEY)
                    val childKey = nestedChild.getStringNotNull(KEY)
                    expected = seedRows + mapOf(
                        baseKey to seedRows.getValue(baseKey).copy(value = "staged base"),
                        childKey to seedRows.getValue(childKey).copy(value = "staged child"),
                    )
                    assertEquals(expected.size, allOrder.size)
                    assertEquals(expected, allOrder.associateBy { it.key })
                }, {
                    assertEquals(expected, query(BASE).associate { it.getStringNotNull(KEY) to it.observed() })
                }), ::unexpectedFailure)
                tx.commit()
                expected
            } finally {
                if (!tx.isFinished) tx.abort()
            }
        },
    ) { expected ->
        val actual = activeTransaction.query("select from $BASE").use { rows ->
            rows.toList().associate { row ->
                val key = assertNotNull(row.getProperty<String>(KEY))
                key to ObservedRow(key, assertNotNull(row.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
                    assertNotNull(row.getProperty<String>(TEXT)))
            }
        }
        assertEquals(expected, actual)
    }

    private fun DatabaseSessionEmbedded.seed(baseCount: Int, childCount: Int = 0) = withTx { session ->
        val base = session.schema.createVertexClass(BASE).setCustom(CLASS_ID_CUSTOM_PROPERTY_NAME, "41")
        base.createProperty(LOCAL_ENTITY_ID_PROPERTY_NAME, PropertyType.LONG)
        base.createProperty(KEY, PropertyType.STRING)
        base.createProperty(TEXT, PropertyType.STRING)
        if (childCount > 0) {
            session.schema.createClass(CHILD, base).setCustom(CLASS_ID_CUSTOM_PROPERTY_NAME, "42")
        }
        fun insert(type: String, prefix: String, count: Int) = repeat(count) { id ->
            session.newVertex(type).apply {
                setProperty(LOCAL_ENTITY_ID_PROPERTY_NAME, id.toLong())
                setProperty(KEY, "$prefix-$id")
                setProperty(TEXT, "original")
            }
        }
        insert(BASE, "base", baseCount)
        insert(CHILD, "child", childCount)
    }

    private data class ObservedRow(val key: String, val localId: Long, val value: String)

    private fun MigrationRecord.observed() = ObservedRow(getStringNotNull(KEY), localId, getStringNotNull(TEXT))

    private fun unexpectedFailure(position: Int): Nothing = fail("Unexpected failed script: $position")

    private companion object {
        const val BASE = "HistoricalScanBase"
        const val CHILD = "HistoricalScanChild"
        const val KEY = "scanKey"
        const val TEXT = "scanText"
    }
}
