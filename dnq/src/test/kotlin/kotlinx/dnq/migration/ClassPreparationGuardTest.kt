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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdRequiredIntProp
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClassPreparationGuardTest : SchemaEvolutionTestBase() {
    private val journalSequence = localEntityIdSequenceName("GuardJournal")

    @Test
    fun rejectsIncompatibleScalarOnExistingClassBeforeProvisioningNewType() = isolated {
        seed()
        install(IncompatibleLedger, Journal)

        val failure = rejectMigrationUnchanged()
        assertTrue("GuardLedger.payload" in failure, failure)
    }

    @Test
    fun rejectsIncompatibleExistingLinkBeforeProvisioningUnrelatedClass() = isolated {
        install(CollectionLedger, Account)
        start(CREATE_ONLY) { store ->
            store.transactional {
                CollectionLedger.new { payload = "persisted"; accounts.add(Account.new()) }
            }
        }
        install(SingletonLedger, Account, Journal)
        val failure = rejectMigrationUnchanged()
        assertTrue("out_GuardLedger__accounts_link" in failure, failure)

        install(CollectionLedger, Account)
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val ledger = CollectionLedger.all().toList().single()
                assertEquals("persisted", ledger.payload)
                assertEquals(Account.all().toList(), ledger.accounts.toList())
            }
        }
    }

    @Test
    fun doesNotRecreateMissingExistingIdentityIndexWhileAddingType() = isolated {
        seed()
        disk { session ->
            assertTrue(session.schema.indexExists(LEDGER_ID_INDEX))
            session.sharedContext.indexManager.dropIndex(session, LEDGER_ID_INDEX)
        }
        assertNull(evidence().identityIndex, "Fixture must have committed the index drop")
        install(Ledger, Journal)

        val failure = rejectMigrationUnchanged()
        assertTrue(LEDGER_ID_INDEX in failure, failure)
    }

    @Test
    fun rejectsAbsentTypeWithPreviouslyUsedLocalIdentitySequence() = isolated {
        seed()
        disk { session ->
            session.createSequencesIfAbsent(listOf(journalSequence))
            val sequence = assertNotNull(session.metadata.sequenceLibrary.getSequence(journalSequence))
            assertEquals(0L, sequence.next(session))
            assertEquals(1L, sequence.next(session))
        }
        assertEquals(1L, evidence().sequenceValues[journalSequence])
        install(Ledger, Journal)

        val failure = rejectMigrationUnchanged()
        assertTrue(journalSequence in failure ||
            ("GuardJournal" in failure && failure.contains("sequence", ignoreCase = true)), failure)
    }

    @Test
    fun rejectsCaseAliasInsteadOfAdoptingItAsNewType() = isolated {
        seed(AliasJournal)
        assertTrue("guardjournal" in evidence().classes)
        install(Ledger, Journal)

        val failure = rejectMigrationUnchanged()
        assertTrue("GuardJournal" in failure && "guardjournal" in failure, failure)
    }

    @Test
    fun rejectsReparentingPopulatedClassBeforeProvisioningProposedNewParent() = isolated {
        seed()
        assertEquals(listOf("V"), evidence().ledgerParents)
        install(Journal, ReparentedLedger)

        val failure = rejectMigrationUnchanged()
        assertTrue("GuardLedger" in failure && "GuardJournal" in failure, failure)
    }

    private fun seed(vararg additional: XdNaturalEntityType<*>) {
        install(Ledger, *additional)
        start(CREATE_ONLY) { store ->
            store.transactional { Ledger.new { payload = "persisted" } }
        }
    }

    private fun rejectMigrationUnchanged(): String {
        val before = evidence()
        assertFalse("GuardJournal" in before.classes)
        var ran = false
        val script = MigrationScript("guard-must-not-run") {
            ran = true
            query("GuardLedger").single().setString("payload", "should-not-commit")
        }
        val failure = rejectStart(MIGRATE_EXISTING, listOf(script))
        assertFalse(ran, "Rejected class preparation ran a script")
        assertEquals(before, evidence(), "Rejected preparation changed the disk store")
        return generateSequence(failure) { it.cause }.joinToString("\n") { it.toString() }
    }

    private data class Evidence(
        val classes: Set<String>,
        val ledgerParents: List<String>,
        val ledgerClassId: Int,
        val payloadType: PropertyType,
        val payloadMandatory: Boolean,
        val payloadNotNull: Boolean,
        val identityIndex: Int?,
        val sequenceNames: Set<String>,
        val sequenceValues: Map<String, Long?>,
        val rows: List<StoredRow>,
    )

    private data class StoredRow(val rid: String, val localId: Long, val payload: String)

    private fun evidence(): Evidence = readDisk { session ->
        val schema = session.schema
        val ledger = schema.getClass("GuardLedger")
        val payload = ledger.getProperty("payload")
        val sequences = session.metadata.sequenceLibrary
        Evidence(
            schema.classes.mapTo(HashSet()) { it.name }, ledger.superClassesNames.toList(), ledger.requireClassId(),
            payload.type, payload.isMandatory, payload.isNotNull,
            session.sharedContext.indexManager.getIndex(session, LEDGER_ID_INDEX)?.indexId,
            sequences.sequenceNames.toSet(),
            listOf(CLASS_ID_SEQUENCE_NAME, localEntityIdSequenceName("GuardLedger"), journalSequence).associateWith {
                sequences.getSequence(it)?.current(session)
            },
            session.activeTransaction.query("select from GuardLedger order by localEntityId").use { rows ->
                rows.toList().map {
                    StoredRow(it.asEntity().identity.toString(), assertNotNull(it.getProperty<Long>(LOCAL_ENTITY_ID_PROPERTY_NAME)),
                        assertNotNull(it.getProperty<String>("payload")))
                }
            },
        )
    }

    class Ledger(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Ledger>("GuardLedger")
        var payload by xdRequiredStringProp(indexed = false)
    }

    class Account(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Account>("GuardAccount")
    }

    class CollectionLedger(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<CollectionLedger>("GuardLedger")
        var payload by xdRequiredStringProp(indexed = false)
        val accounts by xdLink0_N(Account)
    }

    class SingletonLedger(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<SingletonLedger>("GuardLedger")
        var payload by xdRequiredStringProp(indexed = false)
        var accounts by xdLink0_1(Account)
    }

    class IncompatibleLedger(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IncompatibleLedger>("GuardLedger")
        var payload by xdRequiredIntProp(indexed = false)
    }

    open class Journal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Journal>("GuardJournal")
    }

    class AliasJournal(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<AliasJournal>("guardjournal")
    }

    class ReparentedLedger(entity: Entity) : Journal(entity) {
        companion object : XdNaturalEntityType<ReparentedLedger>("GuardLedger")
        var payload by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val LEDGER_ID_INDEX = "GuardLedger_localEntityId"
    }
}
