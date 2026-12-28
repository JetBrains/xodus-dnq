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
package kotlinx.dnq.util

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.youtrackdb.scalarFirstNativeIndexKeys
import jetbrains.exodus.entitystore.youtrackdb.withTx
import jetbrains.exodus.query.metadata.BoundPhaseIndex
import jetbrains.exodus.query.metadata.CommittedIndexView
import jetbrains.exodus.query.metadata.IndexDefinitionCheck
import jetbrains.exodus.query.metadata.IndexEntrySource
import jetbrains.exodus.query.metadata.ModelIndexDefinition
import jetbrains.exodus.query.metadata.NativeIndexComponent
import jetbrains.exodus.query.metadata.NativeIndexDefinition
import jetbrains.exodus.query.metadata.NativeIndexEntryCheck
import jetbrains.exodus.query.metadata.NativeIndexScopeCheck
import jetbrains.exodus.query.metadata.PhysicalIndexDefinition
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.COMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.INCOMPATIBLE
import jetbrains.exodus.query.metadata.PhysicalIndexStatus.UNVERIFIABLE
import jetbrains.exodus.query.metadata.PhysicalIndexView
import jetbrains.exodus.query.metadata.VerifiedIndexMembership
import jetbrains.exodus.query.metadata.buildVerifiedIndexPhase
import jetbrains.exodus.query.metadata.inPhysicalIndexView
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.lowerIndexDefinitionsForComparison
import jetbrains.exodus.query.metadata.readIndexSources
import jetbrains.exodus.query.metadata.rejection
import java.util.Collections
import java.util.concurrent.CancellationException

internal data class NativeLinkBindingRequest(
    val slot: LinkSlotId,
    val sourceClasses: Set<String>
)

/**
 * One outgoing LINKBAG verified for every checked class. The writer's selected field must
 * match the effective installed property, and its target must match the installed edge's
 * destination class. Expected fields alone cannot establish this result.
 */
internal data class VerifiedNativeLinkBinding(
    val slot: LinkSlotId,
    val checkedSourceClasses: Set<String>,
    val declaringClass: String,
    val propertyName: String,
    val edgeClass: String,
    val targetVertexClass: String
)

internal sealed interface NativeLinkBindingEvidence {
    data class Complete(val bindings: Map<IndexFieldAddress, VerifiedNativeLinkBinding>) : NativeLinkBindingEvidence

    data class Rejected(
        val address: IndexFieldAddress,
        val sourceClass: String?,
        val kind: Kind,
        val reason: String
    ) : NativeLinkBindingEvidence {
        enum class Kind { CONFLICT, UNVERIFIABLE }
    }
}

/** Bound to the plan's capture; borrows the caller's fresh transaction without scanning records. */
internal fun interface NativeLinkBindingReader {
    fun readVerified(
        session: DatabaseSessionEmbedded,
        requests: Map<IndexFieldAddress, NativeLinkBindingRequest>
    ): NativeLinkBindingEvidence
}

/**
 * Provides metadata binding for builds, and independent membership only for explicit diagnostics.
 * Diagnostic evidence includes every requested source, even when its bag is absent.
 */
internal interface NativeIndexPhaseEvidence : NativeLinkBindingReader {
    fun readMembership(
        session: DatabaseSessionEmbedded,
        requests: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
    ): CheckedIndexMembership
}

internal class CheckedIndexMembership(
    val checked: Map<IndexFieldAddress, VerifiedNativeLinkBinding>,
    val membership: VerifiedIndexMembership
)

/**
 * Inactive. The caller owns exclusive access, selection and cumulative phase requirements.
 * Both providers must be bound to the same detached capture. There is no default provider.
 */
internal class DeclarationIndexPhases(
    private val plan: DeclarationIndexPlan,
    private val expected: NativeLinkIndexAdapter,
    private val reader: NativeIndexPhaseEvidence,
    private val separatelyManagedNames: Set<String>,
    private val inspectCatalog: ((DatabaseSessionEmbedded, PhysicalIndexView, Set<String>) -> Unit)? = null,
) {
    constructor(
        capture: CompleteDeclarationCapture,
        autoIndex: Boolean,
        expectedLinks: (CompleteDeclarationCapture) -> NativeLinkIndexAdapter,
        evidence: (CompleteDeclarationCapture) -> NativeIndexPhaseEvidence,
        separatelyManagedNames: Set<String>
    ) : this(capture.planIndexes(autoIndex), expectedLinks(capture), evidence(capture), separatelyManagedNames)

    private val modeled = lowerIndexDefinitionsForComparison(plan.model)

    /** Compare only ready declarations inside an existing catalog view. The others have no definition evidence. */
    fun compareReadyNative(
        session: DatabaseSessionEmbedded,
        view: PhysicalIndexView,
        notReady: Set<ModelIndexDefinition>,
        bindingReader: NativeLinkBindingReader,
    ): List<DeclarationIndexCheck> {
        val ready = if (notReady.isEmpty()) plan else DeclarationIndexPlan(
            plan.model.copy(required = plan.model.required.filterNot { it in notReady },
                coverage = plan.model.coverage.filterNot { it.backing in notReady }),
            plan.indexLinkSlots, plan.requiredScalarKeys,
        )
        val indexes = if (notReady.isEmpty()) modeled else modeled.filterNot { it.backing in notReady }
        return DeclarationIndexComparison(session, view, indexes)
            .compare(ready, expected, bindingReader, separatelyManagedNames, exactScalarScope = true)
    }

    fun build(
        session: DatabaseSessionEmbedded,
        selected: Set<String>,
        requiredInstalled: Set<String>,
        ignoredIndexes: Set<String> = emptySet(),
        beforeCreate: (String) -> Unit = {},
    ) {
        session.buildVerifiedIndexPhase(selected, requiredInstalled, { view ->
            inspectCatalog?.invoke(session, view, ignoredIndexes)
            DeclarationIndexComparison(session, view, modeled).phase(plan, expected, reader, separatelyManagedNames)
        }, beforeCreate) { declaration, failure ->
            val fields = declaration.fields.map { it.field.databaseName }
            UniqueIndexViolationException(declaration.owner, fields.first(),
                "Duplicate key for ${declaration.owner} $fields: ${failure.key}").apply { initCause(failure) }
        }
    }

    fun verify(session: DatabaseSessionEmbedded, due: Set<String>) = build(session, emptySet(), due)

    /** Explicit integrity diagnostic. Never use as a readiness or build prerequisite. */
    fun verifyEntries(session: DatabaseSessionEmbedded, due: Set<String>) {
        check(!session.isTxActive) { "Index entry verification requires a fresh committed view" }
        if (due.isEmpty()) return
        session.withTx {
            session.inPhysicalIndexView({ throw it.rejection("catalog") }) { view ->
                inspectCatalog?.invoke(session, view, emptySet())
                val comparison = DeclarationIndexComparison(session, view, modeled)
                val indexes = comparison.phase(plan, expected, reader, separatelyManagedNames)
                    .filter { it.name in due }
                require(indexes.size == due.size) { "Unknown entry verification names: ${due - indexes.map { it.name }.toSet()}" }
                comparison.verifyEntries(indexes, reader)
            }
        }
    }
}

/** Definition evidence only, not a phase build plan or proof of its entries. */
internal data class DeclarationIndexCheck(
    val backing: ModelIndexDefinition,
    val name: String?,
    val check: IndexDefinitionCheck
)

/** Compare every backing in declaration-plan order without changing the caller's transaction. */
internal fun DatabaseSessionEmbedded.compareDeclarationIndexDefinitions(
    plan: DeclarationIndexPlan,
    expectedLinks: NativeLinkIndexAdapter,
    bindingReader: NativeLinkBindingReader,
    separatelyManagedNames: Set<String>
): List<DeclarationIndexCheck> {
    check(isTxActive) { "Declaration index comparison requires an active caller transaction" }
    // Leave link slots unresolved in the scalar lowerer; verified native fields never become its keys.
    val modeled = try {
        lowerIndexDefinitionsForComparison(plan.model)
    } catch (e: IllegalArgumentException) {
        val failure = unverifiable("Invalid declaration index plan: ${e.message}", e)
        return plan.model.required.map { DeclarationIndexCheck(it, null, failure) }
    }
    if (modeled.isEmpty()) return emptyList()
    return compareDeclarationIndexDefinitions(plan, expectedLinks, bindingReader, separatelyManagedNames, modeled)
}

private fun DatabaseSessionEmbedded.compareDeclarationIndexDefinitions(
    plan: DeclarationIndexPlan,
    expectedLinks: NativeLinkIndexAdapter,
    bindingReader: NativeLinkBindingReader,
    separatelyManagedNames: Set<String>,
    modeled: List<PhysicalIndexDefinition>,
): List<DeclarationIndexCheck> =
    inPhysicalIndexView({ failure -> modeled.map { DeclarationIndexCheck(it.backing, it.name, failure) } }) { view ->
        DeclarationIndexComparison(this, view, modeled).compare(plan, expectedLinks, bindingReader, separatelyManagedNames)
    }

private class Candidate(val modeled: PhysicalIndexDefinition) {
    val hasLinks = modeled.backing.fields.any { !it.field.isProperty }
    var native: NativeIndexDefinition? = null
    var failure: IndexDefinitionCheck? = null
    val name: String? get() = native?.name ?: modeled.name
}

private data class RequiredBinding(
    val index: Candidate,
    val request: NativeLinkBindingRequest,
    val expected: ExpectedNativeLinkField
)

private class DeclarationIndexComparison(
    private val session: DatabaseSessionEmbedded,
    private val view: PhysicalIndexView,
    modeled: List<PhysicalIndexDefinition>
) {
    private val candidates = modeled.map(::Candidate)
    private val tx = session.activeTransaction
    private val mutationVersion = tx.mutationVersion
    private var bindings: Map<IndexFieldAddress, VerifiedNativeLinkBinding> = emptyMap()

    fun phase(
        plan: DeclarationIndexPlan,
        expectedLinks: NativeLinkIndexAdapter,
        reader: NativeLinkBindingReader,
        reserved: Set<String>,
    ): List<BoundPhaseIndex> {
        resolve(plan, expectedLinks, reader, reserved)
        return candidates.map { candidate ->
            candidate.failure?.let { throw it.rejection(candidate.name ?: candidate.modeled.backing.owner) }
            BoundPhaseIndex(candidate.modeled, candidate.native)
        }
    }

    fun verifyEntries(indexes: List<BoundPhaseIndex>, reader: NativeIndexPhaseEvidence) {
        val origin = CommittedIndexView(session)
        val sources = indexes.map { index ->
            val result = index.compare(view)
            if (result.status != COMPATIBLE) throw result.rejection(index.name)
            val backing = index.modeled.backing
            val classes = when (val scope = view.nativeSourceScope(backing.owner, emptySet())) {
                is NativeIndexScopeCheck.Resolved -> scope.sourceClasses
                is NativeIndexScopeCheck.Rejected -> throw scope.check.rejection(index.name)
            }
            val fields = index.native?.components ?: backing.fields.map { NativeIndexComponent.Scalar(it) }
            IndexEntrySource(index.name, classes, fields, backing.includesNulls)
        }
        val requests = buildMap {
            for (index in indexes) {
                if (index.native == null) continue
                for (request in index.modeled.coverage) for ((position, field) in request.request.fields.withIndex()) {
                    if (field.field.isProperty) continue
                    val address = request.linkAddress(position)
                    put(address, bindings.getValue(address))
                }
            }
        }
        val membership = if (requests.isEmpty()) VerifiedIndexMembership(origin, emptyMap())
        else {
            val proof = reader.readMembership(session, requests)
            check(proof.checked == requests) { "Incomplete or different membership coverage for ${requests.keys}" }
            proof.membership
        }
        origin.requireCurrent(session)
        for ((name, entries) in session.readIndexSources(sources, membership)) {
            when (val check = view.compareEntries(name, entries)) {
                NativeIndexEntryCheck.Verified -> Unit
                is NativeIndexEntryCheck.DefinitionRejected -> throw check.check.rejection(name)
                is NativeIndexEntryCheck.Unreadable -> throw IllegalStateException("Cannot verify '$name'", check.cause)
                is NativeIndexEntryCheck.Different -> error("Incomplete or unexpected index entries for '$name': $check")
            }
        }
        origin.requireCurrent(session)
    }

    fun compare(
        plan: DeclarationIndexPlan,
        expectedLinks: NativeLinkIndexAdapter,
        bindingReader: NativeLinkBindingReader,
        reserved: Set<String>,
        exactScalarScope: Boolean = false,
    ): List<DeclarationIndexCheck> {
        resolve(plan, expectedLinks, bindingReader, reserved)
        return candidates.map { index ->
            val check = index.failure ?: when {
                index.hasLinks -> view.compareNative(checkNotNull(index.native))
                exactScalarScope -> view.compareScalarOnVertexScope(index.modeled)
                else -> view.compareScalar(index.modeled)
            }
            DeclarationIndexCheck(index.modeled.backing, index.name, check)
        }
    }

    private fun resolve(
        plan: DeclarationIndexPlan, expected: NativeLinkIndexAdapter, reader: NativeLinkBindingReader, reserved: Set<String>
    ) {
        if (candidates.any(Candidate::hasLinks)) prepareNative(plan, expected, reader)
        if (sameView()) checkNames(reserved)
        else {
            val failure = unverifiable("Native index evidence changed the caller transaction")
            for (candidate in candidates) candidate.failure = failure
        }
    }

    private fun sameView(): Boolean = session.activeTransactionOrNull === tx && tx.mutationVersion == mutationVersion

    private fun prepareNative(plan: DeclarationIndexPlan, expectedLinks: NativeLinkIndexAdapter, reader: NativeLinkBindingReader) {
        val expected = try {
            plan.planExpectedNativeIndexes(expectedLinks)
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            blockNative(unverifiable("Cannot resolve expected native fields: ${e.message}", e))
            return
        }
        if (!sameView()) return

        val requests = collectRequests(plan, expected)
        if (requests == null) {
            blockNative(unverifiable("Cannot request complete native binding evidence for the plan"))
            return
        }
        val evidence = try {
            reader.readVerified(session, Collections.unmodifiableMap(requests.mapValues { it.value.request }))
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            blockNative(unverifiable("Cannot read verified native bindings: ${e.message}", e))
            return
        }
        if (!sameView()) return
        when (evidence) {
            is NativeLinkBindingEvidence.Rejected -> {
                rejectBindings(requests, evidence)
                return
            }
            is NativeLinkBindingEvidence.Complete -> {
                verifyBindings(requests, evidence.bindings)?.let {
                    blockNative(it)
                    return
                }
                bindings = evidence.bindings
            }
        }
        for ((position, index) in candidates.withIndex()) {
            if (index.hasLinks && index.failure == null) lowerNative(index, expected[position].fields)
        }
    }

    private fun collectRequests(
        plan: DeclarationIndexPlan,
        expected: List<ExpectedNativeIndexDefinition>
    ): Map<IndexFieldAddress, RequiredBinding>? {
        val needed = LinkedHashMap<IndexFieldAddress, RequiredBinding>()
        for ((position, index) in candidates.withIndex()) {
            if (!index.hasLinks) continue
            val modeled = index.modeled
            val backing = modeled.backing
            val invalid = modeled.coverage.firstOrNull { it.request.fields != backing.fields || it.request.unique && !backing.unique }
            if (invalid != null) {
                index.failure = unverifiable("Unproved coverage for ${invalid.request.owner}")
                return null
            }
            val requestOwners = modeled.coverage.mapTo(linkedSetOf()) { it.request.owner }
            val classes = when (val scope = view.nativeSourceScope(backing.owner, requestOwners)) {
                is NativeIndexScopeCheck.Resolved -> scope.sourceClasses
                is NativeIndexScopeCheck.Rejected -> {
                    index.failure = scope.check
                    return null
                }
            }
            for (request in modeled.coverage) for ((fieldPosition, field) in expected[position].fields.withIndex()) {
                if (field !is ExpectedNativeIndexField.Link) continue
                val address = request.linkAddress(fieldPosition)
                val slot = plan.indexLinkSlots.getValue(address)
                needed[address] = RequiredBinding(index, NativeLinkBindingRequest(slot, classes), field.binding)
            }
        }
        return needed
    }

    private fun rejectBindings(requests: Map<IndexFieldAddress, RequiredBinding>, rejected: NativeLinkBindingEvidence.Rejected) {
        val requested = requests[rejected.address]
        if (requested == null || rejected.sourceClass != null && rejected.sourceClass !in requested.request.sourceClasses) {
            blockNative(unverifiable("Binding reader rejected an unrequested occurrence or class at ${rejected.address}"))
            return
        }
        val context = rejected.sourceClass?.let { " for $it" }.orEmpty()
        val detail = "Native binding at ${rejected.address}$context: ${rejected.reason}"
        requested.index.failure = if (rejected.kind == NativeLinkBindingEvidence.Rejected.Kind.CONFLICT)
            incompatible(detail) else unverifiable(detail)
        blockNative(unverifiable("Incomplete native binding evidence: $detail"))
    }

    private fun verifyBindings(
        requests: Map<IndexFieldAddress, RequiredBinding>,
        bindings: Map<IndexFieldAddress, VerifiedNativeLinkBinding>
    ): IndexDefinitionCheck? {
        val seen = HashSet<IndexFieldAddress>()
        for ((address, actual) in bindings) {
            val required = requests[address] ?: return unverifiable("Unrequested native binding at $address")
            if (!seen.add(address)) return unverifiable("Duplicate native binding at $address")
            if (actual.slot != required.request.slot) return unverifiable("Wrong registered slot in native binding at $address")
            if (required.request.sourceClasses != actual.checkedSourceClasses) return unverifiable(
                "Wrong checked source classes at $address: expected ${required.request.sourceClasses}, found ${actual.checkedSourceClasses}"
            )
            if (actual.declaringClass.isBlank() || actual.propertyName.isBlank() ||
                actual.edgeClass.isBlank() || actual.targetVertexClass.isBlank()
            ) return unverifiable("Incomplete installed field evidence at $address")
        }
        requests.keys.firstOrNull { it !in seen }?.let { return unverifiable("Missing native binding at $it") }
        for ((address, actual) in bindings) {
            val required = requests.getValue(address)
            val expected = required.expected
            if (actual.declaringClass != expected.declaringClass || actual.propertyName != expected.propertyName ||
                actual.edgeClass != expected.edgeClass || actual.targetVertexClass != expected.targetVertexClass
            ) required.index.failure = incompatible("Installed native binding at $address differs: expected $expected, found $actual")
        }
        return null
    }

    private fun lowerNative(index: Candidate, fields: List<ExpectedNativeIndexField>) {
        // Only physical lowering reorders fields; binding and duplicate attribution use declaration order.
        val components = fields.scalarFirstNativeIndexKeys { it is ExpectedNativeIndexField.Scalar }.map {
            when (it) {
                is ExpectedNativeIndexField.Scalar -> NativeIndexComponent.Scalar(it.field)
                is ExpectedNativeIndexField.Link -> with(it.binding) {
                    NativeIndexComponent.LinkBagByValue(declaringClass, propertyName, edgeClass)
                }
            }
        }
        val keys = components.map(NativeIndexComponent::property)
        val backing = index.modeled.backing
        if (keys.toSet().size != keys.size) {
            index.failure = incompatible("Repeated physical index fields on ${backing.owner}: $keys")
            return
        }
        index.native = NativeIndexDefinition(legacyIndexName(backing.owner, keys, backing.unique), backing.owner,
            components, backing.unique, backing.includesNulls)
    }

    private fun blockNative(failure: IndexDefinitionCheck) {
        for (index in candidates) if (index.hasLinks && index.failure == null) index.failure = failure
    }

    private fun checkNames(reserved: Set<String>) {
        val named = HashMap<String, Candidate>()
        for (index in candidates) {
            val name = index.name ?: continue
            val previous = named.putIfAbsent(name, index)
            if (previous != null) {
                val collision = incompatible("Conflicting planned index name '$name'")
                previous.failure = collision
                index.failure = collision
            } else if (name in reserved) {
                index.failure = incompatible("Planned index '$name' conflicts with a separately managed index name")
            }
        }
    }
}

private fun unverifiable(detail: String, cause: RuntimeException? = null) = IndexDefinitionCheck(UNVERIFIABLE, detail, cause)
private fun incompatible(detail: String) = IndexDefinitionCheck(INCOMPATIBLE, detail)
