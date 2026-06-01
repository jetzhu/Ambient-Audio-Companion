package com.jetzhu.aac.core

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * 界面语言(①UI 中/英)切换 —— 无依赖、全 API 可用。
 *
 * 在 [android.app.Activity.attachBaseContext] 里用所选 locale 包一层 context,Compose 的
 * stringResource 即按该 locale 取串。改语言后 `activity.recreate()` 重跑 attachBaseContext 生效。
 *
 * 偏好存普通(非加密)SharedPreferences —— 语言非敏感,且 attachBaseContext 早于其它初始化,
 * 用普通 prefs 最稳。取值:"system"(跟随系统)/ "zh" / "en"。
 */
object LocaleManager {
    private const val PREFS = "aac_locale"
    private const val KEY = "ui_lang"

    const val SYSTEM = "system"

    fun getLang(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, SYSTEM) ?: SYSTEM

    fun setLang(context: Context, lang: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, lang).apply()
    }

    /** 用所选语言包一层 context;"system" 原样返回(跟随系统资源)。 */
    fun wrap(base: Context): Context {
        val lang = getLang(base)
        if (lang == SYSTEM) return base
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }
}
