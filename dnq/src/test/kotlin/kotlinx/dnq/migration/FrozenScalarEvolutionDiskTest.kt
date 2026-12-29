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

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdBooleanProp
import kotlinx.dnq.xdByteProp
import kotlinx.dnq.xdDoubleProp
import kotlinx.dnq.xdFloatProp
import kotlinx.dnq.xdLongProp
import kotlinx.dnq.xdNullableIntProp
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdShortProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrozenScalarEvolutionDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun identicalFrozenCatalogProducesTheSameDirectAndSteppedResults() = isolated {
        val direct = Database("direct")
        val stepped = Database("stepped")
        val catalog = Catalog()
        seed(direct)
        seed(stepped)

        install(FinalRoot, FinalLeaf)
        direct.start(MIGRATE_EXISTING, catalog.all) { }
        assertEquals(ORDER, catalog.calls)
        val directState = assertFinal(direct, catalog.all)
        assertEquals(ORDER, catalog.calls)
        catalog.calls.clear()

        install(V2Root, V2Leaf)
        stepped.start(MIGRATE_EXISTING, catalog.throughV2) { store ->
            store.transactional(readonly = true) {
                val leaf = V2Leaf.all().toList().single()
                assertEquals(17, leaf.score)
                assertFalse(leaf.flag)
            }
        }
        stepped.inspect { db ->
            db.withLeaf { row -> row.assertFields(V2_VALUES) }
            for ((name, _) in V2_VALUES) {
                val owned = assertNotNull(db.schema.getClass(ROOT).getProperty(name), name)
                val inherited = assertNotNull(db.schema.getClass(LEAF).getProperty(name), name)
                assertEquals(ROOT, inherited.ownerClass.name, name)
                assertEquals(owned.id, inherited.id, name)
            }
        }
        install(V3Root, V3Leaf)
        stepped.start(MIGRATE_EXISTING, catalog.throughV3) { }
        stepped.start(OPEN_EXISTING, catalog.throughV3) { store ->
            store.transactional(readonly = true) {
                assertEquals("review:draft:original", V3Leaf.all().toList().single().review)
            }
        }
        stepped.inspect { db ->
            db.withLeaf { row -> row.assertFields(AFTER_V3) }
            for (name in V2_VALUES.keys) assertNull(db.schema.getClass(LEAF).getProperty(name), name)
        }
        assertEquals(ORDER.take(2), catalog.calls)

        install(FinalRoot, FinalLeaf)
        stepped.start(MIGRATE_EXISTING, catalog.all) { }
        assertEquals(directState, assertFinal(stepped, catalog.all))
        assertEquals(ORDER, catalog.calls)
    }

    @Test
    fun v1CanLeapOverV2WithRawOnlyScalarsSurvivingAnApplicationWriteAndV4Retry() = isolated {
        val db = Database("partial-leap")
        seed(db)
        val identity = db.inspect { it.withLeaf { row -> row.identity.toString() } }
        val catalog = Catalog()
        install(V3Root, V3Leaf)
        db.start(MIGRATE_EXISTING, catalog.throughV3) {}
        assertEquals(ORDER.take(2), catalog.calls)
        db.inspect { session -> session.withLeaf { row ->
            assertEquals(identity, row.identity.toString())
            row.assertFields(AFTER_V3)
            for (name in V2_VALUES.keys) assertNull(session.schema.getClass(LEAF).getProperty(name), name)
        } }
        db.start(OPEN_EXISTING, catalog.throughV3) { store -> store.transactional {
            val leaf = V3Leaf.all().toList().single()
            assertEquals("review:draft:original", leaf.review)
            leaf.label = "edited"
        } }
        db.inspect { session -> session.withLeaf { row ->
            assertEquals(identity, row.identity.toString())
            assertEquals("edited", row.rawValue(LABEL))
            row.assertFields(AFTER_V3)
        } }

        install(FinalRoot, FinalLeaf)
        var abort = true
        val afterWrites = MigrationScript("after-partial-leap", ordinal = 410) {
            val leaf = query(LEAF, polymorphic = false).single()
            assertEquals("edited", leaf.getStringNotNull(LABEL))
            assertEquals(EXPECTED_RESULT, leaf.getStringNotNull(RESULT))
            if (abort) error("intentional partial leap failure")
        }
        val release = catalog.all + afterWrites
        val failure = assertFails {
            db.start(MIGRATE_EXISTING, release) { error("Published failed startup") }
        }
        assertTrue(generateSequence(failure) { it.cause }.any {
            "intentional partial leap failure" in it.message.orEmpty()
        }, "$failure")
        assertEquals(ORDER, catalog.calls)
        db.inspect { session ->
            assertEquals(listOf(catalog.v4.id, afterWrites.id), ScalarMigrationScripts(release).pendingIds(session))
            session.withLeaf { row ->
                assertEquals(identity, row.identity.toString())
                assertEquals("edited", row.rawValue(LABEL))
                assertNull(row.rawValue(RESULT))
                row.assertFields(AFTER_V3)
            }
        }

        abort = false
        db.start(MIGRATE_EXISTING, release) {}
        db.start(OPEN_EXISTING, release) { store -> store.transactional(readonly = true) {
            val leaf = FinalLeaf.all().toList().single()
            assertEquals("edited", leaf.label)
            assertEquals(EXPECTED_RESULT, leaf.result)
        } }
        db.inspect { session ->
            assertTrue(ScalarMigrationScripts(release).pendingIds(session).isEmpty())
            session.withLeaf { row ->
                assertEquals(identity, row.identity.toString())
                row.assertFields(AFTER_V3)
                for (name in AFTER_V3.keys) assertNull(session.schema.getClass(LEAF).getProperty(name), name)
            }
        }
        assertEquals(ORDER + catalog.v4.id, catalog.calls)
    }

    @Test
    fun purgingV3LegacyScalarsRejectsV4ConsumerWithoutReplayingCommittedHistory() = isolated {
        val db = Database("purged-before-v4")
        val catalog = Catalog()
        seed(db)
        val identity = db.inspect { it.withLeaf { row -> row.identity.toString() } }
        install(V3Root, V3Leaf)
        db.start(MIGRATE_EXISTING, catalog.throughV3,
            MigrationCleanupPolicy(purgeObsoleteData = true)) { }
        assertEquals(ORDER.take(2), catalog.calls)
        db.inspect { session -> session.withLeaf { row ->
            assertEquals(identity, row.identity.toString())
            assertEquals("review:draft:original", row.rawValue(REVIEW))
            for (name in V2_VALUES.keys) {
                assertNull(session.schema.getClass(LEAF).getProperty(name), name)
                assertFalse(row.hasProperty(name), name)
            }
        } }

        install(FinalRoot, FinalLeaf)
        repeat(2) {
            val failure = assertFails {
                db.start(MIGRATE_EXISTING, catalog.all) { error("Published failed consumer") }
            }
            assertTrue(generateSequence(failure) { it.cause }.any {
                "Missing required String: $LEAF.$DRAFT" in it.message.orEmpty()
            }, "$failure")
            db.inspect { session -> session.withLeaf { row ->
                assertEquals(identity, row.identity.toString())
                assertEquals("review:draft:original", row.rawValue(REVIEW))
                assertNull(row.rawValue(RESULT))
                for (name in V2_VALUES.keys) assertFalse(row.hasProperty(name), name)
            } }
        }
        assertEquals(ORDER.take(2) + listOf("frozen-v4", "frozen-v4"), catalog.calls)
    }

    @Test
    fun lateFailureRollsBackFrozenWritesAndCanRetryWithoutReplayAfterCommit() = isolated {
        val db = Database("rollback")
        val catalog = Catalog()
        seed(db)
        val before = db.inspect { it.withLeaf { row -> row.identity.toString() } }
        install(FinalRoot, FinalLeaf)
        var fail = true
        val failAfterWrites = MigrationScript("test-failure", ordinal = 410) {
            assertEquals(EXPECTED_RESULT, query(LEAF, polymorphic = false).single().getStringNotNull(RESULT))
            catalog.calls += "test-failure"
            if (fail) error("intentional failure after consumer")
        }
        val scripts = catalog.all + failAfterWrites
        val failure = assertFails { db.start(MIGRATE_EXISTING, scripts) { error("Published failed startup") } }
        assertTrue(generateSequence(failure) { it.cause }.any {
            "intentional failure after consumer" in it.message.orEmpty()
        }, "$failure")
        val attempt = ORDER + "test-failure"
        assertEquals(attempt, catalog.calls)
        db.inspect { session -> session.withLeaf { row ->
            assertEquals(before, row.identity.toString())
            assertEquals("original", row.rawValue(LABEL))
            assertNull(row.rawValue(RESULT))
            for (name in AFTER_V3.keys) assertFalse(row.hasProperty(name), name)
        } }

        fail = false
        db.start(MIGRATE_EXISTING, scripts) { }
        assertFinal(db, scripts)
        db.inspect { session -> session.withLeaf { assertEquals(before, it.identity.toString()) } }
        assertEquals(attempt + attempt, catalog.calls)
    }

    @Test
    fun freshV2RowsCanAdvanceAndFreshFinalDoesNotRunFrozenScripts() = isolated {
        val v2 = Database("fresh-v2")
        val catalog = Catalog()
        install(V2Root, V2Leaf)
        v2.start(CREATE_ONLY, catalog.throughV2) { store -> store.transactional {
            V2Leaf.new {
                label = "original"
                draft = "draft:original"
                score = 17
                serial = 7_000_000_123L
                flag = true
                grade = 101
                units = 12345
                weight = 1.25f
                price = 349.75
            }
        } }
        assertTrue(catalog.calls.isEmpty())
        install(FinalRoot, FinalLeaf)
        v2.start(MIGRATE_EXISTING, catalog.all) { }
        v2.start(OPEN_EXISTING, catalog.all) { store -> store.transactional(readonly = true) {
            assertEquals(EXPECTED_RESULT.replace("|false|", "|true|"), FinalLeaf.all().toList().single().result)
        } }
        assertEquals(ORDER.drop(1), catalog.calls)

        val final = Database("fresh-final")
        val finalCatalog = Catalog()
        final.start(CREATE_ONLY, finalCatalog.all) { store -> store.transactional {
            FinalLeaf.new { label = "current"; result = "created on final" }
        } }
        final.start(OPEN_EXISTING, finalCatalog.all) { store -> store.transactional(readonly = true) {
            assertEquals("created on final", FinalLeaf.all().toList().single().result)
        } }
        final.inspect { session -> session.withLeaf { row ->
            for (name in AFTER_V3.keys) {
                assertFalse(row.hasProperty(name), name)
                assertNull(session.schema.getClass(LEAF).getProperty(name), name)
            }
        } }
        assertTrue(finalCatalog.calls.isEmpty())
    }

    @Test
    fun optInPurgeRunsAfterTheFrozenConsumer() = isolated {
        val db = Database("purge")
        val catalog = Catalog()
        seed(db)
        install(FinalRoot, FinalLeaf)
        db.start(MIGRATE_EXISTING, catalog.all, MigrationCleanupPolicy(purgeObsoleteData = true)) { }
        assertFinal(db, catalog.all, retained = false)
        assertEquals(ORDER, catalog.calls)
    }

    @Test
    fun compatibleInheritedFieldCanBeReintroducedAfterConsumption() = isolated {
        val db = Database("reintroduced")
        val catalog = Catalog()
        seed(db)
        install(FinalRoot, FinalLeaf)
        db.start(MIGRATE_EXISTING, catalog.all) { }
        val rid = db.inspect { it.withLeaf { row -> row.identity.toString() } }
        install(ReintroducedRoot, ReintroducedLeaf)
        db.start(MIGRATE_EXISTING, catalog.all) { }
        db.inspect { session ->
            val property = assertNotNull(session.schema.getClass(LEAF).getProperty(SCORE))
            assertEquals(ROOT, property.ownerClass.name)
            assertEquals(PropertyType.INTEGER, property.type)
            session.withLeaf { row ->
                assertEquals(rid, row.identity.toString())
                assertEquals(22, row.rawValue(SCORE))
            }
        }
        db.start(OPEN_EXISTING, catalog.all) { store -> store.transactional {
            val leaf = ReintroducedLeaf.all().toList().single()
            assertEquals(22, leaf.score)
            assertEquals(EXPECTED_RESULT, leaf.result)
            leaf.score = 27
        } }
        db.start(OPEN_EXISTING, catalog.all) { store -> store.transactional(readonly = true) {
            assertEquals(27, ReintroducedLeaf.all().toList().single().score)
        } }
        assertEquals(ORDER, catalog.calls)
    }

    @Test
    fun frozenScriptsCanWriteInactiveFieldsOnAnExistingObsoleteRowBeforeDeletingIt() = isolated {
        val db = Database("obsolete-row")
        install(V1Root, V1Leaf, Obsolete)
        db.start(CREATE_ONLY) { store -> store.transactional {
            V1Leaf.new { label = "keeper" }
            Obsolete.new { source = "old row" }
        } }
        install(FinalRoot, FinalLeaf)
        val producer = MigrationScript("obsolete-v2", ordinal = 200) {
            val old = query(RETIRED, polymorphic = false).single()
            old.setString(DRAFT, "archived:${old.getStringNotNull("source")}")
            old.setBoolean(FLAG, false)
        }
        val consumer = MigrationScript("obsolete-v4", ordinal = 400) {
            val old = query(RETIRED, polymorphic = false).single()
            assertEquals(false, old.getBoolean(FLAG))
            query(LEAF, polymorphic = false).single().setString(RESULT, old.getStringNotNull(DRAFT))
            old.delete()
            assertTrue(query(RETIRED, polymorphic = false).none())
        }
        val catalog = listOf(consumer, producer)
        db.start(MIGRATE_EXISTING, catalog) { }
        db.inspect { assertNull(it.schema.getClass(RETIRED)) }
        db.start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            assertEquals("archived:old row", FinalLeaf.all().toList().single().result)
        } }
    }

    private class Catalog {
        val calls = mutableListOf<String>()
        val v2 = MigrationScript("frozen-v2", ordinal = 200) {
            calls += "frozen-v2"
            assertTrue(query(ROOT, polymorphic = false).none())
            for (row in query(ROOT, polymorphic = true)) {
                row.setString(DRAFT, "draft:${row.getStringNotNull(LABEL)}")
                row.setInt(SCORE, 17)
                row.setLong(SERIAL, 7_000_000_123L)
                row.setBoolean(FLAG, false)
                row.setByte(GRADE, 101.toByte())
                row.setShort(UNITS, 12_345.toShort())
                row.setFloat(WEIGHT, 1.25f)
                row.setDouble(PRICE, 349.75)
            }
        }
        val v3 = MigrationScript("frozen-v3", ordinal = 300) {
            calls += "frozen-v3"
            for (row in query(LEAF, polymorphic = false)) {
                row.setInt(SCORE, checkNotNull(row.getInt(SCORE)) + 5)
                row.setString(REVIEW, "review:${row.getStringNotNull(DRAFT)}")
            }
        }
        val v4 = MigrationScript("frozen-v4", ordinal = 400) {
            calls += "frozen-v4"
            for (row in query(ROOT, polymorphic = true)) row.setString(RESULT, row.render())
        }
        val throughV2 = listOf(v2)
        val throughV3 = listOf(v3, v2)
        val all = listOf(v4, v2, v3)
    }

    private fun seed(db: Database) {
        install(V1Root, V1Leaf)
        db.start(CREATE_ONLY) { store -> store.transactional { V1Leaf.new { label = "original" } } }
    }

    private fun assertFinal(db: Database, catalog: List<Migration>, retained: Boolean = true): Map<String, Any?> {
        db.start(OPEN_EXISTING, catalog) { store -> store.transactional(readonly = true) {
            val row = FinalLeaf.all().toList().single()
            assertEquals("original", row.label)
            assertEquals(EXPECTED_RESULT, row.result)
        } }
        return db.inspect { session -> session.withLeaf { row ->
            assertEquals(EXPECTED_RESULT, row.rawValue(RESULT))
            for (name in AFTER_V3.keys) assertNull(session.schema.getClass(LEAF).getProperty(name), name)
            if (retained) row.assertFields(AFTER_V3)
            else for (name in AFTER_V3.keys) assertFalse(row.hasProperty(name), name)
            (AFTER_V3.keys + RESULT).associateWith { row.rawValue(it) }
        } }
    }

    private inner class Database(private val name: String) {
        fun <T> start(mode: DiskStartupMode, scripts: List<Migration> = emptyList(),
                      cleanup: MigrationCleanupPolicy = MigrationCleanupPolicy(), run: (TransientEntityStoreImpl) -> T): T =
            StaticStoreContainer.withMigratedDiskStore(folder.root.toPath(), name, "admin", "password", mode,
                ASSURANCES, scripts, cleanup, autoIndexSimpleProperties = false, services = run)

        fun <T> inspect(read: (DatabaseSessionEmbedded) -> T): T = withDiskMigrationTarget(
            folder.root.toPath(), name, "admin", "password", OPEN_EXISTING, ASSURANCES,
        ) { target -> target.readTransaction(read) }
    }

    open class V1Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<V1Root>(ROOT)
        var label by xdRequiredStringProp(indexed = false)
        var result by xdStringProp(indexed = false)
    }
    class V1Leaf(entity: Entity) : V1Root(entity) {
        companion object : XdNaturalEntityType<V1Leaf>(LEAF)
    }
    open class V2Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<V2Root>(ROOT)
        var label by xdRequiredStringProp(indexed = false)
        var result by xdStringProp(indexed = false)
        var draft by xdStringProp(dbName = DRAFT, indexed = false)
        var score by xdNullableIntProp(dbName = SCORE, indexed = false)
        var serial by xdLongProp(dbName = SERIAL, indexed = false)
        var flag by xdBooleanProp(dbName = FLAG, indexed = false)
        var grade by xdByteProp(dbName = GRADE, indexed = false)
        var units by xdShortProp(dbName = UNITS, indexed = false)
        var weight by xdFloatProp(dbName = WEIGHT, indexed = false)
        var price by xdDoubleProp(dbName = PRICE, indexed = false)
    }
    class V2Leaf(entity: Entity) : V2Root(entity) {
        companion object : XdNaturalEntityType<V2Leaf>(LEAF)
    }
    open class V3Root(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<V3Root>(ROOT)
        var label by xdRequiredStringProp(indexed = false)
        var result by xdStringProp(indexed = false)
        var review by xdStringProp(dbName = REVIEW, indexed = false)
    }
    class V3Leaf(entity: Entity) : V3Root(entity) {
        companion object : XdNaturalEntityType<V3Leaf>(LEAF)
    }
    open class FinalRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<FinalRoot>(ROOT)
        var label by xdRequiredStringProp(indexed = false)
        var result by xdStringProp(indexed = false)
    }
    class FinalLeaf(entity: Entity) : FinalRoot(entity) {
        companion object : XdNaturalEntityType<FinalLeaf>(LEAF)
    }
    open class ReintroducedRoot(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ReintroducedRoot>(ROOT)
        var label by xdRequiredStringProp(indexed = false)
        var result by xdStringProp(indexed = false)
        var score by xdNullableIntProp(dbName = SCORE, indexed = false)
    }
    class ReintroducedLeaf(entity: Entity) : ReintroducedRoot(entity) {
        companion object : XdNaturalEntityType<ReintroducedLeaf>(LEAF)
    }
    class Obsolete(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Obsolete>(RETIRED)
        var source by xdRequiredStringProp(indexed = false)
    }

    private companion object {
        const val ROOT = "FrozenScalarRoot"
        const val LEAF = "FrozenScalarLeaf"
        const val RETIRED = "FrozenScalarObsolete"
        const val LABEL = "label"
        const val RESULT = "result"
        const val DRAFT = "legacy_draft"
        const val SCORE = "legacy_score"
        const val SERIAL = "legacy_serial"
        const val FLAG = "legacy_flag"
        const val GRADE = "legacy_grade"
        const val UNITS = "legacy_units"
        const val WEIGHT = "legacy_weight"
        const val PRICE = "legacy_price"
        const val REVIEW = "legacy_review"
        const val EXPECTED_RESULT = "draft:original|22|7000000123|false|101|12345|1.25|349.75|review:draft:original"
        val ASSURANCES = DiskStartupAssurances(true, true, true)
        val ORDER = listOf("frozen-v2", "frozen-v3", "frozen-v4")
        val V2_VALUES = linkedMapOf<String, Any>(DRAFT to "draft:original", SCORE to 17, SERIAL to 7_000_000_123L,
            FLAG to false, GRADE to 101.toByte(), UNITS to 12_345.toShort(), WEIGHT to 1.25f, PRICE to 349.75)
        val AFTER_V3 = V2_VALUES + mapOf(SCORE to 22, REVIEW to "review:draft:original")
        val TYPES = mapOf(DRAFT to PropertyType.STRING, SCORE to PropertyType.INTEGER, SERIAL to PropertyType.LONG,
            FLAG to PropertyType.BOOLEAN, GRADE to PropertyType.BYTE, UNITS to PropertyType.SHORT,
            WEIGHT to PropertyType.FLOAT, PRICE to PropertyType.DOUBLE, REVIEW to PropertyType.STRING)

        fun MigrationRecord.render() = listOf(
            getStringNotNull(DRAFT), getIntNotNull(SCORE), getLongNotNull(SERIAL),
            getBooleanNotNull(FLAG), getByteNotNull(GRADE), getShortNotNull(UNITS),
            getFloatNotNull(WEIGHT), getDoubleNotNull(PRICE), getStringNotNull(REVIEW),
        ).joinToString("|")

        fun EntityImpl.rawValue(name: String): Any? = getPropertyInternal<Any>(name, false)

        fun EntityImpl.assertFields(expected: Map<String, Any>) {
            for ((name, value) in expected) {
                assertTrue(hasProperty(name), name)
                assertEquals(value, rawValue(name), name)
                assertEquals(TYPES.getValue(name), getPropertyTypeInternal(name)?.publicPropertyType, name)
            }
        }

        fun <T> DatabaseSessionEmbedded.withLeaf(read: (EntityImpl) -> T): T =
            activeTransaction.query("select from $LEAF").use {
                read(it.entityStream().iterator().asSequence().single() as EntityImpl)
            }
    }
}
