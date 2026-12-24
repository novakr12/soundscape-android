package io.github.novakr12.soundscape

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import kotlin.random.Random

class ShuffleTest {
    @Test
    fun shufflesOnlyTheSongsStillToCome() {
        val upcoming = listOf("c", "d", "e", "f", "g", "h")
        val mixed = Shuffle.shuffled(upcoming, Random(7))
        assertNotEquals(upcoming, mixed)
        assertEquals(upcoming.sorted(), mixed.sorted())
    }

    @Test
    fun putsSongsBackInOrderWithNewOnesLast() {
        assertEquals(listOf("c", "e", "x"), Shuffle.restored(listOf("c", "d", "e"), listOf("x", "e", "c")))
        assertEquals(listOf("a", "b", "a"), Shuffle.restored(listOf("a", "b", "a"), listOf("b", "a", "a")))
    }

    @Test
    fun restoresLargeQueueWithDuplicatesAndExtrasInLinearTime() {
        val total = 5_000
        val base = (0 until total).map { "t$it" } + "t10"
        val shuffled = base.reversed() + "extra-added"
        val restored = Shuffle.restored(base, shuffled)
        assertEquals(total + 2, restored.size)
        assertEquals(base, restored.subList(0, total + 1))
        assertEquals("extra-added", restored.last())
    }
}
