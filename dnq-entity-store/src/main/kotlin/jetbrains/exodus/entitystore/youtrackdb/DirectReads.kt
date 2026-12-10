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

import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector

internal object DirectReads {
    const val PROPERTY = "dnq.query.directReads.enabled"

    // Read the property when the operation runs.
    val enabled: Boolean
        get() = !System.getProperty(PROPERTY).equals("false", ignoreCase = true)

    fun canReadDirectly() = enabled && !FullScanDetection.enabled && !GremlinQueryCollector.enabled
}
