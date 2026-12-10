package com.clarity.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * api.js 的 Kotlin 版：调用同样的模块脚本（经常驻 root shell 池 ShellPool），
 * 控制器请求直接走 HTTP（CtlProxy），失败时退回 ctl.sh。
 * 缓存语义与 api.js 一致：
 *  - 只读调用：并发相同命令合并、短 TTL 内存缓存；
 *  - "stale"：每条命令上一次的结果持久化（SharedPreferences），冷启动先用它秒开页面，后台再刷新；
 *  - 写操作：清空 TTL 缓存并使进行中的读作废（gen++），stale 保留。
 */
object Repo {
    val MOD = ModuleManager.MOD_DIR
    val SCRIPTS = "$MOD/scripts"
    const val DATA = "/data/adb/mihomo-tun"
    const val TEST_URL = "https://www.gstatic.com/generate_204"

    private lateinit var prefs: SharedPreferences
    private lateinit var cacheDir: File
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(ctx: Context) {
        if (::prefs.isInitialized) return
        prefs = ctx.getSharedPreferences("clarity.repo", Context.MODE_PRIVATE)
        cacheDir = ctx.cacheDir
        try {
            val o = JSONObject(prefs.getString("stale", "{}") ?: "{}")
            o.keys().forEach { k -> stale[k] = o.optString(k) }
        } catch (_: Exception) { }
        ctlMode = prefs.getString("ctlMode", null)
        statusCache = prefs.getString("status", null)?.let { CoreStatus.from(parseObj(it)) }
        modeCache = prefs.getString("mode", null)?.let { ModePage.from(parseObj(it)) }
    }

    /** 小型持久化键值（主题、节点页排序等界面偏好） */
    fun pref(k: String): String? = prefs.getString("p.$k", null)
    fun pref(k: String, v: String) = prefs.edit().putString("p.$k", v).apply()

    // ------------------------------------------------------------ exec

    data class R(val code: Int, val out: String, val err: String)

    private fun sh(cmd: String) = "sh $cmd"
    fun q(v: String) = RootShell.q(v)

    // 页面读取最多 4 条并发（与 api.js 一致）；写操作不排队
    private val readSlots = Semaphore(4)

    private suspend fun raw(cmd: String, timeout: Long): R = withContext(Dispatchers.IO) {
        val r = ShellPool.run(cmd, timeout)
        R(r.code, r.out, r.err)
    }

    private val cache = ConcurrentHashMap<String, Pair<Long, R>>()
    private val inflight = ConcurrentHashMap<String, Deferred<R>>()
    private val stale = ConcurrentHashMap<String, String>()
    @Volatile private var gen = 0

    private var staleJob: Job? = null
    private fun persistStale() {
        if (staleJob?.isActive == true) return
        staleJob = scope.launch {
            delay(800)
            val o = JSONObject()
            var n = 0
            for ((k, v) in stale) {
                if (v.length < 120_000 && n + v.length < 600_000 && !Regex("\\btail\\b|logcat|\\.log\\b").containsMatchIn(k)) {
                    o.put(k, v); n += v.length
                }
            }
            prefs.edit().putString("stale", o.toString()).apply()
        }
    }

    private suspend fun fetchRead(cmd: String, timeout: Long): R {
        inflight[cmd]?.let { return it.await() }
        val d = CompletableDeferred<R>()
        val prev = inflight.putIfAbsent(cmd, d)
        if (prev != null) return prev.await()
        val g = gen
        try {
            val r = readSlots.withPermit { raw(cmd, timeout) }
            if (g == gen) {
                stale[cmd] = r.out
                cache[cmd] = System.currentTimeMillis() to r
                persistStale()
            }
            d.complete(r)
            return r
        } catch (e: Throwable) {
            d.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(cmd, d)
        }
    }

    /** 带缓存的只读调用；fresh=true 跳过缓存和 stale（启动/停止后读状态用） */
    private suspend fun rexec(cmd: String, ttl: Long, timeout: Long = 20_000, fresh: Boolean = false): R {
        if (!fresh) {
            cache[cmd]?.let { (at, r) -> if (System.currentTimeMillis() - at < ttl) return r }
            stale[cmd]?.let { s ->
                scope.launch { try { fetchRead(cmd, timeout) } catch (_: Exception) { } }
                return R(0, s, "")
            }
        }
        return fetchRead(cmd, timeout)
    }

    /** 写：清缓存、作废进行中的读，不排队 */
    private suspend fun exec(cmd: String, timeout: Long = 20_000): R {
        cache.clear(); gen++
        return raw(cmd, timeout)
    }

    /** 不缓存的读（日志、编辑器），不清状态缓存 */
    private suspend fun rx(cmd: String, timeout: Long = 20_000): R = readSlots.withPermit { raw(cmd, timeout) }

    // ------------------------------------------------------------ core / status

    @Volatile var statusCache: CoreStatus? = null
        private set

    suspend fun status(fresh: Boolean = false): CoreStatus {
        val o = rexec(sh("$SCRIPTS/core.sh status --json"), 1500, 20_000, fresh)
        val j = parseObj(o.out)
        val s = CoreStatus.from(j)
        statusCache = s
        if (j != null) prefs.edit().putString("status", j.toString()).apply()
        return s
    }

    suspend fun start() = exec(sh("$SCRIPTS/core.sh start --manual"), 90_000)
    suspend fun stop() = exec(sh("$SCRIPTS/core.sh stop"), 30_000)
    suspend fun restart() = exec(sh("$SCRIPTS/core.sh restart"), 90_000)

    suspend fun coreInstalled(): Boolean = parseObj(rexec(sh("$SCRIPTS/update.sh info --json"), 5000).out)?.optBoolean("installed", false) ?: false
    suspend fun updateCore(): JSONObject? = parseObj(exec(sh("$SCRIPTS/update.sh core --json"), 180_000).out)
    suspend fun updateGeodata(): JSONObject? = parseObj(exec(sh("$SCRIPTS/update.sh geodata --json"), 180_000).out)

    /** 打开 App 时顺带把智能启停守护拉起来（未启用时脚本什么都不做） */
    fun warmup() {
        scope.launch {
            try { rx(sh("$SCRIPTS/smart.sh ensure"), 15_000) } catch (_: Exception) { }
        }
        scope.launch { try { status() } catch (_: Exception) { } }
        scope.launch { try { readSettings() } catch (_: Exception) { } }
        scope.launch { try { coreInstalled() } catch (_: Exception) { } }
    }

    // ------------------------------------------------------------ smart

    suspend fun smartStatus(live: Boolean, fresh: Boolean = false): SmartStatus =
        SmartStatus.from(parseObj(rexec(sh("$SCRIPTS/smart.sh status --json" + if (live) " --live" else ""), 4000, 20_000, fresh).out))

    suspend fun smartSet(kv: Map<String, String>) {
        val parts = kv.entries.joinToString(" ") { q("${it.key}=${it.value}") }
        val o = exec(sh("$SCRIPTS/smart.sh set $parts"), 60_000)
        if (o.code != 0) throw Exception(o.err.ifBlank { "errno ${o.code}" })
    }

    suspend fun ssidList(): List<String> = parseArr(rx(sh("$SCRIPTS/smart.sh ssid list --json")).out).strings()
    suspend fun ssidAdd(name: String?): JSONObject? =
        parseObj(exec(sh("$SCRIPTS/smart.sh ssid add " + (if (!name.isNullOrEmpty()) q(name) + " " else "") + "--json")).out)
    suspend fun ssidRemove(name: String): JSONObject? = parseObj(exec(sh("$SCRIPTS/smart.sh ssid remove ${q(name)} --json")).out)

    suspend fun readSettings(): Map<String, String> {
        val o = rexec("cat $DATA/settings.ini", 3000)
        val m = LinkedHashMap<String, String>()
        o.out.lines().forEach { ln ->
            Regex("^\\s*([A-Z_]+)=([^#]*)").find(ln)?.let { m[it.groupValues[1]] = it.groupValues[2].trim() }
        }
        return m
    }

    suspend fun writeSetting(k: String, v: String) = smartSet(mapOf(k to v))

    // ------------------------------------------------------------ logs / diag

    suspend fun logTail(since: Long, level: String): LogChunk {
        val o = parseObj(rx(sh("$SCRIPTS/log.sh tail --since $since --level $level --json")).out)
            ?: return LogChunk(since, emptyList())
        return LogChunk(o.optLong("offset", since), o.optJSONArray("lines").strings())
    }

    suspend fun logClear() = exec(sh("$SCRIPTS/log.sh clear --json"))
    suspend fun diagExport(): JSONObject? = parseObj(exec(sh("$SCRIPTS/diag.sh --export")).out)

    // ------------------------------------------------------------ config editor

    /** 读配置：path 为空读 config.yaml（并返回 md5 用于冲突检测）。原生读字节，不再经 webroot 中转。 */
    suspend fun configLoad(path: String? = null): Pair<String, String> = withContext(Dispatchers.IO) {
        val md5 = if (path == null) configMd5() else ""
        val cmd = if (path != null) "cat ${q(path)}" else sh("$SCRIPTS/config.sh read")
        val r = RootShell.runRaw(cmd, 60_000)
        if (r.code != 0) throw Exception(String(r.out, Charsets.UTF_8).takeLast(200).ifBlank { "读取失败（${r.code}）" })
        String(r.out, Charsets.UTF_8) to md5
    }

    suspend fun configMd5(): String = rx(sh("$SCRIPTS/config.sh md5")).out.trim()

    /**
     * 保存：内容先写到 App 缓存目录，root cp 到 run/edit.yaml，再 config.sh save --file（校验 + 备份 + 原子替换）。
     * cp 不成功时退回 api.js 的 base64 分块写法。
     */
    suspend fun configSave(content: String, expectMd5: String?): JSONObject = withContext(Dispatchers.IO) {
        val dir = "$DATA/run"
        val out = "$dir/edit.yaml"
        val local = File(cacheDir, "edit.yaml")
        local.writeText(content, Charsets.UTF_8)
        var ok = exec("mkdir -p $dir && cp -f ${q(local.absolutePath)} $out && [ -s $out ] && echo COPY_OK || echo COPY_FAIL", 30_000).out.contains("COPY_OK")
        local.delete()
        if (!ok && content.isNotEmpty()) {
            val b64 = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val tmp = "$dir/edit.b64"
            exec("mkdir -p $dir && : > $tmp")
            var i = 0
            while (i < b64.length) {
                val c = b64.substring(i, minOf(b64.length, i + 98_000))
                val r = exec("echo '$c' >> $tmp")
                if (r.code != 0) return@withContext JSONObject().put("status", "error").put("message", "写入临时文件失败: " + r.err.ifBlank { "${r.code}" })
                i += 98_000
            }
            val dec = "(base64 -d $tmp || toybox base64 -d $tmp || busybox base64 -d $tmp || /data/adb/ksu/bin/busybox base64 -d $tmp || /data/adb/magisk/busybox base64 -d $tmp) > $out 2>/dev/null"
            ok = exec("$dec; rm -f $tmp; [ -s $out ] && echo DECODED_OK || echo DECODE_FAIL", 30_000).out.contains("DECODED_OK")
            if (!ok) return@withContext JSONObject().put("status", "error").put("message", "手机上没有可用的 base64 解码命令，无法传输配置内容")
        }
        val r = exec(sh("$SCRIPTS/config.sh save --file $out" + if (!expectMd5.isNullOrEmpty()) " --expect-md5 $expectMd5" else ""), 120_000)
        parseObj(r.out) ?: JSONObject().put("status", "error").put("error", (r.err.ifBlank { r.out }.ifBlank { "无输出" }).takeLast(800))
    }

    suspend fun configFetch(url: String): JSONObject =
        exec(sh("$SCRIPTS/config.sh fetch ${q(url)}"), 100_000).let { o ->
            parseObj(o.out) ?: JSONObject().put("status", "error").put("message", o.err.ifBlank { "无输出" }.takeLast(300))
        }

    suspend fun configBackups(): List<Backup> = parseArr(rx(sh("$SCRIPTS/config.sh backups --json")).out).objects().map {
        Backup(it.optString("id"), it.optLong("size"), it.optString("time"))
    }

    suspend fun configRestore(id: String): JSONObject? = parseObj(exec(sh("$SCRIPTS/config.sh restore ${q(id)} --json"), 120_000).out)

    suspend fun panelOpen(): JSONObject? = parseObj(rx(sh("$SCRIPTS/panel.sh open --json")).out)

    // ------------------------------------------------------------ mode page (ui.sh)

    @Volatile var modeCache: ModePage? = null
        private set

    private fun keepMode(o: R): ModePage? {
        val j = parseObj(o.out)
        val d = ModePage.from(j)
        if (d != null) {
            modeCache = d
            prefs.edit().putString("mode", j.toString()).apply()
        }
        return d
    }

    suspend fun uiMode(): ModePage? = keepMode(rx(sh("$SCRIPTS/ui.sh mode"), 20_000)) ?: modeCache

    suspend fun uiSet(kv: Map<String, String>, apply: String?): ModePage? {
        val parts = kv.entries.joinToString(" ") { q("${it.key}=${it.value}") }
        return keepMode(exec(sh("$SCRIPTS/ui.sh set $parts" + if (!apply.isNullOrEmpty()) " --apply $apply" else ""), 90_000))
    }

    suspend fun uiSwitch(mode: String): ModePage? = keepMode(exec(sh("$SCRIPTS/ui.sh switch ${q(mode)}"), 90_000))

    suspend fun selfTest(): List<SelfTestItem> = parseArr(rx(sh("$SCRIPTS/selftest.sh"), 20_000).out).objects().map {
        SelfTestItem(it.optString("k"), it.optString("v"), it.optString("lv"))
    }

    suspend fun overrideDiff(): String = rx(sh("$SCRIPTS/override.sh diff"), 15_000).out

    suspend fun appsList(): List<AppPkg> = parseArr(rx(sh("$SCRIPTS/proxy.sh apps list --json"), 30_000).out).objects().map {
        AppPkg(it.optString("pkg"), it.optBoolean("sel", false))
    }

    suspend fun appsSave(pkgs: List<String>): JSONObject? =
        parseObj(exec(sh("$SCRIPTS/proxy.sh apps save " + pkgs.joinToString(" ") { q(it) } + " --json"), 30_000).out)

    // ------------------------------------------------------------ controller (Clash REST API)

    data class Ctl(val raw: String, val secret: String)

    @Volatile private var ctl: Ctl? = null
    /** "direct"（App 直连控制器）或 "shell"（ctl.sh 转发）；null = 尚未检测 */
    @Volatile var ctlMode: String? = null
        private set
    @Volatile private var shellSince = 0L

    private fun normAddr(c: String) = c.replace(Regex("^0\\.0\\.0\\.0"), "127.0.0.1").replace(Regex("^\\[::]"), "127.0.0.1").replace(Regex("^:"), "127.0.0.1:")

    fun resetCtl() { ctl = null }

    suspend fun ctlInfo(fresh: Boolean = false): Ctl {
        ctl?.let { if (!fresh) return it }
        if (!fresh) {
            // 冷启动：先用上次保存的控制器地址，不等状态脚本
            val sv = prefs.getString("ctl", null)?.let { parseObj(it) }
            if (sv != null && sv.optString("raw").isNotEmpty()) {
                val c = Ctl(sv.optString("raw"), sv.optString("secret"))
                ctl = c
                scope.launch { try { ctlInfo(true) } catch (_: Exception) { } }
                return c
            }
        }
        val s = status(fresh)
        if (s.controller.isEmpty()) throw Exception("未配置 external-controller")
        val c = Ctl(normAddr(s.controller), s.secret)
        ctl = c
        prefs.edit().putString("ctl", JSONObject().put("raw", c.raw).put("secret", c.secret).toString()).apply()
        return c
    }

    class HttpError(val http: Int, msg: String) : Exception(msg)

    private fun bodyJson(txt: String): Any = try {
        if (txt.isBlank()) JSONObject() else if (txt.trim().startsWith("[")) JSONArray(txt) else JSONObject(txt)
    } catch (_: Exception) { JSONObject().put("message", txt) }

    private val mcInflight = ConcurrentHashMap<String, Deferred<Any>>()

    /** 控制器请求：先直连，传输失败就退回 ctl.sh；shell 模式下每 60 秒再试一次直连 */
    suspend fun mc(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 8000): Any {
        val key = if (method == "GET") path else null
        if (key != null) mcInflight[key]?.let { return it.await() }
        val d = CompletableDeferred<Any>()
        if (key != null) {
            val prev = mcInflight.putIfAbsent(key, d)
            if (prev != null) return prev.await()
        }
        try {
            val r = mcDo(method, path, body, timeoutMs)
            d.complete(r)
            return r
        } catch (e: Throwable) {
            d.completeExceptionally(e)
            throw e
        } finally {
            if (key != null) mcInflight.remove(key, d)
        }
    }

    private suspend fun mcDo(method: String, path: String, body: JSONObject?, timeoutMs: Int): Any = withContext(Dispatchers.IO) {
        val c = ctlInfo()
        val tryDirect = ctlMode != "shell" || System.currentTimeMillis() - shellSince > 60_000
        if (tryDirect) {
            try {
                val r = CtlProxy.request(c.raw, method, path, body?.toString(), c.secret, timeoutMs)
                setMode("direct")
                val j = bodyJson(r.body)
                if (!r.ok) throw HttpError(r.code, (j as? JSONObject)?.str("message") ?: "HTTP ${r.code}")
                return@withContext j
            } catch (e: CtlProxy.TransportException) {
                if (e.message == "请求超时" && ctlMode == "direct") throw Exception("请求超时")
                setMode("shell")
            }
        }
        viaShell(c, method, path, body, timeoutMs)
    }

    private fun setMode(m: String) {
        if (m == "shell" && ctlMode != "shell") shellSince = System.currentTimeMillis()
        if (m == "shell" && ctlMode == "shell") shellSince = System.currentTimeMillis()
        if (ctlMode != m) { ctlMode = m; prefs.edit().putString("ctlMode", m).apply() }
    }

    private suspend fun viaShell(c: Ctl, method: String, path: String, body: JSONObject?, timeoutMs: Int): Any {
        val cmd = "CTL_ADDR=${q(c.raw)} CTL_SECRET=${q(c.secret)} " + sh("$SCRIPTS/ctl.sh $method ${q(path)}" + if (body != null) " " + q(body.toString()) else "")
        val o = if (method == "GET") rx(cmd, maxOf(15_000L, timeoutMs.toLong())) else exec(cmd, maxOf(30_000L, timeoutMs.toLong()))
        val out = o.out.trim()
        val j: Any? = if (out.isEmpty()) JSONObject() else parseJson(out)
        if (o.code != 0) throw Exception((j as? JSONObject)?.str("message") ?: out.take(120).ifEmpty { "控制器请求失败（${o.code}）" })
        return j ?: throw Exception(out.take(120))
    }

    /** 实时页面的轮询间隔：脚本转发时每次都是一条 su 命令，放慢一些 */
    fun pollMs(fast: Long) = if (ctlMode == "shell") maxOf(fast * 2, 3000) else fast

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    // ---- v2.1 缓存：节点 / 配置 / 订阅上一次的结果（内存 + 持久化），界面先画缓存再刷新 ----

    private val objCache = ConcurrentHashMap<String, JSONObject>()
    fun cached(k: String): JSONObject? {
        objCache[k]?.let { return it }
        val v = prefs.getString("c.$k", null)?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: return null
        objCache[k] = v
        return v
    }

    private val keepJobs = ConcurrentHashMap<String, Job>()
    private fun keep(k: String, j: JSONObject, slim: ((JSONObject) -> JSONObject)? = null): JSONObject {
        objCache[k] = j
        keepJobs[k]?.cancel()
        keepJobs[k] = scope.launch {
            delay(400)
            try { prefs.edit().putString("c.$k", (slim?.invoke(j) ?: j).toString()).apply() } catch (_: Exception) { }
        }
        return j
    }

    private fun lastHist(a: JSONArray?): JSONArray = JSONArray().apply { if (a != null && a.length() > 0) put(a.get(a.length() - 1)) }

    suspend fun proxies(): JSONObject {
        val j = mc("GET", "/proxies") as? JSONObject ?: JSONObject()
        // 存盘只留每个节点最后一条测速记录，体积小、解析快
        return keep("proxies", j) { src ->
            val o = JSONObject()
            val p = src.optJSONObject("proxies") ?: JSONObject()
            p.keys().forEach { n ->
                val x = p.optJSONObject(n) ?: return@forEach
                val c = JSONObject()
                x.keys().forEach { k -> if (k != "history" && k != "extra") c.put(k, x.get(k)) }
                x.optJSONArray("history")?.let { if (it.length() > 0) c.put("history", lastHist(it)) }
                x.optJSONObject("extra")?.let { ex ->
                    val ce = JSONObject()
                    ex.keys().forEach { u -> ce.put(u, JSONObject().put("history", lastHist(ex.optJSONObject(u)?.optJSONArray("history")))) }
                    c.put("extra", ce)
                }
                o.put(n, c)
            }
            JSONObject().put("proxies", o)
        }
    }

    suspend fun configs(): JSONObject = keep("configs", mc("GET", "/configs") as? JSONObject ?: JSONObject())

    suspend fun providers(): JSONObject {
        val j = mc("GET", "/providers/proxies") as? JSONObject ?: JSONObject()
        return keep("providers", j) { src ->
            val o = JSONObject()
            val pv = src.optJSONObject("providers") ?: JSONObject()
            pv.keys().forEach { k ->
                val x = pv.optJSONObject(k) ?: return@forEach
                val c = JSONObject()
                x.keys().forEach { f -> if (f != "proxies") c.put(f, x.get(f)) }
                val arr = JSONArray()
                x.optJSONArray("proxies").objects().forEach { n ->
                    val m = JSONObject(); n.keys().forEach { f -> if (f != "history" && f != "extra") m.put(f, n.get(f)) }; arr.put(m)
                }
                c.put("proxies", arr)
                o.put(k, c)
            }
            JSONObject().put("providers", o)
        }
    }

    suspend fun selectProxy(group: String, name: String) = mc("PUT", "/proxies/${enc(group)}", JSONObject().put("name", name))

    suspend fun groupDelay(group: String, url: String?): JSONObject =
        mc("GET", "/group/${enc(group)}/delay?url=${enc(url ?: TEST_URL)}&timeout=5000", null, 30_000) as? JSONObject ?: JSONObject()

    suspend fun proxyDelay(name: String, url: String?): JSONObject =
        mc("GET", "/proxies/${enc(name)}/delay?url=${enc(url ?: TEST_URL)}&timeout=5000", null, 12_000) as? JSONObject ?: JSONObject()

    suspend fun connections(): ConnSnapshot {
        val j = mc("GET", "/connections", null, 4000) as? JSONObject ?: JSONObject()
        return ConnSnapshot(j.optLong("downloadTotal"), j.optLong("uploadTotal"), j.optLong("memory"), j.optJSONArray("connections").objects().map { Conn.from(it) })
    }

    suspend fun closeConn(id: String) = mc("DELETE", "/connections/${enc(id)}")
    suspend fun closeAll() = mc("DELETE", "/connections")
    suspend fun setRunMode(m: String) = mc("PATCH", "/configs", JSONObject().put("mode", m))
    suspend fun updateProvider(name: String) = mc("PUT", "/providers/proxies/${enc(name)}", null, 60_000)

    /** 内存占用（只在直连时读，脚本转发会卡在流上） */
    suspend fun memory(): Long? = withContext(Dispatchers.IO) {
        try {
            val c = ctlInfo()
            if (ctlMode == "shell") null else CtlProxy.firstMemory(c.raw, c.secret)
        } catch (_: Exception) { null }
    }

    /** 策略组图标：模块下载（curl / busybox wget）后返回 base64 */
    suspend fun iconData(url: String): ByteArray? {
        val o = rx(sh("$SCRIPTS/icon.sh ${q(url)}"), 15_000)
        val b = o.out.replace(Regex("\\s+"), "")
        if (o.code != 0 || b.length < 16) return null
        return try { Base64.decode(b, Base64.DEFAULT) } catch (_: Exception) { null }
    }
}
