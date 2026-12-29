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
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.IdentityHashMap

/** Releases owned handles in reverse order while retaining every failure. */
internal class MigrationResources(private val typed: Boolean = false) {
    private val releases = ArrayDeque<Pair<String, () -> Unit>>()

    fun <T> own(resource: T, kind: String = "resource close", release: (T) -> Unit): T {
        releases.addFirst(kind to { release(resource) })
        return resource
    }

    fun release(primary: Throwable?): Throwable? {
        var failure = primary
        var interrupted = Thread.currentThread().isInterrupted || primary.isMigrationInterruption()
        while (releases.isNotEmpty()) {
            val (kind, close) = releases.removeFirst()
            try {
                close()
            } catch (closeFailure: Throwable) {
                interrupted = interrupted || closeFailure.isMigrationInterruption()
                val secondary = if (typed) MigrationReleaseFailure(kind, closeFailure) else closeFailure
                failure = if (failure == null) secondary else attachMigrationRelease(failure, secondary)
            } finally {
                interrupted = interrupted || Thread.currentThread().isInterrupted
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return failure
    }
}

internal class MigrationReleaseFailure(val kind: String, cause: Throwable) :
    IllegalStateException("Xodus import $kind failed", cause)

/** A suppression-disabled foreign primary cannot swallow a release failure. */
internal class MigrationReleaseChain(primary: Throwable, release: Throwable) :
    IllegalStateException("Xodus import failed and release failed", primary) {
    init { addSuppressed(release) }
}

internal fun attachMigrationRelease(primary: Throwable, secondary: Throwable): Throwable {
    if (primary === secondary) return primary
    val before = primary.suppressed.size
    try {
        primary.addSuppressed(secondary)
    } catch (_: Throwable) {
        return MigrationReleaseChain(primary, secondary)
    }
    return if (primary.suppressed.size > before) primary else MigrationReleaseChain(primary, secondary)
}

internal fun Throwable?.isMigrationInterruption(): Boolean {
    if (this == null) return false
    val seen = IdentityHashMap<Throwable, Boolean>()
    val pending = ArrayDeque<Throwable>()
    pending.addLast(this)
    while (pending.isNotEmpty() && seen.size < 32) {
        val current = pending.removeFirst()
        if (seen.put(current, true) != null) continue
        if (current is InterruptedException || current is ClosedByInterruptException ||
            (current is InterruptedIOException && current !is SocketTimeoutException)) return true
        val cause = try { current.cause } catch (inspection: Throwable) {
            if (inspection.isDirectMigrationInterruption()) return true
            null
        }
        if (cause != null && pending.size < 32) pending.addLast(cause)
        val suppressed = try { current.suppressed } catch (inspection: Throwable) {
            if (inspection.isDirectMigrationInterruption()) return true
            emptyArray()
        }
        for (secondary in suppressed) {
            if (seen.size + pending.size >= 32) break
            pending.addLast(secondary)
        }
    }
    return false
}

private fun Throwable.isDirectMigrationInterruption(): Boolean =
    this is InterruptedException || this is ClosedByInterruptException ||
        (this is InterruptedIOException && this !is SocketTimeoutException)

/** Release once, including when a successful read's release is the first failure. */
internal inline fun <T> withMigrationRelease(release: () -> Unit, work: () -> T): T {
    var failure: Throwable? = null
    var result: T? = null
    try {
        result = work()
    } catch (problem: Throwable) {
        failure = problem
    }
    var interrupted = Thread.currentThread().isInterrupted || failure.isMigrationInterruption()
    try {
        release()
    } catch (closeFailure: Throwable) {
        interrupted = interrupted || closeFailure.isMigrationInterruption()
        failure = if (failure == null) closeFailure else attachMigrationRelease(failure, closeFailure)
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
    if (failure != null) throw failure
    @Suppress("UNCHECKED_CAST")
    return result as T
}

fun <R> PersistentEntityStore.withReadonlyTx(block: (StoreTransaction) -> R): R {
    val tx = beginReadonlyTransaction()
    return withMigrationRelease({ if (!tx.isFinished) tx.abort() }) { block(tx) }
}
