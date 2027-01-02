package io.github.novakr12.soundscape

import android.content.Context
import android.media.AudioManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerActivityInstrumentedTest {

    private val targetContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun contextUsesAppPackageName() {
        assertTrue(targetContext.packageName.startsWith("io.github.novakr12.soundscape"))
    }

    @Test
    fun audioOutputEqResolvesCurrentOutput() {
        val audioManager = targetContext.getSystemService(AudioManager::class.java)
        val output = AudioOutputEq.resolveCurrentOutput(audioManager)
        assertTrue(output.key.isNotBlank())
        assertTrue(output.label.isNotBlank())
    }

    @Test
    fun perOutputEqualizerPresetRoundTrips() {
        val settings = Settings(targetContext)
        val preset = EqualizerState(true, DoubleArray(Equalizer.BAND_COUNT) { 1.5 })
        settings.setEqualizerForOutput("test_instrumented_output", preset)

        val restored = checkNotNull(settings.equalizerForOutput("test_instrumented_output"))
        assertEquals(true, restored.enabled)
        assertEquals(1.5, restored.bands[0], 0.0)
    }

    @Test
    fun playerActivityLaunchesCleanly() {
        val settings = Settings(targetContext)
        val previous = settings.server
        settings.server = "https://soundscape.example"
        try {
            ActivityScenario.launch(PlayerActivity::class.java).use { scenario ->
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
            }
        } finally {
            settings.server = previous
        }
    }
}
