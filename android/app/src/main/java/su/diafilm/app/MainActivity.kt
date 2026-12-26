package su.diafilm.app

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import su.diafilm.app.data.Categories
import su.diafilm.app.ui.category.CategoryScreen
import su.diafilm.app.ui.home.HomeScreen
import su.diafilm.app.ui.saved.SavedScreen
import su.diafilm.app.ui.settings.SettingsScreen
import su.diafilm.app.ui.theme.Dia
import su.diafilm.app.ui.theme.DiafilmTheme
import su.diafilm.app.ui.viewer.ViewerScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DiafilmTheme {
                val nav = rememberNavController()
                val ctx = androidx.compose.ui.platform.LocalContext.current
                // Сообщение, когда домашний сервер вернул улучшенную версию
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    su.diafilm.app.data.Graph.ai.ready.collect { t ->
                        android.widget.Toast.makeText(ctx, "Готова AI-версия: «$t»", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
                fun openViewer(url: String, savedId: Int? = null, cat: String? = null) {
                    nav.navigate(
                        "viewer?url=${Uri.encode(url)}&saved=${savedId ?: -1}&cat=${cat.orEmpty()}"
                    ) { launchSingleTop = true }
                }
                Box(Modifier.fillMaxSize().background(Dia.Bg).safeDrawingPadding()) {
                    NavHost(nav, startDestination = "home") {
                        composable("home") {
                            HomeScreen(
                                onCategory = { nav.navigate("category/${it.slug}") },
                                onSaved = { nav.navigate("saved") },
                                onSettings = { nav.navigate("settings") },
                            )
                        }
                        composable(
                            "category/{slug}",
                            arguments = listOf(navArgument("slug") { type = NavType.StringType }),
                        ) { entry ->
                            val cat = Categories.bySlug(entry.arguments?.getString("slug").orEmpty())
                                ?: Categories.all.first()
                            CategoryScreen(
                                category = cat,
                                onBack = { nav.popBackStack() },
                                onOpen = { film -> openViewer(film.url, cat = cat.slug) },
                            )
                        }
                        composable("settings") {
                            SettingsScreen(onBack = { nav.popBackStack() })
                        }
                        composable("saved") {
                            SavedScreen(
                                onBack = { nav.popBackStack() },
                                onOpen = { s -> openViewer(s.url, savedId = s.id) },
                            )
                        }
                        composable(
                            "viewer?url={url}&saved={saved}&cat={cat}",
                            arguments = listOf(
                                navArgument("url") { type = NavType.StringType; defaultValue = "" },
                                navArgument("saved") { type = NavType.IntType; defaultValue = -1 },
                                navArgument("cat") { type = NavType.StringType; defaultValue = "" },
                            ),
                        ) { entry ->
                            val args = entry.arguments
                            ViewerScreen(
                                url = args?.getString("url").orEmpty(),
                                savedId = args?.getInt("saved")?.takeIf { it >= 0 },
                                categorySlug = args?.getString("cat")?.takeIf { it.isNotEmpty() },
                                onBack = { nav.popBackStack() },
                            )
                        }
                    }
                }
            }
        }
    }
}
