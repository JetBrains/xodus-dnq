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

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.legacyIndexName

/** Install only physical DNQ schema in the startup writer; application indexes and history follow separately. */
internal fun DatabaseSessionEmbedded.createFreshSchema(
    plan: MigrationSchemaPlan,
    types: Collection<TypeDeclaration>,
    imported: FreshImportSchema? = null,
) {
    prepareNewEntityClasses(types, imported?.identity)
    ScalarSchemaMigration.prepareFresh(this, plan.scalars)
    plan.generated.prepareNewStore(this)

    for (request in plan.setIndexes.values) {
        schema.getClass(request.ownerVertexName).createIndex(request.indexName,
            SchemaClass.INDEX_TYPE.NOTUNIQUE, *request.properties.toTypedArray())
    }

    if (imported == null) plan.relationships.prepareNewStore(this) else imported.prepareRelationships(this)
    for (label in plan.relationships.footprint.edgeLabels) {
        schema.getClass(label).createIndex(legacyIndexName(label, EDGE_FIELDS, unique = true),
            SchemaClass.INDEX_TYPE.UNIQUE, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
    }
    if (imported == null) applyPairingChanges(plan.relationships.freshPairingMetadata())
}

internal fun DiskMigrationTarget.buildFreshIndexes(plan: MigrationSchemaPlan) {
    plan.indexes?.let { indexes -> withSession { indexes.createMissing(it, indexes.names) } }
}

internal fun DatabaseSessionEmbedded.confirmFreshApplicationIndexes(plan: MigrationSchemaPlan) {
    plan.indexes?.inspect(this, allowMissing = false, allowPredecessor = false, ignoredIndexes = plan.setIndexes.keys)
    for (request in plan.setIndexes.values) verifySetIndex(this, request)
}

internal fun verifySetIndex(session: DatabaseSessionEmbedded, request: DeferredIndex) {
    val index = checkNotNull(session.sharedContext.indexManager.getIndex(session, request.indexName))
    val definition = index.definition
    check(definition?.className == request.ownerVertexName && index.type == SchemaClass.INDEX_TYPE.NOTUNIQUE.name &&
        !index.isRebuilding && definition.isAutomatic && definition.properties.singleOrNull() == request.properties.single()
    ) { "Incompatible set index ${request.indexName}" }
}

private val EDGE_FIELDS = listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT)

internal fun verifyEdgeIndex(session: DatabaseSessionEmbedded, edge: String) {
    val indexName = legacyIndexName(edge, EDGE_FIELDS, unique = true)
    val index = session.sharedContext.indexManager.getIndex(session, indexName)
    val definition = index?.definition
    check(index?.type == SchemaClass.INDEX_TYPE.UNIQUE.name && !index.isRebuilding && definition?.className == edge &&
        definition.isAutomatic && definition.properties == EDGE_FIELDS && definition.types.size == EDGE_FIELDS.size &&
        definition.types.all { it == PropertyTypeInternal.LINK }) {
        "XD-1293: missing or incompatible DNQ relationship index $indexName"
    }
}
