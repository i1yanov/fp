package su.diafilm.app.ui.saved

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import su.diafilm.app.data.Graph
import su.diafilm.app.data.SavedFilm
import su.diafilm.app.ui.components.AutoSizeText
import su.diafilm.app.ui.components.FilmCard
import su.diafilm.app.data.SiteParser
import su.diafilm.app.ui.theme.Dia
import java.util.Locale

@Composable
fun SavedScreen(onBack: () -> Unit, onOpen: (SavedFilm) -> Unit) {
    val items by Graph.saved.items.collectAsStateWithLifecycle()
    val downloads by Graph.saved.downloads.collectAsStateWithLifecycle()
    val ai by Graph.ai.state.collectAsStateWithLifecycle()
    var toDelete by remember { mutableStateOf<SavedFilm?>(null) }
    val totalSize = items.sumOf { it.sizeBytes + (it.ai?.sizeBytes ?: 0) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад") }
            Column(Modifier.weight(1f)) {
                Text("Сохранённое", style = MaterialTheme.typography.titleLarge, color = Dia.Cream)
                Text(
                    "${items.size} шт. · ${formatSize(totalSize)} в памяти устройства",
                    style = MaterialTheme.typography.bodyMedium, color = Dia.Muted,
                )
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(if (Graph.isTv) 190.dp else 145.dp),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            // Текущие загрузки
            items(downloads.values.toList(), key = { "dl${it.id}" }, span = { GridItemSpan(maxLineSpan) }) { p ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Dia.Surface, RoundedCornerShape(8.dp))
                        .padding(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AutoSizeText(SiteParser.cleanTitle(p.title), style = MaterialTheme.typography.titleSmall, color = Dia.Cream, maxLines = 2, modifier = Modifier.weight(1f))
                        if (p.error != null) {
                            TextButton(onClick = { Graph.saved.dismissError(p.id) }) { Text("Скрыть") }
                        } else {
                            TextButton(onClick = { Graph.saved.cancel(p.id) }) { Text("Отменить") }
                        }
                    }
                    if (p.error != null) {
                        Text("Ошибка: ${p.error}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    } else {
                        LinearProgressIndicator(
                            progress = { if (p.total > 0) p.done.toFloat() / p.total else 0f },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )
                        Text("кадр ${p.done} из ${p.total}", color = Dia.Muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // Улучшение через AI на домашнем сервере
            if (ai.offline != null && ai.jobs.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "Домашний сервер: ${ai.offline}. Попробую ещё раз автоматически.",
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            items(ai.jobs, key = { "ai${it.id}" }, span = { GridItemSpan(maxLineSpan) }) { j ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(Dia.Surface, RoundedCornerShape(8.dp))
                        .padding(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            AutoSizeText(SiteParser.cleanTitle(j.title), style = MaterialTheme.typography.titleSmall, color = Dia.Cream, maxLines = 2)
                            Text(
                                if (j.stage == "error") "AI: ошибка — ${j.error}" else "AI: " + su.diafilm.app.ui.viewer.aiStageText(j),
                                color = if (j.stage == "error") MaterialTheme.colorScheme.error else Dia.Muted,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        if (j.stage == "error") TextButton(onClick = { Graph.ai.start(j.id) }) { Text("Повторить") }
                        TextButton(onClick = { Graph.ai.cancel(j.id) }) { Text("Отменить") }
                    }
                    if (j.stage != "error" && j.total > 0 && j.stage != "waiting" && j.stage != "queued") {
                        LinearProgressIndicator(
                            progress = { j.done.toFloat() / j.total },
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )
                    }
                }
            }

            if (items.isEmpty() && downloads.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.padding(24.dp)) {
                        Text("Здесь пока пусто", style = MaterialTheme.typography.titleMedium, color = Dia.Amber)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Откройте диафильм и нажмите «Сохранить» (значок со стрелкой вниз) — " +
                                "он появится здесь и будет доступен без интернета.",
                            color = Dia.Muted,
                        )
                    }
                }
            }

            items(items, key = { it.id }) { s ->
                FilmCard(
                    title = SiteParser.cleanTitle(s.title),
                    thumb = Graph.saved.frameFiles(s).firstOrNull(),
                    subtitle = listOfNotNull(s.year?.let { "$it г." }, "${s.frames.size} кадр.", formatSize(s.sizeBytes + (s.ai?.sizeBytes ?: 0)))
                        .joinToString(" · "),
                    badge = if (s.ai != null) "офлайн · AI" else "офлайн",
                    onLongClick = { toDelete = s },
                    onClick = { onOpen(s) },
                )
            }
            if (items.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "Удалить: долгое нажатие на карточку или кнопка корзины в просмотрщике",
                        color = Dia.Muted, style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }

    toDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Удалить «${SiteParser.cleanTitle(s.title)}»?") },
            text = {
                Text(
                    if (s.ai != null) "Можно удалить весь фильм (освободится ${formatSize(s.sizeBytes + s.ai.sizeBytes)}) " +
                        "или только AI-версию (${formatSize(s.ai.sizeBytes)}), оставив оригинал."
                    else "Освободится ${formatSize(s.sizeBytes)}."
                )
            },
            confirmButton = {
                Row {
                    if (s.ai != null) TextButton(onClick = { Graph.saved.removeAi(s.id); toDelete = null }) { Text("Только AI") }
                    TextButton(onClick = { Graph.ai.cancel(s.id); Graph.saved.delete(s.id); toDelete = null }) { Text("Удалить всё") }
                }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Отмена") } },
        )
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale("ru"), "%.1f ГБ", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> String.format(Locale("ru"), "%.1f МБ", bytes / 1024.0 / 1024)
    else -> "${bytes / 1024} КБ"
}
