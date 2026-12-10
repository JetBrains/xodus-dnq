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

import com.jetbrains.youtrackdb.internal.core.record.impl.EntityImpl
import jetbrains.exodus.entitystore.youtrackdb.YTDBVertexEntity
import jetbrains.exodus.entitystore.youtrackdb.raw
import jetbrains.shaded.exodus.ExodusException
import jetbrains.shaded.exodus.entitystore.PersistentEntity
import jetbrains.shaded.exodus.entitystore.QueryCancellingPolicy
import jetbrains.shaded.exodus.entitystore.tables.PropertyKey
import jetbrains.shaded.exodus.env.Cursor
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.Arrays

internal enum class BlobPhase { METADATA, COPY, VERIFY }
internal enum class BlobSide { SOURCE, TARGET }
internal enum class BlobProblem { METADATA, OPEN, ABSENT, READ, WRITE, LENGTH, CLOSE, MISMATCH }

internal data class BlobIdentity(val entity: String, val name: String)

internal data class BlobSite(val phase: BlobPhase, val side: BlobSide, val identity: BlobIdentity) {
    fun failure(problem: BlobProblem) = StrictBlobFailure(this, problem)
}

internal class StrictBlobFailure(val site: BlobSite, val problem: BlobProblem) : IllegalStateException(
    "${site.phase} ${site.side} blob ${site.identity.name.diagnosticText()} " +
        "on entity ${site.identity.entity.diagnosticText()}: $problem"
)

private val diagnosticControls = Regex("""[\\\p{Cc}\p{Zl}\p{Zp}]""")
private fun String.diagnosticText() = diagnosticControls.replace(this) {
    "\\u" + it.value.single().code.toString(16).padStart(4, '0')
}

internal sealed interface BlobAcquisition {
    // Ownership transfers to the caller. Reads and close report only safe metadata.
    class Present(val stream: BlobInput) : BlobAcquisition
    data class Skipped(val site: BlobSite) : BlobAcquisition
}

internal sealed interface BlobCopy {
    data class Copied(val bytes: Long) : BlobCopy
    data class Skipped(val site: BlobSite) : BlobCopy
}

internal sealed interface BlobVerification {
    data object Matched : BlobVerification
    data class Skipped(val site: BlobSite) : BlobVerification
}

/** A recorded source entry. Acquire it only in the transaction that supplied its metadata. */
internal class StrictSourceBlob(
    val identity: BlobIdentity,
    val recordedLength: Long?,
    private val open: () -> InputStream?,
    private val checkContext: () -> Unit = {}
) {
    fun acquire(phase: BlobPhase, allowOpenFailure: Boolean = false): BlobAcquisition {
        val site = BlobSite(phase, BlobSide.SOURCE, identity)
        site.requireUninterrupted(BlobProblem.OPEN)
        site.guard(BlobProblem.OPEN) { checkContext() }
        site.requireUninterrupted(BlobProblem.OPEN)
        val stream = try {
            open()
        } catch (error: Throwable) {
            if (inspectFailure(error).canSkipOpen && allowOpenFailure) return BlobAcquisition.Skipped(site)
            throw site.failure(BlobProblem.OPEN)
        }
        if (stream != null) return site.own(stream)
        site.requireUninterrupted(BlobProblem.OPEN)
        if (allowOpenFailure) return BlobAcquisition.Skipped(site)
        throw site.failure(BlobProblem.OPEN)
    }
}

internal fun recordedSourceBlobs(entity: PersistentEntity, typedCopy: Boolean = false): List<StrictSourceBlob> {
    val id = entity.id
    val site = BlobSite(BlobPhase.METADATA, BlobSide.SOURCE, BlobIdentity(id.toString(), "<entries>"))
    fun <T> readMetadata(read: () -> T): T =
        if (typedCopy) withTypedBlobDiagnostic(metadataOnly = true) { site.guard(BlobProblem.METADATA, read) }
        else site.guard(BlobProblem.METADATA, read)

    val tx = readMetadata {
        entity.transaction.also { check(it.isReadonly && !it.isFinished) }
    }
    val store = tx.store
    // Xodus getBlobs omits rows with unresolved reverse names. Validate keys before decoding handles.
    val openCursor = { store.getBlobsTable(tx, id.typeId).primaryIndex.openCursor(tx.environmentTransaction) }
    val validateKeys = { cursor: Cursor ->
        val start = PropertyKey.propertyKeyToEntry(PropertyKey(id.localId, 0))
        if (cursor.getSearchKeyRange(start) != null) do {
            val key = PropertyKey.entryToPropertyKey(cursor.key)
            if (key.entityLocalId != id.localId) break
            val name = checkNotNull(store.getPropertyName(tx, key.propertyId))
            check(store.getPropertyId(tx, name, false) == key.propertyId)
        } while (cursor.next)
    }
    val entries = if (typedCopy) {
        val cursor = readMetadata(openCursor)
        withTypedRelease(cursor::close, TypedReleaseKind.BLOB_CURSOR_CLOSE) { readMetadata { validateKeys(cursor) } }
        readMetadata { store.getBlobs(tx, entity) }
    } else site.guard(BlobProblem.METADATA) {
        openCursor().use(validateKeys)
        store.getBlobs(tx, entity)
    }
    return entries.map { entry ->
        val (name, handle) = entry.first to entry.second
        val identity = BlobIdentity(site.identity.entity, name)
        val readLength = {
            site.copy(identity = identity).guard(BlobProblem.METADATA) {
                // These are the pinned Xodus empty, inline and inline-reference handles.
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
        }
        val length = if (typedCopy) withTypedBlobDiagnostic(metadataOnly = true, readLength) else readLength()
        StrictSourceBlob(identity, length, open = { store.getBlob(tx, entity, name) }, checkContext = {
            check(!tx.isFinished && entity.transaction === tx)
            // Keep the entity API's cancellation hook outside the skippable store open.
            QueryCancellingPolicy.cancelIfNecessary(tx.queryCancellingPolicy)
        })
    }
}

internal fun acquireTargetBlob(
    entity: YTDBVertexEntity, name: String, phase: BlobPhase, allowAbsent: Boolean = false
): BlobAcquisition {
    val identity = if (phase == BlobPhase.VERIFY) {
        val lookup = BlobSite(phase, BlobSide.TARGET, BlobIdentity("<unknown>", name))
        lookup.requireUninterrupted(BlobProblem.OPEN)
        lookup.guard(BlobProblem.OPEN) { BlobIdentity(entity.id.toString(), name) }
    } else BlobIdentity(entity.id.toString(), name)
    val site = BlobSite(phase, BlobSide.TARGET, identity)
    return acquireTargetBlob(site, allowAbsent, open = { entity.getBlob(name) }) {
        // Use the same vertex and bound session as getBlob. Visibility alone cannot prove absence.
        val record = entity.vertex.raw() as EntityImpl
        record.checkPropertyAccess(name) && !record.hasProperty(name)
    }
}

private fun acquireTargetBlob(
    site: BlobSite, allowAbsent: Boolean, open: () -> InputStream?, isAbsent: () -> Boolean
): BlobAcquisition {
    site.requireVerifyUninterrupted(BlobProblem.OPEN)
    val stream = site.guard(BlobProblem.OPEN, open)
    if (stream != null) return site.own(stream)
    site.requireVerifyUninterrupted(BlobProblem.OPEN)
    val absent = site.guard(BlobProblem.OPEN, isAbsent)
    site.requireVerifyUninterrupted(BlobProblem.OPEN)
    if (!absent) throw site.failure(BlobProblem.OPEN)
    if (!allowAbsent) throw site.failure(BlobProblem.ABSENT)
    return BlobAcquisition.Skipped(site)
}

private fun BlobSite.own(stream: InputStream): BlobAcquisition.Present {
    val owned = BlobInput(stream, this)
    if ((phase == BlobPhase.VERIFY || side == BlobSide.SOURCE) && Thread.currentThread().isInterrupted) {
        owned.use { throw failure(BlobProblem.OPEN) }
    }
    return BlobAcquisition.Present(owned)
}

internal fun verifyStrictBlob(
    source: StrictSourceBlob, target: YTDBVertexEntity, name: String, allowOpenFailure: Boolean = false
): BlobVerification = verifyStrictBlob(source, allowOpenFailure) {
    acquireTargetBlob(target, name, BlobPhase.VERIFY, allowOpenFailure)
}

internal fun verifyStrictBlob(
    source: StrictSourceBlob, target: BlobIdentity, allowOpenFailure: Boolean = false,
    isAbsent: () -> Boolean, open: () -> InputStream?
): BlobVerification = verifyStrictBlob(source, allowOpenFailure) {
    acquireTargetBlob(BlobSite(BlobPhase.VERIFY, BlobSide.TARGET, target), allowOpenFailure, open, isAbsent)
}

private inline fun verifyStrictBlob(
    source: StrictSourceBlob, allowOpenFailure: Boolean, acquireTarget: () -> BlobAcquisition
): BlobVerification = when (val acquired = source.acquire(BlobPhase.VERIFY, allowOpenFailure)) {
    is BlobAcquisition.Skipped -> BlobVerification.Skipped(acquired.site)
    is BlobAcquisition.Present -> acquired.stream.useForVerification { left ->
        when (val peer = acquireTarget()) {
            is BlobAcquisition.Skipped -> BlobVerification.Skipped(peer.site)
            is BlobAcquisition.Present -> peer.stream.useForVerification { right ->
                compareBlobs(source.recordedLength, left, right)
            }
        }
    }
}

private inline fun BlobInput.useForVerification(action: (BlobInput) -> BlobVerification): BlobVerification =
    use(action).also {
        // A normal close can restore an interrupt it observed on entry.
        site.requireUninterrupted(BlobProblem.CLOSE)
    }

private fun compareBlobs(recordedLength: Long?, left: BlobInput, right: BlobInput): BlobVerification {
    val source = ComparisonChunk(left)
    val target = ComparisonChunk(right)
    var mismatch = false
    while (true) {
        source.refill()
        target.refill()
        if (source.remaining == 0 && target.remaining == 0) break
        val count = minOf(source.remaining, target.remaining)
        if (count == 0) {
            // One side is at EOF. Drain the other without more reads on the finished side.
            mismatch = true
            source.consume(source.remaining)
            target.consume(target.remaining)
        } else {
            if (!mismatch && !Arrays.equals(
                    source.bytes, source.offset, source.offset + count,
                    target.bytes, target.offset, target.offset + count
                )
            ) mismatch = true
            source.consume(count)
            target.consume(count)
        }
    }
    if (recordedLength != null && left.bytesRead != recordedLength) throw left.site.failure(BlobProblem.LENGTH)
    if (mismatch) throw right.site.failure(BlobProblem.MISMATCH)
    return BlobVerification.Matched
}

private class ComparisonChunk(private val input: BlobInput) {
    val bytes = ByteArray(8192)
    var offset = 0
        private set
    private var end = 0
    val remaining: Int get() = end - offset

    fun refill() {
        if (remaining != 0 || input.reachedEof) return
        offset = 0
        end = input.read(bytes).coerceAtLeast(0)
    }

    fun consume(count: Int) {
        offset += count
    }
}

internal fun copyStrictBlob(
    source: StrictSourceBlob, target: YTDBVertexEntity, name: String, allowOpenFailure: Boolean = false
): BlobCopy = copyStrictBlob(source, BlobIdentity(target.id.toString(), name), allowOpenFailure) {
    target.setBlob(name, it)
}

internal fun copyStrictBlob(
    source: StrictSourceBlob, target: BlobIdentity, allowOpenFailure: Boolean = false,
    write: (InputStream) -> Unit
): BlobCopy = when (val acquired = source.acquire(BlobPhase.COPY, allowOpenFailure)) {
    is BlobAcquisition.Skipped -> BlobCopy.Skipped(acquired.site)
    is BlobAcquisition.Present -> acquired.stream.use { stream ->
        val sourceSite = BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source.identity)
        val targetSite = BlobSite(BlobPhase.COPY, BlobSide.TARGET, target)
        try {
            val borrowed = object : FilterInputStream(stream) {
                override fun close() = Unit
            }
            targetSite.guard(BlobProblem.WRITE) { write(borrowed) }
            targetSite.requireUninterrupted(BlobProblem.WRITE)
        } finally {
            if (stream.readInterrupted) Thread.currentThread().interrupt()
            // Attribute a read failure to this stream without trusting an exception from the writer.
            if (stream.readFailed) throw sourceSite.failure(BlobProblem.READ)
        }
        if (!stream.reachedEof || (source.recordedLength != null && stream.bytesRead != source.recordedLength)) {
            throw sourceSite.failure(BlobProblem.LENGTH)
        }
        BlobCopy.Copied(stream.bytesRead)
    }
}

/** One forward pass. Default InputStream bulk helpers route through these reads. */
internal class BlobInput(private val input: InputStream, internal val site: BlobSite) : InputStream() {
    var bytesRead: Long = 0
        private set
    var reachedEof = false
        private set
    var readFailed = false
        private set
    var readInterrupted = false
        private set
    private val sourceCopy = site.phase == BlobPhase.COPY && site.side == BlobSide.SOURCE
    private val verify = site.phase == BlobPhase.VERIFY
    private val checkInterrupt = sourceCopy || verify

    override fun read(): Int = readGuard { input.read().also { if (it >= 0) bytesRead++ } }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = readGuard {
        val count = input.read(buffer, offset, length)
        if (verify && length > 0 && count != -1 && count !in 1..length) throw site.failure(BlobProblem.READ)
        if (count > 0) bytesRead += count
        count
    }

    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        readFailed = true
        throw site.failure(BlobProblem.READ)
    }

    override fun close() {
        val preserveInterrupt = (verify || site.side == BlobSide.SOURCE) && Thread.currentThread().isInterrupted
        try {
            site.guard(BlobProblem.CLOSE) { input.close() }
            if (checkInterrupt && !preserveInterrupt) site.requireUninterrupted(BlobProblem.CLOSE)
        } finally {
            if (preserveInterrupt) Thread.currentThread().interrupt()
        }
    }

    private fun checkReadState() {
        if (!checkInterrupt) return
        readInterrupted = readInterrupted || Thread.currentThread().isInterrupted
        if (readFailed || readInterrupted) {
            readFailed = true
            throw site.failure(BlobProblem.READ)
        }
    }

    private inline fun readGuard(read: () -> Int): Int {
        checkReadState()
        val count = try {
            read()
        } catch (error: Throwable) {
            readFailed = true
            val failure = inspectFailure(error)
            if (checkInterrupt && failure.interrupted) readInterrupted = true
            throw site.failure(BlobProblem.READ)
        }
        checkReadState()
        if (count == -1) reachedEof = true
        return count
    }
}

private fun BlobSite.requireVerifyUninterrupted(problem: BlobProblem) {
    if (phase == BlobPhase.VERIFY) requireUninterrupted(problem)
}

private fun BlobSite.requireUninterrupted(problem: BlobProblem) {
    if (Thread.currentThread().isInterrupted) throw failure(problem)
}

private inline fun <T> BlobSite.guard(problem: BlobProblem, action: () -> T): T = try {
    action()
} catch (error: Throwable) {
    inspectFailure(error) // Restores observed interruption before the safe failure escapes.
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
        // Cause getters may clear the flag. Signal only after the walk finishes.
        if (interrupted) thread.interrupt()
    }
}
