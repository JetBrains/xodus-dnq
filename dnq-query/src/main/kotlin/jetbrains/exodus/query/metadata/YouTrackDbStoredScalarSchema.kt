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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.Schema
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import jetbrains.exodus.query.metadata.YouTrackDbStoredScalarSchema.Lookup
import java.util.Collections

internal val youTrackDbEngineSchemaClasses = setOf("O", "V", "E", "OIdentity", "OUser", "ORole",
    "OFunction", "OSchedule", "OSequence", "OSecurityPolicy")

internal data class YouTrackDbStoredScalarSchema(val classes: List<ClassFact>) {
    data class Property(
        val owner: String, val name: String, val type: PropertyType,
        val min: String?, val max: String?, val mandatory: Boolean, val notNull: Boolean
    )

    sealed interface Lookup {
        data object Absent : Lookup
        data class Found(val property: Property) : Lookup
        data class Unresolved(val observed: Property?) : Lookup
    }

    data class ClassFact(
        val name: String, val parents: List<String>, val ancestors: List<String>, val abstract: Boolean,
        val declared: List<Property>, val effective: Map<String, Lookup>
    )
}

/**
 * The caller uses the DNQ application user with the `admin` role, no external security
 * policies, and exclusive database access. This borrows the caller's transaction.
 * Look up the requested keys and any keys declared on each class or its ancestors.
 */
internal fun DatabaseSessionEmbedded.youTrackDbStoredScalarSchema(keys: Set<String>): YouTrackDbStoredScalarSchema =
    storedScalarSchema { keys }

/** Add each class's own requested keys to its stored declaration and ancestry evidence. */
internal fun DatabaseSessionEmbedded.youTrackDbStoredScalarSchema(
    keysByClass: Map<String, Set<String>>,
): YouTrackDbStoredScalarSchema = storedScalarSchema { keysByClass[it].orEmpty() }

private fun DatabaseSessionEmbedded.storedScalarSchema(
    requestedKeys: (String) -> Set<String>,
): YouTrackDbStoredScalarSchema {
    check(!isClosed) { "Session is closed" }
    check(isActiveOnCurrentThread) { "Session is not active on the current thread" }
    val tx = checkNotNull(activeTransactionOrNull) { "Session has no active transaction" }
    check(effectiveReadAtomicOperation === tx.atomicOperation) { "Session reads use a different atomic operation" }
    check(hooks.isEmpty()) { "Session has record hooks" }
    return capture(schema, requestedKeys)
}

private data class NativeDeclaration(val id: Int?, val property: YouTrackDbStoredScalarSchema.Property)

private fun SchemaProperty.observe() = YouTrackDbStoredScalarSchema.Property(
    ownerClass.name, name, type, min, max, isMandatory, isNotNull
)

private class NativeClass(val schemaClass: SchemaClass) {
    val name = schemaClass.name
    val parents = schemaClass.superClassesNames.toList()
    val ancestors = schemaClass.allSuperClasses.map { it.name }
    val declared = schemaClass.declaredProperties.map { NativeDeclaration(it.id, it.observe()) }
    val declaredByName = declared.groupBy { it.property.name }
}

private fun reachableNames(
    parents: List<String>,
    accept: (String) -> Boolean = { true },
    parentsOf: (String) -> List<String>
): Set<String> {
    val visited = mutableSetOf<String>()
    val pending = ArrayDeque(parents)
    while (pending.isNotEmpty()) {
        val name = pending.removeFirst()
        if (accept(name) && visited.add(name)) pending.addAll(parentsOf(name))
    }
    return visited
}

private fun capture(schema: Schema, requestedKeys: (String) -> Set<String>): YouTrackDbStoredScalarSchema {
    val classes = schema.classes.map(::NativeClass)
    val byName = classes.groupBy { it.name }
    val declaredKeysByOwner = byName.mapValues { (_, entries) ->
        entries.singleOrNull()?.declaredByName?.keys
            ?: entries.flatMapTo(hashSetOf()) { it.declaredByName.keys }
    }
    val parentsByName = byName.mapValues { (_, entries) -> entries.flatMap { it.parents } }
    fun parentsOf(name: String) = parentsByName[name].orEmpty()

    val claimsByName = byName.mapValues { (_, entries) -> entries.flatMap { it.parents + it.ancestors } }
    fun ancestryClaimsOf(name: String) = claimsByName[name].orEmpty()

    val closures = classes.map { cls -> cls to reachableNames(cls.parents, parentsOf = ::parentsOf) }
    val cyclic = closures.filter { (cls, reachable) -> cls.name in reachable }.map { it.first.name }.toSet()
    val consistent = closures.filter { (cls, reachable) ->
        byName[cls.name]?.size == 1 && cls.name !in cyclic && reachable == cls.ancestors.toSet()
    }.mapTo(mutableSetOf()) { it.first.name }

    return YouTrackDbStoredScalarSchema(Collections.unmodifiableList(closures.map { (cls, reachable) ->
        val reported = cls.ancestors.toSet()
        fun corroborated(name: String) = name in reported && name !in cyclic && byName[name]?.size == 1
        val uniqueClass = byName[cls.name]?.size == 1
        // Every reachable class must agree with its own ancestry report.
        val complete = cls.name in consistent && reachable.all { it in consistent }
        val proven = when {
            complete -> reachable
            uniqueClass -> reachableNames(cls.parents, ::corroborated, ::parentsOf)
            else -> emptySet()
        }
        // Keep keys from both kinds of links, even on paths that cannot prove ownership.
        val relevant = if (complete) {
            reachable
        } else reachableNames(ancestryClaimsOf(cls.name), parentsOf = ::ancestryClaimsOf)
        val declaredKeys = buildSet {
            addAll(declaredKeysByOwner[cls.name].orEmpty())
            for (owner in relevant) addAll(declaredKeysByOwner[owner].orEmpty())
        }
        val effective = (requestedKeys(cls.name) + declaredKeys).associateWith { key ->
            val lookup = cls.schemaClass.getProperty(key)
            if (lookup == null) {
                if (complete && key !in declaredKeys) Lookup.Absent else Lookup.Unresolved(null)
            } else {
                val observed = lookup.observe()
                val id = lookup.id
                // The native ID may be shared across classes. Corroborate it in the reported owner's roster.
                val declared = byName[observed.owner]?.singleOrNull()?.declaredByName?.get(key)?.singleOrNull {
                    it.id == id
                }
                if (id != null && declared?.property == observed &&
                    (observed.owner == cls.name || observed.owner in proven)
                ) {
                    Lookup.Found(observed)
                } else Lookup.Unresolved(observed)
            }
        }
        YouTrackDbStoredScalarSchema.ClassFact(
            cls.name, Collections.unmodifiableList(cls.parents), Collections.unmodifiableList(cls.ancestors),
            cls.schemaClass.isAbstract, Collections.unmodifiableList(cls.declared.map { it.property }),
            Collections.unmodifiableMap(effective)
        )
    }))
}
