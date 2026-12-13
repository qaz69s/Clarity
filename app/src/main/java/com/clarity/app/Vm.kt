package com.clarity.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** 当前出口：节点名、徽标、路径、延迟 */
data class ExitInfo(val name: String, val badge: String, val badgeKey: String?, val path: String, val delay: Int?)

/**
 * 全局 ViewModel：各页面的状态都在这里（切换标签页不丢，速率历史跨页面保留）。
 * 逻辑逐个移植自 webroot/js/views 下的各个 js。
 */
class AppVm(app: Application) : AndroidViewModel(app) {

    init {
        Prefs.init(app)
    }

    var toast by mutableStateOf<String?>(null)
    private fun say(s: String) { toast = s }
    private fun err(e: Throwable) = e.message ?: e.toString()

    /** MITM 页 */
    val mitm by lazy { MitmModel(viewModelScope, { say(it) }) { refreshStatus(true) } }

    init {
        // 开着 HTTPS 解密时，App 一启动就开始收实时命中记录
        viewModelScope.launch {
            try { if (MitmState.parse(Root.rx("cat ${Root.DATA}/mitm/state.json 2>/dev/null").out).enabled) MitmLive.ensure() } catch (_: Exception) { }
        }
    }

    // ======================= 状态 / 概览 =======================

    var status by mutableStateOf(Root.statusCache ?: CoreStatus(at = 0))
    var statusError by mutableStateOf<String?>(null)
    var powerBusy by mutableStateOf<String?>(null)
    var coreInstalled by mutableStateOf<Boolean?>(null)
    var coreDownloading by mutableStateOf(false)
    val running get() = status.running

    /** 60 个下载 / 上传速率样本，跨页面保留 */
    val dnS = mutableStateListOf<Double>().apply { repeat(60) { add(0.0) } }
    val upS = mutableStateListOf<Double>().apply { repeat(60) { add(0.0) } }
    var speedDn by mutableStateOf<Pair<String, String>?>(null)
    var speedUp by mutableStateOf<Pair<String, String>?>(null)
    var trafficTotal by mutableStateOf<String?>(null)
    var connCount by mutableStateOf<String?>(null)
    var memBytes by mutableStateOf<Long?>(null)
    private var last: Triple<Long, Long, Long>? = null   // at, down, up
    private var trBusy = false
    private var trFail = 0
    private var memAt = 0L
    private var stAt = 0L
    private var tickN = 0
    private var wasRunning = false

    var runMode by mutableStateOf<String?>(null)
    var exit by mutableStateOf<ExitInfo?>(null)
    var exitError by mutableStateOf<String?>(null)

    /** 出口 IP 质量：类型（住宅/机房…）、原生/广播、等级、组织 */
    var ipq by mutableStateOf<IpQuality?>(null)
    var ipqLoading by mutableStateOf(false)
    var ipqFailed by mutableStateOf(false)
    private var ipqNode: String? = null
    private var ipqAt = 0L
    private var ipqJob: kotlinx.coroutines.Job? = null

    /** 查询当前出口 IP 的质量。[force] 跳过缓存（点按重新查询） */
    fun loadIpQuality(force: Boolean = false, wait: Long = 0) {
        if (!running) return
        if (exit?.badge == "直") { ipq = null; ipqFailed = false; return }
        ipqJob?.cancel()
        ipqJob = viewModelScope.launch {
            if (wait > 0) delay(wait)
            ipqLoading = true
            try {
                val cfg = try { Api.configs() } catch (_: Exception) { Api.cached("configs") ?: JSONObject() }
                val ex = IpQualityLookup.exitIp(IpQualityLookup.proxyOf(cfg))
                ipqAt = System.currentTimeMillis()
                if (ex == null) { ipqFailed = ipq == null; return@launch }
                val q = IpQualityLookup.lookup(ex, force)
                if (q != null) { ipq = q; ipqFailed = false } else ipqFailed = ipq == null
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                ipqFailed = ipq == null
            } finally {
                ipqLoading = false
            }
        }
    }

    suspend fun refreshStatus(fresh: Boolean = false) {
        try {
            val s = Root.status(fresh)
            statusError = null
            if (powerBusy == null) applyStatus(s)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            statusError = "无法执行模块脚本：" + err(e)
        }
    }

    private fun applyStatus(s: CoreStatus) {
        status = s
        if (!s.running) {
            trafficTotal = null; connCount = null; memBytes = null; last = null
            exit = null
            ipqJob?.cancel(); ipq = null; ipqNode = null; ipqFailed = false; ipqLoading = false
        }
        if (s.running && !wasRunning) {
            showCachedExit()
            loadExit()
        }
        wasRunning = s.running
    }

    /** 概览页每秒一次：速率；状态每 10 秒一次（运行时长在两次之间本地累加） */
    suspend fun homeTick() {
        if (powerBusy == null && System.currentTimeMillis() - stAt > 10_000) {
            stAt = System.currentTimeMillis()
            viewModelScope.launch { refreshStatus() }
        }
        if (tickN % 20 == 19) loadExit()
        // 同一节点的出口 IP 也可能变（负载均衡、动态 IP）：10 分钟复查一次
        if (running && !ipqLoading && ipqAt > 0 && System.currentTimeMillis() - ipqAt > 10 * 60_000L) loadIpQuality()
        tickN++
        traffic()
    }

    fun homeRefresh() {
        stAt = System.currentTimeMillis()
        viewModelScope.launch { refreshStatus(true); loadExit() }
    }

    private suspend fun traffic() {
        if (!running || powerBusy != null || trBusy) return
        trBusy = true
        try {
            val c = Api.connections()
            trFail = 0
            if (!running) return
            val now = System.currentTimeMillis()
            val l = last
            if (l != null && now > l.first) {
                val dt = (now - l.first) / 1000.0
                val sd = maxOf(0L, c.downTotal - l.second) / dt
                val su = maxOf(0L, c.upTotal - l.third) / dt
                dnS.add(sd); dnS.removeAt(0); upS.add(su); upS.removeAt(0)
                speedDn = fmtSpeed(sd); speedUp = fmtSpeed(su)
            }
            last = Triple(now, c.downTotal, c.upTotal)
            trafficTotal = fmtBytes(c.downTotal + c.upTotal)
            connCount = c.conns.size.toString()
            if (memBytes == null && c.memory > 0) memBytes = c.memory
            if (exitError != null && exit == null) loadExit()
            exitError = null
            if (now - memAt > 5000) {
                memAt = now
                viewModelScope.launch { Api.memory()?.let { if (running) memBytes = it } }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (++trFail >= 2 && running) exitError = "无法连接控制器：" + err(e)
        } finally {
            trBusy = false
        }
    }

    fun togglePower() {
        if (powerBusy != null) return
        val on = !running
        powerBusy = if (on) "正在启动" else "正在停止"
        viewModelScope.launch {
            try {
                val s = if (on) {
                    Root.start()
                    waitReady(20)
                } else {
                    Root.stop()
                    Root.status(true)
                }
                powerBusy = null
                Api.resetCtl()
                applyStatus(s)
                if (on) {
                    if (s.running) { say("已启动"); loadExit() } else say(s.lastError.ifBlank { "启动失败，见日志" })
                } else say(if (s.running) "停止失败，见日志" else "已停止")
            } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                powerBusy = null
                say("操作失败：" + err(e))
                refreshStatus(true)
            }
        }
    }

    private suspend fun waitReady(max: Int): CoreStatus {
        var n = 0
        while (true) {
            val s = try { Root.status(true) } catch (_: Exception) { null }
            if (s != null && (s.running || s.lastError.isNotBlank() || n >= max)) return s
            if (s == null && n >= max) return CoreStatus()
            n++
            delay(1000)
        }
    }

    fun setRunModeTo(m: String) {
        if (!running) return
        val prev = runMode
        runMode = m
        viewModelScope.launch {
            try { Api.setRunMode(m); loadExit() } catch (e: Exception) { runMode = prev; say("切换失败：" + err(e)) }
        }
    }

    fun loadCoreInfo() = viewModelScope.launch { try { coreInstalled = Root.coreInstalled() } catch (_: Exception) { } }

    fun downloadCore() {
        if (coreDownloading) return
        coreDownloading = true
        viewModelScope.launch {
            try {
                val r = Root.updateCore()
                if (r?.optString("status") == "ok") { say("内核已安装"); coreInstalled = true; refreshStatus(true) }
                else say("下载失败，检查 CORE_URL / CORE_REPO / GH_PROXY")
            } catch (e: Exception) { say("下载超时：" + err(e)) }
            coreDownloading = false
        }
    }

    private var exitLoading = false
    fun loadExit() {
        if (!running || exitLoading) return
        exitLoading = true
        viewModelScope.launch {
            try {
                // 必须包在 coroutineScope 里：async 子任务失败（控制器连不上）时异常交给这里的 catch，
                // 否则会直接取消 viewModelScope.launch 并让 App 闪退
                val (cfg, px, pv) = kotlinx.coroutines.coroutineScope {
                    listOf(
                        async { Api.configs() },
                        async { Api.proxies() },
                        async { try { Api.providers() } catch (_: Exception) { JSONObject() } },
                    ).awaitAll()
                }
                applyExit(cfg, px, pv)
                exitError = null
            } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                if (exit == null) exitError = err(e).ifBlank { "控制器不可用" }
            } finally {
                exitLoading = false
            }
        }
    }

    private fun showCachedExit() {
        val cc = Api.cached("configs"); val cp = Api.cached("proxies")
        if (cc != null && cp != null && exit == null) try { applyExit(cc, cp, Api.cached("providers") ?: JSONObject()) } catch (_: Exception) { }
    }

    private fun mergedProxies(px: JSONObject, pv: JSONObject): LinkedHashMap<String, Px> {
        val p = LinkedHashMap(Px.mapFrom(px))
        Provider.listFrom(pv).forEach { prov -> prov.proxies.forEach { x -> if (x.name.isNotEmpty() && x.name !in p) p[x.name] = x } }
        return p
    }

    private fun applyExit(cfg: JSONObject, px: JSONObject, pv: JSONObject) {
        val p = mergedProxies(px, pv)
        val mode = cfg.optString("mode", "rule").lowercase().ifEmpty { "rule" }
        runMode = mode
        var start: String? = when (mode) {
            "direct" -> "DIRECT"
            "global" -> "GLOBAL"
            else -> null
        }
        if (start == null) {
            val all = p["GLOBAL"]?.all?.takeIf { it.isNotEmpty() } ?: p.keys.toList()
            start = listOf("Proxy", "PROXY", "Proxies", "节点选择", "🚀 节点选择", "代理").firstOrNull { p[it]?.isGroup == true }
                ?: all.firstOrNull { p[it]?.type == "Selector" }
                ?: all.firstOrNull { p[it]?.isGroup == true }
        }
        val path = mutableListOf<String>()
        var cur = start
        var guard = 0
        while (cur != null && p[cur]?.isGroup == true && guard++ < 12) { path.add(cur); cur = p[cur]?.now }
        val node = p[cur]
        val name = node?.name ?: cur ?: "DIRECT"
        val type = node?.type ?: "Direct"
        var dl: Delay? = null
        fun take(d: Delay?) { if (d != null && (dl == null || d.time > dl!!.time)) dl = d }
        take(node?.history); node?.extra?.values?.forEach { take(it) }
        val delay = if (type == "Direct") -1 else dl?.ms
        val badge = regionOf(name, type)
        exit = ExitInfo(name, badge, if (badge == "直") "直" else countryOf(name), (if (path.isNotEmpty()) path.joinToString(" › ") + " · " else "") + ptype(type), delay)
        if (name != ipqNode) {
            val first = ipqNode == null
            ipqNode = name
            if (first && ipq == null) IpQualityLookup.last()?.let { ipq = it }
            if (!first) { ipq = null; ipqFailed = false }
            // 刚切换节点时旧连接还在断开，稍等再查
            loadIpQuality(wait = if (first) 0 else 1200)
        }
    }

    // ======================= 节点 =======================

    var P by mutableStateOf<Map<String, Px>>(emptyMap())
    var groups by mutableStateOf<List<String>>(emptyList())
    var pxMode by mutableStateOf("rule")
    var pxError by mutableStateOf<String?>(null)
    var pxStopped by mutableStateOf(false)
    var pxLoaded by mutableStateOf(false)
    /** 本次会话测得的延迟：name -> ms（0 = 超时） */
    val D = mutableStateMapOf<String, Int>()
    var openGroup by mutableStateOf(Prefs.get("px.open"))
    var testing by mutableStateOf(false)
    var pendingNode by mutableStateOf("")
    var pxSort by mutableStateOf(Prefs.get("px.sort") ?: "default")
    var hideTimeout by mutableStateOf(Prefs.get("px.hideTo") == "1")
    var silentMin by mutableStateOf(Prefs.get("px.silent")?.toIntOrNull() ?: 10)
    var lastTest by mutableStateOf(Prefs.get("px.lastTest")?.toLongOrNull() ?: 0L)
    /** 每个组冻结的节点顺序：延迟变化不会让屏幕上的列表重排 */
    private val frozen = HashMap<String, List<String>>()
    private val frozenSrc = HashMap<String, Set<String>>()   // 冻结时组的成员集合

    fun showCachedProxies() {
        if (pxLoaded) return
        val cp = Api.cached("proxies") ?: return
        if (cp.optJSONObject("proxies")?.length() ?: 0 == 0) return
        try { applyProxies(cp, Api.cached("configs") ?: JSONObject(), Api.cached("providers") ?: JSONObject()) } catch (_: Exception) { }
    }

    private fun applyProxies(px: JSONObject, cfg: JSONObject, pv: JSONObject) {
        val p = mergedProxies(px, pv)
        P = p
        pxMode = cfg.optString("mode", "rule").lowercase().ifEmpty { "rule" }
        val order = p["GLOBAL"]?.all?.takeIf { it.isNotEmpty() } ?: p.keys.toList()
        val g = order.filter { p[it]?.isGroup == true && p[it]?.hidden != true }.toMutableList()
        if (pxMode == "global" && p.containsKey("GLOBAL")) g.add(0, "GLOBAL")
        groups = g
        val o = openGroup
        if (o == null || (o.isNotEmpty() && (o !in p || o !in g))) {
            openGroup = g.firstOrNull { p[it]?.type == "Selector" } ?: g.firstOrNull() ?: ""
        }
        pxLoaded = true
        pxError = null
        pxStopped = false
    }

    private var pxLoading = false
    suspend fun loadProxies() {
        if (pxLoading) return
        pxLoading = true
        try {
            val (px, cfg, pv) = kotlinx.coroutines.coroutineScope {
                listOf(
                    async { Api.proxies() },
                    async { try { Api.configs() } catch (_: Exception) { JSONObject() } },
                    async { try { Api.providers() } catch (_: Exception) { JSONObject() } },
                ).awaitAll()
            }
            applyProxies(px, cfg, pv)
            restoreSelections()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val s = try { Root.status() } catch (_: Exception) { null }
            if (s != null && !s.running) { pxStopped = true; if (!pxLoaded) pxError = "内核未运行" }
            else if (pxLoaded) say("节点刷新失败：" + err(e))
            else pxError = "无法读取节点：" + err(e)
        } finally {
            pxLoading = false
        }
    }

    /** 最新测速：本次会话的结果，否则内核 history（默认 URL），否则 extra[testUrl] */
    private fun srvDelay(p: Px, url: String?): Int? {
        var best: Delay? = null
        fun take(d: Delay?) { if (d != null && (best == null || d.time > best!!.time)) best = d }
        if (url != null) p.extra[url]?.let { take(it) }
        take(p.history)
        if (best == null) p.extra.values.forEach { take(it) }
        return best?.ms
    }

    fun delayOf(name: String, depth: Int = 0, url: String? = null): Int? {
        val p = P[name] ?: return D[name]
        if (p.isGroup && depth < 8) return p.now?.let { delayOf(it, depth + 1, p.testUrl ?: url) }
        if (p.type == "Direct") return -1
        D[name]?.let { return it }
        return srvDelay(p, url)
    }

    fun members(g: String, q: String): List<String> {
        val grp = P[g] ?: return emptyList()
        // 只有成员集合没变时才复用冻结的顺序；改名 / 重新拉取订阅后成员变了就重算
        frozen[g]?.let { fz -> if (q.isEmpty() && frozenSrc[g] == grp.all.toSet()) return fz }
        var list = grp.all
        if (q.isNotEmpty()) list = list.filter { it.lowercase().contains(q) }
        if (hideTimeout) list = list.filter { val x = delayOf(it, 0, grp.testUrl); x == null || x != 0 }
        list = when (pxSort) {
            "delay" -> list.sortedBy { n ->
                val x = delayOf(n, 0, grp.testUrl)
                when { x == null -> 1_000_000; x <= 0 && x != -1 -> 10_000_000; else -> x }
            }
            "name" -> { val col = java.text.Collator.getInstance(java.util.Locale.CHINESE); list.sortedWith { a, b -> col.compare(a, b) } }
            else -> list
        }
        if (q.isEmpty()) { frozen[g] = list; frozenSrc[g] = grp.all.toSet() }
        return list
    }

    fun setSort(v: String) { pxSort = v; Prefs.set("px.sort", v); frozen.clear() }
    fun setHideTo(v: Boolean) { hideTimeout = v; Prefs.set("px.hideTo", if (v) "1" else "0"); frozen.clear() }
    fun setSilent(v: Int) { silentMin = v; Prefs.set("px.silent", v.toString()) }

    val nodeCount: Int
        get() = P.values.count { !it.isGroup && it.type != "Direct" && !Regex("^(Reject|Pass|Compatible)").containsMatchIn(it.type) }

    // ---- 选择的节点：重启手机 / 内核后恢复 ----
    // 内核的 store-selected 只在正常退出时落盘，关机时常被直接杀掉，所以 App 自己也记一份。
    private fun savedSel(): JSONObject = try { JSONObject(Prefs.get("px.sel") ?: "{}") } catch (_: Exception) { JSONObject() }
    private fun saveSel(g: String, n: String) { Prefs.set("px.sel", savedSel().put(g, n).toString()) }
    private var restoredPid = -1
    private suspend fun restoreSelections() {
        val pid = status.pid
        if (pid <= 0 || pid == restoredPid) return
        restoredPid = pid
        val sel = savedSel()
        var changed = false
        for (g in sel.keys()) {
            val grp = P[g] ?: continue
            val n = sel.optString(g)
            if (grp.type != "Selector" || n.isEmpty() || n == grp.now || n !in grp.all) continue
            try { Api.selectProxy(g, n); changed = true } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        }
        if (changed) {
            try { applyProxies(Api.proxies(), Api.cached("configs") ?: JSONObject(), Api.cached("providers") ?: JSONObject()) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            if (running) loadExit()
        }
    }

    fun pickNode(g: String, n: String) {
        val grp = P[g] ?: return
        if (n == grp.now || pendingNode.isNotEmpty()) return
        if (grp.type != "Selector") { say("${grp.type} 由内核自动选择，不能手动指定节点"); return }
        val prev = grp.now
        P = P + (g to grp.copy(now = n))
        pendingNode = n
        viewModelScope.launch {
            try {
                Api.selectProxy(g, n)
                saveSel(g, n)
                pendingNode = ""
                // 已有连接还走旧路线：断开经过这个组的连接
                launch {
                    try { Api.connections().conns.filter { g in it.chains }.forEach { c -> try { Api.closeConn(c.id) } catch (_: Exception) { } } } catch (_: Exception) { }
                }
                loadProxies()
                if (running) loadExit()
            } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                pendingNode = ""
                P[g]?.let { P = P + (g to it.copy(now = prev)) }
                say("切换失败：" + err(e))
            }
        }
    }

    fun silentDue(): Boolean = silentMin > 0 && System.currentTimeMillis() - lastTest > silentMin * 60_000L

    /** 测速：每个不同的成员集合一次请求，两路并发 */
    fun testAll(quiet: Boolean) {
        if (testing || groups.isEmpty()) return
        testing = true
        val seen = HashSet<String>()
        val jobs = ArrayDeque<String>()
        groups.forEach { g ->
            val p = P[g] ?: return@forEach
            if (g == "GLOBAL") return@forEach
            val key = (p.testUrl ?: "") + "|" + p.all.sorted().joinToString("\u0001")
            if (seen.add(key)) jobs.add(g)
        }
        viewModelScope.launch {
            var fail = 0; var done = 0
            val lock = Mutex()
            suspend fun worker() {
                while (true) {
                    val g = lock.withLock { jobs.removeFirstOrNull() } ?: return
                    try {
                        val res = Api.groupDelay(g, P[g]?.testUrl)
                        P[g]?.all?.forEach { n ->
                            val p = P[n]
                            if (p != null && (p.isGroup || p.type == "Direct" || p.type.startsWith("Reject"))) return@forEach
                            D[n] = if (res.has(n)) res.optInt(n, 0) else 0
                        }
                    } catch (_: Exception) { lock.withLock { fail++ } }
                    lock.withLock { done++ }
                }
            }
            listOf(launch { worker() }, launch { worker() }).forEach { it.join() }
            testing = false
            lastTest = System.currentTimeMillis()
            Prefs.set("px.lastTest", lastTest.toString())
            val ok = D.values.count { it > 0 }
            if (!quiet) say(if (fail > 0 && fail == done) "测速失败，检查控制器" else "测速完成：$ok 个节点可用")
        }
    }

    // ======================= 连接 =======================

    var conns by mutableStateOf<List<Conn>>(emptyList())
    var connSpeeds by mutableStateOf<Map<String, Double>>(emptyMap())
    var connsPaused by mutableStateOf(false)
    var connsStopped by mutableStateOf(false)
    var connsMsg by mutableStateOf<String?>(null)
    var connsLoaded by mutableStateOf(false)
    private var prevConn: Map<String, Pair<Long, Long>> = emptyMap()
    var connAppsVer by mutableStateOf(0)
    /** 连接的应用名：优先查到的应用名称，其次内核给的进程名 */
    fun appOf(c: Conn): String { connAppsVer; return ConnApps.of(c) ?: c.procText }
    private var connBusy = false

    suspend fun pollConns(force: Boolean = false) {
        if ((connsPaused && !force) || connBusy) return
        connBusy = true
        try {
            val r = Api.connections()
            val now = System.currentTimeMillis()
            val cur = HashMap<String, Pair<Long, Long>>()
            val sp = HashMap<String, Double>()
            r.conns.forEach { c ->
                val p = prevConn[c.id]
                sp[c.id] = if (p != null && now > p.second) maxOf(0.0, (c.download - p.first) / ((now - p.second) / 1000.0)) else 0.0
                cur[c.id] = c.download to now
            }
            prevConn = cur
            connSpeeds = sp
            conns = r.conns
            // 源端口 → uid → 应用名（内核给的进程名在安卓上多是 app_process64）
            val ctx = getApplication<Application>()
            if (withContext(Dispatchers.IO) { try { ConnApps.resolve(ctx, r.conns) } catch (_: Exception) { false } }) connAppsVer++
            connsStopped = false
            connsMsg = null
            connsLoaded = true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val s = try { Root.status() } catch (_: Exception) { null }
            if (s != null && !s.running) { connsStopped = true; conns = emptyList() }
            else connsMsg = "无法读取连接：" + err(e)
            connsLoaded = true
        } finally {
            connBusy = false
        }
    }

    fun closeConn(id: String) = viewModelScope.launch {
        try { Api.closeConn(id); say("已断开"); pollConns(true) } catch (e: Exception) { say("操作失败：" + err(e)) }
    }

    fun closeAllConns() = viewModelScope.launch {
        try { Api.closeAll(); say("已断开全部连接"); pollConns(true) } catch (e: Exception) { say("操作失败：" + err(e)) }
    }

    // ======================= 代理模式（ui.sh） =======================

    var modePage by mutableStateOf(Root.modeCache)
    var modeBusy by mutableStateOf("")
    var modeLoadError by mutableStateOf<String?>(null)
    private val modeLock = Mutex()
    private var modeSeq = 0

    fun loadMode() = viewModelScope.launch {
        try {
            val d = Root.uiMode()
            if (modeBusy.isEmpty() && d != null) modePage = d
            modeLoadError = null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (modePage == null) modeLoadError = "加载失败：" + err(e)
        }
    }

    val modeRunning get() = modePage?.core?.running ?: running

    /** 一次操作：先乐观更新页面，再用一条脚本调用完成；串行执行，快速连点不会乱序 */
    fun modeAct(label: String, optimistic: Map<String, String>, okMsg: () -> String?, call: suspend () -> ModePage?) {
        val my = ++modeSeq
        modePage?.let { m -> modePage = m.copy(settings = m.settings + optimistic) }
        modeBusy = label
        viewModelScope.launch {
            modeLock.withLock {
                try {
                    val d = call()
                    if (my != modeSeq) return@withLock
                    modeBusy = ""
                    if (d != null) modePage = d
                    when {
                        d != null && d.applyError != null -> say(d.applyError!!)
                        d != null && !d.proxyOk -> say("配置不满足该模式要求，详见页面提示")
                        else -> okMsg()?.let { say(it) }
                    }
                    if (d != null) settingsMap = settingsMap + d.settings
                } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                    if (my == modeSeq) modeBusy = ""
                    say("操作失败：" + err(e))
                }
            }
        }
    }

    /** how: "" 仅保存 / "reload" 重新应用规则 / "restart" 重启内核（运行配置变了） */
    fun modeSave(kv: Map<String, String>, how0: String) {
        val r = modeRunning
        val how = if (!r) "" else how0
        modeAct(
            if (how == "restart") "正在重启…" else if (how.isNotEmpty()) "应用中…" else "保存中…",
            kv,
            { if (modeRunning) "已应用" else "已保存，重启后生效" },
        ) { Root.uiSet(kv, how.ifEmpty { null }) }
    }

    fun modeSwitch(v: String) {
        val wasRunning = modeRunning
        val name = MODES[v]?.first ?: v
        modeAct(if (wasRunning) "切换中…" else "保存中…", mapOf("PROXY_MODE" to v), {
            if (modeRunning) "已切换到 $name 模式" else if (wasRunning) "切换后内核未能启动，请查看日志" else "已切换到 $name 模式，重启后生效"
        }) { Root.uiSwitch(v) }
    }

    var selfTest by mutableStateOf<List<SelfTestItem>?>(null)
    var selfTestMsg by mutableStateOf<String?>(null)
    fun runSelfTest() {
        selfTest = null; selfTestMsg = "正在检查…"
        viewModelScope.launch {
            try {
                val l = Root.selfTest()
                selfTest = l
                selfTestMsg = if (l.isEmpty()) "未获得结果" else null
            } catch (e: Exception) { selfTestMsg = "检查失败：" + err(e) }
        }
    }

    var diffText by mutableStateOf<String?>(null)
    fun loadDiff() {
        diffText = "正在生成…"
        viewModelScope.launch {
            diffText = try {
                val lines = Root.overrideDiff().lines().filter { Regex("^[+-]").containsMatchIn(it) && !Regex("^(\\+\\+\\+|---)").containsMatchIn(it) }
                if (lines.isEmpty()) "无需调整，与 config.yaml 一致。" else lines.joinToString("\n")
            } catch (e: Exception) { "读取失败：" + err(e) }
        }
    }

    var apps by mutableStateOf<List<AppPkg>?>(null)
    var appsMsg by mutableStateOf<String?>(null)
    var appsSaving by mutableStateOf(false)
    fun loadApps() {
        apps = null; appsMsg = "正在读取已安装应用…"
        viewModelScope.launch {
            try { apps = Root.appsList(); appsMsg = null } catch (e: Exception) { appsMsg = "读取失败：" + err(e) }
        }
    }

    fun saveApps(sel: List<String>, done: () -> Unit) {
        appsSaving = true
        viewModelScope.launch {
            try {
                Root.appsSave(sel)
                appsSaving = false
                done()
                modePage?.let { modePage = it.copy(appsCount = sel.size) }
                if (modeRunning) modeSave(emptyMap(), "reload") else say("名单已保存（${sel.size} 个应用）")
            } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                appsSaving = false
                say("保存失败：" + err(e))
            }
        }
    }

    // ======================= 智能启停 =======================

    var settingsMap by mutableStateOf<Map<String, String>>(emptyMap())
    var settingsLoaded by mutableStateOf(false)
    var ssids by mutableStateOf<List<String>>(emptyList())
    var smart by mutableStateOf(SmartStatus())
    var smartDetecting by mutableStateOf(false)
    var smartError by mutableStateOf<String?>(null)

    fun loadSmart() = viewModelScope.launch {
        try {
            val (s, l) = kotlinx.coroutines.coroutineScope { async { Root.readSettings() }.let { a -> val b = async { Root.ssidList() }; a.await() to b.await() } }
            settingsMap = s; ssids = l; settingsLoaded = true; smartError = null
            smartDetecting = true
            launch { try { val x = Root.smartStatus(true); if (x.net != null) smart = x } catch (_: Exception) { } }
            try { smart = Root.smartStatus(true, true) } catch (_: Exception) { }
            smartDetecting = false
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (!settingsLoaded) smartError = "加载失败：" + err(e)
        }
    }

    suspend fun setSetting(kv: Map<String, String>): Boolean = try {
        Root.smartSet(kv)
        settingsMap = settingsMap + kv
        modePage?.let { modePage = it.copy(settings = it.settings + kv) }
        true
    } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
        say("设置未保存：" + err(e)); false
    }

    fun setSettingAsync(kv: Map<String, String>, ok: String? = null) = viewModelScope.launch { if (setSetting(kv) && ok != null) say(ok) }

    private fun refreshSmart() = viewModelScope.launch {
        try {
            smart = Root.smartStatus(true, true)
            ssids = Root.ssidList()
        } catch (_: Exception) { }
    }

    fun ssidAdd(v: String) {
        if (v.isEmpty()) { say("请输入 SSID"); return }
        if (v in ssids) { say("名单中已存在该 SSID"); return }
        viewModelScope.launch {
            val r = try { Root.ssidAdd(v) } catch (_: Exception) { null }
            if (r?.optString("status") == "ok") { say("已添加 $v"); refreshSmart() } else say("添加失败")
        }
    }

    fun ssidAddCurrent() {
        if (smart.net != "wifi") { say("当前未连接 Wi-Fi"); return }
        if (smart.ssid != null && smart.ssid in ssids) { say("当前网络已在名单中"); return }
        viewModelScope.launch {
            val r = try { Root.ssidAdd(null) } catch (_: Exception) { null }
            if (r?.optString("status") == "ok") { say("已添加 " + (r.str("added") ?: "当前网络")); refreshSmart() }
            else say(r?.str("message") ?: "无法读取当前 Wi-Fi 名称")
        }
    }

    var removingSsid by mutableStateOf<String?>(null)
    fun ssidRemove(n: String) {
        removingSsid = n
        viewModelScope.launch {
            try { Root.ssidRemove(n); say("已移除 $n"); refreshSmart().join() } catch (_: Exception) { say("移除失败") }
            removingSsid = null
        }
    }

    // ======================= 订阅与设置 =======================

    var providers by mutableStateOf<List<Provider>?>(null)
    var subsMsg by mutableStateOf<String?>(null)
    var subsExit by mutableStateOf<String?>(null)
    var updatingProvider by mutableStateOf<String?>(null)
    /** 订阅名 -> config.yaml 里的链接（用于编辑） */
    var providerUrls by mutableStateOf<Map<String, String>>(emptyMap())

    private fun readProviderUrls(names: List<String>) = viewModelScope.launch {
        try {
            val t = Root.configLoad().first
            providerUrls = names.mapNotNull { n -> providerUrl(t, n)?.let { n to it } }.toMap()
        } catch (_: Exception) { }
    }

    /** 改订阅链接：写回 config.yaml（自动备份）→ 重启内核 → 刷新 */
    fun editProviderUrl(name: String, url: String, done: () -> Unit) {
        updatingProvider = name
        viewModelScope.launch {
            try {
                val (t, md5) = Root.configLoad()
                val nt = replaceProviderUrl(t, name, url)
                if (nt == null) { say("没在配置里找到 $name 的链接"); return@launch }
                val r = Root.configSave(nt, md5)
                if (r.optString("status") != "ok") { say(r.str("message") ?: r.str("error")?.takeLast(200) ?: "保存失败"); return@launch }
                Root.restart()
                say("链接已更新")
                done()
                loadSubs()
            } catch (e: Exception) { say("保存失败：" + err(e)) } finally { updatingProvider = null }
        }
    }

    fun loadSubs() = viewModelScope.launch {
        try {
            val s = Root.status()
            if (!s.running) { subsMsg = "内核未运行"; providers = null; return@launch }
            Api.cached("providers")?.let { if (providers == null) providers = Provider.listFrom(it) }
            val pv = Api.providers()
            val px = try { Api.proxies() } catch (_: Exception) { JSONObject() }
            val p = Px.mapFrom(px)
            val all = p["GLOBAL"]?.all ?: emptyList()
            var cur = all.firstOrNull { p[it]?.type == "Selector" }
            var n = 0
            while (cur != null && p[cur]?.isGroup == true && n++ < 12) cur = p[cur]?.now
            subsExit = cur
            providers = Provider.listFrom(pv)
            subsMsg = null
            readProviderUrls(providers!!.filter { it.vehicleType == "HTTP" }.map { it.name })
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            subsMsg = "无法读取订阅：" + err(e)
        }
    }

    fun updateProvider(name: String, done: () -> Unit) {
        updatingProvider = name
        viewModelScope.launch {
            try { Api.updateProvider(name); say("订阅已更新"); done(); loadSubs(); loadProxies() } catch (e: Exception) { say("更新失败：" + err(e)) }
            updatingProvider = null
        }
    }

    /** 节点订阅测速：逐个节点测，四路并发，结果写进 D（节点页同步显示） */
    var provTesting by mutableStateOf<String?>(null)
    fun testProvider(name: String) {
        if (provTesting != null) return
        val nodes = providers?.firstOrNull { it.name == name }?.proxies?.map { it.name }.orEmpty()
        if (nodes.isEmpty()) return
        provTesting = name
        viewModelScope.launch {
            val q = ArrayDeque(nodes)
            val lock = Mutex()
            suspend fun worker() {
                while (true) {
                    val n = lock.withLock { q.removeFirstOrNull() } ?: return
                    D[n] = try { Api.proxyDelay(n, null) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; 0 }
                }
            }
            (1..4).map { launch { worker() } }.forEach { it.join() }
            provTesting = null
            say("测速完成：${nodes.count { (D[it] ?: 0) > 0 }} / ${nodes.size} 个可用")
        }
    }

    /** 更新全部 http 节点订阅；quiet = 托管配置更新后自动跟着刷新，只在失败时提示 */
    var updatingAll by mutableStateOf(false)
    fun updateAllProviders(quiet: Boolean) {
        if (updatingAll) return
        updatingAll = true
        viewModelScope.launch {
            try {
                val names = try { Provider.listFrom(Api.providers()).filter { it.vehicleType == "HTTP" }.map { it.name } }
                    catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; emptyList() }
                var fail = 0
                for (n in names) {
                    updatingProvider = n
                    try { Api.updateProvider(n) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; fail++ }
                }
                updatingProvider = null
                if (names.isNotEmpty()) { loadSubs(); loadProxies() }
                if (!quiet || fail > 0) say(when {
                    names.isEmpty() -> "没有可更新的节点订阅"
                    fail == 0 -> "已更新 ${names.size} 个节点订阅"
                    else -> "$fail 个节点订阅更新失败"
                })
            } finally { updatingAll = false; updatingProvider = null }
        }
    }

    /** 内核重启后等控制器能响应（最多约 15 秒） */
    private suspend fun waitCore() {
        repeat(15) {
            try { Api.providers(); return } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            delay(1000)
        }
    }

    var importing by mutableStateOf(false)

    /** 设置页「导入订阅配置」：下载 → 校验 → 替换 config.yaml（自动备份） */
    fun importConfig(url: String, done: () -> Unit) {
        importing = true
        viewModelScope.launch {
            try {
                val r = Root.configFetch(url)
                if (r.optString("status") != "ok") { say(r.str("message") ?: "导入失败"); return@launch }
                // config.sh fetch 只下载并校验（run/fetch.yaml），再走 save 才真正替换
                val txt = Root.configLoad(r.optString("path")).first
                val s = Root.configSave(txt, null)
                if (s.optString("status") == "ok") { Prefs.set("import.url", url); say("配置已更新，重启内核后生效"); done() }
                else say(s.str("message") ?: s.str("error")?.takeLast(200) ?: "导入失败")
            } catch (e: Exception) { say("导入失败：" + err(e)) } finally { importing = false }
        }
    }

    fun loadSettingsPage() {
        loadMode()
        loadSubs()
        loadHosted()
    }

    // ---- 订阅管理（sub.sh） ----
    var hostedSubs by mutableStateOf<List<Hosted>?>(null)
    /** 模块里没有新版 sub.sh：需要更新模块并重启 */
    var hostedMissing by mutableStateOf(false)
    /** 进行中的操作："<id>:update" / "<id>:use" / "<id>:save" / "<id>:remove" / "new" */
    var hostedBusy by mutableStateOf<String?>(null)

    fun loadHosted() = viewModelScope.launch {
        try {
            val l = Root.subList()
            hostedMissing = l == null
            if (l != null) hostedSubs = l
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
    }

    /** 跑一条 sub.sh 命令；成功且改了在用配置时刷新状态和节点 */
    private suspend fun subRun(vararg args: String, quiet: Boolean = false): JSONObject {
        val r = Root.subCmd(*args)
        val ok = r.optString("status") == "ok"
        if (!quiet || !ok) say(r.str("message")?.ifBlank { null } ?: if (ok) "完成" else "失败")
        if (ok && (args.first() == "use" || args.first() == "update")) {
            refreshStatus(true); loadSubs()
            // 托管配置只替换 config.yaml 并重启内核，providers/*.yaml 仍是旧缓存：跟着把节点订阅也拉一遍
            viewModelScope.launch { waitCore(); updateAllProviders(true) }
        }
        return r
    }

    private fun subOp(tag: String, block: suspend () -> Unit) {
        if (hostedBusy != null) return
        hostedBusy = tag
        viewModelScope.launch {
            try { block() } catch (e: Exception) { say("失败：" + err(e)) } finally { hostedBusy = null; loadHosted() }
        }
    }

    /** 添加后立即拉取一次 */
    fun addSub(url: String, name: String, hours: Int, done: () -> Unit) = subOp("new") {
        val r = subRun("add", "url=$url", "name=$name", "interval=$hours", quiet = true)
        val id = r.str("id") ?: return@subOp
        done()
        hostedBusy = "$id:update"
        subRun("update", id)
    }

    fun saveSub(id: String, url: String, name: String, hours: Int, urlChanged: Boolean, done: () -> Unit) = subOp("$id:save") {
        if (subRun("set", id, "url=$url", "name=$name", "interval=$hours", quiet = urlChanged).optString("status") != "ok") return@subOp
        done()
        if (urlChanged) { hostedBusy = "$id:update"; subRun("update", id) }
    }

    fun updateSub(id: String) = subOp("$id:update") { subRun("update", id) }
    fun useSub(id: String, done: () -> Unit) = subOp("$id:use") { if (subRun("use", id).optString("status") == "ok") done() }
    fun removeSub(id: String, done: () -> Unit) = subOp("$id:remove") { if (subRun("remove", id).optString("status") == "ok") done() }

    // ======================= 通用设置 =======================

    var updating by mutableStateOf<String?>(null)
    /** 更新 GeoData（内核随模块一起更新，不再单独热更新） */
    fun runUpdate(kind: String) {
        if (updating != null) return
        updating = kind
        viewModelScope.launch {
            try {
                val r = Root.updateGeodata()
                say(if (r?.optString("status") == "ok") "GeoData 已更新" else "GeoData 更新失败：" + (r?.str("message") ?: "请查看日志"))
            } catch (e: Exception) { say("GeoData 更新超时：" + err(e)) }
            updating = null
        }
    }

    // ---- App / 模块内核 在线更新（GitHub Release clarity-b*） ----
    var release by mutableStateOf<Updater.Release?>(null)
    var moduleActive by mutableStateOf<ModuleManager.State?>(null)
    /** "app" / "module" 正在下载安装 */
    var selfUpdating by mutableStateOf<String?>(null)
    var moduleNeedsReboot by mutableStateOf(false)
    private var releaseAt = 0L
    /** 检查状态：null 空闲 / "checking" / "latest" 已是最新 / "fail" 检查失败 */
    var updateCheck by mutableStateOf<String?>(null)

    val appUpdate get() = release?.takeIf { it.apkUrl != null && it.appCode > BuildConfig.VERSION_CODE }
    val moduleUpdate get() = release?.takeIf { r ->
        val m = moduleActive
        r.moduleUrl != null && m != null && r.moduleCode > maxOf(m.activeCode, m.pendingCode)
    }

    fun checkUpdates(force: Boolean = false) = viewModelScope.launch {
        val now = System.currentTimeMillis()
        try { moduleActive = withContext(Dispatchers.IO) { ModuleManager.state() } } catch (_: Exception) { }
        moduleNeedsReboot = moduleActive?.pendingReboot == true
        // 每次进设置都查（30 秒内不重复），点「App 版本」强制查
        if (!force && now - releaseAt < 30_000L && release != null) return@launch
        if (updateCheck == "checking") return@launch
        updateCheck = "checking"
        updateCheck = try {
            release = withContext(Dispatchers.IO) { Updater.latest() }
            releaseAt = now
            if (appUpdate == null) { if (force) say("已是最新版本"); "latest" } else null
        } catch (e: Exception) {
            if (force) say("检查更新失败：" + err(e))
            "fail"
        }
    }

    fun updateApp() {
        val r = appUpdate ?: return
        if (selfUpdating != null) return
        selfUpdating = "app"
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val f = Updater.download(getApplication(), r.apkUrl!!, "clarity-update.apk")
                    Updater.installApk(f).also { f.delete() }
                }
                // 安装成功时进程通常已被系统结束；能走到这里多半是失败
                if (!res.ok) say("App 更新失败：" + (res.err.ifBlank { res.out }).takeLast(200))
            } catch (e: Exception) { say("App 下载失败：" + err(e)) }
            selfUpdating = null
        }
    }

    fun updateModule() {
        val r = moduleUpdate ?: return
        if (selfUpdating != null) return
        selfUpdating = "module"
        viewModelScope.launch {
            try {
                val log = StringBuilder()
                val ok = withContext(Dispatchers.IO) {
                    val f = Updater.download(getApplication(), r.moduleUrl!!, "clarity-module.zip")
                    ModuleManager.install(getApplication(), f) { log.appendLine(it) }.also { f.delete() }
                }
                if (ok) { say("模块内核已更新，重启手机后生效"); moduleNeedsReboot = true }
                else say("模块更新失败：" + log.toString().trim().lines().lastOrNull().orEmpty())
            } catch (e: Exception) { say("模块下载失败：" + err(e)) }
            try { moduleActive = withContext(Dispatchers.IO) { ModuleManager.state() } } catch (_: Exception) { }
            selfUpdating = null
        }
    }

    fun rebootPhone() { viewModelScope.launch(Dispatchers.IO) { ModuleManager.reboot() } }

    fun loadMore() = viewModelScope.launch {
        try { settingsMap = Root.readSettings(); settingsLoaded = true } catch (_: Exception) { }
        refreshStatus()
    }

    // ======================= 日志 =======================

    val logLines = mutableStateListOf<String>()
    private var logOffset = 0L
    var logLevel by mutableStateOf("all")
    private var logBusy = false
    var logLoaded by mutableStateOf(false)

    fun setLevel(l: String) { logLevel = l; logOffset = 0; logLines.clear(); logLoaded = false }

    suspend fun pullLog() {
        if (logBusy) return
        logBusy = true
        val want = logLevel
        try {
            val r = Root.logTail(logOffset, want)
            if (want != logLevel) return
            if (r.offset < logOffset) logLines.clear()
            logOffset = r.offset
            logLines.addAll(r.lines)
            logLoaded = true
            if (logLines.size > 400) { val keep = logLines.takeLast(400); logLines.clear(); logLines.addAll(keep) }
        } catch (_: Exception) {
            logLoaded = true
        } finally { logBusy = false }
    }

    /** 内核日志：直接读控制器 /logs 流，每次收集 2.5 秒，保留最近 400 行 */
    var engineLog by mutableStateOf("")
    private val engineLines = ArrayDeque<String>()
    private var engineBusy = false
    suspend fun loadEngineLog() {
        if (engineBusy) return
        engineBusy = true
        try {
            val l = Api.engineLogs("info", 2500)
            engineLines.addAll(l)
            while (engineLines.size > 400) engineLines.removeFirst()
            engineLog = if (engineLines.isEmpty()) (if (running) "（这段时间内核没有输出日志）" else "内核未运行") else engineLines.joinToString("\n")
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (engineLines.isEmpty()) engineLog = "无法连接控制器：" + err(e)
        } finally { engineBusy = false }
    }

    /** 诊断页文字：连通性自检结果 */
    val diagText: String
        get() {
            val l = selfTest ?: return selfTestMsg ?: ""
            val mark = mapOf("ok" to "✓", "warn" to "!", "fail" to "✗")
            return l.joinToString("\n") { (mark[it.lv] ?: "·") + " " + it.k + (if (it.v.isNotEmpty()) " — " + it.v else "") }
        }

    fun clearLog() = viewModelScope.launch {
        try { Root.logClear(); logLines.clear(); logOffset = 0; say("日志已清空") } catch (e: Exception) { say("清空失败：" + err(e)) }
    }

    fun exportDiag() {
        say("正在生成诊断信息…")
        viewModelScope.launch {
            try {
                val r = Root.diagExport()
                val f = r?.str("file")
                say(if (f != null) "诊断信息已导出至 $f（已隐去密钥与订阅链接）" else "导出失败")
            } catch (_: Exception) { say("导出超时") }
        }
    }

    // ======================= 编辑器 =======================

    var cfgText by mutableStateOf<String?>(null)
    var cfgMd5 by mutableStateOf("")
    var cfgLoadError by mutableStateOf<String?>(null)
    var cfgSaving by mutableStateOf(false)
    var cfgError by mutableStateOf<String?>(null)
    /** 保存并重启后内核没起来：询问是否回滚 */
    var askRollback by mutableStateOf(false)

    fun loadConfig() {
        cfgText = null; cfgLoadError = null; cfgError = null
        viewModelScope.launch {
            try {
                val (t, m) = Root.configLoad()
                cfgText = t; cfgMd5 = m
            } catch (e: Exception) { cfgLoadError = "读取失败：" + err(e) }
        }
    }

    fun saveConfig(content: String, restart: Boolean, onSaved: () -> Unit) {
        if (cfgSaving) return
        cfgSaving = true; cfgError = null
        viewModelScope.launch {
            try {
                val r = Root.configSave(content, cfgMd5)
                when (r.optString("status")) {
                    "ok" -> {
                        try { cfgMd5 = Root.configMd5() } catch (_: Exception) { }
                        onSaved()
                        if (!restart) say("配置已保存并通过校验")
                        else {
                            say("配置已保存，正在重启内核…")
                            cfgSaving = false
                            try {
                                Root.restart()
                                val st = Root.status(true)
                                if (st.running) say("内核已按新配置运行")
                                else { cfgError = "重启后内核未运行：" + st.lastError.ifBlank { "请查看日志" }; askRollback = true }
                            } catch (_: Exception) { cfgError = "重启超时，请查看日志" }
                        }
                    }
                    "invalid" -> cfgError = "配置校验失败：\n" + r.optString("error")
                    "conflict" -> cfgError = "配置文件在编辑期间已被其他程序修改，为避免覆盖未执行保存。请重新打开编辑页。"
                    else -> cfgError = "保存失败：" + (r.str("message") ?: r.str("error") ?: "")
                }
            } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
                cfgError = "保存出错：" + err(e)
            } finally { cfgSaving = false }
        }
    }

    fun rollbackLatest() = viewModelScope.launch {
        val list = try { Root.configBackups() } catch (_: Exception) { emptyList() }
        val b = list.firstOrNull() ?: run { say("没有可用的备份"); return@launch }
        val r = try { Root.configRestore(b.id) } catch (_: Exception) { null }
        if (r?.optString("status") != "ok") { say("回滚失败：" + (r?.str("error") ?: r?.str("message") ?: "")); return@launch }
        loadConfig()
        launch { try { Root.restart() } catch (_: Exception) { } }
        say("已回滚到 ${b.id} 并重新启动")
    }

    var backups by mutableStateOf<List<Backup>?>(null)
    fun loadBackups() { backups = null; viewModelScope.launch { backups = try { Root.configBackups() } catch (_: Exception) { emptyList() } } }

    fun restoreBackup(id: String, done: () -> Unit) = viewModelScope.launch {
        val r = try { Root.configRestore(id) } catch (_: Exception) { null }
        if (r?.optString("status") == "ok") { say("已还原 $id"); done(); loadConfig() }
        else say("还原失败：" + (r?.str("error") ?: r?.str("message") ?: ""))
    }

    companion object {
        val MODES = mapOf(
            "tun" to Pair("TUN", "TUN 网卡 + 策略路由，TCP / UDP 全接管。需 /dev/net/tun。"),
            "tproxy" to Pair("TPROXY", "iptables TPROXY 转发 TCP / UDP。需 xt_TPROXY。"),
            "redirect" to Pair("REDIRECT", "仅转发 TCP，UDP 直连。兼容性最好。"),
            "mixed" to Pair("混合", "TCP 走 REDIRECT，UDP 走 TUN。适合无 TPROXY 的内核。"),
        )
    }
}
