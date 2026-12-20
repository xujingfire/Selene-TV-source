package com.aitv.app.screen.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.tv.material3.Text
import com.aitv.app.service.ManualAdMarker
import com.aitv.app.ui.DialogButton
import kotlinx.coroutines.launch

/** 预选当前独立插播或当前一片。只允许在连续缓存内微调，避免把相邻剧情一起学习。 */
@Composable
internal fun MarkAdMenu(
    selection: ManualAdMarker.Selection,
    onDismiss: () -> Unit,
    onConfirm: suspend (Int, Int) -> Unit,
) {
    var first by remember(selection) { mutableIntStateOf(selection.suggested.first) }
    var last by remember(selection) { mutableIntStateOf(selection.suggested.last) }
    var saving by remember(selection) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val confirm = remember { FocusRequester() }
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = { if (!saving) onDismiss() },
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            modifier = Modifier.width(384.dp).heightIn(max = 360.dp)
                .clip(RoundedCornerShape(16.dp)).background(Color(0xFA101010))
                .padding(18.dp).verticalScroll(rememberScrollState()).padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("标记广告", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("上下选择起止点，左右按已缓存的切片调整。请只选广告画面，返回可取消。",
                color = Color.White.copy(alpha = 0.78f), fontSize = 14.sp)
            for (start in listOf(true, false)) {
                fun allowed(step: Int) = if (start) selection.allows(first + step, last)
                    else selection.allows(first, last + step)
                val label = if (start) "开始  " + formatTime(selection.parts[first].start)
                    else "结束  " + formatTime(selection.parts[last].end)
                DialogButton(
                    text = (if (allowed(-1)) "‹    " else "     ") + label + (if (allowed(1)) "    ›" else "     "),
                    onClick = { confirm.requestFocus() },
                    modifier = Modifier.onPreviewKeyEvent { event ->
                        val step = when (event.key) {
                            Key.DirectionLeft -> -1
                            Key.DirectionRight -> 1
                            else -> return@onPreviewKeyEvent false
                        }
                        if (!saving && event.type == KeyEventType.KeyDown && allowed(step)) {
                            if (start) first += step else last += step
                        }
                        true
                    },
                )
            }
            val seconds = (selection.parts[last].end - selection.parts[first].start) / 1000.0
            DialogButton(
                text = if (saving) "正在本机学习…" else "确认学习并跳过 %.1f 秒".format(seconds),
                modifier = Modifier.focusRequester(confirm),
                isPrimary = true,
                onClick = {
                    if (!saving) {
                        saving = true
                        scope.launch { onConfirm(first, last) }
                    }
                },
            )
            DialogButton("取消", onClick = { if (!saving) onDismiss() })
        }
        LaunchedEffect(Unit) {
            repeat(6) {
                if (runCatching { confirm.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
                kotlinx.coroutines.delay(50)
            }
        }
    }
}
