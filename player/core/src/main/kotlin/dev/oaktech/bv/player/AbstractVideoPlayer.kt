package dev.oaktech.bv.player

import dev.oaktech.bv.player.entity.VideoPlayerCacheState

abstract class AbstractVideoPlayer {
    /** 播放器事件回调 */
    protected var mPlayerEventListener: VideoPlayerListener? = null

    /**
     * 初始化播放器实例
     * 视频播放器第一步：创建视频播放器
     */
    abstract fun initPlayer()

    /** 设置请求头 */
    abstract fun setHeader(headers: Map<String, String>)

    /** 设置播放地址 */
    abstract fun playUrl(videoUrl: String? = null, audioUrl: String? = null)

    /**
     * 设置主/备播放地址。
     *
     * 默认实现兼容只支持单地址的播放器；支持 CDN failover 的实现应覆盖此方法，
     * 在当前地址连接失败或读取中断时切换到备用地址。
     */
    open fun playUrls(videoUrls: List<String>, audioUrls: List<String>) {
        playUrl(videoUrls.firstOrNull(), audioUrls.firstOrNull())
    }

    /** 准备开始播放 */
    abstract fun prepare()

    /** 播放 */
    abstract fun start()

    /** 暂停 */
    abstract fun pause()

    /** 停止 */
    abstract fun stop()

    /** 重置播放器 */
    abstract fun reset()

    /** 是否正在播放 */
    abstract val isPlaying: Boolean

    /** 跳转播放位置 */
    abstract fun seekTo(time: Long)

    /** 释放播放器 */
    abstract fun release()

    /** 当前播放位置 */
    abstract val currentPosition: Long

    /** 视频总时长 */
    abstract val duration: Long

    /** 缓冲百分比 */
    abstract val bufferedPercentage: Int

    /** 设置其他播放配置 */
    abstract fun setOptions()

    /** 播放速度 */
    abstract var speed: Float

    /** 当前缓冲的网速 */
    abstract val tcpSpeed: Long

    /** 当前缓存（暂停预取）的下载速度，字节/秒 */
    abstract val cacheSpeed: Long

    /** 暂停预取（写入磁盘缓存）的状态：无任务 / 正在缓存 / 空间满 / 已完成 */
    abstract val cacheState: VideoPlayerCacheState

    /** 调试信息 */
    abstract val debugInfo: String

    /** 视频宽度 */
    abstract val videoWidth: Int

    /** 视频高度 */
    abstract val videoHeight: Int

    /**
     * 绑定VideoView，监听播放异常，完成，开始准备，视频size变化，视频信息等操作
     */
    fun setPlayerEventListener(playerEventListener: VideoPlayerListener?) {
        mPlayerEventListener = playerEventListener
    }
}