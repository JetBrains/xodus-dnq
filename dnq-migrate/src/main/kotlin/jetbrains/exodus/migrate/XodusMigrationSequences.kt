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

import jetbrains.shaded.exodus.bindings.LongBinding
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import jetbrains.shaded.exodus.entitystore.PersistentStoreTransaction
import jetbrains.shaded.exodus.env.StoreConfig
import kotlinx.dnq.migration.SourceIdentityMetadata

/** Read persisted sequence rows only; obtaining an unsaved sequence handle would invent history. */
internal fun migrationIdentityState(source: PersistentEntityStore): SourceIdentityMetadata = source.withReadonlyTx { tx ->
    val environment = source.environment
    val rawTx = (tx as PersistentStoreTransaction).environmentTransaction
    val saved = linkedMapOf<String, Long>()
    if (environment.storeExists("sequences", rawTx)) {
        environment.openStore("sequences", StoreConfig.USE_EXISTING, rawTx).openCursor(rawTx).use { cursor ->
            while (cursor.next) {
                val key = cursor.key
                val name = String(key.bytesUnsafe, 0, key.length, Charsets.UTF_8)
                saved[name] = LongBinding.compressedEntryToLong(cursor.value)
            }
        }
    }
    val prefix = source.name
    val localPrefix = "$prefix.entities.sequences#"
    val typeIds = tx.entityTypes.associateWith { source.getEntityTypeId(it) }
    val locals = typeIds.mapValues { (_, id) -> saved["$localPrefix$id"] ?: -1L }
    val irrelevant = setOf(
        "$prefix.property.types.sequence", "$prefix.link.types.sequence",
        "$prefix.property.custom.types.sequence", "blob.handles.sequence"
    )
    val applications = saved.filterKeys { name ->
        val suffix = name.removePrefix(localPrefix)
        val localAllocator = name.startsWith(localPrefix) &&
            suffix.toIntOrNull()?.let { it >= 0 && it.toString() == suffix } == true
        name != "$prefix.entity.types.sequence" && name !in irrelevant && !localAllocator
    }
    SourceIdentityMetadata(typeIds, saved["$prefix.entity.types.sequence"], locals, applications)
}
