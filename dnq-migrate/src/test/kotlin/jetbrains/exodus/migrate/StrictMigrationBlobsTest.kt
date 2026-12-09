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

import jetbrains.shaded.exodus.entitystore.QueryCancellingPolicy
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import kotlin.test.*

class StrictMigrationBlobsTest {
    private val source = BlobIdentity("1-2", "original")
    private val target = BlobIdentity("4-5", "renamed")

    @Test
    fun `copy consumes one open once and treats empty and unknown lengths as present`() {
        for ((payload, length) in listOf(byteArrayOf(1, 2, 3) to 3L, byteArrayOf() to 0L, byteArrayOf(4) to null)) {
            val stream = Probe(payload)
            var opens = 0
            var writes = 0
            val blob = StrictSourceBlob(source, length, open = { opens++; stream })
            assertEquals(BlobCopy.Copied(payload.size.toLong()), copyStrictBlob(blob, target) {
                writes++
                assertEquals(0, stream.consumed)
                assertEquals(0, stream.eof)
                val actual = if (payload.isEmpty()) it.readAllBytes()
                else byteArrayOf(it.read().toByte()) + it.readAllBytes()
                assertContentEquals(payload, actual)
                it.close() // The helper still owns the source delegate.
                assertEquals(0, stream.closes)
            })
            assertEquals(1, opens)
            assertEquals(1, writes)
            assertEquals(payload.size, stream.consumed)
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `only ordinary source open failures can skip and do no further copy work`() {
        val site = BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source)
        for (open in listOf<() -> InputStream?>({ null }, { throw secret() }, { throw SocketTimeoutException() })) {
            var opens = 0
            val blob = StrictSourceBlob(source, 12, open = { opens++; open() })
            val denied = assertFailsWith<StrictBlobFailure> {
                copyStrictBlob(blob, target) { fail("unexpected write") }
            }
            assertEquals(1, opens)
            assertEquals(site, denied.site)
            assertEquals(BlobProblem.OPEN, denied.problem)
            assertSafe(denied)
            assertEquals(BlobCopy.Skipped(site), copyStrictBlob(blob, target, true) { fail("unexpected write") })
            assertEquals(2, opens)
        }
    }

    @Test
    fun `source open cannot skip interruption fatal runtime failure or failed cause inspection`() {
        val uninspectable = object : IOException("private-payload") {
            override val cause: Throwable get() = throw AssertionError("private-payload-cause")
        }
        for ((error, interrupted) in listOf(
            IOException(InterruptedException()) to true, IOException(AssertionError()) to false,
            IllegalStateException() to false, java.util.concurrent.CancellationException() to false,
            uninspectable to false
        )) {
            try {
                val blob = StrictSourceBlob(source, null, { throw error })
                val failure = assertFailsWith<StrictBlobFailure> { blob.acquire(BlobPhase.VERIFY, true) }
                assertEquals(BlobProblem.OPEN, failure.problem)
                assertEquals(interrupted, Thread.currentThread().isInterrupted)
                assertSafe(failure)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `interruption raised by source open cause inspection remains fatal`() {
        val failingGetters = listOf<() -> Nothing>(
            { Thread.currentThread().interrupt(); throw secret() },
            { throw InterruptedIOException("private-payload-cause") }
        )
        for (allowSkip in listOf(false, true)) for (getCause in failingGetters) {
            var opens = 0
            val error = object : IOException("private-payload") {
                override val cause: Throwable get() = getCause()
            }
            val blob = StrictSourceBlob(source, 0, { opens++; throw error })
            val failure = interruptedAt(BlobProblem.OPEN) {
                copyStrictBlob(blob, target, allowSkip) { fail("unexpected write") }
            }
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(1, opens)
        }
    }

    @Test
    fun `copy stops on short overlong early and skip paths without draining leftovers`() {
        for ((length, consume) in listOf(2L to -1, 0L to -1, 1L to 1, null to 0, null to 2)) {
            val stream = Probe(byteArrayOf(7))
            val blob = StrictSourceBlob(source, length, { stream })
            val failure = assertFailsWith<StrictBlobFailure> {
                copyStrictBlob(blob, target, true) {
                    when (consume) {
                        -1 -> it.readAllBytes()
                        1 -> assertEquals(7, it.read())
                        2 -> it.skip(1)
                    }
                }
            }
            assertEquals(if (consume == 2) BlobProblem.READ else BlobProblem.LENGTH, failure.problem)
            assertEquals(BlobSide.SOURCE, failure.site.side)
            assertEquals(if (consume == -1 || consume == 1) 1 else 0, stream.consumed)
            assertEquals(if (consume == -1) 1 else 0, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `read write and close errors retain only safe sites including suppressed close`() {
        for (problem in listOf(BlobProblem.READ, BlobProblem.WRITE, BlobProblem.CLOSE)) {
            val stream = Probe(byteArrayOf(7), brokenRead = problem == BlobProblem.READ, brokenClose = true)
            val failure = assertFailsWith<StrictBlobFailure> {
                copyStrictBlob(StrictSourceBlob(source, 1, { stream }), target, true) {
                    if (problem == BlobProblem.WRITE) throw unsafeFailure()
                    it.readAllBytes()
                }
            }
            assertEquals(problem, failure.problem)
            val side = if (problem == BlobProblem.WRITE) BlobSide.TARGET else BlobSide.SOURCE
            assertEquals(BlobSite(BlobPhase.COPY, side, if (side == BlobSide.TARGET) target else source), failure.site)
            if (problem != BlobProblem.CLOSE) {
                val release = assertIs<StrictBlobFailure>(failure.suppressed.single())
                assertEquals(BlobProblem.CLOSE, release.problem)
                assertEquals(source, release.site.identity)
            } else assertTrue(failure.suppressed.isEmpty())
            assertSafe(failure)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `flag-only cancellation does not open or write`() {
        val policy = object : QueryCancellingPolicy {
            override fun needToCancel() = true
            override fun doCancel() = Thread.currentThread().interrupt()
        }
        for (allowSkip in listOf(false, true)) {
            var opens = 0
            var writes = 0
            val blob = StrictSourceBlob(source, 0, { opens++; Probe(byteArrayOf()) }, {
                QueryCancellingPolicy.cancelIfNecessary(policy)
            })
            interruptedAt(BlobProblem.OPEN) { copyStrictBlob(blob, target, allowSkip) { writes++; it.read() } }
            assertEquals(0, opens)
            assertEquals(0, writes)
        }
    }

    @Test
    fun `interrupted opener closes its stream without calling the writer`() {
        for (allowSkip in listOf(false, true)) {
            var opens = 0
            var writes = 0
            val stream = Probe(byteArrayOf(), brokenClose = true)
            val blob = StrictSourceBlob(source, 0, { opens++; stream.also { Thread.currentThread().interrupt() } })
            val failure = interruptedAt(BlobProblem.OPEN) {
                copyStrictBlob(blob, target, allowSkip) { writes++; it.read() }
            }
            assertCloseAttachment(failure)
            assertEquals(1, opens)
            assertEquals(0, writes)
            assertEquals(0, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `flag-only read failure hides the result even if the writer catches it`() {
        for (allowSkip in listOf(false, true)) for (payload in listOf(byteArrayOf(), byteArrayOf(42))) {
            var reads = 0
            var first: Throwable? = null
            val stream = Probe(payload, onRead = { reads++; Thread.currentThread().interrupt() })
            interruptedAt(BlobProblem.READ) {
                copyStrictBlob(StrictSourceBlob(source, payload.size.toLong(), { stream }), target, allowSkip) {
                    first = runCatching { if (payload.isEmpty()) it.read(ByteArray(1)) else it.read() }.exceptionOrNull()
                    Thread.interrupted()
                    runCatching { it.read() }
                }
            }
            assertEquals(BlobProblem.READ, assertIs<StrictBlobFailure>(first).problem)
            assertEquals(1, reads)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `caught source read failure blocks cross-overload retry and retains only observed interruption`() {
        val site = BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source)
        val failures = listOf(
            ({ throw InterruptedIOException("private-payload") }) to true,
            ({ throw IOException("private-payload", InterruptedException()) }) to true,
            ({ throw IOException("private-payload").apply { addSuppressed(InterruptedIOException()) } }) to true,
            ({ Thread.currentThread().interrupt(); throw secret() }) to true,
            ({ throw secret() }) to false,
            ({ throw SocketTimeoutException("private-payload") }) to false,
            ({ throw CancellationException("private-payload") }) to false
        )
        for (allowSkip in listOf(false, true)) for (bulkFirst in listOf(false, true)) {
            for ((failRead, interrupted) in failures) for (attemptRetry in listOf(true, false)) {
                var opens = 0
                var reads = 0
                var first: StrictBlobFailure? = null
                var retry: Result<Int>? = null
                var interruptedBeforeClose = false
                val stream = Probe(byteArrayOf(42), brokenClose = true, onRead = {
                    if (++reads == 1) failRead()
                }, onClose = { interruptedBeforeClose = Thread.interrupted() })
                val blob = StrictSourceBlob(source, 1, { opens++; stream })
                try {
                    val failure = assertFailsWith<StrictBlobFailure> {
                        copyStrictBlob(blob, target, allowSkip) {
                            fun read(bulk: Boolean) = if (bulk) it.read(ByteArray(1)) else it.read()
                            first = runCatching { read(bulkFirst) }.exceptionOrNull() as? StrictBlobFailure
                            Thread.interrupted()
                            if (attemptRetry) retry = runCatching { read(!bulkFirst) }
                        }
                    }
                    assertEquals(1, reads, "delegate reads (allowSkip=$allowSkip, bulkFirst=$bulkFirst)")
                    assertEquals(0, stream.consumed)
                    val errors = mutableListOf(assertNotNull(first), failure)
                    if (attemptRetry) errors += assertIs<StrictBlobFailure>(assertNotNull(retry).exceptionOrNull())
                    for (error in errors) {
                        assertEquals(site, error.site)
                        assertEquals(BlobProblem.READ, error.problem)
                        assertSafe(error)
                    }
                    assertEquals(interrupted, interruptedBeforeClose)
                    assertEquals(interrupted, Thread.currentThread().isInterrupted)
                    assertCloseAttachment(failure)
                    assertEquals(1, opens)
                    assertEquals(1, stream.closes)
                } finally {
                    Thread.interrupted()
                }
            }
        }
    }

    @Test
    fun `flag-only writer failure survives close that clears the flag and throws`() {
        for (allowSkip in listOf(false, true)) {
            val stream = Probe(byteArrayOf(), brokenClose = true, onClose = { Thread.interrupted() })
            val failure = interruptedAt(BlobProblem.WRITE) {
                copyStrictBlob(StrictSourceBlob(source, 0, { stream }), target, allowSkip) {
                    it.read()
                    Thread.currentThread().interrupt()
                }
            }
            assertCloseAttachment(failure)
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `flag-only close failure prevents success`() {
        for (allowSkip in listOf(false, true)) {
            val stream = Probe(byteArrayOf(), onClose = Thread.currentThread()::interrupt)
            interruptedAt(BlobProblem.CLOSE) {
                copyStrictBlob(StrictSourceBlob(source, 0, { stream }), target, allowSkip) { it.read() }
            }
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    @Test
    fun `typed close interruption survives cause inspection without signaling early`() {
        for (allowSkip in listOf(false, true)) for (clearFlag in listOf(true, false)) {
            var opens = 0
            val getterFlags = mutableListOf<Boolean>()
            val error = object : InterruptedIOException("private-payload") {
                override val cause: Throwable?
                    get() {
                        getterFlags += if (clearFlag) Thread.interrupted() else Thread.currentThread().isInterrupted
                        return null
                    }
            }
            val stream = Probe(byteArrayOf(), onClose = { throw error })
            val blob = StrictSourceBlob(source, 0, { opens++; stream })
            val failure = interruptedAt(BlobProblem.CLOSE) {
                copyStrictBlob(blob, target, allowSkip) { assertEquals(-1, it.read()) }
            }
            assertTrue(failure.suppressed.isEmpty())
            assertEquals(listOf(false), getterFlags)
            assertEquals(1, opens)
            assertEquals(1, stream.eof)
            assertEquals(1, stream.closes)
        }
    }

    private fun interruptedAt(problem: BlobProblem, copy: () -> BlobCopy): StrictBlobFailure = try {
        val failure = assertFailsWith<StrictBlobFailure> { copy() }
        assertTrue(Thread.currentThread().isInterrupted)
        val site = if (problem == BlobProblem.WRITE) BlobSite(BlobPhase.COPY, BlobSide.TARGET, target)
        else BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source)
        assertEquals(site, failure.site)
        assertEquals(problem, failure.problem)
        assertSafe(failure)
        failure
    } finally {
        Thread.interrupted()
    }

    private fun assertCloseAttachment(failure: StrictBlobFailure) {
        val release = assertIs<StrictBlobFailure>(failure.suppressed.single())
        assertEquals(BlobSite(BlobPhase.COPY, BlobSide.SOURCE, source), release.site)
        assertEquals(BlobProblem.CLOSE, release.problem)
        assertSafe(release)
    }

    private class Probe(
        private val payload: ByteArray, private val brokenRead: Boolean = false, private val brokenClose: Boolean = false,
        private val onEof: () -> Unit = {}, private val onClose: () -> Unit = {}, private val onRead: () -> Unit = {}
    ) : InputStream() {
        var consumed = 0
        var eof = 0
        var closes = 0

        override fun read(): Int {
            onRead()
            if (brokenRead) throw unsafeFailure()
            if (consumed < payload.size) return payload[consumed++].toInt() and 255
            eof++
            onEof()
            return -1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val next = read()
            if (next < 0) return -1
            buffer[offset] = next.toByte()
            return 1
        }

        override fun close() {
            closes++
            onClose()
            if (brokenClose) throw unsafeFailure()
        }
    }

    private fun assertSafe(error: StrictBlobFailure) {
        assertNull(error.cause)
        assertFalse(error.stackTraceToString().contains("private-payload"))
    }

    companion object {
        private fun unsafeFailure() =
            BlobSite(BlobPhase.VERIFY, BlobSide.TARGET, BlobIdentity("private-payload", "forged"))
                .failure(BlobProblem.ABSENT).apply {
                    initCause(secret())
                    addSuppressed(secret())
                }

        private fun secret() = IOException("/private-payload", IOException("private-payload-cause")).apply {
            addSuppressed(IOException("private-payload-suppressed"))
        }
    }
}
