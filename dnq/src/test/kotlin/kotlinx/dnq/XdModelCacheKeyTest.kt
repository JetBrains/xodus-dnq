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

import org.junit.Assert.assertEquals
import org.junit.Test

class XdModelCacheKeyTest {
    @Test
    fun packsBothHashes() {
        assertEquals(0x0000_0001_FFFF_FFFFL, toXdCacheKey(1, -1))
        assertEquals(0x0000_0002_FFFF_FFFEL, toXdCacheKey(2, -2))
    }
}
