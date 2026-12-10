package com.nuvio.tv.livetv.record

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/**
 * Copying a recording snapshot to the share.
 *
 * A growing joined file used to be re-uploaded from scratch on every mirror pass: the remote
 * copy was truncated to zero and rewritten, so its size visibly reset while recording, and a
 * share that hiccuped part-way through an upload lost the bytes it already had. These pin the
 * snapshot copy: resume from what is on the share, and only ever the bytes the snapshot named.
 */
class RecordingUploadTest {

    private fun local(bytes: ByteArray): File {
        val dir = Files.createTempDirectory("recording-upload").toFile()
        return File(dir, "joined.ts.part").apply { writeBytes(bytes) }
    }

    @Test
    fun `a new file is copied whole`() {
        val file = local("0123456789".toByteArray())
        val remote = ByteArrayOutputStream()
        var appended = true

        RecordingUpload.copy(file, file.length(), null) { append -> appended = append; remote }

        assertFalse(appended)
        assertEquals("0123456789", remote.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `a partial remote copy is resumed, not restarted`() {
        val file = local("0123456789".toByteArray())
        val remote = ByteArrayOutputStream()
        remote.write("0123".toByteArray()) // an earlier attempt got this far, then failed
        var appended = false

        RecordingUpload.copy(file, file.length(), 4L) { append -> appended = append; remote }

        assertTrue(appended)
        assertEquals("0123456789", remote.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `a remote copy longer than the snapshot is rewritten from the start`() {
        val file = local("01234".toByteArray())
        val remote = ByteArrayOutputStream()
        var appended = true

        RecordingUpload.copy(file, file.length(), 99L) { append -> appended = append; remote }

        assertFalse(appended)
        assertEquals("01234", remote.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `an already complete remote copy is not touched`() {
        val file = local("01234".toByteArray())

        RecordingUpload.copy(file, file.length(), file.length()) {
            throw AssertionError("must not open the remote file")
        }
    }

    @Test
    fun `only the snapshot bytes are copied from a still growing file`() {
        val file = local("0123456789".toByteArray())
        val remote = ByteArrayOutputStream()

        RecordingUpload.copy(file, 5L, null) { remote }

        assertEquals("01234", remote.toString(Charsets.UTF_8.name()))
    }
}
