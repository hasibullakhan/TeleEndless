package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SplitCaptionTest {

    @Test
    fun parseSplitMetadata_handlesBracketsAndPipesInFilename() {
        val name = "Movie [1080p] [x265] | Director's Cut.mkv"
        val caption = "[TD_SPLIT|ID:grp42|PART:0/3|NAME:$name][VF:vf_movies] [OTIME:1700000123456] [ENC]"

        val meta = SplitCaption.parseSplitMetadata(caption)
        assertNotNull(meta)
        assertEquals("grp42", meta!!.groupId)
        assertEquals(0, meta.partIndex)
        assertEquals(3, meta.totalParts)
        assertEquals(name, meta.originalName)
        assertEquals("vf_movies", SplitCaption.parseVirtualFolderTag(caption))
        assertEquals(1700000123456L, SplitCaption.parseOriginalTimestampTag(caption))
    }

    @Test
    fun parseSplitMetadata_backwardCompatibleWithLegacyFormat() {
        val caption = "[TD_SPLIT|ID:abc|PART:1/2|NAME:backup.zip]"
        val meta = SplitCaption.parseSplitMetadata(caption)
        assertEquals(SplitCaption.SplitMeta("abc", 1, 2, "backup.zip"), meta)
        assertNull(SplitCaption.parseVirtualFolderTag(caption))
        assertNull(SplitCaption.parseOriginalTimestampTag(caption))
    }

    @Test
    fun buildTargetCaption_preservesSplitMetaWithSpecialCharsAndUpdatesVf() {
        val name = "Show [S01E01] | Final.mp4"
        val existing = "[TD_SPLIT|ID:g9|PART:2/4|NAME:$name][VF:old_vf] [OTIME:1711111111111] [ENC]"
        val rebuilt = SplitCaption.buildTargetCaption(
            existingCaption = existing,
            fileName = name,
            targetVirtualFolderId = "new_vf",
            isEncrypted = true
        )
        assertEquals("[TD_SPLIT|ID:g9|PART:2/4|NAME:$name][VF:new_vf] [OTIME:1711111111111] [ENC]", rebuilt)
        assertEquals(name, SplitCaption.parseSplitMetadata(rebuilt)?.originalName)
        assertEquals("new_vf", SplitCaption.parseVirtualFolderTag(rebuilt))
    }

    @Test
    fun renameCaption_preservesTrailingTagsForBothSplitAndRegularFiles() {
        val splitOld = "[TD_SPLIT|ID:g1|PART:0/2|NAME:old [v1] | cut.mkv][VF:v9] [OTIME:12345] [ENC]"
        val splitRenamed = SplitCaption.renameCaption(splitOld, "new [v2] | cut.mkv")
        assertEquals("[TD_SPLIT|ID:g1|PART:0/2|NAME:new [v2] | cut.mkv][VF:v9] [OTIME:12345] [ENC]", splitRenamed)

        val plainOld = "report [2025] | draft.pdf [VF:work] [OTIME:99999] [ENC]"
        val plainRenamed = SplitCaption.renameCaption(plainOld, "report [2026] | final.pdf")
        assertEquals("report [2026] | final.pdf [VF:work] [OTIME:99999] [ENC]", plainRenamed)
    }
}
