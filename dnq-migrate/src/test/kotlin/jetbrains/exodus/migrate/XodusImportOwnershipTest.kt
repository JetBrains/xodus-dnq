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
package jetbrains.exodus.migrate

import jetbrains.exodus.entitystore.Entity
import jetbrains.shaded.exodus.entitystore.EntityRemovedInDatabaseException
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdMultiParent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val CHILDREN_HINT = "__PARENT_TO_CHILD_LINK_NAME__"
private const val PARENT_HINT = "__CHILD_TO_PARENT_LINK_NAME__"

class XodusImportOwnershipTest {
    @get:Rule val temporary = TemporaryFolder()

    class Folder(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Folder>("Folder")
        val current: XdMutableQuery<Document> by xdChildren0_N(Document::folder, "items", "container")
        val archived: XdMutableQuery<Document> by xdChildren0_N(Document::archive, "pastItems", "oldContainer")
    }

    open class Document(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Document>("Document")
        var folder: Folder? by xdMultiParent(Folder::current, "container", "items")
        var archive: Folder? by xdMultiParent(Folder::archived, "oldContainer", "pastItems")
    }

    class Memo(entity: Entity) : Document(entity) {
        companion object : XdNaturalEntityType<Memo>("Memo")
    }

    @Test
    fun removedParentLeavesARealDanglingLinkAndTheSurvivingRoleWins() = fixture {
        seed()
        write { tx -> assertTrue(tx.getAll("Memo").single().getLink("oldContainer")!!.delete()) }
        write { tx ->
            // Prove the copier will see a stale reference, not simply an absent field.
            val dangling = tx.getAll("Memo").single().getLinks("oldContainer").single().id
            assertFailsWith<EntityRemovedInDatabaseException> { tx.getEntity(dangling) }
        }
        assertSurvivor(skipObsolete = false)
    }

    @Test
    fun explicitlyOmittedLiveTypeAlsoInvalidatesItsOldHints() = fixture {
        seed(oldType = "RetiredFolder")
        assertSurvivor(skipObsolete = true)
    }

    @Test
    fun twoLiveRolesCannotBeResolvedByTrustingOneHint() = fixture {
        seed()
        rejectOwnership("multiple parents")
    }

    @Test
    fun omissionCannotOrphanAChildEvenThoughEachSlotIsOptional() = fixture {
        seed(oldType = "RetiredFolder", current = false)
        rejectOwnership("parent")
    }

    @Test
    fun removedRoleCannotExplainContradictoryHintsForAnUnrelatedRole() = fixture {
        seed(oldType = "RetiredFolder", hintedParent = "otherContainer")
        rejectOwnership("hint")
    }

    @Test
    fun bothRenamedEndsAndConcreteParentRoleHintsSurviveColdReopen() = fixture {
        seed(current = false)
        closeSource()
        val mappings = ownershipRenames()
        val result = importXodus(source, target, mappings,
            options = XodusImportOptions(entitiesPerTransaction = 1, autoIndexSimpleProperties = false,
                verifyReciprocalLinks = true))
        assertEquals(2L, result.rows)
        assertEquals(2L, result.edges)
        withRuntime { store ->
            store.transactional {
                val memo = Memo.all().toList().single()
                val folder = Folder.all().toList().single()
                assertEquals("items", memo.entity.getProperty(CHILDREN_HINT))
                assertEquals("container", memo.entity.getProperty(PARENT_HINT))
                assertEquals(folder, memo.folder)
                assertNull(memo.archive)
                assertEquals(memo, folder.current.toList().single())
                assertTrue(folder.archived.toList().isEmpty())
                folder.delete()
            }
        }
        withRuntime { store ->
            store.transactional(readonly = true) {
                assertTrue(Memo.all().toList().isEmpty())
            }
        }
    }

    @Test
    fun renamingOnlyOneEndCannotReinterpretOriginalOwnershipHints() = fixture {
        seed(current = false)
        closeSource()
        val incomplete = TypedMigrationMappings(names = mapOf(
            MigrationFieldKey("Memo", MigrationFieldKind.LINK, "oldContainer") to "container"
        ))
        val failure = assertFails {
            importXodus(source, target, incomplete, options = XodusImportOptions(
                skipObsoleteData = true, preflight = false, validateDataAfterMigration = false,
                entitiesPerTransaction = 1, autoIndexSimpleProperties = false))
        }
        val rejected = kotlin.test.assertIs<kotlinx.dnq.migration.FreshImportFailed>(failure)
        assertEquals("links", rejected.phase)
        assertEquals(2L, rejected.rowsCommitted)
        assertTrue(!rejected.baselineCommitted)
        assertFails { withRuntime { } }
        assertSourceRemains()
    }

    private fun ownershipRenames() = TypedMigrationMappings(names = mapOf(
        MigrationFieldKey("Memo", MigrationFieldKind.LINK, "oldContainer") to "container",
        MigrationFieldKey("Folder", MigrationFieldKind.LINK, "pastItems") to "items",
    ))

    private fun fixture(block: ApplicationImportFixture.() -> Unit) = withImportModel(Folder, Document, Memo) {
        ApplicationImportFixture(temporary).use(block)
    }

    private fun ApplicationImportFixture.seed(
        oldType: String = "Folder", current: Boolean = true, hintedParent: String = "oldContainer"
    ) = write { tx ->
        val memo = tx.newEntity("Memo")
        val previous = tx.newEntity(oldType)
        memo.addLink("oldContainer", previous)
        previous.addLink("pastItems", memo)
        memo.setProperty(CHILDREN_HINT, "pastItems")
        memo.setProperty(PARENT_HINT, hintedParent)
        if (current) {
            val active = tx.newEntity("Folder")
            active.addLink("items", memo)
            memo.addLink("container", active)
        }
    }

    private fun ApplicationImportFixture.assertSurvivor(skipObsolete: Boolean) {
        val result = import(XodusImportOptions(
            skipObsoleteData = skipObsolete, verifyReciprocalLinks = true,
            entitiesPerTransaction = 1, autoIndexSimpleProperties = false
        ))
        assertEquals(2L, result.rows)
        assertEquals(2L, result.edges)
        assertTrue(result.omissions.any { it.storedName == "Memo" && it.reason.contains("hint", ignoreCase = true) })
        withRuntime { store ->
            store.transactional {
                val memo = Memo.all().toList().single()
                val owner = Folder.all().toList().single()
                assertEquals("items", memo.entity.getProperty(CHILDREN_HINT))
                assertEquals("container", memo.entity.getProperty(PARENT_HINT))
                assertEquals(owner, memo.folder)
                assertNull(memo.archive)
                assertEquals(memo, owner.current.toList().single())
                assertTrue(owner.archived.toList().isEmpty())
                owner.delete()
            }
        }
        withRuntime { store ->
            store.transactional(readonly = true) {
                assertTrue(Memo.all().toList().isEmpty(), "Deleting the imported owner must cascade to its child")
            }
        }
    }

    private fun ApplicationImportFixture.rejectOwnership(reason: String) {
        val failure = assertFails {
            import(XodusImportOptions(
                skipObsoleteData = true, validateDataAfterMigration = false,
                entitiesPerTransaction = 1, autoIndexSimpleProperties = false
            ))
        }
        val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString()
        assertTrue(messages.contains(reason, ignoreCase = true) && messages.contains("Memo"), messages)
        assertSourceRemains()
    }
}
