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

import com.jetbrains.youtrackdb.internal.core.collate.CaseInsensitiveCollate
import com.jetbrains.youtrackdb.internal.core.collate.DefaultCollate
import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.index.CompositeIndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.Index
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinition
import com.jetbrains.youtrackdb.internal.core.index.IndexDefinitionFactory
import com.jetbrains.youtrackdb.internal.core.index.IndexManagerAbstract
import com.jetbrains.youtrackdb.internal.core.index.Indexes
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaClassImpl
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import java.util.concurrent.CancellationException

/** Catalog and scope operations used by one comparison view. */
internal interface PhysicalIndexReads {
    fun roster(manager: IndexManagerAbstract, session: DatabaseSessionEmbedded): Collection<Index> =
        manager.getIndexes(session)

    fun owner(schema: Schema, name: String): SchemaClass? = schema.getClass(name)

    fun coversCollections(collections: Set<String?>, requested: Set<String?>): Boolean = collections.containsAll(requested)
}

private object LivePhysicalIndexReads : PhysicalIndexReads

internal enum class PhysicalIndexStatus { COMPATIBLE, CONFIRMED_MISSING, INCOMPATIBLE, UNVERIFIABLE }

internal data class PhysicalIndexComparison(
    val planned: PhysicalIndexDefinition,
    val status: PhysicalIndexStatus,
    val detail: String? = null,
    val cause: RuntimeException? = null
)

/**
 * Compare a preflighted plan in the caller's active transaction. A confirmed missing
 * index has resolved schema bindings and scope. This does not authorize or schedule a build.
 */
internal fun DatabaseSessionEmbedded.comparePhysicalIndexes(
    plan: List<PhysicalIndexDefinition>,
    reads: PhysicalIndexReads = LivePhysicalIndexReads
): List<PhysicalIndexComparison> {
    check(isTxActive) { "Index comparison requires an active caller transaction" }
    if (plan.isEmpty()) return emptyList()
    val view = try {
        PhysicalIndexView(this, reads)
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        return plan.map { PhysicalIndexComparison(it, PhysicalIndexStatus.UNVERIFIABLE, "Cannot read index roster", e) }
    }
    return plan.map { planned ->
        try {
            view.compare(planned)
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            PhysicalIndexComparison(planned, PhysicalIndexStatus.UNVERIFIABLE, "Cannot read index evidence", e)
        }
    }
}

private class PhysicalIndexView(
    private val session: DatabaseSessionEmbedded,
    private val reads: PhysicalIndexReads
) {
    private val schema = session.schema
    private val manager = session.sharedContext.indexManager
    private val roster = reads.roster(manager, session).groupBy(Index::getName)
    private val classes = HashMap<String, SchemaClass?>()
    private val lookups = StartupIndexOmissionCheck()
    private val covered = HashMap<Pair<String, String>, Boolean>()

    private fun owner(name: String): SchemaClass? {
        if (name !in classes) classes[name] = reads.owner(schema, name)?.takeIf { it.name == name }
        return classes[name]
    }

    private fun collectionNames(owner: SchemaClass): Set<String?>? = lookups.coverage(session, owner)
        .takeIf { it.isNotEmpty() && null !in it && it.size == lookups.collectionIds(owner).size }

    fun compare(planned: PhysicalIndexDefinition): PhysicalIndexComparison {
        fun unknown(detail: String) = PhysicalIndexComparison(planned, PhysicalIndexStatus.UNVERIFIABLE, detail)
        fun conflict(detail: String) = PhysicalIndexComparison(planned, PhysicalIndexStatus.INCOMPATIBLE, detail)

        val name = planned.name ?: return unknown("Unresolved index name")
        val listed = roster[name].orEmpty()
        val actual = manager.getIndex(session, name)
        // The schema existence check reads the committed catalog on this pin. Do not
        // accept pending replacements just because that check still finds the old name.
        val exists = schema.indexExists(name)
        if (listed.size > 1 || listed.singleOrNull() !== actual || exists != (actual != null) ||
            manager.getIndex(name) !== actual || (actual != null && actual.name != name)
        ) return unknown("Index roster, schema and exact lookup disagree")

        val target = planned.backing
        val keys = planned.keys.filterNotNull()
        if (keys.size != planned.keys.size || keys.isEmpty() || keys.size != target.fields.size ||
            !target.fields.zip(keys).all { (field, key) -> field.isPlainScalar(key) }
        ) return unknown("Unresolved or unsupported index keys")

        val owner = owner(target.owner) ?: return unknown("No exact schema class for ${target.owner}")
        val collections = collectionNames(owner) ?: return unknown("Unresolved collection coverage for ${owner.name}")
        fun verifyFields(scope: SchemaClass): PhysicalIndexComparison? {
            val fields = lookups.fields(scope)
            for ((desired, key) in target.fields.zip(keys)) {
                val field = fields.getProperty(key) ?: return unknown("Missing effective field ${scope.name}.$key")
                val required = desired.optional == false
                if (field.name != key || field.ownerClass.name != desired.declaration?.owner ||
                    field.type != desired.keyType || field.isMandatory != required || field.isNotNull != required ||
                    field.collate?.javaClass?.name != desired.comparison
                ) return conflict("Effective field ${scope.name}.$key differs from the planned binding")
            }
            return null
        }
        verifyFields(owner)?.let { return it }

        val checkedScopes = hashSetOf(owner.name)
        for ((_, request, backing) in planned.coverage) {
            if (backing !== target || request.fields != target.fields || (request.unique && !target.unique)) {
                return unknown("Unproved coverage for ${request.owner}")
            }
            if (!checkedScopes.add(request.owner)) continue
            val requester = owner(request.owner) ?: return unknown("No exact schema class for ${request.owner}")
            val requestedCollections = collectionNames(requester)
                ?: return unknown("Unresolved collection coverage for ${request.owner}")
            if (!covered.getOrPut(owner.name to requester.name) {
                    reads.coversCollections(collections, requestedCollections) &&
                        lookups.scope(owner).containsAll(lookups.scope(requester))
                }
            ) return conflict("Index owner ${owner.name} does not cover ${request.owner}")
            verifyFields(requester)?.let { return it }
        }

        val kind = if (target.unique) "UNIQUE" else "NOTUNIQUE"
        val expected = lookups.fields(owner).definition(keys, kind)
            ?: return unknown("Cannot derive the engine definition")
        expected.isNullValuesIgnored = !target.includesNulls
        if (!expected.isAutomatic || expected.className != owner.name || expected.properties != keys ||
            expected.types.toList() != target.fields.map { PropertyTypeInternal.convertFromPublicType(it.keyType) }
        ) return unknown("Derived engine definition differs from the planned keys")
        if (actual == null) return PhysicalIndexComparison(planned, PhysicalIndexStatus.CONFIRMED_MISSING)

        if (actual.indexId < 0 || actual.isRebuilding) return unknown("Installed index is not active")
        val installed = actual.definition ?: return unknown("Installed index has no definition")
        if (actual.type != kind || actual.algorithm != Indexes.chooseDefaultIndexAlgorithm(kind)) {
            return conflict("Installed kind or algorithm differs")
        }
        val metadata = actual.metadata
        if (!metadata.isNullOrEmpty() && metadata != mapOf("ignoreNullValues" to !target.includesNulls)) {
            return conflict("Installed index options differ")
        }
        if (!installed.isAutomatic || installed.className != owner.name ||
            installed.isNullValuesIgnored == target.includesNulls || actual.collections != collections
        ) return conflict("Installed owner, NULL policy or collection coverage differs")
        expected.differenceFrom(installed, null)?.let { return conflict(it) }
        if (!expected.hasExactComponents(installed)) return conflict("Installed component definition differs")
        return PhysicalIndexComparison(planned, PhysicalIndexStatus.COMPATIBLE)
    }
}

private fun IndexDefinition.hasExactComponents(actual: IndexDefinition): Boolean =
    this == actual && className == actual.className && isNullValuesIgnored == actual.isNullValuesIgnored &&
        collate?.javaClass == actual.collate?.javaClass && collate == actual.collate &&
        (this !is CompositeIndexDefinition || (actual is CompositeIndexDefinition &&
            indexDefinitions.size == actual.indexDefinitions.size &&
            indexDefinitions.indices.all { indexDefinitions[it].hasExactComponents(actual.indexDefinitions[it]) }))

private fun ModelIndexField.isPlainScalar(key: String): Boolean =
    resolved && field.isProperty && field.databaseName == key && options?.isEmpty() == true &&
        (comparison == DefaultCollate::class.java.name || comparison == CaseInsensitiveCollate::class.java.name) &&
        key.isNotEmpty() && key != "@rid" && IndexDefinitionFactory.extractFieldName(key) == key &&
        SchemaClassImpl.decodeClassName(key) == key
