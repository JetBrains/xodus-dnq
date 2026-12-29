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
package kotlinx.dnq.demo

import com.jetbrains.teamsys.dnq.database.TransientEntityStoreImpl
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationContext
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.parent
import kotlinx.dnq.migration.children
import kotlinx.dnq.query.XdMutableQuery
import kotlinx.dnq.query.toList
import kotlinx.dnq.xdChildren0_N
import kotlinx.dnq.xdParent
import kotlinx.dnq.xdRequiredStringProp
import java.nio.file.Path

private const val DATABASE = "folders"
private const val SEED_MARKER = "xd-1293-parent-child-demo"
private const val CHILD = "Guide"
private const val OLD_FOLDER = "Drafts"
private const val NEW_FOLDER = "Published"
private const val MOVE = "move-guide-to-published"
private const val OBSERVE = "check-guide-folder-move"
private const val PARENT_ROLE = "__PARENT_TO_CHILD_LINK_NAME__"
private const val CHILD_ROLE = "__CHILD_TO_PARENT_LINK_NAME__"
private val folders = listOf(OLD_FOLDER, NEW_FOLDER)
private val seeded = mapOf("Changelog" to NEW_FOLDER, CHILD to OLD_FOLDER, "Notes" to OLD_FOLDER)
private val moved = seeded + (CHILD to NEW_FOLDER)
private val completed = setOf(MOVE, OBSERVE)
private val folderOwnership = parent("Document", "folder") opposite children("Folder", "documents")

internal fun runParentChildDemo(base: Path, phase: DemoPhase) {
    XdModel.registerNode(Folder)
    XdModel.registerNode(FolderDocument)
    val create = phase == DemoPhase.CREATE
    val repeat = phase == DemoPhase.REPEAT
    val fail = if (phase == DemoPhase.FAIL) IllegalStateException("Demo failure after observing the folder move") else null
    if (!create) check(readFolderHistory(base) == if (repeat) completed else emptySet()) {
        "Unexpected script history for the selected folder launch"
    }

    var moveRuns = 0
    var observerRuns = 0
    val scripts = if (create) emptyList() else listOf(
        MigrationScript(MOVE) {
            check(!repeat && ++moveRuns == 1) { "Unexpected execution of '$MOVE'" }
            checkOwnership(seeded)
            val document = query("Document").single { it.getStringNotNull("name") == CHILD }
            val published = query("Folder").single { it.getStringNotNull("name") == NEW_FOLDER }
            document.setLink(folderOwnership.left, published)
        },
        MigrationScript(OBSERVE) {
            check(!repeat && ++observerRuns == 1) { "Unexpected execution of '$OBSERVE'" }
            checkOwnership(moved)
            if (fail != null) throw fail
        },
    )

    val expectMove = !create && fail == null
    val expected = if (expectMove) moved else seeded
    if (fail != null) {
        val failure = runCatching {
            withDemoStore(base, DATABASE, OPEN_EXISTING, scripts) { error("Startup released the application after failure") }
        }.exceptionOrNull() ?: error("Startup did not fail after the folder move")
        if (generateSequence(failure) { it.cause }.none { it === fail }) throw failure
        withDemoStore(base, DATABASE, OPEN_EXISTING) { it.checkApplicationOwnership(expected) }
    } else {
        withDemoStore(base, DATABASE, if (create) CREATE_ONLY else OPEN_EXISTING, scripts) { store ->
            if (create) store.transactional {
                val byName = folders.associateWith { label -> Folder.new { name = label } }
                for ((title, label) in seeded) FolderDocument.new { name = title; folder = byName.getValue(label) }
                MigrationDemoSeed.new { fingerprint = SEED_MARKER }
            }
            store.checkApplicationOwnership(expected)
        }
    }
    val expectedRuns = if (phase == DemoPhase.MIGRATE || fail != null) 1 else 0
    check(moveRuns == expectedRuns && observerRuns == expectedRuns) { "Unexpected script execution counts" }
    val history = readFolderHistory(base)
    check(history == if (expectMove) completed else emptySet()) { "Unexpected persisted folder history: $history" }
    println("Parent–child folder ${phase.title}: completed=${history.sorted()}; move executions=$moveRuns; observer executions=$observerRuns")
    for ((document, folder) in expected) println("$document -> $folder")
}

private fun MigrationContext.checkOwnership(expected: Map<String, String>) {
    val (folderLink, documentsLink) = folderOwnership
    val parents = query("Document").associate { it.getStringNotNull("name") to it.getLink(folderLink)?.getStringNotNull("name") }
    val children = query("Folder").associate { folder ->
        folder.getStringNotNull("name") to folder.getLinks(documentsLink).map { it.getStringNotNull("name") }.toSet()
    }
    check(parents == expected && children == members(expected)) { "Unexpected pending folder ownership: $parents / $children" }
}

private fun TransientEntityStoreImpl.checkApplicationOwnership(expected: Map<String, String>) = transactional {
    val parents = FolderDocument.all().toList().associate { it.name to it.folder.name }
    val children = Folder.all().toList().associate { folder ->
        folder.name to folder.documents.toList().map { it.name }.toSet()
    }
    check(parents == expected && children == members(expected)) { "Unexpected stored folder ownership: $parents / $children" }
}

private fun members(ownership: Map<String, String>): Map<String, Set<String>> =
    ownership.entries.groupBy({ it.value }, { it.key }).mapValues { it.value.toSet() }

private fun readFolderHistory(base: Path): Set<String> = readSeededDemo(base, DATABASE, SEED_MARKER) { session ->
    val tx = session.activeTransaction
    val documents = tx.query("select name, $PARENT_ROLE, $CHILD_ROLE from Document order by name").use { rows ->
        rows.toList().map { row ->
            check(row.getProperty<String>(PARENT_ROLE) == "documents" && row.getProperty<String>(CHILD_ROLE) == "folder") {
                "Missing or unexpected stored parent roles"
            }
            row.getProperty<String>("name")
        }
    }
    val installedFolders = tx.query("select name from Folder order by name").use { rows ->
        rows.toList().map { it.getProperty<String>("name") }
    }
    check(documents == seeded.keys.sorted() && installedFolders == folders) { "Incomplete parent–child demo seed" }
    session.completedDemoScripts()
}

class Folder(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<Folder>()

    var name by xdRequiredStringProp()
    val documents: XdMutableQuery<FolderDocument> by xdChildren0_N(FolderDocument::folder)
}

class FolderDocument(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<FolderDocument>("Document")

    var name by xdRequiredStringProp()
    var folder: Folder by xdParent(Folder::documents)
}
