package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 首次启动同意屏。
 * - 浓缩版风险披露(完整版见 docs/friend-test-kit/{consent-form,risk-disclosure}.md)
 * - 两个复选框都勾才能进入
 * - "不同意"按钮调 onDecline(MainActivity 退出 App)
 */
@Composable
fun ConsentScreen(
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    var ackRisks by remember { mutableStateOf(false) }
    var ackOthers by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 32.dp)
                    .padding(bottom = 120.dp), // 底部留按钮空间
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "在你开始用 AAC 之前",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "AAC 是 jet 做的玩具版录音/转写/AI 问答 App。请读完下面所有内容,理解它会做什么、不会做什么,再决定是否使用。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(8.dp))
                SectionCard(
                    title = "App 会做什么",
                    lines = listOf(
                        "1. 后台连续录音(前台通知不可消失)" to false,
                        "2. 每段录音用 AES-256-GCM 加密本地保存,密钥在 Android Keystore" to false,
                        "3. 端侧 Whisper.cpp 离线转成文字" to false,
                        "4. 你主动点\"问 Claude\"时,选中时段的转写文本经 Anthropic 服务器" to false,
                    )
                )

                SectionCard(
                    title = "数据去向",
                    lines = listOf(
                        "✓ 录音文件 — 仅本地加密,不联网" to false,
                        "✓ 转写文本 — 仅本地数据库,不联网" to false,
                        "⚠ Claude 问答 — 转写文本发到 Anthropic(ZDR 默认 30 天删除,但确实经过其服务器)" to false,
                        "✗ 不进 Google 备份" to false,
                        "✗ 卸载 App = 加密密钥销毁 = 所有数据永久无法恢复" to false,
                    )
                )

                SectionCard(
                    title = "重要伦理 + 法律提醒",
                    lines = listOf(
                        "你周围的人会被录进去,他们没机会同意。这是 AAC 这类技术的根本伦理问题。" to true,
                        "- 中国 PIPL、欧盟 GDPR、美国某些州的双方同意法可能不允许未经同意录他人。" to false,
                        "- 任何法律责任在使用者(你)。" to false,
                        "- 建议:开录前告知身边人;敏感场合关掉。" to false,
                        "- Android 7+ 不会、不允许 App 录通话。" to false,
                    )
                )

                SectionCard(
                    title = "玩具版限制",
                    lines = listOf(
                        "• 未通过任何安全/隐私认证" to false,
                        "• 国产 ROM(华为/小米/Oppo)可能熄屏后杀后台,需要手动加电池白名单" to false,
                        "• Whisper 中文字错率 5-15%(同音字、错音),英文 1-5%" to false,
                        "• 可能丢数据(App 崩溃 / 切片中)" to false,
                        "• 通话期间录音会变 silence/garbage(已知 bug)" to false,
                    )
                )

                Spacer(Modifier.height(8.dp))
                CheckRow(
                    checked = ackRisks,
                    onCheckedChange = { ackRisks = it },
                    text = "我读完了上面所有内容,理解 AAC 是玩具版,可能丢数据、识别有错。",
                )
                CheckRow(
                    checked = ackOthers,
                    onCheckedChange = { ackOthers = it },
                    text = "我会自己判断何时开录;不会未经允许录别人不该被录的对话。如出现法律问题,责任在我。",
                )
            }

            // 底部按钮浮在 scroll 之上
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 8.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = onDecline,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("不同意,退出")
                    }
                    Button(
                        onClick = onAccept,
                        enabled = ackRisks && ackOthers,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("同意,开始使用")
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, lines: List<Pair<String, Boolean>>) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            for ((line, bold) in lines) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (bold) FontWeight.SemiBold else null,
                )
            }
        }
    }
}

@Composable
private fun CheckRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    text: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 4.dp, top = 12.dp),
        )
    }
}
