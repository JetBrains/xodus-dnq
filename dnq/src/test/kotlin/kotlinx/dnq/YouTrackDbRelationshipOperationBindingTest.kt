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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.*
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.*
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import kotlinx.dnq.util.RelationshipBindingFailure.*
import kotlinx.dnq.util.RelationshipOperationCheck.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class YouTrackDbRelationshipOperationBindingTest {
    @Rule @JvmField val folder = TemporaryFolder()

    @Test
    fun keepsInheritanceAndOverridesSeparateAndRequiresAUniqueCapturedName() = withStore {
        val capture = model()
        val binder = YouTrackDbRelationshipOperationBinding(capture)
        write { seedClasses(); install(baseStore); install(childStore) }
        observe {
            val inherited = assertIs<Prepared>(binder.bind(this, base, "Child", "TargetChild"))
            assertEquals(base.declaration, inherited.expected.use.end.declaration.property)
            assertEquals(listOf("Base__Shared_link", "out_Base__Shared_link", "Base", "in_Base__Shared_link", "Target"),
                listOf(inherited.expected.label, inherited.outgoing.name, inherited.outgoing.owner,
                    inherited.incoming.name, inherited.targetVertexClass))
            assertEquals("TargetChild", inherited.targetContext)
            assertEquals("Child__Shared_link", assertIs<Prepared>(binder.bind(this, child, "Child")).expected.label)
            assertEquals("Base__Shared_link", assertIs<Prepared>(binder.bindByName(this, "Shared", "Base")).expected.label)
            rejected(binder.bindByName(this, "Shared", "Child"), CONFLICT, "Ambiguous name")
            rejected(binder.bindByName(this, "shared", "Base"), UNVERIFIABLE, "No captured link")
            rejected(binder.bind(this, child.copy(declaration = base.declaration), "Child"), CONFLICT, "does not match")
            val unresolved = YouTrackDbRelationshipOperationBinding(capture.copy(links = capture.links +
                (child.slot to LinkProvenance(NATURAL, emptyList()))))
            rejected(unresolved.bind(this, child, "Child"), UNVERIFIABLE, "UNRESOLVED")
            rejected(unresolved.bindByName(this, "Shared", "Child"), CONFLICT, "Ambiguous name")
        }
        write { schema.getClass("Base").getProperty("out_Base__Shared_link").setMax("2") }
        observe { rejected(binder.bind(this, base, "Child"), CONFLICT, "Incompatible outgoing bounds") }
    }

    @Test
    fun keepsTheRegisteredHostAndExactSpellingOfAnExtension() = withStore {
        val extension = RelationshipSchemaSelection(DeclarationPropertyId("PluginFile", "extension"),
            LinkSlotId("Installed", "extension"))
        val binder = YouTrackDbRelationshipOperationBinding(capture(listOf(vertex("Origin"),
            vertex("Installed", ends = listOf(end(extension, "Country/Region"))), vertex("Target")),
            origins = mapOf(extension.slot to "Origin")))
        write {
            schema.createVertexClass("Installed")
            schema.createVertexClass("Target")
            install(Stored("Installed", "Origin__Country/Region_link", "out_Origin__Country/Region_link",
                "in_Origin__Country/Region_link"))
        }
        observe {
            val selected = assertIs<Prepared>(binder.bindByName(this, "Country/Region", "Installed"))
            assertEquals(extension.declaration, selected.expected.use.end.declaration.property)
            assertEquals(extension.slot, selected.expected.use.end.slot)
            assertEquals("Origin__Country/Region_link", selected.expected.label)
            assertEquals("Installed", selected.outgoing.owner)
            assertEquals("Origin", selected.expected.use.provenance?.declaringType)
            rejected(binder.bindByName(this, "Country_Region", "Installed"), UNVERIFIABLE, "No captured link")
        }
    }

    @Test
    fun distinguishesIncompatibleInstalledShapeFromMissingEvidence() {
        val cases = listOf(
            Triple("wrong target", CONFLICT, "REFERENT expected [Target], found [Other]"),
            Triple("narrow target", CONFLICT, "REFERENT expected [Target], found [TargetChild]"),
            Triple("untyped in", UNVERIFIABLE, "UNRESOLVED expected [Target]"),
            Triple("missing in", UNVERIFIABLE, "Base__Shared_link.in"),
            Triple("wrong bag", CONFLICT, "REFERENT expected [Base__Shared_link], found [E]"),
            Triple("wrong owner", CONFLICT, "Expected sole declaring owner [Base]"),
            Triple("wrong role", CONFLICT, "TYPE expected [LINKBAG]"),
            Triple("wrong lineage", CONFLICT, "Incompatible vertex [Child]"),
            Triple("unknown class", UNVERIFIABLE, "No captured source class [Unknown]")
        )
        for ((fault, status, reason) in cases) withStore {
            val binder = YouTrackDbRelationshipOperationBinding(model())
            write { seedClasses(fault != "wrong lineage"); install(baseStore, fault) }
            observe {
                val source = if (fault == "unknown class") "Unknown" else "Child"
                val target = if (fault == "narrow target") "TargetChild" else null
                rejected(binder.bind(this, base, source, target), status, reason)
                if (fault == "wrong target") {
                    assertEquals("Other", schema.getClass("Base__Shared_link").getProperty("in").linkedClass.name)
                }
            }
        }
    }

    @Test
    fun requiresAnExactUnambiguousHelperAtItsOriginalAddress() {
        val installedHelpers = listOf(null to "Target", "Base" to "Target", "Child" to "Other", "Child" to "Target")
        for ((helperOwner, helperTarget) in installedHelpers) withStore {
            val binder = YouTrackDbRelationshipOperationBinding(model(indexed = true))
            val selection = base.copy(requiredHelpers = setOf(baseIndex))
            write {
                seedClasses(); install(baseStore)
                if (helperOwner != null) schema.getClass(helperOwner).createProperty("Shared_targetEntityId", LINKBAG,
                    schema.getClass(helperTarget))
            }
            observe {
                val result = binder.bind(this, selection, "Child")
                if (helperOwner == "Child" && helperTarget == "Target") {
                    val helper = assertIs<Prepared>(result).requiredHelpers.getValue(baseIndex)
                    assertEquals(listOf("Child", "Shared_targetEntityId", "Target"), listOf(helper.owner, helper.name, helper.referent))
                    assertEquals("Target", schema.getClass("Child").getProperty("Shared_targetEntityId").linkedClass.name)
                    val scalar = IndexFieldAddress("Child", 0, 0)
                    val wrongPosition = binder.bind(this, selection.copy(requiredHelpers = setOf(scalar)), "Child")
                    assertEquals(scalar, rejected(wrongPosition, CONFLICT, "selects null").helperAddress)
                    val ambiguous = YouTrackDbRelationshipOperationBinding(model(indexed = true, shared = true))
                    assertEquals(baseIndex, rejected(ambiguous.bind(this, selection, "Child"), CONFLICT, "Unusable helper").helperAddress)
                } else {
                    val failure = rejected(result, if (helperOwner == null) UNVERIFIABLE else CONFLICT, "Shared_targetEntityId")
                    if (helperTarget == "Other") assertContains(failure.reason, "REFERENT expected [Target], found [Other]")
                    assertEquals(baseIndex, failure.helperAddress)
                }
            }
        }
    }

    private fun rejected(result: RelationshipOperationCheck, failure: RelationshipBindingFailure, part: String): Rejected =
        assertIs<Rejected>(result).also { assertEquals(failure, it.failure, it.reason); assertContains(it.reason, part) }

    private data class Stored(val owner: String, val label: String, val outgoing: String, val incoming: String)

    private fun DatabaseSessionEmbedded.seedClasses(inherited: Boolean = true) {
        schema.createVertexClass("Base")
        val child = schema.createVertexClass("Child")
        if (inherited) child.addSuperClass(schema.getClass("Base"))
        schema.createVertexClass("Target")
        schema.createClass("TargetChild", schema.getClass("Target"))
        schema.createVertexClass("Other")
    }

    private fun DatabaseSessionEmbedded.install(stored: Stored, fault: String? = null) {
        val edge = schema.createClass(stored.label, schema.getClass("E"))
        edge.createProperty("out", LINK, schema.getClass(stored.owner))
        when (fault) {
            "missing in" -> Unit
            "untyped in" -> edge.createProperty("in", LINK)
            "wrong target" -> edge.createProperty("in", LINK, schema.getClass("Other"))
            "narrow target" -> edge.createProperty("in", LINK, schema.getClass("TargetChild"))
            else -> edge.createProperty("in", LINK, schema.getClass("Target"))
        }
        val owner = schema.getClass(if (fault == "wrong owner") "Child" else stored.owner)
        if (fault == "wrong role") owner.createProperty(stored.outgoing, STRING)
        else owner.createProperty(stored.outgoing, LINKBAG, if (fault == "wrong bag") schema.getClass("E") else edge)
            .setMin("0").setMax("1")
        schema.getClass("Target").createProperty(stored.incoming, LINKBAG, edge)
    }

    private fun model(indexed: Boolean = false, shared: Boolean = false): CompleteDeclarationCapture {
        val addresses = buildMap {
            if (indexed) put(baseIndex, base.slot)
            if (shared) put(IndexFieldAddress("Child", 1, 0), child.slot)
        }
        val indexes = buildList {
            if (indexed) add(IndexDeclaration("Child", listOf(IndexFieldDeclaration("code", true), IndexFieldDeclaration("Shared", false))))
            if (shared) add(IndexDeclaration("Child", listOf(IndexFieldDeclaration("Shared", false))))
        }
        return capture(listOf(vertex("Base", ends = listOf(end(base, "Shared"))),
            TypeDeclaration("Child", false, listOf("Base"), NATURAL, indexes = indexes, endpoints = listOf(end(child, "Shared"))),
            vertex("Target"), vertex("TargetChild", listOf("Target"))), addresses = addresses)
    }

    private fun capture(types: List<TypeDeclaration>, origins: Map<LinkSlotId, String> = emptyMap(),
                        addresses: Map<IndexFieldAddress, LinkSlotId> = emptyMap()): CompleteDeclarationCapture =
        CompleteDeclarationCapture(ModelDeclarations(types.associateBy { it.name }), types.flatMap { type ->
            type.endpoints.map {
                val slot = LinkSlotId(type.name, it.property.kotlinName)
                slot to LinkProvenance(NATURAL, emptyList(), origins[slot] ?: type.name)
            }
        }.toMap(), emptyList(), emptyList(), emptyMap(),
            inheritedScalarIndexes = emptyMap(), indexKeys = emptyMap(), indexLinkSlots = addresses)

    private fun vertex(name: String, ancestors: List<String> = emptyList(), ends: List<EndpointDeclaration> = emptyList()) =
        TypeDeclaration(name, false, ancestors, NATURAL, endpoints = ends)

    private fun end(selection: RelationshipSchemaSelection, name: String) = EndpointDeclaration(selection.declaration,
        name, null, "Target", null, null, _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)

    private fun withStore(block: YouTrackDBImpl.() -> Unit) {
        val params = YTDBDatabaseParams.builder().withDatabasePath(folder.newFolder().path).withDatabaseType(MEMORY)
            .withDatabaseName("binding").withAppUser("admin", "password").build()
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { db ->
            println("Relationship operation fixture engine archive: ${checkNotNull(db.javaClass.protectionDomain.codeSource?.location)}")
            db.create("binding", MEMORY, params.youTrackDBConfig, "admin", "password", "admin")
            db.block()
        }
    }

    private fun YouTrackDBImpl.write(block: DatabaseSessionEmbedded.() -> Unit) = open("binding", "admin", "password").use {
        val tx = it.begin()
        try { it.block(); tx.commit() } finally { it.activeTransactionOrNull?.rollback() }
    }

    private fun YouTrackDBImpl.observe(block: DatabaseSessionEmbedded.() -> Unit) = open("binding", "admin", "password").use {
        it.beginReadOnly()
        try { it.block() } finally { it.activeTransaction.rollback() }
    }

    private val base = RelationshipSchemaSelection(DeclarationPropertyId("Base", "link"), LinkSlotId("Base", "link"))
    private val child = RelationshipSchemaSelection(DeclarationPropertyId("Child", "link"), LinkSlotId("Child", "link"))
    private val baseIndex = IndexFieldAddress("Child", 0, 1)
    private val baseStore = Stored("Base", "Base__Shared_link", "out_Base__Shared_link", "in_Base__Shared_link")
    private val childStore = Stored("Child", "Child__Shared_link", "out_Child__Shared_link", "in_Child__Shared_link")
}
