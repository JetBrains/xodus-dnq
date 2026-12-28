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
package kotlinx.dnq.migration

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.db.record.record.Edge
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import jetbrains.exodus.query.metadata.legacyIndexName

/** Called in the migration writer, before any outside-transaction schema declaration drops. */
internal fun DatabaseSessionEmbedded.markRetiredRelationships(labels: Set<String>) {
    for (label in labels) {
        val edge = checkNotNull(schema.getClass(label)) { "Missing retired relationship edge [$label]" }
        check(edge.isEdgeType && edge.name == label) { "Not a retired relationship edge [$label]" }
        val out = checkNotNull(edge.getProperty(Edge.DIRECTION_OUT))
        val `in` = checkNotNull(edge.getProperty(Edge.DIRECTION_IN))
        check(out.type == PropertyType.LINK && `in`.type == PropertyType.LINK) {
            "Incompatible retired relationship endpoints [$label]"
        }
        val source = checkNotNull(out.linkedClass) { "Missing retired relationship source [$label]" }
        val destination = checkNotNull(`in`.linkedClass) { "Missing retired relationship destination [$label]" }
        check(source.isVertexType && destination.isVertexType) { "Invalid retired relationship ends [$label]" }
        val outgoing = source.getProperty("out_$label")?.takeIf { it.ownerClass.name == source.name }
        val incoming = destination.getProperty("in_$label")?.takeIf { it.ownerClass.name == destination.name }
        val width = edge.getCustom(RETIRED_BAG)
        check(width == null || width == "one" || width == "many") { "Invalid retired relationship marker [$label]" }
        check(width != null || outgoing != null && incoming != null) {
            "Cannot mark incomplete relationship layout [$label]"
        }
        if (outgoing != null) {
            check(outgoing.type == PropertyType.LINKBAG && outgoing.linkedClass?.name == label &&
                (outgoing.max == null || outgoing.max == "1")) {
                "Incompatible retired outgoing BAG [$label]"
            }
            check(width == null || (outgoing.max == "1") == (width == "one")) {
                "Inconsistent retired relationship width [$label]"
            }
            if (outgoing.min == "1") {
                check(outgoing.isMandatory && outgoing.isNotNull) { "Inconsistent required outgoing BAG [$label]" }
                outgoing.setMin("0")
                outgoing.setMandatory(false)
                outgoing.setNotNull(false)
            }
        }
        if (incoming != null) check(incoming.type == PropertyType.LINKBAG && incoming.linkedClass?.name == label) {
            "Incompatible retired incoming BAG [$label]"
        }
        if (width == null) {
            edge.setCustom(RETIRED_BAG, if (outgoing!!.max == "1") "one" else "many")
        }
    }
}

/** Native schema drops cannot run inside a transaction. The marker makes either interrupted drop retryable. */
internal fun DatabaseSessionEmbedded.dropRetiredBags(labels: Set<String>) {
    check(activeTransactionOrNull == null) { "Retired BAG cleanup requires no transaction" }
    for (label in labels) {
        val edge = schema.getClass(label) ?: continue // An earlier attempt removed an empty edge class.
        check(edge.getCustom(RETIRED_BAG) in setOf("one", "many")) {
            "Unmarked retired relationship edge [$label]"
        }
        for ((end, prefix) in listOf(Edge.DIRECTION_OUT to "out_", Edge.DIRECTION_IN to "in_")) {
            val endpoint = checkNotNull(edge.getProperty(end)) { "Missing retired endpoint [$label.$end]" }
            check(endpoint.type == PropertyType.LINK) { "Invalid retired endpoint [$label.$end]" }
            val vertex = checkNotNull(endpoint.linkedClass) { "Missing retired endpoint referent [$label.$end]" }
            check(vertex.isVertexType) { "Invalid retired endpoint referent [$label.$end]" }
            val field = vertex.getProperty("$prefix$label") ?: continue
            check(field.ownerClass.name == vertex.name && field.type == PropertyType.LINKBAG &&
                field.linkedClass?.name == label) { "Incompatible retired BAG [${vertex.name}.$prefix$label]" }
            vertex.dropProperty(field.name)
        }
    }
}

/** Invoked in a separate writer after declaration drops; never enumerate application edge rows. */
internal fun DatabaseSessionEmbedded.dropEmptyRetiredEdges(labels: Set<String>) {
    for (label in labels) {
        val edge = schema.getClass(label) ?: continue
        check(edge.getCustom(RETIRED_BAG) in setOf("one", "many")) {
            "Unmarked retired relationship edge [$label]"
        }
        val count = countClass(label, false)
        check(count >= 0) { "Cannot prove retired edge extent empty [$label]" }
        if (count != 0L) continue
        for ((end, prefix) in listOf(Edge.DIRECTION_OUT to "out_", Edge.DIRECTION_IN to "in_")) {
            val vertex = checkNotNull(edge.getProperty(end)?.linkedClass)
            check(vertex.getProperty("$prefix$label") == null) { "Retired BAG still declared [${vertex.name}.$prefix$label]" }
        }
        val index = legacyIndexName(label, listOf(Edge.DIRECTION_IN, Edge.DIRECTION_OUT), unique = true)
        checkNotNull(sharedContext.indexManager.getIndex(this, index)) { "Missing retired edge index [$label]" }
        check(sharedContext.indexManager.getIndexes(this).none {
            it.definition?.className == label && it.name != index
        }) { "Unexpected index on retired edge [$label]" }
        sharedContext.indexManager.dropIndex(this, index)
        schema.dropClass(label)
    }
}
