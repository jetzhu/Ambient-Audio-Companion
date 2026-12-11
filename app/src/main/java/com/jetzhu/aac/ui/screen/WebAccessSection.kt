package com.jetzhu.aac.ui.screen

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.PersistableBundle
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.jetzhu.aac.R
import com.jetzhu.aac.sync.SyncError
import com.jetzhu.aac.sync.SyncRunner
import com.jetzhu.aac.web.WebAccess
import com.jetzhu.aac.web.WebAccessClient
import com.jetzhu.aac.web.WebStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置 →「我的电脑」→ 网页访问(HH-15 到 HH-21):手机不在身边时,在电脑的浏览器里提问、翻笔记。
 * 口令、抄写码、验证器都在这里设,每次改之前先要本人按指纹或输锁屏密码。口令不离开手机(只交验证值);
 * 抄写码只在生成时显示一次;日志里没有这些东西。
 */
@Composable
fun WebAccessSection(showTitle: Boolean = true) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val err = MaterialTheme.colorScheme.error
    var refresh by remember { mutableIntStateOf(0) }
    var st by remember { mutableStateOf<WebStatus?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }          // password / codes / totp
    var shownCodes by remember { mutableStateOf<List<String>?>(null) }
    var totp by remember { mutableStateOf<Pair<String, String>?>(null) }

    fun reasonOf(e: Throwable): String = context.getString(R.string.web_failed, (e as? SyncError)?.message ?: e.javaClass.simpleName)

    /** 先验明本人,再在认下的电脑上做 [work];做完刷新现状 */
    fun guarded(work: suspend (WebAccessClient) -> WebStatus?) {
        if (busy) return
        confirmUser(context, context.getString(R.string.web_confirm_title), onOk = {
            busy = true
            problem = null
            scope.launch {
                SyncRunner.onPinnedComputer(context) { t -> work(WebAccessClient(t)) }
                    .onSuccess { s -> if (s != null) st = s }
                    .onFailure { problem = reasonOf(it) }
                busy = false
                refresh++
            }
        }, onFail = { why -> problem = context.getString(if (why == "no_lock") R.string.web_need_lock else R.string.web_not_confirmed) })
    }

    LaunchedEffect(refresh) {
        SyncRunner.onPinnedComputer(context) { t -> WebAccessClient(t).status() }
            .onSuccess { st = it }
            .onFailure { if (st == null) problem = reasonOf(it) }
    }

    if (showTitle) Text(stringResource(R.string.web_title), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.web_desc), style = small, color = dim)
    problem?.let { Text(it, style = small, color = err) }
    val s = st ?: return

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.web_enabled), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(if (s.password || s.codesLeft > 0) R.string.web_enabled_desc else R.string.web_enabled_first), style = small, color = dim)
        }
        Switch(
            checked = s.enabled, enabled = !busy && (s.enabled || s.password || s.codesLeft > 0),
            onCheckedChange = { on -> guarded { it.setEnabled(on) } },
            modifier = Modifier.testTag("web_enabled"),
        )
    }
    Text(
        stringResource(
            R.string.web_status,
            stringResource(if (s.password) R.string.web_yes else R.string.web_no),
            s.codesLeft,
            stringResource(if (s.totp) R.string.web_yes else R.string.web_no),
        ),
        style = small, color = dim,
    )
    if (s.password && !s.totp) Text(stringResource(R.string.web_need_second), style = small, color = err)
    if (s.enabled && s.codesLeft in 0..2) Text(stringResource(R.string.web_codes_low), style = small, color = err)

    OutlinedButton(onClick = { dialog = "password" }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("web_password")) {
        Text(stringResource(if (s.password) R.string.web_password_change else R.string.web_password_set))
    }
    OutlinedButton(onClick = { dialog = "codes" }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("web_codes")) {
        Text(stringResource(if (s.codesLeft > 0) R.string.web_codes_renew else R.string.web_codes_make))
    }
    OutlinedButton(
        onClick = { if (s.totp) guarded { it.totpRemove(); it.status() } else guarded { c -> totp = c.totpStart(); null } },
        enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("web_totp"),
    ) { Text(stringResource(if (s.totp) R.string.web_totp_remove else R.string.web_totp_set)) }

    if (s.browsers.isNotEmpty()) {
        Text(stringResource(R.string.web_browsers), style = MaterialTheme.typography.bodyMedium)
        for (b in s.browsers) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    b.name + " · " + DateUtils.getRelativeTimeSpanString(b.lastSeen),
                    style = small, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { guarded { it.revokeBrowser(b.id); it.status() } }, enabled = !busy) {
                    Text(stringResource(R.string.web_browser_revoke))
                }
            }
        }
        OutlinedButton(onClick = { guarded { it.signoutAll(); it.status() } }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.web_signout_all))
        }
    }
    val signins = s.log.filter { it.event.startsWith("signin") || it.event == "code_used" || it.event == "paused" }.takeLast(5).reversed()
    if (signins.isNotEmpty()) {
        Text(stringResource(R.string.web_recent), style = MaterialTheme.typography.bodyMedium)
        for (e in signins) {
            Text(
                DateUtils.formatDateTime(context, e.at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME) + " · " +
                    eventText(context, e.event) + listOfNotNull(e.browser, e.source).joinToString(" · ", prefix = " · ").takeIf { e.browser != null || e.source != null }.orEmpty(),
                style = small, color = if (e.event == "signin_failed" || e.event == "paused") err else dim,
            )
        }
    }
    Text(stringResource(R.string.web_where), style = small, color = dim)
    st?.person?.let { name ->
        // 网页上「名字」一栏填这个;可以长按复制
        SelectionContainer {
            Text(stringResource(R.string.web_signin_name, name), style = small, modifier = Modifier.testTag("web_signin_name"))
        }
    }

    // ---- 设口令 ----
    if (dialog == "password") {
        var p1 by remember { mutableStateOf("") }
        var p2 by remember { mutableStateOf("") }
        val weak = if (p1.isEmpty()) null else WebAccess.weakness(p1, SyncRunner.codeIdentity(context)?.second)
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.web_password_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.web_password_explain), style = small)
                    OutlinedTextField(p1, { p1 = it }, label = { Text(stringResource(R.string.web_password)) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
                        modifier = Modifier.fillMaxWidth().testTag("web_password_1"))
                    OutlinedTextField(p2, { p2 = it }, label = { Text(stringResource(R.string.web_password_again)) }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false),
                        modifier = Modifier.fillMaxWidth().testTag("web_password_2"))
                    weak?.let { Text(weaknessText(context, it), style = small, color = err) }
                    if (p2.isNotEmpty() && p1 != p2) Text(stringResource(R.string.web_password_mismatch), style = small, color = err)
                    if (busy) Text(stringResource(R.string.web_password_working), style = small, color = dim)
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && weak == null && p1.isNotEmpty() && p1 == p2, onClick = {
                    val pw = p1
                    guarded { c ->
                        val salt = WebAccess.newSalt()
                        val v = withContext(Dispatchers.Default) { WebAccess.verifier(pw, salt) }
                        c.setPassword(salt, v).also { dialog = null }
                    }
                }) { Text(stringResource(R.string.web_save)) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }

    // ---- 生成抄写码 ----
    if (dialog == "codes") {
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.web_codes_title)) },
            text = { Text(stringResource(if (s.codesLeft > 0) R.string.web_codes_explain_renew else R.string.web_codes_explain), style = small) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    guarded { c ->
                        val codes = WebAccess.newCodes()
                        c.setCodes(codes).also { shownCodes = codes; dialog = null }
                    }
                }) { Text(stringResource(R.string.web_codes_go)) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
    shownCodes?.let { codes ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.web_codes_shown_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.web_codes_shown_explain), style = small, color = err)
                    SelectionContainer {
                        Text(codes.joinToString("\n"), fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("web_codes_list"))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { shownCodes = null }) { Text(stringResource(R.string.web_codes_done)) } },
            dismissButton = {
                TextButton(onClick = { copySensitive(context, codes.joinToString("\n")) }) { Text(stringResource(R.string.web_codes_copy)) }
            },
        )
    }

    // ---- 验证器 App ----
    totp?.let { (secret, uri) ->
        var code by remember { mutableStateOf("") }
        var wrong by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { totp = null },
            title = { Text(stringResource(R.string.web_totp_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.web_totp_explain), style = small)
                    // 用别的设备上的验证器扫;同一部手机上的验证器用下面的按钮或手动填密钥
                    com.jetzhu.aac.ui.qr.QrImage(
                        uri, stringResource(R.string.web_totp_qr_desc),
                        Modifier.align(Alignment.CenterHorizontally).padding(vertical = 8.dp).testTag("web_totp_qr"),
                    )
                    Text(stringResource(R.string.web_totp_key_label), style = small)
                    SelectionContainer { Text(WebAccess.groupSecret(secret), fontFamily = FontFamily.Monospace) }
                    TextButton(onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: Exception) {
                            Toast.makeText(context, R.string.web_totp_no_app, Toast.LENGTH_LONG).show()
                        }
                    }) { Text(stringResource(R.string.web_totp_open)) }
                    OutlinedTextField(code, { code = it.filter(Char::isDigit).take(6); wrong = false },
                        label = { Text(stringResource(R.string.web_totp_code)) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth().testTag("web_totp_code"))
                    if (wrong) Text(stringResource(R.string.web_totp_wrong), style = small, color = err)
                }
            },
            confirmButton = {
                TextButton(enabled = code.length == 6 && !busy, onClick = {
                    busy = true
                    scope.launch {
                        SyncRunner.onPinnedComputer(context) { t -> WebAccessClient(t).totpConfirm(code) }
                            .onSuccess { ok -> if (ok) { totp = null; refresh++ } else wrong = true }
                            .onFailure { problem = reasonOf(it); totp = null }
                        busy = false
                    }
                }) { Text(stringResource(R.string.web_save)) }
            },
            dismissButton = { TextButton(onClick = { totp = null }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

private fun eventText(context: Context, event: String): String = context.getString(
    when (event) {
        "signin" -> R.string.web_ev_signin
        "signin_new_browser" -> R.string.web_ev_new_browser
        "signin_failed" -> R.string.web_ev_failed
        "code_used" -> R.string.web_ev_code
        "paused" -> R.string.web_ev_paused
        else -> R.string.web_ev_other
    },
)

private fun weaknessText(context: Context, why: String): String = context.getString(
    when (why) {
        "short" -> R.string.web_weak_short
        "repeated" -> R.string.web_weak_repeated
        "digits" -> R.string.web_weak_digits
        "name" -> R.string.web_weak_name
        else -> R.string.web_weak_common
    },
    WebAccess.MIN_PASSWORD,
)

/** 复制抄写码:标成敏感内容(Android 13 起剪贴板预览里不显示) */
private fun copySensitive(context: Context, text: String) {
    val clip = ClipData.newPlainText("AAC", text)
    clip.description.extras = PersistableBundle().apply {
        if (Build.VERSION.SDK_INT >= 33) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) else putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    Toast.makeText(context, R.string.web_codes_copied, Toast.LENGTH_SHORT).show()
}

/** 改网页访问的凭据之前,先要本人按指纹或输锁屏密码。手机没设锁屏就不让设(没锁的手机谁拿起来都能改)。 */
private fun confirmUser(context: Context, title: String, onOk: () -> Unit, onFail: (String?) -> Unit) {
    val km = context.getSystemService(KeyguardManager::class.java)
    if (!km.isDeviceSecure) {
        onFail("no_lock")
        return
    }
    val b = BiometricPrompt.Builder(context).setTitle(title)
    if (Build.VERSION.SDK_INT >= 30) {
        b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
    } else {
        @Suppress("DEPRECATION")
        b.setDeviceCredentialAllowed(true)
    }
    b.build().authenticate(CancellationSignal(), context.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onOk()
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onFail(null)
    })
}
