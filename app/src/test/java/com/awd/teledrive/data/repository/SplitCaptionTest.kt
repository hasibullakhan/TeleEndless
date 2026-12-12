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

    @Test
    fun emptyZeroTag_appendDetectStripAndPreserve() {
        val raw = "Gmail - [Confirmation].pdf [VF:vf_docs] [OTIME:1733900000000]"
        val tagged = SplitCaption.appendEmptyZeroTag(raw)
        assertEquals("$raw [EMPTY0]", tagged)
        // Idempotent when appended twice
        assertEquals(tagged, SplitCaption.appendEmptyZeroTag(tagged))

        org.junit.Assert.assertTrue(SplitCaption.isEmptyZeroCaption(tagged))
        org.junit.Assert.assertFalse(SplitCaption.isEmptyZeroCaption(raw))
        assertEquals("Gmail - [Confirmation].pdf", SplitCaption.stripMetadataTags(tagged))
        assertEquals("vf_docs", SplitCaption.parseVirtualFolderTag(tagged))
        assertEquals(1733900000000L, SplitCaption.parseOriginalTimestampTag(tagged))

        val moved = SplitCaption.buildTargetCaption(
            existingCaption = tagged,
            fileName = "Gmail - [Confirmation].pdf",
            targetVirtualFolderId = "vf_archive",
            isEncrypted = false
        )
        org.junit.Assert.assertTrue(SplitCaption.isEmptyZeroCaption(moved))
        assertEquals("vf_archive", SplitCaption.parseVirtualFolderTag(moved))
        assertEquals("Gmail - [Confirmation].pdf", SplitCaption.stripMetadataTags(moved))

        val renamed = SplitCaption.renameCaption(moved, "Receipt [2026] | empty.pdf")
        org.junit.Assert.assertTrue(SplitCaption.isEmptyZeroCaption(renamed))
        assertEquals("Receipt [2026] | empty.pdf", SplitCaption.stripMetadataTags(renamed))
        assertEquals("vf_archive", SplitCaption.parseVirtualFolderTag(renamed))
    }

    @Test
    fun literalEmptyZeroInFilename_isNotMistakenForTrailingTag() {
        val literal = "notes [EMPTY0] final.txt [VF:vf_1] [OTIME:1733900000000]"
        org.junit.Assert.assertFalse(SplitCaption.isEmptyZeroCaption(literal))
        assertEquals("notes [EMPTY0] final.txt", SplitCaption.stripMetadataTags(literal))

        val taggedLiteral = SplitCaption.appendEmptyZeroTag(literal)
        org.junit.Assert.assertTrue(SplitCaption.isEmptyZeroCaption(taggedLiteral))
        assertEquals("notes [EMPTY0] final.txt", SplitCaption.stripMetadataTags(taggedLiteral))
    }
}
