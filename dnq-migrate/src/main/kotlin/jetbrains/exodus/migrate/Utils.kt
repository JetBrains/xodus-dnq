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

import jetbrains.shaded.exodus.entitystore.PersistentEntityStore
import jetbrains.shaded.exodus.entitystore.StoreTransaction

/** Releases owned handles in reverse order while retaining every failure. */
internal class MigrationResources {
    private val releases = ArrayDeque<() -> Unit>()

    fun <T> own(resource: T, release: (T) -> Unit): T {
        releases.addFirst { release(resource) }
        return resource
    }

    fun release(primary: Throwable?): Throwable? {
        var failure = primary
        while (releases.isNotEmpty()) {
            try {
                releases.removeFirst().invoke()
            } catch (closeFailure: Throwable) {
                if (failure == null) failure = closeFailure
                else if (failure !== closeFailure) failure.addSuppressed(closeFailure)
            }
        }
        return failure
    }
}

fun <R> PersistentEntityStore.withReadonlyTx(block: (StoreTransaction) -> R): R {
    val tx = beginReadonlyTransaction()
    try {
        val result = block(tx)
        tx.abort()
        return result
    } catch (error: Throwable) {
        if (!tx.isFinished) try {
            tx.abort()
        } catch (abortFailure: Throwable) {
            if (abortFailure !== error) error.addSuppressed(abortFailure)
        }
        throw error
    }
}
