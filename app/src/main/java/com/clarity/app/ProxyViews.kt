package com.clarity.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.pow
import kotlin.math.roundToInt

/** 策略页的视图：列表（一行一个）/ 小卡片（两列） */
object PxView {
    val OPTIONS = listOf(
        Triple("list", "列表", Glyph.ListView),
        Triple("small", "小卡片", Glyph.GridView),
    )
    var mode by mutableStateOf(runCatching { Prefs.get("px.view") }.getOrNull() ?: "small")
        private set
    fun set(m: String) { mode = m; Prefs.set("px.view", m) }
}

/** 小卡片：图标 + 名称 + 当前节点；点按同样变形成浮层 */
@Composable
internal fun GroupTile(vm: AppVm, g: String, p: Px, modifier: Modifier, onOpen: (Rect) -> Unit) {
    var rect by remember { mutableStateOf(Rect.Zero) }
    val src = remember { MutableInteractionSource() }
    Row(
        modifier
            .onGloballyPositioned { val b = it.boundsInRoot(); rect = b; if (PxPop.group == g) PxPop.origin = b }
            .graphicsLayer { alpha = PxPop.cardAlpha(g) }
            .pressScale(src, 0.96f)
            .clip(RoundedCornerShape(Dim.CardRadius)).background(Card)
            .heightIn(min = 66.dp)
            .clickable(interactionSource = src, indication = LocalIndication.current) { onOpen(rect) }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (IconStyle.show) { GroupIcon(g, p.icon, 38.dp); SpacerW(10.dp) }
        Column(Modifier.weight(1f)) {
            Text(g, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TileSub(p.now ?: p.type, vm.delayOf(g))
        }
    }
}

/** 小卡片第二行：当前节点 + 右侧延迟数字（与节点卡同样的配色）；浮层头部用同一个，收回时逐像素对齐 */
@Composable
internal fun TileSub(now: String, ms: Int?, numAlpha: () -> Float = { 1f }) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(now, Modifier.weight(1f), color = Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (ms != null) {
            SpacerW(6.dp)
            Text(
                if (ms == -1) "直连" else if (ms <= 0) "超时" else ms.toString(),
                Modifier.graphicsLayer { alpha = numAlpha() },
                color = delayColor(ms), fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            )
        }
    }
}

private fun mixF(a: Float, b: Float, t: Float) = a + (b - a) * t

/**
 * 液态玻璃菜单：从 ··· 按钮本身「溢出」——先鼓成一个圆形水滴，再舒展成圆角面板；关闭时原路收回按钮。
 * [anchor] 是按钮在根坐标系里的位置。
 */
@Composable
fun MorphMenu(
    open: Boolean,
    anchor: Rect,
    options: List<Triple<String, String, ImageVector>>,
    selected: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val prog = remember { Animatable(0f) }
    var alive by remember { mutableStateOf(false) }
    LaunchedEffect(open) {
        if (open) {
            alive = true
            prog.animateTo(1f, if (Motion.on) spring<Float>(dampingRatio = 0.72f, stiffness = 340f) else snap<Float>())
        } else if (alive) {
            prog.animateTo(0f, if (Motion.on) spring<Float>(dampingRatio = 1f, stiffness = 560f) else snap<Float>())
            alive = false
        }
    }
    if (!alive && !open) return
    BackHandler(enabled = open) { onDismiss() }

    val d = LocalDensity.current
    var hostOff by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { hostOff = it.positionInRoot() }) {
        val a = anchor.translate(-hostOff)
        val w = constraints.maxWidth.toFloat()
        val itemH = with(d) { 48.dp.toPx() }
        val vpad = with(d) { 8.dp.toPx() }
        val tw = with(d) { 196.dp.toPx() }
        val th = itemH * options.size + vpad * 2
        val right = a.right.coerceAtMost(w - with(d) { 8.dp.toPx() })
        val target = Rect(right - tw, a.top, right, a.top + th)
        val r1 = with(d) { 24.dp.toPx() }
        val dark = ThemeState.dark

        // 当前形状：宽度先慢后快、高度先快，前半段近似圆形水滴并向左下漂移
        fun shape(t0: Float): Pair<Rect, Float> {
            val t = t0.coerceAtLeast(0f)
            val tc = t.coerceIn(0f, 1f)
            val tw0 = tc.pow(1.6f)
            val th0 = tc.pow(0.85f)
            val cw = mixF(a.width, tw, tw0) * (if (t > 1f) 1f + (t - 1f) * 0.6f else 1f)
            val ch = mixF(a.height, th, th0) * (if (t > 1f) 1f + (t - 1f) * 0.4f else 1f)
            val r = mixF(a.right, target.right, tc)
            val top = mixF(a.top, target.top, tc)
            val rect = Rect(r - cw, top, r, top + ch)
            val blob = minOf(cw, ch) / 2f
            val cr = mixF(blob, r1, tc.pow(2.2f)).coerceAtMost(minOf(cw, ch) / 2f)
            return rect to cr
        }

        // 透明点按层：点外面关闭
        Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onDismiss() } })
        // 玻璃底：半透明面 + 顶部高光描边 + 投影
        Box(
            Modifier.fillMaxSize().drawBehind {
                val (r, cr) = shape(prog.value)
                val k = prog.value.coerceIn(0f, 1f)
                val c = CornerRadius(cr)
                drawRoundRect(Color.Black.copy(alpha = 0.10f * k), Offset(r.left, r.top + 8.dp.toPx() * k), r.size, c)
                drawRoundRect((if (dark) Color(0xFF2C2922) else Color.White).copy(alpha = 0.93f), r.topLeft, r.size, c)
                val sw = 1.dp.toPx()
                drawRoundRect(
                    Color.White.copy(alpha = if (dark) 0.10f else 0.75f),
                    Offset(r.left + sw / 2, r.top + sw / 2), Size(r.width - sw, r.height - sw),
                    CornerRadius((cr - sw / 2).coerceAtLeast(0f)), style = Stroke(sw),
                )
            },
        )
        // 选项：按最终尺寸排版，裁到当前水滴形状里，后半段淡入
        Box(
            Modifier
                .offset { IntOffset(target.left.roundToInt(), target.top.roundToInt()) }
                .size(with(d) { target.width.toDp() }, with(d) { target.height.toDp() })
                .pointerInput(Unit) { detectTapGestures { } }
                .drawWithContent {
                    val (r, cr) = shape(prog.value)
                    val path = Path().apply { addRoundRect(RoundRect(r.translate(-target.topLeft), CornerRadius(cr))) }
                    clipPath(path) { this@drawWithContent.drawContent() }
                }
                .graphicsLayer { alpha = ((prog.value - 0.4f) / 0.6f).coerceIn(0f, 1f) },
        ) {
            Column(Modifier.fillMaxSize().padding(vertical = 8.dp)) {
                options.forEach { (key, label, icon) ->
                    val on = key == selected
                    Row(
                        Modifier.fillMaxWidth().height(48.dp)
                            .clickable { onPick(key); onDismiss() }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.width(18.dp), contentAlignment = Alignment.Center) {
                            if (on) Icon(Glyph.Check, null, Modifier.size(14.dp), tint = Orange)
                        }
                        SpacerW(8.dp)
                        Icon(icon, null, Modifier.size(18.dp), tint = Ink)
                        SpacerW(12.dp)
                        Text(label, color = Ink, fontSize = 15.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
