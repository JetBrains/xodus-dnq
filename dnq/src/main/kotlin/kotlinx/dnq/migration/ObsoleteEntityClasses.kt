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
import com.jetbrains.youtrackdb.internal.core.metadata.schema.PropertyTypeInternal
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.PropertyType
import com.jetbrains.youtrackdb.internal.core.metadata.schema.schema.SchemaClass
import com.jetbrains.youtrackdb.internal.core.metadata.sequence.DBSequence
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_CUSTOM_PROPERTY_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.CLASS_ID_SEQUENCE_NAME
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.LOCAL_ENTITY_ID_PROPERTY_NAME as LOCAL_ID
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity.Companion.localEntityIdSequenceName
import jetbrains.exodus.entitystore.youtrackdb.requireClassId
import jetbrains.exodus.query.metadata.RegistrationCategory.NATURAL
import jetbrains.exodus.query.metadata.TypeDeclaration
import jetbrains.exodus.query.metadata.legacyIndexName
import jetbrains.exodus.query.metadata.youTrackDbEngineSchemaClasses

/**
 * Inventory only identity-proven DNQ vertices; a custom class ID alone is not ownership evidence.
 * This borrows a clean, unfiltered read-only transaction and never reads application records.
 */
internal fun DatabaseSessionEmbedded.obsoleteEntityTypes(
    modeled: Set<String>, cleanup: MigrationCleanupPolicy,
): Map<String, TypeDeclaration> {
    val all = schema.classes
    if (all.none { it.isVertexType && it.name !in modeled && it.name !in youTrackDbEngineSchemaClasses }) return emptyMap()
    val folded = modeled.associateBy { it.lowercase() }
    val ids = hashMapOf<Int, String>()
    val managed = linkedMapOf<String, SchemaClass>()
    val sequences = metadata.sequenceLibrary
    val global = checkNotNull(sequences.getSequence(CLASS_ID_SEQUENCE_NAME)) { "Missing DNQ class ID sequence" }
    check(global.sequenceType == DBSequence.SEQUENCE_TYPE.ORDERED && global.getName(this) == CLASS_ID_SEQUENCE_NAME) {
        "Untrusted DNQ class ID allocator"
    }
    for (cls in all) {
        val name = cls.name
        if (!cls.isVertexType || name in youTrackDbEngineSchemaClasses) continue
        check(name in modeled || name.lowercase() !in folded) { "Case-changed DNQ class $name vs ${folded[name.lowercase()]}" }
        val marker = cls.getCustom(CLASS_ID_CUSTOM_PROPERTY_NAME)
        if (name in modeled) {
            val id = cls.requireClassId()
            check(ids.putIfAbsent(id, name) == null) { "Duplicate DNQ class ID for $name" }
            managed[name] = cls
            continue
        }
        val local = cls.declaredProperties.any { it.name == LOCAL_ID }
        val sequence = sequences.getSequence(localEntityIdSequenceName(name))
        val identityIndex = legacyIndexName(name, setOf(LOCAL_ID), unique = false)
        val index = sharedContext.indexManager.getIndex(this, identityIndex)
        if (marker == null && !local && sequence == null && index == null) continue
        check(schema.getClass(name)?.name == name && !cls.isStrictMode) { "Unsupported obsolete DNQ class $name" }
        val id = marker?.toIntOrNull()
        check(id != null && id >= 0 && ids.putIfAbsent(id, name) == null) { "Unproved or duplicate DNQ class ID for $name" }
        check(sequence != null && sequence.sequenceType == DBSequence.SEQUENCE_TYPE.ORDERED &&
            sequence.getName(this) == localEntityIdSequenceName(name)) { "Missing or untrusted DNQ local ID sequence for $name" }
        val idField = cls.getProperty(LOCAL_ID)
        check(idField != null && idField.type == PropertyType.LONG && idField.isMandatory && idField.isNotNull &&
            idField.name == LOCAL_ID && !idField.isReadonly) { "Incompatible DNQ local ID field for $name" }
        val definition = index?.definition
        check(index?.type == SchemaClass.INDEX_TYPE.NOTUNIQUE.name && definition?.className == name &&
            definition.properties == listOf(LOCAL_ID) && definition.types.singleOrNull() == PropertyTypeInternal.LONG) {
            "Missing or incompatible DNQ local ID index $identityIndex"
        }
        managed[name] = cls
    }
    check(global.current(this) >= (ids.keys.maxOrNull()?.toLong() ?: -1L)) {
        "DNQ class ID allocator is behind installed classes"
    }
    val obsolete = linkedMapOf<String, TypeDeclaration>()
    for ((name, cls) in managed) {
        if (name in modeled) continue
        val parents = cls.superClassesNames
        check(parents.size in 1..2 && parents.first() == SchemaClass.VERTEX_CLASS_NAME &&
            cls.allSuperClasses.map { it.name }.toSet().size == cls.allSuperClasses.size) {
            "Unsupported obsolete DNQ hierarchy for $name: $parents"
        }
        val parent = parents.getOrNull(1)
        check(parent == null || parent in managed) { "Unproved obsolete DNQ parent $parent for $name" }
        // A retained child is detached before removal, subject to the empty-subtree guard.
        check(cls.allSubclasses.all { it.name in managed }) {
            "Obsolete DNQ class $name has a foreign descendant"
        }
        check(cls.declaredProperties.none { cleanup.isClientProperty(name, it.name) }) {
            "Client-owned field protects obsolete DNQ class $name"
        }
        val ancestry = mutableListOf<String>()
        var cursor = parent
        while (cursor != null) {
            check(cursor !in ancestry) { "Cyclic DNQ ancestry for $name" }
            ancestry.add(cursor)
            val ancestor = checkNotNull(managed[cursor]) { "Unproved DNQ ancestry for $name" }
            val chain = ancestor.superClassesNames
            check(chain.size in 1..2 && chain.first() == SchemaClass.VERTEX_CLASS_NAME) {
                "Unsupported DNQ ancestor $cursor for $name"
            }
            cursor = chain.getOrNull(1)
        }
        ancestry.reverse()
        check(cls.allSuperClasses.map { it.name }.toSet() == ancestry.toSet() + SchemaClass.VERTEX_CLASS_NAME) {
            "Inconsistent DNQ ancestry for $name"
        }
        obsolete[name] = TypeDeclaration(name, cls.isAbstract, ancestry, NATURAL)
    }
    return obsolete
}

/** Called in the migration writer only after scripts, row purge and retired-edge cleanup. */
internal fun DatabaseSessionEmbedded.dropEmptyEntityClasses(obsolete: Map<String, TypeDeclaration>) {
    if (obsolete.isEmpty()) return
    requireEmptyObsoleteTypes(obsolete.keys)
    for ((name, type) in obsolete) {
        val cls = checkNotNull(schema.getClass(name))
        check(cls.allSubclasses.none { it.name !in obsolete }) { "Retained descendant of obsolete DNQ entity $name" }
        check(type.ancestors.lastOrNull() == cls.superClassesNames.getOrNull(1)) {
            "Obsolete DNQ ancestry changed for $name"
        }
    }
    for ((name, _) in obsolete.entries.sortedByDescending { it.value.ancestors.size }) {
        schema.dropClass(name)
        // A subsequent class with this name gets a fresh global identity and a new local allocator.
        metadata.sequenceLibrary.dropSequence(localEntityIdSequenceName(name))
    }
}
