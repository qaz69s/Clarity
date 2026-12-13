package com.follow.clash.plugins

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.follow.clash.RootSsid
import com.follow.clash.common.Components
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class RootSsidPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var context: Context
    private lateinit var channel: MethodChannel
    private val main = Handler(Looper.getMainLooper())

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, "${Components.PACKAGE_NAME}/root_ssid")
        channel.setMethodCallHandler(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "sync" -> {
                val ssids = call.argument<List<String>>("ssids").orEmpty()
                RootSsid.sync(context, ssids) { active -> main.post { result.success(active) } }
            }
            "isHome" -> RootSsid.isHome(context) { home -> main.post { result.success(home) } }
            "isActive" -> result.success(RootSsid.active)
            else -> result.notImplemented()
        }
    }
}
