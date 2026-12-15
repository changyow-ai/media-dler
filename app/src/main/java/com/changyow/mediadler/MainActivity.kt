package com.changyow.mediadler

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Subject
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Bookmarks
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.changyow.mediadler.transcribe.TranscriptionService
import com.changyow.mediadler.ui.common.RequestNotificationPermission
import com.changyow.mediadler.ui.home.HomeScreen
import com.changyow.mediadler.ui.post.PostArchiveScreen
import com.changyow.mediadler.ui.search.SeriesSearchScreen
import com.changyow.mediadler.ui.settings.SettingsScreen
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import com.changyow.mediadler.ui.transcribe.TranscriptHistoryScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_RETRY_DOWNLOAD = "retry_download_task"
        const val EXTRA_OPEN_POST_ARCHIVES = "open_post_archives"
    }

    private var archiveOpenRequest by mutableIntStateOf(0)

    override fun onStart() {
        super.onStart()
        if (appContainer.downloadQueue.hasQueued()) com.changyow.mediadler.download.DownloadService.start(this)
        appContainer.sharingController.resume(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleDownloadAction(intent)
        handleArchiveAction(intent)

        val manager = appContainer.transcriptionManager
        // Persisted jobs load off the main thread; wait for that before deciding what to resume/open,
        // otherwise we'd read an empty queue on a cold launch and skip both actions.
        lifecycleScope.launch {
            manager.awaitHydrated()
            // Resume a job interrupted by a previous process death.
            if (manager.hasPending()) TranscriptionService.start(this@MainActivity)
            // A finished-but-unseen transcript jumps straight to its result.
            if (archiveOpenRequest == 0) manager.firstUnseenCompleted()?.let { TranscribeActivity.start(this@MainActivity, it.id) }
        }

        setContent {
            MediaDlerTheme { AppNavHost(archiveOpenRequest) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDownloadAction(intent)
        handleArchiveAction(intent)
    }

    private fun handleDownloadAction(intent: Intent) {
        val taskId = intent.getStringExtra(EXTRA_RETRY_DOWNLOAD) ?: return
        intent.removeExtra(EXTRA_RETRY_DOWNLOAD)
        if (appContainer.downloadQueue.retry(taskId)) {
            com.changyow.mediadler.download.DownloadService.start(this)
        }
    }

    private fun handleArchiveAction(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_OPEN_POST_ARCHIVES, false)) return
        intent.removeExtra(EXTRA_OPEN_POST_ARCHIVES)
        archiveOpenRequest++
    }
}

@Composable
private fun AppNavHost(archiveOpenRequest: Int) {
    RequestNotificationPermission()
    val navController = rememberNavController()
    val entry by navController.currentBackStackEntryAsState()
    val destinations = listOf(
        Triple("home", "下載", Icons.Filled.Download),
        Triple("search", "搜尋", Icons.Filled.Search),
        Triple("transcripts", "轉錄記錄", Icons.AutoMirrored.Filled.Subject),
        Triple("archives", "貼文", Icons.Outlined.Bookmarks),
        Triple("settings", "設定", Icons.Filled.Settings),
    )
    fun navigate(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    LaunchedEffect(archiveOpenRequest) {
        if (archiveOpenRequest != 0 && navController.currentDestination?.route != "archives") navigate("archives")
    }
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            NavigationBar {
                destinations.forEach { (route, label, icon) ->
                    val selected = entry?.destination?.route == route
                    NavigationBarItem(
                        selected = selected,
                        onClick = { if (!selected) navigate(route) },
                        icon = { Icon(icon, contentDescription = null) },
                        label = { Text(label) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
        ) {
            composable("home") { HomeScreen() }
            composable("archives") { PostArchiveScreen() }
            composable("search") { SeriesSearchScreen() }
            composable("settings") { SettingsScreen() }
            composable("transcripts") { TranscriptHistoryScreen() }
        }
    }
}
