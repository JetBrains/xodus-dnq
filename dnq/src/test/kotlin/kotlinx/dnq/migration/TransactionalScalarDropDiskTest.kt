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

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass.INDEX_TYPE
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdRequiredStringProp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

private const val LABEL = "ScalarDropRow"
private const val INDEX = "ScalarDropRow_code"
private const val UNIQUE_INDEX = "ScalarDropRow_code_unique"

class TransactionalScalarDropDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun failedMigrationRestoresUniqueIndexAndRetryCommitsDuplicateWithoutReplay() = isolated {
        install(UniqueScalarDropRow)
        start(CREATE_ONLY) { store ->
            store.transactional {
                UniqueScalarDropRow.new { code = "one" }
                UniqueScalarDropRow.new { code = "two" }
            }
        }
        val originalId = readDisk { session ->
            assertNotNull(session.sharedContext.indexManager.getIndex(session, UNIQUE_INDEX)).indexId
        }

        install(ScalarDropRow)
        val interrupted = IllegalStateException("after duplicate update")
        var abort = true
        var executions = 0
        val catalog = listOf(MigrationScript("allow-duplicate-code") {
            executions++
            val row = query(LABEL).single { it.getStringNotNull("code") == "two" }
            row.setString("code", "one")
            if (abort) throw interrupted
        })
        assertSame(interrupted, rejectStart(MIGRATE_EXISTING, catalog))
        assertEquals(1, executions)

        readDisk { session ->
            assertEquals(listOf(catalog.single().id), ScalarMigrationScripts(catalog).pendingIds(session))
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, UNIQUE_INDEX))
            assertEquals(originalId, index.indexId)
            assertEquals("UNIQUE", index.type)
            assertEquals(listOf("code"), index.definition.properties)
            assertEquals(listOf("one", "two"), session.codeList().sorted())
            for (code in listOf("one", "two")) {
                assertEquals(listOf(session.ridOf(code)), index.getRids(session, code).use { it.toList() })
            }
        }
        disk { session ->
            val tx = session.begin()
            try {
                val duplicate = assertFailsWith<RecordDuplicatedException> {
                    session.duplicateCode()
                    tx.commit()
                }
                assertEquals(UNIQUE_INDEX, duplicate.indexName)
            } finally {
                if (tx.isActive) tx.rollback()
            }
        }

        abort = false
        start(MIGRATE_EXISTING, catalog) { store ->
            assertEquals(listOf("one", "one"), store.transactional(readonly = true) {
                ScalarDropRow.all().toList().map { it.code }.sorted()
            })
        }
        assertEquals(2, executions)
        readDisk { session ->
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(session))
            assertNull(session.sharedContext.indexManager.getIndex(session, UNIQUE_INDEX))
            assertEquals(listOf("one", "one"), session.codeList().sorted())
        }
        start(OPEN_EXISTING, catalog) { store ->
            assertEquals(listOf("one", "one"), store.transactional(readonly = true) {
                ScalarDropRow.all().toList().map { it.code }.sorted()
            })
        }
        assertEquals(2, executions)
        readDisk { session ->
            assertNull(session.sharedContext.indexManager.getIndex(session, UNIQUE_INDEX))
            assertEquals(emptyList(), ScalarMigrationScripts(catalog).pendingIds(session))
            assertEquals(listOf("one", "one"), session.codeList().sorted())
        }
    }

    @Test
    fun rollbackRestoresPopulatedNonUniqueIndexAfterColdReopen() = isolated {
        seed(INDEX_TYPE.NOTUNIQUE)
        val originalId = readDisk { session -> assertNotNull(session.sharedContext.indexManager.getIndex(session, INDEX)).indexId }
        disk { session ->
            val tx = session.begin()
            session.sharedContext.indexManager.dropIndex(session, INDEX)
            session.duplicateCode()
            tx.rollback()
        }

        readDisk { session ->
            val index = assertNotNull(session.sharedContext.indexManager.getIndex(session, INDEX))
            assertEquals(originalId, index.indexId)
            assertEquals("NOTUNIQUE", index.type)
            assertEquals(setOf("one", "two"), session.codes())
            assertEquals(listOf(session.ridOf("one")), index.getRids(session, "one").use { it.toList() })
        }
    }

    private fun seed(type: INDEX_TYPE) {
        install(ScalarDropRow)
        start(CREATE_ONLY) { store ->
            store.transactional {
                ScalarDropRow.new { code = "one" }
                ScalarDropRow.new { code = "two" }
            }
        }
        disk { session -> session.schema.getClass(LABEL).createIndex(INDEX, type, "code") }
    }

    private fun DatabaseSessionEmbedded.duplicateCode() {
        activeTransaction.query("select from $LABEL where code = 'two'").use { rows ->
            rows.vertexStream().iterator().asSequence().single().setProperty("code", "one")
        }
    }

    private fun DatabaseSessionEmbedded.codeList(): List<String> =
        activeTransaction.query("select from $LABEL").use { rows ->
            rows.entityStream().iterator().asSequence().map { checkNotNull((it as EntityImpl).getProperty<String>("code")) }.toList()
        }

    private fun DatabaseSessionEmbedded.codes() = codeList().toSet()

    private fun DatabaseSessionEmbedded.ridOf(code: String) =
        activeTransaction.query("select from $LABEL where code = ?", code).use { rows ->
            rows.entityStream().iterator().asSequence().single().identity
        }

    class UniqueScalarDropRow(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<UniqueScalarDropRow>(LABEL) {
            override val compositeIndices = listOf(listOf(UniqueScalarDropRow::code))
        }
        var code by xdRequiredStringProp(indexed = false)
    }

    class ScalarDropRow(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<ScalarDropRow>(LABEL)
        var code by xdRequiredStringProp(indexed = false)
    }
}
