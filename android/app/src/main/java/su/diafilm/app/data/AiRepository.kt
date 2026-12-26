package su.diafilm.app.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Улучшение выбранного сохранённого диафильма через AI на домашнем сервере (помощник dia-server, порт 8766).
 * Логика та же, что в службе webOS-версии (dia/src/service/service.js, методы ai…):
 *  1) POST /api/films/{id} — заказ; 2) PUT …/frames/{n} — кадры из «missing»;
 *  3) GET /api/films/{id} — ход работы; 4) GET …/frames/{n} — готовые кадры в <фильм>/ai/;
 *  5) DELETE — убрать фильм с сервера, когда кадры забраны или заказ отменён.
 * К сайту diafilmy.su дополнительных запросов нет: отправляются уже сохранённые кадры.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AiRepository(private val file: File, private val scope: CoroutineScope) {

    @Serializable
    private data class StoredJob(val title: String, val total: Int, val addedAt: Long, val error: String? = null)

    @Serializable
    private data class Stored(val jobs: Map<Int, StoredJob> = emptyMap(), val cleanup: List<Int> = emptyList())

    private class JobState(val title: String, val total: Int, val addedAt: Long, var error: String? = null) {
        var submit = true
        var submits = 0
    }

    /** Заказ для экрана. stage: waiting, uploading, queued, processing, downloading, error. */
    data class JobView(
        val id: Int, val title: String, val stage: String, val done: Int, val total: Int,
        val position: Int, val etaSec: Int?, val error: String?,
    )

    data class State(val jobs: List<JobView> = emptyList(), val offline: String? = null)

    data class ServerInfo(val version: String, val queue: Int, val freeMb: Long)

    private class NetError(msg: String) : IOException(msg)
    private class HelperError(val status: Int, msg: String) : IOException(msg)
    private object Stopped : RuntimeException()

    // Все изменения состояния — в одном потоке, сетевые вызовы — в Dispatchers.IO
    private val serial = Dispatchers.IO.limitedParallelism(1)
    private val json = Json { ignoreUnknownKeys = true }
    private val jobs = LinkedHashMap<Int, JobState>()
    private val cleanup = LinkedHashSet<Int>()
    private val view = HashMap<Int, JobView>()
    private var offline: String? = null
    private var fails = 0
    private var runner: Job? = null
    private var again = false

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _ready = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Названия фильмов, для которых готова улучшенная версия. */
    val ready: SharedFlow<String> = _ready.asSharedFlow()

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    init {
        scope.launch(serial) {
            runCatching { json.decodeFromString(Stored.serializer(), file.readText()) }.getOrNull()?.let { s ->
                s.jobs.forEach { (id, j) -> jobs[id] = JobState(j.title, j.total, j.addedAt, j.error) }
                cleanup += s.cleanup
            }
            publish()
            if (pending().isNotEmpty() || cleanup.isNotEmpty()) kick()   // продолжаем после перезапуска
        }
    }

    fun job(id: Int): JobView? = _state.value.jobs.firstOrNull { it.id == id }

    // ---------------------------------------------------------------- адрес сервера

    /** «192.168.1.10» → «http://192.168.1.10:8766». null — адрес не задан или неверный. */
    fun normalize(raw: String = Graph.prefs.aiServer): String? {
        var s = raw.trim().trimEnd('/')
        if (s.isEmpty()) return null
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        val hostPart = s.substringAfter("://").substringBefore('/')
        val url = s.toHttpUrlOrNull() ?: return null
        val withPort = if (hostPart.contains(':') && !hostPart.startsWith("[")) url else url.newBuilder().port(DEFAULT_PORT).build()
        return withPort.toString().trimEnd('/')
    }

    /** Отвечает ли по адресу помощник «Диафильмы». */
    suspend fun check(raw: String): Result<ServerInfo> = runCatching {
        val base = normalize(raw) ?: throw IOException("Неверный адрес")
        val r = helperJson("GET", "/api/status", base = base, timeoutSec = 8)
        if (r.optString("app") != "Диафильмы") throw IOException("По этому адресу отвечает не помощник «Диафильмы»")
        ServerInfo(r.optString("version"), r.optInt("queue"), r.optLong("freeMb"))
    }

    // ---------------------------------------------------------------- заказы

    /** Заказать улучшение сохранённого фильма (или повторить после ошибки). */
    fun start(id: Int): String? {
        val film = Graph.saved.get(id) ?: return "Сначала сохраните диафильм"
        if (film.ai != null) return null
        if (normalize() == null) return "Укажите адрес домашнего сервера в «Настройках»"
        scope.launch(serial) {
            val old = jobs[id]
            if (old == null || old.error != null) {
                jobs[id] = JobState(film.title, film.frames.size, old?.addedAt ?: System.currentTimeMillis())
                view.remove(id)
            }
            cleanup.remove(id)
            fails = 0
            persist(); publish(); kick()
        }
        return null
    }

    /** Улучшить, как только фильм сохранится (заказ из просмотра несохранённого фильма). */
    fun startWhenSaved(id: Int) {
        scope.launch {
            val saved = withTimeoutOrNull(15 * 60_000L) { Graph.saved.items.first { list -> list.any { it.id == id } } }
            if (saved != null) start(id)
        }
    }

    /** Отменить заказ и стереть недокачанное. */
    fun cancel(id: Int) {
        scope.launch(serial) {
            if (jobs.remove(id) == null) return@launch
            view.remove(id)
            cleanup += id
            File(Graph.saved.dir(id), AI_TMP).deleteRecursively()
            persist(); publish(); kick()
        }
    }

    private fun pending() = jobs.filterValues { it.error == null }.keys.toList()

    private fun kick() {
        if (runner?.isActive == true) { again = true; return }
        runner = scope.launch(serial) {
            while (true) {
                again = false
                if (normalize() == null) break
                try {
                    doCleanup()
                    for (id in pending()) step(id)
                    offline = null
                    fails = 0
                } catch (e: NetError) {
                    offline = e.message
                    fails++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    offline = e.message ?: "Ошибка связи с домашним сервером"
                    fails++
                }
                publish()
                if (again) continue
                if (pending().isEmpty() && cleanup.isEmpty()) break
                val pause = if (fails > 0) minOf(POLL_MS shl minOf(fails, 3), RETRY_MAX_MS) else POLL_MS
                delay(pause)
            }
        }
    }

    // ---------------------------------------------------------------- один проход по фильму

    private suspend fun step(id: Int) {
        val job = jobs[id] ?: return
        if (job.error != null) return
        val film = Graph.saved.get(id)
        if (film == null || film.ai != null) { jobs.remove(id); view.remove(id); persist(); publish(); return }
        val api = "/api/films/$id"
        val dir = Graph.saved.dir(id)
        val tmp = File(dir, AI_TMP)
        val total = film.frames.size
        fun check() { if (jobs[id] !== job) throw Stopped }

        suspend fun submit(): JSONObject {
            job.submits++
            if (job.submits > 3) throw IOException("Домашний сервер не сохраняет этот фильм")
            val body = JSONObject().put("title", film.title).put("total", total).toString().toByteArray()
            val f = try {
                helperJson("POST", api, body = body)
            } catch (e: HelperError) {
                if (e.status != 409) throw e
                helperJson("DELETE", api)                      // на сервере этот фильм с другим числом кадров
                helperJson("POST", api, body = body)
            }
            job.submit = false
            return f
        }
        suspend fun get() = helperJson("GET", api)
        fun have(n: Int) = File(tmp, pad3(n) + ".jpg").exists()

        try {
            var f = if (job.submit) submit() else try { get() } catch (e: HelperError) { if (e.status == 404) submit() else throw e }
            check()
            offline = null
            if (f.optString("state") == "uploading") {
                var sent = f.optInt("received")
                setView(id, film.title, "uploading", sent, total, null)
                val missing = f.optJSONArray("missing")
                for (k in 0 until (missing?.length() ?: 0)) {
                    check()
                    val n = missing!!.getInt(k)
                    val name = film.frames.getOrNull(n - 1) ?: continue
                    val bytes = withContext(Dispatchers.IO) {
                        runCatching { File(dir, name).readBytes() }.getOrNull()
                    } ?: throw IOException("Сохранённый кадр $n не читается. Удалите фильм и сохраните его снова")
                    helperJson("PUT", "$api/frames/$n", body = bytes, type = mime(name), timeoutSec = 60)
                    check()
                    setView(id, film.title, "uploading", ++sent, total, null)
                }
                f = get()
                check()
            }
            val st = f.optString("state")
            if (st == "error") throw IOException(f.optString("error").ifEmpty { "Не удалось улучшить фильм" })
            if (st == "uploading") { setView(id, film.title, "uploading", f.optInt("received"), total, null); return }
            if (st != "done") setView(id, film.title, st, f.optInt("done"), total, f)

            // готовые кадры забираем сразу, не дожидаясь всего фильма
            val readyArr = f.optJSONArray("ready")
            val ready = (0 until (readyArr?.length() ?: 0)).map { readyArr!!.getInt(it) }.filter { it in 1..total }
            val todo = ready.filter { !have(it) }
            var got = ready.size - todo.size
            val finished = st == "done"
            if (finished) setView(id, film.title, "downloading", got, total, null)
            for (n in todo) {
                check()
                val bytes = helperBytes("$api/frames/$n")
                check()
                if (bytes.isEmpty()) throw IOException("Домашний сервер прислал пустой кадр $n")
                withContext(Dispatchers.IO) {
                    tmp.mkdirs()
                    val part = File(tmp, pad3(n) + ".jpg.part")
                    part.writeBytes(bytes)
                    part.renameTo(File(tmp, pad3(n) + ".jpg"))
                }
                if (finished) setView(id, film.title, "downloading", ++got, total, null)
            }
            if (finished) commit(id, film, tmp, total)
        } catch (e: Stopped) {
            return
        } catch (e: NetError) {
            throw e
        } catch (e: HelperError) {
            if (e.status == 404) return                       // фильм пропал с сервера: следующий проход разберётся
            fail(job, e.message)
        } catch (e: IOException) {
            fail(job, if (e.message?.contains("ENOSPC") == true) "Не хватает места на устройстве" else e.message)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(job, "Неожиданный ответ домашнего сервера: ${e.message}")   // не роняем приложение
        }
    }

    private fun fail(job: JobState, msg: String?) {
        job.error = msg ?: "Не удалось улучшить фильм"
        persist(); publish()
    }

    private suspend fun commit(id: Int, film: SavedFilm, tmp: File, total: Int) {
        val names = (1..total).map { pad3(it) + ".jpg" }
        val missing = names.firstOrNull { !File(tmp, it).exists() }
        if (missing != null) throw IOException("Домашний сервер не отдал кадр ${missing.substringBefore('.').toInt()}")
        val size = names.sumOf { File(tmp, it).length() }
        withContext(Dispatchers.IO) {
            val target = File(Graph.saved.dir(id), SavedRepository.AI_DIR)
            target.deleteRecursively()
            if (!tmp.renameTo(target)) throw IOException("Не удалось сохранить улучшенные кадры")
        }
        Graph.saved.writeMeta(film.copy(ai = AiVersion(names, size, System.currentTimeMillis())))
        jobs.remove(id)
        view.remove(id)
        cleanup += id
        persist(); publish()
        _ready.tryEmit(SiteParser.cleanTitle(film.title))
    }

    /** Удаляет с сервера то, что уже забрано или отменено. */
    private suspend fun doCleanup() {
        for (id in cleanup.toList()) {
            if (id !in cleanup) continue
            try { helperJson("DELETE", "/api/films/$id") } catch (e: HelperError) { /* уже нет */ }
            cleanup.remove(id)
            persist()
            jobs[id]?.submit = true                           // пока шло удаление, фильм заказали снова
        }
    }

    // ---------------------------------------------------------------- состояние

    private fun setView(id: Int, title: String, stage: String, done: Int, total: Int, film: JSONObject?) {
        view[id] = JobView(
            id, title, stage, done, total,
            position = film?.optInt("position") ?: 0,
            etaSec = film?.let { if (it.isNull("etaSec")) null else it.optInt("etaSec") },
            error = null,
        )
        publish()
    }

    private fun publish() {
        val list = jobs.entries.sortedBy { it.value.addedAt }.map { (id, j) ->
            val v = view[id]
            if (j.error != null) JobView(id, j.title, "error", 0, j.total, 0, null, j.error)
            else v ?: JobView(id, j.title, "waiting", 0, j.total, 0, null, null)
        }
        _state.value = State(list, offline)
    }

    private fun persist() {
        runCatching {
            val s = Stored(jobs.mapValues { (_, j) -> StoredJob(j.title, j.total, j.addedAt, j.error) }, cleanup.toList())
            val tmp = File(file.parentFile, file.name + ".new")
            tmp.writeText(json.encodeToString(Stored.serializer(), s))
            tmp.renameTo(file)
        }
    }

    // ---------------------------------------------------------------- HTTP к помощнику

    private suspend fun call(method: String, path: String, body: ByteArray?, type: String, base: String?, timeoutSec: Long): Pair<Int, ByteArray> =
        withContext(Dispatchers.IO) {
            val root = base ?: normalize() ?: throw NetError("Не указан адрес домашнего сервера")
            val rb: RequestBody? = when {
                body != null -> body.toRequestBody(type.toMediaType())
                method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody(null)
                else -> null
            }
            val c = if (timeoutSec == 60L) client else client.newBuilder().callTimeout(timeoutSec, TimeUnit.SECONDS).build()
            try {
                c.newCall(Request.Builder().url(root + path).method(method, rb).build()).execute().use { r ->
                    r.code to (r.body?.bytes() ?: ByteArray(0))
                }
            } catch (e: IllegalArgumentException) {
                throw NetError("Неверный адрес домашнего сервера")
            } catch (e: IOException) {
                throw NetError("Домашний сервер не отвечает")
            }
        }

    private suspend fun helperJson(
        method: String, path: String, body: ByteArray? = null, type: String = "application/json",
        base: String? = null, timeoutSec: Long = 60,
    ): JSONObject {
        val (code, bytes) = call(method, path, body, type, base, timeoutSec)
        val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
        if (code in 200..299 && obj != null) return obj
        throw HelperError(code, obj?.optString("error")?.ifEmpty { null }
            ?: if (code in 200..299) "По этому адресу отвечает не помощник «Диафильмы»" else "Домашний сервер ответил ошибкой $code")
    }

    private suspend fun helperBytes(path: String): ByteArray {
        val (code, bytes) = call("GET", path, null, "", null, 60)
        if (code in 200..299) return bytes
        val obj = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
        throw HelperError(code, obj?.optString("error") ?: "Домашний сервер ответил ошибкой $code")
    }

    private fun mime(name: String) = when (name.substringAfterLast('.').lowercase()) {
        "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"; else -> "image/jpeg"
    }

    private fun pad3(n: Int) = n.toString().padStart(3, '0')

    companion object {
        const val DEFAULT_PORT = 8766
        private const val AI_TMP = "ai.tmp"
        private const val POLL_MS = 8_000L
        private const val RETRY_MAX_MS = 60_000L
    }
}
