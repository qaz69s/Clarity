package com.clarity.app

import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * 模仿 KernelSU / APatch WebUI 注入的 window.ksu 对象，
 * 让模块的 webroot 不改一行就能在 App 里运行。
 */
class KsuBridge(
    private val activity: MainActivity,
    private val web: WebView,
) {
    private val pool = Executors.newCachedThreadPool()

    init {
        // 预热两个常驻 root shell，首屏的脚本调用不用再等 su 启动
        repeat(2) { pool.execute { ShellPool.run(":", 15_000) } }
    }

    /** ksu.exec(cmd, optionsJSON, callbackName) —— 异步，回调 window[callbackName](errno, stdout, stderr) */
    @JavascriptInterface
    fun exec(cmd: String, options: String?, callback: String) {
        pool.execute {
            val r = ShellPool.run(withOptions(cmd, options))
            val js = "(function(){var f=window[${JSONObject.quote(callback)}];" +
                "if(typeof f==='function')f(${r.code},${JSONObject.quote(r.out)},${JSONObject.quote(r.err)});})();"
            web.post { web.evaluateJavascript(js, null) }
        }
    }

    @JavascriptInterface
    fun exec(cmd: String, callback: String) = exec(cmd, null, callback)

    /** ksu.exec(cmd) —— 同步，返回 stdout */
    @JavascriptInterface
    fun exec(cmd: String): String = ShellPool.run(cmd).out

    @JavascriptInterface
    fun toast(msg: String) {
        activity.runOnUiThread { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface
    fun enableEdgeToEdge(enable: Boolean) {
        activity.runOnUiThread { activity.setEdgeToEdge(enable) }
    }

    @JavascriptInterface
    fun fullScreen(enable: Boolean) {
        activity.runOnUiThread { activity.setFullScreen(enable) }
    }

    @JavascriptInterface
    fun moduleInfo(): String = JSONObject()
        .put("id", BuildConfig.MODULE_ID)
        .put("version", BuildConfig.MODULE_VERSION)
        .put("versionCode", BuildConfig.MODULE_VERSION_CODE)
        .put("moduleDir", ModuleManager.MOD_DIR)
        .toString()

    /** KernelSU 的 options 支持 cwd / env，这里同样支持 */
    private fun withOptions(cmd: String, options: String?): String {
        if (options.isNullOrBlank() || options == "{}") return cmd
        return try {
            val o = JSONObject(options)
            val sb = StringBuilder()
            o.optJSONObject("env")?.let { env ->
                env.keys().forEach { k ->
                    if (k.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")))
                        sb.append("export ").append(k).append('=').append(RootShell.q(env.optString(k))).append("; ")
                }
            }
            o.optString("cwd").takeIf { it.isNotEmpty() }?.let { sb.append("cd ").append(RootShell.q(it)).append(" && ") }
            sb.append(cmd).toString()
        } catch (_: Exception) { cmd }
    }
}
