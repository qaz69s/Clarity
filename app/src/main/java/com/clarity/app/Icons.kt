package com.clarity.app

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 策略组图标（proxy-groups[].icon）：内存 + 磁盘缓存，一个 URL 只取一次。
 * 先由 App 直接下载；失败时交给模块 icon.sh（curl / busybox wget）；都失败则 24 小时内不再尝试，显示首字。
 * 不支持 SVG（BitmapFactory 解不了）→ 显示首字。
 */
object GroupIcons {
    private val mem = ConcurrentHashMap<String, ImageBitmap>()
    private val failed = ConcurrentHashMap<String, Long>()
    private val slots = Semaphore(3)

    fun peek(url: String): ImageBitmap? = mem[url]

    private fun key(url: String) = MessageDigest.getInstance("MD5").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun decode(b: ByteArray?): ImageBitmap? = try {
        b?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    } catch (_: Exception) { null }

    suspend fun load(ctx: Context, url: String): ImageBitmap? {
        mem[url]?.let { return it }
        val dir = File(ctx.cacheDir, "icons").apply { mkdirs() }
        val f = File(dir, key(url))
        val failF = File(dir, key(url) + ".fail")
        failed[url]?.let { if (System.currentTimeMillis() - it < 86_400_000L) return null }
        return withContext(Dispatchers.IO) {
            slots.withPermit {
                mem[url]?.let { return@withPermit it }
                if (failF.exists() && System.currentTimeMillis() - failF.lastModified() < 86_400_000L) { failed[url] = failF.lastModified(); return@withPermit null }
                var bmp: ImageBitmap? = if (f.exists()) decode(f.readBytes()) else null
                if (bmp == null) {
                    var bytes: ByteArray? = null
                    if (url.startsWith("data:image/")) {
                        bytes = try { Base64.decode(url.substringAfter(","), Base64.DEFAULT) } catch (_: Exception) { null }
                    } else if (url.startsWith("http://") || url.startsWith("https://")) {
                        bytes = try { download(url) } catch (_: Exception) { null }
                        if (decode(bytes) == null) bytes = try { Repo.iconData(url) } catch (_: Exception) { null }
                    }
                    bmp = decode(bytes)
                    if (bmp != null && bytes != null && !url.startsWith("data:")) try { f.writeBytes(bytes) } catch (_: Exception) { }
                }
                if (bmp != null) mem[url] = bmp
                else { failed[url] = System.currentTimeMillis(); try { failF.writeText("") } catch (_: Exception) { } }
                bmp
            }
        }
    }

    private fun download(url: String): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 5000
            c.readTimeout = 8000
            c.instanceFollowRedirects = true
            if (c.responseCode !in 200..299) null else c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
}

/** 策略组图标；没有 / 加载失败时显示首字（与 web 相同） */
@Composable
fun GroupIcon(name: String, url: String?, size: Dp) {
    val ctx = LocalContext.current
    val valid = url != null && Regex("^(https?:|data:image/)").containsMatchIn(url)
    val bmp by produceState(if (valid) GroupIcons.peek(url!!) else null, url) {
        if (valid && value == null) value = GroupIcons.load(ctx, url!!)
    }
    Box(Modifier.size(size).clip(RoundedCornerShape(size * 0.3f)).background(Beige), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.size(size * 0.72f), contentScale = ContentScale.Fit)
        else Text(
            (name.replace(Regex("[^\\w\\u4e00-\\u9fa5]"), "").take(1).ifEmpty { "?" }).uppercase(),
            color = Muted, fontWeight = FontWeight.Black, fontSize = (size.value * 0.38f).sp,
        )
    }
}
