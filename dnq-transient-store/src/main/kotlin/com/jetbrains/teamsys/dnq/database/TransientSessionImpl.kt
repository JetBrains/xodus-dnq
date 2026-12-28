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

import com.jetbrains.youtrackdb.api.exception.RecordDuplicatedException
import com.jetbrains.youtrackdb.internal.common.concur.NeedRetryException
import jetbrains.exodus.core.dataStructures.decorators.HashMapDecorator
import jetbrains.exodus.core.dataStructures.decorators.HashSetDecorator
import jetbrains.exodus.database.*
import jetbrains.exodus.database.exceptions.*
import jetbrains.exodus.entitystore.*
import jetbrains.exodus.entitystore.iterate.EntityIdSet
import jetbrains.exodus.entitystore.util.EntityIdSetFactory
import jetbrains.exodus.entitystore.youtrackdb.YTDBEntity
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransaction
import jetbrains.exodus.env.ReadonlyTransactionException
import jetbrains.exodus.entitystore.youtrackdb.DeclaredLinkLabels
import jetbrains.exodus.query.metadata.declaredUniqueIndexAttribution
import mu.KLogging
import java.util.*

private fun createChangesTracker(
    readonly: Boolean
): TransientChangesTracker {
    return if (readonly) ReadOnlyTransientChangesTrackerImpl() else TransientChangesTrackerImpl()
}

internal const val CHILD_TO_PARENT_LINK_NAME = "__CHILD_TO_PARENT_LINK_NAME__"
internal const val PARENT_TO_CHILD_LINK_NAME = "__PARENT_TO_CHILD_LINK_NAME__"

class TransientSessionImpl(
    private val store: TransientEntityStoreImpl,
    readonly: Boolean,
) : TransientStoreSession, SessionQueryMixin {
    companion object : KLogging()

    /**
     * Whether this session was explicitly requested as readonly — the caller's contract.
     *
     * Immutable, unlike the lifecycle-state [readonly] flag. Requested-readonly sessions
     * reject write attempts with [ReadonlyTransactionException] and keep their persistent
     * transaction readonly.
     */
    val requestedReadonly: Boolean = readonly

    /**
     * Lifecycle state: whether the cheap read-only changes tracker is currently installed,
     * i.e. the session is "quiescent" (writable tracker allocation is deferred until the
     * first write). Starts as the constructor's requested value; flips to `false` on the
     * first tracked write via [upgradeReadonlyTransactionIfNecessary] (tracker upgraded to
     * writable); flips back to `true` after [flush]/[revert] (changes gone, read-only
     * tracker reinstalled). NOT the caller's contract — see [requestedReadonly]: a plain
     * writable session looks `readonly=true` right after a flush. Also NOT "no pending
     * changes": a requested-readonly session can have queued changes (findOrNew
     * found-branch) while this stays `true`. Backs the public [isReadonly].
     */
    private var readonly: Boolean = readonly

    init {
        if (store.modelMetaData?.entitiesMetaData?.firstOrNull() == null) {
            logger.warn { "model MetaData is not set for store ${store.persistentStore.location}." }
        }
    }


    private var upgradeHook: Runnable? = null
    private var state = State.Open

    private var quietFlush = false
    private var loadedIds: EntityIdSet = EntityIdSetFactory.newSet()

    /**
     * Session-scoped identity map for entities *created in this session*: logical [EntityId] ->
     * the canonical [TransientEntityImpl] wrapper registered with the changes tracker.
     *
     * Why: a flush replay ([NeedRetryException] / [DataIntegrityViolationException]) heals new
     * entities in place via [TransientEntity.resetIfNew] / [TransientEntity.generateIdIfNew],
     * walking `transientChangesTracker.changedEntities`. Any *duplicate* wrapper minted for the
     * same logical id (e.g. by an incoming-link traversal in `ConstraintsUtil`, or by a query that
     * misses the xd cache) is not in that set, so it keeps the dead temporary RID of the aborted
     * attempt and blows up with `EntityRemovedInDatabaseException` during replay (XD-1286).
     *
     * Keeping exactly one wrapper per session-created logical id makes the in-place heal reach
     * every holder by construction.
     *
     * Scope/lifetime:
     * - written only from the four `entityAdded` call sites, so non-new entities never enter it;
     *   the map is an *index* over wrappers already retained by the changes tracker (zero net
     *   retention);
     * - RETAINED across a replay (the wrappers survive and get healed in place);
     * - CLEARED in [revert] and [flush], where a new tracker and persistent transaction are
     *   installed.
     *
     * The key type [EntityId] (concretely `RIDEntityId`) hashes on `(classId, localEntityId)` only,
     * ignoring the physical RID, so the key is stable across `resetToNew()` + `generateId()`.
     */
    private val newEntityIdentityMap: MutableMap<EntityId, TransientEntityImpl> = HashMap()

    private val hashCode = (Math.random() * Integer.MAX_VALUE).toInt()
    internal var allowRunnables = true
    internal val removedEntitiesData =
        IdentityHashMap<DNQListener<*>, MutableMap<EntityId, RemovedEntityData<*>>>()

    val stack = if (TransientEntityStoreImpl.logger.isDebugEnabled) Throwable() else null
    private val userObjects: MutableMap<Any, Any> = HashMapDecorator()

    private var flushing = false

    override val isOpened: Boolean
        get() = state == State.Open

    override val isCommitted: Boolean
        get() = state == State.Committed

    override val isAborted: Boolean
        get() = state == State.Aborted

    override var transactionInternal: StoreTransaction =
        beginPersistentTransaction()
        get() {
            assertOpen("get persistent transaction")
            return field
        }
        private set

    private var changesTracker = createChangesTracker(readonly = this.readonly)

    override val entitiesUpdater = TransientEntitiesUpdaterImpl(this)

    override val originalValuesProvider: TransientEntityOriginalValuesProvider =
        TransientEntityOriginalValuesProviderImpl(this)

    override val transientChangesTracker: TransientChangesTracker
        get() {
            assertOpen("get changes tracker")
            return changesTracker
        }

    private val persistentStore: PersistentEntityStore
        get() = store.persistentStore

    /**
     * Opens a new persistent transaction; readonly if this session was requested as readonly
     * (defense-in-depth: YTDB's writable-transaction check backstops raw entity-layer writes
     * that bypass DNQ change tracking).
     */
    private fun beginPersistentTransaction(): StoreTransaction =
        if (requestedReadonly) {
            store.persistentStore.beginReadonlyTransaction()
        } else {
            store.persistentStore.beginTransaction()
        }

    private fun initChangesTracker(readonly: Boolean) {
        transientChangesTracker.dispose()
        this.changesTracker = createChangesTracker(readonly)
    }

    override fun getQueryCancellingPolicy(): QueryCancellingPolicy? {
        return transactionInternal.queryCancellingPolicy
    }

    override fun setQueryCancellingPolicy(policy: QueryCancellingPolicy?) {
        transactionInternal.queryCancellingPolicy = policy
    }

    override fun getStore(): TransientEntityStore = store

    override fun isIdempotent(): Boolean {
        return transactionInternal.isIdempotent && changesTracker.changedEntities.isEmpty()
    }

    override fun isReadonly() = readonly

    override fun isFinished() = transactionInternal.isFinished

    override fun setUpgradeHook(hook: Runnable?) {
        upgradeHook = hook
    }

    internal fun upgradeReadonlyTransactionIfNecessary() {
        if (readonly) {
            // Throw before any state mutation so that catch-and-continue leaves the session
            // consistent (no readonly=false flip, no changes-tracker swap on the throw path).
            if (requestedReadonly || persistentStore.currentTransaction?.isReadonly == true) {
                throw ReadonlyTransactionException()
            }
            readonly = false
            upgradeHook?.run()
            changesTracker = this.transientChangesTracker.upgrade()
        }
    }

    override fun toString(): String {
        return "transaction [${hashCode()}] state [$state]"
    }

    override fun hashCode(): Int {
        return hashCode
    }

    override fun equals(other: Any?) = other === this

    override fun hasChanges() = entitiesUpdater.hasChanges()

    internal fun assertOpen(action: String) {
        if (state != State.Open) throw IllegalStateException("Cannot $action in state [$state]")
    }

    override fun createPersistentEntityIterableWrapper(wrappedIterable: EntityIterable): EntityIterable {
        assertOpen("create wrapper")
        // do not wrap twice
        return when (wrappedIterable) {
            is PersistentEntityIterableWrapper -> wrappedIterable
            else -> PersistentEntityIterableWrapper(store, wrappedIterable)
        }
    }

    override fun revert() {
        logger.debug("Revert transient session {}", this)
        assertOpen("revert")

        loadedIds = EntityIdSetFactory.newSet()
        newEntityIdentityMap.clear()
        entitiesUpdater.clear()
        closePersistentSession()
        transactionInternal = beginPersistentTransaction()
        this.readonly = true
        initChangesTracker(readonly = true)
    }

    override fun flush(): Boolean {
        if (store.threadSession !== this) throw IllegalStateException("Cannot commit session from another thread")


        logger.debug("Intermediate commit transient session {}", this)

        assertOpen("flush")

        /*
         * The queued-changes check alone is DDL-blind (XD-1283). Schema operations that joined
         * this transaction leave no ENTITY changes; the refactorings API at least queues a
         * change closure, but DDL that goes straight to the persistent transaction (schema
         * operations joining the caller's transaction directly) queues nothing at all - such a
         * transaction skipped the flush here and had its persistent transaction aborted by the
         * closePersistentSession() call in commit(), silently discarding the DDL. The persistent
         * transaction's idempotency check is DDL-aware (it sees the tx-local schema state), so
         * consulting it here closes that hole; the queued-DDL case is closed one level deeper,
         * by the same check in flushChanges().
         */
        if (!entitiesUpdater.hasChanges() && transactionInternal.isIdempotent) {
            logger.trace("Nothing to flush")
        } else {
            flushChanges()
            entitiesUpdater.clear()

            loadedIds = EntityIdSetFactory.newSet()
            newEntityIdentityMap.clear()

            val oldChangesTracker = transientChangesTracker
            closePersistentSession()
            this.transactionInternal = beginPersistentTransaction()
            this.changesTracker = ReadOnlyTransientChangesTrackerImpl()
            //all changes were already flushed
            this.readonly = true
            notifyFlushedListeners(oldChangesTracker)
        }
        return true
    }

    private fun flushAfterReplay(): Boolean {
        logger.debug { "Flushing changes after replay" }
        return transactionInternal.flush()
    }

    /**
     * Flushes changes
     */
    private fun flushChanges() {
        if (flushing) throw IllegalStateException("Transaction is already being flushed!")

        try {
            flushing = true
            beforeFlush()
            checkBeforeSaveChangesConstraints()

            if (this.isIdempotent) return

            try {
                var replaying = false
                val replayedUniqueKeys = HashSet<Pair<String, Any?>>()

                fun replayChangesInFreshTransaction() {
                    // Replay is a write path. A requested-readonly session must never reach it
                    // (its flush is idempotent and returns before flushing); keep the invariant
                    // explicit instead of silently opening a writable transaction.
                    if (requestedReadonly) throw ReadonlyTransactionException()

                    transactionInternal = beginPersistentTransaction()
                    transientChangesTracker.changedEntities.forEach {
                        it.resetIfNew()
                        it.generateIdIfNew()
                    }

                    replayChanges()
                    checkBeforeSaveChangesConstraints()
                }

                while (true) {
                    try {
                        performDeferredEntitiesDeletion()
                        // we want "flushAfterReplay" to appear as a separate call in the stack trace
                        val success = if (replaying) flushAfterReplay() else transactionInternal.flush()
                        if (success) {
                            return
                        }
                    } catch (nre: NeedRetryException) {
                        replaying = true
                        logger.debug(nre) { "Replaying changes: ${nre.message}" }
                        replayChangesInFreshTransaction()
                    } catch (duplicate: RecordDuplicatedException) {
                        val uniqueKey = duplicate.indexName to duplicate.key
                        if (!replayedUniqueKeys.add(uniqueKey)) throw duplicate

                        replaying = true
                        logger.debug(duplicate) {
                            "Replaying changes after unique-index conflict: ${duplicate.indexName}, key=${duplicate.key}"
                        }
                        replayChangesInFreshTransaction()
                    }
                }

            } catch (exception: Throwable) {
                logger.info { "Catch exception in flush: ${exception.message}" }

                if (exception is DataIntegrityViolationException) {
                    transactionInternal.revert()
                    // The revert rolled the persistent transaction back, so every entity created in
                    // this session now wraps a vertex that no longer exists. Heal them before the
                    // replay, exactly as the NeedRetryException path above does — otherwise the
                    // recovery itself dies with EntityRemovedInDatabaseException and masks the real
                    // constraint violation that is re-thrown below.
                    transientChangesTracker.changedEntities.forEach {
                        it.resetIfNew()
                        it.generateIdIfNew()
                    }
                    replayChanges()
                }
                if (exception is RecordDuplicatedException) {
                    val (type, field) = uniqueIndexAttribution(exception.indexName)
                    throw ConstraintsValidationException(UniqueIndexViolationException(type, field, exception.message.orEmpty()))
                }

                throw exception
            }

        } finally {
            flushing = false
        }
    }

    private fun uniqueIndexAttribution(indexName: String): Pair<String, String> {
        val persistent = persistentStore as? YTDBPersistentEntityStore
        val native = persistent?.admittedNativeLinkIndex(indexName)
        if (native != null) return native.sourceClass to native.firstDeclaredField

        // Model metadata is assembled even if opening a matching schema skips application
        // (and therefore never publishes native lookup registrations).
        val model = store.modelMetaData
        model?.declaredUniqueIndexAttribution(indexName, persistent?.linkLabels ?: DeclaredLinkLabels.EMPTY)?.let { return it }

        // Keep best-effort reporting for unmanaged engine indexes.
        val type = indexName.substringBefore('_')
        val key = indexName.substringAfter('_').removeSuffix("_unique")
        val field = model?.getEntityMetaData(type)?.getPropertyMetaData(key)?.name ?: key.substringBefore('_')
        return type to field
    }

    override fun commit(): Boolean {
        // flush until no side effects from listeners
        do {
            flush()
        } while (entitiesUpdater.hasChanges())

        try {
            transientChangesTracker.dispose()
        } finally {
            try {
                closePersistentSession()
            } finally {
                store.unregisterStoreSession(this)
                state = State.Committed
            }
        }
        return true
    }

    override fun abort() {
        if (store.threadSession !== this)
            throw IllegalStateException("Cannot abort session that is not current thread session. Current thread session is [${store.threadSession}]")

        logger.debug("Abort transient session {}", this)

        assertOpen("abort")
        try {
            transientChangesTracker.dispose()
        } finally {
            try {
                closePersistentSession()
            } finally {
                store.unregisterStoreSession(this)
                state = State.Aborted
            }
        }
    }


    /**
     * Creates transient wrapper for existing persistent entity
     */
    override fun newEntity(persistentEntity: Entity): TransientEntity {
        assertOpen("create entity")
        return newEntityImpl(persistentEntity).also { addLoadedId(persistentEntity.id) }
    }

    override fun getEntity(id: EntityId): Entity {
        assertOpen("get entity")
        if (changesTracker.isRemoved(id)) {
            throw EntityRemovedException(id)
        }
        if (id in loadedIds) {
            return newEntityImpl(persistentStore.getEntity(id))
        }
        return newEntityImpl(transactionInternal.getEntity(id).also {
            addLoadedId(id)
        })
    }

    override fun findWithPropSortedByValue(
        entityType: String,
        propertyName: String
    ): EntityIterable {
        return transactionInternal.findWithPropSortedByValue(entityType, propertyName)
    }

    override fun mergeSorted(
        sorted: MutableList<EntityIterable>,
        valueGetter: ComparableGetter,
        comparator: Comparator<Comparable<Any>>
    ): EntityIterable {
        return transactionInternal.mergeSorted(sorted, valueGetter, comparator)
    }

    override fun toEntityId(representation: String): EntityId {
        // Parse-only (classic Xodus parity): no session/transaction needed to parse a logical id.
        return transactionInternal.toEntityId(representation)
    }

    override fun getEntityTypes(): List<String> {
        assertOpen("get entity types")
        return transactionInternal.entityTypes
    }

    override fun wrap(action: String, entityIterable: EntityIterable): EntityIterable {
        assertOpen(action)
        return PersistentEntityIterableWrapper(store, entityIterable)
    }

    override fun getSequence(sequenceName: String): Sequence {
        assertOpen("get sequence")
        return transactionInternal.getSequence(sequenceName)
    }

    override fun getSequence(sequenceName: String, initialValue: Long): Sequence {
        assertOpen("get sequence")
        return transactionInternal.getSequence(sequenceName, initialValue)
    }

    private fun closePersistentSession() {
        logger.debug("Close persistent session for transient session {}", this)

        store.persistentStore.currentTransaction?.abort()
    }

    private fun replayChanges() {
        initChangesTracker(readonly = false)
        // some of the managed entities could be deleted
        loadedIds = EntityIdSetFactory.newSet()

        // initializing snapshots for deleted entities.
        // necessary for listener events to work properly
        entitiesUpdater.getDeletedEntities().forEach {
            changesTracker.entityBeforeRemoved(it)
        }
        entitiesUpdater.replayChanges()
        changesTracker.changesDescription.filter {
            it.changeType == EntityChangeType.REMOVE
        }.map {
            it.transientEntity
        }.forEach { txnEntity ->
            val processed = HashSet<Entity>()
            val modelMetaData = store.modelMetaData!!
            val entityMetaData = modelMetaData.getEntityMetaData(txnEntity.type)
            if (entityMetaData != null) {
                processed.add(txnEntity)
                // remove associations and cascade delete
                val storeSession = store.threadSessionOrThrow
                ConstraintsUtil.processOnDeleteConstraints(
                    storeSession,
                    txnEntity,
                    entityMetaData,
                    modelMetaData,
                    false,
                    processed,
                    checkEntityRemoved = false
                )
            }
        }
    }

    /**
     * Removes orphans (entities without parents) or returns OrphanException to throw later.
     */
    private fun removeOrphans(): MutableSet<DataIntegrityViolationException> {
        val orphans = HashSetDecorator<DataIntegrityViolationException>()
        val modelMetaData = store.modelMetaData ?: return orphans

        transientChangesTracker.changedEntities
            .toList()
            .asSequence()
            .filter { !it.isRemoved }
            .mapNotNull { changedEntity ->
                modelMetaData.getEntityMetaData(changedEntity.type)
                    ?.let { entityMetaData -> changedEntity to entityMetaData }
            }
            .forEach { (changedEntity, entityMetaData) ->
                if (entityMetaData.hasAggregationChildEnds() && !EntityMetaDataUtils.hasParent(
                        entityMetaData,
                        changedEntity,
                        transientChangesTracker
                    )
                ) {
                    if (entityMetaData.removeOrphan) {
                        // has no parent - remove
                        logger.debug("Remove orphan: {}", changedEntity)

                        // we don't want this change to be repeated on flush
                        entitiesUpdater.deleteEntityInternal(changedEntity)
                    } else {
                        // has no parent, but orphans shouldn't be removed automatically - exception
                        orphans.add(
                            OrphanChildException(
                                changedEntity,
                                entityMetaData.aggregationChildEnds
                            )
                        )
                    }
                }
            }

        return orphans
    }

    /**
     * Creates new transient entity
     */
    override fun newEntity(entityType: String): TransientEntity {
        assertOpen("create entity")
        assertIsNotAbstract(entityType)
        upgradeReadonlyTransactionIfNecessary()
        return TransientEntityImpl(entityType, getStore())
    }

    private fun assertIsNotAbstract(entityType: String) {
        store.modelMetaData?.let {
            it.getEntityMetaData(entityType)?.let {
                if (it.isAbstract) throw IllegalStateException("Can't instantiate abstract entity type '$entityType'")
            }
        }
    }

    override fun newEntity(creator: EntityCreator): TransientEntity {
        val found = creator.find()
        return if (found != null) {
            addEntityCreator(found as TransientEntityImpl, creator)
            found
        } else {
            upgradeReadonlyTransactionIfNecessary()
            TransientEntityImpl(creator, getStore())
        }
    }

    /**
     * Verifies that [entity] can be used in the current session, before any change is applied or
     * queued. Nothing is copied: the persistent vertex is rebound to the active session lazily on
     * every access.
     * - [EntityRemovedException] if the entity was removed in this session (only when
     *   [checkEntityRemoved]; deletion is deferred, so the vertex is still readable until flush);
     * - [EntityRemovedInDatabaseException] if another transaction has deleted it. The database is
     *   consulted once per entity per transaction/replay (see [loadedIds]), and, like the
     *   same-session check, only when [checkEntityRemoved].
     */
    override fun checkAttached(entity: TransientEntity, checkEntityRemoved: Boolean) {
        assertOpen("check entity is attached")
        if (entity.isReadonly || entity.isWrapper) return

        val id = entity.id
        if (checkEntityRemoved && transientChangesTracker.isRemoved(id)) {
            logger.warn { "Entity [$entity] was removed by you." }
            throw EntityRemovedException(id)
        }
        if (transientChangesTracker.isNew(entity)) return

        if (checkEntityRemoved && id !in loadedIds) {
            if (!transactionInternal.asYTDBTransaction().entityExists(id)) {
                logger.warn { "Entity [$entity] was removed in database, can't use it" }
                throw EntityRemovedInDatabaseException(entity.type, id)
            }
            addLoadedId(id)
        }
    }

    /**
     * Checks if entity was removed in this transaction or in database
     *
     * @param entity
     * @return true if e was removed, false if it wasn't removed at all
     */
    override fun isRemoved(entity: Entity): Boolean {
        if (entity is TransientEntity && state == State.Open) {
            if (entity.isWrapper) {
                return entity.isRemoved
            }
            if (transientChangesTracker.isRemoved(entity.id)) {
                return true
            } else if (entity.isReadonly || transientChangesTracker.isNew(entity)) {
                return false
            }
        }
        return try {
            transactionInternal.getEntity(entity.id)
            return false
        } catch (e: Throwable) {
            return true
        }
    }

    override fun <T> createRemovedEntityData(listener: DNQListener<*>, entity: TransientEntity): BasicRemovedEntityData<T> {
        val map = removedEntitiesData.getOrPut(listener) {
            hashMapOf()
        }
        val data = BasicRemovedEntityData(entity, entity.id)
        map[entity.id] = data
        @Suppress("UNCHECKED_CAST")
        return data as BasicRemovedEntityData<T>
    }

    override fun <T> getRemovedEntityData(listener: DNQListener<*>, entityId: EntityId): BasicRemovedEntityData<T> {
        @Suppress("UNCHECKED_CAST")
        return removedEntitiesData[listener]?.get(entityId) as BasicRemovedEntityData<T>
    }

    private fun addLoadedId(id: EntityId) {
        loadedIds = loadedIds.add(id)
    }

    /**
     * Checks constraints before save changes
     */
    private fun checkBeforeSaveChangesConstraints() {
        // 0. remove orphans
        val exceptions = removeOrphans()

        val modelMetaData = store.modelMetaData

        if (quietFlush || /* for tests only */ modelMetaData == null) {
            logger.warn { "Quiet intermediate commit: skip before save changes constraints checking. $this" }
            return
        }

        logger.trace { "Check before save changes constraints. $this" }

        // 1. check incoming links for deleted entities
        exceptions.addAll(ConstraintsUtil.checkIncomingLinks(transientChangesTracker))

        // 2. check associations cardinality
        exceptions.addAll(
            ConstraintsUtil.checkAssociationsCardinality(
                transientChangesTracker,
                modelMetaData
            )
        )

        // 3. check required properties
        exceptions.addAll(
            ConstraintsUtil.checkRequiredProperties(
                transientChangesTracker,
                modelMetaData
            )
        )

        // 4. check other property constraints
        exceptions.addAll(
            ConstraintsUtil.checkOtherPropertyConstraints(
                transientChangesTracker,
                modelMetaData
            )
        )

        // 5. check index fields
        exceptions.addAll(ConstraintsUtil.checkIndexFields(transientChangesTracker, modelMetaData))

        if (exceptions.isNotEmpty()) {
            forAllListeners { it.afterConstraintsFail(this, exceptions) }
            throw ConstraintsValidationException(exceptions)
        }
    }

    /**
     * Checks custom flush constraints before save changes
     */
    private fun executeBeforeFlushTriggers(changedEntities: Set<TransientEntity>) {
        val modelMetaData = store.modelMetaData

        if (quietFlush || /* for tests only */ modelMetaData == null) {
            logger.warn("Quiet intermediate commit: skip before flush triggers. $this")
            return
        }

        logger.debug { "Execute before flush triggers. $this" }

        val exceptions = changedEntities
            .asSequence()
            .filter { !it.isRemoved }
            .flatMap { entity ->
                try {
                    entity.lifecycle?.onBeforeFlush(entity)
                    emptySequence<DataIntegrityViolationException>()
                } catch (cve: ConstraintsValidationException) {
                    cve.causes.asSequence()
                }
            }
            .toCollection(HashSetDecorator())

        if (exceptions.isNotEmpty()) {
            throw ConstraintsValidationException(exceptions)
        }
    }

    private fun performDeferredEntitiesDeletion() {
        changesTracker.getRemovedEntitiesIds().forEach {
            persistentStore.currentTransaction?.asYTDBTransaction()?.deleteEntity(it)
        }
    }

    override fun getSnapshot(): YTDBStoreTransaction {
        throw UnsupportedOperationException()
    }

    private fun beforeFlush() {
        // notify listeners, execute before flush, if were side effects, do the same for side effects
        var changesDescription = transientChangesTracker.changesDescription
        if (transientChangesTracker.changedEntities.isNotEmpty()) {
            val processedEntities = HashSetDecorator<TransientEntity>()
            var changed: Set<TransientEntity> = HashSet(transientChangesTracker.changedEntities)
            while (true) {
                val changesSize = transientChangesTracker.changedEntities.size
                notifyBeforeFlushListeners(Collections.unmodifiableSet(changesDescription))
                executeBeforeFlushTriggers(changed)
                if (changesSize == transientChangesTracker.changedEntities.size) break

                processedEntities.addAll(changed)
                changed = transientChangesTracker.changedEntities - processedEntities
                if (changed.isEmpty()) break

                changesDescription = changed.asSequence()
                    .map { transientChangesTracker.getChangeDescription(it) }
                    .toSet()
            }
        }
    }

    private fun notifyFlushedListeners(oldChangesTracker: TransientChangesTracker) {
        val changesDescription = Collections.unmodifiableSet(oldChangesTracker.changesDescription)

        if (changesDescription.isEmpty()) {
            oldChangesTracker.dispose()
            return
        }

        logger.debug { "Notify flushed listeners $this" }

        forAllListeners {
            it.flushed(
                this,
                changesDescription
            )
        }// TODO May be we remove it? It's not used

        val ep = store.changesMultiplexer
        if (ep != null) {
            try {
                ep.flushed(this, oldChangesTracker, changesDescription)
            } catch (e: Exception) {
                logger.error("Exception while inside events multiplexer", e)
                oldChangesTracker.dispose()
            }
        }

        oldChangesTracker.dispose()
    }


    private fun notifyBeforeFlushListeners(changes: Set<TransientEntityChange>?) {
        if (changes == null || changes.isEmpty()) return

        logger.debug { "Notify before flush listeners $this" }
        forAllListeners(rethrowException = true) { it.beforeFlushBeforeConstraints(this, changes) }
    }

    private fun newEntityImpl(persistent: Entity): TransientEntity {
        (persistent as? TransientEntity)?.let { return it }
        // Entities created in this session are canonicalised: return the single wrapper the replay
        // reset pass heals, instead of minting a duplicate that keeps a dead temporary RID.
        // The emptiness check keeps read-only sessions (which never create anything) on the old
        // allocate-only path, without a map lookup per wrapper mint.
        if (newEntityIdentityMap.isNotEmpty()) {
            newEntityIdentityMap[persistent.id]?.let { return it }
        }
        return TransientEntityImpl(persistent as YTDBEntity, getStore())
    }

    /**
     * Registers [transientEntity] as *the* canonical wrapper for its logical id.
     * Must be called next to every `transientChangesTracker.entityAdded(...)` call, so that the
     * wrapper stored here is the very one the replay reset pass heals in place.
     */
    private fun canonicalizeNewEntity(transientEntity: TransientEntityImpl) {
        newEntityIdentityMap[transientEntity.id] = transientEntity
    }

    /**
     * Drops [oldId] from the identity map before a wrapper is re-pointed at another entity.
     * We deliberately do not re-key: two wrappers may legitimately end up sharing one underlying
     * entity (the `findOrNew` found-branch on replay), and healing the shared entity reaches both.
     */
    private fun evictFromIdentityMap(oldId: EntityId?) {
        if (oldId != null) newEntityIdentityMap.remove(oldId)
    }

    internal fun createEntity(transientEntity: TransientEntityImpl, type: String) {
        val persistentEntity = transactionInternal.newEntity(type) as YTDBEntity
        transientEntity.entity = persistentEntity
        addLoadedId(persistentEntity.id)
        transientChangesTracker.entityAdded(transientEntity)
        canonicalizeNewEntity(transientEntity)
        addChange { saveEntityInternal(persistentEntity, transientEntity) }
    }

    private fun saveEntityInternal(persistentEntity: YTDBEntity, e: TransientEntityImpl): Boolean {
        addLoadedId(persistentEntity.id)
        transientChangesTracker.entityAdded(e)
        canonicalizeNewEntity(e)
        return true
    }

    internal fun createEntity(transientEntity: TransientEntityImpl, creator: EntityCreator) {
        val persistentEntity = transactionInternal.newEntity(creator.type) as YTDBEntity
        transientEntity.entity = persistentEntity
        addChange {
            val found = creator.find()
            if (found == null) {
                val result = saveEntityInternal(persistentEntity, transientEntity)
                try {
                    allowRunnables = false
                    creator.created(transientEntity)
                } finally {
                    allowRunnables = true
                }
                result
            } else {
                // Under snapshot isolation, the outer transaction may not see a concurrently
                // committed entity during findOrNew, so it creates a new entity. When the
                // transaction is replayed after a ConcurrentCreateException, the snapshot is
                // refreshed and creator.find() now returns the already-committed entity.
                // At this point persistentEntity was freshly re-created by resetToNew() but
                // was never initialised (creator.created() was not called in this branch).
                // Deleting it here causes YTDB to treat the create+delete as a no-op, so the
                // empty vertex is never validated or written to the persistent store.
                persistentEntity.delete()
                val oldId = transientEntity.idOrNull
                transientEntity.entity = (found as TransientEntityImpl).entity
                evictFromIdentityMap(oldId)
                false
            }
        }
        addLoadedId(persistentEntity.id)
        transientChangesTracker.entityAdded(transientEntity)
        canonicalizeNewEntity(transientEntity)
        try {
            allowRunnables = false
            creator.created(transientEntity)
        } finally {
            allowRunnables = true
        }
    }

    private fun addEntityCreator(transientEntity: TransientEntityImpl, creator: EntityCreator) {
        addChange {
            val found = creator.find()
            if (found != null) {
                if (found != transientEntity) {
                    // update existing entity
                    val oldId = transientEntity.idOrNull
                    transientEntity.entity = (found as TransientEntityImpl).entity
                    evictFromIdentityMap(oldId)
                }
                false
            } else {
                upgradeReadonlyTransactionIfNecessary()
                // New entities were already reset to fresh vertices before replay. Keep that
                // vertex because links replayed earlier may already point to it.
                if (!transientEntity.isNew) {
                    // An initially found persistent entity disappeared; create its replacement.
                    val oldId = transientEntity.idOrNull
                    transientEntity.entity = transactionInternal.newEntity(creator.type) as YTDBEntity
                    evictFromIdentityMap(oldId)
                }
                transientChangesTracker.entityAdded(transientEntity)
                canonicalizeNewEntity(transientEntity)
                try {
                    allowRunnables = false
                    creator.created(transientEntity)
                } finally {
                    allowRunnables = true
                }
                true
            }
        }
    }

    fun getParent(child: TransientEntity): Entity? {
        val childToParentLinkName = child.getProperty(CHILD_TO_PARENT_LINK_NAME) as String?
            ?: return null
        return child.getLink(childToParentLinkName)
    }

    override fun getUserObject(key: Any): Any? {
        return userObjects[key]
    }

    override fun setUserObject(key: Any, value: Any) {
        userObjects[key] = value
    }

    private fun addChange(change: () -> Boolean): () -> Boolean {
        if (allowRunnables) {
            entitiesUpdater.addChange(change)
        }
        return change
    }

    internal enum class State {
        Open,
        Committed,
        Aborted
    }

    private fun forAllListeners(
        rethrowException: Boolean = false,
        event: (TransientStoreSessionListener) -> Unit
    ) {
        store.forAllListeners { listener ->
            try {
                event(listener)
            } catch (e: Exception) {
                if (rethrowException) {
                    throw e
                } else {
                    logger.error(e) { "Exception inside listener [$listener]" }
                }
            }
        }

    }
}
