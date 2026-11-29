package moe.cyunrei.videolivewallpaper.utils

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Tiny file-based settings store in Device-Encrypted storage.
 *
 * The wallpaper service runs in its own process (":wallpaper") and is
 * Direct-Boot-aware, so SharedPreferences are neither reliably synchronized
 * across processes nor readable before first unlock in CE storage. Marker
 * files in DE storage are cheap to read and work across processes and reboots.
 */
object WallpaperSettings {
    private const val TAG = "WallpaperSettings"
    private const val SOUND_MARKER = "unmute"
    private const val PLAY_ONCE_MARKER = "play_once"
    private const val MIGRATED_MARKER = ".settings_migrated_v1"

    private val migrationLock = Any()

    /** Sound is off by default (same behaviour as previous versions). */
    fun isSoundEnabled(context: Context): Boolean {
        migrateLegacyStorageIfNeeded(context)
        return marker(context, SOUND_MARKER).exists()
    }

    fun setSoundEnabled(context: Context, enabled: Boolean) {
        migrateLegacyStorageIfNeeded(context)
        setMarker(context, SOUND_MARKER, enabled)
    }

    /** Looping is on by default. The marker means "play once per appearance". */
    fun isLoopingEnabled(context: Context): Boolean {
        migrateLegacyStorageIfNeeded(context)
        return !marker(context, PLAY_ONCE_MARKER).exists()
    }

    fun setLoopingEnabled(context: Context, looping: Boolean) {
        migrateLegacyStorageIfNeeded(context)
        setMarker(context, PLAY_ONCE_MARKER, !looping)
    }

    /**
     * Migrates legacy CE marker files from older app versions into DE storage
     * once the user has unlocked the device.
     */
    fun migrateLegacyStorageIfNeeded(context: Context) {
        val deDir = DeviceStorage.storageContext(context).filesDir
        val migratedFile = File(deDir, MIGRATED_MARKER)
        if (migratedFile.exists()) return

        val ceContext = DeviceStorage.credentialStorageContextOrNull(context) ?: return

        synchronized(migrationLock) {
            if (migratedFile.exists()) return
            try {
                deDir.mkdirs()
                val ceDir = ceContext.filesDir
                migrateMarker(ceDir, deDir, SOUND_MARKER)
                migrateMarker(ceDir, deDir, PLAY_ONCE_MARKER)
                migratedFile.createNewFile()
            } catch (e: Exception) {
                Log.w(TAG, "Could not migrate legacy wallpaper settings", e)
            }
        }
    }

    private fun migrateMarker(ceDir: File, deDir: File, name: String) {
        val legacy = File(ceDir, name)
        if (!legacy.exists()) return
        val target = File(deDir, name)
        if (!target.exists()) {
            target.createNewFile()
        }
        legacy.delete()
    }

    private fun marker(context: Context, name: String): File =
        File(DeviceStorage.storageContext(context).filesDir, name)

    private fun setMarker(context: Context, name: String, present: Boolean) {
        val file = marker(context, name)
        try {
            if (present) {
                file.parentFile?.mkdirs()
                if (!file.exists()) file.createNewFile()
            } else if (file.exists()) {
                file.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update setting marker: $name", e)
        }
    }
}
