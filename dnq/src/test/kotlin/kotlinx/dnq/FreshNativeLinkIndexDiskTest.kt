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

import com.jetbrains.youtrackdb.api.DatabaseType.DISK
import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.STRING
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.youtrackdb.NativeIndexKey
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_n
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationRequirement.OPTIONAL
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.migration.MigrationSchemaPlan
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class FreshNativeLinkIndexDiskTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val source = "Issue"
    private val target = "Reviewer"
    private val label = "Issue__reviewer_link"
    private val bag = "out_Issue__reviewer_link"
    private val appIndex = "Issue_out_Issue__reviewer_link_scope_unique"
    private val edgeIndex = "Issue__reviewer_link_in_out_unique"
    private val projectIndex = "Issue_out_Issue__project_link_scope_unique"
    private val link = IndexFieldDeclaration("reviewer", false)
    private val scope = IndexFieldDeclaration("scope", true)

    private fun capture(
        fields: List<IndexFieldDeclaration> = listOf(link, scope),
        extraLinks: Boolean = false,
        projectIndexed: Boolean = extraLinks,
        projectRequired: Boolean = true,
        scopeRequirement: DeclarationRequirement = REQUIRED,
    ): CompleteDeclarationCapture {
        fun end(name: String, target: String, required: Boolean = false) =
            EndpointDeclaration(DeclarationPropertyId(source, name), name, name, target, null, null,
                if (required) _1 else _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL)
        val ends = buildList {
            add(end("reviewer", target))
            if (extraLinks) {
                add(end("project", "Project", projectRequired))
                add(end("observer", target))
            }
        }
        val indexes = buildList {
            add(IndexDeclaration(source, fields))
            if (projectIndexed) add(IndexDeclaration(source, listOf(IndexFieldDeclaration("project", false), scope)))
        }
        val types = (listOf(TypeDeclaration(source, false, emptyList(), NATURAL,
            scalars = listOf(ScalarDeclaration(DeclarationPropertyId(source, "scope"), "scope", PropertyType.PRIMITIVE,
                "Int", null, IndexingIntent.DEFAULT, scopeRequirement)), indexes = indexes, endpoints = ends)) +
            ends.map { it.oppositeType }.distinct().map { TypeDeclaration(it, false, emptyList(), NATURAL) }).associateBy { it.name }
        val slots = ends.associate { LinkSlotId(source, it.databaseName) to LinkProvenance(NATURAL, emptyList(), source) }
        val addresses = buildMap {
            for ((ordinal, index) in indexes.withIndex()) for ((position, field) in index.fields.withIndex()) {
                if (!field.isProperty) put(IndexFieldAddress(source, ordinal, position), LinkSlotId(source, field.databaseName))
            }
        }
        return CompleteDeclarationCapture(ModelDeclarations(types), slots, emptyList(), emptyList(),
            mapOf(ScalarSlotId(source, "scope") to null), types.mapValues { emptyList() },
            types.mapValues { (_, type) -> type.indexes.map { it.fields.map(IndexFieldDeclaration::databaseName) } }, addresses)
    }

    private fun YouTrackDBImpl.session(block: DatabaseSessionEmbedded.() -> Unit) =
        open("candidate", "admin", "password").use(block)

    private fun YouTrackDBImpl.setup(
        model: CompleteDeclarationCapture,
        scopeRequired: Boolean? = true,
        links: Set<String> = model.links.keys.mapTo(hashSetOf()) { it.key },
    ) {
        candidateWrite {
            model.declarations.types.keys.forEachIndexed { index, name -> candidateClass(name, index + 1) }
            if (scopeRequired != null) {
                schema.getClass(source).createProperty("scope", INTEGER).setMandatory(scopeRequired).setNotNull(scopeRequired)
            }
            val mapping = ExpectedRelationshipMapping(model, RelationshipLabelLayout.DNQ_RUNTIME)
            val selected = model.declarations.types.getValue(source).endpoints.filter { it.databaseName in links }
                .map { RelationshipSchemaSelection(it.property, LinkSlotId(source, it.property.kotlinName)) }
            YouTrackDbRelationshipSchemaPreparation(model, selected, mapping).prepareNewStore(this)
            val labels = selected.map { mapping.select(it.declaration, it.slot).label }
            applyIndices(labels.associateWith { setOf(DeferredIndex(it, setOf("in", "out"), unique = true)) })
        }
    }

    private fun DatabaseSessionEmbedded.index(name: String) = assertNotNull(sharedContext.indexManager.getIndex(this, name))

    @Test fun scalarOnlyPlanRetainsBackingWithoutCreatingALinkLookup() {
        val plan = assertNotNull(NativeLinkIndexes.select(capture(listOf(scope))))
        assertEquals(setOf("Issue_scope_unique"), plan.names)
        assertTrue(plan.linkAddresses.isEmpty())
        assertTrue(plan.lookups.isEmpty())
    }

    @Test fun migrationPlanKeepsTheOriginalCaptureAndRequiresEveryIndexClaim() {
        val model = capture(extraLinks = true, scopeRequirement = OPTIONAL)
        assertFailsWith<IllegalArgumentException> { RelationshipPlan.create(model) }

        val migration = MigrationSchemaPlan(model)
        val indexes = assertNotNull(migration.indexes)
        val owner = migration.scalars.getValue(source).lookups.getValue("scope")
        assertEquals(OPTIONAL, owner.selected?.limits?.declaration?.requirement)
        assertEquals(true, owner.mandatory)
        assertEquals(setOf("scope"), migration.requiredFields.getValue(source))
        assertEquals(setOf(appIndex, projectIndex), indexes.names)
        assertEquals(model.indexLinkSlots.keys, indexes.linkAddresses)
        assertEquals(setOf(label, "Issue__project_link", "Issue__observer_link"), migration.relationships.footprint.edgeLabels)
        val incomplete = model.copy(indexLinkSlots = model.indexLinkSlots - IndexFieldAddress(source, 0, 0))
        assertFailsWith<IllegalArgumentException> { MigrationSchemaPlan(incomplete) }
    }

    @Test fun buildsScalarFirstKeysOwnedBySourceAndEnforcesUniqueness() {
        val model = capture()
        val migration = MigrationSchemaPlan(model)
        val plan = assertNotNull(migration.indexes)
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        val identities = store.open {
            setup(model)
            session { plan.buildPopulated(this) }
            candidateWrite {
                val reviewer = candidateVertex(target, 1, "reviewer")
                candidateVertex(source, 1, "linked").apply {
                    setProperty("scope", 7)
                    addEdge(reviewer, label)
                }
                candidateVertex(source, 2, "unlinked").setProperty("scope", 7)
            }
            val duplicate = assertFailsWith<RecordDuplicatedException> {
                candidateWrite {
                    candidateVertex(source, 3).apply {
                        setProperty("scope", 7)
                        addEdge(candidateRow(target, "reviewer"), label)
                    }
                }
            }
            assertEquals(appIndex, duplicate.indexName)
            candidateRead {
                listOf(candidateRow(target, "reviewer").identity, candidateRow(source, "linked").identity,
                    candidateRow(source, "unlinked").identity)
            }
        }
        store.open(create = false) {
            val (reviewer, linked, unlinked) = identities
            candidateRead {
                val installed = plan.inspect(this, allowMissing = false)
                val unadmitted = assertFailsWith<IllegalStateException> { migration.relationships.acquireOriginal(this) }
                assertContains(unadmitted.message.orEmpty(), "Unexpected directed relationship index [$appIndex]")
                val original = migration.relationships.acquireOriginal(this, admittedIndexes = installed)
                assertEquals(migration.relationships.footprint, original.installedFootprint)
                val index = index(appIndex)
                assertEquals(source, index.definition.className)
                assertEquals(listOf("scope", "$bag by value"), index.definition.fieldsToIndex)
                assertFalse(index.definition.isNullValuesIgnored)
                assertEquals(listOf("in", "out"), index(edgeIndex).definition.properties)
                assertEquals(label, index(edgeIndex).definition.className)
                val expected = mapOf(CompositeKey(7, reviewer) to linked, CompositeKey(7, null) to unlinked)
                val entries = index.stream(this).use { rows -> rows.map { it.first to it.second }.toList() }
                assertEquals(expected.entries.map { it.key to it.value }.toSet(), entries.toSet())
                assertEquals(expected.size, entries.size)
                for ((key, owner) in expected) {
                    assertEquals(listOf<RID>(owner), index.getRids(this, key).use { it.toList() })
                }
            }
        }
    }

    @Test fun rejectsMissingAndSameNameLinkFirstDefinitions() {
        val model = capture()
        val plan = assertNotNull(NativeLinkIndexes.select(model))
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open { setup(model) }
        store.open(create = false) {
            val missing = assertFailsWith<IllegalStateException> { candidateRead { plan.inspect(this, allowMissing = false) } }
            assertContains(missing.message.orEmpty(), "CONFIRMED_MISSING")
            session {
                val reversed = arrayOf("$bag by value", "scope")
                schema.getClass(source).createIndex(appIndex, "UNIQUE", null, mapOf("ignoreNullValues" to false), *reversed)
            }
            val wrongOrder = assertFailsWith<IllegalStateException> { candidateRead { plan.inspect(this, allowMissing = false) } }
            assertContains(wrongOrder.message.orEmpty(), "INCOMPATIBLE")
            val wrongBuild = assertFailsWith<IllegalStateException> { session { plan.buildPopulated(this) } }
            assertContains(wrongBuild.message.orEmpty(), "INCOMPATIBLE")
            candidateRead { assertEquals(listOf("$bag by value", "scope"), index(appIndex).definition.fieldsToIndex) }
        }
    }

    @Test fun populatedBuildLeavesEntryAuditToExplicitDiagnostics() {
        val model = capture()
        val plan = assertNotNull(NativeLinkIndexes.select(model))
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            setup(model)
            candidateWrite {
                val reviewer = candidateVertex(target, 1, "reviewer")
                candidateVertex(source, 1, "first").apply { setProperty("scope", 7); addEdge(reviewer, label) }
                candidateVertex(source, 2, "second").apply { setProperty("scope", 8); addEdge(reviewer, label) }
                candidateVertex(source, 3, "unlinked").setProperty("scope", 7)
            }
        }
        val indexId = store.open(create = false) {
            candidateRead {
                assertFalse(schema.indexExists(appIndex))
                assertFailsWith<IllegalStateException> { plan.buildPopulated(this) }
            }
            session { plan.buildPopulated(this) }
            candidateRead { index(appIndex).indexId }
        }
        store.open(create = false) {
            session { plan.buildPopulated(this) }
            candidateRead {
                plan.inspect(this, allowMissing = false)
                val reviewer = candidateRow(target, "reviewer").identity
                val backing = index(appIndex)
                assertEquals(indexId, backing.indexId)
                assertEquals(
                    setOf(CompositeKey(7, reviewer) to candidateRow(source, "first").identity,
                        CompositeKey(8, reviewer) to candidateRow(source, "second").identity,
                        CompositeKey(7, null) to candidateRow(source, "unlinked").identity),
                    backing.stream(this).use { rows -> rows.map { it.first to it.second }.toList().toSet() },
                )
            }
            candidateWrite {
                val key = CompositeKey(7, candidateRow(target, "reviewer").identity)
                index(appIndex).remove(activeTransaction, key, candidateRow(source, "first").identity)
            }
        }
        store.open(create = false) {
            session { plan.buildPopulated(this) }
            val incomplete = assertFailsWith<IllegalStateException> { session { plan.verifyEntries(this) } }
            assertContains(incomplete.message.orEmpty(), "Incomplete or unexpected index entries for '$appIndex'")
            candidateRead {
                val backing = index(appIndex)
                assertEquals(indexId, backing.indexId)
                val key = CompositeKey(7, candidateRow(target, "reviewer").identity)
                assertEquals(emptyList(), backing.getRids(this, key).use { it.toList() })
            }
        }
    }

    @Test fun populatedBuildAttributesExistingLinkedAndNullDuplicates() {
        val model = capture()
        val plan = assertNotNull(NativeLinkIndexes.select(model))
        for (linked in listOf(true, false)) {
            val store = RelationshipCandidateStore(folder.newFolder(), DISK)
            store.open {
                setup(model)
                candidateWrite {
                    val reviewer = candidateVertex(target, 1, "reviewer")
                    repeat(2) { i ->
                        candidateVertex(source, i + 1L, "issue-$i").apply {
                            setProperty("scope", 7)
                            if (linked) addEdge(reviewer, label)
                        }
                    }
                }
            }
            store.open(create = false) {
                val reviewer = candidateRead { candidateRow(target, "reviewer").identity }
                val duplicate = assertFailsWith<UniqueIndexViolationException> { session { plan.buildPopulated(this) } }
                assertEquals(source, duplicate.type)
                assertEquals("reviewer", duplicate.propertyName)
                val native = assertIs<RecordDuplicatedException>(duplicate.cause)
                assertEquals(appIndex, native.indexName)
                assertEquals(CompositeKey(7, reviewer.takeIf { linked }), native.key)
                candidateRead {
                    assertFalse(schema.indexExists(appIndex))
                    repeat(2) { i -> assertEquals(7, candidateRow(source, "issue-$i").getProperty<Int>("scope")) }
                }
            }
        }
    }

    @Test fun populatedBuildRefusesCompetingIndex() {
        val model = capture()
        val plan = assertNotNull(NativeLinkIndexes.select(model))
        RelationshipCandidateStore(folder.newFolder(), DISK).open {
            setup(model)
            session {
                val specs = arrayOf("scope", "$bag by value")
                schema.getClass(source).createIndex("alternate", "UNIQUE", null, mapOf("ignoreNullValues" to false), *specs)
            }
            val failure = assertFailsWith<IllegalStateException> { session { plan.buildPopulated(this) } }
            assertContains(failure.message.orEmpty(), "Unexpected application index 'alternate' on [Issue]")
            candidateRead {
                assertTrue(plan.inspect(this, allowMissing = true, ignoredIndexes = setOf("alternate")).isEmpty())
                assertFalse(schema.indexExists(appIndex))
                assertEquals(listOf("scope", "$bag by value"), index("alternate").definition.fieldsToIndex)
            }
        }
    }

    @Test fun laterDuplicatePreservesFirstIndexAndRetryVerifiesBothInOrder() {
        val model = capture(extraLinks = true)
        val plan = assertNotNull(NativeLinkIndexes.select(model))
        assertEquals(listOf(appIndex, projectIndex), plan.lookups.map { it.indexName })
        assertEquals(listOf(IndexFieldAddress(source, 0, 0), IndexFieldAddress(source, 1, 0)), plan.linkAddresses.toList())
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            setup(model)
            candidateWrite {
                val project = candidateVertex("Project", 1, "project")
                repeat(2) { i ->
                    val reviewer = candidateVertex(target, i + 1L, "reviewer-$i")
                    candidateVertex(source, i + 1L, "issue-$i").apply {
                        setProperty("scope", 7)
                        addEdge(reviewer, label)
                        addEdge(project, "Issue__project_link")
                        addEdge(reviewer, "Issue__observer_link")
                    }
                }
            }
        }
        val firstId = store.open(create = false) {
            val duplicate = assertFailsWith<UniqueIndexViolationException> { session { plan.buildPopulated(this) } }
            assertEquals(source, duplicate.type)
            assertEquals("project", duplicate.propertyName)
            assertEquals(projectIndex, assertIs<RecordDuplicatedException>(duplicate.cause).indexName)
            candidateRead {
                assertEquals(setOf(appIndex), plan.inspect(this, allowMissing = true))
                assertFalse(schema.indexExists(projectIndex))
                index(appIndex).indexId
            }
        }
        store.open(create = false) {
            candidateWrite { candidateRow(source, "issue-1").setProperty("scope", 8) }
            session { plan.buildPopulated(this) }
            candidateRead {
                assertEquals(listOf(appIndex, projectIndex), plan.inspect(this, allowMissing = false).toList())
                assertEquals(firstId, index(appIndex).indexId)
                val project = candidateRow("Project", "project").identity
                for (i in 0..1) {
                    val issue = candidateRow(source, "issue-$i").identity
                    val reviewer = candidateRow(target, "reviewer-$i").identity
                    assertEquals(listOf(issue), index(appIndex).getRids(this, CompositeKey(7 + i, reviewer)).use { it.toList() })
                    assertEquals(listOf(issue), index(projectIndex).getRids(this, CompositeKey(7 + i, project)).use { it.toList() })
                }
            }
        }
    }

    @Test fun catalogOnlyInspectionAllowsAbsentAndOptionalInputsButRefusesOccupiedName() {
        val model = capture(extraLinks = true)
        val plan = assertNotNull(NativeLinkIndexes.select(model))
        RelationshipCandidateStore(folder.newFolder(), DISK).open {
            setup(model, scopeRequired = null, links = emptySet())
            candidateRead { assertTrue(plan.inspect(this, allowMissing = true).isEmpty()) }
            candidateWrite { schema.getClass(source).createProperty("collision", INTEGER) }
            session {
                schema.getClass(source).createIndex(projectIndex, "UNIQUE", *arrayOf("collision"))
            }
            val occupied = assertFailsWith<IllegalStateException> { candidateRead { plan.inspect(this, allowMissing = true) } }
            assertContains(occupied.message.orEmpty(), "Index '$projectIndex': INCOMPATIBLE. Planned index catalog name is occupied")
        }

        // Both components may have predecessor bounds while the other planned index is missing.
        RelationshipCandidateStore(folder.newFolder(), DISK).open {
            setup(capture(extraLinks = true, projectRequired = false), scopeRequired = false)
            candidateRead { assertTrue(plan.inspect(this, allowMissing = true).isEmpty()) }
            session {
                val keys = arrayOf("scope", "out_Issue__project_link by value")
                schema.getClass(source).createIndex(projectIndex, "UNIQUE", null, mapOf("ignoreNullValues" to false), *keys)
            }
            candidateRead { assertEquals(setOf(projectIndex), plan.inspect(this, allowMissing = true)) }
        }
    }

    @Test fun onlyPreflightAcceptsAnExactScalarPredecessorOnAnInstalledIndex() {
        val predecessor = capture()
        val predecessorPlan = assertNotNull(NativeLinkIndexes.select(predecessor))
        RelationshipCandidateStore(folder.newFolder(), DISK).open {
            setup(predecessor, scopeRequired = false)
            candidateRead { assertTrue(predecessorPlan.inspect(this, allowMissing = true, allowPredecessor = true).isEmpty()) }
            session {
                val keys = arrayOf("scope", "$bag by value")
                schema.getClass(source).createIndex(appIndex, "UNIQUE", null, mapOf("ignoreNullValues" to false), *keys)
            }
            candidateRead {
                assertEquals(setOf(appIndex), predecessorPlan.inspect(this, allowMissing = true, allowPredecessor = true))
            }
            val notReady = assertFailsWith<IllegalStateException> {
                candidateRead { predecessorPlan.inspect(this, allowMissing = false, allowPredecessor = false) }
            }
            assertContains(notReady.message.orEmpty(), "$source.scope")

            candidateWrite { schema.getClass(source).getProperty("scope").setMandatory(true) }
            val mismatched = assertFailsWith<IllegalStateException> {
                candidateRead { predecessorPlan.inspect(this, allowMissing = true, allowPredecessor = true) }
            }
            assertContains(mismatched.message.orEmpty(), "$source.scope")
        }
    }

    @Test fun missingLinkDoesNotHideAnInstalledCompatibleIndexOnTheSameOwner() {
        val first = capture(extraLinks = true, projectIndexed = false)
        val plan = assertNotNull(NativeLinkIndexes.select(capture(extraLinks = true)))
        RelationshipCandidateStore(folder.newFolder(), DISK).open {
            setup(first, links = setOf("reviewer", "observer"))
            session { assertNotNull(NativeLinkIndexes.select(first)).buildPopulated(this) }
            candidateRead { assertEquals(setOf(appIndex), plan.inspect(this, allowMissing = true)) }
        }
    }

    @Test fun interleavedInheritedTupleKeepsRelativeScalarAndLinkOrder() {
        val task = "Task"
        val project = "Project"
        val watchers = LinkSlotId(source, "watchers")
        val projects = LinkSlotId(task, "projects")
        fun end(slot: LinkSlotId, destination: String) = EndpointDeclaration(
            DeclarationPropertyId(slot.host, slot.key), slot.key, slot.key, destination, null, null, _0_n,
            DirectedAssociationEnd, CLEAR, FAIL, NATURAL,
        )
        val caption = IndexFieldDeclaration("caption", true)
        val priority = IndexFieldDeclaration("priority", true)
        val watcherKey = IndexFieldDeclaration(watchers.key, false)
        val projectKey = IndexFieldDeclaration(projects.key, false)
        val types = listOf(
            TypeDeclaration(source, false, emptyList(), NATURAL, endpoints = listOf(end(watchers, target))),
            TypeDeclaration(task, false, listOf(source), NATURAL,
                scalars = listOf(
                    ScalarDeclaration(DeclarationPropertyId(task, "caption"), "caption", PropertyType.PRIMITIVE,
                        "String", null, IndexingIntent.DEFAULT, OPTIONAL),
                    ScalarDeclaration(DeclarationPropertyId(task, "priority"), "priority", PropertyType.PRIMITIVE,
                        "Int", null, IndexingIntent.DEFAULT, OPTIONAL),
                ),
                indexes = listOf(IndexDeclaration(task, listOf(watcherKey, priority, projectKey, caption)),
                    IndexDeclaration(task, listOf(watcherKey), unique = false),
                    IndexDeclaration(task, listOf(caption), unique = false)),
                endpoints = listOf(end(projects, project))),
            TypeDeclaration(target, false, emptyList(), NATURAL),
            TypeDeclaration(project, false, emptyList(), NATURAL),
        ).associateBy { it.name }
        val linkSlots = linkedMapOf(IndexFieldAddress(task, 0, 0) to watchers, IndexFieldAddress(task, 0, 2) to projects,
            IndexFieldAddress(task, 1, 0) to watchers)
        val capture = CompleteDeclarationCapture(ModelDeclarations(types),
            listOf(watchers, projects).associateWith { LinkProvenance(NATURAL, emptyList(), it.host) },
            emptyList(), emptyList(), mapOf(ScalarSlotId(task, "caption") to null, ScalarSlotId(task, "priority") to null),
            types.mapValues { emptyList() },
            types.mapValues { (_, type) -> type.indexes.map { it.fields.map(IndexFieldDeclaration::databaseName) } }, linkSlots)
        val tuple = "Task_caption_out_Issue__watchers_link_out_Task__projects_link_priority_unique"
        val byWatcher = "Task_out_Issue__watchers_link"
        val byCaption = "Task_caption"
        val plan = assertNotNull(NativeLinkIndexes.select(capture))
        assertEquals(linkSlots.keys, plan.linkAddresses)
        assertEquals(listOf(tuple, byWatcher), plan.lookups.map { it.indexName })
        assertEquals(listOf(
            NativeIndexKey.Link("watchers", "out_Issue__watchers_link", "Issue__watchers_link", target),
            NativeIndexKey.Scalar("priority", INTEGER, caseInsensitive = false),
            NativeIndexKey.Link("projects", "out_Task__projects_link", "Task__projects_link", project),
            NativeIndexKey.Scalar("caption", STRING, caseInsensitive = true),
        ), plan.lookups.first().fields)
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            candidateWrite {
                types.values.forEachIndexed { index, type -> candidateClass(type.name, index + 1, type.ancestors.lastOrNull() ?: "V") }
                schema.getClass(task).createProperty("caption", STRING).setMandatory(true).setNotNull(true).setCollate("ci")
                schema.getClass(task).createProperty("priority", INTEGER).setMandatory(true).setNotNull(true)
                val mapping = ExpectedRelationshipMapping(capture, RelationshipLabelLayout.DNQ_RUNTIME)
                val selected = listOf(watchers, projects).map { RelationshipSchemaSelection(DeclarationPropertyId(it.host, it.key), it) }
                YouTrackDbRelationshipSchemaPreparation(capture, selected, mapping).prepareNewStore(this)
                applyIndices(listOf("Issue__watchers_link", "Task__projects_link").associateWith {
                    setOf(DeferredIndex(it, setOf("in", "out"), unique = true))
                })
            }
            candidateWrite {
                val one = candidateVertex(target, 1, "one")
                val two = candidateVertex(target, 2, "two")
                val a = candidateVertex(project, 1, "a")
                val b = candidateVertex(project, 2, "b")
                candidateVertex(source, 1, "base").addEdge(one, "Issue__watchers_link")
                candidateVertex(task, 10, "first").apply {
                    setProperty("caption", "MaIN")
                    setProperty("priority", 9)
                    for (reviewer in listOf(one, two)) addEdge(reviewer, "Issue__watchers_link")
                    for (destination in listOf(a, b)) addEdge(destination, "Task__projects_link")
                }
                candidateVertex(task, 11, "second").apply {
                    setProperty("caption", "Alternate")
                    setProperty("priority", 8)
                    addEdge(one, "Issue__watchers_link")
                    addEdge(b, "Task__projects_link")
                }
            }
        }
        store.open(create = false) {
            session {
                plan.createMissing(this, setOf(tuple))
                withTx {
                    assertEquals(setOf(tuple), plan.inspect(this, allowMissing = true))
                }
                plan.createMissing(this, plan.names - tuple)
            }
            candidateRead {
                assertEquals(listOf(tuple, byWatcher, byCaption), plan.inspect(this, allowMissing = false).toList())
                val first = candidateRow(task, "first").identity
                val second = candidateRow(task, "second").identity
                val reviewers = listOf("one", "two").map { candidateRow(target, it).identity }
                val destinations = listOf("a", "b").map { candidateRow(project, it).identity }
                val backing = index(tuple)
                assertEquals(task, backing.definition.className)
                assertEquals(listOf("priority", "caption collate ci", "out_Issue__watchers_link by value", "out_Task__projects_link by value"),
                    backing.definition.fieldsToIndex)
                for (reviewer in reviewers) for (destination in destinations) {
                    assertEquals(listOf(first), backing.getRids(this, CompositeKey(9, "main", reviewer, destination)).use { it.toList() })
                }
                assertEquals(setOf(first, second), index(byWatcher).getRids(this, reviewers.first()).use { it.toList().toSet() })
                assertEquals(listOf(first), index(byCaption).getRids(this, "main").use { it.toList() })
            }
        }
    }

    @Test fun populatedBuildKeepsOrdinaryScalarWithFormerlyReservedSuffix() {
        val model = capture()
        val plan = assertNotNull(NativeLinkIndexes.select(model))
        val property = "reviewer_targetEntityId"
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open {
            setup(model)
            candidateWrite { schema.getClass(source).createProperty(property, INTEGER) }
            candidateWrite {
                val reviewer = candidateVertex(target, 1, "reviewer")
                candidateVertex(source, 1, "issue").apply {
                    setProperty("scope", 7)
                    setProperty(property, 42)
                    addEdge(reviewer, label)
                }
            }
            session { plan.buildPopulated(this) }
        }
        store.open(create = false) {
            candidateRead {
                assertEquals(setOf(appIndex), plan.inspect(this, allowMissing = false))
                val issue = candidateRow(source, "issue")
                val reviewer = candidateRow(target, "reviewer")
                assertEquals(42, issue.getProperty<Int>(property))
                assertEquals(listOf(issue.identity),
                    index(appIndex).getRids(this, CompositeKey(7, reviewer.identity)).use { it.toList() })
            }
        }
    }
}
