package su.diafilm.app.data

import kotlinx.serialization.Serializable

/** Карточка диафильма в списке категории. */
@Serializable
data class Film(
    val id: Int,
    val title: String,
    val url: String,
    val thumb: String? = null,
    /** Дата добавления на сайт, epoch millis (0 — неизвестна). */
    val added: Long = 0,
    val views: Int = 0,
    val cats: List<String> = emptyList(),
)

data class Category(
    val slug: String,
    val title: String,
    /** Путь относительно корня сайта, например "diafilmy/skazki/". */
    val path: String,
    val count: Int,
)

/** Одна страница списка с сайта. */
data class ListPage(val films: List<Film>, val totalPages: Int)

/** Полная информация о диафильме: кадры и метаданные. */
@Serializable
data class FilmDetail(
    val id: Int,
    val title: String,
    val url: String,
    val frames: List<String>,
    val meta: List<MetaItem> = emptyList(),
    val year: Int? = null,
)

@Serializable
data class MetaItem(val label: String, val value: String)

/** Сохранённый для офлайна диафильм; frames — имена файлов в его папке. */
@Serializable
data class SavedFilm(
    val id: Int,
    val title: String,
    val url: String,
    val frames: List<String>,
    val meta: List<MetaItem> = emptyList(),
    val year: Int? = null,
    val savedAt: Long = 0,
    val sizeBytes: Long = 0,
    /** Улучшенная на домашнем сервере версия (кадры в папке ai/), если есть. */
    val ai: AiVersion? = null,
)

@Serializable
data class AiVersion(val frames: List<String>, val sizeBytes: Long = 0, val doneAt: Long = 0)

/** Кэш полного каталога одной категории (порядок сайта: новые сверху). */
@Serializable
data class CatalogIndex(
    val slug: String,
    val films: List<Film>,
    val totalPages: Int,
    val complete: Boolean,
    val updated: Long,
)
