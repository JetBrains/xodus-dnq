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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaProperty
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import jetbrains.exodus.entitystore.youtrackdb.ClassIdReservation
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME as GLOBAL_ID_SEQUENCE
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.createSequencesIfAbsent
import jetbrains.exodus.entitystore.youtrackdb.setClassIdIfAbsent
import jetbrains.exodus.query.metadata.DeferredIndex
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.applyIndices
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
internal fun DatabaseSessionEmbedded.prepareNewEntityClasses(classes: List<TypeDeclaration>) {
    // These are the only sequences that may be created; the established global allocator already exists.
    createSequencesIfAbsent(classes.map { localEntityIdSequenceName(it.name) })
    val reservation = ClassIdReservation(classes.size)
    val indices = buildMap {
        for (type in classes.sortedBy { it.ancestors.size }) {
            // DNQ bootstraps native vertices over V, including Kotlin-abstract entity types.
            val cls = schema.createVertexClass(type.name)
            type.ancestors.lastOrNull()?.let { parent -> cls.addSuperClass(checkNotNull(schema.getClass(parent))) }
            setClassIdIfAbsent(cls, reservation)
            val inherited = cls.getProperty(LOCAL_ID)
            if (inherited == null) {
                cls.createProperty(LOCAL_ID, PropertyType.LONG).setMandatory(true).setNotNull(true)
            } else {
                check(inherited.isRequiredLocalId()) { "Incompatible DNQ local ID inherited by ${type.name}" }
            }
            put(type.name, setOf(DeferredIndex(type.name, setOf(LOCAL_ID), unique = false)))
        }
    }
    applyIndices(indices)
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
