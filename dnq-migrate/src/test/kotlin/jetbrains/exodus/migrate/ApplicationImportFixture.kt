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

import jetbrains.exodus.entitystore.Entity
import jetbrains.shaded.exodus.entitystore.PersistentEntityStoreImpl
import jetbrains.shaded.exodus.entitystore.PersistentEntityStores
import jetbrains.shaded.exodus.entitystore.StoreTransaction
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupAssurances
import kotlinx.dnq.migration.DiskStartupMode
import kotlinx.dnq.migration.Migration
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.xdBlobProp
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdBooleanProp
import kotlinx.dnq.xdDoubleProp
import kotlinx.dnq.xdFloatProp
import kotlinx.dnq.xdIntProp
import kotlinx.dnq.xdLink0_1
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdSetProp
import kotlinx.dnq.xdStringProp
import kotlinx.dnq.xdRequiredStringProp
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

internal class ApplicationImportFixture(private val temporary: TemporaryFolder) : AutoCloseable {
    private val home: Path = temporary.newFolder().toPath()
    val sourceDirectory: Path = Files.createDirectory(home.resolve("source"))
    val targetDirectory: Path = Files.createDirectory(home.resolve("target"))
    private var store: PersistentEntityStoreImpl? = PersistentEntityStores.newInstance(sourceDirectory.toFile()) as PersistentEntityStoreImpl
    val storeName: String = store!!.name
    val databaseName = "imported"
    val target: FreshDiskTarget get() = FreshDiskTarget(targetDirectory, databaseName, "admin", "password", assurances)
    val source: XodusSource get() = XodusSource(sourceDirectory, storeName)
    val targetPath: Path get() = targetDirectory.resolve(databaseName)

    fun write(block: (StoreTransaction) -> Unit) {
        val current = checkNotNull(store) { "Source is already closed" }
        current.executeInTransaction { block(it) }
    }

    fun closeSource() {
        store?.close()
        store = null
    }

    fun import(options: XodusImportOptions = XodusImportOptions(autoIndexSimpleProperties = false),
               scripts: List<Migration> = emptyList(),
               map: (String) -> String = { it }) = run {
        closeSource()
        importXodus(source, target, scripts, options, map)
    }

    fun preflight(options: XodusImportOptions = XodusImportOptions(), map: (String) -> String = { it }) = run {
        closeSource()
        preflightXodus(source, options, map)
    }

    fun <T> withRuntime(scripts: List<Migration> = emptyList(), block: (com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl) -> T): T =
        StaticStoreContainer.withMigratedDiskStore(targetDirectory, databaseName, "admin", "password",
            DiskStartupMode.OPEN_EXISTING, assurances, scripts, autoIndexSimpleProperties = false, services = block)

    fun assertSourceRemains() {
        check(Files.isDirectory(sourceDirectory) && Files.list(sourceDirectory).use { it.findAny().isPresent })
    }

    override fun close() { closeSource() }

    companion object {
        val assurances = DiskStartupAssurances(true, true, true)
    }
}

internal inline fun <T> withImportModel(vararg types: XdNaturalEntityType<*>, block: () -> T): T {
    val hierarchy = XdModel.hierarchy.toMap()
    XdModel.hierarchy.clear()
    try {
        XdModel.registerNodes(*types)
        return block()
    } finally {
        XdModel.hierarchy.clear()
        XdModel.hierarchy.putAll(hierarchy)
    }
}

internal class ImportedItem(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedItem>("Item")
    var title by xdStringProp(indexed = true)
    var count by xdIntProp(indexed = false)
    var nextTargetEntityId by xdIntProp(dbName = "next_targetEntityId", indexed = false)
    var ratio by xdFloatProp(indexed = false)
    var measurement by xdDoubleProp(indexed = false)
    var enabled by xdBooleanProp(indexed = false)
    var tags by xdSetProp<ImportedItem, String>()
    var binary by xdBlobProp()
    var text by xdBlobStringProp()
    var next: ImportedItem? by xdLink0_1(ImportedItem)
}

internal class ImportedExtra(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedExtra>("Extra")
    var note by xdStringProp(indexed = false)
}

internal class ImportedLeft(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedLeft>("Left")
    var name by xdStringProp(indexed = false)
    var right: ImportedRight? by xdLink0_1(ImportedRight::left)
}

internal class ImportedRight(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedRight>("Right")
    var name by xdStringProp(indexed = false)
    var left: ImportedLeft? by xdLink0_1(ImportedLeft::right)
}

internal class ImportedUnique(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedUnique>("UniqueItem")
    var key by xdRequiredStringProp(unique = true, indexed = false)
}

internal class ImportedHub(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedHub>("Hub")
    val children by xdLink0_N(ImportedLeaf)
}

internal class ImportedLeaf(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<ImportedLeaf>("Leaf")
    var name by xdStringProp(indexed = false)
}
