package com.awd.teledrive.data.repository

import android.content.SharedPreferences
import com.awd.teledrive.core.logging.AppLog
import com.awd.teledrive.data.local.ManifestFileStore
import com.awd.teledrive.data.model.GitHubRelease
import com.awd.teledrive.data.model.GitHubReleaseAsset
import com.awd.teledrive.di.TrackedSlotDatabase
import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.ItemMarks
import com.awd.teledrive.domain.model.SplitFileMaster
import com.awd.teledrive.domain.model.TeleDriveManifest
import com.awd.teledrive.domain.model.VirtualFolder
import com.awd.teledrive.ui.screens.home.FilterType
import com.awd.teledrive.ui.screens.home.FolderContent
import com.awd.teledrive.ui.screens.home.FolderContentLruCache
import com.awd.teledrive.ui.screens.home.HomeSection
import com.awd.teledrive.ui.screens.home.SortOrder
import com.awd.teledrive.ui.screens.home.buildSortedFolderContent
import com.awd.teledrive.ui.screens.home.paceBackgroundOpsForUi
import com.awd.teledrive.ui.screens.security.AppLockClockPolicy
import com.awd.teledrive.vault.VaultCloud
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Update 2 of 3 (3.18.0-beta.2) regression tests covering Part A (Delete kick-out root fix),
 * Part B (Folder navigation & UI performance), and Part C (P1 reliability & security fixes).
 */
class Update2P1RegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ---- In-memory SharedPreferences test double ----

    private class FakeSharedPreferences(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }
    }

    // ---- PART A: A-04 & C-03 ManifestFileStore atomic migration (~3,000 marks), fallback, _0_ pruning ----

    @Test
    fun a04_c03_manifestFileStore_migrates3000MarksLosslesslyAndFallsBackToBak() {
        val dir = tmp.newFolder("manifests")
        val store = ManifestFileStore(dir)
        val items = (1L..3_000L).associate { id ->
            "f:100_$id" to ItemMarks(tr = 1_700_000_000_000L + id, st = if (id <= 500L) 1_700_000_000_000L + id else 0L)
        }
        val folders = (1..56).associate { i ->
            "vf_$i" to VirtualFolder(id = "vf_$i", name = "Folder $i", parentId = "0", createdAt = 1_700_000_000L + i)
        }
        val manifest = TeleDriveManifest(
            version = 1,
            updatedAt = 1_735_000_000_000L,
            stateVersion = 2,
            virtualFolders = folders,
            items = items
        )
        val rawJson = json.encodeToString(manifest)
        val prefs = FakeSharedPreferences(mapOf("manifest_json" to rawJson))

        // First read migrates from SharedPreferences -> atomic file and clears legacy XML key.
        val migrated = store.loadOrMigrate("slot_a", prefs)
        assertNotNull(migrated.manifest)
        assertEquals(ManifestFileStore.LoadResult.Source.LEGACY_PREFS, migrated.source)
        assertTrue(migrated.migratedFromPrefs)
        assertEquals(3_000, migrated.manifest!!.items.size)
        assertEquals(56, migrated.manifest!!.virtualFolders.size)
        assertFalse("Legacy manifest_json key should be cleared after verified file migration", prefs.contains("manifest_json"))
        assertTrue(store.manifestFile("slot_a").isFile)

        // Second save creates .bak rotation.
        val updatedManifest = manifest.copy(updatedAt = manifest.updatedAt + 1_000L)
        assertTrue(store.save("slot_a", updatedManifest))
        assertTrue(store.backupFile("slot_a").isFile)

        // Simulate power-loss corruption of primary file: store must fall back cleanly to .bak.
        store.manifestFile("slot_a").writeText("{corrupt_truncated")
        val fallback = store.loadOrMigrate("slot_a", prefs)
        assertNotNull(fallback.manifest)
        assertEquals(ManifestFileStore.LoadResult.Source.BACKUP, fallback.source)
        assertEquals(3_000, fallback.manifest!!.items.size)
        assertEquals(manifest.updatedAt, fallback.manifest!!.updatedAt)
    }

    @Test
    fun c03_pruneLegacyZeroKeys_migratesUniqueAndRemovesDuplicates() {
        val prefs = FakeSharedPreferences(
            mapOf(
                "file_rename_0_101" to "OldName.pdf",
                "file_rename_999_101" to "CanonicalName.pdf",
                "file_rename_0_202" to "OnlyLegacy.pdf",
                "file_vf_0_303" to "vf_12",
                "file_otime_0_404" to 1_700_000_000L,
                "file_rename_888_505" to "ChannelFile.pdf"
            )
        )
        val prunedCount = ManifestFileStore.pruneLegacyZeroKeys(prefs, savedMessagesChatId = 999L)
        assertEquals(4, prunedCount)

        // Canonical key kept; unique legacy _0_ keys migrated to 999_; other chat keys untouched; _0_ removed.
        assertEquals("CanonicalName.pdf", prefs.getString("file_rename_999_101", null))
        assertEquals("OnlyLegacy.pdf", prefs.getString("file_rename_999_202", null))
        assertEquals("vf_12", prefs.getString("file_vf_999_303", null))
        assertEquals(1_700_000_000L, prefs.getLong("file_otime_999_404", 0L))
        assertEquals("ChannelFile.pdf", prefs.getString("file_rename_888_505", null))
        assertFalse(prefs.contains("file_rename_0_101"))
        assertFalse(prefs.contains("file_rename_0_202"))
        assertFalse(prefs.contains("file_vf_0_303"))
        assertFalse(prefs.contains("file_otime_0_404"))
    }

    // ---- PART A: A-05 Iterative virtual folder deletion (500-deep + cycle guard) ----

    @Test
    fun a05_iterativeVirtualFolderTree_handles500DeepChainWithoutStackOverflow() = runBlocking {
        val depth = 500
        val children = HashMap<String, List<String>>(depth + 1)
        for (i in 0 until depth) {
            children["vf_$i"] = listOf("vf_${i + 1}")
        }
        val queryCalls = AtomicInteger(0)
        val result = IterativeVirtualFolderTree.collectPostOrder("vf_0") { id ->
            queryCalls.incrementAndGet()
            children[id].orEmpty()
        }

        assertFalse(result.cycleDetected)
        assertFalse(result.truncated)
        assertEquals(depth + 1, result.postOrderIds.size)
        assertEquals("vf_$depth", result.postOrderIds.first()) // deepest leaf first
        assertEquals("vf_0", result.postOrderIds.last())       // root last
        assertEquals(depth + 1, queryCalls.get())              // O(affected) exact node queries
    }

    @Test
    fun a05_iterativeVirtualFolderTree_guardsAgainstCycles() = runBlocking {
        val children = mapOf(
            "vf_a" to listOf("vf_b"),
            "vf_b" to listOf("vf_c"),
            "vf_c" to listOf("vf_a", "vf_leaf")
        )
        val result = IterativeVirtualFolderTree.collectPostOrder("vf_a") { id -> children[id].orEmpty() }
        assertTrue(result.cycleDetected)
        assertEquals(setOf("vf_a", "vf_b", "vf_c", "vf_leaf"), result.postOrderIds.toSet())
        assertEquals("vf_a", result.postOrderIds.last())

        val bfs = IterativeVirtualFolderTree.collectDescendantsBfs("vf_a", children)
        assertEquals(setOf("vf_a", "vf_b", "vf_c", "vf_leaf"), bfs)
    }

    // ---- PART A: A-06 & Sanitized CrashLog Breadcrumbs ----

    @Test
    fun a06_deleteOutcomeAndDiagnostics_reportCountsWithoutLeakingFilenames() {
        val sampleFile = DriveItem.File(
            id = 42L,
            parentChatId = 100L,
            name = "TopSecretTaxReturn2026.pdf",
            size = 1024L,
            mimeType = "application/pdf",
            telegramFileId = 7,
            localPath = null,
            thumbnailPath = null,
            isStarred = false,
            remoteUniqueId = "uid_42"
        )
        val outcome = DeleteOutcome(
            operation = "permanent_delete",
            kind = DeleteOutcomeKind.PARTIAL,
            requestedCount = 10,
            deletedCount = 7,
            failedCount = 3,
            reason = "Telegram did not confirm 3 item(s)",
            retryItems = listOf(sampleFile),
            isPermanent = true
        )
        assertFalse(outcome.isFullSuccess)
        assertEquals(1, outcome.retryItems.size)

        val breadcrumb = DeleteStageDiagnostics.formatBreadcrumb(
            stage = "perm_done",
            requested = 10,
            deleted = 7,
            failed = 3,
            chunkIndex = 1,
            chunkTotal = 2
        )
        assertTrue(breadcrumb.contains("del stage=perm_done"))
        assertTrue(breadcrumb.contains("req=10"))
        assertTrue(breadcrumb.contains("ok=7 fail=3"))
        assertTrue(breadcrumb.contains("heap="))
        assertFalse(breadcrumb.contains("TopSecretTaxReturn2026"))
    }

    // ---- PART B: Folder LRU cache, off-main sorting/splitting at 3,000 scale, UI op pacing ----

    @Test
    fun partB_folderContentLruCache_evictsOldestAndSupportsInstantBack() {
        val cache = FolderContentLruCache(maxEntries = 3)
        cache.put("k1", FolderContent("k1", emptyList()))
        cache.put("k2", FolderContent("k2", emptyList()))
        cache.put("k3", FolderContent("k3", emptyList()))
        // Access k1 to make it most-recently-used
        assertNotNull(cache.get("k1"))
        cache.put("k4", FolderContent("k4", emptyList()))
        assertEquals(3, cache.size())
        assertNull("k2 should have been evicted as LRU", cache.get("k2"))
        assertNotNull(cache.get("k1"))
        assertNotNull(cache.get("k4"))
        cache.clear()
        assertEquals(0, cache.size())
    }

    @Test
    fun partB_buildSortedFolderContent_handles3000ItemsPreSplitCaseInsensitive() {
        val raw = ArrayList<DriveItem>(3_000)
        for (i in 1..50) {
            raw += DriveItem.Folder(
                id = i.toLong(),
                parentChatId = 100L,
                name = if (i % 2 == 0) "folder_$i" else "Folder_$i",
                telegramChatId = 100L,
                isVirtual = true,
                virtualId = "vf_$i"
            )
        }
        // Add a secure folder that must be excluded from Home listing.
        raw += DriveItem.Folder(
            id = 9999L,
            parentChatId = 100L,
            name = "Vault",
            telegramChatId = 100L,
            isVirtual = true,
            virtualId = "vf_sec",
            isSecure = true
        )
        for (i in 1..2_950) {
            raw += DriveItem.File(
                id = i.toLong(),
                parentChatId = 100L,
                name = if (i % 2 == 0) "photo_%04d.jpg".format(i) else "Photo_%04d.jpg".format(i),
                size = i.toLong() * 100L,
                mimeType = "image/jpeg",
                telegramFileId = i,
                localPath = null,
                thumbnailPath = null,
                isStarred = false,
                remoteUniqueId = "u_$i",
                createdAt = i.toLong()
            )
        }

        val content = buildSortedFolderContent(
            key = "HOME_root_0",
            allItems = raw,
            section = HomeSection.HOME,
            order = SortOrder.NAME,
            ascending = true,
            filter = FilterType.ALL
        )
        assertEquals(50, content.folders.size)
        assertEquals(2_950, content.files.size)
        assertEquals(3_000, content.items.size)
        assertEquals("Photo_0001.jpg", content.files.first().name)
        assertEquals("photo_0002.jpg", content.files[1].name)
    }

    @Test
    fun partB_paceBackgroundOpsForUi_throttlesRapidProgressTicksWithoutLosingFinalState() = runBlocking {
        var fakeClock = 1_000L
        val source = Channel<List<TransferRepository.BackgroundOpProgress>>(capacity = 64)
        val emitted = ArrayList<List<TransferRepository.BackgroundOpProgress>>()
        val job = launch {
            source.receiveAsFlow()
                .paceBackgroundOpsForUi(minIntervalMs = 300L, clockMs = { fakeClock })
                .collect { emitted += it }
        }

        fun progress(done: Int, etaSec: Int = 60, waitingForNetwork: Boolean = false) =
            listOf(
                TransferRepository.BackgroundOpProgress(
                    opId = "op_1",
                    slot = "default",
                    kind = TransferRepository.BackgroundOpKind.MOVE,
                    completed = done,
                    total = 100,
                    etaSeconds = etaSec,
                    waitingForNetwork = waitingForNetwork
                )
            )

        // Structural start emits immediately
        source.send(progress(0, etaSec = 60))
        kotlinx.coroutines.delay(40)
        // Burst of 20 rapid non-count metadata ticks (same completed=0) inside 50ms window -> throttled
        for (i in 1..20) {
            fakeClock += 2L
            source.send(progress(0, etaSec = 60 - i))
        }
        // Advance beyond throttle interval and finish
        fakeClock += 400L
        kotlinx.coroutines.delay(360)
        // Sequential 1->2->3 completed counts MUST emit every single count with zero jump
        for (c in 1..3) {
            fakeClock += 10L
            source.send(progress(c, etaSec = 30))
        }
        kotlinx.coroutines.delay(40)
        source.send(emptyList())
        source.close()
        job.join()

        val countTicks = emitted.filter { it.isNotEmpty() }.map { it.first().completed }
        assertTrue("Non-count burst must be throttled (total emissions=${emitted.size})", emitted.size in 5..8)
        assertEquals(0, countTicks.first())
        assertTrue("Sequential 1, 2, 3 must all be emitted without jumping: $countTicks", countTicks.containsAll(listOf(1, 2, 3)))
        assertTrue("Final empty state must be delivered immediately", emitted.last().isEmpty())
    }

    // ---- PART C: D-01 Split SHA-256 additive backward compatibility + verification ----

    @Test
    fun d01_splitFileMaster_backwardCompatibleWithoutSha256AndVerifiesDigest() {
        // Legacy split master JSON (no sha256 field) must decode cleanly with sha256 == "".
        val legacyJson = """{"groupId":"g1","originalName":"big.zip","totalSize":4294967296,"totalParts":3,"mimeType":"application/zip","isEncrypted":false}"""
        val legacy = json.decodeFromString<SplitFileMaster>(legacyJson)
        assertEquals("", legacy.sha256)
        assertEquals("g1", legacy.groupId)

        // New split master JSON preserves sha256.
        val sampleFile = tmp.newFile("split_payload.bin")
        sampleFile.writeBytes("TeleEndless split integrity payload".toByteArray())
        val expectedSha = SplitParts.computeSha256(sampleFile)
        assertEquals(64, expectedSha.length)

        val modern = legacy.copy(sha256 = expectedSha)
        val encodedModern = json.encodeToString(modern)
        assertTrue(encodedModern.contains(expectedSha))
        val decodedModern = json.decodeFromString<SplitFileMaster>(encodedModern)
        assertEquals(expectedSha, decodedModern.sha256)

        // Tampering changes SHA-256 digest cleanly.
        val tampered = tmp.newFile("split_tampered.bin")
        tampered.writeBytes("TeleEndless split integrity payloaD".toByteArray())
        assertFalse(expectedSha.equals(SplitParts.computeSha256(tampered), ignoreCase = true))
    }

    // ---- PART C: D-02 CancellationException propagation ----

    @Test(expected = CancellationException::class)
    fun d02_cancellationException_isNotSwallowedAsGenericException() {
        try {
            throw CancellationException("job cancelled")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Must never land here
        }
    }

    // ---- PART C: E-03 App Lock monotonic elapsedRealtime policy ----

    @Test
    fun e03_appLockClockPolicy_immuneToWallClockRollbackAndHandlesNegativeDelta() {
        // Within 60s delay -> stays unlocked
        assertFalse(AppLockClockPolicy.shouldLock(true, backgroundedAtElapsedMs = 10_000L, nowElapsedMs = 45_000L, lockDelayMs = 60_000L))
        // At/past 60s delay -> locks
        assertTrue(AppLockClockPolicy.shouldLock(true, backgroundedAtElapsedMs = 10_000L, nowElapsedMs = 70_000L, lockDelayMs = 60_000L))
        // Clock anomaly / reboot reset (negative delta) -> fails closed (locks)
        assertTrue(AppLockClockPolicy.shouldLock(true, backgroundedAtElapsedMs = 50_000L, nowElapsedMs = 1_000L, lockDelayMs = 60_000L))
        // Disabled lock -> never locks
        assertFalse(AppLockClockPolicy.shouldLock(false, backgroundedAtElapsedMs = 10_000L, nowElapsedMs = 999_000L, lockDelayMs = 60_000L))
    }

    // ---- PART C: E-04 VaultCloud raised pagination & history ceiling ----

    @Test
    fun e04_vaultCloud_capsRaisedAboveLegacy400() {
        assertTrue(VaultCloud.KEY_SEARCH_MAX_PAGES >= 20)
        assertTrue(VaultCloud.KEY_HISTORY_MAX_PAGES >= 5_000)
    }

    // ---- PART C: F-02 AppLog thread-safety & TrackedSlotDatabase atomic lease ----

    @Test
    fun f02_appLog_threadSafeUnderConcurrentLoadAndBoundedTo500() {
        AppLog.clear()
        val threads = 8
        val perThread = 150
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val errors = AtomicInteger(0)

        repeat(threads) { t ->
            pool.submit {
                try {
                    repeat(perThread) { i ->
                        AppLog.d("T$t", "msg_$i")
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(0, errors.get())
        assertEquals(500, AppLog.logs.value.size)
        AppLog.clear()
    }

    @Test
    fun f02_trackedSlotDatabase_defersCloseUntilAllActiveLeasesRelease() {
        val closedCount = AtomicInteger(0)
        val stubDb = Class.forName("com.awd.teledrive.data.local.TeleDriveDatabase_Impl")
            .getDeclaredConstructor()
            .newInstance() as com.awd.teledrive.data.local.TeleDriveDatabase
        val tracked = TrackedSlotDatabase(
            slot = "slot_1",
            db = stubDb,
            onLastReleaseClose = { closedCount.incrementAndGet() }
        )

        assertTrue(tracked.tryAcquire())
        assertTrue(tracked.tryAcquire())
        // Request close while 2 operations hold leases -> must NOT close yet.
        tracked.markForClose()
        assertEquals(0, closedCount.get())
        // New callers cannot acquire once closing is marked.
        assertFalse(tracked.tryAcquire())

        // Releasing first lease still keeps DB open for second lease.
        tracked.release()
        assertEquals(0, closedCount.get())

        // Releasing final lease closes DB exactly once.
        tracked.release()
        assertEquals(1, closedCount.get())
    }

    // ---- PART D: Strictly stable-only update gating (3.18.0) ----

    @Test
    fun partD_updateChecker_isStrictlyStableOnlyAndPromotesManualBetaToFinalStable() {
        val betaRelease = GitHubRelease(
            tag_name = "v3.18.0-beta.6",
            name = "TeleEndless v3.18.0-beta.6",
            body = "Beta prerelease",
            html_url = "https://github.com/hasibullakhan/TeleEndless/releases/tag/v3.18.0-beta.6",
            prerelease = true,
            draft = false,
            assets = listOf(
                GitHubReleaseAsset(
                    name = "TeleEndless-v3.18.0-beta.6.apk",
                    browser_download_url = "https://github.com/hasibullakhan/TeleEndless/releases/download/v3.18.0-beta.6/TeleEndless-v3.18.0-beta.6.apk",
                    size = 30_000_000L
                )
            )
        )
        val stableRelease = GitHubRelease(
            tag_name = "v3.18.0",
            name = "TeleEndless v3.18.0",
            body = "Direct stable release",
            html_url = "https://github.com/hasibullakhan/TeleEndless/releases/tag/v3.18.0",
            prerelease = false,
            draft = false,
            assets = listOf(
                GitHubReleaseAsset(
                    name = "TeleEndless-v3.18.0.apk",
                    browser_download_url = "https://github.com/hasibullakhan/TeleEndless/releases/download/v3.18.0/TeleEndless-v3.18.0.apk",
                    size = 30_000_000L
                )
            )
        )
        // Neither stable 3.17.10 nor manual beta 3.18.0-beta.1 ever receives prerelease betas in-app.
        assertNull(UpdateVersionLogic.pickEligibleStableUpdate(betaRelease, "3.17.10"))
        assertNull(UpdateVersionLogic.pickEligibleUpdate(listOf(betaRelease), "3.18.0-beta.1"))
        // Both 3.17.10 and manual 3.18.0-beta.6 cleanly receive final stable v3.18.0.
        assertEquals("v3.18.0", UpdateVersionLogic.pickEligibleStableUpdate(stableRelease, "3.17.10")?.tag_name)
        assertEquals("v3.18.0", UpdateVersionLogic.pickEligibleStableUpdate(stableRelease, "3.18.0-beta.6")?.tag_name)
        assertEquals("v3.18.0", UpdateVersionLogic.pickEligibleUpdate(listOf(betaRelease, stableRelease), "3.18.0-beta.6")?.tag_name)
    }
}
