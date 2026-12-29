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

import jetbrains.shaded.exodus.bindings.ComparableSet
import jetbrains.shaded.exodus.entitystore.Entity
import jetbrains.shaded.exodus.entitystore.EntityId
import jetbrains.shaded.exodus.entitystore.EntityRemovedInDatabaseException
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import kotlinx.dnq.migration.FreshImportSource
import kotlinx.dnq.migration.ImportId
import kotlinx.dnq.migration.ImportLinkRow
import kotlinx.dnq.migration.ImportLinks
import kotlinx.dnq.migration.ImportPayload
import kotlinx.dnq.migration.ImportReference
import kotlinx.dnq.migration.ImportRoleHints
import kotlinx.dnq.migration.ImportRow
import kotlinx.dnq.migration.SourceIdentityMetadata
import kotlinx.dnq.migration.isImportReservedPropertyName
import mu.KotlinLogging

private val log = KotlinLogging.logger { }
private const val PARENT_TO_CHILD_HINT = "__PARENT_TO_CHILD_LINK_NAME__"
private const val CHILD_TO_PARENT_HINT = "__CHILD_TO_PARENT_LINK_NAME__"

private class PropertyMappingCollision(val field: String, description: String) : IllegalArgumentException(description)

/** Ordinary name mapping follows the original copier's collision contract, even for omitted values. */
internal fun mappedPropertyNames(entity: Entity, mapPropertyName: (String) -> String): List<Pair<String, String>> {
    val destinations = HashSet<String>()
    val blobNames = entity.blobNames.toSet()
    return entity.propertyNames.asSequence()
        .filterNot { it == PARENT_TO_CHILD_HINT || it == CHILD_TO_PARENT_HINT }
        .map { source ->
            val target = mapPropertyName(source)
            if (!destinations.add(target)) throw PropertyMappingCollision(target,
                "Ordinary property destination collision on ${entity.id}: $source -> $target")
            if (target != source && (target in blobNames || isImportReservedPropertyName(target))) {
                throw PropertyMappingCollision(target,
                    "Renamed property destination collision on ${entity.id}: $source -> $target (blob/internal field)")
            }
            source to target
        }.toList()
}

/** Keeps the old two source traversals; DNQ alone owns all target sessions and schema writes. */
internal class XodusToOrientDataMigrator(
    private val xodus: PersistentEntityStore,
    private val mapPropertyName: (String) -> String = { it },
    private val printProgressAtLeastOnceIn: Long = 5_000,
) : FreshImportSource {
    override val identity: SourceIdentityMetadata = migrationIdentityState(xodus)
    private val committed = HashMap<ImportId, ImportReference>()

    private fun id(entity: Entity): ImportId = ImportId(entity.type, entity.id.typeId, entity.id.localId)

    override fun visitRows(types: Set<String>, batchSize: Int, inspectLinks: Boolean, visit: (List<ImportRow>) -> Unit) {
        require(batchSize > 0) { "Import batch size must be positive" }
        val batch = ArrayList<ImportRow>()
        xodus.withReadonlyTx { tx ->
            val entityTypes = tx.entityTypes.toSet()
            require(entityTypes.containsAll(types)) { "Missing Xodus entity types: ${types - entityTypes}" }
            entityTypes.filterTo(ArrayList()) { it in types }.forEachIndexed { typeIndex, type ->
                val entities = tx.getAll(type)
                val count = entities.size()
                var visited = 0L
                var lastProgress = System.currentTimeMillis()
                log.info { "$typeIndex/${types.size} $type $count entities to visit" }
                for (entity in entities) {
                    val values = LinkedHashMap<String, Any>()
                    var invalidField: String? = null
                    val mapping = try {
                        mappedPropertyNames(entity, mapPropertyName)
                    } catch (collision: PropertyMappingCollision) {
                        if (!inspectLinks) throw collision
                        invalidField = collision.field
                        emptyList()
                    }
                    for ((sourceName, targetName) in mapping) {
                        val raw = entity.getProperty(sourceName) ?: continue
                        // Retain original members; the bound writer handles conversion and collision checks.
                        values[targetName] = if (raw is ComparableSet<*>) {
                            LinkedHashSet<Any?>().also { members -> raw.forEach { member -> members.add(member) } }
                        } else raw
                    }
                    val payloads = LinkedHashMap<String, ImportPayload>()
                    for (name in entity.blobNames) {
                        payloads[name] = ImportPayload(entity.getBlobSize(name).takeIf { it >= 0 }) {
                            entity.getBlob(name) ?: error("Xodus blob disappeared: ${entity.id}:$name")
                        }
                    }
                    batch.add(ImportRow(id(entity), values, payloads,
                        if (inspectLinks) entity.linkNames.toSet() else emptySet(), invalidField))
                    visited++
                    if (batch.size == batchSize) {
                        visit(batch)
                        batch.clear()
                    }
                    if (System.currentTimeMillis() - lastProgress >= printProgressAtLeastOnceIn) {
                        log.info { "$typeIndex/${types.size} $type $visited/$count rows visited" }
                        lastProgress = System.currentTimeMillis()
                    }
                }
                log.info { "$typeIndex/${types.size} $type $visited rows visited" }
            }
            if (batch.isNotEmpty()) visit(batch)
        }
    }

    override fun recordCommitted(rows: List<ImportRow>, references: List<ImportReference>) {
        require(rows.size == references.size) { "Committed Xodus row/reference count differs" }
        for (index in rows.indices) {
            val row = rows[index]
            val reference = references[index]
            require(row.id == reference.id) { "Committed Xodus identity differs: ${row.id} != ${reference.id}" }
            require(committed.putIfAbsent(row.id, reference) == null) { "Duplicate committed Xodus identity ${row.id}" }
        }
    }

    override fun reference(id: ImportId): ImportReference =
        committed[id] ?: error("No committed target identity for Xodus entity $id")

    override fun visitLinks(types: Set<String>, visit: (ImportLinkRow) -> Unit) {
        xodus.withReadonlyTx { tx ->
            val entityTypes = tx.entityTypes.toSet()
            require(entityTypes.containsAll(types)) { "Missing Xodus entity types: ${types - entityTypes}" }
            entityTypes.filterTo(ArrayList()) { it in types }.forEachIndexed { typeIndex, type ->
                val entities = tx.getAll(type)
                val count = entities.size()
                var visited = 0L
                var lastProgress = System.currentTimeMillis()
                log.info { "$typeIndex/${types.size} $type $count entities to visit links" }
                for (entity in entities) {
                    val links = ArrayList<ImportLinks>()
                    for (name in entity.linkNames) {
                        val distinct = HashSet<EntityId>()
                        val targets = ArrayList<ImportReference>()
                        var removed = 0
                        var omitted = 0
                        for (target in entity.getLinks(name)) {
                            if (!distinct.add(target.id)) continue
                            val live = try {
                                tx.getEntity(target.id)
                            } catch (_: EntityRemovedInDatabaseException) {
                                removed++
                                continue
                            }
                            val targetId = id(live)
                            if (targetId.type !in types) {
                                omitted++
                                continue
                            }
                            targets.add(reference(targetId))
                        }
                        links.add(ImportLinks(name, targets, removed, omitted))
                    }
                    visit(ImportLinkRow(reference(id(entity)), links, ImportRoleHints(
                        entity.getProperty(PARENT_TO_CHILD_HINT) as String?,
                        entity.getProperty(CHILD_TO_PARENT_HINT) as String?)))
                    visited++
                    if (System.currentTimeMillis() - lastProgress >= printProgressAtLeastOnceIn) {
                        log.info { "$typeIndex/${types.size} $type $visited/$count rows visited for links" }
                        lastProgress = System.currentTimeMillis()
                    }
                }
                log.info { "$typeIndex/${types.size} $type $visited link rows visited" }
            }
        }
    }
}
