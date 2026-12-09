# BV 项目长期记忆

## 项目身份
- 仓库：本地 B 站第三方客户端，fork 自 upstream `aaa1115910/bv`；用户自有仓库 `github.com/whb/bv`。品牌替换后所有 GitHub 仓库引用指向 `whb` owner（`whb/bv`、`whb/bv-libs`、`whb/bv-blacklist`）。
- **基础包名（applicationId / namespace 根）已改为 `dev.oaktech.bv`**（原为 `dev.aaa1115910.bv`），集中在 `buildSrc/src/main/kotlin/AppConfiguration.kt` 的 `appId` 定义；各模块 namespace 均引用它。
- 子模块包名：`dev.oaktech.bv`（app:mobile/tv/shared）、`dev.oaktech.biliapi`（bili-api）、`dev.oaktech.bilisubtitle`（bili-subtitle）、`dev.oaktech.symbols`（symbols）、`dev.oaktech.bv.player.*`（player/*）、`dev.oaktech.bv.utils`（utils）。
- 源码目录已同步：`src/.../dev/oaktech/...`。
- 品牌替换（2026-10-15 完成）：GitHub owner `aaa1115910` → `whb` 已全量替换——`AboutContent.kt`/`AboutSetting.kt` 项目主页、`GithubApi.kt` 的 `OWNER`（更新检查）、`VlcLibsApi.kt` 的 `whb/bv-libs`（VLC 库）、`AppConfiguration.kt` 的 `whb/bv-blacklist`（黑名单）、4 个 `.github/workflows/*.yml` 的 `github.repository == 'whb/bv'`、README/libs/README 链接。**有意保留**：`badge.versions.bv.aaa1115910.dev`（原作者徽章服务，无此域改了失效）、`© aaa1115910`（MIT 版权署名，法律要求保留）。
- ⚠️ 运行依赖：`whb/bv-libs`（VLC 原生库 release 检查）与 `whb/bv-blacklist`（黑名单数据）需用户自行建仓，否则 VLC 自动下载与黑名单功能在运行时失败。

## 构建与发布
- 编译：`JAVA_HOME` 由环境预置为 `C:\devel\jdk-21.0.12.101-hotspot`（JDK21 Temurin），**不要手动覆盖**。旧记录 `/d/devel/jdk-21.0.12.1+1` 已失效，手动设置会让 Gradle 报 invalid directory；`~/.workbuddy/binaries/build-tools/...` 同样不存在。
- **打包架构逻辑（`app/build.gradle.kts`，2026-10-19 重写）**：
  - flavor `default` 含 VLC，`lite` 剔除 VLC（release + debug 都剔）；二者仅 VLC 这 3 个 `.so`（libvlc/libc++_shared/libvlcjni）不同。
  - 架构集合：非 release（debug 等）默认**全部 4 种**（x86_64/x86/arm64-v8a/armeabi-v7a）；`release` 默认仅 **arm64-v8a**；`release` 加 `-PdualAbi=true` 时为 **arm64-v8a + armeabi-v7a**。
  - 实现：`VLC` 剔除走 `androidComponents.onVariants` + `variant.packaging.jniLibs.excludes` 按 `variant.flavorName == "lite"`；架构走 `buildTypes.release.ndk.abiFilters`。**已移除**原先按 `gradle.startParameter.taskNames` 嗅探与 `splits` 块。
  - ⚠️ AGP 8.11 坑：variant API **没有** `variant.ndk.abiFilters`（仅 `externalNativeBuild.abiFilters`，是给 CMake 用的）；按变体限制 jniLibs 打包架构必须在 DSL 的 `buildTypes.xxx.ndk.abiFilters` 里设。
- symbols 模块 KSP（material-symbols-compose）从 `raw.githubusercontent.com` 拉图标 XML；本沙箱代理 3935 仅放行 github.com、拦截 raw 域，故 `:symbols:kspKotlin` 在此环境无法联网，不能本地重跑验证。已在 `symbols/build.gradle.kts` 配 `materialSymbols.network.cache.cacheDirectory` 持久缓存。
- 合规：Demo 仅本地验证，勿上架/分发；接持牌方须替换 `bili-api/.../BiliAppConf.kt` 的 `android_hd`。

## 已实现功能（截至 2026-10-15）
- 双架构 APK；弹幕全局开关（设置→播放设置→弹幕，默认关，移动端 BvPlayer 总开关已补）；"我的关注"up 主视频列表 WBI 签名根因修复 + "没有视频"空态；主菜单"分区"功能（ZoneGrid→ZoneDetail）。
- **暂停时磁盘缓冲预取（2026-11-01）**：仅暂停时用 `CacheWriter` 把后续段落盘，播放期 `CacheDataSource` 只读绝不写盘（规避 eMMC 写饱和卡顿）；LRU 500MB 上限、限速 4MB/s、BACKGROUND 线程。状态机 `VideoPlayerCacheState{None,Caching,Full,Done}`（Done/Full 粘性→提示常驻），UI 分别显示"正在缓存+速度 / 缓存空间满 / 缓存完成"。预取起点必须用**字节**前沿（`onLoadCompleted` 的 `dataSpec.position+bytesLoaded`），不能用毫秒 `bufferedPosition`。缓存策略：**只保留当前播放视频**——`playUrls()` 调 `VideoCacheProvider.clearExcept(keepKeys)` 按 key `removeResource` 删除非当前视频片段（不可删目录，会破坏 SimpleCache 索引），`keepKeys` 为当前 video+audio 全部候选的稳定 key，清理任务 post 到单线程预取执行器以保证"先清空后预取"；错误自愈不走 `playUrls`，故不会误清。

## 已知坑与修复
- **Compose 1.8 + R8 + Android 9 闪退（已修复 2026-10-19）**：release 包在 Android 9 设备（雷鸟）draw 阶段崩 `IllegalStateException: LayoutNode should be attached to an owner`。根因：Compose 1.8 将 `ViewLayerContainer` 移至 `androidx.compose.ui.graphics.layer.view`，但 consumer proguard 规则仍 keep 旧包名，R8 删除 framework hidden API `dispatchGetDisplayList()` 的 override。修复：`app/proguard-rules.pro` 已加 keep 规则。若再遇类似"debug 稳 release 崩"的 Compose 内部 ISE，先反混淆（retrace + mapping）再对照 issuetracker。
- **播放链路 3 个高优先级修复（2026-12-09，`ExoMediaPlayer.kt`）**：① 错误自愈改调自身 `prepare()`，重调度 AV1 首帧检测并重置 `av1FirstFrameRendered`/`firstFrameRendered`；② `CdnFailoverDataSource.read()` 改 while 循环切源，备用源再失败继续尝试下一候选；③ `read()` 成功读取后调 `bytesTransferred(read)`，切源后的字节计入本次传输统计。5 个中优先级问题同日一并修复（稳定缓存 key `StableCacheKeyFactory`、自愈计数 5s 防抖、预取 CDN failover、`reset()` 委托 `stop()`、orderedUrls 去重）。`:player:core` 与 `:app:shared` 编译均通过。
- **播放器释放所有权约定（2026-12-09 确立）**：`BvVideoPlayer`(core)、TV `BvPlayer`、`AkDanmakuPlayer` 三处 Composable **不再** `onDispose { release() }`；唯一释放点是两端 `VideoPlayerActivity.onDestroy()`，且 `if (isChangingConfigurations) return` 保护（旋转/配置变更时 ViewModel 与实例必须存活复用）。**禁止把 `playerViewModel.videoPlayer` 置 null**：它是 `mutableStateOf`，界面用 `!!` 读取，置空会重组 NPE。`BvVideoPlayer` 的 `AndroidView` 必须带 `update` 对齐 `mPlayer` 并在 dispose 时 `player = null`。
- **其他 2026-12-09 修复**：`setPrioritizeTimeOverSizeThresholds(false)`（原 true 会让 60s 缓冲突破堆字节上限 → OOM）；`VideoCacheProvider.clearExcept(keepKeys)` 白名单清理（避免异步清空与新视频写入竞态误删）；`AbstractVideoPlayer.setHostInBackground()` + Activity `onPause/onResume`（避免切后台时 pause 触发 4MB/s 磁盘预取）；`CdnFailoverDataSource.open()` 先 `transferInitializing` 再建连；`read()` 候选耗尽后允许一次整轮重试（300ms 退避）；`(error.cause as? Exception) ?: error` 防 CCE。
- ⚠️ Gradle 偶发 `bundleLibCompileToJarDebug: classes.jar 另一个程序正在使用此文件` = 残留守护进程占用，`./gradlew --stop` 后重试即可，不是代码问题。
