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

import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import jetbrains.exodus.query.metadata.AssociationEndCardinality
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1
import jetbrains.exodus.query.metadata.AssociationEndCardinality._1_n
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ClassFact
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Property

internal enum class LinkFinding {
    UNRESOLVED, MISSING, EXTRA, BASE, PAYLOAD, OWNER, TYPE, REFERENT, MINIMUM, MAXIMUM, MANDATORY, NOT_NULL
}

internal enum class FieldOwnership { DECLARED, INHERITED, SHADOWED, UNDECLARED, UNKNOWN }
internal data class LinkFieldCheck(
    val requirement: ExpectedLinkStorage, val context: String, val property: Property?, val ownership: FieldOwnership
)

internal fun installedRelationshipField(
    classes: Map<String, ClassFact>, req: ExpectedLinkStorage, context: String, lineage: Set<String>
): LinkFieldCheck {
    val cls = classes[context]
    val prop = cls?.effective?.get(req.name)
    val local = cls?.declared?.get(req.name)
    val ownership = when {
        cls == null || prop == null && local != null -> FieldOwnership.UNKNOWN
        prop == null -> FieldOwnership.UNDECLARED
        classes[prop.owner]?.declared?.get(req.name) != prop ||
            prop.owner !in lineage || local != null && local != prop -> FieldOwnership.UNKNOWN
        prop.owner == context && lineage.any {
            it != context && classes[it]?.declared?.containsKey(req.name) == true
        } -> FieldOwnership.SHADOWED
        prop.owner == context -> FieldOwnership.DECLARED
        else -> FieldOwnership.INHERITED
    }
    return LinkFieldCheck(req, context, prop, ownership)
}

internal val LinkStorageRole.propertyType: PropertyType
    get() = if (kind == LinkStorageKind.LINK) PropertyType.LINK else PropertyType.LINKBAG

// Even after dropping an empty edge class, vertices may retain empty BAGs. One-step
// linked DDL reads their reserved names as ordinary properties and fails. Bind the
// referent separately in the same schema transaction, just as for populated BAGs.
internal fun SchemaClass.createRelationshipBag(name: String, edge: SchemaClass) =
    createProperty(name, PropertyType.LINKBAG).setLinkedClass(edge)

internal inline fun compareLinkPropertyShape(
    req: ExpectedLinkStorage, prop: Property, report: (LinkFinding, String?, String?) -> Unit
) {
    val type = req.role.propertyType
    if (prop.type != type) report(LinkFinding.TYPE, type.name, prop.type.name)
    if (prop.linkedType != null) report(LinkFinding.TYPE, "linked class", prop.linkedType.name)
    if (prop.linkedClass == null || req.referent == null) report(LinkFinding.UNRESOLVED, req.referent, prop.linkedClass)
    else if (prop.linkedClass != req.referent) report(LinkFinding.REFERENT, req.referent, prop.linkedClass)
}

internal val AssociationEndCardinality.requiresLink get() = this == _1 || this == _1_n
internal val AssociationEndCardinality.minimumLinks get() = if (requiresLink) "1" else "0"
internal val AssociationEndCardinality.maximumLinks get() = if (isMultiple) null else "1"
