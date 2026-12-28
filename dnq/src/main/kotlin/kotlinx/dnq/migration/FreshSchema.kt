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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.legacyIndexName

/** Install only physical DNQ schema in the startup writer; application indexes and history follow separately. */
internal fun DatabaseSessionEmbedded.createFreshSchema(plan: MigrationSchemaPlan, types: Collection<TypeDeclaration>) {
    // OSequence must exist before the first schema DDL, even if the modeled hierarchy is empty.
    createSequencesIfAbsent(listOf(CLASS_ID_SEQUENCE_NAME) + types.map { localEntityIdSequenceName(it.name) })
    prepareNewEntityClasses(types.toList())
    ScalarSchemaMigration.prepareFresh(this, plan.scalars)

    for (request in plan.setIndexes.values) {
        schema.getClass(request.ownerVertexName).createIndex(request.indexName,
            SchemaClass.INDEX_TYPE.NOTUNIQUE, *request.properties.toTypedArray())
    }

    val pairing = plan.relationships.pairingChanges(this)
    plan.relationships.prepareNewStore(this)
    for (label in plan.relationships.footprint.edgeLabels) {
        schema.getClass(label).createIndex(legacyIndexName(label, setOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true),
            SchemaClass.INDEX_TYPE.UNIQUE, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
    }
    applyPairingChanges(pairing)
}
