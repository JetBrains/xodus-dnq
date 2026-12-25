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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINK
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.query.metadata.*
import jetbrains.exodus.query.metadata.AssociationEndCardinality._0_1
import jetbrains.exodus.query.metadata.AssociationEndType.DirectedAssociationEnd
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.CLEAR
import jetbrains.exodus.query.metadata.DeclarationDeletePolicy.FAIL
import jetbrains.exodus.query.metadata.DeclarationRequirement.REQUIRED
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class FreshNativeLinkIndexDiskTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val source = "Issue"
    private val target = "Reviewer"
    private val label = "reviewer_link"
    private val bag = "out_reviewer_link"
    private val appIndex = "Issue_out_reviewer_link_scope_unique"
    private val edgeIndex = "reviewer_link_in_out_unique"
    private val property = DeclarationPropertyId(source, "reviewer")
    private val slot = LinkSlotId(source, "reviewer")
    private val link = IndexFieldDeclaration("reviewer", false)
    private val scope = IndexFieldDeclaration("scope", true)

    private fun capture(fields: List<IndexFieldDeclaration> = listOf(link, scope)): CompleteDeclarationCapture {
        val types = listOf(
            TypeDeclaration(source, false, emptyList(), NATURAL,
                scalars = listOf(ScalarDeclaration(DeclarationPropertyId(source, "scope"), "scope", PropertyType.PRIMITIVE,
                    "Int", null, IndexingIntent.DEFAULT, REQUIRED)),
                indexes = listOf(IndexDeclaration(source, fields)),
                endpoints = listOf(EndpointDeclaration(property, "reviewer", "reviewer", target, null, null,
                    _0_1, DirectedAssociationEnd, CLEAR, FAIL, NATURAL))),
            TypeDeclaration(target, false, emptyList(), NATURAL),
        ).associateBy { it.name }
        return CompleteDeclarationCapture(ModelDeclarations(types), mapOf(slot to LinkProvenance(NATURAL, emptyList(), source)),
            emptyList(), emptyList(), mapOf(ScalarSlotId(source, "scope") to null), types.mapValues { emptyList() },
            mapOf(source to listOf(fields.map { it.databaseName }), target to emptyList()),
            mapOf(IndexFieldAddress(source, 0, fields.indexOf(link)) to slot))
    }

    private fun YouTrackDBImpl.session(block: DatabaseSessionEmbedded.() -> Unit) =
        open("candidate", "admin", "password").use(block)

    private fun YouTrackDBImpl.setup(model: CompleteDeclarationCapture) {
        candidateWrite {
            candidateClass(source, 1)
            candidateClass(target, 2)
            schema.getClass(source).createProperty("scope", INTEGER).setMandatory(true).setNotNull(true)
            val mapping = ExpectedRelationshipMapping(model, RelationshipLabelLayout.DNQ_RUNTIME)
            YouTrackDbRelationshipSchemaPreparation(model, listOf(RelationshipSchemaSelection(property, slot)), mapping)
                .prepareNewStore(this)
            applyIndices(mapOf(label to setOf(DeferredIndex(label, setOf("in", "out"), unique = true))))
        }
    }

    private fun DatabaseSessionEmbedded.index(name: String) = assertNotNull(sharedContext.indexManager.getIndex(this, name))

    @Test fun buildsOrderedTargetRidAndIntegerKeysOwnedBySourceAndEnforcesUniqueness() {
        val model = capture()
        val plan = assertNotNull(FreshNativeLinkIndex.select(model))
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        val identities = store.open {
            setup(model)
            session { plan.buildNew(this) }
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
                plan.verifyInstalled(this)
                val index = index(appIndex)
                assertEquals(source, index.definition.className)
                assertEquals(listOf("$bag by value", "scope"), index.definition.fieldsToIndex)
                assertFalse(index.definition.isNullValuesIgnored)
                assertEquals(listOf("in", "out"), index(edgeIndex).definition.properties)
                assertEquals(label, index(edgeIndex).definition.className)
                val expected = mapOf(CompositeKey(reviewer, 7) to linked, CompositeKey(null, 7) to unlinked)
                val entries = index.stream(this).use { rows -> rows.map { it.first to it.second }.toList() }
                assertEquals(expected.entries.map { it.key to it.value }.toSet(), entries.toSet())
                assertEquals(expected.size, entries.size)
                for ((key, owner) in expected) {
                    assertEquals(listOf<RID>(owner), index.getRids(this, key).use { it.toList() })
                }
            }
        }
    }

    @Test fun rejectsMissingAndWrongDefinitionsOnOpenAndPopulationBeforeBuild() {
        val model = capture()
        val plan = assertNotNull(FreshNativeLinkIndex.select(model))
        val store = RelationshipCandidateStore(folder.newFolder(), DISK)
        store.open { setup(model) }
        store.open(create = false) {
            val missing = assertFailsWith<IllegalStateException> { candidateRead { plan.verifyInstalled(this) } }
            assertContains(missing.message.orEmpty(), "CONFIRMED_MISSING")
            session {
                val reversed = arrayOf("scope", "$bag by value")
                schema.getClass(source).createIndex(appIndex, "UNIQUE", null, mapOf("ignoreNullValues" to false), *reversed)
            }
            val wrongOrder = assertFailsWith<IllegalStateException> { candidateRead { plan.verifyInstalled(this) } }
            assertContains(wrongOrder.message.orEmpty(), "INCOMPATIBLE")
            val wrongBuild = assertFailsWith<IllegalStateException> { session { plan.buildPopulated(this) } }
            assertContains(wrongBuild.message.orEmpty(), "INCOMPATIBLE")
            candidateRead { assertEquals(listOf("scope", "$bag by value"), index(appIndex).definition.fieldsToIndex) }
            session { sharedContext.indexManager.dropIndex(this, appIndex) }
            candidateWrite { candidateVertex(source, 1).setProperty("scope", 7) }
            val populated = assertFailsWith<IllegalStateException> { session { plan.buildNew(this) } }
            assertContains(populated.message.orEmpty(), "requires empty relationship extents")
            candidateRead { assertFalse(schema.indexExists(appIndex)) }
        }
    }

    @Test fun populatedBuildVerifiesExistingEntriesAndRefusesAnIncompleteCompatibleBacking() {
        val model = capture()
        val plan = assertNotNull(FreshNativeLinkIndex.select(model))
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
                plan.verifyInstalled(this)
                val reviewer = candidateRow(target, "reviewer").identity
                val backing = index(appIndex)
                assertEquals(indexId, backing.indexId)
                assertEquals(
                    setOf(CompositeKey(reviewer, 7) to candidateRow(source, "first").identity,
                        CompositeKey(reviewer, 8) to candidateRow(source, "second").identity,
                        CompositeKey(null, 7) to candidateRow(source, "unlinked").identity),
                    backing.stream(this).use { rows -> rows.map { it.first to it.second }.toList().toSet() },
                )
            }
            candidateWrite {
                val key = CompositeKey(candidateRow(target, "reviewer").identity, 7)
                index(appIndex).remove(activeTransaction, key, candidateRow(source, "first").identity)
            }
        }
        store.open(create = false) {
            val incomplete = assertFailsWith<IllegalStateException> { session { plan.buildPopulated(this) } }
            assertContains(incomplete.message.orEmpty(), "Incomplete or unexpected index entries for '$appIndex'")
            candidateRead {
                val backing = index(appIndex)
                assertEquals(indexId, backing.indexId)
                val key = CompositeKey(candidateRow(target, "reviewer").identity, 7)
                assertEquals(emptyList(), backing.getRids(this, key).use { it.toList() })
            }
        }
    }

    @Test fun populatedBuildAttributesExistingLinkedAndNullDuplicates() {
        val model = capture()
        val plan = assertNotNull(FreshNativeLinkIndex.select(model))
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
                assertEquals(CompositeKey(reviewer.takeIf { linked }, 7), native.key)
                candidateRead {
                    assertFalse(schema.indexExists(appIndex))
                    repeat(2) { i -> assertEquals(7, candidateRow(source, "issue-$i").getProperty<Int>("scope")) }
                }
            }
        }
    }

    @Test fun populatedBuildRefusesOccupiedHelpersAndCompetingIndex() {
        val model = capture()
        val plan = assertNotNull(FreshNativeLinkIndex.select(model))
        for ((owner, helper) in listOf(source to "reviewer_targetEntityId", target to "reviewer_link_targetEntityId")) {
            RelationshipCandidateStore(folder.newFolder(), DISK).open {
                setup(model)
                candidateWrite {
                    candidateVertex(owner, 1).apply {
                        if (owner == source) setProperty("scope", 7)
                        setPropertyInternal(helper, null)
                    }
                }
                val failure = assertFailsWith<IllegalStateException> { session { plan.buildPopulated(this) } }
                assertContains(failure.message.orEmpty(), "Occupied helper [$owner.$helper]")
                candidateRead { assertFalse(schema.indexExists(appIndex)) }
            }
        }
        RelationshipCandidateStore(folder.newFolder(), DISK).open {
            setup(model)
            session {
                val specs = arrayOf("$bag by value", "scope")
                schema.getClass(source).createIndex("alternate", "UNIQUE", null, mapOf("ignoreNullValues" to false), *specs)
            }
            val failure = assertFailsWith<IllegalStateException> { session { plan.buildPopulated(this) } }
            assertContains(failure.message.orEmpty(), "Unexpected application index 'alternate' on [Issue]")
            candidateRead {
                assertFalse(schema.indexExists(appIndex))
                assertEquals(listOf("$bag by value", "scope"), index("alternate").definition.fieldsToIndex)
            }
        }
    }

    @Test fun rejectsLegacyHelperAndReversedDeclaration() {
        assertFailsWith<IllegalArgumentException> { FreshNativeLinkIndex.select(capture(listOf(scope, link))) }
        val model = capture()
        val plan = assertNotNull(FreshNativeLinkIndex.select(model))
        RelationshipCandidateStore(folder.newFolder(), DISK).open {
            setup(model)
            candidateWrite { schema.getClass(source).createProperty("reviewer_targetEntityId", LINK) }
            val helper = assertFailsWith<IllegalStateException> { candidateRead { plan.verifyInstalled(this) } }
            assertContains(helper.message.orEmpty(), "Cannot exclude existing helper [Issue.reviewer_targetEntityId]")
        }
    }
}
