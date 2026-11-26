package com.fuseforge.chromatone

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

private const val TAG = "MainViewModel"
private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
const val MAX_TIMER_MINUTES = 480

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val store = MixStore.get(application)
    private val audioManager = application.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    val soundVolumes: LiveData<Map<SoundSource, Float>> = store.mix
    val savedVolumes: LiveData<Map<String, Float>> = store.savedVolumes
    val sourceOrder: LiveData<List<SoundSource>> = store.order
    val isPlaying: LiveData<Boolean> = PlaybackState.isPlaying
    val timerMinutes: LiveData<Int> = PlaybackState.timerMinutes
    val remainingSeconds: LiveData<Int?> = PlaybackState.remainingSeconds

    // --- Alarm volume ---
    // Playback goes out on the alarm stream, which has no volume keys of its own.

    val alarmVolumeRange: IntRange = run {
        val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            audioManager.getStreamMinVolume(AudioManager.STREAM_ALARM)
        } else {
            0
        }
        min..audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
    }
    private val _alarmVolume = MutableLiveData(currentAlarmVolume())
    val alarmVolume: LiveData<Int> = _alarmVolume

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refreshAlarmVolume()
    }

    init {
        ContextCompat.registerReceiver(
            application,
            volumeReceiver,
            IntentFilter(VOLUME_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun setAlarmVolume(index: Int) {
        val target = index.coerceIn(alarmVolumeRange)
        if (target != currentAlarmVolume()) {
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            } catch (e: SecurityException) {
                Log.w(TAG, "Not allowed to change the alarm volume", e)
            }
        }
        refreshAlarmVolume()
    }

    fun refreshAlarmVolume() {
        val current = currentAlarmVolume()
        if (_alarmVolume.value != current) _alarmVolume.value = current
    }

    private fun currentAlarmVolume() = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)

    // --- Sound selection ---

    fun toggleSound(source: SoundSource) = store.toggle(source)

    fun setVolume(source: SoundSource, volume: Float) = store.setVolume(source, volume)

    fun saveVolumes() = store.saveVolumes()

    fun moveToTop(source: SoundSource) = store.moveToTop(source)

    // --- Playback ---

    fun setTimer(minutes: Int) {
        PlaybackState.timerMinutes.value = minutes.coerceIn(0, MAX_TIMER_MINUTES)
    }

    fun togglePlayback() {
        when {
            isPlaying.value == true -> sendToService(NoiseForegroundService.ACTION_PAUSE)
            store.snapshot.isNotEmpty() -> sendToService(NoiseForegroundService.ACTION_PLAY)
        }
    }

    private fun sendToService(action: String) {
        val context = getApplication<Application>()
        val intent = Intent(context, NoiseForegroundService::class.java).setAction(action)
        try {
            context.startService(intent)
        } catch (e: IllegalStateException) {
            // Only possible if this runs while the app is in the background.
            Log.w(TAG, "Could not reach the playback service", e)
        }
    }

    override fun onCleared() {
        getApplication<Application>().unregisterReceiver(volumeReceiver)
        super.onCleared()
    }
}
