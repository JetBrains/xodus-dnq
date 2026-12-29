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

import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.SimpleModelPlugin
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdModelPlugin
import kotlinx.dnq.XdModelPlugins
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdStringProp
import org.junit.Test
import kotlin.reflect.KProperty1
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegisteredPluginsMigrationDiskTest : SchemaEvolutionTestBase() {
    @Test
    fun emptyRegisteredPluginDoesNotBlockCreateOrColdOpen() = isolated {
        fun register() {
            install(EmptyPluginIssue)
            XdModel.plugins.clear()
            XdModel.withPlugins(SimpleModelPlugin(emptyList()))
        }
        register()
        start(CREATE_ONLY) { store -> store.transactional { EmptyPluginIssue.new { title = "created" } } }
        register()
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) { assertEquals("created", EmptyPluginIssue.all().toList().single().title) }
        }
    }

    @Test
    fun installedScalarAndLinkAliasesSurviveColdOpenAndKeepNativeComposite() = isolated {
        fun register(): TraversedPlugin {
            install(PluginIssue, PluginProject)
            XdModel.plugins.clear()
            return TraversedPlugin(listOf(PluginIssue::pluginNote, PluginIssue::pluginProject)).also(XdModel::withPlugins)
        }
        val first = register()
        start(CREATE_ONLY) { store ->
            store.transactional {
                val project = PluginProject.new { title = "target" }
                PluginIssue.new {
                    pluginNote = "stored"
                    pluginProject = project
                }
            }
        }
        assertEquals(2, first.reads, "One registration traversal and one startup traversal")
        val indexId = assertInstalled()

        val reopened = register()
        start(OPEN_EXISTING) { store ->
            store.transactional(readonly = true) {
                val issue = PluginIssue.all().toList().single()
                assertEquals("stored", issue.pluginNote)
                assertEquals("target", issue.pluginProject?.title)
            }
        }
        assertEquals(2, reopened.reads, "Migrated runtime initialization must reuse the startup traversal")
        assertEquals(indexId, assertInstalled())
    }

    @Test
    fun pluginInstalledOnExistingDataCanRetireAndReturnWithoutReplayingBackfill() = isolated {
        fun withoutPlugin() {
            XdModel.plugins.clear()
            install(BareIssue, PluginProject)
        }
        fun withPlugin() {
            XdModel.plugins.clear()
            install(PluginIssue, PluginProject)
            XdModel.withPlugins(SimpleModelPlugin(listOf(PluginIssue::pluginNote, PluginIssue::pluginProject)))
        }
        withoutPlugin()
        start(CREATE_ONLY) { store ->
            store.transactional {
                BareIssue.new()
                PluginProject.new { title = "target" }
            }
        }
        val backfill = MigrationScript("install-issue-plugin") {
            val project = directed(optionalOne("PluginIssue", "plugin_project"), "PluginProject")
            rows("PluginIssue").single().apply {
                check(!has(NOTE))
                writeText(NOTE, "stored")
                setLink(project, rows("PluginProject").single())
            }
        }
        withPlugin()
        start(MIGRATE_EXISTING, listOf(backfill)) { }
        assertInstalled()

        withoutPlugin()
        start(MIGRATE_EXISTING) { }
        readDisk { db ->
            val owner = db.schema.getClass("PluginIssue")
            assertNull(owner.getProperty(NOTE))
            assertNull(owner.getProperty(OUT))
            assertEquals(1L, db.countClass("PluginIssue__plugin_project_link", false))
        }
        withPlugin()
        start(MIGRATE_EXISTING, listOf(backfill)) { }
        assertInstalled()
        start(OPEN_EXISTING, listOf(backfill)) { store ->
            store.transactional(readonly = true) {
                val issue = PluginIssue.all().toList().single()
                assertEquals("stored", issue.pluginNote)
                assertEquals("target", issue.pluginProject?.title)
            }
        }
    }

    @Test
    fun competingInstallersFailBeforeCreatingStorage() = isolated {
        install(PluginIssue, PluginProject)
        repeat(2) { XdModel.withPlugins(SimpleModelPlugin(listOf(PluginIssue::pluginNote))) }
        assertContains(assertIs<IllegalArgumentException>(rejectStart(CREATE_ONLY)).message.orEmpty(),
            "PluginIssue::pluginNote")
        assertTrue(folder.root.list().orEmpty().isEmpty())
    }

    @Test
    fun emptyTraversalCannotAuthorizeAPreviouslyInstalledExtension() = isolated {
        install(PluginIssue, PluginProject)
        val plugin = TraversedPlugin(listOf(PluginIssue::pluginNote))
        XdModel.withPlugins(plugin)
        plugin.extensions = emptyList()
        assertContains(assertIs<IllegalArgumentException>(rejectStart(CREATE_ONLY)).message.orEmpty(),
            "omitted installed extensions")
        assertTrue(folder.root.list().orEmpty().isEmpty())
    }

    private fun assertInstalled() = readDisk { session ->
        val source = session.schema.getClass("PluginIssue")
        val edge = session.schema.getClass("PluginIssue__plugin_project_link")
        assertEquals(source.name, source.getProperty(NOTE).ownerClass.name)
        assertEquals(edge.name, source.getProperty(OUT).linkedClass.name)
        assertEquals("PluginProject", edge.getProperty("in").linkedClass.name)
        val index = session.sharedContext.indexManager.getIndexes(session).single {
            it.definition?.let { definition -> definition.className == source.name && definition.properties == listOf(NOTE, OUT) } == true
        }
        assertEquals(listOf("$NOTE collate ci", "$OUT by value"), index.definition.fieldsToIndex)
        val tx = session.activeTransaction
        val target = tx.query("select from PluginProject").use { it.vertexStream().iterator().asSequence().single().identity }
        val issue = tx.query("select from PluginIssue").use { it.vertexStream().iterator().asSequence().single().identity }
        assertEquals(listOf(issue), index.getRids(session, CompositeKey("stored", target)).use { it.toList() })
        index.indexId
    }

    private class TraversedPlugin(var extensions: List<KProperty1<out XdEntity, *>>) : XdModelPlugin, XdModelPlugins {
        var reads = 0
            private set
        override val plugins: List<XdModelPlugin> = listOf(this)
        override val typeExtensions: List<KProperty1<out XdEntity, *>>
            get() { reads++; return extensions }
    }

    class EmptyPluginIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<EmptyPluginIssue>()
        var title by xdRequiredStringProp(indexed = false)
    }

    class PluginIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PluginIssue>() {
            override val nonUniqueCompositeIndices: List<List<KProperty1<PluginIssue, *>>>
                get() = listOf(listOf(PluginIssue::pluginProject, PluginIssue::pluginNote))
        }
    }

    class BareIssue(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BareIssue>("PluginIssue")
    }

    class PluginProject(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<PluginProject>()
        var title by xdRequiredStringProp(indexed = false)
    }
}

private typealias PluginIssue = RegisteredPluginsMigrationDiskTest.PluginIssue
private typealias PluginProject = RegisteredPluginsMigrationDiskTest.PluginProject
private const val NOTE = "plugin_note"
private const val OUT = "out_PluginIssue__plugin_project_link"
private var PluginIssue.pluginNote by xdStringProp(dbName = NOTE, indexed = false)
private var PluginIssue.pluginProject by xdLink0_1(PluginProject, dbPropertyName = "plugin_project")
