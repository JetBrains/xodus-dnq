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
package jetbrains.exodus.entitystore.youtrackdb

import com.jetbrains.youtrackdb.internal.common.profiler.monitoring.QueryMonitoringMode
import com.jetbrains.youtrackdb.internal.core.exception.ModificationOperationProhibitedException
import com.jetbrains.youtrackdb.api.config.GlobalConfiguration
import com.jetbrains.youtrackdb.api.exception.RecordNotFoundException
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphInternal
import com.jetbrains.youtrackdb.api.gremlin.YTDBGraphTraversalSource
import com.jetbrains.youtrackdb.api.gremlin.__
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBEdge
import com.jetbrains.youtrackdb.api.gremlin.embedded.YTDBVertex
import com.jetbrains.youtrackdb.internal.core.command.BasicCommandContext
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Blob
import com.jetbrains.youtrackdb.internal.core.db.record.record.Entity as YTDBRecordEntity
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.id.RecordIdInternal
import com.jetbrains.youtrackdb.internal.core.exception.InvalidIndexEngineIdException
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexAbstract.EngineSnapshot
import com.jetbrains.youtrackdb.internal.core.index.IndexUnique
import com.jetbrains.youtrackdb.internal.core.index.PropertyIndexDefinition
import com.jetbrains.youtrackdb.internal.core.metadata.schema.ImmutableSchema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.tx.FrontendTransactionImpl
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBEdgeImpl
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBVertexImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassInternal
import com.jetbrains.youtrackdb.internal.core.db.record.record.Vertex
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraphEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import com.jetbrains.youtrackdb.internal.core.sql.SQLEngine
import com.jetbrains.youtrackdb.internal.core.sql.parser.LocalResultSet
import com.jetbrains.youtrackdb.internal.core.sql.parser.SQLSelectStatement
import com.jetbrains.youtrackdb.internal.core.storage.Storage
import jetbrains.exodus.core.dataStructures.decorators.HashMapDecorator
import jetbrains.exodus.entitystore.*
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetectingListener
import jetbrains.exodus.entitystore.youtrackdb.gremlin.FullScanDetection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock.SortDirection
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinBlock.StringCompare
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQuery
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterable
import jetbrains.exodus.entitystore.youtrackdb.iterate.YTDBEntityIterableImpl
import jetbrains.exodus.env.ReadonlyTransactionException
import kotlin.jvm.optionals.getOrNull

internal typealias TransactionEventHandler = (YTDBStoreTransaction) -> Unit

class YTDBStoreTransactionImpl(
    private val graph: YTDBGraph,
    private val store: YTDBPersistentEntityStore,
    private val schemaBuddy: YTDBSchemaBuddy,
    private val onFinished: TransactionEventHandler,
    private val readOnly: Boolean = false
) : YTDBStoreTransaction {
    private var queryCancellingPolicy: YTDBQueryCancellingPolicy? = null

    private val userObjects: MutableMap<Any, Any> = HashMapDecorator()
    private var uniqueStringEligibility: UniqueStringEligibility? = null
    private var nativeLinkIndexCursors: MutableSet<AutoCloseable>? = null

    // XD-1281: reused across begins; YTDB clears monitoring state on commit/rollback, so the
    // listener must be re-registered after every open().
    private val fullScanListener by lazy { FullScanDetectingListener() }

    /**
     * Registers the full-scan detection listener on the current transaction when the feature is
     * enabled. Must be called after every `graph.tx().open()`: YTDB clears the per-transaction
     * monitoring state on commit/rollback.
     */
    private fun registerQueryMonitoring() {
        if (!FullScanDetection.enabled) return
        (graph as YTDBGraphInternal).tx()
            .withQueryMonitoringMode(QueryMonitoringMode.LIGHTWEIGHT)
            .withQueryListener(fullScanListener)
    }

    /**
     * Get access to the underlying YTDB database session. This method should not be used in general,
     * and is made public only for unit tests. Once YTDB supports sequences and schema manipulation via
     * Gremlin API, this method should be removed or made private at least.
     */
    fun activeYtdbSession(): DatabaseSessionEmbedded {
        requireActiveTransaction()
        return (graph as YTDBGraphEmbedded).underlyingDatabaseSession
    }

    /**
     * The Orient transaction gets changed on flush(), so its id gets changed too.
     * It would be strange if id of OStoreTransaction gets changed during its lifetime,
     * so it was decided to remember the first Orient transaction id and use it as OStoreTransaction id.
     *
     * If you think that it should be implemented differently, come and let's discuss.
     */
    private val transactionIdImpl by lazy {
        activeYtdbSession().activeTransaction.id
    }

    override fun getTransactionId(): Long {
        return transactionIdImpl
    }


    override fun g(): YTDBGraphTraversalSource = graph.traversal()

    override fun getStore(): YTDBEntityStore = store

    /**
     * A transaction is idempotent when it has neither data nor SCHEMA changes.
     *
     * The schema part matters since XD-1283: in-tx DDL (site 6 rename/deleteOClass joining this
     * transaction) leaves no record operations, so a DDL-only transaction used to look
     * idempotent - and the transient flush path silently aborted it, discarding the DDL. YTDB
     * seeds the tx-local schema state on the first schema WRITE in a transaction, which makes
     * it an exact "this transaction changed the schema" marker (schema reads do not seed it).
     */
    override fun isIdempotent(): Boolean {
        if (readOnly) return true
        val session = activeYtdbSession()
        if (session.txSchemaState != null) return false
        return session.activeTransaction.recordOperations.findAny().isEmpty
    }

    override fun isReadonly(): Boolean = readOnly

    override fun isFinished(): Boolean = !graph.tx().isOpen

    override fun requireActiveTransaction() {
        check(!isFinished) {
            "The transaction is finished"
        }
    }

    override fun requireActiveWritableTransaction() {
        check(!readOnly) { "Cannot modify read-only transaction" }
        requireActiveTransaction()
    }

    fun begin() {
        // check(session.status == STATUS.OPEN) { "The session status is ${session.status}. But ${STATUS.OPEN} is required." }
        // check((session as DatabaseSessionInternal).isActiveOnCurrentThread) { "The session is not active on the current thread" }
        val tx = graph.tx()
        check(!tx.isOpen) { "The session must not have a transaction" }
        uniqueStringEligibility = null
        try {
            graph.tx().open()
            registerQueryMonitoring()
            // initialize transaction id
            // todo: it might be not initialized yet?
            transactionIdImpl
        } finally {
            cleanUpTxIfNeeded()
        }
    }

    override fun commit(): Boolean {
        uniqueStringEligibility = null
        try {
            requireActiveTransaction()
            closeNativeLinkIndexCursors()
            graph.tx().commit()
        } finally {
            cleanUpTxIfNeeded()
        }

        return true
    }

    override fun flush(): Boolean {
        uniqueStringEligibility = null
        try {
            requireActiveTransaction()
            closeNativeLinkIndexCursors()
            graph.tx().commit()
            graph.tx().open()
            registerQueryMonitoring()
        } catch (_: ModificationOperationProhibitedException) {
            throw ReadonlyTransactionException()
        } finally {
            cleanUpTxIfNeeded()
        }

        return true
    }

    override fun abort() {
        uniqueStringEligibility = null
        try {
            requireActiveTransaction()
            try {
                closeNativeLinkIndexCursors()
            } finally {
                graph.tx().rollback()
            }
        } finally {
            cleanUpTxIfNeeded()
        }
    }

    override fun revert() {
        uniqueStringEligibility = null
        try {
            requireActiveTransaction()
            closeNativeLinkIndexCursors()
            graph.tx().rollback()
            graph.tx().open()
            registerQueryMonitoring()
        } finally {
            cleanUpTxIfNeeded()
        }
    }

    internal fun retainNativeLinkIndexCursor(cursor: AutoCloseable) {
        val cursors = nativeLinkIndexCursors ?: LinkedHashSet<AutoCloseable>().also { nativeLinkIndexCursors = it }
        cursors.add(cursor)
    }

    internal fun releaseNativeLinkIndexCursor(cursor: AutoCloseable) {
        nativeLinkIndexCursors?.remove(cursor)
    }

    private fun closeNativeLinkIndexCursors() {
        val cursors = nativeLinkIndexCursors ?: return
        nativeLinkIndexCursors = null
        var failure: Exception? = null
        for (cursor in cursors) {
            try {
                cursor.close()
            } catch (closeFailure: Exception) {
                if (failure == null) failure = closeFailure
                else if (failure !== closeFailure) failure.addSuppressed(closeFailure)
            }
        }
        failure?.let { throw it }
    }

    private fun cleanUpTxIfNeeded() {
        // A graph callback can perform a lookup while a transition is still in progress.
        uniqueStringEligibility = null
        if (isFinished) {
            clearUserObjects()
            onFinished(this)
        }
    }

    override fun getSnapshot(): YTDBStoreTransaction = this

    override fun newVertex(entityType: String?): YTDBVertex {
        if (entityType != null) {
            schemaBuddy.requireTypeExists(activeYtdbSession(), entityType)
        }

        requireActiveWritableTransaction()
        val t = if (entityType == null) g().addV() else g().addV(entityType)
        return t.use { it.next() } as YTDBVertex
    }

    override fun newEntity(entityType: String): YTDBVertexEntity {
        val vertex = newVertex(entityType)
        setLocalEntityId(this, entityType, vertex)
        return YTDBVertexEntity(vertex, store)
    }

    override fun newEntity(entityType: String, localEntityId: Long): YTDBVertexEntity {
        val vertex = newVertex(entityType)
        vertex.property(LOCAL_ENTITY_ID_PROPERTY_NAME, localEntityId)
        return YTDBVertexEntity(vertex, store)
    }

    override fun newBlob(bytes: ByteArray): Blob {
        return activeYtdbSession().newBlob(bytes)
    }

    override fun generateEntityId(entityType: String, vertex: YTDBVertex) {
        setLocalEntityId(this, entityType, vertex)
    }

    override fun getEntity(id: EntityId): YTDBVertexEntity =
        YTDBVertexEntity(
            getVertex(store.resolveEntityId(id)),
            store
        )

    override fun deleteVertex(id: RID) {
        g().V(id).drop().iterate()
    }

    override fun deleteEntity(id: EntityId) {
        val ridEntityId = store.resolveEntityId(id)
        requireActiveTransaction()
        val vertex = try {
            activeYtdbSession().loadVertex(ridEntityId.asOId())
        } catch (rnf: RecordNotFoundException) {
            throw EntityRemovedInDatabaseException(ridEntityId.getTypeName(), ridEntityId, rnf)
        }
        requireActiveWritableTransaction()
        vertex.delete()
    }

    override fun entityExists(id: EntityId): Boolean {
        requireActiveTransaction()
        val ridEntityId = store.resolveEntityIdOrNull(id) ?: return false
        return activeYtdbSession().exists(ridEntityId.asOId())
    }

    override fun loadVertexOrNull(id: RID): YTDBVertex? {
        val tx = activeYtdbSession().activeTransaction
        if (!(id as RecordIdInternal).isValidPosition) return null
        val record = try {
            tx.loadRecord(id)
        } catch (_: RecordNotFoundException) {
            return null
        }
        val vertex = (record as? YTDBRecordEntity)?.asVertexOrNull() ?: return null
        return YTDBVertexImpl(graph as YTDBGraphInternal, vertex)
    }

    override fun getVertex(id: RID): YTDBVertex {
        val session = activeYtdbSession()
        return loadVertexOrNull(id) ?: throw RecordNotFoundException(session, id)
    }

    override fun getVertex(id: YTDBEntityId): YTDBVertex {
        requireActiveTransaction()
        return loadVertexOrNull(id.asOId()) ?: throw EntityRemovedInDatabaseException(id.getTypeName(), id)
    }

    override fun getBlob(rid: RID): Blob {
        return activeYtdbSession().loadBlob(rid)
    }

    override fun findEdge(edgeClassName: String, outId: RID, inId: RID): YTDBEdge? {
        val session = activeYtdbSession()
        val edgeClass = session.schema.getClass(edgeClassName) as? SchemaClassInternal
        // The parser decodes Unicode escapes before tokenization. Unsafe names use traversal.
        val safeName = edgeClassName.isNotEmpty() && edgeClassName.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_'
        }
        if (edgeClass != null && safeName &&
            edgeClass.areIndexed(session, Edge.DIRECTION_IN, Edge.DIRECTION_OUT)
        ) {
            // YTDB-1429: Use both endpoint keys until native edge traversal is efficient.
            return session.query(
                "SELECT FROM `$edgeClassName` WHERE outV() = :outId AND inV() = :inId LIMIT 1",
                mapOf("outId" to outId, "inId" to inId)
            ).use { results ->
                val edge = if (results.hasNext()) {
                    YTDBEdgeImpl(graph as YTDBGraphInternal, results.next().asEdge())
                } else null
                // Exhaustion closes the cached execution stream and plan before returning.
                while (results.hasNext()) results.next()
                edge
            }
        }
        return g().V(outId)
            .outE(edgeClassName)
            .where(`__`.inV().hasId(inId))
            .use { it.tryNext() }
            .map { e -> (e as YTDBEdge) }
            .getOrNull()
    }

    /** A null helper result means use Gremlin. A null entity means the query found no match. */
    internal class FirstLookup(val entity: YTDBVertexEntity?)

    /** Unsorted class reads do not promise which visible row comes first. */
    internal fun readFirstFromClass(entityType: String): FirstLookup? {
        if (!isSimpleQueryIdentifier(entityType)) return null
        val session = activeYtdbSession()
        val internalGraph = graph as YTDBGraphInternal
        if (internalGraph.tx().isQueryMetricsEnabled()) return null
        val config = session.configuration ?: return null
        val tx = session.activeTransaction
        if (session.txSchemaState != null || tx.recordOperationsCount != 0 || tx.indexOperations.isNotEmpty() ||
            tx.isCallBackProcessingInProgress ||
            !config.getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT)
        ) return null
        val type = session.metadata.immutableSchemaSnapshot?.getClassInternal(entityType) ?: return null
        if (type.name != entityType || !type.isVertexType) return null

        return session.query("SELECT FROM `$entityType` LIMIT 1", emptyMap<String, Any>()).use { rows ->
            if (!rows.hasNext()) return@use FirstLookup(null)
            val row = rows.next()
            // Exhaustion closes the cached execution stream and plan before returning.
            check(!rows.hasNext()) { "LIMIT 1 returned more than one row" }
            FirstLookup(YTDBVertexEntity(YTDBVertexImpl(internalGraph, row.asVertex()), store))
        }
    }

    internal fun tryFirstByUniqueString(entityType: String, propertyName: String, key: String): FirstLookup? =
        lookupUniqueString(entityType, propertyName, key, probe = false)

    internal fun probeUniqueString(entityType: String, propertyName: String, key: String): FirstLookup? =
        lookupUniqueString(entityType, propertyName, key, probe = true)

    private fun lookupUniqueString(
        entityType: String,
        propertyName: String,
        key: String,
        probe: Boolean,
    ): FirstLookup? {
        // The parser decodes Unicode escapes before tokenization. Quote only simple identifiers.
        if (!isSimpleQueryIdentifier(entityType) || !isSimpleQueryIdentifier(propertyName)) return null
        val session = activeYtdbSession()
        val config = session.configuration ?: return null
        if (session.txSchemaState != null) {
            uniqueStringEligibility = null
            return null
        }
        val transaction = session.activeTransaction
        if (probe && (transaction.recordOperationsCount != 0 || transaction.indexOperations.isNotEmpty())) return null
        if (transaction.isCallBackProcessingInProgress ||
            !config.getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_POLYMORPHIC_BY_DEFAULT) ||
            !config.getValueAsBoolean(GlobalConfiguration.QUERY_GREMLIN_TO_MATCH_TRANSLATOR_ENABLED)
        ) return null
        if (!hasUniqueStringEligibility(session, transaction, entityType, propertyName)) return null

        val sql = "SELECT FROM `$entityType` WHERE `$propertyName` = :key LIMIT ${if (probe) 2 else 1}"
        val statement = SQLEngine.parse(sql, session) as SQLSelectStatement
        val context = BasicCommandContext().apply {
            setDatabaseSession(session)
            setInputParameters(mapOf("key" to key))
        }
        val plan = statement.createExecutionPlan(context, false)
        if (!plan.hasTopLevelIndexFetch()) {
            plan.close()
            return null
        }

        // The index step processes pending writes. Own the cursor so startup failures do not
        // roll back the transaction and iteration failures do not leave a stream in the result cache.
        val results = try {
            LocalResultSet(session, plan)
        } catch (failure: Throwable) {
            AutoCloseable(plan::close).use { throw failure }
        }
        return results.use { rows ->
            rows.addLifecycleListener(session)
            session.queryStarted(rows.queryId, rows)
            if (!rows.hasNext()) return@use FirstLookup(null)
            val first = rows.next().asVertex()
            if (probe && rows.hasNext()) {
                // Read the second row so that a read failure reaches the caller.
                rows.next()
                return@use null
            }
            FirstLookup(YTDBVertexEntity(YTDBVertexImpl(graph as YTDBGraphInternal, first), store))
        }
    }

    private class UniqueStringEligibility(
        val transaction: FrontendTransactionImpl,
        val schema: ImmutableSchema,
        val entityType: String,
        val propertyName: String,
        val owner: String,
        val index: IndexUnique,
        val engine: EngineSnapshot,
    )

    private fun hasUniqueStringEligibility(
        session: DatabaseSessionEmbedded,
        transaction: FrontendTransactionImpl,
        entityType: String,
        propertyName: String,
    ): Boolean {
        val saved = uniqueStringEligibility
        uniqueStringEligibility = null
        val schema = session.metadata.immutableSchemaSnapshot ?: return false
        if (saved != null && saved.transaction === transaction && saved.schema === schema &&
            saved.entityType == entityType && saved.propertyName == propertyName
        ) {
            // Wait on the same index read lock the scan can encounter. No lock survives this call.
            if (saved.index.isAutomatic && canReuseEligibility(session, saved)) {
                uniqueStringEligibility = saved
                return true
            }
        }

        // A writer can publish a new view while the reader waits on the saved index.
        if (session.txSchemaState != null) return false
        val currentSchema = if (saved == null) schema else session.metadata.immutableSchemaSnapshot ?: return false
        return scanUniqueStringEligibility(session, transaction, currentSchema, entityType, propertyName)
    }

    internal fun scanUniqueStringEligibility(
        session: DatabaseSessionEmbedded,
        transaction: FrontendTransactionImpl,
        currentSchema: ImmutableSchema,
        entityType: String,
        propertyName: String,
    ): Boolean {
        val entityClass = currentSchema.getClassInternal(entityType) ?: return false
        val property = uniqueStringProperty(entityClass, entityType, propertyName) ?: return false
        for (index in entityClass.getInvolvedIndexesInternal(session, propertyName)) {
            val definition = eligibleDefinition(index, propertyName, property) ?: continue
            // The scan found this instance in the involved buckets. Missing seed proof does
            // not change the successful scan's decision.
            if (index.javaClass == IndexUnique::class.java && definition.javaClass == PropertyIndexDefinition::class.java) {
                val unique = index as IndexUnique
                val owner = definition.className
                val engine = unique.engineSnapshot()
                if (owner != null && entityClass.isSubClassOf(owner) &&
                    hasLiveEngine(session, unique, engine) && session.txSchemaState == null &&
                    session.metadata.immutableSchemaSnapshot === currentSchema
                ) {
                    uniqueStringEligibility =
                        UniqueStringEligibility(transaction, currentSchema, entityType, propertyName, owner, unique, engine)
                }
            }
            return true
        }
        return false
    }

    private fun canReuseEligibility(session: DatabaseSessionEmbedded, saved: UniqueStringEligibility): Boolean {
        val entityClass = saved.schema.getClassInternal(saved.entityType) ?: return false
        val property = uniqueStringProperty(entityClass, saved.entityType, saved.propertyName) ?: return false
        val definition = eligibleDefinition(saved.index, saved.propertyName, property) ?: return false
        val manager = session.sharedContext.indexManager
        return definition.javaClass == PropertyIndexDefinition::class.java && definition.className == saved.owner &&
            entityClass.isSubClassOf(saved.owner) &&
            manager.isRegisteredForProperty(session, saved.owner, saved.propertyName, saved.index) &&
            hasLiveEngine(session, saved.index, saved.engine) && session.txSchemaState == null &&
            session.metadata.immutableSchemaSnapshot === saved.schema
    }

    private fun uniqueStringProperty(
        entityClass: SchemaClassInternal,
        entityType: String,
        propertyName: String,
    ): SchemaProperty? {
        if (!entityClass.isVertexType || entityClass.name != entityType) return null
        return entityClass.getProperty(propertyName)?.takeIf { it.type == PropertyType.STRING }
    }

    private fun eligibleDefinition(index: Index, propertyName: String, property: SchemaProperty): PropertyIndexDefinition? {
        val definition = index.definition
        return if (index.isUnique && !index.isRebuilding && index.indexId >= 0 && index.canBeUsedInEqualityOperators() &&
            definition is PropertyIndexDefinition && definition.properties.singleOrNull() == propertyName &&
            definition.collate == property.collate
        ) definition else null
    }

    private fun hasLiveEngine(session: DatabaseSessionEmbedded, index: IndexUnique, engine: EngineSnapshot): Boolean {
        val id = engine.engineIdentifier()
        val reference = engine.engineReference() ?: return false
        if (id < 0 || session.sharedContext.indexManager.getIndex(session, index.name) !== index) return false
        // An unavailable engine cannot prove reuse, but does not decide scan eligibility.
        val storage = session.storage
        if (storage.status != Storage.STATUS.OPEN) return false
        val liveEngine = try {
            storage.getIndexEngine(id)
        } catch (_: InvalidIndexEngineIdException) {
            return false
        }
        // Only slot resolution can report absence. Do not catch failures reading a live reference.
        val live = liveEngine.engineReference
        val current = index.engineSnapshot()
        return storage.status == Storage.STATUS.OPEN && live === reference &&
            current.engineIdentifier() == id && current.engineReference() === reference
    }

    private fun isSimpleQueryIdentifier(name: String): Boolean = name.isNotEmpty() && name.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_'
    }

    override fun getEntityTypes(): List<String> {
        return activeYtdbSession().schema.classes
            .filter { it.isVertexType && it.name != Vertex.CLASS_NAME }
            .map { it.name }
    }

    override fun getAll(entityType: String, polymorphic: Boolean): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(entityType, getStore(), GremlinBlock.All, polymorphic)
    }

    override fun getSingletonIterable(entity: Entity): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.single(getStore(), entity.id)
    }

    override fun find(
        entityType: String,
        propertyName: String,
        value: Comparable<*>,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(entityType, getStore(), GremlinBlock.PropEqual(propertyName, value), polymorphic)
    }

    override fun find(
        entityType: String,
        propertyName: String,
        minValue: Comparable<*>,
        maxValue: Comparable<*>,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(
            entityType,
            getStore(),
            GremlinBlock.PropInRange(propertyName, minValue, maxValue),
            polymorphic
        )
    }

    override fun findContaining(
        entityType: String,
        propertyName: String,
        value: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(
            entityType,
            getStore(),
            GremlinBlock.MatchStringProp(
                propertyName,
                StringCompare.Substring,
                value,
                isCollection = false
            ),
            polymorphic
        )
    }

    override fun findStartingWith(
        entityType: String,
        propertyName: String,
        value: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(
            entityType,
            getStore(),
            GremlinBlock.MatchStringProp(
                propertyName,
                StringCompare.Prefix,
                value,
                isCollection = false
            ),
            polymorphic
        )
    }

    override fun findIds(entityType: String, minValue: Long, maxValue: Long, polymorphic: Boolean): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(
            entityType,
            getStore(),
            GremlinBlock.PropInRange(LOCAL_ENTITY_ID_PROPERTY_NAME, minValue, maxValue),
            polymorphic
        )
    }

    override fun findWithProp(entityType: String, propertyName: String, polymorphic: Boolean): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(entityType, getStore(), GremlinBlock.PropNotNull(propertyName), polymorphic)
    }

    override fun findWithPropSortedByValue(
        entityType: String,
        propertyName: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.query(
            getStore(),
            GremlinQuery.all
                .then(GremlinBlock.HasLabel(entityType))
                .then(GremlinBlock.PropNotNull(propertyName))
                // todo: move SortBy out of Condition
                .then(GremlinBlock.Sort(GremlinBlock.Sort.ByProp(propertyName), SortDirection.ASC)),
            polymorphic
        )
    }

    override fun findWithBlob(entityType: String, blobName: String, polymorphic: Boolean): YTDBEntityIterable {
        return findWithProp(entityType, blobName, polymorphic)
    }

    override fun findLinks(
        entityType: String,
        entityId: YTDBEntityId,
        linkName: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.query(
            getStore(),
            GremlinQuery
                .ByIds(listOf(entityId.asOId()), entityId.resolveTypeName(this))
                .then(GremlinBlock.InLink(linkName))
                .then(GremlinBlock.HasLabel(entityType)),
            polymorphic
        )
    }

    override fun findLinks(
        entityType: String,
        entity: Entity,
        linkName: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        return findLinks(entityType, entity.id as YTDBEntityId, linkName, polymorphic)
    }

    override fun findLinksUntyped(
        entity: Entity,
        linkName: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.query(
            getStore(),
            GremlinQuery
                .ByIds(listOf((entity.id as YTDBEntityId).asOId()), (entity.id as YTDBEntityId).resolveTypeName(this))
                .then(GremlinBlock.InLink(linkName)),
            polymorphic
        )
    }

    override fun findLinks(
        entityType: String,
        entities: EntityIterable,
        linkName: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        // Normalise the operand before the identity guard, for the same reasons as
        // YTDBEntityIterableImpl.operand(): wrappers expose their query form only through unwrap(),
        // and a wrapper around EMPTY is not identical to EMPTY. This method has no access to that
        // private helper, so it unwraps locally. This is the one findLinks overload reachable from the
        // public session API (SessionQueryMixin forwards `entities` unchanged).
        val operand = entities.unwrap()
        return if (operand === YTDBEntityIterable.EMPTY) YTDBEntityIterable.EMPTY
        else YTDBEntityIterable.query(
            getStore(),
            operand.asYTDBIterable().query
                .then(GremlinBlock.InLink(linkName))
                .then(GremlinBlock.HasLabel(entityType)),
            polymorphic
        )
    }

    override fun findWithLinks(entityType: String, linkName: String, polymorphic: Boolean): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(entityType, getStore(), GremlinBlock.HasLink(linkName), polymorphic)
    }

    override fun findWithLinks(
        entityType: String,
        linkName: String,
        oppositeEntityType: String,
        oppositeLinkName: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.where(entityType, getStore(), GremlinBlock.HasLink(linkName), polymorphic)
    }

    override fun sort(
        entityType: String,
        propertyName: String,
        ascending: Boolean,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.query(
            getStore(),
            GremlinQuery.all
                .then(GremlinBlock.HasLabel(entityType))
                .then(
                    GremlinBlock.Sort(
                        GremlinBlock.Sort.ByProp(propertyName),
                        if (ascending) SortDirection.ASC else SortDirection.DESC
                    )
                ),
            polymorphic
        )
    }

    override fun sort(
        entityType: String,
        propertyName: String,
        rightOrder: EntityIterable,
        ascending: Boolean,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return if (rightOrder === YTDBEntityIterable.EMPTY) YTDBEntityIterable.EMPTY
        else YTDBEntityIterableImpl(
            getStore(),
            rightOrder.asYTDBIterable().query
                .then(
                    GremlinBlock.Sort(
                        GremlinBlock.Sort.ByProp(propertyName),
                        if (ascending) SortDirection.ASC else SortDirection.DESC
                    )
                ),
            polymorphic,
            (rightOrder.unwrap() as? YTDBEntityIterableImpl)?.linkTargets ?: emptyMap()
        )
    }

    fun sortLinked(
        entityType: String,
        linkName: String,
        propertyName: String,
        ascending: Boolean,
        polymorphic: Boolean = true
    ): EntityIterable {
        requireActiveTransaction()
        return YTDBEntityIterable.query(
            getStore(),
            GremlinQuery.all
                .then(GremlinBlock.HasLabel(entityType))
                .then(
                    GremlinBlock.Sort(
                        GremlinBlock.Sort.ByLinked(linkName, propertyName),
                        if (ascending) SortDirection.ASC else SortDirection.DESC
                    )
                ),
            polymorphic
        )
    }

    fun sortLinked(
        entityType: String,
        linkName: String,
        propertyName: String,
        rightOrder: EntityIterable,
        ascending: Boolean,
        polymorphic: Boolean = true
    ): EntityIterable {
        requireActiveTransaction()
        return if (rightOrder === YTDBEntityIterable.EMPTY) YTDBEntityIterable.EMPTY
        else YTDBEntityIterableImpl(
            getStore(),
            rightOrder.asYTDBIterable().query
                .then(
                    GremlinBlock.Sort(
                        GremlinBlock.Sort.ByLinked(linkName, propertyName),
                        if (ascending) SortDirection.ASC else SortDirection.DESC
                    )
                ),
            polymorphic,
            (rightOrder.unwrap() as? YTDBEntityIterableImpl)?.linkTargets ?: emptyMap()
        )
    }

    override fun sortLinks(
        entityType: String,
        sortedLinks: EntityIterable,
        isMultiple: Boolean,
        linkName: String,
        rightOrder: EntityIterable,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        return if (rightOrder === YTDBEntityIterable.EMPTY || sortedLinks === YTDBEntityIterable.EMPTY)
            YTDBEntityIterable.EMPTY
        else YTDBEntityIterable.query(
            getStore(),
            sortedLinks.asYTDBIterable().query
                .then(GremlinBlock.InLink(linkName))
                .intersect(rightOrder.asYTDBIterable().query)
                .then(GremlinBlock.HasLabel(entityType)),
            polymorphic
        )
    }

    override fun sortLinks(
        entityType: String,
        sortedLinks: EntityIterable,
        isMultiple: Boolean,
        linkName: String,
        rightOrder: EntityIterable,
        oppositeEntityType: String,
        oppositeLinkName: String,
        polymorphic: Boolean
    ): YTDBEntityIterable {
        requireActiveTransaction()
        // todo: check if we need this
        // Not sure about skipping oppositeEntityType and oppositeLinkName values
        return if (rightOrder === YTDBEntityIterable.EMPTY || sortedLinks === YTDBEntityIterable.EMPTY)
            YTDBEntityIterable.EMPTY
        else YTDBEntityIterable.query(
            getStore(),
            sortedLinks.asYTDBIterable().query
                .then(GremlinBlock.InLink(linkName))
                .intersect(rightOrder.asYTDBIterable().query)
                .then(GremlinBlock.HasLabel(entityType)),
            polymorphic
        )
    }

    @Deprecated("Deprecated in Java")
    override fun mergeSorted(
        sorted: List<EntityIterable>,
        comparator: Comparator<Entity>
    ): EntityIterable {
        throw UnsupportedOperationException("Not implemented")
    }

    override fun mergeSorted(
        sorted: List<EntityIterable>,
        valueGetter: ComparableGetter,
        comparator: Comparator<Comparable<Any>>
    ): EntityIterable {
        throw UnsupportedOperationException("Not implemented")
    }

    override fun toEntityId(representation: String): EntityId {
        // Parse-only, matching the classic Xodus contract: parse "<typeId>-<localId>" into a logical
        // PersistentEntityId without touching the database. No active transaction is required (a pure
        // parse needs none). Resolution to a RIDEntityId, when needed, happens explicitly via the
        // store (resolveEntityIdOrNull / resolveEntityId). Malformed input throws IllegalArgumentException
        // (or its subclass NumberFormatException), same family as before and classic-Xodus parity.
        return PersistentEntityId.toEntityId(representation)
    }

    override fun getSequence(sequenceName: String): Sequence {
        return getSequence(sequenceName, -1)
    }

    override fun getSequence(sequenceName: String, initialValue: Long): Sequence {
        val session = activeYtdbSession()
        // make sure the OSequence created
        schemaBuddy.getOrCreateSequence(session, sequenceName, initialValue)
        return YTDBSequence(session, sequenceName, store)
    }

    override fun getOSequence(sequenceName: String): DBSequence {
        return schemaBuddy.getSequence(activeYtdbSession(), sequenceName)
    }

    override fun getSequenceNextValue(sequenceName: String): Long {
        val session = activeYtdbSession()
        return schemaBuddy.getSequence(session, sequenceName).next(session)
    }

    override fun updateOSequence(sequenceName: String, currentValue: Long) {
        return schemaBuddy.updateSequence(activeYtdbSession(), sequenceName, currentValue)
    }

    override fun renameOClass(oldName: String, newName: String) {
        // The DDL joins this transaction (XD-1283 site 6), so a readonly transaction must not
        // carry it - and nothing below this point would object: neither commit() nor
        // isIdempotent() (which short-circuits on readOnly) inspects the schema state, so a
        // readonly transaction would either apply the schema change on commit or drop it
        // without a trace on abort. Both are wrong; reject it here instead.
        requireActiveWritableTransaction()
        schemaBuddy.renameOClass(activeYtdbSession(), oldName, newName)
    }

    override fun deleteOClass(entityTypeName: String) {
        requireActiveWritableTransaction()
        schemaBuddy.deleteOClass(activeYtdbSession(), entityTypeName)
    }

    override fun getOrCreateEdgeClass(
        linkName: String,
        outClassName: String,
        inClassName: String
    ): SchemaClass {
        val label = store.declaredLinks.label(outClassName, linkName)
        if (label != YTDBVertexEntity.edgeClassName(linkName)) {
            return activeYtdbSession().schema.getClass(label)
                ?: throw IllegalStateException("Declared edge class $label does not exist")
        }
        return schemaBuddy.getOrCreateEdgeClass(activeYtdbSession(), linkName, outClassName, inClassName)
    }

    override fun setQueryCancellingPolicy(policy: QueryCancellingPolicy?) {
        // MIGRATION: Xodus supported arbitrary QueryCancellingPolicy implementations (e.g.
        // PersistentUserJobCancellationPolicy). YouTrackDB only supports YTDBQueryCancellingPolicy.
        // Non-compatible policies are silently ignored rather than crashing.
        this.queryCancellingPolicy = policy as? YTDBQueryCancellingPolicy
    }

    override fun getQueryCancellingPolicy() = this.queryCancellingPolicy

    override fun resolveEntityIdOrNull(typeId: Int, localId: Long): RIDEntityId? {
        return schemaBuddy.resolveEntityIdOrNull(activeYtdbSession(), typeId, localId)
    }

    override fun getTypeId(entityType: String): Int {
        return schemaBuddy.getTypeId(activeYtdbSession(), entityType)
    }

    override fun getType(entityTypeId: Int): String {
        return schemaBuddy.getType(activeYtdbSession(), entityTypeId)
    }

    override fun getUserObject(key: Any): Any? {
        synchronized(userObjects) {
            return userObjects[key]
        }
    }

    override fun setUserObject(key: Any, value: Any) {
        synchronized(userObjects) {
            userObjects[key] = value
        }
    }

    private fun clearUserObjects() {
        synchronized(userObjects) {
            userObjects.clear()
        }
    }

}
