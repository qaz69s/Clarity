package com.clarity.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ======================= 概览（home.js） =======================

@Composable
fun HomeScreen(vm: AppVm, openLog: () -> Unit, openProxies: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        vm.loadCoreInfo()
        vm.refreshStatus(true)
    }
    Polling(Api.pollMs(1000)) { now = System.currentTimeMillis(); vm.homeTick() }

    val st = vm.status
    val running = st.running
    val upSec = st.uptime + (if (running && st.at > 0) (now - st.at) / 1000 else 0)

    // 内容块交错入场（.view>* riseIn）；未运行时卡片半透明，透明度 280ms 过渡
    val dim = animateFloatAsState(if (running) 1f else 0.55f, Motion.tween(Motion.BASE), label = "dim")
    RiseColumn(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = navClearance()),
        spacing = Dim.Gap,
    ) {
        Header(null, "Clarity", "基于 Concord 的代理") {
            RoundButton(Glyph.Doc, Card, Ink, desc = "运行日志", onClick = openLog)
            RoundButton(Glyph.Refresh, Solid, OnSolid, desc = "刷新") { vm.homeRefresh() }
        }

        if (vm.coreInstalled == false) {
            Note("未安装 Concord 内核。在 settings.ini 设置 CORE_URL / CORE_REPO，或放置 bin/concord。")
            PrimaryButton(if (vm.coreDownloading) "下载中（≤3 分钟）" else "下载内核", busy = vm.coreDownloading) { vm.downloadCore() }
        }

        // 电源块 + 两个统计块：一行，三块同高（Honk Box bento）
        Row(Modifier.fillMaxWidth().height(156.dp), horizontalArrangement = Arrangement.spacedBy(Dim.Gap)) {
            PowerCard(vm, upSec, Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
                BentoCard(Modifier.weight(1f).fillMaxWidth(), padding = 14.dp) {
                    Label("本次流量")
                    Spacer(Modifier.weight(1f))
                    BigNumber(if (running) vm.trafficTotal?.let { splitNum(it) } ?: ("—" to "") else ("—" to ""))
                }
                BentoCard(Modifier.weight(1f).fillMaxWidth(), padding = 14.dp) {
                    Label("连接 · 内存")
                    Spacer(Modifier.weight(1f))
                    val mem = (vm.memBytes ?: if (st.rss > 0) st.rss * 1024 else null)?.let { " / " + fmtBytes(it).replace(Regex("\\.\\d+ MB"), " MB") } ?: ""
                    BigNumber(if (running) ((vm.connCount ?: "—") to mem) else ("—" to ""))
                }
            }
        }

        if (!running && st.lastError.isNotBlank() && vm.powerBusy == null) Note(st.lastError, "err")
        vm.statusError?.let { Note(it, "warn") }

        BentoCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Label("实时速率")
                    SpacerH(4.dp)
                    val dn = if (running) vm.speedDn else null
                    val up = if (running) vm.speedUp else null
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(dn?.first ?: "—", Modifier.freshOnChange(dn?.first, 0.4f), color = Ink, fontSize = Type.Number, fontWeight = FontWeight.Black, maxLines = 1)
                        Text(" ${dn?.second ?: ""} ↓", color = Gray, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 4.dp))
                    }
                    val upText = "↑ " + (up?.let { it.first + " " + it.second } ?: "—")
                    Text(upText, Modifier.freshOnChange(upText, 0.4f), color = Gray, fontSize = 12.sp)
                }
                SpeedBars(vm.dnS.toList(), Modifier.width(132.dp).height(48.dp))
            }
        }

        BentoCard(Modifier.fillMaxWidth().graphicsLayer { alpha = dim.value }) {
            Label("出站模式")
            SpacerH(10.dp)
            val modes = listOf("rule", "global", "direct")
            Segmented(listOf("规则", "全局", "直连"), modes.indexOf(vm.runMode), enabled = running) { vm.setRunModeTo(modes[it]) }
        }

        BentoCard(Modifier.fillMaxWidth().graphicsLayer { alpha = dim.value }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("当前出口")
                Spacer(Modifier.weight(1f))
                Text("切换", Modifier.pressable(RoundedCornerShape(8.dp), Color.Transparent, 0.94f, onClick = openProxies).padding(horizontal = 6.dp, vertical = 2.dp), color = Orange, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            SpacerH(10.dp)
            val ex = vm.exit
            val exErr = vm.exitError
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    !running -> {
                        CountryBadge("—", 40.dp, null); SpacerW(12.dp)
                        Text("未连接", color = Gray, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold)
                    }
                    exErr != null && ex == null -> {
                        CountryBadge("!", 40.dp, null); SpacerW(12.dp)
                        Column(Modifier.weight(1f)) {
                            Text("无法读取", color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold)
                            Text(exErr, color = Gray, fontSize = Type.Small, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ex == null -> {
                        CountryBadge("—", 40.dp, null); SpacerW(12.dp)
                        Text("读取中…", color = Gray, fontSize = Type.Body)
                    }
                    else -> {
                        CountryBadge(ex.badge, 40.dp, ex.badgeKey)
                        SpacerW(12.dp)
                        Column(Modifier.weight(1f).freshOnChange(ex.name)) {
                            Text(ex.name, color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(ex.path, color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (ex.delay != null) { SpacerW(8.dp); DelayPill(ex.delay) }
                    }
                }
            }
        }

        val ver = if (st.version.isNotEmpty() && st.version != "not installed") "Concord " + st.version.replace(Regex("^v?"), "v") else "内核未安装"
        Text(if (running) "$ver · PID ${st.pid}" else ver, Modifier.fillMaxWidth().padding(top = 2.dp), color = Gray, fontSize = Type.Small, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
private fun BigNumber(parts: Pair<String, String>) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(parts.first, Modifier.freshOnChange(parts.first, 0.4f), color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Black, maxLines = 1)
        if (parts.second.isNotEmpty()) {
            Text(" " + parts.second.trim(), color = Gray, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(bottom = 3.dp))
        }
    }
}


@Composable
private fun PowerCard(vm: AppVm, upSec: Long, modifier: Modifier) {
    val st = vm.status
    val busy = vm.powerBusy
    val active = st.running && busy == null
    // 运行态切换：底色 380ms 过渡（.hero2 background-color 380ms）；电源钮按下 .93；
    // 忙时电源钮透明度脉冲（pwBusy 1s）；运行中外圈呼吸（ring-breathe 2.4s，仅标准档）
    val bg = animateColorAsState(if (active) Orange else Solid, Motion.tween(380, Motion.EaseOut), label = "powerBg")
    // 开关：半透明玻璃圆钮 + 细描边（不再是大白盘）；运行中图标纯白、外圈柔和扩散
    val k = animateFloatAsState(if (st.running) 1f else 0f, Motion.tween(320, Motion.EaseOut), label = "upK")
    BentoCard(modifier, onClick = { vm.togglePower() }, padding = 14.dp, colorState = bg, pressScale = 0.96f) {
        // 开关居中；运行中开关上移一点，下面显示 00:00:00
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Box(
                Modifier.size(64.dp).align(Alignment.Center)
                    .graphicsLayer { translationY = -16.dp.toPx() * k.value }
                    .then(if (active && Motion.full) Modifier.breatheRing() else Modifier),
            ) {
                Box(
                    Modifier.fillMaxSize().pulseAlpha(busy != null, 0.5f, 1000).clip(CircleShape)
                        .background(Color.White.copy(alpha = if (active) 0.22f else 0.08f))
                        .border(1.dp, Color.White.copy(alpha = if (active) 0.45f else 0.14f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy != null) CircularProgressIndicator(Modifier.size(24.dp), color = Color.White, strokeWidth = 2.dp)
                    else Icon(Glyph.Power, "启动或停止代理", Modifier.size(28.dp), tint = Color.White.copy(alpha = if (active) 1f else 0.7f))
                }
            }
            if (st.running || k.value > 0f) Text(
                hms(upSec),
                Modifier.align(Alignment.Center).graphicsLayer {
                    alpha = k.value
                    translationY = (30.dp + 6.dp * (1f - k.value)).toPx()
                },
                color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum", letterSpacing = 0.5.sp),
            )
        }
    }
}

private fun hms(sec0: Long): String {
    val s = sec0.coerceAtLeast(0)
    return "%02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
}

/** 运行中电源钮外的呼吸光环：透明度 .35↔.9、缩放 1↔1.05（motion.css breathe 2.4s ease-in-out），只在绘制阶段读值 */
@Composable
private fun Modifier.breatheRing(): Modifier {
    val t = rememberInfiniteTransition(label = "breathe")
    val p = t.animateFloat(0f, 1f, infiniteRepeatable(tween(2000, easing = Motion.EaseOut), RepeatMode.Restart), label = "breatheP")
    return this.drawBehind {
        val r = size.minDimension / 2f
        drawCircle(Color.White.copy(alpha = 0.16f * (1f - p.value)), radius = r * (1f + 0.22f * p.value))
    }
}

// ======================= 节点（proxies.js） =======================

@Composable
fun ProxiesScreen(vm: AppVm) {
    var search by rememberSaveable { mutableStateOf(false) }
    var q by rememberSaveable { mutableStateOf("") }
    var filterSheet by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf(Rect.Zero) }
    val listState = rememberLazyListState()
    var lastTouch by remember { mutableLongStateOf(0L) }
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) lastTouch = System.currentTimeMillis() }

    LaunchedEffect(Unit) {
        vm.showCachedProxies()
        vm.loadProxies()
        if (vm.silentDue()) { delay(600); vm.testAll(true) }
    }
    // 后台刷新，用户正在滑动列表时跳过
    var firstPoll by remember { mutableStateOf(true) }
    Polling(30_000) {
        if (firstPoll) { firstPoll = false; return@Polling }
        if (!vm.testing && vm.pendingNode.isEmpty() && System.currentTimeMillis() - lastTouch > 4000) {
            if (vm.silentDue()) vm.testAll(true) else vm.loadProxies()
        }
    }

    val ql = q.trim().lowercase()
    val sub = buildString {
        append("${vm.nodeCount} 个节点")
        val t = vm.lastTest
        if (t > 0) {
            val m = (System.currentTimeMillis() - t) / 60_000
            append(" · ").append(
                when {
                    m < 1 -> "刚刚测速"
                    m < 60 -> "$m 分钟前测速"
                    m < 1440 -> "${m / 60} 小时前测速"
                    else -> "${m / 1440} 天前测速"
                },
            )
        }
    }

  Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = Dim.Page, end = Dim.Page, bottom = navClearance())) {
        item(key = "header") {
            Header(sub, "节点") {
                RoundButton(Glyph.Zap, Orange, Color.White, busy = vm.testing, desc = "测速", pulse = true) { vm.testAll(false) }
                RoundButton(Glyph.Search, if (search) Solid else Card, if (search) OnSolid else Ink, desc = "搜索") { search = !search; if (!search) q = "" }
                RoundButton(Glyph.Filter, Card, Ink, desc = "排序与筛选") { filterSheet = true }
                // ··· 视图菜单：按钮本身溢出成玻璃菜单，打开时按钮让位
                Box(
                    Modifier.onGloballyPositioned { menuAnchor = it.boundsInRoot() }
                        .graphicsLayer { alpha = if (menuOpen) 0f else 1f },
                ) { RoundButton(Glyph.More, Card, Ink, desc = "视图") { menuOpen = true } }
            }
            Collapse(search) {
                Column {
                    SearchField(q, "搜索节点") { q = it }
                    SpacerH(Dim.Gap)
                }
            }
        }
        val err = vm.pxError
        if (!vm.pxLoaded) {
            item(key = "state") {
                if (err != null) {
                    BentoCard(Modifier.fillMaxWidth()) {
                        Text(err, color = Ink, fontSize = Type.Body)
                        if (!vm.pxStopped) {
                            Text("请检查 external-controller。", color = Gray, fontSize = Type.Small)
                            SpacerH(10.dp)
                            val scope = rememberCoroutineScope()
                            GhostButton("重试") { scope.launch { vm.loadProxies() } }
                        }
                    }
                } else EmptyCard("正在读取节点…")
            }
            return@LazyColumn
        }
        if (vm.groups.isEmpty()) {
            item(key = "empty") { EmptyCard("配置中没有策略组。") }
            return@LazyColumn
        }
        val shownGroups = vm.groups.filter { g -> ql.isEmpty() || g == vm.openGroup || g.lowercase().contains(ql) || vm.members(g, ql).isNotEmpty() }
        if (PxView.mode == "small") {
            // 小卡片：两列
            val pairs = shownGroups.filter { vm.P[it] != null }.chunked(2)
            itemsIndexed(pairs, key = { _, r -> "gs:" + r.joinToString("\u0001") }) { i, r ->
                Row(
                    listItemMotion(fadeIn = false).fillMaxWidth().padding(top = if (i == 0) 0.dp else Dim.Gap),
                    horizontalArrangement = Arrangement.spacedBy(Dim.Gap),
                ) {
                    r.forEach { g -> GroupTile(vm, g, vm.P[g]!!, Modifier.weight(1f)) { rc -> PxPop.open(g, rc, q) } }
                    if (r.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        } else shownGroups.forEachIndexed { gi, g ->
            val p = vm.P[g] ?: return@forEachIndexed
            item(key = "g:$g") {
                // 点按：卡片变形为浮层面板（GroupPopover.kt），不再手风琴展开
                GroupRow(vm, g, p, listItemMotion(fadeIn = false).padding(top = if (gi == 0) 0.dp else Dim.Gap)) { r -> PxPop.open(g, r, q) }
            }
        }
    }

    MorphMenu(
        open = menuOpen, anchor = menuAnchor, options = PxView.OPTIONS, selected = PxView.mode,
        onDismiss = { menuOpen = false }, onPick = { PxView.set(it) },
    )
  }

    if (filterSheet) {
        Sheet("排序与显示", onDismiss = { filterSheet = false }) {
            Label("排序")
            SpacerH(8.dp)
            val sorts = listOf("default", "delay", "name")
            Segmented(listOf("默认", "延迟", "名称"), sorts.indexOf(vm.pxSort).coerceAtLeast(0)) { vm.setSort(sorts[it]) }
            SpacerH(12.dp)
            SettingsCard { SwitchRow("隐藏超时节点", null, vm.hideTimeout) { vm.setHideTo(it) } }
            SpacerH(14.dp)
            Label("图标样式")
            SpacerH(8.dp)
            Segmented(IconStyle.OPTIONS.map { it.second }, IconStyle.OPTIONS.indexOfFirst { it.first == IconStyle.mode }.coerceAtLeast(0)) { IconStyle.set(IconStyle.OPTIONS[it].first) }
            SpacerH(14.dp)
            Label("进入本页时静默测速")
            SpacerH(8.dp)
            val opts = listOf(0, 5, 10, 30)
            Segmented(listOf("关闭", "5 分钟", "10 分钟", "30 分钟"), opts.indexOf(vm.silentMin).coerceAtLeast(0)) { vm.setSilent(opts[it]) }
        }
    }
}

/** 策略组一行：图标、名称、类型 · 当前选择、延迟、箭头；点按打开浮层 */
@Composable
private fun GroupRow(vm: AppVm, g: String, p: Px, modifier: Modifier, onOpen: (Rect) -> Unit) {
    var rect by remember { mutableStateOf(Rect.Zero) }
    val src = remember { MutableInteractionSource() }
    // 浮层打开时原卡片让位（面板就是它「长大」后的样子）
    Row(
        modifier.fillMaxWidth()
            .onGloballyPositioned { val b = it.boundsInRoot(); rect = b; if (PxPop.group == g) PxPop.origin = b }
            .graphicsLayer { alpha = PxPop.cardAlpha(g) }
            .pressScale(src, 0.97f)
            .clip(segmentShape(true, true)).background(Card)
            .heightIn(min = 62.dp)
            .clickable(interactionSource = src, indication = LocalIndication.current) { onOpen(rect) }
            .padding(horizontal = Dim.RowPadH, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (IconStyle.show) { GroupIcon(g, p.icon, Dim.Badge); SpacerW(12.dp) }
        Column(Modifier.weight(1f)) {
            Text(g, color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(p.type + " · " + (p.now ?: "—"), color = Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        SpacerW(8.dp)
        DelayPill(vm.delayOf(g))
        SpacerW(6.dp)
        Icon(Glyph.Chevron, "展开", Modifier.size(18.dp).graphicsLayer { rotationZ = 90f }, tint = Gray)
    }
}

/** 节点卡（2 列网格）：名称、类型、延迟；当前节点描边 */
@Composable
internal fun NodeCard(vm: AppVm, g: String, n: String, gurl: String?, modifier: Modifier) {
    val p = vm.P[n]
    val on = vm.P[g]?.now == n
    val pending = vm.pendingNode == n
    val dl = vm.delayOf(n, 0, gurl)
    // .node：按下 .965；选中底色 / 描边 220ms 过渡（绘制阶段读值）；切换中透明度脉冲（nodepend .9s）
    val bg = animateColorAsState(if (on) OrangeSoft else Beige.copy(alpha = if (ThemeState.dark) 0.7f else 0.55f), Motion.tween(220), label = "nodeBg")
    val bd = animateColorAsState(if (on) Orange else Orange.copy(alpha = 0f), Motion.tween(220), label = "nodeBd")
    val src = remember { MutableInteractionSource() }
    Column(
        modifier.pressScale(src, 0.965f)
            .pulseAlpha(pending, 0.55f, 900, rest = 0.6f)
            .clip(RoundedCornerShape(14.dp))
            .drawBehind {
                drawRect(bg.value)
                val sw = 1.5.dp.toPx()
                if (bd.value.alpha > 0f) drawRoundRect(
                    bd.value, topLeft = Offset(sw / 2, sw / 2), size = Size(size.width - sw, size.height - sw),
                    cornerRadius = CornerRadius(14.dp.toPx() - sw / 2), style = Stroke(sw),
                )
            }
            .clickable(interactionSource = src, indication = LocalIndication.current) { vm.pickNode(g, n) }
            .padding(horizontal = 10.dp, vertical = 9.dp),
    ) {
        Text(n, color = Ink, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
        SpacerH(4.dp)
        // 类型 / 延迟固定在卡片底部，同一行的卡片无论名称几行都对齐
        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (p?.isGroup == true) (p?.type ?: "") else ptype(p?.type), Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1)
            if (pending) CircularProgressIndicator(Modifier.size(12.dp), color = Orange, strokeWidth = 1.5.dp)
            else Text(
                when { dl == null -> "—"; dl == -1 -> "直连"; dl <= 0 -> "超时"; else -> dl.toString() },
                Modifier.freshOnChange(dl),
                color = delayColor(dl), fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            )
        }
    }
}

// ======================= 连接（conns.js） =======================

private const val MAX_CONNS = 150

@Composable
fun ConnsScreen(vm: AppVm) {
    var q by rememberSaveable { mutableStateOf("") }
    var cat by rememberSaveable { mutableStateOf("all") }
    var detail by remember { mutableStateOf<Conn?>(null) }
    var askKill by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    Polling(Api.pollMs(1000)) { vm.pollConns() }

    val list = vm.conns
    val counts = mapOf("all" to list.size, "proxy" to list.count { it.kind == "proxy" }, "direct" to list.count { it.kind == "direct" }, "reject" to list.count { it.kind == "reject" })
    val ql = q.trim().lowercase()
    val filtered = list.filter { c ->
        (cat == "all" || c.kind == cat) && (ql.isEmpty() ||
            listOf(c.hostText, c.dstIp, c.srcIp, c.procText, c.processPath, c.ruleText, c.chains.joinToString(" ")).joinToString(" ").lowercase().contains(ql))
    }
    // 手指在列表上时保持顺序（不在点按下跳动），否则按速率排
    var order by remember { mutableStateOf<List<String>>(emptyList()) }
    val sorted = if (listState.isScrollInProgress && order.isNotEmpty()) {
        val pos = order.withIndex().associate { it.value to it.index }
        filtered.sortedBy { pos[it.id] ?: Int.MAX_VALUE }
    } else filtered.sortedWith(compareByDescending<Conn> { vm.connSpeeds[it.id] ?: 0.0 }.thenByDescending { it.start })
    LaunchedEffect(sorted.map { it.id }) { order = sorted.map { it.id } }
    val shown = sorted.take(MAX_CONNS)

    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = Dim.Page, end = Dim.Page, bottom = navClearance())) {
        item(key = "header") {
            Header("${list.size} 个活动连接", "连接") {
                RoundButton(if (vm.connsPaused) Glyph.Play else Glyph.Pause, if (vm.connsPaused) Orange else Card, if (vm.connsPaused) Color.White else Ink, desc = if (vm.connsPaused) "继续刷新" else "暂停刷新") {
                    vm.connsPaused = !vm.connsPaused
                }
                RoundButton(Glyph.Close, RedSoft, Red, desc = "断开全部连接") { if (list.isNotEmpty()) askKill = true }
            }
            SearchField(q, "搜索域名、IP、进程") { q = it }
            SpacerH(Dim.Gap)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("all" to "全部", "proxy" to "代理", "direct" to "直连", "reject" to "拦截").forEach { (k, l) ->
                    val on = cat == k
                    val fg = animateColorAsState(if (on) OnSolid else Muted, Motion.tween(220), label = "chipFg")
                    Text(
                        "$l ${counts[k] ?: 0}",
                        Modifier.pressable(RoundedCornerShape(16.dp), if (on) Solid else Card, 0.96f, animateColor = true) { cat = k }.padding(horizontal = 14.dp, vertical = 7.dp),
                        color = fg.value, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    )
                }
            }
            SpacerH(Dim.Gap)
        }
        val msg = when {
            vm.connsStopped -> "内核未运行。"
            vm.connsMsg != null && list.isEmpty() -> vm.connsMsg
            !vm.connsLoaded -> "正在读取连接…"
            shown.isEmpty() -> if (list.isNotEmpty()) "没有匹配的连接" else "暂无活动连接"
            else -> null
        }
        if (msg != null) {
            item(key = "msg") { EmptyCard(msg) }
            return@LazyColumn
        }
        // 新连接淡入（.conn.new，仅标准档）、重新排序平滑滑动、断开的连接淡出
        itemsIndexed(shown, key = { _, c -> c.id }) { i, c ->
            ConnRow(vm, c, first = i == 0, last = i == shown.lastIndex, modifier = listItemMotion(fadeIn = Motion.full)) { detail = c }
        }
        if (sorted.size > MAX_CONNS) item(key = "more") {
            Text("仅显示前 $MAX_CONNS 条，可用搜索缩小范围", Modifier.fillMaxWidth().padding(8.dp), color = Gray, fontSize = Type.Small, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }

    if (askKill) {
        ConfirmSheet("断开全部连接", "将断开当前 ${list.size} 个连接，应用会自动重新建立连接。", "全部断开", danger = true, onDismiss = { askKill = false }) { vm.closeAllConns() }
    }
    detail?.let { c0 ->
        val c = list.firstOrNull { it.id == c0.id } ?: c0
        Sheet("连接详情", onDismiss = { detail = null }) {
            SettingsCard {
                val rows = listOf(
                    "目标" to c.hostText + if (c.host.isNotEmpty() && c.dstIp.isNotEmpty()) "（${c.dstIp}:${c.dstPort}）" else "",
                    "来源" to c.srcIp.ifEmpty { "—" } + if (c.srcPort.isNotEmpty()) ":${c.srcPort}" else "",
                    "类型" to listOf(c.type, c.network).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "—" },
                    "规则" to c.ruleText.ifEmpty { "—" },
                    "链路" to c.chains.reversed().joinToString(" › ").ifEmpty { "—" },
                    "应用" to c.procText.ifEmpty { "—" },
                    "流量" to "↑ ${fmtBytes(c.upload)}  ↓ ${fmtBytes(c.download)}",
                    "开始" to (parseIso(c.start)?.let { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(it)) } ?: "—"),
                )
                rows.forEachIndexed { i, (k, v) -> if (i > 0) InsetDivider(); KvRow(k, v) }
            }
            SpacerH(12.dp)
            DangerButton("断开此连接") { detail = null; vm.closeConn(c.id) }
        }
    }
}

/** 一条连接：主机 · 下载速率，下面是分流标签 + 出口 · 规则 · 进程 */
@Composable
private fun ConnRow(vm: AppVm, c: Conn, first: Boolean, last: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val k = c.kind
    val tag = c.chains.lastOrNull() ?: ""
    val exit = c.chains.firstOrNull() ?: ""
    val bits = listOfNotNull(exit.takeIf { it.isNotEmpty() && it != tag }, c.ruleText.takeIf { it.isNotEmpty() }, c.procText.takeIf { it.isNotEmpty() })
    // .conn:active scale(.985)
    Column(modifier.fillMaxWidth().pressable(segmentShape(first, last), Card, 0.985f, onClick = onClick)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.hostText, Modifier.weight(1f), color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                SpacerW(8.dp)
                val sp = if (k == "reject") "已拦截" else fmtSpeed(vm.connSpeeds[c.id] ?: 0.0).let { "↓ ${it.first} ${it.second}" }
                Text(sp, color = if (k == "reject") Red else Muted, fontSize = 12.sp, maxLines = 1)
            }
            SpacerH(3.dp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (k) {
                    "reject" -> Tag("REJECT", RedSoft, Red)
                    "direct" -> Tag(tag.ifEmpty { "DIRECT" }, GreenSoft, Green)
                    else -> Tag(tag.ifEmpty { "代理" }, OrangeSoft, Orange)
                }
                if (bits.isNotEmpty()) {
                    SpacerW(6.dp)
                    Text(bits.joinToString(" · "), color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (!last) Box(Modifier.padding(horizontal = 14.dp)) { Divider() }
    }
}
