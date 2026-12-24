package io.github.novakr12.soundscape

import org.json.JSONArray
import org.json.JSONObject

data class PinnedTarget(val node: String, val title: String)

object PinnedSync {
    const val MAX_PINNED = 50
    const val MAX_TITLE = 120

    fun isPlaylistNode(node: String): Boolean = node.startsWith("playlist:") && Car.isNode(node)

    fun sanitize(targets: List<PinnedTarget>): List<PinnedTarget> {
        val seen = linkedSetOf<String>()
        val result = ArrayList<PinnedTarget>(minOf(targets.size, MAX_PINNED))
        for (target in targets) {
            if (result.size >= MAX_PINNED) break
            val node = target.node.trim()
            if (!isPlaylistNode(node) || !seen.add(node)) continue
            val cleanTitle = target.title.trim().ifEmpty { node.removePrefix("playlist:") }.take(MAX_TITLE)
            result.add(PinnedTarget(node, cleanTitle))
        }
        return result
    }

    fun encode(targets: List<PinnedTarget>): String {
        val array = JSONArray()
        for (target in sanitize(targets)) {
            array.put(
                JSONObject()
                    .put("node", target.node)
                    .put("title", target.title),
            )
        }
        return array.toString()
    }

    fun decode(json: String?): List<PinnedTarget> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val raw = ArrayList<PinnedTarget>(minOf(array.length(), MAX_PINNED * 2))
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val node = item.optString("node").takeIf { it.isNotBlank() } ?: continue
            val title = item.optString("title")
            raw.add(PinnedTarget(node, title))
        }
        return sanitize(raw)
    }

    fun toggle(current: List<PinnedTarget>, target: PinnedTarget): List<PinnedTarget> =
        if (current.any { it.node == target.node }) {
            sanitize(current.filterNot { it.node == target.node })
        } else {
            sanitize(current + target)
        }

    fun targetNodes(pinned: List<PinnedTarget>, autoSyncLoved: Boolean): List<String> = buildList {
        if (autoSyncLoved) add(Car.LOVED)
        for (target in sanitize(pinned)) add(target.node)
    }

    fun hasWork(pinned: List<PinnedTarget>, autoSyncLoved: Boolean): Boolean =
        targetNodes(pinned, autoSyncLoved).isNotEmpty()

    fun unchecked(failed: List<String>, playlists: Set<String>?): List<String> =
        failed.filterNot { isPlaylistNode(it) && playlists != null && it !in playlists }

    fun missingTracks(fetched: List<BridgeTrack>, existingStates: Map<String, String>): List<BridgeTrack> {
        val seen = linkedSetOf<String>()
        val result = ArrayList<BridgeTrack>()
        for (track in fetched) {
            if (track.songId == null) continue
            if (!seen.add(track.trackId)) continue
            val state = existingStates[track.trackId]
            if (state == "done" || state == "waiting") continue
            result.add(track)
        }
        return result
    }
}
