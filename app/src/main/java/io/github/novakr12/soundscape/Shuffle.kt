package io.github.novakr12.soundscape

import kotlin.random.Random

object Shuffle {
    fun <T> shuffled(upcoming: List<T>, random: Random = Random.Default): List<T> = upcoming.shuffled(random)

    fun <T> restored(original: List<T>, upcoming: List<T>): List<T> {
        val slots = HashMap<T, ArrayDeque<Int>>(upcoming.size)
        upcoming.forEachIndexed { idx, item ->
            slots.getOrPut(item) { ArrayDeque() }.addLast(idx)
        }
        val used = BooleanArray(upcoming.size)
        val out = ArrayList<T>(upcoming.size)
        for (wanted in original) {
            val idx = slots[wanted]?.removeFirstOrNull() ?: continue
            used[idx] = true
            out.add(upcoming[idx])
        }
        upcoming.forEachIndexed { idx, item ->
            if (!used[idx]) out.add(item)
        }
        return out
    }
}
