package dev.oaktech.bv.mobile.activities

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.lifecycle.lifecycleScope
import com.kuaishou.akdanmaku.render.SimpleRenderer
import com.kuaishou.akdanmaku.ui.DanmakuPlayer
import dev.oaktech.biliapi.entity.ApiType
import dev.oaktech.biliapi.http.BiliHttpApi
import dev.oaktech.bv.R
import dev.oaktech.bv.entity.PlayerType
import dev.oaktech.bv.mobile.screen.VideoPlayerScreen
import dev.oaktech.bv.mobile.theme.BVMobileTheme
import dev.oaktech.bv.player.VideoPlayerOptions
import dev.oaktech.bv.player.impl.exo.ExoPlayerFactory
import dev.oaktech.bv.util.Av1Support
import dev.oaktech.bv.util.Prefs
import dev.oaktech.bv.util.fInfo
import dev.oaktech.bv.util.toast
import dev.oaktech.bv.viewmodel.CommentViewModel
import dev.oaktech.bv.viewmodel.VideoPlayerV3ViewModel
import dev.oaktech.bv.viewmodel.video.VideoDetailViewModel
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.viewmodel.ext.android.viewModel

class VideoPlayerActivity : ComponentActivity() {
    companion object {
        fun actionStart(
            context: Context,
            aid: Long,
            //cid: Long,
            fromSeason: Boolean = false,
            epid: Int? = null,
            seasonId: Int? = null,
        ) {
            context.startActivity(
                Intent(context, VideoPlayerActivity::class.java).apply {
                    putExtra("aid", aid)
                    //putExtra("cid", cid)
                    putExtra("fromSeason", fromSeason)
                    epid?.let { putExtra("epid", it) }
                    seasonId?.let { putExtra("seasonId", it) }
                }
            )
        }
    }

    private val playerViewModel: VideoPlayerV3ViewModel by viewModel()
    private val commentViewModel: CommentViewModel by viewModel()
    private val videoDetailViewModel: VideoDetailViewModel by viewModel()
    private val logger = KotlinLogging.logger {}

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initVideoPlayer()
        initDanmakuPlayer()
        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            BVMobileTheme {
                VideoPlayerScreen(
                    windowSizeClass = windowSizeClass
                )
            }
        }
    }

    private fun initVideoPlayer() {
        // 旋转/配置变更后 ViewModel 与播放器实例会被保留并复用：
        // 此时既不能重建（会丢播放进度），也不能重复 parseIntent（会二次 loadPlayUrl）。
        if (playerViewModel.videoPlayer != null) return
        logger.fInfo { "initVideoPlayer" }
        val options = VideoPlayerOptions(
            userAgent = when (Prefs.apiType) {
                ApiType.Web -> getString(R.string.video_player_user_agent_http)
                ApiType.App -> getString(R.string.video_player_user_agent_client)
            },
            referer = when (Prefs.apiType) {
                ApiType.Web -> getString(R.string.video_player_referer)
                ApiType.App -> null
            },
            enableAv1MimeRewrite = Av1Support.needsAv1MimeRewrite(),
            onAv1DecodeFailed = {
                playerViewModel.fallbackAv1ToOtherCodec()
            }
        )
        val videoPlayer = when (Prefs.playerType) {
            PlayerType.Media3 -> ExoPlayerFactory().create(this, options)
        }
        playerViewModel.videoPlayer = videoPlayer
        //TODO 还没处理旋转后的一些判断，就先放这了
        parseIntent()
    }

    private fun initDanmakuPlayer() {
        if (playerViewModel.danmakuPlayer != null) return
        logger.fInfo { "initDanmakuPlayer" }
        playerViewModel.danmakuPlayer = DanmakuPlayer(SimpleRenderer())
    }

    private fun parseIntent() {
        var aid = intent.getLongExtra("aid", 0)
        var cid = intent.getLongExtra("cid", 0)
        val fromSeason = intent.getBooleanExtra("fromSeason", false)
        val epid = intent.getIntExtra("epid", 0)
        val seasonId = intent.getIntExtra("seasonId", 0)

        lifecycleScope.launch(Dispatchers.IO) {
            if (aid == 0L && cid == 0L) {
                runCatching {
                    val acid = BiliHttpApi.getAidCidByEpid(epid)!!
                    aid = acid.first
                    cid = acid.second
                }.onFailure {
                    logger.fInfo { "get avid & cid by epid failed: ${it.stackTraceToString()}" }
                    withContext(Dispatchers.Main) {
                        it.message?.toast(this@VideoPlayerActivity)
                    }
                }
            }

            commentViewModel.commentType = 1
            commentViewModel.commentId = aid

            runCatching {
                videoDetailViewModel.loadDetail(aid, fromSeason)
            }.onFailure {
                withContext(Dispatchers.Main) {
                    it.message?.toast(this@VideoPlayerActivity)
                }
            }
            runCatching {
                playerViewModel.fromSeason = fromSeason
                playerViewModel.loadPlayUrl(
                    avid = videoDetailViewModel.videoDetail?.aid ?: 0,
                    cid = videoDetailViewModel.videoDetail?.cid ?: 0,
                    epid = epid.takeIf { it != 0 },
                    seasonId = seasonId.takeIf { it != 0 }
                )
            }.onFailure {
                withContext(Dispatchers.Main) {
                    it.message?.toast(this@VideoPlayerActivity)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 旋转等配置变更时 ViewModel 存活、播放器要继续用：绝不能释放。
        // 只有真正退出页面才释放，并把引用置空——否则新 Activity 会复用"已释放实例"，
        // prepare() 落在 null 上静默失效，表现为黑屏/无声。
        if (isChangingConfigurations) return
        // 注意：这里只释放、不把 State 置空。videoPlayer 是 mutableStateOf，
        // 界面用 !! 读取；置空会触发重组并可能 NPE。Activity 真正退出时
        // ViewModel 随之销毁，不存在"复用已释放实例"的窗口。释放本身是幂等的。
        playerViewModel.videoPlayer?.release()
        playerViewModel.danmakuPlayer?.release()
    }

    override fun onResume() {
        super.onResume()
        // 回到前台：恢复"暂停即预取"的语义（真正处于暂停时由播放器自行启动）
        playerViewModel.videoPlayer?.setHostInBackground(false)
    }

    override fun onPause() {
        super.onPause()
        // Activity.onPause 只会由生命周期触发（切后台/锁屏/跳转），不是播放器 UI 的暂停按钮。
        // 必须先标记后台再 pause()，否则 pause() 内部会立刻启动磁盘预取。
        playerViewModel.videoPlayer?.setHostInBackground(true)
        playerViewModel.videoPlayer?.pause()
        playerViewModel.danmakuPlayer?.pause()
    }
}
