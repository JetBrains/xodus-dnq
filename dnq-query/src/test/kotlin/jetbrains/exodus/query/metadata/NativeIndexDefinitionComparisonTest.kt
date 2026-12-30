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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.config.YouTrackDBConfig
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.INTEGER
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType.LINKBAG
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.CONFIRMED_MISSING
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.INCOMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.UNVERIFIABLE
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame

class NativeIndexDefinitionComparisonTest {
    @Rule @JvmField
    val temporaryFolder = TemporaryFolder(File(System.getProperty("exodus.tests.buildDirectory")))

    private val link = NativeIndexComponent.LinkBagByValue(declaringClass = "Parent", property = "out_Rel", edgeClass = "Rel")
    private val scalar = NativeIndexComponent.Scalar(ModelIndexField(
        IndexFieldDeclaration("code", true), DeclarationPropertyId("Parent", "code"),
        INTEGER, DefaultCollate::class.java.name, optional = true, options = emptyMap()
    ))
    private val solo = NativeIndexDefinition("Native_solo", "Source", listOf(link), unique = false, includesNulls = false)
    private val mixed = NativeIndexDefinition("Native_mixed", "Source", listOf(scalar, link), unique = true, includesNulls = true)

    @Test
    fun comparesPersistedNativeModeOrderAndScope() {
        open().use { db ->
            db.create("native", DatabaseType.DISK, "admin", "password", "admin")
            db.open("native", "admin", "password").use { session ->
                session.createSchema()
                session.withTx { session.activeTransaction.newVertex("Leaf").setProperty("code", 7) }
                val source = session.schema.getClass("Source")
                source.install("Native_solo", "NOTUNIQUE", true, "out_Rel by value")
                source.install("Native_mixed", "UNIQUE", false, "code", "out_Rel by value")
                source.install("Native_bare", "NOTUNIQUE", true, "out_Rel")
                source.install("Native_mixed_bare", "UNIQUE", false, "code", "out_Rel")
            }
        }
        open().use { db ->
            db.open("native", "admin", "password").use { session ->
                session.beginReadOnly()
                val tx = session.activeTransaction
                try {
                    val catalog = session.catalog()
                    val absent = mixed.copy(name = "Native_absent")
                    val cases = listOf(
                        solo to COMPATIBLE,
                        mixed to COMPATIBLE,
                        solo.copy(name = "Native_bare") to INCOMPATIBLE,
                        mixed.copy(name = "Native_mixed_bare") to INCOMPATIBLE,
                        mixed.copy(components = listOf(link, scalar)) to INCOMPATIBLE,
                        mixed.copy(owner = "Sibling") to INCOMPATIBLE,
                        solo.copy(unique = true) to INCOMPATIBLE,
                        solo.copy(includesNulls = true) to INCOMPATIBLE,
                        absent to CONFIRMED_MISSING,
                        absent.copy(components = listOf(scalar, link.copy(property = "out_Missing"))) to UNVERIFIABLE
                    )
                    val checks = session.compareNativeIndexDefinitions(cases.map { it.first })
                    assertEquals(cases.map { it.second }, checks.map { it.status }, checks.toString())
                    assertSame(tx, session.activeTransaction)
                    assertEquals(catalog, session.catalog())
                    tx.query("select from Source").use { rows ->
                        assertEquals(listOf(7), rows.stream().map { it.getProperty<Int>("code") }.toList())
                    }
                } finally {
                    tx.rollback()
                }
            }
        }
    }

    @Test
    fun emptyCoveredClassWithShadowedBagBlocksConfirmedAbsence() = fixture { session ->
        session.createSchema(shadow = true)
        session.beginReadOnly()
        try {
            val check = session.compareNativeIndexDefinitions(listOf(mixed)).single()
            assertEquals(INCOMPATIBLE, check.status, check.detail)
            assertFalse(session.schema.indexExists(mixed.name))
        } finally {
            session.activeTransaction.rollback()
        }
    }

    @Test
    fun pendingNativeIndexIsNotInstalledEvidence() = fixture { session ->
        session.createSchema()
        val tx = session.begin()
        try {
            assertEquals(CONFIRMED_MISSING, session.compareNativeIndexDefinitions(listOf(solo)).single().status)
            session.schema.getClass("Source").install("Native_solo", "NOTUNIQUE", true, "out_Rel by value")
            assertNotNull(session.sharedContext.indexManager.getIndex(session, "Native_solo"))
            assertFalse(session.schema.indexExists("Native_solo"))
            assertEquals(UNVERIFIABLE, session.compareNativeIndexDefinitions(listOf(solo)).single().status)
            assertSame(tx, session.activeTransaction)
        } finally {
            tx.rollback()
        }
        session.withTx {
            assertEquals(CONFIRMED_MISSING, session.compareNativeIndexDefinitions(listOf(solo)).single().status)
        }
    }

    private fun open() = YouTrackDBInternal.embedded(
        temporaryFolder.root.absolutePath, YouTrackDBConfig.defaultConfig(), false
    ).newYouTrackDb()

    private fun fixture(action: (DatabaseSessionEmbedded) -> Unit) = open().use { db ->
        db.create("native", DatabaseType.DISK, "admin", "password", "admin")
        db.open("native", "admin", "password").use(action)
    }

    private fun DatabaseSessionEmbedded.createSchema(shadow: Boolean = false) = withTx {
        val parent = schema.createVertexClass("Parent")
        val source = schema.createClass("Source", parent)
        schema.createClass("Sibling", parent)
        val leaf = schema.createClass("Leaf", source)
        val edge = schema.createEdgeClass("Rel")
        parent.createProperty("code", INTEGER)
        parent.createProperty("out_Rel", LINKBAG, edge)
        if (shadow) leaf.createProperty("out_Rel", LINKBAG, edge)
    }

    private fun SchemaClass.install(name: String, kind: String, ignoreNulls: Boolean, vararg fields: String) =
        createIndex(name, kind, null, mapOf("ignoreNullValues" to ignoreNulls), *fields)

    private fun DatabaseSessionEmbedded.catalog() = sharedContext.indexManager.getIndexes(this)
        .associate { it.name to it.indexId }
}
