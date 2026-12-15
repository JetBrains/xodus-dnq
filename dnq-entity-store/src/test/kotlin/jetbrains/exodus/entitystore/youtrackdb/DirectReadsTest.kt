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
package jetbrains.exodus.entitystore.youtrackdb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectReadsTest {
    @Test
    fun `direct reads default to on and each read observes the current override`() {
        val key = "dnq.query.directReads.enabled"
        val previous = System.getProperty(key)
        try {
            System.clearProperty(key)
            assertTrue(DirectReads.enabled)

            System.setProperty(key, "false")
            assertFalse(DirectReads.enabled)
            System.setProperty(key, "true")
            assertTrue(DirectReads.enabled)

            System.setProperty(key, "FaLsE")
            assertFalse(DirectReads.enabled)
            System.setProperty(key, "")
            assertTrue(DirectReads.enabled)
        } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
    }
}
