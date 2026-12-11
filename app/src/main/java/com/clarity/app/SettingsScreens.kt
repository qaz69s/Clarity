package com.clarity.app

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator

private val MODE_SHORT = mapOf("tun" to "TUN", "tproxy" to "TPROXY", "redirect" to "REDIRECT", "mixed" to "混合")

// ======================= 订阅与设置（settings.js） =======================

@Composable
fun SettingsScreen(vm: AppVm, open: (Sub) -> Unit, openModeApps: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadSettingsPage() }
    var hostedSheet by remember { mutableStateOf(false) }
    var subSheet by remember { mutableStateOf<Provider?>(null) }
    val mp = vm.modePage
    val s = mp?.settings ?: emptyMap()
    val appsCount = mp?.appsCount ?: 0

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = navClearance())) {
        Header(null, "订阅与设置") { RoundButton(Glyph.Plus, Card, Ink, desc = "托管配置") { hostedSheet = true } }

        // ---- 托管配置：整份 config.yaml 从链接拉取 ----
        HostedCard(vm) { hostedSheet = true }
        SpacerH(Dim.Gap)

        // ---- 节点订阅（proxy-providers） ----
        val prov = vm.providers
        val names = prov?.filter { it.vehicleType != "Compatible" && it.name != "default" }
        when {
            vm.subsMsg != null && prov == null -> Note(vm.subsMsg!!, if (vm.subsMsg == "内核未运行") "info" else "warn")
            prov == null -> EmptyCard("正在读取订阅…")
            names.isNullOrEmpty() -> BentoCard(Modifier.fillMaxWidth()) {
                Text("没有节点订阅", color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold)
                Text("在「编辑配置 → 添加节点订阅」里添加", color = Gray, fontSize = Type.Small)
            }
            else -> Column(verticalArrangement = Arrangement.spacedBy(Dim.Gap)) {
                names.forEach { p -> SubCard(p, vm.subsExit) { subSheet = p } }
            }
        }
        SpacerH(Dim.Gap)
        SettingsCard {
            NavRow("编辑配置", null, if (vm.status.configValid == false) "未通过校验" else null, valueColor = Red) { open(Sub.Editor) }
        }

        // ---- 代理方式 ----
        SectionTitle("代理方式")
        SettingsCard {
            val mode = if (MODE_SHORT.containsKey(s["PROXY_MODE"])) s["PROXY_MODE"]!! else "tproxy"
            NavRow("代理模式", null, MODE_SHORT[mode]) { open(Sub.Mode) }
            InsetDivider()
            val appm = when (s["APP_MODE"] ?: "off") {
                "blacklist" -> "排除 $appsCount 个应用"
                "whitelist" -> "仅 $appsCount 个应用"
                else -> "全部应用"
            }
            NavRow("分应用代理", null, appm, onClick = openModeApps)
        }
        Collapse(vm.modeBusy.isNotEmpty()) { Text(vm.modeBusy, Modifier.padding(top = 6.dp).pulseAlpha(true, 0.5f, 1000), color = Amber, fontSize = Type.Small) }

        // ---- 模块 ----
        SectionTitle("模块")
        SettingsCard {
            SwitchRow("开机自启", null, s["ENABLE"] != "0", mp != null && vm.modeBusy.isEmpty()) { vm.modeSave(mapOf("ENABLE" to if (it) "1" else "0"), "") }
            InsetDivider()
            NavRow("Wi‑Fi 智能启停", null, if (s["SMART"] == "on") "已启用" else "未启用") { open(Sub.Smart) }
            InsetDivider()
            NavRow("日志与诊断") { open(Sub.Log) }
            InsetDivider()
            NavRow("通用设置") { open(Sub.More) }
        }
        vm.modeLoadError?.let { SpacerH(8.dp); Note(it, "warn") }
        SpacerH(8.dp)
    }

    if (hostedSheet) HostedSheet(vm) { hostedSheet = false }
    subSheet?.let { p -> SubSheet(vm, p) { subSheet = null } }
}

private val HOSTED_HOURS = listOf(0, 6, 12, 24, 72)
private val HOSTED_LABELS = listOf("手动", "6 小时", "12 小时", "每天", "3 天")

private fun agoEpoch(sec: Long): String {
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

private fun hoursLabel(h: Int): String = when {
    h <= 0 -> "手动更新"
    h % 24 == 0 -> if (h == 24) "每天更新" else "每 ${h / 24} 天更新"
    else -> "每 $h 小时更新"
}

/** 托管配置卡：名称 / 链接域名、自动更新间隔、流量与到期（服务器给了 subscription-userinfo 时）、上次更新 */
@Composable
private fun HostedCard(vm: AppVm, onOpen: () -> Unit) {
    val h = vm.hosted
    when {
        vm.hostedMissing -> Note("托管配置需要新版模块：在「通用设置」里更新模块并重启后可用。", "warn")
        h == null -> EmptyCard("正在读取托管配置…")
        !h.active -> BentoCard(Modifier.fillMaxWidth(), onClick = onOpen) {
            Text("托管配置", color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold)
            SpacerH(2.dp)
            Text("未设置 · 填一个配置链接，整份配置从这里拉取，可定期自动更新", color = Gray, fontSize = Type.Small)
        }
        else -> BentoCard(Modifier.fillMaxWidth(), onClick = onOpen) {
            val host = remember(h.url) { try { java.net.URI(h.url).host ?: h.url } catch (_: Exception) { h.url } }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(h.name.ifBlank { host }, Modifier.weight(1f), color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (vm.hostedBusy == "update") CircularProgressIndicator(Modifier.size(14.dp), color = Orange, strokeWidth = 2.dp)
                else Tag(hoursLabel(h.interval.coerceAtLeast(0)), if (h.interval > 0) GreenSoft else Beige, if (h.interval > 0) Green else Muted)
            }
            if (h.name.isNotBlank()) Text(host, color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis)
            SpacerH(10.dp)
            val expire = if (h.expire > 0) java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(h.expire * 1000)) + " 到期" else ""
            if (h.total > 0) {
                val used = h.upload + h.download
                val pct = (used.toFloat() / h.total).coerceIn(0f, 1f)
                Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Beige)) {
                    Box(Modifier.fillMaxWidth(pct).height(6.dp).clip(RoundedCornerShape(3.dp)).background(if (pct > 0.9f) Red else Orange))
                }
                SpacerH(8.dp)
                Row {
                    Text("已用 ${gb(used)} / ${gb(h.total)}", Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1)
                    if (expire.isNotEmpty()) Text(expire, color = Gray, fontSize = Type.Small, maxLines = 1)
                }
                SpacerH(4.dp)
            }
            val failed = h.lastStatus == "error" || h.lastStatus == "invalid"
            val line = when {
                failed -> h.lastMsg.ifBlank { "上次更新失败" }
                h.lastOk > 0 -> agoEpoch(h.lastOk) + "更新" + if (h.total <= 0 && expire.isNotEmpty()) " · $expire" else ""
                else -> "还没有更新过"
            }
            Text(line, color = if (failed) Red else Gray, fontSize = Type.Small, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** 托管配置：链接 / 名称 / 自动更新间隔；保存并更新、立即更新、移除 */
@Composable
private fun HostedSheet(vm: AppVm, onDismiss: () -> Unit) {
    val h = vm.hosted
    val curUrl = h?.url ?: ""
    var url by remember { mutableStateOf(curUrl) }
    var name by remember { mutableStateOf(h?.name ?: "") }
    val initHours = when {
        h == null -> 24
        h.interval >= 0 && h.active -> h.interval
        h.intervalHint > 0 -> h.intervalHint
        else -> 24
    }
    var hours by remember { mutableStateOf(initHours) }
    var err by remember { mutableStateOf<String?>(null) }
    var askRemove by remember { mutableStateOf(false) }
    val busy = vm.hostedBusy
    val u = url.trim()
    val urlChanged = u != curUrl
    val changed = urlChanged || name.trim() != (h?.name ?: "") || hours != (h?.interval ?: -1)
    Sheet(
        "托管配置",
        "从链接拉取整份配置替换 config.yaml（自动备份）。编辑器里添加的节点订阅会保留，其他手动改动会被覆盖。",
        onDismiss = { if (busy == null) onDismiss() },
    ) {
        InputField(url, "配置链接 https://…", keyboard = KeyboardType.Uri) { url = it; err = null }
        SpacerH(8.dp)
        InputField(name, "名称（可选）", mono = false) { name = it }
        SpacerH(14.dp)
        Text("自动更新", color = Gray, fontSize = Type.Small, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
        // 不在预设里的间隔（服务器建议的 / 以前设的）就近选一个
        val sel = HOSTED_HOURS.indexOf(hours).takeIf { it >= 0 } ?: HOSTED_HOURS.indices.minByOrNull { kotlin.math.abs(HOSTED_HOURS[it] - hours) } ?: 3
        Segmented(HOSTED_LABELS, sel) { hours = HOSTED_HOURS[it] }
        if (hours > 0 && HOSTED_HOURS.indexOf(hours) < 0) Text(hoursLabel(hours), Modifier.padding(start = 4.dp, top = 6.dp), color = Gray, fontSize = Type.Small)
        err?.let { Text(it, Modifier.padding(top = 8.dp), color = Red, fontSize = 12.sp) }
        SpacerH(16.dp)
        PrimaryButton(
            when {
                busy == "update" -> "正在更新"
                urlChanged || !(h?.active ?: false) -> "保存并更新"
                changed -> "保存"
                else -> "立即更新"
            },
            enabled = busy == null && u.isNotEmpty(), busy = busy == "update" || busy == "save",
        ) {
            if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(u)) { err = "请输入 http(s) 链接"; return@PrimaryButton }
            when {
                urlChanged || !(h?.active ?: false) -> vm.saveHosted(u, name.trim(), hours, updateNow = true, done = onDismiss)
                changed -> vm.saveHosted(u, name.trim(), hours, updateNow = false, done = onDismiss)
                else -> vm.updateHosted(onDismiss)
            }
        }
        if (h?.active == true) {
            SpacerH(10.dp)
            GhostButton("移除托管", enabled = busy == null, busy = busy == "remove") { askRemove = true }
        }
    }
    if (askRemove) ConfirmSheet("移除托管配置？", "不再从这个链接更新，当前的 config.yaml 保持不变。", "移除", danger = true, onDismiss = { askRemove = false }) {
        askRemove = false
        vm.saveHosted("", "", 0, updateNow = false, done = onDismiss)
    }
}

/** 订阅详情：可改链接（写回 config.yaml 并重启）、立即更新 */
@Composable
private fun SubSheet(vm: AppVm, p: Provider, onDismiss: () -> Unit) {
    val remote = p.vehicleType == "HTTP"
    val cur = vm.providerUrls[p.name]
    var url by remember(cur) { mutableStateOf(cur ?: "") }
    var err by remember { mutableStateOf<String?>(null) }
    val busy = vm.updatingProvider == p.name
    Sheet(p.name, "${p.proxies.size} 个节点" + agoUpdated(p.updatedAt).let { if (it.isNotEmpty()) " · $it" else "" }, onDismiss = { if (!busy) onDismiss() }) {
        if (remote && cur != null) {
            InputField(url, "订阅链接", keyboard = KeyboardType.Uri) { url = it; err = null }
            err?.let { Text(it, Modifier.padding(top = 6.dp), color = Red, fontSize = 12.sp) }
            SpacerH(12.dp)
        }
        val changed = remote && cur != null && url.trim() != cur
        PrimaryButton(
            when { busy -> "正在更新"; changed -> "保存并更新"; else -> "立即更新" },
            enabled = remote && !busy, busy = busy,
        ) {
            if (changed) {
                val u = url.trim()
                if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(u)) err = "请输入 http(s) 链接"
                else vm.editProviderUrl(p.name, u, onDismiss)
            } else vm.updateProvider(p.name, onDismiss)
        }
    }
}


// ======================= 代理模式（mode.js） =======================

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun ModeScreen(vm: AppVm, focusApps: Boolean, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadMode() }
    var sheet by remember { mutableStateOf<String?>(null) }   // dns | port:KEY | table | mark | apps | selftest | diff | appmode
    val appsReq = remember { BringIntoViewRequester() }
    val mp = vm.modePage
    val S = mp?.settings ?: emptyMap()
    val P = mp?.proxy
    val running = vm.modeRunning
    val m = S["PROXY_MODE"]?.takeIf { AppVm.MODES.containsKey(it) } ?: "tproxy"
    val ov = S["CONFIG_OVERRIDE"] != "off"
    fun pi(k: String) = P?.optInt(k, 0)?.takeIf { it > 0 }?.toString()

    LaunchedEffect(focusApps, mp != null) { if (focusApps && mp != null) { delay(120); appsReq.bringIntoView() } }

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("代理模式", onBack) {
            when {
                vm.modeBusy.isNotEmpty() -> StatusPill(vm.modeBusy, "busy")
                mp == null -> StatusPill("读取中")
                !mp.proxyOk -> StatusPill("配置不匹配", "warn")
                !running -> StatusPill("未运行")
                mp.proxyActive -> StatusPill("规则已生效", "ok")
                else -> StatusPill("规则未生效", "err")
            }
        }
        if (mp == null) {
            if (vm.modeLoadError != null) Note(vm.modeLoadError!!, "err") else EmptyCard("正在读取…")
        } else {
        val modes = listOf("tun", "tproxy", "redirect", "mixed")
        Segmented(listOf("TUN", "TPROXY", "REDIRECT", "混合"), modes.indexOf(m)) { vm.modeSwitch(modes[it]) }
        SpacerH(10.dp)
        Note(AppVm.MODES[m]?.second ?: "")
        if (!mp.proxyOk && !mp.proxyMessage.isNullOrEmpty()) { SpacerH(8.dp); Note(mp.proxyMessage!!, "warn") }

        // ---- 运行配置 ----
        SectionTitle("运行配置")
        SettingsCard {
            SwitchRow("按模式调整配置", null, ov) { vm.modeSave(mapOf("CONFIG_OVERRIDE" to if (it) "on" else "off"), "restart") }
            if (ov) {
                InsetDivider()
                NavRow("DNS 模式", null, DNSM_LONG.firstOrNull { it.first == (S["DNS_MODE"] ?: "config") }?.second ?: "沿用配置") { sheet = "dns" }
                InsetDivider()
                NavRow("查看调整内容", null) { vm.loadDiff(); sheet = "diff" }
            }
        }

        // ---- 入站端口 ----
        SectionTitle("入站端口")
        // (标签, settings 键, 当前值, 默认值)；null 键 = 只读行
        data class PortRow(val label: String, val key: String?, val value: String?, val mono: Boolean)
        val portRows = buildList {
            fun port(label: String, key: String, cur0: String?, def: Int) {
                val cur = cur0 ?: if (ov) (S[key] ?: def.toString()) else null
                add(PortRow(label, if (ov) "$key:$def" else null, cur ?: "未设置", cur != null))
            }
            if (m == "tproxy") port("tproxy-port", "TPROXY_PORT", pi("tproxy_port"), 7893)
            if (m == "redirect" || m == "mixed") port("redir-port", "REDIR_PORT", pi("redir_port"), 7892)
            if (m == "tun" || m == "mixed") add(PortRow("TUN 网卡", null, S["TUN_DEVICE"] ?: "clarity0", true))
            add(PortRow("DNS 监听", null, pi("dns_port")?.let { ":$it" } ?: "未设置", pi("dns_port") != null))
        }
        SettingsCard {
            portRows.forEachIndexed { i, r ->
                if (i > 0) InsetDivider()
                NavRow(r.label, null, r.value, mono = r.mono, onClick = r.key?.let { k -> { sheet = "port:$k:${r.label}" } })
            }
        }
        SpacerH(Dim.Gap)
        SettingsCard { NavRow("连通性自检", null) { vm.runSelfTest(); sheet = "selftest" } }

        // ---- 流量范围 ----
        SectionTitle("流量范围")
        SettingsCard {
            SwitchRow("DNS 劫持", null, S["DNS_HIJACK"] != "off") {
                vm.modeSave(mapOf("DNS_HIJACK" to if (it) "on" else "off"), "reload")
            }
            InsetDivider()
            SwitchRow("代理 IPv6", null, S["PROXY_IPV6"] == "on") {
                vm.modeSave(mapOf("PROXY_IPV6" to if (it) "on" else "off"), if (ov) "restart" else "reload")
            }
            InsetDivider()
            SwitchRow("局域网直连", null, S["BYPASS_LAN"] != "off") { vm.modeSave(mapOf("BYPASS_LAN" to if (it) "on" else "off"), "reload") }
            InsetDivider()
            SwitchRow("代理共享网络", null, S["PROXY_HOTSPOT"] == "on") {
                vm.modeSave(mapOf("PROXY_HOTSPOT" to if (it) "on" else "off"), if (ov) "restart" else "reload")
            }
            if (S["PROXY_IPV6"] != "on") {
                InsetDivider()
                SwitchRow("阻止 IPv6 绕过", null, S["IPV6_BLOCK"] != "off") { vm.modeSave(mapOf("IPV6_BLOCK" to if (it) "on" else "off"), "reload") }
            }
            if (m == "redirect") {
                InsetDivider()
                SwitchRow("阻止 QUIC", null, S["QUIC_BLOCK"] != "off") { vm.modeSave(mapOf("QUIC_BLOCK" to if (it) "on" else "off"), "reload") }
            }
        }

        // ---- 分应用代理 ----
        Box(Modifier.bringIntoViewRequester(appsReq)) { SectionTitle("分应用代理") }
        SettingsCard {
            val appm = S["APP_MODE"] ?: "off"
            NavRow("代理范围", null, APPM.firstOrNull { it.first == appm }?.second ?: "全部应用") { sheet = "appmode" }
            if (appm != "off") {
                InsetDivider()
                NavRow("应用名单", null, "${mp.appsCount} 个应用") { vm.loadApps(); sheet = "apps" }
            }
        }

        // ---- 高级 ----
        SectionTitle("高级")
        SettingsCard {
            if (m != "redirect") {
                NavRow("路由标记 fwmark", null, S["FWMARK"] ?: "0x20", mono = true) { sheet = "mark" }
                InsetDivider()
                NavRow("策略路由表", null, S["ROUTE_TABLE"] ?: "2024", mono = true) { sheet = "table" }
                InsetDivider()
            }
            NavRow("内核运行组", null, "GID " + (S["CORE_GID"] ?: "3005"), mono = true)
            InsetDivider()
            NavRow("routing-mark", null, P?.str("routing_mark")?.takeIf { it.isNotEmpty() && it != "0" } ?: "未设置", mono = true)
        }
        }
    }

    val sh = sheet
    when {
        sh == null -> {}
        sh == "dns" -> PickSheet("DNS 模式", DNSM_LONG, S["DNS_MODE"] ?: "config", onDismiss = { sheet = null }) { vm.modeSave(mapOf("DNS_MODE" to it), "restart") }
        sh == "appmode" -> PickSheet(
            "代理范围",
            listOf(Triple("off", "全部应用", "全部应用走代理"), Triple("blacklist", "黑名单", "名单内直连，其余走代理"), Triple("whitelist", "白名单", "仅名单内走代理")),
            S["APP_MODE"] ?: "off", onDismiss = { sheet = null },
        ) { vm.modeSave(mapOf("APP_MODE" to it), "reload") }
        sh.startsWith("port:") -> {
            val (_, key, def, label) = sh.split(":", limit = 4)
            NumberSheet(label, S[key]?.toIntOrNull() ?: def.toInt(), 1024, 65535, desc = "以 config.yaml 为准。", onDismiss = { sheet = null }) {
                vm.modeSave(mapOf(key to it.toString()), "restart")
            }
        }
        sh == "table" -> NumberSheet("策略路由表", S["ROUTE_TABLE"]?.toIntOrNull() ?: 2024, 100, 65000, desc = "请避免与系统已用的路由表编号冲突。", onDismiss = { sheet = null }) {
            vm.modeSave(mapOf("ROUTE_TABLE" to it.toString()), "reload")
        }
        sh == "mark" -> TextSheet(
            "路由标记 fwmark", initial = S["FWMARK"] ?: "0x20", desc = "十六进制或十进制，不可与 routing-mark 相同。",
            validate = { v ->
                val rm = P?.str("routing_mark")?.takeIf { it.isNotEmpty() }
                when {
                    !Regex("^(0x[0-9a-fA-F]{1,8}|[0-9]{1,10})$").matches(v) -> "格式不正确"
                    rm != null && markNum(v) != null && markNum(v) == markNum(rm) -> "不能与 routing-mark 相同"
                    else -> null
                }
            },
            onDismiss = { sheet = null },
        ) { sheet = null; vm.modeSave(mapOf("FWMARK" to it), "reload") }
        sh == "selftest" -> Sheet("连通性自检", "只读，不改动配置。", onDismiss = { sheet = null }) {
            val l = vm.selfTest
            if (l.isNullOrEmpty()) EmptyCard(vm.selfTestMsg ?: "正在检查…")
            else SettingsCard {
                val lv = mapOf("ok" to "正常", "warn" to "注意", "fail" to "异常")
                l.forEachIndexed { i, it ->
                    if (i > 0) InsetDivider()
                    NavRow(it.k, it.v, lv[it.lv], valueColor = when (it.lv) { "ok" -> Green; "warn" -> Amber; "fail" -> Red; else -> null })
                }
            }
        }
        sh == "diff" -> Sheet("运行配置调整", "「+」运行副本新增，「-」原配置被替换。", onDismiss = { sheet = null }) {
            BentoCard(Modifier.fillMaxWidth(), padding = 12.dp) {
                Text(vm.diffText ?: "正在生成…", color = Ink, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
            }
        }
        sh == "apps" -> AppsSheet(vm, S["APP_MODE"] == "whitelist") { sheet = null }
    }
}

private fun markNum(v: String): Long? = try { if (v.startsWith("0x", true)) v.substring(2).toLong(16) else v.toLong() } catch (_: Exception) { null }

private val DNSM_LONG = listOf(
    Triple("config", "沿用配置", "使用 config.yaml 中的 enhanced-mode"),
    Triple("fake-ip", "Fake-IP", "返回虚拟地址，解析快、规则匹配稳定"),
    Triple("redir-host", "真实 IP", "返回真实解析结果，自动启用域名嗅探（sniffer）"),
)
private val APPM = listOf("off" to "全部应用", "blacklist" to "黑名单", "whitelist" to "白名单")

/** 应用名单（按包名勾选） */
@Composable
private fun AppsSheet(vm: AppVm, whitelist: Boolean, onDismiss: () -> Unit) {
    var q by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<String>() }
    var inited by remember { mutableStateOf(false) }
    val apps = vm.apps
    LaunchedEffect(apps) { if (apps != null && !inited) { picked.clear(); picked.addAll(apps.filter { it.sel }.map { it.pkg }); inited = true } }
    Sheet("应用名单", if (whitelist) "仅勾选的应用走代理。" else "勾选的应用直连。", onDismiss = onDismiss) {
        SearchField(q, "搜索包名", mono = true) { q = it }
        SpacerH(8.dp)
        if (apps == null) EmptyCard(vm.appsMsg ?: "正在读取已安装应用…")
        else {
            val ql = q.trim().lowercase()
            val shown = apps.filter { ql.isEmpty() || it.pkg.lowercase().contains(ql) }
                .sortedWith(compareByDescending<AppPkg> { it.pkg in picked }.thenBy { it.pkg }).take(300)
            Text("已选 ${picked.size} 个", color = Gray, fontSize = 12.sp)
            SpacerH(6.dp)
            if (shown.isEmpty()) EmptyCard("没有匹配的应用")
            else SettingsCard {
                shown.forEachIndexed { i, a ->
                    if (i > 0) InsetDivider()
                    val on = a.pkg in picked
                    Row(
                        Modifier.fillMaxWidth().clickable { if (on) picked.remove(a.pkg) else picked.add(a.pkg) }.padding(horizontal = Dim.RowPadH, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(a.pkg, Modifier.weight(1f), color = Ink, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        CheckDot(on) { if (on) picked.remove(a.pkg) else picked.add(a.pkg) }
                    }
                }
            }
        }
        SpacerH(12.dp)
        PrimaryButton("保存名单", enabled = apps != null, busy = vm.appsSaving) { vm.saveApps(picked.toList(), onDismiss) }
    }
}

// ======================= 智能启停（smart.js） =======================

@Composable
fun SmartScreen(vm: AppVm, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadSmart() }
    var sheet by remember { mutableStateOf<String?>(null) }   // cell | nonet | debounce
    var input by remember { mutableStateOf("") }
    val S = vm.settingsMap
    val on = S["SMART"] == "on"

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("智能启停", onBack) {
            OrangeSwitch(on, vm.settingsLoaded) { v ->
                vm.setSettingAsync(mapOf("SMART" to if (v) "on" else "off"), if (v) "智能启停已启用" else "智能启停已关闭，已解除规则暂停")
            }
        }
        if (!vm.settingsLoaded) {
            if (vm.smartError != null) Note(vm.smartError!!, "err") else EmptyCard("正在读取…")
        } else {

        // ---- 当前网络 ----
        val s = vm.smart
        val net = mapOf("wifi" to "Wi-Fi", "cellular" to "移动数据", "none" to "无网络连接", "unknown" to "无法识别网络")
        var title: String
        var desc: String? = null
        var icon = Glyph.Wifi
        var tag: Pair<String, Boolean>? = null
        if (vm.smartDetecting && s.net == null) { title = "正在识别当前网络"; desc = "读取 Wi-Fi 状态通常需要 1–2 秒" }
        else if (s.net == "wifi") {
            title = s.ssid ?: "已连接 Wi-Fi"
            if (s.ssid == null) desc = "无法读取 SSID，可手动添加" else tag = (if (s.inList) "名单内" else "名单外") to s.inList
        } else { title = net[s.net] ?: "网络状态未知"; icon = if (s.net == "cellular") Glyph.Cell else Glyph.WifiOff }
        if (desc == null) {
            val dec = mapOf("start" to "启动代理", "stop" to "暂停代理", "keep" to "保持当前状态")
            desc = if (!on) "智能启停未启用" else "规则判定：" + (dec[s.would] ?: "保持当前状态") + (s.reason?.let { " · $it" } ?: "")
            if (on && s.daemon == false) desc = "守护进程未运行，请重开总开关"
        }
        BentoCard(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(OrangeSoft), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(22.dp), tint = Orange)
                }
                SpacerW(12.dp)
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f, fill = false), color = Ink, fontSize = Type.CardTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        tag?.let { SpacerW(6.dp); if (it.second) Tag(it.first, GreenSoft, Green) else Tag(it.first, OrangeSoft, Orange) }
                    }
                    Text(desc ?: "", color = Gray, fontSize = Type.Small, maxLines = 2)
                }
            }
        }

        // ---- 命中动作 ----
        val mode = if (S["SMART_MODE"] == "start_on_match") "start_on_match" else "stop_on_match"
        SectionTitle("连接名单内 Wi-Fi 时")
        val modes = listOf("stop_on_match", "start_on_match")
        Segmented(listOf("暂停代理", "启动代理"), modes.indexOf(mode)) { i ->
            val v = modes[i]
            vm.setSettingAsync(mapOf("SMART_MODE" to v), if (v == "stop_on_match") "名单内网络将暂停代理" else "仅在名单内网络启动代理")
        }
        SpacerH(8.dp)
        Note(if (mode == "stop_on_match") "适用于家庭或办公网络已具备代理环境、无需本机代理的场景。" else "仅名单内网络启动代理。")

        // ---- Wi-Fi 名单 ----
        SectionTitle("Wi-Fi 名单", "＋ 添加当前网络") { vm.ssidAddCurrent() }
        // 名单增删时卡片高度平滑过渡；正在移除的行淡出脉冲
        Box(Modifier.fillMaxWidth().animateContentSize(Motion.tween(Motion.BASE))) { SettingsCard {
            vm.ssids.forEachIndexed { i, n ->
                if (i > 0) InsetDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 50.dp).pulseAlpha(vm.removingSsid == n, 0.25f, 900, rest = 0.4f).enterRise(0, Motion.BASE, 6.dp).padding(start = Dim.RowPadH, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        Text(n, Modifier.weight(1f, fill = false), color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (n == s.ssid) { SpacerW(6.dp); Tag("当前", OrangeSoft, Orange) }
                    }
                    Box(Modifier.size(36.dp).pressable(CircleShape, Color.Transparent, 0.9f, enabled = vm.removingSsid == null) { vm.ssidRemove(n) }, contentAlignment = Alignment.Center) {
                        Icon(Glyph.Close, "移除 $n", Modifier.size(15.dp), tint = Gray)
                    }
                }
            }
            if (vm.ssids.isNotEmpty()) InsetDivider()
            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(start = Dim.RowPadH, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (input.isEmpty()) Text("添加 SSID，支持 前缀* / *后缀", color = Gray, fontSize = 14.sp, maxLines = 1)
                    BasicTextField(input, { input = it }, singleLine = true, textStyle = TextStyle(color = Ink, fontSize = 14.sp), cursorBrush = SolidColor(Orange), modifier = Modifier.fillMaxWidth())
                }
                Text(
                    "添加",
                    Modifier.pressable(RoundedCornerShape(10.dp), Orange, 0.95f) { val v = input.trim(); vm.ssidAdd(v); if (v.isNotEmpty() && v !in vm.ssids) input = "" }.padding(horizontal = 12.dp, vertical = 6.dp),
                    color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                )
            }
        } }

        // ---- 其他网络 ----
        SectionTitle("其他网络")
        SettingsCard {
            NavRow("移动数据", null, actLabel(S["SMART_ON_CELLULAR"] ?: "start")) { sheet = "cell" }
            InsetDivider()
            NavRow("无网络连接", null, actLabel(S["SMART_ON_NO_NET"] ?: "keep")) { sheet = "nonet" }
            InsetDivider()
            NavRow("切换防抖", null, (S["SMART_DEBOUNCE"] ?: "3") + " 秒") { sheet = "debounce" }
        }
        SpacerH(Dim.Gap)
        Note("SSID 可被仿冒，勿作安全策略。")
        }
    }

    when (sheet) {
        "cell" -> PickSheet("使用移动数据时", ACT, S["SMART_ON_CELLULAR"] ?: "start", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("SMART_ON_CELLULAR" to it)) }
        "nonet" -> PickSheet("无网络连接时", ACT, S["SMART_ON_NO_NET"] ?: "keep", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("SMART_ON_NO_NET" to it)) }
        "debounce" -> NumberSheet("切换防抖", S["SMART_DEBOUNCE"]?.toIntOrNull() ?: 3, 1, 60, "秒", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("SMART_DEBOUNCE" to it.toString())) }
    }
}

private val ACT = listOf(Triple("start", "启动代理", null), Triple("stop", "暂停代理", null), Triple("keep", "保持当前状态", null))
private fun actLabel(v: String) = ACT.firstOrNull { it.first == v }?.second ?: "保持当前状态"

// ======================= 通用设置（more.js） =======================

@Composable
fun MoreScreen(vm: AppVm, openSub: (Sub) -> Unit, openUrl: (String) -> Unit, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadMore(); vm.checkUpdates() }
    var sheet by remember { mutableStateOf<String?>(null) }   // motion | delay | max
    val S = vm.settingsMap
    val st = vm.status

    RiseColumn(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Dim.Page).padding(bottom = 32.dp)) {
        SubHeader("通用设置", onBack)

        // ---- 外观 ----
        SectionTitle("外观")
        val themes = listOf("system", "light", "dark")
        Segmented(listOf("跟随系统", "浅色", "深色"), themes.indexOf(ThemeState.mode).coerceAtLeast(0)) { ThemeState.setTheme(themes[it]) }
        SpacerH(12.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ThemeState.ACCENTS.forEach { (k, c, label) ->
                val on = ThemeState.accent == k
                Box(
                    Modifier.size(36.dp).pressable(CircleShape, c, 0.9f) { ThemeState.setAccentColor(k) }
                        .then(if (on) Modifier.border(3.dp, Ink, CircleShape) else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    val sc = animateFloatAsState(if (on) 1f else 0f, Motion.tween(260, Motion.EaseSpring), label = "accent")
                    Icon(Glyph.Check, label, Modifier.size(16.dp).graphicsLayer { scaleX = sc.value; scaleY = sc.value; alpha = sc.value.coerceIn(0f, 1f) }, tint = Color.White)
                }
            }
        }
        SpacerH(10.dp)
        SettingsCard {
            SwitchRow("动画效果", null, ThemeState.motion != "off", true) { ThemeState.setMotionTier(if (it) "full" else "off") }
        }

        // ---- 启动与守护 ----
        SectionTitle("启动与守护")
        SettingsCard {
            SwitchRow("开机自动启动", null, S["ENABLE"] != "0", vm.settingsLoaded) { vm.setSettingAsync(mapOf("ENABLE" to if (it) "1" else "0")) }
            InsetDivider()
            NavRow("启动延迟", null, (S["BOOT_DELAY"] ?: "10") + " 秒", enabled = vm.settingsLoaded) { sheet = "delay" }
            InsetDivider()
            SwitchRow("看门狗", null, S["WATCHDOG"] != "off", vm.settingsLoaded) { vm.setSettingAsync(mapOf("WATCHDOG" to if (it) "on" else "off")) }
            InsetDivider()
            NavRow("重启上限", null, "10 分钟内 " + (S["WATCHDOG_MAX_RESTART"] ?: "3") + " 次", enabled = vm.settingsLoaded) { sheet = "max" }
        }
        SpacerH(Dim.Gap)
        Note("关闭后内核退出时仍会自动清理规则，不会断网。")

        // ---- 内核与配置 ----
        SectionTitle("内核与配置")
        SettingsCard {
            NavRow("更新 GeoData", null, if (vm.updating == "geodata") "正在更新…" else null, enabled = vm.updating == null, busy = vm.updating == "geodata") { vm.runUpdate("geodata") }
        }

        // ---- 关于 ----
        SectionTitle("关于")
        SettingsCard {
            NavRow("数据目录", null, Root.DATA, mono = true)
            InsetDivider()
            // 有新版本时右侧显示「新版本 bN」，点一下下载并安装
            val au = vm.appUpdate
            NavRow(
                "App 版本", null,
                when {
                    vm.selfUpdating == "app" -> "正在更新…"
                    au != null -> "新版本 " + au.tag.removePrefix("clarity-")
                    vm.updateCheck == "checking" -> "检查中…"
                    vm.updateCheck == "fail" -> BuildConfig.VERSION_NAME + " · 检查失败"
                    else -> BuildConfig.VERSION_NAME
                },
                mono = au == null && vm.selfUpdating != "app",
                valueColor = if (au != null) Orange else null,
                busy = vm.selfUpdating == "app",
                chevron = au != null,
                onClick = when {
                    vm.selfUpdating != null -> null
                    au != null -> ({ vm.updateApp() })
                    else -> ({ vm.checkUpdates(force = true) })
                },
            )
            InsetDivider()
            val mu = vm.moduleUpdate
            val mod = vm.moduleActive
            NavRow(
                "模块内核", null,
                when {
                    vm.selfUpdating == "module" -> "正在更新…"
                    mu != null -> "新版本 " + mu.moduleVersion.substringAfterLast('-')
                    vm.moduleNeedsReboot -> "重启后生效"
                    else -> mod?.activeVersion?.ifEmpty { null } ?: BuildConfig.MODULE_VERSION
                },
                mono = mu == null && !vm.moduleNeedsReboot && vm.selfUpdating != "module",
                valueColor = if (mu != null || vm.moduleNeedsReboot) Orange else null,
                busy = vm.selfUpdating == "module",
                chevron = mu != null || vm.moduleNeedsReboot,
                onClick = when {
                    vm.selfUpdating != null -> null
                    mu != null -> ({ vm.updateModule() })
                    vm.moduleNeedsReboot -> ({ sheet = "reboot" })
                    else -> null
                },
            )
        }
        SpacerH(Dim.Gap)
        Note("不会改动 config.yaml，只调整运行副本。")
    }

    when (sheet) {
        "delay" -> NumberSheet("启动延迟", S["BOOT_DELAY"]?.toIntOrNull() ?: 10, 0, 120, "秒", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("BOOT_DELAY" to it.toString())) }
        "reboot" -> ConfirmSheet("重启手机", "模块内核已更新，重启后生效。", okText = "立即重启", onDismiss = { sheet = null }) { sheet = null; vm.rebootPhone() }
        "max" -> NumberSheet("重启上限", S["WATCHDOG_MAX_RESTART"]?.toIntOrNull() ?: 3, 1, 10, "次", onDismiss = { sheet = null }) { vm.setSettingAsync(mapOf("WATCHDOG_MAX_RESTART" to it.toString())) }
    }
}


// ======================= 日志（Honk Box LogsScreen 同款：运行日志 / 内核日志 / 诊断） =======================

@Composable
fun LogsScreen(vm: AppVm, onBack: () -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var askClear by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vm.setLevel("all") }
    Polling(3000) {
        when (tab) {
            0 -> vm.pullLog()
            1 -> vm.loadEngineLog()
        }
    }
    LaunchedEffect(tab) { if (tab == 2 && vm.selfTest == null) vm.runSelfTest() }
    val text = when (tab) {
        0 -> vm.logLines.joinToString("\n")
        1 -> vm.engineLog
        else -> vm.diagText
    }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    // 日志跟随末尾；诊断从顶部读
    LaunchedEffect(tab, text) { if (tab != 2) scroll.scrollTo(scroll.maxValue) }
    LaunchedEffect(tab) { if (tab == 2) scroll.scrollTo(0) }
    Column(Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = Dim.Page)) {
        SubHeader("日志", onBack) {
            RoundButton(Glyph.Copy, Card, Ink, desc = "复制") {
                if (text.isNotBlank()) {
                    ctx.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(listOf("运行日志", "内核日志", "诊断")[tab], text))
                    vm.toast = "已复制"
                }
            }
            RoundButton(Glyph.Refresh, Card, Ink, busy = tab == 2 && vm.selfTest == null && vm.selfTestMsg == "正在检查…", desc = "刷新") {
                when (tab) {
                    0 -> scope.launch { vm.pullLog() }
                    1 -> scope.launch { vm.loadEngineLog() }
                    else -> vm.runSelfTest()
                }
            }
        }
        Segmented(listOf("运行日志", "内核日志", "诊断"), tab) { tab = it }
        SpacerH(6.dp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when (tab) {
                    0 -> "模块脚本启停记录和 concord 输出（clarity.log）"
                    1 -> "直接读取内核控制器 /logs（实时）"
                    else -> "连通性自检：端口 · 规则 · 路由 · 命中（只读）"
                },
                Modifier.weight(1f), color = Gray, fontSize = Type.Small, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            when (tab) {
                0 -> Pill("清空") { askClear = true }
                2 -> Pill("导出诊断") { vm.exportDiag() }
            }
        }
        SpacerH(8.dp)
        BentoCard(Modifier.fillMaxWidth().weight(1f).padding(bottom = Dim.Page), padding = 12.dp) {
            Box(Modifier.fillMaxSize().verticalScroll(scroll).horizontalScroll(rememberScrollState())) {
                Text(text.ifEmpty { if (tab == 0 && vm.logLoaded) "（暂无日志）" else "读取中…" }, color = Ink, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
            }
        }
    }
    if (askClear) {
        ConfirmSheet("清空日志？", "将删除当前日志文件中的全部内容，已导出的诊断包不受影响。", "清空", danger = true, onDismiss = { askClear = false }) { vm.clearLog() }
    }
}
