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

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TypedImportLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `source absence never creates a target or succeeds in strict mode`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { fixture ->
                fixture.closeSource()
                val absent = XodusSource(fixture.sourceDirectory.resolve("missing"), fixture.storeName)
                assertNull(importXodusIfPresent(absent, fixture.target, TypedMigrationMappings()))
                val failure = assertFailsWith<IllegalStateException> {
                    importXodus(absent, fixture.target, TypedMigrationMappings())
                }
                assertFalse(Files.exists(fixture.targetPath))
                assertFalse(failure.toString().contains(absent.directory.toString()))
                fixture.assertSourceRemains()
            }
        }

    @Test fun `wrong named store refuses before target creation without path diagnostics`() =
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { fixture ->
                fixture.write { it.newEntity("Item").setProperty("title", "secret-value") }
                fixture.closeSource()
                val wrong = fixture.source.copy(storeName = "missing-store")
                val failure = assertFailsWith<IllegalStateException> {
                    importXodus(wrong, fixture.target, TypedMigrationMappings())
                }
                assertFalse(Files.exists(fixture.targetPath))
                assertFalse(failure.toString().contains(fixture.sourceDirectory.toString()))
                assertFalse(failure.toString().contains("secret-value"))
                fixture.assertSourceRemains()
            }
        }

    @Test fun `owned releases run once in reverse order and keep independent failures`() {
        val order = mutableListOf<String>()
        val resources = MigrationResources(typed = true)
        resources.own("environment", "environment close") { order += it; throw IllegalStateException("private-environment") }
        resources.own("store", "store close") { order += it; throw IllegalStateException("private-store") }
        val primary = IllegalArgumentException("private-primary")
        val failure = resources.release(primary)
        assertTrue(failure === primary)
        assertEquals(listOf("store", "environment"), order)
        assertEquals(2, failure!!.suppressed.size)
        val safe = safeTypedImportFailure(failure)
        assertEquals(2, safe.suppressed.size)
        assertFalse(diagnosticTree(safe).contains("private-"))
        assertTrue(safe.suppressed[0].message!!.contains("store close"))
        assertTrue(safe.suppressed[1].message!!.contains("environment close"))
        assertNull(resources.release(null))
    }

    @Test fun `suppression-disabled primary still exposes each release failure`() {
        val primary = object : RuntimeException("private-primary", null, false, false) {}
        val resources = MigrationResources(typed = true)
        resources.own("environment", "environment close") { throw IllegalStateException("private-environment") }
        resources.own("store", "store close") { throw IllegalStateException("private-store") }
        val failure = resources.release(primary)!!
        assertTrue(failure is MigrationReleaseChain)
        assertTrue(failure.cause === primary)
        assertEquals(2, failure.suppressed.size)
        val safe = safeTypedImportFailure(failure)
        assertEquals(2, safe.suppressed.size)
        assertFalse(diagnosticTree(safe).contains("private-"))
    }

    @Test fun `observed cancellation survives a later close that clears the thread flag`() {
        val resources = MigrationResources(typed = true)
        resources.own("environment", "environment close") { Thread.interrupted() }
        resources.own("store", "store close") { Thread.currentThread().interrupt() }
        try {
            assertNull(resources.release(null))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun `deep suppressed failures and hostile cause inspection remain bounded and safe`() {
        val many = IllegalStateException("private-root")
        repeat(128) { many.addSuppressed(IllegalArgumentException("private-$it")) }
        val safe = safeTypedImportFailure(many)
        assertTrue(safe.suppressed.size <= 33)
        assertTrue(diagnosticTree(safe).contains("diagnostic limit reached"))
        assertFalse(diagnosticTree(safe).contains("private-"))

        val hostile = object : IllegalStateException("private-root") {
            override val cause: Throwable?
                get() = throw InterruptedException("private-inspection")
        }
        try {
            val inspected = safeTypedImportFailure(hostile)
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(diagnosticTree(inspected).contains("Cannot inspect Xodus import failure cause"))
            assertFalse(diagnosticTree(inspected).contains("private-"))
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun `failed transaction abort is attempted once without replacing the read failure`() {
        var aborts = 0
        val primary = IllegalStateException("read failed")
        val thrown = assertFailsWith<IllegalStateException> {
            withMigrationRelease({
                aborts++
                throw IllegalArgumentException("abort failed")
            }) {
                throw primary
            }
        }
        assertTrue(thrown === primary)
        assertEquals(1, aborts)
        assertEquals(1, thrown.suppressed.size)
        assertEquals("abort failed", thrown.suppressed.single().message)
    }

    @Test fun `interruption remains sticky across failed release and prevents import success`() {
        val resources = MigrationResources(typed = true)
        resources.own("source", "source close") { throw InterruptedException("private-release") }
        try {
            val failure = resources.release(IllegalArgumentException("private-primary"))!!
            assertTrue(Thread.currentThread().isInterrupted)
            val safe = safeTypedImportFailure(failure)
            assertTrue(Thread.currentThread().isInterrupted)
            assertFalse(diagnosticTree(safe).contains("private-"))
        } finally {
            Thread.interrupted()
        }
        withImportModel(ImportedItem) {
            ApplicationImportFixture(temporary).use { fixture ->
                fixture.closeSource()
                try {
                    Thread.currentThread().interrupt()
                    assertFailsWith<IllegalStateException> {
                        importXodus(fixture.source, fixture.target, TypedMigrationMappings())
                    }
                    assertTrue(Thread.currentThread().isInterrupted)
                    assertFalse(Files.exists(fixture.targetPath))
                } finally {
                    Thread.interrupted()
                }
            }
        }
    }

    private fun diagnosticTree(root: Throwable): String = buildString {
        fun appendFailure(error: Throwable) {
            append(error.toString())
            error.cause?.let(::appendFailure)
            error.suppressed.forEach(::appendFailure)
        }
        appendFailure(root)
    }
}
