package com.nuvio.tv.livetv.record

import java.util.concurrent.ConcurrentHashMap

/** Job-owned state, independent of local/shared folder scans and screen lifecycles. */
internal class RecordingSessions {
    private val entries = ConcurrentHashMap<String, LiveTvRecording>()

    fun start(rec: LiveTvRecording) { entries[rec.id] = rec }
    fun get(id: String): LiveTvRecording? = entries[id]
    fun snapshot(): List<LiveTvRecording> = entries.values.toList()
    fun finish(id: String) { entries.remove(id) }
    fun isEmpty(): Boolean = entries.isEmpty()

    fun update(rec: LiveTvRecording) {
        entries.computeIfPresent(rec.id) { _, owned ->
            if (owned.dir == rec.dir) rec else owned
        }
    }
}

internal object RecordingCatalog {
    /** Ownership is determined by the local path, never by IDs seen in an earlier SMB scan. */
    fun merge(
        current: List<LiveTvRecording>,
        scanned: List<LiveTvRecording>,
        remoteRoot: String,
        active: List<LiveTvRecording>,
    ): List<LiveTvRecording> {
        val local = active + current.filter { !it.dir.startsWith(remoteRoot) }
        val ids = HashSet<String>()
        val shares = HashSet<String>()
        return (local + scanned).filter { rec ->
            if (rec.id in ids || (rec.smbDir != null && rec.shareDir in shares)) false
            else {
                ids += rec.id
                if (rec.smbDir != null) shares += rec.shareDir
                true
            }
        }.sortedByDescending { it.startedAtMs }
    }
}
