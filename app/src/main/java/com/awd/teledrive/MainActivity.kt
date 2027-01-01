package com.awd.teledrive

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.rememberNavController
import com.awd.teledrive.data.repository.UpdateRepository
import com.awd.teledrive.data.repository.UpdateState
import com.awd.teledrive.data.secure.SecureSettings
import com.awd.teledrive.data.worker.TeleDriveWorkerManager
import com.awd.teledrive.ui.navigation.NavGraph
import androidx.navigation.compose.currentBackStackEntryAsState
import com.awd.teledrive.ui.screens.security.SecurityViewModel
import com.awd.teledrive.ui.screens.settings.SettingsViewModel
import com.awd.teledrive.ui.theme.TeledriveTheme
import com.awd.teledrive.ui.theme.ThemeViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ShortcutFolderTarget(
    val isVirtual: Boolean,
    val chatId: Long?,
    val virtualId: String,
    val folderName: String,
    val timestamp: Long = System.currentTimeMillis()
)

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SHORTCUT_IS_VIRTUAL = "extra_shortcut_is_virtual"
        const val EXTRA_SHORTCUT_CHAT_ID = "extra_shortcut_chat_id"
        const val EXTRA_SHORTCUT_VIRTUAL_ID = "extra_shortcut_virtual_id"
        const val EXTRA_SHORTCUT_FOLDER_NAME = "extra_shortcut_folder_name"

        private val _pendingShortcutFolder = MutableStateFlow<ShortcutFolderTarget?>(null)
        fun openStarredFolder(folder: com.awd.teledrive.domain.model.DriveItem.Folder) {
            _pendingShortcutFolder.value = ShortcutFolderTarget(folder.isVirtual,
                if (folder.isVirtual) folder.parentChatId.takeIf { it != 0L } else folder.telegramChatId,
                folder.virtualId ?: "0", folder.name)
        }

        val pendingShortcutFolder = _pendingShortcutFolder.asStateFlow()

        private val _pendingHomeSection = MutableStateFlow<com.awd.teledrive.ui.screens.home.HomeSection?>(null)
        val pendingHomeSection = _pendingHomeSection.asStateFlow()

        fun openHomeSection(section: com.awd.teledrive.ui.screens.home.HomeSection) {
            _pendingHomeSection.value = section
        }

        fun clearPendingHomeSection() {
            _pendingHomeSection.value = null
        }

        private val _pendingSharedUris = MutableStateFlow<List<Uri>>(emptyList())
        val pendingSharedUris = _pendingSharedUris.asStateFlow()

        private val _pendingSharedFiles = MutableStateFlow<List<Pair<java.io.File, String>>>(emptyList())
        val pendingSharedFiles = _pendingSharedFiles.asStateFlow()

        private val sharedStagingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private var sharedStagingJob: Job? = null
        private val _isStagingSharedFiles = MutableStateFlow(false)
        val isStagingSharedFiles = _isStagingSharedFiles.asStateFlow()

        fun clearPendingShortcutFolder() {
            _pendingShortcutFolder.value = null
        }

        fun clearPendingSharedUris() {
            _pendingSharedUris.value = emptyList()
        }

        fun clearPendingSharedFiles() {
            _pendingSharedFiles.value = emptyList()
        }

        fun cancelStagingSharedFiles() {
            sharedStagingJob?.cancel()
        }
    }

    @Inject
    lateinit var workerManager: TeleDriveWorkerManager

    @Inject
    lateinit var secureSettings: SecureSettings

    @Inject
    lateinit var updateRepository: UpdateRepository

    @Inject
    lateinit var galleryRepository: com.awd.teledrive.gallery.GalleryRepository

    @Inject
    lateinit var vaultSession: com.awd.teledrive.vault.VaultSession

    @Inject
    lateinit var vaultManager: com.awd.teledrive.vault.VaultManager

    @Inject
    lateinit var cacheJanitor: com.awd.teledrive.data.repository.CacheJanitor

    @Inject
    lateinit var driveRepository: com.awd.teledrive.data.repository.DriveRepository

    private val securityViewModel: SecurityViewModel by viewModels()

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ -> }

    private fun handleShortcutIntent(intent: Intent?) {
        if (intent == null) return
        val folderName = intent.getStringExtra(EXTRA_SHORTCUT_FOLDER_NAME)
        if (!folderName.isNullOrBlank()) {
            val isVirtual = intent.getBooleanExtra(EXTRA_SHORTCUT_IS_VIRTUAL, true)
            val rawChatId = intent.getLongExtra(EXTRA_SHORTCUT_CHAT_ID, 0L)
            val virtualId = intent.getStringExtra(EXTRA_SHORTCUT_VIRTUAL_ID) ?: "0"
            val resolvedChatId = if (isVirtual) {
                if (rawChatId != 0L) rawChatId else null
            } else {
                rawChatId
            }
            _pendingShortcutFolder.value = ShortcutFolderTarget(
                isVirtual = isVirtual,
                chatId = resolvedChatId,
                virtualId = if (isVirtual) virtualId else "0",
                folderName = folderName
            )
            intent.removeExtra(EXTRA_SHORTCUT_FOLDER_NAME)
        }
    }

    /**
     * Only files another app really offers (content:// from its own provider) are taken. A file:// path
     * or a link to this app's own provider could make TeleEndless read and upload its private files
     * (for example the Telegram session) on another app's behalf, so those are refused.
     */
    private fun isAllowedIncomingUri(uri: Uri): Boolean {
        if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) return false
        val authority = uri.authority ?: return false
        return !authority.startsWith(applicationContext.packageName)
    }

    private fun copyUriToTempFile(uri: Uri, checkCancellation: () -> Unit): Pair<java.io.File, String>? {
        if (!isAllowedIncomingUri(uri)) {
            android.util.Log.w("MainActivity", "Refused shared item that is not a content link from another app")
            return null
        }
        var incompleteStage: java.io.File? = null
        return try {
            val resolver = applicationContext.contentResolver
            val queriedName = try {
                resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
                }
            } catch (_: Exception) {
                null
            }
            val rawName = queriedName?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "shared_${System.currentTimeMillis()}"
            val safeFileName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank {
                "shared_${System.currentTimeMillis()}"
            }

            // Ensure final filename has an extension if MIME type is known
            val mimeType = try { resolver.getType(uri) } catch (_: Exception) { null }
            val extFromMime = mimeType?.let {
                android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it)
            }
            val finalFileName = if (!safeFileName.contains('.') && !extFromMime.isNullOrBlank()) {
                "$safeFileName.$extFromMime"
            } else {
                safeFileName
            }

            val queriedSize = try {
                resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (c.moveToFirst() && idx >= 0 && !c.isNull(idx)) c.getLong(idx) else 0L
                } ?: 0L
            } catch (_: Exception) {
                0L
            }
            if (queriedSize > 0L) {
                com.awd.teledrive.core.utils.FileUtils.requireSpace(queriedSize, applicationContext.cacheDir)
            }

            val stageDir = java.io.File(applicationContext.cacheDir, "stage_${System.nanoTime()}").apply { mkdirs() }
            incompleteStage = stageDir
            val tempFile = java.io.File(stageDir, finalFileName.takeUnless { it == "." || it == ".." } ?: "File")

            fun copy(input: java.io.InputStream) {
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCancellation()
                        val length = input.read(buffer)
                        if (length < 0) break
                        output.write(buffer, 0, length)
                    }
                }
            }

            fun isNoSpace(e: Throwable): Boolean =
                e is com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException ||
                    e.message?.contains("ENOSPC", ignoreCase = true) == true ||
                    e.message?.contains("No space", ignoreCase = true) == true

            var copied = false
            try {
                resolver.openInputStream(uri)?.use { input ->
                    copy(input)
                    copied = tempFile.isFile
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isNoSpace(error)) {
                    throw (error as? com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException)
                        ?: com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException(
                            queriedSize + com.awd.teledrive.core.utils.FileUtils.SPACE_RESERVE,
                            com.awd.teledrive.core.utils.FileUtils.freeBytes(applicationContext.cacheDir)
                        )
                }
                copied = false
            }

            if (!copied) {
                try {
                    resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        java.io.FileInputStream(pfd.fileDescriptor).use { input ->
                            copy(input)
                        }
                        copied = tempFile.isFile
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (isNoSpace(error)) {
                        throw (error as? com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException)
                            ?: com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException(
                                queriedSize + com.awd.teledrive.core.utils.FileUtils.SPACE_RESERVE,
                                com.awd.teledrive.core.utils.FileUtils.freeBytes(applicationContext.cacheDir)
                            )
                    }
                    copied = false
                }
            }

            if (copied && tempFile.exists()) {
                incompleteStage = null
                tempFile to tempFile.name
            } else {
                null
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException) {
            throw error
        } catch (error: Exception) {
            android.util.Log.w("MainActivity", "Could not stage shared file", error)
            null
        } finally {
            incompleteStage?.deleteRecursively()
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val collectedUris = linkedSetOf<Uri>()
        when (action) {
            Intent.ACTION_SEND -> {
                val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (streamUri != null) collectedUris.add(streamUri)
                intent.data?.let { collectedUris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streamUris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                streamUris?.filterNotNull()?.let { collectedUris.addAll(it) }
            }
        }

        val clip = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { collectedUris.add(it) }
            }
        }

        // Prevent re-processing the same intent on configuration change while keeping clipData permissions intact during copy
        intent.action = Intent.ACTION_MAIN

        if (collectedUris.isNotEmpty()) {
            val urisList = collectedUris.toList()
            sharedStagingJob?.cancel()
            _isStagingSharedFiles.value = true
            sharedStagingJob = sharedStagingScope.launch(start = CoroutineStart.LAZY) {
                val staged = mutableListOf<Pair<java.io.File, String>>()
                var delivered = false
                var noSpaceError: com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException? = null
                try {
                    withContext(Dispatchers.IO) {
                        for (uri in urisList) {
                            ensureActive()
                            try {
                                copyUriToTempFile(uri) { ensureActive() }?.let(staged::add)
                            } catch (e: com.awd.teledrive.core.utils.FileUtils.NotEnoughSpaceException) {
                                noSpaceError = e
                                break
                            }
                        }
                    }
                    if (noSpaceError != null) {
                        android.widget.Toast.makeText(
                            applicationContext,
                            getString(
                                R.string.not_enough_space,
                                com.awd.teledrive.core.utils.FileUtils.formatSize(noSpaceError!!.needed),
                                com.awd.teledrive.core.utils.FileUtils.formatSize(noSpaceError!!.free)
                            ),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    } else if (staged.size != urisList.size) {
                        android.widget.Toast.makeText(
                            applicationContext,
                            getString(R.string.upload_unreadable_files, urisList.size - staged.size),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    if (staged.isNotEmpty()) {
                        _pendingSharedFiles.value = staged
                        delivered = true
                    }
                } finally {
                    if (sharedStagingJob == coroutineContext.job) {
                        _isStagingSharedFiles.value = false
                        sharedStagingJob = null
                    }
                    intent.removeExtra(Intent.EXTRA_STREAM)
                    if (!delivered) {
                        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                            staged.forEach { (file, _) -> file.parentFile?.deleteRecursively() }
                        }
                    }
                }
            }
            sharedStagingJob?.start()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * H-01 / Part B #4: Never prompt for CAMERA or broad media/storage permissions at cold launch.
     * Camera is requested at feature-use in HomeScreen / VaultSettingsUi, and Gallery media access is
     * requested at feature-use in GalleryBackupSettingsScreen. Only optional POST_NOTIFICATIONS
     * (Android 13+) is checked here, deferred after first frame.
     */
    private fun checkAndRequestNotificationPermissionOnly() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val perm = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
            requestPermissionLauncher.launch(arrayOf(perm))
        }
    }

    override fun onStart() {
        super.onStart()
        driveRepository.setDriveForeground(true)
    }

    override fun onStop() {
        driveRepository.setDriveForeground(false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "TeleEndless"
        try {
            // Recent-apps card: only the name and colour. The icon is left to the system, which then
            // uses the launcher icon (adaptive, drawn in the phone's own icon shape like every other
            // app). A custom picture here was cropped and looked zoomed in on many phones.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setTaskDescription(
                    android.app.ActivityManager.TaskDescription.Builder()
                        .setLabel("TeleEndless")
                        .setPrimaryColor(android.graphics.Color.WHITE)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                setTaskDescription(
                    android.app.ActivityManager.TaskDescription(
                        "TeleEndless",
                        null as android.graphics.Bitmap?,
                        android.graphics.Color.WHITE
                    )
                )
            }
        } catch (_: Exception) {}
        handleShortcutIntent(intent)
        handleShareIntent(intent)

        // Defer non-critical cold-start housekeeping off the first frame so launch feels instant (Part B #4).
        lifecycleScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(1_200L)
            runCatching { com.awd.teledrive.data.repository.PreviewImages.purgeEncryptedArtifacts(applicationContext) }
            runCatching { galleryRepository.onAppStart() }
            runCatching { workerManager.cancelRemovedFolderSyncWork() }
            runCatching { cacheJanitor.start() }
        }
        window.decorView.post {
            val startMs = TeleDriveApplication.appStartElapsedMs
            if (startMs > 0L) {
                val firstFrameMs = (android.os.SystemClock.elapsedRealtime() - startMs).coerceAtLeast(0L)
                com.awd.teledrive.core.CrashLog.recordColdStartFirstFrame(firstFrameMs)
            }
            checkAndRequestNotificationPermissionOnly()
        }

        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    // App lock: re-lock after background delay using monotonic elapsedRealtime (see SecurityViewModel).
                    Lifecycle.Event.ON_START -> {
                        com.awd.teledrive.core.CrashLog.recordForegroundChange(true)
                        securityViewModel.onAppStarted(); vaultSession.onAppStarted()
                        try { cacheJanitor.setAppInForeground(true) } catch (_: Exception) {}
                        // A big upload that paused (app was in the background or closed) continues now.
                        try { driveRepository.resumeSplitUploads() } catch (_: Exception) {}
                    }
                    Lifecycle.Event.ON_STOP -> {
                        com.awd.teledrive.core.CrashLog.recordForegroundChange(false)
                        securityViewModel.onAppStopped(); vaultSession.onAppStopped()
                        try { cacheJanitor.setAppInForeground(false) } catch (_: Exception) {}
                    }
                    Lifecycle.Event.ON_RESUME -> title = "TeleEndless"
                    else -> Unit
                }
            },
        )

        // Vault & App Lock: apply FLAG_SECURE strictly while Vault or App Lock screen is shown (E-03).
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(
                vaultSession.windowSecure,
                securityViewModel.isLocked
            ) { vaultSec, appLocked -> vaultSec || appLocked }
                .collect { secure ->
                    if (secure) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                }
        }

        enableEdgeToEdge()
        @OptIn(ExperimentalMaterial3Api::class)
        setContent {
            val themeViewModel: ThemeViewModel = hiltViewModel()
            val settingsViewModel: SettingsViewModel = hiltViewModel()

            val isDarkModePref by themeViewModel.isDarkMode.collectAsState()
            val themeColor by themeViewModel.themeColor.collectAsState()
            val currentLanguage by settingsViewModel.currentLanguage.collectAsState()
            val updateState by updateRepository.updateState.collectAsState()

            val systemDark = isSystemInDarkTheme()
            val darkTheme = isDarkModePref ?: systemDark

            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(2_500L)
                updateRepository.checkForUpdates(manual = false)
            }

            val configuration = LocalConfiguration.current

            CompositionLocalProvider(
                LocalConfiguration provides configuration
            ) {
                TeledriveTheme(darkTheme = darkTheme, primaryColor = themeColor) {
                    androidx.compose.material3.Surface(
                        color = MaterialTheme.colorScheme.background
                    ) {
                        val navController = rememberNavController()
                        // Keyboard: the whole app sits above the keyboard (any keyboard height), so a text
                        // field being typed into is never hidden. WindowInsets.ime follows the keyboard's
                        // own open/close animation (Android 11+), so screens slide up and down smoothly.
                        androidx.compose.foundation.layout.Box(
                            modifier = androidx.compose.ui.Modifier
                                .fillMaxSize()
                                .imePadding()
                        ) {
                            NavGraph(navController = navController)
                        }

                        // Safety net: whenever the Vault is no longer in the navigation stack (left by
                        // any route, e.g. a share intent jumping to Home), lock it, so the rest of the
                        // app never keeps the "no screenshots" flag of the Vault.
                        val currentEntry by navController.currentBackStackEntryAsState()
                        LaunchedEffect(currentEntry) {
                            if (currentEntry == null) return@LaunchedEffect
                            com.awd.teledrive.core.CrashLog.recordScreenTransition(currentEntry?.destination?.route)
                            val vaultInStack = try {
                                navController.getBackStackEntry(com.awd.teledrive.ui.navigation.Screen.Vault.route)
                                true
                            } catch (_: IllegalArgumentException) {
                                false
                            }
                            if (!vaultInStack && (vaultSession.isScreenOpen() || vaultSession.currentKeys() != null)) {
                                vaultSession.setScreenOpen(false)
                                vaultSession.setAllowScreenshots(false)
                                vaultManager.lock()
                            }
                        }

                        GlobalUpdateDialog(
                            updateState = updateState,
                            onUpdateNow = { release -> updateRepository.downloadAndInstallUpdate(release) },
                            onDismiss = { updateRepository.resetState() },
                            onDontShowAgain = { tagName -> updateRepository.ignoreReleaseForever(tagName) }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalUpdateDialog(
    updateState: UpdateState,
    onUpdateNow: (com.awd.teledrive.data.model.GitHubRelease) -> Unit,
    onDismiss: () -> Unit,
    onDontShowAgain: (String) -> Unit
) {
    val context = LocalContext.current

    LaunchedEffect(updateState) {
        when (updateState) {
            is UpdateState.UpToDate -> {
                android.widget.Toast.makeText(context, context.getString(R.string.up_to_date), android.widget.Toast.LENGTH_SHORT).show()
                onDismiss()
            }
            is UpdateState.Error -> {
                if (updateState.fallbackUrl.isNullOrBlank()) {
                    android.widget.Toast.makeText(context, context.getString(R.string.err_update_check, updateState.message), android.widget.Toast.LENGTH_SHORT).show()
                    onDismiss()
                }
            }
            else -> {}
        }
    }

    when (updateState) {
        is UpdateState.NewVersionAvailable -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.SystemUpdate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(26.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = stringResource(R.string.update_available, updateState.release.name.ifBlank { updateState.release.tag_name }),
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                                )
                                Text(
                                    text = updateState.release.tag_name,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.cancel)
                            )
                        }
                    }
                },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = updateState.release.body,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(
                            onClick = { onUpdateNow(updateState.release) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.update_now))
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.later))
                            }
                            TextButton(
                                onClick = { onDontShowAgain(updateState.release.tag_name) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.dont_show_again))
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {}
            )
        }
        is UpdateState.Downloading -> {
            val pct = (updateState.progress * 100).toInt().coerceIn(0, 100)
            AlertDialog(
                onDismissRequest = {},
                title = {
                    Text(
                        text = stringResource(R.string.downloading_update_title, updateState.release.tag_name),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        LinearProgressIndicator(
                            progress = { updateState.progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.downloading_update_perc, pct),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                confirmButton = {}
            )
        }
        is UpdateState.Error -> {
            val url = updateState.fallbackUrl
            if (!url.isNullOrBlank()) {
                AlertDialog(
                    onDismissRequest = onDismiss,
                    title = { Text(stringResource(R.string.update_checksum_missing_title)) },
                    text = { Text(updateState.message) },
                    confirmButton = {
                        Button(onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                )
                            }
                            onDismiss()
                        }) {
                            Text(stringResource(R.string.update_open_release_page))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = onDismiss) {
                            Text(stringResource(R.string.close))
                        }
                    }
                )
            }
        }
        else -> {}
    }
}
