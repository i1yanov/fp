package su.diafilm.app.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import su.diafilm.app.ui.theme.Dia
import kotlin.random.Random

/**
 * Индикатор загрузки: бесконечно прокручивающаяся лента диафильма —
 * пустые светлые кадры, перфорация, лёгкое мерцание и зерно, как в фильмоскопе.
 * Подпись (если есть) — под лентой, читаемым светлым шрифтом.
 *
 * @param progress если задан (0..1) — перфорация слева направо заполняется янтарём.
 */
@Composable
fun FilmLoader(
    modifier: Modifier = Modifier,
    caption: String? = null,
    progress: Float? = null,
    progressText: String? = null,
) {
    val transition = rememberInfiniteTransition(label = "film")
    val shift by transition.animateFloat(
        0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "shift",
    )
    val flicker by transition.animateFloat(
        initialValue = 1f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            keyframes {
                durationMillis = 1300
                1f at 0; 0.9f at 90; 1f at 180; 0.96f at 600; 0.88f at 660; 1f at 760
            },
            RepeatMode.Restart,
        ),
        label = "flicker",
    )

    Column(modifier.widthIn(max = 520.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().aspectRatio(2.6f)) {
            Canvas(Modifier.fillMaxSize()) { drawStrip(shift, flicker, progress) }
        }
        if (caption != null) {
            Spacer(Modifier.height(12.dp))
            AutoSizeText(
                caption,
                style = MaterialTheme.typography.titleMedium,
                color = Dia.Cream,
                maxLines = 2,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
        if (progressText != null) {
            Spacer(Modifier.height(4.dp))
            AutoSizeText(
                progressText,
                style = MaterialTheme.typography.bodyMedium,
                color = Dia.Muted,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Лента: основа, перфорация и кадры, сдвигающиеся влево на один кадр за цикл. */
private fun DrawScope.drawStrip(shift: Float, flicker: Float, progress: Float?) {
    val w = size.width
    val h = size.height
    val band = h * 0.17f
    drawRoundRect(Dia.FilmBase, cornerRadius = CornerRadius(h * 0.05f))

    val frameH = h - 2 * band
    val frameW = frameH * 1.33f
    val gap = frameH * 0.12f
    val step = frameW + gap
    val offset = -shift * step

    clipRect(0f, 0f, w, h) {
        // Перфорация: 4 отверстия на кадр
        val holeStep = step / 4
        val holeW = holeStep * 0.5f
        val holeH = band * 0.46f
        val fill = progress?.coerceIn(0f, 1f)
        var x = offset - step
        while (x < w + step) {
            for (row in 0..1) {
                val y = if (row == 0) (band - holeH) / 2 else h - band + (band - holeH) / 2
                val cx = x + (holeStep - holeW) / 2
                val color = if (fill != null && (cx + holeW / 2) / w <= fill) Dia.Amber else Color(0xFF0E0906)
                drawRoundRect(color, Offset(cx, y), Size(holeW, holeH), CornerRadius(holeW * 0.25f))
            }
            x += holeStep
        }

        // Кадры
        var fx = offset - step + gap / 2
        var index = 0
        while (fx < w + step) {
            drawRoundRect(
                brush = Brush.radialGradient(
                    listOf(Dia.Cream.copy(alpha = flicker), Dia.Sepia.copy(alpha = flicker), Color(0xFFA88A55)),
                    center = Offset(fx + frameW / 2, band + frameH / 2),
                    radius = frameW * 0.75f,
                ),
                topLeft = Offset(fx, band),
                size = Size(frameW, frameH),
                cornerRadius = CornerRadius(frameH * 0.06f),
            )
            drawGrain(fx, band, frameW, frameH, seed = index * 31 + (shift * 10).toInt())
            fx += step
            index++
        }
    }
    // Мягкое затемнение краёв ленты — будто она уходит в фильмоскоп
    drawRect(Brush.horizontalGradient(listOf(Dia.Bg, Color.Transparent), 0f, w * 0.12f))
    drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Dia.Bg), w * 0.88f, w))
}

private fun DrawScope.drawGrain(x: Float, y: Float, fw: Float, fh: Float, seed: Int) {
    val rnd = Random(seed)
    repeat(14) {
        drawCircle(
            Dia.Ink.copy(alpha = rnd.nextFloat() * 0.22f),
            radius = rnd.nextFloat() * 1.6f + 0.4f,
            center = Offset(x + rnd.nextFloat() * fw, y + rnd.nextFloat() * fh),
        )
    }
    if (rnd.nextFloat() < 0.35f) {
        val sx = x + rnd.nextFloat() * fw
        drawLine(Dia.Ink.copy(alpha = 0.15f), Offset(sx, y), Offset(sx + rnd.nextFloat() * 4 - 2, y + fh), strokeWidth = 1f)
    }
}

/** Полноэкранный вариант. */
@Composable
fun FullScreenLoader(caption: String? = null, progress: Float? = null, progressText: String? = null) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        FilmLoader(Modifier.fillMaxWidth(0.85f), caption, progress, progressText)
    }
}
