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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import jetbrains.exodus.entitystore.youtrackdb.ClassIdReservation
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME as GLOBAL_ID_SEQUENCE
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.setClassIdIfAbsent
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.legacyIndexName

/** Check reserved names and committed counters before the exclusive runner makes any changes. */
internal fun DatabaseSessionEmbedded.checkNewEntityClasses(classes: List<TypeDeclaration>, existingIds: Set<Int>) {
    val installedNames = schema.classes.associateBy { it.name.lowercase() }
    for (type in classes) {
        val alias = installedNames[type.name.lowercase()]
        check(alias == null) { "New DNQ class ${type.name} conflicts with ${alias?.name}" }
        val index = legacyIndexName(type.name, setOf(LOCAL_ID), unique = false)
        check(!schema.indexExists(index)) { "Occupied new DNQ local ID index: $index" }
    }
    checkNewClassCounters(classes, existingIds)
}

/** Only identity schema is created here. Normal scalar, index and relationship phases run afterward. */
internal fun DatabaseSessionEmbedded.prepareNewEntityClasses(
    classes: Collection<TypeDeclaration>, importedIdentity: ImportedIdentityPlan? = null,
) {
    val reservation = if (importedIdentity == null) {
        // Existing stores already proved the global counter; a fresh store needs it even with no types.
        createSequencesIfAbsent(buildList(classes.size + 1) {
            add(GLOBAL_ID_SEQUENCE)
            for (type in classes) add(localEntityIdSequenceName(type.name))
        })
        ClassIdReservation(classes.size)
    } else {
        require(classes.size == importedIdentity.classIds.size &&
            classes.mapTo(HashSet(classes.size)) { it.name } == importedIdentity.classIds.keys) {
            "Imported identity plan does not match the target classes"
        }
        installImportedCounters(this, importedIdentity)
        null
    }
    for (type in classes.sortedBy { it.ancestors.size }) {
        // DNQ bootstraps native vertices over V, including Kotlin-abstract entity types.
        val cls = schema.createVertexClass(type.name)
        type.ancestors.lastOrNull()?.let { parent -> cls.addSuperClass(checkNotNull(schema.getClass(parent))) }
        if (importedIdentity == null) setClassIdIfAbsent(cls, reservation)
        else cls.setCustom(CLASS_ID_CUSTOM_PROPERTY_NAME, importedIdentity.classIds.getValue(type.name).toString())
        val inherited = cls.getProperty(LOCAL_ID)
        if (inherited == null) {
            cls.createProperty(LOCAL_ID, PropertyType.LONG).setMandatory(true).setNotNull(true)
        } else {
            check(inherited.isRequiredLocalId()) { "Incompatible DNQ local ID inherited by ${type.name}" }
        }
        cls.createIndex(legacyIndexName(type.name, setOf(LOCAL_ID), unique = false),
            SchemaClass.INDEX_TYPE.NOTUNIQUE, LOCAL_ID)
    }
}

/**
 * A change of an existing native parent is safe only when the class and its entire old
 * subtree contain no records. Retain names rather than session-bound schema objects so the
 * result can cross the read-only preflight / exclusive schema transaction boundary.
 */
internal class EmptyClassReparent(
    val name: String,
    val oldParent: String?,
    val newParent: String?,
    val depth: Int,
)

internal fun DatabaseSessionEmbedded.planReparent(
    cls: SchemaClass, type: TypeDeclaration, modeled: Set<String>,
): EmptyClassReparent? {
    val parents = cls.superClassesNames
    check(parents.size in 1..2 && parents.first() == SchemaClass.VERTEX_CLASS_NAME) {
        "Unsupported DNQ hierarchy for ${type.name}: stored parents $parents"
    }
    val oldParent = parents.getOrNull(1)
    val newParent = type.ancestors.lastOrNull()
    if (oldParent == newParent) return null

    val change = "Cannot reparent DNQ class ${type.name} from ${oldParent ?: "V"} to ${newParent ?: "V"}"
    for (member in sequenceOf(cls) + cls.allSubclasses.asSequence()) {
        val name = member.name
        check(name in modeled) { "$change: cannot prove emptiness of unmodeled descendant $name" }
        val count = try {
            countClass(name, false)
        } catch (failure: RuntimeException) {
            if (failure is java.util.concurrent.CancellationException) throw failure
            throw IllegalStateException("$change: cannot prove emptiness of $name", failure)
        }
        check(count >= 0) { "$change: cannot prove emptiness of $name" }
        check(count == 0L) { "$change: old subtree class $name is populated" }
    }
    return EmptyClassReparent(type.name, oldParent, newParent, type.ancestors.size)
}

/**
 * Called after any new parent classes have been installed, in one exclusive schema transaction.
 * Detach first to avoid transient cycles when several empty classes change parent together.
 * The per-class local-ID index and its class ID/allocator are not recreated or renamed.
 */
internal fun DatabaseSessionEmbedded.reparentEmptyClasses(changes: List<EmptyClassReparent>) {
    for (change in changes) {
        val cls = checkNotNull(schema.getClass(change.name))
        check(cls.superClassesNames.filter { it != SchemaClass.VERTEX_CLASS_NAME } == listOfNotNull(change.oldParent)) {
            "DNQ hierarchy changed during migration for ${change.name}"
        }
        change.oldParent?.let { cls.removeSuperClass(checkNotNull(schema.getClass(it))) }
    }
    for (change in changes.sortedBy { it.depth }) {
        val cls = checkNotNull(schema.getClass(change.name))
        change.newParent?.let { cls.addSuperClass(checkNotNull(schema.getClass(it))) }
        // A detached standalone class can no longer inherit the mandatory DNQ local ID.
        if (cls.getProperty(LOCAL_ID) == null) {
            check(change.newParent == null) { "Missing inherited DNQ local ID for ${change.name}" }
            cls.createProperty(LOCAL_ID, PropertyType.LONG).setMandatory(true).setNotNull(true)
        }
        check(cls.getProperty(LOCAL_ID)?.isRequiredLocalId() == true) {
            "Incompatible DNQ local ID after reparenting ${change.name}"
        }
    }
}

private fun DatabaseSessionEmbedded.checkNewClassCounters(classes: List<TypeDeclaration>, existingIds: Set<Int>) {
    val library = metadata.sequenceLibrary
    val global = checkNotNull(library.getSequence(GLOBAL_ID_SEQUENCE)) { "Missing DNQ class ID sequence" }
    val current = global.orderedCurrent(this, GLOBAL_ID_SEQUENCE)
    val high = existingIds.maxOrNull()?.toLong() ?: -1L
    check(current in high..(Int.MAX_VALUE.toLong() - classes.size)) {
        "DNQ class ID allocator is behind existing IDs or cannot reserve ${classes.size} IDs: $current"
    }
    for (type in classes) {
        val name = localEntityIdSequenceName(type.name)
        val local = library.getSequence(name) ?: continue
        check(local.orderedCurrent(this, name) == -1L) { "Already used DNQ local ID sequence: $name" }
    }
}

private fun DBSequence.orderedCurrent(session: DatabaseSessionEmbedded, name: String): Long {
    check(sequenceType == DBSequence.SEQUENCE_TYPE.ORDERED && getName(session) == name) {
        "Untrusted DNQ sequence: $name"
    }
    return current(session)
}

private fun SchemaProperty.isRequiredLocalId(): Boolean =
    name == LOCAL_ID && type == PropertyType.LONG && isMandatory && isNotNull
