package moe.cyunrei.videolivewallpaper.utils

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Stores the configured video source in Device-Encrypted (DE) storage so the
 * wallpaper service can load it immediately after a device reboot, including
 * during Direct Boot before the user unlocks the device.
 *
 * Picked videos and local paths are copied into app-private DE storage and
 * validated before replacing the active source. Remote URLs are stored as-is.
 *
 * Every import gets a unique cached file name and updates the pointer file
 * atomically so the wallpaper process never sees partial writes and always
 * detects source changes.
 */
object VideoSourceStore {
    const val VIDEO_PATH_FILE = "video_live_wallpaper_file_path"

    private const val TAG = "VideoSourceStore"
    private const val CACHED_VIDEO_PREFIX = "wallpaper_video_"

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val migrationLock = Any()

    /**
     * Copies the video behind [uri] into app-private DE storage, validates it,
     * and atomically saves its path. The callback always runs on the main thread.
     */
    fun saveFromUri(context: Context, uri: Uri, callback: (Throwable?) -> Unit) {
        val appContext = context.applicationContext ?: context
        ioExecutor.execute {
            val error = try {
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw IOException("Could not open video: $uri")
                val cachedFile = input.use { copyAndValidate(appContext, it) }

                writeSourceAtomically(appContext, cachedFile.absolutePath)
                cleanupStaleCachedFiles(appContext, keepFile = cachedFile)
                cleanupLegacyCeStorage(appContext)
                null
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to import selected video", t)
                t
            }
            postResult(callback, error)
        }
    }

    /**
     * Saves a manually entered source. Remote URLs are kept as-is; file paths
     * and content URIs are copied into app-private DE storage and validated.
     */
    fun saveFromPath(context: Context, rawSource: String, callback: (Throwable?) -> Unit) {
        val source = rawSource.trim()
        if (source.isEmpty()) {
            postResult(callback, IllegalArgumentException("Video path is empty"))
            return
        }

        val appContext = context.applicationContext ?: context
        ioExecutor.execute {
            val error = try {
                if (isRemoteSource(source)) {
                    writeSourceAtomically(appContext, source)
                    cleanupStaleCachedFiles(appContext, keepFile = null)
                    cleanupLegacyCeStorage(appContext)
                } else {
                    val cachedFile = if (source.startsWith("/")) {
                        copyFileToPrivateStorage(appContext, File(source))
                    } else {
                        val parsed = Uri.parse(source)
                        when (parsed.scheme?.lowercase(Locale.ROOT)) {
                            "content" -> {
                                val input = appContext.contentResolver.openInputStream(parsed)
                                    ?: throw IOException("Could not open video: $parsed")
                                input.use { copyAndValidate(appContext, it) }
                            }

                            "file" -> {
                                val path = parsed.path ?: throw IOException("Invalid file URI")
                                copyFileToPrivateStorage(appContext, File(path))
                            }

                            null -> copyFileToPrivateStorage(appContext, File(source))
                            else -> throw IOException("Unsupported video source: $source")
                        }
                    }

                    writeSourceAtomically(appContext, cachedFile.absolutePath)
                    cleanupStaleCachedFiles(appContext, keepFile = cachedFile)
                    cleanupLegacyCeStorage(appContext)
                }
                null
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to import video path: $source", t)
                t
            }
            postResult(callback, error)
        }
    }

    /**
     * Triggers legacy CE -> DE storage migration asynchronously (e.g. on app launch).
     */
    fun migrateLegacyStorageAsync(context: Context) {
        val appContext = context.applicationContext ?: context
        ioExecutor.execute {
            migrateLegacyStorageIfNeeded(appContext)
        }
    }

    /**
     * Reads the active video source from DE storage, migrating any legacy CE
     * video first if the user is unlocked and DE storage is not yet populated.
     */
    fun readSource(context: Context): String? {
        migrateLegacyStorageIfNeeded(context)
        return readPointerFile(dePointerFile(context))
    }

    /**
     * Migrates a video saved by older versions in CE storage into DE storage
     * once the user unlocks the device. Returns true if a source was migrated.
     */
    fun migrateLegacyStorageIfNeeded(context: Context): Boolean {
        val existingDe = readPointerFile(dePointerFile(context))
        if (existingDe != null && isExistingSourceValid(existingDe)) {
            return false
        }

        val ceContext = DeviceStorage.credentialStorageContextOrNull(context) ?: return false

        synchronized(migrationLock) {
            val recheckDe = readPointerFile(dePointerFile(context))
            if (recheckDe != null && isExistingSourceValid(recheckDe)) {
                return false
            }

            val legacyPointer = File(ceContext.filesDir, VIDEO_PATH_FILE)
            val legacySource = readPointerFile(legacyPointer) ?: return false

            return try {
                if (isRemoteSource(legacySource)) {
                    writeSourceAtomically(context, legacySource)
                    cleanupLegacyCeStorage(context)
                    true
                } else {
                    val sourceFile = resolveLocalFile(legacySource)
                    if (sourceFile != null && sourceFile.isFile && sourceFile.canRead()) {
                        val cachedFile = FileInputStream(sourceFile).use { input ->
                            copyToPrivateStorage(context, input)
                        }
                        if (cachedFile.length() > 0L) {
                            writeSourceAtomically(context, cachedFile.absolutePath)
                            cleanupStaleCachedFiles(context, keepFile = cachedFile)
                            cleanupLegacyCeStorage(context)
                            true
                        } else {
                            cachedFile.delete()
                            false
                        }
                    } else if (legacySource.startsWith("content:", ignoreCase = true)) {
                        val uri = Uri.parse(legacySource)
                        val input = ceContext.contentResolver.openInputStream(uri)
                        if (input != null) {
                            val cachedFile = input.use { copyToPrivateStorage(context, it) }
                            if (cachedFile.length() > 0L) {
                                writeSourceAtomically(context, cachedFile.absolutePath)
                                cleanupStaleCachedFiles(context, keepFile = cachedFile)
                                cleanupLegacyCeStorage(context)
                                true
                            } else {
                                cachedFile.delete()
                                false
                            }
                        } else {
                            false
                        }
                    } else {
                        false
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to migrate legacy video source: $legacySource", e)
                false
            }
        }
    }

    fun isRemoteSource(source: String): Boolean {
        if (source.startsWith("/")) return false
        return when (Uri.parse(source).scheme?.lowercase(Locale.ROOT)) {
            "http", "https", "rtsp" -> true
            else -> false
        }
    }

    private fun isExistingSourceValid(source: String): Boolean {
        if (isRemoteSource(source)) return true
        val file = resolveLocalFile(source) ?: return source.startsWith("content:", ignoreCase = true)
        return file.isFile && file.canRead() && file.length() > 0L
    }

    private fun resolveLocalFile(source: String): File? {
        if (source.startsWith("/")) return File(source)
        val parsed = Uri.parse(source)
        return when (parsed.scheme?.lowercase(Locale.ROOT)) {
            "file" -> parsed.path?.let { File(it) }
            null -> File(source)
            else -> null
        }
    }

    private fun copyFileToPrivateStorage(context: Context, source: File): File {
        if (!source.isFile || !source.canRead()) {
            throw IOException("Video file is missing or unreadable: ${source.absolutePath}")
        }
        return FileInputStream(source).use { input ->
            copyAndValidate(context, input)
        }
    }

    private fun copyAndValidate(context: Context, input: InputStream): File {
        val target = copyToPrivateStorage(context, input)
        try {
            validateVideoFile(target)
            return target
        } catch (t: Throwable) {
            target.delete()
            throw t
        }
    }

    private fun copyToPrivateStorage(context: Context, input: InputStream): File {
        val dir = deStorageDir(context)
        dir.mkdirs()
        val target = File(
            dir,
            "$CACHED_VIDEO_PREFIX${System.currentTimeMillis()}_${UUID.randomUUID().toString().substring(0, 8)}"
        )
        try {
            FileOutputStream(target).use { output ->
                input.copyTo(output, DEFAULT_BUFFER_SIZE)
                output.flush()
                try {
                    output.fd.sync()
                } catch (_: IOException) {
                    // Best-effort sync for reboot durability
                }
            }
            if (target.length() <= 0L) {
                throw IOException("Selected video file is empty")
            }
            return target
        } catch (t: Throwable) {
            target.delete()
            throw t
        }
    }

    private fun validateVideoFile(file: File) {
        if (!file.isFile || file.length() <= 0L) {
            throw IOException("Video file is empty")
        }
        val extractor = MediaExtractor()
        try {
            FileInputStream(file).use { fis ->
                extractor.setDataSource(fis.fd)
                var hasVideoTrack = false
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME)
                    if (mime != null && mime.startsWith("video/", ignoreCase = true)) {
                        hasVideoTrack = true
                        break
                    }
                }
                if (!hasVideoTrack) {
                    throw IOException("Selected file does not contain a video track")
                }
            }
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun cleanupStaleCachedFiles(context: Context, keepFile: File?) {
        val dir = deStorageDir(context)
        val keepPath = keepFile?.absolutePath
        val files = dir.listFiles() ?: return
        for (file in files) {
            val name = file.name
            val isStaleVideo = name.startsWith(CACHED_VIDEO_PREFIX) && file.absolutePath != keepPath
            val isStaleTemp = name.startsWith("$VIDEO_PATH_FILE.tmp.")
            if (isStaleVideo || isStaleTemp) {
                if (!file.delete()) {
                    Log.w(TAG, "Could not delete stale cached file: ${file.absolutePath}")
                }
            }
        }
    }

    private fun cleanupLegacyCeStorage(context: Context) {
        val ceContext = DeviceStorage.credentialStorageContextOrNull(context) ?: return
        try {
            val legacyPointer = File(ceContext.filesDir, VIDEO_PATH_FILE)
            if (legacyPointer.exists()) {
                legacyPointer.delete()
            }
            val legacyVideos = ceContext.noBackupFilesDir.listFiles() ?: return
            for (file in legacyVideos) {
                if (file.name.startsWith(CACHED_VIDEO_PREFIX)) {
                    file.delete()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not clean up legacy CE video storage", e)
        }
    }

    private fun writeSourceAtomically(context: Context, source: String) {
        val dir = deStorageDir(context)
        dir.mkdirs()
        val target = File(dir, VIDEO_PATH_FILE)
        val temp = File(dir, "$VIDEO_PATH_FILE.tmp.${UUID.randomUUID()}")
        try {
            FileOutputStream(temp).use { fos ->
                fos.write(source.toByteArray(Charsets.UTF_8))
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: IOException) {
                    // Best-effort sync for reboot durability
                }
            }
            if (!temp.renameTo(target)) {
                FileOutputStream(target).use { fos ->
                    fos.write(source.toByteArray(Charsets.UTF_8))
                    fos.flush()
                }
                temp.delete()
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    private fun readPointerFile(file: File): String? {
        if (!file.isFile || !file.canRead()) return null
        return try {
            file.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read video path file: ${file.absolutePath}", e)
            null
        }
    }

    private fun deStorageDir(context: Context): File =
        DeviceStorage.storageContext(context).noBackupFilesDir

    private fun dePointerFile(context: Context): File =
        File(deStorageDir(context), VIDEO_PATH_FILE)

    private fun postResult(callback: (Throwable?) -> Unit, error: Throwable?) {
        mainHandler.post { callback(error) }
    }
}
