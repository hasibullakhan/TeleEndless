package com.awd.teledrive.ui.navigation

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.navArgument
import com.awd.teledrive.R
import com.awd.teledrive.core.DeviceLock
import com.awd.teledrive.ui.screens.auth.LoginScreen
import com.awd.teledrive.ui.screens.home.HomeScreen
import com.awd.teledrive.ui.screens.gallery.GalleryBackupSettingsScreen
import com.awd.teledrive.ui.screens.gallery.GalleryScreen
import com.awd.teledrive.ui.screens.preview.PdfViewerScreen
import com.awd.teledrive.ui.screens.preview.PreviewScreen
import com.awd.teledrive.ui.screens.preview.TextViewerScreen
import com.awd.teledrive.ui.screens.preview.VideoPlayerScreen
import com.awd.teledrive.ui.screens.security.AppLockScreen
import com.awd.teledrive.ui.screens.security.SecurityViewModel
import com.awd.teledrive.ui.screens.settings.AboutScreen
import com.awd.teledrive.ui.screens.settings.CacheDetailsScreen
import com.awd.teledrive.ui.screens.settings.CloudAnalysisScreen
import com.awd.teledrive.ui.screens.settings.ProfileScreen
import com.awd.teledrive.ui.screens.settings.SettingsScreen
import com.awd.teledrive.ui.screens.starred.StarredScreen
import com.awd.teledrive.ui.screens.transfers.TransfersScreen
import java.net.URLDecoder
import java.net.URLEncoder

sealed class Screen(val route: String, val icon: ImageVector? = null, val labelRes: Int? = null) {
    object Security : Screen("security")
    object Login : Screen("login")
    object Home : Screen("home", Icons.Default.Home, R.string.home)
    object Starred : Screen("starred", Icons.Default.Star, R.string.starred)
    object Gallery : Screen("gallery", Icons.Default.PhotoLibrary, R.string.gallery)
    object GalleryBackupSettings : Screen("gallery_backup_settings")
    object GalleryTrash : Screen("gallery_trash")
    object GalleryStopped : Screen("gallery_stopped")
    object GalleryViewer : Screen("gallery_viewer/{key}") {
        fun createRoute(key: String) = "gallery_viewer/${android.net.Uri.encode(key)}"
    }
    /** Settings opened once on the first Gallery visit, scrolled to the "Gallery backup" row. */
    object SettingsGallery : Screen("settings_gallery")
    object Transfers : Screen("transfers", Icons.Default.SwapVert, R.string.transfers)
    object Settings : Screen("settings", Icons.Default.Settings, R.string.settings)
    object Profile : Screen("profile")
    object About : Screen("about")
    object CacheDetails : Screen("cache_details")
    object CloudAnalysis : Screen("cloud_analysis")
    object Feedback : Screen("feedback")
    object SecureStorage : Screen("secure_storage")
    object Vault : Screen("vault")
    object Preview : Screen("preview/{chatId}/{fileId}?isMediaOnly={isMediaOnly}&virtualParentId={virtualParentId}") {
        fun createRoute(chatId: Long, fileId: Long, isMediaOnly: Boolean = false, virtualParentId: String = "0") = 
            "preview/$chatId/$fileId?isMediaOnly=$isMediaOnly&virtualParentId=$virtualParentId"
    }
    object VideoPlayer : Screen("video_player/{path}") {
        fun createRoute(path: String) = "video_player/${URLEncoder.encode(path, "UTF-8")}"
    }
    object PdfViewer : Screen("pdf_viewer/{path}") {
        fun createRoute(path: String) = "pdf_viewer/${URLEncoder.encode(path, "UTF-8")}"
    }
    object TextViewer : Screen("text_viewer/{path}") {
        fun createRoute(path: String) = "text_viewer/${URLEncoder.encode(path, "UTF-8")}"
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NavGraph(navController: NavHostController) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    
    val securityViewModel: SecurityViewModel = hiltViewModel()
    val loginViewModel: com.awd.teledrive.ui.screens.auth.LoginViewModel = hiltViewModel()
    val settingsViewModel: com.awd.teledrive.ui.screens.settings.SettingsViewModel = hiltViewModel()
    
    val isLocked by securityViewModel.isLocked.collectAsState()
    val loginUiState by loginViewModel.uiState.collectAsState()
    val isSecureActive by securityViewModel.isSecureModeActive.collectAsState(false)
    val pendingSharedFiles by com.awd.teledrive.MainActivity.pendingSharedFiles.collectAsState()
    val isStagingSharedFiles by com.awd.teledrive.MainActivity.isStagingSharedFiles.collectAsState()


    // Automatically bring user to HomeScreen when external files are shared to TeleNest
    LaunchedEffect(pendingSharedFiles, isStagingSharedFiles, currentRoute, isLocked, loginUiState) {
        if ((pendingSharedFiles.isNotEmpty() || isStagingSharedFiles) &&
            !isLocked &&
            loginUiState is com.awd.teledrive.ui.screens.auth.LoginUiState.Success &&
            currentRoute != null &&
            currentRoute != Screen.Home.route &&
            currentRoute != Screen.Login.route &&
            currentRoute != Screen.Security.route
        ) {
            navController.navigate(Screen.Home.route) {
                popUpTo(Screen.Home.route) { inclusive = false }
                launchSingleTop = true
            }
        }
    }

    // Auto-navigate to Login if session is lost (Logged Out)
    LaunchedEffect(loginUiState, currentRoute) {
        if (currentRoute != null &&
            loginUiState !is com.awd.teledrive.ui.screens.auth.LoginUiState.Success &&
            loginUiState !is com.awd.teledrive.ui.screens.auth.LoginUiState.Loading &&
            currentRoute != Screen.Login.route && 
            currentRoute != Screen.Security.route) {
            
            navController.navigate(Screen.Login.route) {
                popUpTo(0) { inclusive = true }
            }
        }
    }

    val bottomNavScreens = listOf(Screen.Home, Screen.Gallery, Screen.Starred)
    // The bottom bar hides while the keyboard is open, so the screen keeps its room for typing.
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    val imeVisible = WindowInsets.isImeVisible
    val shouldShowBottomBar = currentRoute in bottomNavScreens.map { it.route } && currentRoute != Screen.SecureStorage.route && !imeVisible

    Scaffold(
        bottomBar = {
            if (shouldShowBottomBar) {
                val context = LocalContext.current
                val activity = context as? FragmentActivity

                fun goTo(route: String) {
                    if (currentRoute != route) {
                        navController.navigate(route) {
                            popUpTo(Screen.Home.route) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                }

                SlimBottomBar(
                    items = bottomNavScreens.map { screen ->
                        SlimNavItem(
                            icon = screen.icon!!,
                            label = stringResource(screen.labelRes!!),
                            selected = currentRoute == screen.route,
                            onClick = { goTo(screen.route) },
                            // Long-press on Home opens the hidden Secure Storage (unchanged behaviour).
                            onLongClick = if (screen != Screen.Home) null else {
                                {
                                    if (isSecureActive) {
                                        securityViewModel.lockSecureMode()
                                        android.widget.Toast.makeText(context, context.getString(R.string.secure_mode_disabled), android.widget.Toast.LENGTH_SHORT).show()
                                    } else if (activity != null && DeviceLock.isAvailable(context)) {
                                        securityViewModel.onAuthStarted()
                                        DeviceLock.authenticate(
                                            activity = activity,
                                            title = context.getString(R.string.unlock_secure_folder),
                                            subtitle = context.getString(R.string.app_lock_prompt_subtitle),
                                            onSuccess = {
                                                securityViewModel.onAuthFinished()
                                                securityViewModel.openSecureVault()
                                                navController.navigate(Screen.SecureStorage.route)
                                            },
                                            onFailure = { _, _ -> securityViewModel.onAuthFinished() }
                                        )
                                    } else {
                                        // No phone screen lock to verify with: open directly.
                                        securityViewModel.openSecureVault()
                                        navController.navigate(Screen.SecureStorage.route)
                                    }
                                }
                            }
                        )
                    }
                )
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Login.route, // Default, will be redirected by LaunchedEffects if needed
            enterTransition = {
                androidx.compose.animation.fadeIn(animationSpec = androidx.compose.animation.core.tween(180)) +
                    androidx.compose.animation.slideInHorizontally(animationSpec = androidx.compose.animation.core.tween(200)) { it / 20 }
            },
            exitTransition = {
                androidx.compose.animation.fadeOut(animationSpec = androidx.compose.animation.core.tween(140))
            },
            popEnterTransition = {
                androidx.compose.animation.fadeIn(animationSpec = androidx.compose.animation.core.tween(180)) +
                    androidx.compose.animation.slideInHorizontally(animationSpec = androidx.compose.animation.core.tween(200)) { -it / 20 }
            },
            popExitTransition = {
                androidx.compose.animation.fadeOut(animationSpec = androidx.compose.animation.core.tween(140))
            },
            modifier = Modifier.padding(
                bottom = if (shouldShowBottomBar) innerPadding.calculateBottomPadding() else 0.dp
            )
        ) {
            composable(Screen.Login.route) {
                LoginScreen(
                    onLoginSuccess = {
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Login.route) { inclusive = true }
                        }
                    }
                )
            }
            composable(Screen.Home.route) {
                HomeScreen(
                    onNavigateToTransfers = { navController.navigate(Screen.Transfers.route) },
                    onNavigateToSettings = { navController.navigate(Screen.Settings.route) },
                    onNavigateToProfile = { navController.navigate(Screen.Profile.route) },
                    onNavigateToCloudAnalysis = { navController.navigate(Screen.CloudAnalysis.route) },
                    onNavigateToVault = { navController.navigate(Screen.Vault.route) { launchSingleTop = true } },
                    onNavigateToPreview = { file -> 
                        navController.navigate(Screen.Preview.createRoute(file.parentChatId, file.id, virtualParentId = file.virtualParentId ?: "0"))
                    }
                )
            }
            composable(Screen.Starred.route) {
                StarredScreen(
                    onOpenFolder = { folder ->
                        com.awd.teledrive.MainActivity.openStarredFolder(folder)
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Home.route)
                            launchSingleTop = true
                        }
                    },
                    onBack = { navController.popBackStack() },
                    onNavigateToPreview = { file -> 
                        navController.navigate(Screen.Preview.createRoute(file.parentChatId, file.id, virtualParentId = file.virtualParentId ?: "0"))
                    }
                )
            }
            composable(Screen.Gallery.route) {
                GalleryScreen(
                    onOpenItem = { key -> navController.navigate(Screen.GalleryViewer.createRoute(key)) },
                    onOpenBackupSettings = { navController.navigate(Screen.GalleryBackupSettings.route) },
                    onFirstVisitSetup = {
                        navController.navigate(Screen.SettingsGallery.route) { launchSingleTop = true }
                    },
                    onOpenTrash = { navController.navigate(Screen.GalleryTrash.route) { launchSingleTop = true } }
                )
            }
            composable(
                route = Screen.GalleryViewer.route,
                arguments = listOf(navArgument("key") { type = NavType.StringType })
            ) { entry ->
                val key = entry.arguments?.getString("key").orEmpty() // Navigation decodes it
                // The Gallery's own ViewModel (the grid stays below in the back stack), so the viewer
                // swipes through exactly what the grid shows.
                val galleryEntry = remember(entry) {
                    try { navController.getBackStackEntry(Screen.Gallery.route) } catch (_: IllegalArgumentException) { null }
                }
                if (galleryEntry == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    val galleryViewModel: com.awd.teledrive.ui.screens.gallery.GalleryViewModel = hiltViewModel(galleryEntry)
                    val live by galleryViewModel.sections.collectAsState()
                    val items = remember(galleryViewModel, live.isEmpty()) {
                        galleryViewModel.viewerItems.ifEmpty { live.flatMap { it.items } }
                    }
                    com.awd.teledrive.ui.screens.gallery.GalleryViewerScreen(
                        items = items,
                        startKey = key,
                        viewModel = galleryViewModel,
                        onBack = { navController.popBackStack() }
                    )
                }
            }
            composable(Screen.GalleryBackupSettings.route) {
                GalleryBackupSettingsScreen(
                    onBack = { navController.popBackStack() },
                    onOpenTrash = { navController.navigate(Screen.GalleryTrash.route) { launchSingleTop = true } },
                    onOpenStopped = { navController.navigate(Screen.GalleryStopped.route) { launchSingleTop = true } },
                    onSetupComplete = {
                        // Back to the Gallery tab (also when setup was reached through Settings).
                        if (!navController.popBackStack(Screen.Gallery.route, inclusive = false)) {
                            navController.popBackStack()
                        }
                    }
                )
            }
            composable(Screen.GalleryTrash.route) {
                com.awd.teledrive.ui.screens.gallery.GalleryTrashScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.GalleryStopped.route) {
                com.awd.teledrive.ui.screens.gallery.GalleryStoppedScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.SettingsGallery.route) {
                SettingsScreen(
                    onBack = { navController.popBackStack() },
                    onNavigateToFeedback = { navController.navigate(Screen.Feedback.route) },
                    onNavigateToCacheDetails = { navController.navigate(Screen.CacheDetails.route) },
                    onNavigateToCloudAnalysis = { navController.navigate(Screen.CloudAnalysis.route) },
                    onNavigateToAbout = { navController.navigate(Screen.About.route) },
                    onNavigateToProfile = { navController.navigate(Screen.Profile.route) },
                    onNavigateToGalleryBackup = { navController.navigate(Screen.GalleryBackupSettings.route) },
                    focusGallery = true
                )
            }
            composable(Screen.Transfers.route) {
                TransfersScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    onBack = { navController.popBackStack() },
                    onNavigateToFeedback = { navController.navigate(Screen.Feedback.route) },
                    onNavigateToCacheDetails = { navController.navigate(Screen.CacheDetails.route) },
                    onNavigateToCloudAnalysis = { navController.navigate(Screen.CloudAnalysis.route) },
                    onNavigateToAbout = { navController.navigate(Screen.About.route) },
                    onNavigateToProfile = { navController.navigate(Screen.Profile.route) },
                    onNavigateToGalleryBackup = { navController.navigate(Screen.GalleryBackupSettings.route) }
                )
            }
            composable(Screen.Profile.route) {
                ProfileScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.About.route) {
                AboutScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.CacheDetails.route) {
                CacheDetailsScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.CloudAnalysis.route) {
                CloudAnalysisScreen(
                    onBack = { navController.popBackStack() },
                    onOpenBin = {
                        com.awd.teledrive.MainActivity.openHomeSection(
                            com.awd.teledrive.ui.screens.home.HomeSection.TRASH
                        )
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Home.route)
                            launchSingleTop = true
                        }
                    }
                )
            }
            composable(Screen.Feedback.route) {
                com.awd.teledrive.ui.screens.feedback.FeedbackScreen(onBack = { navController.popBackStack() })
            }
            composable(Screen.Vault.route) {
                com.awd.teledrive.ui.screens.vault.VaultScreen(
                    onBack = { navController.popBackStack() },
                    onOpenVideo = { path -> navController.navigate(Screen.VideoPlayer.createRoute(path)) },
                    onOpenPdf = { path -> navController.navigate(Screen.PdfViewer.createRoute(path)) },
                    onOpenText = { path -> navController.navigate(Screen.TextViewer.createRoute(path)) }
                )
            }
            composable(Screen.SecureStorage.route) {
                com.awd.teledrive.ui.screens.security.SecureStorageScreen(
                    onBack = { 
                        navController.popBackStack()
                        securityViewModel.lockSecureMode()
                    },
                    onNavigateToPreview = { file ->
                        navController.navigate(Screen.Preview.createRoute(file.parentChatId, file.id, virtualParentId = file.virtualParentId ?: "0"))
                    },
                    onNavigateToTransfers = { navController.navigate(Screen.Transfers.route) }
                )
            }
            composable(
                route = Screen.Preview.route,
                arguments = listOf(
                    navArgument("chatId") { type = NavType.LongType },
                    navArgument("fileId") { type = NavType.LongType },
                    navArgument("isMediaOnly") { type = NavType.BoolType; defaultValue = false },
                    navArgument("virtualParentId") { type = NavType.StringType; defaultValue = "0" }
                )
            ) {
                PreviewScreen(
                    onBack = { navController.popBackStack() },
                    onOpenPlayer = { path -> navController.navigate(Screen.VideoPlayer.createRoute(path)) },
                    onOpenPdf = { path -> navController.navigate(Screen.PdfViewer.createRoute(path)) },
                    onOpenText = { path -> navController.navigate(Screen.TextViewer.createRoute(path)) }
                )
            }
            composable(
                route = Screen.VideoPlayer.route,
                arguments = listOf(navArgument("path") { type = NavType.StringType })
            ) { backStackEntry ->
                val path = backStackEntry.arguments?.getString("path")?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
                VideoPlayerScreen(url = path, onBack = { navController.popBackStack() })
            }
            composable(
                route = Screen.PdfViewer.route,
                arguments = listOf(navArgument("path") { type = NavType.StringType })
            ) { backStackEntry ->
                val path = backStackEntry.arguments?.getString("path")?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
                PdfViewerScreen(filePath = path, onBack = { navController.popBackStack() })
            }
            composable(
                route = Screen.TextViewer.route,
                arguments = listOf(navArgument("path") { type = NavType.StringType })
            ) { backStackEntry ->
                val path = backStackEntry.arguments?.getString("path")?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
                TextViewerScreen(filePath = path, onBack = { navController.popBackStack() })
            }
        }
    }

    // Start-up cover with the logo until the app knows the account state and Home has its folders
    // (at most a few seconds). Shown once per app start.
    val homeReady by StartupGate.homeReady.collectAsState()
    var startupOver by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val startupSplashNeeded = !startupOver && when (loginUiState) {
        is com.awd.teledrive.ui.screens.auth.LoginUiState.Loading -> true
        is com.awd.teledrive.ui.screens.auth.LoginUiState.Success -> !homeReady
        else -> false
    }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(STARTUP_SPLASH_MAX_MS)
        startupOver = true
    }
    LaunchedEffect(startupSplashNeeded, loginUiState) {
        if (!startupSplashNeeded && loginUiState !is com.awd.teledrive.ui.screens.auth.LoginUiState.Loading) startupOver = true
    }
    StartupSplash(visible = startupSplashNeeded)

    if (isLocked) {
        AppLockScreen(viewModel = securityViewModel)
    }

}

/** The start-up cover never stays longer than this, whatever is still loading. */
private const val STARTUP_SPLASH_MAX_MS = 6_000L
