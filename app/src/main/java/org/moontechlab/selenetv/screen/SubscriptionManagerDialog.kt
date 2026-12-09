package org.moontechlab.selenetv.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.moontechlab.selenetv.RemoteTextSink
import org.moontechlab.selenetv.data.local.LocalStore
import org.moontechlab.selenetv.model.SubscriptionItem
import org.moontechlab.selenetv.service.SubscriptionService
import org.moontechlab.selenetv.ui.AnimatedSelectDialog
import org.moontechlab.selenetv.ui.ConfirmDialogContent
import org.moontechlab.selenetv.ui.DialogButton
import org.moontechlab.selenetv.ui.MoonToast

private val AccentGreen = Color(0xFF4CAF50)
private val ErrorRed = Color(0xFFE74C3C)
private val TextPrimary = Color.White
private val TextFocused = Color(0xFF0A0A0A)
private val TextSecondary = Color(0xFF888888)
private val SurfaceDefault = Color(0x14FFFFFF)

private sealed interface ManagerOverlay {
    data object None : ManagerOverlay
    data class AddEdit(val editing: SubscriptionItem? = null) : ManagerOverlay
    data class Actions(val item: SubscriptionItem) : ManagerOverlay
    data class ConfirmDelete(val item: SubscriptionItem) : ManagerOverlay
}

private enum class ActiveField { URL, NAME }

/**
 * 订阅管理弹框：单 Dialog 窗口内通过 [ManagerOverlay] 切换列表 / 添加编辑 / 单条操作 / 删除确认，
 * 避免嵌套 Dialog 带来的 TV 焦点逃逸与失焦问题，并统一用 BACK 逐层返回。
 */
@Composable
fun SubscriptionManagerDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    onClosed: () -> Unit,
    onSubscriptionsChanged: (List<SubscriptionItem>) -> Unit = {},
) {
    val coroutineScope = rememberCoroutineScope()
    var subscriptions by remember { mutableStateOf<List<SubscriptionItem>>(emptyList()) }
    var overlay by remember { mutableStateOf<ManagerOverlay>(ManagerOverlay.None) }
    var refreshingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var isRefreshingAll by remember { mutableStateOf(false) }
    var submitJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(visible) {
        if (visible) {
            overlay = ManagerOverlay.None
            subscriptions = withContext(Dispatchers.IO) { LocalStore.getSubscriptions() }
        } else {
            submitJob?.cancel()
            submitJob = null
        }
    }

    val handleBack: () -> Unit = {
        when (val cur = overlay) {
            is ManagerOverlay.ConfirmDelete -> overlay = ManagerOverlay.Actions(cur.item)
            is ManagerOverlay.Actions -> overlay = ManagerOverlay.None
            is ManagerOverlay.AddEdit -> {
                submitJob?.cancel()
                submitJob = null
                overlay = ManagerOverlay.None
            }
            ManagerOverlay.None -> onDismiss()
        }
    }

    AnimatedSelectDialog(
        visible = visible,
        onDismiss = handleBack,
        onClosed = onClosed,
    ) { _ ->
        when (val cur = overlay) {
            ManagerOverlay.None -> {
                SubscriptionListView(
                    subscriptions = subscriptions,
                    refreshingIds = refreshingIds,
                    isRefreshingAll = isRefreshingAll,
                    onAddClick = { overlay = ManagerOverlay.AddEdit(editing = null) },
                    onRefreshAllClick = {
                        if (isRefreshingAll) return@SubscriptionListView
                        isRefreshingAll = true
                        coroutineScope.launch {
                            val summary = SubscriptionService.refreshAllEnabled()
                            val latest = withContext(Dispatchers.IO) { LocalStore.getSubscriptions() }
                            subscriptions = latest
                            onSubscriptionsChanged(latest)
                            isRefreshingAll = false
                            when {
                                summary.total == 0 -> MoonToast.show("暂无已启用的订阅")
                                summary.failed == 0 -> MoonToast.show("已刷新 ${summary.succeeded} 个订阅")
                                summary.succeeded == 0 -> MoonToast.show("订阅刷新失败")
                                else -> MoonToast.show("刷新完成：成功 ${summary.succeeded}，失败 ${summary.failed}")
                            }
                        }
                    },
                    onItemClick = { item ->
                        overlay = ManagerOverlay.Actions(item)
                    },
                )
            }

            is ManagerOverlay.AddEdit -> {
                SubscriptionAddEditView(
                    editing = cur.editing,
                    onSubmitJobCreated = { submitJob = it },
                    onSaved = { updatedList, isNew ->
                        submitJob = null
                        subscriptions = updatedList
                        onSubscriptionsChanged(updatedList)
                        MoonToast.show(if (isNew) "订阅已添加" else "订阅已更新")
                        overlay = ManagerOverlay.None
                    },
                    onCancel = {
                        submitJob?.cancel()
                        submitJob = null
                        overlay = ManagerOverlay.None
                    },
                )
            }

            is ManagerOverlay.Actions -> {
                SubscriptionActionsView(
                    item = cur.item,
                    isRefreshing = cur.item.id in refreshingIds,
                    onToggleEnabled = {
                        coroutineScope.launch {
                            val latest = withContext(Dispatchers.IO) {
                                SubscriptionService.toggleSubscription(cur.item.id)
                            }
                            subscriptions = latest
                            onSubscriptionsChanged(latest)
                            val nowEnabled = latest.firstOrNull { it.id == cur.item.id }?.enabled ?: false
                            MoonToast.show(if (nowEnabled) "已启用订阅" else "已停用订阅")
                            overlay = ManagerOverlay.None
                        }
                    },
                    onRefreshOne = {
                        if (cur.item.id in refreshingIds) return@SubscriptionActionsView
                        val targetId = cur.item.id
                        refreshingIds = refreshingIds + targetId
                        overlay = ManagerOverlay.None
                        coroutineScope.launch {
                            val result = withContext(Dispatchers.IO) {
                                SubscriptionService.refreshSubscription(targetId)
                            }
                            val latest = withContext(Dispatchers.IO) { LocalStore.getSubscriptions() }
                            subscriptions = latest
                            refreshingIds = refreshingIds - targetId
                            onSubscriptionsChanged(latest)
                            if (result.isSuccess) {
                                MoonToast.show("订阅已刷新")
                            } else {
                                MoonToast.show("刷新失败：${result.exceptionOrNull()?.message ?: "网络异常"}")
                            }
                        }
                    },
                    onEdit = {
                        overlay = ManagerOverlay.AddEdit(editing = cur.item)
                    },
                    onDelete = {
                        overlay = ManagerOverlay.ConfirmDelete(item = cur.item)
                    },
                )
            }

            is ManagerOverlay.ConfirmDelete -> {
                ConfirmDialogContent(
                    title = "删除订阅",
                    message = "确定删除「${cur.item.name.ifBlank { cur.item.url }}」吗？不会影响本地收藏与播放记录。",
                    confirmText = "删除",
                    confirmDestructive = true,
                    focusConfirm = false,
                    onConfirm = {
                        coroutineScope.launch {
                            val latest = withContext(Dispatchers.IO) {
                                SubscriptionService.deleteSubscription(cur.item.id)
                            }
                            subscriptions = latest
                            onSubscriptionsChanged(latest)
                            MoonToast.show("已删除订阅")
                            overlay = ManagerOverlay.None
                        }
                    },
                    onDismiss = { overlay = ManagerOverlay.Actions(cur.item) },
                )
            }
        }
    }
}

@Composable
private fun SubscriptionListView(
    subscriptions: List<SubscriptionItem>,
    refreshingIds: Set<String>,
    isRefreshingAll: Boolean,
    onAddClick: () -> Unit,
    onRefreshAllClick: () -> Unit,
    onItemClick: (SubscriptionItem) -> Unit,
) {
    val addButtonFocusRequester = remember { FocusRequester() }
    val enabledSubs = subscriptions.filter { it.enabled }
    val merged = remember(subscriptions) { SubscriptionService.mergeEnabledSources(subscriptions) }

    LaunchedEffect(Unit) {
        delay(100)
        runCatching { addButtonFocusRequester.requestFocus() }
    }

    Column(
        modifier = Modifier
            .width(760.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(28.dp),
    ) {
        // 顶栏：标题 + 汇总 + 操作按钮
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "订阅管理",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                val subtitle = if (subscriptions.isEmpty()) {
                    "添加 MoonTV 订阅链接（自动兼容 JSON 与 Base58）"
                } else {
                    "已启用 ${enabledSubs.size}/${subscriptions.size} 个订阅 · 共 ${merged.searchResources.size} 影视源 / ${merged.liveSources.size} 直播源"
                }
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    color = TextSecondary,
                )
            }

            Spacer(modifier = Modifier.width(16.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (enabledSubs.isNotEmpty()) {
                    DialogButton(
                        text = if (isRefreshingAll) "刷新中..." else "全部刷新",
                        onClick = onRefreshAllClick,
                        modifier = Modifier.width(120.dp),
                    )
                }
                DialogButton(
                    text = "+ 添加订阅",
                    onClick = onAddClick,
                    modifier = Modifier
                        .width(132.dp)
                        .focusRequester(addButtonFocusRequester),
                    isPrimary = true,
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // 列表区
        if (subscriptions.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.04f))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "尚未添加订阅链接",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = TextPrimary.copy(alpha = 0.85f),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "点击右上角「+ 添加订阅」，支持直接输入链接或手机扫码遥控粘贴",
                        fontSize = 13.sp,
                        color = TextSecondary,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(subscriptions, key = { _, item -> item.id }) { _, item ->
                    SubscriptionRowCard(
                        item = item,
                        isRefreshing = item.id in refreshingIds || (isRefreshingAll && item.enabled),
                        onClick = { onItemClick(item) },
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = "点击订阅项可启用/停用、刷新、编辑或删除 · 增删订阅不影响收藏与播放记录",
            fontSize = 12.sp,
            color = TextSecondary.copy(alpha = 0.85f),
        )
    }
}

@Composable
private fun SubscriptionRowCard(
    item: SubscriptionItem,
    isRefreshing: Boolean,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }

    val statusDotColor = when {
        !item.enabled -> Color(0xFF666666)
        item.lastError != null -> ErrorRed
        else -> AccentGreen
    }
    val statusBadgeText = when {
        isRefreshing -> "刷新中"
        item.enabled -> "已启用"
        else -> "已停用"
    }
    val titleColor = if (isFocused) TextFocused else TextPrimary
    val subColor = if (isFocused) Color(0xFF444444) else TextSecondary

    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { isFocused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(12.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.015f),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = SurfaceDefault,
            focusedContainerColor = Color.White,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(statusDotColor),
                    )
                    Text(
                        text = item.name.ifBlank { SubscriptionService.deriveSubscriptionName(item.url) },
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                when {
                                    isRefreshing -> AccentGreen.copy(alpha = 0.2f)
                                    item.enabled -> AccentGreen.copy(alpha = if (isFocused) 0.18f else 0.22f)
                                    else -> Color.White.copy(alpha = if (isFocused) 0.12f else 0.08f)
                                }
                            )
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = statusBadgeText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = when {
                                isRefreshing || item.enabled -> if (isFocused) Color(0xFF2E7D32) else AccentGreen
                                else -> subColor
                            },
                        )
                    }
                }

                Spacer(modifier = Modifier.width(12.dp))

                Text(
                    text = "${item.searchResources.size} 影视 · ${item.liveSources.size} 直播",
                    fontSize = 12.sp,
                    color = subColor,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = item.url,
                fontSize = 12.sp,
                color = subColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            if (!item.lastError.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "上次刷新失败：${item.lastError}",
                    fontSize = 12.sp,
                    color = if (isFocused) Color(0xFFC0392B) else ErrorRed,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SubscriptionAddEditView(
    editing: SubscriptionItem?,
    onSubmitJobCreated: (Job) -> Unit,
    onSaved: (List<SubscriptionItem>, Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    var urlInput by remember(editing) { mutableStateOf(editing?.url.orEmpty()) }
    var nameInput by remember(editing) { mutableStateOf(editing?.name.orEmpty()) }
    var isSubmitting by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }

    var urlFocused by remember { mutableStateOf(false) }
    var nameFocused by remember { mutableStateOf(false) }
    var activeField by remember { mutableStateOf(ActiveField.URL) }

    val saveButtonFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(100)
        runCatching { saveButtonFocusRequester.requestFocus() }
    }

    // 独立 Dialog 窗口下的网络遥控文本接收器：默认写入订阅链接，聚焦名称框时写入名称
    DisposableEffect(Unit) {
        RemoteTextSink.sink = { incoming ->
            when (activeField) {
                ActiveField.URL -> urlInput += incoming
                ActiveField.NAME -> nameInput += incoming
            }
        }
        onDispose { RemoteTextSink.sink = null }
    }

    // 防止 TV 软键盘收起后焦点回到输入框引起 IME 重弹死循环
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    val imeVisible = imeBottom > 0
    LaunchedEffect(imeVisible) {
        if (!imeVisible && (urlFocused || nameFocused)) {
            runCatching { saveButtonFocusRequester.requestFocus() }
        }
    }

    fun submit() {
        if (isSubmitting) return
        val trimmedUrl = urlInput.trim()
        if (trimmedUrl.isEmpty()) {
            errorText = "请输入订阅链接"
            return
        }
        errorText = null
        isSubmitting = true
        val job = coroutineScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (editing == null) {
                        SubscriptionService.addSubscription(trimmedUrl, nameInput)
                    } else {
                        SubscriptionService.updateSubscription(editing.id, trimmedUrl, nameInput)
                    }
                }
                val latest = withContext(Dispatchers.IO) { LocalStore.getSubscriptions() }
                onSaved(latest, editing == null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SubscriptionService.SubscriptionException) {
                errorText = e.message ?: "订阅校验失败"
                isSubmitting = false
            } catch (e: Exception) {
                errorText = "网络异常: ${e.message ?: "请求失败"}"
                isSubmitting = false
            }
        }
        onSubmitJobCreated(job)
    }

    Column(
        modifier = Modifier
            .width(560.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(28.dp),
    ) {
        Text(
            text = if (editing == null) "添加订阅" else "编辑订阅",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            color = TextPrimary,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "支持 MoonTV 明文 JSON 与 Base58 订阅链接，也可用手机扫码遥控发送文本",
            fontSize = 12.sp,
            color = TextSecondary,
        )

        Spacer(modifier = Modifier.height(20.dp))

        Text(text = "订阅链接", fontSize = 13.sp, color = TextPrimary.copy(alpha = 0.85f))
        Spacer(modifier = Modifier.height(8.dp))
        StyledInputField(
            value = urlInput,
            onValueChange = { urlInput = it; errorText = null },
            placeholder = "https://example.com/config.json",
            isFocused = urlFocused,
            onFocusChange = { focused ->
                urlFocused = focused
                if (focused) activeField = ActiveField.URL
            },
            onDone = { runCatching { saveButtonFocusRequester.requestFocus() } },
        )

        Spacer(modifier = Modifier.height(16.dp))

        Text(text = "备注名称（选填）", fontSize = 13.sp, color = TextPrimary.copy(alpha = 0.85f))
        Spacer(modifier = Modifier.height(8.dp))
        StyledInputField(
            value = nameInput,
            onValueChange = { nameInput = it },
            placeholder = "留空将自动按链接域名命名",
            isFocused = nameFocused,
            onFocusChange = { focused ->
                nameFocused = focused
                if (focused) activeField = ActiveField.NAME
            },
            onDone = { runCatching { saveButtonFocusRequester.requestFocus() } },
        )

        if (!errorText.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = errorText.orEmpty(),
                fontSize = 13.sp,
                color = ErrorRed,
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DialogButton(
                text = "取消",
                onClick = onCancel,
                modifier = Modifier.weight(1f),
            )
            DialogButton(
                text = if (isSubmitting) "校验中..." else "保存",
                onClick = { submit() },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(saveButtonFocusRequester),
                isPrimary = true,
            )
        }
    }
}

@Composable
private fun StyledInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    isFocused: Boolean,
    onFocusChange: (Boolean) -> Unit,
    onDone: () -> Unit,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { onFocusChange(it.isFocused) }
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF2A2A2A))
            .border(
                width = if (isFocused) 1.5.dp else 1.dp,
                color = if (isFocused) Color.White else Color(0xFF444444),
                shape = RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 16.dp, vertical = 14.dp),
        textStyle = TextStyle(color = TextPrimary, fontSize = 14.sp),
        cursorBrush = SolidColor(Color.White),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        decorationBox = { innerTextField ->
            Box {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = TextSecondary,
                        fontSize = 14.sp,
                    )
                }
                innerTextField()
            }
        },
    )
}

@Composable
private fun SubscriptionActionsView(
    item: SubscriptionItem,
    isRefreshing: Boolean,
    onToggleEnabled: () -> Unit,
    onRefreshOne: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val firstActionFocusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(100)
        runCatching { firstActionFocusRequester.requestFocus() }
    }

    Column(
        modifier = Modifier
            .width(440.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1A1A1A))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = item.name.ifBlank { SubscriptionService.deriveSubscriptionName(item.url) },
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = item.url,
            fontSize = 12.sp,
            color = TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "${item.searchResources.size} 影视源 · ${item.liveSources.size} 直播源",
            fontSize = 12.sp,
            color = TextSecondary,
        )

        Spacer(modifier = Modifier.height(20.dp))

        DialogButton(
            text = if (item.enabled) "停用此订阅" else "启用此订阅",
            onClick = onToggleEnabled,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(firstActionFocusRequester),
        )
        Spacer(modifier = Modifier.height(10.dp))

        DialogButton(
            text = if (isRefreshing) "刷新中..." else "立即刷新",
            onClick = onRefreshOne,
            modifier = Modifier.fillMaxWidth(),
            isPrimary = true,
        )
        Spacer(modifier = Modifier.height(10.dp))

        DialogButton(
            text = "编辑订阅",
            onClick = onEdit,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(10.dp))

        DialogButton(
            text = "删除订阅",
            onClick = onDelete,
            modifier = Modifier.fillMaxWidth(),
            isDestructive = true,
        )
    }
}
