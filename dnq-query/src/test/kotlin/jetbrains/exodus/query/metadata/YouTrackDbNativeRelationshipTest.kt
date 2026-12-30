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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.EntityLinkListImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.DBRecord
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.db.record.record.Identifiable
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.db.record.record.RecordHook
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.id.RecordId
import com.jetbrains.youtrackdb.internal.core.iterator.RecordIteratorCollection
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.testutil.InMemoryYouTrackDB
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YouTrackDbNativeRelationshipTest {
    @Rule @JvmField
    val db = InMemoryYouTrackDB(initializeIssueSchema = false, autoInitializeSchemaBuddy = false)

    @Before
    fun reportEngine() {
        val location = checkNotNull(YouTrackDBImpl::class.java.protectionDomain.codeSource?.location)
        println("Native relationship engine archive: $location")
    }

    @Test
    fun lateTypedDeclarationsAreLiveAndInherited() {
        createClasses()
        write {
            assertUndeclared(schema, "live before DDL")
            val beforeDdl = assertNotNull(metadata.immutableSchemaSnapshot)
            assertUndeclared(beforeDdl, "snapshot before DDL")
            val base = schema.getClass(NODE)
            base.createProperty(OUT, PropertyType.LINKBAG, schema.getClass(REL)).setMin("1").setMax("5")
            base.createProperty(IN, PropertyType.LINKBAG, schema.getClass(REL)).setMin("2").setMax("7")
            assertTyped(schema, "live writer")
            assertUndeclared(beforeDdl, "retained pre-DDL snapshot")
            assertTyped(assertNotNull(metadata.immutableSchemaSnapshot), "snapshot acquired after DDL")
        }
        observe { assertTyped(schema, "fresh after commit") }
    }

    private fun assertUndeclared(schema: Schema, phase: String) {
        for (name in listOf(NODE, CHILD)) {
            val cls = schema.getClass(name)
            for (field in listOf(OUT, IN)) {
                assertFalse(cls.declaredProperties.any { it.name == field }, "$phase: $name declares $field")
                assertNull(cls.getProperty(field), "$phase: $name inherits $field")
            }
        }
    }

    private fun assertTyped(schema: Schema, phase: String) {
        fun facts(p: SchemaProperty) = listOf(p.name, p.type, p.ownerClass.name, p.linkedClass?.name, p.min, p.max)
        val base = schema.getClass(NODE)
        val child = schema.getClass(CHILD)
        assertEquals(listOf(NODE), child.superClassesNames, phase)
        for ((field, min, max) in listOf(Triple(OUT, "1", "5"), Triple(IN, "2", "7"))) {
            val expected = listOf(field, PropertyType.LINKBAG, NODE, REL, min, max)
            assertEquals(expected, facts(base.declaredProperties.single { it.name == field }), "$phase base $field")
            assertFalse(child.declaredProperties.any { it.name == field }, "$phase child $field ownership")
            assertEquals(expected, facts(assertNotNull(child.getProperty(field))), "$phase inherited $field")
        }
    }

    @Test
    fun exactScanFindsUnlistedEdgeWithoutLoadingEitherEndpoint() {
        createClasses()
        write { node("source").connect(node("target"), "unlisted") }
        val (vertices, edgeRid) = observe {
            val owners = marked(NODE, setOf("source", "target")).mapValues { it.value.checkedRid(true) }
            owners to loneEdge().checkedRid(true)
        }
        val source = vertices.getValue("source")
        val target = vertices.getValue("target")
        write {
            val owners = marked(NODE, vertices.keys)
            for ((marker, field, opposite) in listOf(Triple("source", OUT, target), Triple("target", IN, source))) {
                val owner = owners.getValue(marker)
                assertEquals(vertices.getValue(marker), owner.rid())
                assertEquals(listOf(BagMember(edgeRid, opposite)), owner.members(field), "$marker $field original pair")
                assertTrue(assertIs<LinkBag>(owner.raw(field)).remove(edgeRid.native()), "$marker $field exact removal")
            }
        }
        observe {
            val owners = marked(NODE, vertices.keys)
            assertEquals(source, owners.getValue("source").rid())
            assertEquals(target, owners.getValue("target").rid())
            owners.getValue("source").assertUnlisted(OUT, "stored outgoing omission")
            owners.getValue("source").assertUnlisted(IN, "stored source incoming omission")
            owners.getValue("target").assertUnlisted(IN, "stored incoming omission")
            owners.getValue("target").assertUnlisted(OUT, "stored target outgoing omission")
        }

        val endpointIds = setOf(source, target)
        for ((field, expected) in listOf("out" to source, "in" to target)) {
            observe {
                assertCold(endpointIds)
                assertEquals(listOf(expected), endpointReads(endpointIds) {
                    val edge = loneEdge() as Edge
                    assertEquals(edgeRid, edge.identity.copyRid())
                    assertCold(endpointIds)
                    val vertex = if (field == "out") edge.from else edge.to
                    assertEquals(expected, assertNotNull(vertex).identity.copyRid())
                }, "cold native $field accessor READ control")
            }
        }
        observe {
            assertCold(endpointIds)
            assertEquals(emptyList(), endpointReads(endpointIds) {
                val edge = loneEdge()
                assertEquals(edgeRid, edge.checkedRid(true))
                assertEquals(source, assertIs<RID>(edge.raw("out")).copyRid(), "raw source")
                assertEquals(target, assertIs<RID>(edge.raw("in")).copyRid(), "raw target")
            }, "endpoint loads from cursor open through both raw reads")
            assertCold(endpointIds)
        }
    }

    private fun EntityImpl.assertUnlisted(field: String, phase: String) {
        if (rawEntries.any { it.key == field && it.value.exists() }) {
            assertEquals(emptyList(), requiredBag(field, phase), phase)
        } else {
            assertNull(rawEntry(field, false, phase))
        }
    }

    private fun DatabaseSessionEmbedded.assertCold(ids: Set<Physical>) {
        for (id in ids) assertNull(localCache.findRecord(id.native()), "cached endpoint $id")
    }

    private fun DatabaseSessionEmbedded.endpointReads(ids: Set<Physical>, block: () -> Unit): List<Physical> {
        val reads = mutableListOf<Physical>()
        val hook = object : RecordHook {
            override fun onUnregister() = Unit
            override fun onTrigger(type: RecordHook.TYPE, record: DBRecord) {
                if (type == RecordHook.TYPE.READ) {
                    val id = record.identity.copyRid()
                    if (id in ids) reads.add(id)
                }
            }
        }
        registerHook(hook)
        try {
            block()
        } finally {
            unregisterHook(hook)
        }
        return reads
    }

    @Test
    fun exactRawEntriesDistinguishBothDirectionsAndHelper() {
        createClasses()
        val names = setOf("source", "target", "absent", "null", "empty", "bag", "list")
        write {
            assertUndeclared(schema, "before raw fixture writes")
            val source = node("source")
            val target = node("target")
            val edge = source.connect(target, "unlisted")
            node("absent")
            val explicitNull = node("null") as EntityImpl
            val empty = node("empty") as EntityImpl
            val bag = node("bag") as EntityImpl
            val list = node("list") as EntityImpl
            for ((field, opposite) in listOf(OUT to target.identity, IN to source.identity)) {
                explicitNull.setPropertyInternal(field, null)
                empty.setPropertyInternal(field, LinkBag(this))
                bag.setPropertyInternal(field, LinkBag(this).apply { add(edge.identity, opposite) })
                list.setPropertyInternal(field, EntityLinkListImpl(list, listOf(edge.identity)))
            }
            source.setProperty(HELPER, LinkBag(this).apply { add(target.identity) })
            assertMatrix(names, persistent = false, phase = "pending")
        }
        observe { assertMatrix(names, persistent = true, phase = "fresh after commit") }
    }

    private fun DatabaseSessionEmbedded.assertMatrix(names: Set<String>, persistent: Boolean, phase: String) {
        assertUndeclared(schema, phase)
        val owners = marked(NODE, names)
        val ids = owners.mapValues { it.value.checkedRid(persistent) }
        val edge = loneEdge().checkedRid(persistent)
        val source = ids.getValue("source")
        val target = ids.getValue("target")
        assertFalse(edge in ids.values, phase)
        for ((field, opposite) in listOf(OUT to target, IN to source)) {
            val absent = owners.getValue("absent")
            assertNull(absent.rawEntry(field, false, "$phase absent"))
            assertNull(owners.getValue("null").rawEntry(field, true, "$phase explicit null")!!.value)
            assertEquals(emptyList(), owners.getValue("empty").requiredBag(field, "$phase empty"), "$phase empty $field")
            assertEquals(listOf(BagMember(edge, opposite)), owners.getValue("bag").requiredBag(field, "$phase populated"),
                "$phase populated $field")
            val alternate = assertNotNull(owners.getValue("list").rawEntry(field, true, "$phase alternate"))
            assertEquals("LINKLIST", alternate.type?.name, "$phase alternate $field kind")
            val list = assertIs<List<*>>(alternate.value, "$phase alternate $field raw type")
            assertEquals(listOf(edge), list.map { assertIs<Identifiable>(it).identity.copyRid() }, "$phase alternate $field")
        }
        val sourceRow = owners.getValue("source")
        val targetRow = owners.getValue("target")
        assertEquals(listOf(BagMember(edge, target)), sourceRow.requiredBag(OUT, "$phase native outgoing"), phase)
        assertNull(sourceRow.rawEntry(IN, false, "$phase untouched incoming"))
        assertEquals(listOf(BagMember(edge, source)), targetRow.requiredBag(IN, "$phase native incoming"), phase)
        assertNull(targetRow.rawEntry(OUT, false, "$phase untouched outgoing"))
        assertEquals(listOf(BagMember(target, target)), sourceRow.requiredBag(HELPER, "$phase hand-seeded target reference"), phase)
        for (name in names - "source") assertNull(owners.getValue(name).rawEntry(HELPER, false, "$phase $name"))
    }

    @Test fun pendingMutationsThenFreshCommit() = pendingMutations(commit = true)

    @Test fun pendingMutationsThenFreshRollback() = pendingMutations(commit = false)

    private fun pendingMutations(commit: Boolean) {
        createClasses()
        write {
            val a = node("a")
            val b = node("b")
            node("c").connect(node("d"), "unrelated")
            a.connect(b, "keeper")
            a.connect(b, "old")
            a.connect(b, "delete")
        }
        val baseline = observe { assertGraph(BASELINE) }
        val added = "added" to ("a" to "b")
        val replacement = "replacement" to ("b" to "a")
        val temporary = "newEdge" to ("newSource" to "newTarget")
        val afterAdd = BASELINE + added
        val afterReplace = afterAdd - "old" + replacement
        val afterDelete = afterReplace - "delete"
        val final = afterDelete + temporary
        write(commit) {
            val owners = marked(NODE, BASE_VERTICES)
            val a = owners.getValue("a") as Vertex
            val b = owners.getValue("b") as Vertex
            a.connect(b, "added")
            assertGraph(afterAdd, listOf("keeper", "old", "delete", "added"), pending = setOf("added"),
                stable = baseline, phase = "pending add")
            (marked(REL, afterAdd.keys).getValue("old") as Edge).delete()
            b.connect(a, "replacement")
            assertGraph(afterReplace, listOf("keeper", "delete", "added"), true,
                setOf("added", "replacement"), baseline, "pending replace")
            (marked(REL, afterReplace.keys).getValue("delete") as Edge).delete()
            assertGraph(afterDelete, listOf("keeper", "added"), true,
                setOf("added", "replacement"), baseline, "pending delete")
            node("newSource").connect(node("newTarget"), "newEdge")
            assertGraph(final, listOf("keeper", "added"), true,
                setOf("added", "replacement", "newSource", "newTarget", "newEdge"), baseline, "pending new endpoints")
        }
        observe {
            if (commit) assertGraph(final, listOf("keeper", "added"), true, stable = baseline, phase = "fresh commit")
            else assertEquals(baseline, assertGraph(BASELINE, phase = "fresh rollback"))
        }
    }

    private fun DatabaseSessionEmbedded.assertGraph(
        edges: Map<String, Pair<String, String>>,
        forward: List<String> = listOf("keeper", "old", "delete"),
        reverse: Boolean = false,
        pending: Set<String> = emptySet(),
        stable: Map<String, Physical> = emptyMap(),
        phase: String = "committed baseline"
    ): Map<String, Physical> {
        val newOwners = "newEdge" in edges
        val owners = marked(NODE, if (newOwners) BASE_VERTICES + setOf("newSource", "newTarget") else BASE_VERTICES)
        val vertices = owners.mapValues { (marker, row) -> row.checkedRid(marker !in pending) }
        val rows = marked(REL, edges.keys)
        val ids = rows.mapValues { (marker, row) -> row.checkedRid(marker !in pending) }
        val all = vertices + ids
        assertEquals(all.size, all.values.toSet().size, "$phase distinct record identities")
        for ((marker, id) in all) if (marker in stable) assertEquals(stable.getValue(marker), id, "$phase $marker RID")
        for ((marker, endpoints) in edges) {
            val row = rows.getValue(marker)
            assertEquals(vertices.getValue(endpoints.first), row.reference("out"), "$phase $marker source")
            assertEquals(vertices.getValue(endpoints.second), row.reference("in"), "$phase $marker target")
        }

        // The owner inventories are separate from the direct edge inventory and endpoint expectations.
        val replaced = if (reverse) listOf("replacement") else emptyList()
        val bags = mutableMapOf(
            "a" to Triple("b", forward, replaced), "b" to Triple("a", replaced, forward),
            "c" to Triple("d", listOf("unrelated"), emptyList()), "d" to Triple("c", emptyList(), listOf("unrelated"))
        )
        if (newOwners) {
            bags["newSource"] = Triple("newTarget", listOf("newEdge"), emptyList())
            bags["newTarget"] = Triple("newSource", emptyList(), listOf("newEdge"))
        }
        for ((marker, inventory) in bags) {
            val (opposite, outgoing, incoming) = inventory
            for ((field, expected) in listOf(OUT to outgoing, IN to incoming)) {
                val want = expected.map { BagMember(ids.getValue(it), vertices.getValue(opposite)) }
                    .groupingBy { it }.eachCount()
                val actual = owners.getValue(marker).members(field).groupingBy { it }.eachCount()
                assertEquals(want, actual, "$phase $marker $field members and multiplicity")
            }
        }
        return all
    }

    private fun createClasses() = write {
        schema.createClass(CHILD, schema.createVertexClass(NODE))
        schema.createEdgeClass(REL)
        Unit
    }

    private fun <T> write(commit: Boolean = true, block: DatabaseSessionEmbedded.() -> T): T = inSession {
        val tx = begin()
        try {
            block().also { if (commit) tx.commit() else tx.rollback() }
        } finally {
            activeTransactionOrNull?.rollback()
        }
    }

    private fun <T> observe(block: DatabaseSessionEmbedded.() -> T): T = inSession {
        beginReadOnly()
        try {
            block()
        } finally {
            activeTransaction.rollback()
        }
    }

    // Direct opens do not return sessions from the test utility's pool.
    private fun <T> inSession(block: DatabaseSessionEmbedded.() -> T): T =
        db.database.open(db.dbName, db.username, db.password).use(block)

    private fun DatabaseSessionEmbedded.node(label: String): Vertex =
        newVertex(NODE).also { it.setProperty("marker", label) }

    private fun Vertex.connect(target: Vertex, label: String): Edge =
        addEdge(target, REL).also { it.setProperty("marker", label) }

    private fun DatabaseSessionEmbedded.loneEdge() = marked(REL, setOf("unlisted")).getValue("unlisted")

    private fun DatabaseSessionEmbedded.marked(type: String, expected: Set<String>): Map<String, EntityImpl> {
        val rows = schema.getClass(type).collectionIds.flatMap { collection ->
            RecordIteratorCollection<EntityImpl>(this, collection, true).use { cursor -> cursor.asSequence().toList() }
        }
        val byMarker = rows.groupBy { row ->
            assertEquals(type, row.getImmutableSchemaClass(this)?.name, "concrete class of ${row.rid()}")
            assertIs<String>(row.raw("marker"), "marker on $type ${row.rid()}")
        }
        assertEquals(expected, byMarker.keys, "$type exact marker inventory")
        return byMarker.mapValues { (marker, records) ->
            assertEquals(1, records.size, "$type $marker multiplicity")
            records.single()
        }
    }

    private fun EntityImpl.rawEntry(field: String, live: Boolean, phase: String) =
        rawEntries.filter { it.key == field }.let { entries ->
            assertTrue(entries.size <= 1, "$phase ${rid()} duplicate entry for $field")
            val entry = entries.singleOrNull()?.value
            assertEquals(live, entry?.exists() == true, "$phase ${rid()} exact live entry for $field")
            entry?.takeIf { it.exists() }
        }

    private fun EntityImpl.raw(field: String) = rawEntries.singleOrNull { it.key == field && it.value.exists() }?.value?.value

    private fun EntityImpl.reference(field: String) = assertIs<Identifiable>(raw(field), "${rid()} raw $field").identity.copyRid()

    private fun EntityImpl.requiredBag(field: String, phase: String): List<BagMember> {
        val entry = assertNotNull(rawEntry(field, true, phase))
        assertEquals("LINKBAG", entry.type?.name, "$phase $field kind")
        return assertIs<LinkBag>(entry.value, "$phase $field raw bag").memberIds()
    }

    private fun EntityImpl.members(field: String): List<BagMember> = raw(field)?.let {
        assertIs<LinkBag>(it, "${rid()} $field").memberIds()
    } ?: emptyList()

    private fun LinkBag.memberIds(): List<BagMember> = iterator().asSequence().map {
        BagMember(it.primaryRid().copyRid(), it.secondaryRid().copyRid())
    }.toList()

    private data class BagMember(val primary: Physical, val secondary: Physical)

    private data class Physical(val collection: Int, val position: Long) {
        fun native() = RecordId(collection, position)
    }

    private fun RID.copyRid() = Physical(collectionId, collectionPosition)
    private fun EntityImpl.rid() = identity.copyRid()

    private fun EntityImpl.checkedRid(persistent: Boolean): Physical {
        assertEquals(persistent, identity.isPersistent, "${rid()} persistence")
        assertEquals(!persistent, identity.isTemporary, "${rid()} temporary identity")
        return rid()
    }

    companion object {
        private const val NODE = "NativeNode"
        private const val CHILD = "NativeChild"
        private const val REL = "NativeRelationship"
        private const val OUT = "out_NativeRelationship"
        private const val IN = "in_NativeRelationship"
        private const val HELPER = "native_target_reference"
        private val BASE_VERTICES = setOf("a", "b", "c", "d")
        private val BASELINE = mapOf("keeper" to ("a" to "b"), "old" to ("a" to "b"),
            "delete" to ("a" to "b"), "unrelated" to ("c" to "d"))
    }
}
