package com.awd.teledrive.data.remote

import android.util.Log
import com.awd.teledrive.core.CrashLog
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

data class SlotTdUpdate(
    val slotId: String,
    val update: TdApi.Object
)

@Singleton
class TelegramClient @Inject constructor() {
    private val clientExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        Log.e("TelegramClient", "Unhandled TelegramClient coroutine error: ${throwable.message}", throwable)
        CrashLog.recordTdException("coroutine", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + clientExceptionHandler)
    private val clients = ConcurrentHashMap<String, Client>()
    /** Per-slot Mutex + AuthorizationStateClosed waiter (F-01). */
    private val lifecycleCoordinator = SlotLifecycleCoordinator()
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
     * Bounded TDLib update channels (F-02):
     * - [fileUpdateInbox] carries high-volume [TdApi.UpdateFile] progress packets with bounded capacity
     *   and [BufferOverflow.DROP_OLDEST] so transfer floods never cause unbounded heap growth or stall
     *   folder navigation.
     * - [criticalInbox] carries auth, connection, message-send, and delete updates with bounded capacity;
     *   if momentarily full from the TDLib callback thread, overflow falls back to an async suspending
     *   send on [scope] so critical auth/message-state updates are NEVER dropped.
     */
    private class Queued(val slot: String, val update: TdApi.Object, val active: Boolean)
    private val fileDropCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val criticalSpillCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val emitMissCounter = java.util.concurrent.atomic.AtomicLong(0L)

    private val fileUpdateInbox = Channel<Queued>(
        capacity = FILE_INBOX_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = {
            fileDropCounter.incrementAndGet()
            publishChannelDiagnostics()
        }
    )
    private val criticalInbox = Channel<Queued>(
        capacity = CRITICAL_INBOX_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND
    )

    @Volatile
    private var isNativeLoaded = false

    companion object {
        const val FILE_INBOX_CAPACITY = 2048
        const val CRITICAL_INBOX_CAPACITY = 4096
    }

    private fun publishChannelDiagnostics() {
        CrashLog.recordTdChannelStats(
            fileDropCount = fileDropCounter.get(),
            criticalSpillCount = criticalSpillCounter.get(),
            emitMissCount = emitMissCounter.get(),
            fileInboxCapacity = FILE_INBOX_CAPACITY,
            criticalInboxCapacity = CRITICAL_INBOX_CAPACITY
        )
    }

    init {
        publishChannelDiagnostics()
        scope.launch {
            for (item in fileUpdateInbox) {
                try {
                    val fileUpdate = item.update as? TdApi.UpdateFile ?: continue
                    _slotFileUpdates.tryEmit(item.slot to fileUpdate)
                    val slotOk = _slotUpdates.tryEmit(SlotTdUpdate(item.slot, fileUpdate))
                    val activeOk = if (item.active) _updates.tryEmit(fileUpdate) else true
                    if (!slotOk || !activeOk) {
                        emitMissCounter.incrementAndGet()
                        publishChannelDiagnostics()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("TelegramClient", "File update delivery failed", e)
                    CrashLog.recordTdException(item.slot, e)
                }
            }
        }
        scope.launch {
            for (item in criticalInbox) {
                try {
                    _slotUpdates.emit(SlotTdUpdate(item.slot, item.update))
                    if (item.active) _updates.emit(item.update)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("TelegramClient", "Critical update delivery failed", e)
                    CrashLog.recordTdException(item.slot, e)
                }
            }
        }
        ensureNativeLoaded()
        getOrCreateClient("default")
    }

    private fun enqueueIncomingUpdate(slot: String, update: TdApi.Object, active: Boolean) {
        when (update) {
            is TdApi.UpdateConnectionState -> {
                val stateEnum = when (update.state) {
                    is TdApi.ConnectionStateWaitingForNetwork -> com.awd.teledrive.core.diagnostics.TdConnectionEnum.WAITING_FOR_NETWORK
                    is TdApi.ConnectionStateConnectingToProxy -> com.awd.teledrive.core.diagnostics.TdConnectionEnum.CONNECTING_TO_PROXY
                    is TdApi.ConnectionStateConnecting -> com.awd.teledrive.core.diagnostics.TdConnectionEnum.CONNECTING
                    is TdApi.ConnectionStateUpdating -> com.awd.teledrive.core.diagnostics.TdConnectionEnum.UPDATING
                    is TdApi.ConnectionStateReady -> com.awd.teledrive.core.diagnostics.TdConnectionEnum.READY
                    else -> com.awd.teledrive.core.diagnostics.TdConnectionEnum.UNKNOWN
                }
                CrashLog.recordConnectionState(slot, stateEnum)
            }
            is TdApi.UpdateAuthorizationState -> {
                val authEnum = when (update.authorizationState) {
                    is TdApi.AuthorizationStateReady -> com.awd.teledrive.core.diagnostics.TdAuthEnum.READY
                    is TdApi.AuthorizationStateLoggingOut -> com.awd.teledrive.core.diagnostics.TdAuthEnum.LOGGING_OUT
                    is TdApi.AuthorizationStateClosing -> com.awd.teledrive.core.diagnostics.TdAuthEnum.CLOSING
                    is TdApi.AuthorizationStateClosed -> com.awd.teledrive.core.diagnostics.TdAuthEnum.CLOSED
                    else -> com.awd.teledrive.core.diagnostics.TdAuthEnum.WAITING
                }
                CrashLog.recordAuthState(slot, authEnum)
            }
        }
        val queued = Queued(slot, update, active)
        if (update is TdApi.UpdateFile) {
            fileUpdateInbox.trySend(queued)
        } else {
            val sent = criticalInbox.trySend(queued)
            if (sent.isFailure && !sent.isClosed) {
                // Bounded channel momentarily saturated: never drop critical auth/message-state updates.
                criticalSpillCounter.incrementAndGet()
                publishChannelDiagnostics()
                scope.launch { criticalInbox.send(queued) }
            }
        }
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
                CrashLog.recordTdException("native_load", e)
            } catch (e: Exception) {
                Log.e("TelegramClient", "Error loading TDLib native library", e)
                CrashLog.recordTdException("native_load", e)
            }
        }
    }

    @Synchronized
    fun getOrCreateClient(slotId: String): Client? {
        return getOrCreateClientInternal(slotId, allowDuringRecreate = false)
    }

    @Synchronized
    private fun getOrCreateClientInternal(slotId: String, allowDuringRecreate: Boolean): Client? {
        ensureNativeLoaded()
        val cleanSlot = slotId.ifBlank { "default" }
        clients[cleanSlot]?.let { return it }
        if (cleanSlot in blockedSlots || (!allowDuringRecreate && lifecycleCoordinator.isClosingOrRecreating(cleanSlot))) {
            Log.w("TelegramClient", "Slot $cleanSlot is closing or being removed; no client is started for it now")
            return null
        }
        return try {
            val tdExceptionHandler = Client.ExceptionHandler { t ->
                Log.e("TelegramClient", "Unhandled TDLib callback exception on slot $cleanSlot: ${t?.message}", t)
                CrashLog.recordTdException(cleanSlot, t)
            }
            val newClient = Client.create(
                { update ->
                    // Unblock any lifecycle waiter immediately on AuthorizationStateClosed without
                    // waiting for downstream coroutine collectors.
                    if ((update as? TdApi.UpdateAuthorizationState)?.authorizationState is TdApi.AuthorizationStateClosed) {
                        lifecycleCoordinator.onAuthorizationStateClosed(cleanSlot)
                    }
                    enqueueIncomingUpdate(cleanSlot, update, _activeSlotId.value == cleanSlot)
                },
                tdExceptionHandler,
                tdExceptionHandler
            )
            clients[cleanSlot] = newClient
            newClient
        } catch (e: Exception) {
            Log.e("TelegramClient", "Error creating TDLib client for slot $cleanSlot", e)
            CrashLog.recordTdException(cleanSlot, e)
            null
        }
    }

    fun switchSlot(slotId: String) {
        val cleanSlot = slotId.ifBlank { "default" }
        _activeSlotId.value = cleanSlot
        CrashLog.record("slot_switch to=${CrashLog.anonymizeSlot(cleanSlot)}")
        getOrCreateClient(cleanSlot)
    }

    fun isRecreating(slotId: String): Boolean {
        val cleanSlot = slotId.ifBlank { "default" }
        return lifecycleCoordinator.isRecreating(cleanSlot)
    }

    /**
     * Closes the existing TDLib client on [slotId], awaits `AuthorizationStateClosed` under a
     * per-slot Mutex, and only then opens the replacement client on the same directory (F-01).
     */
    suspend fun recreateSlotClientSuspend(slotId: String): Boolean {
        val cleanSlot = slotId.ifBlank { "default" }
        CrashLog.record("td_recreate start")
        val observedClosed = lifecycleCoordinator.recreateSlot(
            slotId = cleanSlot,
            sendClose = {
                val oldClient = synchronized(this@TelegramClient) { clients.remove(cleanSlot) }
                if (oldClient == null) {
                    false
                } else {
                    withTimeoutOrNull(2_000L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            try {
                                oldClient.send(TdApi.Close()) {
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            } catch (e: Exception) {
                                Log.e("TelegramClient", "Error while closing old client on slot $cleanSlot", e)
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                    }
                    true
                }
            },
            createClient = {
                // Brief yield so OS file locks on td.binlog settle cleanly after AuthorizationStateClosed.
                delay(50)
                getOrCreateClientInternal(cleanSlot, allowDuringRecreate = true)
            }
        )
        CrashLog.record("td_recreate done closed=$observedClosed")
        return observedClosed
    }

    fun recreateSlotClient(slotId: String, onRecreated: (() -> Unit)? = null) {
        val cleanSlot = slotId.ifBlank { "default" }
        scope.launch(Dispatchers.IO) {
            recreateSlotClientSuspend(cleanSlot)
            if (onRecreated != null) {
                withContext(Dispatchers.Main) {
                    onRecreated.invoke()
                }
            }
        }
    }

    /**
     * Logs out (or closes) the TDLib client on [slotId] and suspends until `AuthorizationStateClosed`
     * is received (bounded by [timeoutMs]) under the per-slot Mutex. Used before tearing down
     * storage or restarting the Activity on logout (F-01).
     */
    suspend fun closeSlotAndAwaitClosed(
        slotId: String,
        sendLogOut: Boolean = false,
        timeoutMs: Long = SlotLifecycleCoordinator.DEFAULT_CLOSE_TIMEOUT_MS
    ): Boolean {
        val cleanSlot = slotId.ifBlank { "default" }
        CrashLog.record("td_close start logout=$sendLogOut")
        val observed = lifecycleCoordinator.closeSlotAndAwait(
            slotId = cleanSlot,
            timeoutMs = timeoutMs,
            sendCloseOrLogout = {
                val oldClient = synchronized(this@TelegramClient) { clients.remove(cleanSlot) }
                if (oldClient == null) {
                    false
                } else {
                    withTimeoutOrNull(2_000L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            try {
                                val req: TdApi.Function<out TdApi.Object> = if (sendLogOut) TdApi.LogOut() else TdApi.Close()
                                oldClient.send(req) {
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            } catch (e: Exception) {
                                Log.e("TelegramClient", "Error while closing slot $cleanSlot", e)
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                    }
                    true
                }
            }
        )
        CrashLog.record("td_close done closed=$observed")
        return observed
    }

    fun blockSlot(slotId: String) { blockedSlots.add(slotId.ifBlank { "default" }) }

    fun unblockSlot(slotId: String) { blockedSlots.remove(slotId.ifBlank { "default" }) }

    fun removeSlotClient(slotId: String) {
        val cleanSlot = slotId.ifBlank { "default" }
        scope.launch {
            closeSlotAndAwaitClosed(cleanSlot, sendLogOut = false)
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
                CrashLog.recordTdException(slotId, t)
                resultHandler.onResult(TdApi.Error(500, t.message ?: "TDLib send failed"))
            }
        } else {
            Log.e("TelegramClient", "Cannot send request: client is null for slot $slotId")
            resultHandler.onResult(TdApi.Error(500, "TDLib client not initialized"))
        }
    }
}
