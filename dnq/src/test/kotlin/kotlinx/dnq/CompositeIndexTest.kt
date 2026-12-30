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
package kotlinx.dnq

import com.google.common.truth.Truth.assertThat
import jetbrains.exodus.database.exceptions.ConstraintsValidationException
import jetbrains.exodus.database.exceptions.UniqueIndexViolationException
import jetbrains.exodus.entitystore.Entity
import jetbrains.exodus.entitystore.youtrackdb.gremlin.GremlinQueryCollector
import kotlinx.dnq.query.and
import kotlinx.dnq.query.eq
import kotlinx.dnq.query.filter
import kotlinx.dnq.query.toList
import org.junit.Test
import kotlin.test.assertFailsWith

class CompositeIndexTest : DBTest() {

    class Service(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Service>()

        val defaultRoles by xdLink0_N(DefaultRole::service)
    }

    abstract class BaseRole(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<BaseRole>()

        var key by xdRequiredStringProp()
        var name by xdRequiredStringProp()
    }

    class DefaultRole(entity: Entity) : BaseRole(entity) {
        companion object : XdNaturalEntityType<DefaultRole>() {
            override val compositeIndices = listOf(
                    listOf(DefaultRole::service, DefaultRole::key)
            )
        }

        var service: Service by xdLink1(Service::defaultRoles)
    }

    class Role(entity: Entity) : BaseRole(entity) {
        companion object : XdNaturalEntityType<Role>() {
            override val compositeIndices = listOf(
                    listOf(Role::key),
                    listOf(Role::name)
            )
        }
    }

    class Assignment(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<Assignment>() {
            override val nonUniqueCompositeIndices = listOf(listOf(Assignment::service))
        }
        var service by xdLink0_1(Service)
        var reference by xdRequiredStringProp(unique = true, dbName = "service_targetEntityId")
    }

    @Test
    fun `a scalar with the former target suffix is independent of the indexed link`() {
        val assignment = transactional { Assignment.new { service = Service.new(); reference = "ref" } }
        transactional { assignment.service = null }
        transactional {
            assertThat(assignment.reference).isEqualTo("ref")
            assertThat(assignment.entity.propertyNames).contains("service_targetEntityId")
        }
        val failure = assertFailsWith<ConstraintsValidationException> {
            transactional { Assignment.new { reference = "ref" } }
        }
        val duplicate = failure.causes.single() as UniqueIndexViolationException
        assertThat(duplicate.type).isEqualTo("Assignment")
        assertThat(duplicate.propertyName).isEqualTo("service_targetEntityId")
    }

    abstract class IndexedBase(entity: Entity) : XdEntity(entity) {
        companion object : XdNaturalEntityType<IndexedBase>() {
            override val compositeIndices = listOf(listOf(IndexedBase::optionalCode))
        }
        var optionalCode by xdStringProp()
    }

    class IndexedChild(entity: Entity) : IndexedBase(entity) {
        companion object : XdNaturalEntityType<IndexedChild>()
    }

    @Test
    fun `otherwise optional ancestor indexed field is required in child constraints`() {
        val metadata = store.modelMetaData!!.getEntityMetaData(IndexedChild.entityType)!!
        assertThat(metadata.ownIndexes).isEmpty()
        assertThat(metadata.indexes.flatMap { it.fields }.map { it.name }).contains("optionalCode")
        val failure = assertFailsWith<ConstraintsValidationException> {
            transactional { IndexedChild.new() }
        }
        assertThat(failure.causes.toList()).isNotEmpty()
        transactional { IndexedChild.new { optionalCode = "present" } }
        assertFailsWith<ConstraintsValidationException> {
            transactional { IndexedChild.new { optionalCode = "present" } }
        }
    }

    override fun registerEntityTypes() {
        super.registerEntityTypes()
        XdModel.registerNodes(Service, BaseRole, DefaultRole, Role, IndexedBase, IndexedChild, Assignment)
    }

    @Test
    fun `creation of entities with not unique fields that are part of composite index should be possible`() {
        store.transactional {
            Service.new {
                defaultRoles.add(DefaultRole.new { key = "A"; name = "a" })
                defaultRoles.add(DefaultRole.new { key = "B"; name = "a" })
            }
            Service.new {
                defaultRoles.add(DefaultRole.new { key = "A"; name = "a" })
            }
        }
    }

    @Test
    fun `creation of entities with not unique composite index should fail`() {
        val e = assertFailsWith<ConstraintsValidationException> {
            store.transactional {
                Service.new {
                    defaultRoles.add(DefaultRole.new { key = "A"; name = "a" })
                    defaultRoles.add(DefaultRole.new { key = "A"; name = "b" })
                }
            }
        }
        assertThat(e.causes.count())
                .isEqualTo(1)
        assertThat(e.causes.single())
                .isInstanceOf(UniqueIndexViolationException::class.java)
    }

    @Test
    fun `ordinary startup publishes a reciprocal index with an inherited scalar`() {
        val (left, right) = transactional { Service.new() to Service.new() }
        val role = transactional { DefaultRole.new { key = "read"; name = "reader"; service = left } }

        fun checkOwners(expected: Service, nativeReads: Boolean) = store.transactional(readonly = true) {
            GremlinQueryCollector.withCollection {
                val before = GremlinQueryCollector.snapshot()
                for (owner in listOf(left, right)) {
                    val results = DefaultRole.filter { (it.key eq "read") and (it.service eq owner) }.toList()
                    assertThat(results).containsExactlyElementsIn(if (owner == expected) listOf(role) else emptyList())
                }
                assertThat(GremlinQueryCollector.countSince(before) {
                    it == "NativeLinkIndex(DefaultRole_key_out_DefaultRole__service_link_unique)"
                }).isEqualTo(if (nativeReads) 2 else 0)
            }
        }
        val property = "dnq.query.directLinkIndex.enabled"
        val previous = System.clearProperty(property)
        try {
            checkOwners(left, nativeReads = false)
            System.setProperty(property, "true")
            checkOwners(left, nativeReads = true)
            transactional { role.service = right }
            checkOwners(right, nativeReads = true)
            System.clearProperty(property)
            val duplicate = assertFailsWith<ConstraintsValidationException> {
                transactional { DefaultRole.new { key = "READ"; name = "another"; service = right } }
            }
            // Physical scalar-first ordering must not turn a link-first declaration into a key error.
            assertThat((duplicate.causes.single() as UniqueIndexViolationException).propertyName).isEqualTo("service")
            checkOwners(right, nativeReads = false)
        } finally {
            if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
        }
    }

    @Test
    fun `link that is part of a composite index must not be empty`() {
        val e = assertFailsWith<ConstraintsValidationException> {
            store.transactional {
                DefaultRole.new { key = "A"; name = "a" }
            }
        }
        assertThat(e.causes.map { it.message })
                .contains("Association [service] cannot be empty, because it's part of unique constraint")
    }

    @Test
    fun `definition of index by property of parent entity should be possible`() {
        store.transactional {
            Role.new { key = "A"; name = "a" }
            Role.new { key = "B"; name = "b" }
        }
    }

    @Test(expected = ConstraintsValidationException::class)
    fun `definition of index by property of parent entity should not be possible`() {
        store.transactional {
            Role.new { key = "A"; name = "a" }
            Role.new { key = "A"; name = "a" }
        }
    }
}
