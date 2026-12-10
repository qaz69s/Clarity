package com.clarity.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

// ======================= 日志与诊断（log.js） =======================

private val MOD_RE = Regex("^\\d{4}-\\d{2}-\\d{2} [\\d:]{8} \\[(INFO|WARN|ERROR)]")

@Composable
fun LogScreen(vm: AppVm, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.setLevel(vm.logLevel) }
    Polling(3000) { vm.pullLog() }
    var askClear by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount == 0 || lastVisible >= info.totalItemsCount - 1
        }
    }
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) follow = atBottom }
    LaunchedEffect(vm.logLines.size) { if (follow && vm.logLines.isNotEmpty()) listState.scrollToItem(vm.logLines.size - 1) }

    Column(Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = Dim.Page)) {
        SubHeader("日志", onBack) { Pill("导出诊断") { vm.exportDiag() } }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("all" to "全部", "module" to "模块", "core" to "内核", "warn" to "警告及错误").forEach { (k, l) ->
                val on = vm.logLevel == k
                Text(
                    l,
                    Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) Solid else Card)
                        .clickable { if (!on) { vm.setLevel(k); follow = true; scope.launch { vm.pullLog() } } }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    color = if (on) OnSolid else Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                )
            }
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 10.dp))
        Box(Modifier.fillMaxWidth().weight(1f)) {
            BentoCard(Modifier.fillMaxSize(), padding = 0.dp) {
                if (vm.logLines.isEmpty()) {
                    Text("暂无日志", Modifier.padding(14.dp), color = Gray, fontSize = 12.sp)
                } else {
                    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(12.dp)) {
                        itemsIndexed(vm.logLines) { _, ln ->
                            val c = when {
                                Regex("\\[ERROR]|level=(error|fatal)", RegexOption.IGNORE_CASE).containsMatchIn(ln) -> Red
                                Regex("\\[WARN]|level=warn", RegexOption.IGNORE_CASE).containsMatchIn(ln) -> Amber
                                MOD_RE.containsMatchIn(ln) -> Blue
                                else -> Ink
                            }
                            Text(ln, color = c, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp, modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp))
                        }
                    }
                }
            }
            if (!follow && !atBottom) {
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)) {
                    Pill("回到底部", primary = true) {
                        follow = true
                        scope.launch { if (vm.logLines.isNotEmpty()) listState.scrollToItem(vm.logLines.size - 1) }
                    }
                }
            }
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 10.dp))
        GhostButton("清空日志", Modifier.padding(bottom = Dim.Page)) { askClear = true }
    }
    if (askClear) {
        ConfirmSheet("清空日志？", "将删除当前日志文件中的全部内容，已导出的诊断包不受影响。", "清空", danger = true, onDismiss = { askClear = false }) { vm.clearLog() }
    }
}

// ======================= 编辑 config.yaml（editor.js） =======================

private const val MAX_EDIT = 500 * 1024

@Composable
fun EditorScreen(vm: AppVm, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadConfig() }
    var value by remember { mutableStateOf(TextFieldValue("")) }
    var original by remember { mutableStateOf<String?>(null) }
    var sheet by remember { mutableStateOf<String?>(null) }   // import | sub | backups | leave
    val loaded = vm.cfgText
    LaunchedEffect(loaded) {
        if (loaded != null) { value = TextFieldValue(loaded); original = loaded }
    }
    val readOnly = loaded == null || value.text.length > MAX_EDIT
    val dirty = original != null && value.text != original
    BackHandler(enabled = dirty) { sheet = "leave" }

    // 错误里提到行号就跳过去并选中该行
    fun jumpTo(msg: String) {
        val m = Regex("line\\s+(\\d+)|:(\\d+):", RegexOption.IGNORE_CASE).find(msg) ?: return
        val ln = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull() ?: return
        val lines = value.text.split('\n')
        var idx = 0
        for (i in 0 until minOf(ln - 1, lines.size)) idx += lines[i].length + 1
        val len = lines.getOrNull(ln - 1)?.length ?: 0
        value = value.copy(selection = TextRange(idx.coerceAtMost(value.text.length), (idx + len).coerceAtMost(value.text.length)))
    }
    LaunchedEffect(vm.cfgError) { vm.cfgError?.let { jumpTo(it) } }

    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(horizontal = Dim.Page)) {
        SubHeader("config.yaml", { if (dirty) sheet = "leave" else onBack() }) { StatusPill("保存前校验 · 自动备份") }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("导入配置链接", enabled = loaded != null) { sheet = "import" }
            Pill("添加订阅", enabled = !readOnly) { sheet = "sub" }
            Pill("备份/回滚") { vm.loadBackups(); sheet = "backups" }
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 8.dp))
        when {
            vm.cfgError != null -> Text(vm.cfgError!!, Modifier.fillMaxWidth().heightIn(max = 120.dp).clip(RoundedCornerShape(12.dp)).background(RedSoft).verticalScroll(rememberScrollState()).padding(10.dp), color = Red, fontSize = 12.sp)
            loaded != null && value.text.length > MAX_EDIT -> Note("文件大于 500KB，已降级为只读预览。请用文本编辑器修改。", "warn")
            dirty -> Text("● 未保存", color = Orange, fontSize = 12.sp)
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 6.dp))
        BentoCard(Modifier.fillMaxWidth().weight(1f), padding = 12.dp) {
            val err = vm.cfgLoadError
            if (loaded == null) {
                Text(err ?: "加载中…", Modifier.clickable(enabled = err != null) { vm.loadConfig() }, color = if (err != null) Red else Gray, fontSize = 13.sp)
                if (err != null) Text("点击此处重试", color = Gray, fontSize = 12.sp)
            } else {
                val style = TextStyle(color = Ink, fontSize = 12.sp, lineHeight = 17.sp, fontFamily = FontFamily.Monospace)
                Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    val count = value.text.count { it == '\n' } + 1
                    Text((1..count).joinToString("\n"), Modifier.padding(end = 8.dp), style = style.copy(color = Gray, textAlign = TextAlign.End))
                    Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                        BasicTextField(
                            value, { if (!readOnly) value = it }, readOnly = readOnly, textStyle = style,
                            cursorBrush = SolidColor(Orange), modifier = Modifier.widthIn(min = 300.dp),
                        )
                    }
                }
            }
        }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 10.dp))
        Row(Modifier.padding(bottom = Dim.Page), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val canSave = loaded != null && !readOnly
            PrimaryButton(if (vm.cfgSaving) "正在校验" else "保存并重启", Modifier.weight(1f), enabled = canSave, busy = vm.cfgSaving) {
                vm.saveConfig(value.text, true) { original = value.text }
            }
            GhostButton("仅保存", Modifier.weight(1f), enabled = canSave && !vm.cfgSaving) {
                vm.saveConfig(value.text, false) { original = value.text }
            }
        }
    }

    when (sheet) {
        "leave" -> ConfirmSheet("放弃修改？", "配置的改动还没保存。", "放弃", danger = true, onDismiss = { sheet = null }) { onBack() }
        "import" -> TextSheet(
            "从链接导入完整配置", placeholder = "配置文件链接 (http/https)",
            desc = "仅把内容载入编辑器，会替换当前编辑内容；确认后再点「保存」才写入。",
            okText = if (vm.fetching) "拉取中…" else "拉取", busy = vm.fetching, keyboard = KeyboardType.Uri, message = vm.fetchMsg,
            validate = { if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(it)) "请填写有效的 http/https 链接" else null },
            onDismiss = { if (!vm.fetching) sheet = null },
        ) { u -> vm.fetchIntoEditor(u) { t -> value = TextFieldValue(t); sheet = null } }
        "sub" -> SubInsertSheet(onDismiss = { sheet = null }) { nm, url, iv ->
            val r = insertProvider(value.text, nm, url, iv)
            if (r == null) vm.toast = "已存在同名订阅：$nm"
            else {
                value = TextFieldValue(r)
                sheet = null
                vm.toast = "已插入订阅 $nm，请在 proxy-groups 中通过 use: [$nm] 引用后保存"
            }
        }
        "backups" -> Sheet("备份 / 回滚", onDismiss = { sheet = null }) {
            val list = vm.backups
            when {
                list == null -> EmptyCard("正在读取…")
                list.isEmpty() -> EmptyCard("暂无备份")
                else -> SettingsCard {
                    list.forEachIndexed { i, b ->
                        if (i > 0) InsetDivider()
                        Row(Modifier.fillMaxWidth().padding(horizontal = Dim.RowPadH, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(b.id, color = Ink, fontSize = 13.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                                Text(b.time + "  ·  " + String.format(java.util.Locale.US, "%.1f KB", b.size / 1024.0), color = Gray, fontSize = Type.Small)
                            }
                            Pill("还原") { vm.restoreBackup(b.id) { sheet = null } }
                        }
                    }
                }
            }
        }
    }
    if (vm.askRollback) {
        ConfirmSheet(
            "回滚到保存前的配置？",
            "新配置已通过校验，但内核未能正常启动。可回滚到最近一次备份（即保存前的版本）并重新启动。",
            "回滚并重启", danger = true, onDismiss = { vm.askRollback = false },
        ) { vm.rollbackLatest() }
    }
}

@Composable
private fun SubInsertSheet(onDismiss: () -> Unit, onInsert: (String, String, Int) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var iv by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    Sheet("添加订阅 (proxy-providers)", "点击「插入」只会把片段插入编辑器，由你确认后再保存。", onDismiss = onDismiss) {
        InputField(name, "名称 (如 my-sub)") { name = it }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 8.dp))
        InputField(url, "订阅链接 URL", keyboard = KeyboardType.Uri) { url = it; err = null }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 8.dp))
        InputField(iv, "更新间隔秒 (默认 86400)", keyboard = KeyboardType.Number) { iv = it.filter { c -> c.isDigit() } }
        err?.let { Text(it, Modifier.padding(top = 8.dp), color = Red, fontSize = 12.sp) }
        androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PrimaryButton("插入", Modifier.weight(1f)) {
                val nm = name.trim().ifEmpty { "my-sub" }.replace(Regex("[^\\w\\-\\u4e00-\\u9fa5]"), "_")
                val u = url.trim()
                if (!Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(u)) err = "请填写有效的订阅链接（http/https）"
                else onInsert(nm, u, iv.toIntOrNull()?.takeIf { it > 0 } ?: 86400)
            }
            GhostButton("取消", Modifier.weight(1f)) { onDismiss() }
        }
    }
}

/** 把 proxy-providers 片段合并进配置文本（同 editor.js）；同名返回 null */
fun insertProvider(text: String, nm: String, url: String, iv: Int): String? {
    val entry = "  $nm:\n" +
        "    type: http\n" +
        "    url: \"" + url.replace("\"", "\\\"") + "\"\n" +
        "    interval: $iv\n" +
        "    path: ./providers/$nm.yaml\n" +
        "    health-check:\n" +
        "      enable: true\n" +
        "      url: https://www.gstatic.com/generate_204\n" +
        "      interval: 300\n"
    val lines = text.split('\n').toMutableList()
    val idx = lines.indexOfFirst { Regex("^proxy-providers:\\s*(#.*)?$").matches(it) }
    if (idx >= 0) {
        var k = idx + 1
        while (k < lines.size && !Regex("^\\S").containsMatchIn(lines[k])) {
            if (lines[k] == "  $nm:") return null
            k++
        }
        lines.add(idx + 1, entry.trimEnd('\n'))
        return lines.joinToString("\n")
    }
    return text.trimEnd() + "\n\nproxy-providers:\n" + entry
}
