package su.diafilm.app.ui.viewer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import su.diafilm.app.data.Categories
import su.diafilm.app.data.FilmDetail
import su.diafilm.app.data.Graph
import su.diafilm.app.data.Http
import su.diafilm.app.data.MetaItem
import su.diafilm.app.data.SiteParser

class ViewerViewModel(url: String, savedId: Int?, categorySlug: String?) : ViewModel() {

    data class Content(
        val id: Int,
        val title: String,
        val url: String,
        /** URL (онлайн) или File (офлайн) для каждого кадра. */
        val frames: List<Any>,
        val meta: List<MetaItem>,
        val offline: Boolean,
        val detail: FilmDetail?,
        val startFrame: Int,
    )

    val category = categorySlug?.let { Categories.bySlug(it) }

    var content by mutableStateOf<Content?>(null); private set
    var error by mutableStateOf<String?>(null); private set
    var randomBusy by mutableStateOf(false); private set

    private var currentUrl = url
    private var currentSavedId = savedId

    init { load() }

    fun load(url: String = currentUrl, savedId: Int? = currentSavedId) {
        currentUrl = url
        currentSavedId = savedId
        content = null
        error = null
        viewModelScope.launch {
            try {
                val id = savedId ?: SiteParser.filmId(url)
                val saved = id?.let { Graph.saved.get(it) }
                content = if (saved != null) {
                    Content(
                        saved.id, SiteParser.cleanTitle(saved.title), saved.url, Graph.saved.frameFiles(saved), saved.meta,
                        offline = true, detail = null, startFrame = start(saved.id, saved.frames.size),
                    )
                } else {
                    val d = SiteParser.parseDetail(Http.doc(url), url)
                    if (d.frames.isEmpty()) throw IllegalStateException("На странице не найдено кадров")
                    Graph.years.put(d.id, d.year)
                    Content(d.id, d.title, d.url, d.frames, d.meta, false, d, start(d.id, d.frames.size))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Не удалось открыть диафильм"
            }
        }
    }

    private fun start(id: Int, size: Int): Int {
        val last = Graph.prefs.lastFrame(id)
        return if (last in 1 until size) last else 0
    }

    fun rememberFrame(frame: Int) {
        val c = content ?: return
        // дошли до конца — следующий раз начнём сначала
        Graph.prefs.setLastFrame(c.id, if (frame >= c.frames.size) 0 else frame)
    }

    fun save() {
        val c = content ?: return
        val d = c.detail
        if (d != null) Graph.saved.download(d)
        else viewModelScope.launch {
            runCatching { Graph.saved.download(SiteParser.parseDetail(Http.doc(c.url), c.url)) }
        }
    }

    fun deleteSaved() {
        content?.let { Graph.saved.delete(it.id) }
    }

    fun random() {
        val cat = category ?: return
        if (randomBusy) return
        viewModelScope.launch {
            randomBusy = true
            try {
                repoRandom(cat)?.let { load(it, null) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                randomBusy = false
            }
        }
    }

    private suspend fun repoRandom(cat: su.diafilm.app.data.Category): String? =
        Graph.catalog.random(cat, exceptId = content?.id)?.url
}
