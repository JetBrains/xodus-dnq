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
package com.jetbrains.teamsys.dnq.database

import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.ByteIterable
import jetbrains.exodus.database.*
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.EntityId
import jetbrains.exodus.entitystore.EntityIterable
import jetbrains.exodus.entitystore.EntityStore
import jetbrains.exodus.entitystore.EntityRemovedInDatabaseException
import jetbrains.exodus.entitystore.iterate.EntityIteratorWithPropId
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntity
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntityId
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.raw
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBVertexEntityIterable
import java.io.File
import java.io.InputStream

/**
 * @author Vadim.Gurov
 */
open class TransientEntityImpl : TransientEntity {
    private val store: TransientEntityStore

    private var id: YTDBEntityId? = null
    private var currentEntity: YTDBEntity? = null

    private val entityType: String by lazy(LazyThreadSafetyMode.NONE) { entity.type }

    override var entity: YTDBEntity
        get() {

            if (currentEntity == null) {
                val id = id ?: throwWrappedPersistentEntityUndefined()
                currentEntity = store.persistentStore.getEntity(id) as YTDBVertexEntity
            }

            return currentEntity!!
        }
        set(persistentEntity) {
            id = persistentEntity.id
            currentEntity = persistentEntity
        }

    override fun resetIfNew() {
        if (isNew) {
            entity.resetToNew()
        }
    }

    override fun generateIdIfNew() {
        if (isNew) {
            entity.generateId(id?.localId)
            id = entity.id
        }
    }

    private val threadSessionOrThrow: TransientSessionImpl
        get() = store.threadSessionOrThrow as TransientSessionImpl

    override val isNew: Boolean
        get() = threadSessionOrThrow.transientChangesTracker.isNew(this)

    override val isSaved: Boolean
        get() = threadSessionOrThrow.transientChangesTracker.isSaved(this)

    override val isRemoved: Boolean
        get() = id?.let(threadSessionOrThrow.transientChangesTracker::isRemoved) ?: false

    override val isReadonly: Boolean
        get() = false

    override val isWrapper: Boolean
        get() = false

    /**
     * Called by BasePersistentClassImpl by default
     *
     * @return debug presentation
     */
    override val debugPresentation: String
        get() = entity.id.toString()

    override val incomingLinks: List<Pair<String, EntityIterable>>
        get() {
            val session = threadSessionOrThrow
            return session.store.modelMetaData?.let { modelMetaData ->
                modelMetaData.getEntityMetaData(type)
                    ?.getIncomingAssociations(modelMetaData)
                    ?.asSequence()
                    ?.flatMap { (entityType, linkNames) ->
                        linkNames.asSequence().map { linkName ->
                            linkName to session.findLinks(entityType, this, linkName)
                        }
                    }
            }?.toList().orEmpty()
        }

    /**
     * A one-way, current-transaction absence proof for deletion policy and validation reads.
     * Every incoming edge property, including unrelated labels and hidden properties, must
     * contain an empty raw LinkBag. A nonempty bag or unknown representation keeps the original
     * typed/untyped query path. Never traverse vertices here: traversal can skip missing RIDs.
     */
    internal fun hasNoIncomingLinksForDeletion(): Boolean {
        if (javaClass != TransientEntityImpl::class.java || idOrNull == null) return false
        val persistent = entity
        if (persistent.javaClass != YTDBVertexEntity::class.java) return false
        persistent as YTDBVertexEntity
        persistent.requireActiveTx()
        try {
            // raw() rebinds the vertex to the active session after replay. Unfiltered names
            // include aliases/subclasses and links hidden by propertyAccess. No RID is loaded.
            val raw = persistent.vertex.raw() as EntityImpl
            return raw.getPropertyNamesInternal(false, false)
                .asSequence()
                .filter { it.startsWith("in_") }
                .all { name ->
                    val bag = raw.getPropertyInternal<Any>(name, false)
                    bag is LinkBag && bag.isEmpty
                }
        } catch (missing: RecordNotFoundException) {
            // Match the ordinary vertex adapter's safeVertex error contract.
            throw EntityRemovedInDatabaseException(persistent.type, persistent.id, missing)
        }
    }

    override val parent: Entity?
        get() = threadSessionOrThrow.getParent(this)

    private val persistentStore: EntityStore
        get() = store.persistentStore

    internal constructor(type: String, store: TransientEntityStore) {
        this.store = store
        threadSessionOrThrow.createEntity(this, type)
    }

    internal constructor(creator: EntityCreator, store: TransientEntityStore) {
        this.store = store
        threadSessionOrThrow.createEntity(this, creator)
    }

    internal constructor(persistentEntity: YTDBEntity, store: TransientEntityStore) {
        this.store = store
        this.entity = persistentEntity
    }

    override fun getStore() = store

    override fun getType() = entityType

    override fun getId(): EntityId {
        return id ?: throwWrappedPersistentEntityUndefined()
    }

    /**
     * The logical id, or `null` when no persistent entity is bound yet — unlike [getId], never throws.
     */
    internal val idOrNull: EntityId?
        get() = id

    override fun toIdString() = id.toString()

    override fun getPropertyNames(): List<String> = entity.propertyNames

    override fun getBlobNames(): List<String> = entity.blobNames

    override fun getLinkNames(): List<String> = entity.linkNames

    override fun compareTo(other: Entity): Int {
        return entity.compareTo(other)
    }

    override fun toString() = debugPresentation

    override fun equals(other: Any?) = when {
        other === this -> true
        other !is TransientEntity -> false
        else -> id == other.id && store === other.store
    }

    override fun hashCode(): Int {
        return id.hashCode() + persistentStore.hashCode()
    }

    override fun getProperty(propertyName: String): Comparable<*>? {
        return entity.getProperty(propertyName)
    }

    override fun getRawProperty(propertyName: String): ByteIterable? {
        return entity.getRawProperty(propertyName)
    }

    override fun getPropertyOldValue(propertyName: String): Comparable<*>? {
        return threadSessionOrThrow.transientChangesTracker.getPropertyOldValue(this, propertyName)
    }

    override fun setProperty(propertyName: String, value: Comparable<*>): Boolean {
        return threadSessionOrThrow.entitiesUpdater.setProperty(this, propertyName, value)
    }

    override fun deleteProperty(propertyName: String): Boolean {
        return threadSessionOrThrow.entitiesUpdater.deleteProperty(this, propertyName)
    }

    override fun getBlob(blobName: String): InputStream? {
        return entity.getBlob(blobName)
    }

    override fun getBlobSize(blobName: String): Long {
        return entity.getBlobSize(blobName)
    }

    override fun setBlob(blobName: String, blob: InputStream) {
        threadSessionOrThrow.entitiesUpdater.setBlob(this, blobName, blob)
    }

    override fun setBlob(blobName: String, file: File) {
        threadSessionOrThrow.entitiesUpdater.setBlob(this, blobName, file)
    }

    override fun setBlobString(blobName: String, blobString: String): Boolean {
        return threadSessionOrThrow.entitiesUpdater.setBlobString(this, blobName, blobString)
    }

    override fun deleteBlob(blobName: String): Boolean {
        return threadSessionOrThrow.entitiesUpdater.deleteBlob(this, blobName)
    }

    override fun deleteStringBlob(blobName: String): Boolean {
        return threadSessionOrThrow.entitiesUpdater.setBlobString(this, blobName, null)
    }

    override fun getBlobString(blobName: String): String? {
        return entity.getBlobString(blobName)
    }

    override fun setLink(linkName: String, target: Entity?): Boolean {
        if (target == null) return false
        return threadSessionOrThrow.entitiesUpdater.setLink(
            this,
            linkName,
            target as TransientEntity
        )
    }

    override fun setLink(linkName: String, targetId: EntityId): Boolean {
        return threadSessionOrThrow.run {
            entitiesUpdater.setLink(
                this@TransientEntityImpl,
                linkName,
                getEntity(targetId) as TransientEntity
            )
        }
    }

    private fun assertIsMultipleLink(entity: Entity, linkName: String) {
        val associationEndMetaData = store.modelMetaData
            ?.getEntityMetaData(entity.type)
            ?.getAssociationEndMetaData(linkName)
        if (associationEndMetaData != null && !associationEndMetaData.cardinality.isMultiple) {
            throw IllegalArgumentException("Can not call this operation for non-multiple association [$linkName] of [$entity]")
        }
    }

    override fun addLink(linkName: String, target: Entity): Boolean {
        assertIsMultipleLink(this, linkName)
        return threadSessionOrThrow.entitiesUpdater.addLink(
            this,
            linkName,
            target as TransientEntity
        )
    }

    override fun addLink(linkName: String, targetId: EntityId): Boolean {
        assertIsMultipleLink(this, linkName)
        return threadSessionOrThrow.run {
            entitiesUpdater.addLink(
                this@TransientEntityImpl,
                linkName,
                getEntity(targetId) as TransientEntity
            )
        }
    }

    override fun deleteLink(linkName: String, target: Entity): Boolean {
        return threadSessionOrThrow.entitiesUpdater.deleteLink(
            this,
            linkName,
            target as TransientEntity
        )
    }

    override fun deleteLink(linkName: String, targetId: EntityId): Boolean {
        return threadSessionOrThrow.run {
            entitiesUpdater.deleteLink(
                this@TransientEntityImpl,
                linkName,
                getEntity(targetId) as TransientEntity
            )
        }
    }

    override fun deleteLinks(linkName: String) {
        threadSessionOrThrow.entitiesUpdater.deleteLinks(this, linkName)
    }

    override fun getLinks(linkName: String): EntityIterable {
        return PersistentEntityIterableWrapper(store, entity.getLinks(linkName))
    }

    /**
     * Cross-module bridge for the live polymorphic many-to-many delegate, not supported consumer API.
     * The delegate must reattach this writable source to the active transient session first and pass
     * the stored DNQ link name. Use the result in that session while the source RID remains valid.
     * The query reads live data from the store's active transaction, not a snapshot.
     * Specialized wrappers and tracker-removed sources use virtual [getLinks].
     */
    fun getLinksAsQuery(linkName: String): EntityIterable {
        if (javaClass != TransientEntityImpl::class.java) return getLinks(linkName)
        val source = entity
        if (source.javaClass != YTDBVertexEntity::class.java || isRemoved) return getLinks(linkName)
        source as YTDBVertexEntity

        val tx = source.requireActiveTx()
        val sourceId = source.id
        // A physical deletion can leave the source in the transient session's attachment cache.
        if (!tx.entityExists(sourceId)) throw EntityRemovedInDatabaseException(source.type, sourceId)
        return PersistentEntityIterableWrapper(store, YTDBVertexEntityIterable.outgoingQuery(tx, sourceId, linkName))
    }

    /**
     * Deletion-only read of the already materialized outgoing adjacency. A mixed concrete type
     * set must use the original wrapper: its query sorts by local id, while the raw read
     * sorts by (type id, local id). Reuse this same raw read for the query-backed fallback.
     *
     * Iterate through the same transient iterator used by the regular wrapper. It filters
     * tracker-removed targets and calls session.newEntity, which also recovers canonical wrappers
     * for newly created targets across replay. Never cache this across deletion phases.
     */
    internal fun outgoingLinksForDeletion(linkName: String): List<Entity>? {
        val links = entity.getLinks(linkName) as? YTDBVertexEntityIterable ?: return null
        var typeId: Int? = null
        val ids = links.iterator()
        while (ids.hasNext()) {
            val nextTypeId = ids.nextId()?.typeId ?: return null
            if (typeId != null && typeId != nextTypeId) {
                return PersistentEntityIterableWrapper(store, links).toList()
            }
            typeId = nextTypeId
        }
        val targets = ArrayList<Entity>()
        val iterator = PersistentEntityIteratorWrapper(links.iterator(), threadSessionOrThrow)
        while (iterator.hasNext()) targets.add(iterator.next())
        return targets
    }

    /**
     * Deletion-only bulk form of calling [deleteLink] for each of [targets] in order. Falls back
     * to exactly that loop when the current adjacency is not precisely the selected set.
     */
    internal fun deleteSelectedLinksForDeletion(linkName: String, targets: List<TransientEntity>) {
        threadSessionOrThrow.entitiesUpdater.deleteSelectedLinks(this, linkName, targets)
    }

    override fun getLink(linkName: String): Entity? = getLink(linkName, null)

    open fun getLink(linkName: String, session: TransientStoreSession? = null): Entity? {
        val link = this.entity.getLink(linkName) ?: return null
        val s = session ?: store.threadSessionOrThrow
        return s.newEntity(link).takeUnless { s.transientChangesTracker.isRemoved(it.id) }
    }

    override fun getLinks(linkNames: Collection<String>): EntityIterable {
        return object : PersistentEntityIterableWrapper(store, entity.getLinks(linkNames)) {
            override fun iterator() = PersistentEntityIteratorWithPropIdWrapper(
                wrappedIterable.iterator() as EntityIteratorWithPropId,
                store.threadSessionOrThrow
            )
        }
    }

    override fun getLinksSize(linkName: String): Long {
        // TODO: slow method
        return entity.getLinks(linkName).size()
    }

    override fun delete(): Boolean {
        threadSessionOrThrow.entitiesUpdater.deleteEntity(this)
        return true
    }

    override fun hasChanges(): Boolean {
        if (isNew) return true
        return threadSessionOrThrow.transientChangesTracker.hasChanges(this)
    }

    override fun hasChanges(property: String): Boolean {
        return threadSessionOrThrow.transientChangesTracker.run {
            hasPropertyChanges(this@TransientEntityImpl, property) ||
                    hasLinkChanges(this@TransientEntityImpl, property)
        }
    }

    override fun hasChangesExcepting(properties: Array<String>): Boolean {
        val session = threadSessionOrThrow
        val changedLinks = session.transientChangesTracker.getChangedLinksDetailed(this).orEmpty()
        val changedProperties = session.transientChangesTracker.getChangedProperties(this).orEmpty()

        return if (changedLinks.isEmpty() && changedProperties.isEmpty()) {
            false
        } else {
            // all properties have to be changed
            val exceptedChanges = properties.count { it in changedLinks || it in changedProperties }
            val totalChanges = changedLinks.size + changedProperties.size
            totalChanges > exceptedChanges
        }
    }

    private fun getAddedRemovedLinks(name: String, removed: Boolean): EntityIterable {
        if (isNew) return YTDBEntityIterable.EMPTY

        return threadSessionOrThrow.transientChangesTracker
            .getChangedLinksDetailed(this)
            ?.get(name)
            ?.let { linkChange ->
                if (removed) {
                    concat(getRemovedWrapper(linkChange), getDeletedWrapper(linkChange))
                } else {
                    getAddedWrapper(linkChange)
                }
            }
            ?: YTDBEntityIterable.EMPTY
    }

    private fun concat(left: TransientEntityIterable?, right: TransientEntityIterable?) =
        when {
            left != null && right != null -> left.concat(right)
            left != null && right == null -> left
            left == null && right != null -> right
            else -> null
        }

    private fun getAddedWrapper(change: LinkChange): TransientEntityIterable? {
        val addedEntities = change.addedEntities ?: return null
        return object : TransientEntityIterable(addedEntities) {
            override fun size() = change.addedEntitiesSize.toLong()
            override fun count() = change.addedEntitiesSize.toLong()
        }
    }

    private fun getRemovedWrapper(change: LinkChange): TransientEntityIterable? {
        val removedEntities = change.removedEntities ?: return null
        return object : TransientEntityIterable(removedEntities) {
            override fun size() = change.removedEntitiesSize.toLong()
            override fun count() = change.removedEntitiesSize.toLong()
        }
    }

    private fun getDeletedWrapper(change: LinkChange): TransientEntityIterable? {
        val deletedEntities = change.deletedEntities ?: return null
        return object : TransientEntityIterable(deletedEntities) {
            override fun size() = change.deletedEntitiesSize.toLong()
            override fun count() = change.deletedEntitiesSize.toLong()
        }
    }

    override fun getAddedLinks(name: String): EntityIterable {
        return getAddedRemovedLinks(name, removed = false)
    }

    override fun getRemovedLinks(name: String): EntityIterable {
        return getAddedRemovedLinks(name, removed = true)
    }

    private fun getAddedRemovedLinks(linkNames: Set<String>, removed: Boolean): EntityIterable {
        if (isNew) return YTDBEntityIterable.EMPTY

        val changedLinksDetailed =
            threadSessionOrThrow.transientChangesTracker.getChangedLinksDetailed(this)
        return if (changedLinksDetailed != null) {
            AddedOrRemovedLinksFromSetTransientEntityIterable.get(
                changedLinksDetailed,
                linkNames,
                removed
            )
        } else {
            YTDBEntityIterable.EMPTY
        }
    }

    override fun getAddedLinks(linkNames: Set<String>): EntityIterable {
        return getAddedRemovedLinks(linkNames, removed = false)
    }

    override fun getRemovedLinks(linkNames: Set<String>): EntityIterable {
        return getAddedRemovedLinks(linkNames, removed = true)
    }

    override fun setToOne(linkName: String, target: Entity?) {
        threadSessionOrThrow.entitiesUpdater.setToOne(this, linkName, target as TransientEntity?)
    }

    override fun setManyToOne(manyToOneLinkName: String, oneToManyLinkName: String, one: Entity?) {
        if (one != null) {
            assertIsMultipleLink(one, oneToManyLinkName)
        }
        threadSessionOrThrow.entitiesUpdater.setManyToOne(
            this,
            manyToOneLinkName,
            oneToManyLinkName,
            one as TransientEntity?
        )
    }

    override fun clearOneToMany(manyToOneLinkName: String, oneToManyLinkName: String) {
        assertIsMultipleLink(this, oneToManyLinkName)

        threadSessionOrThrow.entitiesUpdater.clearOneToMany(
            this,
            manyToOneLinkName,
            oneToManyLinkName
        )
    }

    override fun createManyToMany(e1Toe2LinkName: String, e2Toe1LinkName: String, e2: Entity) {
        assertIsMultipleLink(this, e1Toe2LinkName)
        assertIsMultipleLink(e2, e2Toe1LinkName)

        threadSessionOrThrow.entitiesUpdater.createManyToMany(
            this,
            e1Toe2LinkName,
            e2Toe1LinkName,
            e2 as TransientEntity
        )
    }

    override fun clearManyToMany(e1Toe2LinkName: String, e2Toe1LinkName: String) {
        assertIsMultipleLink(this, e1Toe2LinkName)

        threadSessionOrThrow.entitiesUpdater.clearManyToMany(this, e1Toe2LinkName, e2Toe1LinkName)
    }

    override fun setOneToOne(e1Toe2LinkName: String, e2Toe1LinkName: String, e2: Entity?) {
        threadSessionOrThrow.entitiesUpdater.setOneToOne(
            this,
            e1Toe2LinkName,
            e2Toe1LinkName,
            e2 as TransientEntity?
        )
    }

    override fun removeOneToMany(
        manyToOneLinkName: String,
        oneToManyLinkName: String,
        many: Entity
    ) {
        threadSessionOrThrow.entitiesUpdater.removeOneToMany(
            this,
            manyToOneLinkName,
            oneToManyLinkName,
            many as TransientEntity
        )
    }

    override fun removeFromParent(parentToChildLinkName: String, childToParentLinkName: String) {
        threadSessionOrThrow.entitiesUpdater.removeFromParent(
            this,
            parentToChildLinkName,
            childToParentLinkName
        )
    }

    override fun removeChild(parentToChildLinkName: String, childToParentLinkName: String) {
        threadSessionOrThrow.entitiesUpdater.removeChild(
            this,
            parentToChildLinkName,
            childToParentLinkName
        )
    }

    override fun setChild(
        parentToChildLinkName: String,
        childToParentLinkName: String,
        child: Entity
    ) {
        threadSessionOrThrow.entitiesUpdater.setChild(
            this,
            parentToChildLinkName,
            childToParentLinkName,
            child as TransientEntity
        )
    }

    override fun clearChildren(parentToChildLinkName: String) {
        threadSessionOrThrow.entitiesUpdater.clearChildren(this, parentToChildLinkName)
    }

    override fun addChild(
        parentToChildLinkName: String,
        childToParentLinkName: String,
        child: Entity
    ) {
        threadSessionOrThrow.entitiesUpdater.addChild(
            this,
            parentToChildLinkName,
            childToParentLinkName,
            child as TransientEntity
        )
    }

    private fun throwWrappedPersistentEntityUndefined(): Nothing =
        throw IllegalStateException("Cannot get wrapped persistent entity")
}
