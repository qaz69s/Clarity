package com.clarity.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * 策略组浮层（容器变形）：点按策略组卡片，卡片本身「长大」成浮在页面上的节点面板，背景压暗；
 * 关闭时面板缩回原卡片的位置。全部在绘制阶段读进度（背景圆角矩形插值 + 内容裁剪），不逐帧重排。
 */
object PxPop {
    var group by mutableStateOf<String?>(null)
        private set
    var visible by mutableStateOf(false)
        private set
    /** 来源卡片在根坐标系里的位置；列表滚动时由卡片自己更新 */
    var origin by mutableStateOf(Rect.Zero)
    var query by mutableStateOf("")
        private set

    fun open(g: String, from: Rect, q: String) {
        origin = from; query = q; group = g; visible = true
    }
    fun close() { visible = false }
    internal fun done() { if (!visible) group = null }
}

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun mixRect(a: Rect, b: Rect, t: Float) =
    Rect(mix(a.left, b.left, t), mix(a.top, b.top, t), mix(a.right, b.right, t), mix(a.bottom, b.bottom, t))

@Composable
fun GroupPopoverHost(vm: AppVm) {
    val g = PxPop.group ?: return
    val visible = PxPop.visible
    val prog = remember(g) { Animatable(0f) }
    LaunchedEffect(g, visible) {
        if (visible) {
            // 打开：轻微回弹的弹簧（视频里面板到位时有一点点过冲）
            prog.animateTo(1f, if (Motion.on) spring<Float>(dampingRatio = 0.78f, stiffness = 380f) else snap<Float>())
        } else {
            // 关闭：无回弹，快速缩回
            prog.animateTo(0f, if (Motion.on) spring<Float>(dampingRatio = 1f, stiffness = 520f) else snap<Float>())
            PxPop.done()
        }
    }
    BackHandler(enabled = visible) { PxPop.close() }

    val d = LocalDensity.current
    var hostOff by remember { mutableStateOf(Offset.Zero) }
    val navPx = with(d) { navClearance().toPx() }
    val p = vm.P[g]
    val members = vm.members(g, PxPop.query.trim().lowercase())

    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { hostOff = it.positionInRoot() }) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        val pad = with(d) { Dim.Page.toPx() }
        val rows = ((members.size + 1) / 2).coerceAtLeast(1)
        val wantH = with(d) { (68.dp + 62.dp * rows + 14.dp).toPx() }
        val bottomLimit = h - navPx + with(d) { 40.dp.toPx() }
        val maxH = minOf(h * 0.72f, bottomLimit - pad).coerceAtLeast(with(d) { 220.dp.toPx() })
        val tH = wantH.coerceAtMost(maxH)
        val o = PxPop.origin.translate(-hostOff)
        val src = if (o.width <= 0f) Rect(pad, h / 3f, w - pad, h / 3f + with(d) { 62.dp.toPx() }) else o
        val tTop = (src.top - with(d) { 6.dp.toPx() }).coerceIn(pad, (bottomLimit - tH).coerceAtLeast(pad))
        val target = Rect(pad, tTop, w - pad, tTop + tH)
        val r0 = with(d) { Dim.CardRadius.toPx() }
        val r1 = with(d) { 26.dp.toPx() }
        val dark = ThemeState.dark

        // 压暗背景，点按关闭
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer { alpha = prog.value.coerceIn(0f, 1f) }
                .background(Color.Black.copy(alpha = if (dark) 0.5f else 0.26f))
                .pointerInput(Unit) { detectTapGestures { PxPop.close() } },
        )
        // 面板底：从卡片矩形插值到目标矩形，圆角同步放大，带一层柔和投影
        Box(
            Modifier.fillMaxSize().drawBehind {
                val t = prog.value
                val r = mixRect(src, target, t)
                val cr = CornerRadius(mix(r0, r1, t.coerceIn(0f, 1f)))
                val sh = t.coerceIn(0f, 1f)
                drawRoundRect(Color.Black.copy(alpha = 0.06f * sh), Offset(r.left, r.top + 10.dp.toPx() * sh), r.size, cr)
                drawRoundRect(Color.Black.copy(alpha = 0.05f * sh), Offset(r.left, r.top + 3.dp.toPx() * sh), r.size, cr)
                drawRoundRect(Card, r.topLeft, r.size, cr)
            },
        )
        // 内容：按最终尺寸排版，只裁剪到当前插值矩形里，并随进度淡入
        Box(
            Modifier
                .offset { IntOffset(target.left.roundToInt(), target.top.roundToInt()) }
                .size(with(d) { target.width.toDp() }, with(d) { target.height.toDp() })
                .pointerInput(Unit) { detectTapGestures { } }
                .drawWithContent {
                    val t = prog.value
                    val r = mixRect(src, target, t).translate(-target.topLeft)
                    val path = Path().apply { addRoundRect(RoundRect(r, CornerRadius(mix(r0, r1, t.coerceIn(0f, 1f))))) }
                    clipPath(path) { this@drawWithContent.drawContent() }
                },
        ) {
            Column(Modifier.fillMaxSize()) {
                // 头部：与原卡片同一位置起步，位移跟随面板顶端
                Row(
                    Modifier.fillMaxWidth().height(68.dp)
                        .graphicsLayer {
                            val t = prog.value
                            translationY = (src.top - target.top) * (1f - t)
                            alpha = (t * 3f).coerceIn(0f, 1f)
                        }
                        .padding(horizontal = Dim.RowPadH),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GroupIcon(g, p?.icon, Dim.Badge)
                    SpacerW(12.dp)
                    Column(Modifier.weight(1f)) {
                        Text(g, color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text((p?.type ?: "") + " · " + (p?.now ?: "—"), color = Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    SpacerW(8.dp)
                    DelayPill(vm.delayOf(g))
                }
                if (members.isEmpty()) {
                    Text(
                        if (PxPop.query.isNotBlank()) "没有匹配的节点" else "没有节点",
                        Modifier.padding(Dim.RowPadH).graphicsLayer { alpha = ((prog.value - 0.4f) / 0.6f).coerceIn(0f, 1f) },
                        color = Gray, fontSize = Type.Body,
                    )
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 0.dp, bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(members, key = { _, n -> n }) { i, n ->
                            // 节点卡交错淡入 + 上浮；关闭时随进度一起淡出
                            val stag = if (Motion.full) 0.035f * minOf(i, 10) else 0f
                            NodeCard(
                                vm, g, n, p?.testUrl,
                                Modifier.fillMaxWidth().graphicsLayer {
                                    val k = ((prog.value - 0.3f - stag) / 0.45f).coerceIn(0f, 1f)
                                    alpha = k
                                    translationY = (1f - k) * 10.dp.toPx()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
