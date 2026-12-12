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

/*
 * Backend（与 Honk Box 的 Backend.kt 同一结构）：
 *  - Root：su（常驻 root shell 池 ShellPool）只做启停、配置 / settings 文件、模块脚本与安装更新；
 *  - Api：直接用 HTTP 访问 concord 内核的 external-controller（Clash REST API）——状态、流量、节点、连接、出站模式、内核日志。
 *  - Prefs：持久化缓存与界面偏好。
 * 所有 I/O 都在 Dispatchers.IO 上，界面线程只读状态。
 */

/** 持久化：上一次的结果（冷启动秒开）和界面偏好 */
object Prefs {
    lateinit var sp: SharedPreferences
        private set
    lateinit var cacheDir: File
        private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.getSharedPreferences("clarity.repo", Context.MODE_PRIVATE)
        cacheDir = ctx.cacheDir
        Root.restore()
    }

    fun get(k: String): String? = sp.getString("p.$k", null)
    fun set(k: String, v: String) = sp.edit().putString("p.$k", v).apply()
}

/** su：模块脚本（与 api.js 调用的脚本相同） */
object Root {
    val MOD = ModuleManager.MOD_DIR
    val SCRIPTS = "$MOD/scripts"
    const val DATA = "/data/adb/Clarity"
    private val prefs get() = Prefs.sp
    private val scope get() = Prefs.scope
    private val cacheDir get() = Prefs.cacheDir

    internal fun restore() {
        try {
            val o = JSONObject(prefs.getString("stale", "{}") ?: "{}")
            o.keys().forEach { k -> stale[k] = o.optString(k) }
        } catch (_: Exception) { }
        statusCache = prefs.getString("status", null)?.let { CoreStatus.from(parseObj(it)) }
        modeCache = prefs.getString("mode", null)?.let { ModePage.from(parseObj(it)) }
    }

    private fun sh(cmd: String) = "sh $cmd"
    fun q(v: String) = RootShell.q(v)

    // 页面读取最多 4 条并发；写操作不排队
    private val readSlots = Semaphore(4)

    private suspend fun raw(cmd: String, timeout: Long): R = withContext(Dispatchers.IO) {
        val r = ShellPool.run(cmd, timeout)
        R(r.code, r.out, r.err)
    }

    data class R(val code: Int, val out: String, val err: String)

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
    internal suspend fun rx(cmd: String, timeout: Long = 20_000): R = readSlots.withPermit { raw(cmd, timeout) }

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

    // ------------------------------------------------------------ logs / diag

    suspend fun logTail(since: Long, level: String): LogChunk {
        // 全部级别：直接用 root 读日志文件末尾（首读最多 48KB），不走 log.sh 整文件解析，避免卡住
        if (level == "all") runCatching {
            val find = "f=; for c in $DATA/run/clarity.log $DATA/logs/clarity.log $DATA/clarity.log; do [ -f \"\$c\" ] && f=\$c && break; done; " +
                "[ -z \"\$f\" ] && f=\$(find $DATA -maxdepth 3 -name clarity.log 2>/dev/null | head -n1); [ -z \"\$f\" ] && exit 3; " +
                "s=\$(stat -c %s \"\$f\"); echo \"\$s\"; "
            val r0 = withContext(Dispatchers.IO) { RootShell.runRaw(find + "if [ $since -le 0 ] || [ $since -gt \$s ]; then tail -c 49152 \"\$f\"; else tail -c +${since + 1} \"\$f\" | head -c 262144; fi", 8_000) }
            if (r0.code == 0) {
                val txt = String(r0.out, Charsets.UTF_8)
                val nl = txt.indexOf('\n')
                val size = txt.substring(0, nl.coerceAtLeast(0)).trim().toLongOrNull()
                if (size != null) {
                    var body = txt.substring(nl + 1)
                    val fresh = since <= 0 || since > size
                    if (fresh && size > 49152) body = body.substringAfter('\n', "")
                    val consumed = if (fresh) size else since + body.toByteArray(Charsets.UTF_8).size
                    val lines = body.split('\n').filter { it.isNotBlank() }
                    return LogChunk(if (fresh) size else consumed.coerceAtMost(size), lines)
                }
            }
        }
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

    // ---- 订阅（sub.sh）：每个订阅是一份完整配置的链接，可存多个，一个在用 ----

    /** null = 模块里还没有新版 sub.sh（需要更新模块并重启） */
    suspend fun subList(): List<Hosted>? =
        parseArr(rx(sh("$SCRIPTS/sub.sh list --json"), 15_000).out.lines().lastOrNull { it.trimStart().startsWith("[") })?.objects()?.map { Hosted.from(it) }

    /** sub.sh add / set / remove / update / use，参数已转义 */
    suspend fun subCmd(vararg args: String): JSONObject = exec(sh("$SCRIPTS/sub.sh " + args.joinToString(" ") { q(it) } + " --json"), 200_000).let { o ->
        parseObj(o.out.lines().lastOrNull { it.trimStart().startsWith("{") })
            ?: JSONObject().put("status", "error").put("message", o.err.ifBlank { o.out }.ifBlank { "无输出" }.takeLast(300))
    }

    suspend fun configBackups(): List<Backup> = parseArr(rx(sh("$SCRIPTS/config.sh backups --json")).out).objects().map {
        Backup(it.optString("id"), it.optLong("size"), it.optString("time"))
    }

    suspend fun configRestore(id: String): JSONObject? = parseObj(exec(sh("$SCRIPTS/config.sh restore ${q(id)} --json"), 120_000).out)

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

    /** 策略组图标：模块下载（curl / busybox wget）后返回 base64 */
    suspend fun iconData(url: String): ByteArray? {
        val o = rx(sh("$SCRIPTS/icon.sh ${q(url)}"), 15_000)
        val b = o.out.replace(Regex("\\s+"), "")
        if (o.code != 0 || b.length < 16) return null
        return try { Base64.decode(b, Base64.DEFAULT) } catch (_: Exception) { null }
    }
}

/** 内核控制器（Clash REST API）：App 直接 HTTP 访问，不经 su */
object Api {
    const val TEST_URL = "https://www.gstatic.com/generate_204"
    private val prefs get() = Prefs.sp
    private val scope get() = Prefs.scope

    // ------------------------------------------------------------ controller (Clash REST API)

    data class Ctl(val raw: String, val secret: String)

    @Volatile private var ctl: Ctl? = null

    private fun normAddr(c: String) = c.replace(Regex("^0\\.0\\.0\\.0"), "127.0.0.1").replace(Regex("^\\[::]"), "127.0.0.1").replace(Regex("^:"), "127.0.0.1:")

    fun resetCtl() { ctl = null }

    /** 控制器地址与 secret：取自 core.sh status（读 config.yaml），记住上次的值，冷启动不等脚本 */
    suspend fun ctlInfo(fresh: Boolean = false): Ctl {
        ctl?.let { if (!fresh) return it }
        if (!fresh) {
            val sv = prefs.getString("ctl", null)?.let { parseObj(it) }
            if (sv != null && sv.optString("raw").isNotEmpty()) {
                val c = Ctl(sv.optString("raw"), sv.optString("secret"))
                ctl = c
                scope.launch { try { ctlInfo(true) } catch (_: Exception) { } }
                return c
            }
        }
        val s = Root.status(fresh)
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

    /** 一次控制器请求（Dispatchers.IO）；相同的 GET 并发时合并成一次 */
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
        val r = try {
            CtlProxy.request(c.raw, method, path, body?.toString(), c.secret, timeoutMs)
        } catch (e: CtlProxy.TransportException) {
            // 地址可能变了（改了配置）：下次重新读
            if (e.message != "请求超时") ctl = null
            throw Exception(e.message ?: "控制器不可达")
        }
        val j = bodyJson(r.body)
        if (!r.ok) throw HttpError(r.code, (j as? JSONObject)?.str("message") ?: "HTTP ${r.code}")
        j
    }

    /** 实时页面的轮询间隔（直连 HTTP，开销很小） */
    fun pollMs(fast: Long) = fast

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

    suspend fun connections(): ConnSnapshot {
        val j = mc("GET", "/connections", null, 4000) as? JSONObject ?: JSONObject()
        return ConnSnapshot(j.optLong("downloadTotal"), j.optLong("uploadTotal"), j.optLong("memory"), j.optJSONArray("connections").objects().map { Conn.from(it) })
    }

    suspend fun closeConn(id: String) = mc("DELETE", "/connections/${enc(id)}")
    suspend fun closeAll() = mc("DELETE", "/connections")
    suspend fun setRunMode(m: String) = mc("PATCH", "/configs", JSONObject().put("mode", m))
    /** 单个节点测速：返回毫秒，超时 / 失败抛异常 */
    suspend fun proxyDelay(name: String, url: String?): Int =
        (mc("GET", "/proxies/${enc(name)}/delay?url=${enc(url ?: TEST_URL)}&timeout=5000", null, 8000) as? JSONObject)?.optInt("delay", 0) ?: 0

    suspend fun updateProvider(name: String) = mc("PUT", "/providers/proxies/${enc(name)}", null, 60_000)

    /** 内存占用（只在直连时读，脚本转发会卡在流上） */
    suspend fun memory(): Long? = withContext(Dispatchers.IO) {
        try {
            val c = ctlInfo()
            CtlProxy.firstMemory(c.raw, c.secret)
        } catch (_: Exception) { null }
    }

    /** 内核版本（GET /version），也用来判断控制器是否可达 */
    suspend fun version(): String? = try {
        (mc("GET", "/version", null, 2500) as? JSONObject)?.str("version")
    } catch (_: Exception) { null }

    /** 内核日志：读 /logs 流 [ms] 毫秒，返回这段时间里的日志行（"[level] payload"） */
    suspend fun engineLogs(level: String = "info", ms: Long = 2500): List<String> = withContext(Dispatchers.IO) {
        val c = ctlInfo()
        CtlProxy.streamLines(c.raw, "/logs?level=$level", c.secret, ms).mapNotNull { ln ->
            val o = try { JSONObject(ln) } catch (_: Exception) { null } ?: return@mapNotNull null
            "[" + o.optString("type").uppercase() + "] " + o.optString("payload")
        }
    }
}

// ---- 解析模块脚本 / 控制器返回的 JSON（与 api.js 的字段一一对应） ----

/** 取输出里第一个 {...} 或 [...]（容忍前后多余文字），等同 api.js parseJSON。 */
fun parseJson(out: String?): Any? {
    if (out.isNullOrBlank()) return null
    val s = out.trim()
    val a = s.indexOfFirst { it == '{' || it == '[' }
    val b = s.indexOfLast { it == '}' || it == ']' }
    if (a < 0 || b < a) return null
    val sub = s.substring(a, b + 1)
    return try {
        if (sub[0] == '{') JSONObject(sub) else JSONArray(sub)
    } catch (_: Exception) { null }
}

fun parseObj(out: String?): JSONObject? = parseJson(out) as? JSONObject
fun parseArr(out: String?): JSONArray? = parseJson(out) as? JSONArray

fun JSONObject.str(k: String): String? = if (has(k) && !isNull(k)) optString(k) else null
fun JSONObject.strMap(): Map<String, String> = buildMap { keys().forEach { k -> put(k, optString(k)) } }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** core.sh status --json */
data class CoreStatus(
    val running: Boolean = false,
    val state: String = "unknown",
    val mode: String = "",
    val uptime: Long = 0,
    val pid: Int = 0,
    val version: String = "",
    val rss: Long = 0,
    val controller: String = "",
    val secret: String = "",
    val lastError: String = "",
    /** true / false / null（尚未校验） */
    val configValid: Boolean? = null,
    /** 本地取到这份状态的时间，用来在两次读取之间本地累加运行时长 */
    val at: Long = System.currentTimeMillis(),
) {
    companion object {
        fun from(o: JSONObject?): CoreStatus {
            if (o == null) return CoreStatus()
            return CoreStatus(
                running = o.optBoolean("running", false),
                state = o.optString("state", "unknown"),
                mode = o.optString("mode", ""),
                uptime = o.optLong("uptime", 0),
                pid = o.optInt("pid", 0),
                version = o.optString("version", ""),
                rss = o.optLong("rss", 0),
                controller = o.optString("controller", ""),
                secret = o.optString("secret", ""),
                lastError = o.optString("last_error", ""),
                configValid = if (o.has("config_valid") && !o.isNull("config_valid")) o.optBoolean("config_valid") else null,
            )
        }
    }
}

/** ui.sh mode：settings + core + proxy + apps_count */
data class ModePage(
    val settings: Map<String, String> = emptyMap(),
    val core: CoreStatus = CoreStatus(),
    val proxy: JSONObject = JSONObject(),
    val appsCount: Int = 0,
    val applyError: String? = null,
) {
    val proxyOk get() = !(proxy.has("ok") && !proxy.optBoolean("ok", true))
    val proxyMessage get() = proxy.str("message")
    val proxyActive get() = proxy.optBoolean("active", false)

    companion object {
        fun from(o: JSONObject?): ModePage? {
            if (o == null || !o.has("settings")) return null
            return ModePage(
                settings = o.optJSONObject("settings")?.strMap() ?: emptyMap(),
                core = CoreStatus.from(o.optJSONObject("core")),
                proxy = o.optJSONObject("proxy") ?: JSONObject(),
                appsCount = o.optInt("apps_count", 0),
                applyError = o.str("apply_error")?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/** 一次延迟记录（delay=0 表示超时） */
data class Delay(val ms: Int, val time: String)

private fun lastOf(hist: JSONArray?): Delay? {
    if (hist == null || hist.length() == 0) return null
    val x = hist.optJSONObject(hist.length() - 1) ?: return null
    return Delay(x.optInt("delay", 0), x.optString("time", ""))
}

/** /proxies 里的一项：节点或策略组 */
data class Px(
    val name: String,
    val type: String,
    val now: String?,
    val all: List<String>,
    val testUrl: String?,
    val hidden: Boolean,
    val icon: String?,
    val history: Delay?,
    val extra: Map<String, Delay?>,
) {
    val isGroup get() = type in GROUP_TYPES

    companion object {
        val GROUP_TYPES = setOf("Selector", "URLTest", "Fallback", "LoadBalance", "Relay")
        fun from(name: String, o: JSONObject): Px {
            val ex = o.optJSONObject("extra")
            val extra = buildMap<String, Delay?> { ex?.keys()?.forEach { u -> put(u, lastOf(ex.optJSONObject(u)?.optJSONArray("history"))) } }
            return Px(
                name = o.optString("name", name).ifEmpty { name },
                type = o.optString("type", ""),
                now = o.str("now")?.takeIf { it.isNotEmpty() },
                all = o.optJSONArray("all").strings(),
                testUrl = o.str("testUrl")?.takeIf { it.isNotEmpty() },
                hidden = o.optBoolean("hidden", false),
                icon = o.str("icon")?.takeIf { it.isNotEmpty() },
                history = lastOf(o.optJSONArray("history")),
                extra = extra,
            )
        }

        fun mapFrom(j: JSONObject?): Map<String, Px> {
            val p = j?.optJSONObject("proxies") ?: return emptyMap()
            val m = LinkedHashMap<String, Px>()
            p.keys().forEach { k -> p.optJSONObject(k)?.let { m[k] = from(k, it) } }
            return m
        }
    }
}

data class SubInfo(val upload: Long, val download: Long, val total: Long, val expire: Long)

/** sub.sh status --json */
data class Hosted(
    val id: String,
    val url: String,
    val name: String,
    /** 小时；0 = 只手动更新 */
    val interval: Int,
    /** 服务器 profile-update-interval 建议的小时数，0 = 没有 */
    val intervalHint: Int,
    val lastOk: Long,
    val lastTry: Long,
    val lastStatus: String,
    val lastMsg: String,
    val upload: Long,
    val download: Long,
    val total: Long,
    val expire: Long,
    /** 正在使用（它的内容就是 config.yaml） */
    val active: Boolean,
) {
    companion object {
        fun from(j: JSONObject) = Hosted(
            id = j.optString("id"),
            url = j.optString("url"), name = j.optString("name"),
            interval = j.optInt("interval", -1), intervalHint = j.optInt("interval_hint", 0),
            lastOk = j.optLong("last_ok"), lastTry = j.optLong("last_try"),
            lastStatus = j.optString("last_status"), lastMsg = j.optString("last_msg"),
            upload = j.optLong("upload"), download = j.optLong("download"), total = j.optLong("total"), expire = j.optLong("expire"),
            active = j.optBoolean("active", false),
        )
    }
}

/** /providers/proxies 里的一项 */
data class Provider(
    val name: String,
    val vehicleType: String,
    val updatedAt: String?,
    val sub: SubInfo?,
    val proxies: List<Px>,
) {
    companion object {
        fun listFrom(j: JSONObject?): List<Provider> {
            val pv = j?.optJSONObject("providers") ?: return emptyList()
            return pv.keys().asSequence().mapNotNull { k ->
                val x = pv.optJSONObject(k) ?: return@mapNotNull null
                val si = x.optJSONObject("subscriptionInfo")
                Provider(
                    name = k,
                    vehicleType = x.optString("vehicleType", ""),
                    updatedAt = x.str("updatedAt"),
                    sub = si?.let { SubInfo(it.optLong("Upload"), it.optLong("Download"), it.optLong("Total"), it.optLong("Expire")) },
                    proxies = x.optJSONArray("proxies").objects().map { Px.from(it.optString("name"), it) },
                )
            }.toList()
        }
    }
}

/** /connections 里的一条连接 */
data class Conn(
    val id: String,
    val upload: Long,
    val download: Long,
    val start: String,
    val chains: List<String>,
    val rule: String,
    val rulePayload: String,
    val host: String,
    val sniffHost: String,
    val dstIp: String,
    val dstPort: String,
    val srcIp: String,
    val srcPort: String,
    val type: String,
    val network: String,
    val process: String,
    val processPath: String,
    val uid: String,
) {
    /** proxy / direct / reject（按链路第一个出口） */
    val kind: String
        get() {
            val out = chains.firstOrNull() ?: ""
            return when {
                out.startsWith("REJECT") -> "reject"
                out == "DIRECT" -> "direct"
                else -> "proxy"
            }
        }
    val hostText get() = host.ifEmpty { sniffHost }.ifEmpty { dstIp.ifEmpty { "?" } + if (dstPort.isNotEmpty()) ":$dstPort" else "" }
    val procText
        get() = when {
            process.isNotEmpty() -> process
            processPath.isNotEmpty() -> processPath.substringAfterLast('/')
            uid.isNotEmpty() -> "uid $uid"
            else -> ""
        }
    val ruleText get() = if (rule.isEmpty()) "" else rule + if (rulePayload.isNotEmpty()) ",$rulePayload" else ""

    companion object {
        fun from(o: JSONObject): Conn {
            val m = o.optJSONObject("metadata") ?: JSONObject()
            fun ms(k: String) = if (m.has(k) && !m.isNull(k)) m.optString(k) else ""
            return Conn(
                id = o.optString("id"),
                upload = o.optLong("upload"),
                download = o.optLong("download"),
                start = o.optString("start", ""),
                chains = o.optJSONArray("chains").strings(),
                rule = o.optString("rule", ""),
                rulePayload = o.optString("rulePayload", ""),
                host = ms("host"),
                sniffHost = ms("sniffHost"),
                dstIp = ms("destinationIP"),
                dstPort = ms("destinationPort"),
                srcIp = ms("sourceIP"),
                srcPort = ms("sourcePort"),
                type = ms("type"),
                network = ms("network"),
                process = ms("process"),
                processPath = ms("processPath"),
                uid = ms("uid"),
            )
        }
    }
}

data class ConnSnapshot(val downTotal: Long, val upTotal: Long, val memory: Long, val conns: List<Conn>)

/** smart.sh status --json */
data class SmartStatus(
    val net: String? = null,
    val ssid: String? = null,
    val inList: Boolean = false,
    val would: String? = null,
    val reason: String? = null,
    val daemon: Boolean? = null,
) {
    companion object {
        fun from(o: JSONObject?): SmartStatus = if (o == null) SmartStatus() else SmartStatus(
            net = o.str("net")?.takeIf { it.isNotEmpty() },
            ssid = o.str("ssid")?.takeIf { it.isNotEmpty() },
            inList = o.optBoolean("in_list", false),
            would = o.str("would"),
            reason = o.str("reason")?.takeIf { it.isNotEmpty() },
            daemon = if (o.has("daemon") && !o.isNull("daemon")) o.optBoolean("daemon") else null,
        )
    }
}

data class Backup(val id: String, val size: Long, val time: String)
data class SelfTestItem(val k: String, val v: String, val lv: String)
data class AppPkg(val pkg: String, var sel: Boolean)
data class LogChunk(val offset: Long, val lines: List<String>)
