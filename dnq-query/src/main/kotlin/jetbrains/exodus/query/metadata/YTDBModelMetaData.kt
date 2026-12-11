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
package jetbrains.exodus.query.metadata

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.entitystore.youtrackdb.YTDBDatabaseProvider
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddy
import jetbrains.exodus.entitystore.youtrackdb.YTDBSchemaBuddyImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity

internal data class InheritedScalarDeclaration(val key: String, val owner: String, val primitiveTypeName: String)

internal data class StartupIndexDeclarations(
    val inherited: Map<String, InheritedScalarDeclaration>,
    val scalars: Map<String, Set<String>>,
    val inheritedNonUnique: Map<String, Map<String, InheritedScalarDeclaration>> = emptyMap(),
    val inheritedUniqueOrigins: Map<Index, InheritedScalarDeclaration> = emptyMap(),
    val twoHopParents: Map<String, String> = emptyMap(),
    val deep: DeepScalarDeclarations? = null,
    val firstUseBeforeIndices: (() -> Unit)? = null
)

internal data class DeepScalarDeclarations(
    val origins: Map<String, Map<String, InheritedScalarDeclaration>>,
    val parents: Map<String, String?>
)

internal data class DeepScalarRequests(
    val parents: Map<String, String?>,
    val standalone: Map<DeferredIndex, InheritedScalarDeclaration>,
    val pairs: List<InheritedUniquePair>
)

internal data class TwoHopScalar(val parent: String, val declaration: InheritedScalarDeclaration)

class YTDBModelMetaData(
    private val dbProvider: YTDBDatabaseProvider,
    private val schemaBuddy: YTDBSchemaBuddy = YTDBSchemaBuddyImpl(dbProvider, autoInitialize = false)
) : ModelMetaDataImpl(), YTDBSchemaBuddy by schemaBuddy {

    private val assemblyDeclarations = ThreadLocal<StartupIndexDeclarations>()
    private var fixtureStartup = false
    private var beforeStartupIndices: (() -> Unit)? = null

    // One immutable snapshot of exact names backed by committed NOTUNIQUE indexes.
    @Volatile
    private var activeExplicitIndexes: Set<String> = emptySet()

    internal interface SchemaWorkObserver {
        fun startupIndexRequest(request: DeferredIndex, explicit: Boolean) {}
        fun originalIndexPlan(plan: IndexCreationPlan) {}
        fun build(indices: Map<String, Set<DeferredIndex>>, transactional: Boolean) {}
        fun backfill(links: Map<String, Set<String>>) {}
        fun activeName(name: String) {}
        fun associationLookup(name: String, hit: Boolean) {}
    }

    internal var schemaWorkObserver: SchemaWorkObserver? = null

    override fun reset() {
        activeExplicitIndexes = emptySet()
        super.reset()
    }

    // Full-inventory and interrupted-DDL controls use the ordinary schema path without omission.
    private constructor(
        dbProvider: YTDBDatabaseProvider,
        schemaBuddy: YTDBSchemaBuddy,
        beforeStartupIndices: (() -> Unit)?
    ) : this(dbProvider, schemaBuddy) {
        fixtureStartup = true
        this.beforeStartupIndices = beforeStartupIndices
    }

    internal fun buildModelWithIndexDeclarations(
        firstUseBeforeIndices: (() -> Unit)? = null,
        assemble: (Boolean, Boolean, Boolean) -> StartupIndexDeclarations
    ) {
        if (dbProvider.skipSchemaApplication) {
            buildModel { assemble(false, false, false) }
            return
        }
        try {
            // buildModel applies the schema on this thread after the assembly callback returns.
            buildModel {
                val collectInherited = !fixtureStartup && dbProvider.autoIndexSimpleProperties
                val collectDeep = firstUseBeforeIndices != null && collectInherited
                val declarations = assemble(!fixtureStartup, collectInherited, collectDeep)
                if (collectDeep) {
                    assemblyDeclarations.set(declarations.copy(firstUseBeforeIndices = firstUseBeforeIndices))
                } else if (declarations.inherited.isNotEmpty() || declarations.scalars.isNotEmpty() ||
                    declarations.inheritedNonUnique.isNotEmpty()
                ) {
                    assemblyDeclarations.set(declarations)
                }
            }
        } finally {
            assemblyDeclarations.remove()
        }
    }

    override fun onPrepared(entitiesMetaData: MutableCollection<EntityMetaData>) {
        activeExplicitIndexes = emptySet()
        activeExplicitIndexes = dbProvider.withSession { session ->
            /*
             * Startup schema application is transactional (XD-1283):
             * 1. one explicit transaction over the whole schema pass - pure DDL only.
             *    Sequence creation (classId sequence, per-class localEntityId sequences) is
             *    hoisted out of this transaction by the schema-buddy helpers: it runs on an
             *    independent session in a short, immediately-committed transaction, because
             *    sequence.next() self-hoists to a pooled session that can only see committed
             *    records;
             * 2. the complementary-property backfill keeps its own batched data transactions;
             * 3. index creation uses an index-mode preflight: empty owners stay in one explicit
             *    transaction and populated owners use YTDB's legacy non-transactional path
             *    (createIndex + fillIndex). The legacy tail remains until YTDB-1064 is lifted.
             */
            /*
             * EXPERIMENTAL (JT-95771): the caller may declare that this database's schema already
             * matches the model - a test opening a database seeded from a template built by the
             * same model, for instance. The whole application pass is then skipped: on a correct
             * schema it is ~4 transactions of existence checks that write nothing. The store's
             * per-database caches (class-id map) are still initialised below, because those live in
             * the JVM and must be rebuilt for every database.
             */
            if (dbProvider.skipSchemaApplication) {
                initialize(session)
                return@withSession emptySet()
            }
            val declarations = assemblyDeclarations.get()
            val scalarRequests = declarations?.scalars?.takeIf { it.isNotEmpty() && dbProvider.autoIndexSimpleProperties }
                ?.let(::SameClassScalarRequests)
            val inheritedRequests = declarations?.inheritedNonUnique?.takeIf { it.isNotEmpty() }
                ?.let(::InheritedNonUniqueRequests)
            val pairRequests = declarations?.inheritedUniqueOrigins?.takeIf { it.isNotEmpty() }
                ?.let(::InheritedUniquePairRequests)
            val additionalValidationRequests = ArrayList<DeferredIndex>()
            val result = session.withTx {
                it.applySchema(
                    entitiesMetaData,
                    // EXPERIMENTAL (JT-95771): `false` drops the automatic index of every
                    // auto-indexed simple property (~3900 of them for a full YouTrack model),
                    // which is the dominant cost of schema application, of the on-disk file count
                    // and of every subsequent database open. Unique/composite indices are
                    // unaffected, so it is a query-plan trade, for test databases only.
                    indexForEverySimpleProperty = dbProvider.autoIndexSimpleProperties,
                    applyLinkCardinality = true,
                    useBatchedSequenceAcquisition = dbProvider.useBatchedSequenceAcquisition,
                    additionalValidationRequests = additionalValidationRequests,
                    scalarRequests = scalarRequests,
                    onIndexRequest = schemaWorkObserver?.let { it::startupIndexRequest },
                    inheritedNonUniqueRequests = inheritedRequests,
                    inheritedUniquePairRequests = pairRequests
                )
            }
            session.backfillIndexedLinks(result.newIndexedLinks)
            beforeStartupIndices?.invoke()
            declarations?.firstUseBeforeIndices?.invoke()
            val deepDeclarations = declarations?.deep
            // Capture original pair candidates before partitioning automatic requests by selector.
            val deepPairs = if (deepDeclarations != null && inheritedRequests != null) {
                pairRequests?.candidates(inheritedRequests).orEmpty().filter {
                    it.declaration == deepDeclarations.origins[it.nonUnique.ownerVertexName]?.get(it.declaration.key)
                }
            } else emptyList()
            val twoHop = HashMap<DeferredIndex, TwoHopScalar>()
            if (inheritedRequests != null && !declarations?.twoHopParents.isNullOrEmpty()) {
                val parents = checkNotNull(declarations).twoHopParents
                val deepParents = declarations.deep?.parents
                inheritedRequests.automatic.entries.removeIf { (request, declaration) ->
                    val parent = parents[request.ownerVertexName] ?: return@removeIf false
                    if (parent == declaration.owner ||
                        (deepParents != null && deepParents[parent] != declaration.owner)
                    ) return@removeIf false
                    if (!inheritedRequests.isProtected(request)) twoHop[request] = TwoHopScalar(parent, declaration)
                    true
                }
            }
            val deep = if (inheritedRequests != null && deepDeclarations != null) {
                val standalone = HashMap<DeferredIndex, InheritedScalarDeclaration>()
                inheritedRequests.automatic.entries.removeIf { (request, declaration) ->
                    if (declaration != deepDeclarations.origins[request.ownerVertexName]?.get(declaration.key)) {
                        return@removeIf false
                    }
                    val grandparent = deepDeclarations.parents[request.ownerVertexName]?.let(deepDeclarations.parents::get)
                    val unique = DeferredIndex(request.ownerVertexName, request.properties, unique = true)
                    if (declaration.owner != grandparent && !inheritedRequests.isProtected(request) &&
                        unique !in result.indices[request.ownerVertexName].orEmpty()
                    ) {
                        standalone[request] = declaration
                    }
                    true
                }
                DeepScalarRequests(deepDeclarations.parents, standalone, deepPairs)
            } else null
            val inheritedCandidates = inheritedRequests?.takeIf { it.hasCandidates() }
            val pairs = inheritedCandidates?.let { pairRequests?.candidates(it) }.orEmpty()
            val (plan, bound) = session.withTx {
                val omissionCheck = declarations?.takeIf {
                    it.inherited.isNotEmpty() || it.scalars.isNotEmpty() || inheritedCandidates != null || twoHop.isNotEmpty() || deep != null
                }?.let {
                    StartupIndexOmissionCheck(
                        trackNonUnique = inheritedCandidates != null || twoHop.isNotEmpty() || deep != null,
                        trackPairs = pairs.isNotEmpty() || !deep?.pairs.isNullOrEmpty()
                    )
                }
                val explicit = it.validateInstalledStartupIndexes(
                    result.indices, additionalValidationRequests, omissionCheck, result.explicitIndexes, result.declarationOnlyNames
                )
                val indexPlan = it.planStartupIndices(
                    entitiesMetaData, result, additionalValidationRequests, declarations, scalarRequests, omissionCheck,
                    inheritedCandidates, pairs, twoHop, deep
                )
                it.buildIndexes(indexPlan.transactional, transactional = true)
                indexPlan to explicit
            }
            // YTDB-1064 rejects only the populated-owner subset. It must be applied after
            // the transactional subset, because non-transactional DDL does not engage the
            // metadata write mutex.
            if (plan.nonTransactional.isNotEmpty()) {
                session.buildIndexes(plan.nonTransactional, transactional = false)
            }
            initialize(session)
            session.verifyActiveExplicitIndexes(bound).also { names ->
                schemaWorkObserver?.let { observer -> names.forEach(observer::activeName) }
            }
        }
    }

    private fun DatabaseSessionEmbedded.buildIndexes(
        indices: Map<String, Set<DeferredIndex>>, transactional: Boolean
    ) {
        schemaWorkObserver?.build(indices, transactional)
        if (transactional) applyIndices(indices) else applyIndicesNonTx(indices)
    }

    private fun DatabaseSessionEmbedded.backfillIndexedLinks(links: Map<String, Set<String>>) {
        if (links.isNotEmpty()) schemaWorkObserver?.backfill(links)
        initializeComplementaryPropertiesForNewIndexedLinks(links)
    }

    internal fun checkAssociationIndexes(result: SchemaApplicationResult, active: Set<String>) {
        if (active.isEmpty()) return
        for (indices in result.indices.values) for (request in indices) {
            val name = request.indexName
            val hit = name in active
            schemaWorkObserver?.associationLookup(name, hit)
            // Modeled associations emit UNIQUE requests. Active explicit backing is NOTUNIQUE.
            check(!hit || !request.unique) {
                "Association index '$name' requests UNIQUE but active explicit backing is NOTUNIQUE"
            }
        }
    }

    internal fun DatabaseSessionEmbedded.planStartupIndices(
        entities: Collection<EntityMetaData>,
        original: SchemaApplicationResult,
        alternateOrders: List<DeferredIndex>,
        declarations: StartupIndexDeclarations?,
        scalarRequests: SameClassScalarRequests?,
        check: StartupIndexOmissionCheck?,
        inheritedRequests: InheritedNonUniqueRequests? = null,
        pairs: List<InheritedUniquePair> = emptyList(),
        twoHop: Map<DeferredIndex, TwoHopScalar> = emptyMap(),
        deep: DeepScalarRequests? = null
    ): IndexCreationPlan {
        val plan = planIndexCreation(original, dbProvider.allowNonTransactionalIndexFallback)
        schemaWorkObserver?.originalIndexPlan(plan)
        if (declarations == null || check == null || check.uncertain) return plan
        val pairProbes = buildSet {
            for (pair in (if (deep == null) pairs else pairs + deep.pairs)) {
                for (request in listOf(pair.nonUnique, pair.unique, pair.backing)) {
                    add(request.indexName.lowercase(java.util.Locale.ROOT))
                }
            }
            deep?.standalone?.forEach { (request, declaration) ->
                add(request.indexName.lowercase(java.util.Locale.ROOT))
                add(declaration.nonUniqueIndex(declaration.owner).indexName.lowercase(java.util.Locale.ROOT))
            }
        }
        val requestsByName = groupStartupRequests(
            original, alternateOrders, inheritedRequests, check, pairProbes
        ) ?: return plan
        val batch = StartupIndexBatch(this, check)
        val sameClassOmissions = if (scalarRequests == null) emptySet()
            else omittedSameClassScalarIndices(scalarRequests, batch, check) ?: return plan
        val inheritedOmissions = if (declarations.inherited.isEmpty()) emptySet() else
            omittedInheritedScalarIndices(entities, original, requestsByName, batch, check, declarations.inherited)
                ?: return plan
        val nonUniqueOmissions = if (inheritedRequests == null) emptySet() else
            omittedInheritedNonUniqueIndices(original, plan, inheritedRequests, batch, check, sameClassOmissions)
                ?: return plan
        val priorOmissions = sameClassOmissions + inheritedOmissions + nonUniqueOmissions
        val pairOmissions = if (pairs.isEmpty()) emptySet() else
            omittedInheritedUniquePairs(original, plan, pairs, batch, check, priorOmissions) ?: return plan
        val twoHopOmissions = if (twoHop.isEmpty()) emptySet() else
            omittedTwoHopNonUniqueIndices(original, plan, twoHop, batch, check, priorOmissions, pairOmissions)
                ?: return plan
        val deepOmissions = if (deep == null || (deep.standalone.isEmpty() && deep.pairs.isEmpty())) emptySet()
            else omittedDeepScalarIndices(original, plan, deep, batch, check, priorOmissions + pairOmissions + twoHopOmissions) ?: return plan
        if (priorOmissions.isEmpty() && pairOmissions.isEmpty() && twoHopOmissions.isEmpty() && deepOmissions.isEmpty()) return plan

        // Filter routed work in place of regrouping it, so retained builds keep their order.
        fun withoutOmissions(indices: Map<String, Set<DeferredIndex>>) = buildMap {
            for ((owner, pending) in indices) {
                val retained = pending.filterNot {
                    it in priorOmissions || it in pairOmissions || it in twoHopOmissions || it in deepOmissions
                }.toSet()
                if (retained.isNotEmpty()) put(owner, retained)
            }
        }
        return IndexCreationPlan(withoutOmissions(plan.transactional), withoutOmissions(plan.nonTransactional))
    }

    override fun onAddAssociation(entityMetaData: EntityMetaData, association: AssociationEndMetaData) {
        applyAssociations(listOf(ModelMetaDataImpl.AddedAssociation(entityMetaData, association)))
    }

    /**
     * The batched counterpart of [onAddAssociation] (XD-1283 performance): every association added
     * inside a `ModelMetaDataImpl.batchAssociations` scope is applied by ONE call, hence one session,
     * one transaction and one commit for the whole delta.
     *
     * This is what makes runtime registration affordable at scale. A single association's DDL is
     * cheap in itself, but the transaction around it is not: YouTrackDB seeds a transaction-local
     * schema copy by re-parsing the whole committed schema (`SchemaShared.copyForTx`), re-parses it
     * again when promoting the copy at commit, and rebuilds the immutable schema snapshot on every
     * schema write - all of it proportional to the total schema size, not to the size of the change.
     * Paying that per association is what dominates a client that registers hundreds of links after
     * startup; paying it once per batch does not.
     */
    override fun onAddAssociations(associations: List<ModelMetaDataImpl.AddedAssociation>) {
        applyAssociations(associations)
    }

    private fun applyAssociations(associations: List<ModelMetaDataImpl.AddedAssociation>) {
        if (associations.isEmpty()) {
            return
        }
        /*
         * Runtime association-add is transactional (XD-1283). No session parameter reaches
         * this callback, so the DDL always runs on a separate session; combining it with
         * rename/deleteOClass DDL in one business transaction is declared unsupported (AD11)
         * and fails loudly with MetadataWriteMutex's same-thread IllegalStateException.
         *
         * Index creation uses the same preflight as startup: empty owners remain transactional,
         * while populated owners are applied by the legacy non-transactional tail after the
         * transactional DDL/index transaction (or after backfill). The legacy tail remains until
         * YTDB-1064 is lifted.
         */
        /*
         * EXPERIMENTAL (JT-95771), see YTDBDatabaseParams.skipSchemaApplication: the caller has
         * declared this database's schema already matches the model, so an association whose ends
         * and indices are already there needs no DDL pass. The in-JVM model has been updated by
         * ModelMetaDataImpl before this hook runs, which is the part that must always happen.
         */
        if (dbProvider.skipSchemaApplication) return
        val active = activeExplicitIndexes
        dbProvider.withSession { session ->
            val (result, nonTransactionalAfterDdl) = session.withTx { sessionToWork ->
                /*
                 * The whole delta's DDL goes into this one transaction; the deferred indices of all
                 * of it are merged and created once, after the last link exists, so an index over a
                 * link added later in the same batch is still covered.
                 */
                val schemaApplicationResult = associations.map { added ->
                    sessionToWork.addAssociation(added.entityMetaData, added.association)
                }.merged()
                checkAssociationIndexes(schemaApplicationResult, active)
                if (schemaApplicationResult.newIndexedLinks.isEmpty()) {
                    // Plan after the indexExists checks. Empty owners remain atomic with the DDL;
                    // populated owners are deferred until after this transaction commits.
                    val indexPlan = sessionToWork.planIndexCreation(
                        schemaApplicationResult,
                        dbProvider.allowNonTransactionalIndexFallback
                    )
                    sessionToWork.buildIndexes(indexPlan.transactional, transactional = true)
                    schemaApplicationResult to indexPlan.nonTransactional
                } else {
                    schemaApplicationResult to emptyMap()
                }
            }
            if (result.newIndexedLinks.isNotEmpty()) {
                // backfill keeps its own batched transactions between the DDL and index phases
                session.backfillIndexedLinks(result.newIndexedLinks)
            }
            when {
                result.newIndexedLinks.isNotEmpty() -> {
                    // The backfill may have populated an owner, so plan against its current
                    // committed state in the final transaction before applying the safe subset.
                    val indexPlan = session.withTx {
                        val plan = it.planIndexCreation(
                            result,
                            dbProvider.allowNonTransactionalIndexFallback
                        )
                        it.buildIndexes(plan.transactional, transactional = true)
                        plan
                    }
                    if (indexPlan.nonTransactional.isNotEmpty()) {
                        session.buildIndexes(indexPlan.nonTransactional, transactional = false)
                    }
                }
                nonTransactionalAfterDdl.isNotEmpty() ->
                    session.buildIndexes(nonTransactionalAfterDdl, transactional = false)
                // else: every index was created inside the DDL transaction above
            }
        }
    }

    override fun onRemoveAssociation(sourceTypeName: String, targetTypeName: String, associationName: String) {
        /*
         * Documented exception to the transactional-schema contract (XD-1283): association
         * removal stays on the legacy non-tx path (side session, no explicit transaction) -
         * YTDB 0.5.0-dev-2026-07-29 forbids dropProperty under ANY active transaction
         * (SchemaClassEmbedded.java:473/493, no tx-local exemption), unlike
         * createProperty/dropClass/setName which are in-tx-supported. To be lifted when YTDB
         * supports in-tx dropProperty.
         *
         * !! KNOWN HAZARD, ACCEPTED AS TEMPORARY (XD-1283, user decision 2026-07-30) !!
         * A non-transactional schema write takes NO metadata write mutex (MetadataWriteMutex is
         * engaged only by a transaction's first schema write; the gap is acknowledged upstream at
         * IndexManagerEmbedded.java:1762-1764). If this call overlaps ANY transaction that has
         * already written schema - a startup schema pass, an association add, an ad-hoc edge
         * class, a rename/drop riding a business transaction - that transaction's commit promotes
         * a schema copy frozen before this write and clobbers it. Measured on
         * 0.5.0-dev-2026-07-29: overlapping classes = this removal is silently and durably
         * reverted (the dropped property comes back), disjoint classes = silent loss PLUS a
         * storage error state, and a file-based database that can no longer be opened
         * ("NullPointerException ... globalRef is null"). Neither side raises anything; commit()
         * returns normally. A non-tx write that completes BEFORE the transaction's first schema
         * write is safe - the hazard window opens at that first write, not at transaction start.
         *
         * There is no DNQ-side guard here: this callback receives no session, so it cannot even
         * see whether a schema transaction is open. The exposure ends when YTDB supports in-tx
         * dropProperty and this path becomes transactional (upstream ticket needed) - or if
         * upstream makes non-tx DDL engage the mutex.
         */
        dbProvider.withSession { session ->
            session.removeAssociation(sourceTypeName, targetTypeName, associationName)
        }
    }

    override fun getOrCreateEdgeClass(
        session: DatabaseSessionEmbedded,
        linkName: String,
        outClassName: String,
        inClassName: String
    ): SchemaClass {
        /**
         * It is enough to check the existence of the edge class.
         * We reuse the same edge class for all the links with the same name.
         */
        val edgeClassName = YTDBVertexEntity.edgeClassName(linkName)
        val oClass = session.schema.getClass(edgeClassName)
        if (oClass != null) {
            return oClass
        }

        val link = LinkMetadata(
            name = linkName,
            outClassName = outClassName,
            inClassName = inClassName,
            AssociationEndCardinality._0_n
        )

        /*
         * AD3 guard (XD-1283): if the caller's transaction already carries tx-local schema
         * state (site-6 rename/deleteOClass joined it), same-thread side-session DDL would
         * fail loudly at MetadataWriteMutex.engage - so the edge class (and its indices)
         * are created in the caller's transaction instead.
         *
         * This branch always uses the transactional path: the caller's transaction is open, so
         * the legacy non-tx index path is unreachable here (it
         * requires a session with no active transaction), and the same-tx-created edge class
         * is exempt from YTDB-1064 anyway.
         */
        if (session.txSchemaState != null) {
            val result =
                session.addAssociation(link, indicesContainingLink = listOf(), applyLinkCardinality = false)
            // ad-hoc edge-class paths never need the complementary-property backfill (AD8),
            // so DDL + index stay one atomic unit in the caller's transaction (AD10)
            session.applyIndices(result.indices)
            return session.schema.getClass(edgeClassName)
                ?: throw IllegalStateException("$edgeClassName not found, it must never happen")
        }

        dbProvider.withSession { sessionToWork ->
            /**
             * We do not apply link cardinality because:
             * 1. We do not have any cardinality restrictions for ad-hoc links.
             * 2. Applying the cardinality causes adding extra properties to existing vertices,
             * that in turn potentially causes OConcurrentModificationException in the original session.
             * Keep in mind that we create this edge class (and those extra properties) in a separate session.
             * So, there is an original session with the business logic that may fail if we change vertices here.
             */
            /*
             * One short immediately-committed transaction for DDL + index (XD-1283, AD10):
             * ad-hoc edge-class paths never need the complementary-property backfill (AD8),
             * and a same-tx-created class is exempt from YTDB-1064, so the edge class and its
             * indices commit atomically - a failure rolls both back for a clean retry.
             * The 1064 exemption makes the in-tx path safe here, and splitting DDL and index
             * would trade away the atomicity for nothing.
             *
             * Pre-write re-check on the side session: a pre-first-write read resolves the live
             * committed schema, so an edge class committed by a concurrent winner after the
             * caller's check is seen here and the loser short-circuits without paying the
             * metadata mutex, the tx-local schema copy and a forced schema commit. The
             * short-circuit on class existence alone is safe because the winner commits the
             * class and its indices atomically in one transaction. A winner committing
             * between this re-check and our first schema write is tolerated one level lower:
             * the initializer's check-then-create sites (createEdgeClassIfAbsent and friends)
             * catch "already exists" and re-check.
             */
            if (sessionToWork.schema.getClass(edgeClassName) == null) {
                sessionToWork.withTx {
                    val result =
                        it.addAssociation(link, indicesContainingLink = listOf(), applyLinkCardinality = false)
                    it.applyIndices(result.indices)
                }
            }
        }

        return session.schema.getClass(edgeClassName)
            ?: throw IllegalStateException("$edgeClassName not found, it must never happen")
    }
}