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
package jetbrains.exodus.migrate

import com.jetbrains.youtrackdb.internal.core.db.DatabaseSessionEmbedded
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.security.ImmutableSecurityPolicy
import com.jetbrains.youtrackdb.internal.core.metadata.security.ImmutableUser
import com.jetbrains.youtrackdb.internal.core.metadata.security.SecurityPolicy
import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl

private val policyIdentifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** Prove an explicit unconditional grant from the reader that loaded the row. */
internal fun provesTypedPropertyRead(session: DatabaseSessionEmbedded, row: EntityImpl, name: String): Boolean {
    if (row.session !== session || !policyIdentifier.matches(name)) return false
    val user = session.currentUser as? ImmutableUser ?: return false
    val clazz = row.getImmutableSchemaClass(session) ?: return false
    if (!policyIdentifier.matches(clazz.name)) return false

    // The pinned property resolver combines schema parents with AND and roles with OR.
    // Resolve from the authenticated snapshot. A default permit without a policy is not proof.
    val granted = user.roles.any { role ->
        val policies = role.getPolicies(session) ?: return@any false
        hasUnconditionalRead(policies, clazz, name)
    }
    if (!granted) return false

    // Use the native decision only as a veto. Its default permit and case-folded cache
    // cannot establish a grant for an absent field. This lookup does not evaluate predicates.
    return !session.sharedContext.security.isReadRestrictedBySecurityPolicy(
        session, "database.class.`${clazz.name}`.`$name`"
    )
}

private fun hasUnconditionalRead(policies: Map<String, SecurityPolicy>, clazz: SchemaClass, name: String): Boolean {
    if (!policyIdentifier.matches(clazz.name)) return false
    val exact = policies["database.class.${clazz.name}.$name"]
    if (exact?.readRule != null) return exact.isUnconditionalRead()
    val parents = clazz.superClasses
    if (parents.isNotEmpty()) {
        // The pin resolves each superclass before trying any wildcards for this class.
        return parents.all { hasUnconditionalRead(policies, it, name) }
    }
    val selected = policies["database.class.${clazz.name}.*"].withReadRule()
        ?: policies["database.class.*.$name"].withReadRule()
        ?: policies["database.class.*.*"].withReadRule()
        ?: policies["*"].withReadRule()
    return selected?.isUnconditionalRead() == true
}

private fun SecurityPolicy?.withReadRule() = this?.takeIf { it.readRule != null }

// The pin selects READ without consulting the active flag. Default policies use this path.
private fun SecurityPolicy.isUnconditionalRead() =
    this is ImmutableSecurityPolicy && readRule.equals("true", ignoreCase = true)
