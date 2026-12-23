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
package kotlinx.dnq

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType.MEMORY
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.*
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality.*
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipSchemaPreparationTest {
    @Rule @JvmField val folder = TemporaryFolder()

    @Test
    fun createsTypedSchemaAndReadsBackInheritedAndOverriddenFields() = withStore {
        val setup = YouTrackDbRelationshipSchemaPreparation(capture(abstractBase = true), listOf(base, child))
        write { seedClasses() }
        observe { assertFailsWith<IllegalStateException> { setup.verifyInstalled(this) } }
        write { setup.prepareNewStore(this) }
        val prepared = observe { schemaSnapshot() }
        write { setup.prepareNewStore(this) }
        observe {
            assertEquals(prepared, schemaSnapshot())
            assertEquals(listOf("V", "Base"), schema.getClass("Child").superClassesNames)
            setup.verifyInstalled(this)
            assertField("Base__shared_link", "out", "Base__shared_link", LINK, "Base")
            assertField("Base__shared_link", "in", "Base__shared_link", LINK, "Target")
            assertField("Child", "out_Base__shared_link", "Base", LINKBAG, "Base__shared_link", "0", "1")
            assertField("Child", "out_Child__shared_link", "Child", LINKBAG, "Child__shared_link", "1", required = true)
            assertField("TargetChild", "in_Base__shared_link", "Target", LINKBAG, "Base__shared_link")
            assertField("TargetChild", "in_Child__shared_link", "Target", LINKBAG, "Child__shared_link")
        }
        write { schema.getClass("Base").getProperty("out_Base__shared_link").setMax("2") }
        observe {
            assertContains(assertFailsWith<IllegalStateException> { setup.verifyInstalled(this) }.message.orEmpty(),
                "Incompatible outgoing bounds for [Base.out_Base__shared_link]")
        }
    }

    @Test
    fun invalidPreflightLeavesTheFirstRelationshipAndExistingRecordsUntouched() {
        val faults = mapOf("edge" to "Incompatible edge [Base__shared_link]", "shadow" to "Shadowed field",
            "type" to "TYPE expected [LINKBAG]", "referent" to "REFERENT expected [Base__shared_link]",
            "bounds" to "Incompatible outgoing bounds", "flags" to "Incompatible outgoing bounds",
            "lineage" to "Vertex [Child] requires direct base [Base]", "uncovered" to "Uncovered subclass [Unknown]",
            "abstract" to "Modeled concrete vertex [Child] is abstract")
        for ((fault, message) in faults) withStore {
            val setup = YouTrackDbRelationshipSchemaPreparation(capture(), listOf(selection("Base", "ahead"), base))
            write {
                seedClasses(if (fault == "lineage") "V" else "Base")
                newVertex("Base").setProperty("marker", "retained")
                if (fault == "edge") schema.createVertexClass("Base__shared_link")
                if (fault == "uncovered") schema.createClass("Unknown", schema.getClass("Base"))
                if (fault == "abstract") schema.getClass("Child").setAbstract(true)
                if (fault in listOf("shadow", "type", "referent", "bounds", "flags")) {
                    val edge = schema.createClass("Base__shared_link", schema.getClass("E"))
                    val owner = schema.getClass(if (fault == "shadow") "Child" else "Base")
                    val name = "out_Base__shared_link"
                    if (fault == "type") owner.createProperty(name, STRING)
                    else owner.createProperty(name, LINKBAG, if (fault == "referent") schema.getClass("E") else edge)
                        .setMin("0").setMax(if (fault == "bounds") "2" else "1").setNotNull(fault == "flags")
                }
            }
            val before = observe { schemaSnapshot() }
            write {
                assertContains(assertFailsWith<IllegalStateException> { setup.prepareNewStore(this) }.message.orEmpty(), message)
            }
            observe {
                assertEquals(before, schemaSnapshot())
                query("select marker from Base").use { assertEquals("retained", it.next().getProperty<String>("marker")) }
            }
        }
    }

    @Test
    fun freshReadbackRejectsAbstractEdgeWithMatchingFields() = withStore {
        val setup = YouTrackDbRelationshipSchemaPreparation(capture(), listOf(base))
        write {
            seedClasses()
            setup.prepareNewStore(this)
        }
        write { schema.getClass("Base__shared_link").setAbstract(true) }
        observe {
            assertField("Base__shared_link", "out", "Base__shared_link", LINK, "Base")
            assertContains(assertFailsWith<IllegalStateException> { setup.verifyInstalled(this) }.message.orEmpty(),
                "Abstract edge [Base__shared_link]")
        }
    }

    @Test
    fun requiredHelperIsVerifiedAtTheIndexingOwnerAndNeverCreated() {
        val setup = YouTrackDbRelationshipSchemaPreparation(capture(indexed = true),
            listOf(base.copy(requiredHelpers = setOf(baseIndex))))
        for (owner in listOf(null, "Base", "Child")) withStore {
            write {
                seedClasses()
                if (owner != null) schema.getClass(owner).createProperty("shared_targetEntityId", LINKBAG,
                    schema.getClass("Target"))
                if (owner == "Child") setup.prepareNewStore(this)
                else assertContains(assertFailsWith<IllegalStateException> { setup.prepareNewStore(this) }.message.orEmpty(),
                    "Child.shared_targetEntityId")
            }
            observe {
                if (owner == "Child") {
                    setup.verifyInstalled(this)
                    assertField("Child", "shared_targetEntityId", "Child", LINKBAG, "Target")
                    assertField("Child", "out_Base__shared_link", "Base", LINKBAG, "Base__shared_link", "0", "1")
                } else {
                    assertNull(schema.getClass("Base__shared_link"))
                    assertFalse(schema.getClass("Child").declaredProperties.any { it.name == "shared_targetEntityId" })
                }
            }
        }
    }

    @Test
    fun equalTargetTypesDoNotEstablishSharedHelperOwnership() {
        val error = assertFailsWith<IllegalArgumentException> {
            YouTrackDbRelationshipSchemaPreparation(capture(indexed = true, shared = true),
                listOf(base.copy(requiredHelpers = setOf(baseIndex))))
        }
        assertContains(error.message.orEmpty(), "Ambiguous helper [Child.shared_targetEntityId]")
    }

    private fun DatabaseSessionEmbedded.seedClasses(childBase: String = "Base") {
        schema.createVertexClass("Base")
        val child = schema.createVertexClass("Child")
        if (childBase != "V") child.addSuperClass(schema.getClass(childBase))
        schema.createVertexClass("Target")
        schema.createClass("TargetChild", schema.getClass("Target"))
    }

    private fun DatabaseSessionEmbedded.schemaSnapshot() = schema.classes.associate { cls ->
        cls.name to (cls.superClassesNames.toList() to cls.declaredProperties.associate {
            it.name to listOf(it.type, it.linkedClass?.name, it.min, it.max, it.isMandatory, it.isNotNull)
        })
    }

    private fun DatabaseSessionEmbedded.assertField(context: String, name: String, owner: String, type: PropertyType,
        target: String, min: String? = null, max: String? = null, required: Boolean = false) {
        val field = assertNotNull(schema.getClass(context).getProperty(name), "$context.$name")
        assertEquals(listOf(owner, type, target, min, max, required, required), listOf(field.ownerClass.name, field.type,
            field.linkedClass?.name, field.min, field.max, field.isMandatory, field.isNotNull), "$context.$name")
    }

    private fun withStore(block: YouTrackDBImpl.() -> Unit) {
        val params = YTDBDatabaseParams.builder().withDatabasePath(folder.newFolder().path).withDatabaseType(MEMORY)
            .withDatabaseName("preparation").withAppUser("admin", "password").build()
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { db ->
            println("Relationship schema engine archive: ${checkNotNull(db.javaClass.protectionDomain.codeSource?.location)}")
            db.create("preparation", MEMORY, params.youTrackDBConfig, "admin", "password", "admin")
            db.block()
        }
    }

    private fun YouTrackDBImpl.write(block: DatabaseSessionEmbedded.() -> Unit) = open("preparation", "admin", "password").use {
        val tx = it.begin()
        try {
            it.block()
            tx.commit()
        } finally {
            it.activeTransactionOrNull?.rollback()
        }
    }

    private fun <T> YouTrackDBImpl.observe(block: DatabaseSessionEmbedded.() -> T) = open("preparation", "admin", "password").use {
        it.beginReadOnly()
        try { it.block() } finally { it.activeTransaction.rollback() }
    }

    private fun capture(indexed: Boolean = false, shared: Boolean = false, abstractBase: Boolean = false): CompleteDeclarationCapture {
        val childIndex = IndexFieldAddress("Child", 1, 0)
        val indexes = if (!indexed) emptyList() else buildList {
            add(IndexDeclaration("Child", listOf(IndexFieldDeclaration("code", true), IndexFieldDeclaration("shared", false))))
            if (shared) add(IndexDeclaration("Child", listOf(IndexFieldDeclaration("shared", false))))
        }
        val types = listOf(
            TypeDeclaration("Base", abstractBase, emptyList(), NATURAL,
                endpoints = listOf(endpoint("Base", "link", "shared", _0_1), endpoint("Base", "ahead", "ahead", _0_n))),
            TypeDeclaration("Child", false, listOf("Base"), NATURAL, indexes = indexes,
                endpoints = listOf(endpoint("Child", "link", "shared", _1_n))),
            TypeDeclaration("Target", false, emptyList(), NATURAL),
            TypeDeclaration("TargetChild", false, listOf("Target"), NATURAL)
        )
        return CompleteDeclarationCapture(ModelDeclarations(types.associateBy { it.name }), types.flatMap { type ->
            type.endpoints.map { LinkSlotId(type.name, it.property.kotlinName) to LinkProvenance(NATURAL, emptyList(), type.name) }
        }.toMap(), emptyList(), emptyList(), emptyMap(),
            inheritedScalarIndexes = emptyMap(), indexKeys = emptyMap(), indexLinkSlots = buildMap {
                if (indexed) put(baseIndex, base.slot)
                if (shared) put(childIndex, child.slot)
            })
    }

    private fun endpoint(owner: String, name: String, stored: String, bounds: AssociationEndCardinality) =
        EndpointDeclaration(DeclarationPropertyId(owner, name), stored, null, "Target", null, null, bounds,
            DirectedAssociationEnd, CLEAR, FAIL, NATURAL)

    private fun selection(owner: String, name: String) =
        RelationshipSchemaSelection(DeclarationPropertyId(owner, name), LinkSlotId(owner, name))

    private val base = selection("Base", "link")
    private val child = selection("Child", "link")
    private val baseIndex = IndexFieldAddress("Child", 0, 1)
}
