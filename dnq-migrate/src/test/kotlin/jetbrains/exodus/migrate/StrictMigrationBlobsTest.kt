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
import kotlin.test.*

class StrictMigrationBlobsTest {
    private val identity = BlobIdentity("1-2", "original\n\\private")

    @Test
    fun `empty and unknown size remain present and acquired streams close once`() {
        for ((bytes, length) in listOf(byteArrayOf() to 0L, byteArrayOf(3, 4) to 2L, byteArrayOf(5) to null)) {
            var opens = 0
            val probe = Probe(bytes)
            val blob = StrictSourceBlob(identity, length, { opens++; probe })
            assertEquals(identity.name, blob.name)
            assertContentEquals(bytes, assertNotNull(blob.open(false, true)).use { it.readAllBytes() })
            assertEquals(1, opens)
            assertEquals(1, probe.eof)
            assertEquals(1, probe.closes)
        }
    }

    @Test
    fun `only optional ordinary open failure can be omitted`() {
        val candidates = listOf<() -> InputStream?>({ null }, { throw secret() }, { throw SocketTimeoutException("private-payload") })
        for (acquire in candidates) {
            val blob = StrictSourceBlob(identity, 0, acquire)
            assertFailure(BlobProblem.OPEN, BlobPhase.COPY) { blob.open(false, false) }
            assertNull(blob.open(false, true))
            assertFailure(BlobProblem.OPEN, BlobPhase.VERIFY) { blob.open(true, false) }
            assertNull(blob.open(true, true))
        }
        for (error in listOf(IllegalStateException("private-payload"), IOException(AssertionError("private-payload")))) {
            val blob = StrictSourceBlob(identity, null, { throw error })
            assertFailure(BlobProblem.OPEN, BlobPhase.COPY) { blob.open(false, true) }
        }
    }

    @Test
    fun `cause inspection cannot omit interruption or uninspectable failure`() {
        val failures = listOf(
            IOException("private-payload", InterruptedException()) to true,
            IOException("private-payload").apply { addSuppressed(InterruptedIOException()) } to true,
            object : IOException("private-payload") {
                override val cause: Throwable get() = throw AssertionError("private-payload")
            } to false,
            object : IOException("private-payload") {
                override val cause: Throwable get() { Thread.currentThread().interrupt(); throw IOException("private-payload") }
            } to true
        )
        for ((error, interrupted) in failures) try {
            assertFailure(BlobProblem.OPEN, BlobPhase.COPY) {
                StrictSourceBlob(identity, null, { throw error }).open(false, true)
            }
            assertEquals(interrupted, Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `context and cancellation are never skippable`() {
        for (verification in listOf(false, true)) {
            var opens = 0
            val blob = StrictSourceBlob(identity, 0, { opens++; Probe(byteArrayOf()) }, {
                QueryCancellingPolicy.cancelIfNecessary(object : QueryCancellingPolicy {
                    override fun needToCancel() = true
                    override fun doCancel() = Thread.currentThread().interrupt()
                })
            })
            try {
                assertFailure(BlobProblem.OPEN, if (verification) BlobPhase.VERIFY else BlobPhase.COPY) {
                    blob.open(verification, true)
                }
                assertTrue(Thread.currentThread().isInterrupted)
                assertEquals(0, opens)
            } finally {
                Thread.interrupted()
            }
        }
        assertFailure(BlobProblem.OPEN, BlobPhase.COPY) {
            StrictSourceBlob(identity, 0, { fail("opened") }, { throw IOException("private-payload") }).open(false, true)
        }
    }

    @Test
    fun `opener interruption transfers ownership before failure and preserves close failure`() {
        val probe = Probe(byteArrayOf(), onClose = { throw secret() })
        try {
            val error = assertFailure(BlobProblem.OPEN, BlobPhase.COPY) {
                StrictSourceBlob(identity, 0, { probe.also { Thread.currentThread().interrupt() } }).open(false, true)
            }
            val close = assertIs<StrictBlobFailure>(error.suppressed.single())
            assertEquals(BlobProblem.CLOSE, close.problem)
            assertSafe(close)
            assertEquals(1, probe.closes)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `short acquired stream and stalled reads fail even with omission enabled`() {
        val short = Probe(byteArrayOf(1))
        val shortBlob = StrictSourceBlob(identity, 2, { short })
        val error = assertFailure(BlobProblem.LENGTH, BlobPhase.COPY) {
            assertNotNull(shortBlob.open(false, true)).use { it.readAllBytes() }
        }
        assertSafe(error)
        assertEquals(1L, error.bytesRead)
        assertTrue(error.message.orEmpty().contains("after 1 bytes"))
        assertEquals(1, short.closes)
        val stalled = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertFailure(BlobProblem.READ, BlobPhase.VERIFY) {
            assertNotNull(StrictSourceBlob(identity, null, { stalled }).open(true, true)).use { it.read(ByteArray(2)) }
        }
    }

    @Test
    fun `early close cannot claim a complete copy even at recorded length`() {
        val probe = Probe(byteArrayOf(7, 8))
        val stream = assertNotNull(StrictSourceBlob(identity, 1, { probe }).open(false, true))
        assertEquals(7, stream.read())
        val failure = assertFailure(BlobProblem.LENGTH, BlobPhase.COPY) { stream.close() }
        assertEquals(1L, failure.bytesRead)
        assertEquals(1, probe.closes)
        assertEquals(1, probe.consumed)
    }

    @Test
    fun `read failure cannot be caught to resume or report success`() {
        var reads = 0
        val probe = Probe(byteArrayOf(1), onRead = { reads++; throw secret() })
        val stream = assertNotNull(StrictSourceBlob(identity, 1, { probe }).open(false, true))
        assertFailure(BlobProblem.READ, BlobPhase.COPY) { stream.read() }
        assertFailure(BlobProblem.READ, BlobPhase.COPY) { stream.read(ByteArray(1)) }
        assertFailure(BlobProblem.READ, BlobPhase.COPY) { stream.close() }
        assertEquals(1, reads)
        assertEquals(1, probe.closes)
        stream.close()
    }

    @Test
    fun `skip is not allowed to bypass byte accounting`() {
        val probe = Probe(byteArrayOf(1))
        val stream = assertNotNull(StrictSourceBlob(identity, 1, { probe }).open(false, true))
        assertFailure(BlobProblem.READ, BlobPhase.COPY) { stream.skip(1) }
        assertFailure(BlobProblem.READ, BlobPhase.COPY) { stream.close() }
        assertEquals(0, probe.consumed)
        assertEquals(1, probe.closes)
    }

    @Test
    fun `interrupting read or close fails without exposing foreign exception`() {
        for (onClose in listOf(false, true)) try {
            val probe = Probe(byteArrayOf(), onRead = {
                if (!onClose) throw InterruptedIOException("private-payload")
            }, onClose = { if (onClose) Thread.currentThread().interrupt() })
            val stream = assertNotNull(StrictSourceBlob(identity, 0, { probe }).open(true, true))
            if (onClose) assertEquals(-1, stream.read())
            else assertFailure(BlobProblem.READ, BlobPhase.VERIFY) { stream.read() }
            assertFailure(if (onClose) BlobProblem.CLOSE else BlobProblem.READ, BlobPhase.VERIFY) {
                if (onClose) stream.close() else { stream.close(); stream.read() }
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(1, probe.closes)
        } finally {
            Thread.interrupted()
        }
    }

    private fun assertFailure(problem: BlobProblem, phase: BlobPhase, run: () -> Any?): StrictBlobFailure {
        val error = assertFailsWith<StrictBlobFailure> { run() }
        assertEquals(BlobSite(phase, identity), error.site)
        assertEquals(problem, error.problem)
        assertSafe(error)
        return error
    }

    private fun assertSafe(error: StrictBlobFailure) {
        assertNull(error.cause)
        assertFalse(error.stackTraceToString().contains("private-payload"))
        assertEquals(1, error.message.orEmpty().lines().size)
        assertTrue(error.message.orEmpty().contains("original\\u000a\\u005cprivate"))
    }

    private class Probe(
        private val bytes: ByteArray,
        private val onRead: () -> Unit = {},
        private val onClose: () -> Unit = {}
    ) : InputStream() {
        var consumed = 0
        var eof = 0
        var closes = 0
        override fun read(): Int {
            onRead()
            if (consumed == bytes.size) { eof++; return -1 }
            return bytes[consumed++].toInt() and 255
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val value = read()
            if (value >= 0) b[off] = value.toByte()
            return if (value >= 0) 1 else -1
        }
        override fun close() { closes++; onClose() }
    }

    private fun secret() = IOException("private-payload", IOException("private-payload-cause"))
}
