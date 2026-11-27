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
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType as EngineType
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.EntityMetaDataImpl
import jetbrains.exodus.query.metadata.assertRuntimeTargets
import kotlinx.dnq.util.captureModelDeclarations
import kotlinx.dnq.util.prepareRuntimeModel
import org.junit.Test
import java.io.Closeable
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.*

class ModelRuntimePreparationDiskTest {
    @Test
    fun preservesCommittedStateAcrossLifecycleAndReopen() = withPreparationHierarchy {
        XdModel.registerNode(DiskChild)
        XdModel.registerNode(DiskMissing)
        withFixture(configuredFixtureRoot()) { owned ->
            val params = YTDBDatabaseParams.builder().withDatabasePath(owned.path.toString())
                .withDatabaseName("preparation").withDatabaseType(DatabaseType.DISK)
                .withAppUser("admin", "password").withCallFsync(true).build()
            fun <T> manage(block: (YouTrackDBImpl) -> T): T = owned.manage(
                { YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl },
                { manager ->
                    manager.close()
                    check(!manager.isOpen()) { "Native manager remains open for ${owned.path}" }
                },
                block
            )
            lateinit var firstManager: YouTrackDBImpl
            val baseline = manage { manager ->
                firstManager = manager
                assertTrue(manager.isOpen(), "first native manager")
                manager.create("preparation", DatabaseType.DISK, params.youTrackDBConfig, "admin", "password", "admin")
                manager.open("preparation", "admin", "password").use { it.seed() }
                val before = manager.snapshot()
                before.assertSeed()
                fun checkState(phase: String) = assertEquals(before, manager.snapshot(), phase)

                val firstCapture = XdModel.captureModelDeclarations()
                checkState("first capture")
                val first = firstCapture.prepareRuntimeModel()
                val parent = mapOf("value" to "INTEGER true true", "expected" to "STRING true true",
                    "localEntityId" to "LONG true true")
                assertRuntimeTargets(first, mapOf("DiskParent" to parent, "DiskChild" to parent,
                    "DiskMissing" to mapOf("localEntityId" to "LONG true true")))
                val prepared = first.prepare()
                fun checkEnd(present: Boolean) {
                    for (name in listOf("DiskParent", "DiskChild")) {
                        val end = first.getEntityMetaData(name)!!.getAssociationEndMetaData("historical")
                        assertEquals(present, end != null, name)
                        if (end != null) assertEquals("DiskParent", end.oppositeEntityMetaData.type)
                    }
                }
                checkEnd(true)
                checkState("prepared")
                first.init()
                val initialized = first.prepare()
                assertNotSame(prepared, initialized)
                checkEnd(true)
                checkState("init")
                first.addEntityMetaData(EntityMetaDataImpl().apply { type = "DiskProbe" })
                assertNotSame(initialized, first.prepare())
                assertTrue(first.prepare().containsKey("DiskProbe"))
                checkEnd(true)
                checkState("invalidate and reprepare")
                assertTrue(first.hasAssociation("DiskParent", "DiskParent", "historical"))
                first.removeAssociation("DiskParent", "historical")
                assertFalse(first.hasAssociation("DiskParent", "DiskParent", "historical"))
                checkEnd(false)
                checkState("canonical removal")
                first.init()
                checkEnd(false)
                checkState("rebuild after removal")
                val secondCapture = XdModel.captureModelDeclarations()
                checkState("second capture")
                val second = secondCapture.prepareRuntimeModel()
                assertNotSame(first, second)
                assertNotNull(second.getEntityMetaData("DiskChild")!!.getAssociationEndMetaData("historical"))
                assertFalse(second.prepare().containsKey("DiskProbe"))
                checkState("second preparation")
                before
            }
            assertFalse(firstManager.isOpen(), "first native manager closed before reopen")
            manage { manager ->
                assertTrue(manager.isOpen(), "fresh native manager")
                assertNotSame(firstManager, manager)
                assertNotSame(firstManager.internal, manager.internal)
                assertEquals(baseline, manager.snapshot(), "fresh manager, existing database")
            }
        }
    }

    @Test
    fun allocatesInSelectedFixtureParent() {
        for (explicit in listOf(false, true)) withFixture(configuredFixtureRoot(), staging = true) { control ->
            val root = control.path
            val selected = root.toString().takeIf { explicit }
            val defaultRoot = {
                check(!explicit) { "Explicit allocation read the default" }
                root.toString()
            }
            lateinit var stage: Path
            withFixture(selected, defaultRoot, staging = true) { staging ->
                stage = staging.path
                assertEquals(root, stage.parent)
                withFixture(stage.toString()) { target ->
                    val sentinel = Files.writeString(target.path.resolve("unrelated"), "retained", StandardOpenOption.CREATE_NEW)
                    lateinit var actual: Path
                    withFixture(selected, defaultRoot) {
                        actual = it.path
                        assertEquals(root, actual.parent)
                        Files.createSymbolicLink(actual.resolve("outside"), target.path)
                    }
                    assertTrue(Files.notExists(actual, LinkOption.NOFOLLOW_LINKS))
                    assertEquals("retained", Files.readString(sentinel))
                }
            }
            assertTrue(Files.notExists(stage, LinkOption.NOFOLLOW_LINKS))
            Files.list(root).use { assertEquals(0L, it.count()) }
        }
    }

    @Test
    fun rejectsUnsafeExplicitFixtureRoot() = withFixture(configuredFixtureRoot(), staging = true) { control ->
        val root = control.path
        withFixture(root.toString()) { fileOwner ->
            val file = Files.createFile(fileOwner.path.resolve("not-a-directory"))
            for (unsafe in listOf("", ".", checkoutRoot().toString(), "$root/.", "$file", "${root.resolve("absent")}")) {
                for (staging in listOf(false, true)) assertFailsWith<IllegalArgumentException>(unsafe) {
                    withFixture(unsafe, { error("Invalid explicit allocation read the default") }, staging) {
                        error("Invalid explicit allocation created a directory")
                    }
                }
            }
            Files.list(fileOwner.path).use { assertEquals(listOf(file), it.toList()) }
            Files.list(root).use { assertEquals(listOf(fileOwner.path), it.toList()) }
        }
        Files.list(root).use { assertEquals(0L, it.count()) }
    }

    @Test
    fun refusesSubstitutedActualAtCleanup() = checkReplacement(staging = false)

    @Test
    fun refusesSubstitutedStagingAtCleanup() = checkReplacement(staging = true)

    @Test
    fun refusesSubstitutedActualBeforeEitherManagerOpen() {
        checkReplacement(staging = false, opensBeforeReplacement = 0)
        checkReplacement(staging = false, opensBeforeReplacement = 1)
    }

    @Test
    fun refusesRootSymlinkAtCleanup() {
        for (staging in listOf(false, true)) checkReplacement(staging, rootLink = true)
    }

    @Test
    fun refusesRootSymlinkBeforeManagerOpen() {
        checkReplacement(staging = false, opensBeforeReplacement = 0, rootLink = true)
    }

    private fun checkReplacement(staging: Boolean, opensBeforeReplacement: Int? = null, rootLink: Boolean = false) {
        lateinit var stage: Path
        lateinit var original: Path
        lateinit var slot: Path
        var opens = 0
        var closes = 0
        var releases = 0
        var deletions = 0
        val failure = assertFailsWith<IllegalStateException> {
            withRetentionStage { control ->
                stage = control.path
                Files.writeString(stage.resolve("unrelated"), "retained", StandardOpenOption.CREATE_NEW)
                withFixture(stage.toString(), staging = staging, delete = {
                    deletions++
                    fail("Unexpected deletion: $it")
                }, release = { proof -> proof.close().also { releases++ } }) { owned ->
                    fun open() = owned.manage({ opens++ }, { closes++ }) {}
                    repeat(opensBeforeReplacement ?: 0) { open() }
                    slot = owned.path
                    original = control.substituteChildForControl(owned, rootLink)
                    if (opensBeforeReplacement != null) open()
                }
            }
        }
        assertRetainedStage(failure, stage, 0, original, slot)
        assertEquals(0, deletions)
        // Check survival after both scopes release their proofs and all cleanup has returned.
        assertEquals("Disk fixture may remain at $slot", failure.message)
        assertEquals("Cannot confirm original disk fixture directory identity", failure.cause?.message)
        assertEquals(opensBeforeReplacement ?: 0, opens)
        assertEquals(opens, closes)
        assertEquals(1, releases)
        assertEquals("original", Files.readString(original.resolve("sentinel")))
        if (rootLink) {
            assertEquals(original, Files.readSymbolicLink(slot))
        } else {
            assertEquals("replacement", Files.readString(slot.resolve("sentinel")))
        }
        assertEquals("retained", Files.readString(stage.resolve("unrelated")))
    }

    @Test
    fun retainsActualAfterUncertainManagerAcquisitionOrClose() {
        for (acquisition in listOf(true, false)) {
            val cause = IllegalStateException("Injected manager failure")
            lateinit var stage: Path
            lateinit var actual: Path
            var opens = 0
            var closes = 0
            var releases = 0
            val failure = assertFailsWith<IllegalStateException> {
                withRetentionStage { staging ->
                    stage = staging.path
                    Files.writeString(stage.resolve("unrelated"), "retained", StandardOpenOption.CREATE_NEW)
                    withFixture(stage.toString(), delete = { fail("Unexpected deletion: $it") },
                        release = { proof -> proof.close().also { releases++ } }) { owned ->
                        actual = owned.path
                        Files.writeString(actual.resolve("sentinel"), "original", StandardOpenOption.CREATE_NEW)
                        fun open() {
                            opens++
                            if (acquisition) throw cause
                        }
                        val primary = assertFailsWith<IllegalStateException> {
                            owned.manage(::open, {
                                closes++
                                throw cause
                            }) {}
                        }
                        assertSame(cause, primary)
                        assertFailsWith<IllegalStateException> { owned.manage(::open, {}) {} }
                        throw primary
                    }
                }
            }
            assertSame(cause, failure)
            assertRetainedStage(failure, stage, 1, actual)
            val actualRefusal = failure.suppressed.first()
            assertEquals("Disk fixture may remain at $actual", actualRefusal.message)
            assertEquals("Cannot confirm manager closure for $actual", actualRefusal.cause?.message)
            assertEquals(1, opens)
            assertEquals(if (acquisition) 0 else 1, closes)
            assertEquals(1, releases)
            assertEquals("original", Files.readString(actual.resolve("sentinel")))
            assertEquals("retained", Files.readString(stage.resolve("unrelated")))
        }
    }

    @Test
    fun reportsPartialCleanupAndReleasesProofOnce() {
        val deletion = IllegalStateException("Injected directory deletion failure")
        val release = IllegalStateException("Injected proof release failure")
        lateinit var stage: Path
        lateinit var actual: Path
        var releases = 0
        val failure = assertFailsWith<IllegalStateException> {
            withRetentionStage { control ->
                stage = control.path
                withFixture(stage.toString(),
                    delete = { if (it == actual) throw deletion else Files.delete(it) },
                    release = {
                        releases++
                        it.close()
                        throw release
                    }) {
                    actual = it.path
                    Files.createFile(actual.resolve("sentinel"))
                }
            }
        }
        assertRetainedStage(failure, stage, 0, actual)
        assertEquals("Disk fixture may remain at $actual", failure.message)
        assertSame(deletion, failure.cause)
        assertSame(release, deletion.suppressed.single())
        assertEquals(1, releases)
        assertTrue(Files.isDirectory(actual, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.notExists(actual.resolve("sentinel"), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun keepsOriginalProofLiveThroughActualAndStagingDeletion() {
        for (staging in listOf(false, true)) {
            lateinit var held: SecureDirectoryStream<Path>
            lateinit var root: Path
            val deleted = mutableListOf<Path>()
            withFixture(configuredFixtureRoot(), staging = staging,
                afterProofAcquired = { _, proof -> held = proof },
                delete = { entry ->
                    Files.delete(entry)
                    val view = assertNotNull(held.getFileAttributeView(BasicFileAttributeView::class.java))
                    assertTrue(view.readAttributes().isDirectory, "Original proof after deleting $entry")
                    deleted.add(entry)
                }) {
                root = it.path
                if (!staging) Files.createFile(root.resolve("sentinel"))
            }
            assertEquals(if (staging) listOf(root) else listOf(root.resolve("sentinel"), root), deleted)
            assertTrue(Files.notExists(root, LinkOption.NOFOLLOW_LINKS))
        }
    }

    @Test
    fun releasesChildProofOnceWhenFixtureAcquisitionFailsAfterStoringIt() {
        val cause = IllegalStateException("Injected failure after storing child proof")
        lateinit var stage: Path
        lateinit var actual: Path
        lateinit var acquired: SecureDirectoryStream<Path>
        var releases = 0
        var deletions = 0
        var bodies = 0
        val failure = assertFailsWith<IllegalStateException> {
            withRetentionStage { control ->
                stage = control.path
                withFixture(stage.toString(),
                    afterProofAcquired = { path, proof ->
                        actual = path
                        acquired = proof
                        throw cause
                    },
                    delete = {
                        deletions++
                        fail("Unexpected deletion: $it")
                    },
                    release = {
                        releases++
                        it.close()
                        assertSame(acquired, it)
                    }) {
                    bodies++
                    fail("Fixture body ran after failed proof acquisition")
                }
            }
        }
        assertRetainedStage(failure, stage, 0, actual)
        assertEquals("Disk fixture may remain at $actual", failure.message)
        assertSame(cause, failure.cause)
        assertEquals(0, bodies)
        assertEquals(0, deletions)
        assertEquals(1, releases)
        assertTrue(Files.isDirectory(actual, LinkOption.NOFOLLOW_LINKS))
    }

    private fun withRetentionStage(test: (FixtureDirectory) -> Unit) {
        lateinit var stage: Path
        withFixture(configuredFixtureRoot(), staging = true, delete = {
            assertEquals(stage, it, "Staging must not delete retained descendants")
            Files.delete(it)
        }) {
            stage = it.path
            test(it)
        }
    }

    private fun assertRetainedStage(failure: Throwable, stage: Path, priorSuppressions: Int, vararg paths: Path) {
        assertEquals(priorSuppressions + 1, failure.suppressed.size)
        val refusal = failure.suppressed.last()
        assertEquals("Disk fixture may remain at $stage", refusal.message)
        assertIs<DirectoryNotEmptyException>(refusal.cause)
        System.err.println("Retained disk control at $stage: ${refusal.cause}. " +
            "Retained paths: ${paths.joinToString()}. First cause: ${failure.cause ?: failure}")
    }

    private fun withFixture(
        explicitRoot: String?,
        jvmTemp: () -> String = { System.getProperty("java.io.tmpdir") },
        staging: Boolean = false,
        delete: (Path) -> Unit = Files::delete,
        release: (SecureDirectoryStream<Path>) -> Unit = { it.close() },
        afterProofAcquired: (Path, SecureDirectoryStream<Path>) -> Unit = { _, _ -> },
        test: (FixtureDirectory) -> Unit
    ) {
        val parent = fixtureParent(explicitRoot, jvmTemp)
        FixtureDirectory(Files.createTempDirectory(parent, "preparation-"), staging, delete, release).use {
            it.acquire(afterProofAcquired)
            test(it)
        }
    }

    private class FixtureDirectory(
        val path: Path,
        private val staging: Boolean,
        private val delete: (Path) -> Unit,
        private val release: (SecureDirectoryStream<Path>) -> Unit
    ) : Closeable {
        private var proof: SecureDirectoryStream<Path>? = null
        private var identityFailure: IllegalStateException? = null
        private var managerClosed = true

        fun acquire(afterProofAcquired: (Path, SecureDirectoryStream<Path>) -> Unit) = proveIdentity {
            Files.newDirectoryStream(path.parent).use {
                check(it is SecureDirectoryStream<Path>) { "Secure directory streams are unsupported" }
                val held = it.newDirectoryStream(path.fileName, LinkOption.NOFOLLOW_LINKS)
                proof = held
                afterProofAcquired(path, held)
            }
        }

        fun <M, T> manage(open: () -> M, close: (M) -> Unit, block: (M) -> T): T {
            requireManagerClosed()
            proveIdentity()
            managerClosed = false
            val manager = open()
            return Closeable {
                close(manager)
                managerClosed = true
            }.use { block(manager) }
        }

        fun substituteChildForControl(child: FixtureDirectory, rootLink: Boolean): Path {
            check(staging && child.path.parent == path)
            proveIdentity()
            child.requireManagerClosed()
            child.proveIdentity()
            Files.writeString(child.path.resolve("sentinel"), "original", StandardOpenOption.CREATE_NEW)
            val displaced = Files.move(child.path, path.resolve("displaced"))
            if (rootLink) {
                Files.createSymbolicLink(child.path, displaced)
            } else {
                val substitute = Files.createTempDirectory(path, "substitute-")
                Files.writeString(substitute.resolve("sentinel"), "replacement", StandardOpenOption.CREATE_NEW)
                Files.move(substitute, child.path)
            }
            return displaced
        }

        private fun requireManagerClosed() {
            check(managerClosed) { "Cannot confirm manager closure for $path" }
        }

        private fun proveIdentity(acquire: () -> Unit = {}) {
            identityFailure?.let { throw it }
            try {
                acquire()
                checkIdentity()
            } catch (t: Throwable) {
                throw retained(t).also { identityFailure = it }
            }
        }

        // Namespace changes during a fixture operation are outside the ownership contract.
        private fun checkIdentity() {
            val view = checkNotNull(proof?.getFileAttributeView(BasicFileAttributeView::class.java))
            val held = view.readAttributes()
            val current = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val key = held.fileKey()
            check(held.isDirectory && current.isDirectory && key != null && key == current.fileKey()) {
                "Cannot confirm original disk fixture directory identity"
            }
        }

        override fun close() {
            val held = proof
            try {
                Closeable { held?.let(release) }.use {
                    if (identityFailure == null) {
                        requireManagerClosed()
                        checkIdentity()
                        // Staging may hold other fixture children. Remove it only if empty.
                        if (staging) delete(path) else Files.walk(path).use { paths ->
                            paths.sorted(Comparator.reverseOrder()).forEach { delete(it) }
                        }
                    }
                }
            } catch (t: Throwable) {
                throw retained(t)
            } finally {
                proof = null
            }
        }

        private fun retained(cause: Throwable) = IllegalStateException("Disk fixture may remain at $path", cause)
    }

    private fun configuredFixtureRoot(): String? = System.getProperty("dnq.preparation.fixtureRoot")

    private fun fixtureParent(explicitRoot: String?, jvmTemp: () -> String): Path {
        val root = if (explicitRoot == null) {
            Path.of(jvmTemp()).toRealPath()
        } else {
            require(explicitRoot.isNotBlank()) { "Blank disk fixture root" }
            Path.of(explicitRoot).also {
                require(it.isAbsolute && Files.isDirectory(it) && it.toRealPath() == it) {
                    "Disk fixture root must be an existing canonical absolute directory: $it"
                }
            }
        }
        require(Files.isDirectory(root) && !root.startsWith(checkoutRoot())) {
            "Disk fixture root must be a directory outside the checkout: $root"
        }
        return root
    }

    private fun checkoutRoot(): Path = generateSequence(Path.of("").toRealPath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("settings.gradle")) }

    private fun DatabaseSessionEmbedded.seed() {
        withTx { s ->
            val parent = s.schema.createVertexClass("DiskParent")
            parent.setCustom("classId", "17")
            parent.createProperty("value", EngineType.STRING)
            parent.createProperty("extra", EngineType.STRING)
            parent.createProperty("out_historical_link", EngineType.LINKBAG)
            parent.createProperty("in_historical_link", EngineType.LINKBAG)
            s.createEdgeClass("historical_link").createProperty("payload", EngineType.STRING)
            parent.createIndex("retainedIndex", "NOTUNIQUE", "extra")
        }
        withTx { s ->
            s.newVertex("DiskParent").apply {
                setProperty("value", "retained")
                setProperty("extra", "indexed")
            }
        }
        val sequence = metadata.sequenceLibrary.createSequence("HISTORICAL", DBSequence.SEQUENCE_TYPE.ORDERED,
            DBSequence.CreateParams().setStart(41).setIncrement(7))
        assertEquals(48L, sequence.next(this))
    }

    private fun YouTrackDBImpl.snapshot(): Evidence = open("preparation", "admin", "password").use { s ->
        assertNull(s.activeTransactionOrNull)
        s.beginReadOnly()
        try {
            val definitions = buildList {
                for (c in s.schema.classes.sortedBy { it.name }) {
                    add("class:${c.name}:${c.superClassesNames}:${c.isAbstract}:${c.getCustom("classId")}")
                    for (p in c.declaredProperties.sortedBy { it.name }) {
                        add("property:${c.name}:${p.name}:${p.type}:${p.linkedType}:${p.linkedClass?.name}:${p.isMandatory}:${p.isNotNull}:${p.min}:${p.max}")
                    }
                    for (i in (c as SchemaClassInternal).indexesInternal.sortedBy { it.name }) {
                        add("index:${i.name}:${i.type}:${i.definition?.properties}:${i.definition?.types?.toList()}")
                    }
                }
            }
            val index = requireNotNull(s.sharedContext.indexManager.getIndex(s, "retainedIndex"))
            Evidence(definitions, s.metadata.sequenceLibrary.sequenceNames.sorted(),
                s.raw("DiskParent", listOf("value", "extra")),
                s.raw("OSequence", listOf("name", "type", "start", "incr", "value", "lvalue", "otype", "recycle")),
                index.getRids(s, "indexed").use { it.map { rid -> rid.toString() }.sorted().toList() })
        } finally {
            s.activeTransactionOrNull?.rollback()
        }
    }

    private fun DatabaseSessionEmbedded.raw(className: String, fields: List<String>): List<List<String?>> =
        query("select @rid as rid, @version as version, ${fields.joinToString { "`$it`" }} from $className order by @rid").use {
            it.toList().map { row -> (listOf("rid", "version") + fields).map { field ->
                row.getProperty<Any>(field)?.toString()
            } }
        }

    private data class Evidence(
        val definitions: List<String>, val roster: List<String>, val rows: List<List<String?>>,
        val sequences: List<List<String?>>, val indexedRids: List<String>
    ) {
        fun assertSeed() {
            assertTrue("class:DiskParent:[V]:false:17" in definitions)
            assertTrue("class:historical_link:[E]:false:null" in definitions)
            assertTrue("property:historical_link:payload:STRING:null:null:false:false:null:null" in definitions)
            assertTrue("property:DiskParent:value:STRING:null:null:false:false:null:null" in definitions)
            assertTrue("property:DiskParent:extra:STRING:null:null:false:false:null:null" in definitions)
            for (name in listOf("out_historical_link", "in_historical_link")) {
                assertTrue("property:DiskParent:$name:LINKBAG:null:null:false:false:null:null" in definitions)
            }
            assertTrue("index:retainedIndex:NOTUNIQUE:[extra]:[STRING]" in definitions)
            assertFalse(definitions.any { it.startsWith("class:DiskMissing:") || it.startsWith("class:DiskChild:") ||
                it.startsWith("property:DiskParent:expected:") || it.startsWith("property:DiskParent:localEntityId:") ||
                it.startsWith("index:DiskParent_") })
            val row = rows.single()
            val sequence = sequences.single()
            assertEquals(listOf("retained", "indexed"), row.drop(2))
            assertEquals(listOf("HISTORICAL"), roster)
            assertEquals(listOf("HISTORICAL", "ORDERED", "41", "7", "48"), sequence.subList(2, 7))
            assertNotNull(row[0])
            assertNotNull(sequence[0])
            assertTrue(assertNotNull(row[1]).toInt() >= 0)
            assertTrue(assertNotNull(sequence[1]).toInt() >= 0)
            assertEquals(listOf(row[0]), indexedRids)
        }
    }

    abstract class DiskParent(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DiskParent>(storeContainer = PreparationNoStore) {
            override fun initEntityType(): Unit = error("Bootstrap")
        }
        val value by xdRequiredIntProp()
        val expected by xdRequiredStringProp()
        val historical by xdLink0_1(DiskParent)
    }

    class DiskChild(entity: Entity) : DiskParent(entity) {
        companion object : XdNaturalEntityType<DiskChild>(storeContainer = PreparationNoStore)
    }

    class DiskMissing(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<DiskMissing>(storeContainer = PreparationNoStore)
    }
}
