package com.clarity.app

import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * MITM 页（HTTPS 解密，由 concord 内核完成）：
 *  - 证书：App 内生成 ECDSA P-256 根证书（手机上没有 openssl），放到 <core_home>/mitm/ca.crt + ca.key，内核启动时读取；
 *    「系统信任」由 mitm.sh 把系统证书目录 + 这张证书 bind mount 到 conscrypt APEX / system 证书目录，开机后自动重做。
 *  - 主机名、排除、模块、自定义规则 → App 生成 `mitm:` 段（mitm/section.yaml），override.sh 合并进运行配置，不改 config.yaml。
 *  - 模块：App 下载模块和它引用的远程脚本；模块里的 [Script] 内核不执行，所以拆出来改写成 mitm.script 内联脚本（本地路径）。
 */

data class MitmModule(
    val id: String,
    val name: String,
    val url: String,
    val desc: String,
    val format: String,
    val ext: String,
    val enabled: Boolean,
    val rewrites: Int,
    val scripts: List<String>,   // 已改成本地路径的内联脚本行
    val updated: Long,           // epoch 秒
    val error: String = "",
) {
    fun json(): JSONObject = JSONObject().put("id", id).put("name", name).put("url", url).put("desc", desc).put("format", format)
        .put("ext", ext).put("enabled", enabled).put("rewrites", rewrites).put("scripts", JSONArray(scripts)).put("updated", updated).put("error", error)

    companion object {
        fun from(o: JSONObject) = MitmModule(
            o.optString("id"), o.optString("name"), o.optString("url"), o.optString("desc"), o.optString("format"),
            o.optString("ext", "sgmodule"), o.optBoolean("enabled", true), o.optInt("rewrites"),
            o.optJSONArray("scripts").strings(), o.optLong("updated"), o.optString("error"),
        )
    }
}

data class MitmState(
    val enabled: Boolean = false,
    val quic: Boolean = true,
    val hosts: List<String> = emptyList(),
    val excludes: List<String> = emptyList(),
    val modules: List<MitmModule> = emptyList(),
    val custom: String = "",
    val customRewrites: Int = 0,
    val customScripts: List<String> = emptyList(),
) {
    fun json(): String = JSONObject().put("enabled", enabled).put("quic", quic)
        .put("hosts", JSONArray(hosts)).put("excludes", JSONArray(excludes))
        .put("modules", JSONArray().apply { modules.forEach { put(it.json()) } })
        .put("custom", custom).put("customRewrites", customRewrites).put("customScripts", JSONArray(customScripts))
        .toString(1)

    /** 生成运行配置里的 `mitm:` 段 */
    fun section(): String {
        fun q(s: String) = "'" + s.replace("'", "''") + "'"
        val b = StringBuilder("mitm:\n")
        b.append("  enable: ").append(enabled).append('\n')
        b.append("  auto-quic-block: ").append(quic).append('\n')
        // 与 FlClash 一致：HTTP/2、跳过上游证书验证、本机未信任时也解密
        b.append("  h2: true\n  skip-server-cert-verify: true\n  decrypt-untrusted: true\n")
        fun list(key: String, v: List<String>) {
            if (v.isEmpty()) return
            b.append("  ").append(key).append(":\n")
            v.forEach { b.append("    - ").append(q(it)).append('\n') }
        }
        list("hostname", hosts)
        list("hostname-disabled", excludes)
        val on = modules.filter { it.enabled && it.updated > 0 }
        list("script", on.flatMap { it.scripts } + customScripts)
        val mods = on.map { "resources/m/${it.id}.${it.ext}" to it.name } +
            if (custom.isNotBlank()) listOf("resources/m/custom.sgmodule" to "自定义规则") else emptyList()
        if (mods.isNotEmpty()) {
            b.append("  modules:\n")
            mods.forEach { (p, n) -> b.append("    - name: ").append(q(n)).append('\n').append("      path: ").append(q(p)).append('\n').append("      enabled: true\n") }
        }
        return b.toString()
    }

    companion object {
        fun parse(txt: String?): MitmState {
            val o = parseObj(txt) ?: return MitmState()
            return MitmState(
                o.optBoolean("enabled", false), o.optBoolean("quic", true),
                o.optJSONArray("hosts").strings(), o.optJSONArray("excludes").strings(),
                o.optJSONArray("modules").objects().map { MitmModule.from(it) },
                o.optString("custom"), o.optInt("customRewrites"), o.optJSONArray("customScripts").strings(),
            )
        }
    }
}

/** 证书现状：exists=证书文件在；trusted=本 App 进程里系统证书目录已经有它（=其他 App 也认） */
data class MitmCaInfo(
    val exists: Boolean,
    val cn: String = "",
    val notAfter: Long = 0,
    val hash: String = "",
    val boot: Boolean = false,
    val trusted: Boolean = false,
)

/** 命中记录里的一行（来自内核日志的 [MITM] 行） */
data class MitmHit(val kind: String, val cat: Int, val text: String, val host: String? = null, val n: Int = 1)

// ======================= 根证书 =======================

object MitmCa {
    class Ca(val certPem: String, val keyPem: String)

    private fun cat(parts: Array<out ByteArray>): ByteArray = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }
    private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
        val b = cat(parts)
        return byteArrayOf(tag.toByte()) + len(b.size) + b
    }
    private fun seq(vararg p: ByteArray) = tlv(0x30, *p)
    private fun set(vararg p: ByteArray) = tlv(0x31, *p)
    private fun oid(s: String): ByteArray {
        val a = s.split('.').map { it.toLong() }
        val o = ByteArrayOutputStream()
        o.write((a[0] * 40 + a[1]).toInt())
        for (v0 in a.drop(2)) {
            var v = v0
            val st = ArrayList<Int>()
            st.add((v and 0x7f).toInt()); v = v shr 7
            while (v > 0) { st.add(((v and 0x7f) or 0x80).toInt()); v = v shr 7 }
            st.asReversed().forEach { o.write(it) }
        }
        return tlv(0x06, o.toByteArray())
    }
    private fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
    private fun utf8(s: String) = tlv(0x0c, s.toByteArray(Charsets.UTF_8))
    private fun octet(b: ByteArray) = tlv(0x04, b)
    private fun bits(b: ByteArray, unused: Int = 0) = tlv(0x03, byteArrayOf(unused.toByte()), b)
    private val TRUE get() = tlv(0x01, byteArrayOf(0xff.toByte()))
    private fun time(ms: Long): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val y = Calendar.getInstance(utc).apply { timeInMillis = ms }.get(Calendar.YEAR)
        val short = y < 2050
        val f = SimpleDateFormat(if (short) "yyMMddHHmmss'Z'" else "yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
        return tlv(if (short) 0x17 else 0x18, f.format(Date(ms)).toByteArray(Charsets.US_ASCII))
    }
    private fun fixed(v: BigInteger, n: Int = 32): ByteArray {
        val r = v.toByteArray()
        return when {
            r.size == n -> r
            r.size > n -> r.copyOfRange(r.size - n, r.size)
            else -> ByteArray(n - r.size) + r
        }
    }
    private fun pem(t: String, der: ByteArray) =
        "-----BEGIN $t-----\n" + Base64.encodeToString(der, Base64.NO_WRAP).chunked(64).joinToString("\n") + "\n-----END $t-----\n"

    private const val EC_PUB = "1.2.840.10045.2.1"
    private const val P256 = "1.2.840.10045.3.1.7"
    private const val ECDSA_SHA256 = "1.2.840.10045.4.3.2"

    /** ECDSA P-256 自签根证书（CA:TRUE、keyCertSign）+ PKCS#8 私钥（带公钥，内核要求） */
    fun generate(cn: String = "Clarity MITM CA", years: Int = 10): Ca {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val pub = kp.public as ECPublicKey
        val priv = kp.private as ECPrivateKey
        val point = byteArrayOf(4) + fixed(pub.w.affineX) + fixed(pub.w.affineY)
        val alg = seq(oid(EC_PUB), oid(P256))
        val spki = seq(alg, bits(point))
        val name = seq(set(seq(oid("2.5.4.10"), utf8("Clarity"))), set(seq(oid("2.5.4.3"), utf8(cn))))
        val now = System.currentTimeMillis()
        val serialBytes = ByteArray(16).also { SecureRandom().nextBytes(it); it[0] = (it[0].toInt() and 0x7f).toByte() }
        val serial = BigInteger(1, serialBytes).let { if (it.signum() == 0) BigInteger.ONE else it }
        val ski = MessageDigest.getInstance("SHA-1").digest(point)
        val ext = tlv(0xa3, seq(
            seq(oid("2.5.29.19"), TRUE, octet(seq(TRUE))),                               // basicConstraints: CA
            seq(oid("2.5.29.15"), TRUE, octet(bits(byteArrayOf(0x86.toByte()), 1))),    // keyUsage: digitalSignature, keyCertSign, cRLSign
            seq(oid("2.5.29.14"), octet(octet(ski))),                                    // subjectKeyIdentifier
        ))
        val sigAlg = seq(oid(ECDSA_SHA256))
        val tbs = seq(
            tlv(0xa0, int(BigInteger.valueOf(2))), int(serial), sigAlg, name,
            seq(time(now - 86_400_000L), time(now + years * 365L * 86_400_000L)), name, spki, ext,
        )
        val sig = Signature.getInstance("SHA256withECDSA").run { initSign(priv); update(tbs); sign() }
        val cert = seq(tbs, sigAlg, bits(sig))
        val ecKey = seq(int(BigInteger.ONE), octet(fixed(priv.s)), tlv(0xa0, oid(P256)), tlv(0xa1, bits(point)))
        val pkcs8 = seq(int(BigInteger.ZERO), alg, octet(ecKey))
        return Ca(pem("CERTIFICATE", cert), pem("PRIVATE KEY", pkcs8))
    }

    /** 读 PEM：CN、到期时间、Android 证书目录用的文件名哈希（openssl subject_hash_old） */
    fun inspect(pem: String): MitmCaInfo? = try {
        val c = CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate
        val md5 = MessageDigest.getInstance("MD5").digest(c.subjectX500Principal.encoded)
        val h = (md5[0].toLong() and 0xff) or ((md5[1].toLong() and 0xff) shl 8) or ((md5[2].toLong() and 0xff) shl 16) or ((md5[3].toLong() and 0xff) shl 24)
        val cn = Regex("CN=([^,]+)").find(c.subjectX500Principal.name)?.groupValues?.get(1) ?: c.subjectX500Principal.name
        MitmCaInfo(true, cn, c.notAfter.time / 1000, String.format(Locale.US, "%08x", h))
    } catch (_: Exception) { null }
}

// ======================= 模块解析 =======================

object MitmParser {
    const val JS = "{{{CLARITY_JS}}}"

    class Script(val url: String, val line: String)
    class Parsed(val name: String, val desc: String, val format: String, val ext: String, val text: String, val rewrites: Int, val scripts: List<Script>, val local: List<String>)

    private val REWRITE_SECTIONS = setOf("url rewrite", "rewrite", "header rewrite", "body rewrite", "map local", "rewrite_local", "url_rewrite")
    private val PATH_RE = Regex("""script-path\s*=\s*"?([^,"\s]+)"?""")
    private val QX_RE = Regex("""^(\S+)\s+url\s+script-(request|response)-(body|header)\s+(\S+)""")

    private fun extOf(url: String): String? = Regex("""\.(sgmodule|plugin|lpx|conf|snippet|stoverride|yaml|yml)(?:$|[?#])""", RegexOption.IGNORE_CASE)
        .find(url.substringBefore('?').substringBefore('#'))?.groupValues?.get(1)?.lowercase()

    /** Surge 的 #!arguments=k:v,k2:"v 2" 默认值，替换 {{{k}}} */
    private fun applyArgs(text: String): String {
        val line = text.lineSequence().firstOrNull { it.trimStart().startsWith("#!arguments=") } ?: return text
        var out = text
        line.substringAfter("=").split(',').forEach { kv ->
            val i = kv.indexOf(':')
            if (i > 0) {
                val k = kv.substring(0, i).trim()
                val v = kv.substring(i + 1).trim().removeSurrounding("\"")
                if (k.isNotEmpty()) out = out.replace("{{{$k}}}", v)
            }
        }
        return out
    }

    fun parse(raw: String, url: String?): Parsed {
        val text = applyArgs(raw.replace("\r\n", "\n").removePrefix("\uFEFF"))
        val lines = text.split('\n')
        fun meta(k: String) = lines.firstOrNull { it.trimStart().startsWith("#!$k=") }?.substringAfter("=")?.trim().orEmpty()
        val urlExt = url?.let { extOf(it) }
        val stash = urlExt == "stoverride" || urlExt == "yaml" || urlExt == "yml" ||
            (lines.none { it.trim().startsWith("[") } && lines.any { Regex("^(http|script|rules?|name):").containsMatchIn(it) })
        val sections = lines.mapNotNull { Regex("""^\s*\[([^\]]+)]\s*$""").find(it)?.groupValues?.get(1)?.trim()?.lowercase() }.toSet()
        val format = when {
            stash -> "Stash"
            "rewrite_local" in sections || "mitm" in sections && "rewrite_local" in sections || urlExt == "conf" || urlExt == "snippet" -> "QX"
            urlExt == "plugin" || urlExt == "lpx" || "rewrite" in sections && "url rewrite" !in sections -> "Loon"
            else -> "Surge"
        }
        val ext = urlExt ?: when (format) { "Loon" -> "plugin"; "QX" -> "snippet"; "Stash" -> "stoverride"; else -> "sgmodule" }
        val fallbackName = url?.substringBefore('?')?.substringAfterLast('/')?.substringBeforeLast('.')?.let { java.net.URLDecoder.decode(it, "UTF-8") }.orEmpty()
        val name = meta("name").ifBlank { fallbackName.ifBlank { "模块" } }
        val desc = meta("desc")
        if (format == "Stash") return Parsed(name, desc, format, ext, text, 0, emptyList(), emptyList())

        val out = StringBuilder()
        val scripts = ArrayList<Script>()
        val local = ArrayList<String>()   // script-path 不是链接（自定义规则里可以写 js/xx.js）
        var rewrites = 0
        var sec = ""
        var n = 0
        fun take(line: String, path: String) {
            if (path.startsWith("http://", true) || path.startsWith("https://", true)) scripts += Script(path, line.replace(PATH_RE, "script-path=$JS"))
            else local += line
        }
        for (l in lines) {
            val t = l.trim()
            val head = Regex("""^\[([^\]]+)]$""").find(t)
            if (head != null) {
                sec = head.groupValues[1].trim().lowercase()
                if (sec != "script") out.append(l).append('\n')
                continue
            }
            val comment = t.isEmpty() || t.startsWith("#") || t.startsWith(";") || t.startsWith("//")
            when {
                sec == "script" -> {
                    if (comment) continue
                    val path = PATH_RE.find(t)?.groupValues?.get(1) ?: continue
                    val surge = Regex("""^[^=\s][^=]*?=\s*.*\btype\s*=""").containsMatchIn(t)
                    when {
                        surge && Regex("""\btype\s*=\s*http-(request|response)\b""").containsMatchIn(t) -> take(t, path)
                        !surge && Regex("""^http-(request|response)\s""").containsMatchIn(t) -> take(t, path)
                    }   // cron / generic / dns / event 之类的脚本跳过
                }
                sec == "rewrite_local" && !comment && QX_RE.containsMatchIn(t) -> {
                    val m = QX_RE.find(t)!!
                    val (pat, dir, part, path) = m.destructured
                    n++
                    val line = "http-$dir $pat script-path=$path" + (if (part == "body") ", requires-body=true" else "") + ", tag=${name.take(20)}-$n"
                    take(line, path)
                }
                else -> {
                    if (!comment && sec in REWRITE_SECTIONS) rewrites++
                    out.append(l).append('\n')
                }
            }
        }
        return Parsed(name, desc, format, ext, out.toString(), rewrites, scripts, local)
    }
}

// ======================= 页面状态 + root 操作 =======================

class MitmModel(
    private val scope: CoroutineScope,
    private val say: (String) -> Unit,
    private val afterApply: suspend () -> Unit,
) {
    var missing by mutableStateOf(false)
    var st by mutableStateOf<MitmState?>(null)
    var ca by mutableStateOf<MitmCaInfo?>(null)
    var busy by mutableStateOf<String?>(null)
    var hits by mutableStateOf<List<MitmHit>?>(null)

    private val sh get() = "sh ${Root.SCRIPTS}/mitm.sh"
    private var home = "${Root.DATA}/core/mitm"

    private fun op(tag: String, block: suspend () -> Unit) {
        if (busy != null) return
        busy = tag
        scope.launch {
            try { block() } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                say("失败：" + (e.message ?: e.toString()))
            } finally { busy = null }
        }
    }

    private suspend fun shRun(cmd: String, timeout: Long = 30_000): Root.R = Root.rx(cmd, timeout)

    private suspend fun runOk(cmd: String, timeout: Long = 30_000): JSONObject {
        val r = shRun(cmd, timeout)
        val o = parseObj(r.out.lines().lastOrNull { it.trimStart().startsWith("{") })
        if (o == null || o.optString("status") != "ok") throw Exception(o?.optString("message")?.ifBlank { null } ?: r.err.ifBlank { r.out }.ifBlank { "errno ${r.code}" }.takeLast(200))
        return o
    }

    /** App 文件 → <core_home>/mitm/<rel>（经缓存目录 + root cp） */
    private suspend fun put(bytes: ByteArray, rel: String) {
        val f = withContext(Dispatchers.IO) { File.createTempFile("mitm", ".tmp", Prefs.cacheDir).apply { writeBytes(bytes) } }
        try { runOk("$sh put ${Root.q(f.absolutePath)} ${Root.q(rel)} --json") } finally { withContext(Dispatchers.IO) { f.delete() } }
    }

    private suspend fun putTo(cmd: String, text: String) {
        val f = withContext(Dispatchers.IO) { File.createTempFile("mitm", ".tmp", Prefs.cacheDir).apply { writeText(text, Charsets.UTF_8) } }
        try { runOk("$sh $cmd ${Root.q(f.absolutePath)} --json") } finally { withContext(Dispatchers.IO) { f.delete() } }
    }

    fun load() = scope.launch {
        try {
            val has = shRun("[ -f ${Root.SCRIPTS}/mitm.sh ] && echo Y || echo N").out.trim() == "Y"
            missing = !has
            if (!has) return@launch
            st = MitmState.parse(shRun("cat ${Root.DATA}/mitm/state.json 2>/dev/null").out)
            if (st?.enabled == true) MitmLive.ensure()
            refreshCa()
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
    }

    private suspend fun refreshCa() {
        val s = parseObj(shRun("$sh status --json").out) ?: return
        home = s.optString("home").ifBlank { home }
        if (!s.optBoolean("ca")) { ca = MitmCaInfo(false, boot = s.optBoolean("boot")); return }
        val pem = shRun("cat ${Root.q("$home/ca.crt")}").out
        val info = MitmCa.inspect(pem) ?: MitmCaInfo(true, "证书无法读取")
        val name = s.optString("name")
        val trusted = name.isNotEmpty() && withContext(Dispatchers.IO) {
            File("/apex/com.android.conscrypt/cacerts/$name").exists() || File("/system/etc/security/cacerts/$name").exists()
        }
        ca = info.copy(boot = s.optBoolean("boot"), trusted = trusted)
    }

    /** 存状态 + 生成 mitm: 段；apply=true 时重建运行配置并重启内核（内核在跑时） */
    private suspend fun commit(n: MitmState, apply: Boolean) {
        putTo("state", n.json())
        putTo("section", n.section())
        st = n
        if (apply) {
            val o = runOk("$sh apply --json", 120_000)
            say(o.optString("message").ifBlank { "已应用" })
            afterApply()
        }
    }

    private fun applyNeeded(old: MitmState, n: MitmState) = old.enabled || n.enabled

    private fun edit(tag: String, f: (MitmState) -> MitmState) = op(tag) {
        val old = st ?: return@op
        val n = f(old)
        if (n == old) return@op
        commit(n, applyNeeded(old, n))
    }

    fun setEnabled(on: Boolean) {
        if (on && ca?.exists != true) { say("请先生成证书"); return }
        if (on) MitmLive.ensure()
        edit("enable") { it.copy(enabled = on) }
    }
    fun setQuic(on: Boolean) = edit("quic") { it.copy(quic = on) }

    fun addHost(h: String, exclude: Boolean) {
        val v = h.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (v.isEmpty()) return
        edit("host") { s -> if (exclude) s.copy(excludes = (s.excludes + v).distinct(), hosts = s.hosts - v) else s.copy(hosts = (s.hosts + v).distinct(), excludes = s.excludes - v) }
    }
    fun removeHost(h: String, exclude: Boolean) = edit("host") { s -> if (exclude) s.copy(excludes = s.excludes - h) else s.copy(hosts = s.hosts - h) }

    // ---- 证书 ----

    fun generateCa() = op("ca") {
        val c = withContext(Dispatchers.Default) { MitmCa.generate() }
        put(c.keyPem.toByteArray(), "ca.key")
        put(c.certPem.toByteArray(), "ca.crt")
        val wasTrusted = ca?.boot == true
        refreshCa()
        if (wasTrusted) trustNow(c.certPem)
        val s = st
        if (s != null && s.enabled) commit(s, true) else say("证书已生成")
    }

    private suspend fun trustNow(pem: String) {
        val info = MitmCa.inspect(pem) ?: throw Exception("证书无法读取")
        val f = withContext(Dispatchers.IO) { File.createTempFile("mitm", ".pem", Prefs.cacheDir).apply { writeText(pem) } }
        try { runOk("$sh trust ${Root.q(f.absolutePath)} ${info.hash} --json", 120_000) } finally { withContext(Dispatchers.IO) { f.delete() } }
        refreshCa()
    }

    fun trust() = op("trust") {
        val pem = shRun("cat ${Root.q("$home/ca.crt")}").out
        trustNow(pem)
        say(if (ca?.trusted == true) "已加入系统证书，新打开的 App 生效" else "已设为信任，重启手机后生效")
    }

    fun untrust() = op("trust") {
        runOk("$sh untrust --json", 60_000)
        refreshCa()
        say("已取消信任")
    }

    fun exportCa() = op("export") {
        val o = runOk("$sh export --json")
        say("已导出到 " + o.optString("message").replace("/sdcard/", ""))
    }

    // ---- 模块 ----

    private suspend fun fetch(url: String): ByteArray = withContext(Dispatchers.IO) { fetchBlocking(url) }

    private fun fetchBlocking(url: String): ByteArray {
        var u = URL(url)
        var hops = 0
        while (true) {
            val c = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Surge iOS/2920 Clarity")
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = c.responseCode
                if (code in 300..399 && hops < 5) {
                    val loc = c.getHeaderField("Location") ?: throw Exception("HTTP $code")
                    u = URL(u, loc); hops++
                    continue
                }
                if (code !in 200..299) throw Exception("HTTP $code")
                val o = ByteArrayOutputStream()
                c.inputStream.use { i ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val k = i.read(buf)
                        if (k < 0) break
                        o.write(buf, 0, k)
                        if (o.size() > 4 * 1024 * 1024) throw Exception("文件太大")
                    }
                }
                return o.toByteArray()
            } finally { c.disconnect() }
        }
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)

    /** 下载远程脚本，返回改成本地路径的脚本行 */
    private suspend fun installScripts(p: MitmParser.Parsed): List<String> {
        val done = HashMap<String, String>()
        val out = ArrayList<String>()
        for (s in p.scripts) {
            var rel = done[s.url]
            if (rel == null) {
                rel = "js/${sha(s.url)}.js"
                val body = try { fetch(s.url) } catch (e: Exception) { throw Exception("脚本下载失败（${e.message}）：" + s.url.substringAfterLast('/').take(40)) }
                put(body, "resources/$rel")
                done[s.url] = rel
            }
            out += s.line.replace(MitmParser.JS, rel)
        }
        return out + p.local
    }

    private suspend fun install(id: String, url: String, enabled: Boolean): MitmModule {
        val raw = try { String(fetch(url), Charsets.UTF_8) } catch (e: Exception) { throw Exception("模块下载失败：${e.message}") }
        if (raw.trimStart().startsWith("<")) throw Exception("链接返回的是网页，不是模块")
        val p = MitmParser.parse(raw, url)
        val scripts = installScripts(p)
        put(p.text.toByteArray(), "resources/m/$id.${p.ext}")
        return MitmModule(id, p.name, url, p.desc, p.format, p.ext, enabled, p.rewrites, scripts, System.currentTimeMillis() / 1000)
    }

    fun addModule(url: String, done: () -> Unit) = op("add") {
        val s = st ?: return@op
        if (s.modules.any { it.url == url }) { say("这个模块已经添加过了"); return@op }
        val id = java.lang.Long.toString(System.currentTimeMillis(), 36)
        val m = install(id, url, true)
        done()
        commit(s.copy(modules = s.modules + m), s.enabled)
        if (!s.enabled) say("已添加 ${m.name}" + if (ca?.exists == true) "，打开 HTTPS 解密后生效" else "")
    }

    fun updateModule(id: String) = op("mod:$id") {
        val s = st ?: return@op
        val old = s.modules.firstOrNull { it.id == id } ?: return@op
        val m = try { install(id, old.url, old.enabled) } catch (e: Exception) {
            commit(s.copy(modules = s.modules.map { if (it.id == id) it.copy(error = e.message ?: "更新失败") else it }), false)
            throw e
        }
        commit(s.copy(modules = s.modules.map { if (it.id == id) m else it }), s.enabled && old.enabled)
        if (!s.enabled || !old.enabled) say("已更新")
    }

    fun updateAll() = op("all") {
        var s = st ?: return@op
        var fail = 0
        for (old in s.modules) {
            s = try { s.copy(modules = s.modules.map { if (it.id == old.id) install(old.id, old.url, old.enabled) else it }) }
            catch (e: Exception) { fail++; s.copy(modules = s.modules.map { if (it.id == old.id) it.copy(error = e.message ?: "更新失败") else it }) }
        }
        commit(s, s.enabled)
        if (fail > 0) say("$fail 个模块更新失败") else if (!s.enabled) say("已全部更新")
    }

    fun toggleModule(id: String, on: Boolean) = edit("mod:$id") { s -> s.copy(modules = s.modules.map { if (it.id == id) it.copy(enabled = on) else it }) }

    fun removeModule(id: String, done: () -> Unit) = op("mod:$id") {
        val s = st ?: return@op
        val m = s.modules.firstOrNull { it.id == id } ?: return@op
        done()
        commit(s.copy(modules = s.modules - m), s.enabled && m.enabled)
        try { shRun("$sh rm ${Root.q("resources/m/${m.id}.${m.ext}")}") } catch (_: Exception) { }
    }

    fun saveCustom(text: String, done: () -> Unit) = op("custom") {
        val s = st ?: return@op
        val t = text.trim()
        val n = if (t.isEmpty()) {
            try { shRun("$sh rm resources/m/custom.sgmodule") } catch (_: Exception) { }
            s.copy(custom = "", customRewrites = 0, customScripts = emptyList())
        } else {
            val p = MitmParser.parse(t, null)
            val scripts = installScripts(p)
            put(p.text.toByteArray(), "resources/m/custom.sgmodule")
            s.copy(custom = t, customRewrites = p.rewrites, customScripts = scripts)
        }
        done()
        commit(n, s.enabled)
        if (!s.enabled) say("已保存")
    }

    // ---- 命中记录 ----

    /** 记录来自实时日志（内核日志级别高于 info 时，日志文件里没有命中行） */
    var hitsLive by mutableStateOf(false)

    suspend fun loadHits() {
        MitmLive.ensure()
        try {
            val log = "${Root.DATA}/logs/module.log"
            val mark = MitmLive.fileMark
            // 日志超过 2 MB 时裁到最后 1 MB（原地截断，内核以追加方式写入不受影响），清除标记随之平移
            val cmd = "f=$log; m=$mark; s=\$(stat -c %s \$f 2>/dev/null || echo 0); " +
                "if [ \"\$s\" -gt $LOG_CAP ]; then tail -c $LOG_KEEP \$f > \$f.trim && cat \$f.trim > \$f; rm -f \$f.trim; n=\$(stat -c %s \$f 2>/dev/null || echo 0); m=\$((m - s + n)); s=\$n; fi; " +
                "[ \"\$s\" -lt \"\$m\" ] && m=0; [ \"\$m\" -lt 0 ] && m=0; echo \"#MARK \$m\"; " +
                "[ -f \$f ] && tail -c +\$((m + 1)) \$f | grep -a '\\[MITM\\]' | tail -n 300"
            val out = shRun(cmd, 15_000).out.lines()
            out.firstOrNull { it.startsWith("#MARK ") }?.removePrefix("#MARK ")?.trim()?.toLongOrNull()?.let { if (MitmLive.fileMark == mark) MitmLive.fileMark = it }
            val file = out.filter { it.contains("[MITM]") }
            val fileInfo = file.any { it.contains("[INFO]") }
            val lines = if (fileInfo) file else file + MitmLive.lines()
            hitsLive = !fileInfo
            hits = MitmHits.merge(lines.mapNotNull { MitmHits.parse(it) }.asReversed())
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
    }

    private val LOG_CAP = 2L * 1024 * 1024
    private val LOG_KEEP = 1024L * 1024

    /** 清除：只记下此刻日志文件的大小，之后只看新增的行；不动日志本身 */
    fun clearHits() {
        hits = emptyList()
        MitmLive.clear()
        scope.launch {
            try {
                val s = shRun("stat -c %s ${Root.DATA}/logs/module.log 2>/dev/null || echo 0").out.trim().lines().lastOrNull()?.trim()?.toLongOrNull() ?: 0L
                MitmLive.fileMark = s
                hits = emptyList()
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
        }
    }

}

/** 内核日志 [MITM] 行 → 命中记录 */
object MitmHits {
    /** 相邻的同类同内容记录合并成一条，n 为次数 */
    fun merge(list: List<MitmHit>): List<MitmHit> {
        val out = ArrayList<MitmHit>()
        for (h in list) {
            val last = out.lastOrNull()
            if (last != null && last.kind == h.kind && last.text == h.text) out[out.size - 1] = last.copy(n = last.n + 1)
            else out += h
        }
        return out
    }

    private fun bare(u: String) = u.removePrefix("https://").removePrefix("http://")

    fun parse(line: String): MitmHit? {
        val i = line.indexOf("[MITM] ")
        if (i < 0) return null
        val l = line.substring(i + 7).trim()
        Regex("""^reject[\w-]* (\S+)""").find(l)?.let { return MitmHit("拦截", 0, bare(it.groupValues[1])) }
        Regex("""^rewrite (request|response) (headers|body) of (\S+)""").find(l)?.let {
            return MitmHit(if (it.groupValues[2] == "headers") "改头" else "改写", 0, bare(it.groupValues[3]))
        }
        Regex("""^map local (\S+)""").find(l)?.let { return MitmHit("本地", 0, bare(it.groupValues[1])) }
        Regex("""^script (.+?) (rewrote|aborted|answered|gave)\b.*?(https?://\S+)""").find(l)?.let {
            return MitmHit("脚本", 1, bare(it.groupValues[3]).trimEnd(':') + " · " + it.groupValues[1])
        }
        Regex("""^(?:rewrite )?(?:\S+ )?(https?://\S+) --> (\S+)""").find(l)?.let { return MitmHit("重定向", 0, bare(it.groupValues[1]) + " → " + bare(it.groupValues[2])) }
        Regex("""refused the certificate for ([^\s:]+)""").find(l)?.let { return MitmHit("失败", 2, it.groupValues[1] + " 拒绝了证书", it.groupValues[1]) }
        Regex("""handshake with (\S+) for (\S+) (failed|timed out)""").find(l)?.let {
            val host = listOf(it.groupValues[2], it.groupValues[1]).map { h -> h.substringBeforeLast(':') }.firstOrNull { h -> h.any { c -> c.isLetter() } }
            return MitmHit("失败", 2, (host ?: it.groupValues[2]) + " 握手失败", host)
        }
        if (line.contains("[WARNING]") || line.contains("[ERROR]")) return MitmHit("警告", 2, l.take(600))
        return null
    }
}

/**
 * 实时命中：内核日志级别常是 warning，[MITM] 的 INFO 行不进日志文件，
 * 但控制器 /logs?level=info 照样推送。App 活着时在后台一直收，最多留 300 行。
 */
object MitmLive {
    private val buf = ArrayDeque<String>()
    @Volatile private var started = false

    fun ensure() {
        if (started) return
        started = true
        Prefs.scope.launch {
            while (true) {
                try {
                    val l = Api.engineLogs("info", 15_000)
                    val m = l.filter { it.contains("[MITM]") }
                    if (m.isNotEmpty()) synchronized(buf) {
                        buf.addAll(m)
                        while (buf.size > 300) buf.removeFirst()
                    }
                    if (l.isEmpty()) kotlinx.coroutines.delay(3000)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    kotlinx.coroutines.delay(5000)
                }
            }
        }
    }

    fun lines(): List<String> = synchronized(buf) { buf.toList() }

    fun clear() = synchronized(buf) { buf.clear() }

    /** 清除时日志文件的字节数，只读这之后的命中行 */
    @Volatile var fileMark = 0L
}
