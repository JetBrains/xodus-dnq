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
import com.jetbrains.youtrackdb.internal.core.db.record.ridbag.LinkBag

/** Transaction-local changes only. Added RIDs can still be temporary. */
internal class RelationshipEditReceipt(
    val removals: List<BoundRelationshipEdge>, val additions: List<BoundRelationshipEdge>,
    val parentChanges: List<ParentChange>
)

/**
 * Inactive writer. The caller owns the writable transaction, bookkeeping and commit. If native
 * application fails the caller must abort the transaction; no partial receipt or retry is valid.
 */
internal class YouTrackDbRelationshipWriter(private val session: DatabaseSessionEmbedded) {
    fun apply(plan: YouTrackDbRelationshipEditPlan): RelationshipEditReceipt {
        plan.claim(session)
        val tx = session.activeTransaction
        // Vacate both ends of a singleton before installing either replacement. The final bounds
        // have already been checked on the complete plan, including any displaced partners.
        for (edge in plan.removals) {
            tx.loadEdge(edge.rid).delete()
            for (field in edge.binding.requiredHelpers.values.distinct()) {
                check(edge.source.bag(field.name)?.remove(edge.target.identity) == true) {
                    "Missing helper [${field.name}] occurrence for ${edge.rid}"
                }
            }
        }
        val added = buildList(plan.additions.size) {
            for ((source, target, binding) in plan.additions) {
                val edge = source.addEdge(target, binding.expected.label)
                for (field in binding.requiredHelpers.values.distinct()) {
                    val bag = source.bag(field.name)
                    if (bag != null) bag.add(target.identity)
                    else source.setProperty(field.name, LinkBag(session).apply { add(target.identity) })
                }
                add(BoundRelationshipEdge(source, target, binding, edge.identity))
            }
        }
        for ((child, _, after) in plan.parentChanges) {
            if (after == null) {
                child.removeProperty<String>(PARENT_TO_CHILD_FIELD)
                child.removeProperty<String>(CHILD_TO_PARENT_FIELD)
            } else {
                child.setProperty(PARENT_TO_CHILD_FIELD, after.parentToChild)
                child.setProperty(CHILD_TO_PARENT_FIELD, after.childToParent)
            }
        }
        return RelationshipEditReceipt(plan.removals, added, plan.parentChanges)
    }
}
