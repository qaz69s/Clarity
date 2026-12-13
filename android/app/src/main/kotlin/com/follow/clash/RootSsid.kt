package com.follow.clash

import android.content.Context
import android.util.Base64
import com.follow.clash.common.GlobalState
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Root-side Wi-Fi on-demand. The excluded SSIDs and a small shell watcher are written under
 * /data/adb/flclash/<package>, and the watcher runs as root outside the app's cgroup, so it
 * keeps stopping and starting FlClash by SSID after the system kills the app. A service.d
 * script brings the watcher back after a reboot.
 */
object RootSsid {
    private const val ROOT_DIR = "/data/adb/flclash"
    private const val SERVICE_D = "/data/adb/service.d"
    private const val SCRIPT_ASSET = "root_ssidd.sh"

    private val worker = Executors.newSingleThreadExecutor()

    @Volatile
    var active: Boolean = false
        private set

    fun sync(context: Context, ssids: List<String>, done: (Boolean) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val result = runCatching { apply(app, ssids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()) }
                .onFailure { GlobalState.log("Root Wi-Fi watcher sync failed: $it") }
                .getOrDefault(false)
            active = result
            done(result)
        }
    }

    private fun apply(context: Context, ssids: List<String>): Boolean {
        val pkg = context.packageName
        val dir = "$ROOT_DIR/$pkg"
        val boot = "$SERVICE_D/$pkg.ssidd.sh"
        if (ssids.isEmpty()) {
            // Removing the list makes a running watcher exit on its next check; kill it now anyway.
            run(
                "kill \$(cat $dir/ssidd.pid 2>/dev/null) 2>/dev/null\n" +
                    "rm -f $dir/ssids $boot\n" +
                    "echo FLCLASH_OK",
            )
            return false
        }
        val script = context.assets.open(SCRIPT_ASSET).use { it.readBytes() }
        val list = ssids.joinToString(separator = "\n", postfix = "\n").toByteArray()
        val bootScript = (
            "#!/system/bin/sh\n" +
                "until [ \"\$(getprop sys.boot_completed)\" = 1 ]; do sleep 2; done\n" +
                "sleep 15\n" +
                "[ -f $dir/ssids ] && setsid sh $dir/ssidd.sh $pkg boot </dev/null >/dev/null 2>&1 &\n"
            ).toByteArray()
        val output = run(
            """
            mkdir -p $dir $SERVICE_D || exit 1
            echo ${b64(script)} | base64 -d > $dir/ssidd.new || exit 1
            echo ${b64(list)} | base64 -d > $dir/ssids || exit 1
            echo ${b64(bootScript)} | base64 -d > $boot || exit 1
            chmod 755 $dir/ssidd.new $boot
            if cmp -s $dir/ssidd.new $dir/ssidd.sh; then
              rm -f $dir/ssidd.new
            else
              mv -f $dir/ssidd.new $dir/ssidd.sh
              old=${'$'}(cat $dir/ssidd.pid 2>/dev/null)
              [ -n "${'$'}old" ] && kill "${'$'}old" 2>/dev/null && sleep 1
            fi
            pid=${'$'}(cat $dir/ssidd.pid 2>/dev/null)
            if [ -z "${'$'}pid" ] || ! grep -q ssidd /proc/${'$'}pid/cmdline 2>/dev/null; then
              setsid sh $dir/ssidd.sh $pkg </dev/null >/dev/null 2>&1 &
            fi
            echo FLCLASH_OK
            """.trimIndent(),
        )
        val ok = output.contains("FLCLASH_OK")
        GlobalState.log(
            if (ok) "Root Wi-Fi watcher armed for ${ssids.size} network(s)"
            else "Root Wi-Fi watcher unavailable: ${output.take(200)}",
        )
        return ok
    }

    /** Whether the running watcher last saw an excluded Wi-Fi, so a cold start skips auto-run there. */
    fun isHome(context: Context, done: (Boolean) -> Unit) {
        val dir = "$ROOT_DIR/${context.packageName}"
        worker.execute {
            val home = runCatching {
                run(
                    "pid=${'$'}(cat $dir/ssidd.pid 2>/dev/null)\n" +
                        "[ -n \"${'$'}pid\" ] && grep -q ssidd /proc/${'$'}pid/cmdline 2>/dev/null && cat $dir/state 2>/dev/null",
                    timeoutSeconds = 5,
                ).trim() == "home"
            }.getOrDefault(false)
            done(home)
        }
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun run(script: String, timeoutSeconds: Long = 20): String {
        val process = try {
            ProcessBuilder("su").redirectErrorStream(true).start()
        } catch (error: Exception) {
            return "no su: $error"
        }
        return try {
            process.outputStream.bufferedWriter().use {
                it.write(script)
                it.write("\nexit\n")
            }
            val reader = Executors.newSingleThreadExecutor()
            val output = reader.submit<String> { process.inputStream.bufferedReader().readText() }
            reader.shutdown()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroy()
                return "su timed out"
            }
            runCatching { output.get(2, TimeUnit.SECONDS) }.getOrDefault("")
        } catch (error: Exception) {
            process.destroy()
            "su failed: $error"
        }
    }
}
