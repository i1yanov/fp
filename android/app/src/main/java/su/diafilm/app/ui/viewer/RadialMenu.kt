package su.diafilm.app.ui.viewer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import su.diafilm.app.ui.components.AutoSizeText
import su.diafilm.app.ui.theme.Dia
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

data class RadialItem(val id: String, val label: String, val icon: Painter, val enabled: Boolean = true)

/** Индекс «центральной» кнопки (закрыть меню). */
const val RADIAL_CENTER = -1

/** Единичный вектор положения пункта: 0-й пункт сверху, далее по часовой стрелке. Центр — (0,0). */
private fun radialPos(n: Int, i: Int): Offset {
    if (i == RADIAL_CENTER || n == 0) return Offset.Zero
    val a = Math.toRadians(-90.0 + 360.0 * i / n)
    return Offset(cos(a).toFloat(), sin(a).toFloat())
}

/**
 * Навигация крестовиной: из текущего пункта переходим к ближайшему пункту,
 * лежащему в направлении нажатой стрелки (dx, dy). Если в ту сторону ничего нет — остаёмся.
 */
fun radialMove(n: Int, current: Int, dx: Float, dy: Float): Int {
    val from = radialPos(n, current)
    var best = current
    var bestCost = Float.MAX_VALUE
    for (i in RADIAL_CENTER until n) {
        if (i == current) continue
        val d = radialPos(n, i) - from
        val along = d.x * dx + d.y * dy
        if (along <= 0.05f) continue
        val across = abs(d.x * dy - d.y * dx)
        val cost = along + across * 2.5f
        if (cost < bestCost) { bestCost = cost; best = i }
    }
    return best
}

/**
 * Круговое меню просмотрщика для пульта: пункты по кругу, «Закрыть» в центре.
 * Выбранный пункт увеличен, залит янтарём и обведён; его название крупно написано под кругом.
 */
@Composable
fun RadialMenu(
    items: List<RadialItem>,
    selected: Int,
    title: String,
    subtitle: String,
    closeIcon: Painter,
    onSelect: (Int) -> Unit,
    onActivate: (Int) -> Unit,
) {
    val label = if (selected == RADIAL_CENTER) "Закрыть меню" else items.getOrNull(selected)?.label.orEmpty()
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.75f)),
        contentAlignment = Alignment.Center,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
            val d: Dp = min(min(maxHeight * 0.58f, maxWidth * 0.85f), 400.dp)
            val itemSize = d * 0.24f
            val centerSize = d * 0.27f
            val radius = (d - itemSize) / 2

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                AutoSizeText(
                    title, style = MaterialTheme.typography.titleLarge, color = Dia.Cream,
                    maxLines = 2, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 640.dp),
                )
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = Dia.Muted)
                Spacer(Modifier.height(12.dp))

                Box(Modifier.size(d), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawCircle(
                            Dia.Amber.copy(alpha = 0.25f),
                            radius = radius.toPx(),
                            style = Stroke(width = 2.dp.toPx()),
                        )
                    }
                    items.forEachIndexed { i, item ->
                        val p = radialPos(items.size, i)
                        RadialButton(
                            icon = item.icon,
                            selected = i == selected,
                            enabled = item.enabled,
                            size = itemSize,
                            modifier = Modifier.offset(x = radius * p.x, y = radius * p.y),
                            onTap = { onSelect(i); onActivate(i) },
                        )
                    }
                    RadialButton(
                        icon = closeIcon,
                        selected = selected == RADIAL_CENTER,
                        enabled = true,
                        size = centerSize,
                        onTap = { onActivate(RADIAL_CENTER) },
                    )
                }

                Spacer(Modifier.height(14.dp))
                Text(label, style = MaterialTheme.typography.headlineSmall, color = Dia.Amber, textAlign = TextAlign.Center)
                Spacer(Modifier.height(4.dp))
                Text(
                    "◀ ▲ ▼ ▶ — выбор   ·   OK — выполнить   ·   Назад — закрыть",
                    style = MaterialTheme.typography.bodySmall, color = Dia.Muted, textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun RadialButton(
    icon: Painter,
    selected: Boolean,
    enabled: Boolean,
    size: Dp,
    modifier: Modifier = Modifier,
    onTap: () -> Unit,
) {
    val scale by animateFloatAsState(if (selected) 1.18f else 1f, tween(140), label = "radialScale")
    Box(
        modifier
            .size(size)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(if (selected) Dia.Amber else Dia.SurfaceHi, CircleShape)
            .border(if (selected) 4.dp else 1.dp, if (selected) Dia.Cream else Color(0xFF6B5843), CircleShape)
            .pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
        contentAlignment = Alignment.Center,
    ) {
        val tint = when {
            selected -> Dia.FilmBase
            enabled -> Dia.Cream
            else -> Dia.Muted.copy(alpha = 0.5f)
        }
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.42f))
    }
}
