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
package kotlinx.dnq.util

/** Optional per-attempt catalog and writer counts for scaling tests. No shared instrumentation state. */
internal class RelationshipWork {
    var catalogClasses = 0
    var catalogIndexes = 0
    var operations = 0L // Native edge additions and removals.
    var bagPairs = 0L
    var peerVisits = 0L
}
