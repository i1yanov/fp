package su.diafilm.app.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import su.diafilm.app.BuildConfig
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Сетевой слой с бережным отношением к сайту:
 * - HTML-страницы запрашиваются строго по одной и не чаще раза в [MIN_INTERVAL_MS];
 * - картинки — не больше 2 соединений одновременно;
 * - HTML-ответы кэшируются на 15 минут;
 * - при ответах 403/429/503 приложение полностью прекращает обращения к сайту
 *   на время «паузы» (с учётом Retry-After) и честно сообщает об этом пользователю;
 * - честный User-Agent, по которому администрация сайта может узнать приложение.
 */
object Http {
    const val BASE = "https://diafilmy.su/"
    private const val HOST = "diafilmy.su"
    private const val MIN_INTERVAL_MS = 1500L
    private const val DEFAULT_PAUSE_MS = 60 * 60_000L // 1 час
    private val UA = "DiafilmApp/${BuildConfig.VERSION_NAME} (Android; viewer for diafilmy.su)"

    /** Сайт ограничил доступ — бросается вместо сетевого запроса, пока идёт пауза. */
    class SiteBlockedException(val code: Int, val until: Long) : IOException(
        "Сайт временно ограничил доступ с вашего адреса (код $code). " +
            "Чтобы не ухудшать ситуацию, приложение не обращается к сайту до " +
            SimpleDateFormat("HH:mm", Locale("ru")).format(Date(until)) +
            ". Сохранённые диафильмы доступны без сети."
    )

    lateinit var client: OkHttpClient
        private set

    /** Клиент без HTTP-кэша — для картинок (у Coil свой кэш) и скачивания в «Сохранённое». */
    lateinit var downloadClient: OkHttpClient
        private set

    private lateinit var sp: SharedPreferences
    private val _blockedUntil = MutableStateFlow(0L)
    val blockedUntil: StateFlow<Long> = _blockedUntil.asStateFlow()
    private var blockedCode = 403

    private val gate = Mutex()
    private var lastRequestAt = 0L

    fun init(context: Context) {
        sp = context.getSharedPreferences("net", Context.MODE_PRIVATE)
        _blockedUntil.value = sp.getLong("blocked_until", 0L)
        blockedCode = sp.getInt("blocked_code", 403)

        val dispatcher = Dispatcher().apply {
            maxRequestsPerHost = 2
            maxRequests = 4
        }
        client = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .cache(Cache(File(context.cacheDir, "http"), 30L * 1024 * 1024))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.url.host.endsWith(HOST)) checkNotBlocked()
                val resp = chain.proceed(
                    req.newBuilder()
                        .header("User-Agent", UA)
                        .header("Accept-Language", "ru-RU,ru;q=0.9")
                        .build()
                )
                if (req.url.host.endsWith(HOST) && resp.code in BLOCK_CODES) {
                    markBlocked(resp)
                    resp.close()
                    throw SiteBlockedException(resp.code, _blockedUntil.value)
                }
                resp
            }
            .addNetworkInterceptor { chain ->
                // Кэшируем HTML на 15 минут, даже если сайт просит не кэшировать
                val resp = chain.proceed(chain.request())
                val isHtml = resp.header("Content-Type")?.contains("text/html") == true
                if (chain.request().method == "GET" && resp.isSuccessful && isHtml) {
                    resp.newBuilder()
                        .removeHeader("Pragma")
                        .header("Cache-Control", "public, max-age=900")
                        .build()
                } else resp
            }
            .build()
        downloadClient = client.newBuilder().cache(null).build()
    }

    private val BLOCK_CODES = setOf(403, 429, 503)

    private fun checkNotBlocked() {
        val until = _blockedUntil.value
        if (until > System.currentTimeMillis()) throw SiteBlockedException(blockedCode, until)
    }

    fun isBlocked() = _blockedUntil.value > System.currentTimeMillis()

    private fun markBlocked(resp: Response) {
        val retryAfterMs = resp.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000)
        val pause = (retryAfterMs ?: DEFAULT_PAUSE_MS).coerceIn(5 * 60_000L, 24 * 3600_000L)
        val until = System.currentTimeMillis() + pause
        blockedCode = resp.code
        _blockedUntil.value = until
        sp.edit().putLong("blocked_until", until).putInt("blocked_code", resp.code).apply()
    }

    /** Ручная проверка по кнопке «Повторить»: снимаем паузу, дальше будет ровно один запрос. */
    fun clearBlock() {
        _blockedUntil.value = 0L
        sp.edit().remove("blocked_until").apply()
    }

    fun abs(path: String): String = if (path.startsWith("http")) path else BASE + path.trimStart('/')

    /** Пауза между HTML-запросами: не больше одного запроса к сайту за раз. */
    private suspend fun <T> throttled(block: () -> T): T = gate.withLock {
        val wait = lastRequestAt + MIN_INTERVAL_MS - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        try {
            withContext(Dispatchers.IO) { block() }
        } finally {
            lastRequestAt = System.currentTimeMillis()
        }
    }

    /** Загружает и разбирает HTML-страницу. 404 не считается ошибкой (пустая страница DLE). */
    suspend fun doc(url: String): Document = retry {
        throttled {
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 404) throw IOException("HTTP ${resp.code}")
                val body = resp.body ?: throw IOException("Пустой ответ")
                Jsoup.parse(body.byteStream(), null, url)
            }
        }
    }

    /** Поиск DLE (POST index.php?do=search). */
    suspend fun search(query: String, page: Int): Document = retry {
        val form = FormBody.Builder()
            .add("do", "search")
            .add("subaction", "search")
            .add("story", query)
            .add("search_start", page.toString())
            .add("full_search", "0")
            .add("result_from", ((page - 1) * 20 + 1).toString())
            .build()
        throttled {
            client.newCall(Request.Builder().url(BASE + "index.php?do=search").post(form).build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 404) throw IOException("HTTP ${resp.code}")
                Jsoup.parse(resp.body!!.byteStream(), null, BASE)
            }
        }
    }

    /** Повтор только при сбоях сети; при ограничении доступа — сразу прекращаем. */
    private suspend fun <T> retry(times: Int = 2, block: suspend () -> T): T {
        var last: IOException? = null
        repeat(times) { attempt ->
            try {
                return block()
            } catch (e: SiteBlockedException) {
                throw e
            } catch (e: IOException) {
                last = e
                delay(3000L * (attempt + 1))
            }
        }
        throw last ?: IOException("Ошибка сети")
    }
}
