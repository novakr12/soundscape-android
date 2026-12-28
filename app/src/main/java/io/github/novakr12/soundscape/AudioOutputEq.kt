package io.github.novakr12.soundscape

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/** A stable key plus a human label for the audio output currently in use. */
data class OutputDevice(val key: String, val label: String)

/**
 * Per-output equalizer presets: tells which audio output is in use, watches for route changes and
 * encodes/decodes the key -> [EqualizerState] presets that [Settings] keeps in shared preferences.
 */
object AudioOutputEq {
    const val KEY_SPEAKER = "speaker"
    const val KEY_WIRED = "wired"
    const val KEY_BLUETOOTH = "bt:bluetooth"
    const val LABEL_SPEAKER = "Speaker"
    const val LABEL_WIRED = "Wired Headphones"
    const val LABEL_BLUETOOTH = "Bluetooth"

    /**
     * [AudioDeviceInfo.TYPE_BLE_HEADSET], [AudioDeviceInfo.TYPE_BLE_SPEAKER] and
     * [AudioDeviceInfo.TYPE_HEARING_AID] are API 28/31+, so their type values stay local.
     */
    private const val TYPE_BLE_HEADSET = 26
    private const val TYPE_BLE_SPEAKER = 27
    private const val TYPE_HEARING_AID = 23

    private val BLUETOOTH_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        TYPE_BLE_HEADSET,
        TYPE_BLE_SPEAKER,
        TYPE_HEARING_AID,
    )

    private val WIRED_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
    )

    /** Pure classifier over `type to productName` pairs so it needs no Android framework mocks. */
    fun classifyDevices(devices: List<Pair<Int, String?>>): OutputDevice = classify(devices)

    fun resolveCurrentOutput(audioManager: AudioManager): OutputDevice = classify(outputs(audioManager))

    fun currentOutput(context: Context): OutputDevice? = audioManager(context)?.let(::resolveCurrentOutput)

    /**
     * Watches the audio outputs and reports the route whenever it changes, starting with the
     * route in use right now. Returns the callback that unregisters the watcher.
     */
    fun register(context: Context, onRouteChanged: (OutputDevice) -> Unit): () -> Unit {
        val manager = audioManager(context) ?: return {}
        val handler = Handler(Looper.getMainLooper())
        var lastKey: String? = null
        fun report() {
            val device = resolveCurrentOutput(manager)
            if (device.key == lastKey) return
            lastKey = device.key
            onRouteChanged(device)
        }
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = report()

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = report()
        }
        if (runCatching { manager.registerAudioDeviceCallback(callback, handler) }.isFailure) {
            report()
            return {}
        }
        report()
        return { runCatching { manager.unregisterAudioDeviceCallback(callback) } }
    }

    fun decodePresets(json: String?): Map<String, EqualizerState> {
        if (json.isNullOrBlank()) return emptyMap()
        val map = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        val presets = LinkedHashMap<String, EqualizerState>()
        for (key in map.keys()) {
            val name = key?.trim().orEmpty()
            if (name.isEmpty()) continue
            val state = Equalizer.decodeObject(map.optJSONObject(key)) ?: continue
            presets[name] = state
        }
        return presets
    }

    fun encodePresets(presets: Map<String, EqualizerState>): String {
        val map = JSONObject()
        for ((key, state) in presets) {
            val name = key.trim()
            if (name.isEmpty()) continue
            map.put(name, JSONObject(Equalizer.encode(state)))
        }
        return map.toString()
    }

    private fun classify(devices: List<Pair<Int, String?>>): OutputDevice {
        val bluetooth = devices.firstOrNull { it.first in BLUETOOTH_TYPES }
        if (bluetooth != null) {
            val name = bluetooth.second?.trim().orEmpty()
            if (name.isEmpty()) return OutputDevice(KEY_BLUETOOTH, LABEL_BLUETOOTH)
            return OutputDevice("bt:" + name.lowercase(), name)
        }
        if (devices.any { it.first in WIRED_TYPES }) return OutputDevice(KEY_WIRED, LABEL_WIRED)
        return OutputDevice(KEY_SPEAKER, LABEL_SPEAKER)
    }

    private fun audioManager(context: Context): AudioManager? = runCatching {
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }.getOrNull()

    private fun outputs(audioManager: AudioManager): List<Pair<Int, String?>> = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .orEmpty()
            .map { it.type to it.productName?.toString() }
    }.getOrDefault(emptyList())
}
