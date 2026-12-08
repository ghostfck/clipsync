package com.clipsync.app.clipboard

import android.content.ClipData
import android.content.Context
import android.content.IOnPrimaryClipChangedListener
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

enum class ShizukuStatus {
    NOT_INSTALLED,
    STOPPED,
    NEEDS_PERMISSION,
    READY,
    LISTENING,
    ERROR,
}

/**
 * Real Shizuku integration for background clipboard monitoring on Android 10–15 without root.
 * Uses Android's IClipboard system service via ShizukuBinderWrapper (zero polling, event-driven)
 * with dynamic method matching across API 29–35 signatures.
 */
object ShizukuClipboardBridge {
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val PERMISSION_REQUEST_CODE = 45459

    private val _status = MutableStateFlow(ShizukuStatus.NOT_INSTALLED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private var lastError: String? = null
    private var hiddenApiUnlocked = false
    private var listenersRegistered = false
    private var appContext: Context? = null

    private var clipboardService: Any? = null
    private var activeClipListener: IOnPrimaryClipChangedListener.Stub? = null
    private var activeScope: CoroutineScope? = null
    private var activeOnTextCopied: ((String) -> Unit)? = null
    private var debounceJob: Job? = null
    private var pollJob: Job? = null
    private var shouldListen = false
    @Volatile
    private var lastObservedHash: String? = null
    @Volatile
    private var isActiveSession = false
    @Volatile
    private var pcConnected = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        val ctx = appContext ?: return@OnBinderReceivedListener
        refreshStatus(ctx)
        if (shouldListen && hasPermission()) {
            attachClipboardListenerLocked()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        detachClipboardListenerOnly()
        val ctx = appContext ?: return@OnBinderDeadListener
        refreshStatus(ctx)
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != PERMISSION_REQUEST_CODE) return@OnRequestPermissionResultListener
        val ctx = appContext ?: return@OnRequestPermissionResultListener
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            lastError = null
            refreshStatus(ctx)
            if (shouldListen) {
                attachClipboardListenerLocked()
            }
        } else {
            refreshStatus(ctx)
        }
    }

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureHiddenApiBypass()
        if (!listenersRegistered) {
            listenersRegistered = true
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            } catch (_: Throwable) {
            }
        }
        refreshStatus(ctx)
    }

    fun isShizukuAppInstalled(context: Context): Boolean {
        return try {
            context.applicationContext.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isBinderAlive(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasPermission(): Boolean {
        if (!isBinderAlive()) return false
        return try {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPermission(): Boolean {
        if (!isBinderAlive()) return false
        return try {
            if (Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                return true
            }
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun refreshStatus(context: Context): ShizukuStatus {
        appContext = context.applicationContext
        val computed = when {
            !isShizukuAppInstalled(context) -> ShizukuStatus.NOT_INSTALLED
            !isBinderAlive() -> ShizukuStatus.STOPPED
            !hasPermission() -> ShizukuStatus.NEEDS_PERMISSION
            isActiveSession -> ShizukuStatus.LISTENING
            lastError != null -> ShizukuStatus.ERROR
            else -> ShizukuStatus.READY
        }
        _status.value = computed
        return computed
    }

    /**
     * One-tap diagnostic for the user in Settings: tests reading the clipboard through Shizuku right now.
     */
    fun testReadClipboardNow(context: Context): Pair<Boolean, String> {
        init(context)
        if (!isShizukuAppInstalled(context)) return false to "Shizuku no está instalado."
        if (!isBinderAlive()) return false to "Shizuku está detenido. Actívalo primero."
        if (!hasPermission()) return false to "Falta autorizar el permiso de Shizuku."
        ensureHiddenApiBypass()
        return try {
            val service = clipboardService ?: obtainClipboardService()
            val clip = invokeGetPrimaryClip(service)
            val txt = extractTextFromClip(clip, context)
            if (txt != null) {
                val preview = txt.replace("\n", " ").take(40)
                true to "Shizuku OK · Leyó: \"$preview\" (${ClipboardGuard.utf8ByteLength(txt)} B)"
            } else {
                true to "Shizuku OK · Conectado (portapapeles vacío o contiene imagen)."
            }
        } catch (t: Throwable) {
            val msg = t.cause?.localizedMessage ?: t.localizedMessage ?: t.javaClass.simpleName
            false to "Error leyendo vía Shizuku: $msg"
        }
    }

    @Synchronized
    fun startListening(
        context: Context,
        scope: CoroutineScope,
        onBackgroundTextCopied: (String) -> Unit,
    ): Boolean {
        init(context)
        shouldListen = true
        activeScope = scope
        activeOnTextCopied = onBackgroundTextCopied

        if (!isBinderAlive() || !hasPermission()) {
            refreshStatus(context)
            return false
        }
        return attachClipboardListenerLocked()
    }

    fun connectionModeLabel(): String {
        if (!isBinderAlive()) return "Detenido"
        return try {
            when (Shizuku.getUid()) {
                0 -> "Root"
                else -> "ADB / Cable USB"
            }
        } catch (_: Throwable) {
            "ADB / USB"
        }
    }

    @Synchronized
    fun setPcConnected(connected: Boolean) {
        pcConnected = connected
        if (!connected) {
            // Zero polling when away from PC (saves battery outside home)
            pollJob?.cancel()
            pollJob = null
        } else if (isActiveSession && shouldListen && pollJob == null) {
            startScreenOnMonitorLocked()
        }
    }

    @Synchronized
    fun stopListening(context: Context? = null) {
        shouldListen = false
        isActiveSession = false
        debounceJob?.cancel()
        debounceJob = null
        pollJob?.cancel()
        pollJob = null
        detachClipboardListenerOnly()
        activeOnTextCopied = null
        activeScope = null
        lastError = null
        lastObservedHash = null
        val ctx = context ?: appContext
        if (ctx != null) refreshStatus(ctx)
    }

    fun statusDescription(context: Context, enabled: Boolean, currentStatus: ShizukuStatus = refreshStatus(context)): String {
        if (!enabled) {
            return "Desactivado. Actívalo para enviar texto copiado automáticamente en segundo plano."
        }
        return when (currentStatus) {
            ShizukuStatus.LISTENING ->
                if (pcConnected) {
                    "Activo (${connectionModeLabel()}): cualquier texto copiado se envía solo a tu PC."
                } else {
                    "Listo (${connectionModeLabel()}) · En reposo hasta reconectar con tu PC."
                }
            ShizukuStatus.READY ->
                "Shizuku activo (${connectionModeLabel()}). Inicia ClipSync para activar la escucha."
            ShizukuStatus.NEEDS_PERMISSION ->
                "Shizuku está activo: toca 'Autorizar Shizuku' para dar permiso una vez."
            ShizukuStatus.STOPPED ->
                "Shizuku está detenido. Inícialo en tu teléfono o con el botón USB en Windows."
            ShizukuStatus.NOT_INSTALLED ->
                "Instala la app Shizuku en tu teléfono para habilitar el envío automático."
            ShizukuStatus.ERROR ->
                "Error conectando con Shizuku: ${lastError ?: "reintenta reiniciar Shizuku"}."
        }
    }

    private fun ensureHiddenApiBypass() {
        if (hiddenApiUnlocked) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                // Empty prefix exempts all hidden framework classes (IClipboard, IClipboard$Stub,
                // IClipboard$Stub$Proxy, IOnPrimaryClipChangedListener, ServiceManager, etc.)
                HiddenApiBypass.addHiddenApiExemptions("")
            }
        }
        hiddenApiUnlocked = true
    }

    private fun obtainClipboardService(): Any {
        ensureHiddenApiBypass()
        val rawBinder = SystemServiceHelper.getSystemService("clipboard")
            ?: throw IllegalStateException("No se obtuvo el servicio clipboard del sistema")
        val wrapped = ShizukuBinderWrapper(rawBinder)
        val stubClass = Class.forName("android.content.IClipboard\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        return asInterface.invoke(null, wrapped)
            ?: throw IllegalStateException("IClipboard.Stub.asInterface devolvió null")
    }

    @Synchronized
    private fun attachClipboardListenerLocked(): Boolean {
        if (isActiveSession && clipboardService != null) {
            _status.value = ShizukuStatus.LISTENING
            return true
        }
        return try {
            val service = obtainClipboardService()
            clipboardService = service

            // Seed baseline hash so already-copied text isn't unexpectedly sent on startup
            val initialText = readPrimaryClipText()
            lastObservedHash = if (!initialText.isNullOrBlank()) ClipboardGuard.sha256(initialText) else null

            // 1. Register event-driven listener (instant when supported by ROM)
            val stubListener = object : IOnPrimaryClipChangedListener.Stub() {
                override fun dispatchPrimaryClipChanged() {
                    scheduleReadPrimaryClip()
                }
            }
            val listenerAttached = runCatching {
                invokeAddListener(service, stubListener)
                true
            }.getOrDefault(false)
            activeClipListener = if (listenerAttached) stubListener else null

            // 2. Lightweight screen-on fallback monitor (only runs while PC is connected -> 0 % away from home)
            if (pcConnected) {
                startScreenOnMonitorLocked()
            }

            isActiveSession = true
            lastError = null
            _status.value = ShizukuStatus.LISTENING
            true
        } catch (t: Throwable) {
            lastError = t.cause?.localizedMessage ?: t.localizedMessage ?: t.javaClass.simpleName
            clipboardService = null
            activeClipListener = null
            isActiveSession = false
            _status.value = ShizukuStatus.ERROR
            false
        }
    }

    private fun startScreenOnMonitorLocked() {
        pollJob?.cancel()
        if (!pcConnected) return
        val scope = activeScope ?: return
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive && shouldListen && pcConnected) {
                delay(900L)
                if (!shouldListen || !pcConnected || !isBinderAlive()) continue
                val ctx = appContext ?: continue
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && !pm.isInteractive) {
                    delay(1500L)
                    continue
                }
                checkClipboardForNewText()
            }
        }
    }

    @Synchronized
    private fun detachClipboardListenerOnly() {
        isActiveSession = false
        pollJob?.cancel()
        pollJob = null
        val service = clipboardService
        val listener = activeClipListener
        clipboardService = null
        activeClipListener = null
        if (service != null && listener != null) {
            runCatching { invokeRemoveListener(service, listener) }
        }
    }

    private fun scheduleReadPrimaryClip() {
        val scope = activeScope ?: return
        debounceJob?.cancel()
        debounceJob = scope.launch(Dispatchers.IO) {
            delay(120L)
            if (!shouldListen || !isBinderAlive()) return@launch
            checkClipboardForNewText()
        }
    }

    private fun checkClipboardForNewText() {
        val text = readPrimaryClipText() ?: return
        if (text.isBlank()) return
        val hash = ClipboardGuard.sha256(text)
        if (hash == lastObservedHash) return
        lastObservedHash = hash
        if (ClipboardGuard.shouldIgnore(text)) return
        activeOnTextCopied?.invoke(text)
    }

    private fun readPrimaryClipText(): String? {
        val service = clipboardService ?: return null
        val ctx = appContext ?: return null
        return try {
            val clip = invokeGetPrimaryClip(service) ?: return null
            extractTextFromClip(clip, ctx)
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractTextFromClip(clip: ClipData?, ctx: Context): String? {
        if (clip == null || clip.itemCount <= 0) return null
        val item = clip.getItemAt(0) ?: return null
        val uri = item.uri
        if (uri != null) {
            val mime = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
            if (mime?.startsWith("image/") == true || clip.description?.hasMimeType("image/*") == true) {
                return null
            }
        }
        val directText = item.text?.toString()
        if (!directText.isNullOrEmpty()) return directText
        return item.coerceToText(ctx)?.toString()?.takeIf { it.isNotEmpty() }
    }

    private fun callingPackageForShizuku(): String = "com.android.shell"

    private fun currentUserId(): Int {
        return try {
            val id = Process.myUserHandle().hashCode()
            if (id >= 0) id else 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun invokeAddListener(service: Any, listener: IOnPrimaryClipChangedListener) {
        val pkg = callingPackageForShizuku()
        val userId = currentUserId()
        val methods = service.javaClass.methods.filter { it.name == "addPrimaryClipChangedListener" }
        var lastEx: Throwable? = null
        for (m in methods.sortedBy { it.parameterTypes.size }) {
            val args = buildListenerArgs(m.parameterTypes, listener, pkg, userId) ?: continue
            try {
                m.invoke(service, *args)
                return
            } catch (t: Throwable) {
                lastEx = t
            }
        }
        throw lastEx ?: NoSuchMethodException("No compatible addPrimaryClipChangedListener found")
    }

    private fun invokeRemoveListener(service: Any, listener: IOnPrimaryClipChangedListener) {
        val pkg = callingPackageForShizuku()
        val userId = currentUserId()
        val methods = service.javaClass.methods.filter { it.name == "removePrimaryClipChangedListener" }
        for (m in methods.sortedBy { it.parameterTypes.size }) {
            val args = buildListenerArgs(m.parameterTypes, listener, pkg, userId) ?: continue
            try {
                m.invoke(service, *args)
                return
            } catch (_: Throwable) {
            }
        }
    }

    private fun invokeGetPrimaryClip(service: Any): ClipData? {
        val pkg = callingPackageForShizuku()
        val userId = currentUserId()
        val methods = service.javaClass.methods.filter { it.name == "getPrimaryClip" }
        for (m in methods.sortedBy { it.parameterTypes.size }) {
            val args = buildGetClipArgs(m.parameterTypes, pkg, userId) ?: continue
            try {
                return m.invoke(service, *args) as? ClipData
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun buildListenerArgs(
        paramTypes: Array<Class<*>>,
        listener: IOnPrimaryClipChangedListener,
        pkg: String,
        userId: Int,
    ): Array<Any?>? {
        if (paramTypes.isEmpty()) return null
        if (!IOnPrimaryClipChangedListener::class.java.isAssignableFrom(paramTypes[0])) return null
        val rest = buildGetClipArgs(paramTypes.copyOfRange(1, paramTypes.size), pkg, userId) ?: return null
        return arrayOf<Any?>(listener, *rest)
    }

    private fun buildGetClipArgs(
        paramTypes: Array<Class<*>>,
        pkg: String,
        userId: Int,
    ): Array<Any?>? {
        val result = arrayOfNulls<Any>(paramTypes.size)
        var stringIdx = 0
        var intIdx = 0
        for (i in paramTypes.indices) {
            val p = paramTypes[i]
            when {
                p == String::class.java -> {
                    result[i] = if (stringIdx == 0) pkg else null // callingPackage, attributionTag
                    stringIdx++
                }
                p == Int::class.javaPrimitiveType || p == Int::class.javaObjectType -> {
                    result[i] = if (intIdx == 0) userId else 0 // userId, deviceId
                    intIdx++
                }
                p == Boolean::class.javaPrimitiveType || p == Boolean::class.javaObjectType -> {
                    result[i] = false
                }
                else -> return null
            }
        }
        return result
    }
}
