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
import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProviderImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import kotlinx.dnq.query.single
import kotlinx.dnq.store.container.PreparedEntityStore
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.store.container.attachStore
import kotlinx.dnq.util.RelationshipLabelLayout
import kotlinx.dnq.util.captureMigrationDeclarations
import kotlinx.dnq.util.expectedRelationshipTarget
import kotlinx.dnq.util.runtimeLabels
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompositeIndexAttributionTest : DBTest() {
    class Ambiguous(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Ambiguous>() {
            override val compositeIndices = listOf(listOf(Ambiguous::a, Ambiguous::b))
        }
        var a by xdRequiredStringProp()
        var b by xdRequiredStringProp()
        var unrelated by xdRequiredStringProp(dbName = "a_b")
    }

    class Owner(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Owner>("Indexed_Owner")
        var code by xdRequiredStringProp(unique = true, dbName = "code_part")
    }

    class LinkEntry(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<LinkEntry>() {
            override val compositeIndices = listOf(listOf(LinkEntry::target, LinkEntry::key))
        }
        var target by xdLink1(Owner)
        var key by xdRequiredStringProp()
    }

    override fun registerEntityTypes() {
        XdModel.registerNodes(Ambiguous, Owner, LinkEntry)
    }

    private var openWithoutSchemaApplication = false

    override fun initializeStore(home: File): Pair<TransientEntityStoreImpl, YTDBDatabaseProvider> {
        if (!openWithoutSchemaApplication) {
            val opened = StaticStoreContainer.init(home, "testDB", DatabaseType.DISK)
            return opened to checkNotNull(StaticStoreContainer.dbProvider)
        }
        // Exercise the provider's dedicated low-level skip configuration, not the static DISK
        // launcher (which must verify migration readiness before publishing any runtime).
        val params = YTDBDatabaseParams.builder()
            .withDatabaseType(DatabaseType.DISK)
            .withDatabasePath(home.absolutePath)
            .withDatabaseName("memory")
            .withAppUser("admin", "admin")
            .withSkipSchemaApplication(true)
            .build()
        val manager = YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl
        try {
            check(manager.exists(params.databaseName))
            val provider = YTDBDatabaseProviderImpl(params, manager)
            try {
                val capture = XdModel.captureMigrationDeclarations()
                val labels = capture.expectedRelationshipTarget(RelationshipLabelLayout.DNQ_RUNTIME).runtimeLabels()
                val opened = PreparedEntityStore(capture).attachStore(provider, "testDB", labels)
                StaticStoreContainer.db = manager
                StaticStoreContainer.dbProvider = provider
                StaticStoreContainer.store = opened
                return opened to provider
            } catch (failure: Throwable) {
                provider.close()
                throw failure
            }
        } catch (failure: Throwable) {
            manager.close()
            throw failure
        }
    }

    @Test
    fun compositeViolationDoesNotNameAnUnrelatedUnderscoredProperty() {
        transactional { Ambiguous.new { a = "left"; b = "right"; unrelated = "old" } }
        assertViolation("Ambiguous", "a") {
            Ambiguous.new { a = "left"; b = "right"; unrelated = "new" }
        }
    }

    @Test
    fun underscoredTypeAndStandaloneFieldKeepTheirFullNames() {
        transactional { Owner.new { code = "existing" } }
        assertViolation("Indexed_Owner", "code_part") { Owner.new { code = "existing" } }
    }

    @Test
    fun linkFirstDuplicateUsesDeclaredFieldWithoutSchemaApplicationOrLookupAdmission() {
        transactional { LinkEntry.new { target = Owner.new { code = "owner" }; key = "existing" } }
        val indexName = "LinkEntry_key_out_LinkEntry__target_link_unique"
        assertNotNull((store.persistentStore as YTDBPersistentEntityStore).admittedNativeLinkIndex(indexName))
        closeStore()
        openWithoutSchemaApplication = true
        try {
            openStore()
        } finally {
            openWithoutSchemaApplication = false
        }
        assertTrue(checkNotNull(StaticStoreContainer.dbProvider).skipSchemaApplication)
        assertNull((store.persistentStore as YTDBPersistentEntityStore).admittedNativeLinkIndex(indexName))
        for (enabled in listOf("false", "true")) {
            withSystemProperty("dnq.query.directLinkIndex.enabled", enabled) {
                assertViolation("LinkEntry", "target") {
                    LinkEntry.new { target = Owner.all().single(); key = "existing" }
                }
            }
        }
    }

    private fun assertViolation(type: String, property: String, write: () -> Unit) {
        val failure = assertFailsWith<ConstraintsValidationException> { transactional { write() } }
        val duplicate = failure.causes.single() as UniqueIndexViolationException
        assertEquals(type, duplicate.type)
        assertEquals(property, duplicate.propertyName)
    }

    private inline fun withSystemProperty(name: String, value: String, block: () -> Unit) {
        val previous = System.setProperty(name, value)
        try {
            block()
        } finally {
            if (previous == null) System.clearProperty(name) else System.setProperty(name, previous)
        }
    }
}
