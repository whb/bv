package dev.oaktech.bv.player

import androidx.annotation.OptIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.oaktech.bv.player.impl.exo.ExoMediaPlayer

@OptIn(UnstableApi::class)
@Composable
fun BvVideoPlayer(
    modifier: Modifier = Modifier,
    videoPlayer: AbstractVideoPlayer,
    playerListener: VideoPlayerListener,
) {
    // 只负责绑定事件监听，**不负责释放**：播放器实例由 ViewModel 持有、由宿主 Activity
    // 在真正退出页面时统一释放（见各端 VideoPlayerActivity.onDestroy）。
    // 此前这里 onDispose 直接 release()，会在「旋转/配置变更」时把仍然存活的实例释放掉，
    // 新 Activity 复用该实例 → ExoPlayer 已释放，prepare() 静默失效 → 黑屏/无声。
    DisposableEffect(videoPlayer) {
        videoPlayer.setPlayerEventListener(playerListener)
        onDispose { }
    }

    when (videoPlayer) {
        is ExoMediaPlayer -> {
            var videoPlayerView: PlayerView? by remember { mutableStateOf(null) }
            AndroidView(
                modifier = modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = videoPlayer.mPlayer
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                        useController = false
                    }.also { videoPlayerView = it }
                },
                update = { view ->
                    // 播放器实例可能被重建/替换：始终与当前 mPlayer 对齐，
                    // 否则 PlayerView 会一直指向旧的（甚至已释放的）ExoPlayer 而黑屏。
                    if (view.player !== videoPlayer.mPlayer) {
                        view.player = videoPlayer.mPlayer
                    }
                }
            )
            DisposableEffect(Unit) {
                onDispose {
                    // 解绑，避免 PlayerView 继续持有 ExoPlayer（Surface/监听），
                    // 使实例能按时释放且不产生 native 层悬挂引用。
                    videoPlayerView?.player = null
                    videoPlayerView = null
                }
            }
        }
    }
}
