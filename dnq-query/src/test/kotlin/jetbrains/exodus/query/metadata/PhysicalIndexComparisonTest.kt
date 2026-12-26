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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.api.config.GlobalConfiguration.INDEX_IGNORE_NULL_VALUES_DEFAULT
import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexManagerAbstract
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.BOOLEAN
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.sql.executor.FetchFromClassExecutionStep
import com.jetbrains.youtrackdb.internal.core.sql.executor.FetchFromIndexStep
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.*
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PhysicalIndexComparisonTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    private val seq = scalar("Parent", "seq", INTEGER)
    private val tag = scalar("Parent", "tag", STRING)
    private val label = scalar("Parent", "label", STRING)
    private val spare = scalar("Parent", "spare", INTEGER)

    private fun scalar(owner: String, key: String, type: PropertyType) = ModelIndexField(
        IndexFieldDeclaration(key, true), DeclarationPropertyId(owner, key), type,
        (if (type == STRING) CaseInsensitiveCollate::class else DefaultCollate::class).java.name,
        optional = true, options = emptyMap()
    )

    private fun plan(owner: String, vararg fields: ModelIndexField, unique: Boolean = false): PhysicalIndexDefinition =
        lowerPhysicalIndexPlan(planModelIndexes(
            listOf(ModelIndexType(owner, explicit = listOf(ExplicitModelIndex(fields.toList(), unique)))),
            autoIndex = false
        )).single()

    private fun DatabaseSessionEmbedded.seed(ignoreNulls: Boolean) {
        storage.contextConfiguration.setValue(INDEX_IGNORE_NULL_VALUES_DEFAULT, ignoreNulls)
        assertEquals(ignoreNulls, storage.contextConfiguration.getValueAsBoolean(INDEX_IGNORE_NULL_VALUES_DEFAULT))
        val tx = begin()
        val parent = schema.createVertexClass("Parent")
        schema.createClass("Child", parent)
        schema.createVertexClass("Other").createProperty("seq", INTEGER)
        parent.createProperty("seq", INTEGER)
        schema.createClass("Shadow", parent).createProperty("seq", INTEGER)
        parent.createProperty("spare", INTEGER)
        parent.createProperty("label", STRING).setCollate("ci")
        parent.createProperty("tag", STRING).setCollate("ci")
        fun index(name: String, vararg keys: String, ignoreNulls: Boolean = false) {
            val options: Map<String, Any> = mapOf("ignoreNullValues" to ignoreNulls)
            parent.createIndex(name, "NOTUNIQUE", null, options, *keys)
        }
        index("Parent_seq", "seq")
        index("Parent_Seq", "spare")
        index("Parent_Spare", "spare")
        index("Parent_label_seq", "seq", "label")
        index("Parent_tag", "tag", ignoreNulls = true)
        tx.commit()
    }

    @Test fun activeComparisonWithIncludeNullsDefault() = comparePopulated(ignoreNulls = false)
    @Test fun activeComparisonWithIgnoreNullsDefault() = comparePopulated(ignoreNulls = true)

    private fun comparePopulated(ignoreNulls: Boolean) {
        db.withSession { it.seed(ignoreNulls) }
        db.withTxSession { s ->
            val tx = s.activeTransaction
            tx.newVertex("Parent").apply {
                setProperty("seq", 7)
                setProperty("label", "MiXeD")
            }
            tx.newVertex("Child").setProperty("label", "Null Key")
        }
        db.withSession { s ->
            val tx = s.begin()
            val manager = s.sharedContext.indexManager
            try {
                val beforeRows = s.parentRows()
                assertEquals(setOf(7 to "MiXeD", null to "Null Key"), beforeRows.map { it.second to it.third }.toSet())
                val beforeCatalog = s.catalog()
                assertTrue(beforeCatalog.keys.containsAll(
                    listOf("Parent_seq", "Parent_Seq", "Parent_Spare", "Parent_label_seq", "Parent_tag")
                ))
                assertFalse(s.schema.indexExists("Parent_spare"))
                assertNull(manager.getIndex(s, "Parent_spare"))
                val nullRow = beforeRows.single { it.second == null }.first
                val installed = assertNotNull(manager.getIndex(s, "Parent_seq"))
                assertEquals(listOf(nullRow), installed.getRids(s, null).use { it.toList() })

                val scalar = plan("Parent", seq)
                val childRequest = scalar.backing.copy(owner = "Child")
                val reused = scalar.copy(coverage = scalar.coverage +
                    ModelIndexCoverage(ModelIndexOrigin.AUTOMATIC, childRequest, scalar.backing))
                val unrelated = scalar.copy(coverage = scalar.coverage +
                    ModelIndexCoverage(ModelIndexOrigin.AUTOMATIC, childRequest.copy(owner = "Other"), scalar.backing))
                val shadowed = scalar.copy(coverage = scalar.coverage +
                    ModelIndexCoverage(ModelIndexOrigin.AUTOMATIC, childRequest.copy(owner = "Shadow"), scalar.backing))
                assertEquals("Shadow", s.schema.getClass("Shadow").getProperty("seq").ownerClass.name)
                val link = ModelIndexField(IndexFieldDeclaration("link", false), null, PropertyType.LINK, null, null, null)
                val plans = listOf(
                    reused, plan("Parent", seq, label), plan("Parent", spare), plan("Parent", label, seq),
                    plan("Parent", tag), plan("Parent", seq.copy(optional = false)), unrelated, shadowed,
                    plan("Parent", scalar("Parent", "newField", INTEGER)), plan("Draft", scalar("Draft", "seq", INTEGER)),
                    plan("Parent", seq.copy(comparison = null)), plan("Parent", link)
                )
                val statuses = listOf(
                    COMPATIBLE, COMPATIBLE, CONFIRMED_MISSING, INCOMPATIBLE,
                    INCOMPATIBLE, INCOMPATIBLE, INCOMPATIBLE, INCOMPATIBLE,
                    UNVERIFIABLE, UNVERIFIABLE, UNVERIFIABLE, UNVERIFIABLE
                )
                val version = tx.mutationVersion
                val status = tx.status
                repeat(2) {
                    val results = s.comparePhysicalIndexes(plans)
                    assertEquals(statuses, results.map { it.status }, results.joinToString { "${it.planned.name}: ${it.detail}" })
                    assertEquals(plans, results.map { it.planned })
                    assertSame(tx, s.activeTransaction)
                    assertEquals(status, tx.status)
                    assertEquals(version, tx.mutationVersion)
                    assertEquals(beforeRows, s.parentRows())
                    assertEquals(beforeCatalog, s.catalog())
                }
            } finally {
                tx.rollback()
            }
        }
    }

    @Test
    fun linkNamesDoNotVerifyBindingsEvenWithAnExactCatalogName() {
        db.withSession { it.seed(ignoreNulls = false) }
        db.withTxSession { s -> s.activeTransaction.newVertex("Parent").setProperty("seq", 7) }
        db.withTxSession { s ->
            val tx = s.activeTransaction
            val rows = s.parentRows()
            val catalog = s.catalog()
            val version = tx.mutationVersion
            val status = tx.status
            val link = ModelIndexField(IndexFieldDeclaration("peer", false), null, PropertyType.LINK, null, null, null)
            fun lower(position: Int?, names: Map<Int, String?>?) = lowerPhysicalIndexPlan(planModelIndexes(
                listOf(ModelIndexType("Parent", explicit = listOf(ExplicitModelIndex(listOf(seq, link), false, position)))),
                autoIndex = false
            )) {
                assertEquals(position, it.declaredIndexPosition)
                names
            }.single()

            val matching = lower(0, mapOf(1 to "label"))
            val absent = lower(0, mapOf(1 to "absent"))
            assertEquals("Parent_label_seq", matching.name)
            assertEquals(listOf("seq", "label"), matching.keys)
            assertTrue("Parent_label_seq" in catalog)
            assertEquals(COMPATIBLE, s.comparePhysicalIndexes(listOf(plan("Parent", seq, label))).single().status)
            assertEquals("Parent_absent_seq", absent.name)
            assertTrue(absent.name !in catalog)
            val unresolved = listOf(lower(0, null), lower(0, mapOf(1 to null)), lower(null, mapOf(1 to "label")))
            for (plan in unresolved) {
                assertNull(plan.name)
                assertEquals(listOf("seq", null), plan.keys)
            }
            val comparisons = s.comparePhysicalIndexes(listOf(matching, absent) + unresolved)
            assertEquals(listOf(matching, absent) + unresolved, comparisons.map { it.planned })
            assertEquals(List(5) { UNVERIFIABLE }, comparisons.map { it.status })
            assertEquals(List(2) { "Unresolved or unsupported index keys" } + List(3) { "Unresolved index name" },
                comparisons.map { it.detail })
            assertSame(tx, s.activeTransaction)
            assertEquals(status, tx.status)
            assertEquals(version, tx.mutationVersion)
            assertEquals(rows, s.parentRows())
            assertEquals(catalog, s.catalog())
        }
    }

    private fun DatabaseSessionEmbedded.parentRows() = activeTransaction.query("select from Parent").use { result ->
        result.stream().map {
            Triple(it.identity, it.getProperty<Int>("seq"), it.getProperty<String>("label"))
        }.toList().toSet()
    }

    private fun DatabaseSessionEmbedded.catalog() = schema.indexes.associateWith { name ->
        val index = assertNotNull(sharedContext.indexManager.getIndex(this, name))
        Triple(index.indexId, index.definition.fieldsToIndex, index.collections.toSet())
    }

    @Test
    fun catalogAndBindingWorkIsSharedOnlyWithinOneComparison() {
        val root = "WorkRoot"
        val chain = (1..6).map { "WorkBranch$it" }
        val leaves = (1..8).map { "WorkLeaf$it" }
        val branch = chain.last()
        val scopes = setOf(root) + chain + leaves
        val requesters = mapOf(root to chain + leaves, branch to leaves)
        val keys = (0..11).map { "key$it" }
        val lateName = "${root}_${keys.last()}"
        val extraName = "${root}_extra"
        val options: Map<String, Any> = mapOf("ignoreNullValues" to false)
        db.withTxSession { s ->
            val owner = s.schema.createVertexClass(root)
            val last = chain.fold(owner) { parent, name -> s.schema.createClass(name, parent) }
            leaves.forEach { s.schema.createClass(it, last) }
            keys.forEach { key -> owner.createProperty(key, INTEGER) }
            owner.createProperty("extra", INTEGER)
            owner.createIndex(extraName, "NOTUNIQUE", null, options, *arrayOf("extra"))
            for (key in keys) {
                if (key != keys.last()) owner.createIndex("${root}_$key", "NOTUNIQUE", null, options, *arrayOf(key))
                last.createIndex("${branch}_$key", "NOTUNIQUE", null, options, *arrayOf(key))
            }
        }

        fun measure(selected: List<String>, lateInstalled: Boolean) = db.withTxSession { s ->
            val plans = requesters.flatMap { (owner, children) ->
                selected.map { key ->
                    val planned = plan(owner, scalar(root, key, INTEGER))
                    planned.copy(coverage = planned.coverage + children.map { child ->
                        ModelIndexCoverage(ModelIndexOrigin.AUTOMATIC, planned.backing.copy(owner = child), planned.backing)
                    })
                }
            }
            val manager = s.sharedContext.indexManager
            val rosterSize = manager.getIndexes(s).size
            val reads = ObservedReads(extra = assertNotNull(manager.getIndex(s, extraName)))
            val results = s.comparePhysicalIndexes(plans, reads)
            assertEquals(plans, results.map { it.planned })
            for (result in results) {
                val expected = if (result.planned.name == lateName && !lateInstalled) CONFIRMED_MISSING else COMPATIBLE
                assertEquals(expected, result.status, "${result.planned.name}: ${result.detail}")
            }
            val pairs = requesters.values.sumOf { it.size }
            val counts = "plans=${plans.size} roster=${reads.rosterReads}/${reads.rosterEntries} " +
                "extraNames=${reads.extraNameReads} owners=${reads.owners.size} coverage=${reads.collections.size} " +
                "fields=${reads.fields.values.sum()} pairs=${reads.pairs.size}"
            println(counts)
            assertEquals(1, reads.rosterReads, counts)
            assertEquals(rosterSize, reads.rosterEntries, counts)
            assertEquals(1, reads.extraNameReads, counts)
            assertEquals(scopes, reads.owners.keys, counts)
            assertEquals(scopes, reads.collections.keys, counts)
            assertEquals(pairs, reads.pairs.size, counts)
            // Bound expensive reads by the distinct input scopes, slots and pairs, not the number of requests.
            for (calls in listOf(reads.owners.values, reads.collections.values, reads.fields.values, reads.pairs.values)) {
                assertTrue(calls.isNotEmpty() && calls.all { it == 1 }, counts)
            }
            assertTrue(reads.fields.size <= scopes.size * selected.size, counts)
        }

        measure(keys.take(2), lateInstalled = false)
        measure(keys, lateInstalled = false)
        db.withTxSession { s ->
            assertEquals(0L, s.activeTransaction.query("select from $root").use { it.stream().count() })
            s.schema.getClass(root).createIndex(lateName, "NOTUNIQUE", null, options, *arrayOf(keys.last()))
        }
        measure(keys, lateInstalled = true)
    }

    @Test
    fun thrownCatalogAndBindingReadsFailClosedWithoutChangingCallerState() {
        db.withSession { it.seed(ignoreNulls = false) }
        db.withTxSession { it.activeTransaction.newVertex("Parent").setProperty("seq", 7) }
        val plans = listOf(plan("Parent", seq), plan("Parent", spare), plan("Other", scalar("Other", "seq", INTEGER)))
        db.withSession { s ->
            val tx = s.begin()
            try {
                val rows = s.parentRows()
                assertEquals(7, rows.single().second)
                val catalog = s.catalog()
                val status = tx.status
                val version = tx.mutationVersion
                fun compare(reads: ObservedReads = ObservedReads()): List<PhysicalIndexComparison> {
                    val results = s.comparePhysicalIndexes(plans, reads)
                    assertEquals(plans, results.map { it.planned })
                    assertSame(tx, s.activeTransaction)
                    assertEquals(status, tx.status)
                    assertEquals(version, tx.mutationVersion)
                    assertEquals(rows, s.parentRows())
                    assertEquals(catalog, s.catalog())
                    return results
                }

                val normal = listOf(COMPATIBLE, CONFIRMED_MISSING, CONFIRMED_MISSING)
                assertEquals(normal, compare().map { it.status })
                val rosterFailure = IllegalStateException("Roster iteration failed")
                for (result in compare(ObservedReads(afterRosterEntry = { throw rosterFailure }))) {
                    assertEquals(UNVERIFIABLE, result.status)
                    assertEquals("Cannot read index roster", result.detail)
                    assertSame(rosterFailure, result.cause)
                }
                val failures = mapOf(
                    "seq" to IllegalStateException("Installed field read failed"),
                    "spare" to IllegalStateException("Missing index field read failed")
                )
                val results = compare(ObservedReads(afterPropertyRead = { owner, key ->
                    if (owner == "Parent") failures[key]?.let { throw it }
                }))
                assertEquals(listOf(UNVERIFIABLE, UNVERIFIABLE, CONFIRMED_MISSING), results.map { it.status })
                for (result in results.take(2)) {
                    assertEquals("Cannot read index evidence", result.detail)
                    assertSame(failures.getValue(assertNotNull(result.planned.keys.single())), result.cause)
                }
                assertEquals(normal, compare().map { it.status })
            } finally {
                tx.rollback()
            }
        }
    }

    @Test
    fun verifiedVertexScopeRejectsAScalarShadowEvenWithoutAnExplicitSubclassRequest() {
        db.withSession { it.seed(ignoreNulls = false) }
        db.withTxSession { s ->
            val declared = plan("Parent", seq)
            s.inPhysicalIndexView({ error(it.detail.orEmpty()) }) { catalog ->
                assertEquals(COMPATIBLE, catalog.compareScalar(declared).status)
                val result = catalog.compareScalarOnVertexScope(declared)
                assertEquals(INCOMPATIBLE, result.status)
                assertContains(result.detail.orEmpty(), "Shadow.seq")
            }
        }
    }

    @Test
    fun catalogAbsenceWithoutBagRejectsOccupiedAliasAndUncertainName() {
        db.withSession { it.seed(ignoreNulls = false) }
        db.withSession { s ->
            s.beginReadOnly()
            val tx = s.activeTransaction
            try {
                val catalog = s.catalog()
                val version = tx.mutationVersion
                val planned = "Parent_out_reviewer_link_seq_unique"
                s.requireAbsentPhysicalIndexCatalogName(planned)

                fun refuse(name: String, diagnostic: String, reads: PhysicalIndexReads? = null): IllegalStateException {
                    val error = assertFailsWith<IllegalStateException> {
                        if (reads == null) s.requireAbsentPhysicalIndexCatalogName(name)
                        else s.requireAbsentPhysicalIndexCatalogName(name, reads)
                    }
                    assertContains(error.message.orEmpty(), "Index '$name': $diagnostic")
                    return error
                }
                refuse("Parent_tag", "INCOMPATIBLE. Planned index catalog name is occupied")
                refuse("Parent_spare", "INCOMPATIBLE. Planned index catalog name conflicts with alias 'Parent_Spare'")
                val incomplete = object : PhysicalIndexReads {
                    override fun roster(manager: IndexManagerAbstract, session: DatabaseSessionEmbedded): Collection<Index> =
                        super.roster(manager, session).filterNot { it.name == "Parent_tag" }
                }
                refuse("Parent_tag", "UNVERIFIABLE. Index roster, schema and exact lookup disagree", incomplete)
                val cause = IllegalStateException("Roster unavailable")
                assertSame(cause, refuse(planned, "UNVERIFIABLE. Cannot read index roster",
                    ObservedReads(afterRosterEntry = { throw cause })).cause)

                assertSame(tx, s.activeTransaction)
                assertEquals(version, tx.mutationVersion)
                assertEquals(catalog, s.catalog())
            } finally {
                tx.rollback()
            }
        }
    }

    private class ObservedReads(
        private val extra: Index? = null,
        private val afterRosterEntry: () -> Unit = {},
        private val afterPropertyRead: (String, String) -> Unit = { _, _ -> }
    ) : PhysicalIndexReads {
        var rosterReads = 0
        var rosterEntries = 0
        var extraNameReads = 0
        val owners = HashMap<String, Int>()
        val collections = HashMap<String, Int>()
        val fields = HashMap<Pair<String, String>, Int>()
        val pairs = HashMap<Pair<Set<String?>, Set<String?>>, Int>()

        override fun roster(manager: IndexManagerAbstract, session: DatabaseSessionEmbedded): Collection<Index> {
            rosterReads++
            val actual = super.roster(manager, session)
            return object : AbstractCollection<Index>() {
                override val size get() = actual.size
                override fun iterator(): Iterator<Index> {
                    val iterator = actual.iterator()
                    return object : Iterator<Index> by iterator {
                        override fun next(): Index {
                            val index = iterator.next()
                            rosterEntries++
                            afterRosterEntry()
                            // Keep planned entries intact for the comparator's identity checks.
                            if (index !== extra) return index
                            return object : Index by index {
                                override fun getName(): String = index.name.also { extraNameReads++ }
                            }
                        }
                    }
                }
            }
        }

        override fun owner(schema: Schema, name: String): SchemaClass? {
            owners.merge(name, 1, Int::plus)
            val actual = super.owner(schema, name) ?: return null
            return object : SchemaClass by actual {
                override fun getPolymorphicCollectionIds(): IntArray = actual.polymorphicCollectionIds.also {
                    collections.merge(name, 1, Int::plus)
                }

                override fun getProperty(propertyName: String): SchemaProperty? =
                    actual.getProperty(propertyName).also {
                        fields.merge(name to propertyName, 1, Int::plus)
                        afterPropertyRead(name, propertyName)
                    }
            }
        }

        override fun coversCollections(collections: Set<String?>, requested: Set<String?>): Boolean {
            pairs.merge(collections to requested, 1, Int::plus)
            return super.coversCollections(collections, requested)
        }
    }

    @Test fun defaultBooleanQueryPlans() = compareBooleanQueryPlans(indexed = false)
    @Test fun explicitlyIndexedBooleanQueryPlans() = compareBooleanQueryPlans(indexed = true)

    private fun compareBooleanQueryPlans(indexed: Boolean) {
        val owner = "ArchiveSample"
        val indexName = "ArchiveSample_archived"
        val archived = scalar(owner, "archived", BOOLEAN)
        val type = ModelIndexType(owner, scalars = listOf(ModelIndexScalar(archived, IndexingIntent.DEFAULT)))
        val explicit = type.copy(explicit = listOf(ExplicitModelIndex(listOf(archived), unique = false)))
        assertTrue(lowerPhysicalIndexPlan(planModelIndexes(listOf(type), autoIndex = true)).isEmpty())
        val explicitPlan = lowerPhysicalIndexPlan(planModelIndexes(listOf(explicit), autoIndex = true))
        assertEquals(indexName, explicitPlan.single().name)
        assertEquals(listOf<String?>("archived"), explicitPlan.single().keys)
        val initialCatalog = db.withSession { it.schema.indexes.toSet() }

        db.withTxSession { s ->
            val sample = s.schema.createVertexClass("ArchiveSample")
            sample.createProperty("ordinal", INTEGER)
            sample.createProperty("archived", BOOLEAN)
            if (indexed) {
                sample.createIndex("ArchiveSample_archived", "NOTUNIQUE", null,
                    mapOf<String, Any>("ignoreNullValues" to false), *arrayOf("archived"))
            }
        }
        val ordinals = 0 until 1_024
        val rare = (ordinals step 128).toSet()
        db.withTxSession { s ->
            for (ordinal in ordinals) {
                s.activeTransaction.newVertex(owner).apply {
                    setProperty("ordinal", ordinal)
                    setProperty("archived", ordinal in rare)
                }
            }
        }
        db.withTxSession { s ->
            assertEquals(initialCatalog + if (indexed) setOf(indexName) else emptySet(), s.schema.indexes)
            val comparison = s.comparePhysicalIndexes(explicitPlan).single()
            assertEquals(if (indexed) COMPATIBLE else CONFIRMED_MISSING, comparison.status, comparison.detail)
            for (value in listOf(true, false)) {
                s.activeTransaction.query("select from ArchiveSample where archived = ?", value).use { rows ->
                    val actual = rows.stream().map { assertNotNull(it.getProperty<Int>("ordinal")) }.toList().sorted()
                    val plan = assertNotNull(rows.executionPlan)
                    val indexes = plan.steps.filterIsInstance<FetchFromIndexStep>().map { it.indexName }
                    val scans = plan.steps.filterIsInstance<FetchFromClassExecutionStep>().map { it.className }
                    val evidence = "indexed=$indexed archived=$value rows=${actual.size} indexes=$indexes scans=$scans"
                    println(evidence)
                    assertEquals(ordinals.filter { (it in rare) == value }, actual, evidence)
                    assertEquals(if (indexed) listOf(indexName) else emptyList(), indexes, evidence)
                    assertEquals(if (indexed) emptyList() else listOf(owner), scans, evidence)
                }
            }
        }
    }

    @Test
    fun pendingIndexDisagreementIsNotAbsenceOrCompatibility() {
        db.withTxSession { it.schema.createVertexClass("Draft").createProperty("seq", INTEGER) }
        val planned = plan("Draft", scalar("Draft", "seq", INTEGER))
        db.withSession { s ->
            val tx = s.begin()
            try {
                assertEquals(CONFIRMED_MISSING, s.comparePhysicalIndexes(listOf(planned)).single().status)
                s.schema.getClass("Draft").createIndex("Draft_seq", "NOTUNIQUE", "seq")
                assertNotNull(s.sharedContext.indexManager.getIndex(s, "Draft_seq"))
                assertFalse(s.schema.indexExists("Draft_seq"))
                val result = s.comparePhysicalIndexes(listOf(planned)).single()
                assertEquals(UNVERIFIABLE, result.status)
                assertEquals("Index roster, schema and exact lookup disagree", result.detail)
                assertSame(tx, s.activeTransaction)
            } finally {
                tx.rollback()
            }
        }
        db.withTxSession { s ->
            assertEquals(CONFIRMED_MISSING, s.comparePhysicalIndexes(listOf(planned)).single().status)
        }
    }
}
