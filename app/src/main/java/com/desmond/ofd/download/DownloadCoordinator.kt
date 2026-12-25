package com.desmond.ofd.download

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import com.desmond.ofd.firmware.FirmwareDownloadGate
import com.desmond.ofd.firmware.md5OrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs the downloads of the app and shows their state through [jobs], one entry per card.
 *
 * Concurrency rules:
 *  - Multiple distinct files may download concurrently, each with its own connections.
 *  - A second download is refused while an unfinished one is for the same firmware or writes to the
 *    same document.
 *
 * Every download alternates between waiting and passes of the [DownloadEngine]. A pass is stopped
 * when the network is gone, when only a metered one is left for a download that began on another,
 * when an unmetered one takes the place of a metered one, or when Android ends the foreground
 * service. The next pass continues with what is still missing. A complete file is then verified,
 * which needs no network. The records say what has certainly reached the storage, so that the next
 * run of the app can offer to go on if this one is killed.
 */
class DownloadCoordinator internal constructor(
    /** Called when the first download needs it. */
    createEngine: () -> DownloadEngine,
    private val network: Flow<NetworkState>,
    private val records: DownloadRecords,
    private val targetFor: (Uri) -> DownloadTarget,
    private val startService: () -> Unit,
    /** Called when the notification has nothing left to tell. */
    private val hideNotification: () -> Unit = {},
    /** How long to believe that a network is dead that Android has its doubts about. */
    private val doubtfulNetworkRetryMs: Long = 5 * 60_000L,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    data class DownloadJob(
        val id: String,
        val state: DownloadState,
        /** The user knows how it ended or why it stopped, so no notification has to tell it once more. */
        val isOldNews: Boolean = false,
    )

    private val engine by lazy(createEngine)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val _jobs = MutableStateFlow<Map<String, DownloadJob>>(emptyMap())
    val jobs: StateFlow<Map<String, DownloadJob>> = _jobs.asStateFlow()

    /** The downloads that are not finished, by id. Guarded by this object. */
    private val entries = mutableMapOf<String, Entry>()
    /** Those of them that take room from the storage now, or are about to. */
    private val underWay: MutableSet<Entry> = ConcurrentHashMap.newKeySet()
    /** One for each storage, by its [Transfer.volume], so that only one download at a time asks for room there. */
    private val roomChecks = ConcurrentHashMap<Long, Mutex>()
    /** What an earlier run of the app has noted. Read before this run notes anything. */
    private val earlierRecords = scope.async { records.all() }

    init {
        scope.launch {
            val earlier = earlierRecords.await()
            // Each on its own, because a provider may take long to answer.
            earlier.map { launch { restore(it) } }.joinAll()
            // The notification of that run may still ask the user to continue what cannot be continued. If there is
            // anything else than old files by now, it is not from that run any more.
            if (earlier.isNotEmpty() && _jobs.value.values.all { it.state is DownloadState.Leftover }) hideNotification()
        }
    }

    private inner class Entry(val id: String, val request: DownloadParams) {
        val target = targetFor(request.targetUri)
        val md5 = md5OrNull(request.expectedMd5)
        lateinit var work: Deferred<DownloadState>
        @Volatile var transfer = newTransfer(replacesCopy = false)

        /** What the cards show. It has the real name of the document as soon as that is known. */
        @Volatile var params = request

        /** The document holds an incomplete file of an earlier download, which nobody wants to keep. */
        @Volatile var replacesLeftover = false

        /** A download that began on a metered network may use any. All others have to ask. */
        @Volatile var usesAnyNetwork = false

        /** The user has allowed mobile data, because there was nothing better. It ends when there is. */
        val mobileDataAllowed = MutableStateFlow(false)

        /** Why the download waits for the user. */
        val stopped = MutableStateFlow<PauseReason?>(null)

        /** Why the download waits for something else. */
        @Volatile var obstacle: PauseReason? = null
        @Volatile var connection = NetworkState(connected = false)
        @Volatile var progress = DownloadProgress(0L, request.expectedSize)
        @Volatile var bytesChecked: Long? = null
        @Volatile var repeated = false

        fun newTransfer(replacesCopy: Boolean) = Transfer(
            replacesCopy,
            onStart = { records.put(record(started = true)) },
            // One step, or the progress could be noted once more after a cancel has taken it back.
            onStored = { synchronized(records) { records.put(record(started = true, saved())) } },
        )
        fun record(started: Boolean, saved: DownloadRecords.Saved? = null) = DownloadRecords.Record(
            id, params.targetUri.toString(), params.displayName, started || replacesLeftover, saved,
        )

        /** What a later run of the app needs to go on, or null if it could not. */
        private fun saved(): DownloadRecords.Saved? {
            val parts = transfer.stored?.takeUnless { transfer.isUnwanted } ?: return null
            // A signed link is good for minutes only. Whatever has parameters may be one, unless it is a gate, which signs
            // a new link each time.
            val source = params.sourceUrl
            if (!FirmwareDownloadGate.isOplusDownloadGate(source) && source.toHttpUrlOrNull()?.query != null) return null
            return DownloadRecords.Saved(
                source, params.expectedSize, params.expectedMd5, transfer.cdnMd5, transfer.etag, parts,
                transfer.volume, transfer.hasRoom, repeated, usesAnyNetwork,
            )
        }

        /** Looks at the network, and returns what it lacks for this download. */
        fun obstacleOn(network: NetworkState): PauseReason? {
            connection = network
            if (network.isFree) mobileDataAllowed.value = false
            return when {
                !network.connected -> PauseReason.NO_NETWORK
                network.metered && !usesAnyNetwork && !mobileDataAllowed.value -> PauseReason.MOBILE_DATA_ONLY
                else -> null
            }
        }

        fun state(): DownloadState {
            val reason = stopped.value ?: obstacle
            val checked = bytesChecked
            val (_, total, speed, stalled) = progress
            return when {
                reason != null -> DownloadState.Paused(params, transfer.written, total, reason, repeated)
                checked != null -> DownloadState.Verifying(params, checked, total)
                else -> DownloadState.Active(params, transfer.written, total, speed, stalled, repeated)
            }
        }
    }

    /**
     * Schedule a new download. Returns the new id, or `null` when an unfinished download is for the
     * same firmware (matching MD5 when both provide it, otherwise matching
     * `displayName + expectedSize`) or writes to the same document. The document created for a
     * download that does not start is removed again.
     *
     * The signed download URL changes on every check, so URL-based dedup is useless — we key
     * on firmware identity instead.
     */
    @Synchronized
    fun start(params: DownloadParams): String? {
        val documentInUse = entries.values.any { it.request.targetUri == params.targetUri }
        // A cancelled download may need a while to end. It is in the way only of its own document.
        if (documentInUse || entries.values.any { it.id in _jobs.value && sameFirmware(it.request, params) }) {
            if (!documentInUse) discardUnused(params.targetUri)
            return null
        }
        val entry = Entry(UUID.randomUUID().toString(), params)
        entries[entry.id] = entry
        // The new download takes over the document. Whatever older cards say about it no longer holds.
        val outdated = _jobs.value.filterValues { it.state.describes(params.targetUri) }
        // The last notification has told how the others ended, unless some are still running. And whoever starts
        // the same firmware again knows that it failed. The size tells that, because the name on a card is the file's.
        val isAllTold = _jobs.value.values.none { it.state.isRunning }
        fun isKnown(old: DownloadState) =
            isAllTold || old is DownloadState.Failed && old.params.expectedSize == params.expectedSize
        _jobs.update {
            (it - outdated.keys).asOldNews(::isKnown) + (entry.id to DownloadJob(entry.id, entry.state()))
        }
        try {
            startService()
        } catch (e: RuntimeException) {
            entries -= entry.id
            _jobs.update { it - entry.id + outdated }
            discardUnused(params.targetUri)
            throw e
        }
        begin(entry)
        return entry.id
    }

    private fun begin(entry: Entry) {
        entry.work = scope.async { run(entry) }
        // Cleans up in a coroutine of its own, because a cancelled one may never get to run at all.
        scope.launch { finish(entry) }
    }

    /** Removes a document that was created for a download that never started. Any content it has is not ours. */
    fun discardUnused(targetUri: Uri) {
        scope.launch {
            val target = targetFor(targetUri)
            if (target.isEmpty()) target.delete()
        }
    }

    /** Stops a download and deletes its file. */
    fun cancel(id: String) {
        val entry = synchronized(this) { entries[id] } ?: return
        remove(id)
        entry.transfer.isUnwanted = true
        entry.work.cancel()
        // A slow storage can hold up the end for long. If the app is killed before that, nobody wants to go on.
        scope.launch { records.forgetProgress(id) }
    }

    /** Continues a paused download. If it was paused for its costs, this allows them. */
    @Synchronized
    fun resume(id: String) {
        val entry = entries[id] ?: return
        val paused = _jobs.value[id]?.state as? DownloadState.Paused ?: return
        try {
            startService()
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot continue", e)
            return
        }
        if (paused.reason == PauseReason.MOBILE_DATA_ONLY) entry.mobileDataAllowed.value = true
        entry.stopped.value = null
        // The button is next to the cards of all others.
        _jobs.update { jobs -> jobs.asOldNews { true } }
        publish(entry)
    }

    /** Android no longer lets the downloads run. They keep their data and wait for the user. */
    @Synchronized
    fun pauseAll() {
        entries.values.forEach {
            it.stopped.compareAndSet(null, PauseReason.TIME_LIMIT)
            publish(it)
        }
    }

    /** Removes the card of a download that is over. */
    fun dismiss(id: String) {
        when (_jobs.value[id]?.state) {
            is DownloadState.Completed, is DownloadState.Failed, is DownloadState.Leftover -> {
                remove(id)
                scope.launch { records.remove(id) }
            }
            else -> Unit
        }
    }

    /** Deletes the incomplete file that a card warns about. */
    fun deleteLeftover(id: String) {
        val leftover = _jobs.value[id]?.state as? DownloadState.Leftover ?: return
        scope.launch {
            if (targetFor(leftover.targetUri).delete()) dismiss(id)
            else show(id, leftover.copy(deletionFailed = true))
        }
    }

    private suspend fun run(entry: Entry): DownloadState {
        if (!entry.transfer.started) prepare(entry)
        while (true) {
            val end = if (entry.transfer.complete) verify(entry) else transfer(entry)
            if (end != null) return end
        }
    }

    private suspend fun prepare(entry: Entry) {
        // First of all, because a provider may take long to answer, and by then the phone may have left the network.
        entry.usesAnyNetwork = network.first().let { it.connected && it.metered }
        earlierRecords.join()
        entry.replacesLeftover = records.all().any { it.started && it.uri == entry.request.targetUri.toString() }
        entry.target.secure()
        entry.target.name()?.let { entry.params = entry.request.copy(displayName = it) }
        records.put(entry.record(started = false))
    }

    /** One pass of the engine, as soon as it may run. Returns the final state if there is nothing left to do or to try. */
    private suspend fun transfer(entry: Entry): DownloadState? {
        awaitNetwork(entry)
        // While the download was waiting, others may have taken the room. To go on would end with the loss of everything.
        if (!joinIfItFits(entry)) {
            entry.stopped.value = PauseReason.NO_SPACE
            publish(entry)
            return null
        }
        // Connections stay on the network on which they were opened, and Android keeps a metered one alive for a while.
        var isMetered = entry.connection.metered
        val blocked = combine(network, entry.mobileDataAllowed, entry.stopped) { state, _, stopped ->
            isMetered = isMetered || state.metered
            // The card follows right away, because a slow storage may hold up the end of the pass.
            entry.obstacle = entry.obstacleOn(state)
            publish(entry)
            stopped != null || entry.obstacle != null || isMetered && state.isFree
        }
        val before = entry.transfer.written
        // The network the engine has been patient with. By the time the pass is over, there may be a better one.
        var tried = entry.connection
        val outcome = runUnless(blocked) {
            engine.download(
                sourceUrl = entry.params.sourceUrl,
                target = entry.target,
                transfer = entry.transfer,
                expectedSize = entry.params.expectedSize,
                expectedMd5 = entry.md5,
                neededByOthers = { volume -> neededByOthers(entry, volume) },
                giveUpAfterMs = {
                    tried = entry.connection
                    // A login page never delivers anything. A network that did deserves the full patience.
                    val isTrusted = tried.validated || entry.transfer.written > before
                    if (isTrusted) DownloadEngine.GIVE_UP_AFTER_MS else DOUBTFUL_NETWORK_LIMIT_MS
                },
                onProgress = {
                    entry.progress = it
                    publish(entry)
                },
            )
        }
        underWay -= entry
        // Idle connections belong to the network that was there before.
        if (outcome == null) engine.closeIdleConnections()
        // Also when the pass was only interrupted. No other one could fill gaps that nobody knows.
        entry.transfer.storageFailure?.let { return DownloadState.Failed(entry.params, it) }
        when (outcome) {
            null, DownloadEngine.Outcome.Complete -> Unit
            is DownloadEngine.Outcome.Failed -> when {
                // A drive that is not plugged in still has everything. It may also have come back a moment ago.
                outcome.failure.isLostFile && (!entry.target.isStorageThere() || isAsLeft(entry) == true) ->
                    entry.stopped.value = PauseReason.NO_DRIVE
                else -> return DownloadState.Failed(entry.params, outcome.failure)
            }
            is DownloadEngine.Outcome.Stalled -> when {
                // Connected, but probably not to the internet. A change there is what the download waits for.
                // Where Android cannot tell, there may be none, so it also tries again now and then.
                !tried.validated -> {
                    entry.obstacle = PauseReason.NO_NETWORK
                    publish(entry)
                    withTimeoutOrNull(doubtfulNetworkRetryMs) { network.first { it != tried } }
                }
                entry.transfer.written > 0 -> entry.stopped.value = PauseReason.NO_DATA
                else -> return DownloadState.Failed(entry.params, DownloadFailure.NoData(outcome.detail))
            }
        }
        return null
    }

    /** What all unfinished downloads but this one will still take from the storage with this [volume]. */
    @Synchronized
    private fun neededByOthers(entry: Entry, volume: Long): Long =
        entries.values.filter { it !== entry && it.transfer.volume == volume }.sumOf { it.transfer.claim }

    /**
     * Counts a download among those that are under way, unless the storage has too little room for all of them. Those that
     * wait do not matter, or none could go on where there is room for only one.
     */
    private suspend fun joinIfItFits(entry: Entry): Boolean {
        val volume = entry.transfer.volume
        // The engine does this for a new download, once it knows the size of the package.
        if (!entry.transfer.started || entry.transfer.claim == 0L || volume == null) {
            underWay += entry
            return true
        }
        // One after the other, because the next one has to know whether this one goes on.
        return roomChecks.computeIfAbsent(volume) { Mutex() }.withLock {
            val needed = (underWay + entry).filter { it.transfer.volume == volume }.sumOf { it.transfer.claim }
            entry.target.hasRoomFor(needed).also { if (it) underWay += entry }
        }
    }

    /** Compares the complete file with its checksum. Returns null when it has to be downloaded again, or was stopped. */
    private suspend fun verify(entry: Entry): DownloadState? {
        val expected = entry.md5 ?: entry.transfer.cdnMd5
            ?: return DownloadState.Completed(entry.params, if (canRead(entry)) FileCheck.NO_CHECKSUM else FileCheck.UNREADABLE)
        entry.stopped.first { it == null }
        entry.obstacle = null
        entry.bytesChecked = 0L
        publish(entry)
        val checksum = runUnless(entry.stopped.map { it != null }) { checksumOf(entry) }
        entry.bytesChecked = null
        return when {
            checksum == null -> null
            checksum.md5 == null && !entry.target.isStorageThere() -> {
                entry.stopped.value = PauseReason.NO_DRIVE
                publish(entry)
                null
            }
            checksum.md5 == null -> DownloadState.Completed(entry.params, FileCheck.UNREADABLE)
            checksum.md5 == expected -> DownloadState.Completed(entry.params, FileCheck.VERIFIED)
            // A second copy is rarely better, so it gets one chance, and only where it costs nothing.
            // Without a network it waits, and then asks before it uses mobile data.
            entry.repeated || network.first().let { it.connected && it.metered } ->
                DownloadState.Failed(entry.params, DownloadFailure.WrongChecksum(expected, checksum.md5))
            else -> {
                entry.repeated = true
                entry.usesAnyNetwork = false
                entry.mobileDataAllowed.value = false
                entry.progress = DownloadProgress(0L, entry.progress.totalBytes)
                val first = entry.transfer
                entry.transfer = entry.newTransfer(replacesCopy = true).apply {
                    cdnMd5 = first.cdnMd5
                    sizeLeft = first.sizeLeft
                }
                records.put(entry.record(started = true))
                null
            }
        }
    }

    /** The data arrives through an open file, even after the user has deleted or moved it. */
    private fun canRead(entry: Entry): Boolean = try {
        entry.target.openForReading().close()
        true
    } catch (_: IOException) {
        false
    }

    private class Checksum(val md5: String?)

    private suspend fun checksumOf(entry: Entry): Checksum {
        repeat(2) {
            try {
                return Checksum(
                    engine.md5(entry.target) {
                        entry.bytesChecked = it
                        publish(entry)
                    },
                )
            } catch (e: IOException) {
                Log.w(TAG, "cannot read the file back", e)
            }
        }
        return Checksum(null)
    }

    /** Waits until the download may use the network, and shows what it is waiting for. */
    private suspend fun awaitNetwork(entry: Entry) {
        combine(network, entry.mobileDataAllowed, entry.stopped) { state, _, _ -> state }.first { state ->
            entry.obstacle = entry.obstacleOn(state)
            publish(entry)
            entry.obstacle == null && entry.stopped.value == null
        }
    }

    /** Runs [block], but stops it as soon as [blocked] turns true. Then the result is null. */
    private suspend fun <T : Any> runUnless(blocked: Flow<Boolean>, block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        val guard = launch { blocked.collect { if (it) work.cancel() } }
        try {
            work.await()
        } catch (_: CancellationException) {
            ensureActive()
            null
        } finally {
            guard.cancel()
        }
    }

    /** Waits for the end of a download, however it comes about, and leaves nothing incomplete behind. */
    private suspend fun finish(entry: Entry) {
        val end = try {
            entry.work.await()
        } catch (_: CancellationException) {
            null
        } catch (e: DownloadFailedException) {
            DownloadState.Failed(entry.params, e.failure)
        } catch (e: Exception) {
            Log.w(TAG, "download failed unexpectedly", e)
            DownloadState.Failed(entry.params, DownloadFailure.Unexpected("${e::class.simpleName}: ${e.message}"))
        }
        underWay -= entry
        val remains = end !is DownloadState.Completed && !discard(entry)
        when {
            !remains -> records.remove(entry.id)
            // Nobody can go on with a download that is over. What is left of it only needs a warning. But a drive that is
            // not plugged in still has everything, so the next run of the app can go on.
            entry.target.isStorageThere() -> records.put(entry.record(started = true))
        }
        val idle = synchronized(this) {
            entries -= entry.id
            when {
                // Whoever has moved or deleted the file need not be told to delete it.
                end is DownloadState.Failed -> show(entry.id, end.copy(fileRemains = remains && !end.failure.isLostFile))
                end != null -> show(entry.id, end)
                remains -> addLeftover(entry.record(started = true), deletionFailed = true)
            }
            entries.isEmpty()
        }
        // Helps the system's network indicator to clear quickly.
        if (idle) engine.closeIdleConnections()
    }

    /** Deletes the document, unless it holds a file from before the download, or one that has replaced it since. */
    private fun discard(entry: Entry): Boolean = when {
        // The open file has shown that it is deleted. The access to a document ends with it, so nobody else could tell.
        entry.transfer.storageFailure?.isLostFile == true -> true
        entry.transfer.started && isAsLeft(entry) == false -> true
        entry.transfer.started || entry.replacesLeftover || entry.target.isEmpty() -> entry.target.delete()
        else -> true
    }

    /**
     * Whether the document still has the size that the last pass has left. While nobody has it open, the user can delete
     * it and save another file under its name. Null when nobody can tell.
     */
    private fun isAsLeft(entry: Entry): Boolean? {
        val size = entry.target.size() ?: return null
        return entry.transfer.sizeLeft?.let { it == size }
    }

    /** Whether a card makes a statement about what is in [document]. */
    private fun DownloadState.describes(document: Uri): Boolean = when (this) {
        is DownloadState.Leftover -> targetUri == document
        is DownloadState.Completed -> params.targetUri == document
        is DownloadState.Failed -> fileRemains && params.targetUri == document
        else -> false
    }

    /** Looks after a file of an earlier run of the app, which was killed before it was done with it. */
    private suspend fun restore(record: DownloadRecords.Record) {
        val uri = record.uri.toUri()
        if (synchronized(this) { entries.values.any { it.request.targetUri == uri } }) return
        val target = targetFor(uri)
        // Android mounts the phone's own storage only a moment after a restart, and a drive may be plugged in later.
        while (record.saved != null && !target.isStorageThere()) delay(STORAGE_POLL_MS)
        val table = record.saved?.let { SegmentTable(it.parts) }
        val isAsItWas = table != null && target.size() == table.totalSize
        when {
            !target.exists() -> records.remove(record.id)
            // The answer may have taken so long that a new download has replaced the file, and its record.
            record !in records.all() -> Unit
            isAsItWas -> addPaused(record, record.saved, table)
            record.started -> addLeftover(record, deletionFailed = false)
            else -> {
                if (target.isEmpty()) target.delete()
                records.remove(record.id)
            }
        }
    }

    /** Takes over a download of an earlier run. It waits until the user wants it to go on from where it was saved. */
    @Synchronized
    private fun addPaused(record: DownloadRecords.Record, saved: DownloadRecords.Saved, table: SegmentTable) {
        val uri = record.uri.toUri()
        if (entries.values.any { it.request.targetUri == uri }) return
        val entry = Entry(
            record.id, DownloadParams(saved.sourceUrl, uri, record.fileName, saved.expectedSize, saved.expectedMd5),
        )
        entry.stopped.value = PauseReason.APP_CLOSED
        entry.repeated = saved.repeated
        entry.usesAnyNetwork = saved.usesAnyNetwork
        entry.progress = DownloadProgress(table.written, table.totalSize)
        entry.transfer = entry.newTransfer(replacesCopy = saved.repeated).apply {
            started = true
            segments = table
            stored = saved.parts
            sizeLeft = table.totalSize
            // Only a server without ranges gets a single one.
            usesRanges = saved.parts.size > 1
            complete = table.isComplete
            volume = saved.volume
            hasRoom = saved.hasRoom
            cdnMd5 = saved.cdnMd5
            etag = saved.etag
        }
        entries[entry.id] = entry
        _jobs.update { it + (entry.id to DownloadJob(entry.id, entry.state())) }
        begin(entry)
    }

    @Synchronized
    private fun addLeftover(record: DownloadRecords.Record, deletionFailed: Boolean) {
        val uri = record.uri.toUri()
        if (entries.values.any { it.request.targetUri == uri }) return
        val state = DownloadState.Leftover(record.fileName, uri, deletionFailed)
        _jobs.update { it + (record.id to DownloadJob(record.id, state)) }
    }

    /** One at a time for each download, or an older state could be shown in place of a newer one, and stay. */
    private fun publish(entry: Entry) = synchronized(entry) { show(entry.id, entry.state()) }

    /** Changes a card, but never brings back one that the user has removed. */
    private fun show(id: String, state: DownloadState) = _jobs.update {
        val job = it[id] ?: return@update it
        // A stopped download may still store its last bytes. Only when it goes on or ends is that news again.
        val oldReason = (job.state as? DownloadState.Paused)?.reason
        val isStillStopped = state is DownloadState.Paused && state.reason == oldReason
        it + (id to DownloadJob(id, state, job.isOldNews && isStillStopped))
    }

    private fun Map<String, DownloadJob>.asOldNews(isKnown: (DownloadState) -> Boolean) = mapValues { (_, job) ->
        if (!job.state.isRunning && isKnown(job.state)) job.copy(isOldNews = true) else job
    }

    private fun remove(id: String) {
        _jobs.update { it - id }
        if (_jobs.value.values.none { it.state.isUnfinished && !it.isOldNews }) hideNotification()
    }

    private fun sameFirmware(a: DownloadParams, b: DownloadParams): Boolean {
        // Strongest signal: matching server-supplied MD5.
        val md5 = md5OrNull(a.expectedMd5)
        val other = md5OrNull(b.expectedMd5)
        if (md5 != null && other != null) return md5 == other
        // Fallback: matching display name (model + version) and expected file size.
        return a.displayName == b.displayName && a.expectedSize == b.expectedSize
    }

    companion object {
        private const val TAG = "OFD-DL"

        /** Android already has its doubts, so silence need not last long to confirm them. */
        private const val DOUBTFUL_NETWORK_LIMIT_MS = 60_000L
        private const val STORAGE_POLL_MS = 2_000L

        @Volatile private var instance: DownloadCoordinator? = null

        /** The one coordinator of the app. */
        fun get(context: Context): DownloadCoordinator =
            instance ?: synchronized(this) { instance ?: create(context.applicationContext).also { instance = it } }

        @VisibleForTesting
        internal fun replaceWith(coordinator: DownloadCoordinator?) {
            instance = coordinator
        }

        private fun create(app: Context) = DownloadCoordinator(
            createEngine = DownloadEngine::create,
            network = networkStates(app),
            records = DownloadRecords(File(app.noBackupFilesDir, "downloads.json")),
            targetFor = { DocumentTarget(app, it) },
            startService = { app.startForegroundService(Intent(app, DownloadService::class.java)) },
            hideNotification = { NotificationManagerCompat.from(app).cancel(DownloadNotifications.NOTIFICATION_ID) },
        )
    }
}
