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

import jetbrains.exodus.migrate.MigrationFieldKind.*
import jetbrains.shaded.exodus.bindings.ComparableSet
import jetbrains.shaded.exodus.entitystore.Entity
import jetbrains.shaded.exodus.entitystore.EntityId
import jetbrains.shaded.exodus.entitystore.EntityRemovedInDatabaseException
import jetbrains.shaded.exodus.entitystore.PersistentEntity
import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import kotlinx.dnq.migration.FreshImportSource
import kotlinx.dnq.migration.ImportId
import kotlinx.dnq.migration.ImportLinkRow
import kotlinx.dnq.migration.ImportLinks
import kotlinx.dnq.migration.ImportPayload
import kotlinx.dnq.migration.ImportReference
import kotlinx.dnq.migration.ImportRoleHints
import kotlinx.dnq.migration.ImportRow
import kotlinx.dnq.migration.ImportRowPass
import kotlinx.dnq.migration.SourceIdentityMetadata
import kotlinx.dnq.migration.isImportReservedPropertyName
import mu.KotlinLogging

private val log = KotlinLogging.logger { }
private const val PARENT_TO_CHILD_HINT = "__PARENT_TO_CHILD_LINK_NAME__"
private const val CHILD_TO_PARENT_HINT = "__CHILD_TO_PARENT_LINK_NAME__"

internal class ImportMappingFailure(val field: String, id: EntityId) :
    IllegalArgumentException("Invalid or colliding migration destination on $id: ${field.mapControls()}")

private fun String.mapControls() = if (none(Char::isISOControl)) this else filterNot(Char::isISOControl)

private fun String.isRepresentable() = codePoints().noneMatch { it in 0xD800..0xDFFF }

/** Keeps the two original source traversals; DNQ owns all target sessions and schema writes. */
internal class XodusToOrientDataMigrator(
    private val xodus: PersistentEntityStore,
    private val mapPropertyName: (String) -> String = { it },
    private val printProgressAtLeastOnceIn: Long = 5_000,
    private val mappings: TypedMigrationMappings? = null,
    private val allowSourceBlobOpenFailure: Boolean = false,
) : FreshImportSource {
    override val identity: SourceIdentityMetadata = migrationIdentityState(xodus)
    private val committed = HashMap<ImportId, ImportReference>()

    private fun id(entity: Entity): ImportId = ImportId(entity.type, entity.id.typeId, entity.id.localId)

    private val sourceTypeNames by lazy(LazyThreadSafetyMode.NONE) {
        identity.typeIds.entries.associate { (name, id) -> id to name }
    }

    private fun destination(entity: Entity, kind: MigrationFieldKind, original: String): String {
        val mapped = if (mappings == null) {
            if (kind == PROPERTY) mapPropertyName(original) else original
        } else mappings.destination(entity.type, kind, original)
        // The target plan owns physical validity, including escaped, owner-qualified links.
        if (mapped != original && (mapped.isBlank() || !mapped.isRepresentable() ||
                kind != LINK && isImportReservedPropertyName(mapped))) throw ImportMappingFailure(mapped, entity.id)
        return mapped
    }

    /** Project from original keys exactly once. Never open a vault stream while enumerating names. */
    private fun projectRow(entity: PersistentEntity, pass: ImportRowPass): ImportRow {
        val payloads = linkedMapOf<String, ImportPayload>()
        var appliedPayloads: MutableSet<String>? = null
        for (blob in recordedSourceBlobs(entity)) {
            val name = destination(entity, BLOB, blob.name)
            if (name != blob.name) (appliedPayloads ?: hashSetOf<String>().also { appliedPayloads = it }).add(name)
            val payload = ImportPayload(blob.recordedLength) {
                blob.open(pass != ImportRowPass.COPY, allowSourceBlobOpenFailure)
            }
            if (payloads.putIfAbsent(name, payload) != null) throw ImportMappingFailure(name, entity.id)
        }
        if (pass == ImportRowPass.VERIFY_BLOBS) return ImportRow(id(entity), emptyMap(), payloads)

        val values = linkedMapOf<String, Any>()
        var appliedProperties: MutableSet<String>? = null
        for (original in entity.propertyNames) {
            if (original == PARENT_TO_CHILD_HINT || original == CHILD_TO_PARENT_HINT) continue
            val name = destination(entity, PROPERTY, original)
            val raw = entity.getProperty(original) ?: continue
            val replacement = mappings?.explicitReplacement(entity.type, original, raw)
            val changed = name != original || replacement != null
            // Only an original overlap may use payload precedence. A matched value rule
            // must not disappear behind a payload even if it replaces a value with itself.
            if (name in values || name in payloads && (changed || name in appliedPayloads.orEmpty()) ||
                replacement != null && !replacement.isRepresentable()) throw ImportMappingFailure(name, entity.id)
            if (changed && mappings != null) {
                (appliedProperties ?: hashSetOf<String>().also { appliedProperties = it }).add(name)
            }
            values[name] = replacement ?: if (raw is ComparableSet<*>) {
                LinkedHashSet<Any?>().also { members -> raw.forEach { member -> members.add(member) } }
            } else raw
        }
        val names = if (pass == ImportRowPass.PREFLIGHT) linkedSetOf<String>() else null
        var appliedLinks: MutableSet<String>? = null
        if (names != null) for (original in entity.linkNames) {
            val name = destination(entity, LINK, original)
            if (!names.add(name)) throw ImportMappingFailure(name, entity.id)
            if (name != original) (appliedLinks ?: hashSetOf<String>().also { appliedLinks = it }).add(name)
        }
        return ImportRow(id(entity), values, payloads, names.orEmpty(),
            appliedProperties = appliedProperties.orEmpty(), appliedPayloads = appliedPayloads.orEmpty(),
            appliedLinks = appliedLinks.orEmpty())
    }

    override fun visitRows(types: Set<String>, batchSize: Int, pass: ImportRowPass, visit: (List<ImportRow>) -> Unit) {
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
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Xodus row scan interrupted")
                    val row = try {
                        projectRow(entity as PersistentEntity, pass)
                    } catch (failure: ImportMappingFailure) {
                        if (pass != ImportRowPass.PREFLIGHT) throw failure
                        ImportRow(id(entity), emptyMap(), emptyMap(), invalidMappedField = failure.field)
                    }
                    batch.add(row)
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
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("Xodus link scan interrupted")
                    val links = ArrayList<ImportLinks>()
                    val child = entity.getProperty(CHILD_TO_PARENT_HINT) as String?
                    val parent = entity.getProperty(PARENT_TO_CHILD_HINT) as String?
                    var mappedChild = child
                    var mappedParent: String? = null
                    for (original in entity.linkNames) {
                        val name = destination(entity, LINK, original)
                        val hinted = child == original
                        if (hinted) mappedChild = name
                        if (!hinted && child == name && mappings != null) {
                            throw ImportMappingFailure(name, entity.id)
                        }
                        val distinct = HashSet<EntityId>()
                        val targets = ArrayList<ImportReference>()
                        var removed = 0
                        var omitted = 0
                        for (target in entity.getLinks(original)) {
                            if (!distinct.add(target.id)) continue
                            // Hints name the two directions on different concrete types. Use the
                            // original target ID before omission and deletion filtering, not the
                            // declaring superclass, and do not traverse the same link twice.
                            if (hinted && parent != null && mappings != null) {
                                val type = sourceTypeNames[target.id.typeId] ?: throw ImportMappingFailure(parent, entity.id)
                                val inverse = mappings.destination(type, LINK, parent)
                                if (mappedParent != null && mappedParent != inverse) throw ImportMappingFailure(parent, entity.id)
                                mappedParent = inverse
                            }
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
                        links.add(ImportLinks(name, targets, removed, omitted,
                            applied = mappings != null && name != original))
                    }
                    visit(ImportLinkRow(reference(id(entity)), links, ImportRoleHints(mappedParent ?: parent, mappedChild)))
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
