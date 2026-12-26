package su.diafilm.app.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import su.diafilm.app.R
import su.diafilm.app.data.Categories
import su.diafilm.app.data.Category
import su.diafilm.app.data.Graph
import su.diafilm.app.ui.components.AutoSizeText
import su.diafilm.app.ui.components.dfClickable
import su.diafilm.app.ui.theme.Dia

@Composable
fun HomeScreen(onCategory: (Category) -> Unit, onSaved: () -> Unit, onSettings: () -> Unit) {
    val aiState by Graph.ai.state.collectAsStateWithLifecycle()
    val counts by Graph.catalog.counts.collectAsStateWithLifecycle()
    val saved by Graph.saved.items.collectAsStateWithLifecycle()
    val downloads by Graph.saved.downloads.collectAsStateWithLifecycle()
    val blockedUntil by su.diafilm.app.data.Http.blockedUntil.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { if (!su.diafilm.app.data.Http.isBlocked()) Graph.catalog.refreshCounts() }
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (Graph.isTv) runCatching { firstFocus.requestFocus() } }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (Graph.isTv) 240.dp else 160.dp),
        contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) { Header() }
        if (blockedUntil > System.currentTimeMillis()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    "Сайт временно ограничил доступ с вашего адреса. Приложение сделает паузу до " +
                        java.text.SimpleDateFormat("HH:mm", java.util.Locale("ru")).format(java.util.Date(blockedUntil)) +
                        ", чтобы не продлевать ограничение. «Сохранённое» работает без сети.",
                    color = Dia.Cream,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Dia.Red.copy(alpha = 0.85f), RoundedCornerShape(8.dp))
                        .padding(12.dp),
                )
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            val active = downloads.values.count { it.error == null }
            FrameTile(
                title = "Сохранённое",
                subtitle = buildString {
                    append(savedCountText(saved.size))
                    if (active > 0) append(" · загружается $active")
                    val aiJobs = aiState.jobs.count { it.stage != "error" }
                    if (aiJobs > 0) append(" · улучшается через AI: $aiJobs")
                },
                icon = painterResource(R.drawable.ic_saved),
                accent = Dia.Red,
                modifier = Modifier.focusRequester(firstFocus),
                onClick = onSaved,
            )
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            FrameTile(
                title = "Настройки",
                subtitle = Graph.prefs.aiServer.ifEmpty { "домашний сервер для улучшения через AI не указан" }.let {
                    if (Graph.prefs.aiServer.isEmpty()) it else "домашний сервер: $it"
                },
                icon = painterResource(R.drawable.ic_ai),
                accent = Dia.Amber,
                onClick = onSettings,
            )
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Text(
                "Диафильмы",
                style = MaterialTheme.typography.titleLarge,
                color = Dia.Amber,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        items(Categories.all, key = { it.slug }) { cat ->
            FrameTile(
                title = cat.title,
                subtitle = "${counts[cat.slug] ?: cat.count} шт.",
                icon = painterResource(R.drawable.ic_film),
                accent = Dia.Amber,
                onClick = { onCategory(cat) },
            )
        }
    }
}

@Composable
private fun Header() {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
        // adaptive-icon нельзя отрисовать через painterResource — собираем из слоёв
        Box(Modifier.size(56.dp).background(Color(0xFF8E1B16), RoundedCornerShape(14.dp))) {
            Image(
                painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text("Диафильмы", style = MaterialTheme.typography.headlineMedium, color = Dia.Cream)
            Text("по материалам diafilmy.su · версия ${su.diafilm.app.BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodyMedium, color = Dia.Muted)
        }
    }
}

/** Плитка в виде кадра плёнки с перфорацией. */
@Composable
fun FrameTile(
    title: String,
    subtitle: String,
    icon: Painter,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .fillMaxWidth()
            .height(if (Graph.isTv) 130.dp else 112.dp)
            .dfClickable(onClick = onClick)
            .background(Dia.FilmBase),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val band = 14.dp.toPx()
            val hole = Size(9.dp.toPx(), 6.dp.toPx())
            val step = 18.dp.toPx()
            var x = 6.dp.toPx()
            while (x < size.width) {
                drawRoundRect(Color(0xFF0E0906), Offset(x, (band - hole.height) / 2), hole, CornerRadius(2f))
                drawRoundRect(Color(0xFF0E0906), Offset(x, size.height - band + (band - hole.height) / 2), hole, CornerRadius(2f))
                x += step
            }
        }
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 14.dp)
                .background(Dia.SurfaceHi, RoundedCornerShape(4.dp))
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(30.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                AutoSizeText(title, style = MaterialTheme.typography.titleMedium, color = Dia.Cream, maxLines = 2)
                AutoSizeText(subtitle, style = MaterialTheme.typography.bodySmall, color = Dia.Muted, maxLines = 2)
            }
        }
    }
}

private fun savedCountText(n: Int): String {
    if (n == 0) return "пока пусто — сохраняйте диафильмы для просмотра без интернета"
    val m10 = n % 10
    val m100 = n % 100
    val word = when {
        m10 == 1 && m100 != 11 -> "диафильм"
        m10 in 2..4 && m100 !in 12..14 -> "диафильма"
        else -> "диафильмов"
    }
    return "$n $word"
}
