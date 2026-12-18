package ceui.pixiv.ui.comic.reader

import android.app.Application
import android.os.Looper
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.pixiv.imageloader.ImageFetcher
import ceui.pixiv.imageloader.ImageLoadState
import ceui.pixiv.imageloader.ImageLoadTask
import ceui.pixiv.imageloader.ImageRequest
import ceui.pixiv.imageloader.PageImageSource
import ceui.pixiv.ui.task.TaskStatus
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.request.Request
import com.github.panpf.zoomimage.zoom.ContentScaleCompat
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ComicPagerStaleCacheTest {

    private lateinit var host: FragmentActivity
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Shaft.sSettings = Settings()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        Glide.init(app, GlideBuilder())
        host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        host.setTheme(R.style.AppTheme)
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
        Glide.tearDown()
        host.finish()
    }

    @Test
    fun `deleted success file is redownloaded before comic page reports finished`() {
        val url = "https://i.pximg.net/img-original/img/comic-stale.jpg"
        val stale = tempFile("comic-stale")
        val fresh = tempFile("comic-fresh")
        var fetches = 0
        val task = ImageLoadTask(
            request = ImageRequest(url),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            fetcher = object : ImageFetcher {
                override suspend fun fetch(url: String, onProgress: (Int) -> Unit): File {
                    fetches += 1
                    return fresh
                }
            },
            elapsedRealtime = { 0L },
            initialFile = stale,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertTrue(stale.delete())
        val statuses = mutableListOf<TaskStatus>()
        val adapter = ComicPagerAdapter(
            lifecycleOwner = host,
            urlResolver = { url },
            pageSourceResolver = { _, _ -> PageImageSource.Remote(task) },
            contentScaleProvider = { ContentScaleCompat.Companion.Fit },
            onSingleTap = {},
            onPageStatusChanged = { _, status -> statuses += status },
        )
        val page = ComicReaderV3ViewModel.ComicPage(index = 0, previewUrl = url, originalUrl = url)
        val holder = adapter.onCreateViewHolder(FrameLayout(host), 0)
        try {
            holder.bind(page)

            await {
                fetches == 1 &&
                    task.state.value == ImageLoadState.Success(fresh) &&
                    statuses.any { it == TaskStatus.Finished } &&
                    displayedModel(holder) == fresh
            }
            assertEquals(ImageLoadState.Success(fresh), task.state.value)
            assertEquals(1, fetches)
        } finally {
            holder.clearObservers()
        }
    }

    private fun displayedModel(holder: ComicPagerAdapter.PageHolder): File? {
        val request = holder.binding.image.getTag(
            com.bumptech.glide.R.id.glide_custom_view_target_tag,
        ) as? Request ?: return null
        return ReflectionHelpers.getField<Any?>(request, "model") as? File
    }

    private fun tempFile(name: String): File =
        File.createTempFile("$name-", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            tempFiles += this
        }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertTrue("comic page did not settle on the redownloaded file", condition())
    }
}
