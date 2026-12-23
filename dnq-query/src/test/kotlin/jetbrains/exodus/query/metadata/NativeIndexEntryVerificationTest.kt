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

import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternal
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.BINARY
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.query.metadata.NativeIndexEntryCheck.DefinitionRejected
import jetbrains.exodus.query.metadata.NativeIndexEntryCheck.Different
import jetbrains.exodus.query.metadata.NativeIndexEntryCheck.Verified
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame

class NativeIndexEntryVerificationTest {
    @Rule @JvmField
    val temporaryFolder = TemporaryFolder(File(System.getProperty("exodus.tests.buildDirectory")))

    private val rel = NativeIndexComponent.LinkBagByValue("Parent", "out_Rel", "Rel")
    private val other = NativeIndexComponent.LinkBagByValue("Parent", "out_Other", "Other")
    private val code = NativeIndexComponent.Scalar(ModelIndexField(
        IndexFieldDeclaration("code", true), DeclarationPropertyId("Parent", "code"),
        BINARY, DefaultCollate::class.java.name, optional = true, options = emptyMap()
    ))
    private val solo = NativeIndexDefinition("Native_solo", "Source", listOf(rel), unique = false, includesNulls = true)
    private val mixed = NativeIndexDefinition("Native_mixed", "Source", listOf(rel, code), unique = true, includesNulls = true)
    private val both = NativeIndexDefinition("Native_both", "Source", listOf(rel, other), unique = false, includesNulls = false)

    @Test
    fun verifiesCompleteEntriesInReopenedCallerView() = fixture {
        readCommitted {
            val tx = activeTransaction
            val ids = recordIds()
            val plan = expectations(ids)
            val indexIds = plan.map { installed(it.definition.name).indexId }

            assertEquals(listOf(Verified, Verified, Verified), verifyNativeIndexEntries(plan))
            assertSame(tx, activeTransaction)
            assertEquals(ids, recordIds())
            assertEquals(indexIds, plan.map { installed(it.definition.name).indexId })
        }
    }

    @Test
    fun derivesOrderedKeysFromCoveredSourcesAndCheckedMembershipOnly() = fixture {
        readCommitted {
            val ids = recordIds()
            val classes = setOf("Source", "Leaf")
            val plan = listOf(solo, mixed, both).map {
                IndexEntrySource(it.name, classes, it.components, it.includesNulls, installed = true)
            } + IndexEntrySource("scalar", classes, listOf(code), includesNulls = true, installed = true)
            val origin = CommittedIndexView(this)
            val bags = checkedBags(ids)
            val entries = readIndexSources(plan, VerifiedIndexMembership(origin, bags))
            for ((definition, expected) in expectations(ids)) assertEquals(expected, entries.getValue(definition.name))
            assertEquals(mapOf("source" to 7, "leaf" to 8, "absent" to 9, "null" to 10, "empty" to 11)
                .mapTo(hashSetOf()) { (marker, value) -> NativeIndexEntry(byteArrayOf(value.toByte()), ids.getValue(marker)) },
                entries.getValue("scalar"))

            val field = IndexBagField("Source", rel)
            val sources = bags.getValue(field)
            for (incomplete in listOf(
                bags - IndexBagField("Leaf", other),
                bags + (field to (sources - ids.getValue("absent"))),
                bags + (field to (sources + (ids.getValue("sibling") to VerifiedIndexBag(VerifiedIndexBag.State.ABSENT))))
            )) {
                assertFailsWith<IllegalStateException> { readIndexSources(plan, VerifiedIndexMembership(origin, incomplete)) }
            }
        }
        lateinit var stale: VerifiedIndexMembership
        readCommitted { stale = VerifiedIndexMembership(CommittedIndexView(this), checkedBags(recordIds())) }
        readCommitted { assertFailsWith<IllegalStateException> { readIndexSources(emptyList(), stale) } }
    }

    @Test
    fun checksPendingMembershipWithoutDerivingPendingKeysAlongsideAnInstalledScalar() = fixture {
        readCommitted {
            val ids = recordIds()
            val classes = setOf("Source", "Leaf")
            val pending = IndexEntrySource("pending", classes, listOf(rel, other), includesNulls = true, installed = false)
            val label = NativeIndexComponent.Scalar(ModelIndexField(
                IndexFieldDeclaration("label", true), DeclarationPropertyId("Parent", "label"),
                STRING, CaseInsensitiveCollate::class.java.name, optional = true, options = emptyMap()
            ))
            val scalar = IndexEntrySource("label", classes, listOf(label), includesNulls = false, installed = true)
            val origin = CommittedIndexView(this)
            val bags = checkedBags(ids)
            val membership = VerifiedIndexMembership(origin, bags)
            assertEquals(emptyMap(), readIndexSources(listOf(pending), membership))
            val entries = readIndexSources(listOf(scalar, pending), membership)
            assertEquals(setOf("label"), entries.keys)
            assertEquals(setOf(NativeIndexEntry("case", ids.getValue("source"))), entries.getValue("label"))
            val incomplete = VerifiedIndexMembership(origin, bags - IndexBagField("Leaf", rel))
            assertFailsWith<IllegalStateException> { readIndexSources(listOf(pending), incomplete) }
            assertFailsWith<IllegalStateException> { readIndexSources(listOf(scalar, pending), incomplete) }
        }
    }

    private fun DatabaseSessionEmbedded.checkedBags(ids: Map<String, RID>): Map<IndexBagField, Map<RID, VerifiedIndexBag>> {
        val inventory = YouTrackDbRelationshipEvidenceReader().read(this)
        val byPhysical = ids.values.associateBy { YouTrackDbRelationshipEvidenceReader.Physical(it.collectionId, it.collectionPosition) }
        val bySource = inventory.edges.groupBy { (it.source as YouTrackDbRelationshipEvidenceReader.Endpoint.Reference).id }
        return buildMap {
            for (owner in listOf("Source", "Leaf")) for (link in listOf(rel, other)) {
                val rows = inventory.vertices.filter { it.concrete == owner }
                put(IndexBagField(owner, link), rows.associate { source ->
                    val targets = bySource[source.id].orEmpty().filter { it.concrete == link.edgeClass }.associate {
                        val edge: RID = RecordId(it.id.collection, it.id.position)
                        edge to byPhysical.getValue((it.target as YouTrackDbRelationshipEvidenceReader.Endpoint.Reference).id)
                    }
                    val rid = byPhysical.getValue(source.id)
                    val row = activeTransaction.loadVertex(rid) as EntityImpl
                    val bag = row.rawEntries.singleOrNull { it.key == link.property && it.value.exists() }?.value?.value
                    val pairs = (bag as LinkBag?)?.iterator()?.asSequence()?.map { it.primaryRid() to it.secondaryRid() }
                        ?.toList().orEmpty()
                    check(pairs.size == targets.size && pairs.toMap() == targets) { "Incorrect stored pair on $rid" }
                    val state = when (source.fields[link.property]?.state) {
                        null -> VerifiedIndexBag.State.ABSENT
                        YouTrackDbRelationshipEvidenceReader.ValueState.NULL -> VerifiedIndexBag.State.NULL
                        YouTrackDbRelationshipEvidenceReader.ValueState.EMPTY -> VerifiedIndexBag.State.EMPTY
                        YouTrackDbRelationshipEvidenceReader.ValueState.POPULATED -> VerifiedIndexBag.State.POPULATED
                        else -> error("Invalid bag at ${source.id}")
                    }
                    rid to VerifiedIndexBag(state, targets)
                })
            }
        }
    }

    @Test
    fun rejectsMissingAndExtraPairsDespiteCompatibleDefinitions() = fixture {
        readCommitted {
            assertEquals(listOf(Verified, Verified, Verified), verifyNativeIndexEntries(expectations(recordIds())))
        }
        // Damage only the disposable indexes, independently of the records that define the oracle.
        withTx {
            val tx = activeTransaction
            val ids = recordIds()
            installed("Native_solo").apply {
                remove(tx, null, ids.getValue("absent"))
                put(tx, null, ids.getValue("sibling"))
            }
            // Every expected mixed pair still exists. The extra key points at a real but unrelated target.
            installed("Native_mixed").put(tx, CompositeKey(ids.getValue("a"), byteArrayOf(7)), ids.getValue("source"))
            installed("Native_both").apply {
                remove(tx, CompositeKey(ids.getValue("b"), ids.getValue("a")), ids.getValue("source"))
                put(tx, CompositeKey(ids.getValue("a"), ids.getValue("b")), ids.getValue("source"))
            }
        }
        readCommitted {
            val ids = recordIds()
            val plan = expectations(ids)
            assertEquals(List(3) { PhysicalIndexStatus.COMPATIBLE },
                compareNativeIndexDefinitions(plan.map { it.definition }).map { it.status })
            val source = ids.getValue("source")
            val a = ids.getValue("a")
            val b = ids.getValue("b")
            assertEquals(listOf(
                Different(1, 1, NativeIndexEntry(null, ids.getValue("absent")), NativeIndexEntry(null, ids.getValue("sibling"))),
                Different(0, 1, null, NativeIndexEntry(CompositeKey(a, byteArrayOf(7)), source)),
                Different(1, 1, NativeIndexEntry(CompositeKey(b, a), source), NativeIndexEntry(CompositeKey(a, b), source))
            ), verifyNativeIndexEntries(plan))
        }
    }

    @Test
    fun rejectsReversedRecordRolesAndUnexpectedStandaloneNullInCompositeIndex() = fixture {
        withTx {
            val tx = activeTransaction
            val ids = recordIds()
            val source = ids.getValue("source")
            val target = ids.getValue("b")
            installed("Native_solo").apply {
                remove(tx, target, source)
                put(tx, source, target)
            }
            // The null-excluding composite has no expected standalone null but its bucket still needs checking.
            installed("Native_both").put(tx, null, source)
        }
        readCommitted {
            val ids = recordIds()
            val source = ids.getValue("source")
            val target = ids.getValue("b")
            assertEquals(listOf(
                Different(1, 1, NativeIndexEntry(target, source), NativeIndexEntry(source, target)),
                Verified,
                Different(0, 1, null, NativeIndexEntry(null, source))
            ), verifyNativeIndexEntries(expectations(ids)))
        }
    }

    @Test
    fun compatibleEntriesCannotSubstituteForInstalledDefinition() = fixture {
        readCommitted {
            val plan = expectations(recordIds())
            val absent = ExpectedNativeIndexEntries(solo.copy(name = "Never_installed"), emptySet())
            val bare = ExpectedNativeIndexEntries(solo.copy(name = "Native_bare"), emptySet())
            val reversed = plan[1].copy(definition = mixed.copy(components = listOf(code, rel)))
            val checks = verifyNativeIndexEntries(listOf(absent, bare, reversed, plan[2]))
            assertEquals(PhysicalIndexStatus.CONFIRMED_MISSING, assertIs<DefinitionRejected>(checks[0]).check.status)
            assertEquals(PhysicalIndexStatus.INCOMPATIBLE, assertIs<DefinitionRejected>(checks[1]).check.status)
            assertEquals(PhysicalIndexStatus.INCOMPATIBLE, assertIs<DefinitionRejected>(checks[2]).check.status)
            assertEquals(Verified, checks[3])
        }
    }

    @Test
    fun rejectsPendingSchemaEvenWhenTheCommittedIndexContentsStillMatch() = fixture {
        val tx = begin()
        try {
            val origin = CommittedIndexView(this)
            val ids = recordIds()
            val bags = checkedBags(ids)
            schema.getClass("Leaf").createProperty("pending", STRING)
            assertNotNull(txSchemaState)
            assertFailsWith<IllegalStateException> { readIndexSources(emptyList(), VerifiedIndexMembership(origin, bags)) }
            assertFailsWith<IllegalStateException> { verifyNativeIndexEntries(expectations(ids)) }
            assertSame(tx, activeTransaction)
        } finally {
            tx.rollback()
        }
        readCommitted {
            assertEquals(null, schema.getClass("Leaf").getProperty("pending"))
            assertEquals(listOf(Verified, Verified, Verified), verifyNativeIndexEntries(expectations(recordIds())))
        }
    }

    @Test
    fun refusesPendingIndexWritesWithoutClosingTheCallerTransaction() = fixture {
        val tx = begin()
        try {
            val ids = recordIds()
            installed("Native_solo").put(tx, ids.getValue("a"), ids.getValue("source"))
            assertFailsWith<IllegalStateException> { verifyNativeIndexEntries(expectations(ids)) }
            assertSame(tx, activeTransaction)
        } finally {
            tx.rollback()
        }
        readCommitted {
            assertEquals(listOf(Verified, Verified, Verified), verifyNativeIndexEntries(expectations(recordIds())))
        }
    }

    private fun expectations(ids: Map<String, RID>): List<ExpectedNativeIndexEntries> {
        // Literal row/edge fixtures plus independently read identities; no indexed keys or extraction.
        fun entry(key: Any?, owner: String) = NativeIndexEntry(key, ids.getValue(owner))
        fun mixedKey(target: String?, code: Byte) = CompositeKey(target?.let(ids::getValue), byteArrayOf(code))
        return listOf(
            ExpectedNativeIndexEntries(solo, setOf(
                entry(ids.getValue("b"), "source"), entry(ids.getValue("b"), "leaf"), entry(ids.getValue("a"), "leaf"),
                entry(null, "absent"), entry(null, "null")
            )),
            ExpectedNativeIndexEntries(mixed, setOf(
                entry(mixedKey("b", 7), "source"), entry(mixedKey("b", 8), "leaf"), entry(mixedKey("a", 8), "leaf"),
                entry(mixedKey(null, 9), "absent"), entry(mixedKey(null, 10), "null"), entry(mixedKey(null, 11), "empty")
            )),
            ExpectedNativeIndexEntries(both, setOf(
                entry(CompositeKey(ids.getValue("b"), ids.getValue("a")), "source"),
                entry(CompositeKey(ids.getValue("b"), ids.getValue("b")), "source")
            ))
        )
    }

    private fun fixture(action: DatabaseSessionEmbedded.() -> Unit) {
        open().use { db ->
            db.create("native", DatabaseType.DISK, "admin", "password", "admin")
            db.open("native", "admin", "password").use { session ->
                session.seedRows()
                val source = session.schema.getClass("Source")
                source.install("Native_solo", "NOTUNIQUE", false, "out_Rel by value")
                source.install("Native_mixed", "UNIQUE", false, "out_Rel by value", "code")
                source.install("Native_both", "NOTUNIQUE", true, "out_Rel by value", "out_Other by value")
                source.install("Native_bare", "NOTUNIQUE", false, "out_Rel")
            }
        }
        open().use { db -> db.open("native", "admin", "password").use(action) }
    }

    private fun DatabaseSessionEmbedded.seedRows() = withTx {
        val parent = schema.createVertexClass("Parent")
        val source = schema.createClass("Source", parent)
        schema.createClass("Leaf", source)
        schema.createClass("Sibling", parent)
        schema.createVertexClass("Target")
        val relClass = schema.createEdgeClass("Rel")
        val otherClass = schema.createEdgeClass("Other")
        parent.createProperty("code", BINARY)
        parent.createProperty("label", STRING).setCollate("ci")
        parent.createProperty("out_Rel", LINKBAG, relClass)
        parent.createProperty("out_Other", LINKBAG, otherClass)

        val tx = activeTransaction
        fun row(type: String, marker: String, code: Byte? = null) = tx.newVertex(type).also {
            it.setProperty("marker", marker)
            if (code != null) it.setProperty("code", byteArrayOf(code))
        }
        val a = row("Target", "a")
        val b = row("Target", "b")
        val owner = row("Source", "source", 7)
        owner.setProperty("label", "CaSe")
        repeat(2) { owner.addEdge(b, "Rel") }
        owner.addEdge(a, "Other")
        owner.addEdge(b, "Other")
        val leaf = row("Leaf", "leaf", 8)
        leaf.addEdge(b, "Rel")
        leaf.addEdge(a, "Rel")
        row("Source", "absent", 9)
        (row("Source", "null", 10) as EntityImpl).setPropertyInternal("out_Rel", null)
        (row("Source", "empty", 11) as EntityImpl).setPropertyInternal("out_Rel", LinkBag(this))
        row("Sibling", "sibling", 12).addEdge(b, "Rel")
    }

    private fun DatabaseSessionEmbedded.readCommitted(action: DatabaseSessionEmbedded.() -> Unit) {
        beginReadOnly()
        val tx = activeTransaction
        try {
            action()
        } finally {
            tx.rollback()
        }
    }

    private fun DatabaseSessionEmbedded.recordIds(): Map<String, RID> = buildMap {
        for (type in listOf("Source", "Sibling", "Target")) {
            activeTransaction.query("select from $type").use { result ->
                result.vertexStream().use { rows ->
                    for (row in rows) put(assertNotNull(row.getProperty<String>("marker")), row.identity)
                }
            }
        }
    }

    private fun DatabaseSessionEmbedded.installed(name: String) = assertNotNull(sharedContext.indexManager.getIndex(this, name))

    private fun SchemaClass.install(name: String, kind: String, ignoreNulls: Boolean, vararg fields: String) =
        createIndex(name, kind, null, mapOf("ignoreNullValues" to ignoreNulls), *fields)

    private fun open() = YouTrackDBInternal.embedded(
        temporaryFolder.root.absolutePath, YouTrackDBConfig.defaultConfig(), false
    ).newYouTrackDb()
}
