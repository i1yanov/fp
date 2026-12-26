package su.diafilm.app.data

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.util.Calendar

/**
 * Разбор HTML diafilmy.su (движок DataLife Engine).
 * Парсер намеренно «терпимый»: опирается на форму ссылок (/{id}-{slug}.html,
 * /page/N/, /xfsearch/year/YYYY/), а не на CSS-классы шаблона.
 */
object SiteParser {
    private val FILM_RE = Regex("""^https?://(?:www\.)?diafilmy\.su/(\d+)-[^/?#]+\.html$""")
    private val PAGE_RE = Regex("""/page/(\d+)/?""")
    private val DATE_RE = Regex("""Дата:\s*(\d{1,2})\.(\d{1,2})\.(\d{4})""")
    private val VIEWS_RE = Regex("""Просмотров:\s*([\d\s ]+)""")
    private val FRAMES_RE = Regex("""Кадров:\s*(\d+)""")
    private val XF_RE = Regex("""/xfsearch/([^/]+)/([^/]+)/?""")
    private val COUNT_RE = Regex("""\[(\d+)]""")

    private val XF_LABELS = mapOf(
        "year" to "Год выпуска",
        "studio" to "Студия",
        "author" to "Автор",
        "artist" to "Художник",
        "graphic-designer" to "Художник-оформитель",
        "editor" to "Редактор",
        "art-editor" to "Художественный редактор",
        "photographer" to "Фотограф",
        "color" to "Цветность",
        "doll" to "Вид диафильма",
    )

    private val TITLE_PREFIX = Regex("""^\s*смотреть\s+(онлайн\s+)?диафильм(ы)?(\s+онлайн)?\s*[:\-–—]?\s*""", RegexOption.IGNORE_CASE)
    private val TITLE_SUFFIX = Regex("""\s*[\-–—|]\s*(смотреть|диафильм|онлайн).*$""", RegexOption.IGNORE_CASE)

    /** Убирает служебные «Смотреть диафильм …», кавычки-ёлочки по краям и лишние пробелы. */
    fun cleanTitle(raw: String): String {
        var t = raw.replace('\u00a0', ' ').trim()
        val stripped = t.replace(TITLE_PREFIX, "")
        if (stripped.isNotBlank()) t = stripped
        t = t.replace(TITLE_SUFFIX, "").trim()
        if (t.length > 2 && t.first() in "«\"" && t.last() in "»\"") t = t.substring(1, t.length - 1).trim()
        return t.replace(Regex("""\s+"""), " ").ifEmpty { raw.trim() }
    }

    fun filmId(url: String): Int? = FILM_RE.matchEntire(url)?.groupValues?.get(1)?.toIntOrNull()

    // ---------- Списки (категории, xfsearch, поиск) ----------

    fun parseList(doc: Document, strict: Boolean = false): ListPage {
        val root = doc.getElementById("dle-content") ?: doc.body()
        val linksById = LinkedHashMap<Int, MutableList<Element>>()
        for (a in root.select("a[href]")) {
            val id = filmId(a.absUrl("href")) ?: continue
            linksById.getOrPut(id) { mutableListOf() }.add(a)
        }

        val all = linksById.map { (id, links) ->
            val card = findCard(links.first(), root)
            buildFilm(id, links, card) to card.text()
        }
        // Настоящие карточки содержат «Дата»/«Просмотров»; боковые блоки — нет.
        val strictCards = all.filter { (_, t) -> t.contains("Дата") || t.contains("Просмотр") }.map { it.first }
        val films = if (strict) strictCards
            else strictCards.ifEmpty { all.map { it.first }.filter { it.thumb != null } }

        return ListPage(films, totalPages(doc))
    }

    private fun findCard(link: Element, root: Element): Element {
        var el = link
        while (true) {
            val p = el.parent() ?: break
            if (p === root) break
            val ids = HashSet<Int>()
            for (a in p.select("a[href]")) {
                filmId(a.absUrl("href"))?.let { ids += it }
                if (ids.size > 1) break
            }
            if (ids.size > 1) break
            el = p
        }
        return el
    }

    private fun buildFilm(id: Int, links: List<Element>, card: Element): Film {
        val title = card.selectFirst("h1, h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: links.map { it.text().trim() }.filter { it.isNotEmpty() && !it.all(Char::isDigit) }
                .maxByOrNull { it.length }
            ?: card.selectFirst("img[alt]")?.attr("alt")?.trim()
            ?: "Диафильм №$id"
        val thumb = card.select("img").asSequence().map { imgSrc(it) }
            .firstOrNull { it.contains("/uploads/") && !it.contains("/fotos/") }
        val text = card.text()
        val added = DATE_RE.find(text)?.let { m ->
            val (d, mo, y) = m.destructured
            Calendar.getInstance().apply { clear(); set(y.toInt(), mo.toInt() - 1, d.toInt()) }.timeInMillis
        } ?: 0L
        val views = VIEWS_RE.find(text)?.groupValues?.get(1)?.filter(Char::isDigit)?.toIntOrNull() ?: 0
        val cats = card.select("a[href]").mapNotNull { Categories.slugFromUrl(it.absUrl("href")) }.distinct()
        return Film(id, cleanTitle(title), links.first().absUrl("href"), thumb, added, views, cats)
    }

    private fun totalPages(doc: Document): Int {
        var max = 1
        for (a in doc.select("a[href*=/page/]")) {
            PAGE_RE.find(a.attr("href"))?.groupValues?.get(1)?.toIntOrNull()?.let { if (it > max) max = it }
        }
        return max
    }

    // ---------- Страница диафильма ----------

    fun parseDetail(doc: Document, url: String): FilmDetail {
        val id = filmId(url) ?: 0
        val title = cleanTitle(doc.selectFirst("h1")?.text()?.trim().orEmpty().ifEmpty { doc.title() })

        val meta = ArrayList<MetaItem>()
        var year: Int? = null
        val seen = HashSet<String>()
        doc.select("a[href*=/xfsearch/]").forEach { a ->
            val m = XF_RE.find(a.attr("href")) ?: return@forEach
            val key = m.groupValues[1]
            val label = XF_LABELS[key] ?: return@forEach
            val value = a.text().trim().ifEmpty { decode(m.groupValues[2]) }
            if (key == "year") year = value.filter(Char::isDigit).take(4).toIntOrNull()
            if (seen.add("$key|$value")) meta += MetaItem(label, value)
        }
        val content = doc.getElementById("dle-content") ?: doc.body()
        content.select("a[href]").asSequence()
            .mapNotNull { Categories.byUrl(it.absUrl("href")) }
            .firstOrNull()
            ?.let { meta.add(MetaItem("Категория", it.title)) }
        FRAMES_RE.find(doc.body().text())?.let { meta += MetaItem("Кадров", it.groupValues[1]) }
        // Объединяем повторяющиеся поля (несколько художников и т.п.)
        val merged = meta.groupBy { it.label }.map { (l, items) -> MetaItem(l, items.joinToString(", ") { it.value }) }

        return FilmDetail(id, title, url, extractFrames(doc), merged, year)
    }

    /**
     * Кадры — картинки из /uploads/, которые НЕ являются ссылками на другие фильмы
     * («Смотрите также») и не аватарами пользователей. Если картинка обёрнута
     * в ссылку на изображение — берём ссылку (полный размер).
     */
    private fun extractFrames(doc: Document): List<String> {
        val result = LinkedHashSet<String>()
        val scope = doc.selectFirst(".full-story, .fstory, .full-text, .full_story, .full .text, #dle-content") ?: doc.body()
        for (img in scope.select("img")) {
            var src = imgSrc(img)
            if (!src.contains("/uploads/") || src.contains("/fotos/") || src.contains("/emoticons/")) continue
            val parentLink = img.parents().firstOrNull { it.tagName() == "a" }
            if (parentLink != null) {
                val href = parentLink.absUrl("href")
                if (filmId(href) != null) continue            // превью другого фильма
                if (href.matches(Regex("""(?i).+\.(jpe?g|png|gif|webp)$"""))) src = href
            }
            result += src
        }
        return result.toList()
    }

    private fun imgSrc(img: Element): String =
        listOf("data-src", "data-original", "data-lazy-src", "src")
            .map { img.absUrl(it) }
            .firstOrNull { it.isNotBlank() && !it.startsWith("data:") }
            .orEmpty()

    // ---------- Меню: количество в подкатегориях ----------

    fun parseCounts(doc: Document): Map<String, Int> {
        val out = HashMap<String, Int>()
        for (a in doc.select("a[href]")) {
            val cat = Categories.byUrl(a.absUrl("href")) ?: continue
            val text = a.text() + " " + (a.nextElementSibling()?.text() ?: "")
            COUNT_RE.find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { out.putIfAbsent(cat.slug, it) }
        }
        return out
    }

    private fun decode(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
