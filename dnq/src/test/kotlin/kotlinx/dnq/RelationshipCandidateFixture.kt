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

import YouTrackDBFactory
import com.jetbrains.youtrackdb.api.DatabaseType
import com.jetbrains.youtrackdb.api.DatabaseType.MEMORY
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.YouTrackDBImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import java.io.File
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseParams
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.query.metadata.ModelDeclarations
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import kotlinx.dnq.util.*

internal class RelationshipCandidateStore(path: File, type: DatabaseType = MEMORY) {
    private val params = YTDBDatabaseParams.builder().withDatabasePath(path.path).withDatabaseType(type)
        .withDatabaseName("candidate").withAppUser("admin", "password").build()

    fun <T> open(create: Boolean = true, block: YouTrackDBImpl.() -> T): T =
        (YouTrackDBFactory.createEmbedded(params) as YouTrackDBImpl).use { db ->
            println("Relationship candidate fixture engine archive: ${checkNotNull(db.javaClass.protectionDomain.codeSource?.location)}")
            if (create) db.create("candidate", params.databaseType, params.youTrackDBConfig, "admin", "password", "admin")
            db.block()
        }
}

internal fun <T> YouTrackDBImpl.candidateWrite(commit: Boolean = true, block: DatabaseSessionEmbedded.() -> T): T =
    open("candidate", "admin", "password").use { session ->
        val tx = session.begin()
        try {
            session.block().also { if (commit) tx.commit() else tx.rollback() }
        } finally {
            session.activeTransactionOrNull?.rollback()
        }
    }

internal fun <T> YouTrackDBImpl.candidateRead(block: DatabaseSessionEmbedded.() -> T): T =
    open("candidate", "admin", "password").use { session ->
        session.beginReadOnly()
        try { session.block() } finally { session.activeTransaction.rollback() }
    }

internal fun DatabaseSessionEmbedded.candidateClass(name: String, classId: Int, parent: String = "V") {
    val cls = if (parent == "V") schema.createVertexClass(name) else schema.createClass(name, schema.getClass(parent))
    cls.setCustom(CLASS_ID_CUSTOM_PROPERTY_NAME, classId.toString())
}

internal fun DatabaseSessionEmbedded.candidateVertex(type: String, localId: Long, marker: String? = null): VertexEntityImpl =
    (newVertex(type) as VertexEntityImpl).also {
        it.setProperty(LOCAL_ENTITY_ID_PROPERTY_NAME, localId)
        if (marker != null) it.setProperty("marker", marker)
    }

internal fun DatabaseSessionEmbedded.candidateRow(type: String, marker: String) = candidateRecord(type, marker) as VertexEntityImpl

internal fun DatabaseSessionEmbedded.candidateRecord(type: String, marker: String) =
    query("SELECT FROM `$type` WHERE marker = ?", marker).use { rows ->
        rows.entityStream().iterator().asSequence().single() as EntityImpl
    }

internal fun DatabaseSessionEmbedded.candidateSetup(
    capture: CompleteDeclarationCapture, selections: List<RelationshipSchemaSelection>
) {
    capture.declarations.types.values.forEachIndexed { index, type ->
        candidateClass(type.name, index + 1, type.ancestors.lastOrNull() ?: "V")
    }
    YouTrackDbRelationshipSchemaPreparation(capture, selections).prepareNewStore(this)
}

internal fun candidateCapture(
    types: List<TypeDeclaration>, addresses: Map<IndexFieldAddress, LinkSlotId> = emptyMap()
) = CompleteDeclarationCapture(ModelDeclarations(types.associateBy { it.name }), types.flatMap { type ->
    type.endpoints.map { LinkSlotId(type.name, it.property.kotlinName) to LinkProvenance(NATURAL, emptyList(), type.name) }
}.toMap(), emptyList(), emptyList(), emptyMap(),
    inheritedScalarIndexes = emptyMap(), indexKeys = emptyMap(), indexLinkSlots = addresses)
