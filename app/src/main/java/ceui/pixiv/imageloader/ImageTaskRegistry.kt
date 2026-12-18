package ceui.pixiv.imageloader

import androidx.annotation.WorkerThread
import ceui.lisa.activities.Shaft
import ceui.pixiv.cache.OriginalImageCacheManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import timber.log.Timber
import java.io.File

/**
 * 进程级的共享任务注册表 —— V3 图片加载系统「共享 + 保留」的核心。
 *
 * 一张 `url -> [ImageLoadTask]` 的 LRU 表:
 * - **共享**:同一个 url 只有一个任务,详情页 B 和大图页 C 请求同一 url 时命中同一实例,
 *   进度/结果自然共享,不会各下一次。
 * - **保留**:本对象是进程级单例,任务不随 fragment/activity 销毁。B 返回列表再进 B/C,
 *   命中的还是原任务,进度和已下文件都在(直到被 LRU 淘汰)。
 *
 * 原图与缩略图分流（由调用方在 [ImageRequest.isOriginal] 显式告知）：
 * - 原图：走 [ResumableOkHttpFetcher]，支持断点续传，落在独立原图缓存池；
 * - 缩略图（square / medium / large 等）：继续走 [GlideImageFetcher]，复用 Glide 磁盘缓存。
 */
object ImageTaskRegistry {

    private const val MAX_CACHE_SIZE = 256

    /** 下载协程的宿主作用域,进程级、不随 UI 销毁。 */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * 按 [ImageRequest.isOriginal] 选抓字节的实现,任务本身不认识 Glide/OkHttp。
     *
     * 不留可写的全局注入点:要测 [ImageLoadTask],直接 new 一个传假 [ImageFetcher] 即可,不必经过本表。
     */
    private fun resolveFetcher(request: ImageRequest): ImageFetcher =
        if (request.isOriginal) ResumableOkHttpFetcher else GlideImageFetcher

    // 访问序 LinkedHashMap 实现 LRU；所有访问都在 [lock] 内，且锁内不做磁盘 IO。
    private val lock = Any()

    private val taskMap: LinkedHashMap<String, ImageLoadTask> =
        object : LinkedHashMap<String, ImageLoadTask>(MAX_CACHE_SIZE, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, ImageLoadTask>?): Boolean {
                val evict = size > MAX_CACHE_SIZE
                if (evict && eldest != null) {
                    Timber.d("[ImgV3] registry EVICT url=${eldest.key.substringAfterLast('/')} state=${eldest.value.state.value} pool=$size")
                }
                return evict
            }
        }

    /**
     * 取(或创建)某个请求对应的共享任务。同一 [ImageRequest.key] 恒返回同一实例。
     * 创建过程不探测磁盘；本地缓存命中由任务启动后在 IO 上完成。
     * @param initialFile 调用方已在 IO 上确认可用的缓存文件，传入可直接进入 Success。
     * @param autoStart 取到后是否立即启动下载(瀑布流这类可传 false,等真正需要时再 start)。
     */
    fun obtain(
        request: ImageRequest,
        autoStart: Boolean = true,
        initialFile: File? = null,
    ): ImageLoadTask {
        val shortUrl = request.url.substringAfterLast('/')
        var task: ImageLoadTask
        synchronized(lock) {
            val existing = taskMap[request.key]
            if (existing != null) {
                Timber.d("[ImgV3] registry REUSE url=$shortUrl state=${existing.state.value} pool=${taskMap.size}")
                task = existing
            } else {
                val fetcher = resolveFetcher(request)
                task = ImageLoadTask(request, scope, fetcher, initialFile = initialFile)
                taskMap[request.key] = task
                Timber.d("[ImgV3] registry CREATE url=$shortUrl isOriginal=${request.isOriginal} autoStart=$autoStart hasInitial=${initialFile != null} pool=${taskMap.size}")
            }
        }
        if (autoStart) task.start()
        return task
    }

    /**
     * 内存-only 快速查询：只看本进程共享任务的当前 Success 文件，不 stat、不查原图磁盘缓存。
     * 需要确认磁盘上确有可用文件时用 [probeFileBlocking]（在 IO 线程调用）。
     */
    fun peekFile(url: String): File? = synchronized(lock) { taskMap[url]?.currentFile }

    /**
     * 真正的本地可用性探测：先看共享任务已成功的文件，[isOriginal] 时再查原图缓存池。
     * 含 stat 与原图 LRU 触碰，必须在 IO 线程调用；[ImageLoaderV3.probeFile] 负责切 IO。
     */
    @WorkerThread
    fun probeFileBlocking(url: String, isOriginal: Boolean = false): File? {
        val task = peekTask(url)
        val taskFile = task?.currentFile
        if (taskFile != null) {
            if (taskFile.isUsableImageFile()) return taskFile
            task.invalidateCachedSuccess()
        }
        if (isOriginal) {
            val cached = runCatching { Shaft.getContext() }.getOrNull()?.let { ctx ->
                OriginalImageCacheManager.find(ctx, url)
            }
            if (cached != null) return cached
        }
        return null
    }

    /** 原图缓存目录被整体清空后，让表内已成功的原图任务失效，避免继续交出已删除的缓存文件。 */
    fun invalidateCachedOriginalFiles() {
        val tasks = synchronized(lock) { taskMap.values.filter { it.request.isOriginal } }
        tasks.forEach { it.invalidateCachedSuccess() }
    }

    /** Lookup only: saving can join an existing display task without starting a new fetch. */
    internal fun peekTask(url: String): ImageLoadTask? = synchronized(lock) { taskMap[url] }

    fun remove(url: String) {
        val removed: ImageLoadTask?
        val size: Int
        synchronized(lock) {
            removed = taskMap.remove(url)
            size = taskMap.size
        }
        Timber.d("[ImgV3] registry REMOVE url=${url.substringAfterLast('/')} found=${removed != null} pool=$size")
    }
}
