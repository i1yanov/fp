package su.diafilm.app.data

/** Подкатегории раздела «Диафильмы» (как в меню сайта). Количество обновляется с главной страницы. */
object Categories {
    val all: List<Category> = listOf(
        Category("skazki", "Сказки", "diafilmy/skazki/", 1360),
        Category("multfilmy", "Мультфильмы", "diafilmy/multfilmy/", 54),
        Category("stihi_basni", "Стихи и басни", "diafilmy/stihi_basni/", 349),
        Category("rasskazy", "Повести и рассказы", "diafilmy/rasskazy/", 931),
        Category("uchebnye", "Образовательные и учебные", "diafilmy/uchebnye/", 2255),
        Category("istoricheskie", "Исторические и документальные", "diafilmy/istoricheskie/", 1461),
        Category("diafilmy_sound", "Озвученные диафильмы", "diafilmy/diafilmy_sound/", 18),
        Category("drugie_yaziki", "На других языках", "diafilmy/drugie_yaziki/", 246),
        Category("defa", "Студия DEFA", "defa/", 5),
    )

    private val byPath = all.associateBy { it.path.trimEnd('/') }

    fun bySlug(slug: String): Category? = all.firstOrNull { it.slug == slug }

    /** Категория по ссылке вида https://diafilmy.su/diafilmy/skazki/ (без /page/N/). */
    fun byUrl(url: String): Category? {
        val path = url.substringAfter("diafilmy.su/", "").substringBefore('?').substringBefore('#').trimEnd('/')
        if (path.isEmpty() || path.contains("/page/")) return null
        return byPath[path]
    }

    fun slugFromUrl(url: String): String? = byUrl(url)?.slug
}
