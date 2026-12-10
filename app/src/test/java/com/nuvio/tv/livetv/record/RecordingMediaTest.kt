package com.nuvio.tv.livetv.record

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A recording joined into one `.ts` has to stay the recording.
 *
 * The first version of the join wrote the file to a sibling `Exports` folder and then deleted
 * the recording's folder, which also dropped it from the list: Recordings still showed the
 * show, and Watch answered "That recording can't be played" because there was no playlist and
 * no entry left to find. These check the two decisions that caused it.
 */
class RecordingMediaTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun rec(dir: File, joined: String? = null) = LiveTvRecording(
        id = "r1",
        channelKey = "ch",
        channelName = "Channel",
        channelLogo = null,
        title = "Death in Paradise",
        startedAtMs = 0L,
        stopAtMs = 1L,
        status = RecordingStatus.DONE,
        durationSec = 60.0,
        dir = dir.absolutePath,
        joinedFile = joined
    )

    @Test
    fun `a joined recording plays through its playlist, which names its single file`() {
        val dir = tmp.newFolder("rec")
        File(dir, "info.json").writeText("{}")
        File(dir, "Death in Paradise.ts").writeText("media")

        val file = RecordingMedia.mediaFile(rec(dir, "Death in Paradise.ts"))

        // The playlist gives the player a duration and a seek map; a bare .ts cannot be scrubbed.
        assertEquals(RecordingMedia.PLAYLIST, file.name)
        assertEquals(dir.absolutePath, file.parentFile?.absolutePath)
    }

    @Test
    fun `a recording that is still being made plays its playlist`() {
        val dir = tmp.newFolder("rec")
        File(dir, "info.json").writeText("{}")
        File(dir, "index.m3u8").writeText("#EXTM3U\n")

        val file = RecordingMedia.mediaFile(rec(dir))

        assertEquals(RecordingMedia.PLAYLIST, file.name)
    }

    @Test
    fun `a joined file that went missing falls back to the playlist`() {
        val dir = tmp.newFolder("rec")
        File(dir, "index.m3u8").writeText("#EXTM3U\n")

        val file = RecordingMedia.mediaFile(rec(dir, "gone.ts"))

        assertEquals(RecordingMedia.PLAYLIST, file.name)
    }

    @Test
    fun `the join's file replaces the pieces only when it is whole and inside the recording`() {
        val dir = tmp.newFolder("rec")
        val joined = File(dir, "Death in Paradise.ts").apply { writeText("0123456789") }

        assertTrue(RecordingMedia.mayReplacePieces(joined.absolutePath, 10L, dir.absolutePath))
        // Wrong size: the join stopped part way, so the pieces are the only complete copy.
        assertFalse(RecordingMedia.mayReplacePieces(joined.absolutePath, 11L, dir.absolutePath))
        assertFalse(RecordingMedia.mayReplacePieces(joined.absolutePath, 0L, dir.absolutePath))
    }

    @Test
    fun `an export somewhere else is a copy, so the pieces stay`() {
        val dir = tmp.newFolder("rec")
        val exports = File(tmp.root, RecordingMedia.EXPORTS).apply { mkdirs() }
        val joined = File(exports, "Death in Paradise.ts").apply { writeText("0123456789") }

        assertFalse(RecordingMedia.mayReplacePieces(joined.absolutePath, 10L, dir.absolutePath))
    }

    @Test
    fun `the join keeps the file and the recording's metadata, and drops only the pieces`() {
        val dir = tmp.newFolder("rec")
        File(dir, "info.json").writeText("{}")
        File(dir, "index.m3u8").writeText("#EXTM3U\n")
        File(dir, "000001.ts").writeText("a")
        File(dir, "000002.ts").writeText("b")
        val joined = File(dir, "Death in Paradise.ts").apply { writeText("ab") }

        val doomed = RecordingMedia.piecesToDelete(dir.absolutePath, joined.name).map { it.name }.sorted()

        // What makes the folder a recording, and the media it now holds, are never touched.
        assertEquals(listOf("000001.ts", "000002.ts", RecordingMedia.PLAYLIST), doomed)
        assertTrue(joined.exists())
        assertTrue(File(dir, RecordingMedia.INFO).exists())
    }

    private fun liveRec(startedAtMs: Long, stopAtMs: Long, durationSec: Double) = LiveTvRecording(
        id = "r1",
        channelKey = "ch",
        channelName = "Channel",
        channelLogo = null,
        title = "Death in Paradise",
        startedAtMs = startedAtMs,
        stopAtMs = stopAtMs,
        status = RecordingStatus.RECORDING,
        durationSec = durationSec,
        dir = "/rec"
    )

    @Test
    fun `a share recording still within its scheduled time is not settled`() {
        val rec = liveRec(startedAtMs = 1_000_000L, stopAtMs = 4_600_000L, durationSec = 600.0)

        // The share copy says RECORDING all the way through a recording made elsewhere;
        // settling it now would stamp a healthy recording as stopped early.
        assertNull(RecordingMedia.settledAfterReRead(rec, isRecordingHere = false, now = 4_500_000L))
    }

    @Test
    fun `a share recording just past its stop is left for the final upload`() {
        val rec = liveRec(startedAtMs = 1_000_000L, stopAtMs = 4_600_000L, durationSec = 3_300.0)

        assertNull(RecordingMedia.settledAfterReRead(rec, isRecordingHere = false, now = 4_900_000L))
    }

    @Test
    fun `a share recording past its stop grace settles clean when most of it is there`() {
        val rec = liveRec(startedAtMs = 1_000_000L, stopAtMs = 4_600_000L, durationSec = 3_300.0)

        val settled = RecordingMedia.settledAfterReRead(rec, isRecordingHere = false, now = 5_260_000L)

        // Only the final metadata upload was missed, so no app-closed note.
        assertEquals(RecordingStatus.DONE, settled?.status)
        assertEquals(4_600_000L, settled?.endedAtMs)
        assertNull(settled?.problem)
    }

    @Test
    fun `a share recording past its stop grace settles with the app-closed note when short`() {
        val rec = liveRec(startedAtMs = 1_000_000L, stopAtMs = 4_600_000L, durationSec = 600.0)

        val settled = RecordingMedia.settledAfterReRead(rec, isRecordingHere = false, now = 5_260_000L)

        assertEquals(RecordingStatus.DONE, settled?.status)
        assertEquals("The app closed before it finished, so it stops early", settled?.problem)
    }

    @Test
    fun `a recording made here is never settled from a re-read`() {
        val rec = liveRec(startedAtMs = 1_000_000L, stopAtMs = 4_600_000L, durationSec = 600.0)

        assertNull(RecordingMedia.settledAfterReRead(rec, isRecordingHere = true, now = 9_999_999L))
    }

    @Test
    fun `an interrupted recording settles now, with the note only when short`() {
        val short = liveRec(startedAtMs = 1_000_000L, stopAtMs = 4_600_000L, durationSec = 600.0)
        val nearlyDone = liveRec(startedAtMs = 1_000_000L, stopAtMs = 4_600_000L, durationSec = 3_420.0)

        val settledShort = RecordingMedia.afterInterruption(short, now = 1_600_000L)
        val settledDone = RecordingMedia.afterInterruption(nearlyDone, now = 4_420_000L)

        assertEquals(RecordingStatus.DONE, settledShort.status)
        assertEquals("The app closed before it finished, so it stops early", settledShort.problem)
        assertEquals(1_600_000L, settledShort.endedAtMs)
        assertEquals(RecordingStatus.DONE, settledDone.status)
        assertNull(settledDone.problem)
    }
}
