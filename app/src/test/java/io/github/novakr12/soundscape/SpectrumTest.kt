package io.github.novakr12.soundscape

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

@OptIn(UnstableApi::class)
class SpectrumTest {
    private val rate = 48_000

    private fun tone(hz: Double, encoding: Int, frames: Int = 4800): ByteBuffer {
        val pcm = ByteBuffer.allocate(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val value = 0.5 * sin(2 * PI * hz * i / rate)
            repeat(2) {
                when (encoding) {
                    C.ENCODING_PCM_16BIT -> pcm.putShort((value * 32767).roundToInt().toShort())
                    C.ENCODING_PCM_24BIT -> {
                        val whole = (value * 8388607).roundToInt()
                        pcm.put(whole.toByte()).put((whole shr 8).toByte()).put((whole shr 16).toByte())
                    }
                    C.ENCODING_PCM_32BIT -> pcm.putInt((value * 2147483647).roundToInt())
                    else -> pcm.putFloat(value.toFloat())
                }
            }
        }
        pcm.flip()
        return pcm
    }

    private fun listening(encoding: Int) = Spectrum().apply {
        configure(rate, 2, encoding)
        on = true
    }

    @Test
    fun findsToneInEveryPcmFormat() {
        val formats =
            listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT)
        for (encoding in formats) {
            for (hz in listOf(93.75, 375.0, 3000.0, 15_000.0)) {
                val spectrum = listening(encoding)
                spectrum.hear(tone(hz, encoding), 0)
                spectrum.playedTo(1_000_000)
                val bins = spectrum.latest!!.map { it.toInt() and 0xff }
                assertEquals(Spectrum.BINS, bins.size)
                val loudest = bins.indices.maxBy { bins[it] }
                assertEquals("$hz Hz in $encoding", hz * (Spectrum.BINS * 2) / rate, loudest.toDouble(), 1.0)
                assertTrue(bins[loudest] > 200)
                assertTrue(bins.filterIndexed { at, _ -> abs(at - loudest) > 4 }.all { it < 20 })
            }
        }
    }

    @Test
    fun waitsUntilTheSoundIsHeard() {
        val spectrum = listening(C.ENCODING_PCM_16BIT)
        val start = 1_000_000_000_000L
        spectrum.hear(tone(1000.0, C.ENCODING_PCM_16BIT), start)
        spectrum.playedTo(start + 8_000)
        assertNull(spectrum.latest)
        spectrum.playedTo(start + 15_000)
        assertTrue(spectrum.latest != null)
    }

    @Test
    fun takesARetriedBufferOnlyOnceAndLeavesItUntouched() {
        val spectrum = listening(C.ENCODING_PCM_16BIT)
        val pcm = tone(1000.0, C.ENCODING_PCM_16BIT)
        val length = pcm.remaining()
        spectrum.hear(pcm, 0)
        spectrum.playedTo(1_000_000)
        val first = spectrum.latest
        spectrum.hear(pcm, 0)
        spectrum.playedTo(2_000_000)
        assertTrue(first === spectrum.latest)
        assertEquals(0, pcm.position())
        assertEquals(length, pcm.remaining())
    }

    @Test
    fun doesNothingWhileNobodyWatches() {
        val spectrum = listening(C.ENCODING_PCM_16BIT).apply { on = false }
        spectrum.hear(tone(1000.0, C.ENCODING_PCM_16BIT), 0)
        spectrum.playedTo(1_000_000)
        assertNull(spectrum.latest)
    }

    @Test
    fun wakesThePlayerOftenOnlyWhileWatched() {
        val spectrum = listening(C.ENCODING_PCM_16BIT)
        assertEquals(10_000L, spectrum.wakeWithinUs(375_000))
        assertEquals(5_000L, spectrum.wakeWithinUs(5_000))
        spectrum.on = false
        assertEquals(375_000L, spectrum.wakeWithinUs(375_000))
    }

    @Test
    fun keepsWhatIsBufferedThroughAPause() {
        val spectrum = listening(C.ENCODING_PCM_16BIT)
        val pcm = tone(1000.0, C.ENCODING_PCM_16BIT)
        spectrum.hear(pcm, 0)
        spectrum.on = false
        spectrum.hear(pcm, 0)
        assertNull(spectrum.latest)
        spectrum.on = true
        spectrum.playedTo(100_000)
        assertTrue(spectrum.latest != null)
    }

    @Test
    fun handsThePageUnsignedBins() {
        val script = Bridge.spectrum(byteArrayOf(0, 127, -128, -1))
        assertTrue(script.contains("detail: [0,127,128,255]"))
        assertTrue(script.contains("soundscape-spectrum-bins"))
    }
}
