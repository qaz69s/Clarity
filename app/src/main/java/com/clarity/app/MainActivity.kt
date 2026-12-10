package com.clarity.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color as AColor
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread

/**
 * 原生 Jetpack Compose 界面（取代 WebView + JS 桥）。
 * 启动流程与原来一致：取 root → 检查模块（安装 / 更新 / 待重启）→ 主界面。
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Repo.init(applicationContext)
        ThemeState.load()
        applyBars(ThemeState.dark)
        setContent { ClarityRoot(this) }
    }

    fun applyBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(AColor.TRANSPARENT) else SystemBarStyle.light(AColor.TRANSPARENT, AColor.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "没有可以打开链接的应用", Toast.LENGTH_SHORT).show()
        }
    }
}

enum class Tab(val icon: ImageVector, val label: String) {
    Home(Glyph.Home, "概览"),
    Proxies(Glyph.Globe, "节点"),
    Conns(Glyph.Swap, "连接"),
    Settings(Glyph.Gear, "设置"),
}

/** 设置下的子页面（web 的 #/mode #/smart #/more #/log #/editor） */
enum class Sub { Mode, Smart, More, Log, Editor }

/** 启动阶段 */
private sealed interface Boot {
    data class Splash(val msg: String) : Boot
    data object NoRoot : Boot
    data class Ask(val title: String, val msg: String, val pos: String, val neg: String, val onPos: String, val onNeg: String) : Boot
    data object Installing : Boot
    data object Ready : Boot
}

@Composable
private fun ClarityRoot(act: MainActivity) {
    ThemeState.systemDark = isSystemInDarkTheme()
    val dark = ThemeState.dark
    LaunchedEffect(dark) { act.applyBars(dark) }

    var boot by remember { mutableStateOf<Boot>(Boot.Splash("正在获取 root 权限…")) }
    val installLog = remember { mutableStateListOf<String>() }
    var installOk by remember { mutableStateOf<Boolean?>(null) }
    var checkSeq by remember { mutableStateOf(0) }
    val ctx = LocalContext.current

    LaunchedEffect(checkSeq) {
        boot = Boot.Splash("正在获取 root 权限…")
        val root = withContext(Dispatchers.IO) { RootShell.hasRoot(force = true) }
        if (!root) { boot = Boot.NoRoot; return@LaunchedEffect }
        // 预热两个常驻 root shell，首屏的脚本调用不用再等 su 启动（原 KsuBridge 的做法）
        repeat(2) { thread { ShellPool.run(":", 15_000) } }
        boot = Boot.Splash("正在检查模块…")
        val st = withContext(Dispatchers.IO) { ModuleManager.state() }
        val bundled = BuildConfig.MODULE_VERSION
        boot = when {
            !st.installed && st.pendingReboot -> Boot.Ask("需要重启", "模块已安装，重启手机后生效。", "立即重启", "稍后", "reboot", "exit")
            !st.installed -> Boot.Ask("安装 Clarity 模块", "设备上还没有 Clarity 模块。App 内置了 $bundled，现在安装吗？\n\n安装后需要重启一次。", "安装", "退出", "install", "exit")
            st.removing -> Boot.Ask("模块将被卸载", "模块已在管理器里标记为卸载，重启后会移除。要重新安装吗？", "重新安装", "仍然打开", "install", "open")
            st.outdated -> Boot.Ask("有新版本模块", "已安装 ${st.activeVersion}，App 内置 $bundled。现在更新吗？（更新后重启生效）", "更新", "暂不", "install", "open")
            else -> {
                if (st.disabled) Toast.makeText(ctx, "模块已在管理器中被禁用", Toast.LENGTH_LONG).show()
                Boot.Ready
            }
        }
    }

    val scheme = if (dark) darkColorScheme(primary = Orange, background = Cream, surface = Card, onSurface = Ink)
    else lightColorScheme(primary = Orange, background = Cream, surface = Card, onSurface = Ink)

    MaterialTheme(colorScheme = scheme) {
        Box(Modifier.fillMaxSize().background(Cream)) {
            fun doAction(a: String) {
                when (a) {
                    "reboot" -> thread { ModuleManager.reboot() }
                    "exit" -> act.finish()
                    "open" -> boot = Boot.Ready
                    "install" -> {
                        boot = Boot.Installing
                        installLog.clear(); installOk = null
                        thread {
                            val ok = ModuleManager.install(act) { line -> act.runOnUiThread { installLog.add(line) } }
                            act.runOnUiThread { installOk = ok }
                        }
                    }
                }
            }
            when (val b = boot) {
                is Boot.Ready -> {
                    LaunchedEffect(Unit) { Repo.warmup() }
                    ClarityApp(act)
                }
                is Boot.Splash -> Splash(b.msg)
                is Boot.NoRoot -> {
                    Splash("")
                    BootDialog(
                        "需要 root 权限",
                        "Clarity 通过 root 运行模块脚本。请在 Magisk / KernelSU / APatch 中允许 Clarity 的超级用户权限后重试。",
                        "重试", { checkSeq++ }, "退出", { act.finish() },
                    )
                }
                is Boot.Ask -> {
                    Splash("")
                    BootDialog(b.title, b.msg, b.pos, { doAction(b.onPos) }, b.neg, { doAction(b.onNeg) })
                }
                is Boot.Installing -> InstallScreen(installLog, installOk, onReboot = { thread { ModuleManager.reboot() } }, onLater = { act.finish() }, onRetry = { doAction("install") })
            }
        }
    }
}

@Composable
private fun Splash(msg: String) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = Orange)
        if (msg.isNotEmpty()) {
            Text(msg, Modifier.padding(top = 16.dp), color = Gray, fontSize = 14.sp)
        }
    }
}

@Composable
private fun BootDialog(title: String, msg: String, pos: String, onPos: () -> Unit, neg: String, onNeg: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink) },
        text = { Text(msg, color = Ink, fontSize = 14.sp) },
        confirmButton = { TextButton(onPos) { Text(pos, color = Orange, fontWeight = FontWeight.Bold) } },
        dismissButton = { TextButton(onNeg) { Text(neg, color = Gray) } },
        containerColor = Card,
    )
}

/** 安装模块：进度 + 输出日志（Honk Box ModuleInstallHost 的样式） */
@Composable
private fun InstallScreen(log: List<String>, ok: Boolean?, onReboot: () -> Unit, onLater: () -> Unit, onRetry: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(Dim.Page)) {
        Text(
            when (ok) { null -> "正在安装模块…"; true -> "安装完成，重启后生效"; false -> "安装失败" },
            color = if (ok == false) Red else Ink, fontSize = 20.sp, fontWeight = FontWeight.Black,
        )
        Text("内置模块 ${BuildConfig.MODULE_VERSION}", color = Gray, fontSize = 12.sp)
        SpacerH(12.dp)
        if (ok == null) { LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange, trackColor = Beige); SpacerH(12.dp) }
        val scroll = rememberScrollState()
        LaunchedEffect(log.size) { scroll.animateScrollTo(scroll.maxValue) }
        BentoCard(Modifier.fillMaxWidth().weight(1f), padding = 14.dp) {
            Box(Modifier.fillMaxSize().verticalScroll(scroll).horizontalScroll(rememberScrollState())) {
                Text(log.joinToString("\n").ifEmpty { "等待 Root 授权…" }, color = Ink, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp)
            }
        }
        SpacerH(14.dp)
        when (ok) {
            null -> {}
            true -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GhostButton("稍后", Modifier.weight(1f), onClick = onLater)
                PrimaryButton("立即重启", Modifier.weight(1f), onClick = onReboot)
            }
            false -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GhostButton("退出", Modifier.weight(1f), onClick = onLater)
                PrimaryButton("重试", Modifier.weight(1f), onClick = onRetry)
            }
        }
    }
}

@Composable
private fun ClarityApp(act: MainActivity, vm: AppVm = viewModel()) {
    var tab by rememberSaveable { mutableStateOf(Tab.Home) }
    val stack = remember { mutableStateListOf<Sub>() }
    var focusApps by remember { mutableStateOf(false) }
    val ctx = LocalContext.current

    LaunchedEffect(vm.toast) {
        vm.toast?.let {
            Toast.makeText(ctx, it, if (it.length > 24) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            vm.toast = null
        }
    }
    fun open(s: Sub) { if (stack.lastOrNull() != s) stack.add(s) }
    fun back() { if (stack.isNotEmpty()) { stack.removeAt(stack.lastIndex); focusApps = false } }
    // 1. 子页面返回上一页；2. 其他标签页回概览；3. 概览页退出（系统默认）
    BackHandler(enabled = stack.isNotEmpty()) { back() }
    BackHandler(enabled = stack.isEmpty() && tab != Tab.Home) { tab = Tab.Home }

    Box(Modifier.fillMaxSize().background(Cream).statusBarsPadding()) {
        val sub = stack.lastOrNull()
        val dur = ThemeState.animDuration
        AnimatedContent(
            targetState = sub to tab,
            transitionSpec = { fadeIn(tween(dur)) togetherWith fadeOut(tween(dur / 2)) },
            label = "page",
        ) { (s, t) ->
            Box(Modifier.fillMaxSize()) {
                when (s) {
                    Sub.Mode -> ModeScreen(vm, focusApps) { back() }
                    Sub.Smart -> SmartScreen(vm) { back() }
                    Sub.More -> MoreScreen(vm, openSub = { open(it) }, openUrl = { act.openUrl(it) }) { back() }
                    Sub.Log -> LogScreen(vm) { back() }
                    Sub.Editor -> EditorScreen(vm) { back() }
                    null -> when (t) {
                        Tab.Home -> HomeScreen(vm, openLog = { open(Sub.Log) }, openProxies = { tab = Tab.Proxies })
                        Tab.Proxies -> ProxiesScreen(vm)
                        Tab.Conns -> ConnsScreen(vm)
                        Tab.Settings -> SettingsScreen(vm, open = { open(it) }, openModeApps = { focusApps = true; open(Sub.Mode) })
                    }
                }
            }
        }
        if (sub == null) BottomBar(tab, Modifier.align(Alignment.BottomCenter)) { tab = it }
    }
}

/** 黑色浮动胶囊底栏；当前标签是强调色胶囊（Honk Box 同款） */
@Composable
private fun BottomBar(current: Tab, modifier: Modifier, onSelect: (Tab) -> Unit) {
    Row(
        modifier.navigationBarsPadding().padding(bottom = 12.dp)
            .clip(RoundedCornerShape(30.dp)).background(Solid).padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tab.entries.forEach { t ->
            val on = t == current
            Box(
                Modifier.width(64.dp).height(46.dp).clip(RoundedCornerShape(23.dp))
                    .background(if (on) Orange else Color.Transparent)
                    .clickable { onSelect(t) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(t.icon, t.label, Modifier.size(22.dp), tint = if (on) Color.White else Color(0xFF9A958C))
            }
        }
    }
}
