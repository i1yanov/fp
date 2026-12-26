package su.diafilm.app.data

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/** Простейший «контейнер зависимостей» приложения. */
object Graph {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var catalog: CatalogRepository; private set
    lateinit var years: YearIndex; private set
    lateinit var saved: SavedRepository; private set
    lateinit var prefs: Prefs; private set
    lateinit var ai: AiRepository; private set
    var isTv: Boolean = false; private set

    fun init(context: Context) {
        Http.init(context)
        catalog = CatalogRepository(File(context.filesDir, "index"), appScope)
        years = YearIndex(File(context.filesDir, "years.json"), appScope)
        saved = SavedRepository(File(context.filesDir, "saved"), appScope)
        prefs = Prefs(context.getSharedPreferences("prefs", Context.MODE_PRIVATE))
        ai = AiRepository(File(context.filesDir, "ai.json"), appScope)
        val ui = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        isTv = ui.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
}

enum class ViewerOrientation { AUTO, VERTICAL, HORIZONTAL }

class Prefs(private val sp: SharedPreferences) {
    var orientation: ViewerOrientation
        get() = runCatching { ViewerOrientation.valueOf(sp.getString("orientation", null)!!) }.getOrDefault(ViewerOrientation.AUTO)
        set(v) = sp.edit().putString("orientation", v.name).apply()

    fun lastFrame(id: Int): Int = sp.getInt("frame_$id", 0)
    fun setLastFrame(id: Int, frame: Int) = sp.edit().putInt("frame_$id", frame).apply()

    fun sort(slug: String): String? = sp.getString("sort_$slug", null)
    fun setSort(slug: String, v: String) = sp.edit().putString("sort_$slug", v).apply()

    fun rubric(slug: String): String? = sp.getString("rubric_$slug", null)
    fun setRubric(slug: String, v: String) = sp.edit().putString("rubric_$slug", v).apply()

    /** «Улучшить изображение» (без AI) включено для фильма. */
    fun enhanced(id: Int): Boolean = sp.getBoolean("enh_$id", false)
    fun setEnhanced(id: Int, on: Boolean) = sp.edit().putBoolean("enh_$id", on).apply()

    /** Показывать AI-версию (если она есть); по умолчанию — да. */
    fun showAi(id: Int): Boolean = sp.getBoolean("showai_$id", true)
    fun setShowAi(id: Int, on: Boolean) = sp.edit().putBoolean("showai_$id", on).apply()

    /** Адрес домашнего помощника «Диафильмы», например 192.168.1.10:8766. */
    var aiServer: String
        get() = sp.getString("ai_server", "") ?: ""
        set(v) = sp.edit().putString("ai_server", v.trim()).apply()
}
