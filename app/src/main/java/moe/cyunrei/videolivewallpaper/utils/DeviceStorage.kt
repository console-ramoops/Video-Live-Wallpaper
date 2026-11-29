package moe.cyunrei.videolivewallpaper.utils

import android.content.Context
import android.os.UserManager

/**
 * Resolves Device-Encrypted (DE) storage so the Direct-Boot-aware wallpaper
 * service can read the cached video and settings immediately after a reboot,
 * even before the user unlocks the device for the first time.
 */
object DeviceStorage {
    fun storageContext(context: Context): Context {
        val appContext = context.applicationContext ?: context
        return if (appContext.isDeviceProtectedStorage) {
            appContext
        } else {
            appContext.createDeviceProtectedStorageContext()
        }
    }

    fun isUserUnlocked(context: Context): Boolean {
        val userManager = context.getSystemService(UserManager::class.java)
        return userManager?.isUserUnlocked ?: true
    }

    /**
     * Returns the Credential-Encrypted (CE) application context once the user
     * has unlocked the device, or null while still in Direct Boot.
     */
    fun credentialStorageContextOrNull(context: Context): Context? {
        if (!isUserUnlocked(context)) return null
        val appContext = context.applicationContext ?: context
        return if (appContext.isDeviceProtectedStorage) null else appContext
    }
}
