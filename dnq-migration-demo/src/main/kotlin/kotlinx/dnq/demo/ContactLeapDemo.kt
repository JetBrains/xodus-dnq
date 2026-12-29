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

import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.SimplePropertyValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.migration.DiskStartupMode.CREATE_ONLY
import kotlinx.dnq.migration.DiskStartupMode.MIGRATE_EXISTING
import kotlinx.dnq.migration.DiskStartupMode.OPEN_EXISTING
import kotlinx.dnq.migration.MigrationScript
import kotlinx.dnq.migration.bidirectional
import kotlinx.dnq.migration.requiredOne
import kotlinx.dnq.migration.zeroOrMany
import kotlinx.dnq.query.and
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import kotlinx.dnq.simple.email
import kotlinx.dnq.xdBlobStringProp
import kotlinx.dnq.xdLink0_N
import kotlinx.dnq.xdLink1
import kotlinx.dnq.xdRequiredStringProp
import kotlinx.dnq.xdSetProp
import java.nio.file.Path

private const val DATABASE = "directory"
private const val MARKER = "xd-1293-contact-leap"
private const val EXTRACT = "extract-contacts"
private const val PROMOTE = "promote-contacts"
private val directory = mapOf("Ada" to "ada@example.org", "Grace" to "grace@example.org")

class LegacyMember(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<LegacyMember>("Member")
    var name by xdRequiredStringProp(unique = true)
    var address by xdRequiredStringProp()
    var biography by xdBlobStringProp()
    var tags by xdSetProp<LegacyMember, String>()
}

class DirectoryContact(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<DirectoryContact>("Contact")
    var name by xdRequiredStringProp()
    var address by xdRequiredStringProp()
}

class DirectoryMember(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<DirectoryMember>("Member")
    var name by xdRequiredStringProp(unique = true)
    var biography by xdBlobStringProp()
    var tags by xdSetProp<DirectoryMember, String>()
    val customers by xdLink0_N(DirectoryCustomer::member)
}

class DirectoryCustomer(entity: Entity) : XdEntity(entity) {
    companion object : XdNaturalEntityType<DirectoryCustomer>("Customer") {
        override val compositeIndices = listOf(listOf(DirectoryCustomer::member, DirectoryCustomer::address))
    }
    var address by xdRequiredStringProp { email() }
    var member: DirectoryMember by xdLink1(DirectoryMember::customers)
}

private fun snapshot(base: Path) = readSeededDemo(base, DATABASE, MARKER) { db ->
    val ids = db.completedDemoScripts()
    val contacts = if (db.schema.existsClass("Contact")) db.countClass("Contact", false) else null
    val customers = if (db.schema.existsClass("Customer")) db.countClass("Customer", false) else 0L
    check(contacts == if (ids == setOf(EXTRACT)) directory.size.toLong() else null)
    check(customers == if (PROMOTE in ids) directory.size.toLong() else 0L)
    val members = db.activeTransaction.query("select from Member").use { rows ->
        rows.toList().associate { it.getProperty<String>("name") to it.asEntity().identity.toString() }
    }
    check(members.keys == directory.keys)
    ids to members
}

private fun checkDirectory(): Map<String, String> {
    val customers = DirectoryCustomer.all().toList()
    check(customers.size == directory.size)
    val result = customers.associate { it.member.name to it.address }
    check(result == directory)
    for (member in DirectoryMember.all().toList()) {
        check(member.biography == "Member: ${member.name}")
        check(member.tags == setOf("active", member.name))
        val address = directory.getValue(member.name)
        val found = DirectoryCustomer.filter { (it.member eq member) and (it.address eq address) }.toList().single()
        check(found == member.customers.toList().single())
    }
    return result
}

internal fun runContactLeap(base: Path, phase: DemoPhase) {
    if (phase == DemoPhase.CREATE) {
        XdModel.registerNode(LegacyMember)
        withDemoStore(base, DATABASE, CREATE_ONLY) { store ->
            store.transactional {
                for ((key, mail) in directory) LegacyMember.new {
                    name = key
                    address = mail.uppercase()
                    biography = "Member: $key"
                    tags = setOf("active", key)
                }
                MigrationDemoSeed.new { fingerprint = MARKER }
            }
        }
        check(snapshot(base).first.isEmpty())
        println("V1: seeded ${directory.size} directory members")
        return
    }

    val before = snapshot(base)
    val completed = before.first
    val v2 = phase == DemoPhase.MIGRATE
    val repeat = phase == DemoPhase.REPEAT
    check(when {
        v2 -> completed.isEmpty()
        repeat -> completed == setOf(EXTRACT, PROMOTE)
        else -> completed.isEmpty() || completed == setOf(EXTRACT)
    }) { "Invalid directory upgrade from $completed to $phase" }
    if (v2) XdModel.registerNodes(LegacyMember, DirectoryContact)
    else XdModel.registerNodes(DirectoryMember, DirectoryCustomer)

    val executions = mutableListOf<String>()
    val abort = IllegalStateException("Abort after customer creation")
    val extract = MigrationScript(EXTRACT) {
        executions += EXTRACT
        for (person in rows("Member")) create("Contact").apply {
            writeText("name", person.requireText("name"))
            writeText("address", person.requireText("address").lowercase())
        }
    }
    val promote = MigrationScript(PROMOTE) {
        executions += PROMOTE
        val members = rows("Member").associateBy { it.requireText("name") }
        val owner = bidirectional(requiredOne("Customer", "member"), zeroOrMany("Member", "customers")).forward
        for (contact in rows("Contact")) {
            val customer = create("Customer")
            customer.writeText("address", contact.requireText("address"))
            customer.setLink(owner, members.getValue(contact.requireText("name")))
            contact.delete()
        }
        check(rows("Customer").count() == members.size)
        if (phase == DemoPhase.FAIL) throw abort
    }
    val scripts = if (v2) listOf(extract) else listOf(extract, promote)
    val mode = if (repeat) OPEN_EXISTING else MIGRATE_EXISTING
    try {
        withDemoStore(base, DATABASE, mode, scripts) { store ->
            check(phase != DemoPhase.FAIL) { "Released services after an aborted upgrade" }
            if (repeat) {
                fun rejectAddress(candidate: String) = try {
                    store.transactional {
                        val owner = DirectoryMember.all().toList().single { it.name == "Ada" }
                        DirectoryCustomer.new { member = owner; address = candidate }
                    }
                    error("Invalid customer was accepted: $candidate")
                } catch (failure: ConstraintsValidationException) {
                    failure.causes.single()
                }
                check(rejectAddress(directory.getValue("Ada")) is UniqueIndexViolationException)
                check(rejectAddress("invalid") is SimplePropertyValidationException)
            }
            store.transactional(readonly = true) {
                if (v2) check(DirectoryContact.all().toList().associate { it.name to it.address } == directory)
                else checkDirectory()
            }
        }
    } catch (failure: IllegalStateException) {
        if (phase != DemoPhase.FAIL || failure !== abort) throw failure
    }
    val after = snapshot(base)
    check(after.second == before.second) { "Member identities changed" }
    check(executions == scripts.map { it.id }.filterNot { it in completed })
    check(after.first == if (phase == DemoPhase.FAIL) completed else scripts.map { it.id }.toSet())
    println("Directory $phase: completed=${after.first.sorted()}, executed=$executions")
}

internal fun compareContactLeap(direct: Path, stepped: Path) {
    XdModel.registerNodes(MigrationDemoSeed, DirectoryMember, DirectoryCustomer)
    fun read(base: Path): Map<String, String> {
        check(snapshot(base).first == setOf(EXTRACT, PROMOTE))
        return withDemoStore(base, DATABASE, OPEN_EXISTING) { store -> store.transactional(readonly = true) { checkDirectory() } }
    }
    val result = read(direct)
    check(result == read(stepped))
    println("Direct and stepped directory upgrades agree: $result")
}
