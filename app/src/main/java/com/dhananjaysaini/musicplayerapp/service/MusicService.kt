package com.dhananjaysaini.musicplayerapp.service

import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.content.pm.ServiceInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.dhananjaysaini.musicplayerapp.R
import com.dhananjaysaini.musicplayerapp.activities.PlayerActivity
import com.dhananjaysaini.musicplayerapp.constants.Constants
import com.dhananjaysaini.musicplayerapp.database.MusicDatabase
import com.dhananjaysaini.musicplayerapp.model.Music
import com.dhananjaysaini.musicplayerapp.model.FavouriteEntity
import com.dhananjaysaini.musicplayerapp.repository.PlayHistoryRepository
import androidx.lifecycle.MutableLiveData
import android.os.SystemClock
import com.dhananjaysaini.musicplayerapp.utils.FavouriteManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.widget.RemoteViews
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import com.dhananjaysaini.musicplayerapp.model.formatDuration
import com.dhananjaysaini.musicplayerapp.utils.EqualizerManager
import com.dhananjaysaini.musicplayerapp.utils.NotificationWaveformHelper
import com.dhananjaysaini.musicplayerapp.utils.VolumeBoosterManager
import com.dhananjaysaini.musicplayerapp.widget.MusicAppWidgetProvider
import java.io.IOException
import kotlin.math.cos
import kotlin.math.sin

class MusicService : Service() {

    companion object {
        private const val AUTO_CROSSFADE_DURATION_MS = 4000L
        private const val MANUAL_CROSSFADE_DURATION_MS = 1800L
        private const val CROSSFADE_TICK_MS = 40L
        private const val MIN_AUTO_CROSSFADE_TRACK_MS = 9000L
        private const val DUCK_VOLUME = 0.25f

        var mediaPlayer: MediaPlayer? = null
        var playlist: ArrayList<Music> = arrayListOf()
        var position: Int = 0
        var allSongs: List<Music> = emptyList()
        var musicService: MusicService? = null
        var song: Music? = null
        val currentSongLiveData = MutableLiveData<Music?>()
        val isPlayingLiveData = MutableLiveData<Boolean>()

        /**
         * Pauses background music service when simultaneous playback is disabled so
         * in-app audio previews/recordings obey the same audio-focus preference as external apps.
         */
        fun pauseIfSimultaneousDisabled(context: Context) {
            val simultaneous = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
                .getBoolean("simultaneous_playback", false)
            if (!simultaneous && mediaPlayer?.isPlaying == true) {
                try {
                    context.startService(
                        Intent(context, MusicService::class.java).apply {
                            action = Constants.ACTION_PAUSE
                        }
                    )
                } catch (_: Exception) {}
            }
        }

        /**
         * Inserts one or more songs right after the currently playing song without
         * shifting MusicService.position away from the currently playing track.
         */
        fun addSongsToPlayNext(songsToAdd: List<Music>) {
            if (playlist.isEmpty() || songsToAdd.isEmpty()) return

            val currentSongId = song?.id ?: playlist.getOrNull(position)?.id
            val toInsert = songsToAdd.distinctBy { it.id }.filter { it.id != currentSongId }
            if (toInsert.isEmpty()) return

            val insertIds = toInsert.map { it.id }.toSet()
            var removedBeforeCurrent = 0
            val iterator = playlist.listIterator()
            var idx = 0
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.id in insertIds) {
                    iterator.remove()
                    if (idx < position) removedBeforeCurrent++
                }
                idx++
            }

            if (playlist.isNotEmpty()) {
                position = (position - removedBeforeCurrent).coerceIn(0, playlist.size - 1)
                if (currentSongId != null && playlist.getOrNull(position)?.id != currentSongId) {
                    val synced = playlist.indexOfFirst { it.id == currentSongId }
                    if (synced != -1) position = synced
                }
            } else {
                position = 0
            }

            val insertPos = (position + 1).coerceIn(0, playlist.size)
            playlist.addAll(insertPos, toInsert)
        }

        /**
         * Removes all occurrences of [songId] from the active playlist while keeping
         * MusicService.position pointing to the currently playing track (if it wasn't removed).
         */
        fun removeSongFromPlaylistPreservingPosition(songId: String) {
            if (playlist.isEmpty()) return

            val currentSongId = song?.id ?: playlist.getOrNull(position)?.id
            var removedBeforeCurrent = 0
            val iterator = playlist.listIterator()
            var idx = 0
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.id == songId) {
                    iterator.remove()
                    if (idx < position) removedBeforeCurrent++
                }
                idx++
            }

            if (playlist.isEmpty()) {
                position = 0
            } else if (currentSongId != songId) {
                position = (position - removedBeforeCurrent).coerceIn(0, playlist.size - 1)
                if (currentSongId != null && playlist.getOrNull(position)?.id != currentSongId) {
                    val synced = playlist.indexOfFirst { it.id == currentSongId }
                    if (synced != -1) position = synced
                }
            } else {
                position = (position - removedBeforeCurrent).coerceIn(0, playlist.size - 1)
            }
        }
    }

    private lateinit var receiver: BroadcastReceiver
    private var noisyReceiver: BroadcastReceiver? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var hasAudioFocus = false
    private var resumeOnAudioFocusGain = false
    private var isDucked = false
    private var outgoingMediaPlayer: MediaPlayer? = null
    private var crossfadeRunnable: Runnable? = null
    private var isCrossfading = false
    private var autoCrossfadeTriggeredTrackKey: String? = null
    private var isServiceStarted = false
    private var lastNotifProgressUpdateTime = 0L
    private var mediaSession: MediaSessionCompat? = null

    private var sleepTimer: CountDownTimer? = null
    var remainingTime: Long = 0L
    var isTimerRunning: Boolean = false


    private val uiHandler = Handler(Looper.getMainLooper())

    private val progressRunnable = object : Runnable {
        @RequiresApi(Build.VERSION_CODES.P)
        override fun run() {
            var currentPosition = 0
            var duration = 0
            var isPlaying = false
            val activeSong = song ?: playlist.getOrNull(position)

            try {
                val mp = mediaPlayer
                currentPosition = mp?.currentPosition ?: 0
                duration = mp?.duration ?: 0
                isPlaying = mp?.isPlaying == true

                // Broadcast current position regularly
                sendBroadcast(Intent("UPDATE_UI").apply {
                    setPackage(packageName)
                    putExtra("Index", position)
                    putExtra("isPlaying", isPlaying)
                    putExtra("currentMs", currentPosition)
                    putExtra("durationMs", duration)
                    putExtra("title", activeSong?.title)
                    putExtra("artist", activeSong?.artist)
                    putExtra("artUri", activeSong?.artUri)
                })
            } catch (_: Exception) { /* ignore*/ }

            if (isPlaying && isCrossfadeEnabled() && !isCrossfading &&
                playlist.size > 1 && !isRepeatEnabled() && duration >= MIN_AUTO_CROSSFADE_TRACK_MS
            ) {
                val remaining = (duration - currentPosition).toLong()
                val trackKey = "$position:${activeSong?.id}"
                if (remaining in 1..AUTO_CROSSFADE_DURATION_MS && autoCrossfadeTriggeredTrackKey != trackKey) {
                    autoCrossfadeTriggeredTrackKey = trackKey
                    position = (position + 1) % playlist.size
                    val fadeMs = remaining.coerceIn(800L, AUTO_CROSSFADE_DURATION_MS)
                    playAt(position, startForegroundNow = false, crossfadeDurationMs = fadeMs)
                    return
                }
            }

            // schedule next update only if still playing
            if (isPlaying) {
                uiHandler.postDelayed(this, 500) // update every 500ms
            }
        }
    }

    private fun startProgressUpdates() {
        uiHandler.removeCallbacks(progressRunnable)
        uiHandler.post(progressRunnable)
    }

    private fun stopProgressUpdates() {
        uiHandler.removeCallbacks(progressRunnable)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    override fun onCreate() {
        super.onCreate()

        musicService = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        FavouriteManager.init(applicationContext)

        createNotificationChannel()
        initMediaSession()
        registerReceiver()
        registerNoisyReceiver()
        registerAudioDeviceCallback()
        registerScreenStateReceiver()

        if (mediaPlayer == null) mediaPlayer = MediaPlayer()
        mediaPlayer?.setAudioAttributes(buildMusicAudioAttributes())
        mediaPlayer?.setOnCompletionListener { handleCompletion() }

    }

    private fun initMediaSession() {
        try {
            mediaSession = MediaSessionCompat(this, "MusicPlayerServiceSession").apply {
                setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS)
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onPlay() {
                        val intent = Intent(this@MusicService, MusicService::class.java).apply {
                            action = Constants.ACTION_PLAY
                        }
                        startService(intent)
                    }

                    override fun onPause() {
                        val intent = Intent(this@MusicService, MusicService::class.java).apply {
                            action = Constants.ACTION_PAUSE
                        }
                        startService(intent)
                    }

                    override fun onSkipToNext() {
                        val intent = Intent(this@MusicService, MusicService::class.java).apply {
                            action = Constants.ACTION_NEXT
                        }
                        startService(intent)
                    }

                    override fun onSkipToPrevious() {
                        val intent = Intent(this@MusicService, MusicService::class.java).apply {
                            action = Constants.ACTION_PREVIOUS
                        }
                        startService(intent)
                    }

                    override fun onSeekTo(pos: Long) {
                        val intent = Intent(this@MusicService, MusicService::class.java).apply {
                            action = Constants.ACTION_SEEK_TO
                            putExtra("seekToMs", pos.toInt())
                        }
                        startService(intent)
                    }

                    override fun onStop() {
                        val intent = Intent(this@MusicService, MusicService::class.java).apply {
                            action = Constants.ACTION_CLOSE_NOTIFICATION
                        }
                        startService(intent)
                    }

                    override fun onCustomAction(action: String?, extras: Bundle?) {
                        if (action == Constants.ACTION_FAVORITE) {
                            toggleFavoriteCurrentSong()
                        }
                    }
                })
                isActive = true
            }
        } catch (e: Exception) {
            Log.e("MusicService", "Error initializing MediaSession: ${e.message}")
        }
    }

    private fun updateMediaSessionState(
        isPlaying: Boolean,
        currentMs: Long,
        durationMs: Long,
        song: Music?,
        artwork: Bitmap?
    ) {
        val session = mediaSession ?: return
        try {
            val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
            val isFav = song != null && FavouriteManager.isFavourite(song)
            val favAction = PlaybackStateCompat.CustomAction.Builder(
                Constants.ACTION_FAVORITE,
                "Favorite",
                if (isFav) R.drawable.ic_notif_heart_filled else R.drawable.ic_notif_heart_empty
            ).build()

            val playbackState = PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                    PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or
                    PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackStateCompat.ACTION_SEEK_TO or
                    PlaybackStateCompat.ACTION_STOP
                )
                .addCustomAction(favAction)
                .setState(state, currentMs, if (isPlaying) 1.0f else 0.0f, SystemClock.elapsedRealtime())
                .build()
            session.setPlaybackState(playbackState)

            if (song != null) {
                val metadataBuilder = MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song.title)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song.artist)
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song.album)
                    .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
                    .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, song.title)
                    .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, song.artist)
                    .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_DESCRIPTION, song.album)
                if (artwork != null) {
                    metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
                    metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, artwork)
                    metadataBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, artwork)
                }
                session.setMetadata(metadataBuilder.build())
            }
        } catch (e: Exception) {
            Log.e("MusicService", "Error updating MediaSession: ${e.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        if (playlist.isEmpty()) {
            return START_NOT_STICKY
        }

        if (song == null && position in playlist.indices) {
            song = playlist[position]
        }

        val startedAsForeground = intent?.getBooleanExtra("startedAsForeground", false) == true
        if (startedAsForeground && !isNotificationsEnabled() && !isServiceStarted) {
            createNotificationChannel()
            startForegroundServiceCompat(buildNotification(mediaPlayer?.isPlaying == true))
            isServiceStarted = true
            hidePlaybackNotification()
        }

        when (intent?.action) {
            Constants.ACTION_TOGGLE_PLAY -> {
                if (isPlaybackActive()) {
                    pausePlayback(abandonFocus = true)
                } else {
                    resumeOrStartPlayback(startForegroundNow = false)
                }
            }
        }
        createNotificationChannel()

        when (intent?.action) {
            // New list coming from Activity
            Constants.ACTION_PLAY_NEW_LIST -> {

                @Suppress("UNCHECKED_CAST")
                val list = intent.getSerializableExtra("musicList") as? ArrayList<Music>
                    ?: playlist // fallback
                val pos = intent.getIntExtra("songPosition", 0)
                if (list.isNotEmpty()) {
                    val fadeMs = if (isCrossfadeEnabled() && isPlayerPlayingSafely(mediaPlayer)) MANUAL_CROSSFADE_DURATION_MS else 0L
                    playlist = list
                    position = pos.coerceIn(0, playlist.lastIndex)
                    playAt(position, startForegroundNow = true, crossfadeDurationMs = fadeMs)
                } else {
                    Log.d("MusicService", "Received empty playlist in ACTION_PLAY_NEW_LIST")
                }
            }

            Constants.ACTION_PLAY -> {
                resumeOrStartPlayback(startForegroundNow = false, recordHistoryOnResume = true)
            }

            Constants.ACTION_PLAY_BOTTOM_SHEET -> {

                val clickedSong = intent.getSerializableExtra("song") as? Music

                if (clickedSong != null) {

                    val index = playlist.indexOfFirst { it.id == clickedSong.id }

                    if (index != -1) {

                        position = index

                    } else {

                        playlist.clear()
                        playlist.add(clickedSong)
                        position = 0
                    }
                } else {
                    position = intent.getIntExtra(Constants.EXTRA_INDEX, position)
                        .coerceIn(0, (playlist.lastIndex).coerceAtLeast(0))
                }

                val fadeMs = if (isCrossfadeEnabled() && isPlayerPlayingSafely(mediaPlayer)) MANUAL_CROSSFADE_DURATION_MS else 0L
                playAt(position, startForegroundNow = false, crossfadeDurationMs = fadeMs)
            }

            Constants.ACTION_PAUSE -> {
                pausePlayback(abandonFocus = true)
            }

            Constants.ACTION_NEXT -> {
                if (playlist.isNotEmpty()) {
                    val fadeMs = if (isCrossfadeEnabled() && isPlayerPlayingSafely(mediaPlayer)) MANUAL_CROSSFADE_DURATION_MS else 0L
                    position = (position + 1) % playlist.size
                    playAt(position, startForegroundNow = false, crossfadeDurationMs = fadeMs)
                }
            }

            Constants.ACTION_PREVIOUS -> {
                if (playlist.isNotEmpty()) {
                    val fadeMs = if (isCrossfadeEnabled() && isPlayerPlayingSafely(mediaPlayer)) MANUAL_CROSSFADE_DURATION_MS else 0L
                    position = if (position == 0) playlist.lastIndex else position - 1
                    playAt(position, startForegroundNow = false, crossfadeDurationMs = fadeMs)
                }
            }

            // Jump to a specific index (used when user taps a song)
            Constants.ACTION_PLAY_AT -> {
                val target = intent.getIntExtra("songPosition", position)
                if (playlist.isNotEmpty()) {
                    val fadeMs = if (isCrossfadeEnabled() && isPlayerPlayingSafely(mediaPlayer)) MANUAL_CROSSFADE_DURATION_MS else 0L
                    position = target.coerceIn(0, playlist.lastIndex)
                    playAt(position, startForegroundNow = false, crossfadeDurationMs = fadeMs)
                }
            }

            // Seek bar change from Activity
            Constants.ACTION_SEEK_TO -> {
                val ms = intent.getIntExtra("seekToMs", 0)
                if (ms >= 0) {
                    mediaPlayer?.seekTo(ms)
                    notifyUIAndUpdateNotification() // update time/icon if needed
                }
            }

            Constants.ACTION_REWIND_10 -> {
                val current = mediaPlayer?.currentPosition ?: 0
                val target = (current - 10000).coerceAtLeast(0)
                mediaPlayer?.seekTo(target)
                notifyUIAndUpdateNotification()
            }

            Constants.ACTION_FORWARD_10 -> {
                val current = mediaPlayer?.currentPosition ?: 0
                val total = mediaPlayer?.duration ?: 0
                val target = (current + 10000).coerceAtMost(total)
                mediaPlayer?.seekTo(target)
                notifyUIAndUpdateNotification()
            }

            Constants.ACTION_CLOSE_NOTIFICATION -> {
                finishCrossfadeImmediately()
                resumeOnAudioFocusGain = false
                abandonMusicAudioFocus()
                try {
                    if (mediaPlayer?.isPlaying == true) {
                        mediaPlayer?.stop()
                    }
                    mediaPlayer?.release()
                    mediaPlayer = null
                } catch (_: Exception) {}
                song = null
                currentSongLiveData.postValue(null)
                isPlayingLiveData.postValue(false)
                stopProgressUpdates()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(Constants.NOTIFICATION_ID)
                isServiceStarted = false
                sendBroadcast(Intent("HIDE_MINI_PLAYER").setPackage(packageName))
                try {
                    val prefs = getSharedPreferences("widget_playback_state", Context.MODE_PRIVATE)
                    prefs.edit().putBoolean("isPlaying", false).apply()
                    MusicAppWidgetProvider.updateAllWidgets(this)
                } catch (_: Exception) {}
                stopSelf()
            }

            // Refresh notification / lock screen visibility state externally
            Constants.ACTION_REFRESH_NOTIFICATION -> {
                val playing = mediaPlayer?.isPlaying == true
                if (isNotificationsEnabled() && song != null) {
                    val notif = buildNotification(playing)
                    if (playing && !isServiceStarted) {
                        startForegroundServiceCompat(notif)
                        isServiceStarted = true
                    } else {
                        updateNotification(playing)
                    }
                } else {
                    syncMediaSessionOnly(playing)
                    hidePlaybackNotification()
                }
            }

            Constants.ACTION_REFRESH_PLAYBACK_PREFS -> {
                syncPlaybackPreferencesWithService()
            }

            Constants.ACTION_FAVORITE -> {
                toggleFavoriteCurrentSong()
            }

            Constants.ACTION_PLAY_NEXT -> {

                val song = intent.getSerializableExtra(Constants.EXTRA_SONG) as Music

                addToPlayNext(song)
            }

            Constants.ACTION_ADD_TO_QUEUE -> {

                val song = intent.getSerializableExtra(Constants.EXTRA_SONG) as Music

                addToQueue(song)
            }
        }

        when (intent?.action) {

            Constants.ACTION_START_TIMER -> {
                val time = intent.getLongExtra(Constants.EXTRA_TIMER_TIME, 0L)
                if (time > 0) startSleepTimer(time)
            }

            Constants.ACTION_CANCEL_TIMER -> {
                cancelSleepTimer()
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        finishCrossfadeImmediately()
        resumeOnAudioFocusGain = false
        abandonMusicAudioFocus()
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
            mediaSession = null
        } catch (_: Exception) {}
        try {
            val prefs = getSharedPreferences("widget_playback_state", Context.MODE_PRIVATE)
            prefs.edit().putBoolean("isPlaying", false).apply()
            MusicAppWidgetProvider.updateAllWidgets(this)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) { /* ignore */
        }
        try {
            noisyReceiver?.let { unregisterReceiver(it) }
            noisyReceiver = null
        } catch (_: Exception) { /* ignore */
        }
        try {
            audioDeviceCallback?.let { audioManager?.unregisterAudioDeviceCallback(it) }
            audioDeviceCallback = null
        } catch (_: Exception) { /* ignore */
        }
        try {
            screenStateReceiver?.let { unregisterReceiver(it) }
            screenStateReceiver = null
        } catch (_: Exception) { /* ignore */
        }
        EqualizerManager.releaseShared()
        VolumeBoosterManager.release()
        mediaPlayer?.release()
        mediaPlayer = null
        song = null
        currentSongLiveData.postValue(null)
        isPlayingLiveData.postValue(false)
        isServiceStarted = false
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        finishCrossfadeImmediately()
        resumeOnAudioFocusGain = false
        abandonMusicAudioFocus()
        try {
            if (mediaPlayer?.isPlaying == true) {
                mediaPlayer?.stop()
            }
            mediaPlayer?.release()
            mediaPlayer = null
        } catch (_: Exception) {}

        song = null
        currentSongLiveData.postValue(null)
        isPlayingLiveData.postValue(false)
        isServiceStarted = false
        stopProgressUpdates()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(Constants.NOTIFICATION_ID)
        } catch (_: Exception) {}

        try {
            val prefs = getSharedPreferences("widget_playback_state", Context.MODE_PRIVATE)
            prefs.edit().putBoolean("isPlaying", false).apply()
            MusicAppWidgetProvider.updateAllWidgets(this)
        } catch (_: Exception) {}

        sendBroadcast(Intent("HIDE_MINI_PLAYER").setPackage(packageName))
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------ Core playback ------------------

    private fun startForegroundServiceCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                Constants.NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                }
            )
        } else {
            startForeground(Constants.NOTIFICATION_ID, notification)
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    fun playAt(index: Int, startForegroundNow: Boolean, crossfadeDurationMs: Long = 0L) {
        if (playlist.isEmpty()) return
        position = index.coerceIn(0, playlist.lastIndex)
        val track = playlist[position]
        song = track
        autoCrossfadeTriggeredTrackKey = null

        currentSongLiveData.postValue(track)

        val focusGranted = ensureAudioFocusForPlayback()
        if (!focusGranted) {
            resumeOnAudioFocusGain = true
        }

        val previousPlayer = mediaPlayer
        val shouldCrossfade = focusGranted &&
                crossfadeDurationMs > 0L &&
                isCrossfadeEnabled() &&
                isPlayerPlayingSafely(previousPlayer)

        syncPlaybackNotificationState(isPlaying = focusGranted)

        try {
            if (shouldCrossfade && previousPlayer != null) {
                cleanupOutgoingPlayer()
                try {
                    previousPlayer.setOnCompletionListener(null)
                } catch (_: Exception) {}
                outgoingMediaPlayer = previousPlayer

                val incomingPlayer = MediaPlayer().apply {
                    setAudioAttributes(buildMusicAudioAttributes())
                    setDataSource(applicationContext, Uri.parse(track.path))
                    prepare()
                    setOnCompletionListener { handleCompletion() }
                    isLooping = false
                    setVolume(0f, 0f)
                }
                mediaPlayer = incomingPlayer
                incomingPlayer.start()

                VolumeBoosterManager.init(this)
                VolumeBoosterManager.attachSession(incomingPlayer.audioSessionId)
                EqualizerManager.reattachIfInitialized(incomingPlayer.audioSessionId)

                startCrossfadeTransition(previousPlayer, incomingPlayer, crossfadeDurationMs)
            } else {
                finishCrossfadeImmediately()
                val mp = mediaPlayer ?: MediaPlayer().also {
                    mediaPlayer = it
                }

                mp.setOnCompletionListener(null)   // ⭐ FIX
                mp.reset()
                mp.setAudioAttributes(buildMusicAudioAttributes())
                mp.setDataSource(applicationContext, Uri.parse(track.path))
                mp.prepare()
                mp.setOnCompletionListener { handleCompletion() }
                mp.isLooping = false
                val vol = getOutputVolumeScale()
                mp.setVolume(vol, vol)

                if (focusGranted) {
                    mp.start()
                }

                VolumeBoosterManager.init(this)
                VolumeBoosterManager.attachSession(mp.audioSessionId)
                EqualizerManager.reattachIfInitialized(mp.audioSessionId)
            }

            isPlayingLiveData.postValue(focusGranted)
            sendBroadcast(Intent("SHOW_MINI_PLAYER").setPackage(packageName))
            syncPlaybackNotificationState(isPlaying = focusGranted)
            broadcastUiUpdateAll()

            if (focusGranted) {
                startProgressUpdates()
                updatePlayHistory(track)
            } else {
                stopProgressUpdates()
            }
        } catch (e: Exception) {
            Log.e("MusicService", "playAt error: ${e.message}", e)
            isPlayingLiveData.postValue(isPlayerPlayingSafely(mediaPlayer))
            broadcastUiUpdateAll()
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun handleCompletion() {
        // honor repeat-one
        if (isRepeatEnabled()) {
            autoCrossfadeTriggeredTrackKey = null
            mediaPlayer?.seekTo(0)
            mediaPlayer?.start()
            sendBroadcast(Intent("SHOW_MINI_PLAYER").setPackage(packageName))
            startProgressUpdates()
            notifyUIAndUpdateNotification()
            return
        }

        // next
        if (playlist.isNotEmpty()) {
            position = (position + 1) % playlist.size
            sendBroadcast(Intent("SHOW_MINI_PLAYER").setPackage(packageName))
            playAt(position, startForegroundNow = false)
            Log.d("musicservice1", "songPlus $position")
        }
    }


    // ------------------ Notification ------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                Constants.CHANNEL_ID,
                "Music Player",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Channel for music playback"
                setShowBadge(false)
                setSound(null, null)
                enableLights(false)
                enableVibration(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun buildNotification(isPlaying: Boolean): Notification {
        val currentSong = playlist.getOrNull(position)
        val titleText = currentSong?.title ?: getString(R.string.app_name)
        val artistText = currentSong?.artist ?: "Unknown Artist"
        val albumText = currentSong?.album ?: ""
        val currentMs = mediaPlayer?.currentPosition ?: 0
        val durationMs = (mediaPlayer?.duration ?: currentSong?.duration?.toInt() ?: 0).coerceAtLeast(1)

        val playerIntent = Intent(this, PlayerActivity::class.java).apply {
            putExtra("class", "Notification")
            putExtra("index", position)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val contentPI = PendingIntent.getActivity(
            this, 200, playerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Actions:
        // 0: Favorite
        val isFav = currentSong != null && FavouriteManager.isFavourite(currentSong)
        val favIcon = if (isFav) R.drawable.ic_notif_heart_filled else R.drawable.ic_notif_heart_empty
        val favPI = PendingIntent.getService(
            this, 207,
            Intent(this, MusicService::class.java).apply { action = Constants.ACTION_FAVORITE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 1: Previous
        val prevPI = PendingIntent.getService(
            this, 201,
            Intent(this, MusicService::class.java).apply { action = Constants.ACTION_PREVIOUS },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 2: Play/Pause
        val playPauseIcon = if (isPlaying) R.drawable.ic_notif_pause else R.drawable.ic_notif_play
        val playPauseTitle = if (isPlaying) "Pause" else "Play"
        val playPausePI = PendingIntent.getService(
            this, 202,
            Intent(this, MusicService::class.java).apply { action = Constants.ACTION_TOGGLE_PLAY },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 3: Next
        val nextPI = PendingIntent.getService(
            this, 203,
            Intent(this, MusicService::class.java).apply { action = Constants.ACTION_NEXT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 4: Close
        val closePI = PendingIntent.getService(
            this, 206,
            Intent(this, MusicService::class.java).apply { action = Constants.ACTION_CLOSE_NOTIFICATION },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val artworkBitmap = getNotificationArtwork(currentSong?.artUri)

        // Sync with MediaSession before building notification
        val shouldSessionBeActive = !(isDeviceLocked() && !isLockScreenPlayingEnabled())
        mediaSession?.let {
            it.isActive = shouldSessionBeActive
            it.setSessionActivity(contentPI)
            if (shouldSessionBeActive) {
                updateMediaSessionState(isPlaying, currentMs.toLong(), durationMs.toLong(), currentSong, artworkBitmap)
            }
        }

        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
            .setMediaSession(mediaSession?.sessionToken)
            .setShowActionsInCompactView(1, 2, 3) // Compact / Normal view: Previous, Play/Pause, Next
            .setShowCancelButton(true)
            .setCancelButtonIntent(closePI)

        val lockVisibility = if (isLockScreenPlayingEnabled()) {
            NotificationCompat.VISIBILITY_PUBLIC
        } else {
            NotificationCompat.VISIBILITY_SECRET
        }

        val builder = NotificationCompat.Builder(this, Constants.CHANNEL_ID)
            .setSmallIcon(R.drawable.music_player_icon_splash_screen)
            .setContentTitle(titleText)
            .setContentText(artistText)
            .apply {
                if (albumText.isNotBlank()) {
                    setSubText(albumText)
                }
            }
            .setLargeIcon(artworkBitmap)
            .setContentIntent(contentPI)
            .setDeleteIntent(closePI)
            .setVisibility(lockVisibility)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setOngoing(isPlaying)
            // Actions added in order:
            // 0: Favorite
            .addAction(favIcon, "Favorite", favPI)
            // 1: Previous (Compact View)
            .addAction(R.drawable.ic_notif_prev, "Previous", prevPI)
            // 2: Play/Pause (Compact View)
            .addAction(playPauseIcon, playPauseTitle, playPausePI)
            // 3: Next (Compact View)
            .addAction(R.drawable.ic_notif_next, "Next", nextPI)
            // 4: Close
            .addAction(R.drawable.ic_notif_close, "Close", closePI)
            .setStyle(mediaStyle)

        return builder.build()
    }

    private fun getNotificationArtwork(uriString: String?): Bitmap? {
        if (!uriString.isNullOrEmpty() && uriString != "null") {
            try {
                val uri = Uri.parse(uriString)
                val inputStream = contentResolver.openInputStream(uri)
                if (inputStream != null) {
                    val bitmap = BitmapFactory.decodeStream(inputStream)
                    inputStream.close()
                    if (bitmap != null) {
                        return bitmap
                    }
                }
            } catch (e: Exception) {
                Log.e("MusicService", "Error loading artwork: ${e.message}")
            }
        }
        return try {
            val drawable = ContextCompat.getDrawable(this, R.drawable.ic_neon_music_note)
            if (drawable != null) {
                val size = 512
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, size, size)
                drawable.draw(canvas)
                bitmap
            } else {
                BitmapFactory.decodeResource(resources, R.drawable.music_player_icon_splash_screen)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun decodeSampledBitmapFromResource(res: android.content.res.Resources, resId: Int, reqWidth: Int, reqHeight: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(res, resId, options)
        var inSampleSize = 1
        if (options.outHeight > reqHeight || options.outWidth > reqWidth) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        options.inSampleSize = inSampleSize
        options.inJustDecodeBounds = false
        val decoded = BitmapFactory.decodeResource(res, resId, options) ?: return null
        return Bitmap.createScaledBitmap(decoded, reqWidth, reqHeight, true)
    }

    private fun getRoundedBitmap(bitmap: Bitmap, cornerRadiusPx: Float): Bitmap {
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rect = Rect(0, 0, bitmap.width, bitmap.height)
        val rectF = RectF(rect)
        canvas.drawRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bitmap, rect, rect, paint)
        return output
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun syncPlaybackNotificationState(isPlaying: Boolean) {
        if (isNotificationsEnabled()) {
            if (!isServiceStarted) {
                startForegroundServiceCompat(buildNotification(isPlaying))
                isServiceStarted = true
            } else {
                updateNotification(isPlaying)
            }
        } else {
            syncMediaSessionOnly(isPlaying)
            hidePlaybackNotification()
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    fun updateNotification(isPlaying: Boolean) {
        if (!isNotificationsEnabled()) {
            syncMediaSessionOnly(isPlaying)
            hidePlaybackNotification()
            return
        }
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(Constants.NOTIFICATION_ID, buildNotification(isPlaying))
    }

    private fun isNotificationsEnabled(): Boolean {
        return getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("notifications_enabled", true)
    }

    private fun isLockScreenPlayingEnabled(): Boolean {
        return getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("lock_screen_playing", true)
    }

    private fun isSimultaneousPlaybackEnabled(): Boolean {
        return getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("simultaneous_playback", false)
    }

    private fun isCrossfadeEnabled(): Boolean {
        return getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("crossfade_playback", false)
    }

    private fun isPauseOnDetachEnabled(): Boolean {
        return getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("pause_on_detach", true)
    }

    private fun isRepeatEnabled(): Boolean {
        return getSharedPreferences("settings", MODE_PRIVATE)
            .getBoolean("isRepeat", false)
    }

    private fun buildMusicAudioAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    private fun isPlayerPlayingSafely(player: MediaPlayer?): Boolean {
        return try {
            player?.isPlaying == true
        } catch (_: Exception) {
            false
        }
    }

    private fun isPlaybackActive(): Boolean {
        return isPlayerPlayingSafely(mediaPlayer) || isCrossfading
    }

    private fun getOutputVolumeScale(): Float {
        return if (isDucked && !isSimultaneousPlaybackEnabled()) DUCK_VOLUME else 1.0f
    }

    private fun applyVolumeToActivePlayer() {
        val vol = getOutputVolumeScale()
        try {
            if (!isCrossfading) {
                mediaPlayer?.setVolume(vol, vol)
            }
        } catch (_: Exception) {}
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        uiHandler.post {
            if (isSimultaneousPlaybackEnabled()) {
                return@post
            }
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeOnAudioFocusGain = false
                    isDucked = false
                    hasAudioFocus = false
                    pausePlayback(abandonFocus = true)
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (isPlaybackActive()) {
                        resumeOnAudioFocusGain = true
                        pausePlayback(abandonFocus = false)
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    isDucked = true
                    applyVolumeToActivePlayer()
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    isDucked = false
                    applyVolumeToActivePlayer()
                    if (resumeOnAudioFocusGain && song != null) {
                        resumeOnAudioFocusGain = false
                        resumeOrStartPlayback(startForegroundNow = false)
                    }
                }
            }
        }
    }

    private fun ensureAudioFocusForPlayback(): Boolean {
        if (isSimultaneousPlaybackEnabled()) {
            abandonMusicAudioFocus()
            isDucked = false
            applyVolumeToActivePlayer()
            return true
        }
        if (hasAudioFocus) return true

        val am = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.also {
            audioManager = it
        } ?: return true

        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(buildMusicAudioAttributes())
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusChangeListener, uiHandler)
                .build()
                .also { audioFocusRequest = it }
            am.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }

        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            resumeOnAudioFocusGain = true
        }
        return hasAudioFocus
    }

    private fun abandonMusicAudioFocus() {
        val am = audioManager
        if (am != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                } else {
                    @Suppress("DEPRECATION")
                    am.abandonAudioFocus(audioFocusChangeListener)
                }
            } catch (_: Exception) {}
        }
        hasAudioFocus = false
        isDucked = false
        applyVolumeToActivePlayer()
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun resumeOrStartPlayback(
        startForegroundNow: Boolean,
        recordHistoryOnResume: Boolean = false
    ) {
        if (mediaPlayer == null || song == null || song?.path.isNullOrEmpty()) {
            playAt(position, startForegroundNow)
            return
        }

        if (!ensureAudioFocusForPlayback()) {
            resumeOnAudioFocusGain = true
            return
        }

        try {
            if (!isPlayerPlayingSafely(mediaPlayer)) {
                applyVolumeToActivePlayer()
                mediaPlayer?.start()
                isPlayingLiveData.postValue(true)
                sendBroadcast(Intent("SHOW_MINI_PLAYER").setPackage(packageName))
                syncPlaybackNotificationState(isPlaying = true)
                broadcastUiUpdateAll()
                startProgressUpdates()

                if (recordHistoryOnResume) {
                    playlist.getOrNull(position)?.let { updatePlayHistory(it) }
                }
            }
        } catch (_: Exception) {
            playAt(position, startForegroundNow)
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun pausePlayback(abandonFocus: Boolean) {
        finishCrossfadeImmediately()
        if (abandonFocus) {
            resumeOnAudioFocusGain = false
        }
        var changed = false
        try {
            if (isPlayerPlayingSafely(mediaPlayer)) {
                mediaPlayer?.pause()
                changed = true
            }
        } catch (_: Exception) {}

        stopProgressUpdates()
        isPlayingLiveData.postValue(false)
        if (abandonFocus) {
            abandonMusicAudioFocus()
        }
        if (changed || song != null) {
            notifyUIAndUpdateNotification()
        }
    }

    private fun startCrossfadeTransition(
        outgoing: MediaPlayer,
        incoming: MediaPlayer,
        durationMs: Long
    ) {
        crossfadeRunnable?.let { uiHandler.removeCallbacks(it) }
        isCrossfading = true
        val startTime = SystemClock.uptimeMillis()

        val runnable = object : Runnable {
            override fun run() {
                val elapsed = SystemClock.uptimeMillis() - startTime
                val progress = (elapsed.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                val angle = (progress * (Math.PI / 2.0))
                val masterScale = getOutputVolumeScale()
                val outVol = (cos(angle).toFloat() * masterScale).coerceIn(0f, 1f)
                val inVol = (sin(angle).toFloat() * masterScale).coerceIn(0f, 1f)

                try {
                    outgoing.setVolume(outVol, outVol)
                } catch (_: Exception) {}
                try {
                    incoming.setVolume(inVol, inVol)
                } catch (_: Exception) {}

                if (progress < 1f && isCrossfading) {
                    uiHandler.postDelayed(this, CROSSFADE_TICK_MS)
                } else {
                    finishCrossfadeImmediately()
                }
            }
        }
        crossfadeRunnable = runnable
        uiHandler.post(runnable)
    }

    private fun finishCrossfadeImmediately() {
        crossfadeRunnable?.let { uiHandler.removeCallbacks(it) }
        crossfadeRunnable = null
        isCrossfading = false
        cleanupOutgoingPlayer()
        applyVolumeToActivePlayer()
    }

    private fun cleanupOutgoingPlayer() {
        val outgoing = outgoingMediaPlayer ?: return
        outgoingMediaPlayer = null
        try {
            outgoing.setOnCompletionListener(null)
            if (isPlayerPlayingSafely(outgoing)) {
                outgoing.stop()
            }
        } catch (_: Exception) {}
        try {
            outgoing.release()
        } catch (_: Exception) {}
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun syncPlaybackPreferencesWithService() {
        if (isSimultaneousPlaybackEnabled()) {
            resumeOnAudioFocusGain = false
            abandonMusicAudioFocus()
        } else if (isPlaybackActive()) {
            ensureAudioFocusForPlayback()
        }

        if (!isCrossfadeEnabled() && isCrossfading) {
            finishCrossfadeImmediately()
        }

        applyVolumeToActivePlayer()
    }

    private fun isDeviceLocked(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return km?.isKeyguardLocked == true
    }

    private fun hidePlaybackNotification() {
        try {
            if (isServiceStarted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                isServiceStarted = false
            }
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(Constants.NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    private fun syncMediaSessionOnly(isPlaying: Boolean) {
        val currentSong = playlist.getOrNull(position) ?: song
        val currentMs = mediaPlayer?.currentPosition ?: 0
        val durationMs = (mediaPlayer?.duration ?: currentSong?.duration?.toInt() ?: 0).coerceAtLeast(1)
        val artworkBitmap = getNotificationArtwork(currentSong?.artUri)

        val shouldBeActive = !(isDeviceLocked() && !isLockScreenPlayingEnabled())
        mediaSession?.let { session ->
            session.isActive = shouldBeActive
            if (shouldBeActive) {
                updateMediaSessionState(
                    isPlaying,
                    currentMs.toLong(),
                    durationMs.toLong(),
                    currentSong,
                    artworkBitmap
                )
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val isPlaying = mediaPlayer?.isPlaying == true
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        if (!isLockScreenPlayingEnabled()) {
                            mediaSession?.isActive = false
                        }
                        if (song != null && isNotificationsEnabled()) {
                            updateNotification(isPlaying)
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        if (song != null) {
                            syncMediaSessionOnly(isPlaying)
                            if (isNotificationsEnabled()) {
                                updateNotification(isPlaying)
                            }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun toggleFavoriteCurrentSong() {
        val currentSong = playlist.getOrNull(position) ?: song ?: return
        FavouriteManager.init(applicationContext)
        val isNowFav = FavouriteManager.toggleFavourite(currentSong)

        // Immediately update notification & UI so heart toggles instantly with zero latency
        updateNotification(mediaPlayer?.isPlaying == true)
        broadcastUiUpdateAll()

        // Sync with Room database on background thread so FavouriteFragment updates
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val dao = MusicDatabase.getDatabase(applicationContext).FavouriteDao()
                if (isNowFav) {
                    dao.addFavourite(FavouriteEntity(currentSong.id))
                } else {
                    dao.removeFavourite(FavouriteEntity(currentSong.id))
                }
            } catch (e: Exception) {
                Log.e("MusicService", "Error syncing favorite with database: ${e.message}")
            }
        }
    }


    // ------------------ Receiver (buttons from notification) ------------------

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceiver() {
        receiver = object : BroadcastReceiver() {
            @RequiresApi(Build.VERSION_CODES.P)
            override fun onReceive(context: Context?, intent: Intent?) {

                if (intent?.action == "REQUEST_UI_UPDATE") {
                    broadcastUiUpdateAll()    // send fresh UI data
                    return
                }

                when (intent?.action) {

                    Constants.ACTION_PLAY -> {
                        resumeOrStartPlayback(startForegroundNow = false)
                    }

                    Constants.ACTION_PAUSE -> {
                        pausePlayback(abandonFocus = true)
                    }

                    Constants.ACTION_NEXT -> {
                        if (playlist.isNotEmpty()) {
                            val fadeMs = if (isCrossfadeEnabled() && isPlayerPlayingSafely(mediaPlayer)) MANUAL_CROSSFADE_DURATION_MS else 0L
                            position = (position + 1) % playlist.size
                            playAt(position, startForegroundNow = false, crossfadeDurationMs = fadeMs)
                            sendBroadcast(Intent("SHOW_MINI_PLAYER").setPackage(packageName))
                        }
                    }

                    Constants.ACTION_PREVIOUS -> {
                        if (playlist.isNotEmpty()) {
                            val fadeMs = if (isCrossfadeEnabled() && isPlayerPlayingSafely(mediaPlayer)) MANUAL_CROSSFADE_DURATION_MS else 0L
                            position = if (position == 0) playlist.lastIndex else position - 1
                            playAt(position, startForegroundNow = false, crossfadeDurationMs = fadeMs)
                            sendBroadcast(Intent("SHOW_MINI_PLAYER").setPackage(packageName))
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(Constants.ACTION_PLAY)
            addAction(Constants.ACTION_PAUSE)
            addAction(Constants.ACTION_NEXT)
            addAction(Constants.ACTION_PREVIOUS)
            addAction("REQUEST_UI_UPDATE")
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun pausePlaybackOnDetach() {
        if (!isPauseOnDetachEnabled() || !isPlaybackActive()) return
        pausePlayback(abandonFocus = true)
    }

    private fun isExternalDetachableSink(device: AudioDeviceInfo): Boolean {
        if (!device.isSink) return false
        return when (device.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_HEARING_AID -> true
            else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun registerAudioDeviceCallback() {
        if (audioDeviceCallback != null) return
        val am = audioManager ?: return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (removedDevices.isNullOrEmpty()) return
                if (removedDevices.any { isExternalDetachableSink(it) }) {
                    pausePlaybackOnDetach()
                }
            }
        }
        audioDeviceCallback = callback
        am.registerAudioDeviceCallback(callback, uiHandler)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun registerNoisyReceiver() {
        if (noisyReceiver != null) return
        noisyReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    AudioManager.ACTION_AUDIO_BECOMING_NOISY -> {
                        pausePlaybackOnDetach()
                    }
                    Intent.ACTION_HEADSET_PLUG -> {
                        val state = intent.getIntExtra("state", -1)
                        if (state == 0) {
                            pausePlaybackOnDetach()
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction(Intent.ACTION_HEADSET_PLUG)
        }
        ContextCompat.registerReceiver(
            this,
            noisyReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    // ------------------ UI broadcast helpers ------------------

    private fun broadcastUiUpdateAll() {
        if (playlist.isEmpty() || position !in playlist.indices) return

        val song = playlist[position]
        val isPlaying = mediaPlayer?.isPlaying == true
        val currentMs = mediaPlayer?.currentPosition ?: 0
        val durationMs = mediaPlayer?.duration ?: 0

        currentSongLiveData.postValue(song)
        isPlayingLiveData.postValue(isPlaying)

        // Update titles, images, seekbar, etc.
        sendBroadcast(Intent("UPDATE_UI").apply {
            setPackage(packageName)
            putExtra("Index", position)
            putExtra("title", song.title)
            putExtra("artist", song.artist)
            putExtra("path", song.path)
            putExtra("isPlaying", isPlaying)
            putExtra("currentMs", currentMs)
            putExtra("durationMs", durationMs)
            putExtra("artUri", song.artUri)
        })
        // Update play/pause icon
        sendBroadcast(Intent("MUSIC_PLAYER_UI_UPDATE").apply {
            setPackage(packageName)
            putExtra("action", "playPause")
            putExtra("isPlaying", isPlaying)
        })

        // Persist state & update widget
        try {
            val prefs = getSharedPreferences("widget_playback_state", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("title", song.title)
                .putString("artist", song.artist)
                .putString("artUri", song.artUri)
                .putString("path", song.path)
                .putString("songId", song.id)
                .putBoolean("isPlaying", isPlaying)
                .apply()
            MusicAppWidgetProvider.updateAllWidgets(this)
        } catch (_: Exception) {}
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun notifyUIAndUpdateNotification() {
        broadcastUiUpdateAll()
        updateNotification(mediaPlayer?.isPlaying == true)
    }

    private fun getBitmapFromUri(uri: String?): Bitmap? {
        return try {
            uri?.let {
                val resolver = applicationContext.contentResolver
                MediaStore.Images.Media.getBitmap(resolver, it.toUri())
            }
        } catch (e: IOException) {
            e.printStackTrace()
            null
        }
    }

    fun getAudioSessionId(): Int {
        return mediaPlayer?.audioSessionId ?: -1
    }

    fun applyReverbEffect(reverbId: Int) {
        mediaPlayer?.attachAuxEffect(reverbId)
        mediaPlayer?.setAuxEffectSendLevel(1.0f)
    }

    fun startSleepTimer(timeInMillis: Long) {

        sleepTimer?.cancel()
        remainingTime = timeInMillis

        sleepTimer = object : CountDownTimer(timeInMillis, 1000) {

            override fun onTick(ms: Long) {
                remainingTime = ms
                sendTimerUpdateBroadcast(ms)
            }

            override fun onFinish() {
                remainingTime = 0L
                sendTimerUpdateBroadcast(0L)
                stopMusicBySleepTimer()
            }

        }.start()
    }

    fun cancelSleepTimer() {
        sleepTimer?.cancel()
        sleepTimer = null
        remainingTime = 0L
        sendTimerUpdateBroadcast(0L)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun stopMusicBySleepTimer() {

        try {
            pausePlayback(abandonFocus = true)
            if (isServiceStarted) {
                stopForeground(false)
            }
            sendTimerUpdateBroadcast(0)
            sendBroadcast(Intent(Constants.ACTION_MUSIC_STOPPED_BY_TIMER))

        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun sendTimerUpdateBroadcast(time: Long) {
        val intent = Intent(Constants.ACTION_TIMER_UPDATE)
        intent.putExtra(Constants.EXTRA_REMAINING_TIME, time)
        sendBroadcast(intent)
    }

    fun updatePlayHistory(song: Music) {

        CoroutineScope(Dispatchers.IO).launch {

            val dao = MusicDatabase
                .getDatabase(applicationContext)
                .playHistoryDao()

            val repo = PlayHistoryRepository(dao)

            repo.updatePlay(song.id)
        }
    }

    private fun addToPlayNext(song: Music) {

        if (playlist.isEmpty()) return

        val currentSongId = MusicService.song?.id ?: playlist.getOrNull(position)?.id

        if (song.id == currentSongId) {
            // Keep the currently playing track anchored at `position`, remove any other duplicates,
            // and insert one copy right after `position` so it plays next.
            var removedBeforeCurrent = 0
            val iterator = playlist.listIterator()
            var idx = 0
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (idx != position && item.id == song.id) {
                    iterator.remove()
                    if (idx < position) removedBeforeCurrent++
                }
                idx++
            }
            if (playlist.isNotEmpty()) {
                position = (position - removedBeforeCurrent).coerceIn(0, playlist.size - 1)
            }
            val nextIndex = (position + 1).coerceIn(0, playlist.size)
            playlist.add(nextIndex, song)
        } else {
            addSongsToPlayNext(listOf(song))
        }

        Toast.makeText(this, "it will play next", Toast.LENGTH_SHORT).show()
    }

    private fun addToQueue(song: Music) {

        // 🔥 avoid duplicates
        if (playlist.any { it.id == song.id }) {

            Toast.makeText(this, "Already in queue", Toast.LENGTH_SHORT).show()
            return
        }
        playlist.add(song)

        Toast.makeText(this, "Added to queue", Toast.LENGTH_SHORT).show()
    }

}

