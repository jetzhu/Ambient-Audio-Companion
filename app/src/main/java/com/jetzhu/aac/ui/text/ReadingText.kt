package com.jetzhu.aac.ui.text

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import kotlin.math.sqrt

/**
 * 「阅读文字大小」(2026-12-22,jet 要的):时间线、笔记、问答/对话三页的正文共用一个大小(倍数),
 * 不是每页各一个 —— 在哪页用两根手指调,另外两页马上跟着变;设置 → 显示里也能调,还能关掉双指缩放。
 *
 * 只放大"内容":顶栏、底栏、按钮、输入框、对话框、设置页本身都不跟着变(系统字体大小已经管着它们)。
 * 倍数乘在 sp 上,所以系统字体大小照样起作用(系统 1.3 倍 × 这里 1.5 倍)。
 *
 * 用法(给各页):
 * ```
 * val zoom = rememberReadingZoom(listState, "Notes")          // 见 ReadingZoom.kt
 * ReadingTextScope(zoom) {                                      // 里面的 MaterialTheme.typography 已经放大
 *     LazyColumn(state = listState, modifier = Modifier.readingPinchZoom(zoom)) { … }
 * }
 * ```
 * 进程里只有一份([scale]、[pinchEnabled] 是 Compose 状态,一改所有读它的地方重画);
 * [init] 在 Application 里从普通 SharedPreferences 读回上次的值(不是秘密,和界面语言一样不加密)。
 */
object ReadingText {
    /** 最小、最大倍数(相对默认的 bodyLarge 16sp);步长 5%:捏的时候不至于每挪一个像素就重排一次 */
    const val MIN = 0.75f
    const val MAX = 2.5f
    const val STEP = 0.05f
    const val DEFAULT = 1f

    private const val PREFS = "aac_display"
    private const val KEY_SCALE = "reading_scale"
    private const val KEY_PINCH = "reading_pinch"

    /** 现在的倍数(已量化、已夹在范围里)。捏的过程中每一步都改它(各页实时重排),手抬起来才存盘 */
    var scale: Float by mutableFloatStateOf(DEFAULT)
        private set

    /** 双指缩放开没开(默认开)。关了各页的列表和以前一模一样,两根手指只是滚动 */
    var pinchEnabled: Boolean by mutableStateOf(true)
        private set

    @Volatile private var loaded = false

    /** 读回存着的值。Application.onCreate 调一次;多调无害 */
    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        scale = ReadingZoomMath.quantize(p.getFloat(KEY_SCALE, DEFAULT))
        pinchEnabled = p.getBoolean(KEY_PINCH, true)
        loaded = true
    }

    /**
     * 改倍数(量化 + 夹范围)。[persist] = true 时同时存盘(设置页的滑块松手、恢复默认、捏完一次);
     * 捏的过程中每一步只改内存([persist] = false),不每帧写文件。
     */
    fun setScale(context: Context?, value: Float, persist: Boolean) {
        val q = ReadingZoomMath.quantize(value)
        if (q != scale) scale = q
        if (persist && context != null) {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_SCALE, q).apply()
        }
    }

    fun setPinchEnabled(context: Context, on: Boolean) {
        pinchEnabled = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_PINCH, on).apply()
    }

    /** 给人看的百分比:1.2 → 120 */
    fun percent(s: Float = scale): Int = ReadingZoomMath.percent(s)

    /**
     * 行与行之间的空隙跟着字放大,但放得慢一些(开平方):字大了段落之间要稍微多留一点,
     * 不然 2.5 倍时一屏像一整块;按同样比例放大又太空,一屏装不了几句(时间线一行就是一句话)。
     */
    fun spacing(base: Dp, s: Float = scale): Dp = base * sqrt(s)

    internal fun isLoaded() = loaded
}

/**
 * 这段内容里的字已经按 [ReadingText.scale] 放大了(嵌套的 [ReadingTextScope] 不再放大一遍),和它绑着的缩放控制器;
 * [base] 是放大之前的那套字([ReadingChrome] 在内容区里放按钮、菜单时换回去用)
 */
internal class ReadingScopeInfo(val scale: Float, val zoom: ReadingZoom?, val base: Typography)

internal val LocalReadingScope = staticCompositionLocalOf<ReadingScopeInfo?> { null }

/**
 * 包住一页的"内容区"(通常就是那个列表):里面的 [MaterialTheme.typography] 全部按 [ReadingText.scale] 放大,
 * 不传字号、直接用 `MaterialTheme.typography.bodyLarge` 之类的 Text 自动跟着变。外面的顶栏、按钮不受影响。
 *
 * [zoom] 给了的话,里面的 [rememberReadingAnchor] 会把文字登记到它那里(双指缩放时按手指下的那个字定位)。
 * 嵌套使用时只有最外层生效。
 */
@Composable
fun ReadingTextScope(zoom: ReadingZoom? = null, content: @Composable () -> Unit) {
    val outer = LocalReadingScope.current
    if (outer != null) {
        // 已经在放大过的区域里:不再乘一遍,只把控制器换成这一层的(给了的话)
        CompositionLocalProvider(LocalReadingScope provides ReadingScopeInfo(outer.scale, zoom ?: outer.zoom, outer.base), content = content)
        return
    }
    val s = ReadingText.scale
    val base = MaterialTheme.typography
    val scaled = remember(base, s) { base.scaledBy(s) }
    CompositionLocalProvider(LocalReadingScope provides ReadingScopeInfo(s, zoom, base)) {
        MaterialTheme(colorScheme = MaterialTheme.colorScheme, shapes = MaterialTheme.shapes, typography = scaled, content = content)
    }
}

/**
 * 内容区里夹着的"界面部件"(按钮、下拉菜单、小开关):换回没放大的那套字,和外面的按钮一样大。
 * 比如笔记卡片里的「⋮」菜单、问答回答下面的「念」:字放到 250% 时按钮不该跟着变成一大块。
 * 不在 [ReadingTextScope] 里时原样画。里面登记的文字不再当缩放锚点(手指按在按钮上就按那一项定位)。
 */
@Composable
fun ReadingChrome(content: @Composable () -> Unit) {
    val info = LocalReadingScope.current
    if (info == null) { content(); return }
    CompositionLocalProvider(LocalReadingScope provides null) {
        MaterialTheme(colorScheme = MaterialTheme.colorScheme, shapes = MaterialTheme.shapes, typography = info.base, content = content)
    }
}

/** 现在这段内容的放大倍数:在 [ReadingTextScope] 里是那个倍数,外面是 1(给需要自己算尺寸的地方用) */
@Composable
fun currentReadingScale(): Float = LocalReadingScope.current?.scale ?: 1f

/** 一整套字体都乘 [f](只乘 sp 的字号、行高、字距;em 的本来就跟着字号走) */
fun Typography.scaledBy(f: Float): Typography = if (f == 1f) this else Typography(
    displayLarge = displayLarge.scaledBy(f), displayMedium = displayMedium.scaledBy(f), displaySmall = displaySmall.scaledBy(f),
    headlineLarge = headlineLarge.scaledBy(f), headlineMedium = headlineMedium.scaledBy(f), headlineSmall = headlineSmall.scaledBy(f),
    titleLarge = titleLarge.scaledBy(f), titleMedium = titleMedium.scaledBy(f), titleSmall = titleSmall.scaledBy(f),
    bodyLarge = bodyLarge.scaledBy(f), bodyMedium = bodyMedium.scaledBy(f), bodySmall = bodySmall.scaledBy(f),
    labelLarge = labelLarge.scaledBy(f), labelMedium = labelMedium.scaledBy(f), labelSmall = labelSmall.scaledBy(f),
)

/** 一种字乘 [f] */
fun TextStyle.scaledBy(f: Float): TextStyle = if (f == 1f) this else copy(
    fontSize = fontSize.timesSp(f),
    lineHeight = lineHeight.timesSp(f),
    letterSpacing = letterSpacing.timesSp(f),
)

private fun TextUnit.timesSp(f: Float): TextUnit = if (isSpecified && isSp) this * f else this
