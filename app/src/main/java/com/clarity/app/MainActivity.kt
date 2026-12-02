package com.clarity.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.net.URLConnection
import kotlin.concurrent.thread

class MainActivity : Activity() {

    companion object {
        const val HOST = "appassets.androidplatform.net"
        const val ORIGIN = "https://$HOST/"
    }

    private lateinit var root: FrameLayout
    private var web: WebView? = null
    private var splash: View? = null
    private var splashText: TextView? = null

    // 系统栏 / 刘海 insets（CSS px）
    @Volatile private var insetTop = 0f
    @Volatile private var insetBottom = 0f
    @Volatile private var insetLeft = 0f
    @Volatile private var insetRight = 0f
    private var edgeToEdge = true
    private var lastInsets: WindowInsetsCompat? = null
    private var pendingLoad = false
    private var insetsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        root = FrameLayout(this)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets -> onInsets(insets); insets }
        showSplash("正在获取 root 权限…")
        checkAndStart()
    }

    // ---------------------------------------------------------------- 启动流程

    private fun checkAndStart() {
        thread {
            if (!RootShell.hasRoot(force = true)) {
                runOnUiThread { noRootDialog() }
                return@thread
            }
            setSplash("正在检查模块…")
            val st = ModuleManager.state()
            runOnUiThread { decide(st) }
        }
    }

    private fun decide(st: ModuleManager.State) {
        val bundled = BuildConfig.MODULE_VERSION
        when {
            !st.installed && st.pendingReboot -> rebootDialog("模块已安装，重启手机后生效。")
            !st.installed -> dialog(
                "安装 Clarity 模块",
                "设备上还没有 Clarity 模块。App 内置了 $bundled，现在安装吗？\n\n安装后需要重启一次。",
                "安装", { installModule() },
                "退出", { finish() },
            )
            st.removing -> dialog(
                "模块将被卸载",
                "模块已在管理器里标记为卸载，重启后会移除。要重新安装吗？",
                "重新安装", { installModule() },
                "仍然打开", { loadUi() },
            )
            st.outdated -> dialog(
                "有新版本模块",
                "已安装 ${st.activeVersion}，App 内置 $bundled。现在更新吗？（更新后重启生效）",
                "更新", { installModule() },
                "暂不", { loadUi() },
            )
            else -> {
                if (st.disabled) Toast.makeText(this, "模块已在管理器中被禁用", Toast.LENGTH_LONG).show()
                loadUi()
            }
        }
    }

    private fun installModule() {
        val log = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextIsSelectable(true)
            val p = dp(20); setPadding(p, dp(8), p, dp(8))
        }
        val scroll = ScrollView(this).apply { addView(log) }
        val dlg = AlertDialog.Builder(this, R.style.Theme_Clarity_Dialog)
            .setTitle("正在安装模块")
            .setView(scroll)
            .setCancelable(false)
            .setPositiveButton(" ", null)
            .setNegativeButton(" ", null)
            .create()
        dlg.show()
        val posBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE).apply { visibility = View.GONE }
        val negBtn = dlg.getButton(AlertDialog.BUTTON_NEGATIVE).apply { visibility = View.GONE }
        fun buttons(pos: String, onPos: () -> Unit, neg: String, onNeg: () -> Unit) {
            posBtn.text = pos; posBtn.visibility = View.VISIBLE
            posBtn.setOnClickListener { dlg.dismiss(); onPos() }
            negBtn.text = neg; negBtn.visibility = View.VISIBLE
            negBtn.setOnClickListener { dlg.dismiss(); onNeg() }
        }
        thread {
            val ok = ModuleManager.install(this) { line ->
                runOnUiThread {
                    log.append(line); log.append("\n")
                    scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
                }
            }
            runOnUiThread {
                if (ok) {
                    dlg.setTitle("安装完成，重启后生效")
                    buttons("立即重启", { thread { ModuleManager.reboot() } }, "稍后", { finish() })
                } else {
                    dlg.setTitle("安装失败")
                    buttons("重试", { installModule() }, "退出", { finish() })
                }
            }
        }
    }

    private fun noRootDialog() = dialog(
        "需要 root 权限",
        "Clarity 通过 root 运行模块脚本。请在 Magisk / KernelSU / APatch 中允许 Clarity 的超级用户权限后重试。",
        "重试", { showSplash("正在获取 root 权限…"); checkAndStart() },
        "退出", { finish() },
    )

    private fun rebootDialog(msg: String) = dialog(
        "需要重启", msg,
        "立即重启", { thread { ModuleManager.reboot() } },
        "稍后", { finish() },
    )

    private fun dialog(title: String, msg: String, pos: String, onPos: () -> Unit, neg: String, onNeg: () -> Unit) {
        if (isFinishing) return
        AlertDialog.Builder(this, R.style.Theme_Clarity_Dialog)
            .setTitle(title).setMessage(msg).setCancelable(false)
            .setPositiveButton(pos) { _, _ -> onPos() }
            .setNegativeButton(neg) { _, _ -> onNeg() }
            .show()
    }

    // ---------------------------------------------------------------- WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadUi() {
        if (web != null) return
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        val wv = WebView(this)
        web = wv
        wv.setBackgroundColor(Color.TRANSPARENT)
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            mediaPlaybackRequiresUserGesture = true
            textZoom = 100
        }
        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/internal/") { path ->
                if (path == "insets.css") text("text/css", insetsCss()) else null
            }
            .addPathHandler("/cache/") { path -> stagedFile(path) }
            .addPathHandler("/") { path -> asset(path) }
            .build()
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (request.url.host == HOST && (request.url.encodedPath ?: "").startsWith("/__ctl/"))
                    return CtlProxy.handle(request)
                return loader.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == HOST) return false
                openExternal(u); return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                pushInsets(); hideSplash()
            }
        }
        wv.webChromeClient = WebChromeClient()
        wv.addJavascriptInterface(KsuBridge(this, wv), "ksu")
        root.addView(wv, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 等拿到 insets 再加载，保证首帧 insets.css 就是正确值
        if (insetsReady) wv.loadUrl(ORIGIN + "index.html") else pendingLoad = true
        ViewCompat.requestApplyInsets(root)
    }

    private fun asset(path: String): WebResourceResponse? {
        val p = path.ifEmpty { "index.html" }.trimStart('/')
        if (p.contains("..")) return null
        return try {
            val stream = assets.open("webroot/$p")
            WebResourceResponse(mime(p), if (isText(p)) "utf-8" else null, stream)
        } catch (_: Exception) {
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, ByteArrayInputStream(ByteArray(0)))
        }
    }

    /** config.sh stage 会把配置复制到模块 webroot/cache/ 下，通过 root 读出来 */
    private fun stagedFile(path: String): WebResourceResponse? {
        if (path.contains("/") || path.contains("..")) return null
        val r = RootShell.runRaw("cat ${RootShell.q("${ModuleManager.MOD_DIR}/webroot/cache/$path")}", 15_000)
        if (r.code != 0) return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, ByteArrayInputStream(ByteArray(0)))
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(r.out)).apply {
            responseHeaders = mapOf("Cache-Control" to "no-store")
        }
    }

    private fun text(mime: String, s: String) = WebResourceResponse(mime, "utf-8", ByteArrayInputStream(s.toByteArray()))

    private fun mime(p: String): String = when (p.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "txt", "yaml", "yml", "ini" -> "text/plain"
        else -> URLConnection.guessContentTypeFromName(p) ?: "application/octet-stream"
    }

    private fun isText(p: String) = mime(p).let { it.startsWith("text/") || it.endsWith("json") || it.endsWith("xml") }

    private fun openExternal(u: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "没有可以打开链接的应用", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- insets / 沉浸

    private fun onInsets(insets: WindowInsetsCompat) {
        lastInsets = insets
        val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val d = resources.displayMetrics.density
        val w = web
        if (edgeToEdge) {
            insetTop = b.top / d; insetBottom = b.bottom / d; insetLeft = b.left / d; insetRight = b.right / d
            w?.setPadding(0, 0, 0, 0)
        } else {
            insetTop = 0f; insetBottom = 0f; insetLeft = 0f; insetRight = 0f
            w?.setPadding(b.left, b.top, b.right, b.bottom)
        }
        splash?.setPadding(b.left, b.top, b.right, b.bottom)
        insetsReady = true
        if (pendingLoad && w != null) { pendingLoad = false; w.loadUrl(ORIGIN + "index.html") }
        pushInsets()
    }

    private fun insetsCss() =
        ":root{--window-inset-top:${insetTop}px;--window-inset-bottom:${insetBottom}px;" +
            "--window-inset-left:${insetLeft}px;--window-inset-right:${insetRight}px;}"

    private fun pushInsets() {
        val w = web ?: return
        w.evaluateJavascript(
            "(function(s){if(!s)return;s.setProperty('--window-inset-top','${insetTop}px');" +
                "s.setProperty('--window-inset-bottom','${insetBottom}px');" +
                "s.setProperty('--window-inset-left','${insetLeft}px');" +
                "s.setProperty('--window-inset-right','${insetRight}px');})(document.documentElement&&document.documentElement.style);",
            null,
        )
    }

    fun setEdgeToEdge(enable: Boolean) {
        edgeToEdge = enable
        lastInsets?.let { onInsets(it) }
    }

    fun setFullScreen(enable: Boolean) {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        if (enable) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else c.show(WindowInsetsCompat.Type.systemBars())
    }

    // ---------------------------------------------------------------- 返回键

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val w = web
        if (w == null) { super.onBackPressed(); return }
        // 1. 有底部弹层先关弹层；2. 子页面返回上一页；3. 其他标签页回概览；4. 概览页退出
        w.evaluateJavascript(
            """
            (function(){
              var m=document.querySelectorAll('#sheet-root .sheet-mask');
              if(m.length){m[m.length-1].click();return 'sheet';}
              var r=(location.hash||'').replace(/^#\/?/,'').split(/[\/?]/)[0]||'home';
              if(r==='home')return 'exit';
              if(['proxies','conns','settings'].indexOf(r)<0){history.back();return 'back';}
              location.replace('#/home');return 'home';
            })()
            """.trimIndent()
        ) { res -> if (res == "\"exit\"") finish() }
    }

    // ---------------------------------------------------------------- 启动页

    private fun showSplash(msg: String) {
        if (splash == null) {
            val bar = ProgressBar(this)
            val tv = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(getColor(R.color.fg))
                alpha = 0.7f
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, 0)
            }
            splashText = tv
            splash = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(getColor(R.color.bg))
                addView(bar); addView(tv)
            }
            root.addView(splash, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        splash?.visibility = View.VISIBLE
        splashText?.text = msg
    }

    private fun setSplash(msg: String) = runOnUiThread { splashText?.text = msg }

    private fun hideSplash() {
        val s = splash ?: return
        s.animate().alpha(0f).setDuration(180).withEndAction { s.visibility = View.GONE; s.alpha = 1f }.start()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ViewCompat.requestApplyInsets(root)
    }

    override fun onResume() { super.onResume(); web?.let { it.onResume(); it.resumeTimers() } }
    // 退到后台时暂停页面定时器，避免持续轮询脚本
    override fun onPause() { web?.let { it.onPause(); it.pauseTimers() }; super.onPause() }

    override fun onDestroy() {
        web?.let { root.removeView(it); it.destroy() }
        web = null
        super.onDestroy()
    }
}
