package com.nuvio.app.features.downloads

import com.nuvio.app.core.automation.AutomationStubs
import com.nuvio.app.core.automation.AutomationTestMode
import com.nuvio.app.core.logging.InAppLogger
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.download_failed
import nuvio.composeapp.generated.resources.downloads_error_finalize_file_failed
import nuvio.composeapp.generated.resources.downloads_error_open_partial_file_failed
import nuvio.composeapp.generated.resources.downloads_error_partial_file_not_open
import nuvio.composeapp.generated.resources.downloads_error_write_partial_file_failed
import nuvio.composeapp.generated.resources.network_request_failed_http
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSLock
import platform.Foundation.NSThread
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSData
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLSessionDownloadTaskResumeData
import platform.Foundation.NSURLSessionTaskStateCanceling
import platform.Foundation.NSURLSessionTaskStateCompleted
import platform.Foundation.NSURLSessionTaskStateSuspended
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.writeToFile
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDownloadDelegateProtocol
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSUserDefaults
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.valueForHTTPHeaderField
import platform.UIKit.UIApplication
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

private const val BACKGROUND_SESSION_IDENTIFIER = "com.nuvio.app.downloads"
internal const val DOWNLOAD_RESOURCE_TIMEOUT_SECONDS = 24.0 * 60.0 * 60.0
private const val LEGACY_DOWNLOAD_REQUEST_TIMEOUT_SECONDS = 60.0
private const val PROGRESS_MIN_INTERVAL_SECONDS = 0.5
private const val PROGRESS_MIN_BYTE_DELTA = 512L * 1024L

private val backgroundSessionCompletionHandlers = mutableMapOf<String, () -> Unit>()

/**
 * Addon subtitles are fetched alongside the video. The download itself runs on a background
 * NSURLSession with no coroutine of its own, so the subtitle fetch gets a scope here and is
 * tracked per download so cancelling the download cancels it too.
 */
private val subtitlePreparationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val subtitlePreparationJobs = mutableMapOf<String, Job>()

@OptIn(ExperimentalForeignApi::class)
private fun prepareDownloadSubtitles(downloadId: String, request: DownloadPlatformRequest) {
    subtitlePreparationJobs.remove(downloadId)?.cancel()
    val destinationUri = resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
        NSURL.fileURLWithPath("$downloadsDirectory/${request.destinationFileName}").absoluteString
    } ?: return
    val job = subtitlePreparationScope.launch {
        try {
            DownloadSubtitles.prepare(request.item, destinationUri)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Bundled subtitles are best effort; never fail the video download over them.
        }
    }
    subtitlePreparationJobs[downloadId] = job
    job.invokeOnCompletion { subtitlePreparationJobs.remove(downloadId) }
}

private fun cancelDownloadSubtitles(downloadId: String) {
    subtitlePreparationJobs.remove(downloadId)?.cancel()
}

fun handleDownloadsBackgroundEvents(
    identifier: String,
    completionHandler: () -> Unit,
) {
    backgroundSessionCompletionHandlers[identifier] = completionHandler
    IosBackgroundDownloadCoordinator.ensureSessionCreated()
    com.nuvio.app.features.diagnostics.nuvioRecordHeat("session")
}

/** willResignActive: move every transfer onto the background session while still in the foreground. */
fun prepareDownloadsForAppBackground() {
    IosForegroundDownloads.prepareForBackground()
}

fun pauseDownloadsForAppBackground() {
    IosForegroundDownloads.onAppEnteredBackground()
}

private fun legacyDownloadsEnabled(): Boolean {
    DownloadsSettingsRepository.ensureLoaded()
    return DownloadsSettingsRepository.legacyDownloads.value
}

@OptIn(ExperimentalForeignApi::class)
internal actual object DownloadsPlatformDownloader {
    // A running task's bytes live only in its resume data, which carries the task's cellular rule.
    // So a transfer started under Wi-Fi-only stays Wi-Fi-only until it finishes, even after mobile
    // data is allowed; restarting it under the new rule would discard its progress.
    actual val restartKeepsProgress: Boolean
        get() = legacyDownloadsEnabled()

    actual fun start(
        request: DownloadPlatformRequest,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
        onFailure: (message: String) -> Unit,
        onPaused: () -> Unit,
        onQueued: () -> Unit,
    ): DownloadsTaskHandle {
        if (AutomationTestMode.isActive && !AutomationStubs.isLocalClip(request.sourceUrl)) {
            AutomationStubs.noteBlockedNetwork()
            onFailure("Download blocked during automation")
            return object : DownloadsTaskHandle {
                override fun cancel() = Unit
            }
        }
        prepareDownloadSubtitles(request.item.id, request)
        IosForegroundDownloads.ensureObserver()
        IosTransferControl.allow(request.item.id)
        val callbacks = DownloadCallbacks(
            onProgress = { downloaded, total -> onMainThread { onProgress(downloaded, total) } },
            onSuccess = { uri, total -> onMainThread { onSuccess(uri, total) } },
            onFailure = { message -> onMainThread { onFailure(message) } },
        )
        IosBackgroundDownloadCoordinator.openOrStart(request, callbacks)
        return IosDownloadsTaskHandle(request.item.id)
    }

    actual fun pauseRunningTransfer(item: DownloadItem) {
        // Cap 0 suspends this task. The foreground writer keeps the .part file.
        // A background task is cancelled with resume data, including one the session
        // still holds after this process dropped its map entry. The off window then moves no bytes.
        IosTransferControl.suppress(item.id)
        IosForegroundDownloads.cancel(item.id)
        IosBackgroundDownloadCoordinator.cancelDownload(item.id)
    }

    actual fun restoreItem(item: DownloadItem): DownloadItem {
        iosFinishedFileOrNull(item)?.let { return it }
        if (IosLinkRejected.take(item.id) && item.status == DownloadStatus.Downloading) {
            return item.copy(needsLinkRefresh = true)
        }
        val partLength = iosPartFileLength(item.fileName)
        val bytes = resumedByteCount(item.downloadedBytes, partLength)
        val kept = if (bytes == item.downloadedBytes) item else item.copy(downloadedBytes = bytes)
        if (kept.status != DownloadStatus.Paused) {
            // A lock used to mark this Paused, so the next open did not continue.
            return kept
        }
        val action = chooseIosResume(
            IosResumeSignals(
                userPaused = true,
                systemTaskStillRunning = false,
                partLength = partLength,
                resumeBlobExists = iosResumeBlobExists(item.fileName),
            ),
        )
        if (action == IosResumeAction.StayPaused) {
            IosBackgroundDownloadCoordinator.cancelLiveSystemTask(item.id)
        }
        return kept
    }

    actual fun pauseRestoredItem(item: DownloadItem) = Unit

    actual fun clearUnfinishedTransfers() = Unit

    actual fun removeFile(localFileUri: String?): Boolean {
        if (localFileUri.isNullOrBlank()) return false
        return resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val path = localFileUri.toLocalPath() ?: return@withAccess false
            if (NSFileManager.defaultManager.fileExistsAtPath(path)) {
                return@withAccess removePathIfExists(path)
            }

            val fileName = path.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return@withAccess false
            removePathIfExists("$downloadsDirectory/$fileName")
        }
    }

    /**
     * Deletes a finished file wherever it may be: the saved path, then `<folder>/<name>` in the
     * active (custom) folder and in the default one. Whatever holds the file open (preview reader,
     * analysis, audio capture, a player) is told to let go first, or iOS keeps the space in use.
     * Checked afterwards: a file that is still there, or was found nowhere, is not "deleted".
     */
    actual fun removeFileVerified(candidates: List<String?>, fileName: String): FileDeleteOutcome {
        val names = buildList {
            fileName.trim().takeIf { it.isNotBlank() && !it.contains('/') }?.let(::add)
            candidates.forEach { uri ->
                uri?.trim()?.takeIf { it.startsWith("file:") || it.startsWith("/") }
                    ?.toLocalPath()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }.distinct()
        val active = resolveDownloadsBaseDirectory()
        val defaultDir = downloadsDirectoryPath()
        return active.withAccess { activeDir ->
            val paths = buildList {
                candidates.forEach { uri ->
                    val path = uri?.trim()?.takeIf { it.startsWith("file:") || it.startsWith("/") }?.toLocalPath()
                    if (path != null) add(path)
                }
                names.forEach { name ->
                    add("$activeDir/$name")
                    add("$defaultDir/$name")
                }
            }.distinct()
            val manager = NSFileManager.defaultManager
            val existing = paths.filter { manager.fileExistsAtPath(it) }
            existing.forEach { path ->
                releaseHeldDownloadFile(path)
                manager.removeItemAtPath(path, null)
            }
            when {
                existing.any { manager.fileExistsAtPath(it) } -> FileDeleteOutcome.StillThere
                existing.isNotEmpty() -> FileDeleteOutcome.Deleted
                else -> FileDeleteOutcome.NotFound
            }
        }
    }

    /** The row is being deleted: stop every writer and cancel without keeping resume data. */
    actual fun discardTransfer(downloadId: String) {
        cancelDownloadSubtitles(downloadId)
        IosTransferControl.suppress(downloadId)
        IosForegroundDownloads.cancel(downloadId)
        IosBackgroundDownloadCoordinator.cancelWithoutResumeData(downloadId)
    }

    actual fun removePartialFile(destinationFileName: String): Boolean =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val destinationPath = "$downloadsDirectory/$destinationFileName"
            NSURL.fileURLWithPath(destinationPath).absoluteString?.let { uri ->
                DownloadSubtitleStorage(uri).remove()
            }
            IosBackgroundDownloadCoordinator.discardResumeData(destinationFileName)
            IosDeferredPartialRename.clearFileName(destinationFileName)
            removePathIfExists("$destinationPath.part")
        }

    actual fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? {
        // A file URL that already exists is playable even when the downloads
        // folder bookmark cannot be opened. Checking it inside that scope
        // dropped the fixture clip, and the next-episode tap then searched
        // the network instead of playing the file.
        existingFileUrl(localFileUri)?.let { return it }
        return resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val fileName = destinationFileName.trim().takeIf { it.isNotBlank() }
                ?: localFileUri?.toLocalPath()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: return@withAccess null
            val currentPath = "$downloadsDirectory/$fileName"
            if (NSFileManager.defaultManager.fileExistsAtPath(currentPath)) {
                NSURL.fileURLWithPath(currentPath).absoluteString ?: "file://$currentPath"
            } else {
                null
            }
        }
    }

    actual fun openDownloadsDirectory(): Boolean =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val fileUrl = NSURL.fileURLWithPath(downloadsDirectory).absoluteString
                ?.takeIf { it.startsWith("file://") }
                ?: return@withAccess false
            val url = NSURL(string = "shareddocuments://" + fileUrl.removePrefix("file://"))
            val application = UIApplication.sharedApplication
            if (!application.canOpenURL(url)) return@withAccess false

            application.openURL(
                url = url,
                options = emptyMap<Any?, Any>(),
                completionHandler = null,
            )
            true
        }

    actual fun readPartialPrefix(destinationFileName: String, maxBytes: Int): ByteArray {
        if (maxBytes <= 0 || destinationFileName.isBlank()) return ByteArray(0)
        return resolveDownloadsBaseDirectory().withAccess { directory ->
            val partial = "$directory/$destinationFileName.part"
            val finished = "$directory/$destinationFileName"
            val path = when {
                NSFileManager.defaultManager.fileExistsAtPath(partial) -> partial
                NSFileManager.defaultManager.fileExistsAtPath(finished) -> finished
                else -> return@withAccess ByteArray(0)
            }
            readFilePrefix(path, maxBytes)
        }
    }

    actual fun updatePartialTarget(
        downloadId: String,
        fileName: String,
        totalBytes: Long?,
        downloadRunning: Boolean,
    ) {
        IosPartialPlaybackServer.update(
            downloadId = downloadId,
            fileName = fileName,
            totalBytes = totalBytes,
            running = downloadRunning,
        )
    }

    actual fun playableBytesOnDisk(destinationFileName: String): Long? =
        destinationFileName.takeIf { it.isNotBlank() }?.let(::iosPartialBytesOnDisk)

    actual fun partialPlaybackUrl(downloadId: String): String? = IosPartialPlaybackServer.url(downloadId)

    actual fun finishPartialPlayback(downloadId: String): String? = finishIosPartialPlayback(downloadId)

    actual fun retryCount(downloadId: String): Int = IosDownloadRetries.attempts(downloadId)

    actual fun bytesAtLastFailure(downloadId: String): Long? = IosDownloadRetries.bytesAtLastFailure(downloadId)
}

/**
 * The repository's rows, line and slots are changed on the main thread only. The session
 * delegates call back on their own queues; a row list rebuilt there from an older copy undid a
 * status the main thread had just set (a row left Waiting with a running transfer, or
 * Downloading with none).
 */
private inline fun onMainThread(crossinline block: () -> Unit) {
    if (NSThread.isMainThread) block() else dispatch_async(dispatch_get_main_queue()) { block() }
}

@OptIn(ExperimentalForeignApi::class)
private fun readFilePrefix(path: String, maxBytes: Int): ByteArray {
    if (maxBytes <= 0) return ByteArray(0)
    val file = fopen(path, "rb") ?: return ByteArray(0)
    return try {
        val buffer = ByteArray(maxBytes)
        val read = buffer.usePinned { pinned ->
            fread(pinned.addressOf(0), 1uL, maxBytes.convert(), file).toInt()
        }
        if (read <= 0) ByteArray(0) else buffer.copyOf(read)
    } finally {
        fclose(file)
    }
}

private class IosDownloadsTaskHandle(
    private val downloadId: String,
) : DownloadsTaskHandle {
    override fun cancel() {
        cancelDownloadSubtitles(downloadId)
        IosTransferControl.suppress(downloadId)
        IosForegroundDownloads.cancel(downloadId)
        IosBackgroundDownloadCoordinator.cancelDownload(downloadId)
    }
}

internal class DownloadCallbacks(
    val onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    val onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
    val onFailure: (message: String) -> Unit,
)

/** Bookkeeping for one in-flight NSURLSessionDownloadTask, alive only as long as this process is. */
private class ActiveDownload(
    val request: DownloadPlatformRequest,
    val taskIdentifier: ULong,
    var callbacks: DownloadCallbacks?,
    /** The cellular rule this transfer runs under; resume data keeps it. */
    val allowsCellular: Boolean,
    val resumedFromData: Boolean = false,
    var retriedWithoutRange: Boolean = false,
    var deliberatelyCancelled: Boolean = false,
    var afterStop: (() -> Unit)? = null,
    var lastProgressBytes: Long = -1L,
    var lastProgressTimestampSeconds: Double = 0.0,
)

@OptIn(ExperimentalForeignApi::class)
internal val IosBackgroundDownloadCoordinator: IosBackgroundDownloadCoordinatorImpl by lazy {
    IosBackgroundDownloadCoordinatorImpl()
}

/** 0.25 is NSURLSessionTaskPriorityLow. 0.5 is the default. */
internal var lowPriorityTransfers: Boolean = false

internal actual object DownloadTransferPriority {
    actual fun setLowPriority(low: Boolean) {
        lowPriorityTransfers = low
        IosBackgroundDownloadCoordinator.setTaskPriority(if (low) 0.25f else 0.5f)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal class IosBackgroundDownloadCoordinatorImpl : NSObject(), NSURLSessionDownloadDelegateProtocol {
    private var session: NSURLSession? = null
    private val activeDownloads = mutableMapOf<String, ActiveDownload>()
    private val tasksByDownloadId = mutableMapOf<String, NSURLSessionDownloadTask>()

    private val pendingPauses = mutableMapOf<String, PendingPause>()
    private val openLock = NSLock()
    private val pendingOpens = mutableMapOf<String, PendingOpen>()

    private class PendingPause(val fileName: String) {
        var discard: Boolean = false
        var deferredStart: (() -> Unit)? = null
    }

    private class PendingOpen(
        val request: DownloadPlatformRequest,
        var callbacks: DownloadCallbacks,
    )

    fun setTaskPriority(priority: Float) {
        tasksByDownloadId.values.forEach { task -> task.priority = priority }
    }

    fun ensureSessionCreated(): NSURLSession {
        session?.let { return it }
        val configuration = NSURLSessionConfiguration.backgroundSessionConfigurationWithIdentifier(
            BACKGROUND_SESSION_IDENTIFIER,
        ).apply {
            val policy = speedFirstBackgroundSessionPolicy
            timeoutIntervalForResource = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS
            // A session that already exists cannot change this. New tasks also set priority.
            discretionary = policy.discretionary || lowPriorityTransfers
            allowsCellularAccess = policy.allowsCellularAccess
            sessionSendsLaunchEvents = policy.sendsLaunchEvents
            // Queued files are all submitted before the app leaves the foreground; the session
            // itself keeps the two-at-a-time limit and starts the next one while locked.
            HTTPMaximumConnectionsPerHost = MAX_ACTIVE_DOWNLOADS.toLong()
        }
        val created = NSURLSession.sessionWithConfiguration(
            configuration = configuration,
            delegate = this,
            delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 },
        )
        session = created
        return created
    }

    /**
     * On open, ask session `com.nuvio.app.downloads` which tasks are still there.
     * A live task is reattached. A new request is started only when that task is gone.
     */
    fun openOrStart(request: DownloadPlatformRequest, callbacks: DownloadCallbacks) {
        val downloadId = request.item.id
        if (adoptInProcess(downloadId, callbacks)) return
        openLock.lock()
        val existing = pendingOpens[downloadId]
        if (existing != null) {
            existing.callbacks = callbacks
            openLock.unlock()
            return
        }
        pendingOpens[downloadId] = PendingOpen(request, callbacks)
        openLock.unlock()
        ensureSessionCreated().getAllTasksWithCompletionHandler { tasks ->
            openLock.lock()
            val pending = pendingOpens.remove(downloadId)
            openLock.unlock()
            if (pending == null) return@getAllTasksWithCompletionHandler
            applyOpenChoice(pending.request, pending.callbacks, tasks)
        }
    }

    /** A user-paused download must not keep a relaunched system task. */
    fun cancelLiveSystemTask(downloadId: String) {
        ensureSessionCreated().getAllTasksWithCompletionHandler { tasks ->
            val live = findLiveDownloadTask(tasks, downloadId, sourceUrl = null) ?: return@getAllTasksWithCompletionHandler
            if (activeDownloads[downloadId] != null) return@getAllTasksWithCompletionHandler
            live.cancel()
        }
    }

    fun reconcileAfterOpen() {
        val tracked = activeDownloads.keys.toList()
        if (tracked.isEmpty()) return
        ensureSessionCreated().getAllTasksWithCompletionHandler { tasks ->
            tracked.forEach { downloadId ->
                val active = activeDownloads[downloadId] ?: return@forEach
                if (active.deliberatelyCancelled) return@forEach
                if (IosForegroundDownloads.isRunning(downloadId)) return@forEach
                val partLength = iosPartFileLength(active.request.destinationFileName)
                val live = findLiveDownloadTask(tasks, downloadId, active.request.sourceUrl)
                val action = chooseIosResume(
                    IosResumeSignals(
                        userPaused = IosTransferControl.isSuppressed(downloadId),
                        systemTaskStillRunning = live != null,
                        partLength = partLength,
                        resumeBlobExists = iosResumeBlobExists(active.request.destinationFileName),
                    ),
                )
                when (action) {
                    IosResumeAction.Reattach -> if (live != null) {
                        reportReattachedBytes(downloadId, live, partLength)
                    }
                    IosResumeAction.StayPaused -> Unit
                    // A restart fetches bytes again: through the same space gate as any start.
                    IosResumeAction.RangeFromPrefix -> if (live == null && DownloadsRepository.admitRestart(downloadId)) {
                        restartTracked(downloadId, active, partLength)
                    }
                    IosResumeAction.StartAtZero -> if (live == null && partLength <= 0L && DownloadsRepository.admitRestart(downloadId)) {
                        restartTracked(downloadId, active, 0L)
                    }
                }
            }
        }
    }

    private fun applyOpenChoice(
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks,
        tasks: List<*>?,
    ) {
        val downloadId = request.item.id
        if (IosTransferControl.isSuppressed(downloadId)) return
        if (adoptInProcess(downloadId, callbacks)) return
        // Finished while the app was relaunched in the background: the file is already in place.
        iosFinishedFileOrNull(request.item)?.let { finished ->
            IosBackgroundTaskFiles.forget(downloadId)
            callbacks.onSuccess(finished.localFileUri.orEmpty(), finished.totalBytes)
            return
        }
        val partLength = iosPartFileLength(request.destinationFileName)
        val resumeBlobExists = iosResumeBlobExists(request.destinationFileName)
        val live = findLiveDownloadTask(tasks, downloadId, request.sourceUrl)
        val action = chooseIosResume(
            IosResumeSignals(
                userPaused = request.item.status == DownloadStatus.Paused,
                systemTaskStillRunning = live != null,
                partLength = partLength,
                resumeBlobExists = resumeBlobExists,
            ),
        )
        when (action) {
            IosResumeAction.StayPaused -> Unit
            IosResumeAction.Reattach -> live?.let { task ->
                reattachLiveTask(downloadId, request, task, callbacks, partLength)
            }
            IosResumeAction.RangeFromPrefix -> beginFresh(request, callbacks, partLength)
            IosResumeAction.StartAtZero -> beginFresh(
                request,
                callbacks,
                rangeStart = if (resumeBlobExists) null else 0L,
            )
        }
    }

    private fun adoptInProcess(downloadId: String, callbacks: DownloadCallbacks): Boolean {
        val existing = activeDownloads[downloadId]
        if (existing != null) {
            existing.callbacks = callbacks
            return true
        }
        if (IosForegroundDownloads.isRunning(downloadId)) {
            IosForegroundDownloads.replaceCallbacks(downloadId, callbacks)
            return true
        }
        return false
    }

    private fun reattachLiveTask(
        downloadId: String,
        request: DownloadPlatformRequest,
        task: NSURLSessionDownloadTask,
        callbacks: DownloadCallbacks,
        partLength: Long,
    ) {
        if (task.taskDescription.isNullOrBlank()) {
            task.taskDescription = downloadId
        }
        IosBackgroundTaskFiles.remember(downloadId, request.destinationFileName)
        val existing = activeDownloads[downloadId]
        if (existing != null) {
            existing.callbacks = callbacks
            reportReattachedBytes(downloadId, task, partLength)
            return
        }
        if (IosForegroundDownloads.isRunning(downloadId)) return
        if (!IosWriterOwnership.acquire(downloadId, DownloadWriterKind.Background)) return
        activeDownloads[downloadId] = ActiveDownload(
            request = request,
            taskIdentifier = task.taskIdentifier,
            callbacks = callbacks,
            allowsCellular = task.originalRequest?.allowsCellularAccess ?: mobileDataAllowed(),
        )
        tasksByDownloadId[downloadId] = task
        reportReattachedBytes(downloadId, task, partLength)
        if (task.state == NSURLSessionTaskStateSuspended) {
            task.resume()
        }
    }

    private fun reportReattachedBytes(
        downloadId: String,
        task: NSURLSessionDownloadTask,
        partLength: Long,
    ) {
        val offset = maxOf(partLength.coerceAtLeast(0L), resumeOffset(task))
        val received = task.countOfBytesReceived.coerceAtLeast(0L)
        val total = task.countOfBytesExpectedToReceive.takeIf { it > 0L }?.let { offset + it }
        activeDownloads[downloadId]?.callbacks?.onProgress(offset + received, total)
    }

    private fun restartTracked(downloadId: String, active: ActiveDownload, rangeStart: Long) {
        val callbacks = active.callbacks
        activeDownloads.remove(downloadId)
        tasksByDownloadId.remove(downloadId)
        startOrResume(downloadId, active.request, rangeStart, callbacks)
    }

    private fun beginFresh(
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks,
        rangeStart: Long?,
    ) {
        val downloadId = request.item.id
        val partLength = iosPartFileLength(request.destinationFileName)
        val safeRange = if (rangeStart != null && rangeStart <= 0L && partLength > 0L) {
            partLength
        } else {
            rangeStart
        }
        // Resume data means bytes in the system temp file: continue that task in the background
        // instead of starting the in-app writer, which threw the resume data (and those bytes) away.
        if (rangeStart == null && iosResumeBlobExists(request.destinationFileName) &&
            !IosForegroundDownloads.isRunning(downloadId)
        ) {
            startOrResume(downloadId, request, null, callbacks)
            return
        }
        if (IosForegroundDownloads.shouldUseForeground()) {
            stopKeepingPartial(downloadId) {
                if (IosTransferControl.isSuppressed(downloadId)) return@stopKeepingPartial
                if (!IosForegroundDownloads.start(request, callbacks)) {
                    callbacks.onFailure(
                        runBlocking { getString(Res.string.downloads_error_finalize_file_failed) },
                    )
                }
            }
            return
        }
        val handedOff = IosForegroundDownloads.handoffToBackground(downloadId) { size ->
            if (IosTransferControl.isSuppressed(downloadId)) return@handoffToBackground
            val offset = if (size > 0L) size else safeRange
            startOrResume(downloadId, request, offset, callbacks)
        }
        if (!handedOff) {
            startOrResume(downloadId, request, safeRange, callbacks)
        }
    }

    private fun findLiveDownloadTask(
        tasks: List<*>?,
        downloadId: String,
        sourceUrl: String?,
    ): NSURLSessionDownloadTask? {
        if (tasks == null) return null
        for (entry in tasks) {
            val task = entry as? NSURLSessionDownloadTask ?: continue
            if (!taskMatchesDownload(task, downloadId, sourceUrl)) continue
            when (task.state) {
                NSURLSessionTaskStateCanceling, NSURLSessionTaskStateCompleted -> continue
                else -> return task
            }
        }
        return null
    }

    private fun taskMatchesDownload(
        task: NSURLSessionTask,
        downloadId: String,
        sourceUrl: String?,
    ): Boolean {
        val description = task.taskDescription
        if (!description.isNullOrBlank()) return description == downloadId
        if (sourceUrl.isNullOrBlank()) return false
        return task.originalRequest?.URL?.absoluteString == sourceUrl
    }

    fun activeDownloadIds(): List<String> = activeDownloads.keys.toList()

    /** Bytes the live background task for [downloadId] has fetched, or null when it has none. */
    fun bytesReceivedByTask(downloadId: String): Long? {
        if (activeDownloads[downloadId]?.deliberatelyCancelled != false) return null
        return tasksByDownloadId[downloadId]?.countOfBytesReceived
    }

    fun peek(downloadId: String): Pair<DownloadPlatformRequest, DownloadCallbacks?>? {
        val active = activeDownloads[downloadId] ?: return null
        return active.request to active.callbacks
    }

    /**
     * Cancels the background task without appending its temp file.
     * [afterStop] runs once the task is gone and this writer has released the file.
     */
    fun stopKeepingPartial(downloadId: String, afterStop: () -> Unit) {
        val active = activeDownloads[downloadId]
        if (active == null) {
            afterStop()
            return
        }
        active.deliberatelyCancelled = true
        active.afterStop = afterStop
        discardResumeData(active.request.destinationFileName)
        val task = tasksByDownloadId[downloadId]
        if (task == null) {
            activeDownloads.remove(downloadId)
            IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
            active.afterStop = null
            afterStop()
            return
        }
        task.cancel()
    }

    fun startOrResume(
        downloadId: String,
        request: DownloadPlatformRequest,
        rangeStart: Long?,
        callbacks: DownloadCallbacks?,
        notBeforeSeconds: Long = 0L,
    ): Boolean {
        val existing = activeDownloads[downloadId]
        if (existing != null) {
            existing.callbacks = callbacks ?: existing.callbacks
            return true
        }

        pendingPauses[downloadId]?.let { pending ->
            pending.deferredStart = { startOrResume(downloadId, request, rangeStart, callbacks, notBeforeSeconds) }
            return true
        }
        if (IosTransferControl.isSuppressed(downloadId)) return false
        if (!IosWriterOwnership.acquire(downloadId, DownloadWriterKind.Background)) return false

        var startedTask = false
        try {
            startedTask = startTask(downloadId, request, rangeStart, callbacks, notBeforeSeconds)
        } finally {
            if (!startedTask) {
                activeDownloads.remove(downloadId)
                tasksByDownloadId.remove(downloadId)
                IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
            }
        }
        return startedTask
    }

    private fun startTask(
        downloadId: String,
        request: DownloadPlatformRequest,
        rangeStart: Long?,
        callbacks: DownloadCallbacks?,
        notBeforeSeconds: Long = 0L,
    ): Boolean {
        if (rangeStart == null) {
            val resumed = takeResumeData(request.destinationFileName)
            if (resumed != null) {
                val (resumeData, allowsCellular) = resumed
                val task = ensureSessionCreated().downloadTaskWithResumeData(resumeData)
                task.priority = transferTaskPriority(lowPriorityTransfers)
                task.taskDescription = downloadId
                IosBackgroundTaskFiles.remember(downloadId, request.destinationFileName)
                applyRetryDelay(task, notBeforeSeconds)
                activeDownloads[downloadId] = ActiveDownload(
                    request = request,
                    taskIdentifier = task.taskIdentifier,
                    callbacks = callbacks,
                    allowsCellular = allowsCellular,
                    resumedFromData = true,
                )
                tasksByDownloadId[downloadId] = task
                if (IosTransferControl.isSuppressed(downloadId)) {
                    activeDownloads[downloadId]?.deliberatelyCancelled = true
                    task.cancel()
                    return false
                }
                task.resume()
                return true
            }
        } else {
            removeResumeData(request.destinationFileName)
        }

        val base = resolveDownloadsBaseDirectory()
        val started = base.scopedUrl?.startAccessingSecurityScopedResource() ?: false
        try {
            val tempPath = "${base.path}/${request.destinationFileName}.part"
            val resumeFromBytes = rangeStart ?: fileSizeOrNull(tempPath)?.coerceAtLeast(0L) ?: 0L

            val nativeRequest = buildRequest(request, rangeStart = resumeFromBytes.takeIf { it > 0L })
            val task = ensureSessionCreated().downloadTaskWithRequest(nativeRequest)
            task.priority = transferTaskPriority(lowPriorityTransfers)
            task.taskDescription = downloadId
            IosBackgroundTaskFiles.remember(downloadId, request.destinationFileName)
            applyRetryDelay(task, notBeforeSeconds)

            activeDownloads[downloadId] = ActiveDownload(
                request = request,
                taskIdentifier = task.taskIdentifier,
                callbacks = callbacks,
                allowsCellular = nativeRequest.allowsCellularAccess,
            )
            tasksByDownloadId[downloadId] = task
            callbacks?.onProgress?.invoke(resumeFromBytes, null)
            if (IosTransferControl.isSuppressed(downloadId)) {
                activeDownloads[downloadId]?.deliberatelyCancelled = true
                task.cancel()
                return false
            }
            task.resume()
            return true
        } finally {
            if (started) base.scopedUrl?.stopAccessingSecurityScopedResource()
        }
    }

    /** A retry waits out its backoff inside the session, which also works while the app is suspended. */
    private fun applyRetryDelay(task: NSURLSessionTask, notBeforeSeconds: Long) {
        if (notBeforeSeconds <= 0L) return
        task.earliestBeginDate = NSDate.dateWithTimeIntervalSinceNow(notBeforeSeconds.toDouble())
    }

    /**
     * A dropped connection, timeout or lost network. Start a new task after the backoff from
     * the system's resume data, or from `.part` with a Range. Returns false when the retries
     * are used up or the row no longer wants to download, so the caller marks it Failed.
     */
    private fun retryAfterTransientError(
        downloadId: String,
        active: ActiveDownload,
        task: NSURLSessionTask,
        error: NSError,
    ): Boolean {
        if (!IosDownloadRetries.stillWanted(downloadId)) return false
        val fileName = active.request.destinationFileName
        val partLength = iosPartFileLength(fileName)
        val delay = IosDownloadRetries.backgroundRetryDelay(
            downloadId,
            partLength + task.countOfBytesReceived.coerceAtLeast(0L),
        ) ?: return false
        val resumeData = error.userInfo[NSURLSessionDownloadTaskResumeData] as? NSData
        if (activeDownloads[downloadId] === active) activeDownloads.remove(downloadId)
        tasksByDownloadId.remove(downloadId)
        IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
        if (resumeData != null) writeResumeData(fileName, resumeData, active.allowsCellular)
        return startOrResume(
            downloadId = downloadId,
            request = active.request,
            rangeStart = if (resumeData != null) null else partLength,
            callbacks = active.callbacks,
            notBeforeSeconds = delay,
        )
    }

    fun cancelDownload(downloadId: String) {
        val rememberedName = IosBackgroundTaskFiles.fileName(downloadId)
        IosBackgroundTaskFiles.forget(downloadId)
        val active = activeDownloads.remove(downloadId)
        active?.deliberatelyCancelled = true
        if (active != null) {
            IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
        }
        val fileName = active?.request?.destinationFileName ?: rememberedName
        val task = tasksByDownloadId.remove(downloadId)
        if (task != null) suspendTask(downloadId, task, fileName)
        val already = task?.taskIdentifier
        ensureSessionCreated().getAllTasksWithCompletionHandler { tasks ->
            tasks.orEmpty()
                .mapNotNull { it as? NSURLSessionDownloadTask }
                .filter { it.taskDescription == downloadId && it.taskIdentifier != already }
                .filter {
                    it.state != NSURLSessionTaskStateCompleted && it.state != NSURLSessionTaskStateCanceling
                }
                .forEach { suspendTask(downloadId, it, fileName) }
        }
    }

    private fun suspendTask(downloadId: String, task: NSURLSessionDownloadTask, fileName: String?) {
        if (fileName == null) {
            task.cancel()
            return
        }
        val pending = pendingPauses[downloadId] ?: PendingPause(fileName).also { pendingPauses[downloadId] = it }
        task.cancelByProducingResumeData { resumeData ->
            dispatch_async(dispatch_get_main_queue()) {
                if (pendingPauses[downloadId] === pending) pendingPauses.remove(downloadId)
                if (resumeData != null && !pending.discard) {
                    val cellular = activeDownloads[downloadId]?.allowsCellular
                        ?: task.originalRequest?.allowsCellularAccess
                        ?: mobileDataAllowed()
                    writeResumeData(fileName, resumeData, cellular)
                } else if (resumeData != null) {
                    releaseResumeBytes(resumeData)
                }
                pending.deferredStart?.invoke()
            }
        }
    }

    /**
     * Drops the stored resume data of [fileName]. Deleting only the blob used to leave the bytes it
     * points at in Library/Caches/com.apple.nsurlsessiond (often gigabytes): the system keeps that
     * temp file for as long as resume data could use it. A task made from the blob and cancelled
     * without new resume data makes the system delete it.
     */
    fun discardResumeData(fileName: String) {
        pendingPauses.values
            .filter { it.fileName == fileName }
            .forEach { it.discard = true }
        val data = takeResumeData(fileName)?.first
        if (data != null) releaseResumeBytes(data)
    }

    private fun releaseResumeBytes(data: NSData) {
        runCatching {
            val task = ensureSessionCreated().downloadTaskWithResumeData(data)
            task.taskDescription = DISCARD_TASK_DESCRIPTION
            task.cancel()
        }
    }

    /** Row deleted: cancel the task outright (no resume data), also a task the system relaunched. */
    fun cancelWithoutResumeData(downloadId: String) {
        IosBackgroundTaskFiles.forget(downloadId)
        pendingPauses[downloadId]?.discard = true
        val active = activeDownloads.remove(downloadId)
        active?.deliberatelyCancelled = true
        if (active != null) IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
        tasksByDownloadId.remove(downloadId)?.cancel()
        ensureSessionCreated().getAllTasksWithCompletionHandler { tasks ->
            tasks.orEmpty()
                .mapNotNull { it as? NSURLSessionTask }
                .filter { it.taskDescription == downloadId }
                .forEach { it.cancel() }
        }
    }

    /** True when nothing runs on the background session or in this process (refreshed asynchronously). */
    @kotlin.concurrent.Volatile
    var systemSessionIdle: Boolean = false
        private set

    fun refreshSystemSessionIdle() {
        ensureSessionCreated().getAllTasksWithCompletionHandler { tasks ->
            val live = tasks.orEmpty().mapNotNull { it as? NSURLSessionTask }
                .any { it.state != NSURLSessionTaskStateCompleted && it.state != NSURLSessionTaskStateCanceling }
            systemSessionIdle = !live && activeDownloads.isEmpty() && tasksByDownloadId.isEmpty() && pendingPauses.isEmpty()
        }
    }

    fun hasTrackedTransfers(): Boolean =
        activeDownloads.isNotEmpty() || tasksByDownloadId.isNotEmpty() || pendingPauses.isNotEmpty()

    private fun activeFor(task: NSURLSessionTask): Pair<String, ActiveDownload>? {
        val downloadId = task.taskDescription ?: return null
        val active = activeDownloads[downloadId] ?: return null
        if (active.taskIdentifier != task.taskIdentifier) return null
        return downloadId to active
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didResumeAtOffset: Long,
        expectedTotalBytes: Long,
    ) {
        val (downloadId, _) = activeFor(downloadTask) ?: return
        if (IosTransferControl.isSuppressed(downloadId)) return
        reportProgress(
            downloadId = downloadId,
            downloadedBytes = didResumeAtOffset,
            totalBytes = expectedTotalBytes.takeIf { it > 0L },
        )
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didWriteData: Long,
        totalBytesWritten: Long,
        totalBytesExpectedToWrite: Long,
    ) {
        val (downloadId, _) = activeFor(downloadTask) ?: return
        if (IosTransferControl.isSuppressed(downloadId)) return
        reportProgress(
            downloadId = downloadId,
            downloadedBytes = resumeOffset(downloadTask) + totalBytesWritten,
            totalBytes = totalBytesExpectedToWrite.takeIf { it > 0L }
                ?.let { resumeOffset(downloadTask) + it },
        )
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didFinishDownloadingToURL: NSURL,
    ) {
        val downloadId = downloadTask.taskDescription ?: return
        val active = activeFor(downloadTask)?.second
        if (active == null && activeDownloads[downloadId] == null) {
            // iOS relaunched the app in the background (or after it was killed) to deliver this
            // file, so nothing in this process tracks the task. It used to be deleted here.
            finishUntrackedDownload(downloadId, downloadTask, didFinishDownloadingToURL)
            return
        }
        if (active == null || active.deliberatelyCancelled) {
            runCatching { NSFileManager.defaultManager.removeItemAtPath(didFinishDownloadingToURL.path.orEmpty(), null) }
            return
        }
        val request = active.request

        val statusCode = (downloadTask.response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 200
        val base = resolveDownloadsBaseDirectory()
        val scopedStarted = base.scopedUrl?.startAccessingSecurityScopedResource() ?: false
        var readyToFinalize = false
        var finalizeCallbacks: DownloadCallbacks? = null
        try {
            val tempPath = "${base.path}/${request.destinationFileName}.part"
            val requestedRange = resumeOffset(downloadTask)
            val prefixLength = fileSizeOrNull(tempPath) ?: 0L

            if (statusCode == 416 && active.retriedWithoutRange != true) {
                val callbacks = active.callbacks
                activeDownloads.remove(downloadId)
                tasksByDownloadId.remove(downloadId)
                val restarted = startOrResume(
                    downloadId = downloadId,
                    request = request,
                    rangeStart = 0L,
                    callbacks = callbacks,
                )
                if (restarted) {
                    activeDownloads[downloadId]?.retriedWithoutRange = true
                } else {
                    IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
                    callbacks?.onFailure(httpFailureMessage(request.destinationFileName, statusCode))
                }
                return
            }

            if (statusCode !in 200..299) {
                removePathIfExists(didFinishDownloadingToURL.path.orEmpty())
                finishWithFailure(downloadId, httpFailureMessage(request.destinationFileName, statusCode))
                return
            }

            val disposition = partialPrefixDisposition(
                statusCode = statusCode,
                requestedRange = requestedRange,
                prefixLength = prefixLength,
                contentRange = (downloadTask.response as? NSHTTPURLResponse)?.let { headerValue(it, "Content-Range") },
                expectedTotal = DownloadsRepository.knownTotalBytes(downloadId),
            )
            if (disposition == PartialPrefixDisposition.Restart) {
                // Not the continuation of `.part`: drop both and fetch the file again from byte 0.
                removePathIfExists(didFinishDownloadingToURL.path.orEmpty())
                removePathIfExists(tempPath)
                val callbacks = active.callbacks
                activeDownloads.remove(downloadId)
                tasksByDownloadId.remove(downloadId)
                if (!startOrResume(downloadId = downloadId, request = request, rangeStart = 0L, callbacks = callbacks)) {
                    IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
                    callbacks?.onFailure(runBlocking { getString(Res.string.downloads_error_finalize_file_failed) })
                }
                return
            }
            if (disposition == PartialPrefixDisposition.Keep) {
                removePathIfExists(didFinishDownloadingToURL.path.orEmpty())
                finishWithFailure(
                    downloadId,
                    runBlocking { getString(Res.string.network_request_failed_http, statusCode) },
                )
                return
            }
            if (disposition == PartialPrefixDisposition.Replace) {
                removePathIfExists(tempPath)
            }
            val appended = appendFile(
                fromPath = didFinishDownloadingToURL.path.orEmpty(),
                toPath = tempPath,
                append = disposition == PartialPrefixDisposition.Append,
            )
            if (!appended) {
                finishWithFailure(
                    downloadId,
                    runBlocking { getString(Res.string.downloads_error_finalize_file_failed) },
                )
                return
            }

            finalizeCallbacks = activeDownloads.remove(downloadId)?.callbacks
            tasksByDownloadId.remove(downloadId)
            readyToFinalize = true
        } finally {
            if (scopedStarted) base.scopedUrl?.stopAccessingSecurityScopedResource()
        }
        if (readyToFinalize) {
            IosDownloadRetries.forget(downloadId)
            IosBackgroundTaskFiles.forget(downloadId)
            finalizeIosPartialFile(downloadId, request.destinationFileName, finalizeCallbacks)
        }
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        val (downloadId, active) = activeFor(task) ?: return
        if (tasksByDownloadId[downloadId]?.taskIdentifier == task.taskIdentifier) {
            tasksByDownloadId.remove(downloadId)
        }
        if (active.deliberatelyCancelled) {
            val afterStop = active.afterStop
            active.afterStop = null
            if (activeDownloads[downloadId] === active) {
                activeDownloads.remove(downloadId)
                IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
            }
            afterStop?.invoke()
            return
        }
        if (didCompleteWithError == null) return
        val isCancelled = didCompleteWithError.domain == NSURLErrorDomain &&
            didCompleteWithError.code == NSURLErrorCancelled
        if (
            !isCancelled &&
            DownloadRetryPolicy.isTransient(didCompleteWithError.domain, didCompleteWithError.code) &&
            retryAfterTransientError(downloadId, active, task, didCompleteWithError)
        ) {
            return
        }
        if (active.resumedFromData && !isCancelled) {
            val partLength = iosPartFileLength(active.request.destinationFileName)
            val action = chooseIosResume(
                IosResumeSignals(
                    userPaused = false,
                    systemTaskStillRunning = false,
                    partLength = partLength,
                    resumeBlobExists = true,
                    resumeBlobFailed = true,
                ),
            )
            val rangeStart = when (action) {
                IosResumeAction.RangeFromPrefix -> partLength
                IosResumeAction.StartAtZero -> 0L
                IosResumeAction.Reattach, IosResumeAction.StayPaused -> return
            }
            activeDownloads.remove(downloadId)
            val callbacks = active.callbacks
            val restarted = startOrResume(
                downloadId,
                active.request,
                rangeStart = rangeStart,
                callbacks = callbacks,
            )
            if (!restarted) {
                IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
                callbacks?.onFailure(didCompleteWithError.localizedDescription)
            }
            return
        }
        (didCompleteWithError.userInfo[NSURLSessionDownloadTaskResumeData] as? NSData)?.let { data ->
            writeResumeData(active.request.destinationFileName, data, active.allowsCellular)
        }
        IosDownloadRetries.forget(downloadId)
        finishWithFailure(downloadId, didCompleteWithError.localizedDescription)
    }

    /**
     * The last delegate callback of a background wake. Calling the completion handler lets iOS
     * suspend the app again. It used to be called right here, on the delegate queue, while a
     * failure's status change was still waiting for the main queue, so the Live Activity was never
     * told and kept estimating to "almost done". Now it runs on the main queue after the row
     * update and the Live Activity payload went out (the Swift side waits for the activity too).
     */
    override fun URLSessionDidFinishEventsForBackgroundURLSession(session: NSURLSession) {
        val identifier = session.configuration.identifier ?: return
        com.nuvio.app.features.diagnostics.nuvioRecordHeat("session")
        dispatch_async(dispatch_get_main_queue()) {
            DownloadsLiveStatusPlatform.flushNow()
            backgroundSessionCompletionHandlers.remove(identifier)?.invoke()
        }
    }

    /** A rejected link goes to the repository to be refreshed; the resume data names the old URL. */
    private fun httpFailureMessage(fileName: String, statusCode: Int): String {
        if (DownloadLinkFailure.isRefreshable(statusCode)) {
            discardResumeData(fileName)
            return DownloadLinkFailure.encode(statusCode)
        }
        return runBlocking { getString(Res.string.network_request_failed_http, statusCode) }
    }

    /**
     * Moves a file the session finished for a task this process never started into place:
     * appended onto `{name}.part` from the task's Range, then renamed to `{name}`. The file name
     * comes from [IosBackgroundTaskFiles], written when the task was created. The downloads list
     * marks the row Completed now if it is loaded, otherwise when it next loads ([restoreItem]).
     */
    private fun finishUntrackedDownload(downloadId: String, task: NSURLSessionDownloadTask, location: NSURL) {
        val tempPath = location.path.orEmpty()
        val fileName = IosBackgroundTaskFiles.fileName(downloadId)
        val statusCode = (task.response as? NSHTTPURLResponse)?.statusCode?.toInt() ?: 200
        if (fileName == null || statusCode !in 200..299) {
            removePathIfExists(tempPath)
            if (fileName != null && DownloadLinkFailure.isRefreshable(statusCode)) {
                // A relaunch for a task whose link was rejected: nothing in this process tracks it,
                // so it used to be dropped silently and the row and Live Activity never heard.
                discardResumeData(fileName)
                IosBackgroundTaskFiles.forget(downloadId)
                IosLinkRejected.mark(downloadId)
                dispatch_async(dispatch_get_main_queue()) {
                    DownloadsRepository.ensureLoaded()
                    // Loading the list consumed the mark (the row restarts with a fresh link);
                    // a list that was already loaded needs telling directly.
                    if (IosLinkRejected.take(downloadId)) {
                        DownloadsRepository.onBackgroundLinkRejected(downloadId, statusCode)
                    }
                }
            }
            return
        }
        val base = resolveDownloadsBaseDirectory()
        val scopedStarted = base.scopedUrl?.startAccessingSecurityScopedResource() ?: false
        var appended = false
        try {
            val partPath = "${base.path}/$fileName.part"
            val disposition = partialPrefixDisposition(
                statusCode = statusCode,
                requestedRange = resumeOffset(task),
                prefixLength = fileSizeOrNull(partPath) ?: 0L,
                contentRange = (task.response as? NSHTTPURLResponse)?.let { headerValue(it, "Content-Range") },
                expectedTotal = DownloadsRepository.knownTotalBytes(downloadId),
            )
            if (disposition == PartialPrefixDisposition.Keep) {
                removePathIfExists(tempPath)
                return
            }
            if (disposition == PartialPrefixDisposition.Restart) {
                // Not the continuation of `.part`: the row starts again from byte 0 when it loads.
                removePathIfExists(tempPath)
                removePathIfExists(partPath)
                return
            }
            if (disposition == PartialPrefixDisposition.Replace) removePathIfExists(partPath)
            appended = appendFile(
                fromPath = tempPath,
                toPath = partPath,
                append = disposition == PartialPrefixDisposition.Append,
            )
        } finally {
            if (scopedStarted) base.scopedUrl?.stopAccessingSecurityScopedResource()
        }
        if (!appended) return
        IosBackgroundTaskFiles.forget(downloadId)
        IosDownloadRetries.forget(downloadId)
        finalizeIosPartialFile(
            downloadId = downloadId,
            fileName = fileName,
            callbacks = DownloadCallbacks(
                onProgress = { _, _ -> },
                onSuccess = { uri, size -> onMainThread { DownloadsRepository.markFinishedInBackground(downloadId, uri, size) } },
                onFailure = { _ -> },
            ),
        )
    }

    private fun finishWithFailure(downloadId: String, message: String) {
        IosBackgroundTaskFiles.forget(downloadId)
        val callbacks = activeDownloads.remove(downloadId)?.callbacks
        tasksByDownloadId.remove(downloadId)
        IosWriterOwnership.release(downloadId, DownloadWriterKind.Background)
        callbacks?.onFailure(message)
    }

    private fun reportProgress(downloadId: String, downloadedBytes: Long, totalBytes: Long?) {
        val active = activeDownloads[downloadId]
        val now = NSDate().timeIntervalSince1970
        val byteDelta = downloadedBytes - (active?.lastProgressBytes ?: -1L)
        val timeDelta = now - (active?.lastProgressTimestampSeconds ?: 0.0)
        val reachedEnd = totalBytes != null && downloadedBytes >= totalBytes
        if (
            active != null &&
            active.lastProgressBytes >= 0L &&
            !reachedEnd &&
            byteDelta < PROGRESS_MIN_BYTE_DELTA &&
            timeDelta < PROGRESS_MIN_INTERVAL_SECONDS
        ) {
            return
        }
        active?.lastProgressBytes = downloadedBytes
        active?.lastProgressTimestampSeconds = now

        val callbacks = active?.callbacks
        if (callbacks != null) {
            callbacks.onProgress(downloadedBytes, totalBytes)
        }
    }

    private fun resumeOffset(downloadTask: NSURLSessionDownloadTask): Long {
        val rangeHeader = downloadTask.originalRequest?.valueForHTTPHeaderField("Range") ?: return 0L
        return rangeHeader.removePrefix("bytes=").substringBefore('-').toLongOrNull() ?: 0L
    }

    private fun buildRequest(request: DownloadPlatformRequest, rangeStart: Long?): NSMutableURLRequest {
        val nativeRequest = NSMutableURLRequest(
            uRL = NSURL(string = request.sourceUrl),
            cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
            timeoutInterval = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS,
        )
        nativeRequest.setHTTPMethod("GET")
        request.sourceHeaders.forEach { (key, value) -> nativeRequest.setValue(value, forHTTPHeaderField = key) }
        if (rangeStart != null && rangeStart > 0L) {
            nativeRequest.setValue("bytes=$rangeStart-", forHTTPHeaderField = "Range")
        }
        nativeRequest.setAllowsCellularAccess(mobileDataAllowed())
        return nativeRequest
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun appendFile(fromPath: String, toPath: String, append: Boolean): Boolean {
    if (!append) {
        return moveOrCopy(fromPath, toPath)
    }
    return copyByAppending(fromPath, toPath)
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun moveOrCopy(fromPath: String, toPath: String): Boolean {
    val manager = NSFileManager.defaultManager
    val moveError = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (manager.moveItemAtPath(fromPath, toPath, error.ptr)) return true
        error.value
    }
    InAppLogger.warn(
        "Downloads/iOS",
        "move failed from=$fromPath to=$toPath domain=${moveError?.domain} code=${moveError?.code} ${moveError?.localizedDescription}",
    )
    val copyError = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (manager.copyItemAtPath(fromPath, toPath, error.ptr)) {
            manager.removeItemAtPath(fromPath, null)
            return true
        }
        error.value
    }
    InAppLogger.warn(
        "Downloads/iOS",
        "copy failed from=$fromPath to=$toPath domain=${copyError?.domain} code=${copyError?.code} ${copyError?.localizedDescription}",
    )
    return copyByAppending(fromPath, toPath)
}

@OptIn(ExperimentalForeignApi::class)
private fun copyByAppending(fromPath: String, toPath: String): Boolean {
    val input = fopen(fromPath, "rb") ?: return false
    val output = fopen(toPath, "ab")
    if (output == null) {
        fclose(input)
        return false
    }

    val ok = runCatching {
        val buffer = ByteArray(64 * 1024)
        buffer.usePinned { pinned ->
            while (true) {
                val read = fread(pinned.addressOf(0), 1uL, buffer.size.convert(), input).toInt()
                if (read <= 0) break
                fwrite(pinned.addressOf(0), 1uL, read.convert(), output)
            }
        }
        true
    }.getOrDefault(false)

    fclose(input)
    fclose(output)
    if (ok) {
        NSFileManager.defaultManager.removeItemAtPath(fromPath, null)
    }
    return ok
}

internal data class DownloadsBaseDirectory(val path: String, val scopedUrl: NSURL?)

@OptIn(ExperimentalForeignApi::class)
internal fun downloadsDirectoryPath(): String {
    val root = NSHomeDirectory().trimEnd('/')
    val path = "$root/Documents/nuvio_downloads"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    excludeFromBackupOnce(path)
    return path
}

private var downloadsExcludedFromBackup = false

/**
 * Downloads can be many GB and can be downloaded again, so they must not be part of iCloud or
 * computer backups. The flag is set on the folder and covers everything inside it, files that
 * were downloaded before this change included.
 */
@OptIn(ExperimentalForeignApi::class)
private fun excludeFromBackupOnce(path: String) {
    if (downloadsExcludedFromBackup) return
    val excluded = NSURL.fileURLWithPath(path)
        .setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
    if (excluded) downloadsExcludedFromBackup = true
}

@OptIn(ExperimentalForeignApi::class)
internal fun resolveDownloadsBaseDirectory(): DownloadsBaseDirectory {
    val bookmarkBase64 = DownloadsSettingsRepository.downloadLocationUri.value
    val resolvedUrl = bookmarkBase64?.let(::resolveDownloadLocationBookmark)
    val resolvedPath = resolvedUrl?.path
    return if (resolvedUrl != null && resolvedPath != null) {
        DownloadsBaseDirectory(resolvedPath, resolvedUrl)
    } else {
        DownloadsBaseDirectory(downloadsDirectoryPath(), null)
    }
}

internal fun <T> DownloadsBaseDirectory.withAccess(block: (String) -> T): T {
    val started = scopedUrl?.startAccessingSecurityScopedResource() ?: false
    try {
        return block(path)
    } finally {
        if (started) scopedUrl?.stopAccessingSecurityScopedResource()
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun removePathIfExists(path: String): Boolean {
    if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return true
    return NSFileManager.defaultManager.removeItemAtPath(path, null)
}

@OptIn(ExperimentalForeignApi::class)
internal fun fileSizeOrNull(path: String): Long? {
    val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)
    val value = attrs?.get("NSFileSize")
    return when (value) {
        is Long -> value
        is Number -> value.toLong()
        else -> null
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun existingFileUrl(localFileUri: String?): String? {
    val path = localFileUri?.toLocalPath() ?: return null
    if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return null
    return NSURL.fileURLWithPath(path).absoluteString ?: "file://$path"
}

private fun String.toLocalPath(): String? {
    val value = trim()
    if (!value.startsWith("file:")) return value.takeIf { it.isNotBlank() }
    val afterScheme = value.substringAfter(':')
    val path = when {
        afterScheme.startsWith("//") -> {
            val hostAndPath = afterScheme.removePrefix("//")
            val slash = hostAndPath.indexOf('/')
            if (slash < 0) null else hostAndPath.substring(slash)
        }
        afterScheme.startsWith("/") -> afterScheme
        else -> "/$afterScheme"
    }
    return path?.takeIf { it.startsWith("/") }
}

@OptIn(ExperimentalForeignApi::class)
private fun resumeDataDirectoryPath(): String {
    val path = "${NSHomeDirectory().trimEnd('/')}/Library/Application Support/nuvio_download_resume"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    return path
}

private fun mobileDataAllowed(): Boolean {
    DownloadsSettingsRepository.ensureLoaded()
    return DownloadsSettingsRepository.allowMobileDataDownloads.value
}

internal const val DISCARD_TASK_DESCRIPTION = "nuvio-discard"

/** Temp file names (CFNetworkDownload_*.tmp) that stored resume data still points at. */
@OptIn(ExperimentalForeignApi::class)
internal fun iosResumeReferencedTempNames(): Set<String> {
    val dir = resumeDataDirectoryPath()
    return NSFileManager.defaultManager.contentsOfDirectoryAtPath(dir, null).orEmpty()
        .mapNotNull { it as? String }
        .filter { it.endsWith(".resumedata") }
        .mapNotNull { name ->
            val data = NSData.dataWithContentsOfFile("$dir/$name") ?: return@mapNotNull null
            val plist = platform.Foundation.NSPropertyListSerialization.propertyListWithData(data, 0uL, null, null)
            ((plist as? Map<*, *>)?.get("NSURLSessionResumeInfoTempFileName") as? String)
                ?: ((plist as? Map<*, *>)?.get("NSURLSessionResumeInfoLocalPath") as? String)?.substringAfterLast('/')
        }
        .toSet()
}

@OptIn(ExperimentalForeignApi::class)
internal fun iosResumeBlobExists(fileName: String): Boolean {
    if (fileName.isBlank()) return false
    return listOf(true, false).any { cellular ->
        val data = NSData.dataWithContentsOfFile(resumeDataPath(fileName, cellular))
        data != null && data.length > 0uL
    }
}

private fun resumeDataPath(fileName: String, cellular: Boolean): String =
    "${resumeDataDirectoryPath()}/$fileName${if (cellular) "" else ".wifi"}.resumedata"

private fun removeResumeData(fileName: String) {
    removePathIfExists(resumeDataPath(fileName, cellular = true))
    removePathIfExists(resumeDataPath(fileName, cellular = false))
}

@OptIn(ExperimentalForeignApi::class)
private fun writeResumeData(fileName: String, data: NSData, cellular: Boolean) {
    removeResumeData(fileName)
    data.writeToFile(resumeDataPath(fileName, cellular), atomically = true)
}

@OptIn(ExperimentalForeignApi::class)
private fun takeResumeData(fileName: String): Pair<NSData, Boolean>? {
    val candidates = if (mobileDataAllowed()) listOf(true, false) else listOf(false)
    val taken = candidates.firstNotNullOfOrNull { cellular ->
        NSData.dataWithContentsOfFile(resumeDataPath(fileName, cellular))
            ?.takeIf { it.length > 0uL }
            ?.let { it to cellular }
    }
    removeResumeData(fileName)
    return taken
}

@OptIn(ExperimentalForeignApi::class)
private fun startLegacyDownload(
    request: DownloadPlatformRequest,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
    onFailure: (message: String) -> Unit,
): DownloadsTaskHandle {
    val job = SupervisorJob()
    val scope = CoroutineScope(job + Dispatchers.Default)
    val handle = LegacyDownloadsTaskHandle(request.item.id, job)

    scope.launch {
        val base = resolveDownloadsBaseDirectory()
        val scopedStarted = base.scopedUrl?.startAccessingSecurityScopedResource() ?: false
        val destinationPath = "${base.path}/${request.destinationFileName}"
        val tempPath = "$destinationPath.part"

        try {
            IosBackgroundDownloadCoordinator.discardResumeData(request.destinationFileName)
            var resumeFromBytes = fileSizeOrNull(tempPath)?.coerceAtLeast(0L) ?: 0L
            var attemptedRangeRequest = resumeFromBytes > 0L
            var result = performLegacyDownloadRequest(
                request = request,
                rangeStart = if (attemptedRangeRequest) resumeFromBytes else null,
                resumeFromBytes = resumeFromBytes,
                tempPath = tempPath,
                handle = handle,
                onProgress = onProgress,
            )

            if (attemptedRangeRequest && result.statusCode == 416) {
                removePathIfExists(tempPath)
                resumeFromBytes = 0L
                attemptedRangeRequest = false
                result = performLegacyDownloadRequest(
                    request = request,
                    rangeStart = null,
                    resumeFromBytes = 0L,
                    tempPath = tempPath,
                    handle = handle,
                    onProgress = onProgress,
                )
            }

            if (result.statusCode !in 200..299) {
                error(getString(Res.string.network_request_failed_http, result.statusCode))
            }

            val isPartialResume = attemptedRangeRequest && result.statusCode == 206 && resumeFromBytes > 0L
            val totalBytes = resolveTotalBytes(
                startingBytes = if (isPartialResume) resumeFromBytes else 0L,
                isPartialResume = isPartialResume,
                contentRangeHeader = result.contentRange,
                contentLength = result.contentLength,
            )

            removePathIfExists(destinationPath)
            if (!moveOrCopy(tempPath, destinationPath)) {
                error(getString(Res.string.downloads_error_finalize_file_failed))
            }

            val localFileUri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath"
            onSuccess(localFileUri, totalBytes ?: fileSizeOrNull(destinationPath))
        } catch (_: CancellationException) {
            handle.cancelNativeTask()
        } catch (error: Throwable) {
            InAppLogger.warn("Downloads/iOS", "legacy download failed: ${error.message}")
            onFailure(error.message ?: getString(Res.string.download_failed))
        } finally {
            if (scopedStarted) base.scopedUrl?.stopAccessingSecurityScopedResource()
        }
    }

    return handle
}

private class LegacyDownloadsTaskHandle(
    private val downloadId: String,
    private val job: Job,
) : DownloadsTaskHandle {
    private var task: NSURLSessionTask? = null
    private var session: NSURLSession? = null

    fun attach(task: NSURLSessionTask, session: NSURLSession) {
        this.task = task
        this.session = session
    }

    override fun cancel() {
        cancelDownloadSubtitles(downloadId)
        cancelNativeTask()
        job.cancel()
    }

    fun cancelNativeTask() {
        task?.cancel()
        session?.invalidateAndCancel()
        task = null
        session = null
    }
}

private data class LegacyDownloadResult(
    val statusCode: Int,
    val contentRange: String?,
    val contentLength: Long?,
)

@OptIn(ExperimentalForeignApi::class)
private class LegacyDownloadDelegate(
    private val attemptedRangeRequest: Boolean,
    private val resumeFromBytes: Long,
    private val tempPath: String,
    private val onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val completion = CompletableDeferred<LegacyDownloadResult>()
    private var result: LegacyDownloadResult? = null
    private var fileError: Throwable? = null
    private var outputFile: CPointer<FILE>? = null
    private var startingBytesForResponse = 0L
    private var bytesWrittenForResponse = 0L
    private var totalBytesForResponse: Long? = null
    private var lastProgressBytes = -1L
    private var lastProgressTimestampSeconds = 0.0

    suspend fun awaitCompletion(): LegacyDownloadResult = completion.await()

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (Long) -> Unit,
    ) {
        val nextResult = didReceiveResponse.toLegacyDownloadResult()
        result = nextResult

        if (nextResult.statusCode in 200..299) {
            val isPartialResume = attemptedRangeRequest && nextResult.statusCode == 206 && resumeFromBytes > 0L
            startingBytesForResponse = if (isPartialResume) resumeFromBytes else 0L
            bytesWrittenForResponse = 0L
            totalBytesForResponse = resolveTotalBytes(
                startingBytes = startingBytesForResponse,
                isPartialResume = isPartialResume,
                contentRangeHeader = nextResult.contentRange,
                contentLength = nextResult.contentLength,
            )

            outputFile = fopen(tempPath, if (isPartialResume) "ab" else "wb") ?: run {
                fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_open_partial_file_failed) })
                null
            }

            reportProgress(startingBytesForResponse, totalBytesForResponse)
        }

        completionHandler(1L)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        if (fileError != null) return

        val file = outputFile ?: run {
            fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_partial_file_not_open) })
            return
        }

        val bytesToWrite = didReceiveData.length.toLong()
        val wrote = fwrite(
            didReceiveData.bytes,
            1.convert(),
            bytesToWrite.convert(),
            file,
        ).toLong()
        if (wrote != bytesToWrite) {
            fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_write_partial_file_failed) })
            return
        }
        fflush(file)

        bytesWrittenForResponse += bytesToWrite
        reportProgress(
            downloadedBytes = startingBytesForResponse + bytesWrittenForResponse,
            totalBytes = totalBytesForResponse,
        )
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        closeOutputFile()

        if (didCompleteWithError != null) {
            completion.completeExceptionally(IllegalStateException(didCompleteWithError.localizedDescription))
            return
        }

        val error = fileError
        if (error != null) {
            completion.completeExceptionally(error)
            return
        }

        completion.complete(result ?: task.response.toLegacyDownloadResult())
    }

    private fun closeOutputFile() {
        outputFile?.let { file ->
            fflush(file)
            fclose(file)
        }
        outputFile = null
    }

    private fun reportProgress(downloadedBytes: Long, totalBytes: Long?) {
        val normalizedDownloadedBytes = downloadedBytes.coerceAtLeast(0L)
        val now = NSDate().timeIntervalSince1970
        val byteDelta = normalizedDownloadedBytes - lastProgressBytes
        val timeDelta = now - lastProgressTimestampSeconds
        val reachedEnd = totalBytes != null && normalizedDownloadedBytes >= totalBytes

        if (
            lastProgressBytes >= 0L &&
            !reachedEnd &&
            byteDelta < PROGRESS_MIN_BYTE_DELTA &&
            timeDelta < PROGRESS_MIN_INTERVAL_SECONDS
        ) {
            return
        }

        lastProgressBytes = normalizedDownloadedBytes
        lastProgressTimestampSeconds = now
        onProgress(normalizedDownloadedBytes, totalBytes)
    }
}

private fun NSURLResponse?.toLegacyDownloadResult(): LegacyDownloadResult {
    val httpResponse = this as? NSHTTPURLResponse
    return LegacyDownloadResult(
        statusCode = httpResponse?.statusCode?.toInt() ?: 200,
        contentRange = httpResponse?.valueForHTTPHeaderField("Content-Range"),
        contentLength = httpResponse
            ?.valueForHTTPHeaderField("Content-Length")
            ?.toLongOrNull()
            ?.takeIf { it > 0L },
    )
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun performLegacyDownloadRequest(
    request: DownloadPlatformRequest,
    rangeStart: Long?,
    resumeFromBytes: Long,
    tempPath: String,
    handle: LegacyDownloadsTaskHandle,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
): LegacyDownloadResult {
    val nativeRequest = NSMutableURLRequest(
        uRL = NSURL(string = request.sourceUrl),
        cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
        timeoutInterval = LEGACY_DOWNLOAD_REQUEST_TIMEOUT_SECONDS,
    )
    nativeRequest.setHTTPMethod("GET")
    nativeRequest.setAllowsCellularAccess(mobileDataAllowed())
    request.sourceHeaders.forEach { (key, value) ->
        nativeRequest.setValue(value, forHTTPHeaderField = key)
    }
    if (rangeStart != null && rangeStart > 0L) {
        nativeRequest.setValue("bytes=$rangeStart-", forHTTPHeaderField = "Range")
    }

    val delegate = LegacyDownloadDelegate(
        attemptedRangeRequest = rangeStart != null && rangeStart > 0L,
        resumeFromBytes = resumeFromBytes,
        tempPath = tempPath,
        onProgress = onProgress,
    )
    val configuration = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
        timeoutIntervalForRequest = LEGACY_DOWNLOAD_REQUEST_TIMEOUT_SECONDS
        timeoutIntervalForResource = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS
        waitsForConnectivity = true
    }
    val session = NSURLSession.sessionWithConfiguration(
        configuration = configuration,
        delegate = delegate,
        delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 },
    )
    val task = session.dataTaskWithRequest(nativeRequest)

    handle.attach(task, session)
    onProgress(resumeFromBytes.coerceAtLeast(0L), null)
    task.resume()

    return try {
        delegate.awaitCompletion()
    } finally {
        session.finishTasksAndInvalidate()
    }
}

private fun resolveTotalBytes(
    startingBytes: Long,
    isPartialResume: Boolean,
    contentRangeHeader: String?,
    contentLength: Long?,
): Long? {
    parseContentRangeTotal(contentRangeHeader)?.let { return it }
    val normalizedLength = contentLength?.takeIf { it > 0L } ?: return null
    return if (isPartialResume && startingBytes > 0L) startingBytes + normalizedLength else normalizedLength
}

private fun parseContentRangeTotal(headerValue: String?): Long? {
    val value = headerValue?.trim().orEmpty()
    if (value.isBlank()) return null
    val slashIndex = value.lastIndexOf('/')
    if (slashIndex == -1 || slashIndex == value.lastIndex) return null
    val totalPart = value.substring(slashIndex + 1).trim()
    if (totalPart == "*") return null
    return totalPart.toLongOrNull()?.takeIf { it > 0L }
}

/**
 * Download id to destination file name for every background task, kept in user defaults so a
 * process that iOS relaunched in the background can still put a finished file in place.
 */
/** Rows whose background task was rejected while this process did not track it (see [finishUntrackedDownload]). */
internal object IosLinkRejected {
    private val ids = mutableSetOf<String>()

    fun mark(downloadId: String) {
        ids += downloadId
    }

    fun take(downloadId: String): Boolean = ids.remove(downloadId)
}

internal object IosBackgroundTaskFiles {
    private const val KEY_PREFIX = "nuvio.downloads.bg_task_file."

    fun remember(downloadId: String, fileName: String) {
        if (downloadId.isBlank() || fileName.isBlank()) return
        NSUserDefaults.standardUserDefaults.setObject(fileName, forKey = KEY_PREFIX + downloadId)
    }

    fun fileName(downloadId: String): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(KEY_PREFIX + downloadId)?.takeIf { it.isNotBlank() }

    fun forget(downloadId: String) {
        NSUserDefaults.standardUserDefaults.removeObjectForKey(KEY_PREFIX + downloadId)
    }
}

/**
 * A row that is not Completed but whose finished `{name}` exists with no `{name}.part` left:
 * only the final rename creates that file, so the download finished (in the background, while
 * this process was not tracking it). Returns the row as Completed, or null.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun iosFinishedFileOrNull(item: DownloadItem): DownloadItem? {
    if (item.status == DownloadStatus.Completed || item.fileName.isBlank()) return null
    return resolveDownloadsBaseDirectory().withAccess { directory ->
        val destination = "$directory/${item.fileName}"
        val manager = NSFileManager.defaultManager
        if (!manager.fileExistsAtPath(destination) || manager.fileExistsAtPath("$destination.part")) {
            return@withAccess null
        }
        val size = fileSizeOrNull(destination)?.takeIf { it > 0L } ?: return@withAccess null
        item.copy(
            status = DownloadStatus.Completed,
            localFileUri = NSURL.fileURLWithPath(destination).absoluteString ?: "file://$destination",
            downloadedBytes = size,
            totalBytes = size,
            errorMessage = null,
            earlyPlayReady = false,
            playsWhenDownloadFinishes = false,
        )
    }
}
