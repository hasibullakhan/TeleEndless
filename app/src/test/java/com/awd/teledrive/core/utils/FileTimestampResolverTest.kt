package com.awd.teledrive.core.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class FileTimestampResolverTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private val now2026 = 1_796_947_200_000L // 2026-12-10T00:00:00Z

    @Test
    fun normalizeEpochToMillis_handlesSecondsMillisAndInvalidValues() {
        assertEquals(1_700_000_000_000L, FileTimestampResolver.normalizeEpochToMillis(1_700_000_000L, now2026))
        assertEquals(1_700_000_000_123L, FileTimestampResolver.normalizeEpochToMillis(1_700_000_000_123L, now2026))
        assertNull(FileTimestampResolver.normalizeEpochToMillis(0L, now2026))
        assertNull(FileTimestampResolver.normalizeEpochToMillis(1000L, now2026)) // 1970 placeholder
        assertNull(FileTimestampResolver.normalizeEpochToMillis(now2026 + 7L * 24 * 3600 * 1000, now2026)) // far future
    }

    @Test
    fun parseFilenameTimestampMillis_parsesCameraScreenshotsAndWhatsAppOrder() {
        val cam = FileTimestampResolver.parseFilenameTimestampMillis("IMG_20261209_143022.jpg", utc, now2026)
        val shot = FileTimestampResolver.parseFilenameTimestampMillis("Screenshot_2026-12-09-17-19-26-777_com.awd.teledrive.jpg", utc, now2026)
        val wa3 = FileTimestampResolver.parseFilenameTimestampMillis("IMG-20261208-WA0003.jpg", utc, now2026)
        val wa14 = FileTimestampResolver.parseFilenameTimestampMillis("IMG-20261208-WA0014.jpg", utc, now2026)
        val noDate = FileTimestampResolver.parseFilenameTimestampMillis("40366.jpg", utc, now2026)

        assertTrue(cam != null && shot != null && shot > cam)
        assertTrue(wa3 != null && wa14 != null && wa14 > wa3)
        assertNull(noDate)
    }

    @Test
    fun resolveBatchMillis_keepsRealDatesAndPreservesSelectionOrderForUndatedFiles() {
        val realOlder = 1_700_000_000_000L
        val realNewer = 1_750_000_000_000L
        val base = 1_796_900_000_000L

        val result = FileTimestampResolver.resolveBatchMillis(
            candidates = listOf(realOlder, null, realNewer, null, null),
            batchBaseMs = base
        )

        assertEquals(realOlder, result[0])
        assertEquals(realNewer, result[2])
        // Undated items preserve exact selection order (descending under default Date ↓ sort)
        // and stay at least 1 second apart so second-precision Vault preserves the exact order too.
        assertTrue(result[1] > result[3])
        assertTrue(result[3] > result[4])
        assertTrue((result[1] / 1000L) > (result[3] / 1000L))
        assertTrue((result[3] / 1000L) > (result[4] / 1000L))
    }

    @Test
    fun selectFastTimestamp_prioritizesDateTakenThenFilenameThenModified() {
        val taken = 1_710_000_000_000L
        val docMod = 1_720_000_000_000L
        val mediaMod = 1_730_000_000_000L

        // 1. DATE_TAKEN wins over filename and modified dates
        assertEquals(
            taken,
            FileTimestampResolver.selectFastTimestamp(
                dateTakenMillis = taken,
                fileName = "IMG_20261209_143022.jpg",
                docLastModifiedMillis = docMod,
                dateModifiedMillis = mediaMod,
                zone = utc,
                nowMs = now2026
            )
        )

        // 2. Filename capture timestamp wins over modified date when DATE_TAKEN is absent
        val fromName = FileTimestampResolver.parseFilenameTimestampMillis("IMG_20261209_143022.jpg", utc, now2026)
        assertEquals(
            fromName,
            FileTimestampResolver.selectFastTimestamp(
                dateTakenMillis = null,
                fileName = "IMG_20261209_143022.jpg",
                docLastModifiedMillis = docMod,
                dateModifiedMillis = mediaMod,
                zone = utc,
                nowMs = now2026
            )
        )

        // 3. Document last_modified wins for undated documents (PDF/DOCX)
        assertEquals(
            docMod,
            FileTimestampResolver.selectFastTimestamp(
                dateTakenMillis = null,
                fileName = "report.pdf",
                docLastModifiedMillis = docMod,
                dateModifiedMillis = mediaMod,
                zone = utc,
                nowMs = now2026
            )
        )

        // 4. Returns null when nothing is plausible (so batch selection order fallback takes over)
        assertNull(
            FileTimestampResolver.selectFastTimestamp(
                dateTakenMillis = 0L,
                fileName = "random.bin",
                docLastModifiedMillis = null,
                dateModifiedMillis = now2026 + 7L * 24 * 3600 * 1000,
                zone = utc,
                nowMs = now2026
            )
        )
    }
}
