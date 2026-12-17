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

import com.jetbrains.youtrackdb.internal.core.gremlin.YTDBGraph
import jetbrains.exodus.entitystore.youtrackdb.YTDBPersistentEntityStore
import jetbrains.exodus.entitystore.youtrackdb.YTDBStoreTransaction
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity

/**
 * Copyright 2006 - 2025 JetBrains s.r.o.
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
/**
 * These classes provide functionality for commiting a transaction every X changes.
 *
 * For example, you copy 1B entities, you do not want to copy them in the scope of a single transaction,
 * because when the transaction fails at the last entity, you have to start copying from the beginning.
 *
 * If you use a counting transaction and set it, commit every 100 entities. You just copy entity by entity,
 * increment() the transaction, and it will make sure to commit when necessary.
 *
 * @property commitEvery The number of changes increments before a commit is triggered.
 */
internal class CountingTransaction(
    private val store: YTDBPersistentEntityStore,
    private val commitEvery: Int
) {
    private var counter = 0
    private lateinit var txn : YTDBStoreTransaction

    var transactionsCommited: Long = 0
        private set

    fun increment() {
        counter++
        if (counter == commitEvery) {
            txn.flush()
            transactionsCommited++
            counter = 0
        }
    }

    fun begin() {
        txn = store.beginTransaction() as YTDBStoreTransaction
    }

    fun commit() {
        if (!txn.isFinished) {
            txn.commit()
            transactionsCommited++
        }
    }

    fun rollback() {
        if (!txn.isFinished) {
            txn.abort()
        }
    }

    fun newVertex(type: String, localEntityId: Long): YTDBVertexEntity {
        return txn.newEntity(type, localEntityId)
    }
}

internal fun YTDBGraph.requireIdleMigrationGraph() {
    checkTypedCopy(!tx().isOpen, "Typed migration requires an idle target graph transaction")
}

internal fun <R> YTDBPersistentEntityStore.withCountingTx(
    commitEvery: Int, typedGraph: YTDBGraph? = null, block: (CountingTransaction) -> R
): R {
    val tx = CountingTransaction(this, commitEvery)
    if (typedGraph != null) {
        check(currentTransaction == null)
        typedGraph.requireIdleMigrationGraph()
        return withTypedRelease({ currentTransaction?.takeUnless { it.isFinished }?.abort() }) {
            tx.begin()
            block(tx).also { tx.commit() }
        }
    }
    tx.begin()
    try {
        val result = block(tx)
        tx.commit()
        return result
    } catch(e: Throwable) {
        tx.rollback()
        throw e
    }
}