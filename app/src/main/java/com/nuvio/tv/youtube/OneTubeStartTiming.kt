package com.nuvio.tv.youtube

import android.os.SystemClock
import android.util.Log

/**
 * When the last OneTube play was asked for: the OK press on a card, Continue Watching, or autoplay
 * moving on. The player route starts its first-frame clock from here, so "click to first frame"
 * covers the stream lookup as well as the player's own start-up. Every step logs under [TAG], and the
 * debug report includes those lines from the app's own log.
 */
internal object OneTubeStartTiming {
    const val TAG = "OneTubeStart"

    @Volatile
    private var pressedAtMs = 0L

    /** Records a play request. The latest request wins, so a lookup that failed earlier can't leave a stale start. */
    fun pressed(videoId: String, source: String) {
        pressedAtMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "play requested source=$source video=$videoId")
    }

    /** Hands the press time to the player route and clears it. Falls back to now when no press is waiting. */
    fun takeLaunchStartMs(): Long {
        val now = SystemClock.elapsedRealtime()
        val pressed = pressedAtMs
        pressedAtMs = 0L
        val start = if (pressed > 0L) pressed else now
        Log.i(TAG, "player route opened ${now - start}ms after the press (press known: ${pressed > 0L})")
        return start
    }
}
