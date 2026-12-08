package com.clipsync.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.clipsync.app.clipboard.ClipboardGuard
import com.clipsync.app.clipboard.ClipboardWriteResult
import com.clipsync.app.clipboard.ImageHelper
import com.clipsync.app.clipboard.ScreenshotObserver
import com.clipsync.app.clipboard.ShizukuClipboardBridge
import com.clipsync.app.clipboard.ShizukuStatus
import com.clipsync.app.data.HistoryEntry
import com.clipsync.app.data.HistoryStore
import com.clipsync.app.data.LogKind
import com.clipsync.app.data.PendingQueueStore
import com.clipsync.app.data.PinnedItem
import com.clipsync.app.data.PinnedStore
import com.clipsync.app.data.PrefsStore
import com.clipsync.app.data.QueuedItem
import com.clipsync.app.data.RetentionPolicy
import com.clipsync.app.data.WifiWhitelistStore
import com.clipsync.app.network.IdleReason
import com.clipsync.app.network.SendResult
import com.clipsync.app.service.ClipSyncService
import com.clipsync.app.service.SyncStatus
import com.clipsync.app.update.AppUpdater
import com.clipsync.app.update.UpdateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val BgDark = Color(0xFF0B1120)
private val CardDark = Color(0xFF151F32)
private val CardBorder = Color(0xFF263248)
private val AccentCyan = Color(0xFF38BDF8)
private val AccentGreen = Color(0xFF22C55E)
private val AccentAmber = Color(0xFFF59E0B)

private val ClipSyncDarkColors = darkColorScheme(
    primary = AccentCyan,
    secondary = AccentGreen,
    background = BgDark,
    surface = CardDark,
    onBackground = Color(0xFFF8FAFC),
    onSurface = Color(0xFFE2E8F0),
)

private const val PREVIEW_LIMIT = 110
private const val EXPANDED_LIMIT = 4000

private enum class HomeTab {
    LOG,
    PINS,
    QUEUE,
}

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(
                    this,
                    "Activa las notificaciones para ver el estado y el botón 'A PC' en la barra superior.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HistoryStore.init(applicationContext)
        PendingQueueStore.init(applicationContext)
        PinnedStore.init(applicationContext)
        WifiWhitelistStore.init(applicationContext)
        ShizukuClipboardBridge.init(applicationContext)
        requestNotificationPermissionIfNeeded()

        setContent {
            MaterialTheme(colorScheme = ClipSyncDarkColors) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = BgDark,
                ) {
                    ClipSyncMainScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuClipboardBridge.refreshStatus(applicationContext)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}

private fun formatBytes(byteLen: Int): String = when {
    byteLen >= 1024 * 1024 -> String.format("%.1f MB", byteLen / (1024f * 1024f))
    byteLen >= 1024 -> String.format("%.1f KB", byteLen / 1024f)
    else -> "$byteLen B"
}

@Composable
private fun ClipSyncMainScreen() {
    val context = LocalContext.current
    val prefs = remember { PrefsStore(context) }
    val uiScope = rememberCoroutineScope()
    val state by ClipSyncService.uiState.collectAsState()
    val historyEntries by HistoryStore.entries.collectAsState()
    val retention by HistoryStore.retention.collectAsState()
    val queuedItems by PendingQueueStore.items.collectAsState()
    val isQueueSending by PendingQueueStore.isSending.collectAsState()
    val pinnedItems by PinnedStore.items.collectAsState()
    val pinnedIds by PinnedStore.activeIds.collectAsState()
    val whitelistedWifis by WifiWhitelistStore.items.collectAsState()
    val shizukuStatus by ShizukuClipboardBridge.status.collectAsState()

    var manualIp by remember { mutableStateOf(prefs.lastPcIp.orEmpty()) }
    var pinInput by remember { mutableStateOf(prefs.optionalPin) }
    var wifiLabelInput by remember { mutableStateOf("Mi Casa") }
    var shizukuEnabled by remember { mutableStateOf(prefs.shizukuEnabled) }
    var queueAutoSend by remember { mutableStateOf(prefs.queueAutoSend) }
    var autoSaveGallery by remember { mutableStateOf(prefs.autoSaveImagesToGallery) }
    var autoSendScreenshots by remember { mutableStateOf(prefs.autoSendScreenshots) }
    var showSettings by remember { mutableStateOf(false) }
    val currentVersion = remember { AppUpdater.currentVersionName(context) }
    var availableUpdate by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateBannerDismissed by remember { mutableStateOf(false) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var downloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf(0f) }
    var updateStatusText by remember { mutableStateOf("Comprueba nuevas versiones desde GitHub Releases.") }
    var downloadedApk by remember { mutableStateOf<java.io.File?>(null) }

    fun triggerCheckUpdates(manual: Boolean) {
        if (checkingUpdate || downloadingUpdate) return
        checkingUpdate = true
        if (manual) {
            updateStatusText = "Consultando GitHub Releases..."
        }
        uiScope.launch {
            try {
                val info = AppUpdater.checkForUpdate(context)
                prefs.lastUpdateCheckMs = System.currentTimeMillis()
                if (info != null) {
                    availableUpdate = info
                    updateBannerDismissed = false
                    updateStatusText = "Disponible ${info.tag}. Pulsa Actualizar en el aviso superior."
                } else if (manual) {
                    updateStatusText = "Ya tienes la última versión instalada (v$currentVersion)."
                }
            } catch (e: Exception) {
                if (manual) {
                    updateStatusText = e.message ?: "No se pudo consultar GitHub Releases."
                }
            } finally {
                checkingUpdate = false
            }
        }
    }

    fun triggerInstallUpdate(info: UpdateInfo) {
        if (downloadingUpdate) return
        val existing = downloadedApk
        if (existing != null && existing.exists()) {
            if (!AppUpdater.canRequestPackageInstalls(context)) {
                Toast.makeText(
                    context,
                    "Activa 'Permitir desde esta fuente' y vuelve a pulsar Actualizar.",
                    Toast.LENGTH_LONG,
                ).show()
                AppUpdater.openInstallPermissionSettings(context)
                return
            }
            AppUpdater.launchApkInstaller(context, existing)
            return
        }
        downloadingUpdate = true
        downloadProgress = 0f
        updateStatusText = "Descargando ${info.tag}..."
        uiScope.launch {
            try {
                var lastPct = -1
                val file = AppUpdater.downloadAndVerifyApk(context, info) { downloaded, total ->
                    if (total > 0L) {
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            downloadProgress = pct / 100f
                            updateStatusText = "Descargando ${info.tag}... $pct%"
                        }
                    }
                }
                downloadedApk = file
                downloadProgress = 1f
                updateStatusText = "Verificado (SHA-256 ✓). Listo para instalar."
                if (!AppUpdater.canRequestPackageInstalls(context)) {
                    Toast.makeText(
                        context,
                        "Activa 'Permitir desde esta fuente' y vuelve a pulsar Actualizar.",
                        Toast.LENGTH_LONG,
                    ).show()
                    AppUpdater.openInstallPermissionSettings(context)
                } else {
                    AppUpdater.launchApkInstaller(context, file)
                }
            } catch (e: Exception) {
                updateStatusText = e.message ?: "Error al descargar la actualización."
                Toast.makeText(context, updateStatusText, Toast.LENGTH_LONG).show()
            } finally {
                downloadingUpdate = false
            }
        }
    }

    val screenshotPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            autoSendScreenshots = true
            prefs.autoSendScreenshots = true
            ClipSyncService.refreshScreenshotWatcherIfRunning(context)
            Toast.makeText(
                context,
                "Envío automático de capturas activado.",
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            autoSendScreenshots = false
            prefs.autoSendScreenshots = false
            ClipSyncService.refreshScreenshotWatcherIfRunning(context)
            Toast.makeText(
                context,
                "Permite el acceso a fotos/imágenes (Permitir todo) para detectar nuevas capturas.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
    var showRetentionMenu by remember { mutableStateOf(false) }
    var activeTab by remember { mutableStateOf(HomeTab.LOG) }
    var expandedIds by remember { mutableStateOf(setOf<String>()) }
    var expandedQueueIds by remember { mutableStateOf(setOf<String>()) }
    var expandedPinIds by remember { mutableStateOf(setOf<String>()) }

    fun handleTogglePin(text: String) {
        val nowPinned = PinnedStore.toggle(context, text)
        ClipSyncService.syncPinsIfRunning(context)
        val msg = if (nowPinned) "Mensaje fijado." else "Quitado de fijados."
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(Unit) {
        HistoryStore.pruneExpired(context)
        val elapsed = System.currentTimeMillis() - prefs.lastUpdateCheckMs
        if (elapsed >= AppUpdater.CHECK_INTERVAL_MS) {
            triggerCheckUpdates(manual = false)
        }
    }

    val statusColor = when (state.status) {
        SyncStatus.ACTIVE -> Color(0xFF86C8AB)
        SyncStatus.SYNCING -> Color(0xFF8BBBE6)
        SyncStatus.SEARCHING -> Color(0xFFEAB985)
        SyncStatus.PAUSED -> Color(0xFFA8B2C2)
        SyncStatus.ERROR -> Color(0xFFE89A9F)
    }

    val statusLogoRes = when (state.status) {
        SyncStatus.ACTIVE -> R.drawable.notif_large_active
        SyncStatus.SYNCING -> R.drawable.notif_large_syncing
        SyncStatus.SEARCHING -> R.drawable.notif_large_searching
        SyncStatus.PAUSED -> R.drawable.notif_large_paused
        SyncStatus.ERROR -> R.drawable.notif_large_error
    }

    val statusShort = when (state.status) {
        SyncStatus.ACTIVE -> "Activo"
        SyncStatus.SYNCING -> "Sincronizando"
        SyncStatus.SEARCHING -> "Buscando"
        SyncStatus.PAUSED -> "Pausado"
        SyncStatus.ERROR -> "Error"
    }

    BackHandler(enabled = showSettings) {
        showSettings = false
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 18.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!showSettings) {
        // Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Image(
                        painter = painterResource(id = statusLogoRes),
                        contentDescription = "ClipSync ($statusShort)",
                        modifier = Modifier.size(38.dp),
                    )
                    Column {
                        Text(
                            text = "ClipSync",
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC),
                        )
                        Text(
                            text = "Portapapeles local en Wi-Fi",
                            fontSize = 12.sp,
                            color = Color(0xFF64748B),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        color = CardDark,
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, CardBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(statusColor),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = statusShort,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = statusColor,
                            )
                        }
                    }

                    Surface(
                        color = CardDark,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, CardBorder),
                        modifier = Modifier.clickable { showSettings = true },
                    ) {
                        Text(
                            text = "Ajustes",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFFE2E8F0),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        // Live connection status & primary actions card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                border = BorderStroke(1.dp, CardBorder),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = state.title,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFF8FAFC),
                        )
                        Text(
                            text = state.detail,
                            fontSize = 12.sp,
                            color = Color(0xFF94A3B8),
                        )
                        val ipSummary = state.pcIp ?: prefs.lastPcIp
                        if (!ipSummary.isNullOrBlank()) {
                            Text(
                                text = "PC: ${state.pcName ?: prefs.lastPcName} · $ipSummary:${state.pcPort ?: prefs.lastPcPort}",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF64748B),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                if (state.running) {
                                    ClipSyncService.stop(context)
                                } else {
                                    ClipSyncService.start(context)
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (state.running) Color(0xFF334155) else Color(0xFF16A34A),
                                contentColor = Color.White,
                            ),
                        ) {
                            Text(
                                text = if (state.running) "Detener" else "Iniciar",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        Button(
                            onClick = {
                                val sendIntent = Intent(context, SendClipboardActivity::class.java).apply {
                                    action = SendClipboardActivity.ACTION_SEND_CURRENT_CLIPBOARD
                                    putExtra(SendClipboardActivity.EXTRA_SOURCE, "App")
                                }
                                context.startActivity(sendIntent)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2563EB),
                                contentColor = Color.White,
                            ),
                        ) {
                            Text(
                                text = "Enviar a PC",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        OutlinedButton(
                            onClick = { ClipSyncService.reconnect(context) },
                            modifier = Modifier.height(42.dp),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, CardBorder),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                        ) {
                            Text("Buscar", fontSize = 13.sp, color = AccentCyan)
                        }
                    }

                    if (state.running && (state.idleReason == IdleReason.FOREIGN_WIFI || state.idleReason == IdleReason.WAITING_FOR_PC)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(
                                color = Color(0xFF1E3A5F),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable {
                                        ClipSyncService.searchCurrentWifi(context)
                                    },
                            ) {
                                Text(
                                    text = "Buscar en este Wi-Fi",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFE2E8F0),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }

                            if (state.idleReason == IdleReason.FOREIGN_WIFI) {
                                Surface(
                                    color = Color(0xFF143628),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.clickable {
                                        val added = WifiWhitelistStore.addCurrentWifi(context)
                                        if (added != null) {
                                            Toast.makeText(context, "Wi-Fi agregado: ${added.label}", Toast.LENGTH_SHORT).show()
                                            ClipSyncService.refreshWifiPolicyIfRunning(context)
                                        } else {
                                            Toast.makeText(context, "No se detectó red Wi-Fi activa.", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                ) {
                                    Text(
                                        text = "+ Agregar Wi-Fi",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF86EFAC),
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        } // end !showSettings (header + status card)

        // Dedicated Full-Screen Settings View
        if (showSettings) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        color = CardDark,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, CardBorder),
                        modifier = Modifier.clickable { showSettings = false },
                    ) {
                        Text(
                            text = "← Volver",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFE2E8F0),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                    Column {
                        Text(
                            text = "Ajustes",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC),
                        )
                        Text(
                            text = "Seguridad, Wi-Fi y sincronización",
                            fontSize = 12.sp,
                            color = Color(0xFF64748B),
                        )
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    border = BorderStroke(1.dp, CardBorder),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Conexión y seguridad",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFF8FAFC),
                        )
                        val fieldColors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentCyan,
                            unfocusedBorderColor = Color(0xFF334155),
                            focusedTextColor = Color(0xFFF8FAFC),
                            unfocusedTextColor = Color(0xFFE2E8F0),
                        )
                        OutlinedTextField(
                            value = manualIp,
                            onValueChange = { manualIp = it },
                            label = { Text("IP manual de respaldo") },
                            placeholder = { Text("Ej. 192.168.1.9") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { pinInput = it },
                            label = { Text("PIN de seguridad") },
                            placeholder = { Text("Copia el PIN de tu PC") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = if (pinInput.trim().isNotEmpty()) {
                                "Tráfico Wi-Fi cifrado (AES-256) · PIN protegido en Keystore"
                            } else {
                                "Aviso: sin PIN el tráfico viaja sin cifrar (úsalo solo en Wi-Fi de casa)"
                            },
                            fontSize = 11.sp,
                            color = if (pinInput.trim().isNotEmpty()) Color(0xFF34D399) else Color(0xFFFBBF24),
                            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                        )
                        Button(
                            onClick = {
                                prefs.lastPcIp = manualIp.trim()
                                prefs.optionalPin = pinInput.trim()
                                Toast.makeText(context, "Ajustes guardados.", Toast.LENGTH_SHORT).show()
                                if (state.running) {
                                    ClipSyncService.start(context)
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2563EB),
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Guardar ajustes")
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Envío automático de la cola",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFFE2E8F0),
                                )
                                Text(
                                    text = if (queueAutoSend) {
                                        "Automático: se envía sola al conectar la PC."
                                    } else {
                                        "Manual: tú decides cuándo pulsar 'Enviar ahora'."
                                    },
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = queueAutoSend,
                                onCheckedChange = { checked ->
                                    queueAutoSend = checked
                                    prefs.queueAutoSend = checked
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = AccentAmber,
                                ),
                            )
                        }

                        // GPS-free Wi-Fi Whitelist section inside Settings
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "Redes Wi-Fi permitidas (sin GPS)",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFFE2E8F0),
                            )
                            val currentWifi = remember(showSettings, whitelistedWifis, state.status) {
                                WifiWhitelistStore.detectCurrentWifi(context)
                            }
                            Text(
                                text = if (whitelistedWifis.isEmpty()) {
                                    "Sin restricciones (busca en cualquier Wi-Fi). Agrega tu Wi-Fi de casa para dormir en redes externas."
                                } else {
                                    "Solo busca tu PC en las redes de abajo; en cualquier otro Wi-Fi se duerme sin buscar."
                                },
                                fontSize = 11.sp,
                                color = Color(0xFF94A3B8),
                            )
                            Text(
                                text = if (currentWifi != null) {
                                    "Wi-Fi actual: ${currentWifi.summary}"
                                } else {
                                    "Sin Wi-Fi activo ahora mismo"
                                },
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (currentWifi != null) AccentCyan else Color(0xFF64748B),
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = wifiLabelInput,
                                    onValueChange = { wifiLabelInput = it },
                                    singleLine = true,
                                    label = { Text("Nombre (ej. Mi Casa)", fontSize = 11.sp) },
                                    modifier = Modifier.weight(1f),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = AccentCyan,
                                        unfocusedBorderColor = Color(0xFF334155),
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White,
                                    ),
                                )
                                Button(
                                    onClick = {
                                        val added = WifiWhitelistStore.addCurrentWifi(context, wifiLabelInput)
                                        if (added != null) {
                                            Toast.makeText(
                                                context,
                                                "Agregado a whitelist: ${added.label}",
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            ClipSyncService.refreshWifiPolicyIfRunning(context)
                                        } else {
                                            Toast.makeText(
                                                context,
                                                "Conéctate primero al Wi-Fi que quieres agregar.",
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                    },
                                    enabled = currentWifi != null,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF15803D)),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    Text("+ Agregar", fontSize = 12.sp)
                                }
                            }

                            if (whitelistedWifis.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    whitelistedWifis.forEach { wifi ->
                                        Surface(
                                            color = Color(0xFF0B1120),
                                            shape = RoundedCornerShape(8.dp),
                                            border = BorderStroke(1.dp, Color(0xFF1E293B)),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                            ) {
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = wifi.label,
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = Color(0xFFE2E8F0),
                                                    )
                                                    Text(
                                                        text = wifi.detail,
                                                        fontSize = 10.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = Color(0xFF64748B),
                                                    )
                                                }
                                                Surface(
                                                    color = Color(0xFF1E293B),
                                                    shape = RoundedCornerShape(6.dp),
                                                    modifier = Modifier.clickable {
                                                        WifiWhitelistStore.removeById(context, wifi.id)
                                                        ClipSyncService.refreshWifiPolicyIfRunning(context)
                                                    },
                                                ) {
                                                    Text(
                                                        text = "✕",
                                                        fontSize = 11.sp,
                                                        color = Color(0xFFFCA5A5),
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Enviar capturas automáticamente",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFFE2E8F0),
                                )
                                Text(
                                    text = if (autoSendScreenshots) {
                                        "Detecta nuevas capturas en Screenshots y las envía a tu PC al instante"
                                    } else {
                                        "Desactivado (envía imágenes con Compartir → ClipSync o botón A PC)"
                                    },
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = autoSendScreenshots,
                                onCheckedChange = { checked ->
                                    if (checked) {
                                        if (ScreenshotObserver.hasPermission(context)) {
                                            autoSendScreenshots = true
                                            prefs.autoSendScreenshots = true
                                            ClipSyncService.refreshScreenshotWatcherIfRunning(context)
                                        } else {
                                            screenshotPermissionLauncher.launch(
                                                ScreenshotObserver.requiredPermission(),
                                            )
                                        }
                                    } else {
                                        autoSendScreenshots = false
                                        prefs.autoSendScreenshots = false
                                        ClipSyncService.refreshScreenshotWatcherIfRunning(context)
                                    }
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = AccentCyan,
                                ),
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Guardar imágenes recibidas en Galería",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFFE2E8F0),
                                )
                                Text(
                                    text = if (autoSaveGallery) {
                                        "Además del portapapeles (Gboard), se guardan en Imágenes/ClipSync"
                                    } else {
                                        "Solo portapapeles e historial (puedes guardar cualquiera manualmente)"
                                    },
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8),
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = autoSaveGallery,
                                onCheckedChange = { checked ->
                                    autoSaveGallery = checked
                                    prefs.autoSaveImagesToGallery = checked
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = AccentGreen,
                                ),
                            )
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = "Modo segundo plano (Shizuku)",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = Color(0xFFE2E8F0),
                                        )
                                        val (pillBg, pillFg, pillText) = when (shizukuStatus) {
                                            ShizukuStatus.LISTENING, ShizukuStatus.READY ->
                                                Triple(
                                                    Color(0xFF143628),
                                                    AccentGreen,
                                                    "● ${ShizukuClipboardBridge.connectionModeLabel()}",
                                                )
                                            ShizukuStatus.NEEDS_PERMISSION ->
                                                Triple(Color(0xFF3B2F14), AccentAmber, "● Sin permiso")
                                            ShizukuStatus.ERROR ->
                                                Triple(Color(0xFF3F1D2B), Color(0xFFFCA5A5), "● Error")
                                            ShizukuStatus.STOPPED ->
                                                Triple(Color(0xFF1E293B), Color(0xFF94A3B8), "● Detenido")
                                            ShizukuStatus.NOT_INSTALLED ->
                                                Triple(Color(0xFF1E293B), Color(0xFF94A3B8), "● No instalado")
                                        }
                                        Surface(
                                            color = pillBg,
                                            shape = RoundedCornerShape(999.dp),
                                        ) {
                                            Text(
                                                text = pillText,
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = pillFg,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Text(
                                        text = ShizukuClipboardBridge.statusDescription(
                                            context,
                                            shizukuEnabled,
                                            shizukuStatus,
                                        ),
                                        fontSize = 11.sp,
                                        color = when {
                                            !shizukuEnabled -> Color(0xFF94A3B8)
                                            shizukuStatus == ShizukuStatus.LISTENING -> AccentGreen
                                            shizukuStatus == ShizukuStatus.NEEDS_PERMISSION -> AccentAmber
                                            shizukuStatus == ShizukuStatus.ERROR -> Color(0xFFFCA5A5)
                                            else -> Color(0xFF94A3B8)
                                        },
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = shizukuEnabled,
                                    onCheckedChange = { checked ->
                                        shizukuEnabled = checked
                                        prefs.shizukuEnabled = checked
                                        val liveStatus = ShizukuClipboardBridge.refreshStatus(context)
                                        if (checked && liveStatus == ShizukuStatus.NEEDS_PERMISSION) {
                                            ShizukuClipboardBridge.requestPermission()
                                        }
                                        ClipSyncService.refreshShizukuWatcherIfRunning(context)
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color.White,
                                        checkedTrackColor = AccentGreen,
                                    ),
                                )
                            }

                            if (shizukuEnabled && shizukuStatus == ShizukuStatus.NEEDS_PERMISSION) {
                                Surface(
                                    color = Color(0xFF3B2F14),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.clickable {
                                        ShizukuClipboardBridge.requestPermission()
                                    },
                                ) {
                                    Text(
                                        text = "Autorizar permiso de Shizuku",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFFCD34D),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            } else if (shizukuEnabled && (shizukuStatus == ShizukuStatus.LISTENING || shizukuStatus == ShizukuStatus.READY || shizukuStatus == ShizukuStatus.ERROR)) {
                                Surface(
                                    color = Color(0xFF1E3A5F),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.clickable {
                                        uiScope.launch {
                                            val (_, msg) = withContext(Dispatchers.IO) {
                                                ShizukuClipboardBridge.testReadClipboardNow(context)
                                            }
                                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                            ClipSyncService.refreshShizukuWatcherIfRunning(context)
                                        }
                                    },
                                ) {
                                    Text(
                                        text = "Probar lectura Shizuku",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFE2E8F0),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            } else if (shizukuEnabled && shizukuStatus == ShizukuStatus.STOPPED) {
                                Surface(
                                    color = Color(0xFF1E293B),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.clickable {
                                        val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                                        if (launch != null) {
                                            context.startActivity(launch)
                                        } else {
                                            Toast.makeText(context, "Abre Shizuku o usa el botón USB en Windows.", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                ) {
                                    Text(
                                        text = "Abrir app Shizuku",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AccentCyan,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }

                        Surface(
                            color = Color(0xFF0F172A),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Color(0xFF1E293B)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "Versión v$currentVersion",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFE2E8F0),
                                    )
                                    Button(
                                        onClick = { triggerCheckUpdates(manual = true) },
                                        enabled = !checkingUpdate && !downloadingUpdate,
                                        shape = RoundedCornerShape(8.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF1D4ED8),
                                            contentColor = Color.White,
                                        ),
                                        modifier = Modifier.height(30.dp),
                                    ) {
                                        Text(
                                            text = if (checkingUpdate) "Buscando..." else "Buscar actualizaciones",
                                            fontSize = 11.sp,
                                        )
                                    }
                                }
                                Text(
                                    text = updateStatusText,
                                    fontSize = 11.sp,
                                    color = Color(0xFF94A3B8),
                                )
                            }
                        }
                    }
                }
            }
        } // end showSettings

        if (!showSettings) {
        // Subtle Update Banner (visible only when a newer GitHub Release exists)
        item {
            val upd = availableUpdate
            AnimatedVisibility(visible = upd != null && !updateBannerDismissed) {
                if (upd != null) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF10253A)),
                        border = BorderStroke(1.dp, Color(0xFF1D4ED8)),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (downloadingUpdate) updateStatusText else "Nueva versión ${upd.tag} disponible",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFE0F2FE),
                                    modifier = Modifier.weight(1f),
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Button(
                                        onClick = { triggerInstallUpdate(upd) },
                                        enabled = !downloadingUpdate,
                                        shape = RoundedCornerShape(8.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF2563EB),
                                            contentColor = Color.White,
                                        ),
                                        modifier = Modifier.height(30.dp),
                                    ) {
                                        Text(
                                            text = if (downloadingUpdate) "Bajando..." else "Actualizar",
                                            fontSize = 11.sp,
                                        )
                                    }
                                    if (!downloadingUpdate) {
                                        Text(
                                            text = "✕",
                                            fontSize = 14.sp,
                                            color = Color(0xFF94A3B8),
                                            modifier = Modifier
                                                .clickable { updateBannerDismissed = true }
                                                .padding(horizontal = 6.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                            if (downloadingUpdate) {
                                LinearProgressIndicator(
                                    progress = { downloadProgress },
                                    color = AccentCyan,
                                    trackColor = Color(0xFF0B1120),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Compact 3-Tab Switcher: [ Registro ]  [ Fijados (N) ]  [ En cola (N) ]
        item {
            Surface(
                color = Color(0xFF0F172A),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TabPill(
                        label = "Registro",
                        selected = activeTab == HomeTab.LOG,
                        selectedBg = Color(0xFF1E3A5F),
                        selectedText = Color(0xFFF8FAFC),
                        modifier = Modifier.weight(1f),
                        onClick = { activeTab = HomeTab.LOG },
                    )
                    TabPill(
                        label = "Fijados (${pinnedItems.size})",
                        selected = activeTab == HomeTab.PINS,
                        selectedBg = Color(0xFF3B2F14),
                        selectedText = Color(0xFFFCD34D),
                        modifier = Modifier.weight(1f),
                        onClick = { activeTab = HomeTab.PINS },
                    )
                    TabPill(
                        label = "En cola (${queuedItems.size})",
                        selected = activeTab == HomeTab.QUEUE,
                        selectedBg = Color(0xFF3B2614),
                        selectedText = Color(0xFFFDBA74),
                        modifier = Modifier.weight(1f),
                        onClick = { activeTab = HomeTab.QUEUE },
                    )
                }
            }
        }

        // Active Tab Content
        when (activeTab) {
            HomeTab.QUEUE -> {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (queueAutoSend) "Modo: Automático al conectar" else "Modo: Envío manual",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = AccentAmber,
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (queuedItems.isNotEmpty()) {
                                    Surface(
                                        color = if (isQueueSending) Color(0xFF334155) else Color(0xFF16A34A),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.clickable(enabled = !isQueueSending) {
                                            uiScope.launch {
                                                val summary = PendingQueueStore.flushAll(context)
                                                val msg = when {
                                                    summary.sentCount > 0 && summary.remainingCount == 0 ->
                                                        "Cola enviada (${summary.sentCount} texto${if (summary.sentCount == 1) "" else "s"})."
                                                    summary.sentCount > 0 ->
                                                        "Enviados ${summary.sentCount}; quedaron ${summary.remainingCount} en cola."
                                                    else ->
                                                        summary.lastError ?: "No se pudo conectar con la PC."
                                                }
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            }
                                        },
                                    ) {
                                        Text(
                                            text = if (isQueueSending) "Enviando..." else "Enviar todo",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        )
                                    }

                                    Surface(
                                        color = Color(0xFF283548),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.clickable(enabled = !isQueueSending) {
                                            expandedQueueIds = emptySet()
                                            val count = PendingQueueStore.clear(context)
                                            Toast.makeText(context, "Cola vaciada ($count textos).", Toast.LENGTH_SHORT).show()
                                        },
                                    ) {
                                        Text(
                                            text = "Vaciar",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFFE2E8F0),
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }

                        Text(
                            text = "No se borran solos · Cambia entre Manual y Automático en Ajustes",
                            fontSize = 11.sp,
                            color = Color(0xFF64748B),
                        )
                    }
                }

                if (queuedItems.isEmpty()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            border = BorderStroke(1.dp, CardBorder),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Sin textos en cola. Si envías algo con la PC apagada, se guardará aquí.",
                                fontSize = 12.sp,
                                color = Color(0xFF64748B),
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    items(queuedItems, key = { "q_${it.id}" }) { item ->
                        PendingQueueCard(
                            item = item,
                            expanded = item.id in expandedQueueIds,
                            isSending = isQueueSending,
                            isPinned = PinnedStore.idForText(item.text) in pinnedIds,
                            onToggleExpand = {
                                expandedQueueIds = if (item.id in expandedQueueIds) {
                                    expandedQueueIds - item.id
                                } else {
                                    expandedQueueIds + item.id
                                }
                            },
                            onSendNow = {
                                uiScope.launch {
                                    when (val res = PendingQueueStore.sendSingle(context, item.id)) {
                                        is SendResult.Success ->
                                            Toast.makeText(context, "Enviado a ${res.pcName}", Toast.LENGTH_SHORT).show()
                                        is SendResult.Error ->
                                            Toast.makeText(context, res.userMessage, Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            onTogglePin = { handleTogglePin(item.text) },
                            onCopyLocal = {
                                when (ClipboardGuard.writePlainTextSafely(context, item.text, checkAntiLoop = false)) {
                                    is ClipboardWriteResult.Success ->
                                        Toast.makeText(context, "Copiado al portapapeles.", Toast.LENGTH_SHORT).show()
                                    is ClipboardWriteResult.TooLarge ->
                                        Toast.makeText(context, "El texto supera el límite de 400 KB.", Toast.LENGTH_SHORT).show()
                                    is ClipboardWriteResult.Error ->
                                        Toast.makeText(context, "No se pudo copiar el texto.", Toast.LENGTH_SHORT).show()
                                    is ClipboardWriteResult.IgnoredDuplicate -> Unit
                                }
                            },
                            onDelete = {
                                expandedQueueIds = expandedQueueIds - item.id
                                PendingQueueStore.remove(context, item.id)
                            },
                        )
                    }
                }
            }

            HomeTab.PINS -> {
                item {
                    Text(
                        text = "Sincronizados con tu PC · Nunca se borran con la limpieza automática",
                        fontSize = 11.sp,
                        color = Color(0xFF64748B),
                    )
                }

                if (pinnedItems.isEmpty()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            border = BorderStroke(1.dp, CardBorder),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Aún no tienes mensajes fijados. Toca el icono de fijar en cualquier texto del Registro o de la Cola.",
                                fontSize = 12.sp,
                                color = Color(0xFF64748B),
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    items(pinnedItems, key = { "p_${it.id}" }) { pin ->
                        PinnedTextCard(
                            item = pin,
                            expanded = pin.id in expandedPinIds,
                            onToggleExpand = {
                                expandedPinIds = if (pin.id in expandedPinIds) {
                                    expandedPinIds - pin.id
                                } else {
                                    expandedPinIds + pin.id
                                }
                            },
                            onUnpin = {
                                expandedPinIds = expandedPinIds - pin.id
                                if (PinnedStore.unpinById(context, pin.id)) {
                                    ClipSyncService.syncPinsIfRunning(context)
                                    Toast.makeText(context, "Quitado de fijados.", Toast.LENGTH_SHORT).show()
                                }
                            },
                            onCopyLocal = {
                                when (ClipboardGuard.writePlainTextSafely(context, pin.text, checkAntiLoop = false)) {
                                    is ClipboardWriteResult.Success ->
                                        Toast.makeText(context, "Copiado al portapapeles.", Toast.LENGTH_SHORT).show()
                                    is ClipboardWriteResult.TooLarge ->
                                        Toast.makeText(context, "El texto supera el límite de 400 KB.", Toast.LENGTH_SHORT).show()
                                    is ClipboardWriteResult.Error ->
                                        Toast.makeText(context, "No se pudo copiar el texto.", Toast.LENGTH_SHORT).show()
                                    is ClipboardWriteResult.IgnoredDuplicate -> Unit
                                }
                            },
                        )
                    }
                }
            }

            HomeTab.LOG -> {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Box {
                                Surface(
                                    color = CardDark,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, CardBorder),
                                    modifier = Modifier.clickable { showRetentionMenu = true },
                                ) {
                                    Text(
                                        text = "${retention.label} ▾",
                                        fontSize = 11.sp,
                                        color = Color(0xFFCBD5E1),
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                    )
                                }

                                DropdownMenu(
                                    expanded = showRetentionMenu,
                                    onDismissRequest = { showRetentionMenu = false },
                                    modifier = Modifier.background(CardDark),
                                ) {
                                    RetentionPolicy.entries.forEach { policy ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = policy.label,
                                                    fontSize = 13.sp,
                                                    color = if (policy == retention) AccentCyan else Color(0xFFE2E8F0),
                                                    fontWeight = if (policy == retention) FontWeight.Bold else FontWeight.Normal,
                                                )
                                            },
                                            onClick = {
                                                showRetentionMenu = false
                                                HistoryStore.setRetention(context, policy)
                                            },
                                        )
                                    }
                                }
                            }

                            Surface(
                                color = Color(0xFF283548),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.clickable {
                                    expandedIds = emptySet()
                                    val removed = HistoryStore.clearAll(context)
                                    val msg = if (removed > 0) {
                                        "Registro limpiado ($removed elementos borrados)."
                                    } else {
                                        "El registro ya está vacío."
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                },
                            ) {
                                Text(
                                    text = "Limpiar registro",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFE2E8F0),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }

                        Text(
                            text = "Toca un texto largo para expandirlo · Fija mensajes para sincronizarlos con tu PC",
                            fontSize = 11.sp,
                            color = Color(0xFF64748B),
                        )
                    }
                }

                if (historyEntries.isEmpty()) {
                    item {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = CardDark),
                            border = BorderStroke(1.dp, CardBorder),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Aún no hay actividad. Copia texto en tu PC o toca \"A PC\" en la notificación.",
                                fontSize = 12.sp,
                                color = Color(0xFF64748B),
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                } else {
                    items(historyEntries, key = { it.id }) { entry ->
                        if (entry.isImageEntry && entry.imagePath != null) {
                            ImageHistoryCard(
                                entry = entry,
                                onCopyImage = {
                                    val file = File(entry.imagePath)
                                    val mime = entry.mimeType ?: "image/png"
                                    when (
                                        ClipboardGuard.writeImageUriSafely(
                                            context = context,
                                            file = file,
                                            mimeType = mime,
                                            imageBytesForGuard = null,
                                            checkAntiLoop = false,
                                        )
                                    ) {
                                        is ClipboardWriteResult.Success ->
                                            Toast.makeText(context, "Imagen copiada (lista para Gboard).", Toast.LENGTH_SHORT).show()
                                        is ClipboardWriteResult.Error ->
                                            Toast.makeText(context, "No se pudo copiar la imagen.", Toast.LENGTH_SHORT).show()
                                        else -> Unit
                                    }
                                },
                                onShareImage = {
                                    val file = File(entry.imagePath)
                                    val ok = ImageHelper.shareImage(context, file, entry.mimeType ?: "image/png")
                                    if (!ok) {
                                        Toast.makeText(context, "No se pudo abrir el menú compartir.", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onSaveGallery = {
                                    uiScope.launch {
                                        val ok = withContext(Dispatchers.IO) {
                                            ImageHelper.saveToGallery(
                                                context,
                                                File(entry.imagePath),
                                                entry.mimeType ?: "image/png",
                                            )
                                        }
                                        val msg = if (ok) "Imagen guardada en Galería (Imágenes/ClipSync)." else "No se pudo guardar en Galería."
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        } else if (entry.isTextEntry && entry.text != null) {
                            TextHistoryCard(
                                entry = entry,
                                expanded = entry.id in expandedIds,
                                isPinned = PinnedStore.idForText(entry.text) in pinnedIds,
                                onToggleExpand = {
                                    expandedIds = if (entry.id in expandedIds) {
                                        expandedIds - entry.id
                                    } else {
                                        expandedIds + entry.id
                                    }
                                },
                                onTogglePin = { handleTogglePin(entry.text) },
                                onCopyLocal = {
                                    when (ClipboardGuard.writePlainTextSafely(context, entry.text, checkAntiLoop = false)) {
                                        is ClipboardWriteResult.Success ->
                                            Toast.makeText(context, "Copiado al portapapeles.", Toast.LENGTH_SHORT).show()
                                        is ClipboardWriteResult.TooLarge ->
                                            Toast.makeText(context, "El texto supera el límite de 400 KB.", Toast.LENGTH_SHORT).show()
                                        is ClipboardWriteResult.Error ->
                                            Toast.makeText(context, "No se pudo copiar el texto.", Toast.LENGTH_SHORT).show()
                                        is ClipboardWriteResult.IgnoredDuplicate -> Unit
                                    }
                                },
                            )
                        } else {
                            SystemEventRow(entry = entry)
                        }
                    }
                }
            }
        }

        // Quick usage tip footer
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF101829)),
                border = BorderStroke(1.dp, Color(0xFF1E293B)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Tip rápido: copia texto o imágenes normalmente, usa Compartir → ClipSync o activa el envío automático de capturas en Ajustes.",
                    fontSize = 11.sp,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
        } // end !showSettings (tabs + footer)
    }
}

@Composable
private fun TabPill(
    label: String,
    selected: Boolean,
    selectedBg: Color,
    selectedText: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        color = if (selected) selectedBg else Color.Transparent,
        shape = RoundedCornerShape(9.dp),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
        ) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) selectedText else Color(0xFF94A3B8),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SystemEventRow(entry: HistoryEntry) {
    val isError = entry.kind == LogKind.ERROR
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = entry.formattedTime(),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = Color(0xFF64748B),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(if (isError) Color(0xFFEF4444) else Color(0xFF64748B)),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = entry.summary,
            fontSize = 12.sp,
            color = if (isError) Color(0xFFFCA5A5) else Color(0xFF94A3B8),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TextHistoryCard(
    entry: HistoryEntry,
    expanded: Boolean,
    isPinned: Boolean,
    onToggleExpand: () -> Unit,
    onTogglePin: () -> Unit,
    onCopyLocal: () -> Unit,
) {
    val fullText = entry.text.orEmpty()
    val isSent = entry.kind == LogKind.SENT
    val accent = if (isSent) AccentCyan else AccentGreen
    val arrow = if (isSent) "↑" else "↓"

    val compactSingle = remember(fullText) {
        fullText.lines().joinToString(" ").trim()
    }
    val isLong = fullText.length > PREVIEW_LIMIT || fullText.trim().contains('\n')

    val shownText = when {
        expanded && fullText.length > EXPANDED_LIMIT ->
            fullText.take(EXPANDED_LIMIT) + "\n… (vista previa limitada; usa el icono de portapapeles para copiar todo)"
        expanded -> fullText
        compactSingle.length > PREVIEW_LIMIT -> compactSingle.take(PREVIEW_LIMIT).trimEnd() + "…"
        isLong -> "$compactSingle…"
        else -> fullText
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, CardBorder),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isLong) Modifier.clickable { onToggleExpand() } else Modifier),
    ) {
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "$arrow ${entry.summary}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${entry.formattedTime()} · ${formatBytes(entry.byteLen)}",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF64748B),
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onTogglePin,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            painter = painterResource(
                                id = if (isPinned) R.drawable.ic_pin_active else R.drawable.ic_pin_idle,
                            ),
                            contentDescription = if (isPinned) "Desfijar" else "Fijar",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = onCopyLocal,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_copy_clipboard),
                            contentDescription = "Copiar texto",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }

            Text(
                text = shownText,
                fontSize = 13.sp,
                color = Color(0xFFE2E8F0),
                lineHeight = 18.sp,
                modifier = Modifier.padding(end = 4.dp),
            )

            if (isLong) {
                Text(
                    text = if (expanded) "Toca para contraer ▴" else "Toca para ver completo ▾",
                    fontSize = 11.sp,
                    color = if (expanded) Color(0xFF64748B) else AccentCyan,
                )
            }
        }
    }
}

@Composable
private fun PendingQueueCard(
    item: QueuedItem,
    expanded: Boolean,
    isSending: Boolean,
    isPinned: Boolean,
    onToggleExpand: () -> Unit,
    onSendNow: () -> Unit,
    onTogglePin: () -> Unit,
    onCopyLocal: () -> Unit,
    onDelete: () -> Unit,
) {
    val fullText = item.text
    val compactSingle = remember(fullText) {
        fullText.lines().joinToString(" ").trim()
    }
    val isLong = fullText.length > PREVIEW_LIMIT || fullText.trim().contains('\n')

    val shownText = when {
        expanded && fullText.length > EXPANDED_LIMIT ->
            fullText.take(EXPANDED_LIMIT) + "\n… (vista previa limitada; usa el icono de portapapeles para copiar todo)"
        expanded -> fullText
        compactSingle.length > PREVIEW_LIMIT -> compactSingle.take(PREVIEW_LIMIT).trimEnd() + "…"
        isLong -> "$compactSingle…"
        else -> fullText
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, Color(0xFF4B3D1F)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isLong) Modifier.clickable { onToggleExpand() } else Modifier),
    ) {
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "En cola · ${item.source}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AccentAmber,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${item.formattedTime()} · ${formatBytes(item.byteLen)}",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF64748B),
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onTogglePin,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            painter = painterResource(
                                id = if (isPinned) R.drawable.ic_pin_active else R.drawable.ic_pin_idle,
                            ),
                            contentDescription = if (isPinned) "Desfijar" else "Fijar",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = onCopyLocal,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_copy_clipboard),
                            contentDescription = "Copiar texto",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Surface(
                        color = Color(0xFF1E293B),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .padding(start = 2.dp)
                            .clickable(enabled = !isSending) { onDelete() },
                    ) {
                        Text(
                            text = "✕",
                            fontSize = 12.sp,
                            color = Color(0xFF94A3B8),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Text(
                text = shownText,
                fontSize = 13.sp,
                color = Color(0xFFE2E8F0),
                lineHeight = 18.sp,
                modifier = Modifier.padding(end = 4.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (isLong) {
                    Text(
                        text = if (expanded) "Toca para contraer ▴" else "Toca para ver completo ▾",
                        fontSize = 11.sp,
                        color = if (expanded) Color(0xFF64748B) else AccentCyan,
                    )
                } else {
                    Spacer(modifier = Modifier.width(1.dp))
                }

                Surface(
                    color = if (isSending) Color(0xFF334155) else Color(0xFF2563EB),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clickable(enabled = !isSending) { onSendNow() },
                ) {
                    Text(
                        text = if (isSending) "Enviando..." else "Enviar ahora",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PinnedTextCard(
    item: PinnedItem,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onUnpin: () -> Unit,
    onCopyLocal: () -> Unit,
) {
    val fullText = item.text
    val compactSingle = remember(fullText) {
        fullText.lines().joinToString(" ").trim()
    }
    val isLong = fullText.length > PREVIEW_LIMIT || fullText.trim().contains('\n')

    val shownText = when {
        expanded && fullText.length > EXPANDED_LIMIT ->
            fullText.take(EXPANDED_LIMIT) + "\n… (vista previa limitada; usa el icono de portapapeles para copiar todo)"
        expanded -> fullText
        compactSingle.length > PREVIEW_LIMIT -> compactSingle.take(PREVIEW_LIMIT).trimEnd() + "…"
        isLong -> "$compactSingle…"
        else -> fullText
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, Color(0xFF4B3D1F)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isLong) Modifier.clickable { onToggleExpand() } else Modifier),
    ) {
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "Fijado",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AccentAmber,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${item.formattedTime()} · ${formatBytes(item.byteLen)}",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF64748B),
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onUnpin,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_pin_active),
                            contentDescription = "Desfijar",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = onCopyLocal,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_copy_clipboard),
                            contentDescription = "Copiar texto",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }

            Text(
                text = shownText,
                fontSize = 13.sp,
                color = Color(0xFFE2E8F0),
                lineHeight = 18.sp,
                modifier = Modifier.padding(end = 4.dp),
            )

            if (isLong) {
                Text(
                    text = if (expanded) "Toca para contraer ▴" else "Toca para ver completo ▾",
                    fontSize = 11.sp,
                    color = if (expanded) Color(0xFF64748B) else AccentCyan,
                )
            }
        }
    }
}

@Composable
private fun ImageHistoryCard(
    entry: HistoryEntry,
    onCopyImage: () -> Unit,
    onShareImage: () -> Unit,
    onSaveGallery: () -> Unit,
) {
    val isSent = entry.kind == LogKind.SENT
    val accent = if (isSent) AccentCyan else AccentGreen
    val arrow = if (isSent) "↗" else "↙"
    val imgPath = entry.imagePath.orEmpty()

    val thumbnail by produceState<android.graphics.Bitmap?>(initialValue = null, key1 = imgPath) {
        value = withContext(Dispatchers.IO) {
            if (imgPath.isNotBlank()) ImageHelper.decodeThumbnail(imgPath) else null
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, CardBorder),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 10.dp, top = 8.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "$arrow ${entry.summary}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                    )
                    val dims = if (entry.imageWidth > 0 && entry.imageHeight > 0) {
                        "${entry.imageWidth}×${entry.imageHeight} · "
                    } else {
                        ""
                    }
                    Text(
                        text = "${entry.formattedTime()} · $dims${formatBytes(entry.byteLen)}",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF64748B),
                    )
                }

                IconButton(
                    onClick = onCopyImage,
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_copy_clipboard),
                        contentDescription = "Copiar imagen",
                        tint = Color.Unspecified,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail!!.asImageBitmap(),
                    contentDescription = "Vista previa de imagen",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 90.dp, max = 180.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF0B1120))
                        .clickable { onShareImage() },
                )
            } else {
                Surface(
                    color = Color(0xFF0B1120),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Imagen lista (${formatBytes(entry.byteLen)})",
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8),
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    color = Color(0xFF1E3A5F),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clickable { onCopyImage() },
                ) {
                    Text(
                        text = "Copiar",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFE2E8F0),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Surface(
                    color = Color(0xFF1E293B),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clickable { onShareImage() },
                ) {
                    Text(
                        text = "Compartir",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFCBD5E1),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                Surface(
                    color = Color(0xFF143628),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clickable { onSaveGallery() },
                ) {
                    Text(
                        text = "Guardar en Galería",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF86EFAC),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}
