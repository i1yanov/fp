package su.diafilm.app.ui.components

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp

/**
 * Текст, который переносится только по словам.
 * Если слово не помещается в ширину или текст не влезает в [maxLines] —
 * шрифт плавно уменьшается (до [minFontSize]). Пока размер подбирается, текст не рисуется,
 * поэтому «прыжков» не видно.
 */
@Composable
fun AutoSizeText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    maxLines: Int = 2,
    minLines: Int = 1,
    minFontSize: TextUnit = 10.sp,
    textAlign: TextAlign? = null,
) {
    val base = if (style.fontSize.isSpecified) style.fontSize else 14.sp
    var size by remember(text, style, maxLines) { mutableStateOf(base) }
    var ready by remember(text, style, maxLines) { mutableStateOf(false) }
    val finalColor = when {
        color != Color.Unspecified -> color
        style.color != Color.Unspecified -> style.color
        else -> LocalContentColor.current
    }
    Text(
        text = text,
        color = finalColor,
        style = style.copy(
            fontSize = size,
            lineHeight = size * 1.22f,
            hyphens = Hyphens.None,
            lineBreak = LineBreak.Heading,
        ),
        maxLines = maxLines,
        minLines = minLines,
        overflow = if (ready) TextOverflow.Ellipsis else TextOverflow.Clip,
        textAlign = textAlign,
        softWrap = true,
        onTextLayout = { r ->
            if (!ready) {
                val bad = r.didOverflowHeight || r.didOverflowWidth || breaksInsideWord(r, text)
                if (bad && size.value > minFontSize.value) size = (size.value * 0.9f).coerceAtLeast(minFontSize.value).sp
                else ready = true
            }
        },
        modifier = modifier.drawWithContent { if (ready) drawContent() },
    )
}

private const val BREAKABLE = "-–—/"

/** Есть ли перенос строки посреди слова. */
private fun breaksInsideWord(r: TextLayoutResult, text: String): Boolean {
    for (i in 0 until r.lineCount - 1) {
        val end = r.getLineEnd(i)
        if (end <= 0 || end >= text.length) continue
        val prev = text[end - 1]
        val next = text[end]
        if (!prev.isWhitespace() && !next.isWhitespace() && prev !in BREAKABLE) return true
    }
    return false
}
