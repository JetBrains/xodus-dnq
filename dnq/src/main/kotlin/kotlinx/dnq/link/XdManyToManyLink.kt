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
package kotlinx.dnq.link

import com.jetbrains.teamsys.dnq.database.TransientEntityImpl
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransaction
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndType
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdEntityType
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.XdQuery
import kotlinx.dnq.query.isNotEmpty
import kotlinx.dnq.util.isReadOnly
import kotlinx.dnq.util.reattach
import kotlinx.dnq.util.threadSessionOrThrow
import kotlinx.dnq.util.xdEntityTypeName
import kotlin.reflect.KProperty
import kotlin.reflect.KProperty1

open class XdManyToManyLink<R : XdEntity, T : XdEntity>(
    oppositeEntityType: XdEntityType<T>,
    override val oppositeField: KProperty1<T, XdQuery<R>>,
    dbPropertyName: String?,
    dbOppositePropertyName: String?,
    onDeletePolicy: OnDeletePolicy,
    onTargetDeletePolicy: OnDeletePolicy,
    required: Boolean
) : VectorLink<R, T>, XdLink<R, T>(
        oppositeEntityType,
        dbPropertyName,
        dbOppositePropertyName,
        if (required) AssociationEndCardinality._1_n else AssociationEndCardinality._0_n,
        AssociationEndType.UndirectedAssociationEnd,
        onDeletePolicy,
        onTargetDeletePolicy
) {

    override fun getValue(thisRef: R, property: KProperty<*>): XdMutableQuery<T> {
        return object : XdMutableQuery<T>(oppositeEntityType) {
            override val entityIterable: Iterable<Entity>
                get() =
                    try {
                        val queryEngine = oppositeEntityType.entityStore.queryEngine
                        val oppositeType = oppositeEntityType.entityType
                        if (thisRef.isReadOnly) {
                            thisRef.reattach().getLinks(property.dbName)
                        } else if (queryEngine.modelMetaData?.getEntityMetaData(oppositeType)?.hasSubTypes() == true) {
                            val source = thisRef.reattach()
                            (source as? TransientEntityImpl)?.getLinksAsQuery(property.dbName)
                                ?: source.getLinks(property.dbName)
                        } else {
                            val session = thisRef.threadSessionOrThrow
                            thisRef.reattach(session)
                            session.createPersistentEntityIterableWrapper(
                                YTDBEntityIterable.query(
                                    (session.transactionInternal as YTDBStoreTransaction).getStore(),
                                    GremlinQuery.ByIds(
                                        listOf((thisRef.entityId as YTDBEntityId).asOId()),
                                        thisRef.xdEntityTypeName
                                    )
                                        .then(GremlinBlock.InLink(oppositeField.oppositeDbName))
                                        .then(GremlinBlock.HasLabel(oppositeType))
                                        // Xodus link order (see GremlinBlock.LocalIdAsc): keeps this
                                        // path consistent with the getLinks fallback above.
                                        .then(GremlinBlock.LocalIdAsc)
                                )
                            )
                        }
                    } catch (_: UnsupportedOperationException) {
                        // to support weird FakeTransientEntity
                        thisRef.reattach().getLinks(property.dbName)
                    }

            override fun add(entity: T) {
                val session = thisRef.threadSessionOrThrow
                thisRef.reattach(session).createManyToMany(property.dbName, oppositeField.oppositeDbName, entity.reattach(session))
            }

            override fun remove(entity: T) {
                val session = thisRef.threadSessionOrThrow
                thisRef.reattach(session).deleteLink(property.dbName, entity.reattach(session))
                entity.reattach(session).deleteLink(oppositeField.oppositeDbName, thisRef.reattach(session))
            }

            override fun clear() {
                thisRef.reattach().clearManyToMany(property.dbName, oppositeField.oppositeDbName)
            }

        }
    }

    override fun isDefined(thisRef: R, property: KProperty<*>): Boolean {
        return getValue(thisRef, property).isNotEmpty
    }
}
