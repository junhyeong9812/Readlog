package xyz.junproject.readlog.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import xyz.junproject.readlog.ReadlogApplication
import xyz.junproject.readlog.platform.AppContainer

/** 라우트 — books(목록) → book/{uuid}(목차) → chapter/{uuid}(조각·정리), settings(설정). */
object Routes {
    const val BOOKS = "books"
    const val SETTINGS = "settings"
    const val BOOK = "book"
    const val CHAPTER = "chapter"
    fun book(uuid: String) = "$BOOK/$uuid"
    fun chapter(uuid: String) = "$CHAPTER/$uuid"
}

@Composable
fun ReadlogApp() {
    val container: AppContainer =
        (LocalContext.current.applicationContext as ReadlogApplication).container
    val nav = rememberNavController()

    NavHost(navController = nav, startDestination = Routes.BOOKS) {
        composable(Routes.BOOKS) {
            BookListScreen(
                container = container,
                onOpenBook = { nav.navigate(Routes.book(it)) },
                onOpenSettings = { nav.navigate(Routes.SETTINGS) },
            )
        }
        composable(
            "${Routes.BOOK}/{bookUuid}",
            arguments = listOf(navArgument("bookUuid") { type = NavType.StringType }),
        ) { entry ->
            BookDetailScreen(
                container = container,
                bookUuid = entry.arguments?.getString("bookUuid").orEmpty(),
                onOpenChapter = { nav.navigate(Routes.chapter(it)) },
                onBack = { nav.popBackStack() },
            )
        }
        composable(
            "${Routes.CHAPTER}/{chapterUuid}",
            arguments = listOf(navArgument("chapterUuid") { type = NavType.StringType }),
        ) { entry ->
            ChapterScreen(
                container = container,
                chapterUuid = entry.arguments?.getString("chapterUuid").orEmpty(),
                onBack = { nav.popBackStack() },
            )
        }
        composable(Routes.SETTINGS) {
            SettingsScreen(container = container, onBack = { nav.popBackStack() })
        }
    }
}
