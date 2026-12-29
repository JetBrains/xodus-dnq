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

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationExecutionOptionsTest {
    @Test fun `application import defaults retain source comparison without implicit preflight or reciprocal audit`() {
        val options = XodusImportOptions()
        assertEquals(100, options.entitiesPerTransaction)
        assertTrue(options.validateDataAfterMigration)
        assertFalse(options.preflight)
        assertFalse(options.skipObsoleteData)
        assertFalse(options.verifyReciprocalLinks)
    }

    @Test fun `invalid batch sizes are rejected`() {
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { XodusImportOptions(entitiesPerTransaction = invalid) }
        }
    }

    @Test fun `owned resources close in reverse order and retain primary and secondary failures`() {
        val resources = MigrationResources()
        val order = mutableListOf<String>()
        val firstClose = IllegalStateException("first close")
        val secondClose = IllegalStateException("second close")
        resources.own("first") { order += it; throw firstClose }
        resources.own("second") { order += it; throw secondClose }
        resources.own("third") { order += it }
        val primary = IllegalArgumentException("copy failed")

        assertTrue(resources.release(primary) === primary)
        assertEquals(listOf("third", "second", "first"), order)
        assertEquals(listOf(secondClose, firstClose), primary.suppressed.toList())
        assertTrue(resources.release(null) == null)
    }

    @Test fun `first close failure remains primary when no operation failed`() {
        val resources = MigrationResources()
        val firstClose = IllegalStateException("first close")
        val secondClose = IllegalStateException("second close")
        resources.own("first") { throw secondClose }
        resources.own("second") { throw firstClose }

        assertTrue(resources.release(null) === firstClose)
        assertEquals(listOf(secondClose), firstClose.suppressed.toList())
    }
}
