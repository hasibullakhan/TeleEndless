package com.awd.teledrive.data.remote

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class SlotTdUpdate(
    val slotId: String,
    val update: TdApi.Object
)

@Singleton
class TelegramClient @Inject constructor() {
    private val clientExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        Log.e("TelegramClient", "Unhandled TelegramClient coroutine error: ${throwable.message}", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + clientExceptionHandler)
    private val clients = ConcurrentHashMap<String, Client>()
    private val recreatingSlots = ConcurrentHashMap.newKeySet<String>()
    /** Slots whose old TDLib client is still closing: never spawn a competing client on the same td.binlog. */
    private val closingSlots = ConcurrentHashMap.newKeySet<String>()
    /** Slots whose files are being deleted (account removal): no new client may start on them until unblocked. */
    private val blockedSlots = ConcurrentHashMap.newKeySet<String>()

    private val _activeSlotId = MutableStateFlow("default")
    val activeSlotId: StateFlow<String> = _activeSlotId.asStateFlow()

    private val _updates = MutableSharedFlow<TdApi.Object>(extraBufferCapacity = 2000)
    val updates = _updates.asSharedFlow()

    private val _slotUpdates = MutableSharedFlow<SlotTdUpdate>(extraBufferCapacity = 2000)
    val slotUpdates = _slotUpdates.asSharedFlow()

    private val _slotFileUpdates = MutableSharedFlow<Pair<String, TdApi.UpdateFile>>(
        extraBufferCapacity = 4096,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    val fileUpdates = updates.filterIsInstance<TdApi.UpdateFile>()
    /** File progress/completion updates from ALL live account slots (never suspends the shared update pump). */
    val allSlotFileUpdates: kotlinx.coroutines.flow.Flow<Pair<String, TdApi.UpdateFile>> =
        _slotFileUpdates.asSharedFlow()

    /**
     * TDLib's callback only queues an update here; one pump delivers them in order. Critical
     * non-file updates (send succeeded/failed, auth, connection) suspend rather than drop, while
     * high-volume [TdApi.UpdateFile] progress packets use non-blocking dispatch so a slow transfer
     * collector can never deadlock the pump and starve Gallery/Vault/Drive uploads.
     */
    private class Queued(val slot: String, val update: TdApi.Object, val active: Boolean)
    private val inbox = Channel<Queued>(Channel.UNLIMITED)

    @Volatile
    private var isNativeLoaded = false

    init {
        scope.launch {
            for (item in inbox) {
                try {
                    if (item.update is TdApi.UpdateFile) {
                        _slotFileUpdates.tryEmit(item.slot to item.update)
                        _slotUpdates.tryEmit(SlotTdUpdate(item.slot, item.update))
                        if (item.active) _updates.tryEmit(item.update)
                    } else {
                        _slotUpdates.emit(SlotTdUpdate(item.slot, item.update))
                        if (item.active) _updates.emit(item.update)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("TelegramClient", "Update delivery failed", e)
                }
            }
        }
        ensureNativeLoaded()
        getOrCreateClient("default")
    }

    private fun ensureNativeLoaded() {
        if (isNativeLoaded) return
        synchronized(this) {
            if (isNativeLoaded) return
            try {
                System.loadLibrary("tdjni")
                isNativeLoaded = true
                Log.d("TelegramClient", "TDLib native library loaded successfully")
            } catch (e: UnsatisfiedLinkError) {
                Log.e("TelegramClient", "Failed to load TDLib native library", e)
            } catch (e: Exception) {
                Log.e("TelegramClient", "Error loading TDLib native library", e)
            }
        }
    }

    @Synchronized
    fun getOrCreateClient(slotId: String): Client? {
        ensureNativeLoaded()
        val cleanSlot = slotId.ifBlank { "default" }
        clients[cleanSlot]?.let { return it }
        if (cleanSlot in blockedSlots || cleanSlot in closingSlots) {
            Log.w("TelegramClient", "Slot $cleanSlot is closing or being removed; no client is started for it now")
            return null
        }
        return try {
            val tdExceptionHandler = Client.ExceptionHandler { t ->
                Log.e("TelegramClient", "Unhandled TDLib callback exception on slot $cleanSlot: ${t?.message}", t)
            }
            val newClient = Client.create(
                { update ->
                    inbox.trySend(Queued(cleanSlot, update, _activeSlotId.value == cleanSlot))
                },
                tdExceptionHandler,
                tdExceptionHandler
            )
            clients[cleanSlot] = newClient
            newClient
        } catch (e: Exception) {
            Log.e("TelegramClient", "Error creating TDLib client for slot $cleanSlot", e)
            null
        }
    }

    fun switchSlot(slotId: String) {
        val cleanSlot = slotId.ifBlank { "default" }
        _activeSlotId.value = cleanSlot
        getOrCreateClient(cleanSlot)
    }

    fun isRecreating(slotId: String): Boolean {
        val cleanSlot = slotId.ifBlank { "default" }
        return recreatingSlots.contains(cleanSlot)
    }

    fun recreateSlotClient(slotId: String, onRecreated: (() -> Unit)? = null) {
        val cleanSlot = slotId.ifBlank { "default" }
        if (!recreatingSlots.add(cleanSlot)) {
            Log.d("TelegramClient", "Slot $cleanSlot is already undergoing recreation, queuing callback")
            scope.launch {
                var waitCount = 0
                while (recreatingSlots.contains(cleanSlot) && waitCount < 10) {
                    delay(100)
                    waitCount++
                }
                withContext(Dispatchers.Main) {
                    onRecreated?.invoke()
                }
            }
            return
        }

        val oldClient = synchronized(this) {
            closingSlots.add(cleanSlot)
            clients.remove(cleanSlot)
        }

        scope.launch(Dispatchers.IO) {
            try {
                if (oldClient != null) {
                    val closedLatch = CountDownLatch(1)
                    try {
                        oldClient.send(TdApi.Close()) {
                            closedLatch.countDown()
                        }
                        closedLatch.await(700, TimeUnit.MILLISECONDS)
                    } catch (e: Exception) {
                        Log.e("TelegramClient", "Error while closing old client on slot $cleanSlot", e)
                    }
                }
                // Give native OS file descriptors time to unlock td.binlog
                delay(150)
            } finally {
                closingSlots.remove(cleanSlot)
            }
            getOrCreateClient(cleanSlot)
            recreatingSlots.remove(cleanSlot)
            withContext(Dispatchers.Main) {
                onRecreated?.invoke()
            }
        }
    }

    fun blockSlot(slotId: String) { blockedSlots.add(slotId.ifBlank { "default" }) }

    fun unblockSlot(slotId: String) { blockedSlots.remove(slotId.ifBlank { "default" }) }

    fun removeSlotClient(slotId: String) {
        val cleanSlot = slotId.ifBlank { "default" }
        val removed = clients.remove(cleanSlot)
        if (removed != null) {
            try {
                removed.send(TdApi.Close()) {}
            } catch (_: Exception) {}
        }
    }

    /** Accounts whose TDLib client is running in this process. */
    fun liveSlotIds(): Set<String> = clients.keys.toSet()

    fun send(
        function: TdApi.Function<out TdApi.Object>,
        resultHandler: Client.ResultHandler = Client.ResultHandler { }
    ) {
        sendToSlot(_activeSlotId.value, function, resultHandler)
    }

    fun sendToSlot(
        slotId: String,
        function: TdApi.Function<out TdApi.Object>,
        resultHandler: Client.ResultHandler = Client.ResultHandler { }
    ) {
        val currentClient = getOrCreateClient(slotId)
        if (currentClient != null) {
            try {
                currentClient.send(function, resultHandler)
            } catch (t: Throwable) {
                Log.e("TelegramClient", "TDLib send failed for slot $slotId: ${t.message}", t)
                resultHandler.onResult(TdApi.Error(500, t.message ?: "TDLib send failed"))
            }
        } else {
            Log.e("TelegramClient", "Cannot send request: client is null for slot $slotId")
            resultHandler.onResult(TdApi.Error(500, "TDLib client not initialized"))
        }
    }
}
