package ceui.pixiv.imageloader

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * V3 图片加载系统里「一张图 = 一个任务」的最小单元。
 *
 * 同一个 url 在 [ImageTaskRegistry] 里只存在一个 ImageLoadTask 实例。于是详情页 B 和大图页 C
 * 只要请求同一 url(同分辨率),拿到的就是**同一个任务**:同一条 [state] 进度、同一份下载结果,不各下一次。
 * 任务由进程级 registry 持有,不随 fragment/activity 销毁,所以 B 返回列表再进 B/C,进度和结果都还在。
 *
 * 设计上刻意区别于 ui/task:
 * - **单一职责 + 依赖接缝**:只做「状态编排」,抓字节交给 [ImageFetcher],不认识 Glide/ProgressTracker(可替换、可测)。
 * - **状态单一数据源**:进度只推进 [ImageLoadState.Loading],终态只由真正拿到文件决定,杜绝
 *   ui/task 那种「进度先到 100%、文件还没就绪」的竞态。
 * - **状态无锁并发**:进度回调在 IO 线程、终态在 registry 线程,用 [MutableStateFlow.update] 原子 CAS,
 *   不再像 ui/task 那样 `LiveData.value` / `postValue` 混用踩线程。
 * - **重试是任务自己的能力**([retry]),而不是像 ui/task 那样让缓存池/控制器 remove 后重建。
 *   [start] 对已失败(Error)的任务**不自动重来**,避免列表复用时对 404 之类持久失败反复重下(retry 风暴)。
 */
class ImageLoadTask(
    val request: ImageRequest,
    private val scope: CoroutineScope,
    private val fetcher: ImageFetcher = GlideImageFetcher,
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
    /**
     * 这次失败该不该「断流静默重试」。默认 = 读超时 + 用户在设置里勾了
     * 「图片加载也容许一次断流超时并静默重试」；单测注入假实现。
     */
    private val shouldRetryStall: (Throwable) -> Boolean = ::shouldSilentlyRetryImageStall,
    /** 调用方已在 IO 上确认可用的缓存文件；构造本身不 stat。 */
    initialFile: File? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val shortUrl = request.url.substringAfterLast('/')

    private val _state = MutableStateFlow<ImageLoadState>(
        if (initialFile != null) ImageLoadState.Success(initialFile) else ImageLoadState.Idle
    )
    val state: StateFlow<ImageLoadState> = _state.asStateFlow()

    /** 当前已成功文件的内存快照，不 stat 磁盘；需要确认文件仍可用走 [awaitFile]。 */
    val currentFile: File? get() = _state.value.fileOrNull

    private var job: Job? = null

    @Volatile
    private var jobGeneration: Long = 0L

    /**
     * 幂等启动:正在下载/已成功/已失败都不重复触发。B、C 各自 start() 时,只有第一个真正拉起下载,
     * 其余附着到同一条 [state]。失败任务只能靠 [retry] 显式重来。
     * 对已成功的任务只异步复核文件仍在，不复用旧行为的同步 stat。
     */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        if (_state.value is ImageLoadState.Error) return
        Timber.d("[ImgV3] task start url=$shortUrl")
        launchTaskLocked()
    }

    /** 失败/需要重来时重置状态并重新下载。 */
    @Synchronized
    fun retry() {
        Timber.d("[ImgV3] task retry url=$shortUrl")
        job?.cancel()
        job = null
        jobGeneration++
        _state.value = ImageLoadState.Idle
        start()
    }

    private fun launchTaskLocked() {
        val generation = ++jobGeneration
        job = scope.launch { runTask(generation) }
    }

    /** 磁盘原图缓存被整体清空后，把已成功的原图任务退回 Idle，下次取用会重新下载。 */
    @Synchronized
    internal fun invalidateCachedSuccess() {
        if (_state.value !is ImageLoadState.Success) return
        job?.cancel()
        job = null
        jobGeneration++
        _state.value = ImageLoadState.Idle
    }

    /** 渲染层取当前可展示文件：Success 也先在 IO 上复核；陈旧则失效并触发重下后返回 null。 */
    suspend fun currentUsableFile(): File? {
        val current = _state.value as? ImageLoadState.Success ?: return null
        return verifySuccessForDisplay(current)
    }

    /**
     * 渲染层观察到 Success 时先复核文件仍在：可用返回文件；已不可用则让任务失效并重启下载，
     * 观察者随后会收到 Loading → 新 Success，不会把陈旧文件交给图片库后卡死。
     */
    suspend fun verifySuccessForDisplay(state: ImageLoadState.Success): File? {
        if (withContext(ioDispatcher) { state.file.isUsableImageFile() }) return state.file
        invalidateSuccess(state)
        return null
    }

    /**
     * 挂起直到成功拿到文件;已成功则立即返回,失败则抛出原因。
     * 供「保存到相册」等下游用例复用**同一个**共享任务的结果,不重复下载。
     */
    suspend fun awaitFile(
        onDetailedProgress: ((ImageLoadState.Loading) -> Unit)? = null,
        onProgress: (Int) -> Unit = {},
    ): File {
        // 上一次失败就重来一次(对齐旧 TaskPool「取到 errored 任务即换新重下」的行为);否则幂等启动。
        // 这是显式「我要这个文件」的取用点(保存/AI),不是列表滚动,重试一次不会造成风暴。
        when (val initial = _state.value) {
            is ImageLoadState.Success -> verifySuccessForDisplay(initial)?.let { return it }
            is ImageLoadState.Error -> retry()
            else -> start()
        }
        val terminal = state.onEach {
            if (it is ImageLoadState.Loading) {
                onProgress(it.percent)
                onDetailedProgress?.invoke(it)
            }
        }.first { it.isTerminal }
        return when (terminal) {
            is ImageLoadState.Success -> {
                // Cache eviction can race Success delivery. It will not produce another state,
                // so rejecting Success in first's predicate would leave a save waiting forever.
                if (!withContext(ioDispatcher) { terminal.file.isUsableImageFile() }) {
                    throw IOException("image cache disappeared before use: ${terminal.file.path}")
                }
                terminal.file
            }
            is ImageLoadState.Error -> throw terminal.cause
            else -> error("unreachable non-terminal state: $terminal")
        }
    }

    /** Success 的文件已不可用：切回 Loading 并原子地取消旧任务、拉起新任务接手重下。 */
    @Synchronized
    private fun invalidateSuccess(stale: ImageLoadState.Success) {
        if (_state.value !== stale) return
        _state.value = ImageLoadState.Loading(0)
        job?.cancel()
        job = null
        launchTaskLocked()
    }

    private suspend fun runTask(generation: Long) {
        when (val current = _state.value) {
            is ImageLoadState.Error -> return
            is ImageLoadState.Success -> {
                val usable = withContext(ioDispatcher) { current.file.isUsableImageFile() }
                currentCoroutineContext().ensureActive()
                val proceed = synchronized(this) {
                    when {
                        jobGeneration != generation -> false
                        _state.value !== current -> false
                        usable -> false
                        else -> {
                            _state.value = ImageLoadState.Loading(0)
                            true
                        }
                    }
                }
                if (!proceed) return
            }
            is ImageLoadState.Idle -> {
                val cached = withContext(ioDispatcher) {
                    fetcher.peekCached(request.url)?.takeIf { it.isUsableImageFile() }
                }
                currentCoroutineContext().ensureActive()
                if (cached != null) {
                    val committed = synchronized(this) {
                        if (jobGeneration == generation && _state.value === current) {
                            _state.value = ImageLoadState.Success(cached)
                            true
                        } else {
                            false
                        }
                    }
                    if (committed) {
                        Timber.d("[ImgV3] task CACHED url=$shortUrl")
                    }
                    return
                }
                val proceed = synchronized(this) {
                    if (jobGeneration == generation && _state.value === current) {
                        _state.value = ImageLoadState.Loading(0)
                        true
                    } else {
                        false
                    }
                }
                if (!proceed) return
            }
            is ImageLoadState.Loading -> Unit
        }
        runDownload(generation)
    }

    private suspend fun runDownload(generation: Long) {
        val startMs = elapsedRealtime()
        // 「图片加载也容许一次断流超时并静默重试」：读超时（对端沉默）不落 Error，静默重来一次 ——
        // 与下载侧同一套额度口径（每条任务只给一次，避免对端真挂了时无限重下）。
        // 重试期间状态一直停在 Loading（进度从 0 重走），外部观察者看不到失败，对用户是「没发生过」。
        var stallRetryUsed = false
        while (true) {
            try {
                val file = fetcher.fetchWithProgress(request.url) { progress ->
                    // 只在下载中推进百分比,原子 CAS 避免覆盖已到来的终态；旧任务的迟到回调不覆盖新任务。
                    if (jobGeneration == generation) {
                        _state.update {
                            if (it is ImageLoadState.Loading) {
                                ImageLoadState.Loading(progress.percent, progress.bytesRead, progress.totalBytes)
                            } else {
                                it
                            }
                        }
                    }
                }
                // Success 的契约是「文件可用」:空文件(镜像站回 200 空 body 之类)若也进 Success,
                // awaitFile() 的可用性谓词永远等不到终态、保存/AI/壁纸流程会无声挂死。这里改走 Error,可 retry。
                val size = withContext(ioDispatcher) {
                    if (!file.isUsableImageFile()) {
                        throw IOException("fetched file is missing or empty: ${file.path}")
                    }
                    file.length()
                }
                currentCoroutineContext().ensureActive()
                val committed = synchronized(this) {
                    if (jobGeneration != generation) {
                        false
                    } else {
                        _state.value = ImageLoadState.Success(file)
                        true
                    }
                }
                if (committed) {
                    Timber.d("[ImgV3] task SUCCESS url=$shortUrl totalMs=${elapsedRealtime() - startMs} size=$size")
                }
                return
            } catch (ce: CancellationException) {
                Timber.d("[ImgV3] task CANCELLED url=$shortUrl")
                throw ce
            } catch (ex: Exception) {
                if (!stallRetryUsed && shouldRetryStall(ex)) {
                    stallRetryUsed = true
                    Timber.w("[ImgV3] task STALL retry url=$shortUrl cause=${ex.javaClass.simpleName}")
                    synchronized(this) {
                        if (jobGeneration == generation) _state.value = ImageLoadState.Loading(0)
                    }
                    continue
                }
                synchronized(this) {
                    if (jobGeneration == generation) _state.value = ImageLoadState.Error(ex)
                }
                Timber.e(ex, "[ImgV3] task ERROR url=$shortUrl totalMs=${elapsedRealtime() - startMs}")
                return
            }
        }
    }

}

internal fun File.isUsableImageFile(): Boolean = exists() && length() > 0

/**
 * 默认的「断流静默重试」判定：**读超时**（对端沉默）+ 用户在设置里勾了
 * 「图片加载也容许一次断流超时并静默重试」。
 *
 * 与下载侧的读超时静默重连（{@code Manager.shouldSilentlyRetryAfterReadTimeout}）同源 —— 都用
 * [ceui.lisa.http.isReadTimeoutFailure]，所以连接超时 / HTTP 4xx / 磁盘错一律不重试。区别是**不要求
 * 阈值非默认**：下载侧是「调小阈值即自动生效」，图片侧是显式勾选，勾了就该生效。
 *
 * 设置值每次失败时现取，所以开关改完立即生效、不用重启。
 *
 * 读超时要从异常包装里找（见 [GlideImageFetcher.isReadTimeout]），不能只沿 cause 链。
 */
internal fun shouldSilentlyRetryImageStall(error: Throwable): Boolean =
    GlideImageFetcher.isReadTimeout(error) &&
        ceui.lisa.activities.Shaft.sSettings?.isImageLoadRetryOnStall == true
