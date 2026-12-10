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
package jetbrains.exodus.migrate

import YTDBDatabaseProviderFactory
import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Blob
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphEmbedded
import jetbrains.exodus.entitystore.youtrackdb.*
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import jetbrains.shaded.exodus.bindings.LongBinding
import jetbrains.shaded.exodus.entitystore.*
import jetbrains.shaded.exodus.entitystore.tables.PropertyKey
import jetbrains.shaded.exodus.env.Cursor
import jetbrains.shaded.exodus.env.Environments
import jetbrains.shaded.exodus.env.Transaction
import org.apache.tinkerpop.gremlin.structure.Transaction.Status.ROLLBACK
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

class TypedMigrationCopyIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    private val external = byteArrayOf(1, 2, 3, 4, 5, 6)
    private val mappings = TypedMigrationMappings(
        mapOf(MigrationFieldKey("Item", MigrationFieldKind.LINK, "old") to "next",
            MigrationFieldKey("Item", MigrationFieldKind.PROPERTY, "title") to "caption",
            MigrationFieldKey("Item", MigrationFieldKind.BLOB, "external") to "payload"),
        mapOf(MigrationStringKey("Item", "title", "exact") to "changed",
            MigrationStringKey("Item", "kept", "exact") to "alsoChanged")
    )

    @Test
    fun `late refusals preserve target and valid twin persists literal output`() = Fixture().use { f ->
        val ids = f.seed()
        f.provider.withSession { s -> s.withTx { s.newVertex("V").setProperty("kept", "baseline") } }
        val baseline = f.snapshot()
        fun refused() {
            assertEquals(0, f.preparations)
            assertTrue(f.opens.isEmpty())
            assertEquals(0, f.vaultOpens)
            f.reopen()
            assertEquals(baseline, f.snapshot())
        }
        f.source.withReadonlyTx { tx ->
            val item = tx.getEntity(ids.first()) as PersistentEntity
            val handle = f.externalHandle(tx as PersistentStoreTransaction, item)
            assertContentEquals(external, assertNotNull(f.vault.getContent(handle, tx.environmentTransaction, 6L))
                .use(InputStream::readAllBytes))
        }
        assertEquals(1, f.vaultOpens)
        f.vaultOpens = 0
        f.source.executeInTransaction { it.getEntity(ids.last()).setProperty("in_next_link", "occupied") }
        assertFailsWith<MigrationDestinationRefusal> { f.copy(skip = true) }
        refused()
        f.source.executeInTransaction {
            val endpoint = it.getEntity(ids.last())
            endpoint.deleteProperty("in_next_link")
            endpoint.setProperty("vacated", "occupied")
        }
        fun orphan(add: Boolean) = f.source.executeInTransaction {
            val tx = it as PersistentStoreTransaction
            val id = ids.last()
            val table = f.source.getBlobsTable(tx, id.typeId).primaryIndex
            val key = PropertyKey.propertyKeyToEntry(PropertyKey(id.localId, 12345))
            if (add) table.put(tx.environmentTransaction, key, LongBinding.longToCompressedEntry(0))
            else table.delete(tx.environmentTransaction, key)
        }
        orphan(true)
        assertEquals(BlobProblem.METADATA, assertFailsWith<StrictBlobFailure> { f.copy(skip = true) }.problem)
        refused()
        orphan(false)
        val result = f.copy(skip = true)
        assertEquals(3L, result.stats.blobs)
        assertEquals(0L, result.skippedBlobs)
        assertEquals(listOf("empty", "external", "inline"), f.opens.sorted())
        assertEquals(mapOf("external" to 6, "inline" to 1, "empty" to 0), f.bytes)
        assertEquals(f.opens.sorted(), f.eof.sorted())
        assertEquals(f.opens.sorted(), f.closed.sorted())
        assertEquals(1, f.vaultOpens)
        f.reopen()
        f.read { s ->
            val (first, last) = f.items(s)
            assertEquals(ids.first().typeId.toString(), s.schema.getClass("Item").getCustom("classId"))
            assertEquals("changed", first.getProperty<String>("caption"))
            assertEquals("exact ", last.getProperty<String>("caption"))
            assertEquals("alsoChanged", first.getProperty<String>("kept"))
            assertEquals("occupied", last.getProperty<String>("vacated"))
            assertTrue(listOf("title", "external", "_external_blob_size", "out_old_link").none(first::hasProperty))
            assertFalse(s.schema.existsClass("old_link"))
            assertTrue(first.hasProperty("out_next_link") && last.hasProperty("in_next_link"))
            assertFalse(last.hasProperty("in_old_link"))
            val edge = first.getEdges(Direction.OUT, "next_link").single()
            assertEquals(listOf(first.identity, last.identity), listOf(edge.from?.identity, edge.to?.identity))
            assertEquals(62L, s.query("select name, value from OSequence where name = 'counter'").use { rows ->
                rows.toList().single().getProperty<Long>("value")
            })
            for ((name, bytes) in mapOf("payload" to external, "inline" to byteArrayOf(7), "empty" to byteArrayOf())) {
                assertContentEquals(bytes, assertNotNull(first.getBlob(name)).toStream())
                assertEquals(bytes.size.toLong(), first.getProperty<Long>("_${name}_blob_size"))
            }
            for ((source, row) in ids.zip(listOf(first, last))) {
                val rid = assertIs<RecordId>(result.stats.xEntityIdToOEntityId.getValue(source).asOId())
                assertEquals(row.identity, rid)
                assertEquals(source.localId, s.loadVertex(rid).getProperty<Long>("localEntityId"))
            }
            observePropertyContent(first, "payload", external)
        }.let { rid -> f.read { s -> observeRidContent(s, rid, external) } }
    }

    @Test
    fun `unopenable source is fatal by default and has a separate opt-in outcome`() {
        for (skip in listOf(false, true)) Fixture().use { f ->
            f.seed()
            f.source.withReadonlyTx { tx ->
                val item = tx.getAll("Item").first() as PersistentEntity
                val handle = f.externalHandle(tx as PersistentStoreTransaction, item)
                assertTrue(f.source.blobVault.getBlobLocation(handle).delete())
            }
            if (skip) {
                val result = f.copy(skip)
                assertEquals(1L, result.skippedBlobs)
                assertEquals(2L, result.stats.blobs)
            } else assertEquals(BlobProblem.OPEN, assertFailsWith<StrictBlobFailure> { f.copy() }.problem)
            assertEquals(1, f.opens.count { it == "external" })
            assertFalse("external" in f.closed)
            f.reopen()
            f.read { s -> assertTrue(f.items(s).none { it.hasProperty("payload") || it.hasProperty("_payload_blob_size") }) }
        }
    }

    @Test
    fun `short open stream preserves primary failure and earlier batches`() {
        for (deep in listOf(false, true)) Fixture().use { f ->
            f.seed(4)
            f.short = true
            if (deep) f.shortAbortFault = deepFailure()
            val failure = assertFailsWith<StrictBlobFailure> { f.copy(skip = true, batch = 2) }
            assertEquals(BlobProblem.LENGTH, failure.problem)
            assertEquals(BlobSite(BlobPhase.COPY, BlobSide.SOURCE, failure.site.identity), failure.site)
            assertEquals(2, f.aborts)
            assertTrue(failure.suppressed.any { it is StrictBlobFailure && it.problem == BlobProblem.CLOSE })
            assertNotNull(failure.suppressed.singleOrNull { it.message.orEmpty().contains(TargetAbortFault::class.java.name) })
            val source = failure.suppressed.single { it.message.orEmpty().startsWith("Typed migration source abort failed:") }
            assertNotNull(source.cause)
            assertEquals(!deep, source.suppressed.isNotEmpty())
            assertEquals(deep, failure.suppressed.any { it.message == "Migration diagnostic limit reached" })
            assertFalse(failure.stackTraceToString().contains("private-"))
            f.reopen()
            assertEquals(listOf(0L, 1L), f.read { s -> f.items(s).map { it.getProperty<Long>("localEntityId") } })
        }
    }

    @Test
    fun `release-only failure and unresolved target endpoint do not return a result`() {
        for (fault in listOf("release", "interrupt", "target", "source")) Fixture().use { f ->
            val ids = f.seed()
            f.dead = ids.last().takeIf { fault == "source" }
            var removed = false
            val target = object : YTDBDatabaseProvider by f.provider {
                override fun <R> withSession(block: (DatabaseSessionEmbedded) -> R): R = f.provider.withSession { s ->
                    block(s).also {
                        if (fault != "source" && !removed && !f.failSourceAbort && !f.interruptSourceAbort) s.withTx {
                            if (s.schema.existsClass("next_link")) {
                                if (fault == "release") f.failSourceAbort = true
                                else if (fault == "interrupt") f.interruptSourceAbort = true
                                else {
                                    f.items(s).last().delete()
                                    removed = true
                                }
                            }
                        }
                    }
                }
            }
            if (fault == "source") assertEquals(0L, f.copy().stats.copiedLinks)
            else {
                try {
                    val failure = assertFailsWith<IllegalStateException> { f.copy(target = target) }
                    assertFalse(failure.stackTraceToString().contains("private-"))
                    assertEquals(fault == "target", removed)
                    assertEquals(fault == "interrupt", Thread.currentThread().isInterrupted)
                    if (fault == "release" || fault == "interrupt") assertEquals(1, f.aborts)
                } finally {
                    if (fault == "interrupt") Thread.interrupted()
                }
            }
            f.reopen()
            f.read { s ->
                val items = f.items(s)
                assertEquals(if (removed) 1 else 2, items.size)
                assertEquals(if (fault == "release" || fault == "interrupt") 1 else 0, items.first().getEdges(Direction.OUT, "next_link").count())
            }
        }
    }

    @Test
    fun `saved normalized sequence collision refuses before preparation and retains exact legacy class`() = Fixture().use { f ->
        f.seed()
        f.source.executeInTransaction { it.getSequence("COUNTER").set(17) }
        f.provider.withSession { s -> s.withTx { s.newVertex("V").setProperty("kept", "baseline") } }
        val baseline = f.snapshot()
        val typed = assertFailsWith<MigrationDestinationRefusal> { f.copy() }
        assertTrue(typed.message.orEmpty().startsWith("Sequence destination collision:"))
        assertEquals(0, f.preparations)
        assertEquals(0, f.vaultOpens)
        assertTrue(f.opens.isEmpty())
        f.reopen()
        assertEquals(baseline, f.snapshot())
        val legacy = assertFailsWith<IllegalArgumentException> { migrateDataFromXodusToOrientDb(f.source, f.provider) }
        assertEquals(IllegalArgumentException::class, legacy::class)
        assertEquals("Sequence destination collision: COUNTER and counter -> COUNTER", legacy.message)
        assertEquals(legacy.message, typed.message)
        f.reopen()
        assertEquals(baseline, f.snapshot())
    }

    @Test
    fun `pending caller graph work survives typed refusal`() = Fixture().use { f ->
        f.seed()
        val graph = f.provider.graph as YTDBGraphEmbedded
        val tx = graph.tx()
        tx.open()
        try {
            val s = graph.underlyingDatabaseSession
            s.newVertex("V").setProperty("kept", "pending caller")
            f.provider.withSession { assertNotSame(s, it) }
            val failure = assertFailsWith<IllegalStateException> { f.copy() }
            assertEquals("Typed migration requires an idle target graph transaction", failure.message)
            assertTrue(tx.isOpen)
            assertEquals("pending caller", s.query("select kept from V").use { it.toList().single().getProperty<String>("kept") })
            tx.commit()
        } finally {
            if (tx.isOpen) tx.rollback()
        }
        f.reopen()
        f.read { s ->
            assertFalse(s.schema.existsClass("Item"))
            assertTrue(s.query("select from OSequence").use { !it.hasNext() })
            assertEquals("pending caller", s.query("select kept from V").use { it.toList().single().getProperty<String>("kept") })
        }
    }

    @Test
    fun `owned release diagnostics survive disabled suppression and deep causes without foreign metadata`() {
        val deep = (1..40).fold<Int, Throwable>(IOException("private-leaf")) { cause, _ ->
            IOException("private-layer", cause)
        }
        for (primary in listOf(NoSuppressionFault(), deep)) Fixture().use { f ->
            f.beginFault = primary
            f.sourceAbortFault = BlobSite(BlobPhase.COPY, BlobSide.TARGET, BlobIdentity("private-id", "private-name"))
                .failure(BlobProblem.OPEN)
            val failure = assertFailsWith<IllegalStateException> { f.copy() }
            assertEquals("Typed migration failure: ${primary.javaClass.name}", failure.message)
            val release = failure.suppressed.single { it.message.orEmpty().contains(StrictBlobFailure::class.java.name) }
            assertFalse(release is StrictBlobFailure)
            assertEquals(primary === deep, failure.suppressed.any { it.message == "Migration diagnostic limit reached" })
            assertFalse(failure.stackTraceToString().contains("private-"))
            assertEquals(1, f.aborts)
            assertNull(f.source.currentTransaction)
            assertEquals(0, f.preparations)
        }

        Fixture().use { f ->
            f.seed()
            val failure = assertFailsWith<IllegalStateException> {
                copyTypedMigration(f.source, TypedMigrationCopySettings(mappings)) {
                    throw MigrationDestinationRefusal("private-preparation")
                }
            }
            assertFalse(failure.stackTraceToString().contains("private-"))
        }
    }

    @Test
    fun `both copy modes take wide positions and preserve local and aggregate totals`() {
        val limit = 2_147_483_647L
        for (typed in listOf(false, true)) for (aggregateOnly in listOf(false, true)) Fixture().use { f ->
            val types = listOf("Item", "Other")
            val ids = f.source.computeInTransaction { tx ->
                types.associateWith { type ->
                    val rows = List(3) { index ->
                        tx.newEntity(type).apply {
                            setProperty("title", "$type-$index")
                            setBlob("inline", byteArrayOf(index.toByte()).inputStream())
                        }
                    }
                    rows.last().addLink("old", rows.first())
                    rows.map { it.id }
                }
            }
            val perType = when {
                aggregateOnly -> mapOf("Item" to 1_073_741_824L, "Other" to 1_073_741_824L)
                else -> mapOf("Item" to limit, "Other" to 0L)
            }
            val visits = mutableMapOf<Pair<MigrationCopyPass, String>, MutableList<Pair<Long, EntityId>>>()
            val reported = mutableMapOf<Pair<MigrationCopyPass, String>, MigrationCopyCounts>()
            val probe = object : MigrationCopyProbe {
                override fun startPosition(pass: MigrationCopyPass, type: String) = limit - 1
                override fun startCounts(pass: MigrationCopyPass, type: String) =
                    perType.getValue(type).let { MigrationCopyCounts(it, it) }

                override fun visit(pass: MigrationCopyPass, type: String, position: Long, id: EntityId) {
                    visits.getOrPut(pass to type) { mutableListOf() }.add(position to id)
                }

                override fun counts(pass: MigrationCopyPass, type: String, counts: MigrationCopyCounts) {
                    assertNull(reported.put(pass to type, counts))
                }
            }

            val schema = YTDBModelMetaData(f.provider, YTDBSchemaBuddyImpl(f.provider, autoInitialize = false))
            val settings = if (typed) TypedMigrationCopySettings(mappings) else null
            val result = YTDBPersistentEntityStore(f.provider, "migration", schema).use { target ->
                XodusToOrientDataMigrator(f.source, target, f.provider, schema, entitiesPerTransaction = 2,
                    typed = settings, copyProbe = probe).migrate()
            }
            for (pass in MigrationCopyPass.entries) for (type in types) {
                assertEquals(listOf(2_147_483_646L, 2_147_483_647L, 2_147_483_648L).zip(ids.getValue(type)),
                    visits.getValue(pass to type))
                val expectedSeed = perType.getValue(type)
                val expected = expectedSeed + if (pass == MigrationCopyPass.ENTITIES) 3 else 1
                assertEquals(MigrationCopyCounts(expected, expected), reported.getValue(pass to type))
            }
            val sum = if (aggregateOnly) 2_147_483_648L else 2_147_483_647L
            assertEquals(6L, result.entities)
            assertEquals(listOf(sum + 6, sum + 6, sum + 2, sum + 2),
                listOf(result.properties, result.blobs, result.processedLinks, result.copiedLinks))
            assertEquals(6, result.xEntityIdToOEntityId.size)
            assertEquals(4L, result.copyEntitiesPropertiesAndBlobsTransactions)
            assertEquals(2L, result.copyLinksTransactions)
            f.reopen()
            f.read { s ->
                for (type in types) {
                    val rows = s.query("select @rid as rid from $type order by localEntityId").use { resultSet ->
                        resultSet.toList().map { s.loadVertex(it.getProperty<RID>("rid")) }
                    }
                    assertEquals(listOf(0L, 1L, 2L), rows.map { it.getProperty<Long>("localEntityId") })
                    val caption = if (typed && type == "Item") "caption" else "title"
                    assertEquals(listOf("$type-0", "$type-1", "$type-2"), rows.map { it.getProperty<String>(caption) })
                    for ((index, row) in rows.withIndex()) {
                        assertContentEquals(byteArrayOf(index.toByte()), assertNotNull(row.getBlob("inline")).toStream())
                    }
                    val label = if (typed && type == "Item") "next_link" else "old_link"
                    assertTrue(rows.take(2).all { it.getEdges(Direction.OUT).none() })
                    val edge = rows.last().getEdges(Direction.OUT, label).single()
                    assertEquals(listOf(rows.last().identity, rows.first().identity),
                        listOf(edge.from?.identity, edge.to?.identity))
                }
            }
        }
    }

    @Test
    fun `foreign property failure is not attributed to blob metadata`() = Fixture().use { f ->
        f.seed()
        f.propertyFault = BlobSite(BlobPhase.METADATA, BlobSide.SOURCE, BlobIdentity("private-id", "private-name"))
            .failure(BlobProblem.METADATA)
        val failure = assertFailsWith<IllegalStateException> { f.copy() }
        assertFalse(failure is StrictBlobFailure)
        assertEquals("Typed migration failure: ${StrictBlobFailure::class.java.name}", failure.message)
        assertFalse(failure.stackTraceToString().contains("private-"))
        assertEquals(0, f.preparations)
        assertEquals(0, f.vaultOpens)
        assertTrue(f.opens.isEmpty())
    }

    @Test
    fun `sequence cursor and side transaction retain ordered independent cleanup`() {
        val events = mutableListOf<String>()
        val primary = NoSuppressionFault()
        val cursor = Proxy.newProxyInstance(Cursor::class.java.classLoader, arrayOf(Cursor::class.java)) { _, method, _ ->
            when (method.name) {
                "getNext" -> { events += "next"; throw primary }
                "close" -> { events += "cursor close"; throw IllegalStateException("private-cursor") }
                else -> error("Unexpected cursor operation ${method.name}")
            }
        } as Cursor
        val failure = safeTypedMigrationFailure(assertFails {
            readSavedMigrationSequences(cursor, linkedMapOf(), typed = true)
        })
        assertEquals(listOf("next", "cursor close"), events)
        assertEquals("Typed migration failure: ${primary.javaClass.name}", failure.message)
        assertEquals("Typed migration sequence cursor close failed: java.lang.IllegalStateException", failure.suppressed.single().message)
        assertFalse(failure.stackTraceToString().contains("private-"))

        for (partialBegin in listOf(false, true)) for (rollbackLeavesActive in listOf(false, true)) {
            events.clear()
            var active = false
            val sideFailure = safeTypedMigrationFailure(assertFails {
                withTypedSequenceSide(
                    isIdle = { !active },
                    rollback = {
                        assertTrue(active)
                        events += "rollback"
                        active = rollbackLeavesActive
                        throw IOException("private-rollback")
                    },
                    close = { events += "close"; throw IOException("private-close") },
                    recoverSide = {
                        assertFalse(active)
                        events += "recover side"
                        throw IOException("private-side")
                    },
                    recoverParent = { events += "recover parent"; throw IOException("private-parent") }
                ) {
                    events += "begin"
                    active = true
                    if (!partialBegin) events += "write"
                    throw primary
                }
            })
            val afterRollback = if (rollbackLeavesActive) listOf("close", "recover parent")
                else listOf("recover side", "close")
            assertEquals(listOf("begin") + (if (partialBegin) emptyList() else listOf("write")) +
                listOf("rollback") + afterRollback, events)
            assertEquals("Typed migration failure: ${primary.javaClass.name}", sideFailure.message)
            val releases = listOf("sequence rollback") + if (rollbackLeavesActive)
                listOf("sequence side session close", "sequence cache recovery") else
                listOf("sequence cache recovery", "sequence side session close")
            assertEquals(releases.map { "Typed migration $it failed: java.io.IOException" },
                sideFailure.suppressed.map { it.message })
            assertFalse(sideFailure.stackTraceToString().contains("private-"))
        }
    }

    @Test
    fun `freshness rollback stays distinct and release interruption remains sticky`() {
        var active = false
        val events = mutableListOf<String>()
        val failure = safeTypedMigrationFailure(assertFails {
            withTypedRelease({
                events += "close"
                throw deepFailure()
            }, TypedReleaseKind.POOLED_CLOSE) {
                XodusMigrationTargetFreshness.inspectOwnedFreshness({ active }, {
                    events += "rollback"
                    active = false
                    throw IOException("private-freshness")
                }) {
                    active = true
                    throw NoSuppressionFault()
                }
            }
        })
        assertIs<XodusMigrationFreshnessRefusal>(failure)
        assertEquals(listOf("rollback", "close"), events)
        assertEquals(listOf("Typed migration freshness rollback failed: java.io.IOException",
            "Typed migration pooled session close failed: java.io.IOException", "Migration diagnostic limit reached"),
            failure.suppressed.map { it.message })
        assertFalse(failure.stackTraceToString().contains("private-"))
        assertFalse(active)

        try {
            val interrupted = safeTypedMigrationFailure(assertFails {
                withTypedRelease({ assertTrue(Thread.interrupted()) }, TypedReleaseKind.TARGET_CLOSE) {
                    withTypedRelease({ throw InterruptedException("private-interrupt") },
                        TypedReleaseKind.SEQUENCE_CURSOR_CLOSE) { Unit }
                }
            })
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals("Typed migration sequence cursor close failed: java.lang.InterruptedException", interrupted.message)
            assertFalse(interrupted.stackTraceToString().contains("private-"))
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `deep length detail cannot consume independent cleanup summaries`() {
        val site = BlobSite(BlobPhase.COPY, BlobSide.SOURCE, BlobIdentity("row", "blob"))
        val failure = safeTypedMigrationFailure(assertFails {
            withTypedRelease({ throw deepFailure() }, TypedReleaseKind.SOURCE_ABORT) {
                withTypedRelease({ throw TargetAbortFault() }) {
                    withTypedBlobDiagnostic {
                        throw site.failure(BlobProblem.LENGTH).apply {
                            addSuppressed(site.failure(BlobProblem.CLOSE))
                            initCause(deepFailure())
                        }
                    }
                }
            }
        })
        assertEquals(BlobProblem.LENGTH, assertIs<StrictBlobFailure>(failure).problem)
        assertEquals(BlobProblem.CLOSE, assertIs<StrictBlobFailure>(failure.suppressed.first()).problem)
        assertTrue(failure.suppressed[1].message.orEmpty().startsWith("Typed migration batch abort failed:"))
        assertEquals("Typed migration source abort failed: java.io.IOException", failure.suppressed[2].message)
        assertEquals("Migration diagnostic limit reached", failure.suppressed[3].message)
        assertFalse(failure.stackTraceToString().contains("private-"))
    }

    private fun deepFailure() = (1..40).fold<Int, Throwable>(IOException("private-leaf")) { cause, _ ->
        IOException("private-layer", cause)
    }

    @Test
    fun `indexed false link write rolls back earlier link in the same batch`() {
        for (duplicate in listOf(true, false)) Fixture().use { f ->
            val ids = f.seed(3)
            f.source.executeInTransaction {
                it.getEntity(ids[0]).setLink("old", it.getEntity(ids[1]))
                it.getEntity(ids[1]).setLink("old", it.getEntity(ids[2]))
            }
            var indexed = false
            var earlierLinkSeen = false
            val graph = f.provider.graph as YTDBGraphEmbedded
            val target = object : YTDBDatabaseProvider by f.provider {
                override fun <R> withSession(block: (DatabaseSessionEmbedded) -> R): R = f.provider.withSession { s ->
                    block(s).also {
                        if (!indexed && s.schema.existsClass("next_link")) {
                            indexed = true
                            val address = mutableListOf<RIDEntityId>()
                            s.withTx {
                                val rows = f.items(s)
                                for ((source, row) in ids.zip(rows)) {
                                    address += RIDEntityId(source.typeId, source.localId, RecordId(row.identity), "Item")
                                }
                                if (duplicate) rows[1].addEdge(rows[2], "next_link")
                            }
                            s.schema.getClass("next_link").createIndex("nextEndpoints", SchemaClass.INDEX_TYPE.UNIQUE, "in", "out")
                            if (duplicate) {
                                YTDBPersistentEntityStore(f.provider, "control",
                                    YTDBSchemaBuddyImpl(f.provider, autoInitialize = false)).use { control ->
                                    val tx = control.beginTransaction()
                                    try {
                                        val (first, second, third) = address.map(tx::getEntity)
                                        assertTrue(first.addLink("next", second))
                                        assertFalse(second.addLink("next", third))
                                    } finally {
                                        tx.abort()
                                    }
                                }
                                f.observeSourceLookup = { id ->
                                    if (id == ids.last() && graph.tx().isOpen) {
                                        val writer = graph.underlyingDatabaseSession
                                        val first = writer.loadVertex(address[0].asOId())
                                        earlierLinkSeen = earlierLinkSeen || first.getEdges(Direction.OUT, "next_link").any()
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (duplicate) {
                val failure = assertFailsWith<IllegalStateException> { f.copy(batch = 3, target = target) }
                assertEquals("Target rejected typed link", failure.message)
                assertTrue(earlierLinkSeen)
            } else assertEquals(2L, f.copy(batch = 3, target = target).stats.copiedLinks)
            assertTrue(indexed)
            f.reopen()
            f.read { s ->
                val rows = f.items(s)
                assertEquals(listOf(0L, 1L, 2L), rows.map { it.getProperty<Long>("localEntityId") })
                val outgoing = rows.map { row -> row.getEdges(Direction.OUT, "next_link").map { it.to!!.identity } }
                assertEquals(listOf(if (duplicate) emptyList() else listOf(rows[1].identity),
                    listOf(rows[2].identity), emptyList()), outgoing)
            }
        }
    }

    @Test
    fun `target payload controls consume bytes in writer and independent reader`() = Fixture().use { f ->
        val graph = f.provider.graph as YTDBGraphEmbedded
        val tx = graph.tx()
        tx.open()
        val rid = try {
            val s = graph.underlyingDatabaseSession
            val row = s.newVertex("V")
            row.setProperty("payload", s.newBlob(external))
            val id = observePropertyContent(row, "payload", external)
            observeRidContent(s, id, external)
            tx.commit()
            RecordId(id)
        } finally {
            if (tx.isOpen) tx.rollback()
        }
        f.reopen()
        f.read { s ->
            val row = s.query("select @rid as rid from V").use { s.loadVertex(it.toList().single().getProperty<RID>("rid")) }
            assertEquals(rid, observePropertyContent(row, "payload", external))
        }
        f.read { s -> observeRidContent(s, rid, external) }
    }

    private fun observePropertyContent(row: Vertex, name: String, expected: ByteArray): RID {
        val blob = assertNotNull(row.getBlob(name))
        assertContentEquals(expected, blob.toStream())
        return blob.identity
    }

    private fun observeRidContent(session: DatabaseSessionEmbedded, rid: RID, expected: ByteArray) {
        val blob = session.load<Blob>(rid)
        val out = java.io.ByteArrayOutputStream()
        blob.toOutputStream(out)
        assertContentEquals(expected, out.toByteArray())
    }

    private class NoSuppressionFault : RuntimeException("private-primary", null, false, false)
    private class TargetAbortFault : IllegalStateException("private-target")
    private class SourceAbortFault : IOException("private-source", IllegalArgumentException("private-cause")) {
        init {
            addSuppressed(IllegalStateException("private-suppressed"))
        }
    }

    private inner class Fixture : AutoCloseable {
        val params = YTDBDatabaseParams.builder().withDatabasePath(temporary.newFolder().path)
            .withDatabaseName("target").withDatabaseType(DatabaseType.DISK).withAppUser("admin", "password").build()
        var manager = YouTrackDBFactory.createEmbedded(params)
        var provider = YTDBDatabaseProviderFactory.createProvider(params, manager)
        val opens = mutableListOf<String>()
        val eof = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val bytes = mutableMapOf<String, Int>()
        var vaultOpens = 0
        private val directory = temporary.newFolder()
        private val config = PersistentEntityStoreConfig().setMaxInPlaceBlobSize(4).setBlobMaxReadWaitingInterval(0)
        private val handles = AtomicLong()
        val vault = object : FileSystemBlobVault(config, directory.toPath(), "blobs", handles::getAndIncrement) {
            override fun getContent(handle: Long, txn: Transaction, expectedSize: Long?): InputStream? {
                vaultOpens++
                return super.getContent(handle, txn, expectedSize)
            }
        }
        var short = false
        var aborts = 0
        var failSourceAbort = false
        var interruptSourceAbort = false
        var beginFault: Throwable? = null
        var sourceAbortFault: Throwable? = null
        var propertyFault: Throwable? = null
        var shortAbortFault: Throwable? = null
        var observeSourceLookup: (EntityId) -> Unit = {}
        var preparations = 0
        var dead: EntityId? = null
        val source = object : PersistentEntityStoreImpl(
            config, Environments.newInstance(directory), vault, "data"
        ) {
            override fun beginReadonlyTransaction(): PersistentStoreTransaction =
                super.beginReadonlyTransaction().also { beginFault?.let { throw it } }

            override fun getProperty(txn: PersistentStoreTransaction, entity: PersistentEntity, name: String): Comparable<*>? {
                if (name == "title") propertyFault?.let { throw it }
                return super.getProperty(txn, entity, name)
            }

            override fun getLastVersion(txn: PersistentStoreTransaction, id: EntityId): Int {
                observeSourceLookup(id)
                return if (id == dead) -1 else super.getLastVersion(txn, id)
            }

            override fun unregisterTransaction(txn: PersistentStoreTransaction) {
                super.unregisterTransaction(txn)
                if (txn.isReadonly && interruptSourceAbort) {
                    aborts++
                    Thread.currentThread().interrupt()
                }
                if (txn.isReadonly && (failSourceAbort || sourceAbortFault != null)) {
                    aborts++
                    throw sourceAbortFault ?: SourceAbortFault()
                }
            }

            override fun getBlob(tx: PersistentStoreTransaction, entity: PersistentEntity, name: String): InputStream? {
                val graph = provider.graph as YTDBGraphEmbedded
                opens += name
                val stream = super.getBlob(tx, entity, name) ?: return null
                val cut = short && entity.id.localId == 3L
                if (cut) {
                    sourceAbortFault = shortAbortFault
                    failSourceAbort = true
                    graph.tx().addTransactionListener { if (it == ROLLBACK) { aborts++; throw TargetAbortFault() } }
                }
                return object : FilterInputStream(stream) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        (if (cut) -1 else super.read(b, off, len)).also {
                            bytes.merge(name, it.coerceAtLeast(0), Int::plus)
                            if (it == -1) eof += name
                        }
                    override fun close() {
                        super.close()
                        closed += name
                        if (cut) throw IOException("private-close")
                    }
                }
            }
        }.apply { setCloseEnvironment(true) }

        fun seed(count: Int = 2): List<EntityId> = source.computeInTransaction { tx ->
            val rows = List(count) { tx.newEntity("Item") }
            rows.first().setProperty("title", "exact")
            rows.first().setProperty("kept", "exact")
            rows.last().setProperty("title", "exact ")
            rows.first().addLink("old", rows.last())
            rows.first().setBlob("inline", byteArrayOf(7).inputStream())
            rows.first().setBlob("empty", byteArrayOf().inputStream())
            (if (count == 4) rows.last() else rows.first()).setBlob("external", external.inputStream())
            tx.getSequence("counter").set(62)
            rows.map { it.id }
        }

        fun copy(skip: Boolean? = null, batch: Int = 1, target: YTDBDatabaseProvider = provider) =
            copyTypedMigration(source, if (skip == null) TypedMigrationCopySettings(mappings)
                else TypedMigrationCopySettings(mappings, skip), batch) {
                preparations++
                assertTrue(opens.isEmpty())
                assertEquals(0, vaultOpens)
                target
            }

        fun externalHandle(tx: PersistentStoreTransaction, item: PersistentEntity) =
            source.getBlobs(tx, item).single { it.first == "external" }.second

        fun items(s: DatabaseSessionEmbedded): List<Vertex> =
            s.query("select @rid as rid from Item order by localEntityId").use { rows ->
                rows.toList().map { s.loadVertex(it.getProperty<RID>("rid")) }
            }
        fun <R> read(block: (DatabaseSessionEmbedded) -> R): R = provider.withSession { s ->
            s.beginReadOnly()
            try { block(s) } finally { s.rollback() }
        }

        fun snapshot() = read { s ->
            fun rows(sql: String, a: String, b: String) = s.query(sql).use { rs ->
                rs.toList().map { it.getProperty<Any>(a).toString() to it.getProperty<Any>(b).toString() }
            }
            listOf(s.schema.classes.map { it.name }.sorted(),
                rows("select name, value from OSequence order by name", "name", "value"),
                rows("select @rid as rid, kept from V", "rid", "kept"))
        }

        fun reopen() {
            closeTarget()
            manager = YouTrackDBFactory.createEmbedded(params)
            provider = YTDBDatabaseProviderFactory.createProvider(params, manager)
        }

        private fun closeTarget() {
            provider.close()
            manager.close()
        }

        override fun close() = try { source.close() } finally { closeTarget() }
    }
}
