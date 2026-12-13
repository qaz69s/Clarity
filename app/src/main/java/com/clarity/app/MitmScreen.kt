package com.clarity.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ======================= MITM（HTTPS 解密）二级页 =======================

@Composable
fun MitmScreen(vm: AppVm, onBack: () -> Unit) {
    val m = vm.mitm
    LaunchedEffect(Unit) { m.load() }
    var sheet by remember { mutableStateOf<String?>(null) }   // host | exclude | add | custom | hits | regen | mod:<id>
    val s = m.st
    val ca = m.ca
    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("MITM", onBack) {
            if (!m.missing && s != null) Pill("命中记录") { sheet = "hits" }
        }
        when {
            m.missing -> Note("请更新模块并重启手机", "warn")
            s == null || ca == null -> EmptyCard("正在读取…")
            else -> {
                // ---- 总开关 ----
                SettingsCard {
                    val n = s.modules.count { it.enabled }
                    SwitchRow(
                        "HTTPS 解密",
                        if (!ca.exists) "先生成证书" else "${s.hosts.size} 个主机名 · $n 个模块" + if (s.custom.isNotBlank()) " · 自定义规则" else "",
                        s.enabled, ca.exists && m.busy == null, icon = Glyph.ShieldCheck,
                    ) { m.setEnabled(it) }
                    InsetDivider()
                    SwitchRow("拦截 QUIC", "让 App 走 TCP 才能解密", s.quic, m.busy == null, icon = Glyph.Ban) { m.setQuic(it) }
                }
                Collapse(m.busy == "enable" || m.busy == "quic") {
                    Text("正在应用…", Modifier.padding(top = 6.dp, start = 4.dp).pulseAlpha(true, 0.5f, 1000), color = Amber, fontSize = Type.Small)
                }

                // ---- 证书 ----
                SectionTitle("证书")
                CaCard(m, ca) { sheet = "regen" }

                // ---- 主机名 ----
                SectionTitle("主机名", "+ 添加") { sheet = "host" }
                Swap(s.hosts.isEmpty()) { empty ->
                    if (empty) Text("留空则只解密模块声明的域名", Modifier.padding(start = 4.dp, bottom = 4.dp), color = Gray, fontSize = Type.Small)
                    else Flow(8.dp, 8.dp) { s.hosts.forEach { h -> key(h) { Chip(h, Card, Ink) { m.removeHost(h, false) } } } }
                }
                SpacerH(10.dp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("排除", Modifier.padding(start = 4.dp).weight(1f), color = Gray, fontSize = Type.Small, fontWeight = FontWeight.SemiBold)
                    Text("+ 排除", Modifier.clip(RoundedCornerShape(8.dp)).pressable(RoundedCornerShape(8.dp), Color.Transparent, 0.94f) { sheet = "exclude" }.padding(horizontal = 6.dp, vertical = 2.dp),
                        color = Orange, fontSize = Type.Small, fontWeight = FontWeight.Bold)
                }
                SpacerH(6.dp)
                Swap(s.excludes.isEmpty()) { empty ->
                    if (empty) Text("证书锁定、解不开的域名加到这里", Modifier.padding(start = 4.dp), color = Gray, fontSize = Type.Small)
                    else Flow(8.dp, 8.dp) { s.excludes.forEach { h -> key(h) { Chip(h, Beige, Muted) { m.removeHost(h, true) } } } }
                }

                // ---- 模块 ----
                SectionTitle("模块", "+ 链接添加") { sheet = "add" }
                Swap(s.modules.isEmpty()) { empty ->
                    if (empty) EmptyCard("暂无模块，支持 Surge / Loon / QX / Stash")
                    else Column(Modifier.animateContentSize(Motion.tween(Motion.BASE)), verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
                        s.modules.forEach { mod -> key(mod.id) { ModuleCard(m, mod, Modifier.enterRise(0, Motion.BASE)) { sheet = "mod:${mod.id}" } } }
                    }
                }
                Collapse(s.modules.size > 1) {
                    Row(Modifier.padding(top = 8.dp)) { Box(Modifier.weight(1f)); ActionPill(Glyph.Sync, "全部更新", accent = true, enabled = m.busy == null, busy = m.busy == "all") { m.updateAll() } }
                }

                // ---- 自定义规则 ----
                SectionTitle("自定义规则")
                SettingsCard {
                    NavRow(
                        "自定义规则", null,
                        if (s.custom.isBlank()) "未设置" else "${s.customRewrites} 条重写 · ${s.customScripts.size} 个脚本",
                        busy = m.busy == "custom", icon = Glyph.Code,
                    ) { sheet = "custom" }
                }
                SpacerH(12.dp)
                Note("只改运行配置，不动 config.yaml；改动自动重启内核生效")
            }
        }
    }

    when (val k = sheet) {
        null -> {}
        "host", "exclude" -> TextSheet(
            if (k == "host") "添加主机名" else "排除主机名",
            placeholder = "*.example.com",
            desc = if (k == "host") "要解密的域名，支持 * 通配" else "不解密，直接转发",
            okText = "添加",
            validate = { v -> if (v.isEmpty() || v.contains(' ')) "请输入域名" else null },
            onDismiss = { sheet = null },
        ) { v -> sheet = null; m.addHost(v, k == "exclude") }
        "add" -> TextSheet(
            "添加模块", placeholder = "模块链接",
            desc = "支持 Surge / Loon / QX / Stash，脚本一并下载",
            okText = "添加", busy = m.busy == "add", keyboard = KeyboardType.Uri,
            validate = { v -> if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(v)) "请输入 http(s) 链接" else null },
            onDismiss = { if (m.busy != "add") sheet = null },
        ) { v -> m.addModule(v) { sheet = null } }
        "custom" -> CustomSheet(m, s?.custom ?: "") { sheet = null }
        "hits" -> HitsSheet(m) { sheet = null }
        "regen" -> ConfirmSheet("重新生成证书？", "旧证书立即失效，已信任的自动替换", "重新生成", danger = true, onDismiss = { sheet = null }) { m.generateCa() }
        else -> {
            val mod = s?.modules?.firstOrNull { "mod:${it.id}" == k }
            if (mod == null) LaunchedEffect(k) { sheet = null } else ModuleSheet(m, mod) { sheet = null }
        }
    }
}

/** 证书卡：CN、到期、信任状态；生成 / 信任 / 导出 / 重新生成 */
@Composable
private fun CaCard(m: MitmModel, ca: MitmCaInfo, onRegen: () -> Unit) {
    BentoCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowIcon(if (ca.trusted) Glyph.ShieldCheck else Glyph.Shield, if (ca.trusted) Green else if (ca.exists) Amber else Gray)
            SpacerW(12.dp)
            Column(Modifier.weight(1f)) {
                Text(if (ca.exists) ca.cn else "还没有证书", color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val sub = if (ca.exists && ca.notAfter > 0)
                    java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(ca.notAfter * 1000)) + " 到期"
                else if (ca.exists) "" else "用于签发网站证书"
                if (sub.isNotEmpty()) Text(sub, color = Gray, fontSize = Type.Small, maxLines = 1)
            }
            Swap(if (ca.trusted) 2 else if (ca.exists && ca.boot) 1 else if (ca.exists) 0 else -1) { t ->
                when (t) {
                    2 -> Tag("系统已信任", GreenSoft, Green)
                    1 -> Tag("重启后信任", AmberSoft, Amber)
                    0 -> Tag("未信任", AmberSoft, Amber)
                }
            }
        }
        SpacerH(12.dp)
        val idle = m.busy == null
        if (!ca.exists) PrimaryButton("生成证书", enabled = idle, busy = m.busy == "ca") { m.generateCa() }
        else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ca.trusted || ca.boot) ActionPill(Glyph.Close, "取消信任", enabled = idle, busy = m.busy == "trust") { m.untrust() }
            else ActionPill(Glyph.ShieldCheck, "系统信任", accent = true, enabled = idle, busy = m.busy == "trust") { m.trust() }
            ActionPill(Glyph.Download, "导出", enabled = idle, busy = m.busy == "export") { m.exportCa() }
            ActionPill(Glyph.Refresh, "重新生成", enabled = idle, busy = m.busy == "ca") { onRegen() }
        }
        Collapse(ca.exists && !ca.trusted) {
            Text(
                if (ca.boot) "已信任，重启手机后生效" else "加入系统证书目录（含 APEX），开机自动恢复",
                Modifier.padding(top = 10.dp), color = Gray, fontSize = Type.Small, lineHeight = 16.sp,
            )
        }
    }
}

@Composable
private fun ModuleCard(m: MitmModel, mod: MitmModule, modifier: Modifier = Modifier, onOpen: () -> Unit) {
    BentoCard(modifier.fillMaxWidth(), onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(mod.name, Modifier.weight(1f), color = if (mod.enabled) Ink else Gray, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (m.busy == "mod:${mod.id}" || m.busy == "all") CircularProgressIndicator(Modifier.padding(end = 10.dp).size(14.dp), color = Orange, strokeWidth = 2.dp)
            OrangeSwitch(mod.enabled, m.busy == null) { m.toggleModule(mod.id, it) }
        }
        SpacerH(4.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val parts = listOf(mod.format, "${mod.rewrites} 条重写") + if (mod.scripts.isNotEmpty()) listOf("${mod.scripts.size} 个脚本") else emptyList()
            Text(parts.joinToString(" · "), Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(agoSec(mod.updated), color = Gray, fontSize = Type.Small, maxLines = 1)
        }
        Collapse(mod.error.isNotEmpty()) { Text(mod.error, Modifier.padding(top = 4.dp), color = Red, fontSize = Type.Small, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

@Composable
private fun ModuleSheet(m: MitmModel, mod: MitmModule, onDismiss: () -> Unit) {
    var ask by remember { mutableStateOf(false) }
    val mine = m.busy == "mod:${mod.id}"
    Sheet(mod.name, listOf(mod.format, agoSec(mod.updated).let { if (it.isEmpty()) "" else it + "更新" }).filter { it.isNotEmpty() }.joinToString(" · "), onDismiss = { if (!mine) onDismiss() }) {
        if (mod.desc.isNotEmpty()) { Text(mod.desc, color = Muted, fontSize = Type.Body, lineHeight = 18.sp); SpacerH(10.dp) }
        Text(mod.url, Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Beige).padding(horizontal = 14.dp, vertical = 12.dp),
            color = Ink, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 3, overflow = TextOverflow.Ellipsis)
        SpacerH(10.dp)
        Text("${mod.rewrites} 条重写 · ${mod.scripts.size} 个脚本", Modifier.padding(start = 4.dp), color = Gray, fontSize = Type.Small)
        if (mod.error.isNotEmpty()) Text(mod.error, Modifier.padding(start = 4.dp, top = 4.dp), color = Red, fontSize = Type.Small)
        SpacerH(14.dp)
        PrimaryButton("立即更新", enabled = m.busy == null, busy = mine) { m.updateModule(mod.id) }
        SpacerH(10.dp)
        GhostButton("删除", enabled = m.busy == null) { ask = true }
    }
    if (ask) ConfirmSheet("删除模块？", "它的重写和脚本将失效", "删除", danger = true, onDismiss = { ask = false }) { m.removeModule(mod.id, onDismiss) }
}

private const val CUSTOM_HINT = "# Surge 模块写法，例如：\n[URL Rewrite]\n^https?:\\/\\/ad\\.example\\.com - reject\n\n[Header Rewrite]\nhttp-response ^https?:\\/\\/api\\.example\\.com header-add X-Test 1\n\n[Script]\ndemo = type=http-response, pattern=^https?:\\/\\/api\\.example\\.com, requires-body=true, script-path=https://example.com/demo.js\n\n[MITM]\nhostname = %APPEND% api.example.com"

@Composable
private fun CustomSheet(m: MitmModel, initial: String, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val mine = m.busy == "custom"
    Sheet("自定义规则", "Surge 模块格式，远程脚本自动下载", onDismiss = { if (!mine) onDismiss() }) {
        Box(Modifier.fillMaxWidth().heightIn(min = 220.dp).clip(RoundedCornerShape(14.dp)).background(Beige).padding(12.dp)) {
            if (text.isEmpty()) Text(CUSTOM_HINT, color = Gray, fontSize = 12.sp, fontFamily = FontFamily.Monospace, lineHeight = 17.sp)
            BasicTextField(
                text, { text = it },
                textStyle = TextStyle(color = Ink, fontSize = 12.sp, fontFamily = FontFamily.Monospace, lineHeight = 17.sp),
                cursorBrush = SolidColor(Orange),
                modifier = Modifier.fillMaxWidth().heightIn(min = 196.dp),
            )
        }
        SpacerH(14.dp)
        PrimaryButton("保存", enabled = m.busy == null || mine, busy = mine) { m.saveCustom(text, onDismiss) }
    }
}

private val HIT_FILTERS = listOf("全部", "重写", "脚本", "失败")

@Composable
private fun HitsSheet(m: MitmModel, onDismiss: () -> Unit) {
    var f by remember { mutableIntStateOf(0) }
    Polling(3000) { m.loadHits() }
    val all = m.hits
    val list = all?.filter { f == 0 || it.cat == f - 1 }
    Sheet("命中记录", if (m.hitsLive) "实时记录，最新在上" else "最近记录，最新在上", onDismiss = onDismiss) {
        Segmented(HIT_FILTERS, f) { f = it }
        SpacerH(10.dp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (all.isNullOrEmpty()) "" else "${all.sumOf { it.n }} 条", Modifier.weight(1f).freshOnChange(all?.sumOf { it.n }, 0.4f), color = Gray, fontSize = 12.sp)
            Pill("清除", enabled = !all.isNullOrEmpty()) { m.clearHits() }
        }
        SpacerH(10.dp)
        val state = when { list == null -> 0; list.isEmpty() -> 1; else -> 2 }
        Swap(state to f) { (st, _) ->
            when (st) {
                0 -> EmptyCard("读取中…")
                1 -> EmptyCard(if (all.isNullOrEmpty()) "暂无记录，打开对应 App 试试" else "无此类记录")
                else -> Column(Modifier.animateContentSize(Motion.tween(Motion.BASE)), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val shown = list.orEmpty().take(HIT_SHOW)
                    // 从底部数的序号做 key：新记录加在顶部时，旧行保持不动，只有新行淡入
                    shown.forEachIndexed { i, h -> key(h.kind, h.text, list!!.size - i) { HitRow(m, h, Modifier.enterRise(0, Motion.BASE, 6.dp)) } }
                }
            }
        }
    }
}

private const val HIT_SHOW = 100

/** 内容切换：淡入淡出，尺寸平滑变化 */
@Composable
private fun <T> Swap(target: T, content: @Composable (T) -> Unit) {
    AnimatedContent(
        target,
        transitionSpec = { (fadeIn(Motion.tween(Motion.BASE)) togetherWith fadeOut(Motion.tween(Motion.FAST, Motion.EaseIn))).using(SizeTransform(clip = false) { _, _ -> Motion.tween(Motion.BASE) }) },
        label = "swap",
    ) { content(it) }
}

@Composable
private fun HitRow(m: MitmModel, h: MitmHit, modifier: Modifier = Modifier) {
    val (bg, fg) = when (h.cat) {
        1 -> GreenSoft to Green
        2 -> RedSoft to Red
        else -> if (h.kind == "改头" || h.kind == "改写") AmberSoft to Amber else OrangeSoft to Orange
    }
    var open by remember(h.kind, h.text) { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).clickable { open = !open }.animateContentSize(Motion.tween(Motion.BASE)).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = if (open) Alignment.Top else Alignment.CenterVertically) {
        Text(h.kind, Modifier.width(52.dp).clip(RoundedCornerShape(8.dp)).background(bg).padding(vertical = 3.dp),
            color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        SpacerW(10.dp)
        Text(h.text, Modifier.weight(1f), color = Ink, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis, lineHeight = 16.sp)
        if (h.n > 1) {
            SpacerW(6.dp)
            Text("×${h.n}", Modifier.freshOnChange(h.n, 0.4f), color = Gray, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        val host = h.host
        if (host != null) {
            SpacerW(8.dp)
            val excluded = m.st?.excludes?.contains(host) == true
            Swap(excluded) { ex ->
                if (ex) Tag("已排除")
                else Text("排除", Modifier.clip(RoundedCornerShape(12.dp)).pressable(RoundedCornerShape(12.dp), Beige, 0.95f, enabled = m.busy == null) { m.addHost(host, true) }
                    .padding(horizontal = 10.dp, vertical = 5.dp), color = Orange, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

/** 可删除的小胶囊 */
@Composable
private fun Chip(text: String, bg: Color, fg: Color, onRemove: () -> Unit) {
    Row(Modifier.enterRise(0, Motion.BASE, 4.dp).height(32.dp).clip(RoundedCornerShape(16.dp)).background(bg).padding(start = 12.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = fg, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 4.dp))
        Box(Modifier.size(22.dp).pressable(RoundedCornerShape(11.dp), Color.Transparent, 0.9f, onClick = onRemove), contentAlignment = Alignment.Center) {
            Icon(Glyph.Close, "删除", Modifier.size(13.dp), tint = Gray)
        }
    }
}

/** 换行排列（主机名胶囊） */
@Composable
private fun Flow(hGap: Dp, vGap: Dp, content: @Composable () -> Unit) {
    Layout(content, Modifier.fillMaxWidth().animateContentSize(Motion.tween(Motion.BASE))) { ms, c ->
        val h = hGap.roundToPx(); val v = vGap.roundToPx()
        val ps = ms.map { it.measure(c.copy(minWidth = 0, minHeight = 0)) }
        var x = 0; var y = 0; var rowH = 0
        val pos = ArrayList<Pair<Int, Int>>()
        for (p in ps) {
            if (x > 0 && x + p.width > c.maxWidth) { x = 0; y += rowH + v; rowH = 0 }
            pos += x to y
            x += p.width + h
            rowH = maxOf(rowH, p.height)
        }
        layout(c.maxWidth, y + rowH) { ps.forEachIndexed { i, p -> p.placeRelative(pos[i].first, pos[i].second) } }
    }
}

private fun agoSec(sec: Long): String {
    if (sec <= 0) return ""
    val s = (System.currentTimeMillis() / 1000 - sec).coerceAtLeast(0)
    return when {
        s < 90 -> "刚刚"
        s < 3600 -> "${Math.round(s / 60.0)} 分钟前"
        s < 86400 -> "${Math.round(s / 3600.0)} 小时前"
        s < 172800 -> "昨天"
        else -> "${Math.round(s / 86400.0)} 天前"
    }
}
