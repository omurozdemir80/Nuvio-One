package com.nuvio.tv.livetv.record

import android.content.Context
import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.model.LiveChannel
import com.nuvio.tv.livetv.stalker.StalkerPlayback
import com.nuvio.tv.livetv.stalker.StalkerMediaPolicy
import com.nuvio.tv.livetv.stalker.StalkerMimeProbe
import com.nuvio.stalker.StalkerStreamRef
import com.nuvio.tv.livetv.stalker.StalkerGateway
import com.nuvio.tv.livetv.player.LiveWatching
import com.nuvio.tv.livetv.player.TsSegmenter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.nuvio.tv.livetv.data.BackgroundWork
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records Live TV channels to the device, and keeps the list of recordings.
 *
 * Each recording is a folder of short pieces with a playlist (the same format as an HLS
 * channel), so it can be watched, paused and skipped through while it's still recording. TS
 * channels are cut into pieces as they arrive ([TsSegmenter]); HLS channels' own pieces are
 * saved as they appear. A dropped connection is retried until the stop time, with the gap
 * marked so playback carries on across it.
 *
 * While anything is recording, [LiveTvRecordingService] keeps the app running in the
 * background (and the box awake, with Wi-Fi on).
 */
@Singleton
class LiveTvRecorder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefs: com.nuvio.tv.livetv.data.LiveTvPreferences,
    private val stalker: StalkerGateway,
) {
    val appContext: Context get() = context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val sessions = RecordingSessions()
    private val stopRequested = ConcurrentHashMap.newKeySet<String>()
    /** Ended here because the job didn't stop in time: when the job does end, it just goes quietly. */
    private val forced = ConcurrentHashMap.newKeySet<String>()
    /** Deleted by hand: their folder must not be written again when their job ends (save() would recreate it). */
    private val deletedIds = ConcurrentHashMap.newKeySet<String>()
    /** Catch-up downloads going on: recording id -> the provider (playlist) it's from. */
    private val catchupSources = ConcurrentHashMap<String, String>()
    /** SMB recordings being mirrored while they record. */
    private val mirrors = ConcurrentHashMap<String, SmbMirror>()

    /**
     * A catch-up download from this provider is going on. Most accounts allow one connection at
     * a time, so a second one would make the provider close the first part way through.
     */
    fun catchupBusy(sourceId: String?): Boolean = sourceId != null && sourceId in catchupSources.values

    private val _recordings = MutableStateFlow<List<LiveTvRecording>>(emptyList())
    /** Every recording, newest first. */
    val recordings: StateFlow<List<LiveTvRecording>> = _recordings.asStateFlow()

    /** The Recordings settings (where to save, what to do when space runs low), kept up to date. */
    @Volatile private var settings = com.nuvio.tv.livetv.model.LiveTvSettings()

    /** Where new recordings go: the chosen drive, or this device if it isn't plugged in. */
    fun currentStorage(): RecordingStorage.Choice = RecordingStorage.resolve(context, settings.recordingStorage)

    init {
        scope.launch {
            settings = runCatching { prefs.currentSettings() }.getOrDefault(settings)
            load()
            prefs.settings.collect { settings = it }
        }
        // A drive plugged in or taken out: its recordings appear or go from the list.
        runCatching {
            val filter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_MEDIA_MOUNTED)
                addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(android.content.Intent.ACTION_MEDIA_EJECT)
                addAction(android.content.Intent.ACTION_MEDIA_REMOVED)
                addDataScheme("file")
            }
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: android.content.Intent) { scope.launch { delay(1_500); load() } }
            }
            androidx.core.content.ContextCompat.registerReceiver(context, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    /** The recording running on [channelKey], if any. */
    fun activeFor(channelKey: String): LiveTvRecording? =
        _recordings.value.firstOrNull { it.channelKey == channelKey && it.isRecording }

    fun playlistFile(rec: LiveTvRecording): File = File(rec.dir, RecordingMedia.PLAYLIST)

    /**
     * What plays a recording: the one file it was joined into once it finished, or while it is
     * still being made (or when the join couldn't be done) its playlist.
     */
    fun mediaFile(rec: LiveTvRecording): File = RecordingMedia.mediaFile(rec)

    /** A link the player can open (recordings are served to the player on this device only). */
    fun playUrl(rec: LiveTvRecording): String =
        LiveTvRecordingServer.urlFor(
            id = rec.id,
            dir = File(rec.dir),
            smb = if (rec.smb) SmbSettings.load(context) else null,
            remoteDir = rec.shareDir,
            fileName = mediaFile(rec).name
        )

    /** Starts mirroring a new recording to the share; no-op unless it is an SMB destination. */
    private fun startMirror(storage: RecordingStorage.Choice, rec: LiveTvRecording, dir: File) {
        if (!storage.isSmb) {
            com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Recording \"${rec.title}\" saved on ${storage.label}, not the SMB share")
            return
        }
        val config = SmbSettings.load(context) ?: run {
            com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Recording \"${rec.title}\" chose the SMB share, but no share is set up: nothing will be uploaded")
            return
        }
        // Named after the show, so the folder reads as itself on a TV, a phone or a file manager.
        val mirror = SmbMirror(config, dir, RecordingMedia.showName(rec) + "/")
        mirrors[rec.id] = mirror
        mirror.start()
        SmbSpace.refresh(context, config)
    }

    /** Uploads the last pieces; returns the bytes on the share, or null when it couldn't finish. */
    private fun finishMirror(id: String): Long? {
        val mirror = mirrors.remove(id) ?: return null
        val ok = runCatching { mirror.finish() }.getOrDefault(false)
        SmbSpace.refresh(context)
        return if (ok) mirror.uploadedBytes else null
    }

    /** Roughly how much room there is where new recordings go. */
    fun freeBytes(): Long = currentStorage().freeBytes

    /**
     * The share is cleaned up too when a recording was on it (or tried to be), so a failed
     * mirror doesn't leave half a folder behind. Blocking: returns whether the share folder
     * is gone (or was never there), so a failed delete can be reported instead of silent.
     */
    private fun deleteRemote(rec: LiveTvRecording): Boolean {
        val staging = RecordingStorage.smbStagingDir(context).absolutePath + File.separator
        if (!rec.smb && !rec.dir.startsWith(staging)) return true
        val config = SmbSettings.load(context) ?: run {
            Log.w(TAG, "Deleting ${rec.id}: no SMB share set up, its share copy can't be removed")
            return false
        }
        val removed = SmbClient.deleteRecursively(config, rec.shareDir)
        if (!removed) {
            Log.w(TAG, "Deleting ${rec.id}: SMB folder ${rec.shareDir} could not be removed")
            com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                "Recording \"${rec.title}\": deleted here, but its copy on the network share could not be removed"
            )
        }
        return removed
    }

    /**
     * Starts recording [channel] from [url] until [stopAtMs]. Returns the new recording, or the
     * one already running on that channel.
     */
    fun start(
        channel: LiveChannel,
        url: String,
        title: String,
        episode: String?,
        description: String?,
        programStartMs: Long,
        programStopMs: Long,
        stopAtMs: Long,
        /** A catch-up download: it ends by itself (end of file / end of playlist); no reconnecting. */
        finite: Boolean = false,
        /** Other links to try if the first doesn't work (catch-up variants). */
        fallbacks: List<String> = emptyList(),
        /** Called once it's finished (done or failed). */
        onFinished: (LiveTvRecording) -> Unit = {},
        seriesId: String? = null,
        /** The player has just let go of this channel's connection: wait this long before connecting. */
        startDelayMs: Long = 0L,
        /**
         * Catch-up only: the link for the rest of the show, from this far in (ms). A download that
         * gets cut off carries on from there instead of stopping with part of the show.
         */
        resumeFrom: ((doneMs: Long) -> String?)? = null,
        /** Catch-up only: how long the whole download should be (show plus extra time), in seconds. */
        expectedSec: Double? = null,
        stalkerStream: StalkerStreamRef? = channel.stalkerRef,
    ): LiveTvRecording {
        if (!finite) activeFor(channel.key)?.let { return it }
        val now = System.currentTimeMillis()
        val id = "rec" + now
        val storage = currentStorage()
        if (storage.id != settings.recordingStorage) {
            val message = if (settings.recordingStorage == RecordingStorage.SMB_ID) {
                "The SMB share isn't set up, so \"$title\" is saved to this device"
            } else {
                "The drive for recordings isn't plugged in, so \"$title\" is saved to this device"
            }
            LiveTvNotice.show(message)
        }
        val dir = File(storage.dir, id).apply { mkdirs() }
        val rec = LiveTvRecording(
            id = id,
            channelKey = channel.key,
            channelName = channel.name,
            channelLogo = channel.logo,
            title = title,
            episode = episode,
            description = description,
            programStartMs = programStartMs,
            programStopMs = programStopMs,
            startedAtMs = now,
            stopAtMs = stopAtMs,
            dir = dir.absolutePath,
            seriesId = seriesId,
            fromCatchup = finite,
            expectedSec = expectedSec ?: 0.0,
            smbDir = if (storage.isSmb) RecordingMedia.showName(title, now) else null
        )
        // Not enough room to start: make room (if allowed) or say so.
        if (!ensureSpace(dir, protect = id)) {
            val failed = rec.copy(status = RecordingStatus.FAILED, endedAtMs = now, problem = "Not enough storage space to record")
            save(failed); update(failed)
            LiveTvNotice.show("Not enough storage space to record \"$title\"")
            runCatching { onFinished(failed) }
            return failed
        }
        sessions.start(rec)
        save(rec)
        update(rec)
        // One file per show: the index records where each piece went once they're joined. This
        // applies wherever the recording is kept, a USB drive or a share alike.
        JoinIndex.start(dir)
        startMirror(storage, rec, dir)
        if (finite) channel.sourceId?.let { catchupSources[id] = it }
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            // Accounts with one connection can refuse a new one while the old is still closing.
            if (startDelayMs > 0) delay(startDelayMs)
            try {
                record(rec, url, channel.headers, finite, fallbacks, onFinished, channel.sourceId, resumeFrom, expectedSec,
                    stalkerStream?.let { ref -> { stalker.prepare(channel.sourceId, ref) } })
            } finally {
                catchupSources.remove(id)
                // The job ended without finalising (cancelled in its start delay, an error
                // outside record()'s own handling): end it here rather than leave it marked
                // recording with nothing making it.
                if (sessions.get(id)?.isRecording == true && id !in deletedIds) forceFinish(id)
                sessions.finish(id)
                jobs.remove(id)
                stopServiceIfIdle()
            }
        }
        jobs[id] = job
        LiveTvRecordingService.start(context)
        job.start()
        val providerHost = runCatching { java.net.URL(url).host }.getOrNull() ?: "?"
        com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Recording \"$title\" on ${channel.name} until ${java.util.Date(stopAtMs)} (provider host $providerHost, job ${if (finite) "catch-up" else "live"})")
        return rec
    }

    /** Re-reads the local and shared recording folders (Recordings screen opened). */
    fun refresh() {
        scope.launch {
            load()
            refreshRemote(force = true)
        }
    }

    /** A share-scan entry: its dir is a placeholder with no files here, unlike our own recordings. */
    private fun isRemotePlaceholder(rec: LiveTvRecording): Boolean =
        rec.dir.startsWith(File(context.filesDir, "recordings_remote").absolutePath + File.separator)

    /** Stops a recording now (what's recorded is kept). */
    fun stop(id: String) {
        // A remote recording belongs to another TV; don't fake-stop it here. Ours is identified
        // by its local folder: a recording made here whose job has ended but whose entry still
        // says RECORDING is stuck, not remote — stop it here (forceFinish below settles it).
        val remote = _recordings.value.firstOrNull { it.id == id }
        if (remote != null && remote.smb && remote.isRecording && isRemotePlaceholder(remote) &&
            !jobs.containsKey(id) && !mirrors.containsKey(id)
        ) {
            LiveTvNotice.show("This recording is being made on another device; stop it there")
            return
        }
        stopRequested += id
        val job = jobs[id]
        // Who asked for the stop: the first app frames behind this call (a screen, a key, a lifecycle callback).
        val askedFrom = Throwable().stackTrace.drop(1).take(5)
            .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
            "Recording \"${remote?.title ?: id}\": stop asked (job running=${job != null}, listed=${remote != null}, pieces on disk=${remote?.let { playlistFileOf(File(it.dir)).exists() } ?: false}) from $askedFrom"
        )
        job?.cancel()
        // A recording stuck waiting on a dead connection (or one whose job was lost) can ignore
        // the stop: if it is still "recording" a few seconds later, end it here.
        scope.launch {
            delay(4_000)
            val stuck = _recordings.value.firstOrNull { it.id == id }?.isRecording == true
            if (stuck) forceFinish(id)
        }
    }

    private fun forceFinish(id: String) {
        val latest = sessions.get(id) ?: _recordings.value.firstOrNull { it.id == id } ?: return
        com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
            "Recording \"${latest.title}\": still recording 4 s after stop; ending it here (job running=${jobs.containsKey(id)})"
        )
        val dir = File(latest.dir)
        val hasPieces = playlistFileOf(dir).exists()
        if (hasPieces) runCatching { ensureEnded(playlistFileOf(dir)) }
        // Already on the share, before the last upload is counted.
        val previousOnShare = mirrors[id]?.uploadedBytes ?: 0L
        val done = latest.copy(
            status = if (hasPieces) RecordingStatus.DONE else RecordingStatus.FAILED,
            endedAtMs = System.currentTimeMillis(),
            sizeBytes = maxOf(dirSize(dir), previousOnShare),
            smb = previousOnShare > 0L || latest.smb,
            problem = if (hasPieces) null else "Stopped before anything was recorded"
        )
        forced += id
        save(done); update(done)
        // Joined and named before the mirror's last sync, so the share gets the one file and
        // loses the pieces it replaced.
        joinPieces(done, dir)
        finishJoin(done, dir)
        queueCommercialScan(done.id)
        // After the finished metadata is written: the mirror uploads info.json as it stands.
        finishMirror(id)
        jobs.remove(id)?.cancel()
        catchupSources.remove(id)
        stopRequested.remove(id)
        stopServiceIfIdle()
        com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Recording \"${done.title}\" was stuck; ended by hand: ${done.status}")
    }

    /** Deletes a recording (stopping it first if it's still going). */
    fun delete(id: String) {
        deletedIds += id
        val before = _recordings.value.firstOrNull { it.id == id }
        if (before != null && before.smb && before.isRecording && isRemotePlaceholder(before) && !jobs.containsKey(id)) {
            LiveTvNotice.show("This recording is being made on another device; stop it there first")
            return
        }
        stop(id)
        RecordingResume.clear(context, id)
        val rec = _recordings.value.firstOrNull { it.id == id }
        _recordings.value = _recordings.value.filterNot { it.id == id }
        rec?.let { r ->
            // In order, on one IO thread: let the mirror thread exit (it must not upload the
            // folder back after it is deleted) and the job's finalisation finish, then remove
            // the share copy, then the local folder.
            val mirror = mirrors.remove(id)
            val job = jobs[id]
            scope.launch {
                mirror?.stopAndWait(120_000L)
                runCatching { job?.join() }
                if (!deleteRemote(r)) {
                    LiveTvNotice.show("\"${r.title}\" is deleted here, but its copy on the network share could not be removed. Delete it from the share.")
                }
                runCatching { File(r.dir).deleteRecursively() }
            }
        }
        stopServiceIfIdle()
    }

    /**
     * Gives a finished recording a new label. Only its info.json changes: the media, the playlists
     * and any series rule stay where they are. A recording on the share has its copy there written
     * too. Throws with the reason when the name can't be saved.
     */
    fun rename(expected: LiveTvRecording, title: String): LiveTvRecording {
        val current = _recordings.value.firstOrNull { it.id == expected.id } ?: error("This recording is no longer available")
        val newTitle = RecordingTitles.normalized(title)
        val dir = File(current.dir)
        val local = File(dir, "info.json")
        val share = if (current.smb) SmbSettings.load(context) else null
        if (current.smb && share == null) error("The network folder isn't set up on this device")
        val remote = "${current.shareDir}/info.json"
        RecordingTitles.rename(
            expected = current,
            value = newTitle,
            read = {
                if (local.isFile) local.readText()
                else share?.let { SmbClient.readText(it, remote) } ?: error("This recording is no longer available")
            },
            replace = { text, beforeCommit ->
                if (local.isFile) {
                    RecordingTitles.replaceLocal(dir, text) {
                        beforeCommit()
                        if (share != null && !SmbClient.writeText(share, remote, text)) error("The name could not be saved on the network folder")
                    }
                } else {
                    beforeCommit()
                    if (share == null || !SmbClient.writeText(share, remote, text)) error("The name could not be saved on the network folder")
                }
            },
            stillCurrent = { _recordings.value.any { it.id == current.id && it.title == current.title } }
        )
        val renamed = current.copy(title = newTitle)
        update(renamed)
        return renamed
    }

    /** How far a move between drives has got (null when nothing is being moved). */
    data class MoveProgress(val title: String, val doneBytes: Long, val totalBytes: Long, val index: Int, val count: Int)

    private val _move = MutableStateFlow<MoveProgress?>(null)
    val move: StateFlow<MoveProgress?> = _move.asStateFlow()

    /** A combine-to-one-file job in progress. */
    data class CombineProgress(val title: String, val doneBytes: Long, val totalBytes: Long)

    private val _combine = MutableStateFlow<CombineProgress?>(null)
    val combineProgress: StateFlow<CombineProgress?> = _combine.asStateFlow()

    /**
     * Joins a finished recording's HLS segments into one `.ts`. [toShare] writes it to the
     * share's `Exports` folder; otherwise it is written next to a local/USB recording.
     */
    fun combine(id: String, toShare: Boolean) {
        val rec = _recordings.value.firstOrNull { it.id == id } ?: return
        startCombine(rec, toShare, announce = true)
    }

    /**
     * One file per show while it records: the finished pieces are appended onto the joined file
     * and removed, so a folder holds one `.ts` from the start rather than a pile of segments.
     *
     * The first pieces decide whether it can be done at all (plain TS of one stream); separate
     * picture and sound is kept as pieces. Every outcome is written to the recording report,
     * including doing nothing, so a folder of segments can be explained rather than guessed at.
     */
    private fun joinPieces(rec: LiveTvRecording, dir: File) {
        val outcome = runCatching<String?> {
            val idx = JoinIndex.decide(dir, rec) ?: return@runCatching "no index"
            when (idx.mode) {
                JoinIndex.Mode.PIECES -> "kept as pieces (separate picture and sound)"
                JoinIndex.Mode.JOIN -> {
                    val after = JoinIndex.join(dir, idx)
                    val added = after.pieces.size - idx.pieces.size
                    if (added > 0) "joined $added piece(s), ${after.pieces.size} in all" else null
                }
                null -> "waiting for the first pieces"
            }
        }
        outcome.onSuccess { line -> if (line != null) note("Recording \"${rec.title}\": $line") }
            .onFailure { note("Recording \"${rec.title}\": couldn't join its pieces (${it.message ?: it.javaClass.simpleName})") }
    }

    /** Gives the joined file its final name, and says how it went. */
    private fun finishJoin(rec: LiveTvRecording, dir: File) {
        runCatching { JoinIndex.finish(dir, rec) }
            .onSuccess { idx ->
                val file = idx?.files?.firstOrNull { it.done }?.path ?: idx?.files?.firstOrNull()?.path
                // Point the recording at its one file. Without this it would keep offering
                // index.m3u8, whose pieces the join has removed: the player asks for segments
                // that aren't there any more and waits on "Loading" for ever.
                if (file != null && rec.joinedFile != file) {
                    val updated = rec.copy(joinedFile = file)
                    save(updated)
                    update(updated)
                }
                note("Recording \"${rec.title}\": one file, ${file ?: "nothing joined"}")
            }
            .onFailure { note("Recording \"${rec.title}\": couldn't name its joined file (${it.message ?: it.javaClass.simpleName})") }
    }

    private fun startCombine(
        rec: LiveTvRecording,
        toShare: Boolean,
        announce: Boolean,
        tidyAfter: Boolean = false
    ) {
        if (_combine.value != null) {
            if (announce) LiveTvNotice.show(context.getString(R.string.iptv_rec_combine_busy))
            return
        }
        if (_move.value != null) {
            if (announce) LiveTvNotice.show("Wait for the move to finish")
            return
        }
        if (rec.isRecording) {
            if (announce) LiveTvNotice.show(context.getString(R.string.iptv_rec_combine_stop_first))
            return
        }
        if (rec.durationSec <= 0) {
            if (announce) LiveTvNotice.show(context.getString(R.string.iptv_rec_combine_no_pieces))
            return
        }
        if (toShare && !RecordingStorage.isSmbConfigured(context)) {
            if (announce) LiveTvNotice.show(context.getString(R.string.iptv_rec_combine_no_config))
            return
        }
        scope.launch {
            _combine.value = CombineProgress(rec.title, 0L, rec.sizeBytes)
            // A manual export is a copy for the user; the automatic one replaces the recording's
            // pieces with the single file, so it has to live in the recording's own folder.
            val result = RecordingCombine.combine(context, rec, toShare, inPlace = tidyAfter) { done, total ->
                _combine.value = CombineProgress(rec.title, done, total)
            }
            _combine.value = null
            result.fold(
                onSuccess = {
                    if (tidyAfter) tidyJoined(rec, it)
                    if (announce) LiveTvNotice.show(context.getString(R.string.iptv_rec_combine_done, it.destination))
                },
                onFailure = {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    // Left exactly as it was: the segments are still the only copy, so a failed
                    // join must never have touched them.
                    if (announce) LiveTvNotice.show(
                        context.getString(
                            R.string.iptv_rec_combine_failed,
                            it.message ?: it.javaClass.simpleName
                        )
                    ) else note("Recording \"${rec.title}\": couldn't join into one file (${it.message ?: it.javaClass.simpleName}); the pieces are kept")
                }
            )
        }
    }

    /**
     * Makes the joined file the recording's media, once it is confirmed to hold every byte that
     * went into it: the pieces and playlists it was made from are dropped, the joined file and
     * `info.json` stay. A recording whose joined file is short or missing keeps its pieces.
     */
    private fun tidyJoined(rec: LiveTvRecording, result: CombineResult) {
        if (!RecordingMedia.mayReplacePieces(result.destination, result.bytes, rec.dir)) {
            note(
                if (result.bytes <= 0L || !File(result.destination).isFile)
                    "Recording \"${rec.title}\": joined file didn't match the pieces; they are kept"
                else "Recording \"${rec.title}\": joined file isn't in the recording's folder; the pieces are kept"
            )
            return
        }
        val joined = File(result.destination)
        runCatching { RecordingMedia.piecesToDelete(rec.dir, joined.name).forEach { it.deleteRecursively() } }
            .onSuccess {
                // The recording stays in the list: the joined file is what it plays now, and it
                // is still the one place that recording is. Forgetting it here is what made it
                // disappear from Recordings and refuse to play.
                val updated = rec.copy(joinedFile = joined.name, sizeBytes = joined.length())
                save(updated)
                update(updated)
                note("Recording \"${rec.title}\": joined into \"${joined.name}\"; pieces removed")
            }
    }

    private fun note(line: String) = com.nuvio.tv.livetv.model.LiveTvLoadReport.add(line)

    /** The drive id a recording is on ("" for this device), or null if its drive isn't plugged in. */
    fun storageIdOf(rec: LiveTvRecording): String? =
        if (rec.smb) RecordingStorage.SMB_ID
        else RecordingStorage.choices(context)
            .filter { rec.dir.startsWith(it.dir.absolutePath + File.separator) }
            .maxByOrNull { it.dir.absolutePath.length }?.id

    /**
     * Moves finished recordings to [target] (this device or a plugged-in drive): each folder is
     * copied across, checked, and only then removed from where it was. One move at a time.
     * A recording still being recorded is left where it is.
     */
    fun moveTo(ids: List<String>, target: RecordingStorage.Choice) {
        if (_move.value != null) { LiveTvNotice.show("Already moving recordings: wait for it to finish"); return }
        if (_combine.value != null) { LiveTvNotice.show("Wait for the combine to finish"); return }
        if (target.isSmb) {
            LiveTvNotice.show("Choose the SMB share before recording; moving existing recordings there isn't supported yet")
            return
        }
        val list = ids.mapNotNull { id -> _recordings.value.firstOrNull { it.id == id } }
            .filter { !it.isRecording && !it.dir.startsWith(target.dir.absolutePath + File.separator) }
        if (list.any { it.smb }) {
            LiveTvNotice.show("SMB recordings can be moved from the share's own file manager; deleting them here removes both copies")
            return
        }
        if (list.isEmpty()) { LiveTvNotice.show("Nothing to move: already on ${target.label}"); return }
        val total = list.sumOf { dirSize(File(it.dir)) }
        if (total + MOVE_MARGIN > target.freeBytes) {
            LiveTvNotice.show("Not enough room on ${target.label}: needs ${RecordingStorage.sizeLabel(total)}, has ${RecordingStorage.sizeLabel(target.freeBytes)} free")
            return
        }
        _move.value = MoveProgress(list.first().title, 0, total, 1, list.size)
        scope.launch {
            var done = 0L
            var moved = 0
            var failure: String? = null
            try {
                for ((i, rec) in list.withIndex()) {
                    val sizeBefore = done
                    val ok = runCatching {
                        moveOne(rec, target) { copied -> _move.value = MoveProgress(rec.title, sizeBefore + copied, total, i + 1, list.size) }
                    }.getOrElse { failure = it.message ?: "something went wrong"; false }
                    if (!ok) { if (failure == null) failure = "\"${rec.title}\" couldn't be moved"; break }
                    moved++
                    done += dirSize(File(_recordings.value.firstOrNull { it.id == rec.id }?.dir ?: rec.dir))
                }
            } finally {
                _move.value = null
            }
            LiveTvNotice.show(
                when {
                    failure != null && moved == 0 -> "Couldn't move: $failure. Nothing was lost."
                    failure != null -> "Moved $moved of ${list.size} to ${target.label}. Stopped: $failure"
                    moved == 1 -> "Moved \"${list.first().title}\" to ${target.label}"
                    else -> "Moved $moved recordings to ${target.label}"
                }
            )
        }
    }

    private fun moveOne(rec: LiveTvRecording, target: RecordingStorage.Choice, onCopied: (Long) -> Unit): Boolean {
        val src = File(rec.dir)
        if (!src.isDirectory) return false
        val root = target.dir.apply { mkdirs() }
        val dst = File(root, src.name)
        if (dst.exists()) throw IllegalStateException("\"${rec.title}\" is already on ${target.label}")
        // Copied into a hidden folder first (info.json last), so a half-copy is never taken for a recording.
        val tmp = File(root, ".moving-" + src.name)
        tmp.deleteRecursively()
        tmp.mkdirs()
        var copied = 0L
        val files = src.walkTopDown().filter { it.isFile }.toList()
        val ordered = files.filter { it.name != "info.json" } + files.filter { it.name == "info.json" }
        for (f in ordered) {
            val out = File(tmp, f.relativeTo(src).path)
            out.parentFile?.mkdirs()
            f.inputStream().use { input -> out.outputStream().use { o ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    o.write(buf, 0, n)
                    copied += n
                    onCopied(copied)
                }
            } }
            if (out.length() != f.length()) { tmp.deleteRecursively(); throw IllegalStateException("the copy of \"${rec.title}\" came out the wrong size") }
        }
        if (!tmp.renameTo(dst)) { tmp.deleteRecursively(); throw IllegalStateException("couldn't finish copying to ${target.label}") }
        // The copy is complete: the list points at it, then the old one goes.
        val moved = rec.copy(dir = dst.absolutePath)
        update(moved)
        runCatching { src.deleteRecursively() }
        return true
    }

    /** Changes when a running recording stops. */
    fun extend(id: String, stopAtMs: Long) {
        val rec = sessions.get(id) ?: _recordings.value.firstOrNull { it.id == id } ?: return
        val r = rec.copy(stopAtMs = stopAtMs)
        save(r); update(r)
    }

    // ------------------------------------------------------------------ recording

    private suspend fun record(
        start: LiveTvRecording,
        firstUrl: String,
        initialHeaders: Map<String, String>,
        finite: Boolean = false,
        fallbacks: List<String> = emptyList(),
        onFinished: (LiveTvRecording) -> Unit = {},
        sourceId: String? = null,
        resumeFrom: ((doneMs: Long) -> String?)? = null,
        expectedSec: Double? = null,
        resolveStream: (suspend () -> StalkerPlayback)? = null,
    ) {
        val links = ArrayDeque((listOf(firstUrl) + fallbacks).distinct())
        /** Why a connection failed, in words, and whether watching may have caused it. */
        fun dropped(what: String): String =
            if (sourceId != null && LiveWatching.sourceId == sourceId)
                "$what while this box was playing another channel from the same provider (many accounts allow only one connection at a time)"
            else what
        var url = links.removeFirst()
        var headers = initialHeaders
        var policy: StalkerMediaPolicy? = null
        var streamMimeType: String? = null
        val dir = File(start.dir)
        var rec = start
        var problem: String? = null
        fun looksHls(link: String) = link.lowercase().substringBefore('?').endsWith(".m3u8") || link.contains("m3u8", ignoreCase = true) ||
            com.nuvio.tv.livetv.model.PlaylistSource.asksForHls(link)
        var isHls = false
        // Catch-up saved as HLS: the plain (TS) form to switch to if the HLS one sends nothing,
        // as the player does when watching (some providers' HLS replays never deliver).
        try {
            resolveStream?.invoke()?.let { stream ->
                url = stream.url; headers = stream.headers; policy = stream.policy; streamMimeType = stream.mimeType
            }
            if (streamMimeType == StalkerMimeProbe.DASH) throw java.io.IOException(StalkerMimeProbe.DASH_RECORDING_UNAVAILABLE)
            isHls = streamMimeType == StalkerMimeProbe.HLS || looksHls(url)
            val tsLink = if (finite && isHls) links.firstOrNull { !looksHls(it) } else null
            if (isHls) {
                problem = try {
                    recordHls(rec, url, headers, dir, finite, tsLink != null, { dropped(it) }, resolveStream, policy) { d, size -> rec = progress(rec, d, size) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (tsLink == null) throw e
                    HLS_SENT_NOTHING
                }
                if (problem == HLS_SENT_NOTHING && tsLink != null && rec.id !in stopRequested) {
                    com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Recording \"${rec.title}\": the HLS replay sent nothing in ${HLS_GIVE_UP_MS / 1000} s; saving the TS one instead")
                    links.remove(tsLink)
                    url = tsLink
                    isHls = false
                    problem = null
                }
            }
            if (!isHls) {
                val segmenter = TsSegmenter(dir) { _ -> }
                var first = true
                var tries = 0
                while (scope.isActive && rec.id !in stopRequested && System.currentTimeMillis() < currentStop(rec.id)) {
                    val refreshLink = !first && !finite && resolveStream != null
                    if (!first) {
                        if (finite) {
                            // A catch-up download that got cut off carries on from where it got to
                            // (a new link starting there); one that never started gets a few tries.
                            if (++tries > (if (segmenter.totalSec > 0) 10 else 3)) break
                            if (segmenter.totalSec > 0) {
                                url = resumeFrom?.invoke((segmenter.totalSec * 1000).toLong()) ?: break
                            }
                            segmenter.reconnected(); delay(3_000L * tries.coerceAtMost(5))
                        } else {
                            // A live recording reconnects until its end.
                            segmenter.reconnected(); delay(3_000)
                        }
                    }
                    first = false
                    val hadSec = segmenter.totalSec
                    try {
                        if (refreshLink) resolveStream?.invoke()?.let { stream ->
                            if (stream.mimeType == StalkerMimeProbe.DASH || stream.mimeType == StalkerMimeProbe.HLS || looksHls(stream.url))
                                throw IllegalStateException("The portal changed stream format during recording. Start a new recording.")
                            if (policy !== stream.policy) policy?.retire()
                            url = stream.url; headers = stream.headers; policy = stream.policy
                        }
                        val c = com.nuvio.tv.livetv.player.LiveHttp.open(url, headers, 30_000, policy)
                        com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                            "Recording \"${rec.title}\": stream opened, HTTP ${c.responseCode}, ${segmenter.totalSec.toInt()} s so far"
                        )
                        if (c.responseCode !in 200..299) {
                            problem = dropped("The provider answered HTTP ${c.responseCode}")
                            rec = noteProblem(rec, problem)
                            c.disconnect()
                            // Catch-up: try the other link forms.
                            if (finite && links.isNotEmpty()) url = links.removeFirst()
                            continue
                        }
                        c.inputStream.use { input ->
                            val buf = ByteArray(64 * 1024)
                            var lastSave = 0L
                            while (scope.isActive && rec.id !in stopRequested && System.currentTimeMillis() < currentStop(rec.id)) {
                                val n = input.read(buf)
                                if (n < 0) break
                                segmenter.write(buf, 0, n)
                                val now = System.currentTimeMillis()
                                if (now - lastSave > 5_000) {
                                    lastSave = now
                                    // One file per show as it records: each finished piece is
                                    // appended and removed, so the folder never fills with pieces.
                                    runCatching { joinPieces(rec, dir) }
                                    rec = progress(rec, segmenter.totalSec, dirSize(dir))
                                    if (!ensureSpace(dir, protect = rec.id)) {
                                        problem = "Storage ran out, so it stopped early"
                                        stopRequested += rec.id
                                    }
                                }
                            }
                        }
                        problem = null
                        if (finite) {
                            // The provider closed the download. That's the end only if the whole
                            // show came in: providers also close one early (another connection
                            // on the account, often the next catch-up download), and that looks
                            // the same. Short: carry on from where it got to, unless a carry-on
                            // link brought nothing new (the provider has no more of it).
                            val got = segmenter.totalSec
                            val short = expectedSec != null && got < expectedSec - SHORT_SLACK_SEC
                            val nothingNew = tries > 0 && got - hadSec < 60.0
                            if (!short || nothingNew || rec.id in stopRequested) break
                            problem = dropped("The provider closed the download early") + "; it carried on from where it got to"
                            rec = noteProblem(rec, problem)
                            com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                                "Recording \"${rec.title}\": the provider closed the download at ${got.toInt() / 60} of ${(expectedSec ?: 0.0).toInt() / 60} min; carrying on from there"
                            )
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!dir.exists() || !dir.canWrite()) {
                            // The drive it was recording to was taken out.
                            problem = "The drive it was recording to was removed"
                            break
                        }
                        problem = dropped(if (resolveStream != null) "The Stalker stream connection dropped" else "The connection dropped (${e.message ?: e.javaClass.simpleName})") + "; it reconnected where it could"
                        rec = noteProblem(rec, problem)
                        Log.w(TAG, "Recording ${rec.id}: ${if (resolveStream != null) "Stalker connection failed" else e.message}")
                        com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                            "Recording \"${rec.title}\": connection error ${e.javaClass.simpleName}: ${(e.message ?: "").replace(Regex("https?://\\S+"), "[link]").take(160)}"
                        )
                    }
                }
                segmenter.finish(ended = true)
                rec = progress(rec, segmenter.totalSec, dirSize(dir))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Stopped by hand: finish below.
        } catch (e: Exception) {
            problem = if (resolveStream != null) StalkerGateway.failureMessage(e) else e.message ?: e.javaClass.simpleName
        } finally {
            policy?.retire()
            run {
                // Already ended by [forceFinish] (and maybe deleted since): nothing more to do.
                if (forced.remove(rec.id)) {
                    stopRequested.remove(rec.id)
                    stopServiceIfIdle()
                    return@run
                }
                val byHand = rec.id in stopRequested
                val latest = sessions.get(rec.id) ?: rec
                val hasPieces = playlistFileOf(dir).exists()
                val incompleteArchive = resolveStream != null && finite && !byHand && expectedSec != null && latest.durationSec < expectedSec - SHORT_SLACK_SEC
                if (hasPieces) ensureEnded(playlistFileOf(dir))
                // How much of it is already on the share, before this last upload is counted.
                val previousOnShare = mirrors[rec.id]?.uploadedBytes ?: 0L
                val done = latest.copy(
                    status = if (hasPieces && !incompleteArchive) RecordingStatus.DONE else RecordingStatus.FAILED,
                    endedAtMs = System.currentTimeMillis(),
                    sizeBytes = maxOf(dirSize(dir), previousOnShare),
                    smb = previousOnShare > 0L || latest.smb,
                    problem = if (incompleteArchive) "The portal archive download ended before the whole programme was saved."
                    else if (hasPieces) problem?.takeIf { latest.durationSec < (latest.stopAtMs - latest.startedAtMs) / 1000.0 * 0.9 }
                    else if (byHand) "Stopped before anything was recorded"
                    else (problem ?: "Nothing could be recorded from this channel")
                )
                val listed = _recordings.value.any { it.id == done.id }
                com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                    "Recording \"${done.title}\" ending: by hand=$byHand, pieces on disk=$hasPieces, listed=$listed, problem=${problem ?: "none"}"
                )
                // Always write the final state while the folder exists, even if the list had lost this
                // recording mid-run. Before, that skipped the write, so info.json kept saying RECORDING
                // and the next startup check ended it as an app crash. A deleted recording is never
                // written back.
                val keepFolder = done.id !in deletedIds && File(done.dir).isDirectory
                if (keepFolder) save(done)
                if (listed || keepFolder) update(done)
                if (!listed && keepFolder) {
                    com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                        "Recording \"${done.title}\" had dropped out of the list while it recorded; its final state is saved and it is listed again"
                    )
                }
                // The finished metadata is written first, then this: the mirror uploads info.json
                // as it stands, so finishing it while the recording still said RECORDING left
                // the share with a recording that never ended, which is what another device
                // reads.
                //
                // One file named after the show, instead of a folder of pieces left for the user
                // to join by hand. Pieces are joined as they arrive; this gives the file its
                // final name and clears up. A recording that stopped early is joined too:
                // whatever was recorded is worth keeping as one file.
                //
                // Before the mirror's last sync, not after: the sync uploads what is here and
                // deletes from the share what has gone, so the pieces must already be joined and
                // the finished file already named by then.
                joinPieces(done, dir)
                finishJoin(done, dir)
                queueCommercialScan(done.id)
                val onShare = finishMirror(rec.id)
                jobs.remove(rec.id)
                stopRequested.remove(rec.id)
                stopServiceIfIdle()
                com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Recording \"${done.title}\" finished: ${done.status}" + (done.problem?.let { " ($it)" } ?: ""))
                // Stopped by hand before anything came in: not a failure to try again later.
                if (!(byHand && done.status == RecordingStatus.FAILED)) runCatching { onFinished(done) }
            }
        }
    }

    private fun currentStop(id: String): Long = sessions.get(id)?.stopAtMs ?: 0L

    /** Shows what's going wrong while it's still recording (Recordings shows it under the title). */
    private fun noteProblem(rec: LiveTvRecording, problem: String?): LiveTvRecording {
        val latest = sessions.get(rec.id) ?: rec
        val r = latest.copy(problem = problem)
        update(r)
        return r
    }

    private fun progress(rec: LiveTvRecording, durationSec: Double, size: Long): LiveTvRecording {
        val latest = sessions.get(rec.id) ?: rec
        val r = latest.copy(durationSec = durationSec, sizeBytes = size, problem = if (durationSec > latest.durationSec) null else latest.problem)
        save(r); update(r)
        return r
    }

    /**
     * HLS channel: saves each piece as it appears ([com.nuvio.tv.livetv.player.HlsPieces]): a live
     * channel from its newest pieces (a short lead-in, not its whole look-back window), a catch-up
     * show all of it; a separate sound stream too. Returns a problem, or null.
     */
    private suspend fun recordHls(
        rec: LiveTvRecording,
        url: String,
        headers: Map<String, String>,
        dir: File,
        finite: Boolean,
        /** There's another (TS) link to switch to: give up on HLS if it sends nothing in a while. */
        canGiveUp: Boolean,
        dropped: (String) -> String,
        resolveStream: (suspend () -> StalkerPlayback)? = null,
        initialPolicy: StalkerMediaPolicy? = null,
        onProgress: (Double, Long) -> Unit
    ): String? {
        val began = System.currentTimeMillis()
        var policy = initialPolicy
        val connect: (String, Map<String, String>) -> HttpURLConnection = { address, requestHeaders ->
            com.nuvio.tv.livetv.player.LiveHttp.open(address, requestHeaders, 30_000, policy)
        }
        val hls = com.nuvio.tv.livetv.player.HlsPieces
        val (firstText, firstUrl) = com.nuvio.tv.livetv.player.LiveHttp.fetch(url, headers, policy)
        val choice = if (hls.isMaster(firstText)) {
            hls.pick(firstUrl, firstText, null) ?: return "This channel's stream couldn't be read"
        } else null
        val videoUrl = choice?.videoUrl ?: firstUrl
        val audioUrl = choice?.audioUrl
        val video = com.nuvio.tv.livetv.player.HlsPieces.Track(videoUrl, dir, if (audioUrl != null) "v" else "", headers, connect)
        val audio = audioUrl?.let { com.nuvio.tv.livetv.player.HlsPieces.Track(it, dir, "a", headers, connect) }
        fun nothingYet() = canGiveUp && video.saved.isEmpty() && System.currentTimeMillis() - began > HLS_GIVE_UP_MS
        // A stop (or an HLS replay that's sent nothing) cuts a piece part way instead of waiting
        // for it: some providers send a whole show as one long piece, at viewing speed.
        listOfNotNull(video, audio).forEach { t ->
            t.stopNow = { rec.id in stopRequested || nothingYet() }
            t.keepCut = { rec.id in stopRequested }
        }
        val playlist = playlistFileOf(dir)
        val videoFile = if (audio != null) File(dir, "video.m3u8") else playlist
        val audioFile = File(dir, "audio.m3u8")
        var vm = if (choice == null) hls.parseMedia(firstText) else video.fetch()
        var am = audio?.fetch()
        if (vm.encrypted || am?.encrypted == true) return "This channel is encrypted and can't be recorded"
        var masterWritten = false
        // The master starts as picture only; this remembers whether the sound has been added to it.
        var masterHasAudio = false
        fun writePlaylists(ended: Boolean) {
            if (audio == null) { video.write(playlist, ended); return }
            // Picture and sound are saved as they arrive, and either can come in first (or never:
            // one broken track used to record hundreds of MB that nothing could open, because no
            // playlist was written until both had a piece). The picture is playable on its own,
            // so it appears at once; the sound joins it once it has something.
            val videoReady = video.saved.isNotEmpty()
            val audioReady = audio.saved.isNotEmpty()
            if (!videoReady && !audioReady) return
            if (audioReady) audio.write(audioFile, ended)
            if (videoReady) video.write(videoFile, ended)
            // The master names the picture first: it can't exist before the picture does, however
            // early the sound arrives.
            if (!videoReady) return
            if (!masterWritten) { hls.writeMaster(playlist, choice!!, videoFile.name, audioFile.name.takeIf { audioReady }); masterWritten = true }
            else if (audioReady && !masterHasAudio) {
                hls.writeMaster(playlist, choice!!, videoFile.name, audioFile.name)
                masterHasAudio = true
            }
        }
        var problem: String? = null
        var lastProgressAt = System.currentTimeMillis()
        var lastProgressSec = 0.0
        suspend fun refreshPortalPlaylist() {
            val fresh = resolveStream?.invoke() ?: return
            if (fresh.mimeType == StalkerMimeProbe.DASH) throw java.io.IOException(StalkerMimeProbe.DASH_RECORDING_UNAVAILABLE)
            if (policy !== fresh.policy) policy?.retire()
            policy = fresh.policy
            val (text, servedAt) = com.nuvio.tv.livetv.player.LiveHttp.fetch(fresh.url, fresh.headers, policy)
            val refreshed = if (hls.isMaster(text)) hls.pick(servedAt, text, null) else null
            if ((refreshed?.audioUrl != null) != (audio != null)) throw IllegalStateException("The portal changed its audio format during recording.")
            video.url = refreshed?.videoUrl ?: servedAt
            audio?.url = refreshed?.audioUrl ?: audio?.url.orEmpty()
            vm = if (refreshed == null) hls.parseMedia(text) else video.fetch()
            am = audio?.fetch()
            if (vm.encrypted || am?.encrypted == true) throw IllegalStateException("Encrypted portal streams cannot be recorded.")
            lastProgressAt = System.currentTimeMillis()
        }
        while (scope.isActive && rec.id !in stopRequested && System.currentTimeMillis() < currentStop(rec.id)) {
            if (nothingYet()) return HLS_SENT_NOTHING
            // A live channel starts with a short lead-in before now; a catch-up show from its start.
            // A catch-up show's list has every piece at once: each piece gets a few tries, and the
            // saved part shows (and plays) as it comes in instead of only at the end.
            val tries = if (finite) 3 else 1
            var shownAt = System.currentTimeMillis()
            val shown: (() -> Unit)? = if (!finite) null else ({
                val t = System.currentTimeMillis()
                if (t - shownAt > 5_000) {
                    shownAt = t
                    writePlaylists(ended = false)
                    onProgress(video.totalSec, dirSize(dir))
                }
            })
            video.saveNew(vm, tries, shown) { m -> if (finite) 0 else hls.startIndex(m.pieces, LIVE_LEAD_MS) }
            if (audio != null && am != null) audio.saveNew(am!!, tries, shown) { a -> if (finite) 0 else hls.matchingStart(a.pieces, video) }
            writePlaylists(ended = false)
            runCatching { joinPieces(rec, dir) }
            onProgress(video.totalSec, dirSize(dir))
            if (video.totalSec > lastProgressSec) { lastProgressSec = video.totalSec; lastProgressAt = System.currentTimeMillis() }
            else if (resolveStream != null && !finite && System.currentTimeMillis() - lastProgressAt > 20_000L) refreshPortalPlaylist()
            // A finished playlist (a catch-up show): everything's saved.
            if (finite && vm.ended) break
            delay((vm.target * 1000L / 2).coerceIn(1_000L, 6_000L))
            try {
                vm = video.fetch()
                if (audio != null) am = audio.fetch()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = dropped(if (resolveStream != null) "The Stalker stream connection dropped" else "The connection dropped (${e.message ?: e.javaClass.simpleName})") + "; it reconnected where it could"
                // A live channel's list moves on while it's away, so it starts again at the newest
                // pieces. A catch-up show's list is the same one: carry on from the last piece
                // saved (starting over saved the start of the show twice).
                if (!finite) { video.restart(); audio?.restart() } else { video.markGap(); audio?.markGap() }
                delay(3_000)
                if (resolveStream != null) refreshPortalPlaylist()
            }
        }
        if (nothingYet()) return HLS_SENT_NOTHING
        // The folder can be gone by now (the recording deleted while it was stopping).
        if (dir.exists()) writePlaylists(ended = true)
        return problem
    }

    // ------------------------------------------------------------------ list and files

    private fun playlistFileOf(dir: File) = File(dir, "index.m3u8")

    /** Adds the "finished" mark to a playlist if it hasn't got one. */
    private fun ensureEnded(playlist: File) = runCatching {
        // Picture and sound saved separately: the end mark goes in each of their playlists.
        com.nuvio.tv.livetv.player.HlsPieces.mediaPlaylists(playlist).forEach { f ->
            val text = f.readText()
            if (!text.contains("#EXT-X-ENDLIST")) f.appendText("#EXT-X-ENDLIST\n")
        }
    }

    private fun dirSize(dir: File): Long = runCatching { dir.listFiles()?.sumOf { it.length() } ?: 0L }.getOrDefault(0L)

    private fun save(rec: LiveTvRecording) {
        // Never write a deleted recording back to life, nor a still-"recording" copy over
        // the finished one forceFinish saved.
        if (rec.id in deletedIds || (rec.isRecording && rec.id in forced)) return
        runCatching {
            val dir = File(rec.dir).apply { mkdirs() }
            val tmp = File(dir, "info.json.tmp")
            tmp.writeText(rec.toJson().toString())
            val f = File(dir, "info.json")
            if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        }.onFailure {
            // Silent before: a failed write left info.json saying RECORDING with nothing to say why.
            Log.w(TAG, "Recording ${rec.id}: its info couldn't be saved", it)
            com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                "Recording \"${rec.title}\": its info couldn't be saved (${it.javaClass.simpleName}: ${(it.message ?: "").take(120)})"
            )
        }
    }

    @Synchronized
    private fun update(rec: LiveTvRecording) {
        if (rec.id in deletedIds || (rec.isRecording && rec.id in forced)) return
        sessions.update(rec)
        val list = _recordings.value.filterNot { it.id == rec.id } + rec
        _recordings.value = list.sortedByDescending { it.startedAtMs }
    }

    /**
     * Makes sure there's room to keep recording in [dir]: below 500 MB free, either deletes the
     * oldest finished recordings on that drive (if set to) or says no. [protect]: never deleted.
     */
    private fun ensureSpace(dir: File, protect: String): Boolean {
        // The share's free space is read off the main thread; unknown (0) means try anyway and
        // keep the local copy if the upload fails.
        if (currentStorage().isSmb) {
            val free = SmbSpace.freeBytes
            if (free <= 0L || free >= MIN_FREE) return true
            if (settings.recordingSpaceRule != "DELETE_OLDEST") return false
            val config = SmbSettings.load(context)
            val oldest = _recordings.value
                .filter { !it.isRecording && it.id != protect && it.smb }
                .sortedBy { it.startedAtMs }
            for (r in oldest) {
                LiveTvNotice.show("Storage is low: deleted the oldest recording, \"${r.title}\"")
                RecordingResume.clear(context, r.id)
                _recordings.value = _recordings.value.filterNot { it.id == r.id }
                runCatching { File(r.dir).deleteRecursively() }
                if (config != null) scope.launch { runCatching { SmbClient.deleteRecursively(config, r.shareDir) } }
            }
            return true
        }
        fun free() = runCatching { dir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        if (free() >= MIN_FREE) return true
        if (settings.recordingSpaceRule != "DELETE_OLDEST") return false
        val drive = dir.parentFile?.absolutePath ?: return false
        val oldest = _recordings.value
            .filter { !it.isRecording && it.id != protect && File(it.dir).parentFile?.absolutePath == drive }
            .sortedBy { it.startedAtMs }
        for (r in oldest) {
            if (free() >= MIN_FREE) break
            LiveTvNotice.show("Storage is low: deleted the oldest recording, \"${r.title}\"")
            RecordingResume.clear(context, r.id)
            _recordings.value = _recordings.value.filterNot { it.id == r.id }
            runCatching { File(r.dir).deleteRecursively() }
        }
        return free() >= MIN_FREE
    }

    /** Reads the recordings folders on every drive. Ones that were still recording when the app closed are finished off. */
    private fun load() {
        val out = ArrayList<LiveTvRecording>()
        val folders = RecordingStorage.choices(context).map { it.dir } +
            File(context.filesDir, "recordings")
        folders.distinctBy { it.absolutePath }.flatMap { root -> root.listFiles()?.filter { it.isDirectory }.orEmpty() }.forEach { d ->
            val info = File(d, "info.json")
            val rec = runCatching { LiveTvRecording.fromJson(JSONObject(info.readText()), d.absolutePath) }.getOrNull() ?: return@forEach
            if (sessions.get(rec.id) != null) return@forEach
            if (rec.isRecording && !jobs.containsKey(rec.id)) {
                // Diagnostics: a recording still marked as recording with no job here. If the app process began
                // after the recording did, the process was restarted during it; otherwise the job was lost.
                val processStart = runCatching {
                    System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime())
                }.getOrDefault(-1L)
                val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                com.nuvio.tv.livetv.model.LiveTvLoadReport.add(
                    "Recording \"${rec.title}\" was still marked recording at startup: app process began ${if (processStart > 0) clock.format(java.util.Date(processStart)) else "?"}, recording began ${clock.format(java.util.Date(rec.startedAtMs))}, jobs here: ${jobs.size}, this one has a job=${jobs.containsKey(rec.id)}, listed in memory=${_recordings.value.any { it.id == rec.id }}, stop was asked=${rec.id in stopRequested}"
                )
                Log.w("LiveTvRecorder", "Recording ${rec.id} still marked recording at startup (process began ${processStart})")
                // No session and no job here (checked above): nothing in this process is making
                // this recording, so a folder still saying RECORDING is stuck — its job ended
                // without the final write landing (reported from a device: stopped by hand, then
                // the entry refused Stop as "made on another device"). Settle it now rather than
                // at its scheduled stop: a stop asked for in this process keeps no app-closed
                // note; anything else gets the interruption note only when it is actually short.
                val settled = if (rec.id in stopRequested) {
                    rec.copy(
                        status = RecordingStatus.DONE,
                        endedAtMs = rec.endedAtMs ?: System.currentTimeMillis(),
                        problem = rec.problem
                    )
                } else {
                    RecordingMedia.afterInterruption(rec)
                }
                run {
                    val playlist = playlistFileOf(d)
                    val fixed = if (playlist.exists()) {
                        ensureEnded(playlist)
                        settled.copy(endedAtMs = d.lastModified(), sizeBytes = dirSize(d))
                    } else rec.copy(status = RecordingStatus.FAILED, problem = "The app closed before anything was recorded")
                    // A join that stopped part way: finish it, so a folder is never left half joined.
                    joinPieces(fixed, d)
                    finishJoin(fixed, d)
                    save(fixed)
                    out += fixed
                }
            } else {
                // A finished recording whose pieces were joined but that still points at its
                // playlist: point it at the one file, or the player asks for segments that are
                // gone and waits on "Loading". Older recordings and ones joined before this was
                // recorded need it too.
                val joined = runCatching { JoinIndex.read(d) }.getOrNull()
                val one = joined?.files?.firstOrNull { it.done }?.path
                    ?: joined?.files?.firstOrNull()?.path
                if (one != null && File(d, one).isFile && rec.joinedFile != one) {
                    val fixed = rec.copy(joinedFile = one)
                    save(fixed)
                    out += fixed
                } else {
                    // Joined before the VOD playlist existed: its index.m3u8 still lists the
                    // pieces, so it plays but cannot be seeked. Rewrite it once.
                    runCatching { JoinIndex.rewritePlaylist(d, rec.durationSec) }
                    out += rec
                }
            }
        }
        // A recording that is only running in memory must never be written back over what the
        // folders say: that is how a stopped show kept reading as RECORDING NOW.
        synchronized(this) {
            val running = sessions.snapshot()
            _recordings.value = (out.filterNot { o -> running.any { it.id == o.id } || o.id in deletedIds } + running.filterNot { it.id in deletedIds })
                .sortedByDescending { it.startedAtMs }
        }
        refreshRemote()
    }

    @Volatile private var remoteScanAt = 0L

    /**
     * Recordings made on another device are complete folders on the share, but this TV only knew
     * about its own. Read every `info.json` (the TV's root layout and the phone's `recordings/`
     * folder) and merge them in; a recording that also exists locally always wins.
     */
    private fun refreshRemote(force: Boolean = false) {
        val config = SmbSettings.load(context) ?: return
        val now = System.currentTimeMillis()
        if (!force && now - remoteScanAt < 30_000) return
        remoteScanAt = now
        scope.launch {
            val scanned = runCatching { readRemoteRecordings(config) }.getOrNull() ?: return@launch
            synchronized(this@LiveTvRecorder) {
                _recordings.value = RecordingCatalog.merge(
                    _recordings.value, scanned,
                    File(context.filesDir, "recordings_remote").absolutePath + File.separator,
                    sessions.snapshot(),
                ).filterNot { it.id in deletedIds }
            }
        }
    }

    /**
     * Writes a joined recording's one-entry VOD playlist onto the share, for a recording joined
     * before that playlist existed. Without it the player follows a playlist naming pieces the
     * join removed: it plays the file but has no length to seek within.
     */
    private fun rewriteRemotePlaylist(config: SmbConfig, remoteDir: String, mediaName: String, durationSec: Double) {
        val current = SmbClient.readText(config, "$remoteDir/index.m3u8").orEmpty()
        // Already pointing at the file and marked finished: nothing to do.
        if (current.contains(mediaName) && current.contains("#EXT-X-ENDLIST")) return
        runCatching {
            SmbClient.writeText(config, "$remoteDir/index.m3u8", JoinIndex.vodPlaylistText(mediaName, durationSec))
        }
    }

    private fun readRemoteRecordings(config: SmbConfig): List<LiveTvRecording> =
        listOf("", "recordings").flatMap { root ->
            SmbClient.listDirs(config, root).mapNotNull { dir ->
                // The path's last segment is the folder name; some servers return odd `name`s
                // for a subfolder listing.
                val id = dir.path.trimEnd('/').substringAfterLast('/')
                if (id.isBlank() || id.startsWith(".") || id == "Exports") return@mapNotNull null
                val remoteDir = if (root.isEmpty()) id else "$root/$id"
                val info = SmbClient.readText(config, "$remoteDir/info.json") ?: return@mapNotNull null
                // A path with no local files: playback reads the playlist and pieces from the share.
                val localDir = File(context.filesDir, "recordings_remote/$id").absolutePath
                runCatching { LiveTvRecording.fromJson(JSONObject(info), localDir) }.getOrNull()
                    // The recording's own id from info.json, not the folder name. The folder is
                    // named after the show, so using it as the id made the same recording look
                    // like two: the one made here (rec1796…) and this one (named after the show).
                    ?.copy(smb = true, dir = localDir, smbDir = remoteDir)
                    ?.let { rec ->
                        // A folder on the share that says RECORDING with no end is finished: the
                        // metadata was uploaded before the recording was closed off. Nothing here
                        // is making it (this TV would have it in `jobs`), so it would otherwise
                        // read as "recording now" forever, on every device. Settling waits until
                        // its scheduled stop has passed (plus a grace for the final upload), so a
                        // recording in progress elsewhere is never stamped here (see
                        // RecordingMedia.settledAfterReRead).
                        val fixed = RecordingMedia.settledAfterReRead(rec, isRecordingHere = jobs.containsKey(rec.id))
                        if (fixed != null) runCatching {
                            SmbClient.writeText(config, "$remoteDir/info.json", fixed.toJson().toString())
                        }
                        // Point it at the folder it was actually found in: the name comes from the
                        // folder, not an older id, so its metadata and media are read from there.
                        val settled = (fixed ?: rec).copy(smbDir = remoteDir)
                        // A recording joined into one file but still saying it has none: the
                        // player would ask for the pieces, which the join removed, and sit on
                        // "Loading". The index on the share says which file is the recording.
                        if (settled.joinedFile.isNullOrBlank() && !settled.isRecording) {
                            val index = SmbClient.readText(config, "$remoteDir/${JoinIndex.NAME}")
                            val one = index?.let { JoinIndex.parse(it.lines()) }
                                ?.files?.firstOrNull { it.done }?.path
                                ?: index?.let { JoinIndex.parse(it.lines()) }?.files?.firstOrNull()?.path
                            if (one != null) {
                                val pointed = settled.copy(joinedFile = one)
                                runCatching {
                                    SmbClient.writeText(config, "$remoteDir/info.json", pointed.toJson().toString())
                                }
                                // Joined before the VOD playlist existed: rewrite it on the share
                                // so the recording seeks. A bare .ts plays but cannot be scrubbed.
                                rewriteRemotePlaylist(config, remoteDir, one, settled.durationSec)
                                return@let pointed
                            }
                        }
                        settled
                    }
            }
        }.distinctBy { it.id }

    fun stopServiceIfIdle() {
        if (jobs.isEmpty() && sessions.isEmpty()) LiveTvRecordingService.stop(context)
    }

    private fun open(url: String, headers: Map<String, String>): HttpURLConnection =
        com.nuvio.tv.livetv.player.LiveHttp.open(url, headers, 30_000)

    private fun fetchText(url: String, headers: Map<String, String>): String =
        open(url, headers).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }


    // ---- Commercial skip -------------------------------------------------------------------
    // Finished recordings wait in line for a commercial check. One runs at a time. It pauses
    // while something plays or records, and carries on from the same place afterwards.

    private fun queuedForScan(rec: LiveTvRecording): Boolean =
        rec.commercialScanPending && rec.status == RecordingStatus.DONE

    /** Puts a finished recording in line for a commercial check, when that setting is on. */
    private fun queueCommercialScan(id: String) {
        val rec = _recordings.value.firstOrNull { it.id == id } ?: return
        if (!settings.detectCommercials || rec.status != RecordingStatus.DONE || rec.commercialScanPending) return
        val queued = rec.copy(commercialScanPending = true)
        save(queued)
        update(queued)
    }

    private fun scanBusyReason(): String =
        if (BackgroundWork.nuvioPlaying.value) "something is playing" else "something is recording"

    private suspend fun scanRecording(rec: LiveTvRecording, busy: StateFlow<Boolean>): Unit = coroutineScope {
        val dir = File(rec.dir)
        // Let joins and rapid channel changes settle before occupying a decoder.
        delay(1500)
        var edl = rec.detectedCommercials
        // -1 until a try finishes: every try failing shows "Couldn't check" on the recording.
        var found = -1
        RecordingCommercials.scanProgress.value = CommercialScanProgress.LearningLogo()
        RecordingCommercials.scanning.value = rec.id
        val began = android.os.SystemClock.elapsedRealtime()
        fun pct() = when (val progress = RecordingCommercials.scanProgress.value) {
            is CommercialScanProgress.LearningLogo -> "logo analysis (${progress.seconds} s checked)"
            CommercialScanProgress.RestartAfterLowMemory -> "restart after low memory"
            is CommercialScanProgress.Scanning -> "${(progress.fraction * 100).toInt()}%"
        }
        fun took() = ((android.os.SystemClock.elapsedRealtime() - began) / 1000).let { if (it >= 60) "${it / 60} min ${it % 60} s" else "$it s" }
        fun report(line: String) = com.nuvio.tv.livetv.model.LiveTvLoadReport.add(line)
        report("Commercial check: started \"${rec.title}\" (${(rec.durationSec / 60).toInt()} min, " +
            "${RecordingCommercialDetector.threads(context)} threads)")
        val awake = launch {
            var first = true
            busy.collect { paused ->
                RecordingCommercials.scanPaused.value = paused
                if (!first || paused) report(
                    if (paused) "Commercial check: paused at ${pct()} (${scanBusyReason()})"
                    else "Commercial check: carrying on from ${pct()}")
                first = false
                if (!paused) LiveTvRecordingService.start(context, scanning = true)
            }
        }
        try {
            var attempt = 1
            while (attempt <= 3) {
                busy.first { !it }
                try {
                    val durationMs = (rec.durationSec * 1000).toLong()
                    val sidecar = commercialSidecarBreaks(context, dir, durationMs)
                    found = if (sidecar == null) {
                        edl = RecordingCommercialDetector.scan(context, rec, busy) { RecordingCommercials.scanProgress.value = it }
                        RecordingCommercials.playbackBreaks(playlistFile(rec), edl, durationMs).size
                    } else sidecar.size
                    report("Commercial check: finished \"${rec.title}\" in ${took()}: " +
                        if (found > 0) "$found commercial break${if (found == 1) "" else "s"}" else "no commercial breaks found")
                    break
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    report("Commercial check: stopped at ${pct()} after ${took()}; it starts again from the beginning")
                    throw cancelled
                } catch (dropped: RecordingCommercialDetector.Dropped) {
                    // Not a failed try: it starts again once nothing is playing.
                    report("Commercial check: dropped at ${pct()} because ${RecordingCommercialDetector.plainReason(dropped)}; it starts again from the beginning")
                    RecordingCommercials.scanProgress.value = CommercialScanProgress.RestartAfterLowMemory
                } catch (e: Exception) {
                    Log.w(TAG, "Commercial scan attempt $attempt failed", e)
                    report("Commercial check: try $attempt of 3 failed at ${pct()} after ${took()} because " +
                        RecordingCommercialDetector.plainReason(e) +
                        if (attempt < 3) "; trying again from the beginning in ${30 * attempt} s" else "; giving up (shows Couldn't check)")
                    RecordingCommercials.scanProgress.value = CommercialScanProgress.LearningLogo()
                    if (attempt < 3) delay(30_000L * attempt)
                    attempt++
                }
            }
        } finally {
            awake.cancel()
            if (RecordingCommercials.scanning.value == rec.id) {
                RecordingCommercials.scanning.value = null
                RecordingCommercials.scanPaused.value = false
                RecordingCommercials.scanProgress.value = CommercialScanProgress.LearningLogo()
            }
        }
        currentCoroutineContext().ensureActive()
        synchronized(this@LiveTvRecorder) {
            val current = _recordings.value.firstOrNull { it.id == rec.id && it.dir == rec.dir &&
                it.startedAtMs == rec.startedAtMs && queuedForScan(it) } ?: return@coroutineScope
            if (_move.value != null) return@coroutineScope
            val completed = current.copy(commercialScanPending = false, detectedCommercials = edl,
                commercialBreakCount = if (found >= 0) found else current.commercialBreakCount,
                commercialScanFailed = found < 0)
            save(completed)
            update(completed)
        }
    }

    init {
        // A check cut off by the app closing leaves its scratch behind: say so, then start again.
        scope.launch {
            RecordingCommercialDetector.leftover(context)?.let { (title, done) ->
                com.nuvio.tv.livetv.model.LiveTvLoadReport.add("Commercial check: \"$title\" was cut off when the app last closed" +
                    (done?.let { " (at ${(it * 100).toInt()}%)" } ?: "") + "; it starts again from the beginning")
            }
        }
        // Something playing, recording or converting: a check waits (and pauses) rather than competing.
        val busy: StateFlow<Boolean> = combine(_recordings, BackgroundWork.nuvioPlaying, BackgroundWork.recordingConversionActive) { list, playing, converting ->
            playing || converting || list.any { it.isRecording }
        }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, true)
        scope.launch {
            // A move can take the folder away, so it's the one thing that stops a queue.
            combine(_recordings, prefs.settings.map { it.detectCommercials }.distinctUntilChanged(), _move) { list, enabled, moving ->
                if (!enabled || moving != null) null else list.asReversed().firstOrNull { queuedForScan(it) }
            }.distinctUntilChanged { a, b -> a?.id == b?.id && a?.dir == b?.dir && a?.startedAtMs == b?.startedAtMs }
                .collectLatest { rec ->
                    if (rec != null) try {
                        scanRecording(rec, busy)
                    } finally {
                        stopServiceIfIdle()
                    }
                }
        }
    }

    private companion object {
        const val TAG = "LiveTvRecorder"
        /** Below this much free space, recording stops (or the oldest recordings make room). */
        const val MIN_FREE = 500L * 1024 * 1024
        /** Room to leave free on the drive being moved to. */
        const val MOVE_MARGIN = 200L * 1024 * 1024
        /** A live HLS recording starts this far before now (the newest pieces), not at the channel's look-back start. */
        const val LIVE_LEAD_MS = 30_000L
        /** A catch-up HLS replay that's saved nothing after this long: switch to the TS link. */
        const val HLS_GIVE_UP_MS = 20_000L
        /** A catch-up download this much shorter than asked for was cut off (links go by the minute). */
        const val SHORT_SLACK_SEC = 120.0
        const val HLS_SENT_NOTHING = "The HLS replay sent nothing"
    }
}
