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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdNullableIntProp
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdSetProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FreshSchemaParityDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun freshAndMigratedTargetHaveTheSamePhysicalSchemaAfterColdOpen() = isolated {
        install(OldRoot, OldLeaf, OldGroup)
        start(CREATE_ONLY) { }
        install(Root, Leaf, Group)
        start(MIGRATE_EXISTING) { }
        start(OPEN_EXISTING) { }
        val migrated = readDisk { it.snapshot() }

        val freshHome = folder.newFolder("fresh").toPath()
        StaticStoreContainer.withMigratedDiskStore(
            freshHome, DATABASE, USER, PASSWORD, CREATE_ONLY, ASSURANCES, autoIndexSimpleProperties = false,
        ) { }
        val fresh = withDiskMigrationTarget(freshHome, DATABASE, USER, PASSWORD, OPEN_EXISTING, ASSURANCES) { target ->
            target.withSession { session ->
                session.beginReadOnly()
                try { session.snapshot() } finally { session.activeTransaction.rollback() }
            }
        }
        assertEquals(fresh, migrated)
    }

    private fun DatabaseSessionEmbedded.snapshot(): PhysicalSchema {
        val classNames = listOf("ParityRoot", "ParityLeaf", "ParityGroup", "ParityLeaf__group_link", "ParityGroup__leaf_link")
        val classes = classNames.associateWith { name ->
            val cls = assertNotNull(schema.getClass(name), name)
            ClassShape(cls.superClassesNames.toList(), cls.declaredProperties.map { property ->
                PropertyShape(property.name, property.type, property.linkedType, property.linkedClass?.name,
                    property.isMandatory, property.isNotNull, property.min, property.max)
            }.sortedBy { it.name })
        }
        assertEquals(setOf("localEntityId", "title", "note", "rank", "tags", "payload", "_payload_blob_size"),
            classes.getValue("ParityRoot").properties.mapTo(hashSetOf()) { it.name })
        assertEquals(setOf("score", "out_ParityLeaf__group_link", "in_ParityGroup__leaf_link"),
            classes.getValue("ParityLeaf").properties.mapTo(hashSetOf()) { it.name })
        assertEquals(setOf("localEntityId", "name", "in_ParityLeaf__group_link", "out_ParityGroup__leaf_link"),
            classes.getValue("ParityGroup").properties.mapTo(hashSetOf()) { it.name })
        assertEquals(listOf(SchemaClass.VERTEX_CLASS_NAME, "ParityRoot"), classes.getValue("ParityLeaf").parents)
        for (edge in listOf("ParityLeaf__group_link", "ParityGroup__leaf_link")) {
            assertTrue(classes.getValue(edge).properties.all { it.name == "out" || it.name == "in" }, edge)
            val (source, destination) = if (edge == "ParityLeaf__group_link") {
                "ParityLeaf" to "ParityGroup"
            } else {
                "ParityGroup" to "ParityLeaf"
            }
            assertEquals(source, schema.getClass(edge).getProperty("out").linkedClass?.name)
            assertEquals(destination, schema.getClass(edge).getProperty("in").linkedClass?.name)
            assertEquals(PropertyType.LINK, schema.getClass(edge).getProperty("out").type)
            assertEquals(PropertyType.LINK, schema.getClass(edge).getProperty("in").type)
        }
        assertEquals(PropertyType.STRING, classes.getValue("ParityRoot").property("title").type)
        assertTrue(classes.getValue("ParityRoot").property("title").let { it.mandatory && it.notNull })
        assertEquals(PropertyType.STRING, classes.getValue("ParityRoot").property("note").type)
        assertEquals(PropertyType.INTEGER, classes.getValue("ParityRoot").property("rank").type)
        assertEquals(PropertyType.EMBEDDEDSET, classes.getValue("ParityRoot").property("tags").type)
        assertEquals(PropertyType.STRING, classes.getValue("ParityRoot").property("tags").linkedType)
        assertEquals(PropertyType.LINK, classes.getValue("ParityRoot").property("payload").type)
        assertEquals(PropertyType.LONG, classes.getValue("ParityRoot").property("_payload_blob_size").type)
        assertEquals(PropertyType.INTEGER, classes.getValue("ParityLeaf").property("score").type)
        assertEquals(true, classes.getValue("ParityLeaf").property("score").mandatory)
        assertEquals(true, classes.getValue("ParityLeaf").property("score").notNull)
        assertEquals(false, classes.getValue("ParityRoot").property("note").mandatory)
        assertEquals(false, classes.getValue("ParityRoot").property("note").notNull)
        for (name in listOf("ParityRoot", "ParityLeaf", "ParityGroup")) {
            val localId = assertNotNull(schema.getClass(name).getProperty("localEntityId"))
            assertEquals(if (name == "ParityLeaf") "ParityRoot" else name, localId.ownerClass.name)
            assertEquals(PropertyType.LONG, localId.type)
            assertTrue(localId.isMandatory && localId.isNotNull, name)
        }
        for ((owner, field, target) in listOf(
            Triple("ParityLeaf", "out_ParityLeaf__group_link", "ParityLeaf__group_link"),
            Triple("ParityGroup", "in_ParityLeaf__group_link", "ParityLeaf__group_link"),
            Triple("ParityGroup", "out_ParityGroup__leaf_link", "ParityGroup__leaf_link"),
            Triple("ParityLeaf", "in_ParityGroup__leaf_link", "ParityGroup__leaf_link"),
        )) {
            val property = classes.getValue(owner).property(field)
            assertEquals(PropertyType.LINKBAG, property.type)
            assertEquals(target, property.linkedClass)
        }
        val indexes = sharedContext.indexManager.getIndexes(this)
            .filter { it.definition?.className in classNames }
            .map { index ->
                IndexShape(index.name, index.definition.className, index.type,
                    index.definition.fieldsToIndex.toList(), index.definition.isNullValuesIgnored)
            }.sortedBy { it.name }
        val composite = assertNotNull(indexes.singleOrNull { it.name == "ParityLeaf_out_ParityLeaf__group_link_score_unique" })
        assertEquals("ParityLeaf", composite.owner)
        assertEquals("UNIQUE", composite.type)
        assertEquals(listOf("score", "out_ParityLeaf__group_link by value"), composite.fields)
        assertTrue(listOf("ParityRoot", "ParityLeaf", "ParityGroup").all { name ->
            indexes.any { it.name == "${name}_localEntityId" && it.owner == name }
        })
        return PhysicalSchema(classes, indexes)
    }

    private data class PhysicalSchema(val classes: Map<String, ClassShape>, val indexes: List<IndexShape>)
    private data class ClassShape(val parents: List<String>, val properties: List<PropertyShape>) {
        fun property(name: String): PropertyShape = properties.single { it.name == name }
    }
    private data class PropertyShape(
        val name: String, val type: PropertyType, val linkedType: PropertyType?, val linkedClass: String?,
        val mandatory: Boolean, val notNull: Boolean, val min: String?, val max: String?,
    )
    private data class IndexShape(
        val name: String, val owner: String, val type: String, val fields: List<String>, val ignoresNulls: Boolean,
    )

    open class OldRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OldRoot>("ParityRoot")
    }

    class OldLeaf(entity: Entity) : OldRoot(entity) {
        companion object : XdNaturalEntityType<OldLeaf>("ParityLeaf")
    }

    class OldGroup(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<OldGroup>("ParityGroup")
    }

    open class Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Root>("ParityRoot")
        var title by xdRequiredStringProp(indexed = true)
        var note by xdStringProp(indexed = false)
        var rank by xdNullableIntProp(indexed = false)
        var tags by xdSetProp<Root, String>()
        var payload by xdBlobProp()
    }

    class Leaf(entity: Entity) : Root(entity) {
        companion object : XdNaturalEntityType<Leaf>("ParityLeaf") {
            override val compositeIndices = listOf(listOf(Leaf::score, Leaf::group))
        }
        var score by xdRequiredIntProp(indexed = false)
        var group: Group? by xdLink0_1(Group)
    }

    class Group(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Group>("ParityGroup")
        var name by xdRequiredStringProp(indexed = false)
        var leaf: Leaf? by xdLink0_1(Leaf)
    }

    private companion object {
        const val DATABASE = "fresh-schema-parity"
        const val USER = "admin"
        const val PASSWORD = "password"
        val ASSURANCES = DiskStartupAssurances(true, true, true)
    }
}
