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

import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndType

internal data class ScriptRelationshipEnd(val owner: String, val name: String, val cardinality: AssociationEndCardinality) {
    init {
        require(owner.isNotBlank() && name.isNotBlank()) { "Expected a stored owner and relationship name" }
    }
}

/** Stored names and semantics for one script operation, independent of the application's current model. */
internal data class ScriptRelationship(
    val forward: ScriptRelationshipEnd,
    val target: String,
    val reverse: ScriptRelationshipEnd? = null,
    val aggregation: Boolean = false,
) {
    init {
        require(target.isNotBlank() && (reverse == null || reverse.owner == target)) { "Invalid relationship target [$target]" }
        require(!aggregation || (forward.cardinality == AssociationEndCardinality._1 &&
            reverse?.cardinality == AssociationEndCardinality._0_n)) { "Expected a required parent and optional-many children" }
    }

    fun role(end: ScriptRelationshipEnd) = when {
        reverse == null -> AssociationEndType.DirectedAssociationEnd
        !aggregation -> AssociationEndType.UndirectedAssociationEnd
        end == forward -> AssociationEndType.ChildEnd
        else -> AssociationEndType.ParentEnd
    }
}
