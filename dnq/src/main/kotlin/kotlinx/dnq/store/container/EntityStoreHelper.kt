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
package kotlinx.dnq.store.container

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import com.jetbrains.teamsys.dnq.database.TransientSortEngineImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.entitystore.youtrackdb.DeclaredLinkLabels
import jetbrains.exodus.entitystore.youtrackdb.NativeIndexKey
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexAttribution
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexLookup
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexRegistration
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddyImpl
import jetbrains.exodus.query.metadata.EntityMetaData
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.nativeIndexPropertyName
import jetbrains.exodus.query.metadata.toYouTrackDbProperty
import kotlinx.dnq.store.XdQueryEngine
import kotlinx.dnq.util.CompleteDeclarationCapture

/** Carries the snapshot across the public init / initMetaData boundary, not for the store lifetime. */
internal class PreparedEntityStore(capture: CompleteDeclarationCapture) : TransientEntityStoreImpl() {
    private var declarations: CompleteDeclarationCapture? = capture

    fun takeDeclarations(): CompleteDeclarationCapture =
        checkNotNull(declarations) { "DNQ metadata already initialized" }.also { declarations = null }
}

fun createTransientEntityStore(
    databaseProvider: YTDBDatabaseProvider,
    databaseName: String,
): TransientEntityStoreImpl = TransientEntityStoreImpl().attachStore(databaseProvider, databaseName)

internal fun TransientEntityStoreImpl.attachStore(
    databaseProvider: YTDBDatabaseProvider,
    databaseName: String,
    labels: DeclaredLinkLabels = DeclaredLinkLabels.EMPTY,
): TransientEntityStoreImpl {
    val schemaBuddy = YTDBSchemaBuddyImpl(databaseProvider, false)
    return apply {
        val store = this
        val oStore = YTDBPersistentEntityStore(
            databaseProvider,
            databaseName,
            schemaBuddy = schemaBuddy,
            linkLabels = labels,
        )
        this.persistentStore = oStore
        this.modelMetaData = YTDBModelMetaData(databaseProvider, schemaBuddy, labels).apply {
            nativeIndexesChanged = { entities ->
                oStore.replaceNativeLinkIndexRegistrations(entities.nativeLinkIndexRegistrations(labels))
            }
        }
        this.queryEngine = XdQueryEngine(store).apply {
            this.sortEngine = TransientSortEngineImpl(store, this)
        }
    }
}

/** Only publish complete indexes: dynamic association installation can visit the ends separately. */
private fun Collection<EntityMetaData>.nativeLinkIndexRegistrations(
    labels: DeclaredLinkLabels,
): List<NativeLinkIndexRegistration> = buildList {
    for (entity in this@nativeLinkIndexRegistrations) {
        for (index in entity.ownIndexes) {
            val fields = index.fields
            if (fields.all { it.isProperty } || fields.any { field ->
                    if (field.isProperty) entity.getPropertyMetaData(field.name) == null
                    else entity.getAssociationEndMetaData(field.name) == null
                }
            ) continue
            val unique = index.isUnique
            val properties = fields.map { if (it.isProperty) it.name else it.nativeIndexPropertyName(labels.label(entity.type, it.name)) }
            val name = legacyIndexName(entity.type, properties, unique)
            val attribution = NativeLinkIndexAttribution(name, entity.type, fields.first().name)
            add(NativeLinkIndexRegistration(attribution) describe@{
                val keys = fields.mapIndexed { i, field ->
                    val logical = field.name
                    if (field.isProperty) {
                        val type = entity.getPropertyMetaData(logical)?.toYouTrackDbProperty()?.type ?: return@describe null
                        NativeIndexKey.Scalar(logical, type, type == PropertyType.STRING)
                    } else {
                        val end = entity.getAssociationEndMetaData(logical) ?: return@describe null
                        NativeIndexKey.Link(logical, properties[i], labels.label(entity.type, logical), end.oppositeEntityMetaData.type)
                    }
                }
                NativeLinkIndexLookup(name, attribution.sourceClass, keys, unique)
            })
        }
    }
}
