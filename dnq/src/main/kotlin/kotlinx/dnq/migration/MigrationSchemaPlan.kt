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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.youtrackdb.DeclaredLinkLabels
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.ExpectedStoredScalarClass
import jetbrains.exodus.query.metadata.ModelDeclarations
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.util.CompleteDeclarationCapture
import kotlinx.dnq.util.DeclarationIndexPlan
import kotlinx.dnq.util.LinkValidator
import kotlinx.dnq.util.NativeLinkIndexes
import kotlinx.dnq.util.RelationshipLabelLayout
import kotlinx.dnq.util.RelationshipPlan
import kotlinx.dnq.util.expectedRelationshipTarget
import kotlinx.dnq.util.expectedScalarOwnership
import kotlinx.dnq.util.planIndexes
import kotlinx.dnq.util.runtimeLabels
import kotlinx.dnq.util.toStoredScalarTarget

/** The captured declarations stay intact. Only the storage projection uses owner-wide flags. */
internal class MigrationSchemaPlan(
    capture: CompleteDeclarationCapture,
    historical: List<IntermediateScalarPlan> = emptyList(),
    autoIndex: Boolean = false,
) {
    private val declarations = capture.planIndexes(autoIndex = autoIndex)
    private val bindings = Bindings(capture, declarations)
    val indexes get() = bindings.indexes
    val relationships get() = bindings.relationships
    val linkLabels get() = bindings.linkLabels
    val scalars: Map<String, ExpectedStoredScalarClass>
    val generated: GeneratedStoragePlan
    val requiredFields: Map<String, Set<String>>
    val setIndexes: Map<String, DeferredIndex>

    internal class Bindings(capture: CompleteDeclarationCapture, declarations: DeclarationIndexPlan) {
        val indexes: NativeLinkIndexes?
        val relationships: RelationshipPlan
        val linkLabels: DeclaredLinkLabels

        init {
            val projection = capture.expectedRelationshipTarget(RelationshipLabelLayout.DNQ_RUNTIME)
            indexes = NativeLinkIndexes.select(capture, declarations, projection)
            relationships = RelationshipPlan.createForMigration(capture, projection, indexes)
            linkLabels = projection.runtimeLabels()
        }
    }

    /** Removed subclasses still share inherited BAGs and indexes until the last writer commits.
     * Extend the physical scope only, never the target declarations or runtime bindings. */
    fun beforeRemoval(obsolete: Map<String, TypeDeclaration>): Bindings {
        if (obsolete.isEmpty()) return bindings
        val capture = relationships.capture
        val stored = capture.copy(declarations = ModelDeclarations(capture.declarations.types + obsolete))
        return Bindings(stored, declarations)
    }

    init {
        if (capture.links.isNotEmpty()) {
            val validator = LinkValidator()
            val oppositeNames = buildMap {
                for (group in relationships.groups) {
                    val reverse = group.reciprocal ?: continue
                    val forward = group.primary.use.end.declaration
                    val backward = reverse.use.end.declaration
                    put(forward.property, backward.databaseName)
                    put(backward.property, forward.databaseName)
                }
            }
            for (type in capture.declarations.types.values) {
                for (end in type.endpoints) validator.oneMore(type.name, end, oppositeNames[end.property])
            }
            validator.validate()
        }
        val ownership = capture.expectedScalarOwnership()
        scalars = ownership.toStoredScalarTarget(declarations.requiredScalarKeys)
        ScalarSchemaMigration.validateTarget(scalars, historical)
        generated = GeneratedStoragePlan(scalars, relationships)
        // Embedded sets use the ordinary per-element backing, not the scalar index planner.
        setIndexes = buildMap {
            for ((owner, cls) in scalars) for ((field, lookup) in cls.lookups) {
                if (lookup.type != PropertyType.EMBEDDEDSET) continue
                val request = DeferredIndex(owner, setOf(field), unique = false)
                check(request.indexName !in indexes?.names.orEmpty() && put(request.indexName, request) == null) {
                    "Conflicting set index name ${request.indexName}"
                }
            }
        }
        requiredFields = buildMap<String, MutableSet<String>> {
            for ((context, cls) in ownership) for ((name, field) in cls.lookups) {
                if (field.requirements.mandatory) getOrPut(context) { linkedSetOf() }.add(name)
            }
        }
    }
}
