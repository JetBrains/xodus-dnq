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

    @Test fun `batch and independent comparison toggles have explicit values`() {
        val options = XodusImportOptions(entitiesPerTransaction = 1,
            validateDataAfterMigration = false, verifyReciprocalLinks = true)
        assertEquals(1, options.entitiesPerTransaction)
        assertFalse(options.validateDataAfterMigration)
        assertTrue(options.verifyReciprocalLinks)
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { XodusImportOptions(entitiesPerTransaction = invalid) }
        }
    }
}
