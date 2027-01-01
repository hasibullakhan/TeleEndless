package com.awd.teledrive.ui.screens.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Phonelink
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import com.awd.teledrive.R
import com.awd.teledrive.core.DeviceLock
import com.awd.teledrive.data.repository.SettingsRepository
import com.awd.teledrive.data.repository.TelegramUserProfile
import com.awd.teledrive.data.repository.UpdateState
import com.awd.teledrive.ui.screens.home.HomeViewModel
import com.awd.teledrive.ui.screens.security.SecurityViewModel
import com.awd.teledrive.ui.theme.TeledriveTheme
import com.awd.teledrive.ui.theme.ThemeViewModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AppLanguageOption(
    val code: String,
    val displayName: String
)

val SUPPORTED_APP_LANGUAGES = listOf(
    AppLanguageOption("en", "English"),
    AppLanguageOption("zh", "中文 (Chinese)"),
    AppLanguageOption("hi", "हिन्दी (Hindi)"),
    AppLanguageOption("es", "Español (Spanish)"),
    AppLanguageOption("fr", "Français (French)"),
    AppLanguageOption("ar", "العربية (Arabic)"),
    AppLanguageOption("pt", "Português (Portuguese)"),
    AppLanguageOption("ru", "Русский (Russian)"),
    AppLanguageOption("ur", "اردو (Urdu)"),
    AppLanguageOption("de", "Deutsch (German)"),
    AppLanguageOption("bn", "বাংলা (Bengali)")
)

fun getLanguageDisplayName(code: String): String {
    val normalized = code.lowercase(Locale.ROOT).substringBefore("-")
    return SUPPORTED_APP_LANGUAGES.firstOrNull { it.code == normalized }?.displayName ?: "English"
}

data class SettingsUiState(
    val isDarkMode: Boolean,
    val themeMode: Boolean? = null,
    val themeColor: Color,
    val isAppLockEnabled: Boolean,
    val appLockDelayMs: Long = 60_000L,
    val totalStorageUsed: Long,
    val isStorageUsageLoaded: Boolean = true,
    val internalCacheSize: Long,
    val cacheSizeLimit: Long,
    val currentLanguage: String,
    val downloadUri: String?,
    val versionName: String,
    val versionCode: Long,
    val updateState: UpdateState,
    val userProfile: TelegramUserProfile? = null
)

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onNavigateToFeedback: () -> Unit,
    onNavigateToCacheDetails: () -> Unit,
    onNavigateToCloudAnalysis: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToProfile: () -> Unit = {},
    onNavigateToGalleryBackup: () -> Unit = {},
    /** True when opened from the first Gallery visit: scroll to and highlight the Gallery backup row. */
    focusGallery: Boolean = false,
    viewModel: SettingsViewModel = hiltViewModel(),
    themeViewModel: ThemeViewModel = hiltViewModel(),
    securityViewModel: SecurityViewModel = hiltViewModel(),
    homeViewModel: HomeViewModel = hiltViewModel(),
    galleryBackupViewModel: com.awd.teledrive.ui.screens.gallery.GalleryBackupViewModel = hiltViewModel()
) {
    val gallerySettings by galleryBackupViewModel.settings.collectAsState()
    val galleryActive = gallerySettings.setupDone && gallerySettings.enabled
    val galleryRowSubtitle = when {
        !gallerySettings.setupDone -> stringResource(R.string.gallery_settings_row_not_set_up)
        !gallerySettings.enabled -> stringResource(R.string.gallery_settings_row_paused)
        gallerySettings.mode == com.awd.teledrive.gallery.GalleryPolicy.FolderMode.ALL -> stringResource(R.string.gallery_settings_row_on_all)
        else -> androidx.compose.ui.res.pluralStringResource(
            R.plurals.gallery_settings_row_on_selected,
            gallerySettings.selectedBuckets.size,
            gallerySettings.selectedBuckets.size
        )
    }
    val isDarkMode by themeViewModel.isDarkMode.collectAsState()
    val themeColor by themeViewModel.themeColor.collectAsState()
    val isAppLockEnabled by securityViewModel.isAppLockEnabled.collectAsState()
    val appLockDelayMs by securityViewModel.lockDelayMs.collectAsState()
    val totalStorageUsed by homeViewModel.totalStorageUsed.collectAsState()
    val isStorageUsageLoaded by homeViewModel.isStorageUsageLoaded.collectAsState()
    val internalCacheSize by viewModel.internalCacheSize.collectAsState()
    val cacheSizeLimit by viewModel.cacheSizeLimit.collectAsState()
    val currentLanguage by viewModel.currentLanguage.collectAsState()
    val downloadUri by viewModel.downloadUri.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val isThumbnailAutoDownloadEnabled by viewModel.isThumbnailAutoDownloadEnabled.collectAsState()
    val showCacheWarning by viewModel.showCacheWarning.collectAsState()
    val showSecureStorageWarning by viewModel.showSecureStorageWarning.collectAsState()
    val userProfile by viewModel.userProfile.collectAsState()

    val context = LocalContext.current
    var showNeedScreenLock by remember { mutableStateOf(false) }

    // App lock uses the phone's own screen lock. Turning it on or off asks for that lock once,
    // so nobody holding an unlocked phone can silently switch it off.
    val requestAppLockChange: (Boolean) -> Unit = { enable ->
        val activity = context as? androidx.fragment.app.FragmentActivity
        if (!DeviceLock.isAvailable(context)) {
            if (enable) showNeedScreenLock = true else securityViewModel.setAppLockEnabled(false)
        } else if (activity != null) {
            securityViewModel.onAuthStarted()
            DeviceLock.authenticate(
                activity = activity,
                title = context.getString(if (enable) R.string.app_lock_confirm_enable else R.string.app_lock_confirm_disable),
                subtitle = context.getString(R.string.app_lock_prompt_subtitle),
                onSuccess = {
                    securityViewModel.onAuthFinished()
                    securityViewModel.setAppLockEnabled(enable)
                    Toast.makeText(
                        context,
                        context.getString(if (enable) R.string.app_lock_enabled_toast else R.string.app_lock_disabled_toast),
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onFailure = { _, _ -> securityViewModel.onAuthFinished() }
            )
        }
    }

    if (showNeedScreenLock) {
        AlertDialog(
            onDismissRequest = { showNeedScreenLock = false },
            icon = { Icon(Icons.Default.Lock, contentDescription = null) },
            title = { Text(stringResource(R.string.app_lock_need_screen_lock_title)) },
            text = { Text(stringResource(R.string.app_lock_need_screen_lock_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    showNeedScreenLock = false
                    try {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS))
                    } catch (_: Exception) {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
                    }
                }) { Text(stringResource(R.string.open_phone_settings)) }
            },
            dismissButton = {
                TextButton(onClick = { showNeedScreenLock = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    val uiState = SettingsUiState(
        isDarkMode = isDarkMode ?: isSystemInDarkTheme(),
        themeMode = isDarkMode,
        themeColor = themeColor,
        isAppLockEnabled = isAppLockEnabled,
        appLockDelayMs = appLockDelayMs,
        totalStorageUsed = totalStorageUsed,
        isStorageUsageLoaded = isStorageUsageLoaded,
        internalCacheSize = internalCacheSize,
        cacheSizeLimit = cacheSizeLimit,
        currentLanguage = currentLanguage,
        downloadUri = downloadUri,
        versionName = viewModel.versionName,
        versionCode = viewModel.versionCode,
        updateState = updateState,
        userProfile = userProfile
    )

    val diagCoroutineScope = rememberCoroutineScope()
    var showDiagnosticsSheet by remember { mutableStateOf(false) }
    var diagScope by remember { mutableStateOf(com.awd.teledrive.core.diagnostics.ExportScope.STANDARD_14D) }
    var diagFilenameMode by remember { mutableStateOf(com.awd.teledrive.core.diagnostics.FilenameMode.EXCLUDED) }
    var diagPreview by remember { mutableStateOf<com.awd.teledrive.core.diagnostics.DiagnosticsPreviewInfo?>(null) }
    var diagBusy by remember { mutableStateOf(false) }
    var pendingSafContent by remember { mutableStateOf<String?>(null) }
    var lastSavedDiagInfo by remember { mutableStateOf<Pair<String, android.net.Uri?>?>(null) }

    LaunchedEffect(showDiagnosticsSheet, diagScope, diagFilenameMode) {
        if (!showDiagnosticsSheet) return@LaunchedEffect
        diagPreview = null
        diagPreview = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            viewModel.buildDiagnosticsPreview(diagScope, diagFilenameMode)
        }
    }

    fun launchShareFile(scopeToShare: com.awd.teledrive.core.diagnostics.ExportScope, fnMode: com.awd.teledrive.core.diagnostics.FilenameMode) {
        diagCoroutineScope.launch {
            diagBusy = true
            try {
                val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    viewModel.exportDiagnosticsFile(scopeToShare, fnMode)
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
                val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, "TeleEndless Diagnostics v${uiState.versionName}")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                showDiagnosticsSheet = false
                context.startActivity(android.content.Intent.createChooser(share, context.getString(R.string.diag_share_btn)))
            } catch (_: Throwable) {
                Toast.makeText(context, context.getString(R.string.diag_share_failed), Toast.LENGTH_LONG).show()
            } finally {
                diagBusy = false
            }
        }
    }

    fun openSavedUri(uri: android.net.Uri?) {
        if (uri == null) return
        runCatching {
            val viewIntent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/plain")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(android.content.Intent.createChooser(viewIntent, context.getString(R.string.diag_open_action)))
        }.onFailure {
            Toast.makeText(context, context.getString(R.string.diag_open_failed), Toast.LENGTH_SHORT).show()
        }
    }

    fun shareSavedUriOrRebuild(uri: android.net.Uri?) {
        if (uri != null) {
            val ok = runCatching {
                val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, "TeleEndless Diagnostics v${uiState.versionName}")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(android.content.Intent.createChooser(share, context.getString(R.string.diag_share_action)))
            }.isSuccess
            if (ok) return
        }
        launchShareFile(diagScope, diagFilenameMode)
    }

    val safDiagnosticsLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val content = pendingSafContent
        pendingSafContent = null
        if (uri == null || content == null) return@rememberLauncherForActivityResult
        diagCoroutineScope.launch {
            diagBusy = true
            try {
                val writeRes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    viewModel.writeDiagnosticsToSafUri(uri, content)
                }
                writeRes.fold(
                    onSuccess = {
                        showDiagnosticsSheet = false
                        val msg = context.getString(R.string.diag_saved_saf)
                        lastSavedDiagInfo = msg to uri
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    },
                    onFailure = { err ->
                        Toast.makeText(
                            context,
                            context.getString(R.string.diag_save_failed, err.message ?: "IO error"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                )
            } finally {
                diagBusy = false
            }
        }
    }

    if (showDiagnosticsSheet) {
        DiagnosticsPreviewSheet(
            preview = diagPreview,
            scope = diagScope,
            filenameMode = diagFilenameMode,
            busy = diagBusy,
            onScopeChange = { diagScope = it },
            onFilenameModeChange = { diagFilenameMode = it },
            onSaveToDownloads = {
                diagCoroutineScope.launch {
                    diagBusy = true
                    try {
                        val (saveResult, content) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            viewModel.saveDiagnosticsToDownloads(diagScope, diagFilenameMode)
                        }
                        when (saveResult) {
                            is com.awd.teledrive.core.diagnostics.DiagnosticsSaveResult.SavedMediaStore -> {
                                showDiagnosticsSheet = false
                                val msg = context.getString(R.string.diag_saved_downloads, saveResult.relativePath)
                                lastSavedDiagInfo = msg to android.net.Uri.parse(saveResult.uriString)
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                            is com.awd.teledrive.core.diagnostics.DiagnosticsSaveResult.RequiresSafPicker -> {
                                pendingSafContent = content
                                safDiagnosticsLauncher.launch(saveResult.suggestedName)
                            }
                            is com.awd.teledrive.core.diagnostics.DiagnosticsSaveResult.Failed -> {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.diag_save_failed, saveResult.reason),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    } catch (t: Throwable) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.diag_save_failed, t.message ?: t.javaClass.simpleName),
                            Toast.LENGTH_LONG
                        ).show()
                    } finally {
                        diagBusy = false
                    }
                }
            },
            onShare = { launchShareFile(diagScope, diagFilenameMode) },
            onClearDiagnostics = {
                diagCoroutineScope.launch {
                    diagBusy = true
                    try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            viewModel.clearDiagnostics()
                        }
                        lastSavedDiagInfo = null
                        Toast.makeText(context, context.getString(R.string.diag_cleared_toast), Toast.LENGTH_SHORT).show()
                        diagPreview = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            viewModel.buildDiagnosticsPreview(diagScope, diagFilenameMode)
                        }
                    } finally {
                        diagBusy = false
                    }
                }
            },
            onDismiss = { if (!diagBusy) showDiagnosticsSheet = false }
        )
    }

    val restore by viewModel.driveRepository.restoreStatus.collectAsState()
    val verified by viewModel.driveRepository.lastVerifiedAtMs.collectAsState()
    val detail by viewModel.driveRepository.driveStateDetail.collectAsState()
    val verifiedTime = if (verified > 0) java.text.DateFormat.getDateTimeInstance().format(java.util.Date(verified)) else ""
    SettingsContent(
        driveState = com.awd.teledrive.data.repository.driveStateText(restore, verifiedTime, detail),
        retryDrive = viewModel.driveRepository::retryManifestSync,
        uiState = uiState,
        isThumbnailAutoDownloadEnabled = isThumbnailAutoDownloadEnabled,
        galleryRowSubtitle = galleryRowSubtitle,
        galleryActive = galleryActive,
        focusGallery = focusGallery,
        onNavigateToGalleryBackup = onNavigateToGalleryBackup,
        onBack = onBack,
        onLogout = {
            viewModel.logout {
                val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                intent?.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                (context as? android.app.Activity)?.finish()
            }
        },
        onOpenDiagnosticsPreview = {
            com.awd.teledrive.core.CrashLog.recordUserAction("open_diagnostics_preview")
            showDiagnosticsSheet = true
        },
        onShareDiagnosticsDirect = {
            com.awd.teledrive.core.CrashLog.recordUserAction("share_diagnostics_direct")
            showDiagnosticsSheet = true
        },
        savedDiagnosticsMessage = lastSavedDiagInfo?.first,
        onOpenSavedDiagnostics = { openSavedUri(lastSavedDiagInfo?.second) },
        onShareSavedDiagnostics = { shareSavedUriOrRebuild(lastSavedDiagInfo?.second) },
        onDismissSavedDiagnostics = { lastSavedDiagInfo = null },
        onNavigateToCacheDetails = onNavigateToCacheDetails,
        onNavigateToCloudAnalysis = onNavigateToCloudAnalysis,
        onNavigateToAbout = onNavigateToAbout,
        onNavigateToProfile = onNavigateToProfile,
        onSetDarkMode = { themeViewModel.setDarkMode(it) },
        onSetThemeColor = { themeViewModel.setThemeColor(it) },
        onSetAppLockEnabled = requestAppLockChange,
        onSetAppLockDelay = { securityViewModel.setLockDelayMs(it) },
        onNavigateToFeedback = onNavigateToFeedback,
        onClearCache = viewModel::clearCache,
        onSetLanguage = viewModel::setLanguage,
        onSetDownloadUri = viewModel::setDownloadUri,
        onSetCacheSizeLimit = viewModel::setCacheSizeLimit,
        onSetThumbnailAutoDownload = viewModel::setThumbnailAutoDownloadEnabled,
        showCacheWarning = showCacheWarning,
        onDismissCacheWarning = viewModel::dismissCacheWarning,
        showSecureStorageWarning = showSecureStorageWarning,
        onDismissSecureStorageWarning = viewModel::dismissSecureStorageWarning,
    )
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SettingsContent(
    uiState: SettingsUiState,
    isThumbnailAutoDownloadEnabled: Boolean,
    showCacheWarning: Boolean,
    galleryRowSubtitle: String = "",
    galleryActive: Boolean = false,
    focusGallery: Boolean = false,
    onNavigateToGalleryBackup: () -> Unit = {},
    onBack: () -> Unit,
    onLogout: () -> Unit,
    onOpenDiagnosticsPreview: () -> Unit = {},
    onShareDiagnosticsDirect: () -> Unit = {},
    savedDiagnosticsMessage: String? = null,
    onOpenSavedDiagnostics: () -> Unit = {},
    onShareSavedDiagnostics: () -> Unit = {},
    onDismissSavedDiagnostics: () -> Unit = {},
    onNavigateToCacheDetails: () -> Unit,
    onNavigateToCloudAnalysis: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToProfile: () -> Unit = {},
    onSetDarkMode: (Boolean?) -> Unit,
    onSetThemeColor: (Color) -> Unit,
    onSetAppLockEnabled: (Boolean) -> Unit,
    onSetAppLockDelay: (Long) -> Unit = {},
    onNavigateToFeedback: () -> Unit,
    onClearCache: () -> Unit,
    onSetLanguage: (String) -> Unit,
    onSetDownloadUri: (String?) -> Unit,
    onSetCacheSizeLimit: (Long) -> Unit,
    onSetThumbnailAutoDownload: (Boolean) -> Unit,
    onDismissCacheWarning: () -> Unit,
    showSecureStorageWarning: Boolean = false,
    onDismissSecureStorageWarning: () -> Unit = {},
    driveState: String = "",
    retryDrive: () -> Unit = {},
) {
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showLanguageRestartConfirm by remember { mutableStateOf(false) }
    var showCacheSizeDialog by remember { mutableStateOf(false) }
    var showLockDelayDialog by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val scrollState = rememberScrollState()
    // Gallery backup row: on the first Gallery visit, scroll it into view once and highlight it briefly.
    var galleryRowCoords by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    var scrollContentCoords by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    var galleryFocusDone by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(!focusGallery) }
    var galleryHighlight by remember { mutableStateOf(false) }
    LaunchedEffect(galleryRowCoords, scrollContentCoords) {
        if (galleryFocusDone) return@LaunchedEffect
        val row = galleryRowCoords ?: return@LaunchedEffect
        val content = scrollContentCoords ?: return@LaunchedEffect
        if (!row.isAttached || !content.isAttached) return@LaunchedEffect
        // Offset inside the scrolled content, which does not change while scrolling.
        val y = content.localPositionOf(row, androidx.compose.ui.geometry.Offset.Zero).y.toInt()
        galleryFocusDone = true
        scrollState.animateScrollTo((y - 48).coerceAtLeast(0))
        galleryHighlight = true
        kotlinx.coroutines.delay(2200)
        galleryHighlight = false
    }
    val galleryHighlightColor by androidx.compose.animation.animateColorAsState(
        targetValue = if (galleryHighlight) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
        animationSpec = androidx.compose.animation.core.tween(400),
        label = "galleryHighlight"
    )
    var showClearCacheConfirm by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var showThemeRestartConfirm by remember { mutableStateOf(false) }
    var showThemeColorDialog by remember { mutableStateOf(false) }

    val folderLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let {
            val takeFlags: Int = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(it, takeFlags)
            onSetDownloadUri(it.toString())
        }
    }

    if (showLanguageRestartConfirm) {
        AlertDialog(
            onDismissRequest = { showLanguageRestartConfirm = false },
            title = { Text(stringResource(R.string.language_changed_title)) },
            text = { Text(stringResource(R.string.language_changed_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showLanguageRestartConfirm = false
                    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                    intent?.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    (context as? android.app.Activity)?.finish()
                }) { Text(stringResource(R.string.restart_app)) }
            },
            dismissButton = {
                TextButton(onClick = { showLanguageRestartConfirm = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            title = { Text(stringResource(R.string.logout_confirm_title)) },
            text = { Text(stringResource(R.string.logout_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showLogoutConfirm = false
                    onLogout()
                }) { Text(stringResource(R.string.logout), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showClearCacheConfirm) {
        AlertDialog(
            onDismissRequest = { showClearCacheConfirm = false },
            title = { Text(stringResource(R.string.clear_cache_confirm_title)) },
            text = { Text(stringResource(R.string.clear_cache_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    onClearCache()
                    showClearCacheConfirm = false
                    Toast.makeText(context, context.getString(R.string.cache_cleared), Toast.LENGTH_SHORT).show()
                }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearCacheConfirm = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showThemeRestartConfirm) {
        AlertDialog(
            onDismissRequest = { showThemeRestartConfirm = false },
            title = { Text(stringResource(R.string.theme_changed_title)) },
            text = { Text(stringResource(R.string.theme_changed_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showThemeRestartConfirm = false
                    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                    intent?.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    (context as? android.app.Activity)?.finish()
                }) { Text(stringResource(R.string.restart_app)) }
            },
            dismissButton = {
                TextButton(onClick = { showThemeRestartConfirm = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showLanguageDialog) {
        val currentLangNormalized = uiState.currentLanguage.lowercase(Locale.ROOT).substringBefore("-")
        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text(stringResource(R.string.language)) },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                    items(SUPPORTED_APP_LANGUAGES) { langOption ->
                        ListItem(
                            headlineContent = { Text(langOption.displayName) },
                            modifier = Modifier.clickable {
                                onSetLanguage(langOption.code)
                                showLanguageDialog = false
                                showLanguageRestartConfirm = true
                            },
                            trailingContent = {
                                if (currentLangNormalized == langOption.code) {
                                    Icon(Icons.Default.Check, null)
                                }
                            }
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (showCacheSizeDialog) {
        AlertDialog(
            onDismissRequest = { showCacheSizeDialog = false },
            title = { Text(stringResource(R.string.cache_size_limit)) },
            text = {
                Column {
                    SettingsRepository.CACHE_SIZE_OPTIONS.forEach { option: Long ->
                        ListItem(
                            headlineContent = { Text(if (option == 0L) stringResource(R.string.no_limit) else formatSize(option)) },
                            modifier = Modifier.clickable {
                                onSetCacheSizeLimit(option)
                                showCacheSizeDialog = false
                            },
                            trailingContent = {
                                if (uiState.cacheSizeLimit == option) Icon(Icons.Default.Check, null)
                            }
                        )
                    }
                }
            },
            confirmButton = {}
        )
    }

    if (showLockDelayDialog) {
        AlertDialog(
            onDismissRequest = { showLockDelayDialog = false },
            icon = { Icon(Icons.Default.Timer, contentDescription = null) },
            title = { Text(stringResource(R.string.app_lock_delay_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.app_lock_delay_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    com.awd.teledrive.data.secure.APP_LOCK_DELAY_OPTIONS.forEach { option ->
                        val selected = uiState.appLockDelayMs == option
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onSetAppLockDelay(option)
                                    showLockDelayDialog = false
                                }
                                .padding(vertical = 4.dp)
                        ) {
                            RadioButton(selected = selected, onClick = {
                                onSetAppLockDelay(option)
                                showLockDelayDialog = false
                            })
                            Spacer(Modifier.width(8.dp))
                            Text(
                                formatLockDelay(option, context),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLockDelayDialog = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (showThemeColorDialog) {
        AlertDialog(
            onDismissRequest = { showThemeColorDialog = false },
            title = { Text(stringResource(R.string.theme_color)) },
            text = {
                Box(modifier = Modifier.height(280.dp)) {
                    val colors = listOf(
                        Color(0xFF000000), // Solid Pure Black (Default)
                        Color(0xFF24A1DE), Color(0xFF673AB7), Color(0xFF3F51B5),
                        Color(0xFF2196F3), Color(0xFF00BCD4), Color(0xFF009688),
                        Color(0xFF4CAF50), Color(0xFF8BC34A), Color(0xFFFFC107),
                        Color(0xFFFF9800), Color(0xFFFF5722), Color(0xFFE91E63),
                        Color(0xFF9C27B0), Color(0xFF607D8B)
                    )
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(4),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(colors) { color ->
                            Surface(
                                onClick = {
                                    onSetThemeColor(color)
                                    showThemeColorDialog = false
                                },
                                color = color,
                                shape = CircleShape,
                                modifier = Modifier.size(48.dp),
                                border = if (uiState.themeColor == color)
                                    BorderStroke(3.dp, if (color == Color(0xFF000000)) Color(0xFF4285F4) else MaterialTheme.colorScheme.onSurface)
                                else if (color == Color(0xFF000000))
                                    BorderStroke(1.5.dp, MaterialTheme.colorScheme.outlineVariant)
                                else null,
                                tonalElevation = 4.dp
                            ) {
                                if (uiState.themeColor == color) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = null,
                                            tint = Color.White,
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThemeColorDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                colors = TopAppBarDefaults.largeTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                scrollBehavior = scrollBehavior,
                modifier = Modifier.statusBarsPadding()
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(scrollState)
                .onGloballyPositioned { scrollContentCoords = it }
        ) {
            TelegramProfileCardRow(userProfile = uiState.userProfile, onClick = onNavigateToProfile)

            if (showSecureStorageWarning) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = stringResource(R.string.secure_storage_fallback_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.secure_storage_fallback_msg),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = onDismissSecureStorageWarning) {
                                Text(
                                    text = stringResource(R.string.close),
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                        }
                    }
                }
            }

            SettingsSection(title = stringResource(R.string.settings_section_appearance)) {
                ThemeModeSelector(themeMode = uiState.themeMode, onSetDarkMode = onSetDarkMode)
                SettingsClickableRow(
                    icon = Icons.Default.Palette,
                    title = stringResource(R.string.theme_color),
                    subtitle = stringResource(R.string.choose_color_desc),
                    accent = SettingsAccent.Pink,
                    trailing = {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(uiState.themeColor)
                        )
                    },
                    onClick = { showThemeColorDialog = true }
                )
                SettingsClickableRow(
                    icon = Icons.Default.Language,
                    title = stringResource(R.string.language),
                    subtitle = getLanguageDisplayName(uiState.currentLanguage),
                    accent = SettingsAccent.Blue,
                    onClick = { showLanguageDialog = true }
                )
                SettingsToggleRow(
                    icon = Icons.Default.PhotoLibrary,
                    title = stringResource(R.string.auto_download_thumbnails),
                    subtitle = stringResource(R.string.auto_download_thumbnails_desc),
                    checked = isThumbnailAutoDownloadEnabled,
                    accent = SettingsAccent.Teal,
                    onCheckedChange = onSetThumbnailAutoDownload
                )
            }

            SettingsSection(
                title = stringResource(R.string.settings_section_privacy),
                footer = stringResource(R.string.app_lock_footer)
            ) {
                SettingsToggleRow(
                    icon = Icons.Default.Lock,
                    title = stringResource(R.string.app_lock_title),
                    subtitle = stringResource(if (uiState.isAppLockEnabled) R.string.app_lock_desc_on else R.string.app_lock_desc_off),
                    checked = uiState.isAppLockEnabled,
                    accent = SettingsAccent.Violet,
                    onCheckedChange = onSetAppLockEnabled
                )
                if (uiState.isAppLockEnabled) {
                    SettingsClickableRow(
                        icon = Icons.Default.Timer,
                        title = stringResource(R.string.app_lock_delay_title),
                        subtitle = stringResource(R.string.app_lock_delay_subtitle, formatLockDelay(uiState.appLockDelayMs, context)),
                        accent = SettingsAccent.Violet,
                        onClick = { showLockDelayDialog = true }
                    )
                }
            }

            SettingsSection(title = stringResource(R.string.storage)) {
                SettingsClickableRow(
                    icon = Icons.Default.Cloud,
                    title = stringResource(R.string.cloud_usage),
                    subtitle = if (uiState.isStorageUsageLoaded) {
                        stringResource(R.string.cloud_usage_subtitle, formatSize(uiState.totalStorageUsed))
                    } else {
                        stringResource(R.string.cloud_usage_calculating)
                    },
                    accent = SettingsAccent.Blue,
                    onClick = onNavigateToCloudAnalysis
                )
                SettingsClickableRow(
                    icon = Icons.Default.Phonelink,
                    title = stringResource(R.string.internal_cache),
                    subtitle = stringResource(R.string.internal_cache_subtitle, formatSize(uiState.internalCacheSize)),
                    accent = SettingsAccent.Green,
                    onClick = onNavigateToCacheDetails
                )
                SettingsClickableRow(
                    icon = Icons.Default.Storage,
                    title = stringResource(R.string.cache_size_limit),
                    subtitle = if (uiState.cacheSizeLimit == 0L) stringResource(R.string.no_limit) else formatSize(uiState.cacheSizeLimit),
                    accent = SettingsAccent.Amber,
                    onClick = { showCacheSizeDialog = true }
                )
            }

            SettingsSection(title = stringResource(R.string.settings_section_sync)) {
                SettingsClickableRow(
                    icon = Icons.Default.Cloud,
                    title = "Drive state",
                    subtitle = driveState,
                    trailing = { TextButton(onClick = retryDrive) { Text("Retry") } },
                    onClick = retryDrive
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onGloballyPositioned { galleryRowCoords = it }
                        .background(galleryHighlightColor)
                ) {
                    SettingsClickableRow(
                        icon = Icons.Default.PhotoLibrary,
                        title = stringResource(R.string.gallery_backup_title),
                        subtitle = galleryRowSubtitle,
                        accent = SettingsAccent.Indigo,
                        onClick = onNavigateToGalleryBackup
                    )
                }
            }

            SettingsSection(title = stringResource(R.string.downloads)) {
                val downloadPath = if (uiState.downloadUri.isNullOrEmpty()) {
                    stringResource(R.string.download_location_desc)
                } else {
                    android.net.Uri.parse(uiState.downloadUri).path?.substringAfterLast(':') ?: uiState.downloadUri
                }
                SettingsClickableRow(
                    icon = Icons.Default.FolderOpen,
                    title = stringResource(R.string.download_location),
                    subtitle = downloadPath,
                    accent = SettingsAccent.Blue,
                    onClick = { folderLauncher.launch(null) }
                )
                if (!uiState.downloadUri.isNullOrEmpty()) {
                    SettingsClickableRow(
                        icon = Icons.Default.Restore,
                        title = stringResource(R.string.reset_to_default),
                        accent = SettingsAccent.Slate,
                        showArrow = false,
                        onClick = { onSetDownloadUri(null) }
                    )
                }
            }

            SettingsSection(title = stringResource(R.string.settings_section_support)) {
                SettingsClickableRow(
                    icon = Icons.Default.Feedback,
                    title = stringResource(R.string.feedback_title),
                    subtitle = stringResource(R.string.feedback_settings_desc),
                    accent = SettingsAccent.Pink,
                    onClick = onNavigateToFeedback
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.diag_title),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = stringResource(R.string.diag_subtitle_honest),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onOpenDiagnosticsPreview,
                            modifier = Modifier
                                .weight(1.3f)
                                .heightIn(min = 48.dp)
                                .testTag("settings_download_diagnostics_button")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.diag_download_btn), maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onShareDiagnosticsDirect,
                            modifier = Modifier
                                .weight(0.9f)
                                .heightIn(min = 48.dp)
                                .testTag("settings_share_diagnostics_button")
                        ) {
                            Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.diag_share_action), maxLines = 1)
                        }
                    }
                    if (!savedDiagnosticsMessage.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = savedDiagnosticsMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(
                                        onClick = onOpenSavedDiagnostics,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("settings_open_saved_diagnostics_button")
                                    ) {
                                        Text(stringResource(R.string.diag_open_action))
                                    }
                                    TextButton(
                                        onClick = onShareSavedDiagnostics,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("settings_share_saved_diagnostics_button")
                                    ) {
                                        Text(stringResource(R.string.diag_share_action))
                                    }
                                    Spacer(modifier = Modifier.weight(1f))
                                    TextButton(
                                        onClick = onDismissSavedDiagnostics,
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text(stringResource(R.string.close))
                                    }
                                }
                            }
                        }
                    }
                }
                SettingsClickableRow(
                    icon = Icons.Default.Info,
                    title = stringResource(R.string.about_app),
                    subtitle = "v${uiState.versionName} (${uiState.versionCode})",
                    accent = SettingsAccent.Slate,
                    onClick = onNavigateToAbout
                )
            }

            Spacer(modifier = Modifier.height(64.dp))
        }
    }
}

@Composable
private fun TelegramProfileCardRow(
    userProfile: TelegramUserProfile?,
    onClick: () -> Unit
) {
    val avatarFile = userProfile?.avatarPath?.let { File(it) }?.takeIf { it.exists() }
    val subtitleText = when {
        !userProfile?.formattedPhone.isNullOrBlank() && !userProfile?.username.isNullOrBlank() ->
            "${userProfile?.formattedPhone} • @${userProfile?.username}"
        !userProfile?.formattedPhone.isNullOrBlank() -> userProfile?.formattedPhone.orEmpty()
        !userProfile?.username.isNullOrBlank() -> "@${userProfile?.username}"
        else -> stringResource(R.string.tap_to_view_profile)
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(16.dp)
        ) {
            Surface(
                modifier = Modifier.size(60.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface
            ) {
                if (avatarFile != null) {
                    AsyncImage(
                        model = avatarFile,
                        contentDescription = stringResource(R.string.profile),
                        modifier = Modifier.fillMaxSize(),
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop
                    )
                } else {
                    val initials = remember(userProfile) {
                        val f = userProfile?.firstName?.firstOrNull()?.uppercaseChar()?.toString().orEmpty()
                        val l = userProfile?.lastName?.firstOrNull()?.uppercaseChar()?.toString().orEmpty()
                        (f + l).ifEmpty { "T" }
                    }
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Text(
                            text = initials,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = userProfile?.fullName ?: "Telegram Account",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.6f)
            )
        }
    }
}

@Composable
private fun ThemeModeSelector(themeMode: Boolean?, onSetDarkMode: (Boolean?) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SettingsIconBadge(icon = Icons.Default.DarkMode, accent = SettingsAccent.Indigo)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("Theme", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    text = when (themeMode) {
                        false -> "Light"
                        true -> "Dark"
                        null -> "Follows your phone"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val options: List<Pair<Boolean?, String>> = listOf(false to "Light", true to "Dark", null to "Auto")
                options.forEach { (modeValue, label) ->
                    val isSelected = themeMode == modeValue
                    Surface(
                        onClick = { if (!isSelected) onSetDarkMode(modeValue) },
                        color = if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent,
                        shadowElevation = if (isSelected) 2.dp else 0.dp,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(vertical = 10.dp)
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun SettingsPreview() {
    TeledriveTheme {
        SettingsContent(
            uiState = SettingsUiState(
                isDarkMode = false,
                themeMode = null,
                themeColor = Color(0xFF000000),
                isAppLockEnabled = true,
                totalStorageUsed = 1000 * 1000 * 100,
                internalCacheSize = 1000 * 1000 * 50,
                cacheSizeLimit = 512 * 1000 * 1000L,
                currentLanguage = "en",
                downloadUri = null,
                versionName = "2.9.0",
                versionCode = 29L,
                updateState = UpdateState.Idle
            ),
            isThumbnailAutoDownloadEnabled = true,
            showCacheWarning = false,
            onBack = {},
            onLogout = {},
            onNavigateToCacheDetails = {},
            onNavigateToCloudAnalysis = {},
            onNavigateToAbout = {},
            onSetDarkMode = {},
            onSetThemeColor = {},
            onSetAppLockEnabled = {},
            onNavigateToFeedback = {},
            onClearCache = {},
            onSetLanguage = {},
            onSetDownloadUri = {},
            onSetCacheSizeLimit = {},
            onSetThumbnailAutoDownload = {},
            onDismissCacheWarning = {},
        )
    }
}

/** Accent colours for the setting icons; readable on both light and dark surfaces. */
object SettingsAccent {
    val Blue = Color(0xFF3B82F6)
    val Indigo = Color(0xFF6366F1)
    val Violet = Color(0xFF8B5CF6)
    val Pink = Color(0xFFEC4899)
    val Green = Color(0xFF10B981)
    val Teal = Color(0xFF14B8A6)
    val Amber = Color(0xFFF59E0B)
    val Slate = Color(0xFF64748B)
}

@Composable
fun SettingsIconBadge(icon: ImageVector, accent: Color) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(accent.copy(alpha = 0.15f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
    }
}

/** A titled group of settings drawn as one rounded card, with an optional note under it. */
@Composable
fun SettingsSection(
    title: String?,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        if (title != null) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 8.dp, bottom = 8.dp, top = 4.dp)
            )
        }
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(vertical = 4.dp), content = content)
        }
        if (!footer.isNullOrBlank()) {
            Text(
                text = footer,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp)
            )
        }
    }
}

@Composable
fun SettingsCategory(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp)
    )
}

@Composable
private fun SettingsRowLayout(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    accent: Color,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        SettingsIconBadge(icon = icon, accent = if (enabled) accent else accent.copy(alpha = 0.4f))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.45f)
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.45f)
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

@Composable
fun SettingsRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    accent: Color = SettingsAccent.Slate
) {
    SettingsRowLayout(icon = icon, title = title, subtitle = subtitle, accent = accent)
}

@Composable
fun SettingsClickableRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    showArrow: Boolean = true,
    accent: Color = SettingsAccent.Blue,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    SettingsRowLayout(
        icon = icon,
        title = title,
        subtitle = subtitle,
        accent = accent,
        modifier = Modifier.clickable(onClick = onClick),
        trailing = when {
            trailing != null -> trailing
            showArrow -> {
                {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    )
                }
            }
            else -> null
        }
    )
}

@Composable
fun SettingsToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    accent: Color = SettingsAccent.Blue,
    onCheckedChange: (Boolean) -> Unit
) {
    SettingsRowLayout(
        icon = icon,
        title = title,
        subtitle = subtitle,
        accent = accent,
        enabled = enabled,
        modifier = Modifier.clickable(enabled = enabled) { onCheckedChange(!checked) },
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = enabled,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary
                )
            )
        }
    )
}

private fun formatSize(size: Long): String {
    if (size <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1000.0)).toInt().coerceIn(0, units.lastIndex)
    return String.format(java.util.Locale.getDefault(), "%.1f %s", size / Math.pow(1000.0, digitGroups.toDouble()), units[digitGroups])
}

private fun formatLockDelay(ms: Long, context: android.content.Context): String {
    val seconds = (ms / 1000L).toInt()
    return if (seconds < 60) {
        context.resources.getQuantityString(R.plurals.app_lock_delay_seconds, seconds, seconds)
    } else {
        val minutes = seconds / 60
        context.resources.getQuantityString(R.plurals.app_lock_delay_minutes, minutes, minutes)
    }
}

