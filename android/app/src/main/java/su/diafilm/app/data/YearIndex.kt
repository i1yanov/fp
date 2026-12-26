package su.diafilm.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jsoup.nodes.Document
import java.io.File

/**
 * Годы выпуска диафильмов.
 *
 * С версии 1.5 указатель строится ОДНИМ запросом — по странице «База диафильмов» (base.php),
 * где есть таблица «Название — Год выпуска». Раньше обходились сотни страниц /xfsearch/year/…,
 * из-за чего сайт ограничивал доступ.
 *
 * Источники года (по приоритету):
 *  1) `years` — точный год по id фильма (со страницы фильма или из старого указателя);
 *  2) `titles` — год по нормализованному названию из base.php (только если он однозначен).
 */
class YearIndex(private val file: File, private val scope: CoroutineScope) {

    @Serializable
    private data class Stored(
        val years: Map<Int, Int> = emptyMap(),
        val complete: Boolean = false,
        val updated: Long = 0,
        val titles: Map<String, List<Int>> = emptyMap(),
    )

    data class State(
        val years: Map<Int, Int> = emptyMap(),
        val titles: Map<String, List<Int>> = emptyMap(),
        val complete: Boolean = false,
        val building: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val error: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null
    private var saveJob: Job? = null

    init {
        scope.launch {
            runCatching { json.decodeFromString(Stored.serializer(), file.readText()) }.getOrNull()?.let { s ->
                _state.update {
                    it.copy(years = s.years + it.years, titles = s.titles, complete = s.complete)
                }
            }
        }
    }

    /** Год фильма: точный по id, иначе однозначный по названию. */
    fun yearOf(id: Int, title: String? = null): Int? {
        val st = _state.value
        st.years[id]?.let { return it }
        if (title == null) return null
        return st.titles[CatalogRepository.normalize(title)]?.singleOrNull()
    }

    /** Год, узнанный со страницы фильма. */
    fun put(id: Int, year: Int?) {
        if (year == null || _state.value.years[id] == year) return
        _state.update { it.copy(years = it.years + (id to year)) }
        scheduleSave()
    }

    /** Загружает «Базу диафильмов» — один запрос к сайту. */
    fun build() {
        if (job?.isActive == true) return
        job = scope.launch {
            _state.update { it.copy(building = true, done = 0, total = 1, error = null) }
            try {
                val doc = Http.doc(Http.BASE + "base.php")
                val titles = withContext(Dispatchers.Default) { parseBase(doc) }
                if (titles.isEmpty()) throw IllegalStateException("Не удалось разобрать «Базу диафильмов»")
                _state.update { it.copy(titles = titles, complete = true, done = 1) }
                save()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: "Не удалось загрузить годы выпуска") }
            } finally {
                _state.update { it.copy(building = false) }
            }
        }
    }

    /** Таблица base.php: ищем колонки «Название» и «Год выпуска» по заголовку. */
    private fun parseBase(doc: Document): Map<String, List<Int>> {
        val table = doc.select("table").maxByOrNull { it.select("tr").size } ?: return emptyMap()
        val rows = table.select("tr")
        var titleIdx = -1
        var yearIdx = -1
        var startRow = 0
        for ((i, tr) in rows.withIndex()) {
            val cells = tr.select("th, td").map { it.text().trim().lowercase() }
            val t = cells.indexOfFirst { it.startsWith("назван") }
            val y = cells.indexOfFirst { it.startsWith("год") }
            if (t >= 0 && y >= 0) { titleIdx = t; yearIdx = y; startRow = i + 1; break }
            if (i > 5) break
        }
        if (titleIdx < 0) { titleIdx = 1; yearIdx = 3 } // порядок колонок на сайте: №, Название, Студия, Год…
        val out = HashMap<String, MutableSet<Int>>()
        val yearRe = Regex("""(19|20)\d{2}""")
        for (tr in rows.drop(startRow)) {
            val cells = tr.select("td")
            if (cells.size <= maxOf(titleIdx, yearIdx)) continue
            val title = CatalogRepository.normalize(SiteParser.cleanTitle(cells[titleIdx].text()))
            val year = yearRe.find(cells[yearIdx].text())?.value?.toIntOrNull() ?: continue
            if (title.isNotEmpty()) out.getOrPut(title) { HashSet() } += year
        }
        return out.mapValues { it.value.sorted() }
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch { delay(2000); save() }
    }

    private fun save() {
        val s = _state.value
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(
                json.encodeToString(
                    Stored.serializer(),
                    Stored(s.years, s.complete, System.currentTimeMillis(), s.titles),
                )
            )
            tmp.renameTo(file)
        }
    }
}
