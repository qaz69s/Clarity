package com.clarity.app

import org.json.JSONArray
import org.json.JSONObject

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
