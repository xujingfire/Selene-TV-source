package com.aitv.app.screen.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.aitv.app.model.PlayHistory
import com.aitv.app.model.PlayRecord
import com.aitv.app.screen.detail.sourceKey
import com.aitv.app.service.AdCorrection
import com.aitv.app.service.AdSkipService
import com.aitv.app.service.AdTimeline
import com.aitv.app.service.AppDataService
import com.aitv.app.service.ManualAdMarker
import com.aitv.app.ui.DialogButton

private const val SEEK_STEP_MS = 10_000L
private const val AUTO_HIDE_MS = 5_000L
private const val NEXT_EPISODE_PREFETCH_DELAY_MS = 8_000L
// 二次返回退出的确认窗口：首按弹 toast，窗口内再按才退出
private const val BACK_EXIT_WINDOW_MS = 2_000L

private class PlaybackNotice(val text: String, val warning: Boolean, val waitForStart: Boolean = true)

/**
 * 全屏播放页（UI 外壳），布局参照 Apple TV 播放器：
 * 全幅画面 + 底部极简控制（大标题、纯白细进度条、左侧已播时间、右侧「结束时刻 · 剩余」）。
 *
 * 选集 / 换源 / 详情统一收进「进度条按下键唤出」的上拉标签面板（默认详情，详情含「下一集」快捷入口）。
 * 面板上滑时把进度条整体上顶；焦点向上回到进度条时面板自动收起。
 *
 * 舞台为可插拔的播放器后端（[VideoPlayer]），position/duration/播放态由 [PlayerController] 驱动；
 * 控制层 / 面板 / 焦点模型保持不变。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun PlayerScreen(launch: PlayerLaunch, onExit: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    // 播放页现处于独立 Dialog 窗口（DetailScreen 用 Dialog 隔离焦点域，见 a54b86b），其按键不经
    // MainActivity.dispatchKeyEvent，故 5021ed4 的 Activity 级 BACK 自管对这里失效。BackHandler 绑定的是
    // Dialog 自身的 onBackPressedDispatcher，下方 root 直接拦截 BACK 手动驱动它（见 onPreviewKeyEvent 注释）。
    val backDispatcher = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val controller: VideoPlayer = remember { PlayerFactory.create(context) }
    val reporter = remember { PlayProgressReporter() }

    // 播放页处于独立 Dialog 窗口（见 DetailScreen 用 Dialog 隔离焦点域）。Compose Dialog 在
    // usePlatformDefaultWidth=false 下只把窗口宽度设为 MATCH_PARENT，高度仍按内容测量——真机上该高度会
    // 短于屏幕（窗口顶对齐），底部留出一条空隙，透出下层详情页内容（模拟器恰好把窗口测满，故难复现）。
    // 这里把 Dialog 窗口高度强制为 MATCH_PARENT，让其铺满整屏、消除底部空隙，从根上杜绝漏出。
    val dialogView = LocalView.current
    DisposableEffect(dialogView) {
        (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.setLayout(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
        )
        onDispose {}
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var currentEpisode by remember { mutableIntStateOf(launch.episodeIndex) }
    var currentSourceKey by remember { mutableStateOf(launch.selectedSourceKey) }
    var panelOpen by remember { mutableStateOf(false) }
    var panelTab by remember { mutableStateOf(PanelTab.Detail) }
    // 选集/换源 内容区按「上」回标签栏的中转标志。选集网格 = LazyHorizontalGrid、换源 = LazyRow，
    // Lazy 容器会困住其子项的焦点：子项内 requestFocus / moveFocus / focusProperties(up,exit) 一律失败
    // （向外的 requestFocus 恒返回 false），唯独 clearFocus 能解困、但会让焦点回落到进度条而收起面板。
    // 故：清焦解困 → 期间抑制进度条的「收起面板」→ 再从网格外把焦点确定交回标签栏（与面板首次打开同理）。
    var routeContentUpToTab by remember { mutableStateOf(false) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var flashTick by remember { mutableIntStateOf(0) }
    var flashVisible by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(launch.sources) }
    var speedTesting by remember { mutableStateOf(false) }
    var speedResults by remember { mutableStateOf<Map<String, com.aitv.app.model.SourceSpeed>>(emptyMap()) }
    var speedTestJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // 播放倍速 + 唤出弹窗状态。speed 变化 → 推到 controller（ExoPlayer/MPV 各自原生 API）。
    var playbackSpeed by remember { androidx.compose.runtime.mutableFloatStateOf(1f) }
    var speedPopupOpen by remember { mutableStateOf(false) }
    LaunchedEffect(playbackSpeed) { controller.speed = playbackSpeed }

    var resizeMode by remember { mutableStateOf(VideoResizeMode.FIT) }
    var aspectPopupOpen by remember { mutableStateOf(false) }
    LaunchedEffect(resizeMode) { controller.resizeMode = resizeMode }

    val lifecycleOwner = LocalLifecycleOwner.current
    var hostResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var wasPlayingBeforePause by remember { mutableStateOf(false) }
    val autoSkipAdEnabled = remember { AppDataService.isAutoSkipAdEnabledSync() }
    val smartBufferEnabled = remember { autoSkipAdEnabled && AppDataService.isSmartAdBufferEnabledSync() }
    val originalOnly = remember { mutableMapOf<EpisodeKey, AdTimeline>() }
    val sessionPositions = remember { mutableMapOf<Int, PlayProgress.Position>() }
    var exiting by remember { mutableStateOf(false) }
    var activePlayback by remember { mutableStateOf<EpisodePlayback?>(null) }
    // 缓冲时 ExoPlayer 的 isPlaying 为 false，另记用户主动暂停，避免把暂停当作缓冲。
    var playRequested by remember { mutableStateOf(true) }
    var pendingStartMs by remember { mutableLongStateOf(launch.startPositionMs) }
    var preparingPlaylist by remember { mutableStateOf(false) }
    var loadEpisodeJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var playbackNotice by remember { mutableStateOf<PlaybackNotice?>(null) }

    // 切集准备期间后端还指向旧集，不能用旧位置渲染新集或记进度。
    val playback = activePlayback
    var restoreMenuOpen by remember(playback, panelOpen) { mutableStateOf(false) }
    val marker = playback?.prepared?.smart?.manual?.takeIf { it.enabled }
    var markSelection by remember(playback) { mutableStateOf<ManualAdMarker.Selection?>(null) }
    var resumeAfterMark by remember(playback) { mutableStateOf(false) }
    val isPlaying = playback != null && controller.isPlaying
    val positionMs = if (playback == null) pendingStartMs else controller.positionMs
    val durationMs = if (playback != null && controller.durationMs > 0) controller.durationMs
        else playback?.prepared?.timeline?.toFilteredMs(launch.durationMs) ?: launch.durationMs
    val currentSource = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
    val episodes = currentSource?.episodes ?: emptyList()
    val episodesTitles = currentSource?.episodesTitles
    val epCount = episodes.size.coerceAtLeast(1)
    val hasNext = currentEpisode < epCount - 1

    var segments by remember { mutableStateOf<List<com.aitv.app.model.SkipSegment>>(emptyList()) }
    val activeSegment = remember(segments, positionMs, durationMs) {
        com.aitv.app.service.IntroSkipService.pickActiveSegment(segments, positionMs, durationMs)
    }

    // 弹幕（Phase 2：多源聚合，形态 C）。开关由设置项 danmakuEnabled 控制。
    // 进页/切集只并发跑 search 得命中源（danmakuMatches），弹幕正文按选中源（selectedDanmakuKey）按需拉取，
    // 已拉取的按 key 存内存（danmakuCommentsByKey，每集重建），切源零延迟。
    // 弹幕默认模式（off/manual/auto，设置页配）：决定是否 probe/选源/显示弹幕键。播放期间不变。
    val danmakuMode = remember { com.aitv.app.service.AppDataService.getDanmakuModeSync() }
    val danmakuActive = danmakuMode != "off"           // 模式非 off：跑 probe、显示弹幕键
    // 弹幕显示区域（off/third/half/full，播放页弹窗里可改）；off=暂时关闭。区域决定弹幕层占屏高度。
    var danmakuArea by remember { mutableStateOf(com.aitv.app.service.AppDataService.getDanmakuAreaSync()) }
    // 上次非 off 区域：弹幕「开关」一键开启时恢复到此（记忆用户偏好）。
    var danmakuLastArea by remember { mutableStateOf(com.aitv.app.service.AppDataService.getDanmakuLastAreaSync()) }
    val danmakuEnabled = danmakuActive && danmakuArea != "off"   // 真正上屏：模式开 且 区域非 off
    var danmakuMatches by remember {
        mutableStateOf<List<com.aitv.app.service.DanmakuService.SourceMatch>>(emptyList())
    }
    var selectedDanmakuKey by remember { mutableStateOf<String?>(null) }
    // 每集重建：key → 该源已拉取的弹幕列表
    val danmakuCommentsByKey = remember(currentEpisode) {
        androidx.compose.runtime.mutableStateMapOf<String, List<com.aitv.app.model.DanmakuComment>>()
    }
    // 每集重建：源 key → 该源当前生效剧集 mediaId（默认最匹配；用户可在二级菜单改用其它候选）
    val danmakuActiveMediaByKey = remember(currentEpisode) {
        androidx.compose.runtime.mutableStateMapOf<String, String>()
    }
    // 每集重建：分片滑动加载状态——源 key → 已加载块下标集合 / 去重键集合（跟随播放进度连续加载相邻块）
    val danmakuLoadedChunks = remember(currentEpisode) { mutableMapOf<String, MutableSet<Int>>() }
    val danmakuSeen = remember(currentEpisode) { mutableMapOf<String, HashSet<Long>>() }
    // 每集重建：一键统计填充——"源key|mediaId" → 该段抓到的条数（仅统计，不影响渲染源）
    val danmakuCandidateCounts = remember(currentEpisode) {
        androidx.compose.runtime.mutableStateMapOf<String, Int>()
    }
    val danmakuComments = danmakuCommentsByKey[selectedDanmakuKey] ?: emptyList()
    // 弹幕渲染设置（不透明度/速度/字号/密度/防重叠）；弹窗内调，实时应用 + 持久化。
    var danmakuSettings by remember {
        mutableStateOf(com.aitv.app.service.AppDataService.getDanmakuRenderSettingsSync())
    }
    // 打开弹窗前是否在播放——关闭弹窗时据此恢复播放。
    var danmakuWasPlaying by remember { mutableStateOf(false) }
    // 弹幕统一菜单（区域 + 源）开合状态。
    var danmakuMenuOpen by remember { mutableStateOf(false) }
    // 弹窗切匹配的硬清屏信号：自增一次 → DanmakuOverlay 清空在屏弹幕（仅切匹配清，切集/关弹窗不清）。
    var danmakuClearTick by remember { mutableIntStateOf(0) }

    fun wake() { controlsVisible = true; interactionTick++ }

    // 统一保存入口：仅在本源成功起播过（hasStarted）时才落记录——死链/未起播不存。
    fun saveProgress(force: Boolean) {
        if (exiting || controller.error != null) return
        val loaded = activePlayback ?: return
        val currentMs = controller.positionMs
        val progress = loaded.originalProgress(
            EpisodeKey(currentSourceKey, currentEpisode), controller.hasStarted,
            currentMs, controller.durationMs, launch.durationMs,
        ) ?: return
        val src = launch.sources.firstOrNull { sourceKey(it) == loaded.key.sourceKey } ?: return
        val contentMs = originalOnly[loaded.key]?.toFilteredMs(currentMs) ?: loaded.contentPositionMs(currentMs)
        sessionPositions[loaded.key.index] = PlayProgress.Position(loaded.key.sourceKey, progress.positionMs, contentMs)
        reporter.save(src, launch.title, loaded.key.index, progress.positionMs, progress.durationMs,
            force = force, contentPositionMs = contentMs)
    }

    // MPV 的 pause 属性异步回调，恢复时表面也可能尚未创建。直接传目标状态，避免反转旧状态。
    fun resumePlayback() {
        playRequested = true
        if (!hostResumed) {
            wasPlayingBeforePause = true
        } else if (smartBufferEnabled && controller is MpvPlayerController) {
            controller.setPlayWhenReady(true)
        } else if (!controller.isPlaying) controller.togglePlay()
    }

    fun togglePlay() {
        if (activePlayback == null) return
        // 即将从「播放」切到「暂停」时强制保存一次（spec：暂停为保存时机）
        if (controller.isPlaying) saveProgress(force = true)
        playRequested = !playRequested
        if (smartBufferEnabled && controller is MpvPlayerController) {
            controller.setPlayWhenReady(playRequested)
        } else controller.togglePlay()
        flashTick++; wake()
    }

    fun seekManually(targetMs: Long) {
        val loaded = activePlayback ?: return
        loaded.onManualSeek(targetMs, controller.speed, fromMs = controller.positionMs)
        controller.seekTo(targetMs)
    }

    fun openPanel() { controlsVisible = true; panelTab = PanelTab.Detail; panelOpen = true }

    // 优选测速:并发测速 → 实时按分重排面板 sources → 每源出分;完成「只重排不切源」(不动 currentSourceKey)。
    val startSpeedTest: () -> Unit = handler@{
        if (speedTesting) return@handler
        val testable = sources.filter { com.aitv.app.service.SpeedTestService.testUrl(it) != null }
        if (testable.isEmpty()) return@handler
        val seed = testable.associate {
            sourceKey(it) to com.aitv.app.model.SourceSpeed(com.aitv.app.model.SpeedTestState.TESTING)
        }
        speedResults = seed
        speedTesting = true
        speedTestJob = scope.launch {
            val jobScope = this
            val acc = java.util.concurrent.ConcurrentHashMap(seed)
            try {
                com.aitv.app.service.SpeedTestService.testAll(testable) { key, result ->
                    acc[key] = result
                    jobScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                        val snap = HashMap(acc)
                        val maxSpeed = com.aitv.app.service.SpeedTestService.maxSpeed(snap.values)
                        sources = sources.sortedByDescending {
                            com.aitv.app.service.SpeedTestService.rank(snap[sourceKey(it)], maxSpeed)
                        }
                        speedResults = snap
                    }
                }
                val maxSpeed = com.aitv.app.service.SpeedTestService.maxSpeed(acc.values)
                sources = sources.sortedByDescending {
                    com.aitv.app.service.SpeedTestService.rank(acc[sourceKey(it)], maxSpeed)
                }
                speedResults = HashMap(acc)
                speedTesting = false
            } catch (e: kotlinx.coroutines.CancellationException) {
                speedResults = HashMap(acc.filterValues { it.state != com.aitv.app.model.SpeedTestState.TESTING })
                speedTesting = false
                throw e
            } catch (e: Exception) {
                android.util.Log.e("PlayerScreen", "测速优选异常中止", e)
                speedResults = HashMap(acc.filterValues { it.state != com.aitv.app.model.SpeedTestState.TESTING })
                speedTesting = false
            }
        }
    }
    val stopSpeedTest: () -> Unit = { speedTestJob?.cancel() }

    // 逐集续看与详情页共用同一条影片记录。
    var sourceRecord by remember(currentSourceKey) { mutableStateOf<PlayRecord?>(null) }
    LaunchedEffect(currentSourceKey) {
        val src = launch.sources.firstOrNull { sourceKey(it) == currentSourceKey } ?: launch.selectedSource
        sourceRecord = if (src != null) {
            try {
                reporter.awaitPendingWrites()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    PlayHistory.Index(com.aitv.app.data.Repositories.userData().getPlayRecords()).find(src)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { null }
        } else null
    }

    fun resumeForEpisode(index: Int): PlayProgress.Resume {
        val timeline = originalOnly[EpisodeKey(currentSourceKey, index)]
        sessionPositions[index]?.let { return it.resume(currentSourceKey, timeline) }
        val rec = sourceRecord?.takeIf { it.index - 1 == index } ?: return PlayProgress.Resume(0L, false, 0L)
        return PlayProgress.resume(rec, currentSourceKey, timeline)
    }

    fun loadPlayback(loaded: EpisodePlayback, playWhenReady: Boolean) {
        activePlayback = loaded
        playRequested = playWhenReady
        if (!hostResumed) wasPlayingBeforePause = playWhenReady
        controller.load(loaded.prepared.playUrl, loaded.startMs, playWhenReady && hostResumed)
    }

    fun restoreOriginal(automatic: Boolean, correction: AdCorrection? = null) {
        val loaded = activePlayback ?: return
        val original = loaded.restoreOriginal(controller.positionMs, controller.hasStarted, correction?.startMs) ?: return
        if (automatic) {
            android.util.Log.w(
                "AdSkipService",
                "stage=playback fallback=original reason=player_error started=${controller.hasStarted}",
            )
        }
        val playWhenReady = when {
            correction != null -> true
            loaded.prepared.smart != null -> playRequested && !danmakuMenuOpen
            else -> automatic || !controller.hasStarted || controller.isPlaying || controller.isBuffering
        }
        val timeline = loaded.contentTimeline
        originalOnly[loaded.key] = if (correction == null) timeline else timeline.restore(correction.startMs, correction.endMs)
        panelOpen = false
        loadPlayback(original, playWhenReady)
        playbackNotice = PlaybackNotice(
            when {
                !automatic -> "本集已恢复原片"
                loaded.prepared.smart != null -> "智能缓冲异常，已切回原片"
                else -> "过滤版播放失败，已切回原片"
            },
            warning = automatic,
            waitForStart = playWhenReady,
        )
        // 仅用户明确选中的时段可以纠错。写库不阻塞原片起播，也不覆盖下一集的提示。
        if (correction != null) scope.launch {
            val saved = try {
                AdSkipService.reportFalsePositive(correction)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (activePlayback === original && controller.error == null) {
                playbackNotice = PlaybackNotice(
                    if (saved) "已将该段标记为正片，正在回看" else "本集已恢复原片，纠错未保存",
                    warning = !saved,
                )
            }
        }
        wake()
    }

    fun playEpisode(
        index: Int, startMs: Long, fromAnotherSource: Boolean = false, recordedDurationMs: Long = 0L,
        playWhenReady: Boolean = true,
    ) {
        val key = EpisodeKey(currentSourceKey, index)
        val raw = launch.sources.firstOrNull { sourceKey(it) == key.sourceKey }?.episodes?.getOrNull(index) ?: return
        val filter = autoSkipAdEnabled && key !in originalOnly
        loadEpisodeJob?.cancel()
        val old = activePlayback
        activePlayback = null
        playRequested = playWhenReady
        if (old != null) {
            controller.pause()
            old.close()
        }
        pendingStartMs = startMs
        preparingPlaylist = filter
        playbackNotice = null
        loadEpisodeJob = scope.launch {
            val loaded = EpisodePlayback.prepare(
                key = key,
                originalUrl = PlayProgress.buildPlayUrl(raw, AppDataService.getM3u8ProxyUrl()),
                startMs = startMs,
                fromAnotherSource = fromAnotherSource,
                recordedDurationMs = recordedDurationMs,
                filter = if (filter) { url -> AdSkipService.prepareAdFreePlayUrl(url, launch.title) } else null,
            )
            preparingPlaylist = false
            loadPlayback(loaded, playWhenReady)
            playbackNotice = loaded.filterMessage?.let {
                PlaybackNotice(it, warning = loaded.prepared.failure != null)
            }
        }
    }

    fun goNext() {
        if (hasNext) {
            saveProgress(force = true)
            reporter.resetThrottle()
            currentEpisode++
            panelOpen = false
            playEpisode(currentEpisode, 0)
            wake()
        }
    }

    val scrubberFocus = remember { FocusRequester() }
    val panelTabFocus = remember { FocusRequester() }
    val speedPillFocus = remember { FocusRequester() }
    val aspectPillFocus = remember { FocusRequester() }
    val danmakuPillFocus = remember { FocusRequester() }   // 弹幕开关段（主）
    val danmakuGearFocus = remember { FocusRequester() }   // 弹幕齿轮段（进设置）
    val skipFocus = remember { FocusRequester() }
    var skipFocused by remember { mutableStateOf(false) }
    // 焦点是否落在按钮行（弹幕/比例/倍速 等 pill）：为真时抑制 OSD 自动隐藏，避免操作途中控制条消失。
    var controlsRowHasFocus by remember { mutableStateOf(false) }

    // 首帧载入起播集（带进入时的续看位置）
    LaunchedEffect(Unit) {
        playEpisode(currentEpisode, launch.startPositionMs.coerceAtLeast(0), launch.fromAnotherSource, launch.durationMs)
    }

    // 连续稳定播放后仅预分析同源下一集；暂停、缓冲、切集、退后台或离开页面都会取消。
    val stablePlayback = hostResumed && isPlaying && controller.hasStarted &&
        !controller.isBuffering && controller.error == null
    val nextRawUrl = if (autoSkipAdEnabled && EpisodeKey(currentSourceKey, currentEpisode + 1) !in originalOnly)
        episodes.getOrNull(currentEpisode + 1) else null
    // 智能会话的下一集缓存只保留 90 秒，临近片尾再创建，避免与当前正片争用下载和磁盘。
    val prefetchDue = playback?.prepared?.smart == null ||
        (durationMs > 0 && durationMs - positionMs <= 60_000L * controller.speed)
    LaunchedEffect(playback, stablePlayback, nextRawUrl, prefetchDue) {
        if (playback == null || !stablePlayback || !prefetchDue || nextRawUrl.isNullOrBlank()) return@LaunchedEffect
        kotlinx.coroutines.delay(NEXT_EPISODE_PREFETCH_DELAY_MS)
        if (playback !== activePlayback || !controller.isPlaying || controller.isBuffering) return@LaunchedEffect
        try {
            AdSkipService.prefetch(PlayProgress.buildPlayUrl(nextRawUrl, AppDataService.getM3u8ProxyUrl()), launch.title)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 预分析失败时仍可在正式切集时重新准备。
        }
    }

    // 两个内核共用当前播放时间轴。暂停、后台、拖动和缓冲时不跳转。
    LaunchedEffect(playback, lifecycleOwner, restoreMenuOpen) {
        while (true) {
            controller.syncProgress()
            val smart = playback?.prepared?.smart
            if (playback != null && smart != null && playback === activePlayback && !exiting) {
                val active = hostResumed && playRequested && !danmakuMenuOpen &&
                    !restoreMenuOpen && controller.error == null
                val position = if (controller.hasStarted) controller.positionMs else playback.startMs
                if (hostResumed && smart.failed) {
                    restoreOriginal(automatic = true)
                } else {
                    val skip = playback.updateSmart(
                        positionMs = position,
                        playing = active && controller.hasStarted && controller.isPlaying && !controller.isBuffering,
                        buffering = active && controller.isBuffering,
                        speed = controller.speed,
                    )
                    if (skip != null) {
                        controller.seekTo(skip.endMs)
                        playbackNotice = PlaybackNotice(
                            AdSkipService.formatSkipMessage(skip, position) + " · 按 ↓ 打开菜单可恢复原片",
                            warning = false,
                        )
                    }
                }
            }
            kotlinx.coroutines.delay(if (smart != null) 250L else 500L)
        }
    }
    // 每集拉取跳过段（best-effort，失败空列表）
    LaunchedEffect(currentEpisode, currentSourceKey, launch.tmdbRef) {
        val ref = launch.tmdbRef
        segments = if (ref == null) emptyList()
        else runCatching {
            com.aitv.app.service.IntroSkipService.fetchSegments(
                ref,
                currentEpisode + 1,
                com.aitv.app.service.DoubanCacheService.getInstance(context),
            )
        }.getOrDefault(emptyList())
    }
    // 加载某源「当前播放进度附近」尚未加载的分块（当前块 + 下一块），增量并入累积列表（去重）。
    suspend fun loadNearChunks(key: String) {
        val m = danmakuMatches.firstOrNull { it.key == key } ?: return
        val mediaId = danmakuActiveMediaByKey[key] ?: m.activeMediaId
        val cur = com.aitv.app.service.DanmakuService.chunkOf((controller.positionMs / 1000).toInt())
        val loaded = danmakuLoadedChunks.getOrPut(key) { mutableSetOf() }
        val seen = danmakuSeen.getOrPut(key) { HashSet() }
        for (c in intArrayOf(cur, cur + 1)) {
            if (c < 0 || !loaded.add(c)) continue   // add 返回 false = 已加载，跳过
            val win = runCatching {
                com.aitv.app.service.DanmakuService.fetchChunk(context, key, mediaId, currentEpisode + 1, c)
            }.getOrDefault(emptyList())
            if (win.isEmpty()) continue
            val acc = (danmakuCommentsByKey[key] ?: emptyList()).toMutableList()
            for (cm in win) if (seen.add(cm.timeMs * 31 + cm.content.hashCode().toLong())) acc.add(cm)
            danmakuCommentsByKey[key] = acc
        }
    }
    // 统计各源各候选「当前块」条数（源间并发、源内串行），填充 danmakuCandidateCounts。仅统计，不改选中源/生效剧集。
    suspend fun countAllSources() {
        val ep = currentEpisode + 1
        val chunk = com.aitv.app.service.DanmakuService.chunkOf((controller.positionMs / 1000).toInt())
        coroutineScope {
            danmakuMatches.map { m ->
                async {   // 源间并发
                    for (cand in m.candidates) {   // 源内串行
                        val n = runCatching {
                            com.aitv.app.service.DanmakuService.fetchChunk(context, m.key, cand.mediaId, ep, chunk)
                        }.getOrDefault(emptyList()).size
                        danmakuCandidateCounts["${m.key}|${cand.mediaId}"] = n
                    }
                }
            }.awaitAll()
        }
    }
    // 每集：并发跑 search 得命中源（轻量），自动模式按弹幕量选源（统计各源后取最多）；
    // 分片源弹幕**跟随播放进度连续加载附近分块**（不再一次性拉全集）。不依赖 currentSourceKey——弹幕认的是剧名。
    LaunchedEffect(currentEpisode, danmakuActive) {
        if (!danmakuActive) {   // 模式 off：完全不请求，不留任何状态
            danmakuMatches = emptyList()
            selectedDanmakuKey = null
            danmakuCommentsByKey.clear(); danmakuActiveMediaByKey.clear()
            danmakuLoadedChunks.clear(); danmakuSeen.clear()
            return@LaunchedEffect
        }
        val matches = runCatching {
            com.aitv.app.service.DanmakuService.probe(context, launch.title)
        }.getOrDefault(emptyList())
        danmakuMatches = matches
        matches.forEach { danmakuActiveMediaByKey[it.key] = it.activeMediaId }
        if (matches.isEmpty()) {
            selectedDanmakuKey = null
        } else if (danmakuMode != "auto") {
            // 手动模式：probe 完不自动选源；但若用户已在播放页选过源（切源/切集前已开启弹幕），
            // 只要该源在新一集仍命中就保持选中并立即续上新集分块——不回到「未选」。未选过则维持空等用户在弹窗里挑。
            val prev = selectedDanmakuKey
            if (prev != null && matches.any { it.key == prev }) {
                selectedDanmakuKey = prev
                loadNearChunks(prev)
            } else {
                selectedDanmakuKey = null
            }
        } else {
            // 自动：先统计各源各候选「当前块」条数，再选**弹幕最多**的源+剧集（全 0 则回落标题匹配分最高的首源）。
            countAllSources()
            val best = matches
                .flatMap { m -> m.candidates.map { c -> Triple(m.key, c.mediaId, danmakuCandidateCounts["${m.key}|${c.mediaId}"] ?: 0) } }
                .maxByOrNull { it.third }
            if (best != null && best.third > 0) {
                danmakuActiveMediaByKey[best.first] = best.second
                selectedDanmakuKey = best.first
                loadNearChunks(best.first)
            } else {
                selectedDanmakuKey = matches.first().key
            }
        }
        // 持续加载：跟随播放进度，定时补齐当前选中源进度附近的分块（手动模式下选中前为空，不拉）。
        while (isActive) {
            kotlinx.coroutines.delay(4000)
            selectedDanmakuKey?.let { loadNearChunks(it) }
        }
    }
    // 切换弹幕源：清屏（切匹配必清）→ 选中并立即加载该源进度附近分块（持续加载循环随后接管）。
    fun selectDanmakuSource(key: String) {
        danmakuClearTick++
        selectedDanmakuKey = key
        scope.launch { loadNearChunks(key) }
    }
    // 二级菜单换剧集：改该源生效候选 → 清该源已加载/累积 → 清屏（切匹配必清）→ 选中并立即加载附近分块。
    fun selectDanmakuCandidate(key: String, mediaId: String) {
        danmakuActiveMediaByKey[key] = mediaId
        danmakuLoadedChunks.remove(key); danmakuSeen.remove(key); danmakuCommentsByKey.remove(key)
        danmakuClearTick++
        selectedDanmakuKey = key
        scope.launch { loadNearChunks(key) }
    }
    // 10s 定时保存
    LaunchedEffect(currentEpisode, currentSourceKey) {
        while (true) {
            kotlinx.coroutines.delay(10_000)
            saveProgress(force = false)
        }
    }

    // 播放自然结束 → 自动下一集（最后一集则停止）
    DisposableEffect(playback, hasNext) {
        controller.onEnded = {
            if (playback != null && playback === activePlayback && !exiting && controller.error == null) {
                if (playback.prepared.smart?.failed == true) restoreOriginal(automatic = true)
                else if (hasNext && controller.hasStarted) goNext()
            }
        }
        onDispose { controller.onEnded = {} }
    }

    // 每个过滤版只回退一次。原片仍然失败才提示换源，两次错误码相同也能处理。
    LaunchedEffect(playback, controller.error) {
        if (playback == null || playback !== activePlayback || exiting || controller.error == null) return@LaunchedEffect
        if (playback.canRestore) {
            restoreOriginal(automatic = true)
        } else {
            playbackNotice = null
            controlsVisible = true
            panelTab = PanelTab.Sources
            panelOpen = true
        }
    }

    // App 退到后台：记录播放态 + 强制保存 + 暂停播放器与表面；回前台：重绑 TextureView、刷新首帧并恢复播放与控制条
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    hostResumed = false
                    val loaded = activePlayback
                    if (loaded?.prepared?.smart != null) {
                        val position = if (controller.hasStarted) controller.positionMs else loaded.startMs
                        loaded.updateSmart(position, playing = false, buffering = false, speed = controller.speed)
                    }
                    wasPlayingBeforePause = when {
                        loaded == null -> false
                        // 用户刚按下暂停或继续就切后台时，MPV 的 isPlaying 仍可能是旧值。
                        smartBufferEnabled && controller is MpvPlayerController ->
                            playRequested && !danmakuMenuOpen && controller.error == null
                        loaded.prepared.smart != null -> playRequested && !danmakuMenuOpen &&
                            (controller.isPlaying || controller.isBuffering || !controller.hasStarted)
                        else -> controller.isPlaying
                    }
                    saveProgress(force = true)
                    controller.onHostPause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    hostResumed = true
                    controller.onHostResume()
                    dialogView.post {
                        dialogView.requestLayout()
                        dialogView.invalidate()
                    }
                    wake()
                    if (wasPlayingBeforePause && activePlayback != null) {
                        wasPlayingBeforePause = false
                        resumePlayback()
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 退出 / 离开时释放播放器
    DisposableEffect(Unit) {
        onDispose {
            loadEpisodeJob?.cancel()
            activePlayback?.close()
            controller.release()
        }
    }

    // 播放/缓冲期间保持屏幕常亮，防止机器进入休眠/屏保；暂停或离开播放页后恢复系统息屏超时
    val keepScreenOnView = LocalView.current
    val keepScreenOn = controller.isPlaying || controller.isBuffering || preparingPlaylist
    DisposableEffect(keepScreenOn) {
        keepScreenOnView.keepScreenOn = keepScreenOn
        onDispose { keepScreenOnView.keepScreenOn = false }
    }

    // OSD 自动隐藏：播放中、面板未开、倍速弹窗未开、静止满 4s 即隐去
    // 隐藏时把焦点收回进度条——避免焦点遗留在 pill 等隐藏元素上，下次按键时唤起路径不可预测
    LaunchedEffect(controlsVisible, isPlaying, panelOpen, speedPopupOpen, aspectPopupOpen, danmakuMenuOpen, controlsRowHasFocus, interactionTick) {
        // 焦点在按钮行（pill）时不自动隐藏——用户正在操作，控制条应常驻。
        if (controlsVisible && isPlaying && !panelOpen && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen && !controlsRowHasFocus) {
            kotlinx.coroutines.delay(AUTO_HIDE_MS)
            controlsVisible = false
            try { (if (activeSegment != null) skipFocus else scrubberFocus).requestFocus() } catch (_: Exception) {}
        }
    }

    // 控制条隐藏期间：段内→焦点借给跳过键，段外→还给进度条（重试以越过清焦延迟）
    LaunchedEffect(activeSegment != null, controlsVisible) {
        if (!controlsVisible) {
            val target = if (activeSegment != null) skipFocus else scrubberFocus
            repeat(5) {
                try { target.requestFocus() } catch (_: Exception) {}
                kotlinx.coroutines.delay(40)
            }
        } else if (activeSegment == null && skipFocused) {
            // 控制条可见时段刚结束：焦点仍滞留在已移出的跳过键上 → 显式还给进度条
            try { scrubberFocus.requestFocus() } catch (_: Exception) {}
        }
    }

    // 播放/暂停中央闪现
    LaunchedEffect(flashTick) {
        if (flashTick == 0) return@LaunchedEffect
        flashVisible = true
        kotlinx.coroutines.delay(650)
        flashVisible = false
    }

    // 挂载时把焦点落到进度条（覆盖层淡入期间需重试若干次；落定后用户接管，不再抢焦）
    LaunchedEffect(Unit) {
        repeat(8) {
            kotlinx.coroutines.delay(70)
            try { scrubberFocus.requestFocus() } catch (_: Exception) {}
        }
    }

    // 面板每次收起（BACK / 选集 / 换源 等任意路径）后，确定性把焦点交回进度条。
    // 防止「面板焦点项被移除→焦点孤立→下层详情内容抢焦」导致焦点穿透到覆盖层下方。
    LaunchedEffect(panelOpen) {
        if (panelOpen) return@LaunchedEffect
        repeat(6) {
            try { scrubberFocus.requestFocus() } catch (_: Exception) {}
            kotlinx.coroutines.delay(40)
        }
    }

    // 选集/换源 内容区按「上」：清焦已让焦点离开 Lazy 容器（落到进度条），此时进度条「收面板」被抑制；
    // 从容器外把焦点交回标签栏（重试以越过 clearFocus 的延迟清焦），落定后解除抑制。
    LaunchedEffect(routeContentUpToTab) {
        if (!routeContentUpToTab) return@LaunchedEffect
        var landed = false
        repeat(5) {
            kotlinx.coroutines.delay(16)
            if (!landed && runCatching { panelTabFocus.requestFocus() }.getOrDefault(false)) landed = true
        }
        routeContentUpToTab = false
    }

    // BACK 优先级（互斥）：① 面板开 → 收面板；② 控制条可见 → 仅隐藏控制条；
    // ③ 控制条已隐藏 → 二次确认退出（首按弹自绘提示，窗口内再按才退出）。
    var backExitArmed by remember { mutableStateOf(false) }
    LaunchedEffect(backExitArmed) {
        if (backExitArmed) {
            kotlinx.coroutines.delay(BACK_EXIT_WINDOW_MS)
            backExitArmed = false
        }
    }
    // 倍速/比例/弹幕弹窗自有 dismissOnBackPress（独立 Popup window），这里全线让位
    BackHandler(enabled = panelOpen && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen) { panelOpen = false }
    BackHandler(enabled = !panelOpen && controlsVisible && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen) { controlsVisible = false }
    BackHandler(enabled = !panelOpen && !controlsVisible && !speedPopupOpen && !aspectPopupOpen && !danmakuMenuOpen) {
        if (exiting) return@BackHandler
        if (backExitArmed) {
            saveProgress(force = true)
            exiting = true
            loadEpisodeJob?.cancel()
            controller.pause()
            activePlayback?.close()
            scope.launch {
                reporter.awaitPendingWrites()
                onExit()
            }
        } else {
            backExitArmed = true
        }
    }

    // 面板开合 / 控制条淡入淡出 / 压暗：全部改用手动 Animatable，并在 scaleFactor=1 的 MotionDurationScale 下驱动。
    // 原因：本页处于独立 Dialog 窗口（DetailScreen 用 Dialog 隔离焦点域，见 a54b86b），真机上该 Dialog 窗口会把
    // Compose 动画时长整体拉伸（同款 animateContentSize/tween 在 Activity 窗口的直播页正常、在本页极慢，暂停亦然），
    // 而默认动画走的是窗口自带的 MotionDurationScale。强制套用 scaleFactor=1 即可绕开拉伸，让开合恢复 280ms。
    val fixedMotionScale = remember {
        object : androidx.compose.ui.MotionDurationScale { override val scaleFactor: Float get() = 1f }
    }
    val panelReveal = remember { androidx.compose.animation.core.Animatable(0f) } // 0=收起 1=展开，替代 animateContentSize
    val dimAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    val ctrlAlphaAnim = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(panelOpen) {
        kotlinx.coroutines.withContext(fixedMotionScale) {
            kotlinx.coroutines.coroutineScope {
                launch { panelReveal.animateTo(if (panelOpen) 1f else 0f, tween(280)) }
                launch { dimAnim.animateTo(if (panelOpen) 0.5f else 0f, tween(280)) }
            }
        }
    }
    LaunchedEffect(controlsVisible) {
        kotlinx.coroutines.withContext(fixedMotionScale) {
            ctrlAlphaAnim.animateTo(if (controlsVisible) 1f else 0f, tween(if (controlsVisible) 220 else 280))
        }
    }
    // 跳过按钮的显隐淡入淡出：与控制条同理走 fixedMotionScale 手动 Animatable（Dialog 窗口会拉伸默认动画时长）。
    // 退场期间 activeSegment 已置空，故把上次的文案/段末位置记下来，撑住渲染直到 alpha 归零再消失。
    val skipAlphaAnim = remember { androidx.compose.animation.core.Animatable(0f) }
    var lastSkipLabel by remember { mutableStateOf("") }
    var lastSkipEndMs by remember { mutableStateOf(0L) }
    LaunchedEffect(activeSegment) {
        val s = activeSegment
        if (s != null) {
            lastSkipLabel = when (s.type) {
                com.aitv.app.model.SkipType.INTRO -> "跳过片头"
                com.aitv.app.model.SkipType.RECAP -> "跳过回顾"
                com.aitv.app.model.SkipType.OUTRO -> "跳过片尾"
            }
            lastSkipEndMs = s.endMs
        }
    }
    LaunchedEffect(activeSegment != null) {
        kotlinx.coroutines.withContext(fixedMotionScale) {
            skipAlphaAnim.animateTo(if (activeSegment != null) 1f else 0f, tween(if (activeSegment != null) 220 else 200))
        }
    }
    // 同一句提示也按本次加载独立计时。缓冲时先显示，起播且在前台后才开始倒计时。
    val notice = playbackNotice
    val playbackBannerAlpha = remember(notice) { androidx.compose.animation.core.Animatable(0f) }
    val bannerReady = notice?.waitForStart != true || controller.hasStarted
    LaunchedEffect(notice, bannerReady, hostResumed) {
        if (notice == null || !hostResumed) return@LaunchedEffect
        kotlinx.coroutines.withContext(fixedMotionScale) {
            playbackBannerAlpha.animateTo(1f, tween(180))
            if (!bannerReady) return@withContext
            kotlinx.coroutines.delay(if (notice.warning) 4500L else 2800L)
            playbackBannerAlpha.animateTo(0f, tween(260))
            if (playbackNotice === notice) playbackNotice = null
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            // 返回键自管（修复真机播放页 Dialog 返回失效，复刻 5021ed4 的 Activity 级方案）：
            // 真机上播放页 Compose 子树会吞掉 BACK 的 ACTION_DOWN，致 Dialog 窗口未 startTracking、
            // 抬起不触发 onBackPressed → 三个 BackHandler 全收不到（模拟器分发不同，复现不了）。
            // 故在此直接拦截：吞掉 DOWN，UP 时手动调 Dialog 的 onBackPressedDispatcher，仍由下方分层
            // BackHandler（收面板/隐控制条/二次确认退出）调度——绕开对 startTracking 的依赖。
            .onPreviewKeyEvent { e ->
                if (exiting) return@onPreviewKeyEvent true
                if (e.key != Key.Back) return@onPreviewKeyEvent false
                if (e.type == KeyEventType.KeyUp && !e.nativeKeyEvent.isCanceled) {
                    backDispatcher?.onBackPressed()
                }
                true
            }
            .focusGroup()
            // 焦点陷阱：禁止任何方向把焦点带出播放页覆盖层、穿透到下层详情内容
            .focusProperties { exit = { FocusRequester.Cancel } },
    ) {

        controller.VideoSurface(Modifier.fillMaxSize())

        // 弹幕层：叠在画面之上、压暗/控制条之下。区域决定占屏高度（上对齐）：1/3 / 半屏 / 全屏。
        // 只要弹幕开启就常驻挂载（不再按 comments 是否为空卸载/重建）——避免每集开头空窗、切换间隙频繁
        // datasetKey 恒定不重建：切集（下一集）位置归零走引擎软跳转(seekTo 重定基)——已发射弹幕飞完、新集续上，不清屏；
        // 切匹配经 clearSignal 显式硬清屏；关弹窗经预览缓冲原样恢复。三类清/不清的归属都在引擎层处理。
        if (danmakuEnabled) {
            DanmakuOverlay(
                comments = danmakuComments,
                positionMs = positionMs,
                isPlaying = isPlaying,
                buffering = controller.isBuffering,
                speed = playbackSpeed,
                visible = danmakuEnabled,
                settings = danmakuSettings,
                previewMode = danmakuMenuOpen,
                datasetKey = Unit,
                // 显示区域改由引擎在内部按比例限制弹幕高度带；view 始终全屏，切区域不再 resize → 不闪动。
                areaFraction = danmakuAreaFraction(danmakuArea),
                clearSignal = danmakuClearTick,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(),
            )
        }

        // 面板打开时压暗画面（手动 Animatable，scale=1，见上方说明）
        val dim = dimAnim.value
        if (dim > 0f) Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))

        PlayPauseFlash(visible = flashVisible, isPlaying = isPlaying)

        // 仅「载入新内容」（首播/切集/切源，hasStarted=false）时盖全屏月牙；
        // 拖进度/同片重缓冲（hasStarted=true）不遮挡画面，让用户看着原画面 seek。
        if (preparingPlaylist || (controller.isBuffering && !controller.hasStarted && controller.error == null)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    // 比详情页全屏加载更轻的径向压暗：播放画面在后，短暂缓冲不喧宾夺主
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.25f),
                                Color.Black.copy(alpha = 0.50f),
                            ),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    com.aitv.app.ui.MoonSpinner(size = 104.dp)
                    Text(
                        text = if (preparingPlaylist) "正在过滤广告" else "正在缓冲",
                        color = Color.White.copy(alpha = 0.45f),
                        fontSize = 12.sp,
                        letterSpacing = 6.sp,
                    )
                }
            }
        } else if (controller.isBuffering && controller.error == null) {
            // 拖进度 / 同片重缓冲（已起播）：仅居中一个轻量小月牙，不压暗、不遮挡画面，
            // 让用户看着原画面 seek，同时有「正在加载」的明确反馈。
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                com.aitv.app.ui.MoonSpinner(size = 52.dp)
            }
        }
        if (notice == null && controller.error != null && playback != null && !playback.canRestore) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xCC000000))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(text = "此源播放失败，请尝试换源", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.W600)
            }
        } else {
            if (notice != null && playbackBannerAlpha.value > 0.001f) {
                PlaybackBanner(
                    text = notice.text,
                    warning = notice.warning,
                    alpha = playbackBannerAlpha.value,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 40.dp),
                )
            }
        }

        // ── 底部：控制条 + 上拉面板。面板出现时整列变高、底部对齐 → 把控制条上顶。 ──
        // ctrlAlpha：手动 Animatable，scale=1（见上方说明）。整列不再用 animateContentSize，
        // 改由面板容器高度按 panelReveal 逐帧伸缩，底部对齐使控制条随之上顶——同样走 scale=1 的驱动。
        val ctrlAlpha = ctrlAlphaAnim.value
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth(),
        ) {
            // 控制条 + 跳过按钮叠放层：跳过按钮浮在控制条之上（不再作为独立行把控制条整体顶高到半屏），
            // 因而它不随控制条的 ctrlAlpha 淡出、常驻可见；垂直位置见下方浮层，随控制条显隐平滑迁移。
            Box(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { alpha = ctrlAlpha }
                    .background(
                        // 底边收到 0xCC，与面板顶端同值 → 衔接无硬边（面板背景 0xCC→0xF2 续接加深）
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.5f to Color(0x99000000),
                            1f to Color(0xCC000000),
                        ),
                    )
                    // 折叠态底距更小，让控制条整体下沉、指示文案更贴近底部。
                    // 底距随 panelReveal 连续插值（开 2dp → 收 10dp），避免在动画端点处突跳。
                    .padding(start = 56.dp, end = 56.dp, top = 80.dp, bottom = 2.dp + 8.dp * (1f - panelReveal.value)),
            ) {
                Column {
                    // Alignment.Bottom：中文标题几乎无下伸部，字框底边 ≈ 基线。
                    // pill 底边对齐字框底边 → 视觉上贴在中文字符的下缘，且 pill 整体下沉。
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        modifier = Modifier.onFocusChanged { controlsRowHasFocus = it.hasFocus },
                    ) {
                        Text(
                            text = launch.title + (if (epCount > 1) "  ·  第 ${currentEpisode + 1} 集" else ""),
                            color = Color.White,
                            fontSize = 30.sp,
                            fontWeight = FontWeight.W700,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(16.dp))
                        // 弹幕胶囊（仅在模式非 off 时显示）：源 + 区域 + 外观都在弹窗里。
                        if (danmakuActive) {
                            val danmakuPillLabel = when {
                                danmakuArea == "off" -> "弹幕 · 关"   // 暂时关闭
                                selectedDanmakuKey != null ->
                                    "弹幕 · " + com.aitv.app.service.danmaku.DanmakuSources.displayOf(selectedDanmakuKey!!)
                                else -> "弹幕"   // 尚无选中源（手动/探测中/无源）
                            }
                            Box {
                                DanmakuPillDuo(
                                    label = danmakuPillLabel,
                                    enabled = danmakuArea != "off",
                                    // 开关段 OK：即时开/关弹幕，不暂停不弹窗。关→记住当前区域后置 off；开→恢复上次区域。
                                    onToggle = {
                                        if (danmakuArea == "off") {
                                            val restore = danmakuLastArea.takeIf { it != "off" } ?: "full"
                                            danmakuArea = restore
                                            scope.launch { com.aitv.app.service.AppDataService.setDanmakuArea(restore) }
                                        } else {
                                            danmakuLastArea = danmakuArea
                                            val prev = danmakuArea
                                            danmakuArea = "off"
                                            scope.launch {
                                                com.aitv.app.service.AppDataService.setDanmakuLastArea(prev)
                                                com.aitv.app.service.AppDataService.setDanmakuArea("off")
                                            }
                                        }
                                        wake()
                                    },
                                    // 齿轮段 OK：打开设置弹窗 = 暂停播放（定格做预览底）；关闭时若原本在播放则恢复（见 onDismiss）。
                                    onOpenSettings = {
                                        speedPopupOpen = false; aspectPopupOpen = false
                                        danmakuWasPlaying = if (activePlayback?.prepared?.smart != null) {
                                            playRequested
                                        } else controller.isPlaying
                                        if (danmakuWasPlaying) controller.pause()
                                        danmakuMenuOpen = true; wake()
                                    },
                                    toggleFocus = danmakuPillFocus,
                                    gearFocus = danmakuGearFocus,
                                    scrubberFocus = scrubberFocus,
                                    rightTarget = aspectPillFocus,
                                    upTarget = if (activeSegment != null) skipFocus else null,
                                )
                                DanmakuSettingsDialog(
                                    open = danmakuMenuOpen,
                                    areaKey = danmakuArea,
                                    matches = danmakuMatches,
                                    selectedSourceKey = selectedDanmakuKey,
                                    counts = danmakuMatches.associate { it.key to danmakuCommentsByKey[it.key]?.size },
                                    activeMediaByKey = danmakuActiveMediaByKey,
                                    candidateCounts = danmakuCandidateCounts,
                                    settings = danmakuSettings,
                                    onFetchAllCounts = { scope.launch { countAllSources() } },
                                    // 选项均在弹窗内即时生效、不关窗（弹窗是配置中心，BACK 才关）。
                                    onSelectArea = {
                                        danmakuArea = it
                                        scope.launch {
                                            com.aitv.app.service.AppDataService.setDanmakuArea(it)
                                            // 选到具体区域时同步记忆，供「开关」一键恢复。
                                            if (it != "off") {
                                                danmakuLastArea = it
                                                com.aitv.app.service.AppDataService.setDanmakuLastArea(it)
                                            }
                                        }
                                    },
                                    onSelectCandidate = { key, mediaId -> selectDanmakuCandidate(key, mediaId) },
                                    onChangeSettings = { s ->
                                        danmakuSettings = s
                                        scope.launch { com.aitv.app.service.AppDataService.setDanmakuRenderSettings(s) }
                                    },
                                    // 关闭弹窗：若打开前在播放则恢复播放。
                                    onDismiss = {
                                        danmakuMenuOpen = false
                                        if (danmakuWasPlaying) resumePlayback()
                                        wake()
                                    },
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Box {
                            AspectRatioPill(
                                currentMode = resizeMode,
                                onClick = { speedPopupOpen = false; danmakuMenuOpen = false; aspectPopupOpen = true; wake() },
                                focusRequester = aspectPillFocus,
                                scrubberFocus = scrubberFocus,
                                rightTarget = speedPillFocus,
                                leftTarget = if (danmakuActive) danmakuGearFocus else null,
                                upTarget = if (activeSegment != null) skipFocus else null,
                            )
                            AspectRatioPopup(
                                open = aspectPopupOpen,
                                currentMode = resizeMode,
                                onSelect = {
                                    resizeMode = it
                                    aspectPopupOpen = false
                                    wake()
                                },
                                onDismiss = { aspectPopupOpen = false },
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Box {
                            SpeedPill(
                                currentSpeed = playbackSpeed,
                                onClick = { aspectPopupOpen = false; danmakuMenuOpen = false; speedPopupOpen = true; wake() },
                                focusRequester = speedPillFocus,
                                scrubberFocus = scrubberFocus,
                                upTarget = if (activeSegment != null) skipFocus else null,
                                leftTarget = aspectPillFocus,
                            )
                            // SpeedPopup 内部用 MutableTransitionState 跟踪进出态，
                            // 退场动画期间自行续命挂载——不再用外层 if 直接拆装
                            SpeedPopup(
                                open = speedPopupOpen,
                                currentSpeed = playbackSpeed,
                                onSelect = {
                                    playbackSpeed = it
                                    speedPopupOpen = false
                                    wake()
                                },
                                onDismiss = { speedPopupOpen = false },
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(20.dp))
                    PlayerScrubber(
                        positionMs = positionMs,
                        durationMs = durationMs,
                        controlsVisible = controlsVisible,
                        adRanges = emptyList(),
                        onSeek = { seekManually(it); wake() },
                        onToggle = { togglePlay() },
                        onWake = { wake() },
                        onOpenPanel = { openPanel() },
                        // 内容区「上」回标签栏的中转期间，进度条可能短暂获焦——此时不收面板，
                        // 且抑制进度条自身的「绽放」高亮，避免焦点在交回标签栏前肉眼可见地闪过进度条。
                        onFocused = { if (!routeContentUpToTab) panelOpen = false },
                        suppressActive = routeContentUpToTab,
                        focusRequester = scrubberFocus,
                        upTarget = speedPillFocus,   // 进度条「上」默认落到倍速按钮
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = formatTime(positionMs),
                            color = Color.White.copy(alpha = 0.95f),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.W600,
                            modifier = Modifier.weight(1f),
                        )
                        val remaining = (durationMs - positionMs).coerceAtLeast(0)
                        Text(text = "结束 ${endClock(remaining)}", color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp, fontWeight = FontWeight.W500)
                        Spacer(modifier = Modifier.width(16.dp))
                        Text(text = "-${formatTime(remaining)}", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp, fontWeight = FontWeight.W600)
                    }
                    // 下拉提示：高度随面板收起进度反向伸缩（reveal 1→0 时 0→满高 22dp），与收起动画严格同步、
                    // 自顶向下裁剪揭示，不在动画末尾突然撑高控制条造成跳变。控制条整体已套 ctrlAlpha 淡入淡出。
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(22.dp * (1f - panelReveal.value))
                            .clipToBounds(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.35f),
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            val hint = when {
                                playback?.canRestore != true -> "详情 · 选集 · 换源"
                                marker != null -> "详情 · 选集 · 换源 · 这是广告 · 恢复原片"
                                playback.corrections.isEmpty() -> "详情 · 选集 · 换源 · 恢复原片"
                                else -> "详情 · 选集 · 换源 · 恢复原片或纠错"
                            }
                            Text(text = hint, color = Color.White.copy(alpha = 0.35f), fontSize = 11.sp)
                        }
                    }
                }
            }
                // 跳过按钮浮层：垂直位置在「进度条高度（无控制条）↔ 略高于倍速按钮（有控制条）」间插值。
                // 用与控制条淡入淡出同源的 ctrlAlpha 驱动 → 迁移的时长/曲线与控制条出现/消失完全一致。
                // 面板展开时控制条内部整体下沉（底距 10→2、下拉提示 22→0，合计 30dp），故再按 panelReveal
                // 同步下移，使按钮在面板开合时仍贴齐进度条/倍速按钮。两个端点常量按 1080p 设计稿可微调。
                // 显隐走 skipAlphaAnim（fixedMotionScale 手动 Animatable）淡入淡出；退场期间用记住的文案/段末撑住渲染。
                if (activeSegment != null || skipAlphaAnim.value > 0.001f) {
                    val skipBottom =
                        androidx.compose.ui.unit.lerp(54.dp, 156.dp, ctrlAlpha) - 30.dp * panelReveal.value
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .graphicsLayer { alpha = skipAlphaAnim.value }
                            .padding(end = 56.dp, bottom = skipBottom),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        IntroSkipButton(
                            label = lastSkipLabel,
                            focusRequester = skipFocus,
                            speedPillFocus = speedPillFocus,
                            controlsVisible = controlsVisible,
                            onFocusChanged = { skipFocused = it },
                            onSkip = {
                                // 片头/回顾/片尾一律 seek 到本段末——片尾不在此跳下一集，
                                // 是否续集交回「本集自然播完 onEnded→goNext」既有逻辑。
                                seekManually(minOf(lastSkipEndMs, durationMs))
                                wake()
                                try { scrubberFocus.requestFocus() } catch (_: Exception) {}
                            },
                            onWakeControls = {
                                wake()
                                try { scrubberFocus.requestFocus() } catch (_: Exception) {}
                            },
                        )
                    }
                }
            }

            // 收起动画期间仍需保留面板以便高度从满高平滑收到 0；故 panelOpen 或 reveal 未归零时都渲染。
            // 容器高度 = 满高 × reveal 并裁剪，顶部对齐 → 自顶向下揭示，与原 animateContentSize 的裁剪方向一致。
            if (panelOpen || panelReveal.value > 0.001f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(PanelHeight * panelReveal.value)
                        .clipToBounds(),
                ) {
                PlayerPanel(
                    title = launch.title,
                    heroInfo = launch.heroInfo,
                    epCount = epCount,
                    episodes = episodes,
                    episodesTitles = episodesTitles,
                    currentEpisode = currentEpisode,
                    sources = sources,
                    currentSourceKey = currentSourceKey,
                    hasNext = hasNext,
                    tab = panelTab,
                    onTabChange = { panelTab = it },
                    onNextEpisode = { goNext() },
                    onMarkAd = if (marker != null && controller.hasStarted) {
                        {
                            val selection = marker.selection(controller.positionMs)
                            if (selection == null) {
                                playbackNotice = PlaybackNotice("当前片段未完整缓存或已受正片保护", warning = true)
                            } else {
                                resumeAfterMark = playRequested
                                playRequested = false
                                controller.pause()
                                markSelection = selection
                            }
                        }
                    } else null,
                    onRestoreOriginal = if (playback?.canRestore == true) {
                        {
                            if (activePlayback === playback) {
                                if (playback.corrections.isEmpty()) restoreOriginal(automatic = false)
                                else restoreMenuOpen = true
                            }
                        }
                    } else null,
                    onPickEpisode = { idx ->
                        saveProgress(force = true)
                        reporter.resetThrottle()
                        currentEpisode = idx
                        panelOpen = false
                        val resume = resumeForEpisode(idx)
                        playEpisode(idx, resume.startMs, resume.fromAnotherSource, resume.recordedDurationMs)
                        wake()
                    },
                    onPickSource = pick@{ key ->
                        if (key != currentSourceKey) {
                            val newSrc = launch.sources.firstOrNull { sourceKey(it) == key } ?: return@pick
                            if (currentEpisode !in newSrc.episodes.indices) {
                                playbackNotice = PlaybackNotice(
                                    "此源没有第 ${currentEpisode + 1} 集，请选择其他源",
                                    warning = true,
                                    waitForStart = false,
                                )
                                return@pick
                            }
                            // 先保存已起播的旧源，新源有效保存时仓库才会替换它。
                            saveProgress(force = true)
                            reporter.resetThrottle()
                            val carriedMs = activePlayback?.let {
                                val position = if (controller.hasStarted) controller.positionMs else it.startMs
                                it.contentPositionMs(position)
                            } ?: pendingStartMs
                            val startMs = EpisodePlayback.transferMs(
                                carriedMs,
                                originalOnly[EpisodeKey(currentSourceKey, currentEpisode)],
                                originalOnly[EpisodeKey(key, currentEpisode)],
                            )
                            currentSourceKey = key
                            // 智能缓冲切源时，包括预热完成前连续换源，都保留用户的暂停选择。
                            playEpisode(
                                currentEpisode, startMs, fromAnotherSource = true,
                                playWhenReady = !smartBufferEnabled || playRequested,
                            )
                        }
                        panelOpen = false; wake()
                    },
                    scrubberFocus = scrubberFocus,
                    activeTabFocus = panelTabFocus,
                    onContentExitUp = {
                        // 顺序要紧：先抬起抑制标志，再清焦。clearFocus 会同步把焦点丢给进度条并触发其
                        // onFocused，若此时标志未置位，进度条会立刻收起面板。置位在前 → onFocused 读到 true → 不收。
                        routeContentUpToTab = true
                        focusManager.clearFocus(force = true)
                    },
                    speedResults = speedResults,
                    speedTesting = speedTesting,
                    onSpeedTest = startSpeedTest,
                    onStopSpeedTest = stopSpeedTest,
                )
                }
            }
        }

        val selection = markSelection
        if (selection != null && playback != null) {
            fun closeMark() {
                markSelection = null
                if (resumeAfterMark && playback === activePlayback) resumePlayback()
                wake()
            }
            MarkAdMenu(selection, onDismiss = { closeMark() }) { first, last ->
                val saved = try {
                    playback.markAd(selection, first, last)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (playback === activePlayback && markSelection === selection) {
                    if (saved) {
                        seekManually(selection.parts[last].end)
                        panelOpen = false
                        playbackNotice = PlaybackNotice("已在本机学习并跳过 · 可在「恢复原片」中纠错", warning = false)
                    } else {
                        playbackNotice = PlaybackNotice("无法学习所选片段，请等播放稳定后重试", warning = true)
                    }
                    closeMark()
                }
            }
        }

        if (restoreMenuOpen && playback != null) {
            RestoreOriginalMenu(
                corrections = playback.corrections,
                onDismiss = { restoreMenuOpen = false },
                onRestore = { correction ->
                    if (activePlayback === playback && restoreMenuOpen) {
                        restoreMenuOpen = false
                        restoreOriginal(automatic = false, correction = correction)
                    }
                },
            )
        }

        // 二次返回退出提示（自绘，不用系统 Toast）
        BackExitHint(
            visible = backExitArmed,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 130.dp),
        )
    }
}

/** 焦点默认落在普通恢复。纠错时按原片时间选段，避免把其他插播也一并判为正片。 */
@Composable
private fun RestoreOriginalMenu(
    corrections: List<AdCorrection>,
    onDismiss: () -> Unit,
    onRestore: (AdCorrection?) -> Unit,
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true, dismissOnBackPress = true),
    ) {
        val first = remember { FocusRequester() }
        Column(
            modifier = Modifier
                .width(400.dp)
                .heightIn(max = 360.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFA101010))
                .padding(18.dp)
                .verticalScroll(rememberScrollState())
                .padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("本集恢复原片", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            DialogButton(
                text = "仅恢复原片，保留当前进度",
                onClick = { onRestore(null) },
                modifier = Modifier.focusRequester(first),
                isPrimary = true,
            )
            Text(
                "选择误删的原片时段，播放器会在本机将它标记为正片，并从该段开头播放。",
                color = Color.White.copy(alpha = 0.75f), fontSize = 14.sp,
            )
            for (cut in corrections) {
                DialogButton(
                    text = "误删正片  ·  ${formatTime(cut.startMs)} – ${formatTime(cut.endMs)}",
                    onClick = { onRestore(cut) },
                )
            }
        }
        LaunchedEffect(Unit) {
            repeat(5) {
                if (runCatching { first.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
                kotlinx.coroutines.delay(40)
            }
        }
    }
}

// ───────────────────────────── 二次返回退出提示 ─────────────────────────────

/** 播放页通用的「再按一次返回退出」自绘提示（替代系统 Toast，风格与播放器一致）。 */
@Composable
internal fun BackExitHint(visible: Boolean, modifier: Modifier = Modifier) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(180), label = "back_exit_hint")
    if (alpha <= 0f) return
    Box(modifier = modifier.graphicsLayer { this.alpha = alpha }) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xE6000000))
                .padding(horizontal = 22.dp, vertical = 12.dp),
        ) {
            Text(text = "再按一次返回键退出", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.W600)
        }
    }
}

/** 换源和跳过广告时的顶部轻提示条（自绘胶囊，不抢焦点、不唤起控制条）。 */
@Composable
private fun PlaybackBanner(text: String, warning: Boolean, alpha: Float, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .graphicsLayer { this.alpha = alpha }
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xE6000000))
            .padding(horizontal = 18.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (warning) Color(0xFFFFB74D) else Color(0xFF4CAF50)),
        )
        Text(text = text, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.W600)
    }
}

// ───────────────────────────── 舞台占位 ─────────────────────────────

// ───────────────────────────── 中央播放/暂停闪现 ─────────────────────────────

@Composable
private fun PlayPauseFlash(visible: Boolean, isPlaying: Boolean) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, tween(if (visible) 120 else 420), label = "flash_a")
    val scale by animateFloatAsState(if (visible) 1f else 0.7f, tween(if (visible) 160 else 420), label = "flash_s")
    if (alpha <= 0f) return
    Box(modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }, contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .graphicsLayer { scaleX = scale; scaleY = scale }
                .size(96.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Default.PlayArrow else Icons.Default.Pause,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(44.dp),
            )
        }
    }
}

// ───────────────────────────── 进度条（纯白） ─────────────────────────────

/**
 * Apple TV 风纯白进度条：细圆角轨道，已播放为白色，聚焦时播放头绽放并浮现时间气泡。
 * 左右键拖动，OK 播放/暂停，「下」唤出标签面板，「上」无目标（保持）。
 */
@Composable
private fun PlayerScrubber(
    positionMs: Long,
    durationMs: Long,
    controlsVisible: Boolean,
    adRanges: List<com.aitv.app.service.AdTimeRange> = emptyList(),
    onSeek: (Long) -> Unit,
    onToggle: () -> Unit,
    onWake: () -> Unit,
    onOpenPanel: () -> Unit,
    onFocused: () -> Unit,
    focusRequester: FocusRequester,
    upTarget: FocusRequester = FocusRequester.Cancel,
    modifier: Modifier = Modifier,
    suppressActive: Boolean = false,
) {
    var focused by remember { mutableStateOf(false) }
    // suppressActive：内容区按「上」回标签栏的中转期间进度条会短暂获焦，此时不绽放高亮（见 onFocused 注释）。
    val active = focused && controlsVisible && !suppressActive
    val fraction = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val trackH by animateDpAsState(if (active) 6.dp else 4.dp, tween(160), label = "track_h")
    val knob by animateDpAsState(if (active) 18.dp else 0.dp, spring(dampingRatio = 0.55f, stiffness = 420f), label = "knob")
    val glow by animateFloatAsState(if (active) 1f else 0f, tween(180), label = "glow")

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp)
            .focusRequester(focusRequester)
            .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused() }
            .focusProperties { up = upTarget }
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                // 返回键一律交给 BackHandler 处理：不在此唤醒控制条，否则会与「隐藏/退出」逻辑打架
                if (e.key == Key.Back) return@onKeyEvent false
                if (!controlsVisible) {
                    // 与 Netflix 一致：无控制条时任意键（含 OK）只唤起控制条，不直接暂停，
                    // 避免 OK 被「暂停」占用，为片头按钮预聚焦后的「OK=跳过」让路
                    onWake()
                    return@onKeyEvent true
                }
                when (e.key) {
                    Key.DirectionLeft -> { onSeek((positionMs - SEEK_STEP_MS).coerceAtLeast(0)); true }
                    Key.DirectionRight -> { onSeek((positionMs + SEEK_STEP_MS).coerceAtMost(durationMs)); true }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> { onToggle(); true }
                    Key.DirectionDown -> { onOpenPanel(); true }
                    else -> false
                }
            }
            .focusable(),
    ) {
        val w = maxWidth
        Box(modifier = Modifier.fillMaxWidth().height(trackH).align(Alignment.Center).clip(CircleShape).background(Color.White.copy(alpha = 0.25f)))
        Box(modifier = Modifier.width(w * fraction).height(trackH).align(Alignment.CenterStart).clip(CircleShape).background(Color.White))
        if (durationMs > 0L && adRanges.isNotEmpty()) {
            for (range in adRanges) {
                val startFrac = (range.startMs.toFloat() / durationMs).coerceIn(0f, 1f)
                val endFrac = (range.endMs.toFloat() / durationMs).coerceIn(startFrac, 1f)
                if (endFrac > startFrac) {
                    val segW = (w * (endFrac - startFrac)).coerceAtLeast(2.dp).coerceAtMost(w * (1f - startFrac))
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset(x = w * startFrac)
                            .width(segW)
                            .height(trackH)
                            .clip(CircleShape)
                            .background(Color(0xCCFFA726)),
                    )
                }
            }
        }
        if (glow > 0f) {
            Box(modifier = Modifier.align(Alignment.CenterStart).offset(x = w * fraction - 14.dp).size(28.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f * glow)))
        }
        if (knob > 0.dp) {
            Box(modifier = Modifier.align(Alignment.CenterStart).offset(x = w * fraction - knob / 2).size(knob).clip(CircleShape).background(Color.White))
        }
        if (active) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset(x = w * fraction - 30.dp, y = (-26).dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.White),
            ) {
                Text(text = formatTime(positionMs), color = Color(0xFF0A0A0A), fontSize = 12.sp, fontWeight = FontWeight.W700, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
            }
        }
    }
}

// ───────────────────────────── 工具 ─────────────────────────────

internal fun formatTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 由剩余时长推算播完的钟点时刻（如「结束 21:45」）。 */
private fun endClock(remainingMs: Long): String {
    val end = System.currentTimeMillis() + remainingMs
    return java.text.SimpleDateFormat("H:mm", java.util.Locale.getDefault()).format(java.util.Date(end))
}
