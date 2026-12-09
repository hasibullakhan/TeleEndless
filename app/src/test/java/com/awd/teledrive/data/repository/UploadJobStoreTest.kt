package com.awd.teledrive.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UploadJobStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun job(key: String, at: Long) = UploadJob(
        key = key, slot = "default", fileName = "a [b].mp4", chatId = 42L, virtualFolderId = "7",
        encrypt = true, size = 1234L, sourcePath = "/x/source", caption = "a [b].mp4 [VF:7]", createdAt = at
    )

    @Test
    fun saveLoadUpdateDelete() {
        val store = UploadJobStore(tmp.root)
        store.save(job("k2", 20))
        store.save(job("k1", 10))
        assertEquals(listOf("k1", "k2"), store.loadAll().map { it.key })
        store.update("k1") { it.copy(sentCaption = "a [b].mp4 [VF:7] [ENC]", attempts = 1) }
        val loaded = store.load("k1")!!
        assertEquals("a [b].mp4 [VF:7] [ENC]", loaded.sentCaption)
        assertEquals(1, loaded.attempts)
        store.delete("k1")
        assertNull(store.load("k1"))
        assertEquals(listOf("k2"), store.loadAll().map { it.key })
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val store = UploadJobStore(tmp.root)
        store.save(job("k", 1))
        val f = java.io.File(store.jobDir("k"), "job.json")
        f.writeText(f.readText().replace("{", "{\"futureField\":true,"))
        assertEquals("k", store.load("k")!!.key)
    }
}
