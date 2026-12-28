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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import kotlinx.dnq.util.RelationshipBindingFailure.CONFLICT
import kotlinx.dnq.util.RelationshipBindingFailure.UNVERIFIABLE
import kotlinx.dnq.util.RelationshipOperationCheck.Rejected

internal fun YouTrackDbRelationshipOperationBinding.bindByName(
    session: DatabaseSessionEmbedded,
    name: String,
    source: String,
    capture: CompleteDeclarationCapture,
    target: String? = null,
): RelationshipOperationCheck {
    val types = capture.declarations.types
    val type = types[source]?.takeIf { it.registrationCategory == NATURAL }
        ?: return Rejected(UNVERIFIABLE, null, source, "No captured source class [$source]")
    var selected: RelationshipSchemaSelection? = null
    for (host in type.ancestors + source) {
        val declaration = types[host]
            ?: return Rejected(UNVERIFIABLE, null, source, "Missing captured ancestor [$host]")
        for (end in declaration.endpoints) if (end.databaseName == name) {
            val slot = LinkSlotId(host, end.property.kotlinName)
            if (selected != null) {
                return Rejected(CONFLICT, slot, source, "Ambiguous name [$source.$name]: ${selected.slot} and $slot")
            }
            selected = RelationshipSchemaSelection(end.property, slot)
        }
    }
    return bind(session, selected ?: return Rejected(UNVERIFIABLE, null, source, "No captured link [$source.$name]"),
        source, target)
}
