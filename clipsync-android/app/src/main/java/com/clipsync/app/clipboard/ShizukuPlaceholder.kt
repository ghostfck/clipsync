package com.clipsync.app.clipboard

import android.content.Context
import android.content.pm.PackageManager

/**
 * Optional hook prepared for future background clipboard listening via Shizuku/ADB.
 * Disabled by default so daily use works completely natively without root or extra setup.
 */
object ShizukuPlaceholder {
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    fun isShizukuAppInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun statusDescription(context: Context, enabled: Boolean): String {
        if (!enabled) {
            return "Desactivado. Usa 'Copiar a ClipSync' o 'Compartir' sin configuraciones extra."
        }
        return if (isShizukuAppInstalled(context)) {
            "Shizuku detectado. Integración en segundo plano preparada para una próxima actualización."
        } else {
            "Activado como preparación. Instala Shizuku cuando quieras habilitar lectura automática vía ADB."
        }
    }
}
