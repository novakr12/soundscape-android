package io.github.novakr12.soundscape

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioOutputEqTest {
    private val bleHeadset = 26 // AudioDeviceInfo.TYPE_BLE_HEADSET, API 31+

    @Test
    fun classifiesBluetoothWiredAndSpeakerOutputs() {
        val bt = AudioOutputEq.classifyDevices(
            listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER to "Speaker", AudioDeviceInfo.TYPE_BLUETOOTH_A2DP to "  WH-1000XM5 "),
        )
        assertEquals(OutputDevice("bt:wh-1000xm5", "WH-1000XM5"), bt)

        val unnamed = AudioOutputEq.classifyDevices(listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO to null))
        assertEquals(OutputDevice("bt:bluetooth", "Bluetooth"), unnamed)

        val blank = AudioOutputEq.classifyDevices(listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP to "   "))
        assertEquals(OutputDevice("bt:bluetooth", "Bluetooth"), blank)

        val bleBuds = AudioOutputEq.classifyDevices(listOf(bleHeadset to "Pixel Buds"))
        assertEquals(OutputDevice("bt:pixel buds", "Pixel Buds"), bleBuds)

        val wired = AudioOutputEq.classifyDevices(listOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES to "Headphones"))
        assertEquals(OutputDevice("wired", "Wired Headphones"), wired)

        val usb = AudioOutputEq.classifyDevices(listOf(AudioDeviceInfo.TYPE_USB_HEADSET to "DAC"))
        assertEquals(OutputDevice("wired", "Wired Headphones"), usb)

        val speaker = AudioOutputEq.classifyDevices(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER to "Speaker"))
        assertEquals(OutputDevice("speaker", "Speaker"), speaker)

        assertEquals(OutputDevice("speaker", "Speaker"), AudioOutputEq.classifyDevices(emptyList()))
    }

    @Test
    fun keepsOneEqualizerPresetPerOutput() {
        val settings = Settings.local(RuntimeEnvironment.getApplication())
        assertTrue(settings.autoSwitchEqByOutput)
        assertNull(settings.equalizerForOutput("wired"))
        assertNull(settings.equalizerForOutput("   "))

        val wired = Equalizer.normalize(true, doubleArrayOf(3.0, -2.0))
        val buds = Equalizer.normalize(true, doubleArrayOf(-12.0, 19.0))
        settings.setEqualizerForOutput("wired", wired)
        settings.setEqualizerForOutput("bt:pixel buds", buds)

        assertEquals(wired, settings.equalizerForOutput("wired"))
        assertEquals(buds, settings.equalizerForOutput("bt:pixel buds"))
        assertEquals(buds, settings.equalizerForOutput(" bt:pixel buds "))
        assertNull(settings.equalizerForOutput("speaker"))

        settings.setEqualizerForOutput("wired", Equalizer.DEFAULT)
        assertEquals(Equalizer.DEFAULT, settings.equalizerForOutput("wired"))
        assertEquals(buds, settings.equalizerForOutput("bt:pixel buds"))

        settings.autoSwitchEqByOutput = false
        assertFalse(settings.autoSwitchEqByOutput)
        assertFalse(Settings.local(RuntimeEnvironment.getApplication()).autoSwitchEqByOutput)
    }

    @Test
    fun roundTripsThePresetMapAndIgnoresBrokenEntries() {
        val presets = mapOf(
            "wired" to Equalizer.normalize(true, doubleArrayOf(6.0)),
            "bt:buds" to Equalizer.DEFAULT,
        )
        val encoded = AudioOutputEq.encodePresets(presets)
        assertEquals(presets, AudioOutputEq.decodePresets(encoded))
        assertTrue(AudioOutputEq.decodePresets(null).isEmpty())
        assertTrue(AudioOutputEq.decodePresets("not json").isEmpty())
        assertEquals(
            mapOf("wired" to Equalizer.DEFAULT),
            AudioOutputEq.decodePresets("""{"wired":{"enabled":false,"bands":[]},"bt:bad":"nope","":"{}"}"""),
        )
    }
}
