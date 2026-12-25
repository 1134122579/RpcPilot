package io.github.rpcpilot.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

private val TAG_AMBER_BG = Color(0xFFFFF3D6)
private val TAG_AMBER_FG = Color(0xFF6B4B00)
private val TAG_BLUE_BG = Color(0xFFE3F2FD)
private val TAG_BLUE_FG = Color(0xFF0D47A1)
private val TAG_PURPLE_BG = Color(0xFFF3E8FF)
private val TAG_PURPLE_FG = Color(0xFF5B21B6)

@Composable
fun PTag(text: String, kind: String = "grey") {
    val cs = MaterialTheme.colorScheme
    val dark = cs.background.luminance() < 0.4f
    val (bg, fg) = when (kind) {
        "green" -> cs.primaryContainer to cs.onPrimaryContainer
        "teal" -> cs.tertiaryContainer to cs.onTertiaryContainer
        "red" -> if (dark) Color(0xFF4A1A1A) to Color(0xFFFFB4AB) else cs.errorContainer to cs.onErrorContainer
        "amber" -> if (dark) Color(0xFF453612) to Color(0xFFFFD98A) else TAG_AMBER_BG to TAG_AMBER_FG
        "blue" -> if (dark) Color(0xFF16324F) to Color(0xFF9CCBFF) else TAG_BLUE_BG to TAG_BLUE_FG
        "purple" -> if (dark) Color(0xFF372957) to Color(0xFFD6B8FF) else TAG_PURPLE_BG to TAG_PURPLE_FG
        "outline" -> Color.Transparent to cs.onSurfaceVariant
        else -> cs.surfaceVariant.copy(alpha = 0.55f) to cs.onSurfaceVariant
    }
    Surface(
        color = bg, shape = RoundedCornerShape(8.dp),
        border = if (kind == "outline") BorderStroke(1.dp, cs.outline.copy(alpha = 0.35f)) else null,
    ) {
        Text(text, modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp), fontSize = 10.5.sp, color = fg, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** 标签流：FlowRow 自动折行，绝不会挤压或撑爆相邻元素 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PTagFlow(modifier: Modifier = Modifier, content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

@Composable
fun PCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val m = if (onClick != null) modifier.clickable(onClick = onClick) else modifier
    Surface(
        modifier = m,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(18.dp),
        shadowElevation = 1.dp,
        tonalElevation = 0.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.14f)),
    ) {
        Column(modifier = Modifier.padding(14.dp), content = content)
    }
}

@Composable
fun PSwitchRow(title: String, sub: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
            if (!sub.isNullOrBlank()) Text(sub, fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun PInfoRow(title: String, value: String, sub: String? = null, valueGreen: Boolean = false) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            if (!sub.isNullOrBlank()) Text(sub, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
        }
        Text(value, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (valueGreen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun PCodeBox(text: String, maxLines: Int = 20) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.32f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Text(text, modifier = Modifier.padding(10.dp), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

/** 顶部栏：Box 叠层布局保证中文标题严格居中，两侧按钮为独立胶囊样式，不被挤偏 */
@Composable
fun PTopBar(
    title: String,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Column(modifier = Modifier.fillMaxWidth().statusBarsPadding()) {
            Box(modifier = Modifier.fillMaxWidth().height(58.dp)) {
                Box(
                    modifier = Modifier.align(Alignment.Center).padding(horizontal = 86.dp).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(title, fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
                        if (!subtitle.isNullOrBlank()) {
                            Text(subtitle, fontSize = 10.5.sp, color = if (subtitle.contains("谨慎")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 1.dp))
                        }
                    }
                }
                Row(modifier = Modifier.align(Alignment.CenterStart).padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
                Row(modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), content = actions)
            }
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline.copy(alpha = 0.16f))
        }
    }
}

/** 顶栏右侧专用胶囊按钮（M3 Expressive filled trailing button 风格） */
@Composable
fun HeaderPill(text: String, icon: ImageVector? = null, primary: Boolean = true, onClick: () -> Unit) {
    val bg = if (primary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
    val fg = if (primary) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Surface(color = bg, shape = RoundedCornerShape(999.dp), onClick = onClick) {
        Row(modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = fg)
                Spacer(Modifier.width(4.dp))
            }
            Text(text, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
        }
    }
}

/** 底部导航：5 个目的地（M3 允许 3–5 个），并适配底部手势条区域，绝不遮挡 */
@Composable
fun PBottomNav(current: Int, onSelect: (Int) -> Unit) {
    val items = listOf(
        Triple("概览", Icons.Outlined.Home, 0),
        Triple("脚本", Icons.Outlined.PlayArrow, 1),
        Triple("抓包", Icons.Outlined.Search, 2),
        Triple("日志", Icons.Outlined.List, 3),
        Triple("设置", Icons.Outlined.Settings, 4),
    )
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline.copy(alpha = 0.16f))
            Row(modifier = Modifier.fillMaxWidth().height(66.dp).padding(horizontal = 4.dp, vertical = 5.dp)) {
                items.forEach { (label, icon, idx) ->
                    val active = current == idx
                    Column(
                        modifier = Modifier.weight(1f).clickable { onSelect(idx) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            modifier = Modifier.width(48.dp).height(28.dp).background(
                                if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                RoundedCornerShape(999.dp),
                            ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp), tint = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(label, fontSize = 11.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}

/** 网格按钮组（2 列或 3 列整齐排布，文字再长也不会撑歪相邻按钮） */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ButtonGrid(columns: Int = 2, buttons: List<GridBtnItem>) {
    val rows = buttons.chunked(columns)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                row.forEach { b ->
                    when (b.style) {
                        "filled" -> Button(
                            onClick = b.onClick, modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                            shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary),
                        ) { GridText(b) }
                        "tonal" -> FilledTonalButton(
                            onClick = b.onClick, modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                            shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer),
                        ) { GridText(b) }
                        else -> OutlinedButton(
                            onClick = b.onClick, modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                            shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.38f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                        ) { GridText(b) }
                    }
                }
                if (row.size < columns) repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun GridText(b: GridBtnItem) {
    Text(b.text, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
}

data class GridBtnItem(val text: String, val style: String = "outline", val onClick: () -> Unit)

@Composable
fun PButton(text: String, kind: String = "outline", modifier: Modifier = Modifier, onClick: () -> Unit) {
    val m = modifier.heightIn(min = 40.dp)
    val content: @Composable RowScope.() -> Unit = {
        Text(text, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
    when (kind) {
        "filled" -> Button(onClick = onClick, modifier = m, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary), content = content)
        "tonal" -> FilledTonalButton(onClick = onClick, modifier = m, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), colors = ButtonDefaults.filledTonalButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer), content = content)
        else -> OutlinedButton(onClick = onClick, modifier = m, shape = RoundedCornerShape(12.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.38f)), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface), content = content)
    }
}

@Composable
fun PChoiceRow(options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (label, value) ->
            val sel = selected == value
            Surface(
                modifier = Modifier.weight(1f).clickable { onPick(value) },
                shape = RoundedCornerShape(10.dp),
                color = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            ) {
                Text(label, fontSize = 11.5.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (sel) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
fun PLabel(text: String) {
    Text(text, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp, bottom = 5.dp))
}

/** 一键格式化 / 压缩 JSON 工具 */
fun formatJsonPretty(raw: String): String? = runCatching {
    val t = raw.trim()
    when {
        t.startsWith("{") -> JSONObject(t).toString(2)
        t.startsWith("[") -> JSONArray(t).toString(2)
        else -> null
    }
}.getOrNull()

fun formatJsonCompact(raw: String): String? = runCatching {
    val t = raw.trim()
    when {
        t.startsWith("{") -> JSONObject(t).toString()
        t.startsWith("[") -> JSONArray(t).toString()
        else -> null
    }
}.getOrNull()

/** JSON 参数输入框：自带 一键格式化 / 压缩 / 放大编辑 工具栏（独立一行，永不挤压标题） */
@Composable
fun JsonInputField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    context: android.content.Context,
    minLines: Int = 3,
) {
    var fullscreen by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
            listOf(
                "一键格式化" to {
                    val r = formatJsonPretty(value)
                    if (r != null) { onValueChange(r); android.widget.Toast.makeText(context, "已格式化 JSON", android.widget.Toast.LENGTH_SHORT).show() }
                    else android.widget.Toast.makeText(context, "JSON 格式有误，请先检查括号或引号", android.widget.Toast.LENGTH_SHORT).show()
                },
                "压缩" to {
                    val r = formatJsonCompact(value)
                    if (r != null) onValueChange(r) else android.widget.Toast.makeText(context, "JSON 格式有误", android.widget.Toast.LENGTH_SHORT).show()
                },
                "放大编辑" to { fullscreen = true },
            ).forEach { (labelTxt, fn) ->
                Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f), shape = RoundedCornerShape(8.dp), onClick = fn) {
                    Text(labelTxt, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
                }
            }
        }
        OutlinedTextField(
            value = value, onValueChange = onValueChange, modifier = Modifier.fillMaxWidth(),
            minLines = minLines, maxLines = 12,
            textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 17.sp),
            shape = RoundedCornerShape(12.dp),
        )
    }
    if (fullscreen) {
        Dialog(onDismissRequest = { fullscreen = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().padding(14.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(label, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { fullscreen = false }) { Text("完成", fontWeight = FontWeight.Bold) }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { formatJsonPretty(value)?.let { onValueChange(it) } }) { Text("格式化", fontSize = 12.sp) }
                        OutlinedButton(onClick = { formatJsonCompact(value)?.let { onValueChange(it) } }) { Text("压缩", fontSize = 12.sp) }
                    }
                    OutlinedTextField(
                        value = value, onValueChange = onValueChange, modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 10.dp),
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp),
                    )
                }
            }
        }
    }
}
