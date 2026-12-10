package com.clarity.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 底部弹层（替代 web 的 sheet）：标题 + 可选说明 + 内容，内容可滚动 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(title: String, desc: String? = null, onDismiss: () -> Unit, scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = Cream) {
        Column(
            Modifier.fillMaxWidth().imePadding().navigationBarsPadding()
                .then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = Dim.Page).padding(bottom = 16.dp),
        ) {
            Text(title, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Black)
            if (!desc.isNullOrEmpty()) {
                SpacerH(4.dp)
                Text(desc, color = Gray, fontSize = 12.sp, lineHeight = 17.sp)
            }
            SpacerH(12.dp)
            content()
        }
    }
}

/** 选项弹层：opts = (value, label, desc) */
@Composable
fun PickSheet(title: String, opts: List<Triple<String, String, String?>>, selected: String?, desc: String? = null, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    Sheet(title, desc, onDismiss) {
        SettingsCard {
            opts.forEachIndexed { i, o ->
                if (i > 0) InsetDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = Dim.RowH).clickable {
                        onDismiss()
                        if (o.first != selected) onPick(o.first)
                    }.padding(horizontal = Dim.RowPadH, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(o.second, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        if (!o.third.isNullOrEmpty()) Text(o.third!!, color = Gray, fontSize = Type.Small)
                    }
                    RadioDot(o.first == selected)
                }
            }
        }
    }
}

/** 数字输入弹层 */
@Composable
fun NumberSheet(title: String, value: Int, min: Int, max: Int, unit: String = "", desc: String? = null, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var text by remember { mutableStateOf(value.toString()) }
    var err by remember { mutableStateOf<String?>(null) }
    Sheet(title, desc, onDismiss) {
        InputField(text, "$min–$max", keyboard = KeyboardType.Number) { text = it.filter { c -> c.isDigit() }.take(6) }
        SpacerH(8.dp)
        Text(err ?: ("范围 $min–$max" + if (unit.isNotEmpty()) " $unit" else ""), color = if (err != null) Red else Gray, fontSize = 12.sp)
        SpacerH(12.dp)
        PrimaryButton("保存") {
            val n = text.toIntOrNull()
            if (n == null || n < min || n > max) err = "请输入 $min–$max 之间的整数"
            else { onDismiss(); onSave(n) }
        }
    }
}

/** 文本输入弹层（链接、fwmark…）；validate 返回错误文字，null 表示通过 */
@Composable
fun TextSheet(
    title: String,
    initial: String = "",
    placeholder: String = "",
    desc: String? = null,
    okText: String = "保存",
    busy: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
    message: String? = null,
    validate: (String) -> String? = { null },
    onDismiss: () -> Unit,
    onOk: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    var err by remember { mutableStateOf<String?>(null) }
    Sheet(title, desc, onDismiss) {
        InputField(text, placeholder, keyboard = keyboard) { text = it; err = null }
        val m = err ?: message
        if (m != null) {
            SpacerH(8.dp)
            Text(m, color = if (err != null) Red else Gray, fontSize = 12.sp)
        }
        SpacerH(12.dp)
        PrimaryButton(okText, busy = busy) {
            val v = text.trim()
            val e = validate(v)
            if (e != null) err = e else onOk(v)
        }
    }
}

/** 确认弹层 */
@Composable
fun ConfirmSheet(title: String, desc: String, okText: String = "确定", danger: Boolean = false, onDismiss: () -> Unit, onOk: () -> Unit) {
    Sheet(title, desc, onDismiss) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostButton("取消", Modifier.weight(1f)) { onDismiss() }
            PrimaryButton(okText, Modifier.weight(1f), bg = if (danger) Red else Orange) { onDismiss(); onOk() }
        }
    }
}

/** 弹层里的一行键值（连接详情等） */
@Composable
fun KvRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Dim.RowPadH, vertical = 10.dp), verticalAlignment = Alignment.Top) {
        Text(k, Modifier.padding(end = 12.dp), color = Gray, fontSize = 13.sp)
        Text(v, Modifier.weight(1f), color = Ink, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

/** 圆形勾选（应用名单等） */
@Composable
fun CheckDot(on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(24.dp).clip(RoundedCornerShape(7.dp)).background(if (on) Orange else Beige).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (on) Icon(Glyph.Check, null, Modifier.size(16.dp), tint = androidx.compose.ui.graphics.Color.White)
    }
}
