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
import jetbrains.exodus.entitystore.youtrackdb.NativeIndexKey
import jetbrains.exodus.entitystore.youtrackdb.NativeLinkIndexLookup
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddyImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import jetbrains.exodus.query.metadata.EntityMetaData
import jetbrains.exodus.query.metadata.YTDBModelMetaData
import jetbrains.exodus.query.metadata.deferredNativeLinkIndex
import jetbrains.exodus.query.metadata.toYouTrackDbProperty
import kotlinx.dnq.store.XdQueryEngine

fun createTransientEntityStore(
    databaseProvider: YTDBDatabaseProvider,
    databaseName:String
): TransientEntityStoreImpl {
    val schemaBuddy = YTDBSchemaBuddyImpl(databaseProvider, false)
    return TransientEntityStoreImpl().apply {
        val store = this
        val oStore = YTDBPersistentEntityStore(
            databaseProvider,
            databaseName,
            schemaBuddy = schemaBuddy
        )
        this.persistentStore = oStore
        this.modelMetaData = YTDBModelMetaData(databaseProvider, schemaBuddy).apply {
            nativeIndexesChanged = { entities ->
                oStore.replaceNativeLinkIndexLookups(entities.nativeLookups())
            }
        }
        this.queryEngine = XdQueryEngine(store).apply {
            this.sortEngine = TransientSortEngineImpl(store, this)
        }
    }
}

/** Only publish complete indexes: dynamic association installation can visit the ends separately. */
private fun Collection<EntityMetaData>.nativeLookups(): List<NativeLinkIndexLookup> = buildList {
    for (entity in this@nativeLookups) {
        nextIndex@ for (index in entity.ownIndexes) {
            if (index.fields.all { it.isProperty }) continue
            val physical = index.deferredNativeLinkIndex(entity.type)
            val properties = physical.properties.iterator()
            val keys = ArrayList<NativeIndexKey>(index.fields.size)
            for (field in index.fields) {
                val name = field.name
                val property = properties.next()
                if (field.isProperty) {
                    val type = entity.getPropertyMetaData(name)?.toYouTrackDbProperty()?.type ?: continue@nextIndex
                    keys.add(NativeIndexKey.Scalar(name, type, type == PropertyType.STRING))
                } else {
                    val end = entity.getAssociationEndMetaData(name) ?: continue@nextIndex
                    keys.add(NativeIndexKey.Link(name, property, edgeClassName(name), end.oppositeEntityMetaData.type))
                }
            }
            add(NativeLinkIndexLookup(physical.indexName, entity.type, keys, physical.unique))
        }
    }
}
