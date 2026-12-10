package com.nuvio.tv.livetv.record

import java.io.EOFException
import java.io.File
import java.io.OutputStream

/**
 * Copies a fixed snapshot of a local recording file.
 *
 * A recording that is still being written is only ever appended to (the join), so when the
 * share already holds the first bytes of that snapshot the upload resumes there instead of
 * truncating the remote copy back to zero and starting again — which is what made a mirrored
 * file's size visibly reset while a recording was in progress. A failed append may have
 * written a few more bytes than the last stamp recorded, so the resume offset comes from the
 * length actually on the share, passed in as [remoteLength].
 */
internal object RecordingUpload {
    fun copy(
        local: File,
        length: Long,
        remoteLength: Long?,
        openOutput: (append: Boolean) -> OutputStream,
    ) {
        require(length >= 0)
        val offset = remoteLength?.takeIf { it in 0..length } ?: 0L
        local.inputStream().use { input ->
            if (input.channel.size() < length) throw EOFException("Recording changed before upload")
            if (remoteLength == length) return
            input.channel.position(offset)
            openOutput(offset > 0).use { output ->
                val buffer = ByteArray(256 * 1024)
                var remaining = length - offset
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read < 0) throw EOFException("Recording ended during upload")
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }
        }
    }
}
