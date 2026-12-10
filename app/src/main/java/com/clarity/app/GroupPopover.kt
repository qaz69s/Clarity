package com.clarity.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.drawscope.Stroke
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

/** 只露出左上角 w×h 的圆角矩形（随进度每帧换一个实例，graphicsLayer 会重算轮廓） */
private data class PartShape(val x: Float, val w: Float, val h: Float, val r: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(x, 0f, x + w.coerceAtLeast(0f), h.coerceAtLeast(0f), CornerRadius(r)))
}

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

    /** 展开进度（0 = 原卡片，1 = 面板）；原卡片也读它来做交叉淡化 */
    val prog = Animatable(0f)

    /** 原卡片的透明度：只在两端很短的一段和面板交叉淡化，其余时间让位 */
    fun cardAlpha(g: String): Float = if (group != g) 1f else 1f - (prog.value / XF).coerceIn(0f, 1f)

    fun open(g: String, from: Rect, q: String) {
        origin = from; query = q; group = g; visible = true
    }
    fun close() { visible = false }
    internal fun done() { if (!visible) group = null }
}

internal const val XF = 0.005f

private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
private fun mixRect(a: Rect, b: Rect, t: Float) =
    Rect(mix(a.left, b.left, t), mix(a.top, b.top, t), mix(a.right, b.right, t), mix(a.bottom, b.bottom, t))

@Composable
fun GroupPopoverHost(vm: AppVm) {
    val g = PxPop.group ?: return
    val visible = PxPop.visible
    val opening = visible
    val prog = PxPop.prog
    var contentH by remember(g) { mutableStateOf(0f) }
    LaunchedEffect(g, visible) {
        if (visible) {
            // 先等内容量好真实高度再起动画，避免中途目标变化导致整体跳一下
            withTimeoutOrNull(40) { snapshotFlow { contentH }.first { it > 0f } }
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
        val wantH = with(d) { (72.dp + 72.dp * rows + 14.dp).toPx() }
        val bottomLimit = h - navPx + with(d) { 40.dp.toPx() }
        val maxH = minOf(h * 0.72f, bottomLimit - pad).coerceAtLeast(with(d) { 220.dp.toPx() })
        val o = PxPop.origin.translate(-hostOff)
        val src = if (o.width <= 0f) Rect(pad, h / 3f, w - pad, h / 3f + with(d) { 62.dp.toPx() }) else o
        // 展开方向跟着卡片所在的角走：左列向右、右列向左；上半部向下、下半部向上
        val fromRight = src.center.x > w / 2f + 1f
        val growUp = src.center.y > (pad + bottomLimit) / 2f
        val e = with(d) { 6.dp.toPx() }
        // 目标矩形只在布局/绘制阶段读取：量到真实高度时不会让整个浮层重组（下方卡片向上长时不再卡一下）
        fun tgt(): Rect {
            val tH = (if (contentH > 0f) contentH else wantH).coerceAtMost(maxH)
            val tTop = (if (growUp) src.bottom + e - tH else src.top - e).coerceIn(pad, (bottomLimit - tH).coerceAtLeast(pad))
            return Rect(pad, tTop, w - pad, tTop + tH)
        }
        val tW = w - 2 * pad
        val narrow = src.width < (w - 2 * pad) * 0.8f
        // 头部高度 = 原卡片高度：t=0 时头部与原卡片逐像素重合
        val headH = if (o.height > 0f) with(d) { o.height.toDp() } else 68.dp
        val r0 = with(d) { Dim.CardRadius.toPx() }
        val r1 = with(d) { 26.dp.toPx() }
        val dark = ThemeState.dark

        // 面板本身在两端很短的一段里和原卡片交叉淡化：收回到底时看到的就是原卡片，不再“换一下”
        fun xf(t: Float) = (t / XF).coerceIn(0f, 1f)
        // 压暗背景，点按关闭
        // 宿主在 statusBarsPadding 里面：往上多画一截，把状态栏也一起压暗（否则顶部一条是亮的）
        val sbPx = WindowInsets.statusBars.getTop(d).toFloat()
        Box(
            // 不用 graphicsLayer(alpha)：半透明时会开离屏层并裁到自身边界，状态栏那截在动画中被裁掉（先亮后暗）。
            // 直接把进度乘进颜色透明度里画。
            Modifier.fillMaxSize()
                .drawBehind {
                    val up = maxOf(sbPx, hostOff.y)
                    val a = (if (dark) 0.5f else 0.26f) * prog.value.coerceIn(0f, 1f)
                    drawRect(Color.Black.copy(alpha = a), Offset(0f, -up), Size(size.width, size.height + up))
                }
                .pointerInput(Unit) { detectTapGestures { PxPop.close() } },
        )
        // 面板底：从卡片矩形插值到目标矩形，圆角同步放大，带一层柔和投影
        Box(
            Modifier.fillMaxSize().graphicsLayer { alpha = xf(prog.value) }.drawBehind {
                val t = prog.value
                val r = mixRect(src, tgt(), t)
                val cr = CornerRadius(mix(r0, r1, t.coerceIn(0f, 1f)))
                val sh = t.coerceIn(0f, 1f)
                drawRoundRect(Color.Black.copy(alpha = 0.06f * sh), Offset(r.left, r.top + 10.dp.toPx() * sh), r.size, cr)
                drawRoundRect(Color.Black.copy(alpha = 0.05f * sh), Offset(r.left, r.top + 3.dp.toPx() * sh), r.size, cr)
                drawRoundRect(Card, r.topLeft, r.size, cr)
                if (dark) drawRoundRect(Color.White.copy(alpha = 0.08f * sh), r.topLeft, r.size, cr, style = Stroke(1.dp.toPx()))
            },
        )
        // 内容：按最终尺寸排版，整体跟着当前矩形的左上角走（右侧卡片向左长、下方卡片向上长），
        // 并裁到当前矩形里；头部从第一帧就可见，所以不会出现空白卡片，也不会错位叠字
        Box(
            Modifier
                .offset { tgt().let { IntOffset(it.left.roundToInt(), it.top.roundToInt()) } }
                .width(with(d) { tW.toDp() })
                .heightIn(max = with(d) { maxH.toDp() })
                .onSizeChanged { contentH = it.height.toFloat() }
                .graphicsLayer {
                    val t = prog.value
                    val r = mixRect(src, tgt(), t)
                    // 节点区锚在卡片那一侧，只往外“揭开”，不横向滑动
                    translationX = if (fromRight) r.right - tgt().right else r.left - tgt().left
                    translationY = r.top - tgt().top
                    // 裁剪框必须和当前矩形重合：右列从右侧开始的那一段，左列从左侧
                    shape = PartShape(if (fromRight) tW - r.width else 0f, r.width, r.height, mix(r0, r1, t.coerceIn(0f, 1f)))
                    clip = true
                    alpha = xf(t)
                }
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            Column(Modifier.fillMaxWidth()) {
                // 头部：再点一次（原卡片的位置）就收回
                Row(
                    Modifier.fillMaxWidth().height(headH)
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { PxPop.close() }
                        .padding(horizontal = if (narrow) 12.dp else Dim.RowPadH),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 图标 + 名称贴着当前矩形的左边走，和原卡片对齐
                    val hx = Modifier.graphicsLayer {
                        val r = mixRect(src, tgt(), prog.value)
                        translationX = (r.left - tgt().left) - (if (fromRight) r.right - tgt().right else r.left - tgt().left)
                    }
                    // 小卡片：名称区宽度固定为原卡片的内宽，长名字在整个收回过程中截断位置不变，落回原卡片时不再闪一下
                    val nameW = if (narrow && o.width > 0f) with(d) { o.width.toDp() } - 24.dp else null
                    Row(if (nameW != null) hx.width(nameW) else hx.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    // 头部和原卡片用完全相同的尺寸、字号、内边距与高度，收回时文字图标落在原位，不会跳
                    if (narrow) {
                        if (IconStyle.show) { GroupIcon(g, p?.icon, 38.dp); SpacerW(10.dp) }
                        Column(Modifier.weight(1f)) {
                            Text(g, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            // 延迟数字随右上角胶囊淡入而淡出，避免展开后重复显示
                            TileSub(p?.now ?: p?.type ?: "", vm.delayOf(g)) { 1f - ((prog.value - 0.25f) / 0.5f).coerceIn(0f, 1f) }
                        }
                    } else {
                        if (IconStyle.show) { GroupIcon(g, p?.icon, Dim.Badge); SpacerW(12.dp) }
                        Column(Modifier.weight(1f)) {
                            Text(g, color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text((p?.type ?: "") + " · " + (p?.now ?: "—"), color = Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    }
                    if (nameW != null) Spacer(Modifier.weight(1f))
                    SpacerW(8.dp)
                    // 延迟胶囊贴着当前矩形的右边走；小卡片没有它，所以随展开淡入
                    Box(Modifier.graphicsLayer {
                        val t = prog.value
                        val r = mixRect(src, tgt(), t)
                        translationX = (r.right - tgt().right) - (if (fromRight) r.right - tgt().right else r.left - tgt().left)
                        alpha = if (narrow) ((t - 0.25f) / 0.5f).coerceIn(0f, 1f) else 1f
                    }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DelayPill(vm.delayOf(g))
                            // 列表样式：箭头朝下（展开），打开后转成朝上（收起）
                            if (!narrow) {
                                SpacerW(6.dp)
                                Icon(Glyph.Chevron, "收起", Modifier.size(18.dp).graphicsLayer { rotationZ = 90f + 180f * prog.value.coerceIn(0f, 1f) }, tint = Gray)
                            }
                        }
                    }
                }
                if (members.isEmpty()) {
                    Text(
                        if (PxPop.query.isNotBlank()) "没有匹配的节点" else "没有节点",
                        Modifier.padding(Dim.RowPadH).graphicsLayer { alpha = ((prog.value - 0.4f) / 0.6f).coerceIn(0f, 1f) },
                        color = Gray, fontSize = Type.Body,
                    )
                } else {
                    // 全部节点：两列，同一行等高；超出最大高度时可滚动
                    Column(
                        Modifier.fillMaxWidth().weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(start = 12.dp, end = 12.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        members.chunked(2).forEachIndexed { ri, pair ->
                            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                pair.forEachIndexed { ci, n ->
                                    val i = ri * 2 + ci
                                    // 节点卡交错淡入 + 上浮；关闭时随进度一起淡出
                                    val stag = if (Motion.full) 0.035f * minOf(i, 10) else 0f
                                    NodeCard(
                                        vm, g, n, p?.testUrl,
                                        Modifier.weight(1f).fillMaxHeight().graphicsLayer {
                                            val k = ((prog.value - 0.3f - stag) / 0.45f).coerceIn(0f, 1f)
                                            alpha = k
                                            // 只在打开时上浮；收回时原地淡出，文字不跳
                                            translationY = if (opening) (1f - k) * 10.dp.toPx() else 0f
                                        },
                                    )
                                }
                                if (pair.size == 1) Box(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}
