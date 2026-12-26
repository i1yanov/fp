package su.diafilm.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Каталог категорий.
 * - Отдельные страницы сайта грузятся по требованию (быстрый старт, мало памяти).
 * - В фоне собирается полный индекс категории (кэшируется в файл), после чего
 *   рубрикатор по буквам, локальный поиск, сортировка по году и случайный выбор работают мгновенно.
 */
class CatalogRepository(private val dir: File, private val scope: CoroutineScope) {

    data class IndexState(
        val films: List<Film> = emptyList(),
        val complete: Boolean = false,
        val loadedPages: Int = 0,
        val totalPages: Int = 0,
        val syncing: Boolean = false,
        val error: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val states = ConcurrentHashMap<String, MutableStateFlow<IndexState>>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val remoteTotals = ConcurrentHashMap<String, Int>()

    private val _counts = MutableStateFlow(Categories.all.associate { it.slug to it.count })
    val counts: StateFlow<Map<String, Int>> = _counts.asStateFlow()

    init { dir.mkdirs() }

    fun state(slug: String): StateFlow<IndexState> = flow(slug).asStateFlow()

    private fun flow(slug: String) = states.getOrPut(slug) { MutableStateFlow(IndexState()) }

    // ---------- Сетевые страницы ----------

    private fun pageUrl(cat: Category, page: Int) =
        Http.BASE + cat.path + if (page > 1) "page/$page/" else ""

    suspend fun remotePage(cat: Category, page: Int): ListPage {
        val res = SiteParser.parseList(Http.doc(pageUrl(cat, page)))
        if (res.totalPages >= page) remoteTotals[cat.slug] = maxOf(res.totalPages, remoteTotals[cat.slug] ?: 0)
        return res
    }

    suspend fun remoteTotal(cat: Category): Int =
        remoteTotals[cat.slug] ?: flow(cat.slug).value.totalPages.takeIf { it > 0 } ?: remotePage(cat, 1).totalPages

    // ---------- Индекс ----------

    fun sync(cat: Category, force: Boolean = false) {
        if (jobs[cat.slug]?.isActive == true) return
        jobs[cat.slug] = scope.launch { doSync(cat, force) }
    }

    private suspend fun doSync(cat: Category, force: Boolean) {
        val f = flow(cat.slug)
        val disk = withContext(Dispatchers.IO) { readIndex(cat.slug) }
        if (disk != null) {
            f.update {
                it.copy(
                    films = disk.films, complete = disk.complete, totalPages = disk.totalPages,
                    loadedPages = if (disk.complete) disk.totalPages else 0,
                )
            }
        }
        val fresh = disk != null && disk.complete && System.currentTimeMillis() - disk.updated < 24 * 3600_000L
        if (fresh && !force) return
        if (Http.isBlocked()) return

        f.update { it.copy(syncing = true, error = null) }
        try {
            if (disk?.complete == true) incremental(cat, disk) else full(cat)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            f.update { it.copy(error = e.message ?: "Ошибка сети") }
        } finally {
            f.update { it.copy(syncing = false) }
        }
    }

    private suspend fun full(cat: Category) {
        val f = flow(cat.slug)
        val first = remotePage(cat, 1)
        val total = first.totalPages
        val pages = arrayOfNulls<List<Film>>(total + 1)
        pages[1] = first.films
        f.update { it.copy(totalPages = total, loadedPages = 1) }

        val done = AtomicInteger(1)
        val failed = ConcurrentHashMap.newKeySet<Int>()
        val sem = Semaphore(1) // по одной странице; паузы между запросами выдерживает Http
        suspend fun load(p: Int) {
            try {
                pages[p] = remotePage(cat, p).films
                failed.remove(p)
                f.update { it.copy(loadedPages = done.incrementAndGet()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Http.SiteBlockedException) {
                throw e // сайт ограничил доступ — прекращаем всё сразу
            } catch (e: Exception) {
                failed += p
            }
        }
        coroutineScope { (2..total).map { p -> async { sem.withPermit { load(p) } } }.awaitAll() }
        // Повторная попытка для страниц с ошибкой
        failed.toList().forEach { load(it) }

        val films = pages.filterNotNull().flatten().distinctBy { it.id }
        val complete = failed.isEmpty()
        val idx = CatalogIndex(cat.slug, films, total, complete, System.currentTimeMillis())
        withContext(Dispatchers.IO) { writeIndex(idx) }
        f.update { it.copy(films = films, complete = complete, totalPages = total, error = if (complete) null else "Часть страниц не загрузилась") }
    }

    /** Добираем только новые поступления: они появляются в начале списка. */
    private suspend fun incremental(cat: Category, disk: CatalogIndex) {
        val known = disk.films.mapTo(HashSet()) { it.id }
        val fresh = ArrayList<Film>()
        var total = disk.totalPages
        for (p in 1..5) {
            val pg = remotePage(cat, p)
            if (p == 1) total = pg.totalPages
            val new = pg.films.filter { it.id !in known }
            fresh += new
            if (pg.films.isEmpty() || new.size < pg.films.size) break
        }
        val films = (fresh + disk.films).distinctBy { it.id }
        writeIndex(CatalogIndex(cat.slug, films, total, true, System.currentTimeMillis()))
        flow(cat.slug).update { it.copy(films = films, complete = true, totalPages = total, loadedPages = total) }
    }

    private fun file(slug: String) = File(dir, "$slug.json")

    private fun readIndex(slug: String): CatalogIndex? =
        runCatching { json.decodeFromString(CatalogIndex.serializer(), file(slug).readText()) }.getOrNull()

    private fun writeIndex(idx: CatalogIndex) {
        val tmp = File(dir, "${idx.slug}.tmp")
        tmp.writeText(json.encodeToString(CatalogIndex.serializer(), idx))
        tmp.renameTo(file(idx.slug))
    }

    // ---------- Случайный выбор ----------

    suspend fun random(cat: Category, exceptId: Int? = null): Film? {
        val st = flow(cat.slug).value
        if (st.complete && st.films.size > 1) return st.films.filter { it.id != exceptId }.random()
        val total = remoteTotal(cat)
        repeat(3) {
            val films = remotePage(cat, Random.nextInt(1, total + 1)).films.filter { it.id != exceptId }
            if (films.isNotEmpty()) return films.random()
        }
        return null
    }

    // ---------- Поиск ----------

    suspend fun search(cat: Category, query: String): List<Film> {
        val q = normalize(query)
        if (q.isBlank()) return emptyList()
        val st = flow(cat.slug).value
        if (st.complete) {
            val tokens = q.split(' ').filter { it.isNotBlank() }
            return withContext(Dispatchers.Default) {
                st.films.filter { f -> val t = normalize(f.title); tokens.all { t.contains(it) } }
            }
        }
        // Индекс ещё не готов — используем поиск сайта и фильтруем по категории
        val out = LinkedHashMap<Int, Film>()
        for (page in 1..3) {
            val res = SiteParser.parseList(Http.search(query, page), strict = true)
            res.films.filter { it.cats.isEmpty() || cat.slug in it.cats }.forEach { out.putIfAbsent(it.id, it) }
            if (page >= res.totalPages) break
        }
        return out.values.toList()
    }

    suspend fun refreshCounts() {
        runCatching {
            val parsed = SiteParser.parseCounts(Http.doc(Http.BASE))
            if (parsed.isNotEmpty()) _counts.update { it + parsed }
        }
    }

    companion object {
        fun normalize(s: String): String =
            s.lowercase().replace('ё', 'е').replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()
    }
}
