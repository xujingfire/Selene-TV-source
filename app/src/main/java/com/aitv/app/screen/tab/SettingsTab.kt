package com.aitv.app.screen.tab

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import kotlinx.coroutines.delay
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Devices
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.aitv.app.data.local.LocalStore
import com.aitv.app.model.SubscriptionItem
import com.aitv.app.screen.SubscriptionManagerDialog
import com.aitv.app.server.RemoteControlServer
import com.aitv.app.service.AiVisionService
import com.aitv.app.service.AdFingerprintStore
import com.aitv.app.service.AdReview
import com.aitv.app.service.AdRuleLibrary
import com.aitv.app.service.AdSkipService
import com.aitv.app.service.AppDataService
import com.aitv.app.service.DoubanCacheService
import com.aitv.app.service.SearchCacheService
import com.aitv.app.service.SubscriptionService
import com.aitv.app.service.UpdateService
import qrcode.QRCode
import java.net.NetworkInterface
import com.aitv.app.ui.AnimatedSelectDialog
import com.aitv.app.ui.ConfirmDialogContent
import com.aitv.app.ui.DialogButton

// ==================== 颜色常量 ====================
private val ItemBgDefault = Color(0x14FFFFFF) // rgba(255, 255, 255, 0.08)
private val ItemBgFocused = Color.White
private val TextDefault = Color.White
private val TextFocused = Color(0xFF0A0A0A) // 聚焦时深色
private val TextGray = Color(0xFF888888)   // 值文字灰色

private val CacheButtonBgFocused = Color(0xFFF39C12) // 缓存行聚焦填充：实色橙黄
private val LogoutButtonBgFocused = Color(0xFFE74C3C) // 危险操作聚焦填充：实色红

/**
 * 判断网卡名称是否属于 VPN / 虚拟隧道 / 蜂窝 / 虚拟网卡
 */
private fun isVirtualOrTunnelInterface(name: String?): Boolean {
    val lower = name?.lowercase() ?: return false
    return lower.startsWith("tun") ||
        lower.startsWith("tap") ||
        lower.startsWith("ppp") ||
        lower.startsWith("utun") ||
        lower.startsWith("wg") ||
        lower.startsWith("rmnet") ||
        lower.startsWith("dummy")
}

/**
 * 获取设备所有 IPv4 地址（除回环 IP），优先排除 VPN 虚拟网卡与 198.18.x.x Fake-IP
 */
private fun getAllIpAddresses(): List<String> {
    val preferredIps = mutableListOf<String>()
    val fallbackIps = mutableListOf<String>()
    try {
        NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { networkInterface ->
            if (networkInterface.isUp && !networkInterface.isLoopback) {
                val virtualIf = isVirtualOrTunnelInterface(networkInterface.name)
                networkInterface.inetAddresses?.toList()?.forEach { address ->
                    val host = address.hostAddress
                    if (!address.isLoopbackAddress && host != null && host.contains('.')) {
                        fallbackIps.add(host)
                        if (!virtualIf && !host.startsWith("198.18.")) {
                            preferredIps.add(host)
                        }
                    }
                }
            }
        }
    } catch (_: Exception) {}
    return (if (preferredIps.isNotEmpty()) preferredIps else fallbackIps).distinct()
}

/**
 * 获取设备所有 IPv4 地址，优先返回 192.168.x.x 网段
 */
private fun getPreferredIpAddress(): String? {
    val allIps = getAllIpAddresses()
    // 优先选择 192.168.x.x 网段
    return allIps.find { it.startsWith("192.168.") } ?: allIps.firstOrNull()
}

@Composable
fun SettingsTab(
    focusRequester: FocusRequester = remember { FocusRequester() },
    scrollState: ScrollState = rememberScrollState(),
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val doubanCacheService = remember { DoubanCacheService.getInstance(context) }

    // 右侧设置列的滚动状态：内容超出视口时由 bringIntoView 跟随焦点自动滚动
    val rightScrollState = rememberScrollState()

    // 设置项状态
    var doubanDataSource by remember { mutableStateOf("") }
    var doubanImageSource by remember { mutableStateOf("") }
    var bangumiDataSource by remember { mutableStateOf("") }
    var bangumiImageSource by remember { mutableStateOf("") }
    var tmdbApiKey by remember { mutableStateOf("") }
    var m3u8ProxyUrl by remember { mutableStateOf("") }
    var playerType by remember { mutableStateOf("") }
    var decodeMode by remember { mutableStateOf("") }
    val mpvSupported = android.os.Build.VERSION.SDK_INT >= com.aitv.app.screen.player.MPV_MIN_SDK

    // IP 选择相关状态
    var showIpSelectDialog by remember { mutableStateOf(false) }
    var availableIps by remember { mutableStateOf<List<String>>(emptyList()) }
    // 初值留空，IP 在下方 LaunchedEffect 中于 IO 线程异步枚举，避免组合期阻塞
    var selectedIp by remember { mutableStateOf("") }

    // 豆瓣源选择弹框状态
    var showDoubanDataSourceDialog by remember { mutableStateOf(false) }
    var showDoubanImageSourceDialog by remember { mutableStateOf(false) }
    var showBangumiDataSourceDialog by remember { mutableStateOf(false) }
    var showBangumiImageSourceDialog by remember { mutableStateOf(false) }
    var showPlayerTypeDialog by remember { mutableStateOf(false) }
    var showDecodeModeDialog by remember { mutableStateOf(false) }

    // 各设置项的 FocusRequester
    val ipSettingFocusRequester = remember { FocusRequester() }
    val doubanDataSourceFocusRequester = remember { FocusRequester() }
    val playerTypeFocusRequester = remember { FocusRequester() }
    val decodeModeFocusRequester = remember { FocusRequester() }
    val doubanImageSourceFocusRequester = remember { FocusRequester() }
    val bangumiDataSourceFocusRequester = remember { FocusRequester() }
    val bangumiImageSourceFocusRequester = remember { FocusRequester() }
    val tmdbApiKeyFocusRequester = remember { FocusRequester() }
    val m3u8ProxyFocusRequester = remember { FocusRequester() }

    // 输入弹框状态
    var showTmdbApiKeyDialog by remember { mutableStateOf(false) }
    var showM3u8ProxyDialog by remember { mutableStateOf(false) }

    // 缓存清理确认弹框状态
    var showClearDoubanCacheDialog by remember { mutableStateOf(false) }
    var showClearSearchCacheDialog by remember { mutableStateOf(false) }
    var showClearDanmakuCacheDialog by remember { mutableStateOf(false) }

    // 缓存按钮 FocusRequester
    val clearDoubanCacheFocusRequester = remember { FocusRequester() }
    val clearSearchCacheFocusRequester = remember { FocusRequester() }
    val clearDanmakuCacheFocusRequester = remember { FocusRequester() }

    // 手动检查更新状态
    var githubProxyUrl by remember { mutableStateOf(AppDataService.getGithubProxyUrlSync()) }
    var showGithubProxyDialog by remember { mutableStateOf(false) }
    val githubProxyFocusRequester = remember { FocusRequester() }
    var manualUpdateInfo by remember { mutableStateOf<com.aitv.app.model.UpdateInfo?>(null) }
    var showManualUpdateDialog by remember { mutableStateOf(false) }
    var checkingUpdate by remember { mutableStateOf(false) }
    val checkUpdateFocusRequester = remember { FocusRequester() }

    // 弹幕默认模式：off（完全关闭）/ manual（默认不开启）/ auto（默认开启）。点按循环。
    var danmakuMode by remember { mutableStateOf(AppDataService.getDanmakuModeSync()) }
    // 弹幕源启用集合（多选）
    var enabledDanmakuSources by remember { mutableStateOf(AppDataService.getEnabledDanmakuSourcesSync()) }
    var showDanmakuSourcesDialog by remember { mutableStateOf(false) }
    val danmakuSourcesFocusRequester = remember { FocusRequester() }

    // 订阅管理状态与焦点
    var subscriptions by remember { mutableStateOf<List<SubscriptionItem>>(emptyList()) }
    var showSubscriptionManagerDialog by remember { mutableStateOf(false) }
    var isRefreshingSubscription by remember { mutableStateOf(false) }
    val subscriptionManagerFocusRequester = remember { FocusRequester() }
    val refreshSubscriptionFocusRequester = remember { FocusRequester() }

    // AI 去广告优选配置
    var purityCheckEnabled by remember { mutableStateOf(AppDataService.isPurityCheckEnabledSync()) }
    var frameWatermarkCheckEnabled by remember { mutableStateOf(AppDataService.isFrameWatermarkCheckEnabledSync()) }
    var aiVisionBaseUrl by remember { mutableStateOf(AppDataService.getAiVisionBaseUrlSync()) }
    var aiVisionApiKey by remember { mutableStateOf(AppDataService.getAiVisionApiKeySync()) }
    var aiVisionModel by remember { mutableStateOf(AppDataService.getAiVisionModelSync()) }
    var showAiVisionBaseUrlDialog by remember { mutableStateOf(false) }
    var showAiVisionApiKeyDialog by remember { mutableStateOf(false) }
    var showAiVisionModelDialog by remember { mutableStateOf(false) }
    var testingAiConnection by remember { mutableStateOf(false) }
    var aiTestStatus by remember { mutableStateOf("") }
    val aiVisionBaseUrlFocusRequester = remember { FocusRequester() }
    val aiVisionApiKeyFocusRequester = remember { FocusRequester() }
    val aiVisionModelFocusRequester = remember { FocusRequester() }

    // 不在组合时自动抢焦点：与其他 Tab 一致，切到设置后焦点应停留在顶部 TabSwitcher，
    // 由 TabSwitcher.onNavigateDown → settingsFocusRequester 在按「下」键时再进入内容。

    // 加载数据
    LaunchedEffect(Unit) {
        doubanDataSource = AppDataService.getDoubanDataSourceDisplayName()
        doubanImageSource = AppDataService.getDoubanImageSourceDisplayName()
        bangumiDataSource = AppDataService.getBangumiDataSourceDisplayName()
        bangumiImageSource = AppDataService.getBangumiImageSourceDisplayName()
        tmdbApiKey = AppDataService.getTmdbApiKey()
        m3u8ProxyUrl = AppDataService.getM3u8ProxyUrl()
        playerType = AppDataService.getPlayerTypeDisplayName()
        decodeMode = AppDataService.getDecodeModeDisplayName()
        // 加载可用 IP 列表（网络接口枚举可能阻塞，放到 IO 线程）
        val ips = withContext(Dispatchers.IO) { getAllIpAddresses() }
        availableIps = ips
        if (selectedIp.isEmpty()) {
            selectedIp = ips.find { it.startsWith("192.168.") } ?: ips.firstOrNull() ?: ""
        }
        subscriptions = withContext(Dispatchers.IO) { LocalStore.getSubscriptions() }
    }

    val subscriptionSummary = remember(subscriptions) {
        if (subscriptions.isEmpty()) {
            "未添加"
        } else {
            val enabledCount = subscriptions.count { it.enabled }
            val merged = SubscriptionService.mergeEnabledSources(subscriptions)
            "已启用 $enabledCount/${subscriptions.size} · ${merged.searchResources.size} 影视 / ${merged.liveSources.size} 直播"
        }
    }

    Column(
        modifier = Modifier.fillMaxSize()
    ) {
        // 顶部留出 TabSwitcher 的空间
        Spacer(modifier = Modifier.height(68.dp))

        // 主内容区域 - 两栏布局（各占50%）
        // 用 weight(1f) 占满 TabSwitcher 与底部留白之间的全部高度，给右侧列一个确定的视口高度，
        // 否则两列都 fillMaxHeight 时 Row 会塌缩、滚动视口短于内容导致内容被裁。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(40.dp)
        ) {
            // 左侧二维码区域 - 占50%
            RemoteControlQrCode(
                selectedIp = selectedIp,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )

            // 右侧设置区域 - 占50%
            // tvOS 风格的紧凑分组列表：安静的分组标题 + hairline 分隔的细行，
            // 去掉原先的胶囊背景（每项约省一半高度），并接上垂直滚动作为未来扩容的兜底。
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rightScrollState)
            ) {
                // 顶部留白，与左侧二维码标题对齐
                Spacer(modifier = Modifier.height(48.dp))

                // —— 订阅 ——
                SectionLabel("订阅")
                SettingRow(
                    label = "订阅管理",
                    value = subscriptionSummary,
                    onClick = { showSubscriptionManagerDialog = true },
                    modifier = Modifier
                        .focusRequester(subscriptionManagerFocusRequester)
                        .focusRequester(focusRequester),
                )
                SettingRow(
                    label = if (isRefreshingSubscription) "刷新中..." else "刷新全部订阅",
                    showDivider = false,
                    onClick = {
                        if (isRefreshingSubscription) return@SettingRow
                        if (subscriptions.none { it.enabled }) {
                            com.aitv.app.ui.MoonToast.show("暂无已启用的订阅，请先在订阅管理中添加")
                            return@SettingRow
                        }
                        isRefreshingSubscription = true
                        coroutineScope.launch {
                            val summary = SubscriptionService.refreshAllEnabled()
                            subscriptions = withContext(Dispatchers.IO) { LocalStore.getSubscriptions() }
                            isRefreshingSubscription = false
                            val msg = when {
                                summary.total == 0 -> "暂无已启用的订阅"
                                summary.failed == 0 -> "已刷新 ${summary.succeeded} 个订阅"
                                summary.succeeded == 0 -> "订阅刷新失败"
                                else -> "刷新完成：成功 ${summary.succeeded}，失败 ${summary.failed}"
                            }
                            com.aitv.app.ui.MoonToast.show(msg)
                        }
                    },
                    modifier = Modifier.focusRequester(refreshSubscriptionFocusRequester),
                )

                Spacer(modifier = Modifier.height(18.dp))

                // —— 遥控器 ——
                SectionLabel("遥控器")
                SettingRow(
                    label = "调整遥控二维码 IP",
                    value = selectedIp.ifEmpty { "未知" },
                    showDivider = false,
                    onClick = { showIpSelectDialog = true },
                    modifier = Modifier.focusRequester(ipSettingFocusRequester)
                )

                Spacer(modifier = Modifier.height(18.dp))

                // —— 数据源 ——
                SectionLabel("数据源")
                SettingRow(
                    label = "豆瓣数据源",
                    value = doubanDataSource.ifEmpty { "直连" },
                    onClick = { showDoubanDataSourceDialog = true },
                    modifier = Modifier.focusRequester(doubanDataSourceFocusRequester)
                )
                SettingRow(
                    label = "豆瓣图片源",
                    value = doubanImageSource.ifEmpty { "直连" },
                    onClick = { showDoubanImageSourceDialog = true },
                    modifier = Modifier.focusRequester(doubanImageSourceFocusRequester)
                )
                SettingRow(
                    label = "Bangumi 数据源",
                    value = bangumiDataSource.ifEmpty { "直连" },
                    onClick = { showBangumiDataSourceDialog = true },
                    modifier = Modifier.focusRequester(bangumiDataSourceFocusRequester)
                )
                SettingRow(
                    label = "Bangumi 图片源",
                    value = bangumiImageSource.ifEmpty { "直连" },
                    onClick = { showBangumiImageSourceDialog = true },
                    modifier = Modifier.focusRequester(bangumiImageSourceFocusRequester)
                )
                // TMDB API Key（填写后详情页可拉取剧照/ logo 渲染 Apple TV 式 hero）
                SettingRow(
                    label = "TMDB API Key",
                    value = if (tmdbApiKey.isEmpty()) "未设置" else "已设置",
                    onClick = { showTmdbApiKeyDialog = true },
                    modifier = Modifier.focusRequester(tmdbApiKeyFocusRequester)
                )
                SettingRow(
                    label = "M3U8 代理",
                    value = m3u8ProxyUrl.ifEmpty { "未设置" },
                    showDivider = false,
                    onClick = { showM3u8ProxyDialog = true },
                    modifier = Modifier.focusRequester(m3u8ProxyFocusRequester)
                )

                Spacer(modifier = Modifier.height(18.dp))

                // —— 播放 ——
                SectionLabel("播放")
                SettingRow(
                    label = "播放器",
                    value = playerType.ifEmpty { "ExoPlayer" },
                    onClick = { showPlayerTypeDialog = true },
                    modifier = Modifier.focusRequester(playerTypeFocusRequester)
                )
                SettingRow(
                    label = "解码",
                    value = decodeMode.ifEmpty { "硬解" },
                    onClick = { showDecodeModeDialog = true },
                    modifier = Modifier.focusRequester(decodeModeFocusRequester)
                )
                // 弹幕默认模式（点按循环）：关闭=完全不请求/不显示按键；手动=probe 但不自动选源；自动=自动选最佳源。
                SettingRow(
                    label = "弹幕",
                    value = when (danmakuMode) { "auto" -> "自动"; "manual" -> "手动"; else -> "关闭" },
                    onClick = {
                        val next = when (danmakuMode) { "off" -> "manual"; "manual" -> "auto"; else -> "off" }
                        danmakuMode = next
                        coroutineScope.launch { AppDataService.setDanmakuMode(next) }
                    },
                )
                // 弹幕源多选（进播放页并发 search，命中源进「弹幕源」chip）
                SettingRow(
                    label = "弹幕源",
                    value = "${enabledDanmakuSources.size} 个已启用",
                    showDivider = false,
                    onClick = { showDanmakuSourcesDialog = true },
                    modifier = Modifier.focusRequester(danmakuSourcesFocusRequester),
                )

                Spacer(modifier = Modifier.height(18.dp))

                AdSettings(visionConfigured = aiVisionBaseUrl.isNotBlank() && aiVisionApiKey.isNotBlank())

                Spacer(modifier = Modifier.height(18.dp))

                SectionLabel("源优选与 AI 接口")
                SettingRow(
                    label = "源纯净度优选",
                    value = if (purityCheckEnabled) "开启" else "关闭",
                    onClick = {
                        val next = !purityCheckEnabled
                        purityCheckEnabled = next
                        coroutineScope.launch { AppDataService.savePurityCheckEnabled(next) }
                    },
                )
                AdHint("源优选单独生效。配置 AI 后，测速时也可能发送低清截图，产生调用费用。")
                SettingRow(
                    label = "端侧黑边水印检测",
                    value = if (frameWatermarkCheckEnabled) "开启" else "关闭",
                    onClick = {
                        val next = !frameWatermarkCheckEnabled
                        frameWatermarkCheckEnabled = next
                        coroutineScope.launch { AppDataService.saveFrameWatermarkCheckEnabled(next) }
                    },
                )
                SettingRow(
                    label = "AI 视觉 API 地址",
                    value = aiVisionBaseUrl.ifEmpty { "未设置" },
                    onClick = { showAiVisionBaseUrlDialog = true },
                    modifier = Modifier.focusRequester(aiVisionBaseUrlFocusRequester),
                )
                SettingRow(
                    label = "AI 视觉 API Key",
                    value = if (aiVisionApiKey.isEmpty()) "未设置" else "已设置",
                    onClick = { showAiVisionApiKeyDialog = true },
                    modifier = Modifier.focusRequester(aiVisionApiKeyFocusRequester),
                )
                SettingRow(
                    label = "AI 视觉模型",
                    value = aiVisionModel.ifEmpty { "自动" },
                    onClick = { showAiVisionModelDialog = true },
                    modifier = Modifier.focusRequester(aiVisionModelFocusRequester),
                )
                SettingRow(
                    label = if (testingAiConnection) "测试 AI 连接中..." else "测试 AI 连接",
                    value = aiTestStatus.ifEmpty { "点击测试" },
                    showDivider = false,
                    onClick = {
                        if (testingAiConnection) return@SettingRow
                        testingAiConnection = true
                        aiTestStatus = "测试中..."
                        coroutineScope.launch {
                            val res = AiVisionService.testConnection()
                            testingAiConnection = false
                            aiTestStatus = if (res.success) "正常 · ${res.latencyMs}ms" else "失败"
                            com.aitv.app.ui.MoonToast.show(res.summary)
                        }
                    },
                )

                Spacer(modifier = Modifier.height(18.dp))

                // —— 缓存 ——
                SectionLabel("缓存")
                SettingRow(
                    label = "清空豆瓣缓存",
                    accent = RowAccent.Orange,
                    onClick = { showClearDoubanCacheDialog = true },
                    modifier = Modifier.focusRequester(clearDoubanCacheFocusRequester)
                )
                SettingRow(
                    label = "清空搜索缓存",
                    accent = RowAccent.Orange,
                    onClick = { showClearSearchCacheDialog = true },
                    modifier = Modifier.focusRequester(clearSearchCacheFocusRequester)
                )
                SettingRow(
                    label = "清空弹幕缓存",
                    accent = RowAccent.Orange,
                    showDivider = false,
                    onClick = { showClearDanmakuCacheDialog = true },
                    modifier = Modifier.focusRequester(clearDanmakuCacheFocusRequester)
                )

                Spacer(modifier = Modifier.height(18.dp))

                // —— 关于 ——
                SectionLabel("关于")
                SettingRow(
                    label = "GitHub 加速地址",
                    value = githubProxyUrl.ifEmpty { "未设置" },
                    onClick = { showGithubProxyDialog = true },
                    modifier = Modifier.focusRequester(githubProxyFocusRequester),
                )
                SettingRow(
                    label = "检查更新",
                    value = if (checkingUpdate) "检查中…" else null,
                    showDivider = false,
                    onClick = {
                        if (checkingUpdate) return@SettingRow
                        checkingUpdate = true
                        coroutineScope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { UpdateService.checkForUpdate(context) }
                            }
                            checkingUpdate = false
                            result.fold(
                                onSuccess = { info ->
                                    if (info != null) {
                                        manualUpdateInfo = info
                                        showManualUpdateDialog = true
                                    } else {
                                        com.aitv.app.ui.MoonToast.show("已是最新版本")
                                    }
                                },
                                onFailure = { com.aitv.app.ui.MoonToast.show("检查更新失败") },
                            )
                        }
                    },
                    modifier = Modifier.focusRequester(checkUpdateFocusRequester),
                )

                Spacer(modifier = Modifier.height(24.dp))
            }
        }

        Spacer(modifier = Modifier.height(48.dp))
    }

    // IP 选择弹框
    AnimatedSelectDialog(
        visible = showIpSelectDialog,
        onDismiss = { showIpSelectDialog = false },
        onClosed = { ipSettingFocusRequester.requestFocus() }
    ) { onClose ->
        IpSelectDialogContent(
            availableIps = availableIps,
            currentIp = selectedIp,
            onIpSelected = { ip ->
                selectedIp = ip
                onClose()
            },
            onDismiss = onClose
        )
    }

    // 豆瓣数据源选择弹框
    AnimatedSelectDialog(
        visible = showDoubanDataSourceDialog,
        onDismiss = { showDoubanDataSourceDialog = false },
        onClosed = { doubanDataSourceFocusRequester.requestFocus() }
    ) { onClose ->
        SourceSelectDialogContent(
            title = "选择豆瓣数据源",
            options = AppDataService.DoubanDataSource.entries.map { it.displayName },
            currentValue = doubanDataSource,
            onSelected = { displayName ->
                coroutineScope.launch {
                    AppDataService.saveDoubanDataSource(displayName)
                    doubanDataSource = displayName
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // 豆瓣图片源选择弹框
    AnimatedSelectDialog(
        visible = showDoubanImageSourceDialog,
        onDismiss = { showDoubanImageSourceDialog = false },
        onClosed = { doubanImageSourceFocusRequester.requestFocus() }
    ) { onClose ->
        SourceSelectDialogContent(
            title = "选择豆瓣图片源",
            // 纯单机版无服务端，固定过滤掉「服务器代理」选项
            options = AppDataService.DoubanImageSource.entries
                .filter { it != AppDataService.DoubanImageSource.SERVER_PROXY }
                .map { it.displayName },
            currentValue = doubanImageSource,
            onSelected = { displayName ->
                coroutineScope.launch {
                    AppDataService.saveDoubanImageSource(displayName)
                    doubanImageSource = displayName
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // Bangumi 数据源选择弹框
    AnimatedSelectDialog(
        visible = showBangumiDataSourceDialog,
        onDismiss = { showBangumiDataSourceDialog = false },
        onClosed = { bangumiDataSourceFocusRequester.requestFocus() }
    ) { onClose ->
        SourceSelectDialogContent(
            title = "选择 Bangumi 数据源",
            options = AppDataService.BangumiDataSource.entries.map { it.displayName },
            currentValue = bangumiDataSource,
            onSelected = { displayName ->
                coroutineScope.launch {
                    AppDataService.saveBangumiDataSource(displayName)
                    bangumiDataSource = displayName
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // Bangumi 图片源选择弹框（本地模式过滤「服务器代理」）
    AnimatedSelectDialog(
        visible = showBangumiImageSourceDialog,
        onDismiss = { showBangumiImageSourceDialog = false },
        onClosed = { bangumiImageSourceFocusRequester.requestFocus() }
    ) { onClose ->
        SourceSelectDialogContent(
            title = "选择 Bangumi 图片源",
            options = AppDataService.BangumiImageSource.entries
                .filter { it != AppDataService.BangumiImageSource.SERVER_PROXY }
                .map { it.displayName },
            currentValue = bangumiImageSource,
            onSelected = { displayName ->
                coroutineScope.launch {
                    AppDataService.saveBangumiImageSource(displayName)
                    bangumiImageSource = displayName
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // 播放器选择弹框
    AnimatedSelectDialog(
        visible = showPlayerTypeDialog,
        onDismiss = { showPlayerTypeDialog = false },
        onClosed = { playerTypeFocusRequester.requestFocus() }
    ) { onClose ->
        SourceSelectDialogContent(
            title = "选择播放器",
            options = if (mpvSupported)
                AppDataService.PlayerType.entries.map { it.displayName }
            else listOf(AppDataService.PlayerType.EXOPLAYER.displayName),
            currentValue = playerType,
            onSelected = { displayName ->
                coroutineScope.launch {
                    AppDataService.savePlayerType(displayName)
                    playerType = displayName
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // 解码方式选择弹框
    AnimatedSelectDialog(
        visible = showDecodeModeDialog,
        onDismiss = { showDecodeModeDialog = false },
        onClosed = { decodeModeFocusRequester.requestFocus() }
    ) { onClose ->
        SourceSelectDialogContent(
            title = "选择解码方式",
            options = AppDataService.DecodeMode.entries.map { it.displayName },
            currentValue = decodeMode,
            onSelected = { displayName ->
                coroutineScope.launch {
                    AppDataService.saveDecodeMode(displayName)
                    decodeMode = displayName
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // 弹幕源多选弹框
    AnimatedSelectDialog(
        visible = showDanmakuSourcesDialog,
        onDismiss = { showDanmakuSourcesDialog = false },
        onClosed = { danmakuSourcesFocusRequester.requestFocus() }
    ) { _ ->
        DanmakuSourceSelectDialogContent(
            enabled = enabledDanmakuSources,
            onToggle = { key ->
                val on = key !in enabledDanmakuSources
                enabledDanmakuSources = enabledDanmakuSources.toMutableSet()
                    .apply { if (on) add(key) else remove(key) }
                coroutineScope.launch { AppDataService.setDanmakuSourceEnabled(key, on) }
            },
        )
    }

    // TMDB API Key 输入弹框
    AnimatedSelectDialog(
        visible = showTmdbApiKeyDialog,
        onDismiss = { showTmdbApiKeyDialog = false },
        onClosed = { tmdbApiKeyFocusRequester.requestFocus() }
    ) { onClose ->
        TextInputDialogContent(
            title = "TMDB API Key",
            placeholder = "请输入 TMDB API Key",
            initialValue = tmdbApiKey,
            onConfirm = { value ->
                coroutineScope.launch {
                    AppDataService.saveTmdbApiKey(value)
                    tmdbApiKey = value
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // M3U8 代理输入弹框
    AnimatedSelectDialog(
        visible = showM3u8ProxyDialog,
        onDismiss = { showM3u8ProxyDialog = false },
        onClosed = { m3u8ProxyFocusRequester.requestFocus() }
    ) { onClose ->
        TextInputDialogContent(
            title = "M3U8 代理",
            placeholder = "请输入 M3U8 代理地址",
            initialValue = m3u8ProxyUrl,
            onConfirm = { value ->
                coroutineScope.launch {
                    AppDataService.saveM3u8ProxyUrl(value)
                    m3u8ProxyUrl = value
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // GitHub 加速地址输入弹框
    AnimatedSelectDialog(
        visible = showGithubProxyDialog,
        onDismiss = { showGithubProxyDialog = false },
        onClosed = { runCatching { githubProxyFocusRequester.requestFocus() } }
    ) { onClose ->
        TextInputDialogContent(
            title = "GitHub 加速地址",
            placeholder = "留空直连，例如 https://gh.example.com",
            initialValue = githubProxyUrl,
            onConfirm = { value ->
                val clean = value.trim().trimEnd('/')
                coroutineScope.launch {
                    AppDataService.saveGithubProxyUrl(clean)
                    githubProxyUrl = clean
                }
                onClose()
            },
            onDismiss = onClose
        )
    }

    // AI 视觉 API 地址输入弹框
    AnimatedSelectDialog(
        visible = showAiVisionBaseUrlDialog,
        onDismiss = { showAiVisionBaseUrlDialog = false },
        onClosed = { runCatching { aiVisionBaseUrlFocusRequester.requestFocus() } },
    ) { onClose ->
        TextInputDialogContent(
            title = "AI 视觉 API 地址",
            placeholder = "https://generativelanguage.googleapis.com 或 OpenAI /v1",
            initialValue = aiVisionBaseUrl,
            onConfirm = { value ->
                val clean = value.trim()
                coroutineScope.launch {
                    AppDataService.saveAiVisionBaseUrl(clean)
                    aiVisionBaseUrl = clean
                    aiTestStatus = ""
                }
                onClose()
            },
            onDismiss = onClose,
        )
    }

    // AI 视觉 API Key 输入弹框
    AnimatedSelectDialog(
        visible = showAiVisionApiKeyDialog,
        onDismiss = { showAiVisionApiKeyDialog = false },
        onClosed = { runCatching { aiVisionApiKeyFocusRequester.requestFocus() } },
    ) { onClose ->
        TextInputDialogContent(
            title = "AI 视觉 API Key",
            placeholder = "请输入 API Key（留空即禁用云端 AI）",
            initialValue = aiVisionApiKey,
            onConfirm = { value ->
                val clean = value.trim()
                coroutineScope.launch {
                    AppDataService.saveAiVisionApiKey(clean)
                    aiVisionApiKey = clean
                    aiTestStatus = ""
                }
                onClose()
            },
            onDismiss = onClose,
        )
    }

    // AI 视觉模型输入弹框
    AnimatedSelectDialog(
        visible = showAiVisionModelDialog,
        onDismiss = { showAiVisionModelDialog = false },
        onClosed = { runCatching { aiVisionModelFocusRequester.requestFocus() } },
    ) { onClose ->
        TextInputDialogContent(
            title = "AI 视觉模型",
            placeholder = "如 gemini-decision-1 / gemini-2.5-flash / gpt-4o-mini",
            initialValue = aiVisionModel,
            onConfirm = { value ->
                val clean = value.trim()
                coroutineScope.launch {
                    AppDataService.saveAiVisionModel(clean)
                    aiVisionModel = clean
                    aiTestStatus = ""
                }
                onClose()
            },
            onDismiss = onClose,
        )
    }

    // 清空豆瓣缓存确认弹框
    AnimatedSelectDialog(
        visible = showClearDoubanCacheDialog,
        onDismiss = { showClearDoubanCacheDialog = false },
        onClosed = { clearDoubanCacheFocusRequester.requestFocus() }
    ) { onClose ->
        ConfirmDialogContent(
            title = "清空豆瓣缓存",
            message = "确定要清空所有豆瓣缓存数据吗？",
            onConfirm = {
                coroutineScope.launch {
                    doubanCacheService.clearAll()
                    com.aitv.app.ui.MoonToast.show("豆瓣缓存已清空")
                }
                onClose()
            },
            onDismiss = onClose,
            confirmText = "清空",
            confirmDestructive = true,
            focusConfirm = false,
        )
    }

    // 清空搜索缓存确认弹框
    AnimatedSelectDialog(
        visible = showClearSearchCacheDialog,
        onDismiss = { showClearSearchCacheDialog = false },
        onClosed = { clearSearchCacheFocusRequester.requestFocus() }
    ) { onClose ->
        ConfirmDialogContent(
            title = "清空搜索缓存",
            message = "确定要清空所有搜索缓存数据吗？",
            onConfirm = {
                coroutineScope.launch {
                    SearchCacheService.clearCache()
                    com.aitv.app.ui.MoonToast.show("搜索缓存已清空")
                }
                onClose()
            },
            onDismiss = onClose,
            confirmText = "清空",
            confirmDestructive = true,
            focusConfirm = false,
        )
    }

    // 清空弹幕缓存确认弹框
    AnimatedSelectDialog(
        visible = showClearDanmakuCacheDialog,
        onDismiss = { showClearDanmakuCacheDialog = false },
        onClosed = { clearDanmakuCacheFocusRequester.requestFocus() }
    ) { onClose ->
        ConfirmDialogContent(
            title = "清空弹幕缓存",
            message = "确定要清空所有弹幕缓存数据吗？",
            onConfirm = {
                coroutineScope.launch {
                    com.aitv.app.service.DanmakuService.clearCache(context)
                    com.aitv.app.ui.MoonToast.show("弹幕缓存已清空")
                }
                onClose()
            },
            onDismiss = onClose,
            confirmText = "清空",
            confirmDestructive = true,
            focusConfirm = false,
        )
    }

    // 订阅管理弹框
    SubscriptionManagerDialog(
        visible = showSubscriptionManagerDialog,
        onDismiss = { showSubscriptionManagerDialog = false },
        onClosed = { runCatching { subscriptionManagerFocusRequester.requestFocus() } },
        onSubscriptionsChanged = { subscriptions = it },
    )

    // 手动检查更新弹框
    manualUpdateInfo?.let { info ->
        com.aitv.app.screen.UpdateDialog(
            info = info,
            visible = showManualUpdateDialog,
            onDismiss = { showManualUpdateDialog = false },
            onPostpone = {
                AppDataService.setUpdatePostponedUntilSync(
                    System.currentTimeMillis() + com.aitv.app.service.UpdateLogic.COOLDOWN_MILLIS,
                )
            },
            onSkip = { AppDataService.setSkippedVersionSync(info.version) },
        )
    }
}

@Composable
private fun AdSettings(visionConfigured: Boolean) {
    var enabled by remember { mutableStateOf(AppDataService.isAutoSkipAdEnabledSync()) }
    var smart by remember { mutableStateOf(AppDataService.isSmartAdBufferEnabledSync()) }
    var fingerprints by remember { mutableStateOf(AppDataService.isAdFingerprintEnabledSync()) }
    var vision by remember { mutableStateOf(AppDataService.isAdVisionEnabledSync()) }
    var playbackVision by remember { mutableStateOf(AppDataService.isPlaybackAdVisionEnabledSync()) }
    var prefetch by remember { mutableStateOf(AppDataService.isAdPrefetchEnabledSync()) }
    var advanced by remember { mutableStateOf(false) }

    SectionLabel("AI 去广告优选")
    SettingRow(
        label = "智能去广告",
        value = if (enabled) "开启" else "关闭",
        onClick = {
            enabled = !enabled
            AppDataService.saveAutoSkipAdEnabled(enabled)
        },
    )
    if (enabled) {
        SettingRow(
            label = "智能缓冲",
            value = when {
                !smart -> "兼容模式"
                !fingerprints -> "自动 · 仅缓冲"
                else -> "自动"
            },
            onClick = {
                smart = !smart
                AppDataService.saveSmartAdBufferEnabled(smart)
            },
        )
        SettingRow(
            label = "本地指纹学习",
            value = if (fingerprints) "开启" else "关闭",
            onClick = {
                fingerprints = !fingerprints
                AppDataService.saveAdFingerprintEnabled(fingerprints)
            },
        )
        SettingRow(
            label = "AI 辅助识别",
            value = when {
                !vision -> "关闭"
                !visionConfigured -> "待配置接口"
                smart && fingerprints && playbackVision -> "开启 · 含播放中复核"
                else -> "开启"
            },
            onClick = {
                vision = !vision
                AppDataService.saveAdVisionEnabled(vision)
            },
        )
        SettingRow(
            label = "下一集预加载",
            value = if (prefetch) "开启" else "关闭",
            onClick = {
                prefetch = !prefetch
                AppDataService.saveAdPrefetchEnabled(prefetch)
            },
        )
        AdHint(when {
            !smart -> "兼容模式只在起播前过滤广告，不使用共享切片缓存。"
            !fingerprints -> "已开启临时缓冲。开启本地指纹学习后，可在播放中识别并跳过广告。"
            else -> "支持的点播 M3U8 会边缓存边识别。遇到未跳过的广告，按 ↓ 选「这是广告」让本机学习。误标可在「恢复原片」中纠错。"
        })
        if (vision) {
            AdHint(when {
                !visionConfigured -> "可在下方填写 AI 视觉 API 地址和 Key。配置后可发送低清截图辅助识别，可能产生费用。"
                smart && fingerprints && playbackVision -> "播放中复核、下一集预加载和兼容模式可向 AI 接口发送疑似广告的低清截图，可能产生费用。"
                else -> "兼容模式和下一集预加载可向 AI 接口发送疑似广告的低清截图，可能产生费用。播放中复核可在高级设置中开启。"
            })
        }
    }
    // 关闭总开关仍可管理已有数据。展开和收起只改变下方的行，保留当前遥控器焦点。
    SettingRow(
        label = "去广告高级设置",
        value = if (advanced) "收起" else "展开",
        showDivider = advanced,
        onClick = { advanced = !advanced },
    )
    if (advanced) {
        var learnRules by remember { mutableStateOf(AppDataService.isAdRuleLearningEnabledSync()) }
        if (enabled) {
            if (smart) {
                BufferOptionRow(
                    "目标缓冲时长", "秒", AppDataService.smartBufferSecondsOptions,
                    AppDataService::smartBufferSecondsSync, AppDataService::saveSmartBufferSeconds,
                )
                BufferOptionRow(
                    "单集缓存上限", "MiB", AppDataService.smartBufferMiBOptions,
                    AppDataService::smartBufferMiBSync, AppDataService::saveSmartBufferMiB,
                )
            }
            val unavailable = when {
                !smart -> "需使用自动缓冲"
                !fingerprints -> "需开启本地指纹学习"
                !vision -> "需开启 AI 辅助识别"
                !visionConfigured -> "需配置 AI 接口"
                else -> null
            }
            if (unavailable == null) {
                AdHint("播放中默认在本机识别。开启 AI 复核将发送疑似广告的低清截图，可能产生费用。预热和播放中复核每集合计最多调用 ${AdReview.MAX_CHECKS} 次。")
            }
            SettingRow(
                label = "播放中 AI 复核",
                value = when {
                    unavailable != null && playbackVision -> "已暂停 · $unavailable"
                    unavailable != null -> unavailable
                    playbackVision -> "开启"
                    else -> "关闭"
                },
                onClick = {
                    if (unavailable != null && !playbackVision) {
                        com.aitv.app.ui.MoonToast.show(unavailable)
                        return@SettingRow
                    }
                    playbackVision = !playbackVision
                    AppDataService.savePlaybackAdVisionEnabled(playbackVision)
                },
            )
            var probe by remember { mutableStateOf(AppDataService.isHiddenAdProbeEnabledSync()) }
            SettingRow(
                label = "隐藏广告抽查",
                value = when {
                    !probe -> "关闭"
                    smart && !fingerprints -> "需开启本地指纹学习"
                    !fingerprints && !(vision && visionConfigured) -> "需本地指纹或 AI"
                    else -> "开启"
                },
                onClick = {
                    probe = !probe
                    AppDataService.saveHiddenAdProbeEnabled(probe)
                },
            )
            SettingRow(
                label = "自动规则学习",
                value = when {
                    !learnRules -> "关闭"
                    !fingerprints -> "需开启本地指纹学习"
                    else -> "开启"
                },
                onClick = {
                    learnRules = !learnRules
                    AppDataService.saveAdRuleLearningEnabled(learnRules)
                },
            )
        }
        AdLibrarySettings(learningActive = enabled && fingerprints && learnRules)
    }
}

@Composable
private fun AdHint(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = Color.LightGray,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun BufferOptionRow(
    label: String,
    unit: String,
    options: List<Int>,
    read: () -> Int,
    save: (Int) -> Unit,
) {
    var choice by remember { mutableIntStateOf(read()) }
    SettingRow(
        label = label,
        value = "$choice $unit",
        onClick = {
            choice = options[(options.indexOf(choice) + 1) % options.size]
            save(choice)
        },
    )
}

@Composable
private fun AdLibrarySettings(learningActive: Boolean) {
    val coroutineScope = rememberCoroutineScope()
    var fingerprintCount by remember { mutableIntStateOf(0) }
    var breakCount by remember { mutableIntStateOf(0) }
    var adRules by remember { mutableStateOf<List<AdRuleLibrary.Row>>(emptyList()) }
    var adLibraryRefresh by remember { mutableIntStateOf(0) }
    var showAdRules by remember { mutableStateOf(false) }
    var showClearAdsDialog by remember { mutableStateOf(false) }
    var clearRulesOnly by remember { mutableStateOf(false) }
    val adRulesFocus = remember { FocusRequester() }
    val clearRulesFocus = remember { FocusRequester() }
    val clearFingerprintsFocus = remember { FocusRequester() }
    LaunchedEffect(adLibraryRefresh) {
        val (clips, groups, rules) = withContext(Dispatchers.IO) {
            val rows = AdFingerprintStore.rules.rows().sortedByDescending { it.state == AdRuleLibrary.State.ACTIVE }
            Triple(AdFingerprintStore.count(), AdFingerprintStore.breakCount(), rows)
        }
        fingerprintCount = clips
        breakCount = groups
        adRules = rules
    }

    SettingRow(
        label = "查看自动规则",
        value = if (learningActive) {
            "共 ${adRules.size} 条 · 已生效 ${adRules.count { it.state == AdRuleLibrary.State.ACTIVE }} 条"
        } else "共 ${adRules.size} 条 · 已暂停",
        onClick = {
            adLibraryRefresh++
            showAdRules = true
        },
        modifier = Modifier.focusRequester(adRulesFocus),
    )
    SettingRow(
        label = "清空自动规则",
        accent = RowAccent.Orange,
        onClick = {
            clearRulesOnly = true
            showClearAdsDialog = true
        },
        modifier = Modifier.focusRequester(clearRulesFocus),
    )
    SettingRow(
        label = "清空本地广告指纹库",
        value = "已确认 $fingerprintCount 片 · 候选 $breakCount 组",
        showDivider = false,
        accent = RowAccent.Orange,
        onClick = {
            clearRulesOnly = false
            showClearAdsDialog = true
        },
        modifier = Modifier.focusRequester(clearFingerprintsFocus),
    )

    AnimatedSelectDialog(
        visible = showAdRules,
        onDismiss = { showAdRules = false },
        onClosed = { adRulesFocus.requestFocus() },
    ) { onClose ->
        AdRuleDialogContent(adRules, learningActive, onClose)
    }

    AnimatedSelectDialog(
        visible = showClearAdsDialog,
        onDismiss = { showClearAdsDialog = false },
        onClosed = { (if (clearRulesOnly) clearRulesFocus else clearFingerprintsFocus).requestFocus() },
    ) { onClose ->
        val rulesOnly = clearRulesOnly
        val name = if (rulesOnly) "自动规则" else "本地广告指纹库"
        ConfirmDialogContent(
            title = "清空$name",
            message = if (rulesOnly) {
                "将清空自动规则、正片目录摘要和纠错记录，保留广告指纹和跨片候选记录。确定清空吗？"
            } else {
                "将清空广告指纹、跨片候选记录、自动规则、正片目录摘要和纠错记录。确定清空吗？"
            },
            onConfirm = {
                coroutineScope.launch {
                    if (rulesOnly) AdSkipService.clearLearnedRules() else AdSkipService.clearFingerprints()
                    adLibraryRefresh++
                    com.aitv.app.ui.MoonToast.show("${name}已清空")
                }
                onClose()
            },
            onDismiss = onClose,
            confirmText = "清空",
            confirmDestructive = true,
            focusConfirm = false,
        )
    }
}

@Composable
private fun AdRuleDialogContent(
    rules: List<AdRuleLibrary.Row>,
    learningActive: Boolean,
    onClose: () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(100)
        closeFocus.requestFocus()
    }
    val states = mapOf(
        AdRuleLibrary.State.ACTIVE to if (learningActive) "已生效" else "已暂停",
        AdRuleLibrary.State.VERIFYING to "待验证",
        AdRuleLibrary.State.OBSERVING to "观察中",
        AdRuleLibrary.State.DISABLED to "已停用",
    )
    val summary = states.entries.joinToString(" · ") { (state, label) ->
        "$label ${rules.count { it.state == state }}"
    }
    Column(
        modifier = Modifier
            .width(560.dp)
            .heightIn(max = 440.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("本地自动规则 · ${rules.size} 条", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TextDefault)
                Text(summary, fontSize = 13.sp, color = Color.LightGray)
            }
            DialogButton("关闭", onClose, Modifier.width(90.dp).focusRequester(closeFocus))
        }
        Text(
            text = if (learningActive) {
                "在 ${AdRuleLibrary.VERIFYING_WORKS} 部影片中出现后进入待验证。至少在 ${AdRuleLibrary.ACTIVE_WORKS} 部影片中" +
                    "独立确认 ${AdRuleLibrary.ACTIVE_CONFIRMATIONS} 段不同的插播才会生效。识别到正片或收到误删反馈会停用相关规则。"
            } else "学习和应用规则已暂停。请同时开启智能去广告、本地指纹学习和自动规则学习。",
            fontSize = 13.sp,
            color = Color.LightGray,
        )
        if (rules.isEmpty()) {
            Text("暂无自动规则", fontSize = 14.sp, color = TextDefault)
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(rules, key = { it.rule }) { row ->
                    var focused by remember { mutableStateOf(false) }
                    val color = if (focused) TextFocused else TextDefault
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (focused) ItemBgFocused else ItemBgDefault, RoundedCornerShape(8.dp))
                            .onFocusChanged { focused = it.isFocused }
                            .focusable()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("#${row.rule.take(8)}", fontSize = 14.sp, color = color)
                        Text(states.getValue(row.state), fontSize = 14.sp, color = color)
                        Text("观察 ${row.works} 部", fontSize = 14.sp, color = color)
                        Text("已确认 ${row.confirmations} 段", fontSize = 14.sp, color = color)
                    }
                }
            }
        }
        Text(
            "学习记录仅保存在本机，${AdRuleLibrary.TTL_DAYS} 天后过期。可在「去广告高级设置」中清空规则及纠错记录。",
            fontSize = 12.sp,
            color = Color.LightGray,
        )
    }
}

/**
 * IP 选择弹框内容
 */
@Composable
private fun IpSelectDialogContent(
    availableIps: List<String>,
    currentIp: String,
    onIpSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val firstItemFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(100)
        firstItemFocusRequester.requestFocus()
    }

    Column(
        modifier = Modifier
            .width(400.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "选择二维码 IP",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = TextDefault
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = "选择用于生成遥控器二维码的 IP 地址",
            fontSize = 12.sp,
            color = TextGray
        )

        Spacer(modifier = Modifier.height(20.dp))

        availableIps.forEachIndexed { index, ip ->
            IpSelectItem(
                ip = ip,
                isSelected = currentIp == ip,
                onClick = { onIpSelected(ip) },
                modifier = if (index == 0) Modifier.focusRequester(firstItemFocusRequester) else Modifier
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (availableIps.isEmpty()) {
            Text(
                text = "未检测到可用的网络接口",
                fontSize = 12.sp,
                color = TextGray
            )
        }
    }
}

/**
 * 通用源选择弹框内容
 */
@Composable
private fun DanmakuSourceSelectDialogContent(
    enabled: Set<String>,
    onToggle: (String) -> Unit,
) {
    val firstItemFocusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(100)
        runCatching { firstItemFocusRequester.requestFocus() }
    }
    Column(
        modifier = Modifier
            .width(450.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = "弹幕源", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = TextDefault)
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "进播放页并发搜索，命中源进「弹幕源」切换；一次只渲染一个源",
            fontSize = 12.sp,
            color = TextDefault.copy(alpha = 0.5f),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            com.aitv.app.service.danmaku.DanmakuSources.ALL.forEachIndexed { index, def ->
                SourceSelectItem(
                    text = def.display,
                    isSelected = def.key in enabled,
                    onClick = { onToggle(def.key) },
                    modifier = if (index == 0) Modifier.focusRequester(firstItemFocusRequester) else Modifier
                )
                if (index < com.aitv.app.service.danmaku.DanmakuSources.ALL.lastIndex) {
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }
        }
    }
}

@Composable
private fun SourceSelectDialogContent(
    title: String,
    options: List<String>,
    currentValue: String,
    onSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val firstItemFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(100)
        firstItemFocusRequester.requestFocus()
    }

    Column(
        modifier = Modifier
            .width(450.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = title,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = TextDefault
        )

        Spacer(modifier = Modifier.height(20.dp))

        options.forEachIndexed { index, option ->
            SourceSelectItem(
                text = option,
                isSelected = currentValue == option,
                onClick = { onSelected(option) },
                modifier = if (index == 0) Modifier.focusRequester(firstItemFocusRequester) else Modifier
            )
            if (index < options.lastIndex) {
                Spacer(modifier = Modifier.height(10.dp))
            }
        }
    }
}

/**
 * 文本输入弹框内容
 */
@Composable
private fun TextInputDialogContent(
    title: String,
    placeholder: String,
    initialValue: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var inputValue by remember { mutableStateOf(initialValue) }
    val confirmButtonFocusRequester = remember { FocusRequester() }
    var fieldFocused by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        delay(100)
        confirmButtonFocusRequester.requestFocus()
    }

    // 弹框是独立 Dialog 窗口，输入框无法被 Activity.currentFocus 命中、收不到网络遥控的 commitText。
    // 展示期间注册文本接收器，网络遥控文本直接写入本地状态（与 commitText 在光标处插入同义的追加）；
    // 弹框销毁即注销，主窗口输入框（登录页）不受影响。
    DisposableEffect(Unit) {
        com.aitv.app.RemoteTextSink.sink = { incoming -> inputValue += incoming }
        onDispose { com.aitv.app.RemoteTextSink.sink = null }
    }

    // IME 重弹死循环修复：弹框是独立窗口，输入框聚焦时弹 IME（另一个窗口）会抢走窗口焦点；
    // 收起键盘后弹框窗口重获焦点，Compose 默认把焦点还给输入框 → IME 又弹出 → 死循环。
    // 监听 IME 由「显示→隐藏」，若此刻输入框仍聚焦（含遥控 BACK 收键盘的路径），主动把焦点
    // 移到确认按钮：输入框失焦后既不会触发回弹，焦点也仍留在弹框内、不丢落点。
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    val imeVisible = imeBottom > 0
    LaunchedEffect(imeVisible) {
        if (!imeVisible && fieldFocused) {
            try { confirmButtonFocusRequester.requestFocus() } catch (_: Exception) {}
        }
    }

    Column(
        modifier = Modifier
            .width(450.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = title,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = TextDefault
        )

        Spacer(modifier = Modifier.height(20.dp))

        // 输入框
        BasicTextField(
            value = inputValue,
            onValueChange = { inputValue = it },
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { fieldFocused = it.isFocused }
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF2A2A2A))
                .border(1.dp, Color(0xFF444444), RoundedCornerShape(12.dp))
                .padding(horizontal = 16.dp, vertical = 14.dp),
            textStyle = TextStyle(
                color = TextDefault,
                fontSize = 14.sp
            ),
            cursorBrush = SolidColor(Color.White),
            singleLine = true,
            // 软键盘「完成」=确认动作：完成时把焦点移到确认按钮 → 输入框失焦、IME 关闭且不回弹
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                try { confirmButtonFocusRequester.requestFocus() } catch (_: Exception) {}
            }),
            decorationBox = { innerTextField ->
                Box {
                    if (inputValue.isEmpty()) {
                        Text(
                            text = placeholder,
                            color = TextGray,
                            fontSize = 14.sp
                        )
                    }
                    innerTextField()
                }
            }
        )

        Spacer(modifier = Modifier.height(24.dp))

        // 按钮行
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 取消按钮
            DialogButton(
                text = "取消",
                onClick = onDismiss,
                modifier = Modifier.weight(1f)
            )

            // 确认按钮
            DialogButton(
                text = "确认",
                onClick = { onConfirm(inputValue) },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(confirmButtonFocusRequester),
                isPrimary = true
            )
        }
    }
}


/**
 * 分组标题：安静的灰色小字标，作为 tvOS 风格分组的分隔。
 */
@Composable
private fun SourceSelectItem(
    text: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var isFocused by remember { mutableStateOf(false) }

    val textColor = if (isFocused) TextFocused else TextDefault

    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { isFocused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(12.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = ItemBgDefault,
            focusedContainerColor = ItemBgFocused
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = text,
                fontSize = 14.sp,
                color = textColor
            )
            if (isSelected) {
                Text(
                    text = "✓",
                    fontSize = 16.sp,
                    color = if (isFocused) TextFocused else TextDefault
                )
            }
        }
    }
}

/**
 * IP 选择项
 */
@Composable
private fun IpSelectItem(
    ip: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var isFocused by remember { mutableStateOf(false) }

    val textColor = if (isFocused) TextFocused else TextDefault

    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { isFocused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(12.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = ItemBgDefault,
            focusedContainerColor = ItemBgFocused
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = ip,
                fontSize = 14.sp,
                color = textColor
            )
            if (isSelected) {
                Text(
                    text = "✓",
                    fontSize = 16.sp,
                    color = if (isFocused) TextFocused else TextDefault
                )
            }
        }
    }
}

/**
 * 遥控器二维码组件
 */
@Composable
private fun RemoteControlQrCode(
    selectedIp: String,
    modifier: Modifier = Modifier
) {
    var qrBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var remoteUrl by remember { mutableStateOf("") }
    var serverError by remember { mutableStateOf<String?>(null) }
    
    // 当 selectedIp 变化时确认遥控服务已启动并重新生成二维码
    LaunchedEffect(selectedIp) {
        withContext(Dispatchers.IO) {
            val started = RemoteControlServer.ensureStarted()
            if (!started) {
                serverError = RemoteControlServer.getLastError() ?: "端口绑定失败"
                remoteUrl = ""
                qrBitmap = null
                return@withContext
            }
            serverError = null
            val ip = selectedIp.ifEmpty { getPreferredIpAddress() }
            val port = RemoteControlServer.getPort()
            if (ip != null) {
                val url = "http://$ip:$port/remote_control"
                remoteUrl = url
                try {
                    val qrBytes = QRCode.ofSquares()
                        .build(url)
                        .renderToBytes()
                    qrBitmap = BitmapFactory.decodeByteArray(qrBytes, 0, qrBytes.size)
                } catch (_: Exception) {}
            } else {
                serverError = "未获取到局域网 IP"
                remoteUrl = ""
                qrBitmap = null
            }
        }
    }
    
    Column(
        modifier = modifier.padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        // verticalArrangement = Arrangement.Center
    ) { 
        Spacer(modifier = Modifier.height(48.dp))

        // 标题
        Text(
            text = "Web 遥控器",
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = TextDefault
        )

        Spacer(modifier = Modifier.height(16.dp))
        
        qrBitmap?.let { bitmap ->
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "遥控器二维码",
                modifier = Modifier
                    .size(240.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFFE8E8E8))
                    .padding(8.dp)
            )
        } ?: Box(
            modifier = Modifier
                .size(240.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(ItemBgDefault)
                .padding(16.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = serverError?.let { "遥控服务启动失败：\n$it" } ?: "生成中...",
                fontSize = 12.sp,
                color = if (serverError != null) Color(0xFFFF6B6B) else TextGray
            )
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        if (remoteUrl.isNotEmpty()) {
            Text(
                text = "同局域网下浏览器打开：$remoteUrl",
                fontSize = 13.sp,
                color = TextGray
            )
            
            Spacer(modifier = Modifier.height(6.dp))
            
            Text(
                text = "若 IP 非本机 IP，可在右侧选项调整",
                fontSize = 13.sp,
                color = TextGray.copy(alpha = 0.7f)
            )
        }

        Spacer(modifier = Modifier.height(32.dp))

        VersionColophon()
    }
}

/**
 * 版本落款
 * 安静的品牌落款：细分隔线 + 绿色品牌点 + 字距拉开的字标 + 绿色版本号。
 * 不可聚焦、不参与 D-pad，仅作品牌与版本展示。版本号取自 PackageManager（不依赖 BuildConfig）。
 */
@Composable
private fun VersionColophon(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }
    if (versionName.isEmpty()) return

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 细分隔线（与玻璃拟态层同一 0.08 透明度白）
        Box(
            modifier = Modifier
                .width(40.dp)
                .height(1.dp)
                .background(Color.White.copy(alpha = 0.08f))
        )

        Spacer(modifier = Modifier.height(14.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 绿色品牌点（唯一点缀色）
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF4CAF50))
            )
            Text(
                text = "AiTV",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 2.sp,
                color = TextGray
            )
            Text(
                text = "v$versionName",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = Color(0xFF4CAF50).copy(alpha = 0.9f)
            )
        }
    }
}

/**
 * 分组标题：安静的灰色小字标，作为 tvOS 风格分组的分隔。
 */
@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        color = TextGray.copy(alpha = 0.9f),
        modifier = Modifier.padding(start = 16.dp, bottom = 6.dp)
    )
}

/**
 * 设置行的强调色：默认 / 橙（缓存）/ 红（退出登录）。
 */
private enum class RowAccent { Default, Orange, Red }

/**
 * tvOS 风格设置行
 * 无胶囊背景、紧凑高度（约为原胶囊的一半），靠 hairline 分隔线分组；
 * 聚焦时整行填充（默认白底深字，强调色行填充对应色 + 白字），不缩放，像干净的列表高亮。
 */
@Composable
private fun SettingRow(
    label: String,
    value: String? = null,
    accent: RowAccent = RowAccent.Default,
    focusable: Boolean = true,
    showDivider: Boolean = true,
    onClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    // 不可聚焦：纯展示行
    if (!focusable) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = label,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = TextDefault
                )
                if (value != null) {
                    Text(
                        text = value,
                        fontSize = 13.sp,
                        color = TextGray,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 240.dp)
                    )
                }
            }
            if (showDivider) RowDivider()
        }
        return
    }

    var isFocused by remember { mutableStateOf(false) }

    val idleLabelColor = when (accent) {
        RowAccent.Default -> TextDefault
        RowAccent.Orange -> Color(0xFFF39C12)
        RowAccent.Red -> Color(0xFFE74C3C)
    }
    val focusFill = when (accent) {
        RowAccent.Default -> ItemBgFocused
        RowAccent.Orange -> CacheButtonBgFocused
        RowAccent.Red -> LogoutButtonBgFocused
    }
    val focusTextColor = if (accent == RowAccent.Default) TextFocused else Color.White

    val labelColor = if (isFocused) focusTextColor else idleLabelColor
    val valueColor = if (isFocused) focusTextColor else TextGray

    Column {
        Surface(
            onClick = onClick,
            modifier = modifier
                .fillMaxWidth()
                .onFocusChanged { isFocused = it.isFocused }
                .onKeyEvent { event ->
                    // 拦截左右方向键，阻止焦点移动
                    event.key == Key.DirectionLeft || event.key == Key.DirectionRight
                },
            shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(10.dp)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Color.Transparent,
                focusedContainerColor = focusFill
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = label,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = labelColor
                )
                if (value != null) {
                    Text(
                        text = value,
                        fontSize = 13.sp,
                        color = valueColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 240.dp)
                    )
                }
            }
        }
        // 聚焦行隐藏自身底部分隔线，避免与白色填充叠在一起；高度保持 1dp 不抖动
        if (showDivider) RowDivider(visible = !isFocused)
    }
}

/**
 * 行间 hairline 分隔线（与玻璃拟态层同源的低透明度白），左右内缩与行内容对齐。
 */
@Composable
private fun RowDivider(visible: Boolean = true) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(1.dp)
            .background(if (visible) Color.White.copy(alpha = 0.07f) else Color.Transparent)
    )
}


@Preview(device = Devices.TV_1080p)
@Composable
fun SettingsTabPreview() {
    SettingsTab()
}
