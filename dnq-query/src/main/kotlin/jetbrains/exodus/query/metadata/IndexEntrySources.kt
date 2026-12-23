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
import com.jetbrains.youtrackdb.internal.core.db.record.record.RID
import com.jetbrains.youtrackdb.internal.core.index.CompositeKey
import com.jetbrains.youtrackdb.internal.core.metadata.schema.SchemaShared.ABSTRACT_COLLECTION_ID
import com.jetbrains.youtrackdb.internal.core.record.impl.VertexEntityImpl
import jetbrains.exodus.query.metadata.NativeIndexComponent.LinkBagByValue
import jetbrains.exodus.query.metadata.NativeIndexComponent.Scalar

internal data class IndexBagField(val sourceClass: String, val field: LinkBagByValue)

/** Both IDs must already have been checked against independent committed edge endpoints. */
internal class VerifiedIndexBag(val state: State, val targetsByEdge: Map<RID, RID> = emptyMap()) {
    enum class State { ABSENT, NULL, EMPTY, POPULATED }

    init {
        require((state == State.POPULATED) == targetsByEdge.isNotEmpty()) { "Incomplete verified bag: $state" }
        require(targetsByEdge.all { (edge, target) -> edge.isPersistent && target.isPersistent }) {
            "Uncommitted membership in index evidence"
        }
    }
}

/** Capture before reading evidence. Pending schema DDL need not stage a record or index write. */
internal class CommittedIndexView(session: DatabaseSessionEmbedded) {
    private val tx = session.activeTransaction
    private val version = tx.mutationVersion

    init {
        requireCurrent(session)
    }

    fun requireCurrent(session: DatabaseSessionEmbedded) {
        check(session.activeTransactionOrNull === tx && tx.mutationVersion == version &&
            session.txSchemaState == null && tx.recordOperationsCount == 0 && tx.indexOperations.isEmpty() &&
            session.hooks.isEmpty() && session.effectiveReadAtomicOperation === tx.atomicOperation
        ) { "Index evidence requires the same unmodified committed view without hooks" }
    }
}

/** Contains every requested class/field, even on empty classes, and every source, even without edges. */
internal class VerifiedIndexMembership(
    private val origin: CommittedIndexView,
    private val bags: Map<IndexBagField, Map<RID, VerifiedIndexBag>>
) {
    fun inView(session: DatabaseSessionEmbedded): Map<IndexBagField, Map<RID, VerifiedIndexBag>> {
        origin.requireCurrent(session)
        return bags
    }
}

/** For a due absence check membership now, but derive its entries only after the build. */
internal class IndexEntrySource(
    val name: String, val classes: Set<String>, val fields: List<NativeIndexComponent>,
    val includesNulls: Boolean, val installed: Boolean
)

/**
 * The phase supplies checked components and exact class scopes. Scan each source extent once,
 * independently of all indexes. No expected key is obtained from an index or its extractor.
 */
internal fun DatabaseSessionEmbedded.readIndexSources(
    plan: List<IndexEntrySource>, membership: VerifiedIndexMembership
): Map<String, MutableSet<NativeIndexEntry>> {
    val bags = membership.inView(this)
    val byClass = mutableMapOf<String, MutableList<IndexEntrySource>>()
    val entries = mutableMapOf<String, MutableSet<NativeIndexEntry>>()
    for (index in plan) {
        if (index.installed) entries[index.name] = hashSetOf()
        for (name in index.classes) byClass.getOrPut(name) { mutableListOf() }.add(index)
    }
    var checkedFields = 0
    for ((name, indexes) in byClass) {
        val owner = checkNotNull(schema.getClass(name))
        val links = mutableMapOf<LinkBagByValue, Map<RID, VerifiedIndexBag>>()
        val scalars = mutableMapOf<String, Scalar>()
        val installedLinks = hashSetOf<LinkBagByValue>()
        val installed = indexes.filter { it.installed }
        for (index in indexes) for (component in index.fields) when (component) {
            is LinkBagByValue -> {
                links.getOrPut(component) {
                    checkNotNull(bags[IndexBagField(name, component)]) { "Missing membership for $name.$component" }
                }
                if (index.installed) installedLinks.add(component)
            }
            is Scalar -> if (index.installed) scalars[component.property] = component
        }
        checkedFields += links.size
        if (links.isEmpty() && installed.isEmpty()) continue
        val collations = scalars.mapValues { (key, scalar) ->
            val field = checkNotNull(owner.getProperty(key))
            check(field.matchesScalar(key, scalar.binding)) { "Unexpected scalar binding for $name.$key" }
            checkNotNull(field.collate)
        }
        val values = HashMap<String, List<Any?>>()
        val sources = hashSetOf<RID>()
        for (id in owner.collectionIds) {
            if (id == ABSTRACT_COLLECTION_ID) continue
            check(hooks.isEmpty()) { "Session READ hooks can change index evidence" }
            YouTrackDbRelationshipEvidenceReader.openNativeExtent(this, id).use { cursor ->
                while (cursor.hasNext()) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Index source read interrupted")
                    val row = cursor.next() as VertexEntityImpl
                    val source = row.identity
                    check(source.isPersistent && source.collectionId == id &&
                        row.getImmutableSchemaClass(this)?.name == name && sources.add(source)) {
                        "Uncertain source identity for $name: $source"
                    }
                    values.clear()
                    for ((link, roster) in links) {
                        val bag = checkNotNull(roster[source]) { "Missing membership for $name.${link.property} on $source" }
                        if (link in installedLinks) values[link.property] = bag.keyChoices()
                    }
                    if (scalars.isNotEmpty()) for ((key, entry) in row.rawEntries) {
                        if (key in scalars && entry.exists()) {
                            val value = entry.value
                            values[key] = listOf(if (value == null) null else collations.getValue(key).transform(value))
                        }
                    }
                    for (index in installed) index.addEntries(source, values, entries.getValue(index.name))
                }
            }
        }
        for ((link, roster) in links) check(roster.size == sources.size) { "Excess membership for $name.${link.property}" }
    }
    check(checkedFields == bags.size) { "Unrequested index membership evidence" }
    membership.inView(this)
    return entries
}

private fun VerifiedIndexBag.keyChoices(): List<RID?> = when (state) {
    VerifiedIndexBag.State.ABSENT, VerifiedIndexBag.State.NULL -> listOf(null)
    VerifiedIndexBag.State.EMPTY -> emptyList()
    // Distinct before combining components: repeated edges must not multiply the Cartesian product.
    VerifiedIndexBag.State.POPULATED -> targetsByEdge.values.distinct()
}

private fun IndexEntrySource.addEntries(
    source: RID, values: Map<String, List<Any?>>, entries: MutableSet<NativeIndexEntry>
) {
    if (fields.size == 1) {
        // Unlike an absent or null bag, a stored empty bag emits no standalone key.
        for (key in values[fields.single().property] ?: listOf(null)) {
            if (includesNulls || key != null) entries.add(NativeIndexEntry(key, source))
        }
        return
    }
    val choices = fields.map { field ->
        val keys = values[field.property]
        if (keys.isNullOrEmpty() || keys.first() == null) {
            if (!includesNulls) return
            listOf(null)
        } else keys
    }
    val positions = IntArray(choices.size)
    val tuple = Array<Any?>(choices.size) { choices[it][0] }
    while (true) {
        entries.add(NativeIndexEntry(CompositeKey(*tuple), source))
        var i = positions.lastIndex
        while (++positions[i] == choices[i].size) {
            positions[i] = 0
            tuple[i] = choices[i][0]
            if (--i < 0) return
        }
        tuple[i] = choices[i][positions[i]]
    }
}
