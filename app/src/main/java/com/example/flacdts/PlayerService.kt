package com.example.flacdts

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
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * Owns the libVLC player so audio keeps going with the screen off or the app
 * in the background. The activity binds to it to drive the UI.
 */
class PlayerService : Service() {

    inner class LocalBinder : Binder() {
        val service: PlayerService get() = this@PlayerService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var libVlc: LibVLC
    private lateinit var player: MediaPlayer
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var currentFd: ParcelFileDescriptor? = null
    private var resumeOnFocusGain = false
    private var isForeground = false
    private var ended = false

    val playlist = mutableListOf<Track>()
    var currentIndex = -1
        private set
    var lastError: String? = null
        private set

    /** Called on the main thread whenever playback state or the playlist changes. */
    var onStateChanged: (() -> Unit)? = null

    val isPlaying: Boolean get() = player.isPlaying
    val positionMs: Long get() = player.time.coerceAtLeast(0)
    val durationMs: Long get() = player.length.coerceAtLeast(0)
    val currentTrack: Track? get() = playlist.getOrNull(currentIndex)

    // ---- lifecycle -------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        libVlc = LibVLC(
            this,
            arrayListOf(
                "--no-video",
                "--no-spdif",          // always decode DTS to PCM; never try passthrough
                "--audio-time-stretch",
                "--file-caching=1500",
            )
        )
        player = MediaPlayer(libVlc)
        player.setEventListener { event ->
            main.post {
                when (event.type) {
                    MediaPlayer.Event.EndReached -> {
                        ended = true
                        if (currentIndex < playlist.lastIndex) playIndex(currentIndex + 1)
                        else { abandonFocus(); refresh() }
                    }
                    MediaPlayer.Event.EncounteredError -> {
                        lastError = "Couldn't play ${currentTrack?.title ?: "file"}"
                        Log.w(TAG, lastError!!)
                        refresh()
                    }
                    MediaPlayer.Event.Playing,
                    MediaPlayer.Event.Paused,
                    MediaPlayer.Event.Stopped,
                    MediaPlayer.Event.LengthChanged -> refresh()
                }
            }
        }

        ContextCompat.registerReceiver(
            this, noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> togglePlayPause()
            ACTION_NEXT -> next()
            ACTION_PREV -> previous()
            ACTION_STOP -> { pause(); stopForegroundCompat(true); stopSelf() }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!isPlaying) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(noisyReceiver) }
        abandonFocus()
        player.setEventListener(null)
        player.stop()
        player.release()
        libVlc.release()
        closeFd()
        super.onDestroy()
    }

    // ---- playlist / transport -------------------------------------------

    fun addTracks(tracks: List<Track>, playFirstAdded: Boolean) {
        if (tracks.isEmpty()) return
        val firstNew = playlist.size
        playlist.addAll(tracks)
        if (playFirstAdded || currentIndex == -1) playIndex(firstNew) else refresh()
    }

    fun removeTrack(index: Int) {
        if (index !in playlist.indices) return
        playlist.removeAt(index)
        when {
            index == currentIndex -> {
                player.stop(); closeFd()
                currentIndex = -1
                if (playlist.isNotEmpty()) playIndex(index.coerceAtMost(playlist.lastIndex))
            }
            index < currentIndex -> currentIndex--
        }
        refresh()
    }

    fun playIndex(index: Int) {
        val track = playlist.getOrNull(index) ?: return
        lastError = null
        currentIndex = index

        val media = try {
            openMedia(track.uri)
        } catch (e: Exception) {
            lastError = "Can't open ${track.title}: ${e.message}"
            Log.w(TAG, lastError, e)
            refresh()
            return
        }
        player.media = media
        media.release() // player holds its own reference
        ended = false
        if (requestFocus()) player.play()
        refresh()
    }

    fun togglePlayPause() {
        when {
            isPlaying -> pause()
            currentIndex == -1 && playlist.isNotEmpty() -> playIndex(0)
            currentIndex != -1 -> {
                // After a track ends libVLC sits in Ended; restart that track.
                if (ended) playIndex(currentIndex)
                else if (requestFocus()) player.play()
            }
        }
    }

    fun pause() {
        if (isPlaying) player.pause()
        resumeOnFocusGain = false
    }

    fun next() {
        if (currentIndex < playlist.lastIndex) playIndex(currentIndex + 1)
    }

    fun previous() {
        if (positionMs > 3000 || currentIndex <= 0) seekTo(0) else playIndex(currentIndex - 1)
    }

    fun seekTo(ms: Long) {
        if (currentIndex != -1) player.setTime(ms)
    }

    private fun openMedia(uri: Uri): Media {
        closeFd()
        return if (uri.scheme == "content") {
            // Hand libVLC a file descriptor so it can read (and seek) SAF / file-manager URIs.
            val pfd = contentResolver.openFileDescriptor(uri, "r")
                ?: error("content provider returned no file")
            currentFd = pfd
            Media(libVlc, pfd.fileDescriptor)
        } else {
            Media(libVlc, uri)
        }
    }

    private fun closeFd() {
        runCatching { currentFd?.close() }
        currentFd = null
    }

    // ---- audio focus ------------------------------------------------------

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        main.post {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (isPlaying) { player.pause(); resumeOnFocusGain = true }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (resumeOnFocusGain) { player.play(); resumeOnFocusGain = false }
                }
            }
        }
    }

    private fun requestFocus(): Boolean {
        val result = if (Build.VERSION.SDK_INT >= 26) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener, main)
                .build().also { focusRequest = it }
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
            )
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusListener)
        }
    }

    /** Pause when headphones are unplugged / Bluetooth disconnects. */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    // ---- notification -----------------------------------------------------

    private fun refresh() {
        updateNotification()
        onStateChanged?.invoke()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun servicePending(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code, Intent(this, PlayerService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val playing = isPlaying
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(currentTrack?.title ?: getString(R.string.app_name))
            .setContentText(if (playing) getString(R.string.playing) else getString(R.string.paused))
            .setContentIntent(open)
            .setDeleteIntent(servicePending(ACTION_STOP, 4))
            .setOnlyAlertOnce(true)
            .setOngoing(playing)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(R.drawable.ic_prev, getString(R.string.previous), servicePending(ACTION_PREV, 1))
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) getString(R.string.pause) else getString(R.string.play),
                servicePending(ACTION_TOGGLE, 2)
            )
            .addAction(R.drawable.ic_next, getString(R.string.next), servicePending(ACTION_NEXT, 3))
            .build()
    }

    private fun updateNotification() {
        if (currentTrack == null) {
            stopForegroundCompat(true)
            return
        }
        val n = buildNotification()
        if (isPlaying) {
            // Keep the service alive while audio is playing.
            try {
                startService(Intent(this, PlayerService::class.java))
                ServiceCompat.startForeground(
                    this, NOTIF_ID, n,
                    if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
                )
                isForeground = true
            } catch (e: Exception) {
                // Android 12+ can refuse a foreground start from the background
                // (e.g. resuming after a phone call); just show the notification.
                Log.w(TAG, "startForeground refused", e)
                runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n) }
            }
        } else {
            // Paused: drop foreground status but leave a swipe-away notification.
            stopForegroundCompat(false)
            runCatching {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
            }
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean) {
        if (isForeground) {
            ServiceCompat.stopForeground(
                this,
                if (removeNotification) ServiceCompat.STOP_FOREGROUND_REMOVE
                else ServiceCompat.STOP_FOREGROUND_DETACH
            )
            isForeground = false
        }
        if (removeNotification) {
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        }
    }

    companion object {
        private const val TAG = "PlayerService"
        private const val CHANNEL_ID = "playback"
        private const val NOTIF_ID = 1
        const val ACTION_TOGGLE = "com.example.flacdts.TOGGLE"
        const val ACTION_NEXT = "com.example.flacdts.NEXT"
        const val ACTION_PREV = "com.example.flacdts.PREV"
        const val ACTION_STOP = "com.example.flacdts.STOP"
    }
}
