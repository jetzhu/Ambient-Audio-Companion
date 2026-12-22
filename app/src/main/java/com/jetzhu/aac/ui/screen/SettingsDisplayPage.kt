package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.ui.text.ReadingText
import com.jetzhu.aac.ui.text.ReadingTextScope
import com.jetzhu.aac.ui.text.ReadingZoomMath
import kotlin.math.roundToInt

/**
 * 设置 → 显示(2026-12-22):阅读文字大小(时间线、笔记、问答共用)和双指缩放的开关。
 * 滑块是读屏用户调大小的路(读屏开着时两根手指是滚动,捏不了):读出来的是"文字大小 120%",不是滑块的进度。
 * 拖滑块时各页的字马上跟着变,松手才存盘;在别的页捏过,这里的滑块也跟着(同一个 Compose 状态)。
 */
@Composable
fun DisplaySettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scale = ReadingText.scale
    val pct = ReadingText.percent(scale)
    SettingsPageFrame(stringResource(R.string.grp_display), onBack) {
        SettingsHeading(stringResource(R.string.set_text_size), stringResource(R.string.set_text_size_desc))
        val label = stringResource(R.string.set_text_size)
        val valueText = stringResource(R.string.set_text_size_value, pct)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Slider(
                value = scale,
                onValueChange = { ReadingText.setScale(context, it, persist = false) },
                onValueChangeFinished = { ReadingText.setScale(context, ReadingText.scale, persist = true) },
                valueRange = ReadingText.MIN..ReadingText.MAX,
                // 5% 一档:75%..250% 一共 36 档,中间 34 个刻度
                steps = ((ReadingText.MAX - ReadingText.MIN) / ReadingText.STEP).roundToInt() - 1,
                modifier = Modifier.weight(1f).testTag("text_size_slider").semantics {
                    contentDescription = label
                    stateDescription = valueText
                },
            )
            Text(
                valueText,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 56.dp).padding(start = 8.dp).testTag("text_size_value"),
            )
        }
        OutlinedButton(
            onClick = { ReadingText.setScale(context, ReadingText.DEFAULT, persist = true) },
            enabled = ReadingZoomMath.quantize(scale) != ReadingText.DEFAULT,
            modifier = Modifier.testTag("text_size_reset"),
        ) { Text(stringResource(R.string.set_text_size_reset)) }

        SettingsSwitchRow(
            stringResource(R.string.set_pinch),
            stringResource(R.string.set_pinch_desc),
            ReadingText.pinchEnabled,
            { ReadingText.setPinchEnabled(context, it) },
            tag = "set_pinch",
        )
        // 预览放在最后:字一变大它就变高,放在前面会把滑块下面的按钮和开关挤着走
        // 和时间线正文同一种字(bodyLarge),按选的大小
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        ) {
            ReadingTextScope {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.set_text_size_preview), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
