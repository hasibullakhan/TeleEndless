package com.awd.teledrive.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.awd.teledrive.R
import com.awd.teledrive.core.utils.VersionUtils
import com.awd.teledrive.data.model.GitHubRelease
import com.awd.teledrive.data.model.GitHubReleaseAsset
import com.awd.teledrive.data.secure.SecureSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    data class NewVersionAvailable(val release: GitHubRelease) : UpdateState()
    data class Downloading(val release: GitHubRelease, val progress: Float) : UpdateState()
    object UpToDate : UpdateState()
    data class Error(val message: String, val fallbackUrl: String? = null) : UpdateState()
}

@Singleton
class UpdateRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val secureSettings: SecureSettings
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState = _updateState.asStateFlow()

    private var hasDismissedUpdateForSession = false

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    companion object {
        private const val KEY_IGNORED_UPDATE_TAG = "ignored_update_tag"
        /**
         * GitHub's id of hasibullakhan/TeleEndless (formerly TeleNest). Reading releases by id keeps
         * working whatever the repository is called.
         */
        private const val GITHUB_REPO_ID = 1441213379L
    }

    suspend fun checkForUpdates(manual: Boolean = false) = withContext(Dispatchers.IO) {
        if (_updateState.value is UpdateState.Checking || _updateState.value is UpdateState.Downloading) return@withContext
        if (!manual && hasDismissedUpdateForSession) return@withContext

        _updateState.value = UpdateState.Checking

        try {
            val currentVersion = VersionUtils.getVersionName(context)
            val isBeta = UpdateVersionLogic.isBetaBuild(currentVersion)
            // Stable builds check /releases/latest (stable-only). Pre-release (-beta) builds check
            // recent releases so beta testers receive newer betas and stable releases alike.
            val endpoint = if (isBeta) {
                "https://api.github.com/repositories/$GITHUB_REPO_ID/releases?per_page=20"
            } else {
                "https://api.github.com/repositories/$GITHUB_REPO_ID/releases/latest"
            }
            val url = URL(endpoint)
            val connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
            connection.setRequestProperty("User-Agent", "TeleNest-Android")

            try {
                if (connection.responseCode == 200) {
                    val responseBody = connection.inputStream.bufferedReader().readText()
                    val eligibleRelease = if (isBeta) {
                        val releases = json.decodeFromString<List<GitHubRelease>>(responseBody)
                        UpdateVersionLogic.pickEligibleUpdate(releases, currentVersion)
                    } else {
                        val decoded = json.decodeFromString<GitHubRelease>(responseBody)
                        UpdateVersionLogic.pickEligibleStableUpdate(decoded, currentVersion)
                    }

                    val ignoredTag = secureSettings.getString(KEY_IGNORED_UPDATE_TAG, "") ?: ""

                    if (eligibleRelease != null) {
                        if (!manual && ignoredTag.equals(eligibleRelease.tag_name, ignoreCase = true)) {
                            _updateState.value = UpdateState.Idle
                        } else {
                            _updateState.value = UpdateState.NewVersionAvailable(eligibleRelease)
                        }
                    } else {
                        _updateState.value = if (manual) UpdateState.UpToDate else UpdateState.Idle
                    }
                } else {
                    _updateState.value = if (manual) UpdateState.Error("HTTP Error: ${connection.responseCode}") else UpdateState.Idle
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.e("UpdateRepository", "Failed to check for updates", e)
            _updateState.value = if (manual) UpdateState.Error(e.message ?: "Unknown error") else UpdateState.Idle
        }
    }

    fun resetState() {
        if (_updateState.value is UpdateState.NewVersionAvailable) {
            hasDismissedUpdateForSession = true
        }
        if (_updateState.value !is UpdateState.Downloading) {
            _updateState.value = UpdateState.Idle
        }
    }

    fun ignoreReleaseForever(tagName: String) {
        secureSettings.saveString(KEY_IGNORED_UPDATE_TAG, tagName)
        hasDismissedUpdateForSession = true
        _updateState.value = UpdateState.Idle
    }

    private val downloading = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun sha256Hex(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun openWithRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "TeleNest-Android")
            val code = conn.responseCode
            if (code in 300..399 && redirects < 5) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (!loc.isNullOrBlank()) {
                    currentUrl = loc
                    redirects++
                    continue
                }
            }
            return conn
        }
    }

    /** Resolves expected SHA-256 from GitHub's `digest` field or fallback `.apk.sha256` release asset (#30). */
    private fun resolveExpectedSha256(release: GitHubRelease, apkAsset: GitHubReleaseAsset): String? {
        UpdateVersionLogic.parseSha256Hex(apkAsset.digest)?.let { return it }
        val shaAsset = UpdateVersionLogic.findSha256Asset(release, apkAsset) ?: return null
        val conn = openWithRedirects(shaAsset.browser_download_url)
        return try {
            if (conn.responseCode != 200) return null
            val text = conn.inputStream.bufferedReader().use { reader ->
                val buf = CharArray(512)
                val read = reader.read(buf)
                if (read > 0) String(buf, 0, read) else ""
            }
            UpdateVersionLogic.parseSha256Hex(text)
        } catch (e: Exception) {
            Log.w("UpdateRepository", "Could not fetch .sha256 asset: ${e.message}")
            null
        } finally {
            conn.disconnect()
        }
    }

    fun downloadAndInstallUpdate(release: GitHubRelease) {
        val apkAsset = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) }
        val apkUrl = apkAsset?.browser_download_url?.takeIf { it.isNotBlank() }
        if (apkUrl == null) {
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(release.html_url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(browserIntent)
            } catch (_: Exception) {}
            _updateState.value = UpdateState.Idle
            return
        }

        if (!downloading.compareAndSet(false, true)) return
        scope.launch {
            try {
                val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
                val safeTag = release.tag_name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val targetApk = File(updatesDir, "TeleEndless-$safeTag.apk")
                val expectedSize = apkAsset.size

                // #30: Refuse in-app install unless a verified SHA-256 checksum exists (digest or .apk.sha256).
                val expectedSha = resolveExpectedSha256(release, apkAsset)
                if (expectedSha == null) {
                    _updateState.value = UpdateState.Error(
                        message = context.getString(R.string.update_checksum_missing),
                        fallbackUrl = release.html_url.takeIf { it.isNotBlank() }
                    )
                    return@launch
                }

                if (targetApk.exists() &&
                    ((expectedSize > 0L && targetApk.length() == expectedSize) || (expectedSize <= 0L && targetApk.length() > 10_000_000L)) &&
                    sha256Hex(targetApk) == expectedSha
                ) {
                    _updateState.value = UpdateState.Idle
                    withContext(Dispatchers.Main) {
                        launchApkInstaller(targetApk)
                    }
                    return@launch
                }

                val tempApk = File(updatesDir, "TeleEndless-$safeTag.apk.part")
                if (tempApk.exists()) tempApk.delete()

                _updateState.value = UpdateState.Downloading(release, 0f)

                val conn = openWithRedirects(apkUrl)
                try {
                    if (conn.responseCode != 200) {
                        _updateState.value = UpdateState.Error("Download failed (HTTP ${conn.responseCode})")
                        return@launch
                    }

                    val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
                    var downloadedBytes = 0L
                    val buffer = ByteArray(64 * 1024)

                    conn.inputStream.use { input ->
                        FileOutputStream(tempApk).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                downloadedBytes += read
                                if (totalBytes > 0L) {
                                    val progress = (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                    _updateState.value = UpdateState.Downloading(release, progress)
                                }
                            }
                            output.flush()
                        }
                    }

                    if (downloadedBytes == 0L || (expectedSize > 0 && downloadedBytes != expectedSize) ||
                        (totalBytes > 0 && downloadedBytes != totalBytes)
                    ) {
                        tempApk.delete()
                        throw java.io.IOException("Incomplete APK download")
                    }
                    // The file GitHub published, byte for byte (Android then checks the signature).
                    if (sha256Hex(tempApk) != expectedSha) {
                        tempApk.delete()
                        throw java.io.IOException("Downloaded APK is damaged (checksum mismatch)")
                    }
                    if (targetApk.exists()) targetApk.delete()
                    if (!tempApk.renameTo(targetApk)) throw java.io.IOException("Could not save downloaded APK")

                    _updateState.value = UpdateState.Idle
                    withContext(Dispatchers.Main) {
                        launchApkInstaller(targetApk)
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                Log.e("UpdateRepository", "Failed to download APK update", e)
                _updateState.value = UpdateState.Error(e.message ?: "Download failed")
            } finally {
                downloading.set(false)
            }
        }
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(installIntent)
        } catch (e: Exception) {
            Log.e("UpdateRepository", "Failed to launch APK installer directly, requesting unknown sources permission", e)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(permIntent)
                } catch (permEx: Exception) {
                    Log.e("UpdateRepository", "Failed to open unknown app sources settings", permEx)
                }
            }
        }
    }
}
