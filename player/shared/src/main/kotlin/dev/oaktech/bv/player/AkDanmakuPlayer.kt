package dev.oaktech.bv.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.kuaishou.akdanmaku.ui.DanmakuPlayer
import com.kuaishou.akdanmaku.ui.DanmakuView

@Composable
fun AkDanmakuPlayer(
    modifier: Modifier = Modifier,
    danmakuPlayer: DanmakuPlayer?
) {
    val context = LocalContext.current
    var danmakuView: DanmakuView? by remember { mutableStateOf(null) }

    // 不在这里释放 DanmakuPlayer：实例由 ViewModel 持有（切视频时由
    // VideoPlayerV3ViewModel.releaseDanmakuPlayer() 换新，退出页面时由 Activity 释放）。
    // 此前 onDispose 直接 release()，旋转/配置变更后新组合会绑定到已释放的实例。
    LaunchedEffect(danmakuPlayer) {
        if (danmakuView != null) {
            danmakuPlayer?.bindView(danmakuView!!)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = {
                danmakuView = DanmakuView(context)
                danmakuView!!
            }
        )
    }
}
