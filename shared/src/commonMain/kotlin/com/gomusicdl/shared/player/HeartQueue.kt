package com.gomusicdl.shared.player

import com.gomusicdl.shared.model.PlayMode
import com.gomusicdl.shared.model.Song

/** The regular queue is left intact while recommendations are in use. */
class HeartQueue(
    val original: List<Song>,
    private val originalIndex: Int,
    val previousMode: PlayMode,
) {
    val recommendations = mutableSetOf<String>()
    val preferredNext = mutableSetOf<String>()
    var appliedRecommendations = false
    var waitingToAdvance = false
    var requestedSeed: String? = null
    var skippedInARow = 0

    fun restore(current: Song?): Pair<List<Song>, Int> {
        if (current == null) return original to originalIndex
        val exactIndex = original.indexOfFirst { it.uniqueKey == current.uniqueKey }
        if (exactIndex >= 0) return original to exactIndex
        // Insert the current recommendation at the hand-off point without losing the original next track.
        val insertAt = (originalIndex + 1).coerceIn(0, original.size)
        return original.toMutableList().apply { add(insertAt, current) } to insertAt
    }

    fun enqueueAfterCurrent(
        queue: List<Song>,
        currentIndex: Int,
        songs: List<Song>,
    ): List<Song> {
        val split = (currentIndex + 1).coerceIn(0, queue.size)
        val upcoming = queue.drop(split)
        val kept = if (appliedRecommendations) upcoming else upcoming.filter { it.uniqueKey in preferredNext }
        val seen = (queue.take(split) + kept).mapTo(mutableSetOf()) { it.uniqueKey }
        val added = songs.filter { seen.add(it.uniqueKey) }
        if (added.isEmpty()) return queue
        appliedRecommendations = true
        recommendations += added.map { it.uniqueKey }
        return queue.take(split) + kept + added
    }
}
