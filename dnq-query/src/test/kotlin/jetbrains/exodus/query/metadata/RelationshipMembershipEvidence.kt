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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.BagMember
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.MembershipEvidence
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.Physical
import jetbrains.exodus.query.metadata.YouTrackDbRelationshipEvidenceReader.ValueState

/** Read raw pairs for specified concrete classes and fields in the caller's fresh committed view. */
internal fun YouTrackDbRelationshipEvidenceReader.readMembers(
    session: DatabaseSessionEmbedded, fields: Map<String, Set<String>>
): MembershipEvidence {
    val tx = session.activeTransaction
    check(tx.isActive && session.txSchemaState == null && tx.recordOperationsCount == 0 &&
        tx.indexOperations.isEmpty() && !tx.isCallBackProcessingInProgress) {
        "Stored relationship evidence requires a committed caller view"
    }
    val version = tx.mutationVersion
    val members = mutableMapOf<Physical, MutableMap<String, List<BagMember>>>()
    val inventory = read(session) { owner, row, name, value, type ->
        if (name !in fields[owner].orEmpty()) null else {
            check(value is LinkBag && (type == null || type == PropertyTypeInternal.LINKBAG)) {
                "Unreadable relationship bag [$owner.$name] on $row"
            }
            val pairs = value.verifiedMembers(owner, name, row)
            if (pairs.isNotEmpty()) members.getOrPut(row) { mutableMapOf() }[name] = pairs
            if (pairs.isEmpty()) ValueState.EMPTY else ValueState.POPULATED
        }
    }
    check(session.activeTransaction === tx && tx.mutationVersion == version) {
        "Caller transaction changed during relationship member read"
    }
    return MembershipEvidence(inventory, members)
}

private fun LinkBag.verifiedMembers(owner: String, name: String, row: Physical): List<BagMember> {
    val members = iterator()
    if (!members.hasNext()) return emptyList()
    return buildList {
        do {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Relationship evidence read interrupted")
            val member = members.next()
            val primary = member.primaryRid()
            val secondary = member.secondaryRid()
            check(primary.isPersistent && secondary.isPersistent) {
                "Invalid stored relationship IDs [$owner.$name] on $row: $primary, $secondary"
            }
            val id = Physical(primary.collectionId, primary.collectionPosition)
            add(BagMember(id, if (primary == secondary) id else Physical(secondary.collectionId, secondary.collectionPosition)))
        } while (members.hasNext())
    }
}
