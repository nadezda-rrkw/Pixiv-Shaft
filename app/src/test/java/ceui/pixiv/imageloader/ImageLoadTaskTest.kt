package ceui.pixiv.imageloader

import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImageLoadTaskTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `registry reuses the same task for the same url`() {
        val url = "https://i.pximg.net/img-original/img/test-registry.jpg"
        ImageTaskRegistry.remove(url)
        try {
            val first = ImageLoaderV3.obtain(url, autoStart = false)
            val second = ImageLoaderV3.obtain(url, autoStart = false)

            assertSame(first, second)
        } finally {
            ImageTaskRegistry.remove(url)
        }
    }

    @Test
    fun `start is idempotent while fetch is running`() = runTest {
        val release = CompletableDeferred<File>()
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/running.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    onProgress(12)
                    return release.await()
                }
            },
            elapsedRealtime = { 0L },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        task.start()
        runCurrent()

        assertEquals(1, calls)
        assertEquals(ImageLoadState.Loading(12), task.state.value)

        val file = tempImageFile("running")
        release.complete(file)
        advanceUntilIdle()

        assertEquals(ImageLoadState.Success(file), task.state.value)
    }

    @Test
    fun `retry is required after error and then fetches again`() = runTest {
        val success = tempImageFile("retry")
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/retry.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    if (calls == 1) throw IllegalStateException("boom")
                    return success
                }
            },
            elapsedRealtime = { 0L },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        advanceUntilIdle()
        assertTrue(task.state.value is ImageLoadState.Error)

        task.start()
        advanceUntilIdle()
        assertEquals("plain start must not retry errors", 1, calls)

        task.retry()
        advanceUntilIdle()

        assertEquals(2, calls)
        assertEquals(ImageLoadState.Success(success), task.state.value)
    }

    @Test
    fun `awaitFile ignores stale success whose file was removed`() = runTest {
        val firstFile = tempImageFile("stale-first")
        val secondFile = tempImageFile("stale-second")
        val files = ArrayDeque(listOf(firstFile, secondFile))
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/stale.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    return files.removeFirst()
                }
            },
            elapsedRealtime = { 0L },
            ioDispatcher = Dispatchers.Unconfined,
        )

        assertEquals(firstFile, task.awaitFile())
        assertTrue(firstFile.delete())
        // currentFile 是内存快照，不 stat 磁盘；文件已删由 awaitFile 在 IO 上发现并重下。
        assertEquals(firstFile, task.currentFile)

        assertEquals(secondFile, task.awaitFile())
        assertEquals(2, calls)
        assertEquals(ImageLoadState.Success(secondFile), task.state.value)
    }

    @Test
    fun `empty fetched file becomes error instead of hanging awaitFile`() = runTest {
        val empty = File.createTempFile("imageloadtask-empty-", ".jpg").apply { deleteOnExit() }
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/empty.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File = empty
            },
            elapsedRealtime = { 0L },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        advanceUntilIdle()
        assertTrue(task.state.value is ImageLoadState.Error)
        assertNull(task.currentFile)

        val thrown = runCatching { task.awaitFile() }.exceptionOrNull()
        assertTrue(thrown is IOException)
    }

    @Test
    fun `late progress cannot overwrite success`() = runTest {
        val file = tempImageFile("late-progress")
        lateinit var progress: (Int) -> Unit
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/late-progress.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    progress = onProgress
                    onProgress(30)
                    return file
                }
            },
            elapsedRealtime = { 0L },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        advanceUntilIdle()
        assertEquals(ImageLoadState.Success(file), task.state.value)

        progress(80)

        assertEquals(ImageLoadState.Success(file), task.state.value)
    }

    /** 断流（读超时）静默重试一次：不落 Error，进度从 0 重走，第二次拿到文件即 Success。 */
    @Test
    fun `stall retry silently refetches once`() = runTest {
        val success = tempImageFile("stall-retry")
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/stall-retry.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    onProgress(40)
                    if (calls == 1) throw SocketTimeoutException("timeout")
                    return success
                }
            },
            elapsedRealtime = { 0L },
            shouldRetryStall = { true },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        advanceUntilIdle()

        assertEquals(2, calls)
        assertEquals(ImageLoadState.Success(success), task.state.value)
    }

    /** 额度只有一次：连着两次断流，第二次必须如实落 Error，不能无限重下。 */
    @Test
    fun `stall retry budget is spent after one attempt`() = runTest {
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/stall-twice.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    throw SocketTimeoutException("timeout")
                }
            },
            elapsedRealtime = { 0L },
            shouldRetryStall = { true },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        advanceUntilIdle()

        assertEquals("one silent retry only", 2, calls)
        assertTrue(task.state.value is ImageLoadState.Error)
    }

    /** 判定说不重试（读超时之外的错，或开关没开）时，一次都不能多下。 */
    @Test
    fun `non-stall errors are not silently retried`() = runTest {
        var calls = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/no-stall-retry.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    calls += 1
                    throw IllegalStateException("boom")
                }
            },
            elapsedRealtime = { 0L },
            shouldRetryStall = { false },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        advanceUntilIdle()

        assertEquals(1, calls)
        assertTrue(task.state.value is ImageLoadState.Error)
    }

    @Test
    fun `start rechecks cached success off caller and redownloads removed file`() = runTest {
        val first = tempImageFile("recheck-first")
        val second = tempImageFile("recheck-second")
        val io = ManualIoDispatcher()
        var fetches = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/recheck.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    fetches += 1
                    return second
                }
            },
            elapsedRealtime = { 0L },
            initialFile = first,
            ioDispatcher = io,
        )

        task.start()
        assertEquals("start must not stat on the caller thread", ImageLoadState.Success(first), task.state.value)
        runCurrent()
        assertEquals("success verification must be dispatched to IO", 1, io.pending)
        assertTrue(first.delete())

        for (i in 0 until 8) {
            while (io.runNext()) Unit
            runCurrent()
            if (task.state.value == ImageLoadState.Success(second)) break
        }

        assertEquals(1, fetches)
        assertEquals(ImageLoadState.Success(second), task.state.value)
    }

    @Test
    fun `fetcher cache hit becomes success without calling fetch`() = runTest {
        val cached = tempImageFile("peek-cache-hit")
        var fetches = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/peek-cache-hit.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun peekCached(url: String): File = cached
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    fetches += 1
                    error("fetch must not run when peekCached hit")
                }
            },
            elapsedRealtime = { 0L },
            ioDispatcher = Dispatchers.Unconfined,
        )

        task.start()
        advanceUntilIdle()

        assertEquals(0, fetches)
        assertEquals(ImageLoadState.Success(cached), task.state.value)
    }

    @Test
    fun `invalidation while success verification is in flight still redownloads and settles awaitFile`() = runTest {
        val first = tempImageFile("race-first")
        val second = tempImageFile("race-second")
        val io = ManualIoDispatcher()
        var fetches = 0
        val task = ImageLoadTask(
            request = ImageRequest("https://i.pximg.net/img-original/img/race.jpg"),
            scope = this,
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    fetches += 1
                    return second
                }
            },
            elapsedRealtime = { 0L },
            initialFile = first,
            ioDispatcher = io,
        )
        val waiterScheduler = TestCoroutineScheduler()
        val waiterScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(waiterScheduler))
        try {
            task.start()
            runCurrent()
            assertTrue(io.runNext()) // old verification observes the file while it still exists

            assertTrue(first.delete())
            val waiting = waiterScope.async { runCatching { task.awaitFile() } }
            waiterScheduler.runCurrent()
            assertTrue(io.runNext()) // awaitFile observes the deleted file
            waiterScheduler.runCurrent() // invalidates stale Success and launches a fresh job

            for (i in 0 until 12) {
                if (waiting.isCompleted) break
                while (io.runNext()) Unit
                runCurrent()
                waiterScheduler.runCurrent()
            }

            assertTrue("awaitFile must settle after concurrent invalidation", waiting.isCompleted)
            assertEquals(second, waiting.await().getOrNull())
            assertEquals(1, fetches)
            assertEquals(ImageLoadState.Success(second), task.state.value)
        } finally {
            waiterScope.cancel()
        }
    }

    @Test
    fun `cache clear invalidates cached original tasks only`() {
        val originalUrl = "https://i.pximg.net/img-original/img/clear-original.jpg"
        val thumbUrl = "https://i.pximg.net/c/360x360/clear-thumb.jpg"
        val file = tempImageFile("clear-original")
        val original = ImageTaskRegistry.obtain(
            ImageRequest(originalUrl, isOriginal = true),
            autoStart = false,
            initialFile = file,
        )
        val thumb = ImageTaskRegistry.obtain(
            ImageRequest(thumbUrl),
            autoStart = false,
            initialFile = file,
        )
        try {
            assertEquals(ImageLoadState.Success(file), original.state.value)
            assertEquals(ImageLoadState.Success(file), thumb.state.value)

            ImageTaskRegistry.invalidateCachedOriginalFiles()

            assertEquals(ImageLoadState.Idle, original.state.value)
            assertEquals(ImageLoadState.Success(file), thumb.state.value)
        } finally {
            ImageTaskRegistry.remove(originalUrl)
            ImageTaskRegistry.remove(thumbUrl)
        }
    }

    private class ManualIoDispatcher : CoroutineDispatcher() {
        private val queue = java.util.ArrayDeque<Runnable>()
        val pending: Int get() = queue.size

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runNext(): Boolean {
            val next = queue.pollFirst() ?: return false
            next.run()
            return true
        }
    }

    private fun tempImageFile(name: String): File {
        return File.createTempFile("imageloadtask-$name-", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
    }
}
