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

import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.LinkValidator
import kotlinx.dnq.util.NativeLinkIndexes
import kotlinx.dnq.util.RelationshipLabelLayout
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.expectedRelationshipTarget
import kotlinx.dnq.util.expectedScalarOwnership
import kotlinx.dnq.util.planIndexes
import kotlinx.dnq.util.toStoredScalarTarget

/** The captured declarations stay intact. Only the storage projection uses owner-wide flags. */
internal class MigrationSchemaPlan(
    capture: CompleteDeclarationCapture,
    historical: List<IntermediateScalarPlan> = emptyList(),
) {
    val indexes: NativeLinkIndexes?
    val relationships: RelationshipPlan
    val scalars: Map<String, ExpectedStoredScalarClass>
    val requiredFields: Map<String, Set<String>>

    init {
        val declarations = capture.planIndexes(autoIndex = false)
        val projection = capture.expectedRelationshipTarget(RelationshipLabelLayout.DNQ_RUNTIME)
        indexes = NativeLinkIndexes.select(capture, declarations, projection)
        relationships = RelationshipPlan.createForMigration(capture, projection, indexes)
        if (capture.links.isNotEmpty()) {
            val validator = LinkValidator()
            for (type in capture.declarations.types.values) {
                for (end in type.endpoints) validator.oneMore(type.name, end)
            }
            validator.validate()
        }
        val ownership = capture.expectedScalarOwnership()
        scalars = ownership.toStoredScalarTarget(declarations.requiredScalarKeys)
        ScalarSchemaMigration.validateTarget(scalars, historical)
        requiredFields = buildMap<String, MutableSet<String>> {
            for ((context, cls) in ownership) for ((name, field) in cls.lookups) {
                if (field.requirements.mandatory) getOrPut(context) { linkedSetOf() }.add(name)
            }
        }
    }
}
