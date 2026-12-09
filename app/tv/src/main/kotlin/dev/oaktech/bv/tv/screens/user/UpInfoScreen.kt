package dev.oaktech.bv.tv.screens.user

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import dev.oaktech.bv.R
import dev.oaktech.bv.tv.component.videocard.SmallVideoCard
import dev.oaktech.bv.entity.proxy.ProxyArea
import dev.oaktech.bv.tv.activities.video.VideoInfoActivity
import dev.oaktech.bv.viewmodel.user.UserSpaceViewModel
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel

@Composable
fun UpSpaceScreen(
    modifier: Modifier = Modifier,
    userSpaceViewModel: UserSpaceViewModel = koinViewModel()
) {
    val context = LocalContext.current
    var currentIndex by remember { mutableIntStateOf(0) }
    val showLargeTitle by remember { derivedStateOf { currentIndex < 4 } }
    val titleFontSize by animateFloatAsState(
        targetValue = if (showLargeTitle) 48f else 24f,
        label = "title font size"
    )

    // 第一个视频卡片的聚焦点：页面进入后主动把焦点交给它，
    // 避免"进来没有任何焦点、必须先按方向键"的体验。
    val firstVideoFocusRequester = remember { FocusRequester() }
    // 只自动聚焦一次：后续上拉加载更多会让列表数量变化，不能因此把焦点抢回首项
    var firstFocusRequested by remember { mutableStateOf(false) }

    LaunchedEffect(userSpaceViewModel.tvSpaceVideos.size) {
        if (firstFocusRequested || userSpaceViewModel.tvSpaceVideos.isEmpty()) {
            return@LaunchedEffect
        }
        // 懒网格在 measure 阶段才组合首项，此时请求会失败（FocusRequester 未 attach），
        // 因此重试若干次直到成功；LaunchedEffect 天然在主线程执行，符合 focus 的线程要求。
        repeat(10) {
            if (runCatching { firstVideoFocusRequester.requestFocus() }.isSuccess) {
                firstFocusRequested = true
                return@LaunchedEffect
            }
            delay(50)
        }
    }

    LaunchedEffect(Unit) {
        val intent = (context as Activity).intent
        if (intent.hasExtra("mid")) {
            val mid = intent.getLongExtra("mid", 0)
            val name = intent.getStringExtra("name") ?: ""
            userSpaceViewModel.upMid = mid
            userSpaceViewModel.upName = name
            userSpaceViewModel.update()
        } else {
            context.finish()
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            Box(
                modifier = Modifier.padding(start = 48.dp, top = 24.dp, bottom = 8.dp, end = 48.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = userSpaceViewModel.upName,
                        fontSize = titleFontSize.sp
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(
                                R.string.load_data_count,
                                userSpaceViewModel.tvSpaceVideos.size
                            ),
                            color = Color.White.copy(alpha = 0.6f)
                        )
                        AnimatedVisibility(visible = userSpaceViewModel.noMore) {
                            Text(
                                text = stringResource(R.string.load_data_no_more),
                                color = Color.White.copy(alpha = 0.6f)
                            )
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyVerticalGrid(
            modifier = Modifier.padding(innerPadding),
            columns = GridCells.Fixed(4),
            contentPadding = PaddingValues(24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            itemsIndexed(
                items = userSpaceViewModel.tvSpaceVideos,
                key = { index, _ -> index }
            ) { index, video ->
                Box(
                    contentAlignment = Alignment.Center
                ) {
                    SmallVideoCard(
                        // 首项挂聚焦点，供页面进入时主动聚焦
                        modifier = if (index == 0) {
                            Modifier.focusRequester(firstVideoFocusRequester)
                        } else {
                            Modifier
                        },
                        data = video,
                        onClick = {
                            VideoInfoActivity.actionStart(
                                context = context,
                                aid = video.avid,
                                proxyArea = ProxyArea.checkProxyArea(video.title)
                            )
                        },
                        onFocus = {
                            currentIndex = index
                            if (index + 20 > userSpaceViewModel.tvSpaceVideos.size) {
                                userSpaceViewModel.update()
                            }
                        }
                    )
                }
            }
        }
    }
}