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
package jetbrains.exodus.entitystore.youtrackdb.iterate

import jetbrains.exodus.entitystore.youtrackdb.YTDBEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransaction
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity

/** Opens the chosen form on demand and lets the outer iterator own disposal. */
internal class FirstPullVertices(
    private val store: YTDBEntityStore,
    private var start: ((YTDBStoreTransaction) -> YTDBEntityIterator)?,
) : Iterator<YTDBVertexEntity> {

    private var source = YTDBEntityIterator.EMPTY

    private fun source(): YTDBEntityIterator {
        val initialize = start ?: return source
        // Cancel startup before invoking it so a failed probe is never retried.
        start = null
        source = initialize(store.requireActiveTransaction())
        return source
    }

    override fun hasNext(): Boolean = source().hasNext()

    // Both forms supply only YTDBVertexEntity instances to YTDBEntityIterator.
    override fun next(): YTDBVertexEntity = source().next() as YTDBVertexEntity

    fun asEntityIterator() = YTDBEntityIterator(this, disposeResources = ::dispose)

    private fun dispose() {
        start = null
        val opened = source
        source = YTDBEntityIterator.EMPTY
        opened.dispose()
    }
}
