package ceui.pixiv.download.backend

import android.app.Application
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WriteHandleLifecycleTest {

    private class TrackingStream(private val events: MutableList<String>) : OutputStream() {
        val bytes = ByteArrayOutputStream()
        var closeFailure: Throwable? = null

        override fun write(b: Int) {
            bytes.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            bytes.write(b, off, len)
        }

        override fun close() {
            events += "close"
            closeFailure?.let { throw it }
        }
    }

    private fun handle(
        stream: OutputStream,
        events: MutableList<String>,
        onFinish: () -> Unit = { events += "finish" },
        onAbort: () -> Unit = { events += "abort" },
    ): StorageBackend.WriteHandle =
        StorageBackend.WriteHandle(Uri.EMPTY, stream, onFinish, onAbort)

    @Test
    fun `success closes stream once then finishes and returns block result`() {
        val events = mutableListOf<String>()
        val stream = TrackingStream(events)

        val result = handle(stream, events).writeAndCommit { out ->
            out.write(byteArrayOf(1, 2, 3))
            events += "write"
            42
        }

        assertEquals(42, result)
        assertArrayEquals(byteArrayOf(1, 2, 3), stream.bytes.toByteArray())
        assertEquals(listOf("write", "close", "finish"), events)
    }

    @Test
    fun `default no-op finish commits without aborting`() {
        val events = mutableListOf<String>()
        val stream = TrackingStream(events)
        val handle = StorageBackend.WriteHandle(
            Uri.EMPTY,
            stream,
            onAbort = { events += "abort" },
        )

        handle.writeAndCommit { it.write(1) }

        assertEquals(listOf("close"), events)
    }

    @Test
    fun `write failure closes once aborts once and keeps original error when cleanup throws`() {
        val events = mutableListOf<String>()
        val stream = TrackingStream(events).apply {
            closeFailure = IllegalStateException("close failed")
        }
        val failure = IOException("disk full")
        val handle = StorageBackend.WriteHandle(
            Uri.EMPTY,
            stream,
            onFinish = { events += "finish" },
            onAbort = {
                events += "abort"
                throw SecurityException("abort failed")
            },
        )

        val thrown = try {
            handle.writeAndCommit {
                events += "write"
                throw failure
            }
            null
        } catch (t: Throwable) {
            t
        }

        assertSame(failure, thrown)
        assertEquals(listOf("write", "close", "abort"), events)
    }

    @Test
    fun `finish failure closes once aborts once and keeps finish error`() {
        val events = mutableListOf<String>()
        val stream = TrackingStream(events)
        val failure = SecurityException("publish failed")
        val handle = StorageBackend.WriteHandle(
            Uri.EMPTY,
            stream,
            onFinish = {
                events += "finish"
                throw failure
            },
            onAbort = {
                events += "abort"
                throw IllegalStateException("abort failed")
            },
        )

        val thrown = try {
            handle.writeAndCommit {
                events += "write"
                it.write(1)
            }
            null
        } catch (t: Throwable) {
            t
        }

        assertSame(failure, thrown)
        assertEquals(listOf("write", "close", "finish", "abort"), events)
    }

    @Test
    fun `close failure after write aborts once and keeps close error`() {
        val events = mutableListOf<String>()
        val stream = TrackingStream(events)
        val failure = IOException("close failed")
        stream.closeFailure = failure
        val handle = handle(stream, events)

        val thrown = try {
            handle.writeAndCommit {
                events += "write"
                it.write(1)
            }
            null
        } catch (t: Throwable) {
            t
        }

        assertSame(failure, thrown)
        assertEquals(listOf("write", "close", "abort"), events)
    }

    @Test
    fun `cancellation and error propagate and abort once`() {
        for (failure in listOf<Throwable>(
            CancellationException("cancelled"),
            OutOfMemoryError("oom"),
        )) {
            val events = mutableListOf<String>()
            val stream = TrackingStream(events)
            val handle = StorageBackend.WriteHandle(
                Uri.EMPTY,
                stream,
                onFinish = { events += "finish" },
                onAbort = {
                    events += "abort"
                    throw IllegalStateException("cleanup failed")
                },
            )

            val thrown = try {
                handle.writeAndCommit {
                    events += "write"
                    throw failure
                }
                null
            } catch (t: Throwable) {
                t
            }

            assertSame(failure, thrown)
            assertEquals(listOf("write", "close", "abort"), events)
        }
    }

    @Test
    fun `labeled return from block commits normally and returns its value`() {
        val events = mutableListOf<String>()
        val stream = TrackingStream(events)
        val handle = handle(stream, events)

        val result = handle.writeAndCommit { out ->
            out.write(1)
            events += "write"
            if (events.size == 1) return@writeAndCommit 7
            error("unreachable")
        }

        assertEquals(7, result)
        assertEquals(listOf("write", "close", "finish"), events)
    }
}
