package su.diafilm.app.ui.category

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import su.diafilm.app.data.Category
import su.diafilm.app.data.Film
import su.diafilm.app.data.Graph
import su.diafilm.app.ui.components.AutoSizeText
import su.diafilm.app.ui.components.DiceIcon
import su.diafilm.app.ui.components.ErrorBox
import su.diafilm.app.ui.components.FilmCard
import su.diafilm.app.ui.components.FilmLoader
import su.diafilm.app.ui.components.FullScreenLoader
import su.diafilm.app.ui.components.dfClickable
import su.diafilm.app.ui.components.filmSubtitle
import su.diafilm.app.ui.theme.Dia

@Composable
fun CategoryScreen(category: Category, onBack: () -> Unit, onOpen: (Film) -> Unit) {
    val vm: CategoryViewModel = viewModel(key = category.slug) { CategoryViewModel(category) }
    val index by vm.index.collectAsStateWithLifecycle()
    val years by vm.years.collectAsStateWithLifecycle()

    LaunchedEffect(vm.message) {
        if (vm.message != null) { delay(3000); vm.message = null }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(vm, onBack, onOpen)

        if (vm.searchOpen) SearchResults(vm, onOpen) else BrowseContent(vm, category, index, years, onOpen)
    }
}

@Composable
private fun BrowseContent(
    vm: CategoryViewModel,
    category: Category,
    index: su.diafilm.app.data.CatalogRepository.IndexState,
    years: su.diafilm.app.data.YearIndex.State,
    onOpen: (Film) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {

        // Сортировка
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(SortMode.entries) { s ->
                DfChip(s.label, selected = vm.sort == s) { vm.setSortMode(s) }
            }
        }
        // Вид рубрикатора (для сортировки по дате добавления)
        if (!vm.sort.byYear) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Rubric.entries.forEach { r ->
                    DfChip(r.label, selected = vm.rubric == r, small = true) { vm.setRubricMode(r) }
                }
            }
        } else Spacer(Modifier.height(6.dp))

        // Статус фоновой индексации
        if (index.syncing && !index.complete && index.totalPages > 0 && vm.blocker == null) {
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(
                    "Составляем каталог: ${index.loadedPages} из ${index.totalPages} стр. — после этого заработают буквы, годы и мгновенный поиск",
                    style = MaterialTheme.typography.bodySmall, color = Dia.Muted,
                )
                LinearProgressIndicator(
                    progress = { index.loadedPages.toFloat() / index.totalPages },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                )
            }
        }

        // Рубрикатор
        if (vm.chips.isNotEmpty()) RubricRow(vm)

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                vm.blocker == Blocker.NeedIndex -> {
                    if (index.error != null && !index.syncing) {
                        ErrorBox("Каталог не загрузился: ${index.error}") { vm.retry() }
                    } else {
                        FullScreenLoader(
                            caption = "Составляем каталог «${category.title}»",
                            progress = if (index.totalPages > 0) index.loadedPages.toFloat() / index.totalPages else null,
                            progressText = if (index.totalPages > 0) "страница ${index.loadedPages} из ${index.totalPages}" else null,
                        )
                    }
                }
                vm.blocker == Blocker.NeedYears -> {
                    if (years.error != null && !years.building) {
                        ErrorBox(years.error!!) { vm.buildYears() }
                    } else {
                        FullScreenLoader(
                            caption = "Загружаем «Базу диафильмов» с годами выпуска (один раз)",
                        )
                    }
                }
                vm.error != null -> ErrorBox(vm.error!!) { vm.retry() }
                vm.loading && vm.items.isEmpty() -> FullScreenLoader(caption = "Листаем каталог…")
                else -> FilmGrid(vm, onOpen)
            }
            vm.message?.let {
                Text(
                    it,
                    color = Dia.Cream,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp)
                        .background(Dia.Red, RoundedCornerShape(8.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun TopBar(vm: CategoryViewModel, onBack: () -> Unit, onOpen: (Film) -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    val searchFocus = remember { FocusRequester() }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { if (vm.searchOpen) vm.openSearch(false) else onBack() }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
        }
        if (vm.searchOpen) {
            OutlinedTextField(
                value = vm.query,
                onValueChange = vm::onQuery,
                placeholder = { Text("Название диафильма") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                modifier = Modifier.weight(1f).focusRequester(searchFocus),
            )
            LaunchedEffect(Unit) { runCatching { searchFocus.requestFocus() } }
            IconButton(onClick = { vm.openSearch(false) }) { Icon(Icons.Filled.Close, contentDescription = "Закрыть поиск") }
        } else {
            AutoSizeText(
                vm.category.title,
                style = MaterialTheme.typography.titleLarge,
                color = Dia.Cream,
                maxLines = 2,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
            IconButton(onClick = { vm.openSearch(true) }) { Icon(Icons.Filled.Search, contentDescription = "Поиск") }
            Button(
                onClick = { vm.random(onOpen) },
                colors = ButtonDefaults.buttonColors(containerColor = Dia.Red, contentColor = Dia.Cream),
                modifier = Modifier.padding(end = 8.dp),
            ) {
                if (vm.randomBusy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Dia.Cream)
                else DiceIcon(Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Случайный")
            }
        }
    }
}

@Composable
private fun RubricRow(vm: CategoryViewModel) {
    val state = rememberLazyListState()
    val selIndex = vm.chips.indexOfFirst { it.key == vm.selected }
    LaunchedEffect(vm.chips, selIndex) {
        if (selIndex >= 0) state.animateScrollToItem((selIndex - 2).coerceAtLeast(0))
    }
    LazyRow(
        state = state,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(vm.chips, key = { it.key }) { c ->
            DfChip(
                label = c.label,
                count = c.count,
                selected = c.key == vm.selected,
                small = true,
            ) { vm.select(c.key) }
        }
    }
}

@Composable
private fun FilmGrid(vm: CategoryViewModel, onOpen: (Film) -> Unit) {
    val gridState = rememberLazyGridState()
    LaunchedEffect(vm.selected, vm.sort, vm.rubric) { gridState.scrollToItem(0) }
    val idx = vm.chips.indexOfFirst { it.key == vm.selected }
    Box {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Adaptive(if (Graph.isTv) 190.dp else 145.dp),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(vm.items, key = { it.id }) { f ->
                FilmCard(
                    title = f.title,
                    thumb = f.thumb,
                    subtitle = filmSubtitle(vm.subtitleYear(f), f.added),
                    onClick = { onOpen(f) },
                )
            }
            if (vm.items.isEmpty() && !vm.loading) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("Здесь пока пусто", color = Dia.Muted, modifier = Modifier.padding(24.dp))
                }
            }
            if (vm.chips.size > 1) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        OutlinedButton(onClick = { vm.step(-1) }, enabled = idx > 0) { Text("← Назад") }
                        OutlinedButton(onClick = { vm.step(1) }, enabled = idx in 0 until vm.chips.lastIndex) { Text("Дальше →") }
                    }
                }
            }
        }
        if (vm.loading && vm.items.isNotEmpty()) {
            LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
        }
    }
}

@Composable
private fun SearchResults(vm: CategoryViewModel, onOpen: (Film) -> Unit) {
    val index by vm.index.collectAsStateWithLifecycle()
    val results = vm.results
    Column(Modifier.fillMaxSize()) {
        Text(
            if (index.complete) "Поиск по каталогу категории" else "Каталог ещё составляется — ищем на сайте",
            style = MaterialTheme.typography.labelSmall, color = Dia.Muted,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        when {
            vm.searching -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                FilmLoader(Modifier.fillMaxWidth(0.6f), caption = "Ищем «${vm.query}»")
            }
            vm.searchError != null -> ErrorBox(vm.searchError!!) { vm.onQuery(vm.query) }
            results == null -> Text(
                "Введите хотя бы ${if (index.complete) 2 else 3} буквы названия",
                color = Dia.Muted, modifier = Modifier.padding(16.dp),
            )
            results.isEmpty() -> Text("Ничего не найдено", color = Dia.Muted, modifier = Modifier.padding(16.dp))
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(if (Graph.isTv) 190.dp else 145.dp),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("Найдено: ${results.size}", color = Dia.Muted)
                }
                items(results, key = { it.id }) { f ->
                    FilmCard(f.title, f.thumb, filmSubtitle(vm.subtitleYear(f), f.added), onClick = { onOpen(f) })
                }
            }
        }
    }
}

/** Чип с хорошо заметным фокусом для пульта. */
@Composable
fun DfChip(label: String, selected: Boolean, count: Int? = null, small: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Row(
        Modifier
            .dfClickable(shape = shape, onClick = onClick)
            .background(if (selected) Dia.Amber else Dia.SurfaceHi, shape)
            .padding(horizontal = if (small) 12.dp else 16.dp, vertical = if (small) 6.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val color = if (selected) Dia.FilmBase else Dia.Cream
        Text(label, color = color, style = if (small) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall)
        if (count != null) {
            Spacer(Modifier.width(4.dp))
            Text("$count", color = color.copy(alpha = 0.6f), style = MaterialTheme.typography.labelSmall)
        }
    }
}
