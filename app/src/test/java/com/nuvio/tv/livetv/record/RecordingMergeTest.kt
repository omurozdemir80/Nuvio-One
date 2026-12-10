package com.nuvio.tv.livetv.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One recording must be listed once.
 *
 * The same recording exists twice: made here (kept under `rec1796…`), and read back off the share
 * by its folder. `readRemoteRecordings` used to take the *folder name* as the id, and the folder is
 * named after the show, so the two entries never matched and Recordings showed the show twice.
 *
 * These pin how the two lists are merged.
 */
class RecordingMergeTest {

    private fun rec(id: String, smbDir: String?, smb: Boolean = false) = LiveTvRecording(
        id = id, channelKey = "ch", channelName = "Channel", channelLogo = null,
        title = "The King of Queens", startedAtMs = 1_796_094_000_000L, stopAtMs = 1_796_095_000_000L,
        status = RecordingStatus.DONE, dir = "/recordings/$id", smb = smb, smbDir = smbDir
    )

    private val remoteRoot = "/files/recordings_remote/"

    /** The merge refreshRemote does: the production [RecordingCatalog.merge]. */
    private fun merged(local: List<LiveTvRecording>, scanned: List<LiveTvRecording>, alreadyRemote: Set<String>): List<LiveTvRecording> =
        RecordingCatalog.merge(local, scanned, remoteRoot, emptyList())

    @Test
    fun `the recording made here is not listed again from the share`() {
        val here = rec("rec1796094000000", "The King of Queens 2026-11-30 21-24")
        // Read from the share: same recording, and now carrying its own id from info.json.
        val fromShare = rec("rec1796094000000", "The King of Queens 2026-11-30 21-24", smb = true)

        assertEquals(1, merged(listOf(here), listOf(fromShare), emptySet()).size)
    }

    @Test
    fun `an older share entry stored under the folder name is still matched by folder`() {
        // info.json written before this fix kept the folder name as the id: the ids differ but
        // the folder is the same, so it is the same recording.
        val here = rec("rec1796094000000", "The King of Queens 2026-11-30 21-24")
        val oldShareEntry = rec("The King of Queens 2026-11-30 21-24", "The King of Queens 2026-11-30 21-24", smb = true)

        assertEquals(1, merged(listOf(here), listOf(oldShareEntry), emptySet()).size)
    }

    @Test
    fun `a recording only on the share is still listed`() {
        // Made on another TV: nothing here to match it against, so it must appear.
        val other = rec("rec1700000000000", "Made on the other TV", smb = true)

        assertEquals(1, merged(emptyList(), listOf(other), emptySet()).size)
    }

    @Test
    fun `two different recordings are both listed`() {
        val a = rec("rec1", "Show A", smb = true)
        val b = rec("rec2", "Show B", smb = true)

        assertEquals(2, merged(emptyList(), listOf(a, b), emptySet()).size)
    }

    @Test
    fun `a local recording already known to be from the share is not duplicated`() {
        // Listed as a remote (placeholder-dir) entry by an earlier scan; the fresh scan
        // replaces it rather than adding a second copy beside it.
        val here = rec("rec1796094000000", "The King of Queens", smb = true)
            .copy(dir = "/files/recordings_remote/The King of Queens")
        val fromShare = rec("rec1796094000000", "The King of Queens", smb = true)
            .copy(dir = "/files/recordings_remote/The King of Queens")

        assertEquals(1, merged(listOf(here), listOf(fromShare), setOf("rec1796094000000")).size)
    }

    @Test
    fun `a recording being made here is never replaced by its share copy`() {
        // Regression: the mirror uploads the folder while it records, the scan then matched
        // it by folder and swapped the local entry for the share's placeholder one (nonexistent
        // local dir, stale state) — and a scan that found nothing dropped the entry altogether,
        // which the recorder reads as "stop now".
        val active = rec("rec1", "Show A").copy(status = RecordingStatus.RECORDING, dir = "/recordings/rec1")
        val fromShare = rec("rec1", "Show A", smb = true).copy(dir = "/files/recordings_remote/Show A")

        val out = RecordingCatalog.merge(listOf(active), listOf(fromShare), remoteRoot, listOf(active))

        assertEquals(1, out.size)
        assertEquals("/recordings/rec1", out[0].dir)
        assertTrue(out[0].isRecording)
    }

    @Test
    fun `an active recording survives a scan that finds nothing on the share`() {
        val active = rec("rec1", "Show A").copy(status = RecordingStatus.RECORDING, dir = "/recordings/rec1")

        val out = RecordingCatalog.merge(listOf(active), emptyList(), remoteRoot, listOf(active))

        assertEquals(listOf(active), out)
    }

    @Test
    fun `a share entry from an earlier scan is replaced by the fresh scan`() {
        val stale = rec("rec9", "Show B", smb = true)
            .copy(dir = "/files/recordings_remote/Show B", title = "stale copy")
        val fresh = rec("rec9", "Show B", smb = true)
            .copy(dir = "/files/recordings_remote/Show B", title = "fresh copy")

        val out = RecordingCatalog.merge(listOf(stale), listOf(fresh), remoteRoot, emptyList())

        assertEquals(1, out.size)
        assertEquals("fresh copy", out[0].title)
    }
}
