package dev.oaktech.bv.tv.screens.user

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import dev.oaktech.bv.R
import dev.oaktech.bv.tv.activities.video.UpInfoActivity
import dev.oaktech.bv.tv.component.LoadingTip
import dev.oaktech.bv.tv.component.search.SoftKeyboard
import dev.oaktech.bv.tv.util.PinyinSearch
import dev.oaktech.bv.ui.theme.BVTheme
import dev.oaktech.bv.util.requestFocus
import dev.oaktech.bv.viewmodel.user.FollowViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel

@Composable
fun FollowScreen(
    modifier: Modifier = Modifier,
    followViewModel: FollowViewModel = koinViewModel()
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val defaultFocusRequester = remember { FocusRequester() }
    val keyboardFirstKeyFocusRequester = remember { FocusRequester() }

    var keyboardVisible by remember { mutableStateOf(false) }

    var currentIndex by remember { mutableIntStateOf(0) }
    var keyword by remember { mutableStateOf("") }
    val showLargeTitle by remember { derivedStateOf { currentIndex < 3 } }
    val titleFontSize by animateFloatAsState(
        targetValue = if (showLargeTitle) 48f else 24f,
        label = "title font size"
    )

    // 检索文本块（昵称原文 + 拼音全拼 + 首字母 + 签名），列表就绪后在后台线程预构建，
    // 避免首次输入时在主线程加载拼音字典造成卡顿
    var searchBlobs by remember { mutableStateOf<Map<Long, String>>(emptyMap()) }
    LaunchedEffect(followViewModel.followedUsers.toList()) {
        val users = followViewModel.followedUsers.toList()
        if (users.isEmpty()) {
            searchBlobs = emptyMap()
        } else {
            searchBlobs = withContext(Dispatchers.Default) {
                users.associate { user ->
                    user.mid to (PinyinSearch.buildSearchBlob(user.name) + user.sign.lowercase())
                }
            }
        }
    }

    val filteredUsers by remember {
        derivedStateOf {
            val kw = PinyinSearch.normalize(keyword)
            if (kw.isEmpty()) {
                followViewModel.followedUsers.toList()
            } else {
                followViewModel.followedUsers.filter { user ->
                    val blob = searchBlobs[user.mid]
                    if (blob != null) {
                        blob.contains(kw)
                    } else {
                        // 拼音索引尚未就绪时退回原文匹配
                        user.name.contains(kw, ignoreCase = true) ||
                                user.sign.contains(kw, ignoreCase = true)
                    }
                }
            }
        }
    }

    fun closeKeyboard() {
        keyboardVisible = false
    }

    // 数据就绪后把焦点交给第一个 UP 主。
    //
    // 原先用 `defaultFocusRequester.requestFocus(scope)`（内部跑在 Dispatchers.Default，
    // 且只重试一次）：触发时 LazyVerticalGrid 的首项往往还没被组合出来
    // （懒列表在 measure 阶段才组合子项），请求直接失败 → 焦点留在顶栏搜索框
    // （还会连带弹出软键盘），需要再按一次方向键才能进列表。
    // 这里改为在主线程（LaunchedEffect 默认）重试请求，成功即停。
    LaunchedEffect(followViewModel.updating, filteredUsers.size) {
        if (followViewModel.updating || filteredUsers.isEmpty()) return@LaunchedEffect
        // 有搜索关键词时不动焦点，否则输入过程中会被反复抢回列表首项
        if (keyword.isNotEmpty()) return@LaunchedEffect
        // 若搜索框已经抢到焦点并弹出了软键盘，先收起，避免挡住列表
        closeKeyboard()
        repeat(10) {
            if (runCatching { defaultFocusRequester.requestFocus() }.isSuccess) {
                return@LaunchedEffect
            }
            delay(50)
        }
    }

    // 键盘弹出期间拦截返回键：关闭键盘并把焦点交回 UP 主列表
    BackHandler(enabled = keyboardVisible) {
        closeKeyboard()
        defaultFocusRequester.requestFocus(scope)
    }

    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                Box(
                    modifier = Modifier.padding(
                        start = 48.dp,
                        top = 24.dp,
                        bottom = 8.dp,
                        end = 48.dp
                    )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.user_homepage_follow),
                            fontSize = titleFontSize.sp
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            // 与首页搜索一致：输入框只显示文本，输入全部走自定义软键盘，
                            // 不请求系统 IME。只有输入框获得焦点时才弹出软键盘；
                            // 弹出后禁用输入框焦点，方向键被锁在软键盘内，返回键负责关闭。
                            OutlinedTextField(
                                modifier = Modifier
                                    .width(360.dp)
                                    // 数据未就绪时让搜索框不可聚焦：否则窗口拿到焦点后会先落到它身上，
                                    // 直接弹出软键盘并挡住列表，此时列表卡片还是 enabled=false，
                                    // 首项聚焦请求会静默失败。加载完成后才允许聚焦搜索框。
                                    .focusProperties {
                                        canFocus = !keyboardVisible && !followViewModel.updating
                                    }
                                    .onFocusChanged {
                                        if (it.isFocused && !keyboardVisible) {
                                            keyboardVisible = true
                                        }
                                    },
                                value = keyword,
                                onValueChange = { keyword = it },
                                readOnly = true,
                                singleLine = true,
                                placeholder = {
                                    Text(
                                        text = stringResource(R.string.follow_search_hint),
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                },
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = MaterialTheme.colorScheme.inverseSurface,
                                    cursorColor = MaterialTheme.colorScheme.inverseSurface
                                )
                            )
                            Text(
                                text = stringResource(
                                    R.string.load_data_count,
                                    filteredUsers.size
                                ),
                                color = Color.White.copy(alpha = 0.6f)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            LazyVerticalGrid(
                modifier = Modifier.padding(innerPadding),
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                if (!followViewModel.updating) {
                    if (filteredUsers.isEmpty()) {
                        item(
                            span = { GridItemSpan(3) }
                        ) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(text = stringResource(R.string.follow_search_empty))
                            }
                        }
                    } else {
                        itemsIndexed(items = filteredUsers) { index, up ->
                            val upCardModifier =
                                if (index == 0) Modifier.focusRequester(defaultFocusRequester) else Modifier
                            UpCard(
                                modifier = upCardModifier,
                                face = up.avatar,
                                sign = up.sign,
                                username = up.name,
                                // 用 Surface 的 enabled 而非 focusProperties：后者会被 tv.material3
                                // Surface 内部的 clickable 覆盖，导致方向键仍能跳到列表。
                                enabled = !keyboardVisible,
                                onFocusChange = {
                                    if (it) currentIndex = index
                                },
                                onClick = {
                                    UpInfoActivity.actionStart(
                                        context = context,
                                        mid = up.mid,
                                        name = up.name
                                    )
                                }
                            )
                        }
                    }
                } else {
                    item(
                        span = { GridItemSpan(3) }
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            LoadingTip()
                        }
                    }
                }
            }
        }

        if (keyboardVisible) {
            // 不透明浮层：避免键盘与下方 UP 主列表视觉混在一起
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 96.dp, end = 48.dp)
                    .shadow(elevation = 12.dp, shape = MaterialTheme.shapes.large)
                    .background(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.large
                    )
                    .border(
                        width = 1.dp,
                        color = Color.White.copy(alpha = 0.15f),
                        shape = MaterialTheme.shapes.large
                    )
                    .padding(12.dp)
            ) {
                // 键盘出现后聚焦首键：suspend 版会等按键挂载完成再请求，
                // 键盘显示期间列表与搜索框均已禁用焦点，D-pad 只能在键盘内移动。
                LaunchedEffect(Unit) {
                    keyboardFirstKeyFocusRequester.requestFocus()
                }
                SoftKeyboard(
                    firstButtonFocusRequester = keyboardFirstKeyFocusRequester,
                    showSearchWithProxy = false,
                    enableSearchWithProxy = false,
                    onClick = { keyword += it },
                    onClear = { keyword = "" },
                    onDelete = {
                        if (keyword.isNotEmpty()) keyword = keyword.dropLast(1)
                    },
                    onSearch = {
                        closeKeyboard()
                        defaultFocusRequester.requestFocus(scope)
                    },
                    onEnableSearchWithProxyChange = {}
                )
            }
        }
    }
}

@Composable
fun UpCard(
    modifier: Modifier = Modifier,
    face: String,
    sign: String,
    username: String,
    onFocusChange: (hasFocus: Boolean) -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    enabled: Boolean = true
) {
    Surface(
        modifier = modifier
            .onFocusChanged { onFocusChange(it.hasFocus) }
            .size(280.dp, 80.dp),
        enabled = enabled,
        colors = ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surface,
            focusedContainerColor = MaterialTheme.colorScheme.surface,
            pressedContainerColor = MaterialTheme.colorScheme.surface
        ),
        shape = ClickableSurfaceDefaults.shape(shape = MaterialTheme.shapes.large),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                border = BorderStroke(width = 3.dp, color = Color.White),
                shape = MaterialTheme.shapes.large
            )
        ),
        onClick = onClick,
        onLongClick = onLongClick
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            androidx.compose.material3.Surface(
                modifier = Modifier
                    .padding(start = 12.dp, end = 8.dp)
                    .size(48.dp)
                    .clip(CircleShape),
                color = Color.White
            ) {
                AsyncImage(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape),
                    model = face,
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds
                )
            }
            Column {
                Text(
                    text = username,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = sign,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Preview
@Composable
fun UpCardPreview() {
    BVTheme {
        UpCard(
            face = "",
            sign = "一只业余做翻译的Klei迷，动态区UP（自称），缺氧官中反馈可私信",
            username = "username",
            onFocusChange = {},
            onClick = {}
        )
    }
}
