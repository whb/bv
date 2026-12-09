package dev.oaktech.bv.player.impl.exo

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import dev.oaktech.bv.player.AbstractVideoPlayer
import dev.oaktech.bv.player.OkHttpUtil
import dev.oaktech.bv.player.VideoCacheProvider
import dev.oaktech.bv.player.VideoPlayerOptions
import dev.oaktech.bv.player.entity.VideoPlayerCacheState
import dev.oaktech.bv.util.formatHourMinSec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.Executors

@OptIn(UnstableApi::class)
class ExoMediaPlayer(
    private val context: Context,
    private val options: VideoPlayerOptions
) : AbstractVideoPlayer(), Player.Listener {
    var mPlayer: ExoPlayer? = null
    protected var mMediaSource: MediaSource? = null

    /** AV1 mime 重写后的解码兜底检测 */
    private var av1FallbackJob: Job? = null
    private var av1FirstFrameRendered = false
    private val mainScope = CoroutineScope(Dispatchers.Main.immediate)

    /** 最近一次播放的 URL，用于错误自愈时重建媒体源（MediaSource 不可重复 prepare） */
    @Volatile
    private var lastVideoUrl: String? = null
    @Volatile
    private var lastAudioUrl: String? = null
    /** 主/备 CDN 列表：当前候选读取失败后切换，错误自愈时只重建尚未失败的候选 */
    private var lastVideoUrls: List<String> = emptyList()
    private var lastAudioUrls: List<String> = emptyList()
    /** 短期失败候选：只降优先级，不永久移除；成功 open 后自动移出 */
    private val cdnFailedUrls = mutableSetOf<String>()
    private val cdnLock = Any()
    /** 可恢复错误的自愈重试计数，播放恢复正常（READY 且正在播放）时清零 */
    private var errorRetryCount = 0
    /** 自愈最多尝试次数，避免对不可恢复错误死循环重试 */
    private val MAX_RECOVERABLE_RETRIES = 3
    /** 自愈后需连续稳定播放这么久才清零重试计数，防止 play/pause 抖动绕过重试上限 */
    private val RETRY_RESET_PLAY_DURATION_MS = 5_000L
    /** 自愈前短暂停顿，给 TV 帧率切换导致的 Surface 重建留出沉降时间 */
    private val RECOVERABLE_RETRY_DELAY_MS = 800L
    private val TAG = "ExoMediaPlayer"

    /** 播放期间提升主线程调度优先级前的原始值，release 时还原 */
    private var savedMainThreadPriority: Int? = null

    /** 最近一次带宽估算（bits/sec），由 onBandwidthEstimate 更新，用于展示缓冲下载速度 */
    @Volatile
    private var latestBitrateEstimate: Long = 0L

    /**
     * 是否已经渲染出首帧。暂停预取以它为门槛：进入播放器、切清晰度/切编码等初始化阶段
     * 会短暂 pause()，此时还没出画面，若也触发预取就会出现"刚打开播放器就冒出几个 5MB
     * 缓存文件"的假象，纯属白写盘。
     */
    @Volatile
    private var firstFrameRendered = false

    /**
     * 宿主页面是否处于后台（Activity.onStop 之后、onStart 之前）。
     * 后台时的 pause() 多为生命周期行为（锁屏/切应用），不应启动磁盘预取：
     * 否则一退到后台就以数 MB/s 持续下载，白耗流量与电量。
     */
    @Volatile
    private var hostInBackground = false

    private val analyticsListener = object : AnalyticsListener {
        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            presentationTimeUs: Long
        ) {
            av1FirstFrameRendered = true
            firstFrameRendered = true
        }

        override fun onBandwidthEstimate(
            eventTime: AnalyticsListener.EventTime,
            totalLoadTimeMs: Int,
            totalBytesLoaded: Long,
            bandwidthEstimate: Long
        ) {
            latestBitrateEstimate = bandwidthEstimate
        }
    }

    /** 磁盘缓存（进程级单例，LRU 上限 1GB）：播放边播边缓存与暂停预取写入同一缓存，共享该上限 */
    private val cache = VideoCacheProvider.get(context)

    /**
     * 稳定缓存 key：B 站 DASH URL 的查询串含 auth_key/stime/deadline/upsig 等时效签名，
     * 每次 playurl 刷新都会变；用完整 URL 做 key 会让同一媒体文件永远无法命中缓存。
     * path（如 /upgcxcode/xx/yy/xxx-1-30080.m4s）唯一标识文件，跨签名/镜像 CDN 保持一致；
     * 保留 qn 以区分清晰度（同 path 不同 qn 视为不同文件）。
     */
    private object StableCacheKeyFactory : CacheKeyFactory {
        /** 供 [cachedFrontier] 等按 URL 反查缓存时使用，必须与 buildCacheKey 规则完全一致 */
        fun keyFor(uri: Uri): String {
            val path = uri.path?.takeIf { it.isNotBlank() } ?: return uri.toString()
            val qn = uri.getQueryParameter("qn")
            return if (qn.isNullOrBlank()) path else "$path?qn=$qn"
        }

        override fun buildCacheKey(dataSpec: DataSpec): String = keyFor(dataSpec.uri)
    }

    /** 当前缓存归属的视频稳定 key：仅切换到不同视频时才清空缓存 */
    private var currentCacheIdentity: String? = null

    /** 自愈后播放位置基线：只有稳定播放超过阈值才清零重试计数，防止 play/pause 抖动绕过上限 */
    private var recoveryBaselinePosition = 0L

    /** 暂停预取的最大下载速率：默认 4 MB/s，避免占满带宽/eMMC，不抢占正在播放的流 */
    private val PREFETCH_MAX_BYTES_PER_SEC = 4L * 1024 * 1024

    /** 上游网络数据源（纯网络，不含缓存） */
    @OptIn(UnstableApi::class)
    private val upstreamFactory: DataSource.Factory =
        OkHttpDataSource.Factory(OkHttpUtil.getSharedClient(context)).apply {
            options.userAgent?.let { setUserAgent(it) }
            options.referer?.let { setDefaultRequestProperties(mapOf("referer" to it)) }
        }

    /**
     * 播放用的数据源：磁盘缓存 + 网络回源，**恢复 media3 默认「播放即缓存」机制**
     * （命中缓存则跳过网络；未命中则边播边把消费到的段写入缓存，供后续续播/跳转命中）。
     *
     * 与暂停预取写入【同一个】缓存：预取（CacheWriter）从 [cachedFrontier] 返回的字节前沿续写，
     * 二者因此自然衔接——暂停时接着播放已缓存的位置继续盘，恢复播放时优先读缓存。
     * 限速只用在预取（见 [prefetchThrottledFactory]），播放走全速共享客户端，不拖慢正在播放的流。
     *
     * 说明：早前为规避 eMMC 写饱和，这里曾用「只读」实现（构造函数传 cacheWriteDataSink = null）。
     * 现按需求恢复默认的边播边缓存，走 Factory DSL 并显式设置写数据槽即可。
     */
    @OptIn(UnstableApi::class)
    private fun playbackCacheDataSourceFactory(failoverFactory: DataSource.Factory): DataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(failoverFactory)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setCacheKeyFactory(StableCacheKeyFactory)

    /** 预取取消标志：cancelPrefetch 置 true，预取上游每次 read 前检查，命中即抛异常中断读取 */
    @Volatile
    private var prefetchCanceled = false

    /** 预取上游：限速 OkHttp 源（每个 CDN 候选各建一个实例） */
    @OptIn(UnstableApi::class)
    private val prefetchThrottledFactory: DataSource.Factory = DataSource.Factory {
        OkHttpDataSource.Factory(
            OkHttpUtil.getThrottledClient(context, PREFETCH_MAX_BYTES_PER_SEC)
        ).apply {
            options.userAgent?.let { setUserAgent(it) }
            options.referer?.let { setDefaultRequestProperties(mapOf("referer" to it)) }
        }.createDataSource()
    }

    /**
     * 预取专用可写缓存数据源：带写数据槽，让 CacheWriter 把后续段写入磁盘缓存。
     *
     * 上游链：CancellableDataSource → CdnFailoverDataSource → 限速 OkHttp。
     * - [CdnFailoverDataSource] 让暂停预取也能在单节点断流时切到备用 CDN（此前只能重试同一节点）。
     * - [CancellableDataSource] 必须在**最外层**：取消标志先于 failover 的 read 检查，
     *   否则 "prefetch canceled" 会被当成 CDN 故障，取消时白切一遍所有候选。
     *   `CacheWriter.cache()` 只在块之间检查取消，而 DataSpec.length=-1 一整块就是剩余文件，
     *   只靠 `cacheWriter.cancel()` 停不下来，必须靠这层在每次 read 前拦截。
     */
    @OptIn(UnstableApi::class)
    private fun prefetchCacheDataSource(isVideo: Boolean): CacheDataSource {
        val failoverFactory = DataSource.Factory {
            CancellableDataSource(
                CdnFailoverDataSource(
                    upstreamFactory = prefetchThrottledFactory,
                    urls = { if (isVideo) currentVideoUrls() else currentAudioUrls() },
                    onCandidateSelected = { url ->
                        Log.i(TAG, "预取 CDN ${if (isVideo) "video" else "audio"} 使用 ${cdnHost(url)}")
                    },
                    onCandidateFailed = { url ->
                        Log.w(TAG, "预取 CDN 候选失败，降低优先级：${cdnHost(url)}")
                        markCdnFailed(url)
                    }
                )
            ) { prefetchCanceled }
        }
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(failoverFactory)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setCacheKeyFactory(StableCacheKeyFactory)
            .createDataSource()
    }

    /** 预取专用单线程后台执行器，线程优先级设为 BACKGROUND（10）：与播放解码/UI 不在同一优先级，
     * 不抢占用户输入与播放流畅度。 */
    private val prefetchExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bv-video-prefetch").also { it.priority = Process.THREAD_PRIORITY_BACKGROUND }
    }
    private val prefetchDispatcher = prefetchExecutor.asCoroutineDispatcher()
    private var prefetchJob: Job? = null
    /** 跨线程访问：预取线程写入、主线程 cancelPrefetch 读取，需 @Volatile 保证可见性 */
    @Volatile
    private var cacheWriter: CacheWriter? = null

    /**
     * 暂停预取的当前状态（None/Caching/Full/Done）。
     * UI 线程轮询读取、预取线程写入，故 @Volatile。
     * 状态是"粘性"的：缓存完成后停在 Done、空间满后停在 Full，直到恢复播放才回到 None，
     * 这样暂停期间的提示才能稳定常驻，不会一闪而过。
     */
    @Volatile
    private var cacheStateInternal = VideoPlayerCacheState.None
    /** 缓存下载速度（字节/秒）；由预取线程的进度回调估算，@Volatile 供 UI 读取 */
    @Volatile
    private var cacheSpeedInternal = 0L
    /** 预取代次：仅在主线程自增，后台预取线程读取以判断结果是否已被取消作废 */
    @Volatile
    private var prefetchGeneration = 0L
    /** 主线程 Handler：用于“暂停状态下跳转后延迟重启预取” */
    private val mainHandler = Handler(Looper.getMainLooper())
    /** 延迟重启预取的任务：跳转后等播放器上报新的字节前沿，再重新开始缓存 */
    private val prefetchRestart = Runnable {
        val player = mPlayer
        if (player != null && !player.playWhenReady) startPrefetch()
    }
    /** 缓存速度采样窗口累加 */
    private var cacheSampleBytes = 0L
    private var cacheSampleStartMs = 0L

    init {
        initPlayer()
    }

    @OptIn(UnstableApi::class)
    override fun initPlayer() {
        val renderersFactory = DefaultRenderersFactory(context).apply {
            setExtensionRendererMode(
                when (options.enableFfmpegAudioRenderer) {
                    true -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    false -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                }
            )
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                MIN_BUFFER_MS,
                MAX_BUFFER_MS,
                BUFFER_FOR_PLAYBACK_MS,
                BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            // 以**字节上限**为准，而不是时间阈值优先。
            // 时间优先（true）会让 60s 缓冲无视 TARGET_BUFFER_BYTES_CAP：4K/高码率下
            // 60s 样本远超上限，且样本缓冲分配在 Java 堆上 → 直接 OOM（历史 bugreport 已出现）。
            // 字节优先时，时间阈值只是"最多缓冲多少"，实际由堆安全上限截断。
            .setPrioritizeTimeOverSizeThresholds(false)
            // 缓冲字节上限改为基于进程堆上限动态计算（见 TARGET_BUFFER_BYTES_CAP 说明），
            // 仅在内存维度兜底，避免低堆设备（如模拟器 192MB）把样本缓冲撑爆导致 OOM；
            // 普通/大码流仍由时间上限（MIN/MAX_BUFFER_MS）主导可播放时长。
            .setTargetBufferBytes(TARGET_BUFFER_BYTES_CAP)
            .build()
        mPlayer = ExoPlayer
            .Builder(context)
            .setRenderersFactory(renderersFactory)
            .setLoadControl(loadControl)
            // 播放期间持有网络/CPU 唤醒锁，防止 TV/移动端休眠或降频导致掉帧卡顿
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekForwardIncrementMs(1000 * 10)
            .setSeekBackIncrementMs(1000 * 5)
            .build()

        initListener()
        // 提升主线程调度优先级，保证卡顿/出错时用户输入仍优先响应
        boostMainThreadPriority()
    }

    private fun initListener() {
        mPlayer?.addListener(this)
        mPlayer?.addAnalyticsListener(analyticsListener)
    }

    /**
     * 提升处理输入/UI 的主线程调度优先级。
     *
     * 卡顿或出错时，播放器内部消息（buffer/track 选择/state 机）与 UI 输入共用主线程消息队列，
     * 重活会挤占输入响应。这里把主线程优先级提到 URGENT_DISPLAY(-8)：高于普通后台(10)/默认(0)，
     * 保证输入及时被调度；但仍低于解码线程(AUDIO -16)，不会饿死解码导致更卡。
     * release 时通过 [restoreMainThreadPriority] 精确还原，避免对进程其他界面造成长期全局影响。
     */
    private fun boostMainThreadPriority() {
        val mainThread = Looper.getMainLooper().thread
        if (!mainThread.isAlive) return
        try {
            savedMainThreadPriority = Process.getThreadPriority(mainThread.id.toInt())
            Process.setThreadPriority(mainThread.id.toInt(), Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Exception) {
            // 无权限或失败则忽略，不影响播放功能
        }
    }

    /** 还原主线程优先级，消除全局副作用 */
    private fun restoreMainThreadPriority() {
        val prio = savedMainThreadPriority ?: return
        try {
            val mainThread = Looper.getMainLooper().thread
            if (mainThread.isAlive) Process.setThreadPriority(mainThread.id.toInt(), prio)
        } catch (_: Exception) {
            // 忽略：还原失败不影响后续
        } finally {
            savedMainThreadPriority = null
        }
    }

    @OptIn(UnstableApi::class)
    override fun setHeader(headers: Map<String, String>) {

    }

    @OptIn(UnstableApi::class)
    override fun playUrl(videoUrl: String?, audioUrl: String?) {
        playUrls(listOfNotNull(videoUrl), listOfNotNull(audioUrl))
    }

    @OptIn(UnstableApi::class)
    override fun playUrls(videoUrls: List<String>, audioUrls: List<String>) {
        // 换视频：先停掉上一部的预取。缓存区只保留当前播放视频的内容，
        // 但用【稳定 key】判断是否真的换了视频：同一视频签名刷新后 path 不变，
        // 不再无谓清空，退出重进可直接命中上次的缓存。
        cancelPrefetch()
        mainHandler.removeCallbacks(prefetchRestart)
        // 新视频尚未出画面：在首帧渲染前不再允许触发预取写入
        firstFrameRendered = false
        val normalizedVideoUrls = videoUrls.filter { it.isNotBlank() }.distinct()
        val normalizedAudioUrls = audioUrls.filter { it.isNotBlank() }.distinct()
        val cacheIdentity = normalizedVideoUrls.firstOrNull()
            ?.let { StableCacheKeyFactory.keyFor(Uri.parse(it)) } ?: ""
        if (cacheIdentity != currentCacheIdentity) {
            currentCacheIdentity = cacheIdentity
            // 清空排在预取线程上执行（与预取任务天然串行），既不阻塞主线程也不抢用户输入。
            // 传白名单：只淘汰上一个视频的残留，保留本次视频所有候选地址的片段。
            // 这样即便清理晚于新视频首段写入，也不会把刚下载的内容删掉。
            val keepKeys = (normalizedVideoUrls + normalizedAudioUrls)
                .mapTo(HashSet()) { StableCacheKeyFactory.keyFor(Uri.parse(it)) }
            clearCacheAsync(keepKeys)
        }
        synchronized(cdnLock) {
            lastVideoUrls = normalizedVideoUrls
            lastAudioUrls = normalizedAudioUrls
            lastVideoUrl = lastVideoUrls.firstOrNull()
            lastAudioUrl = lastAudioUrls.firstOrNull()
            // 新视频的 CDN 健康状态独立计算
            cdnFailedUrls.clear()
        }
        errorRetryCount = 0
        recoveryBaselinePosition = 0L
        mMediaSource = buildMediaSource(lastVideoUrls, lastAudioUrls)
    }

    /**
     * 异步清空磁盘缓存中除 [keepKeys] 之外的片段：
     * post 到单线程预取执行器，保证“先清空、后预取”的顺序，也不占用主线程。
     */
    private fun clearCacheAsync(keepKeys: Set<String>) {
        try {
            prefetchExecutor.execute {
                try {
                    VideoCacheProvider.clearExcept(context, keepKeys)
                } catch (_: Exception) {
                    // 清理失败不影响播放，残留片段由 LRU 上限兜底
                }
            }
        } catch (_: Exception) {
            // 执行器已关闭（release 之后再次调用）时忽略
        }
    }

    /**
     * 构建合并媒体源（视频轨 + 可选音频轨）。抽成独立方法供 [playUrl] 与错误自愈复用：
     * MediaSource 实例只能 prepare 一次，自愈时必须用新实例重建，否则 ExoPlayer 会复用失败。
     */
    @OptIn(UnstableApi::class)
    private fun buildMediaSource(videoUrls: List<String>, audioUrls: List<String>): MediaSource {
        // MStar / Realtek 等平台的 AV1 解码器注册的是私有 mime video/av1，
        // 需要重写视频轨 mime 才能被 ExoPlayer 找到，见 Av1MimeRewriteExtractorsFactory
        val extractorsFactory = if (options.enableAv1MimeRewrite) {
            Av1MimeRewriteExtractorsFactory()
        } else {
            DefaultExtractorsFactory()
        }
        val videoMediaSource = buildTrackMediaSource(videoUrls, extractorsFactory, isVideo = true)
        val audioMediaSource = buildTrackMediaSource(audioUrls, extractorsFactory, isVideo = false)

        val mediaSources = listOfNotNull(videoMediaSource, audioMediaSource)
        return MergingMediaSource(*mediaSources.toTypedArray())
    }

    @OptIn(UnstableApi::class)
    private fun buildTrackMediaSource(
        urls: List<String>,
        extractorsFactory: ExtractorsFactory,
        isVideo: Boolean
    ): MediaSource? {
        val primaryUrl = urls.firstOrNull() ?: return null
        val failoverFactory = DataSource.Factory {
            CdnFailoverDataSource(
                upstreamFactory = upstreamFactory,
                // 每次新建 DataSource 都读取最新候选顺序：失败过的节点排在最后，
                // 避免后续 seek/重载先打到坏节点，但候选列表永不为空
                urls = { if (isVideo) currentVideoUrls() else currentAudioUrls() },
                onCandidateSelected = { url ->
                    if (isVideo) {
                        lastVideoUrl = url
                        markCdnSelected(url)
                    } else {
                        lastAudioUrl = url
                        markCdnSelected(url)
                    }
                    Log.i(TAG, "CDN ${if (isVideo) "video" else "audio"} 使用 ${cdnHost(url)}")
                },
                onCandidateFailed = { url -> markCdnFailed(url) }
            )
        }
        val cacheFactory = playbackCacheDataSourceFactory(failoverFactory)
        return ProgressiveMediaSource.Factory(cacheFactory, extractorsFactory)
            .createMediaSource(MediaItem.fromUri(primaryUrl))
    }

    /**
     * 标记失败候选：只降低优先级，不永久移除。
     * 快进/快退会频繁取消在途读；如果把偶发 IO 错误的候选直接删掉，
     * 候选列表很快会被清空，后续 seek 会立刻抛 "All CDN candidates failed"。
     */
    private fun markCdnFailed(url: String) {
        Log.w(TAG, "CDN 候选失败，降低优先级：${cdnHost(url)}")
        synchronized(cdnLock) {
            cdnFailedUrls.add(url)
        }
    }

    /** 候选成功 open 后恢复其优先级（它不是永久坏节点） */
    private fun markCdnSelected(url: String) {
        synchronized(cdnLock) {
            cdnFailedUrls.remove(url)
        }
    }

    /** 候选顺序：未失败节点在前，失败节点最后兜底；列表不会被清空 */
    private fun orderedVideoUrls(): List<String> = synchronized(cdnLock) {
        lastVideoUrls.filterNot { it in cdnFailedUrls } +
                lastVideoUrls.filter { it in cdnFailedUrls }
    }

    private fun orderedAudioUrls(): List<String> = synchronized(cdnLock) {
        lastAudioUrls.filterNot { it in cdnFailedUrls } +
                lastAudioUrls.filter { it in cdnFailedUrls }
    }

    private fun currentVideoUrls(): List<String> = orderedVideoUrls()

    private fun currentAudioUrls(): List<String> = orderedAudioUrls()

    private fun cdnHost(url: String): String = Uri.parse(url).host ?: "unknown"

    @OptIn(UnstableApi::class)
    override fun prepare() {
        val mediaSource = mMediaSource ?: return
        mPlayer?.setMediaSource(mediaSource)
        mPlayer?.prepare()
        scheduleAv1DecodeCheck()
    }

    /**
     * AV1 mime 重写后的兜底检测：厂商解码器可能实现残缺，匹配上了也解不出画面，
     * 此时既不报错也不出帧。准备播放后若音频已就绪（READY）却迟迟渲染不出首帧，
     * 判定为 AV1 解码失败，回调上层降级到其他编码。
     */
    private fun scheduleAv1DecodeCheck() {
        av1FallbackJob?.cancel()
        av1FirstFrameRendered = false
        if (!options.enableAv1MimeRewrite) return
        av1FallbackJob = mainScope.launch {
            delay(AV1_DECODE_CHECK_DELAY_MS)
            val player = mPlayer ?: return@launch
            // 只在实际播放 AV1 轨时才兜底。enableAv1MimeRewrite 是按设备全局开启的
            // （MStar/Realtek 等），但当前视频可能是 H.264/HEVC；若开局网络慢导致首帧
            // 晚于检测窗口，不能被误判为 AV1 解码失败而强制切编码、重启播放
            // ——那正是"开局卡住、快进后反而恢复"的表现。
            val videoMime = player.videoFormat?.sampleMimeType.orEmpty()
            if (!videoMime.contains("av1", ignoreCase = true) &&
                !videoMime.contains("av01", ignoreCase = true)
            ) return@launch
            // 只在已 READY 且应播放时才判定失败，避免网络缓冲慢被误判
            if (!av1FirstFrameRendered &&
                player.playbackState == Player.STATE_READY &&
                player.playWhenReady
            ) {
                // 降级回调由上层实现，可能抛异常；此处兜底，避免主线程被未捕获异常拖崩进程
                try {
                    options.onAv1DecodeFailed?.invoke()
                } catch (_: Exception) {
                    // 忽略上层降级回调异常，播放器自身仍可用
                }
            }
        }
    }

    override fun start() {
        mainHandler.removeCallbacks(prefetchRestart)
        cancelPrefetch()
        mPlayer?.play()
    }

    override fun pause() {
        mPlayer?.pause()
        // 用户主动暂停才预取；生命周期暂停（切后台/锁屏）不预取，见 setHostInBackground
        if (!hostInBackground) startPrefetch()
    }

    override fun setHostInBackground(inBackground: Boolean) {
        hostInBackground = inBackground
        if (inBackground) {
            // 后台不再写盘：立刻停掉正在跑的预取（CacheWriter 会阻塞在当前 read 上）
            mainHandler.removeCallbacks(prefetchRestart)
            cancelPrefetch()
        } else if (mPlayer?.playWhenReady == false) {
            // 回到前台且仍处于暂停：恢复"暂停即预取"的语义
            startPrefetch()
        }
    }

    override fun stop() {
        cancelPrefetch()
        mPlayer?.stop()
    }

    override fun reset() {
        // 无额外状态需要单独清理：stop() 已让 ExoPlayer 回到 IDLE 并停掉暂停预取。
        // 此前是 TODO，一旦被调用就抛 NotImplementedError 崩溃。
        stop()
    }

    override val isPlaying: Boolean
        get() = mPlayer?.isPlaying == true

    override fun seekTo(time: Long) {
        cancelPrefetch()
        mPlayer?.seekTo(time)
        // 暂停状态下跳转：跳转会取消预取，这里延迟重启，保证暂停期间缓存提示仍常驻
        if (mPlayer?.playWhenReady == false) {
            mainHandler.removeCallbacks(prefetchRestart)
            mainHandler.postDelayed(prefetchRestart, PREFETCH_RESTART_DELAY_MS)
        }
    }

    override fun release() {
        av1FallbackJob?.cancel()
        av1FallbackJob = null
        val player = mPlayer ?: run {
            // 已释放过：仍还原主线程优先级并直接返回，保证幂等
            restoreMainThreadPriority()
            return
        }
        // 释放前先剥离视频 Surface：MediaCodec 仍持有旧 Surface 时直接 release
        // 是 Media3 常见的 native 崩溃来源（SIGSEGV），先 clear 掉可消除该风险。
        try {
            player.clearVideoSurface()
        } catch (_: Exception) {
            // Surface 可能已被系统回收，忽略
        }
        // 释放路径必须异常安全：任何异常都绝不能向上冒泡，
        // 否则会在非预期线程触发未捕获异常 -> 进程被 SIGKILL（data_app_crash）。
        try {
            player.release()
        } catch (_: Exception) {
            // 重复释放等异常，忽略
        }
        mPlayer = null
        // 停止暂停预取并关闭后台线程，避免泄漏
        mainHandler.removeCallbacks(prefetchRestart)
        cancelPrefetch()
        try {
            prefetchExecutor.shutdown()
        } catch (_: Exception) {
            // 忽略
        }
        // 还原主线程优先级，消除全局副作用
        restoreMainThreadPriority()
    }

    // ===================== 暂停预取（磁盘缓冲） =====================
    // 仅在暂停时把后续视频段写入磁盘缓存：恢复播放时命中缓存可抗网络抖动。
    // 播放时已恢复 media3 默认的「边播边缓存」（见 [dataSourceFactory]），与预取写入同一缓存，
    // 预取从 [cachedFrontier] 已缓存字节前沿续写，二者无缝衔接。
    // 预取在 BACKGROUND 优先级单线程、限速下载，不抢占正在播放的视频流与用户输入。

    /**
     * 该 URL 在磁盘缓存中已覆盖到的最远字节偏移（完全没有缓存则为 0）。
     * 空洞片段（length <= 0）不计入，避免用洞的边界当前沿。
     * 直接查缓存自身，不依赖 AnalyticsListener 的 URI 匹配 —— 那条路一旦对不上
     * （播放 URL 与上报 URI 存在细微差异）就会永远从 0 开始，白下载已看过的部分。
     */
    private fun cachedFrontier(url: String): Long {
        return try {
            // 必须与 CacheDataSource 写入时同一套 key 规则（剥离签名），否则永远查不到
            cache.getCachedSpans(StableCacheKeyFactory.keyFor(Uri.parse(url)))
                .filter { it.length > 0 }
                .maxOfOrNull { it.position + it.length } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    /** 暂停时启动预取：从各媒体“已加载到的字节前沿”向后把视频（以及可选的音频）写入磁盘缓存。
     *
     * 注意：DataSpec 的位置/长度单位是**字节**，而 player.bufferedPosition/duration 是**毫秒**，
     * 二者不可混用（早期实现误把毫秒当字节，导致只请求了一个极小的错误区间、瞬间完成、测不到速度）。
     * 起点取自磁盘缓存已覆盖的最远字节（见 [cachedFrontier]），CacheWriter 会自动跳过已缓存区间。
     *
     * 状态机：Caching（下载中）→ Done（缓存完成）或 Full（空间满）。
     * 两者都是粘性状态，暂停期间保持不变，直到恢复播放才回到 None，保证提示常驻。
     */
    @OptIn(UnstableApi::class)
    private fun startPrefetch() {
        if (cacheStateInternal == VideoPlayerCacheState.Caching) return
        // 后台/锁屏时一律不预取（含跳转后延迟重启这条路径）
        if (hostInBackground) return
        // 尚未出画面时的 pause()（初始化、切清晰度/编码的中间态）不预取，避免刚打开就写盘
        if (!firstFrameRendered) return
        val videoUrl = lastVideoUrl ?: return
        val audioUrl = lastAudioUrl
        // 起点 = 该 URL 在磁盘缓存里已覆盖到的最远字节；无缓存则为 0。
        // 直接问缓存自己，避免依赖 onLoadCompleted 的 URI 匹配（此前匹配不上，永远从 0 开始）。
        val videoStart = cachedFrontier(videoUrl)
        val audioStart = audioUrl?.let { cachedFrontier(it) }
        cacheStateInternal = VideoPlayerCacheState.Caching
        cacheSpeedInternal = 0L
        prefetchCanceled = false
        // 代次：主线程每次启动/取消预取都会自增，后台线程据此判断结果是否已过期（被取消）
        val generation = ++prefetchGeneration
        Log.i(TAG, "暂停预取启动：videoStart=${videoStart}B audioStart=${audioStart}B")
        prefetchJob = CoroutineScope(prefetchDispatcher).launch {
            try {
                var result = prefetchUrl(videoUrl, videoStart, isVideo = true)
                // 视频段没有触发“空间满”时，再尝试缓存音频段；任一段满即视为整体满
                if (result == VideoPlayerCacheState.Done && audioUrl != null && audioStart != null) {
                    result = prefetchUrl(audioUrl, audioStart, isVideo = false)
                }
                // 只有本次预取仍是最新任务时才落状态，避免恢复播放（cancelPrefetch）后又被覆盖
                if (prefetchGeneration == generation) {
                    cacheStateInternal = result
                }
            } catch (_: Exception) {
                // 预取失败（网络/取消）不影响播放：本次不展示缓存提示
                if (prefetchGeneration == generation) {
                    cacheStateInternal = VideoPlayerCacheState.None
                }
            }
        }
    }

    /**
     * 预取单个 URL：从字节偏移 [startByte] 下载到文件末尾（受 LRU 上限控总空间）。
     * 已缓存的区间由 [CacheWriter] 自动跳过，不会重复下载。
     * 用独立的限速客户端（[PREFETCH_MAX_BYTES_PER_SEC]）避免占满带宽/eMMC。
     * 本方法在后台线程执行，不访问 ExoPlayer。
     *
     * @return 读完/已全部命中缓存 → [VideoPlayerCacheState.Done]；
     *         磁盘缓存已达上限（无法再存更多）→ [VideoPlayerCacheState.Full]；
     *         因网络/IO 错误提前结束（部分已缓存）→ [VideoPlayerCacheState.Error]（**不能谎报为完成**）。
     *
     * ⚠️ 早前实现把 `writer.cache()` 的异常直接吞掉并 return Done，导致“只缓存了一小部分就显示
     * 缓存完成”的假象——B 站签名 URL 过期、CDN 断流等都会让预取中途抛异常。这里改为：
     * 区分“取消”与“真实错误”，真实错误先有限重试（绕过偶发断流），仍失败才如实报 Error，
     * 且“空间满”主动 cancel 触发的异常必须判为 Full 而非误报。
     */
    @OptIn(UnstableApi::class)
    private fun prefetchUrl(url: String, startByte: Long, isVideo: Boolean): VideoPlayerCacheState {
        // -1L 即 LENGTH_UNSET：读到末尾。单位是字节，绝非毫秒。
        val dataSpec = DataSpec.Builder()
            .setUri(url)
            .setPosition(startByte)
            .setLength(-1L)
            .build()
        val startMs = System.currentTimeMillis()
        cacheSampleBytes = 0L
        cacheSampleStartMs = startMs
        // 缓存容量上限（LRU 会一直把总量压在 MAX 以内）
        val fullThreshold = (VideoCacheProvider.MAX_CACHE_BYTES * CACHE_FULL_THRESHOLD_RATIO).toLong()
        var overflowBytes = 0L
        var reachedFull = false
        // 进度回调复用：跨重试累计，避免每次重头计速；空间满时主动 cancel 并标记
        val progressListener = CacheWriter.ProgressListener { _, _, newBytesCached ->
            // 估算瞬时下载速度（每 CACHE_SPEED_WINDOW_MS 滑动窗口），供 UI 显示缓存速度
            cacheSampleBytes += newBytesCached
            val now = System.currentTimeMillis()
            val dt = now - cacheSampleStartMs
            if (dt >= CACHE_SPEED_WINDOW_MS) {
                cacheSpeedInternal = (cacheSampleBytes * 1000L) / dt
                cacheSampleBytes = 0L
                cacheSampleStartMs = now
            }
            // 空间已满：再给一小段宽限（让 LRU 淘汰旧内容、把当前视频紧接的一段存进盘），
            // 宽限用尽即停止，避免在满盘状态下无休止下载（下载完又被淘汰，纯浪费带宽）。
            if (cache.cacheSpace >= fullThreshold) {
                overflowBytes += newBytesCached
                if (overflowBytes >= CACHE_FULL_GRACE_BYTES) {
                    reachedFull = true
                    cacheWriter?.cancel()
                }
            }
        }

        var failed = false
        var attempt = 0
        while (attempt <= PREFETCH_MAX_RETRIES) {
            attempt++
            val writer = CacheWriter(prefetchCacheDataSource(isVideo), dataSpec, null, progressListener)
            cacheWriter = writer
            val canceled = try {
                writer.cache()
                false
            } catch (e: Exception) {
                // “空间满”是我们主动 cancel 触发的 IOException，必须判为 Full，不可当错误处理/重试
                if (reachedFull) return VideoPlayerCacheState.Full
                // 取消（恢复播放/跳转）引发的异常：交由代次校验屏蔽，这里直接结束
                if (prefetchCanceled && e is IOException && e.message == "prefetch canceled") {
                    true
                } else {
                    // 真实网络/IO 错误：记录日志，进入重试或最终报 Error
                    Log.w(TAG, "暂停预取第 $attempt/${PREFETCH_MAX_RETRIES + 1} 次失败（部分已缓存），将重试", e)
                    failed = true
                    false
                }
            } finally {
                cacheWriter = null
            }
            if (canceled || prefetchCanceled) return VideoPlayerCacheState.None
            if (!failed) break // 成功写满（到末尾，或中途触发 Full 已在上面 return）
            // 失败：退避后重试；重试前若已被取消则中止
            if (prefetchCanceled) return VideoPlayerCacheState.None
            if (attempt <= PREFETCH_MAX_RETRIES) Thread.sleep(PREFETCH_RETRY_BACKOFF_MS)
        }
        // 下载在窗口内快速结束（或数据量很小）时用总平均速度兜底，避免只显示“正在缓存”而无速度
        val totalDt = System.currentTimeMillis() - startMs
        if (cacheSpeedInternal == 0L && cacheSampleBytes > 0 && totalDt > 0) {
            cacheSpeedInternal = cacheSampleBytes * 1000L / totalDt
        }
        return when {
            reachedFull -> VideoPlayerCacheState.Full
            failed -> VideoPlayerCacheState.Error
            else -> VideoPlayerCacheState.Done
        }
    }

    /** 取消暂停预取：停止 CacheWriter 并取消协程，置回无缓存任务状态（恢复播放/跳转/停止时调用） */
    private fun cancelPrefetch() {
        prefetchGeneration++
        // 先置取消标志：让正在阻塞读取的上游立刻抛异常退出（比 cacheWriter.cancel 更快更可靠）
        prefetchCanceled = true
        cacheWriter?.cancel()
        cacheWriter = null
        prefetchJob?.cancel()
        prefetchJob = null
        cacheStateInternal = VideoPlayerCacheState.None
        cacheSpeedInternal = 0L
    }

    override val currentPosition: Long
        get() = mPlayer?.currentPosition ?: 0
    override val duration: Long
        get() = mPlayer?.duration ?: 0
    override val bufferedPercentage: Int
        get() = mPlayer?.bufferedPercentage ?: 0

    override fun setOptions() {
        mPlayer?.playWhenReady = true
    }

    override var speed: Float
        get() = mPlayer?.playbackParameters?.speed ?: 1f
        set(value) {
            mPlayer?.setPlaybackSpeed(value)
        }
    override val tcpSpeed: Long
        get() = latestBitrateEstimate / 8

    override val cacheSpeed: Long
        get() = cacheSpeedInternal

    override val cacheState: VideoPlayerCacheState
        get() = cacheStateInternal

    // 以下 Player.Listener 回调均在主线程（playbackLooper=main）触发，必须保持轻量：
    // 不得做同步阻塞重活（网络/IO/大解析），否则会挤占输入响应。重活一律异步到 IO 线程，
    // 这也是“卡顿/出错时用户输入仍响应”的关键保障之一。
    override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
            Player.STATE_IDLE -> mPlayerEventListener?.onIdle()
            Player.STATE_BUFFERING -> mPlayerEventListener?.onBuffering()
            Player.STATE_READY -> mPlayerEventListener?.onReady()
            Player.STATE_ENDED -> mPlayerEventListener?.onEnd()
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
            // 真正恢复播放：停止暂停预取。错误计数仅在自愈后稳定播放超过阈值时才清零，
            // 否则 play→pause 抖动即可清零，MAX_RECOVERABLE_RETRIES 形同虚设。
            cancelPrefetch()
            if (currentPosition - recoveryBaselinePosition >= RETRY_RESET_PLAY_DURATION_MS) {
                errorRetryCount = 0
            }
            mPlayerEventListener?.onPlay()
        } else {
            mPlayerEventListener?.onPause()
        }
    }

    override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) {
        mPlayerEventListener?.onSeekBack(seekBackIncrementMs)
    }

    override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) {
        mPlayerEventListener?.onSeekForward(seekForwardIncrementMs)
    }

    override val debugInfo: String
        get() {
            return """
                player: ${androidx.media3.common.MediaLibraryInfo.VERSION_SLASHY}
                time: ${currentPosition.formatHourMinSec()} / ${duration.formatHourMinSec()}
                buffered: $bufferedPercentage%
                resolution: ${mPlayer?.videoSize?.width} x ${mPlayer?.videoSize?.height}
                audio: ${(mPlayer?.audioFormat?.bitrate ?: 0) / 1000} kbps
                video cdn: ${lastVideoUrl?.let(::cdnHost) ?: "null"}
                audio cdn: ${lastAudioUrl?.let(::cdnHost) ?: "null"}
                video codec: ${mPlayer?.videoFormat?.sampleMimeType ?: "null"}
                audio codec: ${mPlayer?.audioFormat?.sampleMimeType ?: "null"} (${getAudioRendererName()})
            """.trimIndent()
        }

    private fun getAudioRendererName(): String {
        val rendererCount = mPlayer?.rendererCount ?: return "UnknownRenderer"
        for (i in 0 until rendererCount) {
            val renderer = mPlayer!!.getRenderer(i)
            if (renderer.trackType == C.TRACK_TYPE_AUDIO && renderer.state == Renderer.STATE_STARTED) {
                return renderer.name
            }
        }
        return "UnknownRenderer"
    }

    override val videoWidth: Int
        get() = mPlayer?.videoSize?.width ?: 0
    override val videoHeight: Int
        get() = mPlayer?.videoSize?.height ?: 0

    // 错误回调在主线程触发：仅做轻量转发或自愈（上层不应在此同步做网络重试/IO）。
    // 可恢复的瞬时错误（网络抖动、直播窗口落后、TV 帧率切换导致 Surface 重建引发的
    // 编解码器资源忙/初始化失败等）尝试原地自愈：重建媒体源并从出错位置续播，
    // 避免播放器变成死态后被迫退出播放页。自愈次数耗尽或错误不可恢复才转发上层。
    override fun onPlayerError(error: PlaybackException) {
        val remainingVideoUrls = synchronized(cdnLock) { lastVideoUrls.toList() }
        val remainingAudioUrls = synchronized(cdnLock) { lastAudioUrls.toList() }
        // 所有 CDN 候选均已失败：继续重建只会重复请求坏节点，直接向上层报错
        if (remainingVideoUrls.isEmpty()) {
            mPlayerEventListener?.onError(error)
            return
        }
        if (isRecoverable(error) && errorRetryCount < MAX_RECOVERABLE_RETRIES) {
            errorRetryCount++
            val resumePos = currentPosition
            // 重置计数基线：自愈后必须稳定播放超过阈值才允许再次清零重试计数
            recoveryBaselinePosition = resumePos
            Log.w(TAG, "播放错误自愈 #$errorRetryCount (code=${error.errorCode}, ${error.message})，重建媒体源续播 @${resumePos}ms")
            mainScope.launch {
                delay(RECOVERABLE_RETRY_DELAY_MS)
                if (mPlayer == null) return@launch
                val rebuilt = buildMediaSource(remainingVideoUrls, remainingAudioUrls)
                mMediaSource = rebuilt
                // 新媒体源尚未渲染首帧：重置门闩，避免自愈期间的 pause() 误触发预取写入
                firstFrameRendered = false
                try {
                    // 必须复用自身的 prepare() 而非 player.prepare()：前者会重调度 AV1 首帧
                    // 检测协程并重置 av1FirstFrameRendered。若直接调 player.prepare()，
                    // 自愈发生在 AV1 检测窗口内时旧协程仍按旧源判定，解码兜底会失效。
                    prepare()
                    val player = mPlayer ?: return@launch
                    player.seekTo(resumePos)
                    player.playWhenReady = true
                    player.play()
                } catch (e: Exception) {
                    // 自愈执行异常，回退到上层错误流程
                    Log.e(TAG, "播放错误自愈失败，转发上层", e)
                    mPlayerEventListener?.onError(error)
                }
            }
            return
        }
        mPlayerEventListener?.onError(error)
    }

    /** 判断是否为可原地自愈的瞬时错误；非此类（如格式不支持/DRM）直接走上层错误流程 */
    private fun isRecoverable(error: PlaybackException): Boolean {
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED -> true
            else -> false
        }
    }

    companion object {
        /** AV1 解码兜底检测的等待时间：音频已就绪但这么久还没渲染出首帧，视为解码失败 */
        private const val AV1_DECODE_CHECK_DELAY_MS = 8000L

        /** 磁盘缓存达到该比例即视为“空间已满”（LRU 一直把总量压在上限内，故留 5% 余量） */
        private const val CACHE_FULL_THRESHOLD_RATIO = 0.95

        /** 达到上限后仍允许写出的字节数：让 LRU 有机会淘汰旧内容、把当前视频紧接的一段存进盘 */
        private const val CACHE_FULL_GRACE_BYTES = 16L * 1024 * 1024

        /** 暂停状态下跳转后，延迟重启预取的等待时间（等播放器上报新的字节前沿） */
        private const val PREFETCH_RESTART_DELAY_MS = 800L

        /** 暂停预取遇到网络/IO 错误时的最大重试次数（绕过 B 站 CDN 偶发断流；0 表示不重试） */
        private const val PREFETCH_MAX_RETRIES = 2

        /** 重试退避时间（毫秒）；在后台单线程 sleep，不阻塞主线程/播放 */
        private const val PREFETCH_RETRY_BACKOFF_MS = 1000L

        /** 缓存下载速度采样窗口（毫秒）：越小越灵敏，但抖动越大 */
        private const val CACHE_SPEED_WINDOW_MS = 300L

        // 缓冲策略：比 ExoPlayer 默认（min/max 各 50s）更激进，弱网下更少 re-buffer
        private const val MIN_BUFFER_MS = 60_000
        private const val MAX_BUFFER_MS = 120_000
        private const val BUFFER_FOR_PLAYBACK_MS = 2_500
        private const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 5_000
        // 缓冲字节上限：基于进程堆上限动态计算，绝不能硬编码大值。
        // ExoPlayer 的样本缓冲（DefaultAllocator）分配在 Java 堆上，
        // 硬编码 150MB 在低堆设备（如本机 192MB 上限）会直接 OOM——
        // 见 bugreport：java.lang.OutOfMemoryError @ Okio Segment.kt:62（网络读取时堆耗尽）。
        // 策略：取 maxMemory 的 30%，绝对不超过 80MB，至少 15MB，
        // 给应用自身、OkHttp/Okio 网络缓冲与解码器留足余量。
        //   192MB 堆设备 → 约 57MB（≈30Mbps 下 15s 缓冲，足够吸收网络抖动）
        //   512MB 堆设备 → 封顶 80MB（≈30Mbps 下 21s 缓冲）
        private val TARGET_BUFFER_BYTES_CAP: Int =
            (Runtime.getRuntime().maxMemory() * 30 / 100)
                .coerceAtMost(80L * 1024 * 1024)
                .coerceAtLeast(15L * 1024 * 1024)
                .toInt()
    }
}

/**
 * 视频/音频轨的 CDN failover 数据源。
 *
 * B 站 DASH 返回的 baseUrl/backUrl 指向不同 CDN，但内容相同。默认播放器只会请求第一个；
 * 本实现在当前节点 open/read 出现 IO 错误时切换下一个候选，并从**已成功读取的字节位置**
 * 继续请求，避免从头下载或丢失续播位置。只有全部候选都失败才把异常交给 ExoPlayer。
 */
@OptIn(UnstableApi::class)
private class CdnFailoverDataSource(
    private val upstreamFactory: DataSource.Factory,
    private val urls: () -> List<String>,
    private val onCandidateSelected: (String) -> Unit,
    private val onCandidateFailed: (String) -> Unit
) : BaseDataSource(true) {
    private var upstream: DataSource? = null
    private var originalSpec: DataSpec? = null
    /** 本次 open 已尝试过的 URL：DataSource 可能被复用，必须在每次 open 重置 */
    private val attemptedUrls = mutableSetOf<String>()
    /** 当前实际使用的候选 URL：读取中断时标记它失败 */
    private var currentUrl: String? = null
    private var bytesRead = 0L
    /** BaseDataSource 要求 close 时只能结束已 open 的传输，否则可能触发断言异常 */
    private var opened = false
    /** ExoPlayer 在 seek/停止时会 close 在途 DataSource；此时 read 的 IOException 是取消，不是 CDN 故障 */
    @Volatile
    private var closed = false

    override fun open(dataSpec: DataSpec): Long {
        originalSpec = dataSpec
        bytesRead = 0L
        closed = false
        // CacheDataSource 会复用同一个 upstream DataSource；这里必须按“本次 open”重置状态，
        // 否则连续 seek 会让候选游标累积到末尾，后续每次打开都直接报 All CDN candidates failed。
        attemptedUrls.clear()
        currentUrl = null
        failoverRounds = 0
        // 先上报 initializing 再真正建连：BaseDataSource 契约是
        // transferInitializing → transferStarted；旧实现先建连再上报，
        // 会让分析器的传输事件与实际连接错位（带宽/耗时统计偏差）。
        transferInitializing(dataSpec)
        val openedSource = connectNext(dataSpec)
        upstream = openedSource.source
        transferStarted(dataSpec)
        opened = true
        return openedSource.length
    }

    /** 本次 open 内已用掉的"整轮重试"次数：避免候选耗尽后无限重试 */
    private var failoverRounds = 0

    private companion object {
        /** 一次 open 内允许的整轮重试次数（候选全部失败后再整体重来一轮） */
        const val MAX_FAILOVER_ROUNDS = 1
        /** 整轮重试前的退避，给偶发断流/CDN 抖动一点恢复时间（在加载线程上阻塞） */
        const val FAILOVER_RETRY_BACKOFF_MS = 300L
    }

    private var connectedSpec: DataSpec? = null

    private data class OpenedSource(val source: DataSource, val length: Long)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        // 切源后必须循环重试：备用节点紧接着也读坏时，继续尝试下一个候选，
        // 而不是让单次 read 的异常直接冒泡到 ExoPlayer（旧实现只重试一次）。
        while (true) {
            val source = upstream ?: throw IOException("CDN data source is not open")
            val read = try {
                source.read(buffer, offset, length)
            } catch (error: IOException) {
                // seek/停止时 ExoPlayer 会先 close 当前 DataSource；随后 read 抛出的 IOException
                // 是取消信号。绝不能把取消当成 CDN 故障去切节点/标记失败，
                // 否则快进快退时会很快把候选全部标坏并抛 "All CDN candidates failed"。
                if (closed) throw error
                Log.w("ExoMediaPlayer", "CDN 读取中断，尝试切换：${error.message}")
                // 当前候选确实读坏了：降优先级，并阻止本次 open 再回到它
                currentUrl?.let { failedUrl ->
                    attemptedUrls.add(failedUrl)
                    onCandidateFailed(failedUrl)
                }
                val spec = originalSpec ?: throw error
                val resumeSpec = spec.buildUpon().apply {
                    // 续传起点用字节前沿；bytesRead 累计所有已成功读取的字节（含前几次切源）
                    setPosition(spec.position + bytesRead)
                    if (spec.length != C.LENGTH_UNSET.toLong()) {
                        setLength((spec.length - bytesRead).coerceAtLeast(0L))
                    }
                }.build()
                try {
                    source.close()
                } catch (_: Exception) {
                    // 关闭旧连接失败不影响切换
                }
                upstream = null
                // 把读取异常作为 cause 传入：没有备用节点时仍能报出真实网络错误
                val replacement = try {
                    connectNext(resumeSpec, error)
                } catch (retryError: IOException) {
                    // 所有候选在本轮都失败了：单节点视频（无 backUrl）尤其常见。
                    // 给一次"整轮重试"（带退避），避免一次偶发断流就直接把
                    // "All CDN candidates failed" 抛给 ExoPlayer（它只能整体重建媒体源）。
                    // 已失败节点已通过 onCandidateFailed 降优先级，清空尝试记录后重来即可。
                    if (closed || failoverRounds >= MAX_FAILOVER_ROUNDS) throw retryError
                    failoverRounds++
                    attemptedUrls.clear()
                    Thread.sleep(FAILOVER_RETRY_BACKOFF_MS)
                    if (closed) throw retryError
                    connectNext(resumeSpec, error)
                }
                if (closed) {
                    runCatching { replacement.source.close() }
                    throw error
                }
                upstream = replacement.source
                // 对 ExoPlayer 仍是同一次 open，不重复 transferInitializing/Started；
                // 新源读取的字节继续计入本次传输。回到循环顶部用新源重试，
                // 若它紧接着也失败，会再次走本分支切到下一个候选，直到候选耗尽。
                continue
            }
            if (read != C.RESULT_END_OF_INPUT) {
                bytesRead += read
                // 遵循 BaseDataSource 契约上报字节数：切源后的读取同样计入本次传输，
                // 保证 transfer 统计与实际消费的字节一致（带宽估算/缓存 span 不偏差）。
                bytesTransferred(read)
            }
            return read
        }
    }

    /**
     * 依次尝试本次 open 尚未使用过的 CDN。
     *
     * 这里用 [attemptedUrls] 而不是单调的 candidateIndex，因为 [urls] 的顺序会在失败后被调整，
     * 且同一个 DataSource 会被 CacheDataSource 跨多次 open 复用。
     */
    private fun connectNext(dataSpec: DataSpec, startError: IOException? = null): OpenedSource {
        var lastError = startError
        val candidates = urls().filterNot { it in attemptedUrls }
        for (url in candidates) {
            // 外部已取消本次加载（seek/停止）：立即退出，不要继续尝试或标记后续候选失败
            if (closed) {
                throw IOException("CDN load canceled", lastError)
            }
            attemptedUrls.add(url)
            val candidateSpec = dataSpec.buildUpon().setUri(Uri.parse(url)).build()
            val source = upstreamFactory.createDataSource()
            connectedSpec = candidateSpec
            try {
                val length = source.open(candidateSpec)
                if (closed) {
                    runCatching { source.close() }
                    throw IOException("CDN load canceled")
                }
                currentUrl = url
                onCandidateSelected(url)
                return OpenedSource(source, length)
            } catch (error: IOException) {
                lastError = error
                try {
                    source.close()
                } catch (_: Exception) {
                    // 忽略关闭异常，继续尝试下一个节点
                }
                if (!closed) {
                    onCandidateFailed(url)
                    Log.w("ExoMediaPlayer", "CDN open 失败：${Uri.parse(url).host}", error)
                }
            }
        }
        // startError 是 read() 已读坏当前节点时的原始异常；无备用节点时也要保留真实 cause
        throw IOException("All CDN candidates failed", lastError)
    }

    override fun getUri(): Uri? = connectedSpec?.uri ?: upstream?.uri

    override fun close() {
        closed = true
        val source = upstream
        upstream = null
        connectedSpec = null
        try {
            source?.close()
        } finally {
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

/**
 * 预取上游的“可取消”包装：取消标志置位后，下一次 read 立即抛异常，
 * 让阻塞在 `CacheWriter.cache()` 里的线程尽快退出。
 * 仅靠 `CacheWriter.cancel()` 不够——它只在块之间检查取消，而预取的 DataSpec 是“读到末尾”，
 * 一整块就是整个剩余文件，恢复播放后仍会持续写盘。
 */
@OptIn(UnstableApi::class)
private class CancellableDataSource(
    private val upstream: DataSource,
    private val isCanceled: () -> Boolean
) : BaseDataSource(true) {

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val length = upstream.open(dataSpec)
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (isCanceled()) throw IOException("prefetch canceled")
        val read = upstream.read(buffer, offset, length)
        if (read != C.RESULT_END_OF_INPUT) bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = upstream.uri

    override fun close() {
        try {
            upstream.close()
        } finally {
            transferEnded()
        }
    }
}
