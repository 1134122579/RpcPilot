package io.github.rpcpilot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 轻量 JSON 语法高亮（无第三方依赖，风格类似常见 JSON 美化插件）：
 * 键名绿、字符串橙、数字蓝、布尔/null 紫、括号标点灰。
 */
fun highlightJson(text: String, dark: Boolean): AnnotatedString {
    val keyColor = if (dark) Color(0xFF7FD4A2) else Color(0xFF006B45)
    val strColor = if (dark) Color(0xFFF0B86E) else Color(0xFFA4570A)
    val numColor = if (dark) Color(0xFF82B8FF) else Color(0xFF0B57D0)
    val litColor = if (dark) Color(0xFFC9A6FF) else Color(0xFF7A3EBB)
    val puncColor = if (dark) Color(0xFF8E97A3) else Color(0xFF6B7280)
    val plainColor = if (dark) Color(0xFFE6E8EB) else Color(0xFF1F2328)
    return buildAnnotatedString {
        val s = text
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> {
                    val start = i
                    i++
                    while (i < s.length) {
                        if (s[i] == '\\') { i += 2; continue }
                        if (s[i] == '"') { i++; break }
                        i++
                    }
                    if (i > s.length) i = s.length
                    val token = s.substring(start, i)
                    var j = i
                    while (j < s.length && s[j] == ' ') j++
                    val isKey = j < s.length && s[j] == ':'
                    withStyle(SpanStyle(color = if (isKey) keyColor else strColor, fontWeight = if (isKey) FontWeight.SemiBold else FontWeight.Normal)) { append(token) }
                }
                c == '-' || c.isDigit() -> {
                    val start = i
                    i++
                    while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) i++
                    withStyle(SpanStyle(color = numColor)) { append(s.substring(start, i)) }
                }
                c.isLetter() -> {
                    val start = i
                    i++
                    while (i < s.length && s[i].isLetter()) i++
                    val tok = s.substring(start, i)
                    val isLit = tok == "true" || tok == "false" || tok == "null"
                    withStyle(SpanStyle(color = if (isLit) litColor else plainColor, fontWeight = if (isLit) FontWeight.Medium else FontWeight.Normal)) { append(tok) }
                }
                c == '{' || c == '}' || c == '[' || c == ']' || c == ':' || c == ',' -> {
                    withStyle(SpanStyle(color = puncColor, fontWeight = FontWeight.Medium)) { append(c.toString()) }
                    i++
                }
                else -> {
                    withStyle(SpanStyle(color = plainColor)) { append(c.toString()) }
                    i++
                }
            }
        }
    }
}

/**
 * 美化后的 JSON 展示框：
 * - 自动美化并展开嵌套 JSON（resultData 等）；
 * - 语法高亮 + 行号（可选）+ 等宽字体 + 可选中复制；
 * - compact=true 时压成紧凑单行；
 * - maxLines 不为空时用于列表内预览（超出省略）。
 */
@Composable
fun PrettyJsonBox(
    raw: String?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    showLineNumbers: Boolean = true,
    maxLines: Int? = null,
) {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.4f
    val formatted = remember(raw, compact) {
        when {
            raw.isNullOrBlank() -> "(空)"
            compact -> tryCompactJson(raw) ?: raw
            else -> deepPrettyJson(raw)
        }
    }
    val annotated = remember(formatted, dark, showLineNumbers) {
        if (!showLineNumbers) highlightJson(formatted, dark)
        else buildAnnotatedString {
            val lines = formatted.split('\n')
            val w = lines.size.toString().length.coerceAtLeast(2)
            val gutter = if (dark) Color(0xFF5D6672) else Color(0xFF9AA1AC)
            lines.forEachIndexed { idx, line ->
                withStyle(SpanStyle(color = gutter, fontFamily = FontFamily.Monospace)) {
                    append((idx + 1).toString().padStart(w, ' '))
                    append(" │ ")
                }
                append(highlightJson(line, dark))
                if (idx < lines.lastIndex) append("\n")
            }
        }
    }
    val bg = if (dark) Color(0xFF14181D) else Color(0xFFF4F6F8)
    Surface(color = bg, shape = RoundedCornerShape(12.dp), modifier = modifier.fillMaxWidth()) {
        Box(modifier = Modifier.padding(10.dp)) {
            if (maxLines != null) {
                Text(
                    annotated, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 17.sp,
                    maxLines = maxLines, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                )
            } else {
                SelectionContainer {
                    Text(
                        annotated, fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 18.sp,
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}
