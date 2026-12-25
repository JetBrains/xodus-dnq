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
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package kotlinx.dnq

import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternal
import com.jetbrains.youtrackdb.internal.core.db.record.record.Direction
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.*
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.PropertyType.PRIMITIVE
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Endpoint.Reference
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ValueState
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.*

class DeclarationIndexPhaseTest {
    @Rule @JvmField
    val directory = TemporaryFolder(File(System.getProperty("exodus.tests.buildDirectory")))

    private val scalar = "Sub_rank_unique"
    private val solo = "Sub_out_Remote_unique"
    private val mixed = "Sub_out_Rel_zCode_unique"
    private val both = "Sub_out_Rel_out_Remote_unique"
    private val prep = setOf(scalar, solo)
    private val deferred = setOf(mixed, both)
    private val all = prep + deferred
    private val local = LinkSlotId("S", "back")
    private val remote = LinkSlotId("S", "other")
    private val slots = mapOf(IndexFieldAddress("Sub", 1, 0) to remote, IndexFieldAddress("Sub", 2, 1) to local,
        IndexFieldAddress("Sub", 3, 0) to local, IndexFieldAddress("Sub", 3, 1) to remote)
    private val covered = setOf("Sub", "Leaf", "Empty")
    private val capture = declarations()
    private val proof = FixtureEvidence()
    private val phase = DeclarationIndexPhases(capture, false, { snapshot ->
        assertSame(capture, snapshot)
        NativeLinkIndexAdapter { requested ->
            assertEquals(slots, requested)
            NativeLinkIndexResult.Complete(slots.mapValues { (_, slot) ->
                if (slot == local) ExpectedNativeLinkField("S", "out_Rel", "Rel", "Target")
                else ExpectedNativeLinkField("S", "out_Remote", "Remote", "Target")
            })
        }
    }, { snapshot -> assertSame(capture, snapshot); proof }, setOf("KeepHelper"))

    @Test
    fun buildsSelectedPopulatedIndexesThenRechecksAllAfterRollbackCommitAndReopen() {
        val ids = create()
        val before = session {
            withTx { assertBagStates(ids) }
            phase.build(this, prep, emptySet())
            assertFalse(schema.indexExists(mixed))
            assertFalse(schema.indexExists(both))
            val kept = indexIds(prep)
            val tx = begin()
            tx.loadVertex(ids.getValue("child")).setProperty("zCode", "FIRST")
            tx.rollback()
            phase.build(this, deferred, prep)
            assertEquals(kept, indexIds(prep))
            assertEntries(ids, "second")
            withTx { activeTransaction.loadVertex(ids.getValue("child")).setProperty("zCode", "CHANGED") }
            phase.verify(this, all)
            assertEntries(ids, "changed")
            indexIds(all)
        }
        session {
            phase.build(this, deferred, prep)
            phase.verify(this, all)
            assertEquals(before, indexIds(all))
            assertEntries(ids, "changed")
        }
    }

    @Test
    fun nativeWritesRollbackRejectDuplicateTargetsAndMaintainBothCompositeIndexes() {
        val ids = create()
        val child = ids.getValue("child")
        val target = ids.getValue("a")
        fun DatabaseSessionEmbedded.addTarget() {
            activeTransaction.loadVertex(child).addEdge(activeTransaction.loadVertex(target), edgeNames.getValue(local))
        }
        fun DatabaseSessionEmbedded.checkAddition() {
            phase.verify(this, all)
            withTx {
                val expected = listOf(child)
                assertEquals(expected, installed(mixed).getRids(this, CompositeKey("second", target)).use { it.toList() })
                assertEquals(expected, installed(both).getRids(this, CompositeKey(target, ids.getValue("b"))).use { it.toList() })
            }
        }
        val kept = session {
            phase.build(this, all, emptySet())
            val before = indexIds(all)
            val tx = begin()
            addTarget()
            tx.rollback()
            phase.verify(this, all)
            assertEntries(ids, "second")
            val duplicate = assertFailsWith<RecordDuplicatedException> {
                withTx {
                    activeTransaction.loadVertex(child).addEdge(activeTransaction.loadVertex(ids.getValue("d")),
                        edgeNames.getValue(remote))
                }
            }
            assertEquals(solo, duplicate.indexName)
            assertEquals(ids.getValue("d"), duplicate.key)
            phase.verify(this, all)
            assertEntries(ids, "second")
            withTx { addTarget() }
            checkAddition()
            before
        }
        session { checkAddition(); assertEquals(kept, indexIds(all)) }
    }

    @Test
    fun duplicatePreservesLogicalOrderCleansOnlyAttemptAndRetriesAfterCorrection() {
        val ids = create(duplicate = true)
        val kept = session {
            phase.build(this, prep, emptySet())
            indexIds(prep)
        }
        repeat(2) {
            session {
                val error = assertFailsWith<UniqueIndexViolationException> { phase.build(this, deferred, prep) }
                assertEquals("Sub", error.type)
                assertEquals("zCode", error.propertyName)
                assertContains(error.displayMessage, "[zCode, local]")
                val cause = assertIs<RecordDuplicatedException>(error.cause)
                assertEquals(mixed, cause.indexName)
                assertTrue(cause.suppressed.isEmpty())
                assertFalse(isTxActive)
                assertFalse(schema.indexExists(mixed))
                assertEquals(kept, indexIds(prep))
                assertEquals(ids, rows())
                phase.verify(this, prep)
            }
        }
        session {
            withTx { activeTransaction.loadVertex(ids.getValue("child")).setProperty("zCode", "Second") }
            phase.build(this, deferred, prep)
            assertEquals(kept, indexIds(prep))
            assertEntries(ids, "second")
        }
        session { phase.verify(this, all); assertEquals(kept, indexIds(prep)) }
    }

    @Test
    fun retainedIncompleteRegistrationBlocksCreationAndReuseEvenOnReopen() {
        val ids = create()
        val kept = session {
            phase.build(this, prep, emptySet())
            withTx {
                installed(solo).remove(activeTransaction, ids.getValue("a"), ids.getValue("parent"))
                installed(solo).put(activeTransaction, ids.getValue("a"), ids.getValue("sibling"))
            }
            indexIds(prep)
        }
        session {
            val error = assertFailsWith<IllegalStateException> { phase.build(this, deferred, prep) }
            assertContains(error.message.orEmpty(), "missingCount=1, unexpectedCount=1")
            assertFalse(schema.indexExists(mixed))
            assertFailsWith<IllegalStateException> { phase.build(this, prep, emptySet()) }
            assertEquals(kept, indexIds(prep))
            assertEquals(ids, rows())
        }
    }

    @Test
    fun missingPreparationFailedProofAndUncertainPostBuildReadNeverAuthorizeReplacement() {
        create()
        session {
            assertFailsWith<IllegalStateException> { phase.build(this, deferred, prep) }
            assertFailsWith<IllegalArgumentException> { phase.build(this, prep, prep) }
            assertFailsWith<IllegalArgumentException> { phase.build(this, setOf("KeepHelper"), emptySet()) }
            withTx { assertFailsWith<IllegalStateException> { phase.build(this, prep, emptySet()) } }
            proof.omitEmpty = true
            assertFailsWith<IllegalStateException> { phase.build(this, setOf(scalar), emptySet()) }
            proof.omitEmpty = false
            proof.omitOccurrence = true
            assertFailsWith<IllegalStateException> { phase.build(this, all, emptySet()) }
            proof.omitOccurrence = false
            proof.mutate = true
            assertFailsWith<IllegalStateException> { phase.build(this, prep, emptySet()) }
            assertFalse("mutation" in rows())
            proof.mutate = false
            proof.changeSchema = true
            val changed = assertFailsWith<IllegalStateException> { phase.build(this, prep, emptySet()) }
            assertContains(changed.message.orEmpty(), "unmodified committed view")
            proof.changeSchema = false
            withTx { assertNull(schema.getClass("Empty").getProperty("pending")) }
            assertTrue(all.none { schema.indexExists(it) })
            proof.failAfterCreate = true
            val error = assertFailsWith<IllegalStateException> { phase.build(this, prep, emptySet()) }
            assertContains(error.message.orEmpty(), "unavailable after create")
            val kept = indexIds(prep)
            proof.failAfterCreate = false
            phase.build(this, prep, emptySet())
            assertEquals(kept, indexIds(prep))
        }
    }

    @Test
    fun bareLaterIndexCannotAuthorizeAnEarlierScalarBuild() {
        create()
        session {
            schema.getClass("Sub").createIndex(mixed, "UNIQUE", null, mapOf("ignoreNullValues" to false),
                *arrayOf("zCode", "out_Rel"))
            val kept = indexIds(setOf(mixed))
            val error = assertFailsWith<IllegalStateException> { phase.build(this, setOf(scalar), emptySet()) }
            assertContains(error.message.orEmpty(), "INCOMPATIBLE")
            assertFalse(schema.indexExists(scalar))
            assertEquals(kept, indexIds(setOf(mixed)))
        }
    }

    @Test
    fun priorFailedUniqueRegistrationIsNeitherReusedNorCleanedAsOurAttempt() {
        val ids = create(duplicate = true)
        val before = session {
            assertFailsWith<RecordDuplicatedException> {
                schema.getClass("Sub").createIndex(mixed, "UNIQUE", null, mapOf("ignoreNullValues" to false),
                    *arrayOf("zCode", "out_Rel by value"))
            }
            indexIds(setOf(mixed))
        }
        session {
            val failure = assertFailsWith<IllegalStateException> { phase.build(this, all, emptySet()) }
            assertContains(failure.message.orEmpty(), "missingCount=")
            assertFalse(schema.indexExists(scalar))
            assertEquals(before, indexIds(setOf(mixed)))
            assertEquals(ids, rows())
        }
    }

    @Test
    fun wrongStoredSecondaryBlocksBeforeAnySelectedWrite() = wrongStoredPair(primary = false)

    @Test
    fun wrongStoredPrimaryBlocksEvenWithTheRightTarget() = wrongStoredPair(primary = true)

    private fun wrongStoredPair(primary: Boolean) {
        val ids = create()
        session {
            withTx {
                val owner = activeTransaction.loadVertex(ids.getValue("child")) as EntityImpl
                val other = activeTransaction.loadVertex(ids.getValue("parent")) as EntityImpl
                val edge = (if (primary) other else owner).rawBag("out_Remote")!!.iterator().next().primaryRid()
                val target = ids.getValue(if (primary) "b" else "c")
                owner.setPropertyInternal("out_Remote", LinkBag(this).apply { add(edge, target) })
            }
            val error = assertFailsWith<IllegalStateException> { phase.build(this, prep, emptySet()) }
            assertContains(error.message.orEmpty(), "Wrong stored pair")
            assertTrue(all.none { schema.indexExists(it) })
        }
    }

    private fun DatabaseSessionEmbedded.assertBagStates(ids: Map<String, RID>) {
        fun live(marker: String, field: String) = (activeTransaction.loadVertex(ids.getValue(marker)) as EntityImpl)
            .rawEntries.filter { it.key == field && it.value.exists() }
        assertTrue(live("absent", "out_Rel").isEmpty())
        assertTrue(live("absent", "out_Remote").isEmpty())
        assertNull(live("null", "out_Rel").single().value.value)
        val empty = assertIs<LinkBag>(live("empty", "out_Remote").single().value.value)
        assertFalse(empty.iterator().hasNext())
    }

    private fun DatabaseSessionEmbedded.assertEntries(ids: Map<String, RID>, childKey: String) = withTx {
        assertBagStates(ids)
        val parent = ids.getValue("parent")
        val child = ids.getValue("child")
        val absent = ids.getValue("absent")
        val empty = ids.getValue("empty")
        val explicitNull = ids.getValue("null")
        val a = ids.getValue("a")
        val b = ids.getValue("b")
        val c = ids.getValue("c")
        val d = ids.getValue("d")
        fun entries(name: String): Set<Pair<Any?, RID>> = buildSet {
            val index = installed(name)
            index.stream(this@assertEntries).use { rows -> for (pair in rows) add(pair.first to pair.second) }
            index.getNullKeyRids(this@assertEntries, true).use { rows -> for (id in rows) add(null to id) }
        }
        assertEquals(listOf("zCode collate ci", "out_Rel by value"), installed(mixed).definition.fieldsToIndex)
        assertEquals(setOf(1 to parent, 2 to child, 3 to absent, 4 to empty, 5 to explicitNull), entries(scalar))
        assertEquals(setOf(a to parent, c to parent, b to child, null to absent, d to explicitNull), entries(solo))
        assertEquals(setOf(CompositeKey("first", b) to parent, CompositeKey("first", c) to parent,
            CompositeKey(childKey, b) to child, CompositeKey("third", null) to absent,
            CompositeKey("fourth", a) to empty, CompositeKey("fifth", null) to explicitNull), entries(mixed))
        assertEquals(setOf(CompositeKey(b, a) to parent, CompositeKey(b, c) to parent, CompositeKey(c, a) to parent,
            CompositeKey(c, c) to parent, CompositeKey(b, b) to child, CompositeKey(null, null) to absent,
            CompositeKey(a, null) to empty, CompositeKey(null, d) to explicitNull), entries(both))
    }

    // Closed disposable writer and verifier. Neither is a production relationship implementation.
    private val edgeNames = mapOf(local to "Rel", remote to "Remote")
    private inner class FixtureEvidence : NativeIndexPhaseEvidence {
        var omitEmpty = false
        var omitOccurrence = false
        var mutate = false
        var changeSchema = false
        var failAfterCreate = false
        private var view: Any? = null

        override fun readVerified(session: DatabaseSessionEmbedded, requests: Map<IndexFieldAddress, NativeLinkBindingRequest>)
            : NativeLinkBindingEvidence {
            view = session.activeTransaction
            check(requests.keys == slots.keys)
            return NativeLinkBindingEvidence.Complete(requests.mapValues { (address, request) ->
                val slot = capture.indexLinkSlots.getValue(address)
                check(slot == request.slot && request.sourceClasses == covered)
                val endpoint = capture.declarations.types.getValue(slot.host).endpoints.single { it.property.kotlinName == slot.key }
                val edge = edgeNames.getValue(slot)
                val name = Vertex.getEdgeLinkFieldName(Direction.OUT, edge)
                for (owner in covered) {
                    val installed = session.schema.getClass(owner).getProperty(name)
                    check(installed.ownerClass.name == "S" && installed.type == LINKBAG && installed.linkedClass.name == edge)
                }
                val target = session.schema.getClass(edge).getProperty("in").linkedClass.name
                check(target == endpoint.oppositeType)
                val scope = if (omitEmpty && address.indexPosition == 3) covered - "Empty" else covered
                VerifiedNativeLinkBinding(slot, scope, "S", name, edge, target)
            })
        }

        override fun readMembership(
            session: DatabaseSessionEmbedded,
            requests: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
            requireEmpty: Boolean,
        ): CheckedIndexMembership {
            check(view === session.activeTransaction)
            if (failAfterCreate && session.schema.indexExists(solo)) error("unavailable after create")
            val origin = CommittedIndexView(session)
            val inventory = YouTrackDbRelationshipEvidenceReader().read(session)
            val sources = inventory.vertices.groupBy { it.concrete }
            val edges = inventory.edges.groupBy { (it.source as Reference).id to it.concrete }
            val bags = buildMap {
                for ((address, binding) in requests) {
                    check(slots.getValue(address) == binding.slot)
                    val link = NativeIndexComponent.LinkBagByValue(binding.declaringClass, binding.propertyName, binding.edgeClass)
                    for (name in covered) getOrPut(IndexBagField(name, link)) {
                        check(name in inventory.completedVertexExtents)
                        sources[name].orEmpty().associate { source ->
                            val id = source.id.rid()
                            val targets = edges[source.id to binding.edgeClass].orEmpty().associate {
                                it.id.rid() to (it.target as Reference).id.rid()
                            }
                            val row = session.activeTransaction.loadVertex(id) as EntityImpl
                            val stored = row.rawBag(link.property)?.iterator()?.asSequence()
                                ?.map { it.primaryRid() to it.secondaryRid() }?.toList().orEmpty()
                            check(stored.size == targets.size && stored.toMap() == targets) { "Wrong stored pair for $address on $id" }
                            val state = when (source.fields[link.property]?.state) {
                                null -> VerifiedIndexBag.State.ABSENT
                                ValueState.NULL -> VerifiedIndexBag.State.NULL
                                ValueState.EMPTY -> VerifiedIndexBag.State.EMPTY
                                ValueState.POPULATED -> VerifiedIndexBag.State.POPULATED
                                else -> error("Unverified bag")
                            }
                            id to VerifiedIndexBag(state, targets)
                        }
                    }
                }
            }
            if (mutate) session.activeTransaction.newVertex("Target").setProperty("marker", "mutation")
            if (changeSchema) session.schema.getClass("Empty").createProperty("pending", STRING)
            val checked = if (omitOccurrence) requests - IndexFieldAddress("Sub", 3, 1) else requests
            return CheckedIndexMembership(checked, VerifiedIndexMembership(origin, bags))
        }
    }

    private fun declarations(): CompleteDeclarationCapture {
        fun end(key: String, dbName: String) = EndpointDeclaration(DeclarationPropertyId("S", key), dbName, dbName,
            "Target", null, null, _0_n, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
        fun scalar(key: String, type: String) = ScalarDeclaration(DeclarationPropertyId("S", key), key, PRIMITIVE, type,
            null, IndexingIntent.DEFAULT, DeclarationRequirement.OPTIONAL)
        val keys = listOf(listOf("rank"), listOf("other"), listOf("zCode", "back"), listOf("back", "other"))
        val indexes = keys.map { fields -> IndexDeclaration("Sub", fields.map { key ->
            when (key) {
                "back" -> IndexFieldDeclaration("local", false)
                "other" -> IndexFieldDeclaration("remote", false)
                else -> IndexFieldDeclaration(key, true)
            }
        }) }
        val types = listOf(TypeDeclaration("S", false, emptyList(), NATURAL,
            scalars = listOf(scalar("zCode", "String"), scalar("rank", "Int")),
            endpoints = listOf(end("back", "local"), end("other", "remote"))),
            TypeDeclaration("Sub", false, listOf("S"), NATURAL, indexes = indexes),
            TypeDeclaration("Leaf", false, listOf("S", "Sub"), NATURAL),
            TypeDeclaration("Empty", false, listOf("S", "Sub"), NATURAL),
            TypeDeclaration("Sibling", false, listOf("S"), NATURAL),
            TypeDeclaration("Target", false, emptyList(), NATURAL)).associateBy { it.name }
        return CompleteDeclarationCapture(ModelDeclarations(types), slots.values.associateWith { LinkProvenance(NATURAL, emptyList(), "S") },
            emptyList(), emptyList(), mapOf(ScalarSlotId("S", "rank") to null, ScalarSlotId("S", "zCode") to null),
            types.mapValues { emptyList() }, types.mapValues { if (it.key == "Sub") keys else emptyList() }, slots)
    }

    private fun create(duplicate: Boolean = false) = session(create = true) {
        withTx {
            val base = schema.createVertexClass("S")
            val owner = schema.createClass("Sub", base)
            schema.createClass("Leaf", owner)
            schema.createClass("Empty", owner)
            schema.createClass("Sibling", base)
            val target = schema.createVertexClass("Target")
            base.createProperty("zCode", STRING).setCollate("ci")
            base.createProperty("rank", INTEGER)
            base.createProperty("oldHelper", LINKBAG, target)
            for (name in edgeNames.values) {
                val edge = schema.createClass(name, schema.getClass("E"))
                edge.createProperty("out", LINK, base)
                edge.createProperty("in", LINK, target)
                base.createProperty("out_$name", LINKBAG, edge)
            }
            fun row(type: String, marker: String, rank: Int? = null, code: String? = null) = activeTransaction.newVertex(type).also {
                it.setProperty("marker", marker)
                if (rank != null) it.setProperty("rank", rank)
                if (code != null) it.setProperty("zCode", code)
            }
            val a = row("Target", "a")
            val b = row("Target", "b")
            val c = row("Target", "c")
            val d = row("Target", "d")
            val parent = row("Sub", "parent", 1, "First")
            repeat(2) { parent.addEdge(b, edgeNames.getValue(local)) }
            parent.addEdge(c, edgeNames.getValue(local))
            parent.addEdge(a, edgeNames.getValue(remote))
            parent.addEdge(c, edgeNames.getValue(remote))
            val child = row("Leaf", "child", 2, if (duplicate) "FIRST" else "Second")
            child.addEdge(b, edgeNames.getValue(local))
            child.addEdge(b, edgeNames.getValue(remote))
            row("Sub", "absent", 3, "Third")
            val empty = row("Sub", "empty", 4, "Fourth")
            empty.addEdge(a, edgeNames.getValue(local))
            (empty as EntityImpl).setPropertyInternal("out_Remote", LinkBag(this))
            val explicitNull = row("Sub", "null", 5, "Fifth")
            explicitNull.addEdge(d, edgeNames.getValue(remote))
            (explicitNull as EntityImpl).setPropertyInternal("out_Rel", null)
            row("Sibling", "sibling", 1, "First").addEdge(a, edgeNames.getValue(remote))
        }
        schema.getClass("S").createIndex("KeepHelper", "NOTUNIQUE", null, mapOf("ignoreNullValues" to false), *arrayOf("oldHelper"))
        rows()
    }

    private fun Physical.rid(): RID = RecordId(collection, position)
    private fun EntityImpl.rawBag(name: String) = rawEntries.singleOrNull { it.key == name && it.value.exists() }?.value?.value as LinkBag?
    private fun DatabaseSessionEmbedded.installed(name: String) = assertNotNull(sharedContext.indexManager.getIndex(this, name))
    private fun DatabaseSessionEmbedded.indexIds(names: Set<String>) = withTx { (names + "KeepHelper").associateWith { installed(it).indexId } }
    private fun DatabaseSessionEmbedded.rows() = withTx {
        activeTransaction.query("select from V").use { result ->
            result.vertexStream().use { rows -> rows.toList().associate { assertNotNull(it.getProperty<String>("marker")) to it.identity } }
        }
    }

    private fun <T> session(create: Boolean = false, action: DatabaseSessionEmbedded.() -> T): T {
        val factory = YouTrackDBInternal.embedded(directory.root.absolutePath, YouTrackDBConfig.defaultConfig(), false)
        return factory.newYouTrackDb().use { db ->
            if (create) db.create("phases", DatabaseType.DISK, "admin", "password", "admin")
            db.open("phases", "admin", "password").use(action)
        }
    }
}
