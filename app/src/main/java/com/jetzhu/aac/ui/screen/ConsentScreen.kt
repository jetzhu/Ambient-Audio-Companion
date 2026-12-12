package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R

/**
 * 同意屏:首次启动,以及同意文本版本升级后([com.jetzhu.aac.query.ApiKeyStore.CONSENT_VERSION])再次出现。
 * - 浓缩版风险披露(完整版见 docs/friend-test-kit/{consent-form,risk-disclosure}.md)
 * - 改这里的文案若涉及数据去向/风险 → 同步改两份文档,并把 CONSENT_VERSION +1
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
                    .padding(bottom = 168.dp), // 底部留按钮空间(含导航条 + 加高按钮)
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.consent_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    stringResource(R.string.consent_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(8.dp))
                SectionCard(
                    title = stringResource(R.string.consent_do_title),
                    lines = listOf(
                        stringResource(R.string.consent_do_1) to false,
                        stringResource(R.string.consent_do_2) to false,
                        stringResource(R.string.consent_do_3) to false,
                        stringResource(R.string.consent_do_4) to false,
                        stringResource(R.string.consent_do_5) to false,
                    )
                )

                SectionCard(
                    title = stringResource(R.string.consent_data_title),
                    lines = listOf(
                        stringResource(R.string.consent_data_1) to false,
                        stringResource(R.string.consent_data_2) to false,
                        stringResource(R.string.consent_data_notes) to true,
                        stringResource(R.string.consent_data_3) to false,
                        stringResource(R.string.consent_data_4) to false,
                        stringResource(R.string.consent_data_5) to false,
                        stringResource(R.string.consent_data_conv) to false,
                        stringResource(R.string.consent_data_6) to false,
                        stringResource(R.string.consent_data_7) to false,
                    )
                )

                SectionCard(
                    title = stringResource(R.string.consent_ethics_title),
                    lines = listOf(
                        stringResource(R.string.consent_ethics_1) to true,
                        stringResource(R.string.consent_ethics_2) to false,
                        stringResource(R.string.consent_ethics_3) to false,
                        stringResource(R.string.consent_ethics_4) to false,
                        stringResource(R.string.consent_ethics_5) to false,
                    )
                )

                SectionCard(
                    title = stringResource(R.string.consent_limit_title),
                    lines = listOf(
                        stringResource(R.string.consent_limit_1) to false,
                        stringResource(R.string.consent_limit_2) to false,
                        stringResource(R.string.consent_limit_3) to false,
                        stringResource(R.string.consent_limit_4) to false,
                        stringResource(R.string.consent_limit_5) to false,
                    )
                )

                Spacer(Modifier.height(8.dp))
                CheckRow(
                    checked = ackRisks,
                    onCheckedChange = { ackRisks = it },
                    text = stringResource(R.string.consent_ack_risks),
                )
                CheckRow(
                    checked = ackOthers,
                    onCheckedChange = { ackOthers = it },
                    text = stringResource(R.string.consent_ack_others),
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
                        .navigationBarsPadding()  // 抬到系统导航条之上,避免被遮
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedButton(
                        onClick = onDecline,
                        modifier = Modifier.weight(1f).height(52.dp),
                    ) {
                        Text(stringResource(R.string.consent_decline))
                    }
                    Button(
                        onClick = onAccept,
                        enabled = ackRisks && ackOthers,
                        modifier = Modifier.weight(1f).height(52.dp),
                    ) {
                        Text(stringResource(R.string.consent_accept))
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
