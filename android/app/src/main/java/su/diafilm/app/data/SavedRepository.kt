package su.diafilm.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * «Сохранённое»: диафильмы, скачанные в память устройства для офлайн-просмотра.
 * Структура: files/saved/{id}/001.jpg … + meta.json. Скачивание идёт во временную
 * папку и переименовывается только после успешной загрузки всех кадров.
 */
class SavedRepository(private val root: File, private val scope: CoroutineScope) {

    data class Progress(val id: Int, val title: String, val done: Int, val total: Int, val error: String? = null)

    private val json = Json { ignoreUnknownKeys = true }
    private val _items = MutableStateFlow<List<SavedFilm>>(emptyList())
    val items: StateFlow<List<SavedFilm>> = _items.asStateFlow()

    private val _downloads = MutableStateFlow<Map<Int, Progress>>(emptyMap())
    val downloads: StateFlow<Map<Int, Progress>> = _downloads.asStateFlow()

    private val jobs = ConcurrentHashMap<Int, Job>()

    init {
        root.mkdirs()
        scope.launch { reload() }
    }

    fun dir(id: Int) = File(root, id.toString())
    fun get(id: Int): SavedFilm? = _items.value.firstOrNull { it.id == id }
    fun frameFiles(film: SavedFilm): List<File> = film.frames.map { File(dir(film.id), it) }
    fun aiFrameFiles(film: SavedFilm): List<File>? = film.ai?.frames?.map { File(File(dir(film.id), AI_DIR), it) }

    /** Перезаписывает meta.json сохранённого фильма (например, после AI-улучшения). */
    suspend fun writeMeta(film: SavedFilm) = withContext(Dispatchers.IO) {
        val f = File(dir(film.id), "meta.json")
        val tmp = File(dir(film.id), "meta.json.new")
        tmp.writeText(json.encodeToString(SavedFilm.serializer(), film))
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        reload()
    }

    /** Удаляет AI-версию, оригинал остаётся. */
    fun removeAi(id: Int) {
        scope.launch {
            val film = get(id) ?: return@launch
            File(dir(id), AI_DIR).deleteRecursively()
            writeMeta(film.copy(ai = null))
        }
    }

    suspend fun reloadNow() = reload()

    private suspend fun reload() = withContext(Dispatchers.IO) {
        val list = root.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty().mapNotNull { d ->
            runCatching { json.decodeFromString(SavedFilm.serializer(), File(d, "meta.json").readText()) }.getOrNull()
        }.sortedByDescending { it.savedAt }
        _items.value = list
        // Удаляем «хвосты» прерванных загрузок
        root.listFiles { f -> f.name.startsWith(".tmp_") }?.forEach { tmp ->
            val id = tmp.name.removePrefix(".tmp_").toIntOrNull()
            if (id == null || jobs[id]?.isActive != true) tmp.deleteRecursively()
        }
    }

    fun download(d: FilmDetail) {
        if (jobs[d.id]?.isActive == true || get(d.id) != null) return
        if (d.frames.isEmpty()) return
        jobs[d.id] = scope.launch {
            val total = d.frames.size
            setProgress(Progress(d.id, d.title, 0, total))
            val tmp = File(root, ".tmp_${d.id}").apply { deleteRecursively(); mkdirs() }
            try {
                val done = AtomicInteger(0)
                // По два кадра одновременно по постоянному соединению (keep-alive OkHttp):
                // раньше кадры шли строго по одному с паузой, и фильм сохранялся минутами.
                val sem = Semaphore(2)
                val names = coroutineScope {
                    d.frames.mapIndexed { i, url ->
                        async {
                            sem.withPermit {
                                val ext = url.substringAfterLast('.', "jpg").lowercase(Locale.US)
                                    .takeWhile { it.isLetter() }.take(4).ifEmpty { "jpg" }
                                val name = String.format(Locale.US, "%03d.%s", i + 1, ext)
                                fetch(url, File(tmp, name))
                                delay(100)
                                setProgress(Progress(d.id, d.title, done.incrementAndGet(), total))
                                name
                            }
                        }
                    }.awaitAll()
                }
                val size = tmp.listFiles()?.sumOf { it.length() } ?: 0L
                val saved = SavedFilm(d.id, d.title, d.url, names, d.meta, d.year, System.currentTimeMillis(), size)
                File(tmp, "meta.json").writeText(json.encodeToString(SavedFilm.serializer(), saved))
                val target = dir(d.id)
                target.deleteRecursively()
                if (!tmp.renameTo(target)) throw IOException("Не удалось сохранить файлы")
                _downloads.update { it - d.id }
                reload()
            } catch (e: CancellationException) {
                tmp.deleteRecursively()
                _downloads.update { it - d.id }
                throw e
            } catch (e: Exception) {
                tmp.deleteRecursively()
                setProgress(Progress(d.id, d.title, 0, total, e.message ?: "Ошибка загрузки"))
            }
        }
    }

    fun cancel(id: Int) {
        jobs[id]?.cancel()
        _downloads.update { it - id }
    }

    fun dismissError(id: Int) = _downloads.update { it - id }

    fun delete(id: Int) {
        scope.launch {
            dir(id).deleteRecursively()
            reload()
        }
    }

    private fun setProgress(p: Progress) = _downloads.update { it + (p.id to p) }

    companion object {
        const val AI_DIR = "ai"
    }

    private suspend fun fetch(url: String, out: File) {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                Http.downloadClient.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    out.outputStream().use { o -> resp.body!!.byteStream().copyTo(o) }
                }
                return
            } catch (e: Http.SiteBlockedException) {
                throw e
            } catch (e: IOException) {
                last = e
                delay(2000L * (attempt + 1))
            }
        }
        throw last ?: IOException("Ошибка загрузки")
    }
}
