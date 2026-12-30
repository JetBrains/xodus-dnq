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

import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.EDGE_CLASS_SUFFIX
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.edgeClassName
import java.util.HexFormat

private val plainComponent = Regex("[A-Za-z_][A-Za-z_0-9]*")

// A leading digit is reserved for escaped components. Do not collapse e.g. a/b and a_b.
private fun component(name: String, owner: Boolean = false): String {
    require(name.isNotBlank()) { "Empty relationship name or owner" }
    if (plainComponent.matches(name) && (!owner || "__" !in name && !name.endsWith('_'))) return name
    return "0x" + HexFormat.of().formatHex(name.toByteArray())
}

/** A relationship inherited by a subtype keeps the declaring type's storage identity. */
fun declaredEdgeClassName(owner: String, name: String): String =
    "${component(owner, owner = true)}__${component(name)}$EDGE_CLASS_SUFFIX"

fun isDeclaredEdgeClass(owner: String, label: String): Boolean {
    val prefix = component(owner, owner = true) + "__"
    return label.startsWith(prefix) && label.endsWith(EDGE_CLASS_SUFFIX) && label.length > prefix.length + EDGE_CLASS_SUFFIX.length
}

/** Immutable source bindings. Name-only query steps can span unrelated source types. */
class DeclaredLinkLabels private constructor(
    private val bySource: Map<String, Map<String, String>>,
    private val byName: Map<String, Array<String>>,
    private val byLabel: Map<String, String>,
) {
    fun label(source: String, name: String): String = bySource[source]?.get(name) ?: edgeClassName(name)

    fun conflictsWithDynamicName(owner: String, name: String): Boolean =
        bySource[owner]?.containsKey(name) == true || byLabel.containsKey(edgeClassName(name))

    @Volatile
    private var traversalLabels = byName

    /** Only a committed dynamic edge can extend the traversal for an existing logical name. */
    @Synchronized
    fun dynamicEdgeChanged(name: String, installed: Boolean) {
        val fixed = byName[name] ?: return
        val current = traversalLabels.getValue(name)
        if ((current !== fixed) == installed) return
        traversalLabels = traversalLabels + (name to if (installed) fixed + edgeClassName(name) else fixed)
    }

    internal fun labels(name: String): Array<String> = traversalLabels[name] ?: arrayOf(edgeClassName(name))

    internal fun logicalName(label: String): String? = byLabel[label]

    class Builder {
        private val bySource = HashMap<String, MutableMap<String, String>>()
        private val byName = HashMap<String, MutableList<String>>()
        private val byLabel = HashMap<String, String>()

        fun add(owner: String, name: String, sources: Set<String>) {
            val label = declaredEdgeClassName(owner, name)
            require(byLabel.put(label, name) == null) { "Duplicate declared edge $label" }
            byName.getOrPut(name) { arrayListOf() }.add(label)
            for (source in sources) {
                val fields = bySource.getOrPut(source) { hashMapOf() }
                require(fields.put(name, label) == null) { "Ambiguous stored link $source.$name" }
            }
        }

        fun build(): DeclaredLinkLabels = if (byLabel.isEmpty()) EMPTY else
            DeclaredLinkLabels(bySource, byName.mapValues { it.value.toTypedArray() }, byLabel)
    }

    companion object {
        val EMPTY = DeclaredLinkLabels(emptyMap(), emptyMap(), emptyMap())
    }
}

internal val YTDBEntityStore.declaredLinks: DeclaredLinkLabels
    get() = (this as? YTDBPersistentEntityStore)?.linkLabels ?: DeclaredLinkLabels.EMPTY
