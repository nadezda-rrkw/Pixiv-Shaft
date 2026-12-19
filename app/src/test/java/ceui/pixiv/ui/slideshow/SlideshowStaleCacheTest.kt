package ceui.pixiv.ui.slideshow

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import androidx.room.Room
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.Settings
import ceui.pixiv.api.model.Illust
import ceui.pixiv.imageloader.ImageFetcher
import ceui.pixiv.imageloader.ImageLoadState
import ceui.pixiv.imageloader.ImageLoadTask
import ceui.pixiv.imageloader.ImageRequest
import ceui.pixiv.imageloader.ImageTaskRegistry
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.bumptech.glide.request.Request
import com.google.gson.Gson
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
class SlideshowStaleCacheTest {

    private lateinit var host: FragmentActivity
    private lateinit var db: AppDatabase
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Shaft.sSettings = Settings()
        Shaft.sGson = Gson()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        ReflectionHelpers.setStaticField(AppDatabase::class.java, "INSTANCE", db)
        Glide.init(app, GlideBuilder())
        host = Robolectric.buildActivity(FragmentActivity::class.java).setup().get()
        host.setTheme(R.style.AppTheme)
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
        AppDatabase.destroyInstance()
        db.close()
        Glide.tearDown()
        host.finish()
    }

    @Test
    fun `deleted success file is redownloaded before slideshow displays it`() {
        val url = "https://i.pximg.net/img-original/img/slideshow-stale.jpg"
        val stale = tempFile("slideshow-stale")
        val fresh = tempFile("slideshow-fresh")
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

        @Suppress("UNCHECKED_CAST")
        val taskMap = ReflectionHelpers.getField<MutableMap<String, ImageLoadTask>>(
            ImageTaskRegistry,
            "taskMap",
        )
        taskMap[url] = task
        assertTrue(stale.delete())

        val sessionId = SlideshowStore.put(
            SlideshowStore.Session(
                slides = listOf(
                    SlideshowStore.Slide(url = url, title = "stale", illust = Illust(id = 7L), page = 0),
                ),
                startIndex = 0,
                random = false,
            ),
        )
        val container = FrameLayout(host).apply { id = View.generateViewId() }
        host.setContentView(container)
        val fragment = SlideshowFragment().apply {
            arguments = Bundle().apply {
                putString(SlideshowActivity.EXTRA_SESSION_ID, sessionId)
            }
        }
        host.supportFragmentManager.beginTransaction().add(container.id, fragment).commitNow()
        try {
            await {
                fetches == 1 &&
                    task.state.value == ImageLoadState.Success(fresh) &&
                    displayedModel(fragment) == fresh
            }
            assertEquals(ImageLoadState.Success(fresh), task.state.value)
            assertEquals(1, fetches)
        } finally {
            host.supportFragmentManager.beginTransaction().remove(fragment).commitNow()
            SlideshowStore.remove(sessionId)
            ImageTaskRegistry.remove(url)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun displayedModel(fragment: SlideshowFragment): File? {
        val imageA = fragment.requireView().findViewById<View>(R.id.slide_image_a)
        val request = imageA.getTag(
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
        assertTrue("slideshow did not settle on the redownloaded file", condition())
    }
}
