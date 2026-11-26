package com.fuseforge.chromatone

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

private const val PREFS_NAME = "chromatone"
private const val KEY_SOURCE_ORDER = "source_order"
private const val KEY_SAVED_VOLUMES = "saved_volumes"
private const val KEY_ACTIVE_SOURCES = "active_sources"
private const val DEFAULT_VOLUME = 0.25f

/** A sound whose slider was dragged down to (almost) nothing comes back at the default instead. */
private const val MIN_RESTORED_VOLUME = 0.05f

/**
 * The sound selection, shared by the UI and the playback service and kept across launches.
 * Change it from the main thread only; the audio thread reads [snapshot].
 */
class MixStore private constructor(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val volumes = loadSavedVolumes()

    private val _order = MutableLiveData(loadOrder())
    val order: LiveData<List<SoundSource>> = _order

    private val _savedVolumes = MutableLiveData<Map<String, Float>>(volumes.toMap())
    val savedVolumes: LiveData<Map<String, Float>> = _savedVolumes

    private val _mix = MutableLiveData(loadMix())
    val mix: LiveData<Map<SoundSource, Float>> = _mix

    /** The sounds that are switched on, with their volumes. */
    @Volatile
    var snapshot: Map<SoundSource, Float> = _mix.value ?: emptyMap()
        private set

    fun toggle(source: SoundSource) {
        val current = snapshot
        if (source in current) {
            updateMix(current - source)
        } else {
            val volume = volumes[source.key]?.takeIf { it >= MIN_RESTORED_VOLUME } ?: DEFAULT_VOLUME
            rememberVolume(source, volume)
            saveVolumes()
            updateMix(current + (source to volume))
        }
    }

    /** Follows a slider drag; call [saveVolumes] once the drag ends. */
    fun setVolume(source: SoundSource, volume: Float) {
        val current = snapshot
        if (volume > 0f) {
            rememberVolume(source, volume)
            updateMix(current + (source to volume))
        } else if (source in current) {
            updateMix(current - source)
        }
    }

    fun saveVolumes() {
        val data = volumes.entries.joinToString(",") { "${it.key}=${it.value}" }
        prefs.edit().putString(KEY_SAVED_VOLUMES, data).apply()
    }

    fun moveToTop(source: SoundSource) {
        val reordered = listOf(source) + (_order.value ?: ALL_SOUND_SOURCES).filter { it != source }
        _order.value = reordered
        prefs.edit().putString(KEY_SOURCE_ORDER, reordered.joinToString(",") { it.key }).apply()
    }

    private fun rememberVolume(source: SoundSource, volume: Float) {
        volumes[source.key] = volume
        _savedVolumes.value = volumes.toMap()
    }

    private fun updateMix(updated: Map<SoundSource, Float>) {
        val selectionChanged = updated.keys != snapshot.keys
        snapshot = updated
        _mix.value = updated
        if (selectionChanged) {
            prefs.edit()
                .putString(KEY_ACTIVE_SOURCES, updated.keys.joinToString(",") { it.key })
                .apply()
        }
    }

    private fun loadOrder(): List<SoundSource> {
        val keys = prefs.getString(KEY_SOURCE_ORDER, null) ?: return ALL_SOUND_SOURCES
        val byKey = ALL_SOUND_SOURCES.associateBy { it.key }
        val ordered = keys.split(",").mapNotNull { byKey[it] }.distinct()
        return ordered + ALL_SOUND_SOURCES.filter { it !in ordered }
    }

    private fun loadSavedVolumes(): MutableMap<String, Float> {
        val result = mutableMapOf<String, Float>()
        val data = prefs.getString(KEY_SAVED_VOLUMES, null) ?: return result
        for (entry in data.split(",")) {
            val parts = entry.split("=")
            if (parts.size == 2) {
                result[parts[0]] = parts[1].toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
            }
        }
        return result
    }

    private fun loadMix(): Map<SoundSource, Float> {
        val keys = prefs.getString(KEY_ACTIVE_SOURCES, null) ?: return emptyMap()
        val byKey = ALL_SOUND_SOURCES.associateBy { it.key }
        return keys.split(",")
            .mapNotNull { byKey[it] }
            .associateWith { volumes[it.key]?.takeIf { volume -> volume > 0f } ?: DEFAULT_VOLUME }
    }

    companion object {
        @Volatile
        private var instance: MixStore? = null

        fun get(context: Context): MixStore =
            instance ?: synchronized(this) {
                instance ?: MixStore(context.applicationContext).also { instance = it }
            }
    }
}

/** Live playback state, set by [NoiseForegroundService] and shown by the UI. Main thread only. */
object PlaybackState {
    val isPlaying = MutableLiveData(false)

    /** Length of the sleep timer in minutes; 0 means off. */
    val timerMinutes = MutableLiveData(0)

    /** Seconds left on the sleep timer while it counts down, otherwise null. */
    val remainingSeconds = MutableLiveData<Int?>(null)
}
