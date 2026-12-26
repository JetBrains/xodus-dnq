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

/**
 * Exact stored names for a to-one end. For a current end the model supplies its cardinality
 * and inverse. An omitted end must already have the stock optional directed layout.
 * The descriptor alone never authorizes schema creation.
 */
data class MigrationHistoricalDirectedLink(val owner: String, val name: String, val target: String)
