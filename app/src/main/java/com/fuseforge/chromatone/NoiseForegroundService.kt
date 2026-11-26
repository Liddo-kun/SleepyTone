package com.fuseforge.chromatone

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Observer
import com.fuseforge.chromatone.audio.Mixer
import com.fuseforge.chromatone.audio.NoisePlayer
import kotlin.system.exitProcess

/**
 * Owns playback. It is in the foreground from the first play until it is stopped: playing, or
 * paused with a notification to resume from. It never restarts on its own, because Android does
 * not let a service that was restarted in the background go back to the foreground.
 *
 * Audio is only produced while it is playing and at least one sound is switched on. Playing with
 * every sound switched off keeps the session (and its sleep timer) going, but closes the audio
 * output until a sound is switched on again.
 */
class NoiseForegroundService : Service() {
    companion object {
        const val ACTION_PLAY = "com.fuseforge.chromatone.PLAY"
        const val ACTION_PAUSE = "com.fuseforge.chromatone.PAUSE"
        const val ACTION_STOP = "com.fuseforge.chromatone.STOP"

        private const val TAG = "NoiseService"
        private const val CHANNEL_ID = "chromatone_playback"
        private const val NOTIFICATION_ID = 1

        /** A silent session that nobody returns to should not hold on to the foreground forever. */
        private const val SILENT_TIMEOUT_MS = 10 * 60_000L
    }

    private lateinit var store: MixStore
    private lateinit var mixer: Mixer
    private val handler = Handler(Looper.getMainLooper())

    private var playing = false
    private var player: NoisePlayer? = null // runs only while there is something to hear
    private var foreground = false
    private var shownNotification: Pair<Boolean, String>? = null
    private var timerDeadline = 0L
    private var exitWhenDestroyed = false

    private val mixObserver = Observer<Map<SoundSource, Float>> { mix ->
        if (foreground) {
            mixer.sync(mix)
            updatePlayer()
            refreshNotification()
        }
    }
    private val timerObserver = Observer<Int> { restartCountdown() }
    private val silentTimeout = Runnable { shutdown() }

    private val countdownTick = object : Runnable {
        override fun run() {
            val millisLeft = timerDeadline - SystemClock.elapsedRealtime()
            if (millisLeft <= 0) {
                shutdown()
                PlaybackState.timerMinutes.value = 0
                return
            }
            PlaybackState.remainingSeconds.value = ((millisLeft + 999) / 1000).toInt()
            handler.postDelayed(this, (millisLeft - 1) % 1000 + 1)
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = MixStore.get(this)
        mixer = Mixer(this) { store.snapshot }
        createNotificationChannel()
        store.mix.observeForever(mixObserver)
        PlaybackState.timerMinutes.observeForever(timerObserver)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> play()
            ACTION_PAUSE -> pause()
            else -> shutdown()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Swiping the app out of recents closes it for good: no sound, no notification, no process. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        exitWhenDestroyed = true
        shutdown()
    }

    override fun onDestroy() {
        store.mix.removeObserver(mixObserver)
        PlaybackState.timerMinutes.removeObserver(timerObserver)
        handler.removeCallbacksAndMessages(null)
        stopPlayer()
        mixer.close()
        PlaybackState.isPlaying.value = false
        PlaybackState.remainingSeconds.value = null
        super.onDestroy()
        if (exitWhenDestroyed) exitUnlessReopened()
    }

    private fun play() {
        if (playing) return
        playing = true
        if (!enterForeground()) {
            shutdown()
            return
        }
        mixer.sync(store.snapshot)
        updatePlayer()
        PlaybackState.isPlaying.value = true
        restartCountdown()
    }

    private fun pause() {
        if (!playing) {
            if (!foreground) shutdown()
            return
        }
        playing = false
        updatePlayer()
        PlaybackState.isPlaying.value = false
        restartCountdown()
        refreshNotification()
    }

    /**
     * Runs the audio output while there is something to hear and closes it otherwise. A session
     * left silent, whether paused or playing with every sound switched off, ends after a while.
     */
    private fun updatePlayer() {
        handler.removeCallbacks(silentTimeout)
        if (!playing || store.snapshot.isEmpty()) {
            stopPlayer()
            handler.postDelayed(silentTimeout, SILENT_TIMEOUT_MS)
        } else if (player == null) {
            mixer.reset()
            player = NoisePlayer(mixer::render) { failed ->
                handler.post { if (player === failed) shutdown() }
            }.also { it.start() }
        }
    }

    private fun shutdown() {
        handler.removeCallbacksAndMessages(null)
        playing = false
        stopPlayer()
        mixer.release()
        PlaybackState.isPlaying.value = false
        PlaybackState.remainingSeconds.value = null
        if (foreground) {
            foreground = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun stopPlayer() {
        player?.stop()
        player = null
    }

    /** The sleep timer runs only while playing, and starts over whenever it is set or resumed. */
    private fun restartCountdown() {
        handler.removeCallbacks(countdownTick)
        val minutes = PlaybackState.timerMinutes.value ?: 0
        if (!playing || minutes <= 0) {
            PlaybackState.remainingSeconds.value = null
            return
        }
        timerDeadline = SystemClock.elapsedRealtime() + minutes * 60_000L
        countdownTick.run()
    }

    private fun exitUnlessReopened() {
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        handler.post {
            if (activityManager.appTasks.isEmpty()) exitProcess(0)
        }
    }

    // --- Notification ---

    private fun enterForeground(): Boolean {
        val content = notificationContent()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(content), type)
            foreground = true
            shownNotification = content
            true
        } catch (e: RuntimeException) {
            // Android 12+ throws ForegroundServiceStartNotAllowedException for a background start.
            Log.w(TAG, "Not allowed to start playback from the background", e)
            false
        }
    }

    private fun refreshNotification() {
        if (!foreground) return
        val content = notificationContent()
        if (content == shownNotification) return
        shownNotification = content
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(content))
    }

    private fun notificationContent(): Pair<Boolean, String> {
        val names = store.snapshot.keys.joinToString(", ") { it.displayName }
        val text = when {
            !playing -> "Paused"
            names.isEmpty() -> "No sounds selected"
            else -> names
        }
        return playing to text
    }

    private fun buildNotification(content: Pair<Boolean, String>): Notification {
        val (playing, text) = content
        val playPauseAction = if (playing) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause,
                "Pause",
                servicePendingIntent(ACTION_PAUSE)
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play,
                "Play",
                servicePendingIntent(ACTION_PLAY)
            )
        }
        val stopAction = NotificationCompat.Action(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Stop",
            servicePendingIntent(ACTION_STOP)
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SleepyTone")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openAppPendingIntent())
            .addAction(playPauseAction)
            .addAction(stopAction)
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        // Dismissing the paused notification ends the session; while playing it only hides it.
        if (!playing) builder.setDeleteIntent(servicePendingIntent(ACTION_STOP))
        return builder.build()
    }

    private fun servicePendingIntent(action: String): PendingIntent {
        val intent = Intent(this, NoiseForegroundService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun openAppPendingIntent(): PendingIntent {
        // A plain explicit intent; the activity is singleTop, so this returns to the open app.
        // Anything that looks like a launcher query (getLaunchIntentForPackage, or MAIN/LAUNCHER
        // on the intent itself) raises a "read installed apps" prompt on Lenovo's ZUI.
        val intent = Intent(this, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Playback",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }
}
