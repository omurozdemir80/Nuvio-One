package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.core.debrid.DirectDebridStreamFilter
import com.nuvio.tv.core.player.DeviceMatchScore
import com.nuvio.tv.core.player.QualityRules
import com.nuvio.tv.data.local.BadStreamLinks
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A quietly-found better source: shown as a corner card, never steals focus. */
data class BetterSourceHint(
    val summary: String,
    val addonName: String,
    /** Identity of the candidate, so the hint clears when the user switches to it. */
    val streamKey: String,
)

private const val BETTER_SOURCE_MIN_MARGIN = 12.0
private const val BETTER_SOURCE_COOLDOWN_MS = 5 * 60 * 1000L
private const val BETTER_SOURCE_MAX_PER_TITLE = 3
private const val BETTER_SOURCE_VISIBLE_MS = 12_000L

/**
 * Background source hunting: source search keeps running after playback starts, and every
 * emission is already processed off the main thread. This only *scores* the pool that is
 * already there (no extra network work) and, when a candidate clearly beats what is playing,
 * leaves a passive hint. Playback, focus and the network are never disturbed for it.
 */
internal fun PlayerRuntimeController.evaluateBetterSourceCandidate(pool: List<Stream>) {
    if (!hasRenderedFirstFrame) return
    val state = _uiState.value
    if (state.showSourcesPanel || state.error != null || !state.isPlaying) return
    val failedUrl = currentStreamUrl
    if (failedUrl.isBlank()) return

    val videoKey = currentVideoId ?: contentId ?: return
    if (betterSourceHintVideoKey != videoKey) {
        betterSourceHintVideoKey = videoKey
        betterSourceHintCount = 0
        betterSourceHintLastShownMs = 0L
        betterSourceMissingLogged = false
    }
    if (betterSourceHintCount >= BETTER_SOURCE_MAX_PER_TITLE) return
    val now = System.currentTimeMillis()
    if (now - betterSourceHintLastShownMs < BETTER_SOURCE_COOLDOWN_MS) return

    val currentHash = state.currentStreamInfoHash ?: navigationArgs.infoHash
    val current = pool.firstOrNull { stream ->
        stream.getStreamUrl() == failedUrl ||
            (currentHash != null && stream.addonName == currentAddonName &&
                stream.getEffectiveInfoHash().equals(currentHash, ignoreCase = true))
    } ?: run {
        if (!betterSourceMissingLogged) {
            betterSourceMissingLogged = true
            Log.d(PlayerRuntimeController.TAG, "Better-source check skipped: playing link not in pool")
        }
        return
    }

    val rules = QualityRules.DEFAULT
    val currentFacts = DirectDebridStreamFilter.factsFor(current, rules)
    val currentScore = DeviceMatchScore.score(current, currentFacts)

    var best: Stream? = null
    var bestScore = currentScore + BETTER_SOURCE_MIN_MARGIN
    var bestSummary = ""
    for (stream in pool) {
        if (stream.isExternal() || BadStreamLinks.isBad(stream)) continue
        val url = stream.getStreamUrl()
        val hash = stream.getEffectiveInfoHash()
        if (url == failedUrl) continue
        if (currentHash != null && hash != null && hash.equals(currentHash, ignoreCase = true) &&
            stream.addonName == currentAddonName
        ) continue
        if (url.isNullOrBlank() && !stream.isDirectDebrid()) continue
        val facts = DirectDebridStreamFilter.factsFor(stream, rules)
        val score = DeviceMatchScore.score(stream, facts)
        if (score > bestScore) {
            bestScore = score
            best = stream
            bestSummary = summarizeCandidate(stream, facts)
        }
    }
    val candidate = best ?: return

    betterSourceHintCount++
    betterSourceHintLastShownMs = now
    val hint = BetterSourceHint(
        summary = bestSummary,
        addonName = candidate.addonName,
        streamKey = BadStreamLinks.keyOf(candidate),
    )
    Log.i(
        PlayerRuntimeController.TAG,
        "Better source found in background: ${candidate.addonName} score=${"%.0f".format(bestScore)} " +
            "vs current=${"%.0f".format(currentScore)} ($bestSummary)"
    )
    _uiState.update { it.copy(betterSourceHint = hint) }
    betterSourceHintJob?.cancel()
    betterSourceHintJob = scope.launch {
        delay(BETTER_SOURCE_VISIBLE_MS)
        _uiState.update { s ->
            if (s.betterSourceHint?.streamKey == hint.streamKey) s.copy(betterSourceHint = null) else s
        }
    }
}

private fun summarizeCandidate(
    stream: Stream,
    facts: DirectDebridStreamFilter.StreamFacts,
): String {
    val parts = mutableListOf<String>()
    val resValue = facts.resolution.value
    if (resValue >= 2160) parts += "2160p"
    else if (resValue >= 1080) parts += "1080p"
    else if (resValue >= 720) parts += "720p"
    else if (resValue > 0) parts += "${resValue}p"
    val audio = facts.audioTags.firstOrNull {
        it.name != "UNKNOWN"
    }?.name?.lowercase()
    if (!audio.isNullOrBlank()) parts += audio
    if (facts.visualTags.isNotEmpty()) parts += facts.visualTags.first().name
    return if (parts.isEmpty()) stream.getDisplayName().take(28) else parts.joinToString(" · ")
}

internal fun PlayerRuntimeController.clearBetterSourceHint() {
    betterSourceHintJob?.cancel()
    betterSourceHintJob = null
    if (_uiState.value.betterSourceHint != null) {
        _uiState.update { it.copy(betterSourceHint = null) }
    }
}
