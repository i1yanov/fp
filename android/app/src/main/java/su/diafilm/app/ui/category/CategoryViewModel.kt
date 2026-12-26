package su.diafilm.app.ui.category

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import su.diafilm.app.data.CatalogRepository
import su.diafilm.app.data.Category
import su.diafilm.app.data.Film
import su.diafilm.app.data.Graph
import java.text.Collator
import java.util.Locale

enum class SortMode(val label: String) {
    NEW("Сначала новые"), OLD("Сначала старые"), YEAR_DESC("Год выпуска ↓"), YEAR_ASC("Год выпуска ↑");
    val byYear get() = this == YEAR_DESC || this == YEAR_ASC
}

enum class Rubric(val label: String) { PAGES("По страницам"), LETTERS("По буквам") }

data class Chip(val key: String, val label: String, val count: Int? = null)

sealed interface Blocker {
    /** Нужен полный каталог категории (идёт фоновая индексация). */
    data object NeedIndex : Blocker
    /** Нужен указатель годов выпуска (одноразовая загрузка). */
    data object NeedYears : Blocker
}

class CategoryViewModel(val category: Category) : ViewModel() {
    private val repo = Graph.catalog
    private val yearIndex = Graph.years
    private val prefs = Graph.prefs

    val index = repo.state(category.slug)
    val years = yearIndex.state

    var sort by mutableStateOf(prefs.sort(category.slug)?.let { runCatching { SortMode.valueOf(it) }.getOrNull() } ?: SortMode.NEW)
        private set
    var rubric by mutableStateOf(prefs.rubric(category.slug)?.let { runCatching { Rubric.valueOf(it) }.getOrNull() } ?: Rubric.PAGES)
        private set
    var chips by mutableStateOf(emptyList<Chip>()); private set
    var selected by mutableStateOf<String?>(null); private set
    var items by mutableStateOf(emptyList<Film>()); private set
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var blocker by mutableStateOf<Blocker?>(null); private set

    // Поиск
    var searchOpen by mutableStateOf(false); private set
    var query by mutableStateOf(""); private set
    var results by mutableStateOf<List<Film>?>(null); private set
    var searching by mutableStateOf(false); private set
    var searchError by mutableStateOf<String?>(null); private set

    var randomBusy by mutableStateOf(false); private set
    var message by mutableStateOf<String?>(null)

    private var job: Job? = null
    private var searchJob: Job? = null
    private val collator = Collator.getInstance(Locale("ru")).apply { strength = Collator.PRIMARY }

    init {
        repo.sync(category)
        viewModelScope.launch {
            combine(index, years) { idx, y -> idx.complete to yearsReady(y) }
                .distinctUntilChanged()
                .collect { rebuild(keepSelection = true) }
        }
    }

    private fun yearsReady(y: su.diafilm.app.data.YearIndex.State) =
        y.complete || (!y.building && y.total > 0 && y.done == y.total)

    fun setSortMode(s: SortMode) {
        if (s == sort) return
        sort = s
        prefs.setSort(category.slug, s.name)
        rebuild(keepSelection = false)
    }

    fun setRubricMode(r: Rubric) {
        if (r == rubric) return
        rubric = r
        prefs.setRubric(category.slug, r.name)
        rebuild(keepSelection = false)
    }

    fun select(key: String) {
        if (key == selected && items.isNotEmpty()) return
        selected = key
        load()
    }

    fun step(delta: Int) {
        val i = chips.indexOfFirst { it.key == selected }
        chips.getOrNull(i + delta)?.let { select(it.key) }
    }

    fun retry() {
        su.diafilm.app.data.Http.clearBlock() // ручная проверка: один запрос
        if (index.value.error != null) repo.sync(category, force = true)
        rebuild(keepSelection = true)
    }

    fun buildYears() {
        su.diafilm.app.data.Http.clearBlock()
        yearIndex.build()
    }

    private fun rebuild(keepSelection: Boolean) {
        job?.cancel()
        job = viewModelScope.launch {
            error = null
            val st = index.value
            val newChips: List<Chip> = try {
                when {
                    sort.byYear && !st.complete -> { blocker = Blocker.NeedIndex; emptyList() }
                    sort.byYear && !yearsReady(years.value) -> {
                        blocker = Blocker.NeedYears
                        yearIndex.build()
                        emptyList()
                    }
                    sort.byYear -> { blocker = null; withContext(Dispatchers.Default) { yearChips(st.films) } }
                    rubric == Rubric.LETTERS && !st.complete -> { blocker = Blocker.NeedIndex; emptyList() }
                    rubric == Rubric.LETTERS -> { blocker = null; withContext(Dispatchers.Default) { letterChips(st.films) } }
                    else -> {
                        blocker = null
                        val total = if (st.complete) (st.films.size + PAGE - 1) / PAGE else {
                            loading = true
                            repo.remoteTotal(category)
                        }
                        (1..maxOf(total, 1)).map { Chip(it.toString(), it.toString()) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loading = false
                error = e.message ?: "Нет соединения с сайтом"
                return@launch
            }
            chips = newChips
            if (newChips.isEmpty()) { items = emptyList(); loading = false; return@launch }
            selected = if (keepSelection && newChips.any { it.key == selected }) selected else newChips.first().key
            loadNow()
        }
    }

    private fun load() {
        job?.cancel()
        job = viewModelScope.launch { loadNow() }
    }

    private suspend fun loadNow() {
        val key = selected ?: return
        val st = index.value
        error = null
        try {
            items = when {
                sort.byYear -> withContext(Dispatchers.Default) {
                    st.films.filter { yearKey(it) == key }.sortedWith(compareBy(collator) { it.title })
                }
                rubric == Rubric.LETTERS -> withContext(Dispatchers.Default) {
                    st.films.filter { letterOf(it.title) == key }.sortedWith(compareBy(collator) { it.title })
                }
                st.complete -> {
                    val p = key.toInt()
                    val list = if (sort == SortMode.OLD) st.films.asReversed() else st.films
                    list.subList(((p - 1) * PAGE).coerceAtMost(list.size), (p * PAGE).coerceAtMost(list.size)).toList()
                }
                else -> {
                    loading = true
                    val p = key.toInt()
                    val total = repo.remoteTotal(category)
                    val sitePage = if (sort == SortMode.OLD) (total - p + 1).coerceAtLeast(1) else p
                    val films = repo.remotePage(category, sitePage).films
                    if (sort == SortMode.OLD) films.reversed() else films
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Нет соединения с сайтом"
        } finally {
            loading = false
        }
    }

    // ---------- Рубрикаторы ----------

    private fun letterChips(films: List<Film>): List<Chip> {
        val counts = films.groupingBy { letterOf(it.title) }.eachCount()
        return counts.keys.sortedWith(compareBy<String>({ letterRank(it) }, { it })).map { Chip(it, it, counts[it]) }
    }

    private fun yearKey(f: Film): String = yearIndex.yearOf(f.id, f.title)?.toString() ?: NO_YEAR

    private fun yearChips(films: List<Film>): List<Chip> {
        val counts = films.groupingBy { yearKey(it) }.eachCount()
        val years = counts.keys.filter { it != NO_YEAR }.sortedBy { it.toInt() }
        val ordered = if (sort == SortMode.YEAR_DESC) years.reversed() else years
        return ordered.map { Chip(it, it, counts[it]) } +
            listOfNotNull(counts[NO_YEAR]?.let { Chip(NO_YEAR, "Без года", it) })
    }

    // ---------- Поиск ----------

    fun openSearch(open: Boolean) {
        searchOpen = open
        if (!open) { query = ""; results = null; searchJob?.cancel(); searching = false }
    }

    fun onQuery(q: String) {
        query = q
        searchJob?.cancel()
        val local = index.value.complete
        if (CatalogRepository.normalize(q).length < (if (local) 2 else 3)) { results = null; searching = false; return }
        searchJob = viewModelScope.launch {
            delay(if (local) 150 else 700)
            searching = true
            searchError = null
            try {
                results = repo.search(category, q)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                searchError = e.message ?: "Ошибка поиска"
            } finally {
                searching = false
            }
        }
    }

    // ---------- Случайный ----------

    fun random(onFound: (Film) -> Unit) {
        if (randomBusy) return
        viewModelScope.launch {
            randomBusy = true
            try {
                val f = repo.random(category)
                if (f != null) onFound(f) else message = "Не удалось выбрать диафильм"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "Нет соединения: ${e.message}"
            } finally {
                randomBusy = false
            }
        }
    }

    fun subtitleYear(f: Film): Int? = yearIndex.yearOf(f.id, f.title)

    companion object {
        const val PAGE = 21
        const val NO_YEAR = "?"

        fun letterOf(title: String): String {
            val c = title.trimStart { !it.isLetterOrDigit() }.firstOrNull()?.uppercaseChar() ?: return "#"
            return when {
                c == 'Ё' -> "Е"
                c.isLetter() -> c.toString()
                else -> "#"
            }
        }

        private fun letterRank(s: String): Int {
            val c = s.first()
            return when {
                c in 'А'..'Я' -> 0
                c in 'A'..'Z' -> 1
                s == "#" -> 3
                else -> 2
            }
        }
    }
}
