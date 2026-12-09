package com.awd.teledrive.data.stream

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.awd.teledrive.data.remote.TelegramClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.TdApi
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * One big file stored as several Telegram documents, read like a single file. The player asks for
 * "bytes from here" and the right part is found by [locate]; nothing is joined on the phone.
 */
class SplitStream(val partSizes: LongArray, private val reader: PartReader) {
    interface PartReader {
        /** Reads up to [len] bytes of [part] from [offset]; returns the count read (at least 1) or throws. */
        fun read(part: Int, offset: Long, dst: ByteArray, dstOffset: Int, len: Int): Int
        fun close()
    }

    val totalSize: Long = partSizes.sum()

    /** Part index and offset inside that part for a position of the whole file, or null past the end. */
    fun locate(position: Long): Pair<Int, Long>? {
        if (position < 0L || position >= totalSize) return null
        var rest = position
        for (i in partSizes.indices) {
            if (rest < partSizes[i]) return i to rest
            rest -= partSizes[i]
        }
        return null
    }

    fun read(position: Long, dst: ByteArray, dstOffset: Int, len: Int): Int {
        val (part, offset) = locate(position) ?: return -1
        val n = minOf(len.toLong(), partSizes[part] - offset).toInt()
        return reader.read(part, offset, dst, dstOffset, n)
    }

    fun close() = reader.close()
}

/** Open streams by token, so a `tdsplit://<token>` address can be handed to the player. */
object SplitStreamRegistry {
    const val SCHEME = "tdsplit"
    private val streams = ConcurrentHashMap<String, SplitStream>()
    private val counter = AtomicLong(0)

    fun register(stream: SplitStream): String {
        val token = "s${counter.incrementAndGet()}"
        streams[token] = stream
        return token
    }

    fun uriFor(token: String): String = "$SCHEME://$token"

    fun get(token: String): SplitStream? = streams[token]

    fun release(token: String) {
        streams.remove(token)?.close()
    }
}

/**
 * Reads parts straight from Telegram, like Telegram's own apps stream a video: TDLib is asked to
 * download a part from the wanted offset to its end (`DownloadFile(offset, limit = 0)`), so it keeps
 * reading ahead while the player plays; the bytes already there are asked with
 * `GetFileDownloadedPrefixSize` and read from TDLib's own (partly filled) file. A seek far away starts
 * a new range. Near the end of a part, the head of the next part is fetched early.
 */
class TdSplitPartReader(
    private val telegram: TelegramClient,
    private val slot: String,
    private val fileIds: IntArray,
    private val partSizes: LongArray
) : SplitStream.PartReader {
    private var cachePart = -1
    private var cacheStart = 0L
    private var cacheLen = 0
    private val cache = ByteArray(CACHE_BYTES)

    /** The offset each part is being downloaded from (-1 = not started). */
    private val rangeStart = LongArray(fileIds.size) { -1L }
    private val prefetched = BooleanArray(fileIds.size)
    private val paths = arrayOfNulls<String>(fileIds.size)
    @Volatile
    private var closed = false

    @Synchronized
    override fun read(part: Int, offset: Long, dst: ByteArray, dstOffset: Int, len: Int): Int {
        if (closed) throw IOException("The stream is closed")
        if (part == cachePart && offset >= cacheStart && offset < cacheStart + cacheLen) {
            val n = minOf(len.toLong(), cacheStart + cacheLen - offset).toInt()
            System.arraycopy(cache, (offset - cacheStart).toInt(), dst, dstOffset, n)
            return n
        }
        val left = partSizes[part] - offset
        if (left <= 0L) throw IOException("Past the end of part ${part + 1}")
        val want = minOf(CACHE_BYTES.toLong(), left).toInt()
        val available = runBlocking { waitForBytes(part, offset, minOf(want.toLong(), MIN_READY)) }
        val n = minOf(want.toLong(), available).toInt()
        readFromDisk(part, offset, n)
        cachePart = part
        cacheStart = offset
        cacheLen = n
        if (part + 1 < fileIds.size && !prefetched[part + 1] && partSizes[part] - offset < PREFETCH_BEFORE_END) {
            prefetched[part + 1] = true
            telegram.sendToSlot(slot, TdApi.DownloadFile(fileIds[part + 1], 8, 0, PREFETCH_BYTES, false))
        }
        val out = minOf(len, n)
        System.arraycopy(cache, 0, dst, dstOffset, out)
        return out
    }

    private fun readFromDisk(part: Int, offset: Long, n: Int) {
        var lastError: IOException? = null
        repeat(2) {
            val path = paths[part] ?: runBlocking { getFile(fileIds[part]) }?.local?.path?.takeIf { it.isNotEmpty() }
            if (path == null) {
                lastError = IOException("Part ${part + 1} is not on the phone")
                paths[part] = null
                return@repeat
            }
            try {
                RandomAccessFile(path, "r").use { raf ->
                    raf.seek(offset)
                    raf.readFully(cache, 0, n)
                }
                paths[part] = path
                return
            } catch (e: IOException) {
                // TDLib moves a file when its download is complete: ask for the path again.
                lastError = e
                paths[part] = null
            }
        }
        throw lastError ?: IOException("Part ${part + 1} could not be read")
    }

    /** Waits until at least [need] bytes from [offset] of [part] are on the phone; returns how many are. */
    private suspend fun waitForBytes(part: Int, offset: Long, need: Long): Long {
        val fileId = fileIds[part]
        val start = rangeStart[part]
        // A new range when nothing runs yet, or the wanted byte is before it or far beyond what can come soon.
        if (start < 0L || offset < start || offset - start > FAR_SEEK) {
            telegram.sendToSlot(slot, TdApi.DownloadFile(fileId, 32, offset, 0, false))
            rangeStart[part] = offset
        }
        var lastSeen = -1L
        var lastMoveAt = System.currentTimeMillis()
        var restarts = 0
        while (!closed) {
            val have = prefixSize(fileId, offset)
            if (have >= need) return have
            val now = System.currentTimeMillis()
            if (have != lastSeen) {
                lastSeen = have
                lastMoveAt = now
            } else if (now - lastMoveAt > RESTART_AFTER_MS) {
                // Nothing moves: start the range again (lost network, download stopped by someone else).
                if (++restarts > MAX_RESTARTS) throw IOException("Telegram did not deliver part ${part + 1} in time")
                telegram.sendToSlot(slot, TdApi.DownloadFile(fileId, 32, offset, 0, false))
                rangeStart[part] = offset
                lastMoveAt = now
            }
            // Wake up on the next update of this file on its owning slot, or after a short while anyway.
            withTimeoutOrNull(WAIT_STEP_MS) {
                telegram.allSlotFileUpdates.first { (s, u) -> s == slot && u.file.id == fileId }
            }
        }
        throw IOException("The stream is closed")
    }

    private suspend fun prefixSize(fileId: Int, offset: Long): Long = suspendCancellableCoroutine { cont ->
        telegram.sendToSlot(slot, TdApi.GetFileDownloadedPrefixSize(fileId, offset)) { r ->
            if (cont.isActive) cont.resume((r as? TdApi.FileDownloadedPrefixSize)?.size ?: 0L)
        }
    }

    private suspend fun getFile(id: Int): TdApi.File? = withTimeoutOrNull(20_000L) {
        suspendCancellableCoroutine { cont ->
            telegram.sendToSlot(slot, TdApi.GetFile(id)) { r -> if (cont.isActive) cont.resume(r as? TdApi.File) }
        }
    }

    override fun close() {
        closed = true
        fileIds.forEach { id ->
            telegram.sendToSlot(slot, TdApi.CancelDownloadFile(id, false))
            // A part the user asked for (download, offline) stays; one fetched only to play is removed.
            if (!com.awd.teledrive.data.repository.UserRequestedFiles.contains(id)) {
                telegram.sendToSlot(slot, TdApi.DeleteFile(id))
            }
        }
    }

    private companion object {
        const val CACHE_BYTES = 2 * 1024 * 1024
        /** Bytes that must be there before a read returns (a smaller read is fine at the end of a part). */
        const val MIN_READY = 256L * 1024L
        /** A seek further than this past the running range starts a new range. */
        const val FAR_SEEK = 16L * 1024L * 1024L
        const val PREFETCH_BEFORE_END = 16L * 1024L * 1024L
        const val PREFETCH_BYTES = 8L * 1024L * 1024L
        const val WAIT_STEP_MS = 500L
        const val RESTART_AFTER_MS = 30_000L
        const val MAX_RESTARTS = 3
    }
}

/** Gives ExoPlayer the bytes of a registered [SplitStream]. */
@OptIn(UnstableApi::class)
class SplitStreamDataSource : BaseDataSource(false) {
    private var uri: Uri? = null
    private var stream: SplitStream? = null
    private var position = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val s = SplitStreamRegistry.get(dataSpec.uri.host.orEmpty())
            ?: throw IOException("The stream is closed")
        stream = s
        if (dataSpec.position > s.totalSize) {
            throw DataSourceException(androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        position = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, s.totalSize - position)
        } else {
            s.totalSize - position
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val s = stream ?: throw IOException("The stream is closed")
        val n = s.read(position, buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (n <= 0) return C.RESULT_END_OF_INPUT
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        stream = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}

/** Plays `tdsplit://` addresses from [SplitStreamDataSource] and everything else from [network]. */
@OptIn(UnstableApi::class)
class RoutingDataSourceFactory(private val network: DataSource.Factory) : DataSource.Factory {
    override fun createDataSource(): DataSource = Routing(network.createDataSource(), SplitStreamDataSource())

    private class Routing(private val network: DataSource, private val split: DataSource) : DataSource {
        private var active: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            network.addTransferListener(transferListener)
            split.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val target = if (dataSpec.uri.scheme == SplitStreamRegistry.SCHEME) split else network
            active = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = active?.uri

        override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                active?.close()
            } finally {
                active = null
            }
        }
    }
}
