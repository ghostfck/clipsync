package com.clipsync.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.clipsync.app.MainActivity
import com.clipsync.app.R
import com.clipsync.app.SendClipboardActivity
import com.clipsync.app.clipboard.ClipboardGuard
import com.clipsync.app.clipboard.ClipboardWriteResult
import com.clipsync.app.clipboard.ImageHelper
import com.clipsync.app.clipboard.ScreenshotObserver
import com.clipsync.app.clipboard.ShizukuClipboardBridge
import com.clipsync.app.data.HistoryStore
import com.clipsync.app.data.LogKind
import com.clipsync.app.data.PcEndpoint
import com.clipsync.app.data.PendingQueueStore
import com.clipsync.app.data.PinnedStore
import com.clipsync.app.data.PrefsStore
import com.clipsync.app.data.WifiWhitelistStore
import com.clipsync.app.network.ClipSyncApi
import com.clipsync.app.network.ClipSyncWebSocket
import com.clipsync.app.network.IdleReason
import com.clipsync.app.network.IncomingImageMeta
import com.clipsync.app.network.SendResult
import com.clipsync.app.network.WebSocketCallbacks
import org.json.JSONArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class SyncStatus {
    ACTIVE,
    SYNCING,
    SEARCHING,
    PAUSED,
    ERROR,
}

data class ServiceUiState(
    val running: Boolean = false,
    val status: SyncStatus = SyncStatus.PAUSED,
    val title: String = "ClipSync detenido",
    val detail: String = "Toca Iniciar para recibir lo que copies en tu PC.",
    val pcName: String? = null,
    val pcIp: String? = null,
    val pcPort: Int? = null,
    val idleReason: IdleReason = IdleReason.NONE,
)

class ClipSyncService : Service(), WebSocketCallbacks {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var wsClient: ClipSyncWebSocket
    private lateinit var screenshotObserver: ScreenshotObserver
    private var flashJob: Job? = null
    private var lastConnectedEndpoint: PcEndpoint? = null
    private var lastToastErrorAt: Long = 0L
    private var wasConnected: Boolean = false
    private var screenReceiverRegistered: Boolean = false

    private val screenUnlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                wsClient.nudgeOnScreenUnlock()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        HistoryStore.init(applicationContext)
        PendingQueueStore.init(applicationContext)
        PinnedStore.init(applicationContext)
        WifiWhitelistStore.init(applicationContext)
        createNotificationChannel()
        wsClient = ClipSyncWebSocket(applicationContext, serviceScope, this)
        screenshotObserver = ScreenshotObserver(
            context = applicationContext,
            scope = serviceScope,
            onScreenshotCaptured = { uri -> handleAutoScreenshot(uri) },
        )
        ShizukuClipboardBridge.init(applicationContext)
        registerScreenUnlockReceiver()
        syncScreenshotObserverState()
        syncShizukuWatcherState()
    }

    private fun registerScreenUnlockReceiver() {
        if (screenReceiverRegistered) return
        try {
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenUnlockReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenUnlockReceiver, filter)
            }
            screenReceiverRegistered = true
        } catch (_: Exception) {
            screenReceiverRegistered = false
        }
    }

    private fun unregisterScreenUnlockReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenUnlockReceiver)
        } catch (_: Exception) {
        }
        screenReceiverRegistered = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSyncAndSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONNECT -> {
                wasConnected = false
                ShizukuClipboardBridge.setPcConnected(false)
                HistoryStore.addEvent(applicationContext, "Buscando PC para reconectar...")
                startForegroundCompat(buildNotification(SyncStatus.SEARCHING, "Reconectando...", "Buscando tu PC en el Wi-Fi..."))
                updateState(
                    running = true,
                    status = SyncStatus.SEARCHING,
                    title = "Buscando PC...",
                    detail = "Escaneando la red local Wi-Fi...",
                )
                wsClient.start(forceDiscovery = true, allowDifferentPc = true, bypassWhitelist = true)
                return START_STICKY
            }
            ACTION_SEARCH_CURRENT_WIFI -> {
                wasConnected = false
                ShizukuClipboardBridge.setPcConnected(false)
                HistoryStore.addEvent(applicationContext, "Buscando PC manualmente en el Wi-Fi actual...")
                startForegroundCompat(buildNotification(SyncStatus.SEARCHING, "Buscando en este Wi-Fi...", "Escaneando la red local actual..."))
                updateState(
                    running = true,
                    status = SyncStatus.SEARCHING,
                    title = "Buscando en este Wi-Fi...",
                    detail = "Escaneando la red local actual...",
                    idleReason = IdleReason.NONE,
                )
                wsClient.start(forceDiscovery = true, allowDifferentPc = true, bypassWhitelist = true)
                return START_STICKY
            }
            ACTION_REFRESH_WIFI_POLICY -> {
                wsClient.reevaluateWifiPolicy()
                return START_STICKY
            }
            ACTION_FLASH_SENT -> {
                val msg = intent.getStringExtra(EXTRA_MESSAGE) ?: "Texto enviado a tu PC"
                flashSyncing(msg)
                return START_STICKY
            }
            ACTION_SYNC_PINS -> {
                wsClient.sendJson(PinnedStore.toWireJsonString(applicationContext))
                return START_STICKY
            }
            ACTION_REFRESH_SCREENSHOT_WATCHER -> {
                syncScreenshotObserverState()
                return START_STICKY
            }
            ACTION_REFRESH_SHIZUKU_WATCHER -> {
                syncShizukuWatcherState()
                return START_STICKY
            }
            else -> {
                syncScreenshotObserverState()
                syncShizukuWatcherState()
                val initial = buildNotification(SyncStatus.SEARCHING, "Iniciando ClipSync", "Conectando con tu PC...")
                startForegroundCompat(initial)
                updateState(
                    running = true,
                    status = SyncStatus.SEARCHING,
                    title = "Conectando...",
                    detail = "Buscando tu PC en la red local...",
                )
                wsClient.start(forceDiscovery = false)
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        unregisterScreenUnlockReceiver()
        ShizukuClipboardBridge.setPcConnected(false)
        ShizukuClipboardBridge.stopListening(applicationContext)
        screenshotObserver.stop()
        wsClient.stop()
        serviceScope.cancel()
        HistoryStore.addEvent(applicationContext, "Servicio detenido por el usuario.")
        HistoryStore.onServiceStopped(applicationContext)
        _uiState.value = ServiceUiState(
            running = false,
            status = SyncStatus.PAUSED,
            title = "ClipSync pausado",
            detail = "Servicio detenido.",
            pcName = lastConnectedEndpoint?.hostname,
            pcIp = lastConnectedEndpoint?.ip,
            pcPort = lastConnectedEndpoint?.port,
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopSyncAndSelf() {
        ShizukuClipboardBridge.setPcConnected(false)
        ShizukuClipboardBridge.stopListening(applicationContext)
        screenshotObserver.stop()
        wsClient.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun syncShizukuWatcherState() {
        val enabled = PrefsStore(applicationContext).shizukuEnabled
        if (enabled) {
            ShizukuClipboardBridge.startListening(
                context = applicationContext,
                scope = serviceScope,
                onBackgroundTextCopied = { text -> handleShizukuBackgroundText(text) },
            )
        } else {
            ShizukuClipboardBridge.stopListening(applicationContext)
        }
    }

    private fun handleShizukuBackgroundText(text: String) {
        if (!PrefsStore(applicationContext).shizukuEnabled) return
        if (!wasConnected) return
        val bytes = ClipboardGuard.utf8ByteLength(text)
        if (bytes == 0 || bytes > ClipboardGuard.MAX_CLIPBOARD_BYTES) return
        if (ClipboardGuard.shouldIgnore(text)) return
        ClipboardGuard.record(text)

        serviceScope.launch(Dispatchers.IO) {
            val result = ClipSyncApi(applicationContext).sendPlainText(text)
            mainHandler.post {
                when (result) {
                    is SendResult.Success -> {
                        HistoryStore.addText(applicationContext, LogKind.SENT, text, result.pcName)
                        flashSyncing("Enviado automáticamente a ${result.pcName} (${result.byteCount} bytes)")
                    }
                    is SendResult.Error -> {
                        // Silent on transient errors so normal phone copying is never interrupted
                    }
                }
            }
        }
    }

    private fun syncScreenshotObserverState() {
        val enabled = PrefsStore(applicationContext).autoSendScreenshots
        if (enabled && ScreenshotObserver.hasPermission(applicationContext)) {
            screenshotObserver.start()
        } else {
            screenshotObserver.stop()
        }
    }

    private fun handleAutoScreenshot(uri: android.net.Uri) {
        if (!PrefsStore(applicationContext).autoSendScreenshots) return
        if (!wasConnected) return

        serviceScope.launch(Dispatchers.IO) {
            val loaded = ImageHelper.readImageFromUri(applicationContext, uri) ?: return@launch
            if (ClipboardGuard.shouldIgnoreBytes(loaded.bytes)) return@launch
            ClipboardGuard.recordBytes(loaded.bytes)

            val result = ClipSyncApi(applicationContext).sendImageBytes(loaded.bytes, loaded.mimeType)
            mainHandler.post {
                when (result) {
                    is SendResult.Success -> {
                        val (imgId, savedFile) = ImageHelper.saveBytesToInternalFile(
                            applicationContext,
                            loaded.bytes,
                            loaded.ext,
                        )
                        HistoryStore.addImage(
                            context = applicationContext,
                            kind = LogKind.SENT,
                            imageId = imgId,
                            imagePath = savedFile.absolutePath,
                            byteLen = loaded.bytes.size,
                            width = loaded.width,
                            height = loaded.height,
                            mimeType = loaded.mimeType,
                            peerName = result.pcName,
                            sourceTag = "Captura",
                        )
                        val kb = loaded.bytes.size / 1024
                        flashSyncing("Captura enviada a ${result.pcName} (${loaded.width}×${loaded.height} · $kb KB)")
                        showToast("Captura enviada a ${result.pcName}")
                    }
                    is SendResult.Error -> {
                        HistoryStore.addEvent(applicationContext, "Captura no enviada: ${result.userMessage}", isError = true)
                    }
                }
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onSearching(message: String) {
        mainHandler.post {
            updateState(
                running = true,
                status = SyncStatus.SEARCHING,
                title = "Buscando PC...",
                detail = message,
            )
        }
    }

    override fun onConnected(endpoint: PcEndpoint) {
        val isNewConnection = !wasConnected || lastConnectedEndpoint?.ip != endpoint.ip
        wasConnected = true
        lastConnectedEndpoint = endpoint
        ShizukuClipboardBridge.setPcConnected(true)
        if (isNewConnection) {
            HistoryStore.addEvent(applicationContext, "Conectado a ${endpoint.hostname} (${endpoint.ip})")
            if (PinnedStore.hasAnyRecords(applicationContext)) {
                wsClient.sendJson(PinnedStore.toWireJsonString(applicationContext))
            }
            syncShizukuWatcherState()
            maybeAutoFlushQueue()
        }
        mainHandler.post {
            updateState(
                running = true,
                status = SyncStatus.ACTIVE,
                title = "Conectado a ${endpoint.hostname}",
                detail = "Activo y listo (${endpoint.ip}:${endpoint.port})",
                endpoint = endpoint,
            )
        }
    }

    private fun maybeAutoFlushQueue() {
        val prefs = PrefsStore(applicationContext)
        if (!prefs.queueAutoSend) return
        if (PendingQueueStore.items.value.isEmpty()) return

        serviceScope.launch(Dispatchers.IO) {
            val summary = PendingQueueStore.flushAll(applicationContext)
            if (summary.sentCount > 0) {
                val label = if (summary.sentCount == 1) "1 texto enviado" else "${summary.sentCount} textos enviados"
                HistoryStore.addEvent(applicationContext, "Cola enviada automáticamente ($label).")
                mainHandler.post {
                    showToast("Cola enviada automáticamente ($label)")
                }
            }
        }
    }

    override fun onClipboardReceived(text: String) {
        mainHandler.post {
            when (val result = ClipboardGuard.writePlainTextSafely(this, text, checkAntiLoop = true)) {
                is ClipboardWriteResult.Success -> {
                    val pcName = lastConnectedEndpoint?.hostname ?: "PC Windows"
                    HistoryStore.addText(applicationContext, LogKind.RECEIVED, text, pcName)
                    flashSyncing("Texto recibido desde $pcName (${result.byteCount} bytes)")
                }
                is ClipboardWriteResult.IgnoredDuplicate -> {
                    // Anti-loop protected: ignore silently
                }
                is ClipboardWriteResult.TooLarge -> {
                    val kb = result.byteCount / 1024
                    val warning = "Texto de $kb KB omitido: supera el límite de 400 KB de Android."
                    HistoryStore.addEvent(applicationContext, warning, isError = true)
                    showToast(warning)
                    updateState(
                        running = true,
                        status = SyncStatus.ERROR,
                        title = "Texto demasiado grande",
                        detail = warning,
                        endpoint = lastConnectedEndpoint,
                    )
                    restoreActiveLater(3500L)
                }
                is ClipboardWriteResult.Error -> {
                    HistoryStore.addEvent(applicationContext, result.message, isError = true)
                    showToast(result.message)
                    updateState(
                        running = true,
                        status = SyncStatus.ERROR,
                        title = "Error de portapapeles",
                        detail = result.message,
                        endpoint = lastConnectedEndpoint,
                    )
                    restoreActiveLater(3500L)
                }
            }
        }
    }

    override fun onClipboardMultipartReceived(parts: List<String>) {
        if (parts.isEmpty()) return
        if (parts.size == 1) {
            onClipboardReceived(parts[0])
            return
        }
        mainHandler.post {
            val firstPart = parts[0]
            when (val result = ClipboardGuard.writePlainTextSafely(this, firstPart, checkAntiLoop = true)) {
                is ClipboardWriteResult.Success -> {
                    val pcName = lastConnectedEndpoint?.hostname ?: "PC Windows"
                    HistoryStore.addMultipartReceived(applicationContext, parts, pcName)
                    val totalKb = parts.sumOf { ClipboardGuard.utf8ByteLength(it) } / 1024
                    flashSyncing("Texto dividido en ${parts.size} partes ($totalKb KB) · Parte 1 copiada")
                    showToast("Texto dividido en ${parts.size} partes (Parte 1 copiada)")
                }
                is ClipboardWriteResult.IgnoredDuplicate -> {
                    // Anti-loop protected: ignore silently
                }
                is ClipboardWriteResult.TooLarge -> {
                    val kb = result.byteCount / 1024
                    val warning = "Parte 1 de $kb KB omitida: supera el límite seguro de Android."
                    HistoryStore.addEvent(applicationContext, warning, isError = true)
                    showToast(warning)
                    updateState(
                        running = true,
                        status = SyncStatus.ERROR,
                        title = "Texto demasiado grande",
                        detail = warning,
                        endpoint = lastConnectedEndpoint,
                    )
                    restoreActiveLater(3500L)
                }
                is ClipboardWriteResult.Error -> {
                    HistoryStore.addEvent(applicationContext, result.message, isError = true)
                    showToast(result.message)
                    updateState(
                        running = true,
                        status = SyncStatus.ERROR,
                        title = "Error de portapapeles",
                        detail = result.message,
                        endpoint = lastConnectedEndpoint,
                    )
                    restoreActiveLater(3500L)
                }
            }
        }
    }

    override fun onImageAvailable(meta: IncomingImageMeta) {
        if (meta.hash.isNotBlank() && ClipboardGuard.shouldIgnoreHash(meta.hash)) {
            return
        }
        val endpoint = lastConnectedEndpoint ?: PrefsStore(applicationContext).getSavedEndpoint() ?: return
        serviceScope.launch(Dispatchers.IO) {
            val bytes = ClipSyncApi(applicationContext).downloadImage(endpoint, meta.id)
            if (bytes == null || bytes.isEmpty()) {
                mainHandler.post {
                    HistoryStore.addEvent(applicationContext, "No se pudo descargar la imagen desde ${endpoint.hostname}.", isError = true)
                }
                return@launch
            }
            if (ClipboardGuard.shouldIgnoreBytes(bytes)) return@launch

            val ext = meta.ext.ifBlank { ImageHelper.extForMime(meta.mimeType) }
            val mime = meta.mimeType.ifBlank { ImageHelper.mimeForExt(ext) }
            val (imgId, savedFile) = ImageHelper.saveBytesToInternalFile(
                applicationContext,
                bytes,
                ext,
                imageId = meta.id,
            )
            val dims = if (meta.width > 0 && meta.height > 0) {
                meta.width to meta.height
            } else {
                ImageHelper.readDimensions(bytes)
            }
            val autoSaveGallery = PrefsStore(applicationContext).autoSaveImagesToGallery
            val savedToGallery = if (autoSaveGallery) {
                ImageHelper.saveToGallery(applicationContext, savedFile, mime)
            } else {
                false
            }

            mainHandler.post {
                val writeResult = ClipboardGuard.writeImageUriSafely(
                    context = this@ClipSyncService,
                    file = savedFile,
                    mimeType = mime,
                    imageBytesForGuard = bytes,
                    checkAntiLoop = false,
                )
                val pcName = lastConnectedEndpoint?.hostname ?: endpoint.hostname
                HistoryStore.addImage(
                    context = applicationContext,
                    kind = LogKind.RECEIVED,
                    imageId = imgId,
                    imagePath = savedFile.absolutePath,
                    byteLen = bytes.size,
                    width = dims.first,
                    height = dims.second,
                    mimeType = mime,
                    peerName = pcName,
                )
                val kb = bytes.size / 1024
                val extra = if (savedToGallery) " · Guardada en Galería" else ""
                if (writeResult is ClipboardWriteResult.Success) {
                    flashSyncing("Imagen desde $pcName (${dims.first}×${dims.second} · $kb KB)$extra")
                    showToast("Imagen lista para pegar$extra")
                } else {
                    flashSyncing("Imagen recibida desde $pcName ($kb KB)$extra")
                }
            }
        }
    }

    override fun onPinsSyncReceived(items: JSONArray) {
        val (_, remoteNeedsUpdate) = PinnedStore.mergeRemoteJsonArray(applicationContext, items)
        if (remoteNeedsUpdate) {
            wsClient.sendJson(PinnedStore.toWireJsonString(applicationContext))
        }
    }

    override fun onIdleWaiting(reason: IdleReason, message: String) {
        wasConnected = false
        ShizukuClipboardBridge.setPcConnected(false)
        mainHandler.post {
            val (status, title) = when (reason) {
                IdleReason.NO_WIFI -> SyncStatus.PAUSED to "En espera · Sin Wi-Fi"
                IdleReason.FOREIGN_WIFI -> SyncStatus.PAUSED to "En espera · Wi-Fi externo"
                IdleReason.WAITING_FOR_PC -> SyncStatus.SEARCHING to "En espera de tu PC"
                IdleReason.NONE -> SyncStatus.SEARCHING to "Buscando PC..."
            }
            updateState(
                running = true,
                status = status,
                title = title,
                detail = message,
                idleReason = reason,
            )
        }
    }

    override fun onDisconnected(reason: String, isError: Boolean) {
        val shouldLog = wasConnected || isError
        wasConnected = false
        ShizukuClipboardBridge.setPcConnected(false)
        if (shouldLog) {
            HistoryStore.addEvent(applicationContext, reason, isError = isError)
        }
        mainHandler.post {
            val status = if (isError) SyncStatus.ERROR else SyncStatus.SEARCHING
            val title = if (isError) "Sin conexión con la PC" else "Reconectando..."
            updateState(
                running = true,
                status = status,
                title = title,
                detail = reason,
            )
            if (isError) {
                showThrottledErrorToast(reason)
            }
        }
    }

    override fun onPinRejected() {
        wasConnected = false
        ShizukuClipboardBridge.setPcConnected(false)
        mainHandler.post {
            val msg = "PIN incorrecto. Actualiza el PIN en la pantalla principal de ClipSync."
            HistoryStore.addEvent(applicationContext, msg, isError = true)
            showToast(msg)
            updateState(
                running = true,
                status = SyncStatus.ERROR,
                title = "PIN incorrecto",
                detail = msg,
            )
        }
    }

    private fun flashSyncing(message: String) {
        updateState(
            running = true,
            status = SyncStatus.SYNCING,
            title = "Sincronizando...",
            detail = message,
            endpoint = lastConnectedEndpoint,
        )
        restoreActiveLater(1200L)
    }

    private fun restoreActiveLater(delayMs: Long) {
        flashJob?.cancel()
        flashJob = serviceScope.launch {
            delay(delayMs)
            val ep = lastConnectedEndpoint
            if (ep != null && _uiState.value.running) {
                updateState(
                    running = true,
                    status = SyncStatus.ACTIVE,
                    title = "Conectado a ${ep.hostname}",
                    detail = "Activo y listo (${ep.ip}:${ep.port})",
                    endpoint = ep,
                )
            }
        }
    }

    private fun updateState(
        running: Boolean,
        status: SyncStatus,
        title: String,
        detail: String,
        endpoint: PcEndpoint? = lastConnectedEndpoint,
        idleReason: IdleReason = IdleReason.NONE,
    ) {
        _uiState.value = ServiceUiState(
            running = running,
            status = status,
            title = title,
            detail = detail,
            pcName = endpoint?.hostname,
            pcIp = endpoint?.ip,
            pcPort = endpoint?.port,
            idleReason = idleReason,
        )
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(status, title, detail))
    }

    private fun buildNotification(status: SyncStatus, title: String, detail: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val sendToPcIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, SendClipboardActivity::class.java).apply {
                action = SendClipboardActivity.ACTION_SEND_CURRENT_CLIPBOARD
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val reconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClipSyncService::class.java).apply { action = ACTION_RECONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ClipSyncService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val smallIcon = when (status) {
            SyncStatus.ACTIVE -> R.drawable.ic_status_active
            SyncStatus.SYNCING -> R.drawable.ic_status_syncing
            SyncStatus.SEARCHING -> R.drawable.ic_status_searching
            SyncStatus.PAUSED -> R.drawable.ic_status_paused
            SyncStatus.ERROR -> R.drawable.ic_status_error
        }

        val largeIconRes = when (status) {
            SyncStatus.ACTIVE -> R.drawable.notif_large_active
            SyncStatus.SYNCING -> R.drawable.notif_large_syncing
            SyncStatus.SEARCHING -> R.drawable.notif_large_searching
            SyncStatus.PAUSED -> R.drawable.notif_large_paused
            SyncStatus.ERROR -> R.drawable.notif_large_error
        }

        val accentColor = when (status) {
            SyncStatus.ACTIVE -> Color.parseColor("#6BAE92")
            SyncStatus.SYNCING -> Color.parseColor("#73A7D8")
            SyncStatus.SEARCHING -> Color.parseColor("#DFA46A")
            SyncStatus.PAUSED -> Color.parseColor("#939DAE")
            SyncStatus.ERROR -> Color.parseColor("#DA7F85")
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIcon)
            .setLargeIcon(BitmapFactory.decodeResource(resources, largeIconRes))
            .setColor(accentColor)
            .setColorized(false)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, "A PC", sendToPcIntent)
            .addAction(0, "Reconectar", reconnectIntent)
            .addAction(0, "Detener", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun showToast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private fun showThrottledErrorToast(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastToastErrorAt > 15_000L) {
            lastToastErrorAt = now
            showToast(message)
        }
    }

    companion object {
        private const val CHANNEL_ID = "clipsync_status_channel"
        private const val NOTIFICATION_ID = 4545
        const val ACTION_START = "com.clipsync.app.action.START"
        const val ACTION_RECONNECT = "com.clipsync.app.action.RECONNECT"
        const val ACTION_STOP = "com.clipsync.app.action.STOP"
        const val ACTION_FLASH_SENT = "com.clipsync.app.action.FLASH_SENT"
        const val ACTION_SYNC_PINS = "com.clipsync.app.action.SYNC_PINS"
        const val ACTION_REFRESH_SCREENSHOT_WATCHER = "com.clipsync.app.action.REFRESH_SCREENSHOT_WATCHER"
        const val ACTION_REFRESH_SHIZUKU_WATCHER = "com.clipsync.app.action.REFRESH_SHIZUKU_WATCHER"
        const val ACTION_SEARCH_CURRENT_WIFI = "com.clipsync.app.action.SEARCH_CURRENT_WIFI"
        const val ACTION_REFRESH_WIFI_POLICY = "com.clipsync.app.action.REFRESH_WIFI_POLICY"
        const val EXTRA_MESSAGE = "extra_message"

        private val _uiState = MutableStateFlow(ServiceUiState())
        val uiState: StateFlow<ServiceUiState> = _uiState.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, ClipSyncService::class.java).apply { action = ACTION_START }
            ContextCompat.startForegroundService(context, intent)
        }

        fun reconnect(context: Context) {
            val intent = Intent(context, ClipSyncService::class.java).apply { action = ACTION_RECONNECT }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, ClipSyncService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun notifyTextSentIfRunning(context: Context, message: String) {
            if (_uiState.value.running) {
                val intent = Intent(context, ClipSyncService::class.java).apply {
                    action = ACTION_FLASH_SENT
                    putExtra(EXTRA_MESSAGE, message)
                }
                context.startService(intent)
            }
        }

        fun syncPinsIfRunning(context: Context) {
            if (_uiState.value.running) {
                val intent = Intent(context, ClipSyncService::class.java).apply {
                    action = ACTION_SYNC_PINS
                }
                context.startService(intent)
            }
        }

        fun refreshScreenshotWatcherIfRunning(context: Context) {
            if (_uiState.value.running) {
                val intent = Intent(context, ClipSyncService::class.java).apply {
                    action = ACTION_REFRESH_SCREENSHOT_WATCHER
                }
                context.startService(intent)
            }
        }

        fun refreshShizukuWatcherIfRunning(context: Context) {
            if (_uiState.value.running) {
                val intent = Intent(context, ClipSyncService::class.java).apply {
                    action = ACTION_REFRESH_SHIZUKU_WATCHER
                }
                context.startService(intent)
            }
        }

        fun searchCurrentWifi(context: Context) {
            val intent = Intent(context, ClipSyncService::class.java).apply {
                action = ACTION_SEARCH_CURRENT_WIFI
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun refreshWifiPolicyIfRunning(context: Context) {
            if (_uiState.value.running) {
                val intent = Intent(context, ClipSyncService::class.java).apply {
                    action = ACTION_REFRESH_WIFI_POLICY
                }
                context.startService(intent)
            }
        }
    }
}
