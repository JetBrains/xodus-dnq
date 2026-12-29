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

import jetbrains.shaded.exodus.ExodusException
import jetbrains.shaded.exodus.entitystore.PersistentEntity
import jetbrains.shaded.exodus.entitystore.QueryCancellingPolicy
import jetbrains.shaded.exodus.entitystore.tables.PropertyKey
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException

internal enum class BlobPhase { METADATA, COPY, VERIFY }
internal enum class BlobProblem { METADATA, OPEN, READ, LENGTH, CLOSE }
internal data class BlobIdentity(val entity: String, val name: String)
internal data class BlobSite(val phase: BlobPhase, val identity: BlobIdentity) {
    fun failure(problem: BlobProblem, bytesRead: Long? = null) = StrictBlobFailure(this, problem, bytesRead)
}

internal class StrictBlobFailure(
    val site: BlobSite, val problem: BlobProblem, val bytesRead: Long? = null
) : IllegalStateException(
    "${site.phase} SOURCE blob ${site.identity.name.diagnosticText()} " +
        "on entity ${site.identity.entity.diagnosticText()}: $problem" +
        (if (bytesRead != null) " after $bytesRead bytes" else "")
)

private val diagnosticControls = Regex("""[\\\p{Cc}\p{Zl}\p{Zp}]""")
private fun String.diagnosticText() = diagnosticControls.replace(this) {
    "\\u" + it.value.single().code.toString(16).padStart(4, '0')
}

/** A recorded source entry. Its opener belongs to the transaction that supplied its metadata. */
internal class StrictSourceBlob(
    val identity: BlobIdentity,
    val recordedLength: Long?,
    private val acquireStream: () -> InputStream?,
    private val checkContext: () -> Unit = {}
) {
    val name: String get() = identity.name

    /** Null denotes only an eligible source open failure explicitly permitted by the caller. */
    fun open(verification: Boolean, allowOpenFailure: Boolean): InputStream? {
        val site = BlobSite(if (verification) BlobPhase.VERIFY else BlobPhase.COPY, identity)
        site.requireUninterrupted(BlobProblem.OPEN)
        site.guard(BlobProblem.OPEN) { checkContext() }
        site.requireUninterrupted(BlobProblem.OPEN)
        val stream = try {
            acquireStream()
        } catch (error: Throwable) {
            if (inspectFailure(error).canSkipOpen && allowOpenFailure) return null
            throw site.failure(BlobProblem.OPEN)
        }
        if (stream == null) {
            site.requireUninterrupted(BlobProblem.OPEN)
            if (allowOpenFailure) return null
            throw site.failure(BlobProblem.OPEN)
        }
        val owned = SourceBlobInput(stream, site, recordedLength)
        if (Thread.currentThread().isInterrupted) owned.use { throw site.failure(BlobProblem.OPEN) }
        return owned
    }
}

/** Validate the primary table before enumerating decoded entries: getBlobs omits unresolved names. */
internal fun recordedSourceBlobs(entity: PersistentEntity): List<StrictSourceBlob> {
    val id = entity.id
    val site = BlobSite(BlobPhase.METADATA, BlobIdentity(id.toString(), "<entries>"))
    val tx = site.guard(BlobProblem.METADATA) {
        entity.transaction.also { check(it.isReadonly && !it.isFinished) }
    }
    val store = tx.store
    val entries = site.guard(BlobProblem.METADATA) {
        store.getBlobsTable(tx, id.typeId).primaryIndex.openCursor(tx.environmentTransaction).use { cursor ->
            val start = PropertyKey.propertyKeyToEntry(PropertyKey(id.localId, 0))
            if (cursor.getSearchKeyRange(start) != null) do {
                val key = PropertyKey.entryToPropertyKey(cursor.key)
                if (key.entityLocalId != id.localId) break
                val name = checkNotNull(store.getPropertyName(tx, key.propertyId))
                check(store.getPropertyId(tx, name, false) == key.propertyId)
            } while (cursor.next)
        }
        store.getBlobs(tx, entity)
    }
    return entries.map { entry ->
        val name = entry.first
        val handle = entry.second
        val identity = BlobIdentity(site.identity.entity, name)
        val length = site.copy(identity = identity).guard(BlobProblem.METADATA) {
            // Xodus empty, inline and inline-reference handles; external file lengths may be unknown.
            when (handle) {
                Long.MAX_VALUE -> 0L
                Long.MAX_VALUE - 1, Long.MAX_VALUE - 2 ->
                    store.getBlobSize(tx, entity, name).also { check(it in 0..Int.MAX_VALUE.toLong()) }
                else -> {
                    check(handle >= 0)
                    store.getBlobFileLength(handle, tx.environmentTransaction)?.also { check(it >= 0) }
                }
            }
        }
        StrictSourceBlob(identity, length, { store.getBlob(tx, entity, name) }) {
            check(!tx.isFinished && entity.transaction === tx)
            QueryCancellingPolicy.cancelIfNecessary(tx.queryCancellingPolicy)
        }
    }
}

/** Guards every read and release, including a caller that catches a read failure. */
private class SourceBlobInput(
    private val input: InputStream,
    private val site: BlobSite,
    private val recordedLength: Long?
) : InputStream() {
    private var bytesRead = 0L
    private var reachedEof = false
    private var readFailed = false
    private var readInterrupted = false
    private var closed = false

    override fun read(): Int = guardedRead { input.read().also { if (it >= 0) bytesRead++ } }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = guardedRead {
        val count = input.read(buffer, offset, length)
        if (length > 0 && count != -1 && count !in 1..length) throw site.failure(BlobProblem.READ)
        if (count > 0) bytesRead += count
        count
    }

    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        readFailed = true
        throw site.failure(BlobProblem.READ, bytesRead)
    }

    override fun close() {
        if (closed) return
        closed = true
        val preserveInterrupt = readInterrupted || Thread.currentThread().isInterrupted
        try {
            try {
                input.close()
            } catch (error: Throwable) {
                inspectFailure(error)
                throw site.failure(BlobProblem.CLOSE, bytesRead)
            }
            if (readFailed) throw site.failure(BlobProblem.READ, bytesRead)
            if (preserveInterrupt || Thread.currentThread().isInterrupted) {
                throw site.failure(BlobProblem.CLOSE, bytesRead)
            }
            if (!reachedEof) throw site.failure(BlobProblem.LENGTH, bytesRead)
        } finally {
            if (preserveInterrupt) Thread.currentThread().interrupt()
        }
    }

    private inline fun guardedRead(action: () -> Int): Int {
        readInterrupted = readInterrupted || Thread.currentThread().isInterrupted
        if (closed || readFailed || readInterrupted) {
            readFailed = true
            throw site.failure(BlobProblem.READ, bytesRead)
        }
        val count = try {
            action()
        } catch (error: Throwable) {
            readFailed = true
            if (inspectFailure(error).interrupted) readInterrupted = true
            throw site.failure(BlobProblem.READ, bytesRead)
        }
        readInterrupted = readInterrupted || Thread.currentThread().isInterrupted
        if (readInterrupted) {
            readFailed = true
            throw site.failure(BlobProblem.READ, bytesRead)
        }
        if (count == -1) reachedEof = true
        if (count == -1 && recordedLength != null && bytesRead != recordedLength) {
            readFailed = true
            throw site.failure(BlobProblem.LENGTH, bytesRead)
        }
        return count
    }
}

private fun BlobSite.requireUninterrupted(problem: BlobProblem) {
    if (Thread.currentThread().isInterrupted) throw failure(problem)
}

private inline fun <T> BlobSite.guard(problem: BlobProblem, action: () -> T): T = try {
    action()
} catch (error: Throwable) {
    inspectFailure(error)
    throw failure(problem)
}

private fun Throwable.isInterruption(): Boolean =
    this is InterruptedException || this is ClosedByInterruptException ||
        (this is InterruptedIOException && this !is SocketTimeoutException)

private data class FailureInspection(val canSkipOpen: Boolean, val interrupted: Boolean)

private fun inspectFailure(error: Throwable): FailureInspection {
    // Inspect types only. Bound the walk and fail closed if inspection itself fails.
    val thread = Thread.currentThread()
    var interrupted = thread.isInterrupted
    var ordinary = true
    val pending = ArrayDeque<Throwable>().apply { add(error) }
    try {
        repeat(32) {
            val current = pending.removeFirstOrNull() ?: return FailureInspection(ordinary && !interrupted, interrupted)
            if (current !is IOException && current.javaClass != ExodusException::class.java) ordinary = false
            interrupted = interrupted || current.isInterruption() || thread.isInterrupted
            try {
                current.cause?.let(pending::add)
                val suppressed = current.suppressed
                if (pending.size + suppressed.size > 32) ordinary = false
                for (i in 0 until minOf(suppressed.size, 32 - pending.size)) pending.add(suppressed[i])
            } catch (inspection: Throwable) {
                interrupted = interrupted || inspection.isInterruption()
                ordinary = false
            } finally {
                interrupted = interrupted || thread.isInterrupted
            }
        }
        return FailureInspection(false, interrupted)
    } finally {
        if (interrupted) thread.interrupt()
    }
}
