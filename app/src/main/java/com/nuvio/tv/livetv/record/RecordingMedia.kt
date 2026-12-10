package com.nuvio.tv.livetv.record

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Which file a recording plays from, and what the join leaves behind.
 *
 * Kept apart from the recorder so both answers can be checked without a device: getting them
 * wrong is what made a joined recording vanish from Recordings and refuse to play.
 */
internal object RecordingMedia {

    /** The name of the folder a manual export goes to, beside the recordings. */
    const val EXPORTS = "Exports"

    /** The playlist a recording is written to while it is being made. */
    const val PLAYLIST = "index.m3u8"

    /** The recording's metadata, which every folder keeps so it reads as a recording. */
    const val INFO = "info.json"

    /**
     * What the player has to read a recording's media as. A joined recording is one MPEG-TS file;
     * anything else is a playlist that keeps growing. Handing the file to the playlist parser is
     * what made a joined recording fail with "Input does not start with the #EXTM3U header".
     */
    fun mimeFor(url: String): String =
        if (url.substringBefore('?').lowercase().endsWith(".ts")) "video/mp2t"
        else "application/vnd.apple.mpegurl"

    private val invalidName = Regex("""[\\/:*?"<>|\p{Cntrl}]""")

    /**
     * The name a recording is published under, on the share and for the joined `.ts`: the show
     * and when it was recorded, so it reads as itself on a TV, a phone or a file manager. The
     * recordings folder used to be named after the internal id (`rec1796062805069`), which told
     * nobody what it was.
     */
    fun showName(rec: LiveTvRecording): String = showName(rec.title, rec.startedAtMs)

    fun showName(title: String, startedAtMs: Long): String {
        val clean = title.trim()
            .replace(invalidName, "_")
            .trim('_', ' ', '.')
            .take(80)
            .ifBlank { "Recording" }
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date(startedAtMs))
        return "$clean $stamp"
    }

    /** The recording's file: the show and its episode (or when it was recorded), then `.ts`. */
    fun fileName(rec: LiveTvRecording): String = RecordingNames.fileName(RecordingNames.baseName(rec), 1)

    /** How long after a recording's scheduled stop its final metadata may still be on its way. */
    const val SETTLE_GRACE_MS = 600_000L

    /**
     * What to take a stored recording for, given whether anything here is actually making it.
     *
     * It can only be "recording now" if a job is running for it. Anything else was finished
     * while its metadata still said RECORDING — the share can be written before the recording is
     * closed off — and would otherwise read as "recording now" forever, on every device.
     *
     * But a folder still saying RECORDING is also exactly what a recording in progress on
     * *another* device looks like: the mirror uploads metadata as it stands, all the way
     * through. Settling that at once stamps a healthy recording "app closed before it
     * finished" on the share, where every device then reads it. So settling waits until the
     * scheduled stop has passed (plus [SETTLE_GRACE_MS] for the recorder's final upload to
     * land), and a recording that has most of the show settles without the app-closed note:
     * all that was missed was the last upload, not the recording itself.
     *
     * Returns the corrected recording, or null when the stored one is already right — or is
     * still within its scheduled time, and may be being made elsewhere.
     */
    fun settledAfterReRead(
        rec: LiveTvRecording,
        isRecordingHere: Boolean,
        now: Long = System.currentTimeMillis()
    ): LiveTvRecording? {
        if (!rec.isRecording || isRecordingHere) return null
        if (rec.stopAtMs > now - SETTLE_GRACE_MS) return null
        return rec.copy(
            status = RecordingStatus.DONE,
            endedAtMs = rec.endedAtMs ?: rec.stopAtMs.takeIf { it > 0L } ?: now,
            problem = earlyStopProblem(rec)
        )
    }

    /**
     * A recording this device was making when its process died: no job can resume it, so it is
     * finished now, whatever its scheduled stop. The app-closed note applies only when the
     * recording is actually short; one that had nearly finished when the process died is
     * settled without it.
     */
    fun afterInterruption(
        rec: LiveTvRecording,
        now: Long = System.currentTimeMillis()
    ): LiveTvRecording = rec.copy(
        status = RecordingStatus.DONE,
        endedAtMs = rec.endedAtMs ?: now,
        problem = earlyStopProblem(rec)
    )

    /** The app-closed note, only when less than most of the scheduled recording is there. */
    private fun earlyStopProblem(rec: LiveTvRecording): String? {
        if (rec.problem != null) return rec.problem
        val plannedSec = when {
            rec.stopAtMs > rec.startedAtMs -> (rec.stopAtMs - rec.startedAtMs) / 1000.0
            rec.expectedSec > 0.0 -> rec.expectedSec
            else -> 0.0
        }
        return if (plannedSec > 0.0 && rec.durationSec < plannedSec * 0.9) {
            "The app closed before it finished, so it stops early"
        } else {
            null
        }
    }

    /**
     * The file [rec] plays from: the single file its pieces were joined into when it finished,
     * otherwise its playlist (still recording, or the join couldn't be done).
     */
    fun mediaFile(rec: LiveTvRecording, exists: (File) -> Boolean = { it.isFile }): File {
        // A joined recording plays through its playlist: it names the one file and marks it
        // finished, which is what gives the player a duration and a seek map. A bare MPEG-TS
        // plays but cannot be scrubbed. The join rewrites index.m3u8 to point at the joined file.
        val playlist = File(rec.dir, PLAYLIST)
        if (rec.joinedFile != null) return playlist
        val joined = rec.joinedFile?.let { File(rec.dir, it) }
        if (rec.smb) return joined ?: playlist
        if (joined != null && exists(joined)) return joined
        return playlist
    }

    /**
     * Whether the join's output may replace the recording's pieces: it has to be the size the
     * join reported, and it has to be inside the recording's own folder. A file anywhere else
     * is a copy (a manual export), so the pieces stay.
     */
    fun mayReplacePieces(joinedPath: String, reportedBytes: Long, recDir: String): Boolean {
        val joined = File(joinedPath)
        if (reportedBytes <= 0L) return false
        if (!joined.isFile || joined.length() != reportedBytes) return false
        return joined.parentFile?.absolutePath == File(recDir).absolutePath
    }

    /**
     * What the join leaves in the recording's folder: its joined file and `info.json`. Anything
     * else in there was one of the pieces it was made from.
     */
    fun piecesToDelete(recDir: String, joinedName: String): List<File> =
        File(recDir).listFiles()
            ?.filter { it.name != joinedName && it.name != INFO }
            ?.toList()
            .orEmpty()
}
