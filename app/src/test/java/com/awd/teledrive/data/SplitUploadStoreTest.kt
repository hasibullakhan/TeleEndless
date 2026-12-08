package com.awd.teledrive.data

import com.awd.teledrive.data.repository.SplitUploadJob
import com.awd.teledrive.data.repository.SplitUploadStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SplitUploadStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun job(done: List<Long> = emptyList()) = SplitUploadJob(
        groupId = "abc123", slot = "default", fileName = "movie.mp4", chatId = 42L,
        totalSize = 3_000_000_000L, partCount = 2, doneIds = done, createdAt = 5L
    )

    @Test
    fun savedJobComesBackWithItsProgress() {
        val store = SplitUploadStore(tmp.newFolder("jobs"))
        store.save(job())
        store.save(job().withDone(777L))
        val loaded = store.loadAll()
        assertEquals(1, loaded.size)
        assertEquals(listOf(777L), loaded[0].doneIds)
        assertEquals(1, loaded[0].nextPart)
        assertFalse(loaded[0].isComplete)
    }

    @Test
    fun jobIsCompleteWhenEveryPartIsConfirmed() {
        val j = job().withDone(1L).withDone(2L)
        assertTrue(j.isComplete)
    }

    @Test
    fun deleteRemovesJournalAndParts() {
        val root = tmp.newFolder("jobs2")
        val store = SplitUploadStore(root)
        store.save(job())
        java.io.File(store.jobDir("abc123"), "movie.mp4.part0").writeText("x")
        store.delete("abc123")
        assertTrue(store.loadAll().isEmpty())
        assertFalse(store.jobDir("abc123").exists())
    }

    @Test
    fun brokenJournalIsIgnored() {
        val root = tmp.newFolder("jobs3")
        val store = SplitUploadStore(root)
        java.io.File(root, "bad").mkdirs()
        java.io.File(root, "bad/job.json").writeText("{not json")
        assertTrue(store.loadAll().isEmpty())
    }

    @Test
    fun captionMatchesTheDriveFormat() {
        assertEquals("[TD_SPLIT|ID:abc123|PART:1/2|NAME:movie.mp4][VF:7]", job().caption(1, "[VF:7]"))
        assertEquals("movie.mp4.part1", job().partName(1))
    }

    @Test
    fun journalFrom3142BetaStillLoadsAndFindsItsParts() {
        val root = tmp.newFolder("jobs4")
        val store = SplitUploadStore(root)
        java.io.File(root, "old").mkdirs()
        java.io.File(root, "old/job.json").writeText(
            """{"groupId":"old","slot":"default","fileName":"movie.mp4","chatId":1,"totalSize":3000,"partCount":2,"doneIds":[5]}"""
        )
        java.io.File(root, "old/staged_name.mp4.part1").writeText("x")
        val job = store.loadAll().single()
        assertEquals(null, job.sourcePath)
        assertEquals(0L, job.partSize)
        assertEquals(1, job.nextPart)
        assertEquals("staged_name.mp4.part1", store.existingPart(job, 1)?.name)
        assertEquals(null, store.existingPart(job, 0))
    }

    @Test
    fun newFieldsSurviveSaveAndLoad() {
        val store = SplitUploadStore(tmp.newFolder("jobs5"))
        store.save(job().copy(sourcePath = "/x/source", partSize = 1000L))
        val loaded = store.load("abc123")!!
        assertEquals("/x/source", loaded.sourcePath)
        assertEquals(1000L, loaded.partSize)
    }
}
