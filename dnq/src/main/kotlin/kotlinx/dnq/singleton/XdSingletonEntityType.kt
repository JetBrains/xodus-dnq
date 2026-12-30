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
package kotlinx.dnq.singleton

import kotlinx.dnq.XdEntity
import kotlinx.dnq.XdModel
import kotlinx.dnq.XdNaturalEntityType
import kotlinx.dnq.query.firstOrNull
import kotlinx.dnq.store.container.StaticStoreContainer
import kotlinx.dnq.store.container.StoreContainer

/** Written only on a native singleton provisioned before runtime initialization. */
internal const val SINGLETON_INIT_PENDING = "__DNQ_SINGLETON_INIT_PENDING__"

abstract class XdSingletonEntityType<XD : XdEntity>(entityTypeName: String? = null, storeContainer: StoreContainer = StaticStoreContainer) :
        XdNaturalEntityType<XD>(entityTypeName, storeContainer) {

    fun get() = XdModel.singletonEntitiesCache.getOrPut(this) {
        val existing = all().firstOrNull()
        if (existing == null) {
            new { initSingleton() }
        } else {
            if (existing.entity.getProperty(SINGLETON_INIT_PENDING) == true) {
                // Remove before invoking user code so a recursive get sees the same instance.
                // The initializer and removal commit or roll back together.
                existing.entity.deleteProperty(SINGLETON_INIT_PENDING)
                existing.initSingleton()
            }
            existing
        }
    }

    protected abstract fun XD.initSingleton()

}
