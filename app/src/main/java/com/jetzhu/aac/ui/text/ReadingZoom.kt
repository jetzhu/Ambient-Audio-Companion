package com.jetzhu.aac.ui.text

import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 双指缩放文字(2026-12-22,jet 要的;见 [ReadingText])。一页一个控制器,管三件事:
 *
 * 1. **手势**([readingPinchZoom]):两根手指张开 = 字变大,合拢 = 变小;一根手指滚动、甩动和以前完全一样。
 *    两根手指按着的时候在 Initial 阶段把触摸事件吃掉(列表自己的滚动在后面的阶段才看,看到已被吃掉就不滚)。
 *    两指一起平移时内容跟着手指走。
 * 2. **锚点**:手指刚放下时记下两指中心下面的那个字(登记过的文字:[rememberReadingAnchor];
 *    没登记的行退回"那一项 + 项里的比例")。之后每次字号变了、排好版(还没画)时,把那个字所在的行
 *    滚回手指中心 —— 在同一帧里排版完、画之前校正,看不到"先跳一下再回来"。按项的 key 认,不按序号:
 *    捏的过程中列表前面多了几行也找得到。
 * 3. **头尾**:列表到了头或尾、没法再滚时,在那一头临时垫空白([startSlackPx] / [endSlackPx]),字照样留在手指下面;
 *    手抬起来后看得见的那截空白在 0.35 秒里收掉(列表像拉过头一样弹回去,字跟着挪 —— 那一头没有内容可滚,只能这样)。
 * 4. **收尾**:手抬起来存盘(不每步存),写一行日志(开始/结束倍数、换了几档、锚点误差像素、用时,没有文字;
 *    "结束时"是收完空白、停稳以后的误差),百分比小标签([ReadingZoomChip])一秒后淡出。
 *
 * 各页的接法:
 * ```
 * val listState = rememberLazyListState()
 * val zoom = rememberReadingZoom(listState, "Notes")             // 日志 tag;调试动作也按它找
 * Box {
 *     ReadingTextScope(zoom) {
 *         LazyColumn(state = listState, modifier = Modifier.fillMaxSize().readingPinchZoom(zoom),
            contentPadding = zoom.contentPadding(PaddingValues(16.dp))) {   // 捏到列表头尾时临时垫空白用
 *             items(notes, key = { it.id }) { n ->
 *                 val a = rememberReadingAnchor(n.id)                // 想按字定位的 Text 登记一下(可选)
 *                 Text(n.text, style = MaterialTheme.typography.bodyMedium, modifier = a.modifier, onTextLayout = a.onTextLayout)
 *             }
 *         }
 *     }
 *     ReadingZoomChip(zoom, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))   // 放在 ReadingTextScope 外面:不跟着放大
 * }
 * ```
 * Column + verticalScroll 的页面用 `rememberReadingZoom(scrollState, tag)`,并用 [readingZoomScroll] 代替
 * `verticalScroll`:`Modifier.readingZoomScroll(zoom, scrollState)`(它把缩放接在滚动外层,还在滚动里面记下内容的位置)。
 * 那种页面没有"项",锚点只能靠登记过的文字(没登记就按整段内容的比例),所以正文的 Text 尽量都登记。
 */
@Stable
class ReadingZoom internal constructor(
    makeTarget: (ReadingZoom) -> ZoomTarget,
    private val tag: String,
    private val app: Context,
) {
    internal val target: ZoomTarget = makeTarget(this)

    /** 正在双指缩放(手放下到最后一次量完误差)。时间线用它暂停跟随和翻页 */
    var pinching: Boolean by mutableStateOf(false)
        private set

    /**
     * 手指第一次按下(还没判断是不是双指)时调用:时间线在这里记下"按下前在不在跟着实时" ——
     * 第二根手指到之前,第一根手指可能已经让列表开始拖动、把跟随关了。
     */
    var onFirstDown: (() -> Unit)? = null
    /** 开始缩放;参数是锚点那一项的 key(找不到时 null) */
    var onPinchStart: ((anchorKey: Any?) -> Unit)? = null
    /** 缩放结束(已存盘、已量完最后的误差;临时垫的空白可能还在收,见 [busy]) */
    var onPinchEnd: ((anchorKey: Any?) -> Unit)? = null

    internal val anchors = HashMap<AnchorId, AnchorEntry>()
    internal var container: LayoutCoordinates? = null
    /** 滚动 Column 的内容(在 verticalScroll 里面;见 [readingZoomScroll])。懒列表不用 */
    internal var content: LayoutCoordinates? = null
    internal var remeasurement: Remeasurement? = null
    internal var view: View? = null
    internal var scope: CoroutineScope? = null

    private var session: Session? = null
    private var correcting = false

    /**
     * 捏的时候列表开头 / 末尾临时多出来的空白(像素)。列表到了头或尾、字又在变,列表没法再往那边滚,
     * 手指下面的字就会溜走 —— 这时在那一头垫一点空白,字留在手指下面。
     * - 末尾:手指放下时先垫一屏高(在最后一项下面,看不见,也不挪动任何东西);中途还不够就当场再加。
     * - 开头:到顶了还要往前滚时当场加差的那一截(加在顶上,内容正好往下挪这么多 = 要的校正)。
     * 两段空白都在**排版时**读(懒列表的 contentPadding 见 [contentPadding],滚动 Column 见 [readingZoomScroll]),
     * 不是组合时读:改了马上强制重排一次,这一帧画出来的就是垫好的,不会先跳一下再回来。
     * 手抬起来以后看不见的那截马上去掉(画面不动),看得见的在 [SLACK_RELEASE_MS] 里收掉(像拉过头弹回来)。
     */
    var startSlackPx: Float by mutableFloatStateOf(0f)
        private set
    var endSlackPx: Float by mutableFloatStateOf(0f)
        private set

    /**
     * 正在捏,或者捏完了、临时垫的空白还没收完。这段时间里页面自己的自动滚动(时间线跟随实时、
     * 问答滚到最底下)要停一停:空白不是内容,按"最底下"去滚会滚进空白里,收空白时再被拉回来。
     */
    val busy: Boolean get() = pinching || startSlackPx > 0f || endSlackPx > 0f

    private var slackRelease: Job? = null
    /** 每次换字号、每次校正滚动都加一:让下面量"画出来什么样"的 draw 回调在这一帧重跑 */
    private var drawTick by mutableIntStateOf(0)

    private class Session(val stats: ZoomGestureStats, val pinch: PinchScale, var targetX: Float, var targetY: Float, var anchor: Anchor?) {
        /** 锚点那一项上一次在屏幕上时的序号:一下放大很多、它被挤出屏幕(列表把它收掉了)时,靠它估计往哪滚 */
        var anchorIndex = -1
    }

    /** 锚点:登记过的文字里的第 [char] 个字所在的行(行里 [frac] 处);或者某一项里 [frac] 处 */
    internal sealed class Anchor {
        abstract val key: Any
        class OnText(val id: AnchorId, val char: Int, val frac: Float) : Anchor() { override val key: Any get() = id.key }
        class OnItem(override val key: Any, val frac: Float) : Anchor()
    }

    // ------------------------------------------------------------------ 手势那边调的

    /** 两根手指放下了:在窗口坐标 [centroid] 处找锚点,开始一次缩放 */
    internal fun begin(centroid: Offset) {
        if (session != null) return
        // 上一次的空白还在收:停在现在这个高度,这一次接着用(马上收掉的话列表会在手指下面跳一下)
        slackRelease?.cancel()
        slackRelease = null
        val anchor = findAnchor(centroid)
        val s = Session(ZoomGestureStats(ReadingText.scale, System.nanoTime()), PinchScale(ReadingText.scale), centroid.x, centroid.y, anchor).also {
            it.stats.anchorKind = kind(anchor)
            it.anchorIndex = anchor?.let { a -> target.indexOf(a.key) } ?: -1
        }
        session = s
        pinching = true
        // 不管现在离末尾多远,先在末尾垫一屏高的空白:它在最后一项下面,看不见,也不挪动任何东西
        // (以前只在"正好在最底下"时垫,离底还差一点时字一变小列表就滚不动了,那几帧字离开手指几百像素)。
        // 马上重排一次,这一次捏的第一档就有空白可用
        container?.takeIf { it.isAttached }?.let { c ->
            val h = c.size.height.toFloat()
            if (endSlackPx < h) {
                endSlackPx = h
                s.stats.slackPreset = true
                relayout()
            }
        }
        onPinchStart?.invoke(anchor?.key)
    }

    /** 手指动了:中心到了窗口坐标 ([targetX], [targetY])(已经加上换手指时的偏移),张开了 [ratio] 倍 */
    internal fun update(targetX: Float, targetY: Float, ratio: Float) {
        val s = session ?: return
        s.targetX = targetX
        s.targetY = targetY
        applyScale(s, s.pinch.onSpread(ratio))
    }

    private fun applyScale(s: Session, q: Float) {
        val before = ReadingText.scale
        if (q != before) {
            ReadingText.setScale(null, q, persist = false)
            s.stats.onStep(q)
            drawTick++
            haptic(ReadingZoomMath.tick(before, q))
            // 字号变了:等这一帧重新排版后(onGloballyPositioned,画之前)再校正 —— 现在的排版还是老字号的
        } else {
            // 只是平移:现在就把锚点挪回手指下面
            correctNow()
        }
    }

    /** 手抬起来了(剩不到两根手指) */
    internal fun end() {
        val s = session ?: return
        s.stats.liftNs = System.nanoTime()
        ReadingText.setScale(app, ReadingText.scale, persist = true)
        val sc = scope
        if (sc == null) { finish(s); return }
        sc.launch {
            // 等最后一档的排版落定(两帧),最后校正一次、量一次:这就是手抬起来时的位置
            withFrameNanos { }
            withFrameNanos { }
            finish(s)
        }
    }

    private fun finish(s: Session) {
        if (session !== s) return
        correctNow()
        s.stats.releaseErrPx = anchorY(s)?.let { it - s.targetY }
        session = null
        pinching = false
        onPinchEnd?.invoke(s.anchor?.key)
        // 看不见的空白马上去掉(画面不动);剩下看得见的慢慢收,收完再量一次"停稳以后"的误差、写日志
        trimSlack()
        s.stats.springTopPx = startSlackPx
        s.stats.springEndPx = endSlackPx
        val sc = scope
        if (!busy || sc == null) {
            startSlackPx = 0f
            endSlackPx = 0f
            s.stats.finalErrPx = anchorY(s)?.let { it - s.targetY }
            Logger.i(tag, s.stats.line(System.nanoTime()))
            return
        }
        slackRelease = sc.launch {
            var done = false
            try {
                val top0 = startSlackPx
                val end0 = endSlackPx
                animate(1f, 0f, animationSpec = tween(SLACK_RELEASE_MS)) { f, _ ->
                    startSlackPx = top0 * f
                    endSlackPx = end0 * f
                }
                startSlackPx = 0f
                endSlackPx = 0f
                // 等收完以后的排版落定,量停稳以后的位置
                withFrameNanos { }
                withFrameNanos { }
                s.stats.finalErrPx = anchorY(s)?.let { it - s.targetY }
                done = true
            } finally {
                if (!done) s.stats.springCut = true
                Logger.i(tag, s.stats.line(System.nanoTime()))
            }
        }
    }

    /**
     * 手抬起来了:开头、末尾垫的空白里看不见的那截马上去掉(画面一点不动),只留下屏幕上看得见的那截再慢慢收。
     * 末尾:空白在最后一项下面,看不见的部分去掉不影响滚动位置。
     * 开头:空白在第一项上面,去掉多少内容就往上挪多少 —— 同时往回滚同样多抵掉。
     */
    private fun trimSlack() {
        val c = container?.takeIf { it.isAttached } ?: return
        if (startSlackPx <= 0f && endSlackPx <= 0f) return
        val (topGap, endGap) = target.slackGaps(c, startSlackPx, endSlackPx)
        val keepTop = ReadingZoomMath.visiblePart(startSlackPx, topGap)
        val keepEnd = ReadingZoomMath.visiblePart(endSlackPx, endGap)
        val dropTop = startSlackPx - keepTop
        if (dropTop < 0.5f && endSlackPx - keepEnd < 0.5f) return
        startSlackPx = if (keepTop < 0.5f) 0f else keepTop
        endSlackPx = if (keepEnd < 0.5f) 0f else keepEnd
        correcting = true
        try {
            Snapshot.sendApplyNotifications()
            if (dropTop >= 0.5f) target.scrollNow(-dropTop)
            remeasurement?.forceRemeasure()
        } catch (e: IllegalStateException) {
            Logger.w(tag, "收空白这一下没做成: ${e.javaClass.simpleName}")
        } finally {
            correcting = false
        }
    }

    // ------------------------------------------------------------------ 排版后的校正

    /** 容器排好版了(还没画) */
    internal fun onContainerPositioned(c: LayoutCoordinates) {
        container = c
        if (session != null) correctNow()
    }

    /** 某个登记过的文字排好版了:是锚点就校正 */
    internal fun onAnchorPositioned(e: AnchorEntry) {
        val a = session?.anchor as? Anchor.OnText ?: return
        if (a.id == e.id) correctNow()
    }

    /** 把锚点滚回目标(同步:滚完马上重新量一次布局,这一帧画出来的就是校正后的) */
    internal fun correctNow() {
        if (correcting) return
        val s = session ?: return
        // 锚点那一项被挤出了屏幕(字号一下变了很多,它下面/上面那截一下长出去一屏):先按记着的序号估计着滚回来
        val y = anchorY(s) ?: bringBack(s)
        if (y == null) {
            // 锚点那一项没了(实时行定稿成了段、那句被忘掉了):就地换一个 —— 现在手指下面的那个字。
            // 换的这一下没有校正(本来就跳了),之后按新的锚点接着定位
            val again = findAnchor(Offset(s.targetX, s.targetY))
            if (again != null) {
                s.anchor = again
                s.stats.reanchors++
                s.stats.anchorKind = kind(again)
            }
            return
        }
        s.anchor?.let { a -> target.indexOf(a.key)?.let { s.anchorIndex = it } }
        val d = ReadingZoomMath.correction(y, s.targetY)
        var after = y
        val used = if (d != 0f) scrollNow(d) else null
        if (used != null) {
            val short = ReadingZoomMath.shortfall(d, used)
            if (short > 0f) {
                // 要往后滚、却已经到底了(预先垫的一屏也用完了):末尾再垫差的那一截,马上重排,再滚过去
                endSlackPx += short
                s.stats.onSlack(endSlackPx)
                if (relayout()) scrollNow(short)
            } else if (short < 0f) {
                // 要往前滚、却已经到顶了(字变小,上面那截缩短了,锚点往上溜):开头垫上差的那一截。
                // 空白加在第一项上面,内容正好往下挪这么多 —— 就是要的校正,不用再滚
                startSlackPx += -short
                s.stats.onStartSlack(startSlackPx)
                relayout()
            }
            after = anchorY(s) ?: y
            drawTick++
        }
        s.stats.onError(y - s.targetY, after - s.targetY)
    }

    /** 滚 [px] 并马上重新排版(这一帧画出来的就是滚过的)。返回实际滚了多少;做不成返回 null */
    private fun scrollNow(px: Float): Float? {
        val was = correcting
        correcting = true
        return try {
            val used = target.scrollNow(px)
            remeasurement?.forceRemeasure()
            used
        } catch (e: IllegalStateException) {
            // 万一排版正在进行中不让强制重排:这一帧不校正,下一帧(帧循环)再来
            Logger.w(tag, "缩放校正这一帧没做成: ${e.javaClass.simpleName}")
            null
        } finally {
            correcting = was
        }
    }

    /** 垫的空白改了:马上重排(空白是排版时读的,重排完这一帧就用上了)。做不成返回 false */
    private fun relayout(): Boolean {
        val was = correcting
        correcting = true
        return try {
            Snapshot.sendApplyNotifications()
            remeasurement?.forceRemeasure()
            true
        } catch (e: IllegalStateException) {
            Logger.w(tag, "垫空白后重排没做成: ${e.javaClass.simpleName}")
            false
        } finally {
            correcting = was
        }
    }

    /** 锚点那一项不在屏幕上:按它上次的序号估计它在哪(用屏幕上各行的平均高度),滚过去,最多试三次 */
    private fun bringBack(s: Session): Float? {
        if (s.anchor == null || s.anchorIndex < 0) return null
        repeat(3) {
            val c = container?.takeIf { it.isAttached } ?: return null
            val top = target.estimateTop(s.anchorIndex, c) ?: return null
            if (scrollNow(c.localToWindow(Offset(0f, top)).y - s.targetY) == null) return null
            s.stats.broughtBack++
            anchorY(s)?.let { return it }
        }
        return null
    }

    /**
     * 锚点现在在窗口里的 y;锚点那一项已经不在屏幕上了(被删了)就 null。
     * [live] = true:滚动 Column 按滚动状态现在的值算(刚滚过、还没重新摆放时也是滚过以后的位置,校正不会重复滚);
     * false:按实际摆着的位置(= 这一帧画出来的样子,日志里"画出来的帧"用它)。懒列表两种一样。
     */
    private fun anchorY(s: Session, live: Boolean = true): Float? {
        val c = container?.takeIf { it.isAttached } ?: return null
        return when (val a = s.anchor) {
            null -> null
            is Anchor.OnText -> {
                if (!target.isShown(a.key)) return null
                val e = anchors[a.id]
                val coords = e?.coords?.takeIf { it.isAttached }
                val layout = e?.layout
                if (coords == null || layout == null || layout.layoutInput.text.isEmpty()) itemY(c, a.key, 0.5f)
                else {
                    val ch = a.char.coerceIn(0, layout.layoutInput.text.length - 1)
                    val line = layout.getLineForOffset(ch)
                    textY(c, coords, ReadingZoomMath.pointIn(layout.getLineTop(line), layout.getLineBottom(line), a.frac), live)
                }
            }
            is Anchor.OnItem -> itemY(c, a.key, a.frac)
        }
    }

    /**
     * 文字里 [y] 处在窗口里的 y。滚动 Column 的滚动量是在"摆放"时才用上的:在排版回调里滚了一下,
     * 文字的实际位置要到下一次摆放才变 —— 这时按"内容里的位置 − 滚动状态现在的值"算,才是滚过以后的位置。
     */
    private fun textY(c: LayoutCoordinates, coords: LayoutCoordinates, y: Float, live: Boolean): Float {
        val top = target.contentTop()
        val cc = content?.takeIf { it.isAttached }
        if (live && top != null && cc != null) {
            val inContent = cc.localPositionOf(coords, Offset(0f, y)).y
            return c.localToWindow(Offset(0f, top + inContent)).y
        }
        return coords.localToWindow(Offset(0f, y)).y
    }

    private fun itemY(c: LayoutCoordinates, key: Any, frac: Float): Float? {
        val hit = target.itemWithKey(key, c) ?: return null
        return c.localToWindow(Offset(0f, hit.top + hit.size * frac)).y
    }

    /** 两指中心下面是什么:先找登记过的文字(竖着罩住中心的,横着离中心最近的),没有就找那一项 */
    private fun findAnchor(p: Offset): Anchor? {
        val c = container?.takeIf { it.isAttached } ?: return null
        var best: AnchorEntry? = null
        var bestDx = Float.MAX_VALUE
        for (e in anchors.values) {
            val coords = e.coords?.takeIf { it.isAttached } ?: continue
            if (e.layout == null || !target.isShown(e.id.key)) continue
            val topLeft = coords.localToWindow(Offset.Zero)
            val h = coords.size.height
            val w = coords.size.width
            if (p.y < topLeft.y || p.y > topLeft.y + h) continue
            val dx = when {
                p.x < topLeft.x -> topLeft.x - p.x
                p.x > topLeft.x + w -> p.x - topLeft.x - w
                else -> 0f
            }
            if (dx < bestDx) { bestDx = dx; best = e }
        }
        val e = best
        val layout = e?.layout
        val coords = e?.coords
        if (e != null && layout != null && coords != null && layout.layoutInput.text.isNotEmpty()) {
            val local = coords.windowToLocal(p)
            val line = layout.getLineForVerticalPosition(local.y)
            val start = layout.getLineStart(line)
            val endExcl = layout.getLineEnd(line, visibleEnd = true).coerceAtLeast(start + 1)
            // 换行处 getOffsetForPosition 可能给出下一行的第一个字:夹回这一行
            val ch = layout.getOffsetForPosition(local).coerceIn(start, endExcl - 1)
            val frac = ReadingZoomMath.fractionIn(local.y, layout.getLineTop(line), layout.getLineBottom(line))
            return Anchor.OnText(e.id, ch, frac)
        }
        val local = c.windowToLocal(p)
        val hit = target.itemAt(local.y, c) ?: return null
        return Anchor.OnItem(hit.key, ReadingZoomMath.fractionIn(local.y, hit.top, hit.top + hit.size))
    }

    private fun kind(a: Anchor?) = when (a) {
        is Anchor.OnText -> "字"
        is Anchor.OnItem -> "项"
        null -> "无"
    }

    private fun haptic(t: ReadingZoomMath.Tick) {
        val v = view ?: return
        when (t) {
            // 回到 100%:轻轻一下(TICK)。原来用的 CLOCK_TICK 是 TEXTURE_TICK,很多手机上弱到摸不出来或者干脆不震
            ReadingZoomMath.Tick.DEFAULT -> v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            // 碰到上下限:比 100% 那下稍实一点(CLICK),"到头了"和"回到正常"摸得出不一样
            ReadingZoomMath.Tick.LIMIT -> v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            ReadingZoomMath.Tick.NONE -> {}
        }
    }

    // ------------------------------------------------------------------ 调试动作(S9)

    /**
     * 调试动作走的路:锚点 = 容器里 [at](0 顶 … 1 底)高度、水平居中处,分 [steps] 步换到 [to],每步等两帧。
     * 和手指捏走同一套 begin / 换字号 / 校正 / end,所以日志里那行误差一样能看。
     */
    internal suspend fun debugZoom(to: Float, steps: Int, at: Float): String {
        val c = container?.takeIf { it.isAttached } ?: return "这一页的列表还没排出来"
        if (session != null) return "正在缩放,没做"
        val p = c.localToWindow(Offset(c.size.width / 2f, c.size.height * at.coerceIn(0f, 1f)))
        onFirstDown?.invoke()
        begin(p)
        val s = session ?: return "没开始"
        val from = ReadingText.scale
        val n = steps.coerceIn(1, 100)
        for (i in 1..n) {
            val q = ReadingZoomMath.quantize(from + (to - from) * i / n)
            s.pinch.set(q)
            applyScale(s, q)
            withFrameNanos { }
            withFrameNanos { }
        }
        end()
        return "${ReadingZoomMath.percent(from)}% → ${ReadingZoomMath.percent(ReadingText.scale)}%(${s.stats.anchorKind})"
    }

    // ------------------------------------------------------------------ 修饰符

    internal val passiveModifier: Modifier = Modifier
        .then(object : RemeasurementModifier {
            override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
                this@ReadingZoom.remeasurement = remeasurement
            }
        })
        .onGloballyPositioned { onContainerPositioned(it) }
        .drawWithContent {
            drawContent()
            // 只为日志:画的时候锚点离手指中心多远(读的布局就是这一帧画出来的样子)
            @Suppress("UNUSED_EXPRESSION") drawTick
            val s = session
            if (s != null && !correcting) anchorY(s, live = false)?.let { s.stats.onDrawn(it - s.targetY) }
        }

    internal val contentModifier: Modifier = Modifier.onPlaced { content = it }

    /**
     * 滚动 Column 的内容外面套的开头 / 末尾空白(见 [startSlackPx])。在排版时读(不是组合时),
     * 改了以后强制重排一次就用上。平时两个都是 0,什么都不变
     */
    internal val slackModifier: Modifier = Modifier.layout { measurable, constraints ->
        val top = startSlackPx.roundToInt()
        val bottom = endSlackPx.roundToInt()
        val p = measurable.measure(constraints)
        val h = (p.height + top + bottom).coerceAtMost(if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE)
        layout(p.width, h) { p.place(0, top) }
    }

    internal val gestureModifier: Modifier = Modifier.pointerInput(this) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            onFirstDown?.invoke()
            var active = false
            var tookOver = false
            var lastSpread = 0f
            var ids: Set<PointerId> = emptySet()
            var carry = 0f   // 换了手指(加一根、抬一根)时中心会跳:记下目标和新中心的差,内容不跟着跳
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                val down = ev.changes.filter { it.pressed }
                if (down.isEmpty()) break
                if (down.size >= 2) {
                    val xs = FloatArray(down.size) { down[it].position.x }
                    val ys = FloatArray(down.size) { down[it].position.y }
                    val (cx, cy) = ReadingZoomMath.centroid(xs, ys)
                    val spread = ReadingZoomMath.spread(xs, ys)
                    val c = container?.takeIf { it.isAttached }
                    val win = c?.localToWindow(Offset(cx, cy)) ?: Offset(cx, cy)
                    val nowIds = down.map { it.id }.toSet()
                    if (!active) {
                        if (c != null && session == null) {
                            active = true
                            tookOver = true
                            begin(win)
                            lastSpread = spread
                            ids = nowIds
                            carry = 0f
                        }
                    } else if (nowIds != ids) {
                        // 手指换了:重新起算张开的比例,目标不动
                        ids = nowIds
                        lastSpread = spread
                        carry = (session?.targetY ?: win.y) - win.y
                    } else {
                        val ratio = if (lastSpread > 1f && spread > 1f) spread / lastSpread else 1f
                        if (spread > 1f) lastSpread = spread
                        update(win.x, win.y + carry, ratio)
                    }
                } else if (active) {
                    active = false
                    end()
                }
                // 缩放开始以后,一直到所有手指都抬起来,事件都吃掉:剩下的那根手指不该接着滚动列表
                if (tookOver) ev.changes.forEach { it.consume() }
            }
            if (active) end()
        }
    }
}

/** 一段登记过的文字:哪一项([key])里的第几段([slot]) */
internal data class AnchorId(val key: Any, val slot: Int)

internal class AnchorEntry(val id: AnchorId) {
    var coords: LayoutCoordinates? = null
    var layout: TextLayoutResult? = null
}

/** 能缩放的滚动容器:懒列表或者普通的滚动 Column */
internal interface ZoomTarget {
    class Hit(val key: Any, val top: Float, val size: Int)

    /** 容器里 y 处的那一项(容器坐标);夹缝里取最近的 */
    fun itemAt(y: Float, c: LayoutCoordinates): Hit?
    fun itemWithKey(key: Any, c: LayoutCoordinates): Hit?
    /** 这个 key 的项现在的序号(只看屏幕上的;不在屏幕上 null) */
    fun indexOf(key: Any): Int? = null
    /** 这一项现在在屏幕上(排好、摆上了)。懒列表预先组合好、还没摆上的项位置不对,不能拿来当锚点 */
    fun isShown(key: Any): Boolean = true
    /** 不在屏幕上的第 [index] 项大概在哪(项顶,容器坐标):用屏幕上各项的平均高度往外推。在屏幕上或估不了时 null */
    fun estimateTop(index: Int, c: LayoutCoordinates): Float? = null
    /** 现在就滚 [px](正数 = 内容往上走) */
    fun scrollNow(px: Float): Float
    /** 滚动 Column:内容的顶现在(按滚动状态,不管摆没摆好)在容器坐标的哪儿;懒列表 null */
    fun contentTop(): Float? = null
    /**
     * 开头 / 末尾垫的空白([start]、[end] 像素)各有多少在屏幕外面(见 [ReadingZoomMath.visiblePart];可以比空白本身大):
     * 开头 = 滚过去的量(空白从顶上往下数,先滚出去的是它);末尾 = 还能往后滚多少(在屏幕下面的那截)。
     * 那一头根本不在屏幕上时给 [Float.MAX_VALUE]
     */
    fun slackGaps(c: LayoutCoordinates, start: Float, end: Float): Pair<Float, Float>
}

internal class LazyListZoomTarget(private val state: LazyListState) : ZoomTarget {
    override fun itemAt(y: Float, c: LayoutCoordinates): ZoomTarget.Hit? {
        val info = state.layoutInfo
        var best: ZoomTarget.Hit? = null
        var bestD = Float.MAX_VALUE
        for (it in info.visibleItemsInfo) {
            // item.offset 从内容区(去掉顶上留白)算起;换成容器坐标要减 viewportStartOffset(= -顶上留白)
            val top = (it.offset - info.viewportStartOffset).toFloat()
            val d = when {
                y < top -> top - y
                y > top + it.size -> y - top - it.size
                else -> 0f
            }
            if (d < bestD) { bestD = d; best = ZoomTarget.Hit(it.key, top, it.size) }
        }
        return best
    }

    override fun itemWithKey(key: Any, c: LayoutCoordinates): ZoomTarget.Hit? {
        val info = state.layoutInfo
        val it = info.visibleItemsInfo.firstOrNull { i -> i.key == key } ?: return null
        return ZoomTarget.Hit(it.key, (it.offset - info.viewportStartOffset).toFloat(), it.size)
    }

    override fun indexOf(key: Any): Int? = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.index

    override fun isShown(key: Any): Boolean = indexOf(key) != null

    override fun estimateTop(index: Int, c: LayoutCoordinates): Float? {
        val info = state.layoutInfo
        val items = info.visibleItemsInfo
        if (items.isEmpty() || index >= info.totalItemsCount) return null
        val first = items.first()
        val last = items.last()
        if (index in first.index..last.index) return null
        val gap = info.mainAxisItemSpacing
        val avg = items.sumOf { it.size }.toFloat() / items.size + gap
        return if (index > last.index) {
            (last.offset - info.viewportStartOffset + last.size + gap) + (index - last.index - 1) * avg
        } else {
            (first.offset - info.viewportStartOffset) - (first.index - index) * avg
        }
    }

    override fun scrollNow(px: Float): Float = state.dispatchRawDelta(px)

    override fun slackGaps(c: LayoutCoordinates, start: Float, end: Float): Pair<Float, Float> {
        val info = state.layoutInfo
        val items = info.visibleItemsInfo
        if (items.isEmpty()) return 0f to 0f
        val height = (info.viewportEndOffset - info.viewportStartOffset).toFloat()
        // 开头:第一项在屏幕上时,它的顶 = 顶上留白(空白 + 原来的留白)− 滚过去的量 → 滚过去的量 = 留白 − 第一项的顶
        val first = items.first()
        val topGap = if (first.index == 0) {
            val before = -info.viewportStartOffset.toFloat()
            before - (first.offset - info.viewportStartOffset).toFloat()
        } else Float.MAX_VALUE
        // 末尾:最后一项在屏幕上时,空白从"最后一项的底 + 原来的底部留白"开始,在屏幕里的是从那儿到屏幕底
        val last = items.last()
        val endGap = if (last.index == info.totalItemsCount - 1) {
            val baseAfter = info.afterContentPadding - end
            val slackTop = (last.offset - info.viewportStartOffset + last.size).toFloat() + baseAfter
            end - (height - slackTop)
        } else Float.MAX_VALUE
        return topGap to endGap
    }
}

internal class ScrollStateZoomTarget(private val state: ScrollState, private val zoom: ReadingZoom) : ZoomTarget {
    // 没有"项":整段内容算一项(去掉开头、末尾临时垫的空白:空白一变,"内容里的比例"不能跟着变)
    override fun itemAt(y: Float, c: LayoutCoordinates): ZoomTarget.Hit {
        val top = zoom.startSlackPx.roundToInt()
        val end = zoom.endSlackPx.roundToInt()
        return ZoomTarget.Hit(CONTENT_KEY, (top - state.value).toFloat(), (c.size.height + state.maxValue - top - end).coerceAtLeast(1))
    }

    override fun itemWithKey(key: Any, c: LayoutCoordinates): ZoomTarget.Hit? =
        if (key == CONTENT_KEY) itemAt(0f, c) else null

    override fun scrollNow(px: Float): Float {
        val used = state.dispatchRawDelta(px)
        // 让"滚动值变了 → 要重新摆放"马上登记上(不等下一帧开头才发通知):这一帧画之前的那次排版就能摆到新位置
        Snapshot.sendApplyNotifications()
        return used
    }

    override fun contentTop(): Float = -state.value.toFloat()

    override fun slackGaps(c: LayoutCoordinates, start: Float, end: Float): Pair<Float, Float> =
        state.value.toFloat() to (state.maxValue - state.value).toFloat()

    companion object {
        const val CONTENT_KEY = "__reading_content__"
    }
}

/** 懒列表用的缩放控制器。[tag] 是日志 tag,也是调试动作找页面用的名字(如 "Timeline") */
@Composable
fun rememberReadingZoom(state: LazyListState, tag: String): ReadingZoom = rememberZoom(tag, state) { LazyListZoomTarget(state) }

/** Column + verticalScroll 用的缩放控制器(见 [ReadingZoom] 的说明:修饰符要放在 verticalScroll 外层) */
@Composable
fun rememberReadingZoom(state: ScrollState, tag: String): ReadingZoom = rememberZoom(tag, state) { ScrollStateZoomTarget(state, it) }

@Composable
private fun rememberZoom(tag: String, state: Any, target: (ReadingZoom) -> ZoomTarget): ReadingZoom {
    val app = LocalContext.current.applicationContext
    // 按滚动状态一起记:页面换了一个新的滚动状态(比如重建了列表),控制器也换,不拿着旧的那个滚
    val zoom = remember(tag, state) { ReadingZoom(target, tag, app) }
    zoom.view = LocalView.current
    zoom.scope = rememberCoroutineScope()
    // 校正的后备:正常情况下排好版就校正了(同一帧);万一哪一帧没收到排版回调,下一帧在这里补上
    LaunchedEffect(zoom) {
        snapshotFlow { zoom.pinching }.collectLatest { on ->
            while (on) {
                withFrameNanos { }
                zoom.correctNow()
            }
        }
    }
    // 调试动作(S9):只认发给这一页的
    LaunchedEffect(zoom) {
        ReadingZoomDebug.requests.collect { r ->
            if (!r.tag.equals(tag, ignoreCase = true)) return@collect
            val result = zoom.debugZoom(r.scale, r.steps, r.at)
            Logger.i(tag, "调试缩放: $result")
        }
    }
    DisposableEffect(zoom) {
        ReadingZoomDebug.shown(tag, true)
        onDispose {
            ReadingZoomDebug.shown(tag, false)
            zoom.anchors.clear()
        }
    }
    return zoom
}

/**
 * 把列表(或滚动 Column)接上双指缩放。设置里关了双指缩放时只留下不改变行为的那部分(记位置),
 * 两根手指照常滚动。一定要放在列表自己的滚动修饰符外层(LazyColumn 的 modifier 参数本来就在外层)。
 * 要在组合里调用(读 [ReadingText.pinchEnabled],开关一变就换)。
 */
fun Modifier.readingPinchZoom(zoom: ReadingZoom): Modifier =
    this.then(zoom.passiveModifier).then(if (ReadingText.pinchEnabled) zoom.gestureModifier else Modifier)

/**
 * 滚动 Column 用这个代替 `verticalScroll(state)`:外层接上双指缩放,里面记下内容的位置
 * (滚动值在摆放时才用上,定位要按"内容里的位置 − 现在的滚动值"算,见 [ReadingZoom.textY])。
 * [zoom] 要是 `rememberReadingZoom(state, tag)` 给的。
 */
fun Modifier.readingZoomScroll(zoom: ReadingZoom, state: ScrollState): Modifier =
    this.readingPinchZoom(zoom).verticalScroll(state).then(zoom.contentModifier).then(zoom.slackModifier)

/** 登记一段文字给缩放定位用:把 [modifier] 和 [onTextLayout] 都交给那个 Text */
class ReadingAnchor internal constructor(val modifier: Modifier, val onTextLayout: (TextLayoutResult) -> Unit) {
    companion object {
        /** 不在缩放区域里时:什么都不做 */
        val NONE = ReadingAnchor(Modifier) {}
    }
}

/**
 * 在 [ReadingTextScope] 里登记一段文字([key] = 它所在那一项的 key,和 LazyColumn 的 item key 一样;
 * 同一项里有几段文字时用 [slot] 区分)。双指缩放时手指下面如果是这段文字,就按手指下的那个字定位。
 * 不在带控制器的 [ReadingTextScope] 里时返回 [ReadingAnchor.NONE]。
 */
@Composable
fun rememberReadingAnchor(key: Any, slot: Int = 0): ReadingAnchor {
    val zoom = LocalReadingScope.current?.zoom ?: return ReadingAnchor.NONE
    val entry = remember(zoom, key, slot) { AnchorEntry(AnchorId(key, slot)) }
    DisposableEffect(zoom, entry) {
        zoom.anchors[entry.id] = entry
        onDispose { if (zoom.anchors[entry.id] === entry) zoom.anchors.remove(entry.id) }
    }
    return remember(zoom, entry) {
        ReadingAnchor(
            // onPlaced:排版当时就拿到位置(强制重排后马上能用);onGloballyPositioned:排完以后的校正时机
            Modifier.onPlaced { entry.coords = it }.onGloballyPositioned { entry.coords = it; zoom.onAnchorPositioned(entry) },
        ) { entry.layout = it }
    }
}

/**
 * 捏的时候顶上的百分比小标签("120%"),手抬起来一秒后淡出。放在 [ReadingTextScope] 外面(它自己不跟着放大)。
 * 读屏不念它(读屏开着时两根手指是滚动,用不了捏;一档一档念也太吵) —— 读屏用户在设置 → 显示里用滑块调。
 */
@Composable
fun ReadingZoomChip(zoom: ReadingZoom, modifier: Modifier = Modifier) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(zoom.pinching) {
        if (zoom.pinching) visible = true
        else { delay(CHIP_LINGER_MS); visible = false }
    }
    AnimatedVisibility(visible = visible, enter = fadeIn(tween(120)), exit = fadeOut(tween(300)), modifier = modifier) {
        Text(
            text = "${ReadingText.percent()}%",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.inverseOnSurface,
            modifier = Modifier
                .clearAndSetSemantics { }
                .shadow(2.dp, MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.inverseSurface, MaterialTheme.shapes.small)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

private const val CHIP_LINGER_MS = 1_000L

/** 手抬起来以后,末尾临时垫的空白用多久收掉 */
private const val SLACK_RELEASE_MS = 350

/**
 * 懒列表用这个包一下自己的 contentPadding:开头、末尾加上捏的时候临时垫的空白(见 [ReadingZoom.startSlackPx])。
 * 空白在排版时才读(LazyColumn 在排版时算 contentPadding),改了马上强制重排就用上,不等下一次组合。平时就是 [base]。
 */
@Composable
fun ReadingZoom.contentPadding(base: PaddingValues): PaddingValues {
    val density = LocalDensity.current
    return remember(this, base, density) { SlackPadding(base, this, density) }
}

private class SlackPadding(private val base: PaddingValues, private val zoom: ReadingZoom, private val density: Density) : PaddingValues {
    override fun calculateTopPadding(): Dp = base.calculateTopPadding() + with(density) { zoom.startSlackPx.toDp() }
    override fun calculateBottomPadding(): Dp = base.calculateBottomPadding() + with(density) { zoom.endSlackPx.toDp() }
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = base.calculateLeftPadding(layoutDirection)
    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = base.calculateRightPadding(layoutDirection)
}

/** 调试动作(S9)的请求:MainActivity 发,对应 tag 的页面(正显示着的)收 */
internal object ReadingZoomDebug {
    class Request(val tag: String, val scale: Float, val steps: Int, val at: Float)

    val requests = MutableSharedFlow<Request>(extraBufferCapacity = 4)

    /** 现在在界面上的页面(按 tag,不分大小写):发给没显示着的页面没人收,调试动作要说清楚 */
    private val showing = HashMap<String, Int>()

    @Synchronized internal fun shown(tag: String, on: Boolean) {
        val k = tag.lowercase()
        val n = (showing[k] ?: 0) + if (on) 1 else -1
        if (n > 0) showing[k] = n else showing.remove(k)
    }

    @Synchronized fun isShown(tag: String): Boolean = (showing[tag.lowercase()] ?: 0) > 0
}
