package moe.cyunrei.videolivewallpaper.service

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import moe.cyunrei.videolivewallpaper.utils.VideoSourceStore
import moe.cyunrei.videolivewallpaper.utils.WallpaperSettings
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class VideoLiveWallpaperService : WallpaperService() {

    internal inner class VideoEngine : Engine() {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

        private val audioManager by lazy {
            getSystemService(Context.AUDIO_SERVICE) as AudioManager
        }
        private val powerManager by lazy {
            getSystemService(Context.POWER_SERVICE) as PowerManager
        }

        private val audioAttributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        private var audioFocusRequest: AudioFocusRequest? = null
        private var hasAudioFocus = false

        private var mediaPlayer: MediaPlayer? = null
        private var attachedSurface: Surface? = null
        private var broadcastReceiver: BroadcastReceiver? = null
        private var currentVideoPath: String? = null

        private var isPrepared = false
        private var isLoading = false
        private var isEngineDestroyed = false
        private var isSurfaceReady = false
        private var visibleNow = false
        private var sawVisibilityChange = false
        private var isCompleted = false
        private var isBatterySaverOn = false

        // Set on screen-off so an immediate surface destruction before async
        // seekTo(0) finishes cannot capture the stale pre-rewind position.
        private var pendingRewind = false

        // Preserved across player releases so a surface destroyed by another
        // app does not force the video back to the start. Screen-off clears
        // this state explicitly in rewindToFirstFrame().
        private var resumePositionMs = 0
        private var resumeCompleted = false

        private var retryCount = 0
        private var loadGeneration = 0

        private val retryRunnable = Runnable {
            if (!isEngineDestroyed && isSurfaceReady && isSurfaceValid()) {
                initPlayer()
            }
        }

        private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    abandonAudioFocus()
                    updatePlayerVolume(allowRequestFocus = false)
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    hasAudioFocus = false
                    updatePlayerVolume(allowRequestFocus = false)
                }

                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    updatePlayerVolume(allowRequestFocus = false)
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            visibleNow = isVisible
            isBatterySaverOn = try {
                powerManager.isPowerSaveMode
            } catch (_: Exception) {
                false
            }

            val intentFilter = IntentFilter().apply {
                addAction(ACTION_SETTINGS_CHANGED)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_USER_UNLOCKED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }

            broadcastReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (isEngineDestroyed) return
                    when (intent.action) {
                        ACTION_SETTINGS_CHANGED -> applySettings()
                        Intent.ACTION_SCREEN_OFF -> {
                            // Rewind while the screen is off so the first frame
                            // is ready as soon as the wallpaper is shown again.
                            pausePlayback()
                            rewindToFirstFrame()
                        }

                        Intent.ACTION_SCREEN_ON,
                        Intent.ACTION_USER_PRESENT -> onScreenWakeOrUnlock()

                        Intent.ACTION_USER_UNLOCKED -> onUserUnlocked()

                        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                            isBatterySaverOn = try {
                                powerManager.isPowerSaveMode
                            } catch (_: Exception) {
                                false
                            }
                            if (isBatterySaverPaused()) {
                                pausePlayback()
                            } else if (shouldPlayNow()) {
                                ensurePlaybackActive()
                            }
                        }
                    }
                }
            }.also { receiver ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(receiver, intentFilter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    registerReceiver(receiver, intentFilter)
                }
            }
        }

        private fun isEngineVisible(): Boolean = if (sawVisibilityChange) visibleNow else isVisible

        private fun isScreenInteractive(): Boolean = try {
            powerManager.isInteractive
        } catch (_: Exception) {
            true
        }

        private fun isBatterySaverPaused(): Boolean = !isPreview && isBatterySaverOn

        private fun shouldPlayNow(): Boolean =
            isEngineVisible() && (isPreview || isScreenInteractive()) && !isBatterySaverPaused()

        private fun isSurfaceValid(): Boolean = surfaceHolder.surface?.isValid == true

        /**
         * Reads the configured video source and validates it on a background
         * thread to avoid StrictMode disk-read violations.
         */
        private fun readValidVideoPathAsync(onResult: (String?) -> Unit) {
            if (isEngineDestroyed) return
            val generation = ++loadGeneration
            isLoading = true
            try {
                ioExecutor.execute {
                    val path = VideoSourceStore.readSource(this@VideoLiveWallpaperService)

                    val validPath = path?.takeIf { candidate ->
                        isSourceReadable(candidate).also { valid ->
                            if (!valid) {
                                Log.w(TAG, "Video source missing or unreadable: $candidate")
                            }
                        }
                    }

                    mainHandler.post {
                        if (!isEngineDestroyed && generation == loadGeneration) {
                            isLoading = false
                            onResult(validPath)
                        }
                    }
                }
            } catch (e: RejectedExecutionException) {
                isLoading = false
                Log.w(TAG, "Skipped async source read after engine shutdown", e)
            }
        }

        /**
         * Content URIs and remote streams are left for MediaPlayer to open.
         * Local files must exist, be non-empty, and be readable by this process.
         */
        private fun isSourceReadable(source: String): Boolean {
            if (source.startsWith("/")) {
                return File(source).let { it.isFile && it.canRead() && it.length() > 0L }
            }
            val uri = Uri.parse(source)
            return when (uri.scheme?.lowercase(Locale.ROOT)) {
                "http", "https", "rtsp" -> true
                "content" -> true
                "file" -> {
                    val path = uri.path
                    path != null && File(path).let { it.isFile && it.canRead() && it.length() > 0L }
                }

                null -> File(source).let { it.isFile && it.canRead() && it.length() > 0L }
                else -> false
            }
        }

        /**
         * Chooses the right MediaPlayer data source for the saved source.
         * Local files are opened via FileDescriptor so MediaPlayer does not
         * struggle with special characters or DE storage paths across Binder.
         */
        private fun setPlayerDataSource(player: MediaPlayer, source: String) {
            if (source.startsWith("/")) {
                FileInputStream(source).use { fis ->
                    player.setDataSource(fis.fd)
                }
                return
            }

            val uri = Uri.parse(source)
            when (uri.scheme?.lowercase(Locale.ROOT)) {
                "content" -> player.setDataSource(this@VideoLiveWallpaperService, uri)
                "file" -> {
                    val path = uri.path ?: throw IOException("Invalid file URI")
                    FileInputStream(path).use { fis ->
                        player.setDataSource(fis.fd)
                    }
                }

                else -> player.setDataSource(source)
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            isSurfaceReady = true
            retryCount = 0
            initPlayer()
        }

        override fun onSurfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int
        ) {
            super.onSurfaceChanged(holder, format, width, height)
            isSurfaceReady = true
            val surface = holder.surface
            if (surface == null || !surface.isValid) return

            val player = mediaPlayer
            if (player == null) {
                if (!isLoading) {
                    retryCount = 0
                    initPlayer()
                }
                return
            }

            if (surface !== attachedSurface) {
                try {
                    player.setSurface(surface)
                    attachedSurface = surface
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to update surface on size change; reinitializing", e)
                    releasePlayer(captureState = true)
                    retryCount = 0
                    initPlayer()
                }
            }
        }

        private fun initPlayer() {
            if (isEngineDestroyed) return
            mainHandler.removeCallbacks(retryRunnable)
            releasePlayer(captureState = true)

            readValidVideoPathAsync { validPath ->
                if (isEngineDestroyed) return@readValidVideoPathAsync

                if (validPath == null) {
                    currentVideoPath = null
                    clearResumeState()
                    return@readValidVideoPathAsync
                }

                if (validPath != currentVideoPath) {
                    // A different source always starts from the beginning.
                    currentVideoPath = validPath
                    clearResumeState()
                    pendingRewind = false
                }

                val surface = surfaceHolder.surface
                if (!isSurfaceReady || surface == null || !surface.isValid) {
                    return@readValidVideoPathAsync
                }

                val player = MediaPlayer()
                mediaPlayer = player

                try {
                    player.setAudioAttributes(audioAttributes)
                    // Order matters: setDataSource must precede setVideoScalingMode and prepareAsync
                    setPlayerDataSource(player, validPath)
                    player.setSurface(surface)
                    attachedSurface = surface
                    player.setVideoScalingMode(
                        MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                    )
                    applyPlayerSettings(player, allowRequestFocus = false)

                    player.setOnPreparedListener { prepared ->
                        if (prepared === mediaPlayer && !isEngineDestroyed) {
                            isPrepared = true
                            retryCount = 0
                            applyPlayerSettings(prepared, allowRequestFocus = false)
                            val restoredSeek = restorePlaybackState(prepared)
                            if (shouldPlayNow() && !isCompleted) {
                                startPlayback()
                            } else if (!restoredSeek) {
                                // Render frame 0 so paused or battery-saver states
                                // never show a solid black wallpaper.
                                seekPlayer(prepared, 0, exact = false)
                            }
                        }
                    }

                    player.setOnCompletionListener { completed ->
                        if (completed === mediaPlayer && !isEngineDestroyed) {
                            if (WallpaperSettings.isLoopingEnabled(this@VideoLiveWallpaperService)) {
                                // Some MediaPlayer implementations still deliver
                                // OnCompletion even when isLooping is true.
                                if (shouldPlayNow()) {
                                    try {
                                        completed.seekTo(0)
                                        completed.start()
                                    } catch (e: IllegalStateException) {
                                        Log.e(TAG, "Failed to restart looping playback", e)
                                        releasePlayer(captureState = false)
                                        clearResumeState()
                                        scheduleRetry()
                                    }
                                }
                            } else {
                                isCompleted = true
                                abandonAudioFocus()
                            }
                        }
                    }

                    player.setOnErrorListener { failed, what, extra ->
                        if (failed === mediaPlayer && !isEngineDestroyed) {
                            Log.e(TAG, "MediaPlayer error (what=$what, extra=$extra)")
                            releasePlayer(captureState = false)
                            clearResumeState()
                            scheduleRetry()
                        }
                        true
                    }

                    player.prepareAsync()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initialize MediaPlayer for path: $validPath", e)
                    releasePlayer(captureState = false)
                    clearResumeState()
                    scheduleRetry()
                }
            }
        }

        private fun scheduleRetry() {
            if (isEngineDestroyed || !isSurfaceReady || !isSurfaceValid()) return
            if (sawVisibilityChange && !visibleNow && !isScreenInteractive()) {
                // Avoid burning retries while screen is off and wallpaper is hidden;
                // the next visibility or screen-on event will reinitialize immediately.
                return
            }
            if (retryCount >= RETRY_DELAYS_MS.size) {
                Log.w(TAG, "Exhausted automatic retries; will retry on next visibility/wake")
                return
            }
            val delayMs = RETRY_DELAYS_MS[retryCount++]
            Log.w(TAG, "Retrying player initialization ($retryCount/${RETRY_DELAYS_MS.size}) in ${delayMs}ms")
            mainHandler.removeCallbacks(retryRunnable)
            mainHandler.postDelayed(retryRunnable, delayMs)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            visibleNow = visible
            sawVisibilityChange = true

            if (visible) {
                if (isBatterySaverPaused()) {
                    // Ensure at least a paused frame is loaded if the player was released/failed.
                    if (mediaPlayer == null && !isLoading && isSurfaceReady && isSurfaceValid()) {
                        retryCount = 0
                        initPlayer()
                    }
                } else if (isPreview || isScreenInteractive()) {
                    ensurePlaybackActive()
                }
            } else {
                pausePlayback()
                // Fallback for devices that do not deliver ACTION_SCREEN_OFF
                // before hiding the wallpaper.
                if (!isScreenInteractive()) {
                    rewindToFirstFrame()
                }
            }
        }

        private fun onScreenWakeOrUnlock() {
            if (!isEngineVisible()) return
            if (isBatterySaverPaused()) {
                if (mediaPlayer == null && !isLoading && isSurfaceReady && isSurfaceValid()) {
                    retryCount = 0
                    initPlayer()
                }
                return
            }
            ensurePlaybackActive()
        }

        private fun onUserUnlocked() {
            // After upgrading from a CE-storage version, unlocking the device
            // allows legacy video/settings migration to DE storage.
            if (mediaPlayer == null && !isLoading && isSurfaceReady && isSurfaceValid()) {
                retryCount = 0
                initPlayer()
            } else {
                applySettings()
            }
        }

        private fun ensurePlaybackActive() {
            if (isEngineDestroyed) return
            val player = mediaPlayer
            if (player == null) {
                if (!isLoading && isSurfaceReady && isSurfaceValid()) {
                    retryCount = 0
                    initPlayer()
                }
                return
            }
            if (isPrepared) {
                startPlayback()
            }
        }

        /**
         * Moves playback back to the first frame. Called as soon as the screen
         * turns off so waking the device starts from the beginning.
         */
        private fun rewindToFirstFrame() {
            pendingRewind = true
            clearResumeState()

            val player = mediaPlayer ?: return
            if (!isPrepared) return

            isCompleted = false
            seekPlayer(player, 0, exact = false)
        }

        /**
         * Remembers where playback was before the player is released, so a
         * player recreated after the surface was destroyed (for example while
         * another app is open) continues instead of restarting.
         */
        private fun capturePlaybackState() {
            if (pendingRewind) {
                clearResumeState()
                return
            }
            val player = mediaPlayer ?: return
            if (!isPrepared) return

            resumeCompleted = isCompleted
            resumePositionMs = if (isCompleted) {
                0
            } else {
                try {
                    player.currentPosition.coerceAtLeast(0)
                } catch (e: IllegalStateException) {
                    Log.e(TAG, "Failed to read playback position", e)
                    0
                }
            }
        }

        private fun clearResumeState() {
            resumePositionMs = 0
            resumeCompleted = false
        }

        /**
         * Restores a preserved position after a player has been prepared.
         * Returns true if a seek was issued to render a frame.
         */
        private fun restorePlaybackState(player: MediaPlayer): Boolean {
            if (pendingRewind) {
                clearResumeState()
                return false
            }

            if (resumeCompleted && !player.isLooping) {
                // The video already finished: show its last frame and stay put.
                isCompleted = true
                val duration = try {
                    player.duration
                } catch (_: IllegalStateException) {
                    -1
                }
                if (duration > 0) {
                    seekPlayer(player, (duration - 1).coerceAtLeast(0), exact = true)
                    return true
                }
                return false
            }

            if (resumePositionMs > 0) {
                seekPlayer(player, resumePositionMs, exact = false)
                return true
            }

            return false
        }

        private fun seekPlayer(player: MediaPlayer, positionMs: Int, exact: Boolean) {
            val targetMs = positionMs.coerceAtLeast(0)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val mode = if (exact) {
                        MediaPlayer.SEEK_CLOSEST
                    } else {
                        MediaPlayer.SEEK_CLOSEST_SYNC
                    }
                    player.seekTo(targetMs.toLong(), mode)
                } else {
                    player.seekTo(targetMs)
                }
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Failed to seek MediaPlayer to ${targetMs}ms", e)
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            isSurfaceReady = false
            loadGeneration++
            isLoading = false
            mainHandler.removeCallbacks(retryRunnable)
            releasePlayer(captureState = true)
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            isEngineDestroyed = true
            isSurfaceReady = false
            loadGeneration++
            isLoading = false
            mainHandler.removeCallbacksAndMessages(null)
            ioExecutor.shutdownNow()
            releasePlayer(captureState = false)
            broadcastReceiver?.let {
                try {
                    unregisterReceiver(it)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Receiver was already unregistered", e)
                }
            }
            broadcastReceiver = null
            super.onDestroy()
        }

        private fun applySettings() {
            if (isEngineDestroyed) return
            readValidVideoPathAsync { newPath ->
                if (isEngineDestroyed) return@readValidVideoPathAsync

                if (newPath == null) {
                    releasePlayer(captureState = false)
                    currentVideoPath = null
                    clearResumeState()
                    return@readValidVideoPathAsync
                }

                val player = mediaPlayer
                // A player reload may have released the current instance while
                // this read was in flight; restart it instead of doing nothing.
                if (newPath != currentVideoPath || player == null) {
                    if (isSurfaceReady && isSurfaceValid()) {
                        retryCount = 0
                        initPlayer()
                    } else {
                        currentVideoPath = null
                        clearResumeState()
                    }
                    return@readValidVideoPathAsync
                }

                if (!isPrepared) return@readValidVideoPathAsync

                applyPlayerSettings(player, allowRequestFocus = shouldPlayNow() && !isCompleted)
                if (shouldPlayNow()) {
                    startPlayback()
                }
            }
        }

        private fun applyPlayerSettings(player: MediaPlayer, allowRequestFocus: Boolean) {
            val looping = WallpaperSettings.isLoopingEnabled(this@VideoLiveWallpaperService)
            try {
                player.isLooping = looping
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Failed to set looping state", e)
            }
            updatePlayerVolume(player, allowRequestFocus = allowRequestFocus)
        }

        private fun updatePlayerVolume(
            player: MediaPlayer? = mediaPlayer,
            allowRequestFocus: Boolean = false
        ) {
            val activePlayer = player ?: return
            val soundEnabled = WallpaperSettings.isSoundEnabled(this@VideoLiveWallpaperService)

            val shouldUnmute = if (soundEnabled && isEngineVisible() && !isCompleted) {
                hasAudioFocus || (allowRequestFocus && requestAudioFocus())
            } else {
                if (!soundEnabled) abandonAudioFocus()
                false
            }

            val volume = if (shouldUnmute) 1.0f else 0.0f
            try {
                activePlayer.setVolume(volume, volume)
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Failed to update player volume", e)
            }
        }

        private fun requestAudioFocus(): Boolean {
            if (hasAudioFocus) return true

            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(audioAttributes)
                    .setOnAudioFocusChangeListener(audioFocusChangeListener, mainHandler)
                    .build()
                    .also { audioFocusRequest = it }
                audioManager.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    audioFocusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }

            hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            return hasAudioFocus
        }

        private fun abandonAudioFocus() {
            if (!hasAudioFocus) return
            hasAudioFocus = false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(audioFocusChangeListener)
            }
        }

        private fun startPlayback() {
            val player = mediaPlayer ?: return
            if (!isPrepared) return

            if (isCompleted) {
                val looping = try {
                    player.isLooping
                } catch (_: IllegalStateException) {
                    false
                }
                if (!looping) return
                isCompleted = false
                seekPlayer(player, 0, exact = false)
            }

            updatePlayerVolume(player, allowRequestFocus = true)
            pendingRewind = false

            try {
                if (!player.isPlaying) {
                    player.start()
                }
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Failed to start MediaPlayer; scheduling recovery", e)
                releasePlayer(captureState = false)
                clearResumeState()
                scheduleRetry()
            }
        }

        private fun pausePlayback() {
            abandonAudioFocus()
            val player = mediaPlayer ?: return
            if (!isPrepared) return
            try {
                if (player.isPlaying) {
                    player.pause()
                }
            } catch (e: IllegalStateException) {
                Log.e(TAG, "Failed to pause MediaPlayer", e)
            }
        }

        private fun releasePlayer(captureState: Boolean) {
            if (captureState) {
                capturePlaybackState()
            }
            abandonAudioFocus()
            isPrepared = false
            isCompleted = false
            attachedSurface = null
            val player = mediaPlayer
            mediaPlayer = null
            if (player != null) {
                runCatching { player.setOnPreparedListener(null) }
                runCatching { player.setOnCompletionListener(null) }
                runCatching { player.setOnErrorListener(null) }
                runCatching { player.setOnInfoListener(null) }
                runCatching { player.setSurface(null) }
                runCatching { player.reset() }
                try {
                    player.release()
                } catch (e: Exception) {
                    Log.e(TAG, "Exception while releasing MediaPlayer", e)
                }
            }
        }
    }

    override fun onCreateEngine(): Engine {
        return VideoEngine()
    }

    companion object {
        private const val TAG = "VideoLiveWallpaperSvc"
        private const val ACTION_SETTINGS_CHANGED =
            "moe.cyunrei.videolivewallpaper.SETTINGS_CHANGED"

        private val RETRY_DELAYS_MS = longArrayOf(500L, 1500L, 3000L, 5000L, 10000L, 15000L)

        fun notifySettingsChanged(context: Context) {
            val appContext = context.applicationContext ?: context
            Intent(ACTION_SETTINGS_CHANGED).apply {
                setPackage(appContext.packageName)
            }.also { appContext.sendBroadcast(it) }
        }

        fun setToWallPaper(context: Context) {
            val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                putExtra(
                    WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    ComponentName(context, VideoLiveWallpaperService::class.java)
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Direct live wallpaper picker failed; falling back to chooser", e)
                try {
                    context.startActivity(
                        Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (ex: Exception) {
                    Log.e(TAG, "Failed to launch live wallpaper chooser", ex)
                }
            }
        }
    }
}
