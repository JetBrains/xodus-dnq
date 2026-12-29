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
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.NullPropertyException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.and
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.util.initMetaData
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SingleCaptureMigrationTest : SchemaEvolutionTestBase() {
    @Test
    fun ordinaryStartupUsesTypedStorageAndHistoryOnMemoryAndDisk() = isolated {
        install(Issue, Reviewer)
        for (databaseType in listOf(DatabaseType.MEMORY, DatabaseType.DISK)) {
            val home = folder.newFolder(databaseType.name)
            val before = Issue.indexReads
            var original: Map<String, IndexEvidence>? = null
            repeat(if (databaseType == DatabaseType.DISK) 2 else 1) { launch ->
                val store = StaticStoreContainer.init(home, "issues", databaseType)
                val provider = assertNotNull(StaticStoreContainer.dbProvider)
                try {
                    initMetaData(XdModel.hierarchy, store)
                    assertEquals(before + launch + 1, Issue.indexReads)
                    val current = schemaAtReadiness()
                    if (launch == 0) original = current else assertEquals(original, current)
                    provider.withSession { session ->
                        session.beginReadOnly()
                        try {
                            assertTrue(ScalarMigrationScripts(emptyList()).pendingIds(session).isEmpty())
                        } finally {
                            session.activeTransaction.rollback()
                        }
                    }
                    store.transactional {
                        if (launch == 0) {
                            val person = Reviewer.new()
                            Issue.new { bucket = "one"; scope = "alpha"; reviewer = person }
                        }
                        assertEquals(Reviewer.all().toList().single(), Issue.all().toList().single().reviewer)
                    }
                } finally {
                    try { store.close() } finally { provider.close() }
                }
            }
        }
    }

    @Test
    fun keepsScalarAndTypedCompositeBackingsAndRequirementsAcrossColdOpen() = isolated {
        install(Issue, Reviewer)
        val readsBefore = Issue.indexReads
        val (original, ids) = start(CREATE_ONLY) { store ->
            assertEquals(readsBefore + 1, Issue.indexReads)
            val ready = schemaAtReadiness()
            val ids = store.transactional {
                val reviewer = Reviewer.new()
                listOf("alpha", "beta").associateWith { key ->
                    Issue.new { bucket = "shared"; scope = key; this.reviewer = reviewer }.xdId
                }
            }
            val failure = assertFailsWith<ConstraintsValidationException> {
                store.transactional {
                    val reviewer = Reviewer.all().toList().single()
                    Issue.new { this.reviewer = reviewer }
                }
            }
            assertEquals("scope", assertIs<NullPropertyException>(failure.causes.single()).propertyName)
            store.transactional(readonly = true) { assertQueries(ids) }
            ready to ids
        }
        assertEquals(readsBefore + 1, Issue.indexReads)
        readDisk { session -> session.assertIndexHits() }

        start(OPEN_EXISTING) { store ->
            assertEquals(readsBefore + 2, Issue.indexReads)
            assertEquals(original, schemaAtReadiness())
            store.transactional(readonly = true) { assertQueries(ids) }
        }
        assertEquals(readsBefore + 2, Issue.indexReads)

        // The script's affected-row requirement must also come from the captured unique declaration.
        // Empty text satisfies the native NOT NULL flag, so the script cannot rely on that flag alone.
        var wroteEmpty = false
        val clear = MigrationScript("clear-own-unique-component") {
            val issue = query("CaptureIssue").single { it.getStringNotNull("scope") == "alpha" }
            issue.setString("scope", "")
            assertEquals("", issue.getString("scope"))
            wroteEmpty = true
        }
        val failure = rejectStart(OPEN_EXISTING, listOf(clear))
        assertTrue(wroteEmpty)
        assertTrue(generateSequence(failure) { it.cause }.any {
            "Required scalar CaptureIssue.scope" in it.message.orEmpty()
        }, "$failure")
        assertEquals(readsBefore + 3, Issue.indexReads)
        readDisk { session ->
            assertEquals(original, session.schemaEvidence())
            assertEquals(listOf(clear.id), ScalarMigrationScripts(listOf(clear)).pendingIds(session))
            session.assertIndexHits()
        }
    }

    private fun assertQueries(ids: Map<String, String>) {
        val reviewer = Reviewer.all().toList().single()
        assertEquals(ids.values.toSet(), Issue.filter { it.bucket eq "shared" }.toList().map { it.xdId }.toSet())
        val alpha = Issue.filter { (it.scope eq "alpha") and (it.reviewer eq reviewer) }.toList().single()
        assertEquals(ids.getValue("alpha"), alpha.xdId)
        assertEquals(reviewer, alpha.reviewer)
    }

    private fun schemaAtReadiness() = assertNotNull(StaticStoreContainer.dbProvider).withSession { session ->
        session.beginReadOnly()
        try { session.schemaEvidence() } finally { session.activeTransaction.rollback() }
    }

    private fun DatabaseSessionEmbedded.schemaEvidence(): Map<String, IndexEvidence> {
        val issue = schema.getClass("CaptureIssue")
        val bucket = assertNotNull(issue.getProperty("bucket"))
        val scope = assertNotNull(issue.getProperty("scope"))
        assertEquals(PropertyType.STRING, bucket.type)
        assertFalse(bucket.isMandatory || bucket.isNotNull)
        assertEquals(PropertyType.STRING, scope.type)
        assertTrue(scope.isMandatory && scope.isNotNull)
        val outgoing = assertNotNull(issue.getProperty("out_CaptureIssue__reviewer_link"))
        val incoming = assertNotNull(schema.getClass("CaptureReviewer").getProperty("in_CaptureIssue__reviewer_link"))
        assertTrue(outgoing.isMandatory && outgoing.isNotNull)
        assertEquals("1", outgoing.min)
        for (bag in listOf(outgoing, incoming)) {
            assertEquals(PropertyType.LINKBAG, bag.type)
            assertEquals("CaptureIssue__reviewer_link", bag.linkedClass?.name)
        }
        val edge = schema.getClass("CaptureIssue__reviewer_link")
        assertEquals("CaptureIssue", edge.getProperty("out").linkedClass?.name)
        assertEquals("CaptureReviewer", edge.getProperty("in").linkedClass?.name)

        val indexes = sharedContext.indexManager.getIndexes(this).filter { it.definition?.className == issue.name }
            .associateBy { it.name }
        assertEquals(setOf("CaptureIssue_localEntityId", BUCKET_INDEX, COMPOSITE_INDEX), indexes.keys)
        val bucketIndex = indexes.getValue(BUCKET_INDEX)
        assertFalse(bucketIndex.isUnique)
        assertEquals(listOf("bucket"), bucketIndex.definition.properties)
        val composite = indexes.getValue(COMPOSITE_INDEX)
        assertTrue(composite.isUnique)
        assertEquals(listOf("scope", "out_CaptureIssue__reviewer_link"), composite.definition.properties)
        assertEquals("out_CaptureIssue__reviewer_link by value", composite.definition.fieldsToIndex.last())
        return indexes.mapValues { (_, index) ->
            IndexEvidence(index.indexId, index.type, index.definition.fieldsToIndex.toList(), index.definition.isNullValuesIgnored)
        }
    }

    private data class IndexEvidence(val id: Number, val type: String, val fields: List<String>, val ignoresNulls: Boolean)

    private fun DatabaseSessionEmbedded.assertIndexHits() {
        val reviewer = activeTransaction.query("select from CaptureReviewer").use { it.toList().single().asEntity().identity }
        val issueRids = activeTransaction.query("select from CaptureIssue").use { rows ->
            rows.toList().associate { assertNotNull(it.getProperty<String>("scope")) to it.asEntity().identity.toString() }
        }
        assertEquals(setOf("alpha", "beta"), issueRids.keys)
        val manager = sharedContext.indexManager
        val bucket = assertNotNull(manager.getIndex(this, BUCKET_INDEX))
        val composite = assertNotNull(manager.getIndex(this, COMPOSITE_INDEX))
        bucket.getRids(this, "shared").use { rids ->
            assertEquals(issueRids.values.sorted(), rids.map { it.toString() }.sorted().toList())
        }
        for ((key, rid) in issueRids) {
            composite.getRids(this, CompositeKey(key, reviewer)).use { rids ->
                assertEquals(listOf(rid), rids.map { it.toString() }.toList())
            }
        }
    }

    class Issue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Issue>("CaptureIssue") {
            var indexReads = 0
                private set

            override val compositeIndices: List<List<KProperty1<Issue, *>>>
                get() {
                    indexReads++
                    return listOf(listOf(Issue::scope, Issue::reviewer))
                }
        }
        var bucket by xdStringProp(indexed = true)
        var scope by xdStringProp(indexed = false)
        var reviewer: Reviewer by xdLink1(Reviewer)
    }

    class Reviewer(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Reviewer>("CaptureReviewer")
    }

    private companion object {
        const val BUCKET_INDEX = "CaptureIssue_bucket"
        const val COMPOSITE_INDEX = "CaptureIssue_out_CaptureIssue__reviewer_link_scope_unique"
    }
}
