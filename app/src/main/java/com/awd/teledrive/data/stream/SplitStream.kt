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
import kotlinx.coroutines.delay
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
 * Reads parts straight from Telegram: asks TDLib for a window of a part, waits until it is on the
 * phone and reads it from TDLib's own (partly filled) file. Only the windows the player needs are
 * downloaded, so a movie starts after a few MB and seeking never downloads the whole file.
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
    private var cache = ByteArray(0)

    @Synchronized
    override fun read(part: Int, offset: Long, dst: ByteArray, dstOffset: Int, len: Int): Int {
        if (part == cachePart && offset >= cacheStart && offset < cacheStart + cacheLen) {
            val n = minOf(len.toLong(), cacheStart + cacheLen - offset).toInt()
            System.arraycopy(cache, (offset - cacheStart).toInt(), dst, dstOffset, n)
            return n
        }
        val window = minOf(WINDOW, partSizes[part] - offset).toInt()
        if (window <= 0) throw IOException("Past the end of part $part")
        val path = runBlocking { fetch(fileIds[part], offset, window.toLong()) }
            ?: throw IOException("Telegram did not deliver part ${part + 1} in time")
        if (cache.size < window) cache = ByteArray(window)
        RandomAccessFile(path, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(cache, 0, window)
        }
        cachePart = part
        cacheStart = offset
        cacheLen = window
        val n = minOf(len, window)
        System.arraycopy(cache, 0, dst, dstOffset, n)
        return n
    }

    override fun close() {
        fileIds.forEach { id ->
            telegram.sendToSlot(slot, TdApi.CancelDownloadFile(id, false))
            telegram.sendToSlot(slot, TdApi.DeleteFile(id))
        }
    }

    private suspend fun getFile(id: Int): TdApi.File? = suspendCancellableCoroutine { cont ->
        telegram.sendToSlot(slot, TdApi.GetFile(id)) { r -> if (cont.isActive) cont.resume(r as? TdApi.File) }
    }

    /** The path of TDLib's file once [length] bytes from [offset] are in it; null on timeout. */
    private suspend fun fetch(fileId: Int, offset: Long, length: Long): String? {
        telegram.sendToSlot(slot, TdApi.DownloadFile(fileId, 32, offset, length, false))
        return withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            var result: String? = null
            var waited = 0
            while (result == null) {
                val f = getFile(fileId)
                if (f != null) {
                    val ready = f.local.isDownloadingCompleted ||
                        (f.local.downloadOffset == offset && f.local.downloadedPrefixSize >= length)
                    if (ready && f.local.path.isNotEmpty()) {
                        result = f.local.path
                        break
                    }
                    if (!f.local.isDownloadingActive) {
                        if (!f.local.canBeDownloaded) return@withTimeoutOrNull null
                        if (++waited % 10 == 0) {
                            telegram.sendToSlot(slot, TdApi.DownloadFile(fileId, 32, offset, length, false))
                        }
                    }
                }
                delay(POLL_MS)
            }
            result
        }
    }

    private companion object {
        const val WINDOW = 4L * 1024L * 1024L
        const val FETCH_TIMEOUT_MS = 90_000L
        const val POLL_MS = 60L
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
